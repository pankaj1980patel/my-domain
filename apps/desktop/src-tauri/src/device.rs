// The desktop's side of the quick device actions (mdcore `features::device`):
// it reports this computer's battery to the core, rings (window to the front
// plus an OS notification; the UI plays the sound) and opens links a sibling
// sends, and runs its volume / mute actions. No extra crates: the battery comes from `pmset` (macOS) or sysfs
// (Linux); the notification goes through `crate::notify`.

use std::time::Duration;

use tauri::{AppHandle, Manager};
use tauri_plugin_opener::OpenerExt;

use crate::Eng;

/// Push this computer's status (battery, charging) to the core now and every
/// 60 s, so a sibling's `request_status` gets a fresh answer. Machines without
/// a battery (or Windows, not read yet) push `{}`.
pub fn spawn_status_reporter(app: AppHandle) {
    std::thread::Builder::new()
        .name("device-status".into())
        .spawn(move || loop {
            push_status(&app);
            std::thread::sleep(Duration::from_secs(60));
        })
        .ok();
}

/// Push the status now (after a setting that changes it).
pub fn refresh_status(app: &AppHandle) {
    push_status(app);
}

/// my-domain may post input events (Privacy & Security > Accessibility).
#[cfg(target_os = "macos")]
pub fn accessibility_trusted() -> bool {
    slides::mac::trusted()
}

/// Battery, volume, mute and the actions this computer takes, to the core.
fn push_status(app: &AppHandle) {
    let mut status = serde_json::json!({});
    if let Some((battery, charging)) = read_battery() {
        status["battery"] = battery.into();
        status["charging"] = charging.into();
    }
    let downloads = app.try_state::<crate::DownloadDir>().map(|d| d.0.clone());
    if let Some((free, total)) = downloads.as_deref().and_then(read_storage) {
        status["storage"] = serde_json::json!({ "free": free, "total": total });
    }
    crate::sysinfo::extend(&mut status);
    // How to wake it later, while the switch in Settings is on.
    crate::wol::extend(app, &mut status);
    let actions = actions(app, &mut status);
    if !actions.is_empty() {
        status["actions"] = actions.into();
    }
    if let Some(engine) = app.try_state::<Eng>() {
        engine.set_device_status(&status.to_string());
    }
}

/// The actions this computer takes right now, as its status lists them
/// (what some of them need, or are missing, goes into `status` too).
fn actions(app: &AppHandle, status: &mut serde_json::Value) -> Vec<&'static str> {
    let mut actions = Vec::new();
    if let Some((volume, muted)) = sound::read() {
        status["volume"] = volume.into();
        status["muted"] = muted.into();
        actions.extend(["volume", "mute"]);
    }
    if sound::has_media() {
        actions.push("media");
    }
    // The screen's brightness (a phone keyboard's Fn keys).
    if brightness::available() {
        actions.push("brightness");
    }
    if screen::can_lock() {
        actions.push("lock");
    }
    // Its Bluetooth: on/off, and its paired devices to (dis)connect.
    if crate::bluetooth::extend(status) {
        actions.extend(["radio", "bt_connect", "bt_disconnect"]);
    }
    // Searches open in the browser here (YouTube, Spotify's web player, the web).
    actions.push("search");
    status["search_apps"] = serde_json::json!(["youtube", "spotify", "web"]);
    match slides::ready() {
        Ok(()) => actions.push("slides"),
        // Tell the phone why there's no slide remote, so it can say so.
        Err(why) => status["slides_needs"] = why.into(),
    }
    // The phone's touchpad, with what's missing if it can't work yet (the
    // phone says so; the first try here tells the user too). Listed for
    // every device: whether that one may use it is a per-device
    // permission, and a phone not allowed hears why when it tries.
    actions.push("input");
    // It takes drags and hovers from a picture of its screen (`button`).
    actions.push("pointer");
    if let Err(why) = crate::remote_input::ready() {
        status["input_needs"] = why.into();
    }
    // Your phone sees this screen (allowed device by device, as above),
    // with what's missing if snapshots can't be taken yet.
    actions.push("screen");
    if let Err(why) = crate::screen_share::ready() {
        status["screen_needs"] = why.into();
    }
    // A phone may share its screen with this computer from the phone
    // (`screen_offer`, which older versions would show as chat).
    status["screen_view"] = true.into();
    // Where this computer is: listed where it can tell (the switch in
    // Settings decides whether it shares; see location.rs).
    if crate::location::available() {
        actions.push("locate");
        crate::location::extend(app, status);
    }
    if awake::available() {
        actions.push("keep_awake");
        if let Some(until) = awake::until() {
            status["awake_until"] = until.into();
        }
    }
    // Commands written in Settings, while one is on (commands_run.rs).
    crate::commands_run::extend(app, status, &mut actions);
    // Whether a phone may show this computer's notifications (Linux).
    crate::computer_notifs::extend(app, status);
    actions
}

