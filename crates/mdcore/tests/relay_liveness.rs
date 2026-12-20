//! A relay socket that stops answering (half-open after Wi-Fi -> mobile, NAT
//! drop, sleep) is detected and dropped; a network move closes it at once.
//! Own file: the liveness limits are process-wide.

// Test-only file: a panic IS the failure report.
#![allow(clippy::unwrap_used)]

use std::io::Read;
use std::net::TcpListener;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};

use md_testkit::{test_config, FakeRegistry, FakeRelay, SignalHub, TestNode};
use mdcore::{ConnectRungs, CoreConfig};

const WAIT: Duration = Duration::from_secs(15);

fn relay_only(url: String) -> CoreConfig {
    CoreConfig {
        relay_url: Some(url),
        rungs: ConnectRungs {
            relay: true,
            ..ConnectRungs::none()
        },
        auto_quic: false,
        ..test_config()
    }
}

/// A server that accepts, authenticates, then goes silent: it never reads
/// through the WebSocket layer (so never pongs) and counts sockets the
/// client closed.
fn black_hole() -> (String, Arc<AtomicUsize>) {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let url = format!("ws://{}/relay", listener.local_addr().unwrap());
    let closed = Arc::new(AtomicUsize::new(0));
    let c = closed.clone();
    std::thread::spawn(move || {
        for stream in listener.incoming().flatten() {
            let c = c.clone();
            std::thread::spawn(move || {
                let mut ws = tungstenite::accept(stream).unwrap();
                let _ = ws.read(); // the auth frame
                ws.send(tungstenite::Message::Text(
                    r#"{"ok":true,"bin":1}"#.to_string(),
                ))
                .unwrap();
                let tcp = ws.get_mut();
                let mut buf = [0u8; 4096];
                // Swallow bytes, answer nothing, until the client hangs up.
                while matches!(tcp.read(&mut buf), Ok(n) if n > 0) {}
                c.fetch_add(1, Ordering::SeqCst);
            });
        }
    });
    (url, closed)
}

#[test]
fn a_relay_that_stops_answering_is_dropped_within_the_silence_limit() {
    mdcore::transport::relay::set_liveness_ms(200, 1500);
    let (url, closed) = black_hole();
    let (reg, hub) = (FakeRegistry::start(), SignalHub::new());
    reg.add_user("alice", "alice-pw");
    let start = |id: &str| {
        let n = TestNode::start_on_hub(id, &hub, relay_only(url.clone()));
        n.engine
            .auth_login(&reg.url(), "alice", "alice-pw")
            .unwrap();
        n.engine.set_encryption_key("family key").unwrap();
        n
    };
    let (a, b) = (start("live-a"), start("live-b"));
    TestNode::pair(&a, &b);
    let t0 = Instant::now();
    let _ = a.engine.connect(&b.node_id());
    // The socket opens, nothing ever comes back; the loop gives up and closes.
    while closed.load(Ordering::SeqCst) == 0 {
        assert!(
            t0.elapsed() < WAIT,
            "a silent relay socket was never dropped"
        );
        std::thread::sleep(Duration::from_millis(50));
    }
    assert!(
        t0.elapsed() >= Duration::from_millis(1500),
        "dropped before the silence limit"
    );
}

#[test]
fn a_network_move_closes_the_relay_socket() {
    let (reg, relay, hub) = (FakeRegistry::start(), FakeRelay::start(), SignalHub::new());
    reg.add_user("alice", "alice-pw");
    let start = |id: &str| {
        let n = TestNode::start_on_hub(id, &hub, relay_only(relay.url()));
        n.engine
            .auth_login(&reg.url(), "alice", "alice-pw")
            .unwrap();
        n.engine.set_encryption_key("family key").unwrap();
        n
    };
    let (a, b) = (start("move-a"), start("move-b"));
    TestNode::pair(&a, &b);
    a.engine.connect(&b.node_id()).unwrap();
    assert_eq!(a.wait_connected(&b, WAIT).as_deref(), Some("relay"));
    assert!(relay.connected(&a.node_id()));

    a.engine.network_changed_on(Some("10.9.9.9"), "mobile");
    // The old socket is closed at once (a re-dial opens a new one ~0.5 s on).
    let t0 = Instant::now();
    while relay.connected(&a.node_id()) {
        assert!(
            t0.elapsed() < Duration::from_millis(400),
            "old relay socket kept"
        );
        std::thread::sleep(Duration::from_millis(5));
    }
    let gone = a.sink.wait_until(WAIT, |e| match e {
        mdcore::CoreEvent::PeerDisconnected { node_id } if *node_id == b.node_id() => Some(()),
        _ => None,
    });
    assert!(gone.is_some());
}
