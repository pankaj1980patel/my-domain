//! The phone as a touchpad and keyboard, and Do Not Disturb following the
//! phone (see `features::input`, `features::dnd`).

use super::*;
use crate::model::{InputEvent, InputKey, MouseButton, SwipeDir};

impl<P: Platform> Engine<P> {
    // --- touchpad and keyboard: the phone's side ---

    /// Move a computer's pointer by `dx`, `dy` pixels. Moves add up and go
    /// out together every `features::input::BATCH_EVERY`, so call this for
    /// every touch move. Fails with `NoLink` (and starts connecting) when
    /// there's no link to the computer: input is never queued.
    pub fn input_move(&self, node_id: &str, dx: i32, dy: i32) -> crate::Result<()> {
        crate::features::input::add(&self.ctx, node_id, dx, dy, false)
    }

    /// Scroll on a computer by `dx`, `dy` pixels: positive `dy` scrolls
    /// down (towards the end of the page, as dragging two fingers up does on
    /// a touchpad), positive `dx` to the right. Batched like moves.
    pub fn input_scroll(&self, node_id: &str, dx: i32, dy: i32) -> crate::Result<()> {
        crate::features::input::add(&self.ctx, node_id, dx, dy, true)
    }

    /// Click `button` ("left", "right" or "middle") on a computer.
    pub fn input_click(&self, node_id: &str, button: &str) -> crate::Result<()> {
        let button = MouseButton::parse(button)
            .ok_or_else(|| CoreError::InvalidInput(format!("not a mouse button: {button}")))?;
        self.send_input(node_id, vec![InputEvent::Click { button }])
    }

    /// Type `text` on a computer (control characters are left out).
    pub fn input_text(&self, node_id: &str, text: &str) -> crate::Result<()> {
        self.send_input(
            node_id,
            vec![InputEvent::Text {
                text: text.to_string(),
            }],
        )
    }

    /// Press `key` on a computer: "enter", "backspace", "left", "right",
    /// "up", "down" or "esc".
    pub fn input_key(&self, node_id: &str, key: &str) -> crate::Result<()> {
        let key = InputKey::parse(key)
            .ok_or_else(|| CoreError::InvalidInput(format!("not a key: {key}")))?;
        self.send_input(node_id, vec![InputEvent::Key { key }])
    }

    /// Press `key` (a USB HID usage code, keyboard page) on a computer with
    /// the modifier keys `mods` held (HID codes too, 0xE0 to 0xE7): all of
    /// them down, `key` down and up, then the modifiers up, in one message.
    /// `key` 0 presses just the modifiers (the Windows key alone). Codes
    /// outside the keyboard page are refused.
    pub fn input_combo(&self, node_id: &str, mods: &[u16], key: u16) -> crate::Result<()> {
        if mods.len() > 8 || mods.iter().chain([&key]).any(|c| *c > 0xE7) {
            return Err(CoreError::InvalidInput("not a key code".into()));
        }
        let mut events = Vec::new();
        let down = |code: u16, down: bool| InputEvent::KeyCode { code, down };
        events.extend(mods.iter().map(|m| down(*m, true)));
        if key != 0 {
            events.push(down(key, true));
            events.push(down(key, false));
        }
        events.extend(mods.iter().rev().map(|m| down(*m, false)));
        if events.is_empty() {
            return Ok(());
        }
        self.send_input(node_id, events)
    }

    /// Put a computer's pointer at a spot on its main screen: `x`, `y` in
    /// ten-thousandths of its width and height from the top left (see
    /// `features::input::POINT_SCALE`), e.g. where you tapped on a picture
    /// of the screen.
    pub fn input_point(&self, node_id: &str, x: u16, y: u16) -> crate::Result<()> {
        self.send_input(node_id, vec![InputEvent::Point { x, y }])
    }

    /// A three- or four-finger swipe on a computer: `dir` is "left",
    /// "right", "up" or "down", the way the fingers moved. The computer
    /// turns it into its own shortcut (see the desktop's `remote_input`).
    pub fn input_gesture(&self, node_id: &str, fingers: u8, dir: &str) -> crate::Result<()> {
        let dir = SwipeDir::parse(dir)
            .ok_or_else(|| CoreError::InvalidInput(format!("not a direction: {dir}")))?;
        if !(3..=4).contains(&fingers) {
            return Err(CoreError::InvalidInput(format!(
                "gestures use 3 or 4 fingers, not {fingers}"
            )));
        }
        self.send_input(node_id, vec![InputEvent::Gesture { fingers, dir }])
    }

