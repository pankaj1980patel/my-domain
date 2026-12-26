// The phone as this computer's touchpad and keyboard (mdcore
// `features::input`): the core hands over pointer moves, clicks, scrolls,
// typed text, a few named keys and any key by its HID code (the phone's
// full keyboard, played as `kvm` plays keys), here with `enigo`.
//
// One thread owns the `enigo` handle and plays the events in the order they
// came. A button held down (a drag from another computer's picture of this
// screen) is let go here if its sender goes quiet. On macOS, nothing is delivered until the user allows my-domain under
// Privacy & Security > Accessibility; until then one notice says so (once per
// run) instead of failing silently. On Linux X11, `enigo` talks to the X
// server. On Wayland the events go through the RemoteDesktop portal (asked
// once, then remembered), else `/dev/uinput` when this user may write it
// (`md_portal`; never asks for root); with neither, `enigo` reaches only X
// (XWayland) windows.
//
// Three- and four-finger swipes become this computer's own shortcuts (see
// `shortcut`), the way a laptop's touchpad does it:
// - three fingers left/right: switch to the previous/next app;
// - four fingers left/right: switch desktops (Spaces on a Mac);
// - three or four fingers up: show all windows; down: show the desktop
//   (a Mac: the app's windows, App Exposé).

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::{self, Receiver, RecvTimeoutError, SyncSender, TrySendError};
use std::sync::{Mutex, OnceLock};
use std::time::{Duration, Instant};

use enigo::{Axis, Button, Coordinate, Direction, Enigo, Key, Keyboard, Mouse, Settings};
use mdcore::model::{InputEvent, InputKey, MouseButton, SwipeDir};
use tauri::AppHandle;

/// Pixels of scrolling on the phone per wheel step here.
const PX_PER_STEP: i32 = 20;

/// Why input can't be played back here yet, for the phone to show: macOS
/// "accessibility"; Linux "display" with no X server to talk to, or
/// "wayland_input" on Wayland with neither the portal nor uinput (nor
/// XWayland).
pub fn ready() -> Result<(), &'static str> {
    #[cfg(target_os = "macos")]
    if !crate::device::accessibility_trusted() {
        return Err("accessibility");
    }
    #[cfg(target_os = "linux")]
    {
        if wayland_input() {
            return Ok(());
        }
        if std::env::var_os("DISPLAY").is_none() {
            return Err(if md_portal::Session::wayland() {
                "wayland_input"
            } else {
                "display"
            });
        }
    }
    Ok(())
}

/// `ready`, remembered for 2 s when it says yes: on a Mac it's an
/// Accessibility call, and a touchpad drag plays many messages a second.
fn ready_cached() -> Result<(), &'static str> {
    static OK_AT: Mutex<Option<Instant>> = Mutex::new(None);
    let mut at = OK_AT.lock().unwrap_or_else(|e| e.into_inner());
    if at.is_some_and(|t| t.elapsed() < Duration::from_secs(2)) {
        return Ok(());
    }
    let r = ready();
    *at = r.is_ok().then(Instant::now);
    r
}

/// Wayland, with the RemoteDesktop portal or uinput to play input through.
#[cfg(target_os = "linux")]
pub(crate) fn wayland_input() -> bool {
    md_portal::Session::wayland() && md_portal::service::input_way().is_ok()
}

/// Messages waiting for the input thread; a full queue drops pure
/// pointer motion (it's relative and stale by then), never a click or key.
const QUEUE: usize = 256;

/// A held button with nothing heard for this long is let go: the link or
/// the other window is gone (a holding sender repeats its spot every second).
const HOLD_LIMIT: Duration = Duration::from_secs(4);

/// Only pointer moves, spots and scrolls.
fn motion_only(events: &[InputEvent]) -> bool {
    events.iter().all(|e| {
        matches!(
            e,
            InputEvent::Move { .. } | InputEvent::Scroll { .. } | InputEvent::Point { .. }
        )
    })
}

