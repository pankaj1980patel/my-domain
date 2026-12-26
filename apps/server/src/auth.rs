// Authentication: Argon2id password hashing, the `AuthUser` extractor that
// guards device endpoints, and the /auth/* handlers. Tokens and sessions
// (issuing, checking, signing out) are in `session.rs`.

use std::net::SocketAddr;
use std::time::Instant;

use argon2::password_hash::{PasswordHash, PasswordHasher, PasswordVerifier, SaltString};
use argon2::Argon2;
use axum::{
    async_trait,
    extract::{ConnectInfo, FromRequestParts, State},
    http::{header::AUTHORIZATION, request::Parts, HeaderMap, StatusCode},
    Json,
};
use mongodb::bson::{doc, oid::ObjectId};
use rand_core::OsRng;
use serde::{Deserialize, Serialize};

use crate::error::AppError;
use crate::models::User;
use crate::signup::{invite_hash, Mode};
use crate::state::AppState;

pub use crate::session::AuthUser;

/// Wrong passwords allowed per (client address, username) in `GUESS_WINDOW`
/// (login, verify and password change together).
const GUESSES_PER_PAIR: u32 = 10;
/// Wrong passwords allowed per username from all addresses together. Looser
/// than the pair limit so a stranger can't lock the owner out with 10 tries,
/// but still caps a distributed guesser.
const GUESSES_PER_USER: u32 = 60;
/// Wrong passwords allowed per client address across all usernames (spraying).
const GUESSES_PER_IP: u32 = 40;
const GUESS_WINDOW: std::time::Duration = std::time::Duration::from_secs(5 * 60);
/// Most entries tracked per map (idle ones are dropped first, then the oldest half).
const MAX_TRACKED: usize = 50_000;
/// Password checks / hashes running at once (each Argon2id needs ~19 MiB).
const HASH_PERMITS: usize = 3;
/// How long a request waits for a free permit before a quick 503.
const HASH_WAIT: std::time::Duration = std::time::Duration::from_secs(2);
/// Longest username / password looked at (Argon2 over megabytes is a CPU sink).
const MAX_USERNAME: usize = 64;
const MAX_PASSWORD: usize = 256;
/// Shortest password accepted for a new account or a new password.
const MIN_PASSWORD: usize = 6;

/// A fixed-window counter per key that drops expired entries when full,
/// then the oldest half (never everything at once).
#[derive(Default)]
struct Counter {
    map: std::collections::HashMap<String, (Instant, u32)>,
}

impl Counter {
    /// `Some(wait)` when `key` has used up `limit` in its window.
    fn blocked(&self, key: &str, limit: u32, now: Instant) -> Option<std::time::Duration> {
        match self.map.get(key) {
            Some((since, n)) if *n >= limit => {
                let end = *since + GUESS_WINDOW;
                (end > now).then(|| end - now)
            }
            _ => None,
        }
    }

    fn add(&mut self, key: &str, now: Instant) {
        if self.map.len() >= MAX_TRACKED {
            self.map
                .retain(|_, (since, _)| now.saturating_duration_since(*since) < GUESS_WINDOW);
            if self.map.len() >= MAX_TRACKED {
                crate::limits::evict_oldest(&mut self.map, |(since, _)| *since);
            }
        }
        let e = self.map.entry(key.to_string()).or_insert((now, 0));
        if now.saturating_duration_since(e.0) >= GUESS_WINDOW {
            *e = (now, 0);
        }
        e.1 += 1;
    }
}

/// Wrong-password counts: per (address, username), per username, per address.
#[derive(Default)]
pub(crate) struct Guesses {
    pair: Counter,
    user: Counter,
    ip: Counter,
}

impl Guesses {
    fn pair_key(ip: &str, user: &str) -> String {
        format!("{ip}|{user}")
    }

    /// `Ok` if `user` may try a password from `ip` now, else how long to wait.
    pub(crate) fn allowed(
        &self,
        ip: &str,
        user: &str,
        now: Instant,
    ) -> Result<(), std::time::Duration> {
        [
            self.pair
                .blocked(&Self::pair_key(ip, user), GUESSES_PER_PAIR, now),
            self.user.blocked(user, GUESSES_PER_USER, now),
            self.ip.blocked(ip, GUESSES_PER_IP, now),
        ]
        .into_iter()
        .flatten()
        .max()
        .map_or(Ok(()), Err)
    }

