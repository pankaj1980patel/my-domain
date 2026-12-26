// Your phone sees this screen (mdcore `features::screen`): while one of
// your devices watches, a snapshot goes to it about twice a second.
//
// Viewers that play H.264 get video instead (`mod video`): on a Mac from
// ScreenCaptureKit and VideoToolbox (`mac_video.rs`), on Linux X11 from
// ffmpeg. The rest of this note is about snapshots, the fallback.
//
// Snapshots come from the OS's own tools, shrunk to the width asked for:
// macOS `screencapture` + `sips` (needs Screen Recording permission, else
// macOS hands over only the wallpaper); Linux X11: ImageMagick's
// `import`, at the size, quality and rate the viewer asked for (see
// `SIZES`, `EVERIES`). Linux Wayland (`md_portal`): the ScreenCast portal's PipeWire
// stream read by `gst-launch-1.0 pipewiresrc` (asked once, then
// remembered with the portal's restore token), else `grim` (wlroots),
// else the Screenshot portal's stills (one every `STILLS_EVERY`). A notice
// says when a device starts watching, so it's never silent (once per
// device in `NOTICE_EVERY`: a phone turning sideways watches again).
//
// The pictures leave the pointer out; where it is goes on its own, every
// `CURSOR_MOVING` while it moves (`Engine::screen_cursor`), and the phone
// draws it, so it follows your finger without waiting for a picture.

#[cfg_attr(windows, allow(unused_imports))]
use std::process::{Command, Stdio};
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::{Duration, Instant};

use tauri::{AppHandle, Manager};

use crate::Eng;

#[cfg(target_os = "macos")]
#[path = "mac_capture.rs"]
pub(crate) mod mac_capture;
#[cfg(target_os = "macos")]
#[path = "mac_encoder.rs"]
mod mac_encoder;
#[cfg(target_os = "macos")]
#[path = "mac_video.rs"]
mod mac_video;

/// Snapshot width in pixels (height follows the screen's shape) and JPEG
/// quality, for the quality the viewers asked for (`Engine::screen_wants`):
/// low, medium (as before), high.
#[cfg_attr(windows, allow(dead_code))]
const SIZES: [(u32, u8); 3] = [(960, 35), (1280, 45), (1920, 65)];
/// At most one snapshot per this long, for the speed asked for: slow,
/// normal (as before), fast (as fast as the screenshot tool goes).
const EVERIES: [Duration; 3] = [
    Duration::from_millis(1000),
    Duration::from_millis(500),
    Duration::from_millis(150),
];

/// The size and quality, and how often, for what the viewers asked.
fn wanted(engine: &Eng) -> ((u32, u8), Duration) {
    let (q, s) = engine.screen_wants();
    let qi = match q.as_str() {
        "low" => 0,
        "high" => 2,
        _ => 1,
    };
    let si = match s.as_str() {
        "slow" => 0,
        "fast" => 2,
        _ => 1,
    };
    (SIZES[qi], EVERIES[si])
}
/// How often the pointer's spot is checked (and sent when it moved): fast
/// while it moves, so the viewer's pointer glides; slower once it rests.
const CURSOR_MOVING: Duration = Duration::from_millis(16);
const CURSOR_IDLE: Duration = Duration::from_millis(40);
/// Still this long: resting.
const CURSOR_RESTS: Duration = Duration::from_millis(500);
/// Sent again this often even when still, for a viewer that just came.
const CURSOR_AGAIN: Duration = Duration::from_secs(1);
/// At most one "watching this screen" notice per device this often.
const NOTICE_EVERY: Duration = Duration::from_secs(10 * 60);
/// Wayland without a screen cast: one Screenshot portal still per this
/// long (each one is a file the portal writes).
#[cfg(target_os = "linux")]
const STILLS_EVERY: Duration = Duration::from_secs(2);

/// Why snapshots can't be taken here, for the phone to show: macOS
/// "screen_recording" (permission); Linux X11 "imagemagick" (a tool to
/// install); Linux Wayland "gst_pipewire" (GStreamer's PipeWire plugin to
/// install) or "portal" (no desktop portal for the screen); "unsupported"
/// elsewhere.
pub fn ready() -> Result<(), &'static str> {
    #[cfg(target_os = "macos")]
    {
        if mac::allowed() {
            Ok(())
        } else {
            Err("screen_recording")
        }
    }
    #[cfg(target_os = "linux")]
    {
        if wayland() {
            md_portal::service::screen_way().map(|_| ())
        } else if has("import", &["-version"]) {
            Ok(())
        } else {
            Err("imagemagick")
        }
    }
    #[cfg(not(any(target_os = "macos", target_os = "linux")))]
    {
        Err("unsupported")
    }
}