/// Pointer motion added up: the newest spot (it undoes the moves before
/// it), then one move for those after, then one scroll.
fn merge_motion(events: Vec<InputEvent>) -> Vec<InputEvent> {
    let (mut mx, mut my, mut sx, mut sy) = (0i32, 0i32, 0i32, 0i32);
    let mut spot = None;
    for e in &events {
        match e {
            InputEvent::Move { dx, dy } => {
                mx = mx.saturating_add(*dx);
                my = my.saturating_add(*dy);
            }
            InputEvent::Scroll { dx, dy } => {
                sx = sx.saturating_add(*dx);
                sy = sy.saturating_add(*dy);
            }
            InputEvent::Point { .. } => {
                spot = Some(e.clone());
                (mx, my) = (0, 0);
            }
            _ => {}
        }
    }
    let mut out = Vec::with_capacity(3);
    out.extend(spot);
    if mx != 0 || my != 0 {
        out.push(InputEvent::Move { dx: mx, dy: my });
    }
    if sx != 0 || sy != 0 {
        out.push(InputEvent::Scroll { dx: sx, dy: sy });
    }
    out
}

/// The input thread: take what's queued and play it, adding up consecutive
/// motion-only messages first (a backlog of moves is one move, applied once).
fn run(app: AppHandle, rx: Receiver<Vec<InputEvent>>) {
    let mut player = Player::default();
    loop {
        let next = if player.buttons.is_empty() {
            rx.recv().map_err(|_| RecvTimeoutError::Disconnected)
        } else {
            rx.recv_timeout(HOLD_LIMIT)
        };
        let mut batch = match next {
            Ok(b) => b,
            Err(RecvTimeoutError::Timeout) => {
                player.let_go(&app);
                continue;
            }
            Err(RecvTimeoutError::Disconnected) => return,
        };
        while let Ok(next) = rx.try_recv() {
            if motion_only(&batch) && motion_only(&next) {
                batch.extend(next);
            } else {
                let b = if motion_only(&batch) { merge_motion(batch) } else { batch };
                player.play(&app, &b);
                batch = next;
            }
        }
        let b = if motion_only(&batch) { merge_motion(batch) } else { batch };
        if !b.is_empty() {
            player.play(&app, &b);
        }
    }
}

/// Play `events` back, in order, on the input thread.
pub fn play(app: &AppHandle, events: Vec<InputEvent>) {
    static TX: OnceLock<SyncSender<Vec<InputEvent>>> = OnceLock::new();
    let tx = TX.get_or_init(|| {
        let (tx, rx) = mpsc::sync_channel::<Vec<InputEvent>>(QUEUE);
        let app = app.clone();
        std::thread::Builder::new()
            .name("remote-input".into())
            .spawn(move || run(app, rx))
            .ok();
        tx
    });
    // Motion a full queue turned away before goes first, so it isn't lost.
    static LEFT: Mutex<Vec<InputEvent>> = Mutex::new(Vec::new());
    let events = {
        let mut left = LEFT.lock().unwrap_or_else(|e| e.into_inner());
        if left.is_empty() {
            events
        } else {
            let mut all = std::mem::take(&mut *left);
            all.extend(events);
            all
        }
    };
    match tx.try_send(events) {
        Ok(()) | Err(TrySendError::Disconnected(_)) => {}
        Err(TrySendError::Full(events)) => {
            if motion_only(&events) {
                // Relative motion is stale later, but its sum still counts:
                // kept and sent with the next message.
                *LEFT.lock().unwrap_or_else(|e| e.into_inner()) = merge_motion(events);
            } else {
                let _ = tx.send(events);
            }
        }
    }
}

#[derive(Default)]
struct Player {
    enigo: Option<Enigo>,
    /// Keys (HID codes) the phone's keyboard holds down now; let go at the
    /// end of each message, so none stays stuck.
    held: Vec<u16>,
    /// Mouse buttons held down now (a drag): kept across messages, with
    /// the modifier keys held with them.
    buttons: Vec<MouseButton>,
    /// Scroll pixels not yet a whole wheel step.
    rest_x: i32,
    rest_y: i32,
}

impl Player {
    fn hold(&mut self, button: MouseButton, down: bool) {
        self.buttons.retain(|b| *b != button);
        if down {
            self.buttons.push(button);
        }
    }