    /// Count a wrong password.
    pub(crate) fn failed(&mut self, ip: &str, user: &str, now: Instant) {
        self.pair.add(&Self::pair_key(ip, user), now);
        self.user.add(user, now);
        self.ip.add(ip, now);
    }
}

/// Everything in front of Argon2: guess limits, a per-address request rate,
/// and a cap on how many hashes run at once.
pub(crate) struct Guard {
    guesses: std::sync::Mutex<Guesses>,
    rate: std::sync::Mutex<crate::limits::Buckets<String>>,
    permits: std::sync::Arc<tokio::sync::Semaphore>,
}

impl Guard {
    pub(crate) fn new(per_min: f64, burst: f64, permits: usize) -> Self {
        Guard {
            guesses: Default::default(),
            rate: std::sync::Mutex::new(crate::limits::Buckets::per_minute(
                per_min,
                burst,
                MAX_TRACKED,
            )),
            permits: std::sync::Arc::new(tokio::sync::Semaphore::new(permits)),
        }
    }

    /// Per-address request rate for the password endpoints, before any work.
    pub(crate) fn admit(&self, ip: &str, now: Instant) -> Result<(), AppError> {
        self.rate
            .lock()
            .unwrap()
            .try_take(&ip.to_string(), now)
            .map_err(|wait| AppError::RateLimited(wait, "too many tries, slow down".into()))
    }

    /// A permit to run one Argon2 job; a quick 503 when none frees up.
    pub(crate) async fn permit(&self) -> Result<tokio::sync::OwnedSemaphorePermit, AppError> {
        match tokio::time::timeout(HASH_WAIT, self.permits.clone().acquire_owned()).await {
            Ok(Ok(p)) => Ok(p),
            _ => Err(AppError::Unavailable(
                "the server is busy, try again in a moment".into(),
            )),
        }
    }
}

fn guard() -> &'static Guard {
    static G: std::sync::OnceLock<Guard> = std::sync::OnceLock::new();
    G.get_or_init(|| {
        let per_min = crate::limits::env_or("AUTH_PER_MIN_PER_CLIENT", 20.0_f64);
        Guard::new(per_min, 10.0, HASH_PERMITS)
    })
}

/// "too many tries, try again in N minutes" with the real wait as `Retry-After`.
fn locked_out(wait: std::time::Duration) -> AppError {
    let mins = wait.as_secs().div_ceil(60).max(1);
    let unit = if mins == 1 { "minute" } else { "minutes" };
    AppError::RateLimited(wait, format!("too many tries, try again in {mins} {unit}"))
}

/// The caller's address as a limiter key (Caddy's `X-Forwarded-For` only
/// when the peer is loopback).
fn ip_key(peer: SocketAddr, headers: &HeaderMap) -> String {
    crate::limits::client_key(crate::devices::client_ip(peer, headers))
}

/// Check `pw` against `user`'s stored hash, limited per address and username,
/// with the Argon2 work off the async workers and at most `HASH_PERMITS` at
/// once. A missing user costs the same work.
async fn check_password(
    ip: &str,
    username: &str,
    pw: &str,
    hash: Option<String>,
) -> Result<(), AppError> {
    check_with(guard(), ip, username, pw, hash).await
}

async fn check_with(
    g: &Guard,
    ip: &str,
    username: &str,
    pw: &str,
    hash: Option<String>,
) -> Result<(), AppError> {
    let now = Instant::now();
    g.guesses
        .lock()
        .unwrap()
        .allowed(ip, username, now)
        .map_err(locked_out)?;
    let permit = g.permit().await?;
    let pw = pw.to_string();
    let ok = tokio::task::spawn_blocking(move || {
        let _permit = permit;
        match hash {
            Some(h) => verify_password(&pw, &h),
            None => {
                // Same cost as a real check, so timing doesn't say who exists.
                let _ = hash_password(&pw);
                false
            }
        }
    })
    .await
    .unwrap_or(false);
    if ok {
        Ok(())
    } else {
        g.guesses.lock().unwrap().failed(ip, username, now);
        Err(AppError::Unauthorized)
    }
}

