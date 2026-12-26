//! Phone as touchpad and keyboard: the phone moves a computer's pointer,
//! clicks, scrolls, types text and presses a few keys. The core carries the
//! events; the computer's host app plays them back (desktop: `enigo`).
//!
//!   input { from, events: [InputEvent] }   phone → computer
//!
//! Each event is `{"kind": "move", "dx", "dy"}`, `{"kind": "click",
//! "button": "left" | "right" | "middle"}`, `{"kind": "scroll", "dx", "dy"}`,
//! `{"kind": "text", "text"}`, `{"kind": "key", "key": "enter" |
//! "backspace" | "left" | "right" | "up" | "down" | "esc"}` or
//! `{"kind": "gesture", "fingers": 3 | 4, "dir": "left" | "right" | "up" |
//! "down"}` (a multi-finger swipe; the computer picks its own shortcut),
//! `{"kind": "key_code", "code", "down"}` (any key by its USB HID usage
//! code, the phone's full keyboard; see `Engine::input_combo`),
//! `{"kind": "point", "x", "y"}` (the pointer to a spot on the screen, in
//! ten-thousandths of its width and height) or `{"kind": "button",
//! "button", "down"}` (a button held or let go: a drag, with points in
//! between).
//!
//! The other way round, a computer showing a phone's screen (see
//! `features::screen`) sends `{"kind": "tap", "x", "y"}` and `{"kind":
//! "swipe", "x", "y", "x2", "y2", "ms"}` (same spots as `point`) for the
//! phone to play with its Accessibility helper, while the phone shares its
//! screen with that computer and its owner allows control there; and
//! `text` and `key` (the computer's keyboard on that screen), which a phone
//! or TV takes the same way, while a computer wants "control" for them. A device
//! drops event kinds it doesn't know (older versions: these), one by one,
//! never the whole message, and never shows them as chat.
//!
//! - Only over a live link, never queued: a click or a key pressed minutes
//!   late, when a link finally came up, would do something you didn't mean.
//!   With no link, the send fails and the connect ladder starts, so the next
//!   one goes.
//! - Pointer moves and scrolls are batched: `Engine::input_move` and
//!   `Engine::input_scroll` add up and a sender thread (woken at once, not
//!   on a timer) sends what's pending, then waits `BATCH_EVERY` (one frame)
//!   collecting the next. Over QUIC they go as sealed DATAGRAMs
//!   (`media::Format::Input`, payload: dx, dy, scroll dx, scroll dy, each
//!   i16 big-endian, in pixels; the header's `seq` counts up), never behind
//!   file chunks on the stream; over other links as `input` messages.
//! - A hover or drag (`Engine::input_pointer`) goes the same way, but the
//!   newest spot replaces the one waiting: its datagram is x, y (u16
//!   big-endian, 4 bytes, so older receivers, which want 8, ignore it). A
//!   spot older than one already played, or than a message's `mseq`, is
//!   dropped.
//! - Everything else (click, text, key...) is reliable and ordered, sent
//!   ahead of bulk frames, with whatever moves are still pending folded in
//!   first and `mseq`: the `seq` of the last move datagram sent. The
//!   computer waits (at most `MSEQ_WAIT`) until it has seen datagrams up
//!   to `mseq` before playing the message, so a click lands after the moves
//!   that preceded it, even when the stream beat the datagrams.
//! - The computer plays back events only from your own devices (the message
//!   decrypted with your key, from a device in its list) and only from a
//!   device allowed to control it (`features::perms`, "control": off until
//!   allowed for that device). It arrives as `CoreEvent::Input`. Otherwise
//!   it's refused: the sender hears why (`perm_refused`), the owner is
//!   asked. Taps and swipes for a phone (`tap`, `swipe`) aren't this: the
//!   phone plays them only while it shares its screen with that computer
//!   and its owner allows control there.

use std::collections::HashMap;
use std::time::{Duration, Instant};

use std::sync::atomic::{AtomicU64, Ordering};

use parking_lot::{Condvar, Mutex};
use serde_json::json;

use crate::engine::NetCtx;
use crate::error::CoreError;
use crate::events::CoreEvent;
use crate::model::InputEvent;
use crate::platform::Platform;

use super::perms::Perm;
use super::{ControlHandler, ControlMsg};

