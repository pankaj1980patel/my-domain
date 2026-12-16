//! A fake TURN server (RFC 8656 subset) on loopback: long-term-credential
//! auth with a 401 challenge, stale-nonce (438) on demand, Allocate / Refresh
//! / CreatePermission, Send and Data indications, and a real relay socket
//! per allocation. Two clients allocating on it can talk to each other
//! through their relayed addresses, which is all WebRTC needs from it.

use std::collections::{HashMap, HashSet};
use std::net::{IpAddr, SocketAddr, UdpSocket};
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use mdcore::nat::stunmsg::{self as m, Builder, Parsed};

pub const TURN_USER: &str = "fake-user";
pub const TURN_PASS: &str = "fake-pass";
const REALM: &str = "fake.turn";

struct Alloc {
    relay: Arc<UdpSocket>,
    perms: Arc<Mutex<HashSet<IpAddr>>>,
    stop: Arc<AtomicBool>,
    lifetime: u32,
}

#[derive(Default)]
struct Counters {
    allocations: AtomicUsize,
    refreshes: AtomicUsize,
    permissions: AtomicUsize,
    challenges: AtomicUsize,
    stale: AtomicUsize,
    released: AtomicUsize,
    to_peers: AtomicUsize,
    to_clients: AtomicUsize,
}

pub struct FakeTurn {
    addr: SocketAddr,
    counters: Arc<Counters>,
    nonce: Arc<Mutex<String>>,
    stop: Arc<AtomicBool>,
    lifetimes: Arc<Mutex<Vec<u32>>>,
}

impl FakeTurn {
    /// Serve on 127.0.0.1:<random port>.
    pub fn start() -> Self {
        Self::start_with_lifetime(600)
    }

    /// As [`FakeTurn::start`], granting `lifetime` seconds per allocation
    /// (a short one makes the client refresh within a test).
    pub fn start_with_lifetime(lifetime: u32) -> Self {
        let sock = Arc::new(UdpSocket::bind("127.0.0.1:0").unwrap());
        sock.set_read_timeout(Some(Duration::from_millis(100)))
            .unwrap();
        let addr = sock.local_addr().unwrap();
        let counters = Arc::new(Counters::default());
        let nonce = Arc::new(Mutex::new("nonce-0".to_string()));
        let stop = Arc::new(AtomicBool::new(false));
        let lifetimes = Arc::new(Mutex::new(Vec::new()));
        {
            let (counters, nonce, stop, lifetimes) = (
                counters.clone(),
                nonce.clone(),
                stop.clone(),
                lifetimes.clone(),
            );
            std::thread::spawn(move || {
                serve(sock, lifetime, counters, nonce, stop, lifetimes);
            });
        }
        FakeTurn {
            addr,
            counters,
            nonce,
            stop,
            lifetimes,
        }
    }

    pub fn addr(&self) -> SocketAddr {
        self.addr
    }

    /// The server's `(username, password)`.
    pub fn credentials(&self) -> (&'static str, &'static str) {
        (TURN_USER, TURN_PASS)
    }

    /// From now on the current nonce is stale: the next authenticated
    /// request gets 438 with a fresh one.
    pub fn expire_nonce(&self) {
        let mut n = self.nonce.lock().unwrap();
        let next = n.trim_start_matches("nonce-").parse::<u32>().unwrap_or(0) + 1;
        // The server remembers only the newest nonce, so the old one is stale.
        *n = format!("nonce-{next}");
    }

