//! Cloudflare TURN credentials for the WebRTC fallback, with a cost guard.
//!
//!   GET /turn/credentials[?node_id=..]  (Bearer) ->
//!       200 {"iceServers":[{urls,username,credential}], "ttl": seconds left}
//!       404 {"error":"turn not configured"}      no TURN on this server
//!       503 {"error":"turn budget reached"}      this month's TURN egress is at the cap
//!       503 {"error":"turn unavailable"}         usage can't be read (fail closed)
//!       429                                      too many requests from this device
//!
//! Clients treat every non-200 as "no TURN": the connect ladder goes on as
//! it does without it, and the WebSocket relay still works.
//!
//! Config (all env; the Cloudflare key and tokens never leave the server):
//!   CF_TURN_KEY_ID, CF_TURN_API_TOKEN  the TURN key (both set = TURN on)
//!   CF_TURN_TTL_S                      credential life, default 3600
//!   CF_TURN_MONTHLY_GB                 egress cap for the calendar month
//!                                      (UTC), default 800 (the free tier
//!                                      is 1000 GB)
//!   CF_ACCOUNT_ID, CF_ANALYTICS_TOKEN  read month-to-date egress from the
//!                                      GraphQL Analytics API (token needs
//!                                      "Account Analytics" read). Without
//!                                      them TURN stays OFF (fail closed),
//!                                      unless CF_TURN_MONTHLY_GB=0 says
//!                                      to run without the cap.
//!   CF_TURN_PER_DEVICE_PER_HOUR        requests per device per hour, 30
//!   CF_TURN_API_BASE, CF_GRAPHQL_URL   Cloudflare endpoints (tests)
//!
//! Cloudflare has no hard spending cap for TURN; this is it. Usage is read
//! at most every 10 minutes. If it can't be read, the last figure is used
//! for up to an hour, and after that credentials are refused.

use std::collections::HashMap;
use std::sync::Arc;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use axum::extract::{Query, State};
use axum::Json;
use serde::Deserialize;
use serde_json::{json, Value};
use tokio::sync::Mutex;

use crate::auth::AuthUser;
use crate::error::AppError;
use crate::state::AppState;

const DEFAULT_API: &str = "https://rtc.live.cloudflare.com";
const DEFAULT_GRAPHQL: &str = "https://api.cloudflare.com/client/v4/graphql";
const HTTP_TIMEOUT: Duration = Duration::from_secs(10);
/// The most node ids kept for the per-device limit (memory bound).
const MAX_TRACKED: usize = 10_000;

#[derive(Clone)]
pub struct TurnConfig {
    pub key_id: String,
    pub api_token: String,
    pub ttl_s: u64,
    pub monthly_gb: f64,
    pub account_id: Option<String>,
    pub analytics_token: Option<String>,
    pub per_device_per_hour: u32,
    pub api_base: String,
    pub graphql_url: String,
    /// How often usage is read (10 minutes), how long the last reading is
    /// trusted when reads fail (1 hour), and the wait after a failed read
    /// (1 minute). Tests shorten them.
    pub usage_every: Duration,
    pub usage_grace: Duration,
    pub usage_retry: Duration,
}

impl std::fmt::Debug for TurnConfig {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        // Tokens never show up in logs.
        f.debug_struct("TurnConfig")
            .field("ttl_s", &self.ttl_s)
            .field("monthly_gb", &self.monthly_gb)
            .finish_non_exhaustive()
    }
}

fn env(name: &str) -> Option<String> {
    std::env::var(name)
        .ok()
        .map(|v| v.trim().to_string())
        .filter(|v| !v.is_empty())
}