/// After sending, how long moves and scrolls are collected before the next
/// send (about one frame at 120 Hz). The first one after a rest goes at once.
pub const BATCH_EVERY: Duration = Duration::from_millis(8);
/// How long the computer waits for move datagrams a click's `mseq` names
/// (they may be lost: then it plays the click anyway).
const MSEQ_WAIT: Duration = Duration::from_millis(15);
/// Most events in one message; more are dropped.
pub const MAX_EVENTS: usize = 64;
/// Longest typed text in one event, in characters.
pub const MAX_TEXT: usize = 500;
/// `InputEvent::Point` coordinates go from 0 to this (the far edge).
pub const POINT_SCALE: u16 = 10_000;
/// Longest `InputEvent::Swipe`, in milliseconds (a long press included).
pub const MAX_SWIPE_MS: u16 = 3_000;
/// How far a press on a phone's picture may wander (in ten-thousandths of
/// the picture) and still be a tap or a long press.
pub const PRESS_SLOP: u16 = 150;
/// A press held this long without moving is a long press.
pub const LONG_PRESS_MS: u32 = 500;
/// The shortest swipe sent (a flick faster than this is still a swipe).
pub const MIN_SWIPE_MS: u32 = 40;
/// Largest move or scroll in one event, in pixels either way.
pub const MAX_STEP: i32 = 4000;
/// The batching thread stops after this long with nothing to send.
const IDLE_STOP: Duration = Duration::from_secs(2);
/// With no link, the connect ladder starts at most this often per device.
const CONNECT_EVERY: Duration = Duration::from_secs(5);

/// Moves and scrolls added up for one device, not sent yet.
#[derive(Default)]
pub struct Pending {
    /// The newest spot for the pointer (a hover or drag).
    pub point: Option<(u16, u16)>,
    pub move_x: i32,
    pub move_y: i32,
    pub scroll_x: i32,
    pub scroll_y: i32,
}

impl Pending {
    /// As events (a move, a scroll, then the spot; zero ones left out).
    pub fn events(&self) -> Vec<InputEvent> {
        let mut out = Vec::new();
        if self.move_x != 0 || self.move_y != 0 {
            out.push(InputEvent::Move {
                dx: self.move_x.clamp(-MAX_STEP, MAX_STEP),
                dy: self.move_y.clamp(-MAX_STEP, MAX_STEP),
            });
        }
        if self.scroll_x != 0 || self.scroll_y != 0 {
            out.push(InputEvent::Scroll {
                dx: self.scroll_x.clamp(-MAX_STEP, MAX_STEP),
                dy: self.scroll_y.clamp(-MAX_STEP, MAX_STEP),
            });
        }
        if let Some((x, y)) = self.point {
            out.push(InputEvent::Point { x, y });
        }
        out
    }

    fn has_motion(&self) -> bool {
        self.move_x != 0 || self.move_y != 0 || self.scroll_x != 0 || self.scroll_y != 0
    }
}

#[derive(Default)]
struct Batch {
    pending: HashMap<String, Pending>,
    /// The `seq` of the last move datagram sent to each device.
    last_seq: HashMap<String, u64>,
    /// The batching thread is running.
    flushing: bool,
}

/// The touchpad's state: pending moves, and when connecting last started.
#[derive(Default)]
pub struct Input {
    batch: Mutex<Batch>,
    /// Wakes the batching thread when something is pending.
    wake: Condvar,
    /// Next datagram `seq` (starts from the clock, so a restart's moves
    /// are above the last run's).
    seq: AtomicU64,
    connecting: Mutex<HashMap<String, Instant>>,
    /// The highest move datagram `seq` seen from each device, and a bell
    /// for a message waiting on one.
    seen: Mutex<HashMap<String, u64>>,
    seen_bell: Condvar,
}

/// Taps and swipes for a phone's screen: the phone's own call (see the
/// module doc), not remote input.
fn for_a_phone(e: &InputEvent) -> bool {
    matches!(e, InputEvent::Tap { .. } | InputEvent::Swipe { .. })
}

/// What an event from a device not allowed control may still do here. On
/// a phone or TV (`android`), typed text, keys and drags too: Android plays
/// input only on the screen it shares, for a computer it shares with and has
/// allowed control there (`ScreenShare.onInput`), the same as taps. A
/// computer plays them on itself, so they need "control" there.
fn kept_without_control(e: &InputEvent, android: bool) -> bool {
    for_a_phone(e)
        || (android
            && matches!(
                e,
                InputEvent::Text { .. }
                    | InputEvent::Key { .. }
                    | InputEvent::Point { .. }
                    | InputEvent::Button { .. }
            ))
}