    /// Move the pointer on another device's screen while hovering over or
    /// dragging its picture: lossy, the newest spot wins (buttons go by
    /// `send_input`).
    pub fn input_pointer(&self, node_id: &str, x: u16, y: u16) -> crate::Result<()> {
        crate::features::input::point(&self.ctx, node_id, x, y)
    }

    /// Send input events to a computer now, after any pending moves and
    /// scrolls. It plays them back if it allows remote input (it lists
    /// "input" in its status actions then).
    pub fn send_input(&self, node_id: &str, events: Vec<InputEvent>) -> crate::Result<()> {
        crate::features::input::send(&self.ctx, node_id, events)
    }

    /// A press on another phone's picture of its screen (see
    /// `features::input::press`): a tap, long press or swipe, from where it
    /// went down to where it came up, in ten-thousandths of the picture,
    /// held `ms` milliseconds. The phone plays it only while it shares its
    /// screen with this device and its owner allows control.
    pub fn phone_touch(
        &self,
        node_id: &str,
        (x, y): (u16, u16),
        (x2, y2): (u16, u16),
        ms: u32,
    ) -> crate::Result<()> {
        let e = crate::features::input::press(x, y, x2, y2, ms);
        crate::features::input::send(&self.ctx, node_id, vec![e])
    }

    // --- touchpad and keyboard: the computer's side ---

    // --- per-device permissions (`features::perms`) ---

    /// What `node_id` is allowed here: control this computer, see this
    /// screen, take over its mouse and keyboard. All off until allowed.
    pub fn peer_permissions(&self, node_id: &str) -> crate::features::perms::PeerPermissions {
        crate::features::perms::of(&self.ctx, node_id)
    }

    /// The device actions that need "control" here, like input (e.g.
    /// "lock", "media", "slides"): from a device not allowed, refused and
    /// you're asked. Set by the app at start; empty by default.
    pub fn guard_actions(&self, names: Vec<String>) {
        crate::features::perms::guard_actions(&self.ctx, &names);
    }

    /// Every device allowed anything here.
    pub fn all_permissions(&self) -> Vec<crate::features::perms::PeerPermissions> {
        crate::features::perms::all(&self.ctx)
    }

    /// Allow (`on`) `node_id` to do `perm` ("control", "screen", "kvm")
    /// here, or not. Off takes effect at once (a watch or a session with
    /// it ends). Kept across restarts and in the settings backup.
    pub fn set_peer_permission(&self, node_id: &str, perm: &str, on: bool) -> crate::Result<()> {
        let p = perm_of(perm)?;
        crate::features::perms::set(&self.ctx, p, node_id, on)
    }

    /// Whether `node_id` may do `perm` here now: always, or "once" and
    /// still in use.
    pub fn peer_allowed(&self, node_id: &str, perm: &str) -> bool {
        perm_of(perm).is_ok_and(|p| crate::features::perms::allowed(&self.ctx, p, node_id))
    }

    /// What `node_id` was allowed "once" for `perm` is used up (its
    /// session ended here, e.g. the phone's camera stopped).
    pub fn permission_session_ended(&self, node_id: &str, perm: &str) {
        if let Ok(p) = perm_of(perm) {
            crate::features::perms::session_ended(&self.ctx, p, node_id);
        }
    }

    /// Ask device `node_id` to allow `perm` for this one (its owner
    /// answers there); only what `perms::ASKABLE` lists.
    pub fn request_peer_permission(&self, node_id: &str, perm: &str) -> crate::Result<()> {
        let p = perm_of(perm)?;
        crate::features::perms::request(&self.ctx, node_id, p)
    }

    /// The owner's answer to `CoreEvent::PermissionAsk`: "once" (while
    /// it's in use), "always", or "deny" (not asked again for a while).
    pub fn permission_answer(&self, node_id: &str, perm: &str, answer: &str) -> crate::Result<()> {
        let p = perm_of(perm)?;
        crate::features::perms::answer(&self.ctx, p, node_id, answer)
    }

    /// After the upgrade from the global switches: what was on for every
    /// device and is now off, until dismissed.
    pub fn permission_notice(&self) -> Option<crate::features::perms::PermissionNotice> {
        crate::features::perms::notice(&self.ctx)
    }