/// A device started (`on`) or stopped watching: say so, and keep sending
/// snapshots while anyone watches.
pub fn on_watch(app: &AppHandle, from: &str, on: bool) {
    if !on {
        return;
    }
    let who = crate::notify::device_name(app, from);
    match ready() {
        Ok(()) if noticed_lately(from) => {}
        Ok(()) => crate::notify::post_always(
            app,
            &format!("{who} is watching this screen"),
            "Turn it off in my-domain's settings.",
        ),
        Err(why) => {
            // macOS's own prompt, which also lists my-domain in its settings
            // (it shows once).
            #[cfg(target_os = "macos")]
            if why == "screen_recording" {
                mac::ask();
            }
            crate::notify::post_always(app, &format!("{who} can't see this screen"), needs(why));
            return;
        }
    }
    static CURSOR: AtomicBool = AtomicBool::new(false);
    if !CURSOR.swap(true, Ordering::AcqRel) {
        let app = app.clone();
        std::thread::Builder::new()
            .name("screen-cursor".into())
            .spawn(move || {
                cursor_while_watched(&app);
                CURSOR.store(false, Ordering::Release);
            })
            .ok();
    }
    static RUNNING: AtomicBool = AtomicBool::new(false);
    if RUNNING.swap(true, Ordering::AcqRel) {
        return;
    }
    let app = app.clone();
    std::thread::Builder::new()
        .name("screen-share".into())
        .spawn(move || {
            send_while_watched(&app);
            RUNNING.store(false, Ordering::Release);
        })
        .ok();
}

/// Whether `from` was told about already in the last `NOTICE_EVERY` (and
/// note that it is now, if not).
fn noticed_lately(from: &str) -> bool {
    static LAST: std::sync::Mutex<Option<std::collections::HashMap<String, Instant>>> =
        std::sync::Mutex::new(None);
    let Ok(mut g) = LAST.lock() else {
        return false;
    };
    let map = g.get_or_insert_with(Default::default);
    let now = Instant::now();
    map.retain(|_, at| now.duration_since(*at) < NOTICE_EVERY);
    if map.contains_key(from) {
        return true;
    }
    map.insert(from.to_string(), now);
    false
}

/// While watched: where the pointer is, when it moved (and every
/// `CURSOR_AGAIN`), as a spot on the picture.
fn cursor_while_watched(app: &AppHandle) {
    let mut last: Option<(u16, u16, u32, u32)> = None;
    let mut sent = Instant::now();
    let mut moved = Instant::now();
    // The screens are asked for once a second, not on every check.
    let mut area = None;
    let mut measured = Instant::now();
    loop {
        let Some(engine) = app.try_state::<Eng>() else {
            return;
        };
        if engine.screen_watchers().is_empty() {
            return;
        }
        if area.is_none() || measured.elapsed() >= Duration::from_secs(1) {
            area = pictured_area(app);
            measured = Instant::now();
        }
        if let Some(now) = cursor_spot(area) {
            let changed = last != Some(now);
            if changed {
                moved = Instant::now();
            }
            if changed || sent.elapsed() >= CURSOR_AGAIN {
                let (x, y, w, h) = now;
                engine.screen_cursor(x, y, w, h);
                last = Some(now);
                sent = Instant::now();
            }
        }
        std::thread::sleep(if moved.elapsed() < CURSOR_RESTS {
            CURSOR_MOVING
        } else {
            CURSOR_IDLE
        });
    }
}

/// The pointer as a spot on the picture (ten-thousandths of its width and
/// height) and the pictured area's size in pointer units.
fn cursor_spot(area: Option<crate::kvm_os::Rect>) -> Option<(u16, u16, u32, u32)> {
    let (cx, cy) = crate::kvm_os::cursor()?;
    pictured_spot(area?, cx, cy)
}

/// The area the pictures show, in pointer units: a Mac's main screen (the
/// one at 0, 0), Linux all of them together.
fn pictured_area(app: &AppHandle) -> Option<crate::kvm_os::Rect> {
    let screens = crate::kvm_os::screens(app);
    let area = if cfg!(target_os = "macos") {
        screens
            .iter()
            .find(|r| r.x == 0.0 && r.y == 0.0)
            .or(screens.first())
            .copied()?
    } else {
        let first = screens.first()?;
        let (mut x0, mut y0) = (first.x, first.y);
        let (mut x1, mut y1) = (first.x + first.w, first.y + first.h);
        for r in &screens {
            x0 = x0.min(r.x);
            y0 = y0.min(r.y);
            x1 = x1.max(r.x + r.w);
            y1 = y1.max(r.y + r.h);
        }
        crate::kvm_os::Rect {
            x: x0,
            y: y0,
            w: x1 - x0,
            h: y1 - y0,
        }
    };
    Some(area)
}

/// (`cx`, `cy`) as a spot on `area`, or None off it (another screen).
fn pictured_spot(area: crate::kvm_os::Rect, cx: f64, cy: f64) -> Option<(u16, u16, u32, u32)> {
    if area.w <= 0.0 || area.h <= 0.0 || !area.contains(cx, cy) {
        return None;
    }
    let scale = f64::from(mdcore::features::input::POINT_SCALE);
    let x = ((cx - area.x) / area.w * scale).clamp(0.0, scale) as u16;
    let y = ((cy - area.y) / area.h * scale).clamp(0.0, scale) as u16;
    Some((x, y, area.w.round() as u32, area.h.round() as u32))
}