/// Whether this device is a phone or TV (until the app has said what it
/// is: no, as a computer).
fn on_android<P: Platform>(ctx: &NetCtx<P>) -> bool {
    super::device_kind::own(ctx).is_some_and(|k| k.os == "android")
}

/// Drop what `from` may not do here; a refusal is reported.
fn permitted<P: Platform>(ctx: &NetCtx<P>, from: &str, mut events: Vec<InputEvent>) -> Vec<InputEvent> {
    if !super::perms::allowed(ctx, Perm::Control, from) {
        let before = events.len();
        let android = on_android(ctx);
        events.retain(|e| kept_without_control(e, android));
        if events.len() < before {
            super::perms::refuse(ctx, Perm::Control, from, true);
        }
    }
    events
}

/// What a press on a phone's picture means, from where it went down
/// (`x`, `y`) to where it came up (`x2`, `y2`), in ten-thousandths of the
/// picture, held `ms` milliseconds: a tap where it barely moved and was
/// short, a long press (a swipe that stays put) where it barely moved and
/// was held, else a swipe.
pub fn press(x: u16, y: u16, x2: u16, y2: u16, ms: u32) -> InputEvent {
    let (x, y) = (x.min(POINT_SCALE), y.min(POINT_SCALE));
    let (x2, y2) = (x2.min(POINT_SCALE), y2.min(POINT_SCALE));
    let still = x.abs_diff(x2) <= PRESS_SLOP && y.abs_diff(y2) <= PRESS_SLOP;
    let max = u32::from(MAX_SWIPE_MS);
    let ms_of = |v: u32| u16::try_from(v.min(max)).unwrap_or(MAX_SWIPE_MS);
    match (still, ms >= LONG_PRESS_MS) {
        (true, false) => InputEvent::Tap { x, y },
        (true, true) => InputEvent::Swipe {
            x,
            y,
            x2: x,
            y2: y,
            ms: ms_of(ms),
        },
        (false, _) => InputEvent::Swipe {
            x,
            y,
            x2,
            y2,
            ms: ms_of(ms.max(MIN_SWIPE_MS)),
        },
    }
}

/// Events made safe to play back: at most `MAX_EVENTS`, moves and scrolls
/// within `MAX_STEP`, text without control characters and at most
/// `MAX_TEXT` long, gestures with three or four fingers, spots on the
/// screen within it and swipes at most `MAX_SWIPE_MS` long; empty ones
/// dropped.
pub fn clean(events: Vec<InputEvent>) -> Vec<InputEvent> {
    events
        .into_iter()
        .take(MAX_EVENTS)
        .filter_map(|e| match e {
            InputEvent::Move { dx, dy } | InputEvent::Scroll { dx, dy } if dx == 0 && dy == 0 => {
                None
            }
            InputEvent::Move { dx, dy } => Some(InputEvent::Move {
                dx: dx.clamp(-MAX_STEP, MAX_STEP),
                dy: dy.clamp(-MAX_STEP, MAX_STEP),
            }),
            InputEvent::Scroll { dx, dy } => Some(InputEvent::Scroll {
                dx: dx.clamp(-MAX_STEP, MAX_STEP),
                dy: dy.clamp(-MAX_STEP, MAX_STEP),
            }),
            InputEvent::Text { text } => {
                let text: String = text
                    .chars()
                    .filter(|c| !c.is_control())
                    .take(MAX_TEXT)
                    .collect();
                (!text.is_empty()).then_some(InputEvent::Text { text })
            }
            InputEvent::Gesture { fingers, .. } if !(3..=4).contains(&fingers) => None,
            // The keyboard page's codes only (up to the right GUI key).
            InputEvent::KeyCode { code, .. } if code == 0 || code > 0xE7 => None,
            InputEvent::Point { x, y } => Some(InputEvent::Point {
                x: x.min(POINT_SCALE),
                y: y.min(POINT_SCALE),
            }),
            InputEvent::Tap { x, y } => Some(InputEvent::Tap {
                x: x.min(POINT_SCALE),
                y: y.min(POINT_SCALE),
            }),
            InputEvent::Swipe { x, y, x2, y2, ms } => Some(InputEvent::Swipe {
                x: x.min(POINT_SCALE),
                y: y.min(POINT_SCALE),
                x2: x2.min(POINT_SCALE),
                y2: y2.min(POINT_SCALE),
                ms: ms.clamp(1, MAX_SWIPE_MS),
            }),
            other => Some(other),
        })
        .collect()
}

