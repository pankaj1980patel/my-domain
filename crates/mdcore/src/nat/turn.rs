//! A minimal TURN client (RFC 8656) over UDP with long-term credentials, for
//! the WebRTC rung's relayed candidate (Cloudflare's TURN service).
//!
//! Sans-IO: [`TurnClient`] takes datagrams and clock ticks and hands back
//! datagrams to send; the owner's socket loop does the I/O. [`allocate`]
//! runs the first handshake on a blocking socket.
//!
//! What it does: Allocate (401 -> realm + nonce -> authenticated retry),
//! Refresh before the lifetime ends, CreatePermission per peer IP (renewed
//! before the 5 minute expiry), Send and Data indications for the traffic,
//! a retry on 438 Stale Nonce, retransmission, and a Refresh with lifetime 0
//! on close. No channels (ChannelBind): indications cost 36 bytes a packet
//! against 4, which is small next to 1200 byte media packets.

use std::collections::{HashMap, VecDeque};
use std::net::{IpAddr, SocketAddr, UdpSocket};
use std::time::{Duration, Instant};

use rand_core::{OsRng, RngCore};

use super::stunmsg::{self as m, Builder, Parsed};

/// One TURN server and the credentials for it.
#[derive(Clone)]
pub struct TurnConfig {
    pub server: SocketAddr,
    pub username: String,
    pub password: String,
}

impl std::fmt::Debug for TurnConfig {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        // Never print the credentials.
        f.debug_struct("TurnConfig")
            .field("server", &self.server)
            .finish_non_exhaustive()
    }
}

/// A relay credential as the server hands it out (one entry of Cloudflare's
/// `iceServers`): the URLs it is good for, and the user name and password.
#[derive(Clone, PartialEq, Eq, serde::Deserialize)]
pub struct TurnCredentials {
    pub urls: Vec<String>,
    pub username: String,
    pub credential: String,
}

impl std::fmt::Debug for TurnCredentials {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("TurnCredentials")
            .field("urls", &self.urls)
            .finish_non_exhaustive()
    }
}

impl TurnCredentials {
    /// The first `turn:` URL over UDP (see [`TurnCredentials::udp_configs`]).
    pub fn udp_config(&self) -> Option<TurnConfig> {
        self.udp_configs().into_iter().next()
    }

    /// Every `turn:` URL over UDP, in the order given (Cloudflare lists
    /// 3478 before 443), resolved to IPv4 addresses (the relay is IPv4).
    /// UDP is the only transport the WebRTC rung uses.
    pub fn udp_configs(&self) -> Vec<TurnConfig> {
        use std::net::ToSocketAddrs;
        let mut out: Vec<TurnConfig> = Vec::new();
        for u in &self.urls {
            let Some(rest) = u.strip_prefix("turn:") else {
                continue;
            };
            let (hostport, query) = rest.split_once('?').unwrap_or((rest, ""));
            if query.contains("transport=") && !query.contains("transport=udp") {
                continue;
            }
            let hostport = if hostport.contains(':') {
                hostport.to_string()
            } else {
                format!("{hostport}:3478")
            };
            let server = hostport
                .to_socket_addrs()
                .ok()
                .and_then(|mut it| it.find(|a| a.is_ipv4()));
            if let Some(server) = server {
                if !out.iter().any(|c| c.server == server) {
                    out.push(TurnConfig {
                        server,
                        username: self.username.clone(),
                        password: self.credential.clone(),
                    });
                }
            }
        }
        out
    }
}

/// Permissions last 5 minutes (RFC 8656); renew with a minute to spare.
const PERMISSION_LIFE: Duration = Duration::from_secs(300);
const PERMISSION_RENEW: Duration = Duration::from_secs(240);
/// Retransmission: 0.5 s, doubling, 4 sends in all.
const RTO: Duration = Duration::from_millis(500);
const MAX_TRIES: u8 = 4;
/// Packets held while a permission is being set up (per peer IP).
const MAX_QUEUED: usize = 16;

#[derive(Clone, Debug)]
enum Req {
    Allocate,
    Refresh(u32),
    Permission(IpAddr),
}

struct Pending {
    req: Req,
    bytes: Vec<u8>,
    sent: Instant,
    tries: u8,
    /// Already re-sent once after a 401/438 (no loops).
    reauthed: bool,
}

struct Perm {
    /// `None` until the server accepted it.
    until: Option<Instant>,
    renew_at: Option<Instant>,
    queue: VecDeque<(SocketAddr, Vec<u8>)>,
}

/// What a datagram from the server carried for the owner.
pub struct Relayed {
    pub peer: SocketAddr,
    pub data: Vec<u8>,
}

