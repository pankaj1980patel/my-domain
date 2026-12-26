package com.mydomain.android.core

/**
 * How big and how often this device's screen is shared. A TV's encoder
 * manages about 30 frames a second at 720p, so a TV stays within 540p to
 * 720p and 30 frames a second; a phone keeps 720 and what was asked.
 */
object ScreenCaps {
    /** The picture's short side in pixels, for the [quality] asked. */
    fun shortSide(tv: Boolean, quality: String?): Int = if (tv && quality == "low") 540 else 720

    fun fps(tv: Boolean, asked: Int): Int = if (tv) minOf(asked, 30) else asked
}