/// The actions this computer can run on itself now (what a schedule for
/// this computer may use).
pub fn local_actions(app: &AppHandle) -> Vec<String> {
    let mut scratch = serde_json::json!({});
    actions(app, &mut scratch)
        .into_iter()
        .map(String::from)
        .collect()
}

/// A sibling (`from`) asked this computer to run an action (`volume {step}`,
/// `mute {on}`, `media {key}`, `brightness {step}`, `lock`, `slides {key}`: next, previous,
/// black, or `run {id}`: a command from Settings); then the status is pushed
/// again so it shows the new level.
pub fn on_action(app: &AppHandle, from: &str, name: &str, args: &serde_json::Value) {
    match name {
        "volume" => sound::step(if args["step"].as_i64().unwrap_or(1) < 0 {
            -10
        } else {
            10
        }),
        "mute" => sound::mute(args["on"].as_bool()),
        "media" => sound::media(args["key"].as_str().unwrap_or_default()),
        "brightness" => match args["step"].as_i64() {
            Some(n) if n != 0 => brightness::step(n > 0),
            _ => {}
        },
        "lock" => screen::lock(),
        // Bluetooth: takes up to seconds, so off this thread; the status
        // (with the new state) goes out when it's done.
        "radio" | "bt_connect" | "bt_disconnect" => {
            let what = args["what"].as_str().unwrap_or_default().to_string();
            let on = args["on"].as_bool();
            let id = args["id"].as_str().unwrap_or_default().to_string();
            let name = name.to_string();
            let app = app.clone();
            std::thread::spawn(move || {
                let done = match name.as_str() {
                    "radio" if what == "bluetooth" => match on {
                        Some(on) => crate::bluetooth::set_power(on),
                        None => Err("on or off?".into()),
                    },
                    "radio" => Err(format!("{what} can't be switched from another device here")),
                    "bt_connect" => crate::bluetooth::set_connected(&id, true),
                    _ => crate::bluetooth::set_connected(&id, false),
                };
                if let Err(why) = done {
                    eprintln!("[bluetooth] {name}: {why}");
                }
                push_status(&app);
            });
            return;
        }
        "search" => {
            let q = args["query"].as_str().unwrap_or_default();
            if let Some(url) = search_url(args["app"].as_str().unwrap_or_default(), q) {
                on_open_url(app, &url);
            }
            return;
        }
        "slides" => {
            if let Err(why) = slides::press(args["key"].as_str().unwrap_or_default()) {
                crate::notify::post_always(app, "my-domain can't change slides", why);
            }
        }
        "locate" => {
            crate::location::locate(app, push_status);
            return;
        }
        "run" => {
            crate::commands_run::on_run(app, from, args, push_status);
            return;
        }
        "keep_awake" => {
            let minutes = args["minutes"].as_u64().unwrap_or(0);
            let secs = minutes.min(u64::from(mdcore::engine::MAX_AWAKE_MINUTES)) * 60;
            if let Err(why) = awake::keep(secs) {
                eprintln!("[device] keep awake: {why}");
                crate::notify::post_always(app, "my-domain can't keep this computer awake", &why);
            }
        }
        _ => return,
    }
    push_status(app);
}

/// The system output volume, through the OS's own command-line tools.
mod sound {
    use std::process::Command;

    #[cfg_attr(windows, allow(dead_code))]
    fn run(cmd: &str, args: &[&str]) -> Option<String> {
        let out = Command::new(cmd).args(args).output().ok()?;
        out.status
            .success()
            .then(|| String::from_utf8_lossy(&out.stdout).trim().to_string())
    }

    /// (volume 0-100, muted)
    #[cfg(target_os = "macos")]
    pub fn read() -> Option<(u8, bool)> {
        let v = run(
            "osascript",
            &["-e", "output volume of (get volume settings)"],
        )?;
        let m = run(
            "osascript",
            &["-e", "output muted of (get volume settings)"],
        )?;
        Some((v.parse::<u8>().ok()?.min(100), m == "true"))
    }

    #[cfg(target_os = "macos")]
    pub fn step(by: i32) {
        if let Some((v, _)) = read() {
            let to = (i32::from(v) + by).clamp(0, 100).to_string();
            let _ = run(
                "osascript",
                &["-e", &format!("set volume output volume {to}")],
            );
        }
    }

    #[cfg(target_os = "macos")]
    pub fn mute(on: Option<bool>) {
        let on = on.unwrap_or_else(|| !read().is_some_and(|(_, m)| m));
        let _ = run(
            "osascript",
            &["-e", &format!("set volume output muted {on}")],
        );
    }

