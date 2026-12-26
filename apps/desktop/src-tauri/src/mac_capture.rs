//! This Mac's main screen as a stream of pixel buffers, from
//! ScreenCaptureKit (for `mac_video.rs`). The classes are looked up at run
//! time (`dlopen`), as in `computer_audio.rs`, so the app still opens on a
//! Mac without the framework: there, viewers get snapshots.

use std::ffi::{c_char, c_int, c_void, CStr};
use std::sync::mpsc::channel;
use std::sync::{Arc, Condvar, Mutex, OnceLock};
use std::time::Duration;

use block2::RcBlock;
use objc2::rc::{Allocated, Retained};
use objc2::runtime::{AnyClass, AnyObject, NSObject};
use objc2::{define_class, msg_send, AllocAnyThread, DefinedClass};
use objc2_core_foundation::{CFRetained, CFString};
use objc2_core_media::{CMSampleBuffer, CMTime};
use objc2_core_video::CVImageBuffer;
use objc2_foundation::NSString;

/// Frames ScreenCaptureKit keeps in flight: its recommendation for low
/// latency (we hold at most two: the newest and the one being re-sent).
const QUEUE_DEPTH: isize = 6;
/// `420v`: what the encoder takes without converting.
const PIXEL_FORMAT: u32 = u32::from_be_bytes(*b"420v");
/// SCStreamOutputType: the screen.
const OUTPUT_SCREEN: isize = 0;
/// How long macOS gets to answer.
const ANSWER: Duration = Duration::from_secs(10);

extern "C" {
    fn dlopen(path: *const c_char, mode: c_int) -> *mut c_void;
    fn dispatch_queue_create(label: *const c_char, attr: *mut c_void) -> *mut AnyObject;
    fn dispatch_release(object: *mut AnyObject);
}

#[link(name = "CoreGraphics", kind = "framework")]
extern "C" {
    static kCGDisplayStreamYCbCrMatrix_ITU_R_709_2: &'static CFString;
    fn CGMainDisplayID() -> u32;
}

/// ScreenCaptureKit is there (loaded now).
pub fn available() -> bool {
    static OK: OnceLock<bool> = OnceLock::new();
    *OK.get_or_init(|| {
        let path = c"/System/Library/Frameworks/ScreenCaptureKit.framework/ScreenCaptureKit";
        // SAFETY: a system framework's path; RTLD_LAZY (1). A failure
        // returns null and leaves the classes missing.
        unsafe { dlopen(path.as_ptr(), 1) };
        AnyClass::get(c"SCStream").is_some() && AnyClass::get(c"SCShareableContent").is_some()
    })
}

/// A captured picture.
#[derive(Clone)]
pub struct Frame(pub CFRetained<CVImageBuffer>);
// SAFETY: a pixel buffer is reference counted atomically and only read after
// ScreenCaptureKit hands it over.
unsafe impl Send for Frame {}

/// What the capture has for the encoder.
pub enum Next {
    Frame(Frame),
    /// Nothing new in the time given: the screen is still.
    Still,
    Stopped(String),
}

/// The newest frame only: an encoder that falls behind skips, never queues.
#[derive(Default)]
struct Mailbox {
    state: Mutex<(Option<Frame>, Option<String>)>,
    wake: Condvar,
}

impl Mailbox {
    fn put(&self, frame: Option<Frame>, stopped: Option<String>) {
        let Ok(mut s) = self.state.lock() else { return };
        if frame.is_some() {
            s.0 = frame;
        }
        if stopped.is_some() {
            s.1 = stopped;
        }
        self.wake.notify_one();
    }

    fn take(&self, wait: Duration) -> Next {
        let Ok(s) = self.state.lock() else {
            return Next::Stopped("capture state lost".into());
        };
        let Ok((mut s, _)) = self
            .wake
            .wait_timeout_while(s, wait, |s| s.0.is_none() && s.1.is_none())
        else {
            return Next::Stopped("capture state lost".into());
        };
        match (s.0.take(), s.1.take()) {
            (_, Some(why)) => Next::Stopped(why),
            (Some(f), None) => Next::Frame(f),
            (None, None) => Next::Still,
        }
    }
}