/// There's a route to `node`; if not, start connecting (at most every
/// `CONNECT_EVERY`) and say so.
fn need_link<P: Platform>(ctx: &NetCtx<P>, node: &str) -> crate::Result<()> {
    if !ctx.peers.lock().contains_key(node) {
        return Err(CoreError::PeerNotFound);
    }
    if ctx.ws_conns.lock().contains_key(node) {
        return Ok(());
    }
    let due = {
        let mut c = ctx.extras.input.connecting.lock();
        let due = c.get(node).is_none_or(|at| at.elapsed() >= CONNECT_EVERY);
        if due {
            c.insert(node.to_string(), Instant::now());
        }
        due
    };
    if due {
        crate::engine::start_ladder(ctx, node);
    }
    Err(CoreError::NoLink("not connected yet: connecting".into()))
}

/// Send `events` to `node` over its link now, ahead of bulk frames.
/// `mseq`: the last move datagram sent before them (see the module doc).
fn send_now<P: Platform>(
    ctx: &NetCtx<P>,
    node: &str,
    events: &[InputEvent],
    mseq: u64,
) -> crate::Result<()> {
    let (me, name) = {
        let id = ctx.identity.lock();
        (id.node_id.clone(), id.name.clone())
    };
    let mut msg = json!({ "type": "input", "from": me, "events": events });
    if mseq != 0 {
        msg["mseq"] = json!(mseq);
    }
    crate::transport::send_payload_urgent(ctx, &name, node, &msg.to_string())
}

/// `dx`, `dy`, scroll `dx`, `dy` as i16 big-endian (clamped).
pub fn datagram_payload(p: &Pending) -> [u8; 8] {
    let c = |v: i32| {
        i16::try_from(v.clamp(-MAX_STEP, MAX_STEP))
            .unwrap_or(0)
            .to_be_bytes()
    };
    let mut b = [0u8; 8];
    for (i, v) in [p.move_x, p.move_y, p.scroll_x, p.scroll_y]
        .into_iter()
        .enumerate()
    {
        b[i * 2..i * 2 + 2].copy_from_slice(&c(v));
    }
    b
}

/// The other way: (move, scroll) as events.
pub fn parse_datagram(payload: &[u8]) -> Option<Pending> {
    let b: &[u8; 8] = payload.get(..8)?.try_into().ok()?;
    let v = |i: usize| i32::from(i16::from_be_bytes([b[i * 2], b[i * 2 + 1]]));
    Some(Pending {
        point: None,
        move_x: v(0),
        move_y: v(1),
        scroll_x: v(2),
        scroll_y: v(3),
    })
}

/// A pointer spot's datagram: x, y as u16 big-endian. Shorter than a move's
/// on purpose (see the module doc).
pub fn point_payload(x: u16, y: u16) -> [u8; 4] {
    let (x, y) = (x.to_be_bytes(), y.to_be_bytes());
    [x[0], x[1], y[0], y[1]]
}

/// A move or spot datagram, as what it asks for.
fn parse_any(payload: &[u8]) -> Option<Pending> {
    match *payload {
        [a, b, c, d] => Some(Pending {
            point: Some((u16::from_be_bytes([a, b]), u16::from_be_bytes([c, d]))),
            ..Pending::default()
        }),
        _ => parse_datagram(payload),
    }
}

/// Send `events` now, after any moves and scrolls still pending for `node`.
pub fn send<P: Platform>(
    ctx: &NetCtx<P>,
    node: &str,
    events: Vec<InputEvent>,
) -> crate::Result<()> {
    let events = clean(events);
    if events.is_empty() {
        return Err(CoreError::InvalidInput("nothing to send".into()));
    }
    need_link(ctx, node)?;
    // Under the lock, so the sender thread is either done with its moves
    // (their `seq` is the last) or hasn't taken them (they're folded in).
    let (pending, mseq) = {
        let mut b = ctx.extras.input.batch.lock();
        (
            b.pending.remove(node),
            b.last_seq.get(node).copied().unwrap_or(0),
        )
    };
    let mut all = pending.map(|p| p.events()).unwrap_or_default();
    all.extend(events);
    send_now(ctx, node, &all, mseq)
}

/// Add a pointer move (`scroll` false) or a scroll to what's pending for
/// `node`; the sender thread is woken to send it at once.
pub fn add<P: Platform>(
    ctx: &NetCtx<P>,
    node: &str,
    dx: i32,
    dy: i32,
    scroll: bool,
) -> crate::Result<()> {
    need_link(ctx, node)?;
    if dx == 0 && dy == 0 {
        return Ok(());
    }
    queue(ctx, node, |p| {
        if scroll {
            p.scroll_x = p.scroll_x.saturating_add(dx);
            p.scroll_y = p.scroll_y.saturating_add(dy);
        } else {
            p.move_x = p.move_x.saturating_add(dx);
            p.move_y = p.move_y.saturating_add(dy);
        }
    });
    Ok(())
}