    #[cfg(target_os = "linux")]
    pub fn read() -> Option<(u8, bool)> {
        let v = run("pactl", &["get-sink-volume", "@DEFAULT_SINK@"])?;
        let pct = v
            .split('/')
            .nth(1)?
            .trim()
            .trim_end_matches('%')
            .trim()
            .parse::<u32>()
            .ok()?;
        let m = run("pactl", &["get-sink-mute", "@DEFAULT_SINK@"])?;
        Some((pct.min(100) as u8, m.ends_with("yes")))
    }

    #[cfg(target_os = "linux")]
    pub fn step(by: i32) {
        // Never past 100%: `+10%` alone keeps going (and distorts).
        let arg = match read() {
            Some((v, _)) => format!("{}%", (i32::from(v) + by).clamp(0, 100)),
            None => format!("{by:+}%"),
        };
        let _ = run("pactl", &["set-sink-volume", "@DEFAULT_SINK@", &arg]);
    }

    #[cfg(target_os = "linux")]
    pub fn mute(on: Option<bool>) {
        let v = match on {
            Some(true) => "1",
            Some(false) => "0",
            None => "toggle",
        };
        let _ = run("pactl", &["set-sink-mute", "@DEFAULT_SINK@", v]);
    }

    /// Media keys for whatever is playing, through MPRIS (`playerctl`).
    #[cfg(target_os = "linux")]
    pub fn has_media() -> bool {
        run("playerctl", &["--version"]).is_some()
    }

    #[cfg(target_os = "linux")]
    pub fn media(key: &str) {
        let cmd = match key {
            "play_pause" => "play-pause",
            "next" => "next",
            "previous" => "previous",
            _ => return,
        };
        match crate::media_ctl::pick_player() {
            Some(p) => run("playerctl", &["--player", &p, cmd]),
            None => run("playerctl", &[cmd]),
        };
    }

    // macOS has no command for media keys: the keys' own events, which
    // need the Accessibility permission (`super::nx`).
    #[cfg(target_os = "macos")]
    pub fn has_media() -> bool {
        super::slides::mac::trusted()
    }

    #[cfg(target_os = "macos")]
    pub fn media(key: &str) {
        let k = match key {
            "play_pause" => super::nx::PLAY,
            "next" => super::nx::NEXT,
            "previous" => super::nx::PREVIOUS,
            _ => return,
        };
        super::nx::tap(k);
    }

    #[cfg(not(any(target_os = "macos", target_os = "linux")))]
    pub fn has_media() -> bool {
        false
    }

    #[cfg(not(any(target_os = "macos", target_os = "linux")))]
    pub fn media(_key: &str) {}

    #[cfg(not(any(target_os = "macos", target_os = "linux")))]
    pub fn read() -> Option<(u8, bool)> {
        None
    }

    #[cfg(not(any(target_os = "macos", target_os = "linux")))]
    pub fn step(_by: i32) {}

    #[cfg(not(any(target_os = "macos", target_os = "linux")))]
    pub fn mute(_on: Option<bool>) {}
}

/// The screen's brightness, a step up or down: Linux `brightnessctl` (a
/// laptop's backlight; it asks logind, so no root), macOS the brightness
/// keys' own events (needs Accessibility, `nx`).
mod brightness {
    /// Checked once (asked on every status).
    #[cfg(target_os = "linux")]
    pub fn available() -> bool {
        static HAS: std::sync::OnceLock<bool> = std::sync::OnceLock::new();
        *HAS.get_or_init(|| {
            let lit = std::fs::read_dir("/sys/class/backlight").is_ok_and(|mut d| d.next().is_some());
            lit && std::process::Command::new("brightnessctl")
                .arg("--version")
                .output()
                .is_ok_and(|o| o.status.success())
        })
    }

    /// The dimmest it goes from here: about 5% of the backlight's range
    /// (0 is a black screen on many laptops, with no picture to find
    /// "Brighter" by).
    #[cfg(target_os = "linux")]
    fn floor() -> u64 {
        std::fs::read_dir("/sys/class/backlight")
            .ok()
            .and_then(|mut d| d.next())
            .and_then(|e| e.ok())
            .and_then(|e| std::fs::read_to_string(e.path().join("max_brightness")).ok())
            .and_then(|v| v.trim().parse::<u64>().ok())
            .map_or(1, |max| (max / 20).max(1))
    }

    #[cfg(target_os = "linux")]
    pub fn step(up: bool) {
        let by = if up { "10%+" } else { "10%-" };
        let min = format!("--min-value={}", floor());
        let ok = std::process::Command::new("brightnessctl")
            .args(["-q", min.as_str(), "set", by])
            .output()
            .is_ok_and(|o| o.status.success());
        if !ok {
            eprintln!("[device] brightnessctl couldn't change the brightness");
        }
    }

    #[cfg(target_os = "macos")]
    pub fn available() -> bool {
        super::slides::mac::trusted()
    }