define_class!(
    // SAFETY: NSObject has no subclassing requirements; Output has no Drop.
    #[unsafe(super(NSObject))]
    #[name = "MDScreenVideoOutput"]
    #[ivars = Arc<Mailbox>]
    struct Output;

    impl Output {
        #[unsafe(method(stream:didOutputSampleBuffer:ofType:))]
        fn did_output(&self, _stream: *mut AnyObject, sample: *mut CMSampleBuffer, kind: isize) {
            if kind != OUTPUT_SCREEN {
                return;
            }
            // SAFETY: null or a sample buffer valid for this call.
            let Some(sample) = (unsafe { sample.as_ref() }) else { return };
            // Idle and blank frames carry no picture.
            // SAFETY: a valid sample buffer.
            if let Some(image) = unsafe { sample.image_buffer() } {
                self.ivars().put(Some(Frame(image)), None);
            }
        }

        #[unsafe(method(stream:didStopWithError:))]
        fn did_stop(&self, _stream: *mut AnyObject, error: *mut AnyObject) {
            let why = describe(error).unwrap_or_else(|| "the screen capture stopped".into());
            self.ivars().put(None, Some(why));
        }
    }
);

impl Output {
    fn new(mail: Arc<Mailbox>) -> Retained<Self> {
        let this = Self::alloc().set_ivars(mail);
        // SAFETY: NSObject's init.
        unsafe { msg_send![super(this), init] }
    }
}

/// An NSError's description.
fn describe(error: *mut AnyObject) -> Option<String> {
    // SAFETY: `error` is null or an NSError.
    let error = unsafe { error.as_ref() }?;
    // SAFETY: -[NSError localizedDescription] returns an NSString.
    let d: Option<Retained<NSString>> = unsafe { msg_send![error, localizedDescription] };
    d.map(|d| d.to_string())
}

fn class(name: &CStr) -> Result<&'static AnyClass, String> {
    AnyClass::get(name).ok_or_else(|| "ScreenCaptureKit isn't available".to_string())
}

/// An object handed from ScreenCaptureKit's queue to the waiting thread.
struct SendObj(Retained<AnyObject>);
// SAFETY: handed over once; SCShareableContent is immutable.
unsafe impl Send for SendObj {}

fn shareable_content() -> Result<Retained<AnyObject>, String> {
    let (tx, rx) = channel::<Result<SendObj, String>>();
    let got = RcBlock::new(move |content: *mut AnyObject, error: *mut AnyObject| {
        // SAFETY: `content` is null or an SCShareableContent.
        let r = match unsafe { Retained::retain(content) } {
            Some(c) => Ok(SendObj(c)),
            None => Err(describe(error).unwrap_or_else(|| "nothing to capture".into())),
        };
        let _ = tx.send(r);
    });
    // SAFETY: +[SCShareableContent getShareableContentWithCompletionHandler:].
    let _: () = unsafe {
        msg_send![class(c"SCShareableContent")?, getShareableContentWithCompletionHandler: &*got]
    };
    rx.recv_timeout(ANSWER)
        .map_err(|_| "macOS didn't answer".to_string())?
        .map(|c| c.0)
}

/// The main display (the one the pointer's spot is measured on).
fn main_display() -> Result<Retained<AnyObject>, String> {
    let content = shareable_content()?;
    // SAFETY: -[SCShareableContent displays] is an NSArray of SCDisplay.
    let displays: Retained<AnyObject> = unsafe { msg_send![&*content, displays] };
    // SAFETY: -[NSArray count].
    let count: usize = unsafe { msg_send![&*displays, count] };
    // SAFETY: no arguments.
    let main = unsafe { CGMainDisplayID() };
    (0..count)
        .map(|i| -> Retained<AnyObject> {
            // SAFETY: an index within the array.
            unsafe { msg_send![&*displays, objectAtIndex: i] }
        })
        // SAFETY: -[SCDisplay displayID].
        .find(|d| unsafe {
            let id: u32 = msg_send![&**d, displayID];
            id == main
        })
        .ok_or_else(|| "no display to capture".to_string())
}

fn filter() -> Result<Retained<AnyObject>, String> {
    let display = main_display()?;
    // SAFETY: +[NSArray array].
    let none: Retained<AnyObject> = unsafe { msg_send![class(c"NSArray")?, array] };
    // SAFETY: -[SCContentFilter initWithDisplay:excludingWindows:].
    let filter: Option<Retained<AnyObject>> = unsafe {
        let a: Allocated<AnyObject> = msg_send![class(c"SCContentFilter")?, alloc];
        msg_send![a, initWithDisplay: &*display, excludingWindows: &*none]
    };
    filter.ok_or_else(|| "the screen capture can't be set up".to_string())
}