fn too_long(username: &str, pw: &str) -> bool {
    username.len() > MAX_USERNAME || pw.len() > MAX_PASSWORD
}

fn hash_password(pw: &str) -> Result<String, AppError> {
    let salt = SaltString::generate(&mut OsRng);
    Argon2::default()
        .hash_password(pw.as_bytes(), &salt)
        .map(|h| h.to_string())
        .map_err(|e| AppError::Internal(e.to_string()))
}

/// `hash_password` off the async workers, under the same permit cap.
async fn hash_password_blocking(pw: &str) -> Result<String, AppError> {
    let permit = guard().permit().await?;
    let pw = pw.to_string();
    tokio::task::spawn_blocking(move || {
        let _permit = permit;
        hash_password(&pw)
    })
    .await
    .map_err(|e| AppError::Internal(e.to_string()))?
}

fn verify_password(pw: &str, hash: &str) -> bool {
    PasswordHash::new(hash)
        .map(|parsed| {
            Argon2::default()
                .verify_password(pw.as_bytes(), &parsed)
                .is_ok()
        })
        .unwrap_or(false)
}

/// The bearer token in `headers`, if any.
pub fn bearer(headers: &HeaderMap) -> Option<&str> {
    headers
        .get(AUTHORIZATION)
        .and_then(|h| h.to_str().ok())
        .and_then(|h| h.strip_prefix("Bearer "))
}

#[async_trait]
impl FromRequestParts<AppState> for AuthUser {
    type Rejection = AppError;

    async fn from_request_parts(
        parts: &mut Parts,
        state: &AppState,
    ) -> Result<Self, Self::Rejection> {
        let token = bearer(&parts.headers).ok_or(AppError::Unauthorized)?;
        state.sessions.verify(token).await
    }
}

/// Issue a token (for tests that need a valid session without MongoDB; the
/// test stores take any account at version 0).
#[cfg(test)]
pub fn issue_token(secret: &str, user_id: &str, username: &str) -> Option<String> {
    crate::session::make_token(secret, user_id, username, 0).ok()
}

#[derive(Deserialize)]
pub struct AuthReq {
    pub username: String,
    pub password: String,
    /// Needed when `REGISTRATION=invite`; ignored otherwise.
    #[serde(default)]
    pub invite: Option<String>,
}

#[derive(Serialize)]
pub struct TokenResp {
    pub token: String,
    pub username: String,
}

pub async fn register(
    State(s): State<AppState>,
    ConnectInfo(peer): ConnectInfo<SocketAddr>,
    headers: HeaderMap,
    Json(req): Json<AuthReq>,
) -> Result<Json<TokenResp>, AppError> {
    // Per address (the one Caddy saw), before anything costly.
    let client = crate::limits::client_key(crate::devices::client_ip(peer, &headers));
    let now = Instant::now();
    s.signup.admit(&client, now)?;
    let username = req.username.trim().to_lowercase();
    if username.is_empty()
        || req.password.len() < MIN_PASSWORD
        || too_long(&username, &req.password)
    {
        return Err(AppError::BadRequest(
            "username required (at most 64 characters) and password must be 6-256 characters"
                .into(),
        ));
    }
    // An invite is used up first and given back if the sign-up fails.
    let invite = match s.signup.mode() {
        Mode::Invite => {
            let code = req
                .invite
                .as_deref()
                .filter(|c| !c.trim().is_empty() && c.len() <= 64);
            let Some(code) = code else {
                s.signup.bad_invite();
                return Err(AppError::Forbidden(
                    "an invite code is needed to sign up here".into(),
                ));
            };
            let code = code.to_string();
            let hash = tokio::task::spawn_blocking(move || invite_hash(&code))
                .await
                .map_err(|e| AppError::Internal(e.to_string()))??;
            if !s.sessions.store().take_invite(&hash).await? {
                s.signup.bad_invite();
                return Err(AppError::Forbidden("this invite code is not valid".into()));
            }
            Some(hash)
        }
        _ => None,
    };
    let made = create_user(&s, &username, &req.password).await;
    let uid = match made {
        Ok(uid) => uid,
        Err(e) => {
            if let Some(h) = invite {
                let _ = s.sessions.store().return_invite(&h).await;
            }
            return Err(e);
        }
    };
    s.signup.created(&client, now);
    let token = s.sessions.issue_at(&uid, &username, 0)?;
    Ok(Json(TokenResp { token, username }))
}

