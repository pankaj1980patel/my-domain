//! VideoToolbox H.264, tuned for latency (for `mac_video.rs`): one frame in,
//! one Annex B access unit out, SPS and PPS before each key frame, as the
//! viewers' decoders (WebCodecs, MediaCodec) take it.

use std::ffi::{c_int, c_void};
use std::ptr::NonNull;
use std::sync::mpsc::channel;
use std::time::Instant;

use block2::RcBlock;
use objc2_core_foundation::{
    CFArray, CFBoolean, CFDictionary, CFNumber, CFRetained, CFString, CFType,
};
use objc2_core_media::{
    kCMVideoCodecType_H264, CMSampleBuffer, CMTime,
    CMVideoFormatDescriptionGetH264ParameterSetAtIndex,
};
use objc2_video_toolbox::{
    kVTEncodeFrameOptionKey_ForceKeyFrame, VTCompressionSession, VTEncodeInfoFlags,
    VTSessionSetProperty,
};

use crate::screen_share::mac_capture::Frame;

/// Highest quantiser while the picture moves (no limit beyond H.264's own).
pub const QP_ANY: i32 = 51;
/// Highest quantiser for a still picture's extra passes: text comes sharp.
pub const QP_SHARP: i32 = 22;
/// Seconds between key frames nobody asked for.
const KEY_EVERY_SECS: u32 = 30;
const START: [u8; 4] = [0, 0, 0, 1];

pub struct Encoder {
    session: CFRetained<VTCompressionSession>,
    began: Instant,
    max_qp: i32,
}

impl Drop for Encoder {
    fn drop(&mut self) {
        // SAFETY: a live session, torn down once.
        unsafe { self.session.invalidate() };
    }
}

/// A session, with low-latency rate control when `low_latency`.
fn create(width: u16, height: u16, low_latency: bool) -> Option<CFRetained<VTCompressionSession>> {
    // By name: the symbol is missing before macOS 11.3.
    let key = CFString::from_static_str("EnableLowLatencyRateControl");
    let spec = low_latency.then(|| {
        CFDictionary::<CFString, CFBoolean>::from_slices(&[&*key], &[CFBoolean::new(true)])
    });
    let mut out: *mut VTCompressionSession = std::ptr::null_mut();
    // SAFETY: no callback (each frame brings its own handler); `out` is a
    // valid place for the new session.
    let status = unsafe {
        VTCompressionSession::create(
            None,
            i32::from(width),
            i32::from(height),
            kCMVideoCodecType_H264,
            spec.as_deref().map(|d| d.as_opaque()),
            None,
            None,
            None,
            std::ptr::null_mut(),
            NonNull::from(&mut out),
        )
    };
    let out = NonNull::new(out).filter(|_| status == 0)?;
    // SAFETY: Create returns a +1 reference.
    Some(unsafe { CFRetained::from_raw(out) })
}

impl Encoder {
    /// For a `width` x `height` picture at `fps`, `rate` bits a second.
    pub fn new(width: u16, height: u16, fps: u32, rate: u32) -> Result<Self, String> {
        let (session, low_latency) = create(width, height, true)
            .map(|s| (s, true))
            .or_else(|| create(width, height, false).map(|s| (s, false)))
            .ok_or("no H.264 encoder")?;
        let encoder = Self {
            session,
            began: Instant::now(),
            max_qp: QP_ANY,
        };
        encoder.tune(fps, rate);
        eprintln!("[screen] VideoToolbox H.264, low-latency rate control: {low_latency}");
        Ok(encoder)
    }

    fn tune(&self, fps: u32, rate: u32) {
        let yes = CFBoolean::new(true);
        self.set("RealTime", yes);
        self.set("AllowFrameReordering", CFBoolean::new(false));
        self.set("MaxFrameDelayCount", &CFNumber::new_i32(0));
        self.set("PrioritizeEncodingSpeedOverQuality", yes);
        // Baseline: what every hardware decoder (the TV's too) takes, and
        // it decodes without holding frames back.
        let profile = CFString::from_static_str("H264_ConstrainedBaseline_AutoLevel");
        if !self.set("ProfileLevel", &profile) {
            self.set(
                "ProfileLevel",
                &CFString::from_static_str("H264_Baseline_AutoLevel"),
            );
        }
        self.set("ExpectedFrameRate", &CFNumber::new_i64(i64::from(fps)));
        let gop = i64::from(fps * KEY_EVERY_SECS);
        self.set("MaxKeyFrameInterval", &CFNumber::new_i64(gop));
        self.set(
            "MaxKeyFrameIntervalDuration",
            &CFNumber::new_i32(KEY_EVERY_SECS as i32),
        );
        // Say which colours these are (as captured), or decoders guess.
        let bt709 = CFString::from_static_str("ITU_R_709_2");
        for key in ["ColorPrimaries", "TransferFunction", "YCbCrMatrix"] {
            self.set(key, &bt709);
        }
        self.set_rate(rate);
    }

