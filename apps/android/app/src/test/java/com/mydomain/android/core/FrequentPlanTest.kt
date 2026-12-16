package com.mydomain.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FrequentPlanTest {
    private val day = 24L * 60 * 60 * 1000

    @Test fun onceIsNotFrequentTwiceIs() {
        var u = FrequentPlan.record(emptyList(), "tv", "remote", 0)
        assertTrue(FrequentPlan.top(u, 0, 4).isEmpty())
        u = FrequentPlan.record(u, "tv", "remote", 1)
        assertEquals(listOf("remote"), FrequentPlan.top(u, 1, 4).map { it.feature })
    }

    @Test fun recentUseBeatsOldHeavyUse() {
        var u = emptyList<FrequentPlan.Use>()
        repeat(10) { u = FrequentPlan.record(u, "phone", "files", 0) }
        repeat(3) { u = FrequentPlan.record(u, "tv", "remote", 90 * day) }
        // Ten opens three months ago have faded out of "frequent" altogether.
        assertEquals(listOf("remote"), FrequentPlan.top(u, 90 * day, 4).map { it.feature })
        // A month after, they still rank by what's left of them.
        repeat(10) { u = FrequentPlan.record(u, "phone", "files", 90 * day) }
        assertEquals(listOf("files", "remote"), FrequentPlan.top(u, 90 * day, 4).map { it.feature })
    }

    @Test fun oneOpenDoesNotBringBackOldHeavyUse() {
        var u = emptyList<FrequentPlan.Use>()
        repeat(50) { u = FrequentPlan.record(u, "phone", "files", 0) }
        repeat(3) { u = FrequentPlan.record(u, "tv", "remote", 180 * day) }
        // Months later, one more open of the old favourite: it weighs about 1.
        u = FrequentPlan.record(u, "phone", "files", 180 * day + 1)
        assertEquals(listOf("remote"), FrequentPlan.top(u, 180 * day + 1, 4).map { it.feature })
    }

    @Test fun keepFiltersAndLimit() {
        var u = emptyList<FrequentPlan.Use>()
        for (f in listOf("a", "b", "c")) repeat(2) { u = FrequentPlan.record(u, "n", f, 5) }
        assertEquals(2, FrequentPlan.top(u, 5, 2).size)
        assertEquals(listOf("a", "c").toSet(), FrequentPlan.top(u, 5, 4) { it.feature != "b" }.map { it.feature }.toSet())
    }

    @Test fun keepsAtMostKeep() {
        var u = emptyList<FrequentPlan.Use>()
        repeat(FrequentPlan.KEEP + 10) { u = FrequentPlan.record(u, "n$it", "files", it.toLong()) }
        assertEquals(FrequentPlan.KEEP, u.size)
    }

    @Test fun roundTripsAndSkipsJunk() {
        var u = emptyList<FrequentPlan.Use>()
        repeat(3) { u = FrequentPlan.record(u, "node-1", "remote", 42) }
        val text = FrequentPlan.encode(u) + "\nbad line\n\tx\t1\t1\nn\tf\t0\t1"
        assertEquals(u, FrequentPlan.decode(text))
        assertEquals(emptyList<FrequentPlan.Use>(), FrequentPlan.decode(null))
    }

    @Test fun forgettingADeviceDropsItsUses() {
        var u = FrequentPlan.record(emptyList(), "a", "files", 0)
        u = FrequentPlan.record(u, "b", "files", 0)
        assertEquals(listOf("b"), FrequentPlan.forget(u, "a").map { it.node })
    }
}
