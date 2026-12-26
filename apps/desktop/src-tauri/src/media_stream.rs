//! Pictures and video for the window as raw bytes: a phone's or a computer's
//! screen snapshots (JPEG), a phone's screen video (H.264) and a phone's
//! camera pictures, with no JSON and no base64 on the way. The window opens
//! one Tauri `Channel` (`media_stream_open`); every such frame is sent down
//! it as one binary message (an `ArrayBuffer` in JavaScript):
//!
//! ```text
//! [0]      kind: 1 screen snapshot (JPEG), 2 video delta, 3 video key
//!          frame (both H.264, Annex B), 4 camera snapshot (JPEG)
//! [1]      length of the sender's node id (<= 255)
//! [2..6]   seq, u32 little endian (the low 32 bits of the sender's count;
//!          video frames count up by one, a gap means one was lost)
//! [6..8]   width, u16 LE (video only, else 0)
//! [8..10]  height, u16 LE (video only, else 0)
//! [10..18] when the sender sent it, ms since the Unix epoch by its clock,
//!          u64 LE (screen video only, else 0: not said)
//! [18..]   the sender's node id (UTF-8), then the picture or frame bytes
//! ```
//!
//! With no window listening the frames are dropped (never queued).

use std::sync::Mutex;

use mdcore::events::CoreEvent;
use tauri::ipc::{Channel, InvokeResponseBody, IpcResponse};

/// A message sent down the channel as raw bytes.
pub struct RawBytes(Vec<u8>);

impl IpcResponse for RawBytes {
    fn body(self) -> tauri::Result<InvokeResponseBody> {
        Ok(InvokeResponseBody::Raw(self.0))
    }
}

impl specta::Type for RawBytes {
    fn definition(types: &mut specta::Types) -> specta::datatype::DataType {
        <Vec<u8> as specta::Type>::definition(types)
    }
}

static CHANNEL: Mutex<Option<Channel<RawBytes>>> = Mutex::new(None);

/// Start (or replace) the window's raw picture and video stream.
#[tauri::command]
#[specta::specta]
pub fn media_stream_open(channel: Channel<RawBytes>) {
    *CHANNEL.lock().unwrap() = Some(channel);
}

/// Stop it (the window no longer shows any): frames are dropped again.
#[tauri::command]
#[specta::specta]
pub fn media_stream_close() {
    *CHANNEL.lock().unwrap() = None;
}

/// Send a picture or video event down the channel; true if it was one (even
/// with nobody listening: these never go anywhere else).
pub fn on_event(ev: &CoreEvent) -> bool {
    let (kind, from, seq, w, h, ts, data): (u8, &str, u64, u16, u16, u64, &[u8]) = match ev {
        CoreEvent::ScreenFrame { from, seq, jpeg } => (1, from, *seq, 0, 0, 0, jpeg),
        CoreEvent::ScreenVideo {
            from,
            seq,
            ts_ms,
            key,
            width,
            height,
            data,
        } => {
            let kind = if *key { 3 } else { 2 };
            (kind, from, *seq, *width, *height, *ts_ms, data)
        }
        CoreEvent::CameraFrame { from, seq, jpeg } => (4, from, *seq, 0, 0, 0, jpeg),
        _ => return false,
    };
    let guard = CHANNEL.lock().unwrap();
    let Some(ch) = guard.as_ref() else {
        return true;
    };
    let Ok(from_len) = u8::try_from(from.len()) else {
        return true;
    };
    let mut b = Vec::with_capacity(18 + from.len() + data.len());
    b.push(kind);
    b.push(from_len);
    b.extend_from_slice(&(seq as u32).to_le_bytes());
    b.extend_from_slice(&w.to_le_bytes());
    b.extend_from_slice(&h.to_le_bytes());
    b.extend_from_slice(&ts.to_le_bytes());
    b.extend_from_slice(from.as_bytes());
    b.extend_from_slice(data);
    let _ = ch.send(RawBytes(b));
    true
}