    pub fn dismiss_permission_notice(&self) {
        crate::features::perms::dismiss_notice(&self.ctx)
    }

    // --- waking a sleeping computer ---

    /// Whether `node` said it may be woken (Wake-on-LAN; see
    /// `features::wake`). Kept across restarts.
    pub fn can_wake(&self, node_id: &str) -> bool {
        !crate::features::wake::known(&self.ctx, node_id).is_empty()
    }

    /// Wake `node` from sleep: broadcasts its magic packet from here, and
    /// asks each other linked device of yours on its network (that says it
    /// can) to send it too. Works on a computer set to wake for network
    /// access. Fails when it never said it may be woken, or nothing could
    /// be sent.
    pub fn wake_device(&self, node_id: &str) -> crate::Result<crate::model::WakeReport> {
        crate::features::wake::wake(&self.ctx, node_id)
    }

    // --- screen sharing ---

    /// Start (`on`) or stop watching `node`'s screen: it sends snapshots
    /// (`CoreEvent::ScreenFrame`) while it allows it. A watch ends by itself
    /// after `features::screen::WATCH_FOR`, so renew it every
    /// `features::screen::RENEW_EVERY` while the screen shows. Over a live
    /// link only (fails with `NoLink` and starts connecting otherwise).
    pub fn screen_watch(&self, node_id: &str, on: bool) -> crate::Result<()> {
        crate::features::screen::watch(&self.ctx, node_id, on)
    }

    /// Tell those watching this screen where its pointer is (see
    /// `features::screen::send_cursor`); returns how many it went to.
    pub fn screen_cursor(&self, x: u16, y: u16, w: u32, h: u32) -> usize {
        crate::features::screen::send_cursor(&self.ctx, x, y, w, h)
    }

    /// `screen_watch`, asking for a picture `quality` ("low", "medium",
    /// "high") and `speed` ("slow", "normal", "fast").
    pub fn screen_watch_with(
        &self,
        node_id: &str,
        on: bool,
        quality: &str,
        speed: &str,
    ) -> crate::Result<()> {
        crate::features::screen::watch_with(&self.ctx, node_id, on, Some((quality, speed)), false)
    }

    /// `screen_watch_with`, saying this viewer plays H.264 `video` (see
    /// `features::screen`): a phone then sends video, not snapshots.
    pub fn screen_watch_video(
        &self,
        node_id: &str,
        on: bool,
        quality: &str,
        speed: &str,
        video: bool,
    ) -> crate::Result<()> {
        crate::features::screen::watch_with(&self.ctx, node_id, on, Some((quality, speed)), video)
    }

    /// The devices watching this screen now that play video.
    pub fn screen_video_watchers(&self) -> Vec<String> {
        crate::features::screen::video_watchers(&self.ctx)
    }

    /// Send a frame of this screen's video to those watching that play it
    /// (only those in `only`, if given); returns how many it went to.
    pub fn screen_video_to(
        &self,
        h264: &[u8],
        only: Option<&[String]>,
        width: u16,
        height: u16,
        key: bool,
    ) -> crate::Result<usize> {
        crate::features::screen::send_video_to(&self.ctx, h264, only, width, height, key)
    }

    /// A viewer's video queue overflowed and dropped its backlog since this
    /// was last called: make a key frame now (the viewer waits for one).
    pub fn screen_video_key_wanted(&self) -> bool {
        crate::features::screen::video_key_wanted(&self.ctx)
    }

    /// Ask `node_id`, whose screen's video this device plays, for a key frame.
    pub fn screen_ask_key_frame(&self, node_id: &str) -> crate::Result<()> {
        crate::features::screen::ask_key_frame(&self.ctx, node_id)
    }

    /// The best picture quality and speed those watching this screen asked
    /// for: ("low" | "medium" | "high", "slow" | "normal" | "fast").
    pub fn screen_wants(&self) -> (String, String) {
        crate::features::screen::wants(&self.ctx)
    }

    /// The devices watching this screen now: while there are any, take
    /// snapshots and send them with `screen_frame`.
    pub fn screen_watchers(&self) -> Vec<String> {
        crate::features::screen::watchers(&self.ctx)
    }

