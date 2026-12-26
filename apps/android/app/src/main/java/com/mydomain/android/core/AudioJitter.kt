package com.mydomain.android.core

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Audio waiting to be played: a computer's sound on this phone
 * (ComputerAudio.kt), kept free of Android so it's tested on the JVM. The
 * same rules, constants and tests as the core's buffer the desktop plays a
 * phone's audio through (mdcore `features::audio_jitter`):
 *
 *  - **Adaptive target.** Playing starts once [targetMs] is buffered.
 *    Running dry grows the target by [GROW_UNDERRUN_MS], a frame that came
 *    too late by [GROW_LATE_MS] (fast), up to [CEIL_MS]; [STABLE_MS] of
 *    playing with neither shrinks it by [SHRINK_MS] (slowly), down to the
 *    floor: [FLOOR_MS], or [FLOOR_NEARBY_MS] on a nearby low-latency link
 *    ([setLowLatency]), which is all nearby mode changes here.
 *  - **Concealment.** Running dry repeats the last [HISTORY_MS] played,
 *    fading out over [CONCEAL_MS]; when audio comes back it crossfades in
 *    over [XFADE_MS] (no click). Only then does it wait for the target.
 *  - **Drift.** The computer's clock and this phone's never quite agree:
 *    instead of dropping or inserting frames, it plays up to [DRIFT_MAX]
 *    (±2 %) faster or slower, by linear interpolation, to keep the fill
 *    at the target. A fill more than [TRIM_OVER_MS] over the target for
 *    [TRIM_AFTER_MS] is trimmed to the target, as is a pile-up past
 *    [CEIL_MS] + target at once.
 *
 * Samples move in blocks (bulk copies, one tight loop per run): a TV's
 * small cores spent more on a call per sample than on the sound.
 *
 * Holds stereo 16-bit samples at the computer's rate (mono is doubled);
 * the player opens its output at [rate], so the only resampling is the
 * drift's. Thread-safe: frames arrive on the core's thread, the player
 * pulls on its own. [pull] allocates nothing.
 */
class AudioJitter {
    /** The computer's rate, Hz (0 until the first frame). */
    var rate = 0
        private set
    private var channels = 0
    /** Interleaved L, R. */
    private var buf = ShortArray(0)
    private var start = 0
    private var len = 0
    private var nextSeq: Long? = null
    private var priming = true
    /** Where the next output frame falls between the first two frames. */
    private var pos = 0.0
    @Volatile var targetMs = START_MS
        private set
    private var floorMs = FLOOR_MS
    private var fillMs = 0.0
    /** How long the fill has been over target + [TRIM_OVER_MS], ms. */
    private var overMs = 0.0
    private var ratio = 1.0
    /** Output frames played since the last trouble. */
    private var calm = 0L
    /** The last frames played (L, R), a ring, for concealment. */
    private var history = ShortArray(0)
    private var histCount = 0
    private var histNext = 0
    /** Frames made up so far while concealing; -1: not concealing. */
    private var concealing = -1L
    private var xfadeLeft = 0
    private var xfadeFrom = 0f
    private var concealAt = 0
    /** A mono frame on its way to being doubled, reused. */
    private var mono = ShortArray(0)

    /** Times it ran dry while playing. */
    var underruns = 0
        private set
    /** Frames that came after a later one (dropped). */
    var late = 0
        private set
    /** Times a pile-up was trimmed. */
    var trimmed = 0
        private set
    private var concealedFrames = 0L

    @Synchronized fun playing(): Boolean = !priming

    @Synchronized fun lowLatency(): Boolean = floorMs == FLOOR_NEARBY_MS

    /** On a nearby low-latency link the target may shrink lower. */
    @Synchronized fun setLowLatency(on: Boolean) {
        floorMs = if (on) FLOOR_NEARBY_MS else FLOOR_MS
        targetMs = maxOf(targetMs, floorMs)
    }

