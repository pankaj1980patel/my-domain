//! See another device's screen: the viewer asks to watch, the watched
//! device sends small JPEG snapshots of its screen while it's watched. A
//! phone watches a computer (the desktop takes the snapshots with the OS's
//! screenshot tool), and a computer watches a phone (Android's screen
//! capture, after Android's own prompt every time). The core carries the
//! messages; the host apps take and show the snapshots.
//!
//!   screen_watch { from, on, cursor?, quality?, speed? }
//!                                      viewer → watched device
//!   screen_frame { from, seq, data }   watched device → viewer (data: base64 JPEG)
//!   screen_cursor { from, x, y, w, h } watched computer → viewer: where its
//!                                      pointer is (x, y in ten-thousandths
//!                                      of the screen; w, h the screen's
//!                                      size in its own pointer units)
//!   screen_offer { from, on }          phone → computer: "I'm sharing my
//!                                      screen with you, watch it" (`on`),
//!                                      or "I stopped" (`!on`)
//!
//! - A phone's owner can share its screen with a computer from the phone:
//!   once the capture runs, the phone offers it (`Engine::screen_offer`)
//!   and the computer starts watching as usual. Only to a computer whose
//!   status says `"screen_view": true`: an older one doesn't know
//!   `screen_offer` and would show it as a chat message.
//! - A phone shares with the computers its owner chose, not with whoever
//!   watches: `Engine::screen_frame_to` sends only to those.
//! - A watch lasts `WATCH_FOR` unless renewed: the phone renews it every
//!   `RENEW_EVERY` while it shows the screen, so a phone that went away
//!   (crashed, lost its link) stops the snapshots by itself.
//! - Only your own devices can watch (decrypted with your key, from a device
//!   in this one's list), and only a device allowed to see this screen
//!   (`features::perms`, "screen": off until allowed for that device; a
//!   phone's owner allows the computer when sharing with it). Otherwise
//!   the watch is refused: the viewer hears why (`perm_refused`), the
//!   owner is asked. Turning it off for a device ends its watch. The host
//!   shows when a device starts watching (`CoreEvent::ScreenWatch`).
//! - Frames go only over a live link, never queued: a stale picture of the
//!   screen is worth nothing. One that's too big (`MAX_FRAME_BYTES`) isn't
//!   sent.
//! - To a device whose QUIC link reads binary media frames, a frame goes as
//!   one (the JPEG's bytes, not base64 twice over; `transport::media`); it
//!   arrives as the same `CoreEvent::ScreenFrame`.
//! - A viewer may ask for a picture `quality` ("low", "medium", "high")
//!   and `speed` ("slow", "normal", "fast": how often one comes) in its
//!   `screen_watch`; with several watching, the best asked for wins
//!   (`wants`). Not said: medium and normal.
//! - The pictures leave the pointer out: a viewer draws its own, where
//!   `screen_cursor` says it is, many times a second (pictures come a few
//!   times a second). Only to a viewer that asked for it (`cursor: true`
//!   in its `screen_watch`): an older one would show it as a chat message.
//! - Video: a viewer that can play H.264 says `video: "h264"` in its
//!   `screen_watch`. While everyone a phone shares with said so, the phone
//!   sends video instead of snapshots (`Engine::screen_video_to`): a
//!   binary record of kind 5 (`transport::media`), or over a link without
//!   those, `screen_video { from, seq, ts, key, w, h, data }` (base64).
//!   Each frame builds on the one before, so `seq` counts the video frames
//!   alone: a viewer that misses one (or starts late) asks for a key frame,
//!   `screen_key { from }`, and the phone makes one at once
//!   (`CoreEvent::ScreenKeyFrame`). Older viewers never say `video` and get
//!   snapshots, as before.
//! - A phone's camera rides the same messages with `source: "camera"`
//!   (`features::camera`), to devices that said they know it.

use std::collections::HashMap;
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{Duration, Instant};

use base64::Engine as _;
use parking_lot::Mutex;
use serde_json::json;