impl TurnConfig {
    /// `None` when TURN isn't configured (or can't be run safely).
    pub fn from_env() -> Option<TurnConfig> {
        let key_id = env("CF_TURN_KEY_ID")?;
        let api_token = env("CF_TURN_API_TOKEN")?;
        let account_id = env("CF_ACCOUNT_ID");
        let analytics_token = env("CF_ANALYTICS_TOKEN");
        let num = |n: &str, d: f64| env(n).and_then(|v| v.parse().ok()).unwrap_or(d);
        // Only an explicit CF_TURN_MONTHLY_GB=0 runs without the cap.
        let no_guard = num("CF_TURN_MONTHLY_GB", 800.0) <= 0.0;
        if (account_id.is_none() || analytics_token.is_none()) && !no_guard {
            tracing::warn!(
                "TURN is OFF: set CF_ACCOUNT_ID and CF_ANALYTICS_TOKEN so usage can be capped \
                 (or CF_TURN_MONTHLY_GB=0 to run without the cap)"
            );
            return None;
        }
        let cfg = TurnConfig {
            key_id,
            api_token,
            ttl_s: num("CF_TURN_TTL_S", 3600.0).max(60.0) as u64,
            monthly_gb: num("CF_TURN_MONTHLY_GB", 800.0),
            account_id: if no_guard { None } else { account_id },
            analytics_token: if no_guard { None } else { analytics_token },
            per_device_per_hour: num("CF_TURN_PER_DEVICE_PER_HOUR", 30.0) as u32,
            api_base: env("CF_TURN_API_BASE").unwrap_or_else(|| DEFAULT_API.into()),
            graphql_url: env("CF_GRAPHQL_URL").unwrap_or_else(|| DEFAULT_GRAPHQL.into()),
            usage_every: Duration::from_secs(600),
            usage_grace: Duration::from_secs(3600),
            usage_retry: Duration::from_secs(60),
        };
        tracing::info!(
            "TURN on: credentials live {} s, cap {} GB a month, {}",
            cfg.ttl_s,
            cfg.monthly_gb,
            if cfg.account_id.is_some() {
                "usage read from Cloudflare"
            } else {
                "NO usage cap"
            }
        );
        Some(cfg)
    }
}

/// A minted credential, when, and the TTL it was minted with (shorter than
/// the configured one when usage is near the cap).
struct Minted {
    at: Instant,
    ttl: Duration,
    ice_servers: Value,
}

/// Clears an in-flight flag on drop, so a cancelled request (client gone)
/// can't leave it set.
struct Flight<'a>(&'a std::sync::atomic::AtomicBool);

impl<'a> Flight<'a> {
    /// `None` if someone else is already in flight.
    fn start(flag: &'a std::sync::atomic::AtomicBool) -> Option<Self> {
        (!flag.swap(true, std::sync::atomic::Ordering::AcqRel)).then_some(Flight(flag))
    }
}

impl Drop for Flight<'_> {
    fn drop(&mut self) {
        self.0.store(false, std::sync::atomic::Ordering::Release);
    }
}

/// From this share of the monthly cap on, new credentials get a short life
/// (`NEAR_CAP_TTL_S`), so what is already out lapses soon after the cap.
const NEAR_CAP: f64 = 0.9;
const NEAR_CAP_TTL_S: u64 = 600;

#[derive(Default)]
struct Usage {
    gb: Option<f64>,
    read_at: Option<Instant>,
    tried_at: Option<Instant>,
}

pub struct Turn {
    cfg: TurnConfig,
    http: reqwest::Client,
    minted: Mutex<Option<Minted>>,
    usage: Mutex<Usage>,
    /// device key -> (window start, requests in it)
    seen: std::sync::Mutex<HashMap<String, (Instant, u32)>>,
    /// A refresh of usage is in flight (single-flight, no lock held over HTTP).
    reading: std::sync::atomic::AtomicBool,
    /// A mint is in flight.
    minting: std::sync::atomic::AtomicBool,
}

/// Why no credentials.
#[derive(Debug, PartialEq, Eq)]
pub enum Refusal {
    OverBudget,
    Unavailable,
}

impl Turn {
    pub fn new(cfg: TurnConfig) -> Arc<Turn> {
        Arc::new(Turn {
            cfg,
            http: reqwest::Client::builder()
                .timeout(HTTP_TIMEOUT)
                .build()
                .unwrap_or_default(),
            minted: Mutex::new(None),
            usage: Mutex::new(Usage::default()),
            seen: Default::default(),
            reading: Default::default(),
            minting: Default::default(),
        })
    }

    pub fn from_env() -> Option<Arc<Turn>> {
        TurnConfig::from_env().map(Turn::new)
    }

    /// One request from `user` (via device `node`) counts against two hourly
    /// limits: the device's (`node` is client-supplied, so only a sub-key)
    /// and the account's, 4 devices' worth, which varying `node` can't evade.
    fn allow(&self, user: &str, node: &str) -> bool {
        let now = Instant::now();
        let Ok(mut g) = self.seen.lock() else {
            return false;
        };
        let per_dev = self.cfg.per_device_per_hour;
        let user_ok = Self::count(&mut g, format!("u:{user}"), now) <= per_dev.saturating_mul(4);
        let dev_ok = Self::count(&mut g, format!("n:{user}/{node}"), now) <= per_dev;
        user_ok && dev_ok
    }

