package com.mydomain.android.core

import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The arithmetic of the phone's camera on a computer ([com.mydomain.android.CameraShare]),
 * kept apart from Android so it's tested on the JVM: which preview size,
 * which way up, the camera's YUV planes as NV21, turning NV21 a quarter at
 * a time, and the photo's file name.
 */
object CameraFrames {
    /** The longest side of a picture sent while the camera shows. */
    const val MAX_LONG = 1280

    /**
     * The preview size to stream: the largest of [sizes] (width to height)
     * whose long side is at most [maxLong]; with none that small, the
     * smallest there is. Null for an empty list.
     */
    fun pickSize(sizes: List<Pair<Int, Int>>, maxLong: Int = MAX_LONG): Pair<Int, Int>? {
        val ok = sizes.filter { (w, h) -> w > 0 && h > 0 }
        val fits = ok.filter { (w, h) -> maxOf(w, h) <= maxLong }
        return if (fits.isNotEmpty()) {
            fits.maxWithOrNull(compareBy<Pair<Int, Int>> { it.first.toLong() * it.second }.thenBy { it.first })
        } else {
            ok.minByOrNull { it.first.toLong() * it.second }
        }
    }

    /** Pictures a second sent to the computers (CameraShare sends one every 66 ms). */
    const val SEND_FPS = 15

    /**
     * The camera's frame rate range for the preview ([ranges]: the
     * camera's own, lower to upper): the camera needn't make 30 or 60
     * pictures a second when about [SEND_FPS] go out; fewer frames, less
     * power. The range with the lowest upper bound still at least [want]
     * (the widest of those, so it can slow down in the dark); with none
     * that fast, the fastest there is; null for none.
     */
    fun pickFpsRange(ranges: List<Pair<Int, Int>>, want: Int = SEND_FPS): Pair<Int, Int>? {
        val ok = ranges.filter { (lo, hi) -> lo in 1..hi }
        val fast = ok.filter { it.second >= want }
        return if (fast.isNotEmpty()) {
            val top = fast.minOf { it.second }
            fast.filter { it.second == top }.minByOrNull { it.first }
        } else {
            ok.maxWithOrNull(compareBy<Pair<Int, Int>> { it.second }.thenBy { -it.first })
        }
    }

    /**
     * How the phone is held, to the nearest quarter turn clockwise (0, 90,
     * 180, 270), from an orientation sensor reading in degrees ([raw]; -1
     * when it can't tell, e.g. lying flat on a desk: then [last] stays).
     * A reading near a boundary keeps [last] until it's clearly past it, so
     * a picture doesn't flip back and forth.
     */
    fun quarterTurn(raw: Int, last: Int): Int {
        if (raw < 0) return last
        val r = raw % 360
        val nearest = ((r + 45) / 90 * 90) % 360
        if (nearest == last) return last
        // Within 15 degrees of the 45-degree line between the two: not yet.
        val dist = minOf((r - last + 360) % 360, (last - r + 360) % 360)
        return if (dist < 60) last else nearest
    }

    /**
     * How far to turn the camera's picture clockwise so it's upright: the
     * sensor's mounting ([sensorDeg], Camera2's SENSOR_ORIENTATION) and how
     * the phone is held ([deviceDeg], clockwise). The front camera turns the
     * other way (its picture isn't mirrored here: it's what the camera sees).
     */
    fun rotation(sensorDeg: Int, deviceDeg: Int, front: Boolean): Int {
        val s = ((sensorDeg % 360) + 360) % 360
        val d = ((deviceDeg % 360) + 360) % 360
        return if (front) (s - d + 360) % 360 else (s + d) % 360
    }

    /** A [w] by [h] picture's size once turned [deg] clockwise. */
    fun rotatedSize(w: Int, h: Int, deg: Int): Pair<Int, Int> =
        if (deg == 90 || deg == 270) h to w else w to h