/// Put `node`'s pointer at a spot, lossily: only the newest one waiting is
/// sent (a hover, or a drag between its button events).
pub fn point<P: Platform>(ctx: &NetCtx<P>, node: &str, x: u16, y: u16) -> crate::Result<()> {
    need_link(ctx, node)?;
    queue(ctx, node, |p| {
        p.point = Some((x.min(POINT_SCALE), y.min(POINT_SCALE)));
    });
    Ok(())
}

/// Change what's pending for `node`, and wake (or start) the sender thread.
fn queue<P: Platform>(ctx: &NetCtx<P>, node: &str, change: impl FnOnce(&mut Pending)) {
    let start = {
        let mut b = ctx.extras.input.batch.lock();
        change(b.pending.entry(node.to_string()).or_default());
        !std::mem::replace(&mut b.flushing, true)
    };
    ctx.extras.input.wake.notify_one();
    if start {
        let c = ctx.clone();
        let ok = std::thread::Builder::new()
            .name("input-batch".into())
            .spawn(move || flush_loop(&c))
            .is_ok();
        if !ok {
            ctx.extras.input.batch.lock().flushing = false;
        }
    }
}

/// Send what's pending as DATAGRAMs (QUIC) or an `input` message, with
/// the batch lock held so a click can't slip between the `seq` and the send.
fn send_pending<P: Platform>(ctx: &NetCtx<P>, b: &mut Batch, node: &str, p: &Pending) {
    if crate::transport::media::binary_path(ctx, node) == Some(true) {
        let moved = p.has_motion().then(|| datagram_payload(p));
        let spot = p.point.map(|(x, y)| point_payload(x, y));
        let payloads = [moved.as_ref().map(|m| &m[..]), spot.as_ref().map(|s| &s[..])];
        if payloads
            .into_iter()
            .flatten()
            .all(|payload| send_datagram(ctx, b, node, payload))
        {
            return;
        }
    }
    // A link that died in between: these moves are stale anyway.
    let _ = send_now(ctx, node, &p.events(), 0);
}

/// One input DATAGRAM, numbered. A DATAGRAM can't be queued: when the link
/// won't take it, it's dropped (a late one is worth less). False when this
/// link has no datagrams at all.
fn send_datagram<P: Platform>(ctx: &NetCtx<P>, b: &mut Batch, node: &str, payload: &[u8]) -> bool {
    let counter = &ctx.extras.input.seq;
    let _ = counter.compare_exchange(
        0,
        crate::transport::media::now_ms().saturating_mul(1000),
        Ordering::Relaxed,
        Ordering::Relaxed,
    );
    let seq = counter.fetch_add(1, Ordering::Relaxed).max(1);
    let h = crate::transport::media::Header {
        session: 0,
        seq,
        ts_ms: crate::transport::media::now_ms(),
        format: crate::transport::media::Format::Input,
    };
    match crate::transport::media::send(ctx, node, &h, payload) {
        crate::transport::media::Sent::Yes => {
            b.last_seq.insert(node.to_string(), seq);
            true
        }
        crate::transport::media::Sent::Dropped => true,
        crate::transport::media::Sent::NotBinary => false,
    }
}

/// Sleep until something is pending, send it at once, then collect for
/// `BATCH_EVERY`; stop after `IDLE_STOP` with nothing (the next move
/// starts it again). Never spins: it waits on the bell.
fn flush_loop<P: Platform>(ctx: &NetCtx<P>) {
    let input = &ctx.extras.input;
    loop {
        {
            let mut b = input.batch.lock();
            if b.pending.is_empty() {
                let r = input.wake.wait_for(&mut b, IDLE_STOP);
                if b.pending.is_empty() {
                    if r.timed_out() {
                        b.flushing = false;
                        return;
                    }
                    continue;
                }
            }
            let due: Vec<(String, Pending)> = b.pending.drain().collect();
            for (node, p) in &due {
                send_pending(ctx, &mut b, node, p);
            }
        }
        std::thread::sleep(BATCH_EVERY);
    }
}