use crate::engine::NetCtx;
use crate::error::CoreError;
use crate::events::CoreEvent;
use crate::platform::Platform;
use crate::transport::media::{self, Sent};

use super::perms::Perm;
use super::rate;
use super::{ControlHandler, ControlMsg};

/// How long a watch lasts without being renewed.
pub const WATCH_FOR: Duration = Duration::from_secs(25);
/// How often a watching phone should renew (`Engine::screen_watch`).
pub const RENEW_EVERY: Duration = Duration::from_secs(10);
/// Largest snapshot sent, in bytes of JPEG.
pub const MAX_FRAME_BYTES: usize = 600 * 1024;
/// Largest video frame sent, in bytes of H.264 (a key frame is the big one).
pub const MAX_VIDEO_BYTES: usize = 1024 * 1024;
/// The only video a viewer can ask for now.
pub const VIDEO_CODEC: &str = "h264";

/// Both sides: who's watching this screen, and the snapshot counter.
#[derive(Default)]
pub struct Screen {
    /// Watching device -> when its watch ends.
    watchers: Mutex<HashMap<String, Instant>>,
    /// Watchers that read `screen_cursor`.
    cursor: Mutex<std::collections::HashSet<String>>,
    /// Watcher -> the quality and speed it asked for (0 low/slow, 1, 2).
    wants: Mutex<HashMap<String, (u8, u8)>>,
    /// Watchers that play video (`video: "h264"`).
    video: Mutex<std::collections::HashSet<String>>,
    seq: AtomicU64,
    /// Counts the video frames alone (a gap means one was missed).
    video_seq: AtomicU64,
}

/// `node` may no longer see this screen: its watch ends now.
pub(crate) fn drop_watcher<P: Platform>(ctx: &NetCtx<P>, node: &str) {
    let was = ctx.extras.screen.watchers.lock().remove(node).is_some();
    if was {
        ctx.sink.emit(CoreEvent::ScreenWatch {
            from: node.to_string(),
            on: false,
        });
    }
}

/// The devices watching this screen now (expired watches are dropped).
pub fn watchers<P: Platform>(ctx: &NetCtx<P>) -> Vec<String> {
    let now = Instant::now();
    let (list, expired) = {
        let mut w = ctx.extras.screen.watchers.lock();
        let expired: Vec<String> = w
            .iter()
            .filter(|(_, until)| **until <= now)
            .map(|(n, _)| n.clone())
            .collect();
        w.retain(|_, until| *until > now);
        let mut list: Vec<String> = w.keys().cloned().collect();
        list.sort();
        (list, expired)
    };
    for n in expired {
        super::perms::session_ended(ctx, Perm::Screen, &n);
    }
    list
}

/// Ask `node` to start (`on`) or stop sending its screen. Over the live link
/// only; with none, fails with `NoLink`.
pub fn watch<P: Platform>(ctx: &NetCtx<P>, node: &str, on: bool) -> crate::Result<()> {
    watch_with(ctx, node, on, None, false)
}

/// The levels, worst to best.
const QUALITIES: [&str; 3] = ["low", "medium", "high"];
const SPEEDS: [&str; 3] = ["slow", "normal", "fast"];

fn level(names: &[&str; 3], s: &str) -> Option<u8> {
    names.iter().position(|n| *n == s).map(|i| i as u8)
}

/// As `watch`, asking for a picture `quality` and `speed` (see the module
/// notes; unknown names are refused), and saying this viewer plays `video`.
pub fn watch_with<P: Platform>(
    ctx: &NetCtx<P>,
    node: &str,
    on: bool,
    wants: Option<(&str, &str)>,
    video: bool,
) -> crate::Result<()> {
    if let Some((q, s)) = wants {
        if level(&QUALITIES, q).is_none() || level(&SPEEDS, s).is_none() {
            return Err(CoreError::InvalidInput(format!(
                "not a quality and speed: {q}, {s}"
            )));
        }
    }
    if !ctx.peers.lock().contains_key(node) {
        return Err(CoreError::PeerNotFound);
    }
    if !ctx.ws_conns.lock().contains_key(node) {
        if on {
            crate::engine::start_ladder(ctx, node);
        }
        return Err(CoreError::NoLink("not connected yet: connecting".into()));
    }
    let me = ctx.identity.lock().node_id.clone();
    send(ctx, node, &{
        let mut m = json!({ "type": "screen_watch", "from": me, "on": on, "cursor": true });
        if let Some((q, s)) = wants {
            m["quality"] = q.into();
            m["speed"] = s.into();
        }
        if video {
            m["video"] = VIDEO_CODEC.into();
        }
        m.to_string()
    })
}

