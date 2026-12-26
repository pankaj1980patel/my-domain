//! UI-bound events and the sink that delivers them. This unifies the two very
//! different delivery models:
//!   * desktop bridges each event to a Tauri `app.emit(...)` (push),
//!   * android records events into an inbox/snapshot drained by JNI poll calls.
//!
//! The Engine only ever calls `EventSink::emit`; the adapter decides how it
//! reaches the UI.

use serde::Serialize;
use serde_json::Value;

use crate::model::{IncomingMessage, Peer};
use crate::transport::TransportKind;

/// Picture, video and audio bytes go to JSON consumers (mdctl, the Android event
/// log path) as base64, as they always did; Rust consumers get the bytes.
fn b64<S: serde::Serializer>(bytes: &[u8], s: S) -> Result<S::Ok, S::Error> {
    use base64::Engine as _;
    s.serialize_str(&base64::engine::general_purpose::STANDARD.encode(bytes))
}

/// Serializes as an *internally tagged* object: the variant name goes into a
/// `"kind"` field next to the variant's own fields, e.g.
/// `{"kind":"notification","from":"…","title":"…","body":"…","app":null}`.
/// (Node analogy: a discriminated union with `kind` as the discriminant.)
#[derive(Clone, Debug, Serialize)]
#[serde(tag = "kind", rename_all = "snake_case")]
pub enum CoreEvent {
    /// The peer list changed (discovery, registry refresh, manual add/remove).
    PeersUpdated { peers: Vec<Peer> },
    /// A decrypted (or undecryptable) chat message arrived.
    MessageReceived(IncomingMessage),
    /// A peer acknowledged chat message `id` (it arrived).
    MessageDelivered { node_id: String, id: String },
    /// Chat message `id` will never be sent (waited too long, or too large).
    MessageExpired { node_id: String, id: String },
    /// A WebSocket connection to a peer was established.
    WsConnected { node_id: String },
    /// A WebSocket connection to a peer closed.
    WsDisconnected { node_id: String },
    /// A live peer-to-peer connection came up (over any transport). This is the
    /// single source of truth for the UI "connected" (green) indicator.
    PeerConnected {
        node_id: String,
        transport: TransportKind,
    },
    /// A live peer-to-peer connection went away (closed or went stale).
    PeerDisconnected { node_id: String },
    /// Progress of an in-flight `connect()` ladder, for UI feedback.
    ConnectProgress {
        node_id: String,
        stage: String,
        detail: Option<String>,
    },
    /// A clipboard value was synced from a peer (active mode).
    Clipboard {
        from: String,
        ip: String,
        protocol: String,
        action: String,
    },
    /// The clipboard history changed (newest first; see
    /// `Engine::clipboard_history`).
    ClipboardHistory {
        entries: Vec<crate::model::ClipEntry>,
    },
    /// A verification code from another device was put on this device's
    /// clipboard.
    CodeCopied {
        from: String,
        code: String,
        app: Option<String>,
    },
    /// Your phone sent a verification code to show here
    /// (`features::otp_relay`): show "Code 482913 from <app>" with Copy
    /// until `expires_at`. Never log it, keep it in a history or put it in
    /// the activity list; `Debug` hides the code.
    VerificationCode(crate::features::otp_relay::VerificationCode),
    /// Verification code `id` expired or was dismissed (it's wiped).
    VerificationCodeGone { id: String },
    /// A peer shared an OS notification.
    Notification {
        from: String,
        title: String,
        body: String,
        app: Option<String>,
        /// The notification's key on the phone, when it can be acted on
        /// (`Engine::notification_action`).
        #[serde(default, skip_serializing_if = "Option::is_none")]
        key: Option<String>,
        /// Its buttons, `[{"title": "Reply", "reply": true}, ...]`, in order;
        /// `reply` ones take text.
        #[serde(default, skip_serializing_if = "serde_json::Value::is_null")]
        actions: serde_json::Value,
        /// Conversation, pictures, private mode... (`features::notif_rich`),
        /// each field only when it came.
        #[serde(flatten)]
        extra: crate::features::notif_rich::NotifExtra,
    },
    /// App `pkg`'s icon on device `from` (asked for with
    /// `Engine::request_notification_icon`): a small JPEG, base64, and its
    /// id (`hash`, what notifications name it by).
    NotificationIcon {
        from: String,
        pkg: String,
        hash: String,
        data: String,
    },
    /// Another device asks this one to press button `index` of its
    /// notification `key` (with `text` for a reply), or to dismiss it
    /// (`index` -1).
    NotificationAction {
        from: String,
        key: String,
        index: i64,
        text: Option<String>,
    },
    /// A notification `from` shared (with `key`) went away there: swiped,
    /// opened, or cancelled by its app.
    NotificationRemoved { from: String, key: String },
    /// A peer shared an incoming/missed/ended call notification.
    CallNotification {
        from: String,
        caller: String,
        number: Option<String>,
        /// "ringing" | "missed" | "ended" | …
        state: String,
    },
    /// A peer shared call-history entries (opaque JSON payload).
    CallHistory {
        from: String,
        entries: serde_json::Value,
    },
    /// A producer device returned its shareable app list + which of them this
    /// device is currently subscribed to.
    AppsList {
        from: String,
        apps: serde_json::Value,       // [{ "pkg": ..., "label": ... }]
        subscribed: serde_json::Value, // [ "pkg", ... ]
    },
    /// A device answered `request_status` (`from` is its node id). `status`
    /// holds what its host app reported (`battery`: 0-100, `charging`) plus
    /// `platform`.
    DeviceStatus {
        from: String,
        status: serde_json::Value,
    },
    /// Another of your devices asks this one to ring (find my device).
    Ring { from: String },
    /// Another of your devices asks this one to open a web link, in app
    /// `app` (an Android package) if it's given and installed.
    OpenUrl {
        from: String,
        url: String,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        app: Option<String>,
    },
    /// Another of your devices asks this one to run action `name` (e.g.
    /// "flashlight" with `{"on": true}`); the host app carries it out.
    Action {
        from: String,
        name: String,
        args: serde_json::Value,
    },
    /// A file transfer moved on (`incoming`: to this device). `node_id` is
    /// the other device; `done` of `total` bytes are confirmed. `resumed`:
    /// it carried on from a partial file (after a dropped link or a
    /// restart), so `done` starts there rather than at 0 (only sent when
    /// true).
    FileProgress {
        id: String,
        node_id: String,
        name: String,
        done: u64,
        total: u64,
        incoming: bool,
        #[serde(skip_serializing_if = "std::ops::Not::not")]
        resumed: bool,
        /// One file of a batch (`TransferBatch` with this id): shown
        /// inside it rather than on its own row.
        #[serde(default, skip_serializing_if = "Option::is_none")]
        batch: Option<String>,
    },
    /// The user paused (or resumed) a transfer, here or on the other
    /// device. A paused one waits, keeping what it has, until resumed.
    FilePaused {
        id: String,
        node_id: String,
        incoming: bool,
        paused: bool,
    },
    /// A batch of files (a folder, or files sent together) moved on or
    /// changed state (`features::batches`).
    TransferBatch { item: crate::model::BatchItem },
    /// A file arrived and was saved at `path`.
    FileReceived {
        id: String,
        from: String,
        name: String,
        path: String,
        size: u64,
        /// A copied picture from the other device's clipboard: put it on
        /// this one's clipboard too.
        clipboard: bool,
        /// A file of a synced folder (`features::folder_sync`), already in
        /// its place there: no notice, and the host leaves it where it is.
        sync: bool,
    },
    /// A file asked for to preview (`Engine::preview_file`) arrived at
    /// `path`, in a temporary folder (not the downloads): show it, and
    /// leave it there (it goes when the app starts next).
    PreviewReady {
        id: String,
        node_id: String,
        name: String,
        path: String,
        size: u64,
    },
    /// The other device confirmed it saved our file.
    FileSent {
        id: String,
        node_id: String,
        name: String,
    },
    /// A transfer stopped for good (`reason` is for the user).
    FileFailed {
        id: String,
        node_id: String,
        name: String,
        incoming: bool,
        reason: String,
    },
    /// A device answered `list_folder` (request `req`): one page of folder
    /// `path` in its shared folder `root` (`root` "" = the shared folders
    /// themselves). `next` is the offset of the next page, if there is
    /// one; `error` says why there's no listing.
    FolderListing {
        from: String,
        req: String,
        root: String,
        path: String,
        entries: Vec<crate::model::RemoteEntry>,
        next: Option<u64>,
        error: Option<String>,
    },
    /// A device answered a file operation this one asked for (`op`:
    /// "delete", "rename", "mkdir", "move", "copy" or "open"; request
    /// `req`, see `features::fsops`): done (`ok`), or `error` says why
    /// (`not_allowed`: its owner hasn't allowed changing files; it was
    /// asked).
    FolderOpDone {
        from: String,
        req: String,
        op: String,
        ok: bool,
        error: Option<String>,
    },
    /// Device `from` tried to look in this device's shared folder `root`
    /// and couldn't: this app isn't allowed to read it (Android without
    /// storage access, say). The host offers its owner a one-tap way to
    /// allow it (`features::browse`).
    BrowseDenied { from: String, root: String },
    /// Device `from` asked this one to open the file at `path` (its own,
    /// in a shared folder; it is allowed to): open it with the default app
    /// for it, as if it had been tapped here (a video plays, a picture
    /// shows). `features::fsops`, `open`.
    OpenFile {
        from: String,
        name: String,
        path: String,
    },
    /// What's playing on device `from` changed (it pushes this to devices
    /// that asked for its status lately): `media` is `{title, artist?,
    /// album?, app?, state}` or `null` when nothing is playing.
    NowPlaying {
        from: String,
        media: serde_json::Value,
    },
    /// Device `from` asks this one to control what plays here
    /// (`features::media`, `media_cmd`): `action` is one of
    /// `features::media::ACTIONS` ("play", "pause", "play_pause", "next",
    /// "previous", "seek", "volume_up", "volume_down", "volume_set",
    /// "session"); `value` is the position in ms for "seek" and the level
    /// (on the scale this device sent as `volume_max`) for "volume_set";
    /// `session` the session it's meant for (for "session": the one to
    /// show from now on). Checked already; the host does it.
    MediaCommand {
        from: String,
        action: String,
        value: Option<i64>,
        session: Option<String>,
    },
    /// Another of your devices sent text to this one (`Engine::send_text`):
    /// `mode` "clipboard" (already on the clipboard if the core has one
    /// here; not in the core's history if `sensitive`) or "notify" (show it).
    TextShared {
        from: String,
        text: String,
        mode: String,
        /// The sender marked it sensitive (a password copied from a
        /// password manager): put it on the clipboard marked so (Android:
        /// `ClipDescription.EXTRA_IS_SENSITIVE`), keep it out of the
        /// history, and don't show it in a notice.
        #[serde(skip_serializing_if = "std::ops::Not::not")]
        sensitive: bool,
    },
    /// Another device wants a page of this device's gallery (`gallery_list`):
    /// the host lists `limit` photos/videos from `offset` (newest first), with
    /// thumbnails if `thumbs`, and answers with `Engine::gallery_reply`.
    GalleryRequest {
        from: String,
        req: String,
        offset: u64,
        limit: u32,
        thumbs: bool,
    },
    /// A device answered `list_gallery` (request `req`): one page of its
    /// photos and videos, newest first. `next` is the offset of the next
    /// page; `error` says why there's none (e.g. photo access not allowed).
    GalleryListing {
        from: String,
        req: String,
        items: Vec<crate::model::GalleryEntry>,
        next: Option<u64>,
        error: Option<String>,
    },
    /// The thumbnail of gallery item `id` (from request `req`): a small JPEG,
    /// base64 (`data:image/jpeg;base64,` + `jpeg` shows it).
    GalleryThumb {
        from: String,
        req: String,
        id: String,
        jpeg: String,
    },
    /// Another device asks this phone for its texts, calls or contacts,
    /// or to send a text (`features::phone_data`; it's allowed `phone`):
    /// the host reads (or sends) and answers with `Engine::phone_data_reply`.
    /// `args` are checked already (only what `what` uses).
    PhoneDataRequest {
        from: String,
        req: String,
        what: String,
        args: serde_json::Value,
    },
    /// A phone answered `phone_data_get` (request `req`): `items` (JSON,
    /// newest first), `next` the offset of the next page; `error` why
    /// there's none ("not_allowed": it asks its owner now).
    PhoneData {
        from: String,
        req: String,
        what: String,
        items: serde_json::Value,
        next: Option<u64>,
        error: Option<String>,
    },
    /// Where this device's photo backup stands (sent when it changes).
    BackupState(crate::model::BackupStatus),
    /// The synced folders, after any of them changed (state, counts, a new
    /// invitation, one removed).
    SyncPairs { pairs: Vec<crate::model::SyncPair> },
    /// Another device's battery is low (`alert` "low"), finished charging
    /// ("full") or reached the level chosen for it ("charged"), at `level`
    /// percent.
    BatteryAlert {
        from: String,
        alert: String,
        level: u8,
    },
    /// Another of your devices (a phone used as a touchpad and keyboard)
    /// sent pointer, click, scroll, text or key events for this computer
    /// to play back, in order. Only sent while remote input is allowed.
    Input {
        from: String,
        events: Vec<crate::model::InputEvent>,
    },
    /// "Share mouse and keyboard" (`features::kvm`): who this computer's
    /// mouse and keyboard are with changed: it started or stopped
    /// controlling another computer, or another computer started or
    /// stopped controlling this one (and why). The desktop captures its
    /// own input while "controlling", plays `KvmInput` while
    /// "controlled", and must let go of everything at "idle".
    KvmChanged { state: crate::model::KvmState },
    /// Mouse and keyboard events from the computer controlling this one,
    /// to play back in order. Many a second, and keys typed: the desktop
    /// never logs them or hands them to the window.
    KvmInput {
        from: String,
        events: Vec<crate::model::KvmEvent>,
    },
    /// Where your other computers sit around this one changed on another
    /// computer (`features::kvm`): the whole layout now.
    KvmLayout {
        layout: Vec<crate::model::KvmNeighbor>,
    },
    /// A phone asks this computer for its printers (`features::print`):
    /// list them and answer with `Engine::send_printers`.
    PrintersRequested { from: String },
    /// A computer's printers (`features::print`), as asked with
    /// `Engine::request_printers`; `on` false: it doesn't print for your
    /// phones (any more), and the list is empty.
    Printers {
        from: String,
        on: bool,
        printers: Vec<crate::features::print::Printer>,
    },
    /// A print job's PDF arrived from a phone (`features::print`): print
    /// it with `options` (check the printer is still one of this
    /// computer's), delete the file at `path`, and report how it went with
    /// `Engine::print_status`. It is not a received file (no
    /// `FileReceived`).
    PrintJob {
        id: String,
        from: String,
        name: String,
        path: String,
        size: u64,
        options: crate::features::print::PrintOptions,
    },
    /// How a print job this phone sent goes on the computer: "waiting"
    /// (its user is asked), "printing", "done" or "failed" (`reason`).
    PrintStatus {
        from: String,
        id: String,
        state: String,
        reason: Option<String>,
    },
    /// Another device went into (`on`) or out of Do Not Disturb.
    Dnd { from: String, on: bool },
    /// Labels your other devices set changed what devices are called here
    /// (`features::labels`): only the changed ones; a cleared one
    /// (`SharedLabel::is_cleared`) means "forget its label". Apply them to
    /// the app's own labels (that isn't a change to send back).
    LabelsChanged {
        labels: Vec<crate::model::SharedLabel>,
    },
    /// A device said what kind it is, or that changed
    /// (`features::device_kind`): the apps draw its icon from `device.icon`
    /// (unless you chose one as its label).
    DeviceKind {
        node: String,
        device: crate::model::DeviceKind,
    },
    /// A device at a glance changed: its state, route, icon, or whether its
    /// last seen is known (`features::presence`).
    Presence {
        node: String,
        presence: crate::features::presence::Presence,
    },
    /// A device shared a new wallpaper look, or stopped sharing it
    /// (`wallpaper: None`; `features::wallpaper`).
    Wallpaper {
        node: String,
        wallpaper: Option<crate::model::Wallpaper>,
    },
    /// Notes changed by your other devices (`features::notes`): the
    /// changed or new ones (conflict copies included) and the ids of ones
    /// deleted. Saving a note here makes no event.
    NotesChanged {
        notes: Vec<crate::model::Note>,
        removed: Vec<String>,
    },
    /// Timers started or changed on your other devices
    /// (`features::timers`): every timer shown now (a timer missing from
    /// it was cancelled or dismissed). Starting or changing one here makes
    /// no event.
    TimersChanged { timers: Vec<crate::model::Timer> },
    /// The "Read later" list changed on your other devices
    /// (`features::read_later`): the changed or new links and the ids of
    /// ones deleted. Saving here makes no event.
    ReadLaterChanged {
        items: Vec<crate::model::ReadLaterItem>,
        removed: Vec<String>,
    },
    /// A link downloaded on one of your devices at another's request
    /// (`features::remote_download`) changed state: asked, waiting for an
    /// answer (`state` "asking" on the downloading device: answer with
    /// `Engine::answer_remote_download`), queued, downloading, done, failed,
    /// cancelled or refused. Its progress comes as `FileProgress` with the
    /// same id (and its end as `FileReceived` / `FileSent` / `FileFailed`).
    RemoteDownload {
        item: crate::model::RemoteDownloadItem,
    },
    /// A side route for a big transfer (`features::wifi_direct`), `method`
    /// "wifi_direct" or "hotspot": the platform is asked to `op` "consent"
    /// (ask the user to leave this computer's Wi-Fi for the phone's
    /// hotspot; answer `Engine::wifi_direct_consent`), "host" a group (with
    /// the suggested `ssid` and `passphrase`, none for a hotspot; answer
    /// `Engine::wifi_direct_hosted` with what it used), "join" the group
    /// `ssid` with `passphrase` (`host_ip`: the host's address there, when
    /// it said; answer `Engine::wifi_direct_joined` with the host's
    /// address), or "leave" it (and go back to the Wi-Fi it was on). Either
    /// fails with `Engine::wifi_direct_failed`. Carries a passphrase: never
    /// log it.
    WifiDirectRequest {
        sid: String,
        node_id: String,
        method: String,
        op: String,
        #[serde(skip_serializing_if = "Option::is_none")]
        ssid: Option<String>,
        #[serde(skip_serializing_if = "Option::is_none")]
        passphrase: Option<String>,
        #[serde(skip_serializing_if = "Option::is_none")]
        host_ip: Option<String>,
    },
    /// Transfers with `node_id` go over a side route now (`active`), or no
    /// longer do; `via`: "wifi_direct" or "hotspot".
    WifiDirect {
        node_id: String,
        active: bool,
        via: String,
    },
    /// Device `from` sent its list of links (`features::links_map`): the
    /// map (`Engine::links_map`) may have changed. This device's own link
    /// changes come as `PeerConnected` / `PeerDisconnected`.
    LinksMapChanged { from: String },
    /// How a running media stream with a device stands
    /// (`features::nearby`): whether it's near, on a local low-latency link
    /// (the "Nearby · low latency" badge), and the end-to-end latency now
    /// and before the last move. When it changes, and every couple of
    /// seconds while a stream runs.
    NearbyMedia(crate::features::nearby::NearbyStatus),
    /// Device `node_id` came with another key than the one this device
    /// remembers (reinstalled, data cleared, or someone else using its id)
    /// and its direct connections are refused until the user trusts it
    /// (`Engine::trust_new_key`). Once per new key. Short fingerprints of
    /// the key it had and the one it came with.
    KeyChanged {
        node_id: String,
        name: String,
        old_fingerprint: String,
        new_fingerprint: String,
    },
    /// The removed devices changed (`features::revoke`): removed here or on
    /// another device of yours, or allowed again. The ones removed are
    /// already gone from the peers (`PeersUpdated`) and their links closed;
    /// the apps refresh their "Removed devices" list
    /// (`Engine::removed_devices`).
    RevocationsChanged { node_ids: Vec<String> },
    /// The passphrase change (`features::rekey`) moved on, here or on the
    /// device that started it, or a device of yours was seen using another
    /// passphrase. `state` as in `KeyRotation`; the apps refresh
    /// `Engine::key_rotation`.
    KeyRotationChanged { state: String },
    /// The server no longer takes this device's session: the account
    /// password was changed or "Sign out all devices" (or this session's
    /// "Sign out") was used on another device. The token is forgotten (the
    /// encryption key is kept); the apps ask for the password again
    /// (`Engine::sign_in_again`) instead of failing silently.
    SignedOut { username: String },
    /// How a speed test started with `Engine::speed_test` is going
    /// (`features::diag`). `phase`: "ping", "upload", "download" (with
    /// `done` of `total` bytes), then "done" (with `result`), "failed"
    /// (with `error`) or "cancelled".
    SpeedTest {
        node_id: String,
        id: String,
        phase: String,
        done: u64,
        total: u64,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        result: Option<crate::features::diag::SpeedResult>,
        #[serde(default, skip_serializing_if = "Option::is_none")]
        error: Option<String>,
    },
    /// Another of your devices started (`on`) or stopped watching this
    /// screen: while any does (`Engine::screen_watchers`), send snapshots
    /// with `Engine::screen_frame`.
    ScreenWatch { from: String, on: bool },
    /// A snapshot of another device's screen you're watching: a JPEG
    /// (raw bytes in Rust; base64 in `to_json`). `seq` counts up.
    ScreenFrame {
        from: String,
        seq: u64,
        #[serde(serialize_with = "b64")]
        jpeg: Vec<u8>,
    },
    /// A frame of a screen's video you're watching (it said `video`):
    /// H.264 in Annex B (raw bytes in Rust; base64 in `to_json`); `key`: a decoder can start from it (its
    /// SPS and PPS first). `seq` counts the video frames: a gap means one
    /// was missed, so wait for a key frame and ask for one
    /// (`Engine::screen_ask_key_frame`).
    ScreenVideo {
        from: String,
        seq: u64,
        /// When the sender sent it, ms since the Unix epoch by its clock (0: not said).
        ts_ms: u64,
        key: bool,
        width: u16,
        height: u16,
        #[serde(serialize_with = "b64")]
        data: Vec<u8>,
    },
    /// Encode this screen's video at most this fast (`features::rate`):
    /// the lowest any current viewer's link takes; `to` is that viewer.
    /// Sent when it moves by more than 10%.
    VideoRate {
        to: String,
        kbps: u32,
        fps: u32,
    },
    /// A device watching this screen's video asks for a key frame now.
    ScreenKeyFrame { from: String },
    /// Where the pointer is on a screen you're watching: `x`, `y` in
    /// ten-thousandths of it from the top left; `w` x `h` its size in its
    /// own pointer units (a move of `w` crosses it). Many times a second
    /// while it moves; the pictures leave the pointer out, so draw it here.
    ScreenCursor {
        from: String,
        x: u16,
        y: u16,
        w: u32,
        h: u32,
    },
    /// A phone started (`on`) sharing its screen with this computer, its
    /// owner's choice: watch it (`Engine::screen_watch`) to see it. Or it
    /// stopped (`!on`).
    ScreenOffer { from: String, on: bool },
    /// Another of your devices asked for something this device doesn't
    /// allow it (`perm`: "control", "screen" or "kvm"; `features::perms`):
    /// it was refused. Ask the owner (Allow once / Always / Don't allow)
    /// and answer with `Engine::permission_answer`. Never allow without
    /// that answer.
    PermissionAsk { from: String, perm: String },
    /// A device refused what this one asked for (`perm`), and why
    /// (`why`: "not_allowed", or "refused"): say so, and where to allow it.
    PermissionRefused {
        from: String,
        perm: String,
        why: String,
    },
    /// What device `node_id` is allowed here changed
    /// (`Engine::peer_permissions`).
    PermissionsChanged { node_id: String },
    /// A computer started (`on`) or stopped asking to see this phone's
    /// camera (`features::camera`): ask the owner, then send its frames
    /// with `Engine::camera_frame_to` while it watches
    /// (`Engine::camera_watchers`). A renewal is not reported.
    CameraWatch { from: String, on: bool },
    /// A picture from a phone's camera this computer asked to see: a JPEG
    /// (bytes), as `ScreenFrame`.
    CameraFrame {
        from: String,
        seq: u64,
        #[serde(serialize_with = "b64")]
        jpeg: Vec<u8>,
    },
    /// A phone's camera is on for this computer (`on`; its owner said yes),
    /// with which camera and the torch (`None`: it has none), or it's off
    /// (`reason`: "declined", "stopped", "locked", ...).
    CameraOffer {
        from: String,
        on: bool,
        front: bool,
        torch: Option<bool>,
        reason: Option<String>,
    },
    /// The computer watching this camera asks it to `op`: "switch" the
    /// camera, "torch" (`on`), or take a "photo" (sent as a file).
    CameraControl { from: String, op: String, on: bool },
    /// Insert from phone (`features::insert_capture`), on the phone: the
    /// computer `from` asks for a photo or a scan (`mode`: "photo" or
    /// "scan"). Open the capture screen if the app is in front, else post
    /// a notice that opens it: never the camera without the owner acting
    /// on the phone. Answer with `Engine::insert_send` or
    /// `Engine::insert_cancel`.
    InsertRequest {
        from: String,
        id: String,
        mode: String,
    },
    /// On the computer: the phone asked for request `id` says what it's
    /// doing (`state`: "open", the capture screen is up; "sending", the
    /// file follows).
    InsertState {
        from: String,
        id: String,
        state: String,
    },
    /// Request `id` with `node_id` ended without an answer, on either end:
    /// the other end cancelled (`reason`: "cancelled", "no_permission",
    /// "error", ...), its time was up ("timeout"), or the transfer failed
    /// ("failed").
    InsertEnded {
        node_id: String,
        id: String,
        reason: String,
    },
    /// On the computer: the photo or scan asked for in request `id` arrived
    /// and is saved at `path` (instead of an ordinary `FileReceived`).
    InsertReceived {
        from: String,
        id: String,
        mode: String,
        name: String,
        path: String,
        size: u64,
    },
    /// A device started (`on`) or stopped listening to this device's
    /// audio (`features::audio_share`; a computer to a phone's, or a phone
    /// to a computer's): while any does (`Engine::audio_listeners`),
    /// capture and send with `Engine::audio_frame_to`. A renewal is not
    /// reported; a stop always is (it's also the answer "no" to an offer).
    AudioListen { from: String, on: bool },
    /// A device started (`on`) playing its audio to this one, its owner's
    /// choice (listen with `Engine::audio_listen` to hear it), or it
    /// stopped (`!on`; also its answer when its owner said no). `rate` is
    /// what it captures at (0 when stopping).
    AudioOffer { from: String, on: bool, rate: u32 },
    /// Audio from a device this one listens to: `pcm` is s16le
    /// samples, `channels` interleaved, at `rate` Hz. `seq` counts up.
    /// Many a second: the hosts play these themselves (the desktop never
    /// hands them to the window, Android keeps them out of its logs).
    AudioFrame {
        from: String,
        seq: u64,
        rate: u32,
        channels: u8,
        #[serde(serialize_with = "b64")]
        pcm: Vec<u8>,
    },
}

