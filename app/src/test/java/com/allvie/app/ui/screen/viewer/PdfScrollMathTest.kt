package com.allvie.app.ui.screen.viewer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PdfScrollMathTest {
    @Test
    fun scrubberMapsFirstLastAndSinglePages() {
        assertEquals(0, pdfPageForProgress(-1f, 12))
        assertEquals(11, pdfPageForProgress(1f, 12))
        assertEquals(6, pdfPageForProgress(0.5f, 12))
        assertEquals(0, pdfPageForProgress(1f, 1))
        assertEquals(0, pdfPageForProgress(Float.NaN, 0))
    }

    @Test
    fun horizontalPanNeverExposesSpaceBeyondDocumentEdges() {
        assertEquals(0f, pdfClampedPan(90f, 320f, 1f), 0f)
        assertEquals(160f, pdfClampedPan(500f, 320f, 2f), 0f)
        assertEquals(-160f, pdfClampedPan(-500f, 320f, 2f), 0f)
    }

    @Test
    fun offCenterZoomKeepsTheSamePagePointUnderTheFingers() {
        val anchor = requireNotNull(pdfZoomAnchor(2, -120, -80f, 300f, 1f, 0f))
        assertEquals(2, anchor.pageIndex)
        assertEquals(80f, anchor.panX(-80f, 2f, 320f), 0f)
        assertEquals(540, anchor.scrollOffset(300f, 2f))
        assertEquals(-80f, anchor.pageX * 2f + anchor.panX(-80f, 2f, 320f), 0f)
        assertEquals(300f, anchor.pageY * 2f - anchor.scrollOffset(300f, 2f), 0f)
    }

    @Test
    fun movingPinchTracksItsMidpointWithoutReanchoringToStaleLayout() {
        val anchor = requireNotNull(pdfZoomAnchor(3, -200, 60f, 240f, 2f, -100f))
        assertEquals(-150f, anchor.panX(90f, 3f, 320f), 0f)
        assertEquals(390, anchor.scrollOffset(270f, 3f))
        assertEquals(90f, anchor.pageX * 3f + anchor.panX(90f, 3f, 320f), 0f)
        assertEquals(270f, anchor.pageY * 3f - anchor.scrollOffset(270f, 3f), 0f)
    }

    @Test
    fun zoomingOutRespectsPageEdgesAndRestoresMinimumZoomPan() {
        val anchor = requireNotNull(pdfZoomAnchor(0, 0, -140f, 250f, 2f, 140f))
        assertEquals(0f, anchor.panX(-140f, 1f, 320f), 0f)
        assertEquals(-125, anchor.scrollOffset(250f, 1f))
    }

    @Test
    fun anchorSupportsTopPaddingCoordinatesAndFixedPageGaps() {
        val anchor = requireNotNull(pdfZoomAnchor(1, 350, 0f, 450f, 1f, 0f))
        assertEquals(-250, anchor.scrollOffset(450f, 2f))
        assertEquals(350, -anchor.scrollOffset(450f, 1f))
    }

    @Test
    fun invalidAnchorInputIsIgnored() {
        assertNull(pdfZoomAnchor(0, 0, Float.NaN, 100f, 1f, 0f))
        assertNull(pdfZoomAnchor(0, 0, 0f, Float.POSITIVE_INFINITY, 1f, 0f))
        assertNull(pdfZoomAnchor(0, 0, 0f, 100f, Float.NaN, 0f))
        assertNull(pdfZoomAnchor(0, 0, 0f, 100f, 0f, 0f))
        assertNull(pdfZoomAnchor(0, 0, 0f, 100f, 1f, Float.NaN))
    }

    @Test
    fun renderWidthIsBucketedAndBounded() {
        assertEquals(640, pdfRenderWidth(620f, 1f))
        assertEquals(1440, pdfRenderWidth(1080f, 4f))
        assertEquals(320, pdfRenderWidth(0f, 1f))
    }
}