    /// Send a snapshot of this screen (a JPEG, at most
    /// `features::screen::MAX_FRAME_BYTES`) to everyone watching; returns
    /// how many it went to.
    pub fn screen_frame(&self, jpeg: &[u8]) -> crate::Result<usize> {
        crate::features::screen::send_frame(&self.ctx, jpeg)
    }

    /// `screen_frame`, to those of `nodes` watching only: a phone shares
    /// its screen with the computers its owner chose.
    pub fn screen_frame_to(&self, jpeg: &[u8], nodes: &[String]) -> crate::Result<usize> {
        crate::features::screen::send_frame_to(&self.ctx, jpeg, Some(nodes))
    }

    /// Tell computer `node` this device shares its screen with it (`on`;
    /// it starts watching, `CoreEvent::ScreenOffer` there), or stopped.
    /// Only to a computer whose status says `"screen_view": true` (older
    /// ones would show it as a chat message). Over a live link only.
    pub fn screen_offer(&self, node_id: &str, on: bool) -> crate::Result<()> {
        crate::features::screen::offer(&self.ctx, node_id, on)
    }

    // --- a phone's camera on a computer (features::camera) ---

    /// Whether `node` said it knows the camera messages (`camera_view`):
    /// only then is a camera asked for, offered or turned about.
    pub fn camera_supported(&self, node_id: &str) -> bool {
        crate::features::camera::supports(&self.ctx, node_id)
    }

    /// Computer: ask phone `node` to show its camera here (`on`; its owner
    /// is asked every time; renew every `features::screen::RENEW_EVERY`
    /// while it shows), or stop. Frames arrive as `CoreEvent::CameraFrame`,
    /// its answers as `CoreEvent::CameraOffer`. Fails with `Unsupported`
    /// for a phone that didn't say `camera_view`, `NoLink` (and starts
    /// connecting) without a link.
    pub fn camera_watch(&self, node_id: &str, on: bool) -> crate::Result<()> {
        crate::features::camera::watch(&self.ctx, node_id, on)
    }

    /// Computer: ask the phone's camera to `op`: "switch" camera, "torch"
    /// (`on`), or take a "photo" (it comes as a file).
    pub fn camera_control(&self, node_id: &str, op: &str, on: bool) -> crate::Result<()> {
        crate::features::camera::control(&self.ctx, node_id, op, on)
    }

    /// Phone: the computers asking to see this camera now.
    pub fn camera_watchers(&self) -> Vec<String> {
        crate::features::camera::watchers(&self.ctx)
    }

    /// Phone: send a camera picture (a JPEG, at most
    /// `features::screen::MAX_FRAME_BYTES`) to those of `nodes` watching:
    /// the computers its owner allowed. Returns how many it went to.
    pub fn camera_frame_to(&self, jpeg: &[u8], nodes: &[String]) -> crate::Result<usize> {
        crate::features::camera::send_frame_to(&self.ctx, jpeg, nodes)
    }

    /// Phone: tell computer `node` its camera is on for it (and its state),
    /// or off and why. Over a live link only.
    pub fn camera_offer(
        &self,
        node_id: &str,
        state: &crate::features::camera::CameraState,
    ) -> crate::Result<()> {
        crate::features::camera::offer(&self.ctx, node_id, state)
    }

    // --- insert from phone (features::insert_capture) ---

    /// Whether `node` said it knows the insert messages (`insert_capture`):
    /// only then is it asked for a photo or a scan.
    pub fn insert_supported(&self, node_id: &str) -> bool {
        crate::features::insert_capture::supports(&self.ctx, node_id)
    }

    /// Computer: ask phone `node` for a photo or a scan (`mode`: "photo" or
    /// "scan"). Returns the request's id; the answer arrives as
    /// `InsertReceived` (or the request ends with `InsertEnded`). Fails
    /// with `Unsupported` for a phone that didn't say `insert_capture`,
    /// `NoLink` (and starts connecting) while nothing is known of it yet.
    pub fn insert_request(&self, node_id: &str, mode: &str) -> crate::Result<String> {
        crate::features::insert_capture::request(&self.ctx, node_id, mode)
    }

    /// Computer: the requests waiting on a phone: (id, phone, mode, sending).
    pub fn insert_pending(&self) -> Vec<(String, String, String, bool)> {
        crate::features::insert_capture::asked(&self.ctx)
    }