/// A move or spot datagram arrived from `from`: play it, if it's one of
/// your own devices and may do that here.
pub(crate) fn on_datagram<P: Platform>(ctx: &NetCtx<P>, from: &str, seq: u64, payload: &[u8]) {
    let Some(p) = parse_any(payload) else {
        return;
    };
    if from.is_empty() || !ctx.peers.lock().contains_key(from) {
        return;
    }
    // A spot from before what was played already would jump back.
    let stale = p.point.is_some() && seen_of(ctx, from) >= seq;
    if !stale {
        let events = permitted(ctx, from, clean(p.events()));
        if events.is_empty() {
            return;
        }
        ctx.sink.emit(CoreEvent::Input {
            from: from.to_string(),
            events,
        });
    }
    // After the emit: a message waiting on this `seq` plays after it.
    saw(ctx, from, seq);
}

fn seen_of<P: Platform>(ctx: &NetCtx<P>, from: &str) -> u64 {
    ctx.extras.input.seen.lock().get(from).copied().unwrap_or(0)
}

/// Datagrams up to `seq` from `from` are done with.
fn saw<P: Platform>(ctx: &NetCtx<P>, from: &str, seq: u64) {
    let input = &ctx.extras.input;
    let mut seen = input.seen.lock();
    let e = seen.entry(from.to_string()).or_insert(0);
    *e = (*e).max(seq);
    input.seen_bell.notify_all();
}

/// Wait (briefly) until move datagrams up to `mseq` have been played.
fn wait_for_moves<P: Platform>(ctx: &NetCtx<P>, from: &str, mseq: u64) {
    let input = &ctx.extras.input;
    let deadline = Instant::now() + MSEQ_WAIT;
    let mut seen = input.seen.lock();
    while seen.get(from).copied().unwrap_or(0) < mseq {
        if input.seen_bell.wait_until(&mut seen, deadline).timed_out() {
            break;
        }
    }
}

pub struct InputHandler;

impl<P: Platform> ControlHandler<P> for InputHandler {
    fn kinds(&self) -> &'static [&'static str] {
        &["input"]
    }

    fn handle(&self, ctx: &NetCtx<P>, msg: &ControlMsg) {
        let from = msg.sender();
        // Your own devices only: decrypted with your key (or it wouldn't be
        // here), and in this device's list.
        if from.is_empty() || !ctx.peers.lock().contains_key(&from) {
            return;
        }
        // Moves only come from a device allowed control (or drag a phone's
        // picture): one that isn't makes nobody wait (it can't hold this
        // thread with a made-up `mseq`).
        let mseq = msg.json("mseq").as_u64().filter(|_| {
            super::perms::allowed(ctx, Perm::Control, &from) || on_android(ctx)
        });
        if let Some(mseq) = mseq {
            wait_for_moves(ctx, &from, mseq);
        }
        let events: Vec<InputEvent> = match msg.json("events") {
            serde_json::Value::Array(list) => list
                .into_iter()
                .take(MAX_EVENTS)
                .filter_map(|e| serde_json::from_value(e).ok())
                .collect(),
            _ => return,
        };
        // A spot sent before this message, arriving after it, is stale.
        if let Some(mseq) = mseq {
            saw(ctx, &from, mseq);
        }
        let events = permitted(ctx, &from, clean(events));
        if !events.is_empty() {
            ctx.sink.emit(CoreEvent::Input { from, events });
        }
    }
}

#[cfg(test)]
mod tests {
    #[test]
    fn a_phone_takes_keys_without_control_a_computer_does_not() {
        use crate::model::{InputEvent, InputKey};
        let text = InputEvent::Text { text: "hi".into() };
        let key = InputEvent::Key { key: InputKey::Enter };
        let tap = InputEvent::Tap { x: 1, y: 2 };
        let click = InputEvent::Click { button: crate::model::MouseButton::Left };
        // A phone or TV: its screen share decides.
        assert!(super::kept_without_control(&text, true));
        assert!(super::kept_without_control(&key, true));
        assert!(super::kept_without_control(&tap, true));
        assert!(!super::kept_without_control(&click, true));
        // A computer: keys need "control".
        assert!(!super::kept_without_control(&text, false));
        assert!(!super::kept_without_control(&key, false));
        assert!(super::kept_without_control(&tap, false));
    }