    /// Count a request for `key` in its hour window; the map stays bounded
    /// (expired entries first, then the oldest half).
    fn count(g: &mut HashMap<String, (Instant, u32)>, key: String, now: Instant) -> u32 {
        const HOUR: Duration = Duration::from_secs(3600);
        if g.len() >= MAX_TRACKED && !g.contains_key(&key) {
            g.retain(|_, (t, _)| now.duration_since(*t) < HOUR);
            if g.len() >= MAX_TRACKED {
                crate::limits::evict_oldest(g, |(t, _)| *t);
            }
        }
        let e = g.entry(key).or_insert((now, 0));
        if now.duration_since(e.0) >= HOUR {
            *e = (now, 0);
        }
        e.1 = e.1.saturating_add(1);
        e.1
    }

    /// Month-to-date TURN egress in GB, from Cloudflare's GraphQL analytics.
    async fn read_usage(&self) -> Result<f64, String> {
        let (Some(account), Some(token)) = (&self.cfg.account_id, &self.cfg.analytics_token) else {
            return Ok(0.0);
        };
        if !account.chars().all(|c| c.is_ascii_alphanumeric()) {
            return Err("bad CF_ACCOUNT_ID".into());
        }
        let (from, to) = month_to_date(SystemTime::now());
        // Dataset and field from Cloudflare's Realtime TURN analytics docs.
        // Values are inlined (no variable type names to get wrong).
        let query = format!(
            "query {{ viewer {{ accounts(filter: {{ accountTag: \"{account}\" }}) {{ \
             callsTurnUsageAdaptiveGroups(limit: 10000, \
             filter: {{ date_geq: \"{from}\", date_leq: \"{to}\" }}) {{ \
             sum {{ egressBytes }} }} }} }} }}"
        );
        let resp = self
            .http
            .post(&self.cfg.graphql_url)
            .bearer_auth(token)
            .json(&json!({ "query": query }))
            .send()
            .await
            .map_err(|e| format!("analytics request: {}", e.without_url()))?;
        if !resp.status().is_success() {
            return Err(format!("analytics HTTP {}", resp.status()));
        }
        let body: Value = resp
            .json()
            .await
            .map_err(|e| format!("analytics body: {e}"))?;
        if body["errors"].as_array().is_some_and(|e| !e.is_empty()) {
            return Err("analytics returned errors".into());
        }
        let groups = body["data"]["viewer"]["accounts"][0]["callsTurnUsageAdaptiveGroups"]
            .as_array()
            .ok_or("analytics: unexpected shape")?;
        let bytes: f64 = groups
            .iter()
            .filter_map(|g| g["sum"]["egressBytes"].as_f64())
            .sum();
        // Decimal GB (Cloudflare bills per GB): a bigger figure than GiB,
        // so the cap errs on the early side.
        Ok(bytes / 1e9)
    }

    /// Am I under budget? Reads usage when the last reading is old, without
    /// holding the lock while Cloudflare answers (one reader at a time; the
    /// others use the last figure). `Ok` is the share of the cap used (0 with
    /// no cap).
    pub async fn check_budget(&self) -> Result<f64, Refusal> {
        if self.cfg.account_id.is_none() {
            return Ok(0.0); // CF_TURN_MONTHLY_GB=0
        }
        let now = Instant::now();
        let refresh = {
            let u = self.usage.lock().await;
            let stale = u
                .read_at
                .is_none_or(|t| now.duration_since(t) >= self.cfg.usage_every);
            // After a failed read, don't hammer Cloudflare: wait a minute.
            let cooling = u
                .tried_at
                .is_some_and(|t| now.duration_since(t) < self.cfg.usage_retry);
            stale && !cooling
        };
        let flight = if refresh { Flight::start(&self.reading) } else { None };
        if flight.is_some() {
            let res = self.read_usage().await;
            let mut u = self.usage.lock().await;
            match res {
                Ok(gb) => {
                    u.gb = Some(gb);
                    u.read_at = Some(Instant::now());
                    u.tried_at = None;
                    tracing::info!(
                        "TURN usage {gb:.1} GB of {} GB this month",
                        self.cfg.monthly_gb
                    );
                }
                Err(e) => {
                    u.tried_at = Some(Instant::now());
                    tracing::warn!("TURN usage unreadable: {e}");
                }
            }
        }
        drop(flight);
        let u = self.usage.lock().await;
        match (u.gb, u.read_at) {
            (Some(gb), Some(at)) if now.duration_since(at) < self.cfg.usage_grace => {
                if gb >= self.cfg.monthly_gb {
                    tracing::warn!("TURN refused: {gb:.1} GB >= cap {} GB", self.cfg.monthly_gb);
                    Err(Refusal::OverBudget)
                } else {
                    Ok(gb / self.cfg.monthly_gb)
                }
            }
            _ => {
                tracing::warn!("TURN refused: usage unknown for over an hour");
                Err(Refusal::Unavailable)
            }
        }
    }