/// A `width` x `height` picture, at most `fps` a second, without the pointer
/// (the viewer draws its own from `screen_cursor`).
fn config(width: u16, height: u16, fps: u32) -> Result<Retained<AnyObject>, String> {
    let cls = class(c"SCStreamConfiguration")?;
    // SAFETY: SCStreamConfiguration's setters (size_t, CMTime, OSType,
    // NSInteger, BOOL).
    Ok(unsafe {
        let c: Retained<AnyObject> = msg_send![cls, new];
        let _: () = msg_send![&*c, setWidth: usize::from(width)];
        let _: () = msg_send![&*c, setHeight: usize::from(height)];
        let _: () = msg_send![&*c, setMinimumFrameInterval: CMTime::new(1, fps.max(1) as i32)];
        let _: () = msg_send![&*c, setPixelFormat: PIXEL_FORMAT];
        let _: () = msg_send![&*c, setQueueDepth: QUEUE_DEPTH];
        let _: () = msg_send![&*c, setShowsCursor: false];
        let _: () = msg_send![&*c, setColorMatrix: kCGDisplayStreamYCbCrMatrix_ITU_R_709_2];
        c
    })
}

/// A running capture; stops when dropped.
pub struct Capture {
    stream: Retained<AnyObject>,
    _output: Retained<Output>,
    queue: *mut AnyObject,
    mail: Arc<Mailbox>,
}

impl Drop for Capture {
    fn drop(&mut self) {
        let done = RcBlock::new(|_error: *mut AnyObject| {});
        // SAFETY: -[SCStream stopCaptureWithCompletionHandler:].
        let _: () = unsafe { msg_send![&*self.stream, stopCaptureWithCompletionHandler: &*done] };
        // SAFETY: the queue made in `open`, released once (the stream keeps
        // it while it needs it).
        unsafe { dispatch_release(self.queue) };
    }
}

impl Capture {
    /// The newest frame, waiting at most `wait` for one.
    pub fn next(&self, wait: Duration) -> Next {
        self.mail.take(wait)
    }

    pub fn open(width: u16, height: u16, fps: u32) -> Result<Self, String> {
        if !available() {
            return Err("ScreenCaptureKit isn't available".into());
        }
        let (filter, config) = (filter()?, config(width, height, fps)?);
        let mail = Arc::new(Mailbox::default());
        let output = Output::new(mail.clone());
        // SAFETY: -[SCStream initWithFilter:configuration:delegate:].
        let stream: Option<Retained<AnyObject>> = unsafe {
            let a: Allocated<AnyObject> = msg_send![class(c"SCStream")?, alloc];
            msg_send![a, initWithFilter: &*filter, configuration: &*config, delegate: &*output]
        };
        let stream = stream.ok_or("the screen capture can't be set up")?;
        // SAFETY: a serial queue (null attributes) with a static label.
        let queue = unsafe {
            dispatch_queue_create(c"my-domain.screen-video".as_ptr(), std::ptr::null_mut())
        };
        if queue.is_null() {
            return Err("the screen capture can't be set up".into());
        }
        let capture = Self {
            stream,
            _output: output,
            queue,
            mail,
        };
        capture.start()?;
        Ok(capture)
    }

    fn start(&self) -> Result<(), String> {
        let mut error: *mut AnyObject = std::ptr::null_mut();
        // SAFETY: -[SCStream addStreamOutput:type:sampleHandlerQueue:error:].
        let ok: bool = unsafe {
            msg_send![&*self.stream, addStreamOutput: &*self._output, type: OUTPUT_SCREEN,
                sampleHandlerQueue: self.queue, error: &mut error]
        };
        if !ok {
            return Err(describe(error).unwrap_or_else(|| "no screen output".into()));
        }
        let (tx, rx) = channel::<Option<String>>();
        let started = RcBlock::new(move |error: *mut AnyObject| {
            let why = (!error.is_null())
                .then(|| describe(error).unwrap_or_else(|| "capture refused".into()));
            let _ = tx.send(why);
        });
        // SAFETY: -[SCStream startCaptureWithCompletionHandler:].
        let _: () =
            unsafe { msg_send![&*self.stream, startCaptureWithCompletionHandler: &*started] };
        match rx.recv_timeout(ANSWER) {
            Ok(None) => Ok(()),
            Ok(Some(why)) => Err(why),
            Err(_) => Err("macOS didn't start the screen capture".into()),
        }
    }
}
