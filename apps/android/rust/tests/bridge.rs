//! The UniFFI bridge, from the Rust side: what Kotlin gets from `MdEngine`.
//! Events must reach the listener (this replaced polling), and failures must
//! arrive as typed `MdError`s (Kotlin exceptions), not "ERROR: …" strings.
//!
//! One `MdEngine` per process (it's a process-wide singleton, like on the
//! phone), so everything is checked in one test.

// Test-only file: a panic IS the failure report.
#![allow(clippy::unwrap_used)]

use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use md_testkit::{TestNode, TEST_PASSPHRASE, TEST_USER};
use mdcore::model::{Peer, Source};
use mydomain_net::{running_engine, EventListener, MdEngine, MdError, SecretStore};

#[derive(Clone, Default)]
struct Recorder(Arc<Mutex<Vec<(String, serde_json::Value)>>>);

impl EventListener for Recorder {
    fn on_event(&self, name: String, payload_json: String) {
        let v = serde_json::from_str(&payload_json).unwrap();
        self.0.lock().unwrap().push((name, v));
    }

    fn on_audio_frame(&self, from: String, seq: u64, rate: u32, channels: u8, pcm: Vec<u8>) {
        let v = serde_json::json!({
            "from": from, "seq": seq, "rate": rate, "channels": channels, "pcm": pcm,
        });
        self.0.lock().unwrap().push(("audio-frame".into(), v));
    }

    fn on_screen_frame(&self, from: String, seq: u64, jpeg: Vec<u8>) {
        let v = serde_json::json!({ "from": from, "seq": seq, "jpeg": jpeg });
        self.0.lock().unwrap().push(("screen-frame".into(), v));
    }

    fn on_screen_video(&self, from: String, seq: u64, _ts_ms: u64, key: bool, width: u16, height: u16, data: Vec<u8>) {
        let v = serde_json::json!({
            "from": from, "seq": seq, "key": key, "width": width, "height": height, "data": data,
        });
        self.0.lock().unwrap().push(("screen-video".into(), v));
    }

    fn on_video_rate(&self, to: String, kbps: u32, fps: u32) {
        let v = serde_json::json!({ "to": to, "kbps": kbps, "fps": fps });
        self.0.lock().unwrap().push(("video-rate".into(), v));
    }
}

impl Recorder {
    fn wait_for(&self, name: &str, pred: impl Fn(&serde_json::Value) -> bool) -> serde_json::Value {
        let deadline = Instant::now() + Duration::from_secs(10);
        loop {
            if let Some((_, v)) = self
                .0
                .lock()
                .unwrap()
                .iter()
                .find(|(n, v)| n == name && pred(v))
            {
                return v.clone();
            }
            assert!(Instant::now() < deadline, "no {name} event");
            std::thread::sleep(Duration::from_millis(20));
        }
    }
}

/// The Keystore-backed store Kotlin passes in, kept in memory.
#[derive(Default)]
struct MemSecrets(std::sync::Mutex<std::collections::HashMap<String, String>>);

impl SecretStore for MemSecrets {
    fn get(&self, key: String) -> Option<String> {
        self.0.lock().unwrap().get(&key).cloned()
    }
    fn set(&self, key: String, value: Option<String>) {
        let mut m = self.0.lock().unwrap();
        match value {
            Some(v) => m.insert(key, v),
            None => m.remove(&key),
        };
    }
    fn lost(&self, _key: String) -> bool {
        false
    }
}