    #[test]
    fn a_drag_is_button_events_on_the_wire_and_latest_spot_wins() {
        use crate::model::{InputEvent, MouseButton};
        let down = InputEvent::Button {
            button: MouseButton::Left,
            down: true,
        };
        let json = serde_json::to_value(&down).unwrap();
        assert_eq!(
            json,
            serde_json::json!({"kind": "button", "button": "left", "down": true})
        );
        assert_eq!(serde_json::from_value::<InputEvent>(json).unwrap(), down);
        // A phone or TV's share decides; a computer wants "control".
        let spot = InputEvent::Point { x: 1, y: 2 };
        for e in [&down, &spot] {
            assert!(super::kept_without_control(e, true));
            assert!(!super::kept_without_control(e, false));
        }
        // The spot's datagram: too short for a receiver that knows only
        // moves (it wants 8 bytes), so it ignores it.
        let payload = super::point_payload(10_000, 258);
        assert!(super::parse_datagram(&payload).is_none());
        assert_eq!(
            super::parse_any(&payload).unwrap().events(),
            [InputEvent::Point { x: 10_000, y: 258 }]
        );
        let moves = super::Pending {
            move_x: 3,
            ..Default::default()
        };
        assert_eq!(
            super::parse_any(&super::datagram_payload(&moves))
                .unwrap()
                .events(),
            [InputEvent::Move { dx: 3, dy: 0 }]
        );
    }

    #[test]
    fn key_codes_only_from_the_keyboard_page() {
        use crate::model::InputEvent::KeyCode;
        let got = super::clean(vec![
            KeyCode {
                code: 0xE3,
                down: true,
            },
            KeyCode {
                code: 0x06,
                down: true,
            },
            KeyCode {
                code: 0,
                down: true,
            },
            KeyCode {
                code: 0xE8,
                down: true,
            },
        ]);
        assert_eq!(
            got,
            vec![
                KeyCode {
                    code: 0xE3,
                    down: true
                },
                KeyCode {
                    code: 0x06,
                    down: true
                }
            ]
        );
        // It travels as `key_code`.
        let json = serde_json::to_value(KeyCode {
            code: 4,
            down: false,
        })
        .unwrap();
        assert_eq!(
            json,
            serde_json::json!({"kind": "key_code", "code": 4, "down": false})
        );
    }

    use super::*;
    use crate::model::{InputKey, MouseButton, SwipeDir};

    #[test]
    fn events_are_made_safe() {
        let long = "x".repeat(MAX_TEXT + 10);
        let got = clean(vec![
            InputEvent::Move { dx: 0, dy: 0 },
            InputEvent::Move { dx: 99_999, dy: -5 },
            InputEvent::Text {
                text: "hi\u{1b}[2J\nthere".into(),
            },
            InputEvent::Text {
                text: "\n\t".into(),
            },
            InputEvent::Text { text: long },
            InputEvent::Key {
                key: InputKey::Enter,
            },
        ]);
        assert_eq!(got.len(), 4);
        let swipes = clean(vec![
            InputEvent::Gesture {
                fingers: 2,
                dir: SwipeDir::Up,
            },
            InputEvent::Gesture {
                fingers: 4,
                dir: SwipeDir::Left,
            },
            InputEvent::Gesture {
                fingers: 9,
                dir: SwipeDir::Down,
            },
        ]);
        assert_eq!(
            swipes,
            [InputEvent::Gesture {
                fingers: 4,
                dir: SwipeDir::Left
            }]
        );
        assert_eq!(
            got[0],
            InputEvent::Move {
                dx: MAX_STEP,
                dy: -5
            }
        );
        assert_eq!(
            got[1],
            InputEvent::Text {
                text: "hi[2Jthere".into()
            }
        );
        assert!(matches!(&got[2], InputEvent::Text { text } if text.len() == MAX_TEXT));
        let many = vec![
            InputEvent::Click {
                button: MouseButton::Left
            };
            MAX_EVENTS * 2
        ];
        assert_eq!(clean(many).len(), MAX_EVENTS);
    }

    #[test]
    fn the_wire_form_is_tagged_by_kind() {
        let e = InputEvent::Click {
            button: MouseButton::Right,
        };
        assert_eq!(
            serde_json::to_value(&e).unwrap_or_default(),
            json!({"kind": "click", "button": "right"})
        );
        let back: InputEvent =
            serde_json::from_value(json!({"kind": "key", "key": "backspace"})).unwrap_or(e);
        assert_eq!(
            back,
            InputEvent::Key {
                key: InputKey::Backspace
            }
        );
        assert!(
            serde_json::from_value::<InputEvent>(json!({"kind": "key", "key": "f13"})).is_err()
        );
        assert_eq!(MouseButton::parse("left"), Some(MouseButton::Left));
        assert_eq!(MouseButton::parse("middle"), Some(MouseButton::Middle));
        assert_eq!(
            clean(vec![InputEvent::Point { x: 12_000, y: 5 }]),
            [InputEvent::Point {
                x: POINT_SCALE,
                y: 5
            }]
        );
        assert_eq!(
            serde_json::to_value(InputEvent::Gesture {
                fingers: 3,
                dir: SwipeDir::Up
            })
            .unwrap_or_default(),
            json!({"kind": "gesture", "fingers": 3, "dir": "up"})
        );
        assert_eq!(InputKey::parse("esc"), Some(InputKey::Esc));
        assert_eq!(InputKey::parse("Esc"), None);
    }

