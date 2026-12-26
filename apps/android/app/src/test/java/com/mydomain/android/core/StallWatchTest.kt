package com.mydomain.android.core

import com.mydomain.android.core.StallWatch.Step
import org.junit.Assert.assertEquals
import org.junit.Test

class StallWatchTest {
    private var t = 0L
    private val watch = StallWatch { t }

    /** Frames every 100 ms up to [until], none shown: each new step taken. */
    private fun stuck(until: Long): List<Pair<Long, Step>> {
        val steps = mutableListOf<Pair<Long, Step>>()
        while (t <= until) {
            val s = watch.arrived()
            if (s != Step.NONE && steps.lastOrNull()?.second != s) steps += t to s
            t += 100
        }
        return steps
    }

    @Test fun asksThenRebuildsThenGivesUp() {
        assertEquals(listOf(2_000L to Step.ASK, 6_000L to Step.REBUILD, 10_000L to Step.LOST), stuck(10_000))
    }

    @Test fun showingFramesNeverStalls() {
        repeat(200) {
            assertEquals(Step.NONE, watch.arrived())
            watch.reset()
            t += 100
        }
    }

    @Test fun aQuietSenderIsNoStall() {
        watch.arrived()
        t = 30_000
        assertEquals(Step.NONE, watch.arrived())
    }
}
