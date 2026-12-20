//! A device at a glance, worked out once here so both apps show the same
//! thing: its state in one word, how it's reached while online, when it was
//! last seen, and the icon drawn for it.
//!
//! * State. `online` (a link is up), `connecting` (a connect is running),
//!   `waking` (a push went to wake it), `asleep` (it didn't answer a push, or
//!   closed its link to save battery: it wakes when something needs it) or
//!   `offline` (nothing known, the push couldn't be sent, or the last
//!   connect failed). The apps say Online / Asleep / Offline, and show
//!   connecting and waking as progress.
//! * Route, while online: `lan` (QUIC on this network), `direct` (over the
//!   internet: QUIC, hole punching or WebRTC), `relay` (through the server,
//!   still end-to-end encrypted) or `bluetooth`.
//! * Last seen: when its link last went down (`features::links_map`), while
//!   it isn't online.
//! * Icon: what it said it is (`features::device_kind`), else a guess from
//!   its name ("pankaj aspirea32542" is a laptop, `icon_from_name`), else
//!   `"unknown"`. A label's icon, chosen by the user, still wins in the apps.
//!
//! The core sends `CoreEvent::Presence` for a device whenever any of these
//! changes (`refresh`, called where links, connects and kinds change), and
//! `all` answers for every device at once.

use std::collections::HashMap;

use parking_lot::Mutex;
use serde::Serialize;

use crate::engine::NetCtx;
use crate::events::CoreEvent;
use crate::platform::Platform;
use crate::transport::TransportKind;

use super::reconnect::DeviceReach;

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
#[cfg_attr(feature = "specta", derive(specta::Type))]
#[serde(rename_all = "snake_case")]
pub enum PresenceState {
    Online,
    Connecting,
    Waking,
    Asleep,
    Offline,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
#[cfg_attr(feature = "specta", derive(specta::Type))]
#[serde(rename_all = "snake_case")]
pub enum Route {
    Lan,
    Direct,
    Relay,
    Bluetooth,
}

/// A device at a glance (see the module docs).
#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
#[cfg_attr(feature = "specta", derive(specta::Type))]
pub struct Presence {
    pub state: PresenceState,
    pub route: Option<Route>,
    /// Seconds since its link went down; `None` while online or never seen.
    pub last_seen_ago_s: Option<u32>,
    pub icon: String,
}

/// The route of a live link of `kind` (`lan`: its address is on this
/// network).
pub fn route_of(kind: TransportKind, lan: bool) -> Route {
    match kind {
        TransportKind::Relay => Route::Relay,
        TransportKind::Ble => Route::Bluetooth,
        TransportKind::Quic if lan => Route::Lan,
        _ => Route::Direct,
    }
}

/// The state from what's known: `live` (a link is up), the reconnect
/// state's `reach`, and the last connect stage seen (`ConnectProgress`).
pub fn state_of(live: bool, reach: DeviceReach, stage: Option<&str>) -> PresenceState {
    if live {
        return PresenceState::Online;
    }
    match reach {
        DeviceReach::Connected => PresenceState::Online,
        DeviceReach::Waking => PresenceState::Waking,
        DeviceReach::Asleep => PresenceState::Asleep,
        DeviceReach::Unreachable | DeviceReach::Offline => match stage {
            None | Some("connected" | "failed" | "asleep" | "waking" | "idle") => {
                PresenceState::Offline
            }
            Some(_) => PresenceState::Connecting,
        },
    }
}

/// A guess at the icon from a device's name, for one that never said what
/// it is. `"unknown"` when the name says nothing.
pub fn icon_from_name(name: &str) -> &'static str {
    let n = name.to_lowercase();
    let words: Vec<&str> = n
        .split(|c: char| !c.is_alphanumeric())
        .filter(|w| !w.is_empty())
        .collect();
    let has = |ws: &[&str]| ws.iter().any(|w| n.contains(w));
    let word = |ws: &[&str]| ws.iter().any(|w| words.contains(w));
    if has(&["ipad", "tablet", "galaxy tab", "surface go"]) || word(&["tab"]) {
        return "tablet";
    }
    if has(&["macbook"]) {
        return "mac_laptop";
    }
    if has(&["imac"]) {
        return "imac";
    }
    if has(&["mac mini", "macmini", "mac studio", "macstudio"])
        || n.contains("mac pro") && !n.contains("macbook")
    {
        return "mac_desktop";
    }
    if has(&["iphone"]) {
        return "phone";
    }
    if has(&[
        "pixel", "galaxy", "oneplus", "redmi", "xiaomi", "poco", "oppo", "vivo", "realme", "moto",
        "nokia", "android", "phone",
    ]) || word(&["nothing"])
        || n.starts_with("sm-")
        || n.contains(" sm-")
    {
        return "android_phone";
    }
    if has(&[
        "aspire",
        "thinkpad",
        "ideapad",
        "latitude",
        "inspiron",
        "xps",
        "zenbook",
        "vivobook",
        "pavilion",
        "envy",
        "spectre",
        "elitebook",
        "probook",
        "nitro",
        "predator",
        "legion",
        "yoga",
        "surface",
        "chromebook",
        "laptop",
        "notebook",
    ]) || word(&["swift"])
    {
        return "laptop";
    }
    if has(&["desktop", "tower", "workstation", "optiplex"]) || word(&["pc", "nuc"]) {
        return "desktop";
    }
    "unknown"
}

