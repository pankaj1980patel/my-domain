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

use std::sync::OnceLock;
use std::sync::atomic::{AtomicU64, Ordering};

use objc2_foundation::NSString;
use objc2_user_notifications::{
    UNMutableNotificationContent, UNNotificationRequest, UNNotificationSound,
    UNUserNotificationCenter,
};

/// Post `title` / `body` now. False when it can't be used here (not in an
/// .app bundle), for the caller to fall back.
pub fn post(title: &str, subtitle: Option<&str>, body: &str) -> bool {
    if !in_bundle() {
        return false;
    }
    static NEXT: AtomicU64 = AtomicU64::new(1);
    let id = format!(
        "md-{}-{}",
        std::process::id(),
        NEXT.fetch_add(1, Ordering::Relaxed)
    );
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
    center.addNotificationRequest_withCompletionHandler(&request, None);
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
    use super::parse_major;

    #[test]
    fn the_major_version_is_read_from_sw_vers() {
        assert_eq!(parse_major("27.2.1\n"), Some(27));
        assert_eq!(parse_major("15.6"), Some(15));
        assert_eq!(parse_major(""), None);
    }
}