    @Synchronized fun bluetooth(): Boolean = floorMs == FLOOR_BLE_MS

    /** Over a Bluetooth link (Opus records come 60 ms at a time) the target
     *  stays higher. */
    @Synchronized fun setBluetooth(on: Boolean) {
        floorMs = if (on) FLOOR_BLE_MS else FLOOR_MS
        targetMs = maxOf(targetMs, floorMs)
    }

    private fun frames(): Int = len / 2

    private fun framesFor(ms: Int): Int = (rate.toLong() * ms / 1000).toInt()

    /** How much is waiting, in milliseconds. */
    @Synchronized fun bufferedMs(): Int =
        if (rate == 0) 0 else (frames().toLong() * 1000 / rate).toInt()

    /** What the audio view shows. */
    data class Stats(
        val bufferedMs: Int,
        val targetMs: Int,
        val underruns: Int,
        val concealedMs: Int,
        val late: Int,
        val trimmed: Int,
        val driftPpm: Int,
    )

    @Synchronized fun stats(): Stats = Stats(
        bufferedMs = bufferedMs(),
        targetMs = targetMs,
        underruns = underruns,
        concealedMs = if (rate == 0) 0 else (concealedFrames * 1000 / rate).toInt(),
        late = late,
        trimmed = trimmed,
        driftPpm = Math.round((ratio - 1.0) * 1e6).toInt(),
    )

    /** Start over (another computer: its frames count from their own start). */
    @Synchronized fun reset() {
        rate = 0
        channels = 0
        start = 0
        len = 0
        nextSeq = null
        priming = true
        pos = 0.0
        overMs = 0.0
        histCount = 0
        histNext = 0
        concealing = -1
        xfadeLeft = 0
    }

    private fun trouble(e: Event) {
        targetMs = adapt(targetMs, floorMs, e)
        calm = 0
    }

    /** A frame from the computer: [pcm] is s16le, [channels] interleaved,
     *  at [rate] Hz. A new format starts over; a late frame is dropped (and
     *  grows the target). */
    @Synchronized fun push(seq: Long, rate: Int, channels: Int, pcm: ByteArray) {
        if (rate <= 0 || channels !in 1..2) return
        if (rate != this.rate || channels != this.channels) {
            this.rate = rate
            this.channels = channels
            start = 0
            len = 0
            nextSeq = null
            priming = true
            pos = 0.0
            history = ShortArray(maxOf(rate * HISTORY_MS / 1000, 1) * 2)
            histCount = 0
            histNext = 0
        }
        val next = nextSeq
        if (next != null && seq < next) {
            late++
            trouble(Event.Late)
            return
        }
        nextSeq = seq + 1
        val samples = pcm.size / 2
        val add = if (channels == 1) samples * 2 else samples - samples % 2
        ensure(len + add)
        val src = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        if (channels == 2) {
            src.get(buf, start + len, add)
        } else {
            if (mono.size < samples) mono = ShortArray(samples)
            src.get(mono, 0, samples)
            var w = start + len
            for (i in 0 until samples) {
                val v = mono[i]
                buf[w++] = v
                buf[w++] = v
            }
        }
        len += add
        // Far past the ceiling (a burst after a stall): back to the target.
        if (frames() > framesFor(CEIL_MS + targetMs)) {
            val excess = frames() - framesFor(targetMs)
            start += excess * 2
            len -= excess * 2
            pos = 0.0
            trimmed++
        }
    }