#[test]
fn the_bridge_pushes_events_and_types_its_errors() {
    let events = Recorder::default();
    let dir = std::env::temp_dir().join(format!("md-bridge-{}", std::process::id()));
    let phone = MdEngine::start(
        "bridge-phone".into(),
        "Bridge phone".into(),
        "127.0.0.1".into(),
        dir.to_string_lossy().into_owned(),
        Box::new(events.clone()),
        Box::new(MemSecrets::default()),
    )
    .unwrap();

    // A second start returns the running engine, as when a push woke the app.
    let again = MdEngine::start(
        "ignored".into(),
        "ignored".into(),
        String::new(),
        String::new(),
        Box::new(events.clone()),
        Box::new(MemSecrets::default()),
    )
    .unwrap();
    assert!(Arc::ptr_eq(&phone, &again));
    assert!(Arc::ptr_eq(&phone, &running_engine().unwrap()));

    // Typed errors.
    assert!(matches!(
        phone.send("nobody".into(), "hi".into()),
        Err(MdError::NoKey)
    ));
    phone
        .dev_login(TEST_USER.into(), TEST_PASSPHRASE.into())
        .unwrap();
    // Offline (LAN-only) login: has a key, but isn't signed in to a server.
    assert!(!phone.is_ready());
    let session = phone.session();
    assert_eq!(session.username.as_deref(), Some(TEST_USER));
    assert!(session.has_key && session.server_url.is_none());
    // Adding a device needs a server session; joining needs a real link
    // or a 6-digit code (refused before any server is asked).
    assert!(matches!(phone.join_invite(), Err(MdError::NotLoggedIn)));
    assert!(matches!(
        phone.join_with_link("https://example.com".into()),
        Err(MdError::Failed(_))
    ));
    assert!(matches!(
        phone.join_with_code("http://127.0.0.1:9".into(), "12".into()),
        Err(MdError::Failed(_))
    ));
    assert!(matches!(
        phone.send("nobody".into(), "hi".into()),
        Err(MdError::PeerNotFound)
    ));
    // Verification codes: a code goes out (no linked devices: a no-op),
    // anything else is refused.
    phone
        .share_code("482913".into(), Some("Messages".into()))
        .unwrap();
    assert!(matches!(
        phone.share_code("hello".into(), None),
        Err(MdError::Failed(_))
    ));
    // Verification codes for your computers: none yet, so nowhere to go.
    assert_eq!(phone.verification_code_computers_json(), "[]");
    assert!(phone
        .send_verification_code("482913".into(), "Bank".into(), "".into(), vec!["x".into()])
        .unwrap()
        .is_empty());
    assert!(phone
        .send_verification_code("hi".into(), "Bank".into(), "".into(), vec![])
        .is_err());

    // A desktop messages the phone: the listener hears it, kind-tagged.
    // (The phone knows the desktop only by address, as typed by hand.)
    let desktop = TestNode::start("bridge-desktop");
    phone
        .add_manual_peer(
            "Desk".into(),
            "127.0.0.1".into(),
            desktop.engine.identity().quic_port,
        )
        .unwrap();
    let id = phone.identity();
    desktop.engine.upsert_peer(Peer {
        node_id: id.node_id.clone(),
        name: id.name.clone(),
        ip: "127.0.0.1".into(),
        tcp_port: 0,
        udp_port: 0,
        ws_port: 0,
        quic_port: id.quic_port,
        source: Source::Manual,
        ws_open: false,
        inbound_blocked: false,
        reflexive_ip: None,
        reflexive_udp_port: None,
        nat: Default::default(),
        ipv6: None,
        mapped_quic: None,
    });
    desktop
        .engine
        .send(&id.node_id, "hello through the bridge")
        .unwrap();
    let msg = events.wait_for("message-received", |v| {
        v["text"] == "hello through the bridge"
    });
    assert_eq!(msg["kind"], "message_received");
    assert_eq!(msg["protocol"], "QUIC");
    events.wait_for("peer-connected", |v| {
        v["node_id"] == desktop.node_id().as_str()
    });

    // The peer list carries the live-link flag, under the real node id.
    let listed = phone
        .peers()
        .into_iter()
        .find(|p| p.node_id == desktop.node_id())
        .expect("the desktop is re-listed under its real id");
    assert!(listed.connected);
    assert_eq!(listed.link.as_deref(), Some("quic"));
    // ...and its quality, measured by QUIC (loopback: excellent).
    let q = phone.link_stats();
    let q = q
        .iter()
        .find(|s| s.node_id == desktop.node_id())
        .expect("rated");
    assert!(q.rtt_ms.is_some());
    assert_eq!(q.quality, "excellent");
    assert_eq!(listed.name, "Desk");
    // "Check connection": the report comes as JSON for Kotlin to read.
    let report: serde_json::Value =
        serde_json::from_str(&phone.diagnose(desktop.node_id()).unwrap()).unwrap();
    assert_eq!(report["verdict"], "lan");
    assert_eq!(report["link"]["transport"], "quic");
    assert!(matches!(
        phone.diagnose("nobody".into()),
        Err(MdError::PeerNotFound)
    ));
    assert!(!phone.cancel_speed_test("none".into()));

    // And the phone answers over the same link.
    assert_eq!(
        phone
            .send(desktop.node_id(), "reply from the phone".into())
            .unwrap(),
        "QUIC"
    );
    desktop.sink.wait_for_message("reply from the phone");

    // With an app-chosen id, the desktop's acknowledgement comes back as a
    // `message-delivered` event carrying that id.
    assert_eq!(
        phone
            .send_with_id(
                desktop.node_id(),
                "receipt please".into(),
                "bridge-msg-1".into()
            )
            .unwrap(),
        "QUIC"
    );
    desktop.sink.wait_for_message("receipt please");
    let delivered = events.wait_for("message-delivered", |v| v["id"] == "bridge-msg-1");
    assert_eq!(delivered["kind"], "message_delivered");
    assert_eq!(delivered["node_id"], desktop.node_id().as_str());

    // Quick device actions. The desktop rings the phone: a `ring-event`.
    desktop.engine.ring(&id.node_id).unwrap();
    let ring = events.wait_for("ring-event", |_| true);
    assert_eq!(ring["kind"], "ring");
    assert_eq!(ring["from"], desktop.node_id().as_str());

    // ...and sends it a link: an `open-url-event`.
    desktop
        .engine
        .open_url(&id.node_id, "https://example.com/x")
        .unwrap();
    let open = events.wait_for("open-url-event", |_| true);
    assert_eq!(open["kind"], "open_url");
    assert_eq!(open["url"], "https://example.com/x");
    // Only web links leave the phone.
    assert!(matches!(
        phone.open_url(desktop.node_id(), "file:///etc/passwd".into()),
        Err(MdError::Failed(_))
    ));

    // The desktop asks the phone's status: the battery the app pushed.
    phone.set_device_status(r#"{"battery":42,"charging":true}"#.into());
    desktop.engine.request_status(&id.node_id).unwrap();
    let status = desktop
        .sink
        .wait_until(Duration::from_secs(10), |e| match e {
            mdcore::events::CoreEvent::DeviceStatus { status, .. } => Some(status.clone()),
            _ => None,
        })
        .expect("a device-status event");
    assert_eq!(status["battery"], 42);
    assert_eq!(status["charging"], true);
    assert_eq!(status["platform"], "android");

    // The desktop presses a notification's reply button on the phone: a
    // `notification-action-event` with the key, index and text.
    desktop
        .engine
        .notification_action(&id.node_id, "0|com.app|1|null|10", 0, Some("on my way"))
        .unwrap();
    let act = events.wait_for("notification-action-event", |_| true);
    assert_eq!(act["kind"], "notification_action");
    assert_eq!(act["from"], desktop.node_id().as_str());
    assert_eq!(act["key"], "0|com.app|1|null|10");
    assert_eq!(act["index"], 0);
    assert_eq!(act["text"], "on my way");
    // Forwarding with key and buttons (no subscriber here: a no-op).
    phone.share_app_notification_with(
        "com.app".into(),
        "App".into(),
        "Ann".into(),
        "hi".into(),
        Some("0|com.app|1|null|10".into()),
        r#"[{"title":"Reply","reply":true}]"#.into(),
    );
    // And its removal (likewise a no-op without a subscriber).
    phone.share_app_notification_removed("com.app".into(), "0|com.app|1|null|10".into());

    // And the phone asks the desktop's.
    phone.request_status(desktop.node_id()).unwrap();
    let st = events.wait_for("device-status-event", |_| true);
    assert_eq!(st["kind"], "device_status");
    assert_eq!(st["from"], desktop.node_id().as_str());

    // The computer's sound on the phone: the phone learns the desktop sends
    // its sound, listens, and gets its frames as bytes (`on_audio_frame`).
    desktop.engine.set_audio_roles(true, true);
    phone.set_audio_roles(true, true);
    assert!(!phone.audio_source(desktop.node_id()));
    phone.request_status(desktop.node_id()).unwrap();
    events.wait_for("device-status-event", |v| {
        v["status"]["audio_source"] == true
    });
    assert!(phone.audio_source(desktop.node_id()));
    phone.audio_listen(desktop.node_id(), true).unwrap();
    desktop
        .sink
        .wait_until(Duration::from_secs(10), |e| match e {
            mdcore::events::CoreEvent::AudioListen { on: true, .. } => Some(()),
            _ => None,
        })
        .expect("the listen arrived");
    desktop
        .engine
        .audio_frame_to(&[1, 0, 2, 0], 48_000, 2, std::slice::from_ref(&id.node_id))
        .unwrap();
    let frame = events.wait_for("audio-frame", |_| true);
    assert_eq!(frame["from"], desktop.node_id().as_str());
    assert_eq!(
        (frame["rate"].clone(), frame["channels"].clone()),
        (48_000.into(), 2.into())
    );
    assert_eq!(frame["pcm"], serde_json::json!([1, 0, 2, 0]));
    phone.audio_listen(desktop.node_id(), false).unwrap();
    assert!(matches!(
        phone.audio_listen("nobody".into(), true),
        Err(MdError::PeerNotFound)
    ));

    // Files: the desktop sends the phone a file; it lands in the phone's
    // download dir and the listener hears `file-received`.
    let inbox = dir.join("inbox");
    std::fs::create_dir_all(&inbox).unwrap();
    phone.set_download_dir(inbox.to_string_lossy().into_owned());
    let src = dir.join("hello.txt");
    let body: Vec<u8> = (0..200_000u32).map(|i| (i % 251) as u8).collect();
    std::fs::write(&src, &body).unwrap();
    let fid = desktop
        .engine
        .send_file(&id.node_id, src.to_str().unwrap())
        .unwrap();
    let got = events.wait_for("file-received", |v| v["id"] == fid.as_str());
    assert_eq!(got["kind"], "file_received");
    assert_eq!(got["from"], desktop.node_id().as_str());
    assert_eq!(got["name"], "hello.txt");
    assert_eq!(got["size"], body.len() as u64);
    assert_eq!(std::fs::read(got["path"].as_str().unwrap()).unwrap(), body);
    let prog = events.wait_for("file-progress", |v| v["id"] == fid.as_str());
    assert_eq!(prog["incoming"], true);

    // ...and the phone sends one back: `file-sent` once the desktop has it.
    let desk_inbox = dir.join("desk-inbox");
    std::fs::create_dir_all(&desk_inbox).unwrap();
    desktop
        .engine
        .set_download_dir(desk_inbox.to_str().unwrap());
    let out = phone
        .send_file(desktop.node_id(), src.to_string_lossy().into_owned())
        .unwrap();
    let sent = events.wait_for("file-sent", |v| v["id"] == out.as_str());
    assert_eq!(sent["kind"], "file_sent");
    assert_eq!(sent["node_id"], desktop.node_id().as_str());
    // Unknown devices are typed errors; cancelling an unknown id is a no-op.
    assert!(matches!(
        phone.send_file("nobody".into(), src.to_string_lossy().into_owned()),
        Err(MdError::PeerNotFound)
    ));
    phone.cancel_file("no-such-transfer".into());
    let _ = std::fs::remove_dir_all(dir);
}
