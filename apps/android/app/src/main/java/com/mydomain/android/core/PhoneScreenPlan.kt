package com.mydomain.android.core

/**
 * Viewing another phone's screen (mdcore `features::screen`, `input`): the
 * parts that are plain logic, tested on the JVM.
 *
 *  - The picture the phone sends is a JPEG of its whole screen, 720 px wide
 *    (its height follows the screen). It's drawn "fit" in the viewer: whole,
 *    centred, with bars where the viewer's window is a different shape.
 *    A touch lands on the picture, not the bars: [spot] turns it into
 *    ten-thousandths of the picture's width and height (0 to 10000, from the
 *    top left), the unit core's tap and swipe use. The phone maps that back
 *    to its own pixels (`ScreenTouch`), so any size or turn of either
 *    screen works.
 *  - The phone says in its status whether it can be controlled ([control]).
 */
object PhoneScreenPlan {
    const val SCALE = 10_000
    private const val EDGE = 0.001f

    /** The picture's rectangle inside a [viewW] x [viewH] box when drawn fit. */
    data class Rect(val left: Float, val top: Float, val width: Float, val height: Float)

    fun fitRect(viewW: Float, viewH: Float, imgW: Int, imgH: Int): Rect? {
        if (viewW <= 0f || viewH <= 0f || imgW <= 0 || imgH <= 0) return null
        val scale = minOf(viewW / imgW, viewH / imgH)
        val w = imgW * scale
        val h = imgH * scale
        return Rect((viewW - w) / 2f, (viewH - h) / 2f, w, h)
    }

    /** Where a touch at ([px], [py]) in the box is on the picture, 0 to
     *  [SCALE] each way. Off the picture: null, or with [clamp] the nearest
     *  edge (the end of a swipe that left it). */
    fun spot(px: Float, py: Float, viewW: Float, viewH: Float, imgW: Int, imgH: Int, clamp: Boolean = false): Pair<Int, Int>? {
        val r = fitRect(viewW, viewH, imgW, imgH) ?: return null
        val fx = (px - r.left) / r.width
        val fy = (py - r.top) / r.height
        // A hair of slack for float rounding at the edges.
        if (!clamp && (fx < -EDGE || fx > 1f + EDGE || fy < -EDGE || fy > 1f + EDGE)) return null
        return Math.round(fx.coerceIn(0f, 1f) * SCALE) to Math.round(fy.coerceIn(0f, 1f) * SCALE)
    }

    /** Whether the viewer may send touches and keys. */
    enum class Control {
        /** The phone hasn't said yet (no status). */
        UNKNOWN,
        /** Its Accessibility helper is off (or this build has none). */
        NEEDS_HELPER,
        /** Its owner hasn't allowed control (the share's switch). */
        NOT_ALLOWED,
        OK,
    }

    fun control(statusKnown: Boolean, screenSend: Boolean, helper: Boolean, screenControl: Boolean): Control = when {
        !statusKnown || !screenSend -> Control.UNKNOWN
        !helper -> Control.NEEDS_HELPER
        !screenControl -> Control.NOT_ALLOWED
        else -> Control.OK
    }

    /** No picture for this long, after the first: the phone stopped sharing
     *  (its owner, its screen locking, a lost link). Pictures come about
     *  twice a second. */
    const val STALE_MS = 6_000L

    fun stalled(lastFrameAtMs: Long, nowMs: Long): Boolean = lastFrameAtMs > 0 && nowMs - lastFrameAtMs > STALE_MS
}
