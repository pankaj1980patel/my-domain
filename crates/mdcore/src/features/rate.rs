//! How fast to encode the screen's video: an AIMD estimate per viewer,
//! driving the sender's encoder.
//!
//! - Cut (×0.7, at most once a second) on a dropped frame (the link's video
//!   queue overflowed or its backlog was dropped), a viewer asking for a key
//!   frame, lost packets, or the round trip rising well above its lowest.
//! - Raised 5% every 2 s while none of those happen, back to the host's own
//!   rate (`Engine::video_rate_max`).
//! - Through the server's relay: at most `RELAY_KBPS` and `RELAY_FPS`.
//! - The host has one encoder, so what it's told
//!   (`CoreEvent::VideoRate`) is the lowest any current viewer allows, and
//!   only when that moves by more than 10% (or gets back to its own rate).
//!
//! Looked at only as frames are sent (twice a second at most): a still
//! screen that sends nothing needs no estimate.

use std::collections::HashMap;
use std::time::{Duration, Instant};

use parking_lot::Mutex;

use crate::engine::NetCtx;
use crate::events::CoreEvent;
use crate::platform::Platform;
use crate::transport::TransportKind;

/// What an encoder should use at most.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct VideoRate {
    pub kbps: u32,
    pub fps: u32,
}

/// Assumed until the host says its own (`Engine::video_rate_max`).
const DEFAULT_MAX: VideoRate = VideoRate {
    kbps: 8_000,
    fps: 30,
};
const RELAY_KBPS: u32 = 600;
const RELAY_FPS: u32 = 15;
/// Below this a picture isn't worth sending.
const FLOOR_KBPS: f64 = 200.0;
const CUT: f64 = 0.7;
const RAISE: f64 = 1.05;
/// Between cuts: the encoder needs time to act on the last one.
const CUT_EVERY: Duration = Duration::from_secs(1);
const RAISE_EVERY: Duration = Duration::from_secs(2);
/// A new viewer asks for key frames while its player starts.
const KEY_GRACE: Duration = Duration::from_secs(3);
const TICK: Duration = Duration::from_millis(500);
/// Nothing sent for this long: what was learnt is out of date.
const STALE: Duration = Duration::from_secs(10);
/// Fewer packets than this say nothing about loss.
const LOSS_SAMPLE: u64 = 20;
/// Lost packets, in percent, that mean congestion (Wi-Fi loses a little).
const LOSS_PCT: u64 = 3;
/// A rise in round trip under this is jitter, not a queue.
const RTT_SLACK: Duration = Duration::from_millis(80);

/// The QUIC path's counters (none on other links).
#[derive(Clone, Copy)]
struct Path {
    rtt: Duration,
    lost: u64,
    sent: u64,
}

/// One viewer's estimate.
struct Estimate {
    born: Instant,
    /// Kbit/s while held back; `None`: the host's own rate.
    limit: Option<f64>,
    base_rtt: Option<Duration>,
    /// (lost, sent) at the last loss sample.
    counted: Option<(u64, u64)>,
    cut_at: Option<Instant>,
    raised_at: Instant,
    /// Since the last step.
    dropped: bool,
    key_asked: bool,
    relayed: bool,
}

impl Estimate {
    fn new(now: Instant) -> Self {
        Self {
            born: now,
            limit: None,
            base_rtt: None,
            counted: None,
            cut_at: None,
            raised_at: now,
            dropped: false,
            key_asked: false,
            relayed: false,
        }
    }

    /// The most this viewer may get of the host's `max`.
    fn top(&self, max: VideoRate) -> VideoRate {
        if !self.relayed {
            return max;
        }
        VideoRate {
            kbps: max.kbps.min(RELAY_KBPS),
            fps: max.fps.min(RELAY_FPS),
        }
    }

    fn rate(&self, max: VideoRate) -> VideoRate {
        let top = self.top(max);
        let kbps = self.limit.map_or(top.kbps, |l| (l.round() as u32).min(top.kbps));
        VideoRate { kbps, ..top }
    }

    /// Whether the path's counters show congestion since the last step.
    fn congested(&mut self, path: Path) -> bool {
        // The lowest round trip seen, creeping up so a new, longer path
        // isn't taken for a queue for ever.
        let base = self
            .base_rtt
            .map_or(path.rtt, |b| path.rtt.min(b.mul_f64(1.005)));
        self.base_rtt = Some(base);
        let slow = path.rtt > base + base.max(RTT_SLACK);
        let (lost0, sent0) = *self.counted.get_or_insert((path.lost, path.sent));
        // A new connection counts from zero again.
        if path.sent < sent0 {
            self.counted = Some((path.lost, path.sent));
            return slow;
        }
        let sent = path.sent - sent0;
        if sent < LOSS_SAMPLE {
            return slow;
        }
        self.counted = Some((path.lost, path.sent));
        slow || path.lost.saturating_sub(lost0) * 100 > sent * LOSS_PCT
    }