    #[test]
    fn taps_and_swipes_stay_on_the_screen() {
        assert_eq!(
            clean(vec![
                InputEvent::Tap { x: 65_000, y: 20 },
                InputEvent::Swipe {
                    x: 1,
                    y: 2,
                    x2: 40_000,
                    y2: 9_999,
                    ms: 0,
                },
                InputEvent::Swipe {
                    x: 5,
                    y: 5,
                    x2: 5,
                    y2: 5,
                    ms: 60_000,
                },
            ]),
            [
                InputEvent::Tap {
                    x: POINT_SCALE,
                    y: 20
                },
                InputEvent::Swipe {
                    x: 1,
                    y: 2,
                    x2: POINT_SCALE,
                    y2: 9_999,
                    ms: 1
                },
                InputEvent::Swipe {
                    x: 5,
                    y: 5,
                    x2: 5,
                    y2: 5,
                    ms: MAX_SWIPE_MS
                },
            ]
        );
        assert_eq!(
            serde_json::to_value(InputEvent::Swipe {
                x: 1,
                y: 2,
                x2: 3,
                y2: 4,
                ms: 250
            })
            .unwrap_or_default(),
            json!({"kind": "swipe", "x": 1, "y": 2, "x2": 3, "y2": 4, "ms": 250})
        );
        assert_eq!(
            serde_json::from_value::<InputEvent>(json!({"kind": "tap", "x": 7, "y": 8})).ok(),
            Some(InputEvent::Tap { x: 7, y: 8 })
        );
    }

    #[test]
    fn a_press_is_a_tap_a_long_press_or_a_swipe() {
        assert_eq!(
            press(5000, 2000, 5100, 1900, 120),
            InputEvent::Tap { x: 5000, y: 2000 }
        );
        assert_eq!(
            press(12_000, 0, 12_000, 0, 10),
            InputEvent::Tap {
                x: POINT_SCALE,
                y: 0
            }
        );
        let held = InputEvent::Swipe {
            x: 100,
            y: 100,
            x2: 100,
            y2: 100,
            ms: 800,
        };
        assert_eq!(press(100, 100, 120, 90, 800), held);
        assert!(matches!(
            press(100, 100, 100, 100, 60_000),
            InputEvent::Swipe {
                ms: MAX_SWIPE_MS,
                ..
            }
        ));
        assert_eq!(
            press(5000, 8000, 5000, 2000, 300),
            InputEvent::Swipe {
                x: 5000,
                y: 8000,
                x2: 5000,
                y2: 2000,
                ms: 300
            }
        );
        // A flick faster than the shortest swipe still swipes.
        assert!(matches!(
            press(1000, 5000, 9000, 5000, 5),
            InputEvent::Swipe { ms: 40, .. }
        ));
    }

    #[test]
    fn a_move_datagram_round_trips_and_is_clamped() {
        let p = Pending {
            point: None,
            move_x: -7,
            move_y: 30_000,
            scroll_x: 0,
            scroll_y: -120,
        };
        let back = parse_datagram(&datagram_payload(&p)).unwrap();
        assert_eq!(
            back.events(),
            [
                InputEvent::Move {
                    dx: -7,
                    dy: MAX_STEP
                },
                InputEvent::Scroll { dx: 0, dy: -120 }
            ]
        );
        assert!(parse_datagram(&[0; 7]).is_none());
    }

    #[test]
    fn pending_moves_become_one_move_and_one_scroll() {
        let p = Pending {
            point: None,
            move_x: 30,
            move_y: -4,
            scroll_x: 0,
            scroll_y: 120,
        };
        assert_eq!(
            p.events(),
            [
                InputEvent::Move { dx: 30, dy: -4 },
                InputEvent::Scroll { dx: 0, dy: 120 }
            ]
        );
        assert!(Pending::default().events().is_empty());
    }
}