/// The best quality and speed those watching now asked for ("medium",
/// "normal" when none did).
pub fn wants<P: Platform>(ctx: &NetCtx<P>) -> (String, String) {
    let now = watchers(ctx);
    let w = ctx.extras.screen.wants.lock();
    let (q, s) = now
        .iter()
        .map(|n| w.get(n).copied().unwrap_or((1, 1)))
        .fold(None, |best: Option<(u8, u8)>, (q, s)| {
            Some(best.map_or((q, s), |(bq, bs)| (bq.max(q), bs.max(s))))
        })
        .unwrap_or((1, 1));
    (
        QUALITIES[q as usize].to_string(),
        SPEEDS[s as usize].to_string(),
    )
}

/// Tell those watching (that read it) where this screen's pointer is: `x`,
/// `y` in ten-thousandths of the screen from the top left, `w` x `h` the
/// screen's size in pointer units. Returns how many it went to.
pub fn send_cursor<P: Platform>(ctx: &NetCtx<P>, x: u16, y: u16, w: u32, h: u32) -> usize {
    let mut to = watchers(ctx);
    {
        let want = ctx.extras.screen.cursor.lock();
        to.retain(|n| want.contains(n));
    }
    if to.is_empty() {
        return 0;
    }
    let me = ctx.identity.lock().node_id.clone();
    let msg =
        json!({ "type": "screen_cursor", "from": me, "x": x, "y": y, "w": w, "h": h }).to_string();
    to.iter()
        .filter(|n| ctx.ws_conns.lock().contains_key(*n))
        .filter(|n| send(ctx, n, &msg).is_ok())
        .count()
}

/// Tell `node` this device shares its screen with it (`on`: watch it), or
/// stopped. Over the live link only; with none, fails with `NoLink`.
pub fn offer<P: Platform>(ctx: &NetCtx<P>, node: &str, on: bool) -> crate::Result<()> {
    if !ctx.peers.lock().contains_key(node) {
        return Err(CoreError::PeerNotFound);
    }
    if !ctx.ws_conns.lock().contains_key(node) {
        return Err(CoreError::NoLink("not connected".into()));
    }
    let me = ctx.identity.lock().node_id.clone();
    send(
        ctx,
        node,
        &json!({ "type": "screen_offer", "from": me, "on": on }).to_string(),
    )
}

/// Send a snapshot (`jpeg`) to everyone watching; returns how many got it.
pub fn send_frame<P: Platform>(ctx: &NetCtx<P>, jpeg: &[u8]) -> crate::Result<usize> {
    send_frame_to(ctx, jpeg, None)
}

/// Send a snapshot (`jpeg`) to those watching, and only to those in `only`
/// when given; returns how many got it.
pub fn send_frame_to<P: Platform>(
    ctx: &NetCtx<P>,
    jpeg: &[u8],
    only: Option<&[String]>,
) -> crate::Result<usize> {
    check_frame(jpeg)?;
    let mut to = watchers(ctx);
    if let Some(only) = only {
        to.retain(|n| only.contains(n));
    }
    if to.is_empty() {
        return Ok(0);
    }
    let seq = ctx.extras.screen.seq.fetch_add(1, Ordering::Relaxed);
    Ok(send_jpeg(ctx, &to, jpeg, seq, false))
}