    fn step(&mut self, now: Instant, path: Option<Path>, max: VideoRate) {
        let lossy = path.is_some_and(|p| self.congested(p));
        let asked = std::mem::take(&mut self.key_asked) && now - self.born >= KEY_GRACE;
        let dropped = std::mem::take(&mut self.dropped);
        let top = f64::from(self.top(max).kbps);
        let kbps = self.limit.unwrap_or(top).min(top);
        if lossy || asked || dropped {
            if self.cut_at.is_none_or(|t| now - t >= CUT_EVERY) {
                self.limit = Some((kbps * CUT).max(FLOOR_KBPS.min(top)));
                self.cut_at = Some(now);
                self.raised_at = now;
            }
        } else if self.limit.is_some() && now - self.raised_at >= RAISE_EVERY {
            self.raised_at = now;
            self.limit = Some(kbps * RAISE).filter(|l| *l < top);
        }
    }
}

/// The viewers and what the host was last told.
#[derive(Default)]
struct Sender {
    max: Option<VideoRate>,
    told: Option<VideoRate>,
    viewers: HashMap<String, Estimate>,
    ticked: Option<Instant>,
}

impl Sender {
    fn max(&self) -> VideoRate {
        self.max.unwrap_or(DEFAULT_MAX)
    }

    /// The lowest any viewer allows, and which one.
    fn lowest(&self) -> Option<(&String, VideoRate)> {
        let max = self.max();
        self.viewers
            .iter()
            .map(|(n, e)| (n, e.rate(max)))
            .min_by_key(|(_, r)| (r.kbps, r.fps))
    }

    fn forget_stale(&mut self, now: Instant) {
        if self.ticked.is_some_and(|t| now - t > STALE) {
            self.viewers.clear();
            self.told = None;
        }
    }

    /// What to tell the host, if it moved enough.
    fn news(&mut self) -> Option<(String, VideoRate)> {
        let max = self.max();
        let (to, now) = self.lowest()?;
        let to = to.clone();
        let was = self.told.unwrap_or(max);
        let moved = now.fps != was.fps
            || now.kbps.abs_diff(was.kbps) * 10 > was.kbps
            || (now == max && was != max);
        moved.then(|| {
            self.told = Some(now);
            (to, now)
        })
    }
}

/// The estimates.
#[derive(Default)]
pub struct Rates {
    sender: Mutex<Sender>,
}

/// A video frame is about to go to `to`: look at their links.
pub(crate) fn sending<P: Platform>(ctx: &NetCtx<P>, to: &[String]) {
    let now = Instant::now();
    let news = {
        let mut s = ctx.extras.rates.sender.lock();
        if s.ticked.is_some_and(|t| now - t < TICK) {
            return;
        }
        s.forget_stale(now);
        s.ticked = Some(now);
        let max = s.max();
        s.viewers.retain(|n, _| to.contains(n));
        for node in to {
            let e = s
                .viewers
                .entry(node.clone())
                .or_insert_with(|| Estimate::new(now));
            e.relayed =
                ctx.p2p_conns.lock().get(node).map(|c| c.kind) == Some(TransportKind::Relay);
            let path = ctx
                .quic
                .path_stats(node)
                .filter(|_| !e.relayed)
                .map(|(rtt, lost, sent)| Path { rtt, lost, sent });
            e.step(now, path, max);
        }
        s.news()
    };
    if let Some((to, rate)) = news {
        ctx.sink.emit(CoreEvent::VideoRate {
            to,
            kbps: rate.kbps,
            fps: rate.fps,
        });
    }
}

fn mark<P: Platform>(ctx: &NetCtx<P>, node: &str, set: impl FnOnce(&mut Estimate)) {
    if let Some(e) = ctx.extras.rates.sender.lock().viewers.get_mut(node) {
        set(e);
    }
}

/// A frame for `node` was dropped: its link is slower than the video.
pub(crate) fn dropped<P: Platform>(ctx: &NetCtx<P>, node: &str) {
    mark(ctx, node, |e| e.dropped = true);
}

/// `node` asked for a key frame: it missed one.
pub(crate) fn key_asked<P: Platform>(ctx: &NetCtx<P>, node: &str) {
    mark(ctx, node, |e| e.key_asked = true);
}

/// The host's own rate; returns what to use right now.
pub(crate) fn set_max<P: Platform>(ctx: &NetCtx<P>, max: VideoRate) -> VideoRate {
    let mut s = ctx.extras.rates.sender.lock();
    s.forget_stale(Instant::now());
    s.max = Some(max);
    let now = s.lowest().map_or(max, |(_, r)| r);
    s.told = Some(now);
    now
}

