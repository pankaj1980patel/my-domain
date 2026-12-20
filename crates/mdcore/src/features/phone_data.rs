//! A phone's text messages, call history and contacts, for a computer to
//! show (and to text from the phone). The core carries the messages and
//! checks who may ask; the host app (Android: the SMS, call log and
//! contacts providers, `SmsManager`) reads and sends.
//!
//!   phone_data_get { from, req, what, args }          asker → phone
//!   phone_data     { from, req, what, items, next?, error? }
//!                                                      phone → asker
//!
//! `what`:
//!  - `sms_threads`: conversations, newest first (`args`: `offset`,
//!    `limit`);
//!  - `sms_thread`: one conversation's messages, newest first (`thread`,
//!    `offset`, `limit`);
//!  - `call_log`: calls, newest first (`offset`, `limit`);
//!  - `contacts`: people with a phone number (`query`, `offset`, `limit`);
//!  - `sms_send`: send a text (`to`, `body`); `items` is empty on success.
//!
//!   phone_data_changed { from }                       phone → asker
//!
//! The phone says this when its texts, calls or contacts changed (the host
//! debounces), to the devices allowed `phone` *always* that have a live
//! link; they ask again for what they show. A computer that has seen one
//! from a phone stops polling it; an older phone never sends it.
//!
//! Only from a device allowed `phone` here (`features::perms`): one that
//! isn't is answered "not allowed" and the owner is asked (Allow once /
//! Always / Don't allow). A device whose host never said it has these
//! (`Engine::set_phone_data_enabled`) answers "not on this device" itself.
//!
//! Both ways go over the live link only, never the outbox: a list is
//! asked again if it's lost, and a text is sent once or not at all (it
//! never goes out minutes later). What the phone sends is at most
//! `MAX_REPLY` bytes of items.

use std::sync::atomic::{AtomicBool, Ordering};

use serde_json::{json, Value};

use crate::engine::NetCtx;
use crate::events::CoreEvent;
use crate::platform::Platform;

use super::perms::Perm;
use super::{ControlHandler, ControlMsg};

/// What can be asked for.
pub const KINDS: [&str; 5] = [
    "sms_threads",
    "sms_thread",
    "call_log",
    "contacts",
    "sms_send",
];
/// Most items in one page.
pub const MAX_PAGE: u64 = 200;
/// Most bytes of items in one answer (a frame must fit any link).
pub const MAX_REPLY: usize = 512 * 1024;
/// Longest text sent, in characters (a few SMS parts' worth more is still
/// one message to the phone, which splits it). Characters, not bytes: a
/// Hindi or emoji text is as long as it looks.
pub const MAX_SMS: usize = 2000;
/// Texts one computer may send through a phone: at most this many...
const SMS_BURST: usize = 10;
/// ...in this long.
const SMS_WINDOW: std::time::Duration = std::time::Duration::from_secs(600);
/// Longest phone number or contact search.
const MAX_FIELD: usize = 64;

/// The phone's side: whether the host reads these.
#[derive(Default)]
pub struct PhoneData {
    pub enabled: AtomicBool,
    /// When each computer last sent a text (newest last), for the rate limit.
    sent: std::sync::Mutex<std::collections::HashMap<String, Vec<std::time::Instant>>>,
}

impl PhoneData {
    /// May `node` send another text now? Counts it if so.
    fn may_send(&self, node: &str) -> bool {
        let now = std::time::Instant::now();
        let mut all = self.sent.lock().unwrap_or_else(|e| e.into_inner());
        let times = all.entry(node.to_string()).or_default();
        times.retain(|t| now.duration_since(*t) < SMS_WINDOW);
        if times.len() >= SMS_BURST {
            return false;
        }
        times.push(now);
        true
    }
}

fn me<P: Platform>(ctx: &NetCtx<P>) -> String {
    ctx.identity.lock().node_id.clone()
}

