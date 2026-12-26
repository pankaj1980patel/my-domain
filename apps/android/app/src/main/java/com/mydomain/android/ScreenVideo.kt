package com.mydomain.android

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import com.mydomain.android.core.VideoEncoders

/**
 * The phone's screen as H.264 video, from the phone's own (hardware)
 * encoder: the screen capture draws into [surface], and each encoded frame
 * comes to [onFrame] on the encoder's thread, in Annex B. A key frame comes
 * with the stream's SPS and PPS in front, so a viewer can start from any of
 * them (one starting late, or one that missed a frame, asks: [keyFrame]).
 *
 * Baseline profile: no frames out of order, so nothing waits for a later
 * one. A still screen still makes a small frame now and then
 * ([REPEAT_US]): the viewer takes a long silence as the share stopped.
 */
class ScreenVideo private constructor(
    private val codec: MediaCodec,
    val surface: Surface,
    val width: Int,
    val height: Int,
    val fps: Int,
    private val thread: HandlerThread,
) {
    @Volatile private var config: ByteArray? = null
    @Volatile private var released = false
    private var lastKeyAsk = 0L
    private var lastAsk = 0L
    private var askStreak = 0
    private var lastRaise = 0L
    @Volatile private var targetBps = 0
    @Volatile private var curBps = 0
    /** The most the link to the viewers takes now ([cap]). */
    @Volatile private var capBps = Int.MAX_VALUE

    /**
     * Make a key frame now. Asks that keep coming (a viewer that can't
     * keep up asks again and again) are answered less and less often
     * (300 ms, 1 s, 2 s apart) and the bitrate goes down (x0.6, not under
     * [MIN_BPS]): a storm of big key frames only makes the loss worse.
     * It climbs back by 10% every [RAISE_EVERY_MS] with no asks.
     */
    @Synchronized
    fun keyFrame() {
        val now = System.currentTimeMillis()
        if (released) return
        askStreak = if (now - lastAsk < STREAK_MS) askStreak + 1 else 0
        lastAsk = now
        val gap = when {
            askStreak >= 4 -> 2_000L
            askStreak >= 2 -> 1_000L
            else -> KEY_EVERY_MS
        }
        if (askStreak >= 2 && curBps > MIN_BPS) {
            val n = maxOf(MIN_BPS, (curBps * 0.6).toInt())
            curBps = n
            lastRaise = now
            setBitrate(n)
        }
        if (now - lastKeyAsk < gap) return
        lastKeyAsk = now
        runCatching {
            codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
        }
    }

    /** Change the bitrate without starting again (the quality asked for). */
    @Synchronized
    fun bitrate(bps: Int) {
        if (released) return
        targetBps = bps
        curBps = limit()
        setBitrate(curBps)
    }

    /** The link's limit: the encoder runs at the quality's bitrate
     *  ([bitrate]) or this, the lower, never held under [MIN_BPS]. */
    @Synchronized
    fun cap(bps: Int) {
        if (released) return
        capBps = maxOf(bps, MIN_BPS)
        curBps = limit()
        setBitrate(curBps)
    }

    private fun limit(): Int = minOf(targetBps, capBps)

    private fun setBitrate(bps: Int) {
        runCatching {
            codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bps) })
        }
    }

    /** Clean running (no asks for a while): back up towards the quality chosen. */
    @Synchronized
    private fun maybeRaise() {
        val now = System.currentTimeMillis()
        if (released || curBps >= limit() || now - lastAsk < RAISE_EVERY_MS || now - lastRaise < RAISE_EVERY_MS) return
        lastRaise = now
        curBps = minOf(limit(), (curBps * 1.1).toInt() + 1)
        setBitrate(curBps)
    }

    fun release() {
        if (released) return
        released = true
        runCatching { codec.stop() }
        runCatching { codec.release() }
        runCatching { surface.release() }
        thread.quitSafely()
    }

    private fun output(index: Int, info: MediaCodec.BufferInfo, onFrame: (ByteArray, Boolean) -> Unit) {
        val buf = runCatching { codec.getOutputBuffer(index) }.getOrNull()
        val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
        val key = !isConfig && info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
        // One copy out of the codec: a key frame goes straight in after the
        // SPS and PPS (no second array for csd + frame).
        val csd = if (key) config else null
        val bytes = if (buf != null && info.size > 0) {
            buf.position(info.offset)
            buf.limit(info.offset + info.size)
            val pre = csd?.size ?: 0
            ByteArray(pre + info.size).also {
                if (csd != null) System.arraycopy(csd, 0, it, 0, pre)
                buf.get(it, pre, info.size)
            }
        } else null
        runCatching { codec.releaseOutputBuffer(index, false) }
        if (bytes == null) return
        if (!isConfig) maybeRaise()
        if (isConfig) {
            config = bytes
            return
        }
        onFrame(bytes, key)
    }

    companion object {
        private const val TAG = "mydomain_screen"
        private const val MIME = MediaFormat.MIMETYPE_VIDEO_AVC
        /** A still screen: the last frame again this often (microseconds). */
        private const val REPEAT_US = 250_000L
        /** A key frame this often anyway (seconds). Seldom, as each is a
         *  burst: a viewer that needs one asks ([keyFrame]), and the TV's
         *  Realtek encoder answers within two frames. */
        private const val KEY_INTERVAL_S = 30
        private const val KEY_EVERY_MS = 300L
        /** Asks closer together than this are one storm. */
        private const val STREAK_MS = 3_000L
        private const val MIN_BPS = 400_000
        private const val RAISE_EVERY_MS = 5_000L

        /** Bits a second for "low", "medium", "high". */
        fun bitrateFor(quality: String?): Int = when (quality) {
            "low" -> 1_200_000
            "high" -> 6_000_000
            else -> 3_000_000
        }

        /** Frames a second for "slow", "normal", "fast". */
        fun fpsFor(speed: String?): Int = when (speed) {
            "slow" -> 15
            "fast" -> 60
            else -> 30
        }

        /**
         * An encoder for a [w] x [h] picture, or null where the phone can't
         * (then the share sends snapshots, as before). Tries the size as it
         * is (made even), then rounded to 16s, which some encoders need.
         */
        fun start(
            w: Int, h: Int, bitrate: Int, fps: Int,
            onFrame: (ByteArray, Boolean) -> Unit,
        ): ScreenVideo? {
            val sizes = listOf(w and 1.inv() to (h and 1.inv()), (w / 16 * 16) to (h / 16 * 16)).distinct()
            for ((cw, ch) in sizes) {
                if (cw < 16 || ch < 16) continue
                // Hardware first; null is Android's default, the last resort.
                for (name in VideoEncoders.names(cw, ch, fps) + null) {
                    val v = runCatching { open(name, cw, ch, bitrate, fps, onFrame) }
                        .onFailure { Log.w(TAG, "video encoder ${name ?: "default"} ${cw}x$ch: $it") }
                        .getOrNull()
                    if (v != null) return v
                }
            }
            return null
        }

        private fun open(
            name: String?, w: Int, h: Int, bitrate: Int, fps: Int,
            onFrame: (ByteArray, Boolean) -> Unit,
        ): ScreenVideo {
            val codec = if (name != null) MediaCodec.createByCodecName(name) else MediaCodec.createEncoderByType(MIME)
            // Constant bitrate where the encoder has it: steady frame sizes,
            // so a key frame doesn't burst and queue up behind itself.
            val cbr = runCatching {
                codec.codecInfo.getCapabilitiesForType(MIME).encoderCapabilities
                    .isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
            }.getOrDefault(false)
            val format = MediaFormat.createVideoFormat(MIME, w, h).apply {
                if (cbr) setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
                // Run the encoder at the frame rate asked for (not a power-saving clock).
                setInteger(MediaFormat.KEY_OPERATING_RATE, fps)
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, KEY_INTERVAL_S)
                setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, REPEAT_US)
                setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
                setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel41)
                setInteger(MediaFormat.KEY_PRIORITY, 0) // real time
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) setInteger(MediaFormat.KEY_LATENCY, 1)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, fps.toFloat())
            }
            val thread = HandlerThread("screen-video").also { it.start() }
            try {
                var self: ScreenVideo? = null
                codec.setCallback(object : MediaCodec.Callback() {
                    override fun onInputBufferAvailable(c: MediaCodec, index: Int) {}
                    override fun onOutputBufferAvailable(c: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                        val v = self
                        if (v == null || v.released) {
                            runCatching { c.releaseOutputBuffer(index, false) }
                            return
                        }
                        try {
                            v.output(index, info, onFrame)
                        } catch (e: Throwable) {
                            Log.w(TAG, "video frame failed: $e")
                        }
                    }
                    override fun onError(c: MediaCodec, e: MediaCodec.CodecException) {
                        Log.w(TAG, "video encoder: $e")
                    }
                    override fun onOutputFormatChanged(c: MediaCodec, format: MediaFormat) {}
                }, Handler(thread.looper))
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                val surface = codec.createInputSurface()
                // Before start: its first output is the SPS and PPS, kept for the key frames.
                val v = ScreenVideo(codec, surface, w, h, fps, thread).also {
                    it.targetBps = bitrate
                    it.curBps = bitrate
                    self = it
                }
                codec.start()
                Log.i(TAG, "video: ${codec.name}, ${w}x$h, $fps fps, ${bitrate / 1000} kbit/s${if (cbr) ", CBR" else ""}")
                return v
            } catch (e: Throwable) {
                runCatching { codec.release() }
                thread.quitSafely()
                throw e
            }
        }
    }
}