    #[cfg(target_os = "macos")]
    pub fn step(up: bool) {
        super::nx::tap(if up { super::nx::BRIGHTNESS_UP } else { super::nx::BRIGHTNESS_DOWN });
    }

    #[cfg(not(any(target_os = "macos", target_os = "linux")))]
    pub fn available() -> bool {
        false
    }

    #[cfg(not(any(target_os = "macos", target_os = "linux")))]
    pub fn step(_up: bool) {}
}

/// A Mac's special keys (brightness, play, next...) as the keyboard sends
/// them: "system defined" events (subtype 8) whose data holds the key
/// (`NX_KEYTYPE_*`) and down or up, posted as if typed. macOS delivers them
/// once my-domain is allowed under Accessibility.
#[cfg(target_os = "macos")]
#[allow(unsafe_code)]
mod nx {
    use objc2::encode::{Encode, Encoding, RefEncode};
    use objc2::runtime::{AnyClass, AnyObject};
    use objc2::msg_send;

    pub const BRIGHTNESS_UP: i64 = 2;
    pub const BRIGHTNESS_DOWN: i64 = 3;
    pub const PLAY: i64 = 16;
    pub const NEXT: i64 = 17;
    pub const PREVIOUS: i64 = 18;

    /// `NSEventTypeSystemDefined`, and the subtype special keys use.
    const SYSTEM_DEFINED: usize = 14;
    const SPECIAL_KEY: i16 = 8;
    /// `kCGHIDEventTap`.
    const HID_EVENT_TAP: u32 = 0;

    #[repr(C)]
    #[derive(Clone, Copy)]
    struct Point {
        x: f64,
        y: f64,
    }
    // SAFETY: laid out as CGPoint (two doubles), which NSPoint is.
    unsafe impl Encode for Point {
        const ENCODING: Encoding = Encoding::Struct("CGPoint", &[f64::ENCODING, f64::ENCODING]);
    }

    /// A `CGEventRef`'s target.
    #[repr(C)]
    struct CgEvent {
        _private: [u8; 0],
    }
    // SAFETY: only ever behind a pointer, as `struct __CGEvent *`.
    unsafe impl RefEncode for CgEvent {
        const ENCODING_REF: Encoding = Encoding::Pointer(&Encoding::Struct("__CGEvent", &[]));
    }

    #[link(name = "CoreGraphics", kind = "framework")]
    extern "C" {
        fn CGEventPost(tap: u32, event: *mut std::ffi::c_void);
    }

    /// Press and let go of special key `key`; false if it couldn't be made.
    pub fn tap(key: i64) -> bool {
        let Some(cls) = AnyClass::get(c"NSEvent") else {
            return false;
        };
        objc2::rc::autoreleasepool(|_| {
            let mut ok = true;
            for down in [true, false] {
                let flags: usize = if down { 0xa00 } else { 0xb00 };
                let data1 = (key << 16) | if down { 0xa << 8 } else { 0xb << 8 };
                // SAFETY: NSEvent's documented class method, with arguments
                // of its types; it returns an autoreleased event (or nil),
                // kept alive by the pool around this. Its CGEvent is owned
                // by the NSEvent, posted here and never released by us.
                unsafe {
                    let ev: *mut AnyObject = msg_send![
                        cls,
                        otherEventWithType: SYSTEM_DEFINED,
                        location: Point { x: 0.0, y: 0.0 },
                        modifierFlags: flags,
                        timestamp: 0.0f64,
                        windowNumber: 0isize,
                        context: std::ptr::null_mut::<AnyObject>(),
                        subtype: SPECIAL_KEY,
                        data1: data1 as isize,
                        data2: -1isize
                    ];
                    // A key whose down failed still gets its up (nothing
                    // stays held).
                    if ev.is_null() {
                        ok = false;
                        continue;
                    }
                    let cg: *mut CgEvent = msg_send![ev, CGEvent];
                    if cg.is_null() {
                        ok = false;
                        continue;
                    }
                    CGEventPost(HID_EVENT_TAP, cg.cast());
                }
            }
            ok
        })
    }
}

/// The actions here that need "control" (`Engine::guard_actions`): they
/// press keys (media, brightness, slides, volume) or lock this computer.
pub const GUARDED: &[&str] = &["lock", "slides", "media", "brightness", "volume", "mute", "run"];