impl CoreEvent {
    /// The tagged JSON form (`{"kind": ..., ...}`). This is what the Android
    /// app consumes.
    pub fn to_json(&self) -> Value {
        serde_json::to_value(self).unwrap_or(Value::Null)
    }

    /// Event name the desktop UI listens for (`listen("peers-updated", …)`).
    pub fn name(&self) -> &'static str {
        match self {
            CoreEvent::PeersUpdated { .. } => "peers-updated",
            CoreEvent::MessageReceived(_) => "message-received",
            CoreEvent::MessageDelivered { .. } => "message-delivered",
            CoreEvent::MessageExpired { .. } => "message-expired",
            CoreEvent::WsConnected { .. } => "ws-connected",
            CoreEvent::WsDisconnected { .. } => "ws-disconnected",
            CoreEvent::PeerConnected { .. } => "peer-connected",
            CoreEvent::PeerDisconnected { .. } => "peer-disconnected",
            CoreEvent::ConnectProgress { .. } => "connect-progress",
            CoreEvent::Clipboard { .. } => "clipboard-event",
            CoreEvent::ClipboardHistory { .. } => "clipboard-history",
            CoreEvent::CodeCopied { .. } => "code-copied",
            CoreEvent::VerificationCode(_) => "verification-code",
            CoreEvent::VerificationCodeGone { .. } => "verification-code-gone",
            CoreEvent::Notification { .. } => "notification-event",
            CoreEvent::NotificationAction { .. } => "notification-action-event",
            CoreEvent::NotificationRemoved { .. } => "notification-removed-event",
            CoreEvent::NotificationIcon { .. } => "notification-icon-event",
            CoreEvent::CallNotification { .. } => "call-notification-event",
            CoreEvent::CallHistory { .. } => "call-history-event",
            CoreEvent::AppsList { .. } => "apps-list-event",
            CoreEvent::DeviceStatus { .. } => "device-status-event",
            CoreEvent::Ring { .. } => "ring-event",
            CoreEvent::OpenUrl { .. } => "open-url-event",
            CoreEvent::Action { .. } => "action-event",
            CoreEvent::FileProgress { .. } => "file-progress",
            CoreEvent::FileReceived { .. } => "file-received",
            CoreEvent::PreviewReady { .. } => "preview-ready",
            CoreEvent::FileSent { .. } => "file-sent",
            CoreEvent::FileFailed { .. } => "file-failed",
            CoreEvent::FilePaused { .. } => "file-paused",
            CoreEvent::TransferBatch { .. } => "transfer-batch",
            CoreEvent::FolderListing { .. } => "folder-listing",
            CoreEvent::FolderOpDone { .. } => "folder-op-done",
            CoreEvent::OpenFile { .. } => "open-file",
            CoreEvent::BrowseDenied { .. } => "browse-denied",
            CoreEvent::TextShared { .. } => "text-shared",
            CoreEvent::NowPlaying { .. } => "now-playing",
            CoreEvent::MediaCommand { .. } => "media-command",
            CoreEvent::GalleryRequest { .. } => "gallery-request",
            CoreEvent::GalleryListing { .. } => "gallery-listing",
            CoreEvent::GalleryThumb { .. } => "gallery-thumb",
            CoreEvent::PhoneDataRequest { .. } => "phone-data-request",
            CoreEvent::PhoneData { .. } => "phone-data",
            CoreEvent::BackupState(_) => "backup-state",
            CoreEvent::SyncPairs { .. } => "sync-pairs",
            CoreEvent::BatteryAlert { .. } => "battery-alert",
            CoreEvent::Input { .. } => "input-event",
            CoreEvent::KvmChanged { .. } => "kvm-changed",
            CoreEvent::KvmInput { .. } => "kvm-input",
            CoreEvent::KvmLayout { .. } => "kvm-layout",
            CoreEvent::PrintersRequested { .. } => "printers-requested",
            CoreEvent::Printers { .. } => "printers",
            CoreEvent::PrintJob { .. } => "print-job",
            CoreEvent::PrintStatus { .. } => "print-status",
            CoreEvent::Dnd { .. } => "dnd-changed",
            CoreEvent::LabelsChanged { .. } => "labels-changed",
            CoreEvent::DeviceKind { .. } => "device-kind",
            CoreEvent::Presence { .. } => "presence",
            CoreEvent::Wallpaper { .. } => "wallpaper-changed",
            CoreEvent::NotesChanged { .. } => "notes-changed",
            CoreEvent::TimersChanged { .. } => "timers-changed",
            CoreEvent::ReadLaterChanged { .. } => "read-later-changed",
            CoreEvent::RemoteDownload { .. } => "remote-download",
            CoreEvent::LinksMapChanged { .. } => "links-map-changed",
            CoreEvent::NearbyMedia(_) => "nearby-media",
            CoreEvent::WifiDirectRequest { .. } => "wifi-direct-request",
            CoreEvent::WifiDirect { .. } => "wifi-direct-changed",
            CoreEvent::KeyChanged { .. } => "key-changed",
            CoreEvent::RevocationsChanged { .. } => "revocations-changed",
            CoreEvent::KeyRotationChanged { .. } => "key-rotation-changed",
            CoreEvent::SignedOut { .. } => "signed-out",

            CoreEvent::SpeedTest { .. } => "speed-test",
            CoreEvent::ScreenWatch { .. } => "screen-watch",
            CoreEvent::ScreenFrame { .. } => "screen-frame",
            CoreEvent::ScreenCursor { .. } => "screen-cursor",
            CoreEvent::ScreenVideo { .. } => "screen-video",
            CoreEvent::ScreenKeyFrame { .. } => "screen-key-frame",
            CoreEvent::VideoRate { .. } => "video-rate",
            CoreEvent::ScreenOffer { .. } => "screen-offer",
            CoreEvent::PermissionAsk { .. } => "permission-ask",
            CoreEvent::PermissionRefused { .. } => "permission-refused",
            CoreEvent::PermissionsChanged { .. } => "permissions-changed",
            CoreEvent::CameraWatch { .. } => "camera-watch",
            CoreEvent::CameraFrame { .. } => "camera-frame",
            CoreEvent::CameraOffer { .. } => "camera-offer",
            CoreEvent::CameraControl { .. } => "camera-control",
            CoreEvent::InsertRequest { .. } => "insert-request",
            CoreEvent::InsertState { .. } => "insert-state",
            CoreEvent::InsertEnded { .. } => "insert-ended",
            CoreEvent::InsertReceived { .. } => "insert-received",
            CoreEvent::AudioListen { .. } => "audio-listen",
            CoreEvent::AudioOffer { .. } => "audio-offer",
            CoreEvent::AudioFrame { .. } => "audio-frame",
        }
    }

    /// Payload shape the desktop UI expects for `name()`. Mostly the variant's
    /// fields as an object (no `kind`), except a few events that have always
    /// carried a bare value: the peer list, the message, or a node id string.
    pub fn ui_payload(&self) -> Value {
        match self {
            CoreEvent::PeersUpdated { peers } => serde_json::to_value(peers).unwrap_or(Value::Null),
            CoreEvent::MessageReceived(m) => serde_json::to_value(m).unwrap_or(Value::Null),
            CoreEvent::WsConnected { node_id }
            | CoreEvent::WsDisconnected { node_id }
            | CoreEvent::PeerDisconnected { node_id } => Value::String(node_id.clone()),
            _ => {
                let mut v = self.to_json();
                if let Value::Object(fields) = &mut v {
                    fields.remove("kind");
                }
                v
            }
        }
    }
}

