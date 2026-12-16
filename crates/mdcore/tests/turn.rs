//! The TURN relay (Cloudflare's service, here a fake on loopback): the
//! client against the fake server, the credential fetch against the fake
//! registry, and two engines whose WebRTC link can only come up through
//! the relay.

#![allow(clippy::unwrap_used)]

use std::net::UdpSocket;
use std::time::{Duration, Instant};

use md_testkit::{test_config, FakeRegistry, FakeTurn, SignalHub, TestNode, TURN_PASS, TURN_USER};
use mdcore::nat::turn::{allocate, TurnClient, TurnConfig, TurnCredentials};
use mdcore::{ConnectRungs, CoreConfig};

fn cfg(fake: &FakeTurn) -> TurnConfig {
    TurnConfig {
        server: fake.addr(),
        username: TURN_USER.into(),
        password: TURN_PASS.into(),
    }
}

fn creds(fake: &FakeTurn) -> TurnCredentials {
    TurnCredentials {
        urls: vec![
            "stun:stun.cloudflare.com:3478".into(),
            format!("turn:{}?transport=udp", fake.addr()),
        ],
        username: TURN_USER.into(),
        credential: TURN_PASS.into(),
    }
}

fn socket() -> UdpSocket {
    UdpSocket::bind("127.0.0.1:0").unwrap()
}

/// Run the client's I/O for a while: flush its packets, feed it replies.
/// Returns what the server relayed to us.
fn pump(
    c: &mut TurnClient,
    s: &UdpSocket,
    now: Instant,
    ms: u64,
) -> Vec<(std::net::SocketAddr, Vec<u8>)> {
    let mut got = Vec::new();
    let end = Instant::now() + Duration::from_millis(ms);
    let mut buf = [0u8; 2048];
    s.set_read_timeout(Some(Duration::from_millis(20))).unwrap();
    while Instant::now() < end {
        while let Some(p) = c.poll_transmit() {
            s.send_to(&p, c.server()).unwrap();
        }
        match s.recv_from(&mut buf) {
            Ok((n, from)) if from == c.server() => {
                if let Some(r) = c.handle_packet(now, &buf[..n]) {
                    got.push((r.peer, r.data));
                }
            }
            _ => c.handle_timeout(now),
        }
    }
    while let Some(p) = c.poll_transmit() {
        s.send_to(&p, c.server()).unwrap();
    }
    got
}

#[test]
fn allocation_answers_the_401_challenge_with_credentials() {
    let fake = FakeTurn::start();
    let s = socket();
    let c = allocate(&s, cfg(&fake), Duration::from_secs(5)).expect("allocated");
    assert!(c.relayed_addr().is_some());
    assert_eq!(fake.challenges(), 1, "one bare request, then credentials");
    assert_eq!(fake.allocations(), 1);
}

#[test]
fn wrong_password_never_allocates() {
    let fake = FakeTurn::start();
    let s = socket();
    let mut bad = cfg(&fake);
    bad.password = "nope".into();
    assert!(allocate(&s, bad, Duration::from_secs(3)).is_none());
    assert_eq!(fake.allocations(), 0);
}

#[test]
fn permission_and_data_go_both_ways_through_the_relay() {
    let fake = FakeTurn::start();
    let s = socket();
    let mut c = allocate(&s, cfg(&fake), Duration::from_secs(5)).unwrap();
    let relayed = c.relayed_addr().unwrap();
    let peer = socket();
    peer.set_read_timeout(Some(Duration::from_secs(3))).unwrap();

    // Out: the first packet waits for the permission, then goes.
    c.send_to_peer(Instant::now(), peer.local_addr().unwrap(), b"hello peer");
    pump(&mut c, &s, Instant::now(), 300);
    let mut buf = [0u8; 100];
    let (n, from) = peer.recv_from(&mut buf).unwrap();
    assert_eq!(&buf[..n], b"hello peer");
    assert_eq!(from, relayed, "the peer sees the relayed address");
    assert_eq!(fake.permissions(), 1);

    // In: the peer writes to the relayed address.
    peer.send_to(b"hello client", relayed).unwrap();
    let got = pump(&mut c, &s, Instant::now(), 300);
    assert_eq!(
        got,
        vec![(peer.local_addr().unwrap(), b"hello client".to_vec())]
    );

    // A second packet needs no new permission.
    c.send_to_peer(Instant::now(), peer.local_addr().unwrap(), b"again");
    pump(&mut c, &s, Instant::now(), 100);
    assert_eq!(peer.recv_from(&mut buf).map(|(n, _)| n).unwrap(), 5);
    assert_eq!(fake.permissions(), 1);
}

