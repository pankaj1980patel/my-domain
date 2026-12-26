package com.mydomain.android.core

import java.util.concurrent.ConcurrentHashMap

/**
 * When a video player may ask its sender for a key frame (one was missed):
 * at once, then after [EVERY_MS], 1 s and 2 s while none comes. Asking
 * faster only makes the sender's frames bigger. Used by [ScreenPlayer];
 * [now] is a monotonic clock in ms.
 */
class KeyAsks(private val now: () -> Long) {
    private val askedAt = ConcurrentHashMap<String, Long>()
    private val streak = ConcurrentHashMap<String, Int>()

    /** Whether to ask [from] now (counted as asked when true). */
    fun due(from: String): Boolean {
        val t = now()
        val n = streak[from] ?: 0
        val wait = when {
            n >= 4 -> 2_000L
            n >= 2 -> 1_000L
            else -> EVERY_MS
        }
        val last = askedAt[from]
        if (last != null && t - last < wait) return false
        askedAt[from] = t
        streak[from] = n + 1
        return true
    }

    /** A key frame came: the next loss is asked about quickly again. */
    fun answered(from: String) {
        streak.remove(from)
    }

    fun forget(from: String) {
        askedAt.remove(from)
        streak.remove(from)
    }

    companion object {
        const val EVERY_MS = 500L
    }
}