/// The icon for a device that said `said` (its kind's icon) and is called
/// `name`.
pub fn icon_of(said: &str, name: &str) -> String {
    if !said.is_empty() && said != "unknown" {
        return said.to_string();
    }
    icon_from_name(name).to_string()
}

// ---------------------------------------------------------------------------
// State
// ---------------------------------------------------------------------------

#[derive(Default)]
pub struct PresenceStore {
    /// node -> the last connect stage seen.
    stage: Mutex<HashMap<String, String>>,
    /// node -> what was last sent, so only changes are.
    sent: Mutex<HashMap<String, Presence>>,
}

fn st<P: Platform>(ctx: &NetCtx<P>) -> &PresenceStore {
    &ctx.extras.presence
}

/// `node` as it is now.
pub fn of<P: Platform>(ctx: &NetCtx<P>, node: &str) -> Presence {
    let link = ctx.p2p_conns.lock().get(node).map(|c| (c.kind, c.addr));
    let reach = super::reconnect::reach(ctx, node);
    let stage = st(ctx).stage.lock().get(node).cloned();
    let state = state_of(link.is_some(), reach, stage.as_deref());
    let route = link.map(|(kind, addr)| route_of(kind, super::diag::is_lan(addr)));
    let last_seen_ago_s = if link.is_some() {
        None
    } else {
        super::links_map::last_seen(ctx, node).map(|t| {
            u32::try_from(crate::transport::now_secs().saturating_sub(t)).unwrap_or(u32::MAX)
        })
    };
    let name = ctx
        .peers
        .lock()
        .get(node)
        .map(|p| p.name.clone())
        .unwrap_or_default();
    let icon = icon_of(&super::device_kind::of(ctx, node).icon, &name);
    Presence {
        state,
        route,
        last_seen_ago_s,
        icon,
    }
}

/// Every known device, by node id.
pub fn all<P: Platform>(ctx: &NetCtx<P>) -> HashMap<String, Presence> {
    let nodes: Vec<String> = ctx.peers.lock().keys().cloned().collect();
    nodes
        .into_iter()
        .map(|n| (n.clone(), of(ctx, &n)))
        .collect()
}

/// A connect to `node` reached `stage`.
pub fn progress<P: Platform>(ctx: &NetCtx<P>, node: &str, stage: &str) {
    st(ctx)
        .stage
        .lock()
        .insert(node.to_string(), stage.to_string());
    refresh(ctx, node);
}