/// Presentation remote: the keys a slide clicker sends, typed into whatever
/// window is in front (PowerPoint, Keynote, Impress, Google Slides, a PDF
/// viewer). `next` / `previous` are Page Down / Page Up, `black` is B.
mod slides {
    /// Whether keys can be sent here; else what's missing, for the user.
    #[cfg(target_os = "linux")]
    pub fn ready() -> Result<(), &'static str> {
        let wayland = std::env::var("XDG_SESSION_TYPE").is_ok_and(|t| t == "wayland");
        // Wayland: wtype (xdotool would reach only the X apps under it);
        // X11: xdotool.
        if wayland {
            has("wtype", &["-h"]).then_some(()).ok_or("wtype")
        } else {
            let xdotool = std::env::var_os("DISPLAY").is_some() && has("xdotool", &["version"]);
            xdotool.then_some(()).ok_or("xdotool")
        }
    }

    #[cfg(target_os = "linux")]
    fn has(cmd: &str, args: &[&str]) -> bool {
        std::process::Command::new(cmd).args(args).output().is_ok()
    }

    #[cfg(target_os = "linux")]
    pub fn press(key: &str) -> Result<(), &'static str> {
        let (x, w) = match key {
            "next" => ("Next", "Next"),
            "previous" => ("Prior", "Prior"),
            "black" => ("b", "b"),
            _ => return Ok(()),
        };
        ready().map_err(|_| {
            "Install xdotool (X11) or wtype (Wayland) to change slides from your phone."
        })?;
        let wayland = std::env::var("XDG_SESSION_TYPE").is_ok_and(|t| t == "wayland");
        let ok = if wayland {
            run("wtype", &["-k", w])
        } else {
            run("xdotool", &["key", x])
        };
        if ok {
            Ok(())
        } else {
            Err("The key couldn't be sent.")
        }
    }

    #[cfg(target_os = "linux")]
    fn run(cmd: &str, args: &[&str]) -> bool {
        std::process::Command::new(cmd)
            .args(args)
            .output()
            .is_ok_and(|o| o.status.success())
    }

    /// Key events through CoreGraphics. macOS only delivers them once the
    /// user has allowed my-domain under Privacy & Security > Accessibility;
    /// until then this says so instead of offering the remote.
    #[cfg(target_os = "macos")]
    #[allow(unsafe_code)]
    pub(super) mod mac {
        use std::ffi::c_void;

        #[link(name = "ApplicationServices", kind = "framework")]
        extern "C" {
            fn AXIsProcessTrusted() -> bool;
        }

        #[link(name = "CoreGraphics", kind = "framework")]
        extern "C" {
            fn CGEventCreateKeyboardEvent(
                source: *const c_void,
                keycode: u16,
                key_down: bool,
            ) -> *mut c_void;
            fn CGEventPost(tap: u32, event: *mut c_void);
        }

        #[link(name = "CoreFoundation", kind = "framework")]
        extern "C" {
            fn CFRelease(cf: *const c_void);
        }

        /// `kCGHIDEventTap`: as if typed on the keyboard.
        const HID_EVENT_TAP: u32 = 0;

        pub fn trusted() -> bool {
            // SAFETY: no arguments; only reads this process's permission.
            unsafe { AXIsProcessTrusted() }
        }

        /// Press and release virtual key `code`.
        pub fn tap(code: u16) -> bool {
            for down in [true, false] {
                // SAFETY: a null source is allowed (the default source);
                // the event is checked for null, posted, then released
                // exactly once (it was created here, so we own it).
                unsafe {
                    let ev = CGEventCreateKeyboardEvent(std::ptr::null(), code, down);
                    if ev.is_null() {
                        return false;
                    }
                    CGEventPost(HID_EVENT_TAP, ev);
                    CFRelease(ev);
                }
            }
            true
        }
    }

    #[cfg(target_os = "macos")]
    pub fn ready() -> Result<(), &'static str> {
        if mac::trusted() {
            Ok(())
        } else {
            Err("accessibility")
        }
    }

    #[cfg(target_os = "macos")]
    pub fn press(key: &str) -> Result<(), &'static str> {
        // Virtual key codes: Page Down 121, Page Up 116, B 11.
        let code = match key {
            "next" => 121,
            "previous" => 116,
            "black" => 11,
            _ => return Ok(()),
        };
        let needs = "Allow my-domain under System Settings > Privacy & Security > Accessibility to change slides from your phone.";
        if !mac::trusted() {
            return Err(needs);
        }
        if mac::tap(code) {
            Ok(())
        } else {
            Err(needs)
        }
    }

    #[cfg(not(any(target_os = "macos", target_os = "linux")))]
    pub fn ready() -> Result<(), &'static str> {
        Err("unsupported")
    }

    #[cfg(not(any(target_os = "macos", target_os = "linux")))]
    pub fn press(_key: &str) -> Result<(), &'static str> {
        Err("Changing slides isn't supported on this computer yet.")
    }
}

/// Keeping the computer awake for a while ("don't sleep while I copy this"):
/// macOS `caffeinate -d -i -t <secs>`, Linux `systemd-inhibit` around a
/// `sleep <secs>`. One at a time: a new request replaces the old one, 0
/// minutes stops it; the child ends by itself when the time is up.
mod awake {
    use std::process::{Child, Command, Stdio};
    use std::sync::Mutex;
    use std::time::{SystemTime, UNIX_EPOCH};

