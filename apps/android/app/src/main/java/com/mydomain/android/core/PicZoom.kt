package com.mydomain.android.core

/**
 * Zooming a picture inside its box (the computer's screen behind the
 * touchpad). The picture is drawn scaled by [scale] from the box's top-left
 * corner, then moved by ([x], [y]) in box pixels: a box point p shows the
 * unzoomed point (p - offset) / scale. At 1 it fits, as before.
 */
data class PicZoom(val scale: Float = 1f, val x: Float = 0f, val y: Float = 0f) {
    /** The unzoomed box point under box point ([px], [py]). */
    fun toUnzoomed(px: Float, py: Float): Pair<Float, Float> = (px - x) / scale to (py - y) / scale

    /** Zoomed to [next] (1 to [MAX]) round box point ([cx], [cy]), which stays put. */
    fun zoomTo(next: Float, cx: Float, cy: Float, boxW: Float, boxH: Float): PicZoom {
        val s = next.coerceIn(1f, MAX)
        if (s == 1f) return PicZoom()
        val k = s / scale
        return PicZoom(s, cx - (cx - x) * k, cy - (cy - y) * k).kept(boxW, boxH)
    }

    /** Moved by ([dx], [dy]), never past the picture's edges. */
    fun movedBy(dx: Float, dy: Float, boxW: Float, boxH: Float): PicZoom = copy(x = x + dx, y = y + dy).kept(boxW, boxH)

    /**
     * Moved so the unzoomed box point ([px], [py]) shows at least [margin]
     * in from the box's edges (zoomed in, the picture follows the
     * pointer). Unchanged when it already does, or at 1.
     */
    fun follow(px: Float, py: Float, boxW: Float, boxH: Float, margin: Float): PicZoom {
        if (scale <= 1f) return this
        fun axis(p: Float, off: Float, box: Float): Float {
            val at = p * scale + off
            val m = minOf(margin, box / 2)
            return when {
                at < m -> off + (m - at)
                at > box - m -> off - (at - (box - m))
                else -> off
            }
        }
        return copy(x = axis(px, x, boxW), y = axis(py, y, boxH)).kept(boxW, boxH)
    }

    /** The box stays covered: no gap past an edge. */
    fun kept(boxW: Float, boxH: Float): PicZoom = copy(
        x = x.coerceIn(minOf(0f, boxW * (1 - scale)), 0f),
        y = y.coerceIn(minOf(0f, boxH * (1 - scale)), 0f),
    )

    companion object {
        const val MAX = 5f
        /** One button press. */
        const val STEP = 1.5f
    }
}