    /// Let go of every button still held.
    fn let_go(&mut self, app: &AppHandle) {
        let ups: Vec<InputEvent> = self
            .buttons
            .iter()
            .map(|&button| InputEvent::Button {
                button,
                down: false,
            })
            .collect();
        self.play(app, &ups);
        // Also when it couldn't be played, or this would repeat forever.
        self.buttons.clear();
    }

    fn play(&mut self, app: &AppHandle, events: &[InputEvent]) {
        if let Err(why) = ready_cached() {
            tell_once(app, why);
            return;
        }
        #[cfg(target_os = "linux")]
        if wayland_input() {
            self.play_wayland(app, events);
            return;
        }
        if self.enigo.is_none() {
            let settings = Settings {
                // We say so ourselves (once), rather than macOS's prompt
                // popping up on every event.
                open_prompt_to_get_permissions: false,
                ..Settings::default()
            };
            match Enigo::new(&settings) {
                Ok(e) => self.enigo = Some(e),
                Err(e) => {
                    eprintln!("[input] can't control this computer: {e}");
                    tell_once(app, "enigo");
                    return;
                }
            }
        }
        for e in events {
            if let Err(err) = self.one(e) {
                // The kind only: a text event may be a password.
                eprintln!("[input] {}: {err}", input_kind(e));
            }
        }
        // A drag keeps its modifier keys until the button comes up.
        if !self.buttons.is_empty() {
            return;
        }
        if let Some(enigo) = self.enigo.as_mut() {
            for code in self.held.drain(..).rev() {
                let _ = crate::kvm::press(enigo, code, Direction::Release);
            }
        }
    }

    /// Wayland: through the portal (or uinput).
    #[cfg(target_os = "linux")]
    fn play_wayland(&mut self, app: &AppHandle, events: &[InputEvent]) {
        for e in events {
            if let InputEvent::Button { button, down } = e {
                self.hold(*button, *down);
            }
        }
        let mut rest = (self.rest_x, self.rest_y);
        let done = md_portal::service::with_input(|inj| {
            for e in events {
                // The kind only: a text event may be a password.
                wayland::one(inj, e, &mut rest)
                    .map_err(|err| format!("{}: {err}", input_kind(e)))?;
            }
            Ok::<(), String>(())
        });
        (self.rest_x, self.rest_y) = rest;
        match done {
            Ok(Ok(())) => {}
            Ok(Err(e)) => {
                // The session ended (stopped from the desktop's indicator):
                // a new one next time.
                eprintln!("[input] {e}");
                md_portal::service::input_reset();
            }
            Err(e) => {
                eprintln!("[input] can't control this computer: {e}");
                tell_once(app, "wayland_denied");
            }
        }
    }

    fn one(&mut self, e: &InputEvent) -> Result<(), enigo::InputError> {
        if let InputEvent::Button { button, down } = e {
            self.hold(*button, *down);
        }
        let Some(enigo) = self.enigo.as_mut() else {
            return Ok(());
        };
        match e {
            InputEvent::Move { dx, dy } => enigo.move_mouse(*dx, *dy, Coordinate::Rel),
            InputEvent::Click { button } => enigo.button(mouse_button(*button), Direction::Click),
            // With a button down, `move_mouse` makes drag events on a Mac.
            InputEvent::Button { button, down } => {
                let dir = if *down {
                    Direction::Press
                } else {
                    Direction::Release
                };
                enigo.button(mouse_button(*button), dir)
            }
            InputEvent::Scroll { dx, dy } => {
                let (sx, rx) = steps(self.rest_x + dx);
                let (sy, ry) = steps(self.rest_y + dy);
                (self.rest_x, self.rest_y) = (rx, ry);
                if sy != 0 {
                    enigo.scroll(sy, Axis::Vertical)?;
                }
                if sx != 0 {
                    enigo.scroll(sx, Axis::Horizontal)?;
                }
                Ok(())
            }
            InputEvent::Text { text } => enigo.text(text),
            InputEvent::Key { key } => {
                let k = match key {
                    InputKey::Enter => Key::Return,
                    InputKey::Backspace => Key::Backspace,
                    InputKey::Left => Key::LeftArrow,
                    InputKey::Right => Key::RightArrow,
                    InputKey::Up => Key::UpArrow,
                    InputKey::Down => Key::DownArrow,
                    InputKey::Esc => Key::Escape,
                };
                enigo.key(k, Direction::Click)
            }
            InputEvent::KeyCode { code, down } => {
                self.held.retain(|c| c != code);
                if *down {
                    self.held.push(*code);
                }
                let dir = if *down {
                    Direction::Press
                } else {
                    Direction::Release
                };
                crate::kvm::press(enigo, *code, dir)
            }
            InputEvent::Point { x, y } => {
                let (w, h) = enigo.main_display()?;
                let scale = i32::from(mdcore::features::input::POINT_SCALE);
                let at = |v: u16, size: i32| (i32::from(v) * (size - 1)) / scale;
                enigo.move_mouse(at(*x, w), at(*y, h), Coordinate::Abs)
            }
            InputEvent::Gesture { fingers, dir } => {
                let (mods, key) = shortcut(*fingers, *dir);
                press_combo(enigo, mods, key)
            }
            // Touches for a phone's screen: nothing to do on a computer.
            InputEvent::Tap { .. } | InputEvent::Swipe { .. } => Ok(()),
        }
    }
}