    /// Cloudflare's `iceServers` and seconds left on them. A fresh one is
    /// minted when the cached one has used a quarter of its life, so every
    /// answer has at least 3/4 of its TTL left. `used` is the share of the
    /// cap used: near it, new credentials live only `NEAR_CAP_TTL_S`. No lock
    /// is held while Cloudflare answers; if another request is already
    /// minting, a still-valid cached credential is handed out meanwhile.
    pub async fn credentials(&self, used: f64) -> Result<(Value, u64), Refusal> {
        let cached = |m: &Option<Minted>, fresh_only: bool| {
            m.as_ref().and_then(|c| {
                let age = c.at.elapsed();
                let ok = if fresh_only { age < c.ttl / 4 } else { age < c.ttl };
                ok.then(|| (c.ice_servers.clone(), (c.ttl - age).as_secs()))
            })
        };
        if let Some(hit) = cached(&*self.minted.lock().await, true) {
            return Ok(hit);
        }
        let Some(flight) = Flight::start(&self.minting) else {
            // Someone else is minting: reuse the old one if it is still good.
            return cached(&*self.minted.lock().await, false).ok_or(Refusal::Unavailable);
        };
        let res = self.mint(used).await;
        drop(flight);
        let (ice, ttl_s) = res?;
        *self.minted.lock().await = Some(Minted {
            at: Instant::now(),
            ttl: Duration::from_secs(ttl_s),
            ice_servers: ice.clone(),
        });
        Ok((ice, ttl_s))
    }

    async fn mint(&self, used: f64) -> Result<(Value, u64), Refusal> {
        let ttl_s = if used >= NEAR_CAP {
            self.cfg.ttl_s.min(NEAR_CAP_TTL_S)
        } else {
            self.cfg.ttl_s
        };
        let url = format!(
            "{}/v1/turn/keys/{}/credentials/generate-ice-servers",
            self.cfg.api_base.trim_end_matches('/'),
            self.cfg.key_id
        );
        let resp = self
            .http
            .post(&url)
            .bearer_auth(&self.cfg.api_token)
            .json(&json!({ "ttl": ttl_s }))
            .send()
            .await
            .map_err(|e| {
                tracing::warn!("TURN mint failed: {}", e.without_url());
                Refusal::Unavailable
            })?;
        if !resp.status().is_success() {
            tracing::warn!("TURN mint failed: HTTP {}", resp.status());
            return Err(Refusal::Unavailable);
        }
        let body: Value = resp.json().await.map_err(|_| Refusal::Unavailable)?;
        let ice = body["iceServers"].clone();
        if !ice.is_array() {
            tracing::warn!("TURN mint failed: no iceServers in the answer");
            return Err(Refusal::Unavailable);
        }
        Ok((ice, ttl_s))
    }
}

/// `("2026-12-01", "2026-12-16")`: the first day of this month (UTC) and today.
fn month_to_date(now: SystemTime) -> (String, String) {
    let days = now
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs() / 86400)
        .unwrap_or(0) as i64;
    // Days since 1970-01-01 to a civil date (Howard Hinnant's algorithm).
    let z = days + 719_468;
    let era = z.div_euclid(146_097);
    let doe = z.rem_euclid(146_097);
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let y = yoe + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = doy - (153 * mp + 2) / 5 + 1;
    let m = if mp < 10 { mp + 3 } else { mp - 9 };
    let y = if m <= 2 { y + 1 } else { y };
    (format!("{y:04}-{m:02}-01"), format!("{y:04}-{m:02}-{d:02}"))
}

#[derive(Deserialize)]
pub struct CredQuery {
    pub node_id: Option<String>,
}