#[test]
fn a_stranger_cannot_write_to_the_relayed_address() {
    let fake = FakeTurn::start();
    let s = socket();
    let mut c = allocate(&s, cfg(&fake), Duration::from_secs(5)).unwrap();
    // No permission was created for anyone.
    socket()
        .send_to(b"spam", c.relayed_addr().unwrap())
        .unwrap();
    let got = pump(&mut c, &s, Instant::now(), 300);
    assert!(got.is_empty());
    assert_eq!(fake.relayed_to_clients(), 0);
}

#[test]
fn a_stale_nonce_is_refreshed_and_the_request_retried() {
    let fake = FakeTurn::start();
    let s = socket();
    let mut c = allocate(&s, cfg(&fake), Duration::from_secs(5)).unwrap();
    fake.expire_nonce();
    let peer = socket();
    peer.set_read_timeout(Some(Duration::from_secs(3))).unwrap();
    c.send_to_peer(Instant::now(), peer.local_addr().unwrap(), b"after 438");
    pump(&mut c, &s, Instant::now(), 400);
    let mut buf = [0u8; 100];
    let (n, _) = peer.recv_from(&mut buf).unwrap();
    assert_eq!(&buf[..n], b"after 438");
    assert_eq!(fake.stale_nonces(), 1);
    assert_eq!(fake.permissions(), 1);
}

#[test]
fn the_allocation_is_refreshed_before_it_expires_and_released_on_close() {
    let fake = FakeTurn::start_with_lifetime(60);
    let s = socket();
    let mut c = allocate(&s, cfg(&fake), Duration::from_secs(5)).unwrap();
    // The client's clock is its own: jump past half the lifetime.
    let later = Instant::now() + Duration::from_secs(40);
    c.handle_timeout(later);
    pump(&mut c, &s, later, 300);
    assert_eq!(fake.refreshes(), 1);
    assert!(c.is_alive());
    // Closing gives it back.
    c.close(later);
    pump(&mut c, &s, later, 300);
    assert_eq!(fake.released(), 1);
    assert_eq!(fake.refresh_lifetimes().last(), Some(&0));
}

#[test]
fn an_unanswered_server_gives_up_instead_of_hanging() {
    let silent = socket();
    let s = socket();
    let started = Instant::now();
    let c = allocate(
        &s,
        TurnConfig {
            server: silent.local_addr().unwrap(),
            username: "u".into(),
            password: "p".into(),
        },
        Duration::from_secs(2),
    );
    assert!(c.is_none());
    assert!(started.elapsed() < Duration::from_secs(4));
}

// --- the server's credentials ---

fn user_token(reg: &FakeRegistry, name: &str) -> String {
    reg.add_user(name, "pw");
    let r: serde_json::Value = ureq::post(&format!("{}/auth/login", reg.url()))
        .send_json(serde_json::json!({"username": name, "password": "pw"}))
        .unwrap()
        .into_json()
        .unwrap();
    r["token"].as_str().unwrap().to_string()
}

#[test]
fn credentials_come_from_the_server_and_none_means_no_turn() {
    let fake = FakeTurn::start();
    let reg = FakeRegistry::start();
    let token = user_token(&reg, "turn-user");
    // Not set up: 404, which is "no TURN", not an error.
    assert_eq!(
        mdcore::registry::turn_credentials(&reg.url(), &token, "n1"),
        Ok(None)
    );
    let c = creds(&fake);
    reg.set_turn(Some(serde_json::json!({
        "iceServers": [{"urls": c.urls, "username": c.username, "credential": c.credential}],
        "ttl": 3000
    })));
    let (got, ttl) = mdcore::registry::turn_credentials(&reg.url(), &token, "n1")
        .unwrap()
        .unwrap();
    assert_eq!(got, creds(&fake));
    assert_eq!(ttl, 3000);
    // A bad token is an error (a sign-out), not "no TURN".
    assert!(mdcore::registry::turn_credentials(&reg.url(), "bad", "n1").is_err());
}

// --- two engines ---

const LADDER_WAIT: Duration = Duration::from_secs(25);

fn rtc_only() -> ConnectRungs {
    ConnectRungs {
        webrtc: true,
        ..ConnectRungs::none()
    }
}