fn send_while_watched(app: &AppHandle) {
    loop {
        let Some(engine) = app.try_state::<Eng>() else {
            return;
        };
        let watchers = engine.screen_watchers();
        if watchers.is_empty() {
            // Ends a Wayland screen cast.
            #[cfg(target_os = "linux")]
            md_portal::service::screen_stop();
            return;
        }
        // Those that play video get it from `video::send_while_watched`
        // while it runs; snapshots go to the rest.
        let to: Vec<String> = if video::start(app, &engine) {
            let playing = engine.screen_video_watchers();
            watchers
                .into_iter()
                .filter(|n| !playing.contains(n))
                .collect()
        } else {
            watchers
        };
        if to.is_empty() {
            std::thread::sleep(Duration::from_millis(200));
            continue;
        }
        let started = Instant::now();
        let ((width, quality), every_wanted) = wanted(&engine);
        match snapshot(width, quality) {
            Some(jpeg) => {
                if let Err(e) = engine.screen_frame_to(&jpeg, &to) {
                    eprintln!("[screen] {e}");
                }
            }
            None => eprintln!("[screen] no snapshot"),
        }
        std::thread::sleep(every(every_wanted).saturating_sub(started.elapsed()));
    }
}

/// How often a snapshot is taken.
fn every(wanted: Duration) -> Duration {
    #[cfg(target_os = "linux")]
    if wayland() && md_portal::service::screen_way() == Ok(md_portal::ScreenWay::Stills) {
        return STILLS_EVERY;
    }
    wanted
}

/// What to tell the user when snapshots can't be taken.
fn needs(why: &str) -> &'static str {
    match why {
        "screen_recording" => {
            "Allow my-domain in System Settings > Privacy & Security > Screen Recording, then try again."
        }
        "gst_pipewire" => {
            "Install GStreamer's PipeWire plugin (gstreamer1.0-pipewire on Debian/Ubuntu, \
             pipewire-gstreamer on Fedora, gst-plugin-pipewire on Arch) to share this screen \
             from Wayland."
        }
        "portal" => {
            "Sharing this screen from Wayland needs xdg-desktop-portal and your desktop's \
             portal (xdg-desktop-portal-gnome, -kde or -wlr)."
        }
        "imagemagick" => "Install ImageMagick (its import tool) to share this screen.",
        _ => "Sharing this screen isn't supported here yet.",
    }
}

/// A JPEG of the main screen, `width` wide, at JPEG `quality` (0 to 100).
#[cfg_attr(windows, allow(unused_variables))]
fn snapshot(width: u32, quality: u8) -> Option<Vec<u8>> {
    #[cfg(target_os = "macos")]
    {
        // In memory, no process and no temp files (the old way took
        // 250-500 ms); the old way stays for where this fails.
        if !CG_FAILED.load(Ordering::Relaxed) {
            if let Some(jpeg) = mac::snapshot(width, quality) {
                return Some(jpeg);
            }
            CG_FAILED.store(true, Ordering::Relaxed);
            eprintln!("[screen] in-memory capture failed: screencapture instead");
        }
        let dir = std::env::temp_dir();
        let (full, small) = (dir.join("md-screen.jpg"), dir.join("md-screen-small.jpg"));
        let ok = Command::new("screencapture")
            // No -C: the pointer goes on its own (`cursor_while_watched`),
            // and the viewer draws it.
            .args(["-x", "-m", "-t", "jpg"])
            .arg(&full)
            .status()
            .is_ok_and(|s| s.success());
        if !ok {
            return None;
        }
        let ok = Command::new("sips")
            .args([
                "-Z",
                &width.to_string(),
                "-s",
                "formatOptions",
                &quality.to_string(),
            ])
            .arg(&full)
            .arg("--out")
            .arg(&small)
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .status()
            .is_ok_and(|s| s.success());
        let jpeg = if ok { std::fs::read(&small).ok() } else { None };
        let _ = std::fs::remove_file(&full);
        let _ = std::fs::remove_file(&small);
        jpeg
    }
    #[cfg(target_os = "linux")]
    {
        let out = if wayland() {
            match md_portal::service::screen_way() {
                Ok(md_portal::ScreenWay::Grim) => Command::new("grim")
                    .args(["-t", "jpeg", "-q", &quality.to_string()])
                    .args(["-s", if width > 1280 { "0.75" } else { "0.5" }, "-"])
                    .output(),
                Ok(way) => return md_portal::service::screen_jpeg(way, width, quality),
                Err(_) => return None,
            }
        } else {
            Command::new("import")
                .args(["-silent", "-window", "root", "-resize"])
                .arg(format!("{width}x"))
                .args(["-quality", &quality.to_string(), "jpeg:-"])
                .output()
        }
        .ok()?;
        (out.status.success() && !out.stdout.is_empty()).then_some(out.stdout)
    }
    #[cfg(not(any(target_os = "macos", target_os = "linux")))]
    {
        None
    }
}