pub trait EventSink: Send + Sync + 'static {
    fn emit(&self, ev: CoreEvent);
}

#[cfg(test)]
mod tests {
    //! These JSON shapes are a contract with the desktop JS (`listen(...)`) and
    //! the Android Kotlin (`o.optString("kind")`). Change them only together
    //! with those apps.
    use super::*;
    use serde_json::json;

    fn notification() -> CoreEvent {
        CoreEvent::Notification {
            from: "phone".into(),
            title: "Hi".into(),
            body: "there".into(),
            app: None,
            key: None,
            actions: serde_json::Value::Null,
            extra: Default::default(),
        }
    }

    #[test]
    fn a_rich_notification_carries_its_extra_fields_flat() {
        let ev = CoreEvent::Notification {
            from: "phone".into(),
            title: "Asha".into(),
            body: "hi".into(),
            app: Some("Chat".into()),
            key: Some("k".into()),
            actions: json!([]),
            extra: crate::features::notif_rich::NotifExtra {
                pkg: Some("com.chat".into()),
                conv: Some("c1".into()),
                private: true,
                ..Default::default()
            },
        };
        let v = ev.ui_payload();
        assert_eq!(v["pkg"], "com.chat");
        assert_eq!(v["conv"], "c1");
        assert_eq!(v["private"], true);
        assert!(v.get("avatar").is_none() && v.get("sensitive").is_none());
        let icon = CoreEvent::NotificationIcon {
            from: "phone".into(),
            pkg: "com.chat".into(),
            hash: "ab".into(),
            data: "x".into(),
        };
        assert_eq!(icon.name(), "notification-icon-event");
        assert_eq!(icon.ui_payload()["pkg"], "com.chat");
    }

