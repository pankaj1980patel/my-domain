//! This Mac's screen as H.264 video: ScreenCaptureKit (`mac_capture.rs`)
//! into VideoToolbox (`mac_encoder.rs`) into `Engine::screen_video_to`.
//!
//! A frame is encoded when the screen changes. Once it stops, the last one
//! goes through a few more times with a finer quantiser (text comes sharp),
//! then about every `STILL_EVERY` so a viewer keeps its picture. Key frames
//! come when a viewer asks (or a new one arrives, or the link dropped a
//! backlog), else rarely.

use std::collections::HashSet;
use std::sync::atomic::Ordering;
use std::time::{Duration, Instant};

use core_graphics::display::CGDisplay;
use mdcore::features::rate::VideoRate;
use tauri::{AppHandle, Manager};

use super::mac_capture::{Capture, Frame, Next};
use super::mac_encoder::{Encoder, QP_ANY, QP_SHARP};
use super::video::{is_key, settings, KEY};
use crate::Eng;

/// The picture's shorter side, at most: level 4.2, which TV decoders take
/// (and as tall as their screens).
const MAX_SHORT: f64 = 1080.0;
/// Still this long: the picture stopped moving, sharpen it.
const SETTLED: Duration = Duration::from_millis(200);
/// Between the sharpening passes, and how many.
const SHARPEN_EVERY: Duration = Duration::from_millis(100);
const SHARPEN_PASSES: u32 = 3;
/// A still picture is sent again this often.
const STILL_EVERY: Duration = Duration::from_millis(250);
/// Longest wait for a frame, so a key request is served soon.
const TICK: Duration = Duration::from_millis(50);
/// Key frames asked for come at most this often.
const KEY_GAP: Duration = Duration::from_millis(500);
/// No first frame after this long: the capture doesn't work.
const FIRST_FRAME: Duration = Duration::from_secs(3);
/// Below this many kbit/s no finer quantiser for a still picture: its big
/// frames would only clog a slow link (the relay).
const SHARPEN_FROM_KBPS: u32 = 1_500;
/// Failures in a row before snapshots take over.
const MAX_FAILURES: u32 = 3;

/// What the links take now, of the tier's own rate and frames a second.
fn allowed(engine: &Eng, wants: &(String, String)) -> VideoRate {
    let (_, fps, _, rate) = settings(&wants.0, &wants.1);
    engine.video_rate_max(rate / 1000, fps)
}

/// Why a run of the capture ended.
enum End {
    /// Nobody watches video any more.
    Unwatched,
    /// The quality, speed or screen changed: start again.
    Changed,
    Failed(String),
}

/// What the viewers asked for and the screen's size: a change restarts.
#[derive(PartialEq, Clone)]
struct Setup {
    wants: (String, String),
    width: u16,
    height: u16,
}

impl Setup {
    fn now(engine: &Eng) -> Option<Self> {
        let wants = engine.screen_wants();
        let tier = settings(&wants.0, &wants.1).0;
        let mode = CGDisplay::main().display_mode()?;
        let (width, height) = fitted(tier, mode.pixel_width() as f64, mode.pixel_height() as f64);
        Some(Self {
            wants,
            width,
            height,
        })
    }
}

/// The display's pixels shrunk (never grown) so the longer side is at most
/// `tier` and the shorter `MAX_SHORT`, both even.
fn fitted(tier: u32, w: f64, h: f64) -> (u16, u16) {
    let k = (f64::from(tier) / w.max(h))
        .min(MAX_SHORT / w.min(h))
        .min(1.0);
    let even = |v: f64| ((v.round() as u32) & !1).clamp(2, 4096) as u16;
    (even(w * k), even(h * k))
}

/// Sends video while anyone watches it; Err when it can't (snapshots then).
pub(super) fn send_while_watched(app: &AppHandle) -> Result<(), String> {
    let mut failures = 0;
    loop {
        let Some(engine) = app.try_state::<Eng>() else {
            return Ok(());
        };
        if engine.screen_video_watchers().is_empty() {
            return Ok(());
        }
        let setup = Setup::now(&engine).ok_or("no display mode")?;
        let rate = allowed(&engine, &setup.wants);
        let mut stream = Stream::new(setup, rate)?;
        match stream.run(app) {
            End::Unwatched => return Ok(()),
            End::Changed => failures = 0,
            End::Failed(why) => {
                // One that made video (a display asleep, say) is tried again.
                failures = if stream.sent_any {
                    failures + 1
                } else {
                    MAX_FAILURES
                };
                if failures >= MAX_FAILURES {
                    return Err(why);
                }
                eprintln!("[screen] video: {why}, starting again");
                std::thread::sleep(Duration::from_secs(1));
            }
        }
    }
}

struct Stream {
    setup: Setup,
    rate: VideoRate,
    capture: Capture,
    encoder: Encoder,
    last: Option<Frame>,
    moved: Instant,
    encoded: Instant,
    sharpened: u32,
    key_wanted: bool,
    keyed: Instant,
    watchers: HashSet<String>,
    sent_any: bool,
    misses: u32,
}