    /**
     * Fill [out] with [frames] stereo frames to play (interleaved), at the
     * stream's rate nudged for drift. Silence while waiting for the target;
     * running dry conceals, then waits again. Always fills [frames] frames.
     */
    @Synchronized fun pull(out: ShortArray, frames: Int) {
        val n = minOf(frames, out.size / 2)
        if (rate == 0) {
            out.fill(0, 0, n * 2)
            return
        }
        val nowMs = frames().toDouble() * 1000.0 / rate
        val dt = n.toDouble() / rate
        fillMs += (nowMs - fillMs) * (dt / (dt + FILL_TAU_S))
        if (!priming && fillMs > targetMs + TRIM_OVER_MS) {
            overMs += dt * 1000.0
            if (overMs >= TRIM_AFTER_MS) {
                val excess = maxOf(frames() - framesFor(targetMs), 0)
                start += excess * 2
                len -= excess * 2
                pos = 0.0
                fillMs = targetMs.toDouble()
                overMs = 0.0
                trimmed++
            }
        } else {
            overMs = 0.0
        }
        ratio = if (priming) 1.0 else driftRatio(fillMs, targetMs.toDouble())
        val concealMax = rate.toLong() * CONCEAL_MS / 1000
        val xfadeFrames = maxOf(rate * XFADE_MS / 1000, 1)
        val stable = rate.toLong() * STABLE_MS / 1000
        var k = 0
        while (k < n) {
            if (priming) {
                // Neither the fill nor the target moves here: silent to the end.
                if (frames() < maxOf(framesFor(targetMs), 2)) {
                    out.fill(0, 2 * k, 2 * n)
                    return
                }
                priming = false
                // Fade in from silence.
                xfadeLeft = xfadeFrames
                xfadeFrom = 0f
            }
            if (pos.toInt() + 1 >= frames()) {
                dry(out, k++, concealMax)
                continue
            }
            if (concealing >= 0) {
                xfadeFrom = concealGain(concealMax)
                xfadeLeft = xfadeFrames
                concealing = -1
            }
            val played = if (xfadeLeft > 0) crossfade(out, k, xfadeFrames) else run(out, k, n)
            k += played
            calm += played
            while (calm >= stable) {
                val left = calm - stable
                trouble(Event.Stable)
                calm = left
            }
        }
    }

    /** Frames from [from] until [to] or the buffer's end, interpolated at
     *  [ratio]; how many. Between two samples, so no clamping is needed. */
    private fun run(out: ShortArray, from: Int, to: Int): Int {
        val src = buf
        val base = start
        val last = frames() - 1
        val step = ratio
        var p = pos
        var k = from
        while (k < to) {
            val i = p.toInt()
            if (i >= last) break
            val f = (p - i).toFloat()
            val a = base + 2 * i
            val l = src[a].toInt()
            val r = src[a + 1].toInt()
            out[2 * k] = (l + (src[a + 2] - l) * f).toInt().toShort()
            out[2 * k + 1] = (r + (src[a + 3] - r) * f).toInt().toShort()
            p += step
            k++
        }
        consume(p)
        remember(out, from, k)
        return k - from
    }

    /** One frame mixing the audio that's back into the concealment. */
    private fun crossfade(out: ShortArray, k: Int, xfadeFrames: Int): Int {
        val i = pos.toInt()
        val f = (pos - i).toFloat()
        val a = start + 2 * i
        val l = buf[a] + (buf[a + 2] - buf[a]) * f
        val r = buf[a + 1] + (buf[a + 3] - buf[a + 1]) * f
        val t = 1f - xfadeLeft.toFloat() / xfadeFrames
        val h = repeatAt()
        val hl = if (h < 0) 0f else history[h].toFloat()
        val hr = if (h < 0) 0f else history[h + 1].toFloat()
        out[2 * k] = (l * t + hl * xfadeFrom * (1f - t)).toInt().toShort()
        out[2 * k + 1] = (r * t + hr * xfadeFrom * (1f - t)).toInt().toShort()
        xfadeLeft--
        consume(pos + ratio)
        remember(out, k, k + 1)
        return 1
    }

    /** One frame with nothing to play: a fading repeat, then silence. */
    private fun dry(out: ShortArray, k: Int, concealMax: Long) {
        val c = if (concealing >= 0) concealing else {
            underruns++
            trouble(Event.Underrun)
            concealAt = 0
            0L
        }
        if (c < concealMax && histCount > 0) {
            concealing = c + 1
            concealedFrames++
            val g = concealGain(concealMax)
            val h = repeatAt()
            out[2 * k] = (history[h] * g).toInt().toShort()
            out[2 * k + 1] = (history[h + 1] * g).toInt().toShort()
            return
        }
        concealing = -1
        xfadeLeft = 0
        priming = true
        out[2 * k] = 0
        out[2 * k + 1] = 0
    }

