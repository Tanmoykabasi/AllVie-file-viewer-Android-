package com.allvie.app.ui.screen.viewer

import org.junit.Assert.assertEquals
import org.junit.Test

class OfficePageZoomTest {
    @Test
    fun zoomIsBoundedAndResetClearsPan() {
        val zoomed = OfficePageZoom().transform(10f, 10000f, -10000f, 200, 400)
        assertEquals(OfficePageZoom(5f, 400f, -800f), zoomed)
        assertEquals(OfficePageZoom(), zoomed.transform(0.1f, 12f, 20f, 200, 400))
    }

    @Test
    fun invalidGestureLeavesTransformUnchanged() {
        val state = OfficePageZoom(2f, 10f, 20f)
        assertEquals(state, state.transform(Float.NaN, 0f, 0f, 200, 400))
        assertEquals(state, state.transform(2f, Float.POSITIVE_INFINITY, 0f, 200, 400))
    }

    @Test
    fun resizingClampsPan() {
        assertEquals(OfficePageZoom(2f, 50f, -100f), OfficePageZoom(2f, 200f, -400f).clamp(100, 200))
    }

    @Test
    fun allNonFiniteGestureComponentsAreRejected() {
        val state = OfficePageZoom(2f, 10f, 20f)
        for (invalid in listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)) {
            assertEquals(state, state.transform(invalid, 0f, 0f, 200, 400))
            assertEquals(state, state.transform(1f, invalid, 0f, 200, 400))
            assertEquals(state, state.transform(1f, 0f, invalid, 200, 400))
        }
    }

    @Test
    fun nearMinimumZoomResetsPan() {
        val state = OfficePageZoom(2f, 10f, 20f)
        assertEquals(OfficePageZoom(), state.transform(0.505f, 12f, 20f, 200, 400))
    }

    @Test
    fun panAccumulatesWithinViewportBounds() {
        val state = OfficePageZoom(2f, 10f, 20f)
        assertEquals(OfficePageZoom(2f, 25f, -10f), state.transform(1f, 15f, -30f, 200, 400))
    }

    @Test
    fun emptyOrNegativeViewportClearsPan() {
        val state = OfficePageZoom(2f, 200f, -400f)
        for ((width, height) in listOf(0 to 0, -100 to -200)) {
            val clamped = state.clamp(width, height)
            assertEquals(2f, clamped.zoom, 0f)
            assertEquals(0f, clamped.panX, 0f)
            assertEquals(0f, clamped.panY, 0f)
        }
    }
}