fn mouse_button(b: MouseButton) -> Button {
    match b {
        MouseButton::Left => Button::Left,
        MouseButton::Right => Button::Right,
        MouseButton::Middle => Button::Middle,
    }
}

/// Paste into the app in front: Cmd+V on a Mac, Ctrl+V elsewhere ("Insert
/// where I am", `insert_capture`). Only with the permission input already
/// needs (`ready`); says why not otherwise.
pub fn paste() -> Result<(), &'static str> {
    ready().map_err(|why| match why {
        "accessibility" => {
            "Allow my-domain under Privacy & Security \u{203a} Accessibility to paste for you."
        }
        _ => "There\u{2019}s no screen here to paste into.",
    })?;
    #[cfg(target_os = "linux")]
    if wayland_input() {
        use md_portal::keys::code;
        return match md_portal::service::with_input(|inj| {
            inj.combo(&[code::LEFTCTRL], wayland::KEY_V)
        }) {
            Ok(Ok(())) => Ok(()),
            Ok(Err(_)) => Err("Couldn\u{2019}t press the keys."),
            Err(_) => Err("my-domain wasn\u{2019}t allowed to type here."),
        };
    }
    let mut enigo =
        Enigo::new(&Settings::default()).map_err(|_| "Couldn\u{2019}t reach the keyboard.")?;
    let held: &[Key] = if cfg!(target_os = "macos") {
        &[Key::Meta]
    } else {
        &[Key::Control]
    };
    // macOS: the V key by its code (9). Looking up which key types "v" asks
    // the input source, which crashes off the main thread.
    #[cfg(target_os = "macos")]
    let v = Key::Other(9);
    #[cfg(not(target_os = "macos"))]
    let v = Key::Unicode('v');
    press_combo(&mut enigo, held, v).map_err(|_| "Couldn\u{2019}t press the keys.")
}

/// Hold `mods`, press `key`, let go of `mods` (in reverse), even if a
/// press fails half way.
fn press_combo(enigo: &mut Enigo, mods: &[Key], key: Key) -> Result<(), enigo::InputError> {
    let mut held = Vec::new();
    let mut result = Ok(());
    for m in mods {
        match enigo.key(*m, Direction::Press) {
            Ok(()) => held.push(*m),
            Err(e) => {
                result = Err(e);
                break;
            }
        }
    }
    if result.is_ok() {
        result = enigo.key(key, Direction::Click);
    }
    for m in held.iter().rev() {
        let _ = enigo.key(*m, Direction::Release);
    }
    result
}