pub struct TurnClient {
    cfg: TurnConfig,
    realm: Option<String>,
    nonce: Option<String>,
    key: Option<[u8; 16]>,
    relayed: Option<SocketAddr>,
    failed: bool,
    closed: bool,
    refresh_at: Option<Instant>,
    inflight: HashMap<[u8; 12], Pending>,
    perms: HashMap<IpAddr, Perm>,
    out: VecDeque<Vec<u8>>,
}

fn txid() -> [u8; 12] {
    let mut t = [0u8; 12];
    OsRng.fill_bytes(&mut t);
    t
}

impl TurnClient {
    pub fn new(cfg: TurnConfig) -> Self {
        TurnClient {
            cfg,
            realm: None,
            nonce: None,
            key: None,
            relayed: None,
            failed: false,
            closed: false,
            refresh_at: None,
            inflight: HashMap::new(),
            perms: HashMap::new(),
            out: VecDeque::new(),
        }
    }

    pub fn server(&self) -> SocketAddr {
        self.cfg.server
    }

    /// The relayed transport address, once the allocation succeeded.
    pub fn relayed_addr(&self) -> Option<SocketAddr> {
        self.relayed
    }

    /// Allocation usable (not failed, not closed).
    pub fn is_alive(&self) -> bool {
        !self.failed && !self.closed
    }

    /// Begin the Allocate exchange.
    pub fn start(&mut self, now: Instant) {
        self.send_req(now, Req::Allocate, false);
    }

    /// Build and queue a request with whatever auth state we have.
    fn send_req(&mut self, now: Instant, req: Req, reauthed: bool) {
        let id = txid();
        let bytes = self.build(&req, id);
        self.out.push_back(bytes.clone());
        self.inflight.insert(
            id,
            Pending {
                req,
                bytes,
                sent: now,
                tries: 1,
                reauthed,
            },
        );
    }

    fn build(&self, req: &Req, id: [u8; 12]) -> Vec<u8> {
        let (typ, mut b) = match req {
            Req::Allocate => (
                m::ALLOCATE_REQ,
                Builder::new(m::ALLOCATE_REQ, id).attr(m::REQUESTED_TRANSPORT, &[17, 0, 0, 0]),
            ),
            Req::Refresh(life) => (
                m::REFRESH_REQ,
                Builder::new(m::REFRESH_REQ, id).attr(m::LIFETIME, &life.to_be_bytes()),
            ),
            Req::Permission(ip) => (
                m::PERMISSION_REQ,
                Builder::new(m::PERMISSION_REQ, id).xor_addr(
                    m::XOR_PEER_ADDRESS,
                    SocketAddr::new(*ip, 0),
                    &id,
                ),
            ),
        };
        let _ = typ;
        match (&self.key, &self.realm, &self.nonce) {
            (Some(key), Some(realm), Some(nonce)) => {
                b = b
                    .attr(m::USERNAME, self.cfg.username.as_bytes())
                    .attr(m::REALM, realm.as_bytes())
                    .attr(m::NONCE, nonce.as_bytes());
                b.finish(Some(key), true)
            }
            // The first Allocate goes out bare to learn the realm and nonce.
            _ => b.finish(None, true),
        }
    }

    /// Datagrams to put on the wire (to [`TurnClient::server`]).
    pub fn poll_transmit(&mut self) -> Option<Vec<u8>> {
        self.out.pop_front()
    }

    /// When [`TurnClient::handle_timeout`] next needs to run.
    pub fn poll_timeout(&self) -> Option<Instant> {
        if self.closed {
            return None;
        }
        let retx = self
            .inflight
            .values()
            .map(|p| p.sent + RTO * (1 << (p.tries - 1)))
            .min();
        let refresh = self.refresh_at;
        let perms = self.perms.values().filter_map(|p| p.renew_at).min();
        [retx, refresh, perms].into_iter().flatten().min()
    }

    pub fn handle_timeout(&mut self, now: Instant) {
        if self.closed {
            return;
        }
        // Retransmit, or give up.
        let due: Vec<[u8; 12]> = self
            .inflight
            .iter()
            .filter(|(_, p)| now >= p.sent + RTO * (1 << (p.tries - 1)))
            .map(|(id, _)| *id)
            .collect();
        for id in due {
            let Some(p) = self.inflight.get_mut(&id) else {
                continue;
            };
            if p.tries >= MAX_TRIES {
                let dead = self.inflight.remove(&id);
                match dead.map(|p| p.req) {
                    Some(Req::Allocate) | Some(Req::Refresh(_)) => self.failed = true,
                    Some(Req::Permission(ip)) => {
                        self.perms.remove(&ip);
                    }
                    None => {}
                }
            } else {
                p.tries += 1;
                p.sent = now;
                self.out.push_back(p.bytes.clone());
            }
        }
        // Refresh the allocation.
        if self.relayed.is_some()
            && self.refresh_at.is_some_and(|t| now >= t)
            && !self
                .inflight
                .values()
                .any(|p| matches!(p.req, Req::Refresh(_)))
        {
            self.refresh_at = None;
            self.send_req(now, Req::Refresh(600), false);
        }
        // Renew permissions.
        let renew: Vec<IpAddr> = self
            .perms
            .iter()
            .filter(|(_, p)| p.renew_at.is_some_and(|t| now >= t))
            .map(|(ip, _)| *ip)
            .collect();
        for ip in renew {
            if let Some(p) = self.perms.get_mut(&ip) {
                p.renew_at = None;
            }
            self.send_req(now, Req::Permission(ip), false);
        }
    }