    #[test]
    fn android_gets_a_kind_tagged_object() {
        assert_eq!(
            notification().to_json(),
            json!({"kind": "notification", "from": "phone", "title": "Hi", "body": "there", "app": null})
        );
        let call = CoreEvent::CallNotification {
            from: "p".into(),
            caller: "Mom".into(),
            number: Some("+1".into()),
            state: "ringing".into(),
        };
        assert_eq!(call.to_json()["kind"], "call_notification");
    }

    #[test]
    fn signed_out_has_its_name_and_kind() {
        let ev = CoreEvent::SignedOut {
            username: "ann".into(),
        };
        assert_eq!(ev.name(), "signed-out");
        assert_eq!(
            ev.to_json(),
            json!({"kind": "signed_out", "username": "ann"})
        );
        assert_eq!(ev.ui_payload(), json!({"username": "ann"}));
    }

    #[test]
    fn desktop_gets_the_same_fields_without_kind() {
        assert_eq!(notification().name(), "notification-event");
        assert_eq!(
            notification().ui_payload(),
            json!({"from": "phone", "title": "Hi", "body": "there", "app": null})
        );
    }

    #[test]
    fn notification_removed_keeps_its_shape() {
        let ev = CoreEvent::NotificationRemoved {
            from: "phone".into(),
            key: "0|com.app|1|null|10".into(),
        };
        assert_eq!(ev.to_json()["kind"], "notification_removed");
        assert_eq!(ev.name(), "notification-removed-event");
        assert_eq!(
            ev.ui_payload(),
            json!({"from": "phone", "key": "0|com.app|1|null|10"})
        );
    }

