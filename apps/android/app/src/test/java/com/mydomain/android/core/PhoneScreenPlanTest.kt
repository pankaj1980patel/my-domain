package com.mydomain.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneScreenPlanTest {
    @Test
    fun aTallPictureInAWideBoxHasBarsAtTheSides() {
        // 720x1560 picture in a 2000x1000 box: scaled to 1000 high, 461.5 wide.
        val r = PhoneScreenPlan.fitRect(2000f, 1000f, 720, 1560)!!
        assertEquals(1000f, r.height, 0.01f)
        assertEquals(461.53f, r.width, 0.1f)
        assertEquals((2000f - r.width) / 2f, r.left, 0.01f)
        assertEquals(0f, r.top, 0.01f)
    }

    @Test
    fun theCentreIsHalfAndHalf() {
        assertEquals(5000 to 5000, PhoneScreenPlan.spot(1000f, 500f, 2000f, 1000f, 720, 1560))
    }

    @Test
    fun theCornersOfThePictureAreTheEdges() {
        val r = PhoneScreenPlan.fitRect(2000f, 1000f, 720, 1560)!!
        assertEquals(0 to 0, PhoneScreenPlan.spot(r.left, r.top, 2000f, 1000f, 720, 1560))
        assertEquals(10_000 to 10_000, PhoneScreenPlan.spot(r.left + r.width, r.top + r.height, 2000f, 1000f, 720, 1560))
    }

    @Test
    fun theBarsAreNotThePicture() {
        assertNull(PhoneScreenPlan.spot(10f, 500f, 2000f, 1000f, 720, 1560))
        // A swipe that ended on the bar ends at the picture's edge.
        assertEquals(0 to 5000, PhoneScreenPlan.spot(10f, 500f, 2000f, 1000f, 720, 1560, clamp = true))
    }

    @Test
    fun aLandscapePictureOnAPortraitBoxHasBarsAboveAndBelow() {
        // 1280x720 (a turned phone) in a 400x800 box: 400x225 centred.
        val r = PhoneScreenPlan.fitRect(400f, 800f, 1280, 720)!!
        assertEquals(400f, r.width, 0.01f)
        assertEquals(225f, r.height, 0.01f)
        assertEquals(287.5f, r.top, 0.01f)
        assertNull(PhoneScreenPlan.spot(200f, 100f, 400f, 800f, 1280, 720))
        assertNotNull(PhoneScreenPlan.spot(200f, 400f, 400f, 800f, 1280, 720))
    }

    @Test
    fun emptySizesGiveNothing() {
        assertNull(PhoneScreenPlan.fitRect(0f, 100f, 10, 10))
        assertNull(PhoneScreenPlan.spot(1f, 1f, 100f, 100f, 0, 10))
    }

    /** What the phone does with it ends at its own pixels: the picture of a
     *  1080x2400 phone (720x1600) in a viewer of another shape. */
    @Test
    fun aTouchEndsOnTheSamePixelOfThePhone() {
        val (x, y) = PhoneScreenPlan.spot(1000f, 250f, 2000f, 1000f, 720, 1600)!!
        val px = ScreenTouch.toScreen(x, y, 720, 1600, 1080, 2400)!!
        // 250 of 1000 high = a quarter down: 600 px of 2400; the middle across: 540.
        assertEquals(540f, px.first, 1f)
        assertEquals(600f, px.second, 1f)
    }

    @Test
    fun controlNeedsTheHelperAndTheOwnersSay() {
        assertEquals(PhoneScreenPlan.Control.UNKNOWN, PhoneScreenPlan.control(false, true, true, true))
        assertEquals(PhoneScreenPlan.Control.UNKNOWN, PhoneScreenPlan.control(true, false, true, true))
        assertEquals(PhoneScreenPlan.Control.NEEDS_HELPER, PhoneScreenPlan.control(true, true, false, true))
        assertEquals(PhoneScreenPlan.Control.NOT_ALLOWED, PhoneScreenPlan.control(true, true, true, false))
        assertEquals(PhoneScreenPlan.Control.OK, PhoneScreenPlan.control(true, true, true, true))
    }

    @Test
    fun stalledOnlyAfterAFirstPicture() {
        assertFalse(PhoneScreenPlan.stalled(0, 100_000))
        assertFalse(PhoneScreenPlan.stalled(1_000, 1_000 + PhoneScreenPlan.STALE_MS))
        assertTrue(PhoneScreenPlan.stalled(1_000, 1_001 + PhoneScreenPlan.STALE_MS))
    }
}