    pub fn allocations(&self) -> usize {
        self.counters.allocations.load(Ordering::Relaxed)
    }
    pub fn refreshes(&self) -> usize {
        self.counters.refreshes.load(Ordering::Relaxed)
    }
    pub fn permissions(&self) -> usize {
        self.counters.permissions.load(Ordering::Relaxed)
    }
    /// 401 challenges answered.
    pub fn challenges(&self) -> usize {
        self.counters.challenges.load(Ordering::Relaxed)
    }
    /// 438 answers.
    pub fn stale_nonces(&self) -> usize {
        self.counters.stale.load(Ordering::Relaxed)
    }
    /// Allocations ended by a Refresh with lifetime 0.
    pub fn released(&self) -> usize {
        self.counters.released.load(Ordering::Relaxed)
    }
    /// Packets relayed from a client out to a peer.
    pub fn relayed_to_peers(&self) -> usize {
        self.counters.to_peers.load(Ordering::Relaxed)
    }
    /// Packets relayed from a peer in to a client.
    pub fn relayed_to_clients(&self) -> usize {
        self.counters.to_clients.load(Ordering::Relaxed)
    }
    /// The LIFETIME values clients asked for in Refresh requests.
    pub fn refresh_lifetimes(&self) -> Vec<u32> {
        self.lifetimes.lock().unwrap().clone()
    }
}

impl Drop for FakeTurn {
    fn drop(&mut self) {
        self.stop.store(true, Ordering::Relaxed);
    }
}