/// Something about `node` may have changed: tell the apps if it did.
pub fn refresh<P: Platform>(ctx: &NetCtx<P>, node: &str) {
    let now = of(ctx, node);
    // Last seen ticks on its own; only a state, route or icon change (or
    // the first time last seen is known) is news.
    let news = {
        let mut sent = st(ctx).sent.lock();
        let news = match sent.get(node) {
            Some(old) => {
                old.state != now.state
                    || old.route != now.route
                    || old.icon != now.icon
                    || old.last_seen_ago_s.is_none() != now.last_seen_ago_s.is_none()
            }
            None => true,
        };
        if news {
            sent.insert(node.to_string(), now.clone());
        }
        news
    };
    if news {
        ctx.sink.emit(CoreEvent::Presence {
            node: node.to_string(),
            presence: now,
        });
    }
}

/// Every device (the list changed).
pub fn refresh_all<P: Platform>(ctx: &NetCtx<P>) {
    let nodes: Vec<String> = ctx.peers.lock().keys().cloned().collect();
    for n in nodes {
        refresh(ctx, &n);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_live_link_is_online_whatever_else_was_said() {
        assert_eq!(
            state_of(true, DeviceReach::Asleep, Some("failed")),
            PresenceState::Online
        );
    }

    #[test]
    fn without_a_link_the_reach_and_the_connect_decide() {
        assert_eq!(
            state_of(false, DeviceReach::Waking, None),
            PresenceState::Waking
        );
        assert_eq!(
            state_of(false, DeviceReach::Asleep, Some("quic")),
            PresenceState::Asleep
        );
        assert_eq!(
            state_of(false, DeviceReach::Offline, Some("quic")),
            PresenceState::Connecting
        );
        assert_eq!(
            state_of(false, DeviceReach::Offline, Some("relay")),
            PresenceState::Connecting
        );
        assert_eq!(
            state_of(false, DeviceReach::Offline, Some("failed")),
            PresenceState::Offline
        );
        assert_eq!(
            state_of(false, DeviceReach::Unreachable, None),
            PresenceState::Offline
        );
        assert_eq!(
            state_of(false, DeviceReach::Offline, None),
            PresenceState::Offline
        );
    }

    #[test]
    fn routes() {
        assert_eq!(route_of(TransportKind::Quic, true), Route::Lan);
        assert_eq!(route_of(TransportKind::Quic, false), Route::Direct);
        assert_eq!(route_of(TransportKind::Punch, true), Route::Direct);
        assert_eq!(route_of(TransportKind::WebRtc, false), Route::Direct);
        assert_eq!(route_of(TransportKind::Relay, true), Route::Relay);
        assert_eq!(route_of(TransportKind::Ble, false), Route::Bluetooth);
    }

    #[test]
    fn icons_from_names() {
        assert_eq!(icon_from_name("pankaj aspirea32542"), "laptop");
        assert_eq!(icon_from_name("Pankajs MacBook Pro"), "mac_laptop");
        assert_eq!(icon_from_name("Mac mini"), "mac_desktop");
        assert_eq!(icon_from_name("Mac Pro"), "mac_desktop");
        assert_eq!(icon_from_name("Pixel 8"), "android_phone");
        assert_eq!(icon_from_name("SM-S918B"), "android_phone");
        assert_eq!(icon_from_name("Galaxy Tab S9"), "tablet");
        assert_eq!(icon_from_name("iPad"), "tablet");
        assert_eq!(icon_from_name("office pc"), "desktop");
        assert_eq!(icon_from_name("lab box"), "unknown");
        assert_eq!(icon_from_name("I2405"), "unknown");
    }

    #[test]
    fn what_it_said_wins_over_its_name() {
        assert_eq!(icon_of("android_phone", "lab box"), "android_phone");
        assert_eq!(icon_of("unknown", "Pixel 7"), "android_phone");
        assert_eq!(icon_of("", "lab ble"), "unknown");
    }
}