/// A viewer of this screen's video missed a frame (`CoreEvent::ScreenKeyFrame`):
/// make a key frame soon.
pub fn key_wanted() {
    video::KEY.store(true, Ordering::Release);
}

/// This screen as H.264 video, for viewers that play it (`video: "h264"`
/// in their watch: the desktop and the phone apps): far smoother than
/// snapshots, and a fraction of the bytes, since each frame sends only what
/// changed. A Mac makes it with `mac_video.rs`. Linux X11 with `ffmpeg`
/// (`x11grab`, then the GPU's H.264 encoder if one works, else `libx264`:
/// zero latency, no B-frames, a key frame every second with its SPS and
/// PPS, an access-unit delimiter between frames). Each frame goes out as
/// soon as the next starts. ffmpeg can't be asked for a key frame while it
/// runs, so the short group of pictures serves viewers that missed one.
/// Where video can't be made (or fails) the viewers get snapshots.
mod video {
    use super::*;
    #[cfg(not(target_os = "macos"))]
    use std::io::Read;
    use std::sync::Mutex;

    pub(super) static KEY: AtomicBool = AtomicBool::new(false);
    static RUNNING: AtomicBool = AtomicBool::new(false);
    /// When video last failed: snapshots for `RETRY_AFTER` after that.
    static FAILED: Mutex<Option<Instant>> = Mutex::new(None);
    const RETRY_AFTER: Duration = Duration::from_secs(60);
    /// ffmpeg starts again at most this often.
    #[cfg(not(target_os = "macos"))]
    const RESTART_GAP: Duration = Duration::from_millis(1500);

    /// Picture width, frames a second, x264 quality (CRF) and top bit rate
    /// (bits a second) for the quality and speed asked for.
    pub(super) fn settings(quality: &str, speed: &str) -> (u32, u32, u8, u32) {
        let (width, crf, rate) = match quality {
            "low" => (960, 32, 1_200_000),
            "high" => (1920, 23, 8_000_000),
            _ => (1280, 27, 3_000_000),
        };
        let fps = match speed {
            "slow" => 15,
            "fast" => 60,
            _ => 30,
        };
        (width, fps, crf, rate)
    }

    /// Linux's video size: `width` (at most the screen's) by the screen's
    /// shape, both even (H.264 wants them so).
    #[cfg_attr(target_os = "macos", allow(dead_code))]
    pub(super) fn size(width: u32, area_w: f64, area_h: f64) -> (u16, u16) {
        let w = (width as f64).min(area_w).max(2.0);
        let h = (w * area_h / area_w).max(2.0);
        let even = |v: f64| ((v.round() as u32) & !1).clamp(2, 4096) as u16;
        (even(w), even(h))
    }

    /// Whether video is going to those that play it (started now if not).
    pub(super) fn start(app: &AppHandle, engine: &Eng) -> bool {
        if !available()
            || FAILED
                .lock()
                .unwrap()
                .is_some_and(|t| t.elapsed() < RETRY_AFTER)
            || engine.screen_video_watchers().is_empty()
        {
            return false;
        }
        if !RUNNING.swap(true, Ordering::AcqRel) {
            let app = app.clone();
            let spawned = std::thread::Builder::new()
                .name("screen-video".into())
                .spawn(move || loop {
                    send_while_watched(&app);
                    RUNNING.store(false, Ordering::Release);
                    // Someone who came just as it stopped (and was told
                    // video is on) is served by going on.
                    let again = app
                        .try_state::<Eng>()
                        .is_some_and(|e| !e.screen_video_watchers().is_empty())
                        && FAILED
                            .lock()
                            .unwrap()
                            .is_none_or(|t| t.elapsed() >= RETRY_AFTER);
                    if !again || RUNNING.swap(true, Ordering::AcqRel) {
                        break;
                    }
                });
            if spawned.is_err() {
                RUNNING.store(false, Ordering::Release);
                return false;
            }
        }
        true
    }

    /// Whether this computer can make video.
    fn available() -> bool {
        #[cfg(target_os = "macos")]
        {
            super::mac_capture::available()
        }
        #[cfg(not(target_os = "macos"))]
        {
            ffmpeg().is_some()
        }
    }

    #[cfg(target_os = "macos")]
    fn send_while_watched(app: &AppHandle) {
        if let Err(why) = super::mac_video::send_while_watched(app) {
            eprintln!("[screen] no video ({why}): snapshots instead");
            *FAILED.lock().unwrap() = Some(Instant::now());
        }
    }