/// Insert a new account; its id.
async fn create_user(s: &AppState, username: &str, password: &str) -> Result<String, AppError> {
    let users = s.db.collection::<User>(crate::models::USERS_COLL);
    if users
        .find_one(doc! { "username": username })
        .await?
        .is_some()
    {
        return Err(AppError::Conflict("username already taken".into()));
    }
    let password_hash = hash_password_blocking(password).await?;
    let res = users
        .insert_one(User {
            id: None,
            username: username.to_string(),
            password_hash,
            token_ver: 0,
            revoked: Vec::new(),
        })
        .await?;
    res.inserted_id
        .as_object_id()
        .map(|o| o.to_hex())
        .ok_or(AppError::Internal("no inserted id".into()))
}

pub async fn login(
    State(s): State<AppState>,
    ConnectInfo(peer): ConnectInfo<SocketAddr>,
    headers: HeaderMap,
    Json(req): Json<AuthReq>,
) -> Result<Json<TokenResp>, AppError> {
    let ip = ip_key(peer, &headers);
    guard().admit(&ip, Instant::now())?;
    let username = req.username.trim().to_lowercase();
    if too_long(&username, &req.password) {
        return Err(AppError::Unauthorized);
    }
    let users = s.db.collection::<User>(crate::models::USERS_COLL);
    let found = users.find_one(doc! { "username": &username }).await?;
    check_password(
        &ip,
        &username,
        &req.password,
        found.as_ref().map(|u| u.password_hash.clone()),
    )
    .await?;
    let user = found.ok_or(AppError::Unauthorized)?;
    let uid = user
        .id
        .map(|o| o.to_hex())
        .ok_or(AppError::Internal("no id".into()))?;
    let token = s.sessions.issue_at(&uid, &username, user.token_ver)?;
    Ok(Json(TokenResp { token, username }))
}

/// Confirm a password without issuing a token (used to gate settings changes).
pub async fn verify(
    State(s): State<AppState>,
    ConnectInfo(peer): ConnectInfo<SocketAddr>,
    headers: HeaderMap,
    Json(req): Json<AuthReq>,
) -> Result<StatusCode, AppError> {
    let ip = ip_key(peer, &headers);
    guard().admit(&ip, Instant::now())?;
    let username = req.username.trim().to_lowercase();
    if too_long(&username, &req.password) {
        return Err(AppError::Unauthorized);
    }
    let users = s.db.collection::<User>(crate::models::USERS_COLL);
    let found = users.find_one(doc! { "username": &username }).await?;
    check_password(
        &ip,
        &username,
        &req.password,
        found.map(|u| u.password_hash),
    )
    .await?;
    Ok(StatusCode::OK)
}

/// `POST /auth/logout`: sign out the session this token belongs to (a token
/// from before session ids signs out every session of the account).
pub async fn logout(State(s): State<AppState>, user: AuthUser) -> Result<StatusCode, AppError> {
    // Looked up first: signing out drops the session from the list.
    let node = s.sessions.device_to_forget(&user.user_id, &user.sid).await;
    let all = s.sessions.logout(&user).await?;
    s.relay
        .sign_out(&user.user_id, (!all).then_some(user.sid.as_str()));
    forget_signed_out(&s, &user.user_id, all, node.as_deref()).await;
    Ok(StatusCode::NO_CONTENT)
}

/// `POST /auth/logout_all`: sign out every session of the account, this
/// one included.
pub async fn logout_all(State(s): State<AppState>, user: AuthUser) -> Result<StatusCode, AppError> {
    s.sessions.logout_all(&user.user_id).await?;
    s.relay.sign_out(&user.user_id, None);
    crate::devices::forget_all(&s, &user.user_id, None).await;
    Ok(StatusCode::NO_CONTENT)
}

/// A signed-out device is no longer listed or pushed to (`all`: every
/// session went, so every device does).
async fn forget_signed_out(s: &AppState, user_id: &str, all: bool, node: Option<&str>) {
    if all {
        crate::devices::forget_all(s, user_id, None).await;
    } else if let Some(node) = node {
        crate::devices::forget(s, user_id, node).await;
    }
}

