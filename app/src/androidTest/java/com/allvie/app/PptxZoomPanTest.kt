package com.allvie.app

import android.content.res.Configuration
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pinch
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.test.platform.app.InstrumentationRegistry
import com.allvie.app.ui.screen.viewer.PresentationSlideViewer
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

class PptxZoomPanTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val visible = mutableStateOf(true)
    private val currentSlide = mutableIntStateOf(0)
    private val orientation = mutableIntStateOf(Configuration.ORIENTATION_PORTRAIT)
    private val renders = CopyOnWriteArrayList<Int>()
    private lateinit var bitmap: Bitmap

    @Before
    fun setUp() {
        check(InstrumentationRegistry.getInstrumentation().targetContext.packageName == "com.allvie.app.qa")
        bitmap = Bitmap.createBitmap(48, 27, Bitmap.Config.ARGB_8888).apply {
            for (y in 0 until height) for (x in 0 until width) {
                setPixel(x, y, when {
                    y < height / 2 && x < width / 2 -> android.graphics.Color.WHITE
                    y < height / 2 -> android.graphics.Color.RED
                    x < width / 2 -> android.graphics.Color.GREEN
                    else -> android.graphics.Color.BLUE
                })
            }
        }
        compose.setContent {
            if (visible.value) MaterialTheme(colorScheme = darkColorScheme()) {
                val configuration = Configuration(LocalConfiguration.current).apply {
                    orientation = this@PptxZoomPanTest.orientation.intValue
                }
                CompositionLocalProvider(LocalConfiguration provides configuration) {
                    PresentationSlideViewer(
                        slideCount = 3,
                        currentSlide = currentSlide.intValue,
                        renderSlideBitmap = { page, _, _ -> renders.add(page); bitmap },
                        preloadSlides = { _, _ -> },
                        onSlideChange = { currentSlide.intValue = it },
                        onClose = {}
                    )
                }
            }
        }
        waitForSlides()
    }

    @After
    fun tearDown() {
        compose.runOnIdle { visible.value = false }
        compose.waitForIdle()
        if (::bitmap.isInitialized && !bitmap.isRecycled) bitmap.recycle()
    }

    @Test
    fun horizontalDragsPanWithoutResetOrSlideNavigation() {
        pinchOut()
        val beforeZoom = zoom()
        val beforeRenders = renders.size
        assertPixelsMove(Offset(120f, 0f))
        assertEquals(beforeZoom, zoom(), 0.001f)
        assertEquals(0, currentSlide.intValue)
        drag(Offset(-120f, 0f))
        assertEquals(beforeZoom, zoom(), 0.001f)
        assertEquals(0, currentSlide.intValue)
        assertEquals(beforeRenders, renders.size)
    }

    @Test
    fun verticalDragsKeepZoomAndMoveTheSlidePixels() {
        pinchOut()
        val beforeZoom = zoom()
        assertPixelsMove(Offset(0f, -120f))
        drag(Offset(0f, 120f))
        assertEquals(beforeZoom, zoom(), 0.001f)
        assertEquals(0, currentSlide.intValue)
    }

    @Test
    fun diagonalDragsInEveryDirectionKeepZoom() {
        pinchOut()
        val beforeZoom = zoom()
        for (movement in listOf(Offset(100f, -80f), Offset(-100f, 80f), Offset(-100f, -80f), Offset(100f, 80f))) {
            drag(movement)
            assertEquals("Dragging $movement must not reset zoom", beforeZoom, zoom(), 0.001f)
            assertEquals(0, currentSlide.intValue)
        }
    }

    @Test
    fun draggingTheViewportOutsideTheFittedSlideStillPans() {
        pinchOut(factor = 2f)
        val beforeZoom = zoom()
        val before = slideNode().captureToImage().toPixelMap()
        slideNode().performTouchInput {
            val start = Offset(center.x, height * 0.08f)
            swipe(start, start + Offset(120f, 0f), durationMillis = 400)
        }
        compose.waitForIdle()
        assertEquals(beforeZoom, zoom(), 0.001f)
        assertEquals(0, currentSlide.intValue)
        assertChangedPixels(before, slideNode().captureToImage().toPixelMap())
    }

    @Test
    fun zoomingBackToOneRestoresNormalSwipeNavigation() {
        pinchOut()
        pinchIn()
        assertEquals(1f, zoom(), 0f)
        slideNode().performTouchInput { swipeLeft(durationMillis = 400) }
        waitForSlides()
        assertEquals(1, currentSlide.intValue)
        assertEquals(1f, zoom(), 0f)
        slideNode().performTouchInput { swipeRight(durationMillis = 400) }
        waitForSlides()
        assertEquals(0, currentSlide.intValue)
        assertEquals(1f, zoom(), 0f)
    }

    @Test
    fun orientationAndActualPageChangeStillResetZoom() {
        pinchOut()
        compose.runOnIdle { orientation.intValue = Configuration.ORIENTATION_LANDSCAPE }
        assertEquals(1f, zoom(), 0f)
        pinchOut()
        compose.runOnIdle { currentSlide.intValue = 1 }
        waitForSlides()
        assertEquals(1f, zoom(), 0f)
        slideNode().performTouchInput { swipeLeft(durationMillis = 400) }
        waitForSlides()
        assertEquals(2, currentSlide.intValue)
    }

    @Test
    fun repeatedPanDirectionsAtMaximumZoomDoNotReset() {
        repeat(4) { pinchOut() }
        assertEquals(5f, zoom(), 0f)
        val beforeRenders = renders.size
        for (movement in listOf(Offset(160f, 0f), Offset(0f, -160f), Offset(-160f, 0f), Offset(0f, 160f))) {
            drag(movement)
            assertEquals(5f, zoom(), 0f)
            assertEquals(0, currentSlide.intValue)
        }
        assertEquals(beforeRenders, renders.size)
    }

    private fun slideNode(): SemanticsNodeInteraction = compose.onNodeWithTag("pptx-zoom-slide-${currentSlide.intValue}")

    private fun zoom(): Float = slideNode().fetchSemanticsNode().config[SemanticsProperties.StateDescription]
        .removePrefix("Zoom ").toFloat()

    private fun waitForSlides() {
        compose.waitUntil(timeoutMillis = 10_000) {
            renders.contains(currentSlide.intValue) && compose.onAllNodes(
                SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)
            ).fetchSemanticsNodes().isEmpty()
        }
        compose.waitForIdle()
    }

    private fun pinchOut(factor: Float = 3f) {
        slideNode().performTouchInput {
            val radius = width * 0.04f
            pinch(
                start0 = center - Offset(radius, 0f), start1 = center + Offset(radius, 0f),
                end0 = center - Offset(radius * factor, 0f), end1 = center + Offset(radius * factor, 0f),
                durationMillis = 600
            )
        }
        compose.waitForIdle()
        assertTrue("Fixture must be zoomed before dragging", zoom() > 1.01f)
    }

    private fun pinchIn() {
        slideNode().performTouchInput {
            val radius = width * 0.3f
            pinch(
                start0 = center - Offset(radius, 0f), start1 = center + Offset(radius, 0f),
                end0 = center - Offset(radius * 0.1f, 0f), end1 = center + Offset(radius * 0.1f, 0f),
                durationMillis = 600
            )
        }
        compose.waitForIdle()
    }

    private fun drag(movement: Offset) {
        slideNode().performTouchInput { swipe(center, center + movement, durationMillis = 400) }
        compose.waitForIdle()
    }

    private fun assertPixelsMove(movement: Offset) {
        val before = slideNode().captureToImage().toPixelMap()
        drag(movement)
        assertChangedPixels(before, slideNode().captureToImage().toPixelMap())
    }

    private fun assertChangedPixels(before: androidx.compose.ui.graphics.PixelMap, after: androidx.compose.ui.graphics.PixelMap) {
        var changes = 0
        for (y in 2 until minOf(before.height, after.height) - 2 step 8) {
            for (x in 2 until minOf(before.width, after.width) - 2 step 8) {
                if (before[x, y] != after[x, y]) changes++
            }
        }
        assertTrue("Dragging must move the rendered slide, not just retain zoom semantics", changes > 20)
    }
}
