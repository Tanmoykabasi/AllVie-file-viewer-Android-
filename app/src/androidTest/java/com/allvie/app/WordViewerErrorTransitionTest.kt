package com.allvie.app

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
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
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.swipeLeft
import androidx.test.platform.app.InstrumentationRegistry
import com.allvie.app.domain.model.FileCategory
import com.allvie.app.domain.model.FileItem
import com.allvie.app.ui.screen.viewer.ViewerScreenContent
import com.allvie.app.ui.screen.viewer.ViewerUiState
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** Exercises the actual ViewerScreen content/state owner, not a copied immersion predicate. */
class WordViewerErrorTransitionTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val file = FileItem(
        uriString = "content://qa-fixture/first.docx",
        displayName = "First.docx",
        mimeType = "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        category = FileCategory.OFFICE,
        size = 0L,
        lastModified = 0L,
        pathLabel = "In-memory QA fixture"
    )
    private val state = mutableStateOf(ViewerUiState(file = file, documentPageCount = 8))
    private val contentVisible = mutableStateOf(true)
    private val failNextRender = AtomicBoolean(false)
    private val failNextPreload = AtomicBoolean(false)
    private lateinit var bitmap: Bitmap
    private var backs = 0

    @Before
    fun requireQaPackage() {
        assertEquals("com.allvie.app.qa", InstrumentationRegistry.getInstrumentation().targetContext.packageName)
        bitmap = Bitmap.createBitmap(32, 48, Bitmap.Config.ARGB_8888).apply {
            eraseColor(android.graphics.Color.WHITE)
        }
    }

    @After
    fun disposeOwnedFixture() {
        compose.runOnIdle { contentVisible.value = false }
        compose.waitForIdle()
        bitmap.recycle()
    }

    @Test
    fun rendererGlobalErrorWhileDocxOpenRestoresVisibleBackAndClearsOpenState() {
        showViewer()
        openAfterHidingHeader()
        failNextRender.set(true)
        compose.onNodeWithTag("docx-zoom-page-2").performTouchInput { swipeLeft(durationMillis = 400) }
        assertGlobalErrorNavigation("Renderer failed")
        assertFalse("Failure must come from the render callback", failNextRender.get())
    }

    @Test
    fun preloaderGlobalErrorWhileDocxOpenRestoresVisibleBackAndClearsOpenState() {
        showViewer()
        openAfterHidingHeader()
        failNextPreload.set(true)
        compose.onNodeWithTag("docx-zoom-page-2").performTouchInput { swipeLeft(durationMillis = 400) }
        assertGlobalErrorNavigation("Preloader failed")
        assertFalse("Failure must come from the preload callback", failNextPreload.get())
    }

    @Test
    fun loadingWithRetainedPageCountRestoresBackAndDoesNotReopenWhenReady() {
        showViewer()
        openAfterHidingHeader()
        compose.runOnIdle { state.value = state.value.copy(isLoading = true) }
        compose.onNodeWithTag("docx-page-viewer").assertDoesNotExist()
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)).assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").assertIsDisplayed()
        compose.runOnIdle { state.value = state.value.copy(isLoading = false) }
        assertReadyWithoutOverlay()
        compose.onNodeWithContentDescription("Back").performClick()
        assertEquals(1, backs)
    }

    @Test
    fun unavailablePreviewRestoresBackAndDoesNotReopenWhenCountReturns() {
        showViewer()
        openAfterHidingHeader()
        compose.runOnIdle { state.value = state.value.copy(documentPageCount = 0) }
        compose.onNodeWithText("Document preview unavailable").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").assertIsDisplayed()
        compose.onNodeWithTag("docx-page-viewer").assertDoesNotExist()
        compose.runOnIdle { state.value = state.value.copy(documentPageCount = 8) }
        assertReadyWithoutOverlay()
    }

    @Test
    fun switchingUriWhileOpenStartsNewDocumentAtListWithVisibleHeader() {
        showViewer()
        openAfterHidingHeader()
        compose.runOnIdle {
            state.value = state.value.copy(file = file.copy(
                uriString = "content://qa-fixture/second.docx", displayName = "Second.docx"
            ))
        }
        assertReadyWithoutOverlay()
        compose.onNodeWithText("Second.docx").assertIsDisplayed()
        assertEquals("First visible page 1, offset 0", listPosition())
    }

    @Test
    fun ordinaryCloseAndSystemBackRetainListOffsetAndScrollHiddenHeader() {
        showViewer()
        openAfterHidingHeader()
        val position = listPosition()
        compose.onNodeWithContentDescription("Close page viewer").performClick()
        compose.onNodeWithTag("docx-page-viewer").assertDoesNotExist()
        assertEquals(position, listPosition())
        compose.onNodeWithContentDescription("Back").assertIsNotDisplayed()
        compose.onNodeWithContentDescription("Page 3 of 8").performClick()
        compose.onNodeWithTag("docx-page-viewer").assertIsDisplayed()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithTag("docx-page-viewer").assertDoesNotExist()
        assertEquals(position, listPosition())
        compose.onNodeWithContentDescription("Back").assertIsNotDisplayed()
        assertEquals(0, backs)
        assertFalse(compose.activity.isFinishing)
        compose.onNodeWithTag("docx-page-list").performTouchInput {
            swipe(center, Offset(center.x, center.y + 80f), durationMillis = 500)
        }
        compose.onNodeWithContentDescription("Back").assertIsDisplayed()
    }

    private fun showViewer() {
        compose.setContent {
            if (contentVisible.value) MaterialTheme(colorScheme = darkColorScheme()) {
                ViewerScreenContent(
                    state = state.value,
                    onBack = { backs++ },
                    renderDocumentPageBitmap = { _, _, _, _ ->
                        if (failNextRender.compareAndSet(true, false)) {
                            // Same global-error publication as ViewerViewModel's renderer catch:
                            // keep the positive page count; do not turn this into a scoped null test.
                            withContext(Dispatchers.Main) {
                                state.value = state.value.copy(error = "Renderer failed")
                            }
                            null
                        } else bitmap
                    },
                    preloadDocumentPages = { _, _, _, _, _ ->
                        if (failNextPreload.compareAndSet(true, false)) {
                            // Same retained-count global state as the preloader catch.
                            state.value = state.value.copy(error = "Preloader failed")
                        }
                    }
                )
            }
        }
        compose.onNodeWithContentDescription("Back").assertIsDisplayed()
    }

    private fun openAfterHidingHeader() {
        compose.onNodeWithTag("docx-page-list").performScrollToIndex(2)
        compose.onNodeWithTag("docx-page-list").performTouchInput {
            swipe(center, Offset(center.x, center.y - 48f), durationMillis = 600)
        }
        compose.onNodeWithContentDescription("Back").assertIsNotDisplayed()
        waitForBitmap("Page 3 of 8")
        val position = listPosition()
        assertFalse("Use a real nonzero list offset", position.endsWith("offset 0"))
        compose.onNodeWithContentDescription("Page 3 of 8").performClick()
        compose.onNodeWithTag("docx-page-viewer").assertIsDisplayed()
        compose.onNodeWithContentDescription("Close page viewer").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").assertDoesNotExist()
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodes(
                SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo) and
                    hasAnyAncestor(hasTestTag("docx-page-viewer"))
            ).fetchSemanticsNodes().isEmpty()
        }
        assertEquals(position, listPosition())
    }

    private fun assertGlobalErrorNavigation(message: String) {
        compose.waitUntil(timeoutMillis = 5_000) { state.value.error == message }
        assertTrue("Global error retains a positive count", state.value.documentPageCount > 0)
        compose.onNodeWithText("Unable to open Office file").assertIsDisplayed()
        compose.onNodeWithText(message).assertIsDisplayed()
        compose.onNodeWithTag("docx-page-viewer").assertDoesNotExist()
        compose.onNodeWithContentDescription("Close page viewer").assertDoesNotExist()
        compose.onNodeWithContentDescription("Back").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").performClick()
        assertEquals(1, backs)
        compose.runOnIdle { state.value = state.value.copy(error = null) }
        assertReadyWithoutOverlay()
    }

    private fun assertReadyWithoutOverlay() {
        compose.onNodeWithTag("docx-page-list").assertIsDisplayed()
        compose.onNodeWithTag("docx-page-viewer").assertDoesNotExist()
        compose.onNodeWithContentDescription("Back").assertIsDisplayed()
    }

    private fun listPosition() = compose.onNodeWithTag("docx-page-list")
        .fetchSemanticsNode().config[SemanticsProperties.StateDescription]

    private fun waitForBitmap(description: String) {
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodes(hasContentDescription(description)).fetchSemanticsNodes().isNotEmpty()
        }
    }
}