    /// ffmpeg, where it can record this screen: Linux X11 only for now
    /// (Wayland needs its portal's stream).
    #[cfg(not(target_os = "macos"))]
    fn ffmpeg() -> Option<&'static str> {
        #[cfg(target_os = "linux")]
        {
            static FOUND: std::sync::OnceLock<Option<&'static str>> = std::sync::OnceLock::new();
            let found = *FOUND.get_or_init(|| {
                ["/usr/bin/ffmpeg", "/usr/local/bin/ffmpeg", "ffmpeg"]
                    .into_iter()
                    .find(|p| has(p, &["-hide_banner", "-version"]))
            });
            found.filter(|_| !wayland())
        }
        #[cfg(not(target_os = "linux"))]
        {
            None
        }
    }

    /// Kills ffmpeg when dropped.
    #[cfg(not(target_os = "macos"))]
    struct Child(std::process::Child);
    #[cfg(not(target_os = "macos"))]
    impl Drop for Child {
        fn drop(&mut self) {
            let _ = self.0.kill();
            let _ = self.0.wait();
        }
    }

    /// The H.264 encoders tried, the GPU's first.
    #[cfg(not(target_os = "macos"))]
    #[derive(Clone, Copy, PartialEq)]
    enum Encode {
        Nvenc,
        Vaapi,
        X264,
    }

    /// A GPU encoder that stopped by itself: x264 from then on.
    #[cfg(not(target_os = "macos"))]
    static GPU_BROKEN: AtomicBool = AtomicBool::new(false);

    #[cfg(not(target_os = "macos"))]
    const VAAPI_DEVICE: &str = "/dev/dri/renderD128";

    /// The first encoder that really encodes here (being listed by ffmpeg
    /// doesn't mean the hardware is there).
    #[cfg(not(target_os = "macos"))]
    fn encoder(bin: &str) -> Encode {
        static GPU: std::sync::OnceLock<Encode> = std::sync::OnceLock::new();
        let found = *GPU.get_or_init(|| {
            [Encode::Nvenc, Encode::Vaapi]
                .into_iter()
                .find(|e| works(bin, *e))
                .unwrap_or(Encode::X264)
        });
        if GPU_BROKEN.load(Ordering::Acquire) {
            Encode::X264
        } else {
            found
        }
    }

    /// A few generated frames through `enc`.
    #[cfg(not(target_os = "macos"))]
    fn works(bin: &str, enc: Encode) -> bool {
        Command::new(bin)
            .args(["-hide_banner", "-loglevel", "quiet", "-nostdin"])
            .args(device_args(enc))
            .args(["-f", "lavfi", "-i", "color=size=640x480:rate=10"])
            .args(encode_args(enc, (640, 480), 10, 27, 1_000_000))
            .args(["-frames:v", "3", "-f", "null", "-"])
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .status()
            .is_ok_and(|s| s.success())
    }

    /// What goes before the input.
    #[cfg(not(target_os = "macos"))]
    fn device_args(enc: Encode) -> &'static [&'static str] {
        match enc {
            Encode::Vaapi => &["-vaapi_device", VAAPI_DEVICE],
            _ => &[],
        }
    }

    /// Scaling and encoding: low latency, Baseline, no B-frames, a key
    /// frame every second.
    #[cfg(not(target_os = "macos"))]
    fn encode_args(enc: Encode, (w, h): (u16, u16), fps: u32, crf: u8, rate: u32) -> Vec<String> {
        let scale = format!("scale={w}:{h}:flags=fast_bilinear");
        // A small buffer: a big frame can't queue up behind itself.
        let (rate_s, buf) = (rate.to_string(), (rate / 6).to_string());
        let words = |s: &str| s.split(' ').map(str::to_string).collect::<Vec<_>>();
        let mut args = vec!["-vf".to_string()];
        match enc {
            Encode::Nvenc => {
                args.push(scale);
                args.extend(words(
                    "-c:v h264_nvenc -preset p1 -tune ull -zerolatency 1 -delay 0 -rc cbr \
                     -profile:v baseline -pix_fmt yuv420p -b:v",
                ));
                args.push(rate_s.clone());
            }
            Encode::Vaapi => {
                args.push(format!("{scale},format=nv12,hwupload"));
                args.extend(words(
                    "-c:v h264_vaapi -profile:v constrained_baseline -async_depth 1 -b:v",
                ));
                args.push(rate_s.clone());
            }
            Encode::X264 => {
                args.push(scale);
                args.extend(words(
                    "-c:v libx264 -preset ultrafast -tune zerolatency -profile:v baseline \
                     -pix_fmt yuv420p -x264-params repeat-headers=1:scenecut=0:rc-lookahead=0 \
                     -crf",
                ));
                args.push(crf.to_string());
            }
        }
        args.extend(["-bf", "0", "-maxrate"].map(String::from));
        args.push(rate_s);
        args.extend(["-bufsize".to_string(), buf]);
        // A key frame every second (more often only makes bigger frames).
        args.extend(["-g".to_string(), fps.max(1).to_string()]);
        args
    }

    #[cfg(not(target_os = "macos"))]
    fn spawn(
        bin: &str,
        enc: Encode,
        size: (u16, u16),
        fps: u32,
        crf: u8,
        rate: u32,
    ) -> Option<Child> {
        let display = std::env::var("DISPLAY").unwrap_or_else(|_| ":0".into());
        let child = Command::new(bin)
            .args(["-hide_banner", "-loglevel", "error", "-nostdin"])
            .args(device_args(enc))
            .args(["-f", "x11grab", "-draw_mouse", "0", "-framerate"])
            .arg(fps.to_string())
            .arg("-i")
            .arg(display)
            .args(encode_args(enc, size, fps, crf, rate))
            .args(["-bsf:v", "h264_metadata=aud=insert"])
            .args(["-flush_packets", "1", "-f", "h264", "-"])
            .stdin(Stdio::null())
            .stdout(Stdio::piped())
            .stderr(Stdio::inherit())
            .spawn()
            .ok()?;
        Some(Child(child))
    }

    /// No output from ffmpeg for this long: it's stuck (killed, and
    /// counted as a crash).
    #[cfg(not(target_os = "macos"))]
    const STALL: Duration = Duration::from_secs(3);
    /// ffmpeg crashing this many times in a row (after making video):
    /// snapshots instead.
    #[cfg(not(target_os = "macos"))]
    const MAX_CRASHES: u32 = 3;

    #[cfg(not(target_os = "macos"))]
    fn send_while_watched(app: &AppHandle) {
        let Some(bin) = ffmpeg() else { return };
        let mut started: Option<Instant> = None;
        let mut crashes = 0;
        loop {
            if let Some(t) = started {
                std::thread::sleep(RESTART_GAP.saturating_sub(t.elapsed()));
            }
            // Who watches and what they want: read after the gap, just
            // before starting (a viewer who came meanwhile is served by
            // this run's first key frame).
            let Some(engine) = app.try_state::<Eng>() else {
                return;
            };
            if engine.screen_video_watchers().is_empty() {
                return;
            }
            let wants = engine.screen_wants();
            let (width, fps, crf, rate) = settings(&wants.0, &wants.1);
            let Some(area) = pictured_area(app) else {
                *FAILED.lock().unwrap() = Some(Instant::now());
                return;
            };
            let (w, h) = size(width, area.w, area.h);
            // What the links take now, of the tier's own.
            let allowed = engine.video_rate_max(rate / 1000, fps);
            let (fps, rate) = (allowed.fps, rate.min(allowed.kbps * 1000));
            let mut checked = Instant::now();
            started = Some(Instant::now());
            KEY.store(false, Ordering::Release);
            let _ = engine.screen_video_key_wanted();
            let enc = encoder(bin);
            let Some(mut child) = spawn(bin, enc, (w, h), fps, crf, rate) else {
                *FAILED.lock().unwrap() = Some(Instant::now());
                return;
            };
            let Some(mut out) = child.0.stdout.take() else {
                return;
            };
            eprintln!("[screen] video {w}x{h} at {fps} fps");
            // Reads on their own thread, so a stuck ffmpeg can be noticed
            // (and someone leaving while no frame comes).
            let (tx, rx) = std::sync::mpsc::sync_channel::<Vec<u8>>(16);
            let reader = std::thread::Builder::new()
                .name("screen-video-read".into())
                .spawn(move || {
                    let mut buf = vec![0u8; 256 * 1024];
                    while let Ok(n) = out.read(&mut buf) {
                        if n == 0 || tx.send(buf[..n].to_vec()).is_err() {
                            break;
                        }
                    }
                });
            if reader.is_err() {
                return;
            }
            let mut units = Units::default();
            let mut sent = false;
            let mut told = false;
            // After a frame too big to send, the ones that build on it
            // wait for the next key frame (else the picture breaks up).
            let mut broken = false;
            let mut quiet = Duration::ZERO;
            let restart = 'read: loop {
                // With a frame waiting for the next delimiter, only a moment:
                // ffmpeg writes a frame whole, so a gap means it's complete.
                let tick = if units.pending() {
                    Duration::from_millis(3)
                } else {
                    Duration::from_millis(500)
                };
                let ready = match rx.recv_timeout(tick) {
                    Ok(b) => {
                        quiet = Duration::ZERO;
                        units.push(&b)
                    }
                    Err(std::sync::mpsc::RecvTimeoutError::Timeout) if units.pending() => {
                        units.flush()
                    }
                    Err(std::sync::mpsc::RecvTimeoutError::Timeout) => {
                        quiet += tick;
                        let Some(engine) = app.try_state::<Eng>() else {
                            return;
                        };
                        if engine.screen_video_watchers().is_empty() {
                            return;
                        }
                        if quiet >= STALL {
                            eprintln!("[screen] ffmpeg stalled");
                            break 'read false;
                        }
                        continue;
                    }
                    Err(_) => break 'read false,
                };
                for unit in ready {
                    let Some(engine) = app.try_state::<Eng>() else {
                        return;
                    };
                    let key = is_key(&unit);
                    if key {
                        broken = false;
                    }
                    if broken {
                    } else if unit.len() > mdcore::features::screen::MAX_VIDEO_BYTES {
                        broken = true;
                        // Too big to send: the next key frame (at most a
                        // second away) starts the picture again.
                        if !told {
                            eprintln!(
                                "[screen] video frame too big ({} bytes), dropped",
                                unit.len()
                            );
                            told = true;
                        }
                    } else {
                        match engine.screen_video_to(&unit, None, w, h, key) {
                            Ok(_) => sent = true,
                            Err(e) if !told => {
                                eprintln!("[screen] video: {e}");
                                told = true;
                            }
                            Err(_) => {}
                        }
                    }
                    if engine.screen_video_watchers().is_empty() {
                        return;
                    }
                    // A viewer that missed a frame (or a new one) gets the
                    // next key frame: one comes every second (`-g`),
                    // sooner than restarting ffmpeg would make one, and
                    // the others keep watching meanwhile.
                    KEY.store(false, Ordering::Release);
                    let _ = engine.screen_video_key_wanted();
                    if engine.screen_wants() != wants {
                        break 'read true;
                    }
                    // ffmpeg can't change its rate while it runs: again
                    // when the links' estimate moved by over a quarter.
                    if checked.elapsed() >= Duration::from_secs(1) {
                        checked = Instant::now();
                        let (_, tier_fps, _, tier_rate) = settings(&wants.0, &wants.1);
                        let now = engine.video_rate_max(tier_rate / 1000, tier_fps);
                        if moved(now.kbps * 1000, rate) || moved(now.fps, fps) {
                            break 'read true;
                        }
                    }
                }
            };
            drop(child);
            if restart {
                crashes = 0;
                continue;
            }
            // The GPU's encoder failing: x264 instead, from the start.
            if enc != Encode::X264 {
                eprintln!("[screen] the GPU encoder stopped: x264 instead");
                GPU_BROKEN.store(true, Ordering::Release);
                continue;
            }
            // ffmpeg stopped by itself: snapshots if it made no video or
            // keeps failing, else start again (the screen changed size?).
            crashes = if sent { crashes + 1 } else { MAX_CRASHES };
            if crashes >= MAX_CRASHES {
                eprintln!("[screen] ffmpeg made no video: snapshots instead");
                *FAILED.lock().unwrap() = Some(Instant::now());
                return;
            }
        }
    }

    /// `now` is over a quarter away from `was`.
    #[cfg(not(target_os = "macos"))]
    fn moved(now: u32, was: u32) -> bool {
        now.abs_diff(was) > was / 4
    }

    /// Splits an Annex B stream into access units at each delimiter (NAL 9).
    #[derive(Default)]
    #[cfg_attr(target_os = "macos", allow(dead_code))]
    pub(super) struct Units {
        buf: Vec<u8>,
    }

    #[cfg_attr(target_os = "macos", allow(dead_code))]
    impl Units {
        /// A frame is waiting for the delimiter that ends it.
        pub(super) fn pending(&self) -> bool {
            self.buf.len() > 6
        }

        /// The frame waiting, whole now (nothing more came): out.
        pub(super) fn flush(&mut self) -> Vec<Vec<u8>> {
            let b = &self.buf;
            // Only one that starts at a delimiter and has a picture in it.
            let ok = b
                .windows(4)
                .take(1)
                .any(|w| w[0] == 0 && w[1] == 0 && w[2] == 0 && w[3] == 1)
                && b.len() > 5
                && b[4] & 0x1f == 9
                && b.windows(4)
                    .any(|w| w[0] == 0 && w[1] == 0 && w[2] == 1 && matches!(w[3] & 0x1f, 1 | 5));
            if ok {
                vec![std::mem::take(&mut self.buf)]
            } else {
                Vec::new()
            }
        }

        /// Adds `bytes`; returns the access units now whole (each ends
        /// where the next one's delimiter starts).
        pub(super) fn push(&mut self, bytes: &[u8]) -> Vec<Vec<u8>> {
            let from = self.buf.len().saturating_sub(4);
            self.buf.extend_from_slice(bytes);
            let mut units = Vec::new();
            let mut start = 0;
            let mut i = from.max(1);
            while i + 3 < self.buf.len() {
                let b = &self.buf;
                if b[i] == 0 && b[i + 1] == 0 && b[i + 2] == 1 && b[i + 3] & 0x1f == 9 {
                    let at = if b[i - 1] == 0 { i - 1 } else { i };
                    if at > start {
                        units.push(self.buf[start..at].to_vec());
                    }
                    start = at;
                    i += 4;
                } else {
                    i += 1;
                }
            }
            self.buf.drain(..start);
            units
        }
    }

    /// Whether an access unit holds an IDR slice (NAL 5).
    pub(super) fn is_key(unit: &[u8]) -> bool {
        unit.windows(4)
            .any(|w| w[0] == 0 && w[1] == 0 && w[2] == 1 && w[3] & 0x1f == 5)
    }
}

