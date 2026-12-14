package com.mydomain.android.core

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import kotlin.math.pow

/**
 * What you open most: each device feature you open (a device's Remote,
 * Files, Messages…) is counted, and the ones you use most, lately, come
 * first in "Frequently used" on Home and at the top of that device's page.
 * Counts fade (half every [HALF_LIFE_MS]), so what you used a lot months
 * ago gives way to what you use now. Kept on this phone only, in the "md"
 * preferences, never backed up or sent.
 */
object FrequentPlan {
    data class Use(val node: String, val feature: String, val count: Int, val last: Long)

    /** A use counts half as much after two weeks. */
    const val HALF_LIFE_MS = 14L * 24 * 60 * 60 * 1000

    /** Opened at least this often before it shows as "frequent". */
    const val MIN_COUNT = 2

    /** Kept at most this many (the least used go). */
    const val KEEP = 60

    fun score(u: Use, now: Long): Double {
        val age = (now - u.last).coerceAtLeast(0)
        return u.count * 0.5.pow(age.toDouble() / HALF_LIFE_MS)
    }

    /** [uses] with one more open of [feature] on [node] at [now]. */
    fun record(uses: List<Use>, node: String, feature: String, now: Long): List<Use> {
        val old = uses.firstOrNull { it.node == node && it.feature == feature }
        val rest = uses.filter { it !== old }
        val next = rest + Use(node, feature, (old?.count ?: 0) + 1, now)
        return next.sortedByDescending { score(it, now) }.take(KEEP)
    }

    /** The [n] most used (opened [MIN_COUNT] times or more), best first;
     *  only those [keep] says yes to (a device still there, a feature it
     *  still offers). */
    fun top(uses: List<Use>, now: Long, n: Int, keep: (Use) -> Boolean = { true }): List<Use> =
        uses.filter { it.count >= MIN_COUNT && keep(it) }
            .sortedWith(compareByDescending<Use> { score(it, now) }.thenByDescending { it.last })
            .take(n)

    /** A device forgotten: its uses go too. */
    fun forget(uses: List<Use>, node: String): List<Use> = uses.filter { it.node != node }

    /** One use a line: node, feature, count, last (tab-separated). */
    fun encode(uses: List<Use>): String = uses.joinToString("\n") { "${it.node}\t${it.feature}\t${it.count}\t${it.last}" }

    fun decode(s: String?): List<Use> = s.orEmpty().lines().mapNotNull { line ->
        val p = line.split('\t')
        if (p.size != 4 || p[0].isEmpty() || p[1].isEmpty()) return@mapNotNull null
        val count = p[2].toIntOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
        Use(p[0], p[1], count, p[3].toLongOrNull() ?: return@mapNotNull null)
    }
}

/** [FrequentPlan]'s counts on this phone. Read [version] to redraw when they change. */
object FrequentUse {
    private const val PREF = "frequent_use"
    private var uses: List<FrequentPlan.Use> = emptyList()
    private var loaded = false
    var version by mutableIntStateOf(0)
        private set

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences("md", Context.MODE_PRIVATE)

    private fun ensure(ctx: Context) {
        if (loaded) return
        uses = FrequentPlan.decode(prefs(ctx).getString(PREF, null))
        loaded = true
    }

    /** You opened [feature] on [node]. Settings isn't a "use". */
    fun opened(ctx: Context, node: String, feature: DeviceFeature) {
        if (feature == DeviceFeature.Settings || node.isEmpty()) return
        ensure(ctx)
        uses = FrequentPlan.record(uses, node, feature.key, System.currentTimeMillis())
        prefs(ctx).edit().putString(PREF, FrequentPlan.encode(uses)).apply()
        version++
    }

    /** The most used across devices still in your list. */
    fun top(ctx: Context, n: Int, keep: (FrequentPlan.Use) -> Boolean): List<FrequentPlan.Use> {
        ensure(ctx)
        return FrequentPlan.top(uses, System.currentTimeMillis(), n, keep)
    }
}
