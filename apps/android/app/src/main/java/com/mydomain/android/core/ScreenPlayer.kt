package com.mydomain.android.core

import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.ImageFormat
import android.hardware.HardwareBuffer
import android.media.Image
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.compose.ui.graphics.asImageBitmap
import java.util.concurrent.ConcurrentHashMap

/**
 * A watched screen's video (H.264, from `on_screen_video`), played by the
 * phone's own hardware decoder straight into GPU buffers: each picture is
 * a hardware [Bitmap] over the decoder's buffer, no copy, put in
 * [Core.screens] like a snapshot. Android 10 and later ([supported]);
 * older phones never ask for video, so they get snapshots.
 *
 * Each frame builds on the one before: before the first key frame, after a
 * gap in `seq`, or after the decoder fails, frames wait for a key frame
 * and one is asked for (at most every [ASK_EVERY_MS]). A new size (the
 * computer's screen changed) comes with a key frame and a new decoder.
 */
object ScreenPlayer {
    private const val TAG = "ScreenPlayer"
    private const val ASK_EVERY_MS = 300L
    /** Frames waiting for the decoder past this many: it's behind, so
     *  they're dropped and it waits for a key frame. */
    private const val MAX_WAITING = 6
    /** Pictures kept open: the one shown and the one before (Compose may
     *  still be drawing it); a closed one goes back to the decoder. */
    private const val KEEP_OPEN = 2

    val supported: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

    private val players = ConcurrentHashMap<String, Any>()
    private val askedAt = ConcurrentHashMap<String, Long>()

    /** A frame from `from` (core thread). */
    fun onFrame(from: String, seq: Long, key: Boolean, width: Int, height: Int, data: ByteArray) {
        if (!supported || width <= 0 || height <= 0) return
        onFrameQ(from, seq, key, width, height, data)
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun onFrameQ(from: String, seq: Long, key: Boolean, width: Int, height: Int, data: ByteArray) {
        var p = players[from] as Player?
        if (key) {
            if (p == null || p.failed || p.width != width || p.height != height) {
                p?.release()
                p = runCatching { Player(from, width, height) }
                    .onFailure { Log.w(TAG, "no decoder for $from ${width}x$height", it) }
                    .getOrNull() ?: return
                players[from] = p
            }
            p.needKey = false
        } else if (p == null || p.failed || p.needKey || (p.lastSeq >= 0 && seq != p.lastSeq + 1)) {
            p?.needKey = true
            askKey(from)
            return
        }
        p.lastSeq = seq
        if (!p.feed(data)) {
            p.needKey = true
            askKey(from)
        }
    }

    /** No longer watching `from`: its decoder goes. */
    fun stop(from: String) {
        if (!supported) return
        (players.remove(from) as? Player)?.release()
    }

    private fun askKey(from: String) {
        val now = SystemClock.elapsedRealtime()
        val last = askedAt[from] ?: 0L
        if (now - last < ASK_EVERY_MS) return
        askedAt[from] = now
        AppScope.bg("screen key frame") { runCatching { Core.engine()?.screenAskKeyFrame(from) } }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private class Player(val from: String, val width: Int, val height: Int) {
        @Volatile var failed = false
        @Volatile var needKey = true
        @Volatile var lastSeq = -1L

        private val thread = HandlerThread("screen-player").also { it.start() }
        private val handler = Handler(thread.looper)
        private val reader = ImageReader.newInstance(
            width, height, ImageFormat.PRIVATE, KEEP_OPEN + 3,
            HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE,
        )
        private val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)

        // Handler thread only.
        private val waiting = ArrayDeque<ByteArray>()
        private val inputs = ArrayDeque<Int>()
        private val open = ArrayDeque<Image>()
        private var pts = 0L
        private var released = false

        init {
            reader.setOnImageAvailableListener({ show(it) }, handler)
            codec.setCallback(object : MediaCodec.Callback() {
                override fun onInputBufferAvailable(c: MediaCodec, index: Int) {
                    inputs.addLast(index)
                    pump()
                }

                override fun onOutputBufferAvailable(c: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                    runCatching { c.releaseOutputBuffer(index, info.size > 0) }
                }

                override fun onError(c: MediaCodec, e: MediaCodec.CodecException) {
                    Log.w(TAG, "decoder failed for $from", e)
                    failed = true
                }

                override fun onOutputFormatChanged(c: MediaCodec, format: MediaFormat) {}
            }, handler)
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            format.setInteger(MediaFormat.KEY_PRIORITY, 0)
            codec.configure(format, reader.surface, null, 0)
            codec.start()
        }

        /** Queue a frame; false when the decoder is behind (or gone). */
        fun feed(data: ByteArray): Boolean {
            if (failed) return false
            handler.post {
                if (released) return@post
                if (waiting.size >= MAX_WAITING) {
                    waiting.clear()
                    needKey = true
                    askKey(from)
                    return@post
                }
                waiting.addLast(data)
                pump()
            }
            return true
        }

        private fun pump() {
            if (released || failed) return
            while (waiting.isNotEmpty() && inputs.isNotEmpty()) {
                val index = inputs.removeFirst()
                val data = waiting.removeFirst()
                try {
                    val buf = codec.getInputBuffer(index) ?: continue
                    buf.clear()
                    if (data.size > buf.capacity()) {
                        codec.queueInputBuffer(index, 0, 0, pts, 0)
                        needKey = true
                        continue
                    }
                    buf.put(data)
                    codec.queueInputBuffer(index, 0, data.size, pts, 0)
                    pts += 16_000
                } catch (e: Exception) {
                    Log.w(TAG, "decoder input failed for $from", e)
                    failed = true
                    return
                }
            }
        }

        private fun show(r: ImageReader) {
            if (released) return
            val image = runCatching { r.acquireLatestImage() }.getOrNull() ?: return
            val bmp = runCatching {
                image.hardwareBuffer?.use { hb -> Bitmap.wrapHardwareBuffer(hb, ColorSpace.get(ColorSpace.Named.SRGB)) }
            }.getOrNull()
            if (bmp == null) {
                image.close()
                return
            }
            open.addLast(image)
            while (open.size > KEEP_OPEN) open.removeFirst().close()
            val shown = bmp.asImageBitmap()
            Core.onMain { if (players[from] === this) Core.screens[from] = shown }
        }

        fun release() {
            handler.post {
                if (released) return@post
                released = true
                runCatching { codec.stop() }
                runCatching { codec.release() }
                open.forEach { runCatching { it.close() } }
                open.clear()
                runCatching { reader.close() }
                thread.quitSafely()
            }
        }
    }
}