/// `GET /auth/sessions`: the account's signed-in sessions (this one first,
/// marked `current`), each with the device that registered with it.
pub async fn sessions(
    State(s): State<AppState>,
    user: AuthUser,
) -> Result<Json<Vec<crate::session::SessionOut>>, AppError> {
    s.sessions.list(&user).await.map(Json)
}

#[derive(Deserialize)]
pub struct RevokeReq {
    pub id: String,
}

/// `POST /auth/sessions/revoke {"id"}`: sign out one of the account's
/// sessions (its relay socket is closed). 404 if the account has no such
/// session. `signed_out_all`: the account's revoked list was full, so every
/// session (this one too) was signed out instead.
pub async fn revoke_session(
    State(s): State<AppState>,
    user: AuthUser,
    Json(req): Json<RevokeReq>,
) -> Result<Json<serde_json::Value>, AppError> {
    if req.id.is_empty() || req.id.len() > 64 {
        return Err(AppError::BadRequest("id must be a session id".into()));
    }
    let node = s.sessions.device_to_forget(&user.user_id, &req.id).await;
    let all = s
        .sessions
        .revoke_session(&user, &req.id)
        .await?
        .ok_or_else(|| AppError::NotFound("no such session".into()))?;
    s.relay
        .sign_out(&user.user_id, (!all).then_some(req.id.as_str()));
    forget_signed_out(&s, &user.user_id, all, node.as_deref()).await;
    Ok(Json(serde_json::json!({ "signed_out_all": all })))
}

#[derive(Deserialize)]
pub struct PasswordReq {
    pub password: String,
    pub new_password: String,
}

/// `POST /auth/password` (signed in) `{"password", "new_password"}`: change
/// the password. Every session is signed out; the caller gets a new token.
/// A wrong current password is 403 (401 means this session is signed out).
pub async fn change_password(
    State(s): State<AppState>,
    user: AuthUser,
    ConnectInfo(peer): ConnectInfo<SocketAddr>,
    headers: HeaderMap,
    Json(req): Json<PasswordReq>,
) -> Result<Json<TokenResp>, AppError> {
    let ip = ip_key(peer, &headers);
    guard().admit(&ip, Instant::now())?;
    if req.new_password.len() < MIN_PASSWORD || too_long(&user.username, &req.new_password) {
        return Err(AppError::BadRequest(
            "new_password must be 6-256 characters".into(),
        ));
    }
    let wrong = || AppError::Forbidden("current password is incorrect".into());
    if too_long(&user.username, &req.password) {
        return Err(wrong());
    }
    let oid = ObjectId::parse_str(&user.user_id).map_err(|_| AppError::Unauthorized)?;
    let users = s.db.collection::<User>(crate::models::USERS_COLL);
    let found = users.find_one(doc! { "_id": oid }).await?;
    check_password(
        &ip,
        &user.username,
        &req.password,
        found.map(|u| u.password_hash),
    )
    .await
    .map_err(|e| match e {
        AppError::Unauthorized => wrong(),
        e => e,
    })?;
    let password_hash = hash_password_blocking(&req.new_password).await?;
    // The caller stays listed; the update below empties the session list.
    let mine = s.sessions.node_of(&user.user_id, &user.sid).await;
    users
        .update_one(
            doc! { "_id": oid },
            doc! {
                "$set": { "password_hash": password_hash, "revoked": [], "sessions": [] },
                "$inc": { "token_ver": 1_i64 },
            },
        )
        .await?;
    s.sessions.forget(&user.user_id);
    s.relay.sign_out(&user.user_id, None);
    crate::devices::forget_all(&s, &user.user_id, mine.as_deref()).await;
    let token = s.sessions.issue(&user.user_id, &user.username).await?;
    Ok(Json(TokenResp {
        token,
        username: user.username,
    }))
}

#[cfg(test)]
mod guess_tests {
    use super::*;
    use std::time::{Duration, Instant};

