// This computer's Bluetooth, controlled from your other devices: its paired
// devices (name, kind, connected) go into the status as `bt_devices`, and
// the actions `radio {what: "bluetooth", on}`, `bt_connect {id}` and
// `bt_disconnect {id}` switch it and (dis)connect one of them. `id` is the
// device's Bluetooth address, as listed.
//
// macOS: the IOBluetooth framework (through objc2, already a dependency),
// and its IOBluetoothPreference*ControllerPowerState functions for the
// power switch (what `blueutil` uses). Linux: `bluetoothctl`. Windows:
// nothing (not listed, so not offered).

use serde_json::{json, Value};

/// One paired device.
pub struct Paired {
    /// Its Bluetooth address, lower case with colons.
    pub id: String,
    pub name: String,
    /// "audio", "phone", "computer", "input", "wearable" or "other".
    pub kind: &'static str,
    pub connected: bool,
}

/// Put `bt_devices` into the status (and `bluetooth` when this reads it
/// more directly than sysinfo); true when this computer can be controlled.
pub fn extend(status: &mut Value) -> bool {
    let Some(list) = paired() else { return false };
    if let Some(on) = power() {
        status["bluetooth"] = on.into();
    }
    status["bt_devices"] = list
        .iter()
        .map(|d| json!({ "id": d.id, "name": d.name, "kind": d.kind, "connected": d.connected }))
        .collect::<Vec<_>>()
        .into();
    true
}

/// A valid address from another device: six pairs of hex digits.
fn address(id: &str) -> Option<String> {
    let id = id.trim().to_ascii_lowercase().replace('-', ":");
    let parts: Vec<&str> = id.split(':').collect();
    (parts.len() == 6 && parts.iter().all(|p| p.len() == 2 && p.chars().all(|c| c.is_ascii_hexdigit()))).then_some(id)
}

/// Connect (`true`) or disconnect one paired device. Blocks for as long as
/// the radio takes (run it off the main thread).
pub fn set_connected(id: &str, on: bool) -> Result<(), String> {
    let id = address(id).ok_or("not a Bluetooth address")?;
    if !paired().unwrap_or_default().iter().any(|d| d.id == id) {
        return Err("not paired with this computer".into());
    }
    os::set_connected(&id, on)
}

/// Bluetooth on or off here.
pub fn set_power(on: bool) -> Result<(), String> {
    os::set_power(on)
}

pub fn paired() -> Option<Vec<Paired>> {
    os::paired()
}

pub fn power() -> Option<bool> {
    os::power()
}

/// Bluetooth's Class of Device "major class", as a kind.
#[cfg_attr(not(target_os = "macos"), allow(dead_code))]
fn kind_of_major(major: u32) -> &'static str {
    match major {
        1 => "computer",
        2 => "phone",
        4 => "audio",
        5 => "input",
        7 => "wearable",
        _ => "other",
    }
}

#[cfg(target_os = "macos")]
mod os {
    use super::{kind_of_major, Paired};
    use objc2::rc::Retained;
    use objc2::runtime::{AnyClass, AnyObject};
    use objc2::msg_send;
    use objc2_foundation::{NSArray, NSString};

    #[link(name = "IOBluetooth", kind = "framework")]
    extern "C" {
        fn IOBluetoothPreferenceGetControllerPowerState() -> i32;
        fn IOBluetoothPreferenceSetControllerPowerState(state: i32);
    }

    fn class() -> Option<&'static AnyClass> {
        AnyClass::get(c"IOBluetoothDevice")
    }

    fn text(s: Option<Retained<NSString>>) -> String {
        s.map(|s| s.to_string()).unwrap_or_default()
    }

    pub fn paired() -> Option<Vec<Paired>> {
        let cls = class()?;
        objc2::rc::autoreleasepool(|_| {
            let list: Option<Retained<NSArray<AnyObject>>> = unsafe { msg_send![cls, pairedDevices] };
            let list = list?;
            let mut out = Vec::new();
            for d in list.iter() {
                let id = text(unsafe { msg_send![&*d, addressString] }).to_ascii_lowercase().replace('-', ":");
                if id.is_empty() {
                    continue;
                }
                let name = text(unsafe { msg_send![&*d, name] });
                let connected: bool = unsafe { msg_send![&*d, isConnected] };
                let major: u32 = unsafe { msg_send![&*d, deviceClassMajor] };
                out.push(Paired { name: if name.is_empty() { id.clone() } else { name }, id, kind: kind_of_major(major), connected });
            }
            Some(out)
        })
    }

    pub fn power() -> Option<bool> {
        class()?;
        Some(unsafe { IOBluetoothPreferenceGetControllerPowerState() } != 0)
    }

    pub fn set_power(on: bool) -> Result<(), String> {
        class().ok_or("no Bluetooth here")?;
        unsafe { IOBluetoothPreferenceSetControllerPowerState(i32::from(on)) };
        // It takes a moment; say whether it did.
        for _ in 0..30 {
            if power() == Some(on) {
                return Ok(());
            }
            std::thread::sleep(std::time::Duration::from_millis(100));
        }
        Err(format!("Bluetooth didn't turn {}", if on { "on" } else { "off" }))
    }

    pub fn set_connected(id: &str, on: bool) -> Result<(), String> {
        let cls = class().ok_or("no Bluetooth here")?;
        if on && power() == Some(false) {
            return Err("Bluetooth is off on this computer".into());
        }
        objc2::rc::autoreleasepool(|_| {
            let addr = NSString::from_str(&id.replace(':', "-"));
            let dev: Option<Retained<AnyObject>> = unsafe { msg_send![cls, deviceWithAddressString: &*addr] };
            let dev = dev.ok_or("not found")?;
            // IOReturn: 0 is success.
            let r: i32 = if on {
                unsafe { msg_send![&*dev, openConnection] }
            } else {
                unsafe { msg_send![&*dev, closeConnection] }
            };
            if r == 0 {
                Ok(())
            } else {
                Err(format!("Bluetooth said {r:#x}"))
            }
        })
    }
}