    /// A datagram from the TURN server. Returns relayed peer data, if any.
    pub fn handle_packet(&mut self, now: Instant, data: &[u8]) -> Option<Relayed> {
        let msg = Parsed::parse(data)?;
        if msg.typ == m::DATA_IND {
            let peer = msg.xor_addr(m::XOR_PEER_ADDRESS)?;
            let payload = msg.get(m::DATA)?.to_vec();
            return Some(Relayed {
                peer,
                data: payload,
            });
        }
        let pending = self.inflight.remove(&msg.txid)?;
        let is_ok = matches!(msg.typ, m::ALLOCATE_OK | m::REFRESH_OK | m::PERMISSION_OK);
        if is_ok {
            // A success we can't authenticate is not one (off-path forgery).
            if let Some(key) = self.key {
                if !msg.integrity_ok(&key) {
                    self.inflight.insert(msg.txid, pending);
                    return None;
                }
            }
            self.on_success(now, pending.req, &msg);
            return None;
        }
        match msg.error_code() {
            Some(401) | Some(438) if !pending.reauthed => {
                if let (Some(realm), Some(nonce)) = (msg.text(m::REALM), msg.text(m::NONCE)) {
                    self.key = Some(m::long_term_key(
                        &self.cfg.username,
                        &realm,
                        &self.cfg.password,
                    ));
                    self.realm = Some(realm);
                    self.nonce = Some(nonce);
                } else if let Some(nonce) = msg.text(m::NONCE) {
                    self.nonce = Some(nonce);
                } else {
                    self.fail(&pending.req);
                    return None;
                }
                if self.key.is_none() {
                    self.fail(&pending.req);
                    return None;
                }
                self.send_req(now, pending.req, true);
            }
            _ => self.fail(&pending.req),
        }
        None
    }

    fn fail(&mut self, req: &Req) {
        match req {
            Req::Allocate | Req::Refresh(_) => self.failed = true,
            Req::Permission(ip) => {
                self.perms.remove(ip);
            }
        }
    }

    fn on_success(&mut self, now: Instant, req: Req, msg: &Parsed) {
        match req {
            Req::Allocate => {
                let Some(relayed) = msg.xor_addr(m::XOR_RELAYED_ADDRESS) else {
                    self.failed = true;
                    return;
                };
                self.relayed = Some(relayed);
                self.schedule_refresh(now, msg.u32(m::LIFETIME).unwrap_or(600));
            }
            Req::Refresh(0) => self.closed = true,
            Req::Refresh(_) => self.schedule_refresh(now, msg.u32(m::LIFETIME).unwrap_or(600)),
            Req::Permission(ip) => {
                let queued: Vec<_> = match self.perms.get_mut(&ip) {
                    Some(p) => {
                        p.until = Some(now + PERMISSION_LIFE);
                        p.renew_at = Some(now + PERMISSION_RENEW);
                        p.queue.drain(..).collect()
                    }
                    None => return,
                };
                for (peer, data) in queued {
                    self.out.push_back(send_indication(peer, &data));
                }
            }
        }
    }

    fn schedule_refresh(&mut self, now: Instant, lifetime: u32) {
        // Half way through the lifetime, never sooner than 10 s.
        let after = (lifetime / 2).max(10);
        self.refresh_at = Some(now + Duration::from_secs(u64::from(after)));
    }

    /// Relay `data` to `peer` through the allocation. The first packet to a
    /// new peer IP sets up the permission and waits for it (a few go in the
    /// queue; ICE retransmits whatever is lost).
    pub fn send_to_peer(&mut self, now: Instant, peer: SocketAddr, data: &[u8]) {
        if !self.is_alive() || self.relayed.is_none() || !peer.is_ipv4() {
            return;
        }
        let ip = peer.ip();
        match self.perms.get_mut(&ip) {
            Some(p) if p.until.is_some_and(|u| now < u) => {
                self.out.push_back(send_indication(peer, data));
            }
            Some(p) => {
                if p.queue.len() < MAX_QUEUED {
                    p.queue.push_back((peer, data.to_vec()));
                }
            }
            None => {
                let mut queue = VecDeque::new();
                queue.push_back((peer, data.to_vec()));
                self.perms.insert(
                    ip,
                    Perm {
                        until: None,
                        renew_at: None,
                        queue,
                    },
                );
                self.send_req(now, Req::Permission(ip), false);
            }
        }
    }