/// The shortcut for a swipe on this computer: modifiers to hold, then the
/// key. Fingers moving left show what's to the right (as on a touchpad).
fn shortcut(fingers: u8, dir: SwipeDir) -> (&'static [Key], Key) {
    use SwipeDir::*;
    #[cfg(target_os = "macos")]
    {
        match (fingers, dir) {
            (3, Right) => (&[Key::Meta], Key::Tab),
            (3, Left) => (&[Key::Meta, Key::Shift], Key::Tab),
            (_, Left) => (&[Key::Control], Key::RightArrow),
            (_, Right) => (&[Key::Control], Key::LeftArrow),
            (_, Up) => (&[Key::Control], Key::UpArrow),
            (_, Down) => (&[Key::Control], Key::DownArrow),
        }
    }
    #[cfg(target_os = "windows")]
    {
        match (fingers, dir) {
            (3, Right) => (&[Key::Alt], Key::Tab),
            (3, Left) => (&[Key::Alt, Key::Shift], Key::Tab),
            (_, Left) => (&[Key::Control, Key::Meta], Key::RightArrow),
            (_, Right) => (&[Key::Control, Key::Meta], Key::LeftArrow),
            (_, Up) => (&[Key::Meta], Key::Tab),
            (_, Down) => (&[Key::Meta], Key::Unicode('d')),
        }
    }
    #[cfg(not(any(target_os = "macos", target_os = "windows")))]
    {
        // GNOME and KDE both know these.
        match (fingers, dir) {
            (3, Right) => (&[Key::Alt], Key::Tab),
            (3, Left) => (&[Key::Alt, Key::Shift], Key::Tab),
            (_, Left) => (&[Key::Control, Key::Alt], Key::RightArrow),
            (_, Right) => (&[Key::Control, Key::Alt], Key::LeftArrow),
            (_, Up) => (&[], Key::Meta),
            (_, Down) => (&[Key::Meta], Key::Unicode('d')),
        }
    }
}

/// Whole wheel steps in `px` pixels, and the pixels left over.
fn steps(px: i32) -> (i32, i32) {
    (px / PX_PER_STEP, px % PX_PER_STEP)
}

/// Tell the user, once per run, why the phone's touchpad does nothing.
fn tell_once(app: &AppHandle, why: &str) {
    static TOLD: AtomicBool = AtomicBool::new(false);
    if TOLD.swap(true, Ordering::Relaxed) {
        return;
    }
    let body = match why {
        "accessibility" => {
            "To use your phone as a touchpad, allow my-domain in System Settings > \
             Privacy & Security > Accessibility, then try again."
        }
        "display" => "Your phone's touchpad needs an X11 session (or XWayland) on this computer.",
        "wayland_input" => {
            "On Wayland, your phone's touchpad needs your desktop's remote desktop portal \
             (xdg-desktop-portal-gnome or -kde) or access to /dev/uinput. See Help \u{203a} \
             Troubleshooting."
        }
        "wayland_denied" => {
            "my-domain wasn't allowed to control this computer. Use your phone's touchpad again \
             in a couple of minutes to be asked again."
        }
        _ => "Your phone's touchpad couldn't control this computer.",
    };
    crate::notify::post_always(app, "my-domain can't use your phone as a touchpad", body);
}

/// Wayland: one event through the portal's (or uinput's) session.
#[cfg(target_os = "linux")]
mod wayland {
    use md_portal::keys::code;
    use md_portal::Injector;
    use mdcore::model::{InputEvent, InputKey, MouseButton, SwipeDir};

    /// evdev KEY_D and KEY_V.
    const KEY_D: u16 = 32;
    pub const KEY_V: u16 = 47;

    fn number(b: MouseButton) -> u8 {
        match b {
            MouseButton::Left => 1,
            MouseButton::Right => 2,
            MouseButton::Middle => 3,
        }
    }