/// The arguments the phone gets, checked and bounded: only the fields
/// `what` uses.
pub fn clean_args(what: &str, args: &Value) -> Option<Value> {
    let page = |a: &Value| {
        let offset = a["offset"].as_u64().unwrap_or(0).min(1_000_000);
        let limit = a["limit"].as_u64().unwrap_or(50).clamp(1, MAX_PAGE);
        (offset, limit)
    };
    let field = |v: &Value| -> Option<String> {
        let s = v.as_str()?.trim();
        (!s.is_empty() && s.len() <= MAX_FIELD && !s.chars().any(char::is_control))
            .then(|| s.to_string())
    };
    Some(match what {
        "sms_threads" | "call_log" => {
            let (offset, limit) = page(args);
            json!({ "offset": offset, "limit": limit })
        }
        "sms_thread" => {
            let thread = args["thread"].as_str().filter(|t| is_id(t))?;
            let (offset, limit) = page(args);
            json!({ "thread": thread, "offset": offset, "limit": limit })
        }
        "contacts" => {
            let (offset, limit) = page(args);
            let query = field(&args["query"]).unwrap_or_default();
            json!({ "query": query, "offset": offset, "limit": limit })
        }
        "sms_send" => {
            let to = field(&args["to"]).filter(|t| is_number(t))?;
            let body = args["body"].as_str()?;
            if body.trim().is_empty() || body.chars().count() > MAX_SMS {
                return None;
            }
            json!({ "to": to, "body": body })
        }
        _ => return None,
    })
}

/// Row ids from the phone's providers: digits (and letters, `_`, `-`).
pub fn is_id(id: &str) -> bool {
    !id.is_empty()
        && id.len() <= 32
        && id
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || c == '_' || c == '-')
}

/// A number to text: digits with `+`, spaces, dashes, dots, brackets; or a
/// short sender name some services use (letters and digits).
pub fn is_number(n: &str) -> bool {
    n.chars().any(|c| c.is_ascii_alphanumeric())
        && n.chars()
            .all(|c| c.is_ascii_alphanumeric() || " +-().#*".contains(c))
}

/// Ask `node` for `what` (`args` as in the module docs). Returns the
/// request id; the answer is `CoreEvent::PhoneData` with the same `req`.
pub fn get<P: Platform>(
    ctx: &NetCtx<P>,
    node: &str,
    what: &str,
    args: &Value,
) -> crate::Result<String> {
    let args = clean_args(what, args).ok_or_else(|| {
        crate::error::CoreError::InvalidInput(format!("can't ask for {what} like that"))
    })?;
    let req = crate::transport::outbox::new_id();
    let m = json!({ "type": "phone_data_get", "from": me(ctx), "req": req, "what": what, "args": args });
    let name = ctx.identity.lock().name.clone();
    crate::transport::send_payload(ctx, &name, node, &m.to_string())?;
    Ok(req)
}

/// The phone's data changed: tell every device allowed `phone` always, over
/// its live link (never the outbox: a late note is no use).
pub fn changed<P: Platform>(ctx: &NetCtx<P>) {
    if !ctx.extras.phone_data.enabled.load(Ordering::Relaxed) {
        return;
    }
    let nodes: Vec<String> = ctx.peers.lock().keys().cloned().collect();
    let m = json!({ "type": "phone_data_changed", "from": me(ctx) }).to_string();
    let name = ctx.identity.lock().name.clone();
    for node in nodes {
        if super::perms::always(ctx, Perm::Phone, &node) && crate::transport::is_live(ctx, &node) {
            let _ = crate::transport::send_payload(ctx, &name, &node, &m);
        }
    }
}

/// Answer request `req` from `to` (the host's items, already JSON).
pub fn reply<P: Platform>(
    ctx: &NetCtx<P>,
    to: &str,
    req: &str,
    what: &str,
    items: Value,
    next: Option<u64>,
    error: Option<&str>,
) {
    let mut items = match items {
        Value::Array(a) => a,
        _ => Vec::new(),
    };
    // Fit the frame: the newest first, as many as fit.
    let mut size = 0;
    let mut cut = None;
    for (i, it) in items.iter().enumerate() {
        size += it.to_string().len() + 1;
        if size > MAX_REPLY {
            cut = Some(i);
            break;
        }
    }
    let mut next = next;
    if let Some(i) = cut {
        items.truncate(i);
        next = None;
    }
    let mut msg = json!({
        "type": "phone_data", "from": me(ctx), "req": req, "what": what, "items": items,
    });
    if let Some(n) = next {
        msg["next"] = n.into();
    }
    if let Some(e) = error {
        msg["error"] = e.into();
    }
    let name = ctx.identity.lock().name.clone();
    let _ = crate::transport::send_payload(ctx, &name, to, &msg.to_string());
}