#[test]
fn a_webrtc_link_that_can_only_use_the_relay_connects_and_carries_chat() {
    let fake = FakeTurn::start();
    let hub = SignalHub::new();
    let config = CoreConfig {
        rungs: rtc_only(),
        turn_credentials: Some(creds(&fake)),
        turn_only: true,
        ..test_config()
    };
    let a = TestNode::start_on_hub("turn-a", &hub, config.clone());
    let b = TestNode::start_on_hub("turn-b", &hub, config);
    TestNode::pair(&a, &b);

    a.engine.connect(&b.node_id()).unwrap();
    assert_eq!(a.wait_connected(&b, LADDER_WAIT).as_deref(), Some("webrtc"));
    assert_eq!(hub.kinds(), vec!["sdp_offer", "sdp_answer"]);
    assert_eq!(fake.allocations(), 2, "one relay each");

    assert_eq!(
        a.engine.send(&b.node_id(), "via the relay").unwrap(),
        "webrtc"
    );
    b.sink.wait_for_message("via the relay");
    assert_eq!(b.engine.send(&a.node_id(), "and back").unwrap(), "webrtc");
    a.sink.wait_for_message("and back");
    assert!(fake.relayed_to_peers() > 0, "traffic went out through TURN");
    assert!(fake.relayed_to_clients() > 0, "and came in through TURN");

    // Closing the link gives both allocations back.
    a.engine.disconnect(&b.node_id()).unwrap();
    let deadline = Instant::now() + Duration::from_secs(10);
    while fake.released() < 2 {
        assert!(
            Instant::now() < deadline,
            "released {} of 2",
            fake.released()
        );
        std::thread::sleep(Duration::from_millis(50));
    }
}

#[test]
fn only_one_side_with_a_relay_is_enough() {
    let fake = FakeTurn::start();
    let hub = SignalHub::new();
    let with = CoreConfig {
        rungs: rtc_only(),
        turn_credentials: Some(creds(&fake)),
        turn_only: true,
        ..test_config()
    };
    let without = CoreConfig {
        rungs: rtc_only(),
        ..test_config()
    };
    let a = TestNode::start_on_hub("turn-one-a", &hub, with);
    let b = TestNode::start_on_hub("turn-one-b", &hub, without);
    TestNode::pair(&a, &b);
    a.engine.connect(&b.node_id()).unwrap();
    assert_eq!(a.wait_connected(&b, LADDER_WAIT).as_deref(), Some("webrtc"));
    a.engine.send(&b.node_id(), "one relay").unwrap();
    b.sink.wait_for_message("one relay");
    assert_eq!(fake.allocations(), 1);
}

#[test]
fn without_turn_the_webrtc_rung_never_touches_it() {
    let fake = FakeTurn::start();
    let hub = SignalHub::new();
    // Defaults: TURN allowed, but no credentials and no server.
    let config = CoreConfig {
        rungs: rtc_only(),
        ..test_config()
    };
    let a = TestNode::start_on_hub("noturn-a", &hub, config.clone());
    let b = TestNode::start_on_hub("noturn-b", &hub, config);
    TestNode::pair(&a, &b);
    a.engine.connect(&b.node_id()).unwrap();
    assert_eq!(a.wait_connected(&b, LADDER_WAIT).as_deref(), Some("webrtc"));
    assert_eq!(hub.kinds(), vec!["sdp_offer", "sdp_answer"]);
    assert_eq!(fake.allocations(), 0);
}

#[test]
fn turn_switched_off_in_the_config_is_ignored_even_with_credentials() {
    let fake = FakeTurn::start();
    let hub = SignalHub::new();
    let config = CoreConfig {
        rungs: rtc_only(),
        turn: false,
        turn_credentials: Some(creds(&fake)),
        ..test_config()
    };
    let a = TestNode::start_on_hub("off-a", &hub, config.clone());
    let b = TestNode::start_on_hub("off-b", &hub, config);
    TestNode::pair(&a, &b);
    a.engine.connect(&b.node_id()).unwrap();
    assert_eq!(a.wait_connected(&b, LADDER_WAIT).as_deref(), Some("webrtc"));
    assert_eq!(fake.allocations(), 0);
}

#[test]
fn a_relay_lets_two_symmetric_nats_try_webrtc_instead_of_skipping_it() {
    use md_testkit::FakeStun;
    use mdcore::nat::NatKind;
    let fake = FakeTurn::start();
    let hub = SignalHub::new();
    let mk = |id: &str| {
        let stuns = [
            FakeStun::start("203.0.113.9:40000"),
            FakeStun::start("203.0.113.9:40001"),
        ];
        let config = CoreConfig {
            stun_servers: stuns.iter().map(FakeStun::server).collect(),
            rungs: ConnectRungs {
                punch: true,
                webrtc: true,
                ..ConnectRungs::none()
            },
            turn_credentials: Some(creds(&fake)),
            ..test_config()
        };
        let n = TestNode::start_on_hub(id, &hub, config);
        n.wait_nat(NatKind::Symmetric, Duration::from_secs(10));
        (n, stuns)
    };
    let (a, _sa) = mk("symturn-a");
    let (b, _sb) = mk("symturn-b");
    TestNode::pair(&a, &b);
    a.engine.connect(&b.node_id()).unwrap();
    assert_eq!(a.wait_connected(&b, LADDER_WAIT).as_deref(), Some("webrtc"));
    let stages = a.ladder_stages(&b);
    assert!(stages.contains(&"nat_skip".to_string()), "{stages:?}");
    assert!(!stages.contains(&"punching".to_string()), "{stages:?}");
    assert!(stages.contains(&"webrtc".to_string()), "{stages:?}");
}