#[cfg(target_os = "linux")]
fn wayland() -> bool {
    md_portal::Session::wayland()
}

#[cfg(target_os = "linux")]
fn has(cmd: &str, args: &[&str]) -> bool {
    Command::new(cmd)
        .args(args)
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .status()
        .is_ok()
}

/// In-memory capture didn't work on this Mac (the system tool is used).
#[cfg(target_os = "macos")]
static CG_FAILED: AtomicBool = AtomicBool::new(false);

#[cfg(target_os = "macos")]
mod mac {
    /// The main screen as a JPEG `width` wide (or less), `quality` 0-100:
    /// read straight from the display, shrunk by averaging blocks of
    /// pixels. No pointer in it (the viewer draws that).
    pub fn snapshot(width: u32, quality: u8) -> Option<Vec<u8>> {
        let img = core_graphics::display::CGDisplay::main().image()?;
        let (w, h, bpr) = (img.width(), img.height(), img.bytes_per_row());
        // BGRA, 8 bits each: what the display gives.
        if img.bits_per_pixel() != 32 || w == 0 || h == 0 {
            return None;
        }
        let data = img.data();
        let px = data.bytes();
        if px.len() < bpr * (h - 1) + w * 4 {
            return None;
        }
        let k = (w / (width.max(1) as usize)).max(1);
        let (dw, dh) = (w / k, h / k);
        let mut rgb = Vec::with_capacity(dw * dh * 3);
        let n = (k * k) as u32;
        for y in 0..dh {
            for x in 0..dw {
                let (mut r, mut g, mut b) = (0u32, 0u32, 0u32);
                for j in 0..k {
                    let row = &px[(y * k + j) * bpr + x * k * 4..][..k * 4];
                    for p in row.as_chunks::<4>().0 {
                        b += p[0] as u32;
                        g += p[1] as u32;
                        r += p[2] as u32;
                    }
                }
                rgb.extend_from_slice(&[(r / n) as u8, (g / n) as u8, (b / n) as u8]);
            }
        }
        let mut out = Vec::new();
        image::codecs::jpeg::JpegEncoder::new_with_quality(&mut out, quality.clamp(1, 100))
            .encode(&rgb, dw as u32, dh as u32, image::ExtendedColorType::Rgb8)
            .ok()?;
        Some(out)
    }

