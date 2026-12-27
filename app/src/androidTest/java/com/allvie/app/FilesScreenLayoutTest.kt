package com.allvie.app

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import com.allvie.app.domain.model.FileCategory
import com.allvie.app.domain.model.FileItem
import com.allvie.app.domain.model.LayoutMode
import com.allvie.app.ui.components.FileCollection
import com.allvie.app.ui.components.FileTabLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

@RunWith(Parameterized::class)
class FilesScreenLayoutTest(
    private val widthDp: Int,
    private val heightDp: Int,
    private val layoutMode: LayoutMode
) {
    @get:Rule
    val compose = createComposeRule()

    private lateinit var snackbarHostState: SnackbarHostState
    private var paddingPx = 0f
    private var topPaddingPx = 0f
    private var spacingPx = 0f

    @Test
    fun idleSnackbarDoesNotLeaveSpaceBelowCollection() {
        setLayout()
        assertCollectionFillsBottom()

        val layout = compose.onNodeWithTag("layout").fetchSemanticsNode().boundsInRoot
        val header = compose.onNodeWithTag("header").fetchSemanticsNode().boundsInRoot
        val collection = compose.onNodeWithTag("collection").fetchSemanticsNode().boundsInRoot
        assertEquals(layout.left + paddingPx, header.left, 1f)
        assertEquals(layout.right - paddingPx, header.right, 1f)
        assertEquals(layout.top + topPaddingPx, header.top, 1f)
        assertEquals(header.bottom + spacingPx, collection.top, 1f)
    }

    @Test
    fun visibleSnackbarDoesNotResizeCollection() {
        setLayout()
        val before = compose.onNodeWithTag("collection").fetchSemanticsNode().boundsInRoot
        compose.runOnIdle {
            showSnackbar()
        }
        compose.onNodeWithText("Layout test message").assertIsDisplayed()
        val after = compose.onNodeWithTag("collection").fetchSemanticsNode().boundsInRoot
        assertEquals(before, after)
        assertCollectionFillsBottom()
        val layout = compose.onNodeWithTag("layout").fetchSemanticsNode().boundsInRoot
        val message = compose.onNodeWithText("Layout test message").fetchSemanticsNode().boundsInRoot
        assertTrue(message.bottom <= layout.bottom)
    }

    @Test
    fun emptyCollectionAlsoFillsBottom() {
        setLayout(emptyList())
        assertCollectionFillsBottom()
        compose.onNodeWithText("No files found").assertIsDisplayed()
    }

    private fun setLayout(files: List<FileItem> = sampleFiles) {
        compose.setContent {
            snackbarHostState = remember { SnackbarHostState() }
            val showMessage = remember { mutableStateOf(false) }
            showSnackbar = { showMessage.value = true }
            with(LocalDensity.current) {
                paddingPx = 16.dp.toPx()
                topPaddingPx = 8.dp.toPx()
                spacingPx = 6.dp.toPx()
            }
            LaunchedEffect(showMessage.value) {
                if (showMessage.value) {
                    snackbarHostState.showSnackbar("Layout test message", duration = SnackbarDuration.Indefinite)
                }
            }
            MaterialTheme {
                Box(Modifier.size(widthDp.dp, heightDp.dp)) {
                    FileTabLayout(
                        snackbarHostState = snackbarHostState,
                        modifier = Modifier.testTag("layout")
                    ) {
                        Box(Modifier.fillMaxWidth().height(40.dp).testTag("header")) {
                            Text("Files header")
                        }
                        Box(Modifier.weight(1f).testTag("collection")) {
                            FileCollection(
                                files = files,
                                layoutMode = layoutMode,
                                emptyTitle = "No files found",
                                emptyBody = "Try another filter.",
                                modifier = Modifier.fillMaxSize(),
                                onOpen = {},
                                onToggleBookmark = {},
                                onShare = {},
                                onRename = {},
                                onDelete = {}
                            )
                        }
                    }
                }
            }
        }
    }

    private lateinit var showSnackbar: () -> Unit

    private fun assertCollectionFillsBottom() {
        val layout = compose.onNodeWithTag("layout").fetchSemanticsNode().boundsInRoot
        val collection = compose.onNodeWithTag("collection").fetchSemanticsNode().boundsInRoot
        assertEquals("The file viewport must meet the bottom navigation boundary", layout.bottom, collection.bottom, 1f)
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}x{1}dp-{2}")
        fun sizes(): List<Array<Any>> = listOf(280 to 360, 320 to 600, 340 to 240).flatMap { (width, height) ->
            LayoutMode.entries.map { mode -> arrayOf<Any>(width, height, mode) }
        }

        private val sampleFiles = List(20) { index ->
            FileItem(
                uriString = "content://layout-test/$index",
                displayName = "Document $index.pdf",
                mimeType = "application/pdf",
                category = FileCategory.PDF,
                size = 1024,
                lastModified = 0,
                pathLabel = "Download"
            )
        }
    }
}