    /**
     * The camera's YUV_420_888 planes as one NV21 buffer (all of Y, then V
     * and U interleaved at half size), whatever the planes' strides.
     * [w] and [h] are even.
     */
    fun toNv21(
        w: Int, h: Int,
        y: ByteBuffer, yRowStride: Int,
        u: ByteBuffer, v: ByteBuffer, uvRowStride: Int, uvPixelStride: Int,
    ): ByteArray {
        val out = ByteArray(w * h * 3 / 2)
        var o = 0
        // Y: a row at a time (a bulk copy, not a call per byte).
        val yb = y.duplicate()
        for (row in 0 until h) {
            yb.position(row * yRowStride)
            yb.get(out, o, w)
            o += w
        }
        // Most phones' V plane is already V U V U… (pixel stride 2, U one
        // byte after it): a row of it is a row of NV21 as it is. The V
        // plane's last row ends a byte short (the last U), taken from U.
        if (uvPixelStride == 2 && sameBytes(u, v, 1)) {
            val vb = v.duplicate()
            for (row in 0 until h / 2) {
                val start = row * uvRowStride
                val n = minOf(w, vb.limit() - start)
                vb.position(start)
                vb.get(out, o, n)
                if (n < w) out[o + w - 1] = u.get(start + w - 2)
                o += w
            }
            return out
        }
        for (row in 0 until h / 2) {
            val base = row * uvRowStride
            for (col in 0 until w / 2) {
                val i = base + col * uvPixelStride
                out[o++] = v.get(i)
                out[o++] = u.get(i)
            }
        }
        return out
    }

    /** [u] is [v] one byte on (interleaved planes): checked by content. */
    private fun sameBytes(u: ByteBuffer, v: ByteBuffer, offset: Int): Boolean {
        val n = minOf(u.limit(), v.limit() - offset, 64)
        if (n <= 0) return false
        for (i in 0 until n) if (u.get(i) != v.get(i + offset)) return false
        return true
    }

    /**
     * An NV21 picture [w] by [h] turned [deg] clockwise (0, 90, 180 or
     * 270); its size is then [rotatedSize]. [w] and [h] are even.
     */
    fun rotateNv21(src: ByteArray, w: Int, h: Int, deg: Int): ByteArray {
        if (deg % 360 == 0) return src
        val out = ByteArray(src.size)
        val frame = w * h
        val uvW = w / 2
        val uvH = h / 2
        when (deg) {
            90 -> {
                for (y in 0 until h) for (x in 0 until w) out[x * h + (h - 1 - y)] = src[y * w + x]
                for (uy in 0 until uvH) for (ux in 0 until uvW) {
                    val s = frame + uy * w + 2 * ux
                    val d = frame + ux * h + 2 * (uvH - 1 - uy)
                    out[d] = src[s]
                    out[d + 1] = src[s + 1]
                }
            }
            180 -> {
                for (y in 0 until h) for (x in 0 until w) out[(h - 1 - y) * w + (w - 1 - x)] = src[y * w + x]
                for (uy in 0 until uvH) for (ux in 0 until uvW) {
                    val s = frame + uy * w + 2 * ux
                    val d = frame + (uvH - 1 - uy) * w + 2 * (uvW - 1 - ux)
                    out[d] = src[s]
                    out[d + 1] = src[s + 1]
                }
            }
            270 -> {
                for (y in 0 until h) for (x in 0 until w) out[(w - 1 - x) * h + y] = src[y * w + x]
                for (uy in 0 until uvH) for (ux in 0 until uvW) {
                    val s = frame + uy * w + 2 * ux
                    val d = frame + (uvW - 1 - ux) * h + 2 * uy
                    out[d] = src[s]
                    out[d + 1] = src[s + 1]
                }
            }
            else -> throw IllegalArgumentException("not a quarter turn: $deg")
        }
        return out
    }

    /** The photo's file name: "camera-20261106-143005.jpg" (the computer
     *  knows a photo it asked for by the "camera-" start). */
    fun photoName(epochMs: Long): String =
        "camera-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(epochMs)) + ".jpg"

    /** The zoom steps a computer moves through (1× is no zoom). */
    val ZOOM_STEPS = listOf(1f, 1.5f, 2f, 3f, 4f, 6f, 8f, 10f)

    /** The next zoom from [now], a step in ([inward]) or out, never past
     *  [max] (the camera's own limit; past the last step it stops there). */
    fun nextZoom(now: Float, max: Float, inward: Boolean): Float {
        val top = max.coerceAtLeast(1f)
        val steps = (ZOOM_STEPS.filter { it < top } + top).distinct()
        return if (inward) steps.firstOrNull { it > now + 0.01f } ?: top
        else steps.lastOrNull { it < now - 0.01f } ?: 1f
    }
}