    #[test]
    fn desktop_bare_value_events_keep_their_shape() {
        let ev = CoreEvent::WsConnected {
            node_id: "n1".into(),
        };
        assert_eq!((ev.name(), ev.ui_payload()), ("ws-connected", json!("n1")));
        let ev = CoreEvent::PeersUpdated { peers: vec![] };
        assert_eq!((ev.name(), ev.ui_payload()), ("peers-updated", json!([])));
    }

    #[test]
    fn input_and_dnd_events_keep_their_shape() {
        use crate::model::{InputEvent, MouseButton};
        let ev = CoreEvent::Input {
            from: "phone".into(),
            events: vec![
                InputEvent::Move { dx: 3, dy: -2 },
                InputEvent::Click {
                    button: MouseButton::Left,
                },
            ],
        };
        assert_eq!(ev.name(), "input-event");
        assert_eq!(
            ev.ui_payload(),
            json!({"from": "phone", "events": [
                {"kind": "move", "dx": 3, "dy": -2},
                {"kind": "click", "button": "left"},
            ]})
        );
        let ev = CoreEvent::Dnd {
            from: "phone".into(),
            on: true,
        };
        assert_eq!(
            (ev.name(), ev.to_json()),
            (
                "dnd-changed",
                json!({"kind": "dnd", "from": "phone", "on": true})
            )
        );
    }