    #[link(name = "CoreGraphics", kind = "framework")]
    extern "C" {
        fn CGPreflightScreenCaptureAccess() -> bool;
        fn CGRequestScreenCaptureAccess() -> bool;
    }

    /// my-domain may record the screen (Privacy & Security > Screen
    /// Recording). Doesn't ask; macOS asks on the first `screencapture`.
    pub fn allowed() -> bool {
        // SAFETY: takes no arguments and only reads the permission.
        unsafe { CGPreflightScreenCaptureAccess() }
    }

    /// Have macOS ask for it (only the first time does anything).
    pub fn ask() {
        // SAFETY: takes no arguments; shows macOS's own prompt.
        unsafe { CGRequestScreenCaptureAccess() };
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn video_splits_at_each_delimiter() {
        let aud = [0u8, 0, 0, 1, 9, 0xf0];
        let idr = [0u8, 0, 0, 1, 0x65, 1, 2, 3];
        let p = [0u8, 0, 1, 0x41, 4, 5];
        let mut s = Vec::new();
        s.extend_from_slice(&aud);
        s.extend_from_slice(&idr);
        s.extend_from_slice(&aud);
        s.extend_from_slice(&p);
        s.extend_from_slice(&aud);
        let mut u = video::Units::default();
        // Byte by byte: a start code split across reads still counts.
        let mut got = Vec::new();
        for b in &s {
            got.extend(u.push(std::slice::from_ref(b)));
        }
        assert_eq!(got.len(), 2);
        assert_eq!(got[0], [&aud[..], &idr[..]].concat());
        assert!(video::is_key(&got[0]));
        assert_eq!(got[1], [&aud[..], &p[..]].concat());
        assert!(!video::is_key(&got[1]));
    }

    #[test]
    fn video_size_is_even_and_keeps_the_shape() {
        assert_eq!(video::size(1280, 1920.0, 1080.0), (1280, 720));
        assert_eq!(video::size(1920, 1366.0, 768.0), (1366, 768));
        assert_eq!(video::size(1280, 1366.0, 768.0), (1280, 720));
        let (w, h) = video::size(960, 1440.0, 900.0);
        assert!(w % 2 == 0 && h % 2 == 0);
        assert_eq!(video::settings("high", "fast"), (1920, 60, 23, 8_000_000));
    }
    use crate::kvm_os::Rect;

    #[test]
    fn the_pointer_as_a_spot_on_the_picture() {
        let main = Rect {
            x: 0.0,
            y: 0.0,
            w: 1440.0,
            h: 900.0,
        };
        assert_eq!(pictured_spot(main, 0.0, 0.0), Some((0, 0, 1440, 900)));
        assert_eq!(
            pictured_spot(main, 720.0, 450.0),
            Some((5000, 5000, 1440, 900))
        );
        // On another screen: not on the picture.
        assert_eq!(pictured_spot(main, 1500.0, 10.0), None);
        let left = Rect {
            x: -1920.0,
            y: 0.0,
            w: 3360.0,
            h: 1080.0,
        };
        assert_eq!(
            pictured_spot(left, -1920.0, 540.0),
            Some((0, 5000, 3360, 1080))
        );
    }

    #[test]
    fn one_watching_notice_per_device_in_a_while() {
        assert!(!noticed_lately("test-node-a"));
        assert!(noticed_lately("test-node-a"));
        assert!(!noticed_lately("test-node-b"));
    }
}
