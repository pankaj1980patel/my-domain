//! A device at a glance (`features::presence`): what both apps show comes
//! from the core, as `Presence` events and `presences()`, between two
//! engines over a real link.

// Test-only file: helpers unwrap freely, a panic IS the failure report.
#![allow(clippy::unwrap_used)]

use std::time::Duration;

use md_testkit::{TestNode, WAIT};
use mdcore::features::presence::{PresenceState, Route};
use mdcore::CoreEvent;

/// Wait until `on` hears `node` in `state` (`seen`: with a last seen;
/// the sink keeps every event, so the first, before any link, is skipped).
fn wait_state(
    on: &TestNode,
    node: &str,
    state: PresenceState,
    seen: bool,
    within: Duration,
) -> mdcore::features::presence::Presence {
    on.sink
        .wait_until(within, |e| match e {
            CoreEvent::Presence { node: n, presence }
                if n == node
                    && presence.state == state
                    && presence.last_seen_ago_s.is_some() == seen =>
            {
                Some(presence.clone())
            }
            _ => None,
        })
        .unwrap_or_else(|| panic!("never heard {state:?}"))
}

#[test]
fn a_link_makes_a_device_online_and_losing_it_offline_with_a_last_seen() {
    let phone = TestNode::start("presence-phone");
    let pc = TestNode::start("presence-pc");
    TestNode::pair(&phone, &pc);
    let pc_id = pc.node_id();

    phone.engine.connect(&pc_id).unwrap();
    assert!(
        phone.wait_connected(&pc, Duration::from_secs(10)).is_some(),
        "no link"
    );
    let up = wait_state(&phone, &pc_id, PresenceState::Online, false, WAIT);
    assert!(
        matches!(up.route, Some(Route::Lan | Route::Direct)),
        "route {:?}",
        up.route
    );
    assert_eq!(up.last_seen_ago_s, None);
    assert_eq!(
        phone.engine.presences()[&pc_id].state,
        PresenceState::Online
    );

    // The computer quits (a disconnect alone may be redialled from its side
    // at once): its link goes, and it's offline with a last seen.
    drop(pc);
    let down = wait_state(
        &phone,
        &pc_id,
        PresenceState::Offline,
        true,
        Duration::from_secs(30),
    );
    assert_eq!(down.route, None);
    assert_eq!(
        phone.engine.presences()[&pc_id].state,
        PresenceState::Offline
    );
}
