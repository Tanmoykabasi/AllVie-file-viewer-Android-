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
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pinch
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.test.platform.app.InstrumentationRegistry
import com.allvie.app.ui.screen.viewer.DocxPageViewer
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

class DocxZoomPanTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val visible = mutableStateOf(true)
    private val currentPage = mutableIntStateOf(0)
    private val pageCount = mutableIntStateOf(3)
    private val orientation = mutableIntStateOf(Configuration.ORIENTATION_PORTRAIT)
    private val renders = CopyOnWriteArrayList<Int>()
    private val originalColors = CopyOnWriteArrayList<Boolean>()
    private lateinit var bitmap: Bitmap

    @Before
    fun setUp() {
        check(InstrumentationRegistry.getInstrumentation().targetContext.packageName == "com.allvie.app.qa")
        bitmap = Bitmap.createBitmap(48, 64, Bitmap.Config.ARGB_8888).apply {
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
                    orientation = this@DocxZoomPanTest.orientation.intValue
                }
                CompositionLocalProvider(LocalConfiguration provides configuration) {
                    DocxPageViewer(
                        pageCount = pageCount.intValue,
                        currentPage = currentPage.intValue,
                        renderPageBitmap = { page, width, height, dark ->
                            assertEquals(1440, width)
                            assertEquals(1864, height)
                            originalColors.add(!dark)
                            renders.add(page)
                            bitmap
                        },
                        preloadPages = { _, _, width, height, dark ->
                            assertEquals(1440, width)
                            assertEquals(1864, height)
                            originalColors.add(!dark)
                        },
                        onPageChange = { currentPage.intValue = it },
                        onClose = {}
                    )
                }
            }
        }
        waitForPages()
    }

    @After
    fun tearDown() {
        compose.runOnIdle { visible.value = false }
        compose.waitForIdle()
        if (::bitmap.isInitialized && !bitmap.isRecycled) bitmap.recycle()
        assertTrue("Rendering and preload must keep original document colors", originalColors.all { it })
    }

    @Test
    fun horizontalAndDiagonalDragsPanWithoutResetOrNavigation() {
        pinchOut()
        val beforeZoom = zoom()
        val beforeRenders = renders.size
        for (movement in listOf(Offset(120f, 0f), Offset(-120f, 0f), Offset(100f, -80f), Offset(-100f, 80f))) {
            assertPixelsMove(movement)
            assertEquals(beforeZoom, zoom(), 0.001f)
            assertEquals(0, currentPage.intValue)
        }
        assertEquals(beforeRenders, renders.size)
    }

    @Test
    fun verticalDragKeepsZoomAndMovesPagePixels() {
        pinchOut()
        val beforeZoom = zoom()
        assertPixelsMove(Offset(0f, -120f))
        assertPixelsMove(Offset(0f, 120f))
        assertEquals(beforeZoom, zoom(), 0.001f)
        assertEquals(0, currentPage.intValue)
    }

    @Test
    fun viewportMarginCanPanAZoomedPage() {
        pinchOut(factor = 1.2f)
        val beforeZoom = zoom()
        val before = pageNode().captureToImage().toPixelMap()
        pageNode().performTouchInput {
            val start = Offset(center.x, height * 0.08f)
            swipe(start, start + Offset(120f, 0f), durationMillis = 400)
        }
        compose.waitForIdle()
        assertEquals(beforeZoom, zoom(), 0.001f)
        assertEquals(0, currentPage.intValue)
        assertChangedPixels(before, pageNode().captureToImage().toPixelMap())
    }

    @Test
    fun zoomingBackToOneRestoresPageSwipes() {
        pinchOut()
        pinchIn()
        assertEquals(1f, zoom(), 0f)
        pageNode().performTouchInput { swipeLeft(durationMillis = 400) }
        waitForPages()
        assertEquals(1, currentPage.intValue)
        assertEquals(1f, zoom(), 0f)
        pageNode().performTouchInput { swipeRight(durationMillis = 400) }
        waitForPages()
        assertEquals(0, currentPage.intValue)
    }

    @Test
    fun orientationAndActualPageChangeStillResetZoom() {
        pinchOut()
        compose.runOnIdle { orientation.intValue = Configuration.ORIENTATION_LANDSCAPE }
        assertEquals(1f, zoom(), 0f)
        pinchOut()
        compose.runOnIdle { currentPage.intValue = 1 }
        waitForPages()
        assertEquals(1f, zoom(), 0f)
        pageNode().performTouchInput { swipeLeft(durationMillis = 400) }
        waitForPages()
        assertEquals(2, currentPage.intValue)
    }

    @Test
    fun shrinkingPageCountWhileZoomedClampsAndRestoresNavigation() {
        compose.runOnIdle { currentPage.intValue = 2 }
        waitForPages()
        pinchOut()
        compose.runOnIdle { pageCount.intValue = 1 }
        waitForPages()
        assertEquals(0, currentPage.intValue)
        assertEquals(1f, zoom(), 0f)
        compose.runOnIdle { pageCount.intValue = 2 }
        pageNode().performTouchInput { swipeLeft(durationMillis = 400) }
        waitForPages()
        assertEquals(1, currentPage.intValue)
        assertEquals(1f, zoom(), 0f)
    }

    private fun pageNode() = compose.onNodeWithTag("docx-zoom-page-${currentPage.intValue}")

    private fun zoom(): Float = pageNode().fetchSemanticsNode().config[SemanticsProperties.StateDescription]
        .removePrefix("Zoom ").toFloat()

    private fun waitForPages() {
        compose.waitUntil(timeoutMillis = 10_000) {
            renders.contains(currentPage.intValue) && compose.onAllNodes(
                SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)
            ).fetchSemanticsNodes().isEmpty()
        }
        compose.waitForIdle()
    }

    private fun pinchOut(factor: Float = 3f) {
        pageNode().performTouchInput {
            val radius = width * if (factor < 1.5f) 0.2f else 0.04f
            pinch(
                start0 = center - Offset(radius, 0f), start1 = center + Offset(radius, 0f),
                end0 = center - Offset(radius * factor, 0f), end1 = center + Offset(radius * factor, 0f),
                durationMillis = if (factor < 1.5f) 160 else 600
            )
        }
        compose.waitForIdle()
        assertTrue("Fixture must be zoomed before dragging", zoom() > 1.01f)
    }

    private fun pinchIn() {
        pageNode().performTouchInput {
            val radius = width * 0.3f
            pinch(
                start0 = center - Offset(radius, 0f), start1 = center + Offset(radius, 0f),
                end0 = center - Offset(radius * 0.1f, 0f), end1 = center + Offset(radius * 0.1f, 0f),
                durationMillis = 600
            )
        }
        compose.waitForIdle()
    }

    private fun assertPixelsMove(movement: Offset) {
        val before = pageNode().captureToImage().toPixelMap()
        pageNode().performTouchInput { swipe(center, center + movement, durationMillis = 400) }
        compose.waitForIdle()
        assertChangedPixels(before, pageNode().captureToImage().toPixelMap())
    }

    private fun assertChangedPixels(before: PixelMap, after: PixelMap) {
        var changes = 0
        for (y in 2 until minOf(before.height, after.height) - 2 step 8) {
            for (x in 2 until minOf(before.width, after.width) - 2 step 8) {
                if (before[x, y] != after[x, y]) changes++
            }
        }
        assertTrue("Dragging must move rendered page pixels", changes > 20)
    }
}
