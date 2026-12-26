package com.mydomain.android.core

/**
 * Whether a video player is stuck: frames keep arriving but none reaches
 * the screen. Asked at each arrival (a still screen sends nothing, and
 * that's no stall), it escalates: ask for a key frame, then rebuild the
 * decoder, then give up. [now] is a monotonic clock in ms.
 */
class StallWatch(private val now: () -> Long) {
    enum class Step { NONE, ASK, REBUILD, LOST }

    private var since = -1L
    private var last = 0L
    private var rebuilt = false

    fun arrived(): Step {
        val t = now()
        // After a quiet spell the wait starts again.
        if (since < 0 || t - last > QUIET_MS) {
            since = t
            rebuilt = false
        }
        last = t
        val stuck = t - since
        return when {
            stuck >= LOST_MS -> Step.LOST
            stuck >= REBUILD_MS && !rebuilt -> {
                rebuilt = true
                Step.REBUILD
            }
            stuck >= ASK_MS && !rebuilt -> Step.ASK
            else -> Step.NONE
        }
    }

    /** A frame reached the screen (or there's a new one to draw on). */
    fun reset() {
        since = -1L
        rebuilt = false
    }

    companion object {
        const val ASK_MS = 2_000L
        const val REBUILD_MS = 6_000L
        const val LOST_MS = 10_000L
        const val QUIET_MS = 1_500L
    }
}