impl Stream {
    fn new(setup: Setup, rate: VideoRate) -> Result<Self, String> {
        let fps = rate.fps;
        let capture = Capture::open(setup.width, setup.height, fps)?;
        let encoder = Encoder::new(setup.width, setup.height, fps, rate.kbps * 1000)?;
        eprintln!(
            "[screen] video {}x{} at {fps} fps",
            setup.width, setup.height
        );
        let now = Instant::now();
        Ok(Self {
            setup,
            rate,
            capture,
            encoder,
            last: None,
            moved: now,
            encoded: now,
            sharpened: 0,
            key_wanted: false,
            // The session's first frame is a key frame by itself.
            keyed: now,
            watchers: HashSet::new(),
            sent_any: false,
            misses: 0,
        })
    }

    fn run(&mut self, app: &AppHandle) -> End {
        let began = Instant::now();
        let mut checked = Instant::now();
        loop {
            let Some(engine) = app.try_state::<Eng>() else {
                return End::Unwatched;
            };
            if !self.note_watchers(&engine) {
                return End::Unwatched;
            }
            if checked.elapsed() >= Duration::from_secs(1) {
                checked = Instant::now();
                if Setup::now(&engine).is_some_and(|s| s != self.setup) || !self.follow(&engine) {
                    return End::Changed;
                }
            }
            // Both asked (no short-circuit): each is cleared by being taken.
            self.key_wanted |= KEY.swap(false, Ordering::AcqRel) | engine.screen_video_key_wanted();
            match self.capture.next(self.wait()) {
                Next::Frame(f) => {
                    self.last = Some(f);
                    self.moved = Instant::now();
                    self.sharpened = 0;
                    self.encode(&engine, QP_ANY);
                }
                Next::Still if self.last.is_none() => {
                    if began.elapsed() >= FIRST_FRAME {
                        return End::Failed("the screen gave no picture".into());
                    }
                }
                Next::Still => self.still(&engine),
                Next::Stopped(why) => return End::Failed(why),
            }
            if self.misses >= 30 {
                return End::Failed("the encoder made nothing".into());
            }
        }
    }

    /// Take up the links' new bit rate; false when the frames a second
    /// changed, which takes a new capture.
    fn follow(&mut self, engine: &Eng) -> bool {
        let rate = allowed(engine, &self.setup.wants);
        if rate.fps != self.rate.fps {
            return false;
        }
        if rate.kbps != self.rate.kbps {
            self.encoder.set_rate(rate.kbps * 1000);
            self.rate = rate;
        }
        true
    }

    /// Whether anyone watches; a newcomer needs a key frame.
    fn note_watchers(&mut self, engine: &Eng) -> bool {
        let now: HashSet<String> = engine.screen_video_watchers().into_iter().collect();
        if now.difference(&self.watchers).next().is_some() {
            self.key_wanted = true;
        }
        self.watchers = now;
        !self.watchers.is_empty()
    }

    /// When the next still picture is due.
    fn due(&self) -> Instant {
        if self.sharpened < SHARPEN_PASSES {
            (self.moved + SETTLED).max(self.encoded + SHARPEN_EVERY)
        } else {
            self.encoded + STILL_EVERY
        }
    }

    fn wait(&self) -> Duration {
        if self.last.is_none() {
            return TICK;
        }
        self.due()
            .saturating_duration_since(Instant::now())
            .clamp(Duration::from_millis(1), TICK)
    }

    /// Nothing new on the screen: serve a key request, or send it again.
    fn still(&mut self, engine: &Eng) {
        let key_due = self.key_wanted && self.keyed.elapsed() >= KEY_GAP;
        if !key_due && Instant::now() < self.due() {
            return;
        }
        let settled = self.moved.elapsed() >= SETTLED;
        let sharp = settled && self.sharpened < SHARPEN_PASSES;
        if sharp {
            self.sharpened += 1;
        }
        let finer = sharp && self.rate.kbps >= SHARPEN_FROM_KBPS;
        self.encode(engine, if finer { QP_SHARP } else { QP_ANY });
    }

    /// Encode the newest picture and send it.
    fn encode(&mut self, engine: &Eng, max_qp: i32) {
        let Some(frame) = &self.last else { return };
        let force = self.key_wanted && self.keyed.elapsed() >= KEY_GAP;
        self.encoded = Instant::now();
        let Some(unit) = self.encoder.encode(frame, force, max_qp) else {
            self.misses += 1;
            return;
        };
        self.misses = 0;
        let key = is_key(&unit);
        if key {
            self.key_wanted = false;
            self.keyed = Instant::now();
        }
        let (w, h) = (self.setup.width, self.setup.height);
        match engine.screen_video_to(&unit, None, w, h, key) {
            Ok(_) => self.sent_any = true,
            Err(e) => {
                // Too big to send: what builds on it is broken, so start over.
                eprintln!("[screen] video: {e}");
                self.key_wanted = true;
            }
        }
    }
}