#[cfg(target_os = "linux")]
mod os {
    use super::Paired;
    use std::process::Command;

    fn run(args: &[&str]) -> Option<String> {
        let out = Command::new("bluetoothctl").args(args).output().ok()?;
        out.status.success().then(|| String::from_utf8_lossy(&out.stdout).into_owned())
    }

    /// `bluetoothctl info` lines: Icon (audio-headset, phone, computer,
    /// input-keyboard...) and Connected: yes/no.
    fn info(id: &str) -> (&'static str, bool) {
        let text = run(&["info", id]).unwrap_or_default();
        let field = |k: &str| {
            text.lines()
                .find_map(|l| l.trim().strip_prefix(k).map(|v| v.trim().to_string()))
                .unwrap_or_default()
        };
        let icon = field("Icon:");
        let kind = match icon.split('-').next().unwrap_or("") {
            "audio" => "audio",
            "phone" => "phone",
            "computer" => "computer",
            "input" => "input",
            _ => "other",
        };
        (kind, field("Connected:") == "yes")
    }

    pub fn paired() -> Option<Vec<Paired>> {
        // Older bluetoothctl: `paired-devices`; newer: `devices Paired`.
        let text = run(&["devices", "Paired"]).or_else(|| run(&["paired-devices"]))?;
        Some(
            text.lines()
                .filter_map(|l| {
                    let rest = l.strip_prefix("Device ")?;
                    let (id, name) = rest.split_once(' ').unwrap_or((rest, rest));
                    let (kind, connected) = info(id);
                    Some(Paired { id: id.to_ascii_lowercase(), name: name.to_string(), kind, connected })
                })
                .collect(),
        )
    }

    pub fn power() -> Option<bool> {
        let text = run(&["show"])?;
        text.lines().find_map(|l| l.trim().strip_prefix("Powered:").map(|v| v.trim() == "yes"))
    }

    pub fn set_power(on: bool) -> Result<(), String> {
        run(&["power", if on { "on" } else { "off" }]).map(|_| ()).ok_or_else(|| "bluetoothctl refused".into())
    }

    pub fn set_connected(id: &str, on: bool) -> Result<(), String> {
        let id = id.to_ascii_uppercase();
        run(&[if on { "connect" } else { "disconnect" }, &id]).map(|_| ()).ok_or_else(|| "bluetoothctl refused".into())
    }
}

#[cfg(not(any(target_os = "macos", target_os = "linux")))]
mod os {
    use super::Paired;
    pub fn paired() -> Option<Vec<Paired>> {
        None
    }
    pub fn power() -> Option<bool> {
        None
    }
    pub fn set_power(_on: bool) -> Result<(), String> {
        Err("not on this system".into())
    }
    pub fn set_connected(_id: &str, _on: bool) -> Result<(), String> {
        Err("not on this system".into())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn addresses_from_the_wire_are_checked() {
        assert_eq!(address("AA-BB-CC-DD-EE-0F").as_deref(), Some("aa:bb:cc:dd:ee:0f"));
        assert_eq!(address(" aa:bb:cc:dd:ee:ff ").as_deref(), Some("aa:bb:cc:dd:ee:ff"));
        assert_eq!(address("aa:bb:cc:dd:ee"), None);
        assert_eq!(address("aa:bb:cc:dd:ee:zz"), None);
        assert_eq!(address("$(rm -rf):bb:cc:dd:ee:ff"), None);
    }

    #[test]
    fn device_classes_become_kinds() {
        assert_eq!(kind_of_major(4), "audio");
        assert_eq!(kind_of_major(2), "phone");
        assert_eq!(kind_of_major(1), "computer");
        assert_eq!(kind_of_major(31), "other");
    }
}