    /// `rate` bits a second from now on (the link's estimate moves).
    pub fn set_rate(&self, rate: u32) {
        self.set("AverageBitRate", &CFNumber::new_i64(i64::from(rate)));
        // At most 1.5x the rate over any second (not every mode takes it).
        let bytes = CFNumber::new_i64(i64::from(rate) * 3 / 16);
        let second = CFNumber::new_i32(1);
        let limits = CFArray::<CFNumber>::from_objects(&[&*bytes, &*second]);
        self.set("DataRateLimits", limits.as_opaque());
    }

    /// Set a property by its name; false when this encoder doesn't take it.
    fn set(&self, name: &'static str, value: &CFType) -> bool {
        let key = CFString::from_static_str(name);
        // SAFETY: a live session; each caller passes the property's type.
        let status = unsafe { VTSessionSetProperty(&self.session, &key, Some(value)) };
        status == 0
    }

    /// Encode `frame` now; `key`: as a key frame. `max_qp`: how coarse it
    /// may be. None when the encoder made nothing (failed or skipped).
    pub fn encode(&mut self, frame: &Frame, key: bool, max_qp: i32) -> Option<Vec<u8>> {
        if max_qp != self.max_qp {
            self.set("MaxAllowedFrameQP", &CFNumber::new_i32(max_qp));
            self.max_qp = max_qp;
        }
        let options = key.then(|| {
            // SAFETY: a framework constant.
            let k = unsafe { kVTEncodeFrameOptionKey_ForceKeyFrame };
            CFDictionary::<CFString, CFBoolean>::from_slices(&[k], &[CFBoolean::new(true)])
        });
        let (tx, rx) = channel::<Vec<u8>>();
        let done = RcBlock::new(
            move |status: i32, _: VTEncodeInfoFlags, sample: *mut CMSampleBuffer| {
                // SAFETY: null or a sample buffer valid for this call.
                let sample = unsafe { sample.as_ref() };
                if let Some(unit) = sample.filter(|_| status == 0).and_then(annex_b) {
                    let _ = tx.send(unit);
                }
            },
        );
        // SAFETY: times in microseconds since this session began.
        let pts = unsafe { CMTime::new(self.began.elapsed().as_micros() as i64, 1_000_000) };
        // SAFETY: a live session and pixel buffer; the handler is copied by
        // VideoToolbox. `complete_frames` returns once it has run.
        let status = unsafe {
            let status = self.session.encode_frame_with_output_handler(
                &frame.0,
                pts,
                CMTime::new(1, 60),
                options.as_deref().map(|d| d.as_opaque()),
                std::ptr::null_mut(),
                RcBlock::as_ptr(&done),
            );
            self.session.complete_frames(pts);
            status
        };
        (status == 0).then(|| rx.try_recv().ok()).flatten()
    }
}

/// The sample's NAL units with start codes, its SPS and PPS first when it
/// holds an IDR slice.
fn annex_b(sample: &CMSampleBuffer) -> Option<Vec<u8>> {
    // SAFETY: a valid sample buffer from the encoder.
    let data = unsafe { sample.data_buffer() }?;
    // SAFETY: a valid block buffer.
    let len = unsafe { data.data_length() };
    let mut avcc = vec![0u8; len];
    let to = NonNull::new(avcc.as_mut_ptr().cast::<c_void>())?;
    // SAFETY: `avcc` holds `len` bytes.
    if len == 0 || unsafe { data.copy_data_bytes(0, len, to) } != 0 {
        return None;
    }
    let nals = split_avcc(&avcc)?;
    let mut out = Vec::with_capacity(len + 64);
    if nals
        .iter()
        .any(|n| n.first().is_some_and(|b| b & 0x1f == 5))
    {
        parameter_sets(sample, &mut out)?;
    }
    for nal in nals {
        out.extend_from_slice(&START);
        out.extend_from_slice(nal);
    }
    Some(out)
}

/// The NAL units of an AVCC buffer (4-byte big-endian lengths).
fn split_avcc(mut b: &[u8]) -> Option<Vec<&[u8]>> {
    let mut nals = Vec::new();
    while b.len() > 4 {
        let n = u32::from_be_bytes(b[..4].try_into().ok()?) as usize;
        nals.push(b.get(4..4 + n)?);
        b = &b[4 + n..];
    }
    Some(nals)
}

/// Append the stream's SPS and PPS, each with a start code.
fn parameter_sets(sample: &CMSampleBuffer, out: &mut Vec<u8>) -> Option<()> {
    // SAFETY: a valid sample buffer.
    let format = unsafe { sample.format_description() }?;
    let (mut index, mut count) = (0usize, 1usize);
    while index < count {
        let mut ptr: *const u8 = std::ptr::null();
        let mut size = 0usize;
        let mut header: c_int = 0;
        // SAFETY: an H.264 format description and valid out places.
        let status = unsafe {
            CMVideoFormatDescriptionGetH264ParameterSetAtIndex(
                &format,
                index,
                &mut ptr,
                &mut size,
                &mut count,
                &mut header,
            )
        };
        if status != 0 || ptr.is_null() || header != 4 {
            return None;
        }
        out.extend_from_slice(&START);
        // SAFETY: `size` bytes owned by `format`, alive here.
        out.extend_from_slice(unsafe { std::slice::from_raw_parts(ptr, size) });
        index += 1;
    }
    Some(())
}
