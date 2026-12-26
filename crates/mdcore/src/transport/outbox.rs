//! Chat messages on their way to a peer: each one stays here until the peer
//! acknowledges it. A message sent with no link waits for one (the connect
//! ladder was started by the send); a message sent on a link that then died,
//! or was replaced (relay to direct), is sent again on the next link. The
//! receiver drops repeats by id, so resending is always safe. Like any
//! messenger, "not connected yet, try again" never reaches the user, and a
//! message isn't lost because a link changed under it.
//!
//! Bounded: at most `MAX_PER_PEER` messages per peer (the oldest are dropped),
//! and a message older than `MAX_AGE_SECS` is discarded instead of sent late.
//! A message dropped that way, or one that can never go (too large), is
//! reported with `CoreEvent::MessageExpired`, so the UI can mark it not sent.

use std::collections::{HashMap, VecDeque};
use std::sync::Arc;

use parking_lot::Mutex;

use super::{now_secs, send_plaintext};
use crate::engine::NetCtx;
use crate::events::CoreEvent;
use crate::model::Plaintext;
use crate::platform::Platform;

const MAX_PER_PEER: usize = 100;
/// How long a message waits for its peer (a phone may sleep for hours).
const MAX_AGE_SECS: u64 = 6 * 60 * 60;
/// Momentary requests (ring, flashlight, locate, keep awake) are only worth
/// doing now: a ring that sounds hours later, at night, is worse than none.
const MOMENTARY_MAX_AGE_SECS: u64 = 5 * 60;
/// Sent on a live link but not acknowledged this long after: send it again.
const RESEND_SECS: u64 = 10;
/// Ids remembered per sender, to drop repeats.
const SEEN_PER_PEER: usize = 256;

/// One message waiting for its acknowledgement.
pub struct Queued {
    at: u64,
    /// How long it may wait before it is dropped instead of sent.
    max_age: u64,
    /// When it last went out on a link (0 = not yet).
    sent_at: u64,
    id: String,
    from: String,
    text: String,
}

/// node_id -> messages not yet acknowledged, oldest first.
pub type Outbox = Arc<Mutex<HashMap<String, VecDeque<Queued>>>>;

/// sender node_id -> ids of the messages that arrived from it, newest last.
pub type Seen = Arc<Mutex<HashMap<String, VecDeque<String>>>>;

/// A fresh message id.
pub fn new_id() -> String {
    use rand_core::{OsRng, RngCore};
    let mut b = [0u8; 8];
    OsRng.fill_bytes(&mut b);
    b.iter().map(|x| format!("{x:02x}")).collect()
}

/// Keep `text` for `node_id` until it's acknowledged.
pub fn hold<P: Platform>(ctx: &NetCtx<P>, node_id: &str, id: &str, from: &str, text: &str) {
    let dropped = {
        let mut out = ctx.outbox.lock();
        let q = out.entry(node_id.to_string()).or_default();
        let dropped = if q.len() >= MAX_PER_PEER {
            q.pop_front().map(|m| m.id)
        } else {
            None
        };
        q.push_back(Queued {
            at: now_secs(),
            max_age: max_age_of(text),
            sent_at: 0,
            id: id.to_string(),
            from: from.to_string(),
            text: text.to_string(),
        });
        dropped
    };
    if let Some(id) = dropped {
        expired(ctx, node_id, vec![id]);
    }
}

/// How long `text` may wait: a short time for a momentary request (a ring or
/// one of a few device actions), the usual long wait for everything else
/// (chat, and lost mode, which is meant to arrive late).
fn max_age_of(text: &str) -> u64 {
    if !text.starts_with('{') {
        return MAX_AGE_SECS;
    }
    let Ok(v) = serde_json::from_str::<serde_json::Value>(text) else {
        return MAX_AGE_SECS;
    };
    let momentary = match v.get("type").and_then(|t| t.as_str()) {
        // A link opened (or a notification button pressed) hours later is
        // no longer wanted.
        Some("ring" | "open_url" | "notif_action") => true,
        Some("action") => matches!(
            v.get("name").and_then(|n| n.as_str()),
            Some(
                "flashlight"
                    | "locate"
                    | "keep_awake"
                    | "run"
                    | "lock"
                    | "media"
                    | "mute"
                    | "volume"
                    | "brightness"
                    | "slides"
                    | "ringer"
                    | "radio"
                    | "bt_connect"
                    | "bt_disconnect"
                    // Typing and presses: replayed later they land in
                    // whatever is in front then.
                    | "key"
                    | "text"
                    | "wifi"
                    | "screen_settings"
                    | "dial"
                    | "launch"
                    | "search"
                    | "screen_control"
                    | "storage_access"
            )
        ),
        _ => false,
    };
    if momentary {
        MOMENTARY_MAX_AGE_SECS
    } else {
        MAX_AGE_SECS
    }
}