    /// The running inhibitor and when it ends (unix seconds).
    static CURRENT: Mutex<Option<(Child, u64)>> = Mutex::new(None);

    fn now() -> u64 {
        SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map_or(0, |d| d.as_secs())
    }

    /// The command that keeps the machine awake for `secs`.
    pub(super) fn command(secs: u64) -> Option<(String, Vec<String>)> {
        let secs = secs.to_string();
        if cfg!(target_os = "macos") {
            Some((
                "caffeinate".into(),
                vec!["-d".into(), "-i".into(), "-t".into(), secs],
            ))
        } else if cfg!(target_os = "linux") {
            Some((
                "systemd-inhibit".into(),
                vec![
                    "--what=idle:sleep".into(),
                    "--who=my-domain".into(),
                    "--why=Kept awake from another of your devices".into(),
                    "--mode=block".into(),
                    "sleep".into(),
                    secs,
                ],
            ))
        } else {
            None
        }
    }

    /// The tool is there (macOS always has `caffeinate`).
    pub fn available() -> bool {
        match command(1) {
            Some((cmd, _)) if cmd == "caffeinate" => true,
            Some((cmd, _)) => Command::new(cmd)
                .arg("--version")
                .stdout(Stdio::null())
                .stderr(Stdio::null())
                .status()
                .is_ok_and(|s| s.success()),
            None => false,
        }
    }

    /// When the current keep-awake ends, if one is running.
    pub fn until() -> Option<u64> {
        let mut cur = CURRENT.lock().ok()?;
        let running = match cur.as_mut() {
            Some((child, until)) => matches!(child.try_wait(), Ok(None)) && *until > now(),
            None => false,
        };
        if !running {
            *cur = None;
        }
        cur.as_ref().map(|(_, until)| *until)
    }

    /// Stay awake for `secs` from now (0 = stop).
    /// Keep awake for `secs` (0 stops). `Err` says why it couldn't, for
    /// the user: e.g. Linux refuses a sleep inhibitor to an app outside the
    /// logged-in desktop session, and `systemd-inhibit` then exits at once.
    pub fn keep(secs: u64) -> Result<(), String> {
        let Ok(mut cur) = CURRENT.lock() else {
            return Ok(());
        };
        if let Some((mut child, _)) = cur.take() {
            let _ = child.kill();
            let _ = child.wait();
        }
        if secs == 0 {
            return Ok(());
        }
        let Some((cmd, args)) = command(secs) else {
            return Err("Keeping awake isn't supported on this computer.".into());
        };
        let mut child = Command::new(&cmd)
            .args(&args)
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .spawn()
            .map_err(|e| format!("Couldn't run {cmd}: {e}"))?;
        // A refused inhibitor ends right away; a working one runs on.
        std::thread::sleep(std::time::Duration::from_millis(400));
        if let Ok(Some(status)) = child.try_wait() {
            if !status.success() {
                return Err(format!(
                    "{cmd} was refused (the system may only allow this to apps \
                     started from your desktop session)."
                ));
            }
        }
        *cur = Some((child, now() + secs));
        Ok(())
    }
}

/// Locking the screen ("I walked away and left it open").
pub(crate) mod screen {
    use std::process::Command;

    #[cfg_attr(windows, allow(dead_code))]
    fn ok(cmd: &str, args: &[&str]) -> bool {
        Command::new(cmd)
            .args(args)
            .output()
            .is_ok_and(|o| o.status.success())
    }

    /// The display sleeps; with "require password after sleep" on (the
    /// default), that locks the Mac.
    #[cfg(target_os = "macos")]
    pub fn can_lock() -> bool {
        true
    }

    #[cfg(target_os = "macos")]
    pub fn lock() {
        ok("pmset", &["displaysleepnow"]);
    }

    /// Through logind (works on every desktop that locks on its signal),
    /// then the freedesktop screensaver as a fallback.
    #[cfg(target_os = "linux")]
    pub fn can_lock() -> bool {
        ok("loginctl", &["--version"])
    }

    #[cfg(target_os = "linux")]
    pub fn lock() {
        let sessions = graphical_sessions();
        for id in &sessions {
            ok("loginctl", &["lock-session", id]);
        }
        // Desktops (GNOME, KDE, Xfce...) lock on logind's signal and say so.
        std::thread::sleep(std::time::Duration::from_millis(1500));
        let locked = sessions.iter().any(|id| {
            Command::new("loginctl")
                .args(["show-session", id, "-p", "LockedHint", "--value"])
                .output()
                .is_ok_and(|o| String::from_utf8_lossy(&o.stdout).trim() == "yes")
        });
        if locked || ok("xdg-screensaver", &["lock"]) {
            return;
        }
        // A bare window manager (i3, sway...) has nobody listening: run its
        // locker ourselves. It stays up until unlocked, so don't wait.
        for locker in ["i3lock", "swaylock", "slock"] {
            if let Ok(mut child) = Command::new(locker).spawn() {
                std::thread::spawn(move || child.wait());
                return;
            }
        }
    }