    /// Either end: cancel request `id` and tell the other end (`reason`, a
    /// short word: "cancelled", "no_permission", "error"...).
    pub fn insert_cancel(&self, id: &str, reason: &str) {
        crate::features::insert_capture::cancel(&self.ctx, id, reason)
    }

    /// Phone: the requests made of it now.
    pub fn insert_requests(&self) -> Vec<crate::features::insert_capture::InsertRequestInfo> {
        crate::features::insert_capture::requests(&self.ctx)
    }

    /// Phone: the capture screen for request `id` is up (the computer says
    /// "Take the photo on <phone>").
    pub fn insert_opened(&self, id: &str) -> crate::Result<()> {
        crate::features::insert_capture::opened(&self.ctx, id)
    }

    /// Phone: send the photo or scan at `path` as the answer to request `id`.
    pub fn insert_send(&self, id: &str, path: &str) -> crate::Result<()> {
        crate::features::insert_capture::send_file(&self.ctx, id, std::path::Path::new(path))
    }

    // --- Do Not Disturb ---

    /// This device's Do Not Disturb state, as the host reads it from the
    /// OS. Your other devices are told when it changes (`CoreEvent::Dnd`).
    pub fn set_dnd(&self, on: bool) {
        crate::features::dnd::set(&self.ctx, on);
    }

    /// Your devices that are in Do Not Disturb now (node ids).
    pub fn dnd_active(&self) -> Vec<String> {
        crate::features::dnd::active(&self.ctx)
    }

    // --- one device's audio on another (features::audio_share) ---
    // A phone's audio on a computer, or a computer's on a phone: the same
    // calls both ways round. The sink plays, the source sends.

    /// This device plays another's audio (`sink`) and/or sends its own
    /// (`source`). Said in its status (`audio_sink`, `audio_source`); off
    /// until set.
    pub fn set_audio_roles(&self, sink: bool, source: bool) {
        crate::features::audio_share::set_roles(&self.ctx, sink, source);
    }

    /// What `node` last said in its status: (it plays another device's
    /// audio, it sends its own). Kept across restarts.
    pub fn audio_caps(&self, node_id: &str) -> (bool, bool) {
        crate::features::audio_share::caps_of(&self.ctx, node_id)
    }

    /// Sink: ask source `node` to play its audio here (`on`; renew every
    /// `features::audio_share::RENEW_EVERY` while playing, a listen ends
    /// by itself after `LISTEN_FOR`), or to stop (also the answer "no" to
    /// its offer). Its frames arrive as `CoreEvent::AudioFrame` while this
    /// listens. Only to a device whose status says `audio_source`; over a
    /// live link only.
    pub fn audio_listen(&self, node_id: &str, on: bool) -> crate::Result<()> {
        crate::features::audio_share::listen(&self.ctx, node_id, on)
    }

    /// Source: the sinks listening to this device's audio now.
    pub fn audio_listeners(&self) -> Vec<String> {
        crate::features::audio_share::listeners(&self.ctx)
    }

    /// Source: tell sink `node` this device plays its audio to it (`on`;
    /// `CoreEvent::AudioOffer` there, and it listens once its owner agrees),
    /// or stopped (also the answer when its owner said no). Returns the
    /// rate to capture at for the link (48 kHz direct or to a device that
    /// reads Opus, 24 kHz relayed otherwise; 0 when stopping); over a
    /// Bluetooth-only link only to a device that reads Opus. Only to a device
    /// whose status says `audio_sink`.
    pub fn audio_offer(&self, node_id: &str, on: bool) -> crate::Result<u32> {
        crate::features::audio_share::offer(&self.ctx, node_id, on)
    }

    /// Source: send captured audio (s16le PCM, `channels` interleaved, at
    /// `rate` Hz, at most `features::audio_share::MAX_FRAME_BYTES`) to
    /// those of `nodes` listening; returns how many it went to.
    pub fn audio_frame_to(
        &self,
        pcm: &[u8],
        rate: u32,
        channels: u8,
        nodes: &[String],
    ) -> crate::Result<usize> {
        crate::features::audio_share::send_frame_to(&self.ctx, pcm, rate, channels, nodes)
    }
}

fn perm_of(perm: &str) -> crate::Result<crate::features::perms::Perm> {
    crate::features::perms::Perm::parse(perm)
        .ok_or_else(|| CoreError::InvalidInput(format!("not a permission: {perm}")))
}
