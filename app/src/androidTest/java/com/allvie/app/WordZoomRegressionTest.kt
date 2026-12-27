package com.allvie.app

import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pinch
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.test.swipeUp
import androidx.test.platform.app.InstrumentationRegistry
import com.allvie.app.ui.screen.viewer.DocxPageViewer
import com.allvie.app.ui.screen.viewer.DocxPreview
import com.allvie.app.ui.screen.viewer.PresentationSlideViewer
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** In-memory UI fixtures only: no production files, preferences, renderer caches or window policy. */
@OptIn(ExperimentalComposeUiApi::class)
class WordZoomRegressionTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val contentVisible = mutableStateOf(true)
    private val bitmaps = mutableListOf<Bitmap>()
    private val pageCount = mutableIntStateOf(8)
    private val currentPage = mutableIntStateOf(0)
    private val viewerVisible = mutableStateOf(false)
    private val orientation = mutableIntStateOf(Configuration.ORIENTATION_PORTRAIT)
    private val renders = CopyOnWriteArrayList<RenderRequest>()
    private val preloads = CopyOnWriteArrayList<PreloadRequest>()
    private val openedPages = CopyOnWriteArrayList<Int>()
    private val changedPages = CopyOnWriteArrayList<Int>()
    private val scrollDeltas = CopyOnWriteArrayList<Int>()
    private var closes = 0

    @Before
    fun requireQaPackage() {
        assertEquals("com.allvie.app.qa", InstrumentationRegistry.getInstrumentation().targetContext.packageName)
    }

    @After
    fun disposeBeforeRecyclingOwnedFixtures() {
        compose.runOnIdle { contentVisible.value = false }
        compose.waitForIdle()
        bitmaps.forEach { if (!it.isRecycled) it.recycle() }
    }

    @Test
    fun tappingScrolledPageOpensThatPageAndHorizontalSwipeNavigates() {
        showPreview()
        scrollListToPageWithOffset(3)
        val originalPosition = listPosition()
        listPage(3).performClick()
        viewerPage(3).assertIsDisplayed()
        compose.onNodeWithText("Page 4 / 8").assertIsDisplayed()
        assertEquals(listOf(3), openedPages.toList())
        assertEquals(originalPosition, listPosition()) // The real list is still composed underneath.
        compose.onNodeWithTag("docx-page-list").assert(
            SemanticsMatcher.keyIsDefined(SemanticsProperties.InvisibleToUser)
        )

        viewerZoom(3).performTouchInput { swipeLeft(durationMillis = 400) }
        viewerPage(4).assertIsDisplayed()
        compose.onNodeWithText("Page 5 / 8").assertIsDisplayed()
        assertEquals(4, currentPage.intValue)
        assertTrue(changedPages.contains(4))
        assertTrue(preloads.any { it.page == 4 && it.count == 8 })
        assertOriginalRenderSettings()
    }

    @Test
    fun closeRestoresExactListIndexAndPixelOffsetAfterPagerNavigation() {
        showPreview()
        scrollListToPageWithOffset(3)
        val before = listPosition()
        listPage(3).performClick()
        viewerPage(3).assertIsDisplayed()
        viewerZoom(3).performTouchInput { swipeLeft(durationMillis = 400) }
        viewerPage(4).assertIsDisplayed()
        pinchOut(viewerZoom(4))
        assertTrue(zoom(viewerZoom(4)) > 1.01f)
        compose.onNodeWithContentDescription("Close page viewer").performClick()
        compose.onNodeWithTag("docx-page-viewer").assertDoesNotExist()
        assertEquals(before, listPosition())
        listPage(3).assertIsDisplayed()
        assertEquals(1, closes)
        assertFalse(viewerVisible.value)
    }

    @Test
    fun systemBackClosesOverlayWithoutLeavingHostAndPreservesListOffset() {
        showPreview()
        scrollListToPageWithOffset(2)
        val before = listPosition()
        listPage(2).performClick()
        viewerPage(2).assertIsDisplayed()
        pinchOut(viewerZoom(2))
        assertTrue(zoom(viewerZoom(2)) > 1.01f)
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithTag("docx-page-viewer").assertDoesNotExist()
        listPage(2).assertIsDisplayed()
        assertEquals(before, listPosition())
        assertEquals(1, closes)
        assertFalse("Back must not finish the host", compose.activity.isFinishing)
    }

    @Test
    fun invalidCountsNeverOpenOrRequestPages() {
        pageCount.intValue = 0
        currentPage.intValue = Int.MAX_VALUE
        viewerVisible.value = true
        showPreview()
        compose.onNodeWithText("Document preview unavailable").assertIsDisplayed()
        compose.onNodeWithContentDescription("Close page viewer").assertDoesNotExist()
        compose.runOnIdle { pageCount.intValue = -3 }
        compose.onNodeWithText("Document preview unavailable").assertIsDisplayed()
        assertTrue(renders.isEmpty())
        assertTrue(preloads.isEmpty())
        assertTrue(openedPages.isEmpty())
        assertTrue(changedPages.isEmpty())
    }

    @Test
    fun directViewerAlsoGuardsEmptyCountBeforeClamping() {
        showDirectViewer(count = 0, selected = Int.MIN_VALUE)
        compose.onNodeWithTag("docx-page-viewer").assertDoesNotExist()
        assertTrue(renders.isEmpty())
        assertTrue(preloads.isEmpty())
    }

    @Test
    fun outOfRangeSelectionAndCountShrinkStayWithinBounds() {
        pageCount.intValue = 4
        currentPage.intValue = Int.MAX_VALUE
        viewerVisible.value = true
        showPreview()
        viewerPage(3).assertIsDisplayed()
        compose.onNodeWithText("Page 4 / 4").assertIsDisplayed()
        assertEquals(3, currentPage.intValue)
        compose.runOnIdle { pageCount.intValue = 2 }
        viewerPage(1).assertIsDisplayed()
        compose.onNodeWithText("Page 2 / 2").assertIsDisplayed()
        assertEquals(1, currentPage.intValue)
        compose.runOnIdle { currentPage.intValue = Int.MIN_VALUE }
        viewerPage(0).assertIsDisplayed()
        compose.onNodeWithText("Page 1 / 2").assertIsDisplayed()
        assertEquals(0, currentPage.intValue)
        assertTrue(preloads.all { it.page in 0 until it.count })
        assertTrue(renders.all { it.page >= 0 })
    }

    @Test
    fun pinchClampsAtFiveAndOneWithoutRerendering() {
        showDirectViewer()
        viewerPage(0).assertIsDisplayed()
        val renderCount = renders.size
        repeat(6) { pinchOut(viewerZoom(0)) }
        assertZoom(viewerZoom(0), 5f)
        repeat(8) { pinchIn(viewerZoom(0)) }
        assertZoom(viewerZoom(0), 1f)
        assertEquals("Gestures must only transform the loaded bitmap", renderCount, renders.size)
        assertOriginalRenderSettings()
    }

    @Test
    fun zoomedDragsPanAndNavigationResumesAfterZoomingOut() {
        showDirectViewer(count = 3)
        viewerPage(0).assertIsDisplayed()
        waitForLoadedViewerPages()
        pinchOut(viewerZoom(0))
        assertTrue(zoom(viewerZoom(0)) > 1.01f)
        val renderCount = renders.size
        val beforePan = viewerPage(0).captureToImage().toPixelMap()
        viewerZoom(0).performTouchInput {
            swipe(center, Offset(center.x, center.y - height * 0.22f), durationMillis = 400)
        }
        val afterPan = viewerPage(0).captureToImage().toPixelMap()
        var changedPixels = 0
        // A pan moves the fixture's color boundaries, not just its zoom semantics.
        for (y in 2 until minOf(beforePan.height, afterPan.height) - 2 step 8) {
            for (x in 2 until minOf(beforePan.width, afterPan.width) - 2 step 8) {
                if (beforePan[x, y] != afterPan[x, y]) changedPixels++
            }
        }
        assertTrue("Vertical drag must move rendered page pixels", changedPixels > 10)
        assertEquals("Vertical zoomed drag must not navigate", 0, currentPage.intValue)
        assertTrue(zoom(viewerZoom(0)) > 1.01f)
        assertEquals(renderCount, renders.size)
        val beforeHorizontalZoom = zoom(viewerZoom(0))
        viewerZoom(0).performTouchInput { swipeLeft(durationMillis = 400) }
        viewerPage(0).assertIsDisplayed()
        assertEquals("Zoomed horizontal drag must pan, not navigate", 0, currentPage.intValue)
        assertEquals(beforeHorizontalZoom, zoom(viewerZoom(0)), 0.001f)
        assertEquals(renderCount, renders.size)
        pinchIn(viewerZoom(0))
        assertZoom(viewerZoom(0), 1f)
        viewerZoom(0).performTouchInput { swipeLeft(durationMillis = 400) }
        viewerPage(1).assertIsDisplayed()
        assertZoom(viewerZoom(1), 1f)
        assertFixtureColors(viewerPage(1))
        viewerZoom(1).performTouchInput { swipeRight(durationMillis = 400) }
        viewerPage(0).assertIsDisplayed()
        assertZoom(viewerZoom(0), 1f)
        assertFixtureColors(viewerPage(0))
    }

    @Test
    fun partialHorizontalDragKeepsZoomOnTheSamePage() {
        showDirectViewer(count = 2)
        viewerPage(0).assertIsDisplayed()
        waitForLoadedViewerPages()
        pinchOut(viewerZoom(0))
        assertTrue(zoom(viewerZoom(0)) > 1.01f)
        val renderCount = renders.size
        val beforeZoom = zoom(viewerZoom(0))
        viewerZoom(0).performTouchInput {
            swipe(center, Offset(center.x - width * 0.12f, center.y), durationMillis = 1_000)
        }
        viewerPage(0).assertIsDisplayed()
        assertEquals("Short zoomed horizontal drag must stay on the same page", 0, currentPage.intValue)
        assertEquals(beforeZoom, zoom(viewerZoom(0)), 0.001f)
        assertEquals(renderCount, renders.size)
    }

    @Test
    fun orientationChangeResetsLoadedPageWithoutRerendering() {
        showDirectViewer()
        viewerPage(0).assertIsDisplayed()
        pinchOut(viewerZoom(0))
        assertTrue(zoom(viewerZoom(0)) > 1.01f)
        val renderCount = renders.size
        compose.runOnIdle { orientation.intValue = Configuration.ORIENTATION_LANDSCAPE }
        assertZoom(viewerZoom(0), 1f)
        assertEquals(renderCount, renders.size)
        assertEquals(0, currentPage.intValue)
        assertTrue(preloads.size >= 2)
    }

    @Test
    fun closingAndReopeningResetsZoomButDoesNotRerenderRetainedList() {
        pageCount.intValue = 1
        showPreview()
        listPage(0).assertIsDisplayed()
        val listRenderCount = renders.size
        listPage(0).performClick()
        viewerPage(0).assertIsDisplayed()
        val openedRenderCount = renders.size
        assertEquals(listRenderCount + 1, openedRenderCount)
        pinchOut(viewerZoom(0))
        assertTrue(zoom(viewerZoom(0)) > 1.01f)
        compose.onNodeWithContentDescription("Close page viewer").performClick()
        listPage(0).assertIsDisplayed()
        assertEquals(openedRenderCount, renders.size)
        listPage(0).performClick()
        viewerPage(0).assertIsDisplayed()
        assertZoom(viewerZoom(0), 1f)
        assertEquals(openedRenderCount + 1, renders.size)
    }

    @Test
    fun darkThemeListAndFullScreenKeepActualOriginalBitmapColors() {
        pageCount.intValue = 1
        showPreview()
        listPage(0).assertIsDisplayed()
        assertFixtureColors(listPage(0))
        listPage(0).performClick()
        viewerPage(0).assertIsDisplayed()
        assertFixtureColors(viewerPage(0))
        assertOriginalRenderSettings()
    }

    @Test
    fun indicatorTimesOutAndPageTapRevealsItAgain() {
        showDirectViewer()
        viewerPage(0).assertIsDisplayed()
        compose.onNodeWithText("Page 1 / 1").assertIsDisplayed()
        compose.mainClock.autoAdvance = false
        try {
            compose.mainClock.advanceTimeBy(3_300)
            compose.onNodeWithText("Page 1 / 1").assertDoesNotExist()
            viewerPage(0).performTouchInput { click(center) }
            compose.mainClock.advanceTimeBy(200)
            compose.onNodeWithText("Page 1 / 1").assertIsDisplayed()
            compose.onNodeWithContentDescription("Close page viewer").assertIsDisplayed()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun loadingThenNullShowsScopedPageFailure() {
        val pending = CompletableDeferred<Bitmap?>()
        showDirectViewer(render = { _, _, _, _ -> pending.await() })
        compose.onNode(
            SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo) and
                hasAnyAncestor(hasTestTag("docx-page-viewer"))
        ).assertIsDisplayed()
        compose.runOnIdle { pending.complete(null) }
        compose.onNodeWithText("Unable to render page 1").assertIsDisplayed()
        compose.onNodeWithContentDescription("Document page 1 of 1", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithContentDescription("Close page viewer").assertIsDisplayed()
    }

    @Test
    fun recycledBitmapIsNotDrawnAndShowsPageFailure() {
        val recycled = coloredBitmap().apply { recycle() }
        showDirectViewer(render = { _, _, _, _ -> recycled })
        compose.onNodeWithText("Unable to render page 1").assertIsDisplayed()
        compose.onNodeWithContentDescription("Document page 1 of 1", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithContentDescription("Close page viewer").assertIsDisplayed()
    }

    @Test
    fun pptxSharedComponentKeepsDimensionsPinchNavigationAndRenderCount() {
        val bitmap = coloredBitmap(width = 48, height = 27)
        val slideRenders = CopyOnWriteArrayList<Triple<Int, Int, Int>>()
        val slidePreloads = CopyOnWriteArrayList<Pair<Int, Int>>()
        compose.setContent {
            if (contentVisible.value) {
                MaterialTheme(colorScheme = darkColorScheme()) {
                    val configuration = Configuration(LocalConfiguration.current).apply {
                        orientation = this@WordZoomRegressionTest.orientation.intValue
                    }
                    CompositionLocalProvider(LocalConfiguration provides configuration) {
                        PresentationSlideViewer(
                            slideCount = 3,
                            currentSlide = currentPage.intValue,
                            renderSlideBitmap = { page, width, height ->
                                slideRenders.add(Triple(page, width, height))
                                bitmap
                            },
                            preloadSlides = { page, count -> slidePreloads.add(page to count) },
                            onSlideChange = { currentPage.intValue = it },
                            onClose = { closes++ }
                        )
                    }
                }
            }
        }
        compose.waitUntil(timeoutMillis = 5_000) {
            slideRenders.isNotEmpty() && compose.onAllNodes(
                SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)
            ).fetchSemanticsNodes().isEmpty()
        }
        val first = compose.onNodeWithTag("pptx-zoom-slide-0")
        compose.onNodeWithText("Slide 1 / 3").assertIsDisplayed()
        assertZoom(first, 1f)
        compose.waitForIdle()
        val beforePinch = slideRenders.size
        pinchOut(first)
        assertTrue(zoom(first) > 1.01f)
        first.performTouchInput { swipeUp(durationMillis = 400) }
        assertEquals(0, currentPage.intValue)
        assertEquals(beforePinch, slideRenders.size)
        compose.runOnIdle { orientation.intValue = Configuration.ORIENTATION_LANDSCAPE }
        assertZoom(first, 1f)
        assertEquals(beforePinch, slideRenders.size)
        first.performTouchInput { swipeLeft(durationMillis = 400) }
        compose.onNodeWithText("Slide 2 / 3").assertIsDisplayed()
        assertZoom(compose.onNodeWithTag("pptx-zoom-slide-1"), 1f)
        assertEquals(1, currentPage.intValue)
        assertTrue(slidePreloads.contains(1 to 3))
        assertTrue(slideRenders.all { it.second == 1920 && it.third == 1080 })
        compose.onNodeWithContentDescription("Close slide viewer").performClick()
        assertEquals(1, closes)
    }

    private fun showPreview() {
        val bitmap = coloredBitmap()
        compose.setContent {
            if (contentVisible.value) MaterialTheme(colorScheme = darkColorScheme()) {
                Box(Modifier.fillMaxSize()) {
                    DocxPreview(
                        pageCount = pageCount.intValue,
                        renderPageBitmap = { page, width, height, dark ->
                            renders.add(RenderRequest(page, width, height, dark))
                            bitmap
                        },
                        preloadPages = { page, count, width, height, dark ->
                            preloads.add(PreloadRequest(page, count, width, height, dark))
                        },
                        onScrollDelta = { scrollDeltas.add(it) },
                        currentPage = currentPage.intValue,
                        pageViewerVisible = viewerVisible.value,
                        onOpenPage = {
                            openedPages.add(it)
                            currentPage.intValue = it
                            viewerVisible.value = true
                        },
                        onPageChange = {
                            changedPages.add(it)
                            currentPage.intValue = it
                        },
                        onClosePageViewer = {
                            closes++
                            viewerVisible.value = false
                        }
                    )
                }
            }
        }
        compose.waitForIdle()
    }

    private fun showDirectViewer(
        count: Int = 1,
        selected: Int = 0,
        render: (suspend (Int, Int, Int, Boolean) -> Bitmap?)? = null
    ) {
        pageCount.intValue = count
        currentPage.intValue = selected
        val bitmap = coloredBitmap()
        compose.setContent {
            if (contentVisible.value) MaterialTheme(colorScheme = darkColorScheme()) {
                val configuration = Configuration(LocalConfiguration.current).apply {
                    orientation = this@WordZoomRegressionTest.orientation.intValue
                }
                CompositionLocalProvider(LocalConfiguration provides configuration) {
                    DocxPageViewer(
                        pageCount = pageCount.intValue,
                        currentPage = currentPage.intValue,
                        renderPageBitmap = { page, width, height, dark ->
                            renders.add(RenderRequest(page, width, height, dark))
                            if (render != null) render(page, width, height, dark) else bitmap
                        },
                        preloadPages = { page, total, width, height, dark ->
                            preloads.add(PreloadRequest(page, total, width, height, dark))
                        },
                        onPageChange = {
                            changedPages.add(it)
                            currentPage.intValue = it
                        },
                        onClose = { closes++ }
                    )
                }
            }
        }
        compose.waitForIdle()
    }

    private fun scrollListToPageWithOffset(page: Int) {
        compose.onNodeWithTag("docx-page-list").performScrollToIndex(page)
        compose.onNodeWithTag("docx-page-list").performTouchInput {
            // A short drag gives a real nonzero offset, not merely a saved page number.
            swipe(center, Offset(center.x, center.y - 48f), durationMillis = 600)
        }
        listPage(page).assertIsDisplayed()
        assertTrue("The list must report actual forward scrolling", scrollDeltas.any { it > 0 })
        assertFalse("Use a nonzero pixel offset for restoration coverage", listPosition().endsWith("offset 0"))
    }

    private fun listPosition(): String = compose.onNodeWithTag("docx-page-list")
        .fetchSemanticsNode().config[SemanticsProperties.StateDescription]

    private fun viewerPage(page: Int): SemanticsNodeInteraction {
        val matcher = hasContentDescription("Document page ${page + 1} of ${pageCount.intValue}") and
            hasAnyAncestor(hasTestTag("docx-page-viewer"))
        // Bitmap callbacks run on IO; Compose idleness alone does not await their completion.
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        return compose.onNode(matcher, useUnmergedTree = true)
    }

    private fun listPage(page: Int): SemanticsNodeInteraction {
        val matcher = hasContentDescription("Page ${page + 1} of ${pageCount.intValue}")
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()
        }
        return compose.onNode(matcher)
    }

    private fun waitForLoadedViewerPages() {
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodes(
                SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo) and
                    hasAnyAncestor(hasTestTag("docx-page-viewer"))
            ).fetchSemanticsNodes().isEmpty()
        }
        compose.waitForIdle()
    }

    private fun viewerZoom(page: Int) = compose.onNodeWithTag("docx-zoom-page-$page")

    private fun zoom(node: SemanticsNodeInteraction): Float = node.fetchSemanticsNode()
        .config[SemanticsProperties.StateDescription].removePrefix("Zoom ").toFloat()

    private fun assertZoom(node: SemanticsNodeInteraction, expected: Float) {
        node.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Zoom $expected"))
    }

    private fun pinchOut(node: SemanticsNodeInteraction) {
        node.performTouchInput {
            pinch(
                start0 = Offset(center.x, center.y - height * 0.04f),
                end0 = Offset(center.x, center.y - height * 0.30f),
                start1 = Offset(center.x, center.y + height * 0.04f),
                end1 = Offset(center.x, center.y + height * 0.30f),
                durationMillis = 600
            )
        }
        compose.waitForIdle()
    }

    private fun pinchIn(node: SemanticsNodeInteraction) {
        node.performTouchInput {
            pinch(
                start0 = Offset(center.x, center.y - height * 0.30f),
                end0 = Offset(center.x, center.y - height * 0.04f),
                start1 = Offset(center.x, center.y + height * 0.30f),
                end1 = Offset(center.x, center.y + height * 0.04f),
                durationMillis = 600
            )
        }
        compose.waitForIdle()
    }

    private fun coloredBitmap(width: Int = 32, height: Int = 48): Bitmap =
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
        for (y in 0 until height) for (x in 0 until width) {
            setPixel(x, y, when {
                y < height / 2 && x < width / 2 -> AndroidColor.WHITE
                y < height / 2 -> AndroidColor.RED
                x < width / 2 -> AndroidColor.GREEN
                else -> AndroidColor.BLUE
            })
        }
        bitmaps.add(this)
    }

    private fun assertFixtureColors(node: SemanticsNodeInteraction) {
        val pixels = node.captureToImage().toPixelMap()
        val positions = listOf(0.25f to 0.25f, 0.75f to 0.25f, 0.25f to 0.75f, 0.75f to 0.75f)
        val expected = listOf(androidx.compose.ui.graphics.Color.White, androidx.compose.ui.graphics.Color.Red,
            androidx.compose.ui.graphics.Color.Green, androidx.compose.ui.graphics.Color.Blue)
        positions.zip(expected).forEach { (point, color) ->
            val actual = pixels[(pixels.width * point.first).toInt(), (pixels.height * point.second).toInt()]
            assertEquals(color.red, actual.red, 0.04f)
            assertEquals(color.green, actual.green, 0.04f)
            assertEquals(color.blue, actual.blue, 0.04f)
        }
    }

    private fun assertOriginalRenderSettings() {
        assertTrue(renders.isNotEmpty())
        assertTrue(preloads.isNotEmpty())
        assertTrue(renders.all { it.width == 1440 && it.height == 1864 && !it.dark })
        assertTrue(preloads.all { it.width == 1440 && it.height == 1864 && !it.dark })
    }

    private data class RenderRequest(val page: Int, val width: Int, val height: Int, val dark: Boolean)
    private data class PreloadRequest(val page: Int, val count: Int, val width: Int, val height: Int, val dark: Boolean)
}