#[cfg(test)]
mod tests {
    use super::*;

    const MAX: VideoRate = VideoRate {
        kbps: 4_000,
        fps: 30,
    };

    fn at(t: Instant, ms: u64) -> Instant {
        t + Duration::from_millis(ms)
    }

    fn path(rtt_ms: u64, lost: u64, sent: u64) -> Option<Path> {
        Some(Path {
            rtt: Duration::from_millis(rtt_ms),
            lost,
            sent,
        })
    }

    #[test]
    fn a_drop_cuts_once_a_second_and_a_clean_link_climbs_back() {
        let t = Instant::now();
        let mut e = Estimate::new(t);
        e.step(t, None, MAX);
        assert_eq!(e.rate(MAX), MAX);
        e.dropped = true;
        e.step(at(t, 500), None, MAX);
        assert_eq!(e.rate(MAX).kbps, 2_800);
        e.dropped = true;
        e.step(at(t, 1_000), None, MAX);
        assert_eq!(e.rate(MAX).kbps, 2_800, "too soon for another");
        e.step(at(t, 2_000), None, MAX);
        assert_eq!(e.rate(MAX).kbps, 2_800, "too soon to raise");
        e.step(at(t, 2_500), None, MAX);
        assert_eq!(e.rate(MAX).kbps, 2_940);
        for i in 2..12 {
            e.step(at(t, 500 + i * 2_000), None, MAX);
        }
        assert_eq!(e.rate(MAX), MAX);
        assert!(e.limit.is_none());
    }

    #[test]
    fn it_never_goes_under_the_floor() {
        let t = Instant::now();
        let mut e = Estimate::new(t);
        for i in 0..20 {
            e.dropped = true;
            e.step(at(t, i * 1_000), None, MAX);
        }
        assert_eq!(e.rate(MAX).kbps, 200);
    }

    #[test]
    fn loss_and_a_rising_round_trip_cut() {
        let t = Instant::now();
        let mut e = Estimate::new(t);
        e.step(t, path(20, 0, 100), MAX);
        e.step(at(t, 500), path(60, 2, 200), MAX);
        assert_eq!(e.rate(MAX), MAX, "2% loss and jitter are nothing");
        e.step(at(t, 1_000), path(20, 12, 300), MAX);
        assert_eq!(e.rate(MAX).kbps, 2_800, "10% loss");
        e.step(at(t, 2_500), path(250, 12, 400), MAX);
        assert_eq!(e.rate(MAX).kbps, 1_960, "a queue");
        // A new connection's counters start again: not loss.
        e.step(at(t, 3_600), path(20, 0, 5), MAX);
        assert_eq!(e.rate(MAX).kbps, 1_960);
    }

    #[test]
    fn a_key_ask_counts_only_once_the_player_has_started() {
        let t = Instant::now();
        let mut e = Estimate::new(t);
        e.key_asked = true;
        e.step(at(t, 1_000), None, MAX);
        assert_eq!(e.rate(MAX), MAX);
        e.key_asked = true;
        e.step(at(t, 4_000), None, MAX);
        assert_eq!(e.rate(MAX).kbps, 2_800);
    }

    #[test]
    fn a_relayed_viewer_is_capped_and_cuts_from_the_cap() {
        let t = Instant::now();
        let mut e = Estimate::new(t);
        e.relayed = true;
        assert_eq!(e.rate(MAX), VideoRate { kbps: 600, fps: 15 });
        e.dropped = true;
        e.step(t, None, MAX);
        assert_eq!(e.rate(MAX).kbps, 420);
    }

    #[test]
    fn the_host_hears_the_slowest_viewer_and_only_real_changes() {
        let t = Instant::now();
        let mut s = Sender {
            max: Some(MAX),
            ..Sender::default()
        };
        s.viewers.insert("fast".into(), Estimate::new(t));
        s.viewers.insert("slow".into(), Estimate::new(t));
        assert_eq!(s.news(), None);
        let slow = |s: &mut Sender, kbps: Option<f64>| {
            s.viewers.get_mut("slow").unwrap().limit = kbps;
            s.news().map(|(to, r)| (to, r.kbps))
        };
        assert_eq!(slow(&mut s, Some(2_000.0)), Some(("slow".into(), 2_000)));
        assert_eq!(slow(&mut s, Some(2_100.0)), None, "5% is not news");
        assert_eq!(slow(&mut s, Some(3_900.0)), Some(("slow".into(), 3_900)));
        // Back to the host's own rate is told, however small the step.
        assert_eq!(slow(&mut s, None).map(|(_, k)| k), Some(4_000));
    }
}