pub async fn credentials(
    State(s): State<AppState>,
    user: AuthUser,
    Query(q): Query<CredQuery>,
) -> Result<Json<Value>, AppError> {
    let Some(turn) = s.turn.as_ref() else {
        return Err(AppError::NotFound("turn not configured".into()));
    };
    let node = q.node_id.unwrap_or_default();
    let node: String = node.chars().take(64).collect();
    if !turn.allow(&user.user_id, &node) {
        return Err(AppError::RateLimited(
            Duration::from_secs(60),
            "too many turn credential requests".into(),
        ));
    }
    let refused = |r: Refusal| match r {
        Refusal::OverBudget => AppError::Unavailable("turn budget reached".into()),
        Refusal::Unavailable => AppError::Unavailable("turn unavailable".into()),
    };
    let used = turn.check_budget().await.map_err(refused)?;
    let (ice, ttl) = turn.credentials(used).await.map_err(refused)?;
    Ok(Json(json!({ "iceServers": ice, "ttl": ttl })))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn month_to_date_dates() {
        let at = |secs| UNIX_EPOCH + Duration::from_secs(secs);
        // 2026-12-16 12:00 UTC
        assert_eq!(
            month_to_date(at(1_797_422_400)),
            ("2026-12-01".into(), "2026-12-16".into())
        );
        // 2024-02-29 00:00 UTC (leap day)
        assert_eq!(
            month_to_date(at(1_709_164_800)),
            ("2024-02-01".into(), "2024-02-29".into())
        );
        assert_eq!(
            month_to_date(at(0)),
            ("1970-01-01".into(), "1970-01-01".into())
        );
    }

    fn test_turn(per_dev: u32) -> Arc<Turn> {
        Turn::new(TurnConfig {
            key_id: "k".into(),
            api_token: "t".into(),
            ttl_s: 3600,
            monthly_gb: 800.0,
            account_id: None,
            analytics_token: None,
            per_device_per_hour: per_dev,
            api_base: "http://127.0.0.1:1".into(),
            graphql_url: "http://127.0.0.1:1".into(),
            usage_every: Duration::ZERO,
            usage_grace: Duration::ZERO,
            usage_retry: Duration::ZERO,
        })
    }

    #[test]
    fn varying_node_id_cannot_evade_the_account_limit() {
        let t = test_turn(3);
        // Account limit is 4 x 3 = 12 however many node ids are used.
        let ok = (0..30).filter(|i| t.allow("ann", &format!("n{i}"))).count();
        assert_eq!(ok, 12);
        assert!(t.allow("bob", "n0"), "other accounts are not affected");
    }

    #[test]
    fn a_device_has_its_own_smaller_limit() {
        let t = test_turn(3);
        assert!((0..3).all(|_| t.allow("ann", "a")));
        assert!(!t.allow("ann", "a"));
        assert!(t.allow("ann", "b"));
    }

    #[test]
    fn the_seen_map_stays_bounded() {
        let mut g = HashMap::new();
        let now = Instant::now();
        for i in 0..(MAX_TRACKED * 2) {
            Turn::count(&mut g, format!("k{i}"), now + Duration::from_millis(i as u64));
        }
        assert!(g.len() <= MAX_TRACKED, "{}", g.len());
    }

    #[test]
    fn config_debug_hides_tokens() {
        let c = TurnConfig {
            key_id: "kid".into(),
            api_token: "SECRET-TOKEN".into(),
            ttl_s: 3600,
            monthly_gb: 800.0,
            account_id: Some("acct".into()),
            analytics_token: Some("SECRET-ANALYTICS".into()),
            per_device_per_hour: 30,
            api_base: "x".into(),
            graphql_url: "y".into(),
            usage_every: Duration::ZERO,
            usage_grace: Duration::ZERO,
            usage_retry: Duration::ZERO,
        };
        let s = format!("{c:?}");
        assert!(!s.contains("SECRET"), "{s}");
    }

    /// The only test that touches these variables (the environment is
    /// process-wide).
    #[test]
    fn without_analytics_turn_is_off_unless_the_cap_is_explicitly_zero() {
        let clear = || {
            for v in [
                "CF_TURN_KEY_ID",
                "CF_TURN_API_TOKEN",
                "CF_ACCOUNT_ID",
                "CF_ANALYTICS_TOKEN",
                "CF_TURN_MONTHLY_GB",
            ] {
                std::env::remove_var(v);
            }
        };
        clear();
        assert!(TurnConfig::from_env().is_none(), "nothing set");
        std::env::set_var("CF_TURN_KEY_ID", "k");
        std::env::set_var("CF_TURN_API_TOKEN", "t");
        assert!(
            TurnConfig::from_env().is_none(),
            "no analytics: fail closed"
        );
        std::env::set_var("CF_TURN_MONTHLY_GB", "800");
        assert!(
            TurnConfig::from_env().is_none(),
            "a cap needs a way to read usage"
        );
        std::env::set_var("CF_TURN_MONTHLY_GB", "0");
        let c = TurnConfig::from_env().expect("explicit no cap");
        assert!(c.account_id.is_none());
        clear();
        std::env::set_var("CF_TURN_KEY_ID", "k");
        std::env::set_var("CF_TURN_API_TOKEN", "t");
        std::env::set_var("CF_ACCOUNT_ID", "a");
        std::env::set_var("CF_ANALYTICS_TOKEN", "x");
        let c = TurnConfig::from_env().expect("fully configured");
        assert_eq!((c.ttl_s, c.monthly_gb), (3600, 800.0));
        clear();
    }
}
