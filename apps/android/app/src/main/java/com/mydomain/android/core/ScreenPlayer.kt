package com.mydomain.android.core

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import androidx.compose.runtime.mutableStateMapOf
import com.mydomain.android.BuildConfig
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A watched screen's video (H.264, from `on_screen_video`), decoded by the
 * phone's own hardware decoder straight into the viewer's SurfaceView: no
 * bitmap per frame, which a TV's small processor and GPU pay dearly for.
 * Pictures from an older sender come as JPEGs in [Core.screens] instead; a
 * key frame takes those away.
 *
 * Each frame builds on the one before: before the first key frame, after a
 * gap in `seq`, a new surface or a decoder failure, frames wait for a key
 * frame and one is asked for ([KeyAsks]). A new size (the computer's screen
 * changed) comes with a key frame and a new decoder. A picture that stops
 * moving while frames arrive is recovered ([StallWatch]).
 */
object ScreenPlayer {
    private const val TAG = "ScreenPlayer"
    /** Frames waiting for the decoder past this many: it's behind, so
     *  they're dropped and it waits for a key frame. */
    private const val MAX_WAITING = 6
    /** Larger than any screen: a frame claiming more is refused (no
     *  decoder that big is made). */
    private const val MAX_SIDE = 8192
    private const val LOG_MS = 5_000L

    /** A decoder couldn't be made: ask for snapshots until watched anew. */
    @Volatile private var broken = false
    val supported: Boolean get() = !broken

    /** Each playing screen's size, for the viewer's layout. */
    val shapes = mutableStateMapOf<String, Pair<Int, Int>>()
    /** Screens whose picture couldn't be recovered. */
    val lost = mutableStateMapOf<String, Boolean>()

    /** Guards [players] and [surfaces]. */
    private val lock = Any()
    private val players = HashMap<String, Player>()
    private val surfaces = HashMap<String, Surface>()
    private val arrivedAt = ConcurrentHashMap<String, Long>()
    /** Screens being watched now: a frame from anyone else (one still on
     *  its way after Stop) starts no decoder. */
    private val watching = ConcurrentHashMap.newKeySet<String>()
    /** Some decoder here has reported a frame on screen. */
    @Volatile private var reportsRenders = false

    /** Watching [from] starts (frames from it are played) or stops (its
     *  decoder goes). */
    fun watch(from: String, on: Boolean) {
        if (on) {
            if (watching.add(from)) broken = false
        } else {
            watching.remove(from)
            stop(from)
        }
    }

    /** The viewer's surface for [node] is there. */
    fun surface(node: String, s: Surface) {
        synchronized(lock) {
            surfaces[node] = s
            players[node]?.surface(s)
        }
    }

    /** It's going (another viewer's newer one stays). Returns once the
     *  decoder has let go of it. */
    fun surfaceGone(node: String, s: Surface) {
        val p = synchronized(lock) {
            if (surfaces[node] !== s) return
            surfaces.remove(node)
            players[node]
        }
        p?.surface(null)
    }

    /** When [from]'s last video frame came (wall clock, ms); 0 for none. */
    fun lastFrameAt(from: String): Long = arrivedAt[from] ?: 0L

    /** "Watch again" after the picture was lost. */
    fun retry(node: String) {
        synchronized(lock) { players[node] }?.retry()
    }

    /** A frame from `from` (core thread). */
    fun onFrame(from: String, seq: Long, key: Boolean, width: Int, height: Int, data: ByteArray) {
        if (width !in 1..MAX_SIDE || height !in 1..MAX_SIDE) return
        val p = synchronized(lock) {
            if (from !in watching) return
            players.getOrPut(from) { Player(from).also { p -> surfaces[from]?.let(p::surface) } }
        }
        arrivedAt[from] = System.currentTimeMillis()
        p.frame(seq, key, width to height, data)
    }

    /** No longer watching `from`: its decoder goes. */
    fun stop(from: String) {
        val p = synchronized(lock) { players.remove(from) }
        arrivedAt.remove(from)
        p?.release()
        Core.onMain {
            if (synchronized(lock) { from in players }) return@onMain
            shapes.remove(from)
            lost.remove(from)
            Core.screens.remove(from)
        }
    }

    /** One screen's decoder; everything but the calls in is on its thread. */
    private class Player(val from: String) {
        private val thread = HandlerThread("screen-player").also { it.start() }
        private val handler = Handler(thread.looper)

        private var surface: Surface? = null
        private var codec: MediaCodec? = null
        private var size: Pair<Int, Int>? = null
        private var needKey = true
        private var lastSeq = -1L
        private var pts = 0L
        private var gaveUp = false
        private val waiting = ArrayDeque<ByteArray>()
        private val inputs = ArrayDeque<Int>()
        private val asks = KeyAsks(SystemClock::elapsedRealtime)
        private val watch = StallWatch(SystemClock::elapsedRealtime)
        // Counted for the lab log.
        private var loggedAt = SystemClock.elapsedRealtime()
        private var decoded = 0
        private var shown = 0
        private var dropped = 0
        private var asked = 0

        fun surface(s: Surface?) {
            val done = CountDownLatch(1)
            val posted = handler.post {
                drop()
                watch.reset()
                surface = s
                done.countDown()
            }
            if (s == null && posted) done.await(1, TimeUnit.SECONDS)
        }