    #[test]
    fn read_later_changes_keep_their_shape() {
        let ev = CoreEvent::ReadLaterChanged {
            items: vec![crate::model::ReadLaterItem {
                id: "u1".into(),
                url: "https://x.io/a".into(),
                title: "x.io".into(),
                host: "x.io".into(),
                read: true,
                saved_at: 5,
                saved_on: "Mac".into(),
                updated_at: 6,
                by: "node".into(),
            }],
            removed: vec!["u2".into()],
        };
        assert_eq!(ev.name(), "read-later-changed");
        assert_eq!(
            ev.to_json(),
            json!({"kind": "read_later_changed", "items": [{
                "id": "u1", "url": "https://x.io/a", "title": "x.io", "host": "x.io",
                "read": true, "saved_at": 5, "saved_on": "Mac", "updated_at": 6, "by": "node",
            }], "removed": ["u2"]})
        );
    }

    #[test]
    fn wifi_direct_events_keep_their_shape() {
        let ev = CoreEvent::WifiDirectRequest {
            sid: "s1".into(),
            node_id: "n1".into(),
            method: "hotspot".into(),
            op: "join".into(),
            ssid: Some("DIRECT-md-x".into()),
            passphrase: Some("secret123".into()),
            host_ip: None,
        };
        assert_eq!(ev.name(), "wifi-direct-request");
        assert_eq!(
            ev.to_json(),
            json!({"kind": "wifi_direct_request", "sid": "s1", "node_id": "n1",
                   "method": "hotspot", "op": "join", "ssid": "DIRECT-md-x",
                   "passphrase": "secret123"})
        );
        let ev = CoreEvent::WifiDirect {
            node_id: "n1".into(),
            active: true,
            via: "hotspot".into(),
        };
        assert_eq!(ev.name(), "wifi-direct-changed");
        assert_eq!(
            ev.ui_payload(),
            json!({"node_id": "n1", "active": true, "via": "hotspot"})
        );
    }