    #[test]
    fn wrong_passwords_are_limited_per_address_and_username_and_the_limit_lifts() {
        let mut g = Guesses::default();
        let t0 = Instant::now();
        for _ in 0..GUESSES_PER_PAIR {
            assert!(g.allowed("1.1.1.1", "ann", t0).is_ok());
            g.failed("1.1.1.1", "ann", t0);
        }
        let wait = g.allowed("1.1.1.1", "ann", t0).unwrap_err();
        assert_eq!(wait, GUESS_WINDOW, "the real wait, not a minute");
        assert!(g.allowed("1.1.1.1", "bob", t0).is_ok());
        assert!(
            g.allowed("2.2.2.2", "ann", t0).is_ok(),
            "a stranger's tries must not lock the owner out"
        );
        assert!(g
            .allowed("1.1.1.1", "ann", t0 + GUESS_WINDOW + Duration::from_secs(1))
            .is_ok());
    }

    #[test]
    fn spraying_usernames_from_one_address_is_stopped_per_address() {
        let mut g = Guesses::default();
        let t0 = Instant::now();
        for i in 0..GUESSES_PER_IP {
            g.failed("9.9.9.9", &format!("u{i}"), t0);
        }
        assert!(g.allowed("9.9.9.9", "fresh", t0).is_err());
        assert!(g.allowed("8.8.8.8", "fresh", t0).is_ok());
    }

    #[test]
    fn a_distributed_guesser_hits_the_per_username_cap() {
        let mut g = Guesses::default();
        let t0 = Instant::now();
        for i in 0..GUESSES_PER_USER {
            g.failed(&format!("10.0.0.{i}"), "ann", t0);
        }
        assert!(g.allowed("10.9.9.9", "ann", t0).is_err());
    }

    #[test]
    fn a_full_map_evicts_expired_then_oldest_not_everything() {
        let mut c = Counter::default();
        let t0 = Instant::now();
        for i in 0..MAX_TRACKED {
            c.add(&format!("k{i}"), t0 + Duration::from_millis(i as u64));
        }
        let live = t0 + Duration::from_secs(10);
        for _ in 0..GUESSES_PER_PAIR {
            c.add("victim", live);
        }
        // Still full of live entries: another key must not wipe the victim.
        c.add("spray", live);
        assert!(c.blocked("victim", GUESSES_PER_PAIR, live).is_some());
        assert!(c.map.len() < MAX_TRACKED);
    }

    #[test]
    fn lockout_message_names_the_real_wait_and_retry_after() {
        use axum::response::IntoResponse;
        let r = locked_out(Duration::from_secs(290)).into_response();
        assert_eq!(r.status(), StatusCode::TOO_MANY_REQUESTS);
        assert_eq!(r.headers()["retry-after"], "290");
        assert!(format!("{:?}", locked_out(GUESS_WINDOW)).contains("5 minutes"));
        assert!(format!("{:?}", locked_out(Duration::from_secs(20))).contains("1 minute"));
        // Clients match on "too many tries".
        assert!(format!("{:?}", locked_out(GUESS_WINDOW)).contains("too many tries"));
    }

    #[test]
    fn requests_per_address_are_rate_limited_before_hashing() {
        let g = Guard::new(20.0, 3.0, 2);
        let t0 = Instant::now();
        for _ in 0..3 {
            assert!(g.admit("1.1.1.1", t0).is_ok());
        }
        assert!(matches!(
            g.admit("1.1.1.1", t0),
            Err(AppError::RateLimited(..))
        ));
        assert!(g.admit("2.2.2.2", t0).is_ok());
    }

    #[tokio::test]
    async fn hashing_is_capped_and_saturation_answers_503_quickly() {
        let g = Guard::new(20.0, 3.0, 1);
        let held = g.permit().await.unwrap();
        let t = Instant::now();
        let r = check_with(&g, "1.1.1.1", "ann", "pw", None).await;
        assert!(matches!(r, Err(AppError::Unavailable(_))));
        assert!(t.elapsed() < HASH_WAIT + Duration::from_secs(1));
        drop(held);
        let r = check_with(&g, "1.1.1.1", "ann", "pw", None).await;
        assert!(matches!(r, Err(AppError::Unauthorized)));
    }

    #[test]
    fn overlong_credentials_are_refused_before_hashing() {
        assert!(too_long(&"u".repeat(65), "secret"));
        assert!(too_long("ann", &"p".repeat(257)));
        assert!(!too_long("ann", "secret"));
    }
}