        /** Returns once the decoder has let go of the surface. */
        fun release() {
            val done = CountDownLatch(1)
            val posted = handler.post {
                drop()
                surface = null
                thread.quitSafely()
                done.countDown()
            }
            if (posted) done.await(1, TimeUnit.SECONDS)
        }

        fun retry() {
            handler.post {
                drop()
                watch.reset()
                setLost(false)
                waitForKey()
            }
        }

        fun frame(seq: Long, key: Boolean, wanted: Pair<Int, Int>, data: ByteArray) {
            handler.post { take(seq, key, wanted, data) }
        }

        /** Said on the main thread, while this is still the one playing. */
        private fun say(what: () -> Unit) =
            Core.onMain { if (synchronized(lock) { players[from] === this }) what() }

        private fun take(seq: Long, key: Boolean, wanted: Pair<Int, Int>, data: ByteArray) {
            log()
            if (surface == null) return
            when (watch.arrived()) {
                StallWatch.Step.ASK -> ask()
                StallWatch.Step.REBUILD -> {
                    drop()
                    ask()
                }
                StallWatch.Step.LOST -> setLost(true)
                StallWatch.Step.NONE -> {}
            }
            if (key) {
                if (codec == null || size != wanted) {
                    drop()
                    open(wanted)
                    if (codec == null) return
                }
                needKey = false
                asks.answered(from)
                say { Core.screens.remove(from) }
            } else {
                if (seq <= lastSeq) return // late: already past it
                if (codec == null || needKey || seq != lastSeq + 1) {
                    dropped++
                    return waitForKey()
                }
            }
            lastSeq = seq
            if (waiting.size >= MAX_WAITING) {
                dropped += waiting.size + 1
                waiting.clear()
                return waitForKey()
            }
            waiting.addLast(data)
            pump()
        }

        private fun waitForKey() {
            needKey = true
            ask()
        }

        private fun ask() {
            if (!asks.due(from)) return
            asked++
            AppScope.bg("screen key frame") { runCatching { Core.engine()?.screenAskKeyFrame(from) } }
        }

        private fun setLost(now: Boolean) {
            if (gaveUp == now) return
            gaveUp = now
            say { lost[from] = now }
        }

        private fun open(wanted: Pair<Int, Int>) {
            val (w, h) = wanted
            val to = surface ?: return
            var c: MediaCodec? = null
            try {
                c = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                c.setCallback(callback, handler)
                val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                format.setInteger(MediaFormat.KEY_PRIORITY, 0)
                c.configure(format, to, null, 0)
                c.setOnFrameRenderedListener({ by, _, _ ->
                    if (by === codec) {
                        reportsRenders = true
                        onShown()
                    }
                }, handler)
                c.start()
            } catch (e: Exception) {
                Log.w(TAG, "no decoder for $from ${w}x$h: $e")
                runCatching { c?.release() }
                // A surface on its way out fails too: no verdict on the decoder.
                if (to.isValid) broken = true
                return
            }
            codec = c
            size = wanted
            say { shapes[from] = wanted }
        }

        private fun onShown() {
            shown++
            watch.reset()
            setLost(false)
        }

        private val callback = object : MediaCodec.Callback() {
            override fun onInputBufferAvailable(c: MediaCodec, index: Int) {
                if (c !== codec) return
                inputs.addLast(index)
                pump()
            }

            override fun onOutputBufferAvailable(c: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                if (c !== codec) return
                val ok = runCatching { c.releaseOutputBuffer(index, info.size > 0) }.isSuccess
                if (!ok || info.size <= 0) return
                decoded++
                // A decoder that never says what it showed: decoded counts.
                if (!reportsRenders) onShown()
            }

            override fun onError(c: MediaCodec, e: MediaCodec.CodecException) {
                if (c !== codec) return
                Log.w(TAG, "decoder failed for $from: $e")
                drop()
                waitForKey()
            }

            override fun onOutputFormatChanged(c: MediaCodec, format: MediaFormat) {}
        }

        private fun pump() {
            val c = codec ?: return
            while (waiting.isNotEmpty() && inputs.isNotEmpty()) {
                val index = inputs.removeFirst()
                val data = waiting.removeFirst()
                try {
                    val buf = c.getInputBuffer(index)
                    val fits = buf != null && data.size <= buf.capacity()
                    if (fits) {
                        buf!!.clear()
                        buf.put(data)
                    } else {
                        needKey = true
                        dropped++
                    }
                    c.queueInputBuffer(index, 0, if (fits) data.size else 0, pts, 0)
                    pts += 16_000
                } catch (e: Exception) {
                    Log.w(TAG, "decoder input failed for $from: $e")
                    drop()
                    return waitForKey()
                }
            }
        }

        private fun drop() {
            codec?.let {
                runCatching { it.stop() }
                runCatching { it.release() }
            }
            codec = null
            size = null
            needKey = true
            waiting.clear()
            inputs.clear()
        }

        /** Debug builds: how it's going, every few seconds of watching. */
        private fun log() {
            if (!BuildConfig.DEBUG) return
            val t = SystemClock.elapsedRealtime()
            val ms = t - loggedAt
            if (ms < LOG_MS) return
            Core.labLog(
                "screen video ${from.take(8)}: ${decoded * 1000 / ms} fps decoded, ${shown * 1000 / ms} shown, " +
                    "$dropped dropped, $asked key asks",
            )
            loggedAt = t
            decoded = 0
            shown = 0
            dropped = 0
            asked = 0
        }
    }
}