/// A frame is 1 to `MAX_FRAME_BYTES` bytes of JPEG.
pub(super) fn check_frame(jpeg: &[u8]) -> crate::Result<()> {
    if jpeg.is_empty() || jpeg.len() > MAX_FRAME_BYTES {
        return Err(CoreError::InvalidInput(format!(
            "a snapshot must be 1 to {MAX_FRAME_BYTES} bytes, not {}",
            jpeg.len()
        )));
    }
    Ok(())
}

/// Send frame `seq` (`jpeg`) to each of `to`: a binary record where the
/// link reads them, else the JSON message. `camera`: a camera frame
/// (`features::camera`), its own record kind and `source` in the JSON.
/// Returns how many it went to.
pub(super) fn send_jpeg<P: Platform>(
    ctx: &NetCtx<P>,
    to: &[String],
    jpeg: &[u8],
    seq: u64,
    camera: bool,
) -> usize {
    let (width, height, quality) = (0, 0, 0);
    let header = media::Header {
        session: ctx.quic.media_session,
        seq,
        ts_ms: media::now_ms(),
        format: if camera {
            media::Format::Camera {
                width,
                height,
                quality,
            }
        } else {
            media::Format::Jpeg {
                width,
                height,
                quality,
            }
        },
    };
    // The JSON message, made only if a peer needs it.
    let mut msg: Option<String> = None;
    to.iter()
        .inspect(|n| super::nearby::sent(ctx, n))
        .filter(|n| match media::send(ctx, n, &header, jpeg) {
            Sent::Yes => true,
            Sent::Dropped => false,
            Sent::NotBinary => {
                let msg = msg.get_or_insert_with(|| {
                    let me = ctx.identity.lock().node_id.clone();
                    let mut m = json!({
                        "type": "screen_frame", "from": me, "seq": seq, "ts": header.ts_ms,
                        "data": base64::engine::general_purpose::STANDARD.encode(jpeg),
                    });
                    if camera {
                        m["source"] = super::camera::SOURCE.into();
                    }
                    m.to_string()
                });
                send(ctx, n, msg).is_ok()
            }
        })
        .count()
}

/// The devices watching now that play video.
pub fn video_watchers<P: Platform>(ctx: &NetCtx<P>) -> Vec<String> {
    let mut now = watchers(ctx);
    let v = ctx.extras.screen.video.lock();
    now.retain(|n| v.contains(n));
    now
}

/// Send a video frame (H.264, Annex B; `key`: one a decoder can start
/// from, its SPS and PPS first) of a `width` x `height` picture to those
/// watching that play video, only those in `only` when given; returns how
/// many it went to. Like snapshots, over a live link only, never queued.
pub fn send_video_to<P: Platform>(
    ctx: &NetCtx<P>,
    h264: &[u8],
    only: Option<&[String]>,
    width: u16,
    height: u16,
    key: bool,
) -> crate::Result<usize> {
    if h264.is_empty() || h264.len() > MAX_VIDEO_BYTES {
        return Err(CoreError::InvalidInput(format!(
            "a video frame must be 1 to {MAX_VIDEO_BYTES} bytes, not {}",
            h264.len()
        )));
    }
    let mut to = video_watchers(ctx);
    if let Some(only) = only {
        to.retain(|n| only.contains(n));
    }
    if to.is_empty() {
        return Ok(0);
    }
    rate::sending(ctx, &to);
    let seq = ctx.extras.screen.video_seq.fetch_add(1, Ordering::Relaxed);
    let header = media::Header {
        session: ctx.quic.media_session,
        seq,
        ts_ms: media::now_ms(),
        format: media::Format::H264 { width, height, key },
    };
    let mut msg: Option<String> = None;
    Ok(to
        .iter()
        .inspect(|n| super::nearby::sent(ctx, n))
        .filter(|n| match media::send(ctx, n, &header, h264) {
            Sent::Yes => true,
            Sent::Dropped => {
                rate::dropped(ctx, n);
                false
            }
            Sent::NotBinary => {
                let msg = msg.get_or_insert_with(|| {
                    let me = ctx.identity.lock().node_id.clone();
                    json!({
                        "type": "screen_video", "from": me, "seq": seq, "ts": header.ts_ms,
                        "key": key, "w": width, "h": height,
                        "data": base64::engine::general_purpose::STANDARD.encode(h264),
                    })
                    .to_string()
                });
                send(ctx, n, msg).is_ok()
            }
        })
        .count())
}