    #[test]
    fn links_map_changes_keep_their_shape() {
        let ev = CoreEvent::LinksMapChanged { from: "n1".into() };
        assert_eq!(ev.name(), "links-map-changed");
        assert_eq!(
            ev.to_json(),
            json!({"kind": "links_map_changed", "from": "n1"})
        );
        assert_eq!(ev.ui_payload(), json!({"from": "n1"}));
    }

    #[test]
    fn nearby_media_keeps_its_shape() {
        let ev = CoreEvent::NearbyMedia(crate::features::nearby::NearbyStatus {
            node_id: "n1".into(),
            media: true,
            near: Some("lan".into()),
            low_latency: true,
            path: "lan".into(),
            latency_ms: Some(12),
            before_ms: Some(140),
            rtt_ms: Some(3),
        });
        assert_eq!(ev.name(), "nearby-media");
        assert_eq!(
            ev.to_json(),
            json!({"kind": "nearby_media", "node_id": "n1", "media": true, "near": "lan",
                "low_latency": true, "path": "lan", "latency_ms": 12, "before_ms": 140, "rtt_ms": 3})
        );
        assert_eq!(ev.ui_payload()["low_latency"], json!(true));
    }

    #[test]
    fn camera_events_keep_their_shape() {
        let ev = CoreEvent::CameraOffer {
            from: "phone".into(),
            on: true,
            front: false,
            torch: None,
            reason: None,
        };
        assert_eq!(
            (ev.name(), ev.ui_payload()),
            (
                "camera-offer",
                json!({"from": "phone", "on": true, "front": false, "torch": null, "reason": null})
            )
        );
        let ev = CoreEvent::CameraControl {
            from: "pc".into(),
            op: "torch".into(),
            on: true,
        };
        // Android reads the tag.
        assert_eq!(
            ev.to_json(),
            json!({"kind": "camera_control", "from": "pc", "op": "torch", "on": true})
        );
        let ev = CoreEvent::CameraWatch {
            from: "pc".into(),
            on: true,
        };
        assert_eq!(ev.to_json()["kind"], "camera_watch");
    }

    #[test]
    fn screen_offers_and_phone_touches_keep_their_shape() {
        use crate::model::InputEvent;
        let ev = CoreEvent::ScreenOffer {
            from: "phone".into(),
            on: true,
        };
        assert_eq!(
            (ev.name(), ev.ui_payload()),
            ("screen-offer", json!({"from": "phone", "on": true}))
        );
        // Android reads "screen_offer" (it never gets one, but the tag is
        // what NetService would match).
        assert_eq!(ev.to_json()["kind"], "screen_offer");
        let ev = CoreEvent::Input {
            from: "pc".into(),
            events: vec![
                InputEvent::Tap { x: 5000, y: 100 },
                InputEvent::Swipe {
                    x: 1,
                    y: 2,
                    x2: 3,
                    y2: 4,
                    ms: 300,
                },
            ],
        };
        assert_eq!(
            ev.to_json(),
            json!({"kind": "input", "from": "pc", "events": [
                {"kind": "tap", "x": 5000, "y": 100},
                {"kind": "swipe", "x": 1, "y": 2, "x2": 3, "y2": 4, "ms": 300},
            ]})
        );
    }

    #[test]
    fn phone_audio_events_keep_their_shape() {
        // Android matches "audio_listen"; the desktop listens to
        // "audio-offer".
        let ev = CoreEvent::AudioListen {
            from: "pc".into(),
            on: true,
        };
        assert_eq!(
            ev.to_json(),
            json!({"kind": "audio_listen", "from": "pc", "on": true})
        );
        let ev = CoreEvent::AudioOffer {
            from: "phone".into(),
            on: false,
            rate: 0,
        };
        assert_eq!(
            (ev.name(), ev.ui_payload()),
            (
                "audio-offer",
                json!({"from": "phone", "on": false, "rate": 0})
            )
        );
    }

