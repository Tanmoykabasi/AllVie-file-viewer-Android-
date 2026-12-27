package com.allvie.app

import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import com.allvie.app.ui.screen.viewer.DocxPreview
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class WordColorRegressionTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun darkThemeDoesNotInvertDocumentDisplayOrPreload() {
        assertPreviewPreservesColors(initialDark = true)
    }

    @Test
    fun switchingAppThemeKeepsOriginalDocumentColors() {
        assertPreviewPreservesColors(initialDark = false, switchToDark = true)
    }

    private fun assertPreviewPreservesColors(initialDark: Boolean, switchToDark: Boolean = false) {
        val darkTheme = mutableStateOf(initialDark)
        val visible = mutableStateOf(true)
        val renderModes = CopyOnWriteArrayList<Boolean>()
        val preloadModes = CopyOnWriteArrayList<Boolean>()
        val themeBackgrounds = CopyOnWriteArrayList<Color>()
        val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply {
            eraseColor(AndroidColor.WHITE)
        }
        try {
            compose.setContent {
                MaterialTheme(colorScheme = if (darkTheme.value) darkColorScheme() else lightColorScheme()) {
                    themeBackgrounds.add(MaterialTheme.colorScheme.background)
                    if (visible.value) Box(Modifier.fillMaxSize()) {
                        DocxPreview(
                            pageCount = 1,
                            renderPageBitmap = { _, _, _, darkMode ->
                                renderModes.add(darkMode)
                                bitmap
                            },
                            preloadPages = { _, _, _, _, darkMode -> preloadModes.add(darkMode) },
                            onScrollDelta = {}
                        )
                    }
                }
            }
            compose.waitUntil { renderModes.isNotEmpty() && preloadModes.isNotEmpty() }
            compose.onNodeWithContentDescription("Page 1 of 1").assertIsDisplayed()
            if (switchToDark) {
                compose.runOnIdle { darkTheme.value = true }
                compose.waitForIdle()
            }
            assertTrue("Display rendering must have been requested", renderModes.isNotEmpty())
            assertTrue("Preloading must have been requested", preloadModes.isNotEmpty())
            assertFalse("The app theme must not invert Word display bitmaps: $renderModes", renderModes.any { it })
            assertFalse("The app theme must not invert Word preloaded bitmaps: $preloadModes", preloadModes.any { it })
            assertEquals("App dark theme must remain unchanged", darkColorScheme().background, themeBackgrounds.last())
        } finally {
            compose.runOnIdle { visible.value = false }
            compose.waitForIdle()
            bitmap.recycle()
        }
    }
}