/// Tell the UI these messages will never be sent.
fn expired<P: Platform>(ctx: &NetCtx<P>, node_id: &str, ids: Vec<String>) {
    for id in ids {
        ctx.sink.emit(CoreEvent::MessageExpired {
            node_id: node_id.to_string(),
            id,
        });
    }
}

/// Drop what waited too long, noting the ids in `gone`.
fn drop_old(q: &mut VecDeque<Queued>, now: u64, gone: &mut Vec<String>) {
    q.retain(|m| {
        let keep = now.saturating_sub(m.at) <= m.max_age;
        if !keep {
            gone.push(m.id.clone());
        }
        keep
    });
}

/// Expire what waited too long for any peer, linked or not, so the UI hears
/// "not sent" when it happens and not at the next link.
fn expire_old<P: Platform>(ctx: &NetCtx<P>) {
    let mut gone: Vec<(String, Vec<String>)> = Vec::new();
    {
        let now = now_secs();
        let mut out = ctx.outbox.lock();
        out.retain(|node, q| {
            let mut ids = Vec::new();
            drop_old(q, now, &mut ids);
            if !ids.is_empty() {
                gone.push((node.clone(), ids));
            }
            !q.is_empty()
        });
    }
    for (node, ids) in gone {
        expired(ctx, &node, ids);
    }
}

/// Send what's due for `node_id`, in order: messages not sent yet, ones sent
/// over `RESEND_SECS` ago, or (`all`, on a new link) everything unacknowledged.
/// Stops at the first failure (no link). Returns whether message `id` went out.
pub fn pump<P: Platform>(ctx: &NetCtx<P>, node_id: &str, all: bool, id: Option<&str>) -> bool {
    let mut gone: Vec<String> = Vec::new();
    // Held for the whole pass, so two pumps can't interleave and reorder.
    let mut out = ctx.outbox.lock();
    let Some(q) = out.get_mut(node_id) else {
        return false;
    };
    let now = now_secs();
    drop_old(q, now, &mut gone);
    let mut sent_it = false;
    let mut i = 0;
    while i < q.len() {
        let m = &mut q[i];
        let due = all || m.sent_at == 0 || now.saturating_sub(m.sent_at) >= RESEND_SECS;
        if !due {
            i += 1;
            continue;
        }
        let pt = Plaintext {
            from: m.from.clone(),
            text: m.text.clone(),
            id: Some(m.id.clone()),
            ack: None,
        };
        match send_plaintext(ctx, node_id, &pt) {
            Ok(()) => {}
            // This message can never go (too large): drop it, so it doesn't
            // block the ones behind it.
            Err(crate::CoreError::InvalidInput(_)) => {
                gone.push(m.id.clone());
                q.remove(i);
                continue;
            }
            // No link: the rest waits.
            Err(_) => break,
        }
        m.sent_at = now;
        sent_it |= id == Some(m.id.as_str());
        i += 1;
    }
    if q.is_empty() {
        out.remove(node_id);
    }
    drop(out);
    expired(ctx, node_id, gone);
    sent_it
}

/// `node_id` just got a link (new, or upgraded): send everything it hasn't
/// acknowledged. Runs on its own thread (we're called while a link is being
/// registered).
pub fn flush<P: Platform>(ctx: &NetCtx<P>, node_id: &str) {
    if !ctx.outbox.lock().contains_key(node_id) {
        return;
    }
    let (ctx, node) = (ctx.clone(), node_id.to_string());
    std::thread::spawn(move || {
        pump(&ctx, &node, true, None);
    });
}

/// Resend overdue messages to every peer that has a link. Called on a timer.
///
/// A message sent on a link and still unacknowledged `RESEND_SECS` later
/// means the link is dead even if it looks alive: a phone whose CPU went to
/// sleep with the screen off neither answers nor closes it, and QUIC only
/// notices after its idle timeout. So instead of resending into it, close
/// it and reconnect; the connect ladder wakes the device by push, and the
/// new link gets everything unacknowledged.
pub fn retry_due<P: Platform>(ctx: &NetCtx<P>) {
    expire_old(ctx);
    let nodes: Vec<String> = ctx.outbox.lock().keys().cloned().collect();
    heard_forget_others(&nodes);
    for node in nodes {
        // Only a live link: a relay route still waiting for the peer's
        // hello would swallow the resend and look dead after 10 s, and the
        // reconnect would push the (maybe switched off) device again.
        if !ctx.ws_conns.lock().contains_key(&node) || !super::is_live(ctx, &node) {
            continue;
        }
        let silent = peer_silent(ctx, &node);
        if unanswered(ctx, &node) && silent {
            crate::engine::reconnect(ctx, &node);
        } else {
            // Slow to acknowledge, but the link still carries the peer's
            // packets: it is alive, so send the message again, not the link.
            pump(ctx, &node, false, None);
        }
    }
}