    /** Drop the whole frames before position [p]; [pos] keeps the rest. */
    private fun consume(p: Double) {
        val whole = p.toInt()
        val drop = minOf(whole * 2, len)
        start += drop
        len -= drop
        pos = p - whole
    }

    private fun concealGain(concealMax: Long): Float {
        val c = if (concealing < 0) 0L else concealing
        return 1f - minOf(c.toFloat() / maxOf(concealMax, 1L), 1f)
    }

    /** Keep the frames [from] until [to] of [out] for concealment. */
    private fun remember(out: ShortArray, from: Int, to: Int) {
        val max = history.size / 2
        if (max == 0) return
        val count = minOf(to - from, max)
        val at = to - count
        val first = minOf(count, max - histNext)
        System.arraycopy(out, 2 * at, history, 2 * histNext, 2 * first)
        System.arraycopy(out, 2 * (at + first), history, 0, 2 * (count - first))
        histNext = (histNext + count) % max
        histCount = minOf(histCount + count, max)
    }

    /** Where the next frame of the repeated history is, in samples (-1:
     *  there is none). */
    private fun repeatAt(): Int {
        if (histCount == 0) return -1
        val max = history.size / 2
        val oldest = if (histCount < max) 0 else histNext
        val k = (oldest + concealAt % histCount) % max
        concealAt++
        return 2 * k
    }

    /** Room for [total] samples after [start]: compact, or grow. */
    private fun ensure(total: Int) {
        if (start + total <= buf.size) return
        if (total <= buf.size) {
            System.arraycopy(buf, start, buf, 0, len)
        } else {
            val bigger = ShortArray(maxOf(total, buf.size * 2))
            System.arraycopy(buf, start, bigger, 0, len)
            buf = bigger
        }
        start = 0
    }

    /** What moves the target. */
    enum class Event { Underrun, Late, Stable }

    companion object {
        const val START_MS = 80
        const val FLOOR_MS = 60
        const val FLOOR_NEARBY_MS = 30
        const val FLOOR_BLE_MS = 150
        const val CEIL_MS = 200
        const val GROW_UNDERRUN_MS = 20
        const val GROW_LATE_MS = 10
        const val STABLE_MS = 5_000
        const val SHRINK_MS = 10
        const val CONCEAL_MS = 60
        const val HISTORY_MS = 10
        const val XFADE_MS = 5
        const val DRIFT_MAX = 0.02
        const val DRIFT_GAIN = 0.04
        /** The fill estimate's time constant, seconds. */
        const val FILL_TAU_S = 0.5
        const val TRIM_OVER_MS = 60.0
        const val TRIM_AFTER_MS = 1_000.0

        /** The adaptive target after [e]. */
        fun adapt(targetMs: Int, floorMs: Int, e: Event): Int = maxOf(
            floorMs,
            when (e) {
                Event.Underrun -> minOf(targetMs + GROW_UNDERRUN_MS, CEIL_MS)
                Event.Late -> minOf(targetMs + GROW_LATE_MS, CEIL_MS)
                Event.Stable -> maxOf(targetMs - SHRINK_MS, floorMs)
            },
        )

        /** The playback speed that steers a buffer at [fillMs] towards
         *  [targetMs]: above 1 plays faster (drains). */
        fun driftRatio(fillMs: Double, targetMs: Double): Double {
            if (targetMs <= 0.0) return 1.0
            val err = (fillMs - targetMs) / targetMs
            return 1.0 + (err * DRIFT_GAIN).coerceIn(-DRIFT_MAX, DRIFT_MAX)
        }
    }
}