    /// This user's sessions on a screen (X11 or Wayland). Not just
    /// `XDG_SESSION_ID`: an app started from a terminal over ssh would
    /// lock that text session instead.
    #[cfg(target_os = "linux")]
    fn graphical_sessions() -> Vec<String> {
        let me = Command::new("id")
            .arg("-u")
            .output()
            .map(|o| String::from_utf8_lossy(&o.stdout).trim().to_string())
            .unwrap_or_default();
        let list = Command::new("loginctl")
            .args(["list-sessions", "--no-legend"])
            .output()
            .map(|o| String::from_utf8_lossy(&o.stdout).to_string())
            .unwrap_or_default();
        list.lines()
            .filter_map(|l| {
                let mut cols = l.split_whitespace();
                let (id, uid) = (cols.next()?, cols.next()?);
                (uid == me).then(|| id.to_string())
            })
            .filter(|id| {
                Command::new("loginctl")
                    .args(["show-session", id, "-p", "Type", "--value"])
                    .output()
                    .is_ok_and(|o| {
                        let t = String::from_utf8_lossy(&o.stdout);
                        matches!(t.trim(), "x11" | "wayland")
                    })
            })
            .collect()
    }

    #[cfg(not(any(target_os = "macos", target_os = "linux")))]
    pub fn can_lock() -> bool {
        false
    }

    #[cfg(not(any(target_os = "macos", target_os = "linux")))]
    pub fn lock() {}
}

/// (percent 0-100, plugged in), or `None` without a battery.
#[cfg(target_os = "macos")]
fn read_battery() -> Option<(u8, bool)> {
    let out = std::process::Command::new("pmset")
        .args(["-g", "batt"])
        .output()
        .ok()?;
    parse_pmset(&String::from_utf8_lossy(&out.stdout))
}

#[cfg(target_os = "linux")]
fn read_battery() -> Option<(u8, bool)> {
    for entry in std::fs::read_dir("/sys/class/power_supply").ok()?.flatten() {
        let dir = entry.path();
        let read = |f: &str| std::fs::read_to_string(dir.join(f)).map(|s| s.trim().to_string());
        if read("type").ok().as_deref() != Some("Battery") {
            continue;
        }
        let Some(level) = read("capacity").ok().and_then(|c| c.parse::<u8>().ok()) else {
            continue;
        };
        let status = read("status").unwrap_or_default();
        return Some((level.min(100), status == "Charging" || status == "Full"));
    }
    None
}

#[cfg(not(any(target_os = "macos", target_os = "linux")))]
fn read_battery() -> Option<(u8, bool)> {
    None
}

/// (free, total) bytes of the disk holding `dir`, from `df` (macOS and
/// Linux); `None` elsewhere or if it can't be read.
#[cfg(unix)]
fn read_storage(dir: &std::path::Path) -> Option<(u64, u64)> {
    let out = std::process::Command::new("df")
        .arg("-kP")
        .arg(dir)
        .output()
        .ok()?;
    parse_df(&String::from_utf8_lossy(&out.stdout))
}

/// Free and total bytes on the disk holding `dir` (the health check).
pub(crate) fn storage_of(dir: &std::path::Path) -> Option<(u64, u64)> {
    read_storage(dir)
}

#[cfg(not(unix))]
fn read_storage(_dir: &std::path::Path) -> Option<(u64, u64)> {
    None
}

/// `df -kP <dir>`:
///   Filesystem   1024-blocks      Used Available Capacity Mounted on
///   /dev/disk3s5   482797652 400000000  70000000      86% /System/Volumes/Data
/// The numbers are the three before the `NN%` column (the mount point may
/// hold spaces). Returns (available, total) in bytes.
#[cfg_attr(not(unix), allow(dead_code))]
fn parse_df(out: &str) -> Option<(u64, u64)> {
    let cols: Vec<&str> = out.lines().nth(1)?.split_whitespace().collect();
    let pct = cols.iter().position(|c| c.ends_with('%'))?;
    let num = |i: usize| cols.get(i)?.parse::<u64>().ok();
    let (total, free) = (num(pct.checked_sub(3)?)?, num(pct - 1)?);
    Some((free * 1024, total * 1024))
}

/// `pmset -g batt`:
///   Now drawing from 'AC Power'
///    -InternalBattery-0 (id=22610019) <TAB> 82%; charging; 0:54 remaining present: true
#[cfg_attr(not(target_os = "macos"), allow(dead_code))]
fn parse_pmset(out: &str) -> Option<(u8, bool)> {
    let plugged = out.lines().next()?.contains("'AC Power'");
    let line = out.lines().find(|l| l.contains("InternalBattery"))?;
    let pct = line.split_whitespace().find_map(|w| w.strip_suffix("%;"))?;
    Some((pct.parse::<u8>().ok()?.min(100), plugged))
}