    /// Give the allocation back (Refresh with lifetime 0). The packet is
    /// queued; the owner flushes it with [`TurnClient::poll_transmit`].
    pub fn close(&mut self, now: Instant) {
        if self.relayed.is_some() && !self.closed && !self.failed {
            self.send_req(now, Req::Refresh(0), false);
        }
        self.closed = true;
        self.refresh_at = None;
        for p in self.perms.values_mut() {
            p.renew_at = None;
        }
    }
}

fn send_indication(peer: SocketAddr, data: &[u8]) -> Vec<u8> {
    let id = txid();
    Builder::new(m::SEND_IND, id)
        .xor_addr(m::XOR_PEER_ADDRESS, peer, &id)
        .attr(m::DATA, data)
        .finish(None, false)
}

/// Allocate on `socket` (blocking, up to `budget`). On success the client is
/// returned with its relayed address known. Other datagrams that arrive on
/// the socket meanwhile are ignored.
pub fn allocate(socket: &UdpSocket, cfg: TurnConfig, budget: Duration) -> Option<TurnClient> {
    let mut c = TurnClient::new(cfg);
    let deadline = Instant::now() + budget;
    c.start(Instant::now());
    let mut buf = [0u8; 2048];
    loop {
        while let Some(p) = c.poll_transmit() {
            let _ = socket.send_to(&p, c.server());
        }
        if c.relayed_addr().is_some() {
            return Some(c);
        }
        if c.failed {
            return None;
        }
        let now = Instant::now();
        let left = deadline.checked_duration_since(now)?;
        let wake = c
            .poll_timeout()
            .map(|t| t.saturating_duration_since(now))
            .unwrap_or(left)
            .clamp(Duration::from_millis(5), left);
        socket.set_read_timeout(Some(wake)).ok()?;
        match socket.recv_from(&mut buf) {
            Ok((n, from)) if from == c.server() => {
                c.handle_packet(Instant::now(), &buf[..n]);
            }
            Ok(_) => {}
            Err(_) => c.handle_timeout(Instant::now()),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn cfg() -> TurnConfig {
        TurnConfig {
            server: "127.0.0.1:3478".parse().unwrap(),
            username: "u".into(),
            password: "p".into(),
        }
    }

    #[test]
    fn debug_never_shows_the_password() {
        let mut c = cfg();
        c.password = "hunter2secret".into();
        let s = format!("{c:?}");
        assert!(!s.contains("hunter2secret"), "{s}");
    }

    #[test]
    fn first_allocate_is_unauthenticated_then_retried_with_credentials() {
        let now = Instant::now();
        let mut c = TurnClient::new(cfg());
        c.start(now);
        let first = c.poll_transmit().unwrap();
        let p = Parsed::parse(&first).unwrap();
        assert_eq!(p.typ, m::ALLOCATE_REQ);
        assert!(p.get(m::USERNAME).is_none());
        // 401 with realm + nonce.
        let err = Builder::new(m::ALLOCATE_ERR, p.txid)
            .attr(m::ERROR_CODE, &m::error_attr(401, "Unauthorized"))
            .attr(m::REALM, b"r")
            .attr(m::NONCE, b"n1")
            .finish(None, true);
        assert!(c.handle_packet(now, &err).is_none());
        let second = Parsed::parse(&c.poll_transmit().unwrap()).unwrap();
        assert_eq!(second.text(m::USERNAME).as_deref(), Some("u"));
        assert!(second.integrity_ok(&m::long_term_key("u", "r", "p")));
        assert_ne!(second.txid, p.txid);
    }
}

#[cfg(test)]
mod cred_tests {
    use super::*;

    #[test]
    fn picks_the_udp_turn_url_and_hides_the_secret() {
        let c = TurnCredentials {
            urls: vec![
                "stun:stun.cloudflare.com:3478".into(),
                "turn:127.0.0.1:80?transport=tcp".into(),
                "turns:127.0.0.1:5349?transport=tcp".into(),
                "turn:127.0.0.1:3478?transport=udp".into(),
            ],
            username: "u".into(),
            credential: "topsecret".into(),
        };
        let cfg = c.udp_config().unwrap();
        assert_eq!(cfg.server, "127.0.0.1:3478".parse().unwrap());
        assert!(!format!("{c:?}").contains("topsecret"));
        let none = TurnCredentials {
            urls: vec!["turn:127.0.0.1:80?transport=tcp".into()],
            ..c
        };
        assert!(none.udp_config().is_none());
    }
}
