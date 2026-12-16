package com.mydomain.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VirtualCursorTest {
    @Test fun nothingBeforeTheComputerSays() {
        val c = VirtualCursor()
        assertNull(c.shown(0))
        // Moves before then don't make one up.
        assertNull(c.moved(10f, 10f, 0).shown(0))
    }

    @Test fun movesShowAtOnceThenTheComputerWins() {
        val c = VirtualCursor().reported(5000, 5000, 1000, 500)
        assertEquals(0.5f to 0.5f, c.shown(0))
        // 100 of 1000 units across: a tenth of the screen, at once.
        val m = c.moved(100f, -50f, 1_000)
        val (x, y) = m.shown(1_000)!!
        assertEquals(0.6f, x, 0.0001f)
        assertEquals(0.4f, y, 0.0001f)
        // A report from just before the move doesn't pull it back...
        val r = m.reported(5000, 5000, 1000, 500)
        assertEquals(0.6f, r.shown(1_100)!!.first, 0.0001f)
        // ...but once the moves stop, what the computer says shows.
        assertEquals(0.5f, r.shown(1_000 + VirtualCursor.TRUST_LOCAL_MS)!!.first, 0.0001f)
    }

    @Test fun keptOnTheScreen() {
        val c = VirtualCursor().reported(9900, 100, 1000, 1000).moved(500f, -500f, 0)
        assertEquals(1f to 0f, c.shown(0))
    }

    @Test fun pointAndClickPutsItThere() {
        val c = VirtualCursor().reported(0, 0, 1000, 1000).placed(0.25f, 0.75f, 10)
        assertEquals(0.25f to 0.75f, c.shown(20))
    }
}
