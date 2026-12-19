// Your phone sees this screen (mdcore `features::screen`): while one of
// your devices watches, a snapshot goes to it about twice a second.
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
// `CURSOR_EVERY` while it moves (`Engine::screen_cursor`), and the phone
// draws it, so it follows your finger without waiting for a picture.

#[cfg_attr(windows, allow(unused_imports))]
use std::process::{Command, Stdio};
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::{Duration, Instant};

use tauri::{AppHandle, Manager};

use crate::Eng;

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
/// How often the pointer's spot is checked (and sent when it moved).
const CURSOR_EVERY: Duration = Duration::from_millis(40);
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
    loop {
        let Some(engine) = app.try_state::<Eng>() else {
            return;
        };
        if engine.screen_watchers().is_empty() {
            return;
        }
        if let Some(now) = cursor_spot(app) {
            if last != Some(now) || sent.elapsed() >= CURSOR_AGAIN {
                let (x, y, w, h) = now;
                engine.screen_cursor(x, y, w, h);
                last = Some(now);
                sent = Instant::now();
            }
        }
        drop(engine);
        std::thread::sleep(CURSOR_EVERY);
    }
}

/// The pointer as a spot on the picture (ten-thousandths of its width and
/// height) and the pictured area's size in pointer units. A Mac pictures
/// its main screen (the one at 0, 0); Linux all of them together.
fn cursor_spot(app: &AppHandle) -> Option<(u16, u16, u32, u32)> {
    let (cx, cy) = crate::kvm_os::cursor()?;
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
    pictured_spot(area, cx, cy)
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
        if engine.screen_watchers().is_empty() {
            // Ends a Wayland screen cast.
            #[cfg(target_os = "linux")]
            md_portal::service::screen_stop();
            return;
        }
        let started = Instant::now();
        let ((width, quality), every_wanted) = wanted(&engine);
        match snapshot(width, quality) {
            Some(jpeg) => {
                if let Err(e) = engine.screen_frame(&jpeg) {
                    eprintln!("[screen] {e}");
                }
            }
            None => eprintln!("[screen] no snapshot"),
        }
        drop(engine);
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

#[cfg(target_os = "macos")]
mod mac {
    #[link(name = "CoreGraphics", kind = "framework")]
    extern "C" {
        fn CGPreflightScreenCaptureAccess() -> bool;
    }

    /// my-domain may record the screen (Privacy & Security > Screen
    /// Recording). Doesn't ask; macOS asks on the first `screencapture`.
    pub fn allowed() -> bool {
        // SAFETY: takes no arguments and only reads the permission.
        unsafe { CGPreflightScreenCaptureAccess() }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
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