fn serve(
    sock: Arc<UdpSocket>,
    lifetime: u32,
    c: Arc<Counters>,
    nonce: Arc<Mutex<String>>,
    stop: Arc<AtomicBool>,
    lifetimes: Arc<Mutex<Vec<u32>>>,
) {
    let key = m::long_term_key(TURN_USER, REALM, TURN_PASS);
    let mut allocs: HashMap<SocketAddr, Alloc> = HashMap::new();
    let mut buf = [0u8; 4096];
    while !stop.load(Ordering::Relaxed) {
        let Ok((n, from)) = sock.recv_from(&mut buf) else {
            continue;
        };
        let Some(msg) = Parsed::parse(&buf[..n]) else {
            continue;
        };
        if msg.typ == m::SEND_IND {
            let (Some(peer), Some(data)) = (msg.xor_addr(m::XOR_PEER_ADDRESS), msg.get(m::DATA))
            else {
                continue;
            };
            if let Some(a) = allocs.get(&from) {
                if a.perms.lock().unwrap().contains(&peer.ip()) {
                    let _ = a.relay.send_to(data, peer);
                    c.to_peers.fetch_add(1, Ordering::Relaxed);
                }
            }
            continue;
        }
        let (ok, err) = match msg.typ {
            m::ALLOCATE_REQ => (m::ALLOCATE_OK, m::ALLOCATE_ERR),
            m::REFRESH_REQ => (m::REFRESH_OK, m::REFRESH_ERR),
            m::PERMISSION_REQ => (m::PERMISSION_OK, m::PERMISSION_ERR),
            _ => continue,
        };
        let reply = |b: Builder| {
            let _ = sock.send_to(&b.finish(None, true), from);
        };
        let current = nonce.lock().unwrap().clone();
        // Auth: no credentials -> 401; wrong nonce -> 438; bad MI -> 401.
        if msg.get(m::MESSAGE_INTEGRITY).is_none() {
            c.challenges.fetch_add(1, Ordering::Relaxed);
            reply(
                Builder::new(err, msg.txid)
                    .attr(m::ERROR_CODE, &m::error_attr(401, "Unauthorized"))
                    .attr(m::REALM, REALM.as_bytes())
                    .attr(m::NONCE, current.as_bytes()),
            );
            continue;
        }
        if msg.text(m::USERNAME).as_deref() != Some(TURN_USER) || !msg.integrity_ok(&key) {
            reply(Builder::new(err, msg.txid).attr(m::ERROR_CODE, &m::error_attr(401, "Bad auth")));
            continue;
        }
        if msg.text(m::NONCE).as_deref() != Some(current.as_str()) {
            c.stale.fetch_add(1, Ordering::Relaxed);
            reply(
                Builder::new(err, msg.txid)
                    .attr(m::ERROR_CODE, &m::error_attr(438, "Stale Nonce"))
                    .attr(m::REALM, REALM.as_bytes())
                    .attr(m::NONCE, current.as_bytes()),
            );
            continue;
        }
        let ok_reply = |b: Builder| {
            let _ = sock.send_to(&b.finish(Some(&key), true), from);
        };
        match msg.typ {
            m::ALLOCATE_REQ => {
                if allocs.contains_key(&from) {
                    reply(
                        Builder::new(err, msg.txid)
                            .attr(m::ERROR_CODE, &m::error_attr(437, "Allocation Mismatch")),
                    );
                    continue;
                }
                let relay = Arc::new(UdpSocket::bind("127.0.0.1:0").unwrap());
                relay
                    .set_read_timeout(Some(Duration::from_millis(100)))
                    .unwrap();
                let relayed = relay.local_addr().unwrap();
                let a = Alloc {
                    relay: relay.clone(),
                    perms: Arc::default(),
                    stop: Arc::new(AtomicBool::new(false)),
                    lifetime,
                };
                {
                    let (perms, astop, main, c, stop) = (
                        a.perms.clone(),
                        a.stop.clone(),
                        sock.clone(),
                        c.clone(),
                        stop.clone(),
                    );
                    std::thread::spawn(move || {
                        let mut b = [0u8; 4096];
                        while !astop.load(Ordering::Relaxed) && !stop.load(Ordering::Relaxed) {
                            let Ok((n, peer)) = relay.recv_from(&mut b) else {
                                continue;
                            };
                            if !perms.lock().unwrap().contains(&peer.ip()) {
                                continue;
                            }
                            let id = [9u8; 12];
                            let d = Builder::new(m::DATA_IND, id)
                                .xor_addr(m::XOR_PEER_ADDRESS, peer, &id)
                                .attr(m::DATA, &b[..n])
                                .finish(None, false);
                            let _ = main.send_to(&d, from);
                            c.to_clients.fetch_add(1, Ordering::Relaxed);
                        }
                    });
                }
                c.allocations.fetch_add(1, Ordering::Relaxed);
                ok_reply(
                    Builder::new(ok, msg.txid)
                        .xor_addr(m::XOR_RELAYED_ADDRESS, relayed, &msg.txid)
                        .xor_addr(m::XOR_MAPPED_ADDRESS, from, &msg.txid)
                        .attr(m::LIFETIME, &lifetime.to_be_bytes()),
                );
                allocs.insert(from, a);
            }
            m::REFRESH_REQ => {
                let want = msg.u32(m::LIFETIME).unwrap_or(600);
                lifetimes.lock().unwrap().push(want);
                if want == 0 {
                    if let Some(a) = allocs.remove(&from) {
                        a.stop.store(true, Ordering::Relaxed);
                        c.released.fetch_add(1, Ordering::Relaxed);
                    }
                    ok_reply(Builder::new(ok, msg.txid).attr(m::LIFETIME, &0u32.to_be_bytes()));
                } else if let Some(a) = allocs.get(&from) {
                    c.refreshes.fetch_add(1, Ordering::Relaxed);
                    ok_reply(
                        Builder::new(ok, msg.txid).attr(m::LIFETIME, &a.lifetime.to_be_bytes()),
                    );
                } else {
                    reply(
                        Builder::new(err, msg.txid)
                            .attr(m::ERROR_CODE, &m::error_attr(437, "Allocation Mismatch")),
                    );
                }
            }
            m::PERMISSION_REQ => {
                let (Some(a), Some(peer)) = (allocs.get(&from), msg.xor_addr(m::XOR_PEER_ADDRESS))
                else {
                    reply(
                        Builder::new(err, msg.txid)
                            .attr(m::ERROR_CODE, &m::error_attr(437, "Allocation Mismatch")),
                    );
                    continue;
                };
                a.perms.lock().unwrap().insert(peer.ip());
                c.permissions.fetch_add(1, Ordering::Relaxed);
                ok_reply(Builder::new(ok, msg.txid));
            }
            _ => {}
        }
    }
    for a in allocs.values() {
        a.stop.store(true, Ordering::Relaxed);
    }
}