/// A sibling is looking for this computer: bring the window to the front and
/// show an OS notification. The UI hears the same `ring-event` and plays the
/// sound until it is dismissed.
pub fn on_ring(app: &AppHandle, from: &str) {
    if let Some(w) = app.get_webview_window("main") {
        let _ = w.unminimize();
        let _ = w.show();
        let _ = w.set_focus();
    }
    let name = crate::notify::device_name(app, from);
    // Asked for on purpose: shown even while pop-ups are held for Do Not
    // Disturb.
    crate::notify::post_always(
        app,
        "my-domain",
        &format!("{name} is looking for this computer"),
    );
}

/// The web page that searches `app` for `query` (a computer has no apps for
/// these: the browser does it).
fn search_url(app: &str, query: &str) -> Option<String> {
    let q = urlencode(query.trim());
    if q.is_empty() {
        return None;
    }
    Some(match app {
        "youtube" => format!("https://www.youtube.com/results?search_query={q}"),
        "spotify" => format!("https://open.spotify.com/search/{q}"),
        "web" => format!("https://duckduckgo.com/?q={q}"),
        _ => return None,
    })
}

/// Percent-encode everything but unreserved characters.
fn urlencode(s: &str) -> String {
    s.bytes()
        .map(|b| match b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => {
                (b as char).to_string()
            }
            _ => format!("%{b:02X}"),
        })
        .collect()
}

/// Open a link a sibling sent, in the default browser. The core only emits
/// http(s) links; checked again here since this hands it to the OS.
pub fn on_open_url(app: &AppHandle, url: &str) {
    if !mdcore::features::device::is_openable(url) {
        return;
    }
    if let Err(e) = app.opener().open_url(url, None::<&str>) {
        eprintln!("[device] couldn't open {url}: {e}");
    }
}

#[cfg(test)]
mod tests {
    use super::{parse_df, parse_pmset, search_url};

    #[test]
    fn search_pages() {
        assert_eq!(
            search_url("youtube", " miles davis & co "),
            Some("https://www.youtube.com/results?search_query=miles%20davis%20%26%20co".into())
        );
        assert_eq!(
            search_url("spotify", "Kind of Blue").as_deref(),
            Some("https://open.spotify.com/search/Kind%20of%20Blue")
        );
        assert!(search_url("web", "\u{e9}t\u{e9}")
            .unwrap()
            .ends_with("%C3%A9t%C3%A9"));
        assert_eq!(search_url("tiktok", "x"), None);
        assert_eq!(search_url("youtube", "  "), None);
    }

    #[test]
    fn keep_awake_runs_the_os_tool_for_the_time_asked() {
        let cmd = super::awake::command(1800);
        if cfg!(target_os = "macos") {
            let (c, args) = cmd.expect("macOS has caffeinate");
            assert_eq!(c, "caffeinate");
            assert_eq!(args, ["-d", "-i", "-t", "1800"]);
        } else if cfg!(target_os = "linux") {
            let (c, args) = cmd.expect("Linux uses systemd-inhibit");
            assert_eq!(c, "systemd-inhibit");
            assert!(args.iter().any(|a| a == "--what=idle:sleep"));
            assert_eq!(args[args.len() - 2..], ["sleep", "1800"]);
        }
    }

    #[test]
    fn reads_df() {
        let linux = "Filesystem 1024-blocks Used Available Capacity Mounted on\n/dev/nvme0n1p4 209715200 140509184 69206016 68% /home/my disk\n";
        assert_eq!(
            parse_df(linux),
            Some((69_206_016 * 1024, 209_715_200 * 1024))
        );
        // Inode columns after the capacity (macOS without -P) are ignored.
        let mac = "Filesystem 1024-blocks Used Available Capacity iused ifree %iused Mounted on\n/dev/disk3s5 482797652 400000000 70000000 86% 1 2 0% /System/Volumes/Data\n";
        assert_eq!(parse_df(mac), Some((70_000_000 * 1024, 482_797_652 * 1024)));
        assert_eq!(parse_df("Filesystem\n"), None);
    }

    #[test]
    fn reads_pmset() {
        let on_ac = "Now drawing from 'AC Power'\n -InternalBattery-0 (id=22610019)\t82%; charging; 0:54 remaining present: true\n";
        assert_eq!(parse_pmset(on_ac), Some((82, true)));
        let on_battery = "Now drawing from 'Battery Power'\n -InternalBattery-0 (id=1)\t100%; discharged; 5:00 remaining present: true\n";
        assert_eq!(parse_pmset(on_battery), Some((100, false)));
        assert_eq!(parse_pmset("Now drawing from 'AC Power'\n"), None);
    }
}
