package com.mydomain.android.core

/**
 * The computer's pointer drawn on the phone (the touchpad screen), as
 * remote-desktop apps do: the pictures leave it out, the computer says
 * where it is many times a second (`screen-cursor`), and between those the
 * phone moves it with your finger at once, so it never waits for the
 * network. Spots are 0 to 1 across the computer's screen. Pure: tested on
 * the JVM.
 */
data class VirtualCursor(
    /** Where the computer last said it is. */
    val reported: Pair<Float, Float>? = null,
    /** The computer's screen size in its own pointer units (a move of
     *  that many crosses it). */
    val screenW: Float = 0f,
    val screenH: Float = 0f,
    /** Where the phone moved it since, and when (ms). */
    val local: Pair<Float, Float>? = null,
    val localAt: Long = 0L,
) {
    /** Where to draw it at [now], or null before the computer said. */
    fun shown(now: Long): Pair<Float, Float>? = if (local != null && now - localAt < TRUST_LOCAL_MS) local else reported

    /** The computer said: at [x], [y] (0 to 10000) on a [w] x [h] screen. */
    fun reported(x: Int, y: Int, w: Int, h: Int): VirtualCursor =
        copy(reported = x / SCALE to y / SCALE, screenW = w.toFloat(), screenH = h.toFloat())

    /** The pointer was sent [dx], [dy] pointer units at [now]. */
    fun moved(dx: Float, dy: Float, now: Long): VirtualCursor {
        if (screenW <= 0f || screenH <= 0f) return this
        val (x, y) = shown(now) ?: return this
        return copy(
            local = (x + dx / screenW).coerceIn(0f, 1f) to (y + dy / screenH).coerceIn(0f, 1f),
            localAt = now,
        )
    }

    /** The pointer was put at [x], [y] (0 to 1) at [now] (Point & click). */
    fun placed(x: Float, y: Float, now: Long): VirtualCursor = copy(local = x to y, localAt = now)

    companion object {
        /** After a move here, the phone's own idea wins this long over what
         *  the computer says (it says where the pointer was a moment ago). */
        const val TRUST_LOCAL_MS = 350L
        private const val SCALE = 10_000f
    }
}