pub struct PhoneDataHandler;

impl<P: Platform> ControlHandler<P> for PhoneDataHandler {
    fn kinds(&self) -> &'static [&'static str] {
        &["phone_data_get", "phone_data", "phone_data_changed"]
    }

    fn handle(&self, ctx: &NetCtx<P>, msg: &ControlMsg) {
        let from = msg.sender();
        if !super::known(ctx, &from) {
            return;
        }
        if msg.kind() == "phone_data_changed" {
            // The window asks again (`what` "changed": no request behind it).
            ctx.sink.emit(CoreEvent::PhoneData {
                from,
                req: "changed".into(),
                what: "changed".into(),
                items: Value::Array(vec![]),
                next: None,
                error: None,
            });
            return;
        }
        let what = msg.str("what");
        if !KINDS.contains(&what.as_str()) {
            return;
        }
        let req = msg.str("req");
        if !super::files::is_transfer_id(&req) {
            return;
        }
        match msg.kind() {
            "phone_data_get" => {
                let no = |why: &str| reply(ctx, &from, &req, &what, Value::Null, None, Some(why));
                if !ctx.extras.phone_data.enabled.load(Ordering::Relaxed) {
                    return no("not on this device");
                }
                if !super::perms::allowed(ctx, Perm::Phone, &from) {
                    super::perms::refuse(ctx, Perm::Phone, &from, false);
                    return no("not_allowed");
                }
                let Some(args) = clean_args(&what, &msg.json("args")) else {
                    return no("bad request");
                };
                if what == "sms_send" && !ctx.extras.phone_data.may_send(&from) {
                    return no("too_many");
                }
                ctx.sink.emit(CoreEvent::PhoneDataRequest {
                    from,
                    req,
                    what,
                    args,
                });
            }
            "phone_data" => {
                let items = match msg.json("items") {
                    v @ Value::Array(_) => v,
                    _ => Value::Array(vec![]),
                };
                ctx.sink.emit(CoreEvent::PhoneData {
                    from,
                    req,
                    what,
                    items,
                    next: msg.json("next").as_u64(),
                    error: msg.opt("error"),
                });
            }
            _ => {}
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_what_each_kind_uses_goes_through() {
        let a = clean_args("sms_threads", &json!({ "limit": 9999, "evil": 1 })).unwrap();
        assert_eq!(a, json!({ "offset": 0, "limit": MAX_PAGE }));
        assert!(clean_args("sms_thread", &json!({ "thread": "../x" })).is_none());
        assert_eq!(
            clean_args("sms_thread", &json!({ "thread": "42" })).unwrap()["thread"],
            "42"
        );
        assert!(clean_args("unknown", &json!({})).is_none());
        assert_eq!(clean_args("contacts", &json!({})).unwrap()["query"], "");
    }

    #[test]
    fn a_text_needs_a_number_and_words() {
        assert!(clean_args(
            "sms_send",
            &json!({ "to": "+91 98765-43210", "body": "hi" })
        )
        .is_some());
        assert!(clean_args("sms_send", &json!({ "to": "VM-HDFCBK", "body": "hi" })).is_some());
        assert!(clean_args("sms_send", &json!({ "to": "+91", "body": "  " })).is_none());
        assert!(clean_args("sms_send", &json!({ "to": "a;b", "body": "hi" })).is_none());
        assert!(clean_args(
            "sms_send",
            &json!({ "to": "123", "body": "x".repeat(MAX_SMS + 1) })
        )
        .is_none());
        assert!(clean_args("sms_send", &json!({ "to": "12\n3", "body": "hi" })).is_none());
        // Counted in characters: 1500 Hindi letters (4500 bytes) are fine.
        assert!(clean_args(
            "sms_send",
            &json!({ "to": "123", "body": "अ".repeat(1500) })
        )
        .is_some());
    }

    #[test]
    fn a_computer_may_send_only_so_many_texts() {
        let p = PhoneData::default();
        for _ in 0..SMS_BURST {
            assert!(p.may_send("a"));
        }
        assert!(!p.may_send("a"));
        assert!(p.may_send("b"));
    }
}