/// Whether a viewer's video queue overflowed (its backlog was dropped) since
/// this was last called: the encoder should make a key frame now.
pub fn video_key_wanted<P: Platform>(ctx: &NetCtx<P>) -> bool {
    // Both asked (no short-circuit): each flag is cleared by being taken.
    let relay = crate::transport::relay::take_key_wanted(ctx);
    ctx.quic.take_video_key_wanted() | relay
}

/// Ask `node`, whose video this device plays, for a key frame (one was
/// missed, or the picture is starting).
pub fn ask_key_frame<P: Platform>(ctx: &NetCtx<P>, node: &str) -> crate::Result<()> {
    if !ctx.peers.lock().contains_key(node) {
        return Err(CoreError::PeerNotFound);
    }
    if !ctx.ws_conns.lock().contains_key(node) {
        return Err(CoreError::NoLink("not connected".into()));
    }
    let me = ctx.identity.lock().node_id.clone();
    send(
        ctx,
        node,
        &json!({ "type": "screen_key", "from": me }).to_string(),
    )
}

/// A video frame that came as a binary record from `from`: checked as the
/// JSON one, the same event.
pub(crate) fn deliver_video<P: Platform>(
    ctx: &NetCtx<P>,
    from: &str,
    seq: u64,
    ts_ms: u64,
    key: bool,
    width: u16,
    height: u16,
    h264: &[u8],
) {
    if h264.is_empty() || h264.len() > MAX_VIDEO_BYTES || !ctx.peers.lock().contains_key(from) {
        return;
    }
    ctx.sink.emit(CoreEvent::ScreenVideo {
        from: from.to_string(),
        seq,
        ts_ms,
        key,
        width,
        height,
        data: h264.to_vec(),
    });
}

/// A snapshot that came as a binary frame (`transport::media`) from `from`,
/// the link's peer: checked as the JSON one, the same event.
pub(crate) fn deliver<P: Platform>(ctx: &NetCtx<P>, from: &str, seq: u64, jpeg: &[u8]) {
    if jpeg.is_empty() || jpeg.len() > MAX_FRAME_BYTES || !ctx.peers.lock().contains_key(from) {
        return;
    }
    ctx.sink.emit(CoreEvent::ScreenFrame {
        from: from.to_string(),
        seq,
        jpeg: jpeg.to_vec(),
    });
}

fn send<P: Platform>(ctx: &NetCtx<P>, node: &str, msg: &str) -> crate::Result<()> {
    let name = ctx.identity.lock().name.clone();
    crate::transport::send_payload(ctx, &name, node, msg)
}

pub struct ScreenHandler;