    pub fn one(inj: &mut Injector, e: &InputEvent, rest: &mut (i32, i32)) -> Result<(), String> {
        match e {
            InputEvent::Move { dx, dy } => inj.motion(*dx, *dy),
            InputEvent::Click { button } => {
                let b = number(*button);
                inj.button(b, true)?;
                inj.button(b, false)
            }
            InputEvent::Button { button, down } => inj.button(number(*button), *down),
            InputEvent::Scroll { dx, dy } => {
                let (sx, rx) = super::steps(rest.0 + dx);
                let (sy, ry) = super::steps(rest.1 + dy);
                *rest = (rx, ry);
                if sx != 0 || sy != 0 {
                    inj.wheel(sx, sy)?;
                }
                Ok(())
            }
            InputEvent::Text { text } => inj.text(text),
            InputEvent::Key { key } => {
                let k = match key {
                    InputKey::Enter => code::ENTER,
                    InputKey::Backspace => code::BACKSPACE,
                    InputKey::Left => code::LEFT,
                    InputKey::Right => code::RIGHT,
                    InputKey::Up => code::UP,
                    InputKey::Down => code::DOWN,
                    InputKey::Esc => code::ESC,
                };
                inj.combo(&[], k)
            }
            InputEvent::KeyCode { code, down } => match crate::kvm_keys::to_evdev(*code) {
                Some(c) => inj.key(c, *down),
                None => Ok(()),
            },
            InputEvent::Point { x, y } => {
                // The first screen the portal shared (none: uinput, which
                // can't place the pointer).
                let Some(s) = inj.screens().first().copied() else {
                    return Ok(());
                };
                let scale = f64::from(mdcore::features::input::POINT_SCALE);
                let px = s.x + f64::from(*x) * (s.w - 1.0) / scale;
                let py = s.y + f64::from(*y) * (s.h - 1.0) / scale;
                inj.warp(px, py);
                Ok(())
            }
            InputEvent::Gesture { fingers, dir } => {
                let (mods, key) = shortcut(*fingers, *dir);
                inj.combo(mods, key)
            }
            InputEvent::Tap { .. } | InputEvent::Swipe { .. } => Ok(()),
        }
    }

    /// The same shortcuts as `super::shortcut` on Linux, as evdev keys.
    fn shortcut(fingers: u8, dir: SwipeDir) -> (&'static [u16], u16) {
        use SwipeDir::*;
        match (fingers, dir) {
            (3, Right) => (&[code::LEFTALT], code::TAB),
            (3, Left) => (&[code::LEFTALT, code::LEFTSHIFT], code::TAB),
            (_, Left) => (&[code::LEFTCTRL, code::LEFTALT], code::RIGHT),
            (_, Right) => (&[code::LEFTCTRL, code::LEFTALT], code::LEFT),
            (_, Up) => (&[], code::LEFTMETA),
            (_, Down) => (&[code::LEFTMETA], KEY_D),
        }
    }
}

/// What kind of event `e` is, for the log (never what it carries).
fn input_kind(e: &InputEvent) -> &'static str {
    match e {
        InputEvent::Move { .. } => "move",
        InputEvent::Click { .. } => "click",
        InputEvent::Button { .. } => "button",
        InputEvent::Scroll { .. } => "scroll",
        InputEvent::Text { .. } => "text",
        InputEvent::Key { .. } => "key",
        InputEvent::KeyCode { .. } => "key_code",
        InputEvent::Gesture { .. } => "gesture",
        InputEvent::Point { .. } => "point",
        InputEvent::Tap { .. } => "tap",
        InputEvent::Swipe { .. } => "swipe",
    }
}

#[cfg(test)]
mod tests {
    use super::{shortcut, steps};
    use enigo::Key;
    use mdcore::model::SwipeDir;

    #[test]
    fn swipes_become_shortcuts() {
        // Three fingers sideways switch apps (Tab), four switch desktops
        // (arrows), whatever the computer.
        assert_eq!(shortcut(3, SwipeDir::Right).1, Key::Tab);
        assert!(shortcut(3, SwipeDir::Left).0.contains(&Key::Shift));
        assert_eq!(shortcut(4, SwipeDir::Left).1, Key::RightArrow);
        assert_eq!(shortcut(4, SwipeDir::Right).1, Key::LeftArrow);
    }

    #[test]
    fn the_log_names_the_kind_never_the_typed_text() {
        let e = mdcore::model::InputEvent::Text {
            text: "hunter2".into(),
        };
        assert_eq!(super::input_kind(&e), "text");
    }

    #[test]
    fn a_backlog_keeps_the_newest_spot() {
        use mdcore::model::InputEvent::{Move, Point};
        let got = super::merge_motion(vec![
            Point { x: 1, y: 1 },
            Move { dx: 2, dy: 0 },
            Point { x: 9, y: 9 },
            Move { dx: 3, dy: 0 },
        ]);
        assert_eq!(got, [Point { x: 9, y: 9 }, Move { dx: 3, dy: 0 }]);
    }

    #[test]
    fn scroll_pixels_become_wheel_steps() {
        assert_eq!(steps(45), (2, 5));
        assert_eq!(steps(-45), (-2, -5));
        assert_eq!(steps(19), (0, 19));
    }
}
