package com.mydomain.android.core

import org.junit.Assert.assertEquals
import org.junit.Test

class PicZoomTest {
    private val w = 1000f
    private val h = 600f

    @Test
    fun theZoomPointStaysPut() {
        val z = PicZoom().zoomTo(2f, 300f, 200f, w, h)
        val (ux, uy) = z.toUnzoomed(300f, 200f)
        assertEquals(300f, ux, 0.01f)
        assertEquals(200f, uy, 0.01f)
    }

    @Test
    fun zoomingOutToOneFitsAgain() {
        val z = PicZoom().zoomTo(3f, 10f, 10f, w, h).zoomTo(0.5f, 500f, 300f, w, h)
        assertEquals(PicZoom(), z)
    }

    @Test
    fun movingStopsAtTheEdges() {
        val z = PicZoom().zoomTo(2f, 0f, 0f, w, h)
        val left = z.movedBy(500f, 500f, w, h)
        assertEquals(0f, left.x, 0.01f)
        assertEquals(0f, left.y, 0.01f)
        val right = z.movedBy(-5000f, -5000f, w, h)
        assertEquals(-1000f, right.x, 0.01f)
        assertEquals(-600f, right.y, 0.01f)
    }

    @Test
    fun zoomIsCapped() {
        assertEquals(PicZoom.MAX, PicZoom().zoomTo(50f, 0f, 0f, w, h).scale, 0f)
    }

    @Test
    fun aTapOnTheZoomedPictureMapsBack() {
        // Zoomed 2x round the middle: the box's top-left shows a quarter in.
        val z = PicZoom().zoomTo(2f, 500f, 300f, w, h)
        val (ux, uy) = z.toUnzoomed(0f, 0f)
        assertEquals(250f, ux, 0.01f)
        assertEquals(150f, uy, 0.01f)
    }
}