impl<P: Platform> ControlHandler<P> for ScreenHandler {
    fn kinds(&self) -> &'static [&'static str] {
        &[
            "screen_watch",
            "screen_frame",
            "screen_offer",
            "screen_cursor",
            "screen_video",
            "screen_key",
        ]
    }

    fn handle(&self, ctx: &NetCtx<P>, msg: &ControlMsg) {
        let from = msg.sender();
        // Your own devices only: decrypted with your key (or it wouldn't be
        // here), and in this device's list.
        if from.is_empty() || !ctx.peers.lock().contains_key(&from) {
            return;
        }
        // The phone's camera (`features::camera`): its own watchers, offers
        // and frames. (An app from before reads these as about the screen,
        // which is why they only ever go to a device that says it knows.)
        if msg.kind() == "screen_frame" || msg.kind() == "screen_video" {
            super::nearby::received(ctx, &from, msg.json("ts").as_u64().unwrap_or(0));
        }
        if ctx.config.camera && msg.str("source") == super::camera::SOURCE {
            return super::camera::handle_screen(ctx, from, msg);
        }
        match msg.kind() {
            "screen_watch" => {
                let on = msg.json("on").as_bool().unwrap_or(false);
                if on && !super::perms::allowed(ctx, Perm::Screen, &from) {
                    super::perms::refuse(ctx, Perm::Screen, &from, true);
                    return;
                }
                if !on {
                    super::perms::session_ended(ctx, Perm::Screen, &from);
                }
                let started = {
                    let mut w = ctx.extras.screen.watchers.lock();
                    let now = Instant::now();
                    let was = w.get(&from).is_some_and(|until| *until > now);
                    if on {
                        w.insert(from.clone(), now + WATCH_FOR);
                    } else {
                        w.remove(&from);
                    }
                    was != on
                };
                {
                    let mut w = ctx.extras.screen.wants.lock();
                    let asked = level(&QUALITIES, msg.str("quality").as_str())
                        .zip(level(&SPEEDS, msg.str("speed").as_str()));
                    match asked {
                        Some(qs) if on => {
                            w.insert(from.clone(), qs);
                        }
                        _ => {
                            w.remove(&from);
                        }
                    }
                }
                {
                    let mut c = ctx.extras.screen.cursor.lock();
                    if on && msg.json("cursor").as_bool() == Some(true) {
                        c.insert(from.clone());
                    } else {
                        c.remove(&from);
                    }
                }
                {
                    let mut v = ctx.extras.screen.video.lock();
                    if on && msg.str("video") == VIDEO_CODEC {
                        v.insert(from.clone());
                    } else {
                        v.remove(&from);
                    }
                }
                // A renewal is not news.
                if started {
                    ctx.sink.emit(CoreEvent::ScreenWatch { from, on });
                }
            }
            // Whether to watch is the host's call (the desktop does, and
            // says so).
            "screen_offer" => ctx.sink.emit(CoreEvent::ScreenOffer {
                from,
                on: msg.json("on").as_bool().unwrap_or(false),
            }),
            "screen_cursor" => {
                let num = |k: &str| msg.json(k).as_u64().unwrap_or(0);
                let scale = u64::from(super::input::POINT_SCALE);
                ctx.sink.emit(CoreEvent::ScreenCursor {
                    from,
                    x: num("x").min(scale) as u16,
                    y: num("y").min(scale) as u16,
                    w: num("w").min(100_000) as u32,
                    h: num("h").min(100_000) as u32,
                });
            }
            "screen_video" => {
                let data = msg.str("data");
                if data.is_empty() || data.len() > MAX_VIDEO_BYTES * 4 / 3 + 4 {
                    return;
                }
                let Ok(data) = base64::engine::general_purpose::STANDARD.decode(data.as_bytes())
                else {
                    return;
                };
                let dim =
                    |k: &str| msg.json(k).as_u64().unwrap_or(0).min(u64::from(u16::MAX)) as u16;
                ctx.sink.emit(CoreEvent::ScreenVideo {
                    from,
                    seq: msg.json("seq").as_u64().unwrap_or(0),
                    ts_ms: msg.json("ts").as_u64().unwrap_or(0),
                    key: msg.json("key").as_bool().unwrap_or(false),
                    width: dim("w"),
                    height: dim("h"),
                    data,
                });
            }
            // Only from a device watching this screen.
            "screen_key" => {
                let watching = ctx
                    .extras
                    .screen
                    .watchers
                    .lock()
                    .get(&from)
                    .is_some_and(|until| *until > Instant::now());
                if watching {
                    rate::key_asked(ctx, &from);
                    ctx.sink.emit(CoreEvent::ScreenKeyFrame { from });
                }
            }
            "screen_frame" => {
                let data = msg.str("data");
                if data.is_empty() || data.len() > MAX_FRAME_BYTES * 4 / 3 + 4 {
                    return;
                }
                let Ok(data) = base64::engine::general_purpose::STANDARD.decode(data.as_bytes())
                else {
                    return;
                };
                ctx.sink.emit(CoreEvent::ScreenFrame {
                    from,
                    seq: msg.json("seq").as_u64().unwrap_or(0),
                    jpeg: data,
                });
            }
            _ => {}
        }
    }
}
