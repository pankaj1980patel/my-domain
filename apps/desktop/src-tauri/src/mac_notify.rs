//! macOS pop-ups through the UserNotifications framework.
//!
//! The notification plugin (and `mac-notification-sys`) post through the old
//! NSUserNotificationCenter. macOS 27 drops those: usernoted logs "Denying
//! message … LegacyConnection com.landiscover.app" and nothing shows, even
//! with Notifications allowed. UNUserNotificationCenter is what the
//! permission ("Allow" in Settings → Permissions, see `health.rs`) covers,
//! so plain pop-ups go through it here.
//!
//! Only inside an .app bundle: outside one, macOS's notification center
//! throws (`tauri dev`), and the caller falls back to the plugin.
//!
//! A click opens the window, at what the pop-up was about when it says
//! ([`Open`]): kept in the request's identifier, so a pop-up left in
//! Notification Center from before a restart still opens the right place.

use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::OnceLock;

use block2::RcBlock;
use objc2::rc::Retained;
use objc2::runtime::{Bool, ProtocolObject};
use objc2::{define_class, msg_send, AllocAnyThread};
use objc2_foundation::{NSError, NSObject, NSObjectProtocol, NSString};
use objc2_user_notifications::{
    UNAuthorizationOptions, UNMutableNotificationContent, UNNotification,
    UNNotificationPresentationOptions, UNNotificationRequest, UNNotificationResponse,
    UNNotificationSound, UNUserNotificationCenter, UNUserNotificationCenterDelegate,
};
use tauri::{AppHandle, Emitter};

/// Where a click on a pop-up takes you.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Open {
    /// The window, as it was.
    Window,
    /// A device's chat.
    Chat(String),
    /// A device's page.
    Device(String),
}

static APP: OnceLock<AppHandle> = OnceLock::new();

/// At launch, before anything posts: clicks come to this app (one that
/// started the app included).
pub fn init(app: &AppHandle) {
    if !in_bundle() || APP.set(app.clone()).is_err() {
        return;
    }
    let delegate = Delegate::new();
    let center = UNUserNotificationCenter::currentNotificationCenter();
    center.setDelegate(Some(ProtocolObject::from_ref(&*delegate)));
    // The center holds its delegate weakly: kept for the app's life.
    std::mem::forget(delegate);
    // Never asked: macOS's prompt now, as the old notifications did on
    // their first one (once answered, this asks nothing).
    let asked = RcBlock::new(|_granted: Bool, _err: *mut NSError| {});
    center.requestAuthorizationWithOptions_completionHandler(
        UNAuthorizationOptions::Alert | UNAuthorizationOptions::Sound,
        &asked,
    );
}

define_class!(
    // SAFETY: NSObject has no subclassing requirements; no Drop.
    #[unsafe(super(NSObject))]
    #[name = "MdNotificationDelegate"]
    struct Delegate;

    unsafe impl NSObjectProtocol for Delegate {}

    unsafe impl UNUserNotificationCenterDelegate for Delegate {
        #[unsafe(method(userNotificationCenter:didReceiveNotificationResponse:withCompletionHandler:))]
        fn did_receive(
            &self,
            _center: &UNUserNotificationCenter,
            response: &UNNotificationResponse,
            done: &block2::DynBlock<dyn Fn()>,
        ) {
            let id = response.notification().request().identifier().to_string();
            if let Some(app) = APP.get() {
                clicked(app, parse_open(&id));
            }
            done.call(());
        }

        // Shown while this app is in front too: whoever posts decides
        // (chat messages aren't posted while the window is focused).
        #[unsafe(method(userNotificationCenter:willPresentNotification:withCompletionHandler:))]
        fn will_present(
            &self,
            _center: &UNUserNotificationCenter,
            _notification: &UNNotification,
            done: &block2::DynBlock<dyn Fn(UNNotificationPresentationOptions)>,
        ) {
            done.call((UNNotificationPresentationOptions::Banner
                | UNNotificationPresentationOptions::List
                | UNNotificationPresentationOptions::Sound,));
        }
    }
);

impl Delegate {
    fn new() -> Retained<Self> {
        let this = Self::alloc().set_ivars(());
        // SAFETY: NSObject's plain init.
        unsafe { msg_send![super(this), init] }
    }
}

