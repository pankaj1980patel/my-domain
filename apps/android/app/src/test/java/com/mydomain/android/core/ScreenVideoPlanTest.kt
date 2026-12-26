package com.mydomain.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenVideoPlanTest {
    @Test
    fun aHardwareEncoderComesFirstAndSoftwareIsKeptAsAFallback() {
        val c = VideoEncoders::Candidate
        val soft = c("c2.android.avc.encoder", false, true, false)
        val hard = c("OMX.realtek.video.encoder", true, true, true)
        val small = c("tiny", true, false, false)
        assertEquals(listOf(hard.name, soft.name), VideoEncoders.order(listOf(soft, small, hard)))
        // Short of the rate, hardware still beats software.
        assertEquals("hw", VideoEncoders.order(listOf(soft.copy(rate = true), c("hw", true, true, false))).first())
        assertTrue(VideoEncoders.isSoftwareName("OMX.google.h264.encoder"))
        assertFalse(VideoEncoders.isSoftwareName("OMX.realtek.video.encoder"))
    }

    @Test
    fun aTvSharesItsScreenAtHalfHdAndThirtyFrames() {
        assertEquals(720, ScreenCaps.shortSide(tv = false, quality = "low"))
        assertEquals(540, ScreenCaps.shortSide(tv = true, quality = "low"))
        assertEquals(720, ScreenCaps.shortSide(tv = true, quality = "high"))
        assertEquals(60, ScreenCaps.fps(tv = false, asked = 60))
        assertEquals(30, ScreenCaps.fps(tv = true, asked = 60))
        assertEquals(15, ScreenCaps.fps(tv = true, asked = 15))
    }

    @Test
    fun keyFramesAreAskedForLessOftenWhileNoneComes() {
        var now = 0L
        val asks = KeyAsks { now }
        assertTrue(asks.due("a"))
        now = 499
        assertFalse(asks.due("a"))
        now = 500
        assertTrue(asks.due("a"))
        now = 1_000
        assertFalse(asks.due("a")) // two asked: a second apart now
        now = 1_500
        assertTrue(asks.due("a"))
        asks.answered("a")
        now = 2_000
        assertTrue(asks.due("a"))
    }
}
