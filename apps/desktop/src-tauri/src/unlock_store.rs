//! Unlock a phone with this computer's fingerprint.
//!
//! After an unlock from here worked, the phone's PIN, pattern or password
//! may be kept (only when you ask, and only on a computer with a
//! fingerprint reader: Touch ID on a Mac, Windows Hello on Windows). It is
//! kept where the app keeps its other secrets (`app_secret`: the OS secure
//! store; a debug build's owner-only file) and is used only after the
//! fingerprint check passes. It never goes back to the window: this side
//! reads it and sends the phone its `unlock` action itself.
//!
//! Linux has no standard fingerprint prompt, so nothing is kept there and
//! the PIN is typed each time.

use mdcore::CoreError;
use serde::{Deserialize, Serialize};
use tauri::{AppHandle, Manager};

use crate::{app_secret, off_ui, set_app_secret, Eng};

/// The secret store's key for one phone's unlock.
fn key(node: &str) -> String {
    format!("phone-unlock.{node}")
}

#[derive(Serialize, Deserialize)]
struct Saved {
    kind: String,
    secret: String,
}

/// What the Unlock window shows for a phone.
#[derive(Clone, Debug, Serialize, specta::Type)]
pub struct UnlockSaved {
    /// This computer can check a fingerprint (so it can keep one).
    pub biometrics: bool,
    /// One is kept for this phone.
    pub saved: bool,
    /// Which kind it is ("pin", "pattern", "password"), when kept.
    pub kind: Option<String>,
}

fn read(app: &AppHandle, node: &str) -> Option<Saved> {
    serde_json::from_str(&app_secret(app, &key(node))?).ok()
}

/// Whether this computer can check a fingerprint, and what's kept.
#[tauri::command]
#[specta::specta]
pub async fn unlock_saved(node_id: String, app: AppHandle) -> UnlockSaved {
    off_ui(move || {
        let biometrics = bio::available();
        let saved = if biometrics { read(&app, &node_id) } else { None };
        UnlockSaved { biometrics, saved: saved.is_some(), kind: saved.map(|s| s.kind) }
    })
    .await
}

/// Keep this phone's unlock behind the fingerprint (after one that
/// worked). Asks for the fingerprint first, so only the person at this
/// computer can keep one.
#[tauri::command]
#[specta::specta]
pub async fn unlock_save(
    node_id: String,
    kind: String,
    secret: String,
    reason: String,
    app: AppHandle,
) -> Result<bool, CoreError> {
    if !matches!(kind.as_str(), "pin" | "pattern" | "password") || secret.is_empty() {
        return Err(CoreError::InvalidInput("not an unlock".into()));
    }
    off_ui(move || {
        if !bio::available() {
            return Err(CoreError::Other("no fingerprint reader here".into()));
        }
        if !bio::verify(&reason) {
            return Ok(false);
        }
        let v = serde_json::to_string(&Saved { kind, secret }).map_err(|e| CoreError::Other(e.to_string()))?;
        set_app_secret(&app, &key(&node_id), Some(&v));
        Ok(true)
    })
    .await
}

/// Unlock the phone with what's kept, after the fingerprint check.
/// `false`: the check didn't pass (cancelled, wrong finger), nothing sent.
#[tauri::command]
#[specta::specta]
pub async fn unlock_with_saved(node_id: String, reason: String, app: AppHandle) -> Result<bool, CoreError> {
    off_ui(move || {
        let Some(saved) = read(&app, &node_id) else {
            return Err(CoreError::InvalidInput("nothing kept for this phone".into()));
        };
        if !bio::verify(&reason) {
            return Ok(false);
        }
        let args = serde_json::json!({ "kind": saved.kind, "secret": saved.secret }).to_string();
        app.state::<Eng>().run_action(&node_id, "unlock", &args)?;
        Ok(true)
    })
    .await
}

/// Forget this phone's kept unlock (it changed, or you'd rather type it).
#[tauri::command]
#[specta::specta]
pub async fn unlock_forget(node_id: String, app: AppHandle) {
    off_ui(move || set_app_secret(&app, &key(&node_id), None)).await
}

/// The removed devices changed (removed here or on another computer): a
/// removed phone's kept unlock goes with it (the ids also hold the ones
/// allowed again, which keep theirs).
pub fn on_revocations(app: &AppHandle, node_ids: &[String]) {
    let Some(engine) = app.try_state::<Eng>() else {
        return;
    };
    let removed = engine.removed_devices();
    for node in node_ids {
        if removed.iter().any(|d| &d.node_id == node) {
            set_app_secret(app, &key(node), None);
        }
    }
}

#[cfg(target_os = "macos")]
mod bio {
    use std::sync::mpsc;
    use std::time::Duration;

    use block2::RcBlock;
    use objc2::runtime::Bool;
    use objc2_foundation::{NSError, NSString};
    use objc2_local_authentication::{LAContext, LAPolicy};

    const POLICY: LAPolicy = LAPolicy::DeviceOwnerAuthenticationWithBiometrics;

    /// Touch ID is there and has a finger enrolled.
    pub fn available() -> bool {
        unsafe { LAContext::new().canEvaluatePolicy_error(POLICY).is_ok() }
    }

    /// Ask for the fingerprint (macOS shows its own sheet, with `reason`).
    pub fn verify(reason: &str) -> bool {
        let (tx, rx) = mpsc::channel::<bool>();
        let ctx = unsafe { LAContext::new() };
        let reply = RcBlock::new(move |ok: Bool, _err: *mut NSError| {
            let _ = tx.send(ok.as_bool());
        });
        unsafe { ctx.evaluatePolicy_localizedReason_reply(POLICY, &NSString::from_str(reason), &reply) };
        // The sheet waits for the person; a minute is plenty.
        rx.recv_timeout(Duration::from_secs(60)).unwrap_or(false)
    }
}

#[cfg(windows)]
mod bio {
    use windows::core::HSTRING;
    use windows::Security::Credentials::UI::{
        UserConsentVerificationResult, UserConsentVerifier, UserConsentVerifierAvailability,
    };

    /// Windows Hello is set up (fingerprint, face or its PIN).
    pub fn available() -> bool {
        UserConsentVerifier::CheckAvailabilityAsync()
            .and_then(|op| op.get())
            .map(|a| a == UserConsentVerifierAvailability::Available)
            .unwrap_or(false)
    }

    /// Ask Windows Hello (its own window, with `reason`).
    pub fn verify(reason: &str) -> bool {
        UserConsentVerifier::RequestVerificationAsync(&HSTRING::from(reason))
            .and_then(|op| op.get())
            .map(|r| r == UserConsentVerificationResult::Verified)
            .unwrap_or(false)
    }
}

#[cfg(not(any(target_os = "macos", windows)))]
mod bio {
    /// No standard fingerprint prompt here.
    pub fn available() -> bool {
        false
    }
    pub fn verify(_reason: &str) -> bool {
        false
    }
}