    #[test]
    fn key_changes_keep_their_shape() {
        let ev = CoreEvent::KeyChanged {
            node_id: "n1".into(),
            name: "Pixel".into(),
            old_fingerprint: "AAAA BBBB CCCC DDDD".into(),
            new_fingerprint: "1111 2222 3333 4444".into(),
        };
        let fields = json!({
            "node_id": "n1",
            "name": "Pixel",
            "old_fingerprint": "AAAA BBBB CCCC DDDD",
            "new_fingerprint": "1111 2222 3333 4444",
        });
        assert_eq!((ev.name(), ev.ui_payload()), ("key-changed", fields));
        // Android matches "key_changed".
        assert_eq!(ev.to_json()["kind"], "key_changed");
    }

    #[test]
    fn peer_connected_carries_a_lowercase_transport() {
        let ev = CoreEvent::PeerConnected {
            node_id: "n1".into(),
            transport: TransportKind::WebRtc,
        };
        assert_eq!(
            ev.ui_payload(),
            json!({"node_id": "n1", "transport": "webrtc"})
        );
    }
    #[test]
    fn print_events_keep_their_shape() {
        let ev = CoreEvent::Printers {
            from: "pc".into(),
            on: true,
            printers: vec![crate::features::print::Printer {
                name: "Hall".into(),
                is_default: true,
                papers: vec!["A4".into()],
                ..Default::default()
            }],
        };
        assert_eq!(ev.name(), "printers");
        assert_eq!(
            ev.to_json(),
            json!({"kind": "printers", "from": "pc", "on": true, "printers": [{
                "name": "Hall", "label": "", "is_default": true, "color": false,
                "duplex": false, "papers": ["A4"], "default_paper": null}]})
        );
        let ev = CoreEvent::PrintStatus {
            from: "pc".into(),
            id: "j1".into(),
            state: "failed".into(),
            reason: Some("out of paper".into()),
        };
        assert_eq!(ev.name(), "print-status");
        assert_eq!(
            ev.to_json(),
            json!({"kind": "print_status", "from": "pc", "id": "j1", "state": "failed",
                "reason": "out of paper"})
        );
        let ev = CoreEvent::PrintJob {
            id: "j1".into(),
            from: "phone".into(),
            name: "a.pdf".into(),
            path: "/tmp/a.pdf".into(),
            size: 3,
            options: Default::default(),
        };
        assert_eq!(ev.name(), "print-job");
        assert_eq!(ev.ui_payload()["options"]["copies"], 1);
        assert_eq!(
            CoreEvent::PrintersRequested {
                from: "phone".into()
            }
            .name(),
            "printers-requested"
        );
    }

    #[test]
    fn kvm_events_keep_their_shape() {
        let ev = CoreEvent::KvmChanged {
            state: crate::model::KvmState {
                role: "idle".into(),
                edge: Some("right".into()),
                pos: Some(2500),
                reason: Some("returned".into()),
                ..Default::default()
            },
        };
        assert_eq!(ev.name(), "kvm-changed");
        assert_eq!(
            ev.ui_payload(),
            json!({"state": {"role": "idle", "node_id": null, "name": null,
                "edge": "right", "pos": 2500, "reason": "returned"}})
        );
        let input = CoreEvent::KvmInput {
            from: "mac".into(),
            events: vec![crate::model::KvmEvent::Key {
                code: 4,
                down: true,
            }],
        };
        assert_eq!(input.name(), "kvm-input");
        assert_eq!(input.to_json()["kind"], "kvm_input");
        let layout = CoreEvent::KvmLayout { layout: vec![] };
        assert_eq!(
            (layout.name(), layout.ui_payload()),
            ("kvm-layout", json!({"layout": []}))
        );
    }

    #[test]
    fn verification_codes_keep_their_shape_and_never_print_the_code() {
        let ev = CoreEvent::VerificationCode(crate::features::otp_relay::VerificationCode {
            id: "otp-1".into(),
            from: "phone".into(),
            code: "482913".into(),
            app: "HDFC Bank".into(),
            issuer: String::new(),
            expires_at: 1_700_000_000_000,
        });
        assert_eq!(ev.name(), "verification-code");
        let mut v = ev.to_json();
        assert_eq!(v["kind"], "verification_code");
        assert_eq!(v["code"], "482913");
        assert_eq!(v["expires_at"], 1_700_000_000_000u64);
        let mut keys: Vec<String> = v
            .as_object_mut()
            .map(|o| o.keys().cloned().collect())
            .unwrap_or_default();
        keys.sort();
        assert_eq!(
            keys,
            ["app", "code", "expires_at", "from", "id", "issuer", "kind"]
        );
        assert!(!format!("{ev:?}").contains("482913"));
        let gone = CoreEvent::VerificationCodeGone { id: "otp-1".into() };
        assert_eq!(
            (gone.name(), gone.to_json()),
            (
                "verification-code-gone",
                json!({"kind": "verification_code_gone", "id": "otp-1"})
            )
        );
    }

    #[test]
    fn media_command_keeps_its_shape() {
        let ev = CoreEvent::MediaCommand {
            from: "pc".into(),
            action: "seek".into(),
            value: Some(30_000),
            session: None,
        };
        assert_eq!(
            (ev.name(), ev.to_json()),
            (
                "media-command",
                json!({"kind": "media_command", "from": "pc", "action": "seek", "value": 30_000, "session": null})
            )
        );
    }

    #[test]
    fn insert_events_keep_their_shape() {
        let ev = CoreEvent::InsertRequest {
            from: "pc".into(),
            id: "ab12".into(),
            mode: "scan".into(),
        };
        assert_eq!(ev.name(), "insert-request");
        assert_eq!(
            ev.to_json(),
            json!({"kind": "insert_request", "from": "pc", "id": "ab12", "mode": "scan"})
        );
        let ev = CoreEvent::InsertEnded {
            node_id: "phone".into(),
            id: "ab12".into(),
            reason: "timeout".into(),
        };
        assert_eq!(
            ev.to_json(),
            json!({"kind": "insert_ended", "node_id": "phone", "id": "ab12", "reason": "timeout"})
        );
        let ev = CoreEvent::InsertState {
            from: "phone".into(),
            id: "ab12".into(),
            state: "open".into(),
        };
        assert_eq!(
            (ev.name(), ev.ui_payload()),
            (
                "insert-state",
                json!({"from": "phone", "id": "ab12", "state": "open"})
            )
        );
        let ev = CoreEvent::InsertReceived {
            from: "phone".into(),
            id: "ab12".into(),
            mode: "photo".into(),
            name: "Photo.jpg".into(),
            path: "/d/Photo.jpg".into(),
            size: 9,
        };
        assert_eq!(ev.name(), "insert-received");
        assert_eq!(
            ev.ui_payload(),
            json!({"from": "phone", "id": "ab12", "mode": "photo", "name": "Photo.jpg",
                "path": "/d/Photo.jpg", "size": 9})
        );
    }
}