fn clicked(app: &AppHandle, open: Open) {
    crate::tray::show_window(app);
    let (node, tab, tile) = match open {
        Open::Window => return,
        Open::Chat(node) => (node, Some("messages"), Some("chat")),
        Open::Device(node) => (node, None, None),
    };
    let open = crate::notify::PendingOpen {
        node_id: node,
        tab: tab.map(str::to_string),
        tile: tile.map(str::to_string),
    };
    // Kept for a window that isn't listening yet (a click that started the
    // app): it takes it once it's up (`take_pending_open`).
    crate::notify::set_pending_open(open.clone());
    let _ = app.emit("open-device", open);
}

/// The request identifier: unique, with where a click goes after `#`.
fn request_id(n: u64, open: &Open) -> String {
    let base = format!("md-{}-{n}", std::process::id());
    match open {
        Open::Window => base,
        Open::Chat(node) => format!("{base}#chat:{node}"),
        Open::Device(node) => format!("{base}#device:{node}"),
    }
}

fn parse_open(id: &str) -> Open {
    let Some((_, to)) = id.split_once('#') else {
        return Open::Window;
    };
    match to.split_once(':') {
        Some(("chat", node)) if !node.is_empty() => Open::Chat(node.to_string()),
        Some(("device", node)) if !node.is_empty() => Open::Device(node.to_string()),
        _ => Open::Window,
    }
}

/// Post `title` / `body` now; a click opens `open`. False when it can't be
/// used here (not in an .app bundle), for the caller to fall back.
pub fn post(title: &str, subtitle: Option<&str>, body: &str, open: &Open) -> bool {
    if !in_bundle() {
        return false;
    }
    static NEXT: AtomicU64 = AtomicU64::new(1);
    let id = request_id(NEXT.fetch_add(1, Ordering::Relaxed), open);
    let content = UNMutableNotificationContent::new();
    content.setTitle(&NSString::from_str(title));
    if let Some(s) = subtitle.filter(|s| !s.is_empty()) {
        content.setSubtitle(&NSString::from_str(s));
    }
    content.setBody(&NSString::from_str(body));
    content.setSound(Some(&UNNotificationSound::defaultSound()));
    let request = UNNotificationRequest::requestWithIdentifier_content_trigger(
        &NSString::from_str(&id),
        &content,
        None,
    );
    let center = UNUserNotificationCenter::currentNotificationCenter();
    let failed = RcBlock::new(|err: *mut NSError| {
        if !err.is_null() {
            eprintln!("[notify] macOS didn't take a notification");
        }
    });
    center.addNotificationRequest_withCompletionHandler(&request, Some(&failed));
    true
}

/// The old NSUserNotification pop-ups (buttons, a reply field) still show:
/// before macOS 27. On 27 and later the interactive ones are skipped for a
/// plain one through [`post`].
pub fn legacy_works() -> bool {
    static WORKS: OnceLock<bool> = OnceLock::new();
    *WORKS.get_or_init(|| major_version().is_some_and(|v| v < 27))
}

fn major_version() -> Option<u32> {
    let out = std::process::Command::new("/usr/bin/sw_vers")
        .arg("-productVersion")
        .output()
        .ok()?;
    parse_major(&String::from_utf8_lossy(&out.stdout))
}

fn parse_major(version: &str) -> Option<u32> {
    version.trim().split('.').next()?.parse().ok()
}

fn in_bundle() -> bool {
    static IN: OnceLock<bool> = OnceLock::new();
    *IN.get_or_init(|| {
        std::env::current_exe()
            .map(|exe| crate::health::in_app_bundle(&exe))
            .unwrap_or(false)
    })
}

#[cfg(test)]
mod tests {
    use super::{parse_major, parse_open, request_id, Open};

    #[test]
    fn a_click_goes_where_the_pop_up_was_about() {
        for open in [
            Open::Window,
            Open::Chat("63f8dad38a6103e2".into()),
            Open::Device("abc".into()),
        ] {
            assert_eq!(parse_open(&request_id(7, &open)), open);
        }
        assert_eq!(parse_open("md-1-2#chat:"), Open::Window);
        assert_eq!(parse_open("md-1-2#what:x"), Open::Window);
    }

    #[test]
    fn the_major_version_is_read_from_sw_vers() {
        assert_eq!(parse_major("27.2.1\n"), Some(27));
        assert_eq!(parse_major("15.6"), Some(15));
        assert_eq!(parse_major(""), None);
    }
}