/// peer -> (UDP datagrams received on its QUIC link when last looked, when
/// that count last changed). Sampled by `retry_due`.
static HEARD: Mutex<Option<HashMap<String, (u64, std::time::Instant)>>> = Mutex::new(None);

fn heard_forget_others(keep: &[String]) {
    if let Some(m) = HEARD.lock().as_mut() {
        m.retain(|k, _| keep.contains(k));
    }
}

/// Whether nothing has come from `node` for `RESEND_SECS`. Only a QUIC link
/// can say (its datagram count moves with every packet, acknowledgements
/// and keep-alives too); any other link counts as silent, as before.
fn peer_silent<P: Platform>(ctx: &NetCtx<P>, node: &str) -> bool {
    let Some(count) = ctx.quic.rx_datagrams(node) else {
        return true;
    };
    let now = std::time::Instant::now();
    let mut g = HEARD.lock();
    let m = g.get_or_insert_with(HashMap::new);
    match m.get_mut(node) {
        Some((was, at)) if *was == count => {
            now.duration_since(*at) >= std::time::Duration::from_secs(RESEND_SECS)
        }
        Some(entry) => {
            *entry = (count, now);
            false
        }
        None => {
            m.insert(node.to_string(), (count, now));
            false
        }
    }
}

/// Whether a message went out on a link `RESEND_SECS` ago or more without an
/// ack. Marks them all unsent, so this fires once per dead link.
fn unanswered<P: Platform>(ctx: &NetCtx<P>, node_id: &str) -> bool {
    let mut out = ctx.outbox.lock();
    let Some(q) = out.get_mut(node_id) else {
        return false;
    };
    let now = now_secs();
    let dead = q
        .iter()
        .any(|m| m.sent_at > 0 && now.saturating_sub(m.sent_at) >= RESEND_SECS);
    if dead {
        for m in q.iter_mut() {
            m.sent_at = 0;
        }
    }
    dead
}

/// `node_id` acknowledged message `id`. Returns whether it was waiting.
pub fn acked<P: Platform>(ctx: &NetCtx<P>, node_id: &str, id: &str) -> bool {
    let mut out = ctx.outbox.lock();
    let Some(q) = out.get_mut(node_id) else {
        return false;
    };
    let before = q.len();
    q.retain(|m| m.id != id);
    let found = q.len() != before;
    if q.is_empty() {
        out.remove(node_id);
    }
    found
}

/// Record that message `id` arrived from `node_id`. Returns false if it had
/// already arrived (a resend): don't show it twice.
pub fn first_arrival(seen: &Seen, node_id: &str, id: &str) -> bool {
    let mut seen = seen.lock();
    let ids = seen.entry(node_id.to_string()).or_default();
    if ids.iter().any(|x| x == id) {
        return false;
    }
    if ids.len() >= SEEN_PER_PEER {
        ids.pop_front();
    }
    ids.push_back(id.to_string());
    true
}

/// How many messages to `node_id` aren't acknowledged yet.
pub fn waiting<P: Platform>(ctx: &NetCtx<P>, node_id: &str) -> usize {
    ctx.outbox.lock().get(node_id).map_or(0, VecDeque::len)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_repeat_is_recognised_and_old_ids_are_forgotten() {
        let seen = Seen::default();
        assert!(first_arrival(&seen, "a", "1"));
        assert!(!first_arrival(&seen, "a", "1"));
        assert!(first_arrival(&seen, "b", "1"), "per sender");
        for i in 0..SEEN_PER_PEER {
            first_arrival(&seen, "a", &format!("x{i}"));
        }
        assert!(first_arrival(&seen, "a", "1"), "bounded memory");
    }

    #[test]
    fn ids_are_unique_hex() {
        let (a, b) = (new_id(), new_id());
        assert_ne!(a, b);
        assert_eq!(a.len(), 16);
        assert!(a.chars().all(|c| c.is_ascii_hexdigit()));
    }
}

#[cfg(test)]
mod age_tests {
    use super::*;

    #[test]
    fn momentary_requests_expire_fast() {
        assert_eq!(
            max_age_of(r#"{"type":"ring","from":"a"}"#),
            MOMENTARY_MAX_AGE_SECS
        );
        assert_eq!(
            max_age_of(r#"{"type":"action","name":"locate","args":null}"#),
            MOMENTARY_MAX_AGE_SECS
        );
        assert_eq!(
            max_age_of(r#"{"type":"action","name":"lost","args":{"on":true}}"#),
            MAX_AGE_SECS
        );
        for n in [
            "run",
            "lock",
            "media",
            "mute",
            "volume",
            "brightness",
            "slides",
            "ringer",
            "key",
            "text",
            "wifi",
            "dial",
        ] {
            let m = format!(r#"{{"type":"action","name":"{n}","args":null}}"#);
            assert_eq!(max_age_of(&m), MOMENTARY_MAX_AGE_SECS, "{n}");
        }
        assert_eq!(max_age_of("hello"), MAX_AGE_SECS);
    }
}
