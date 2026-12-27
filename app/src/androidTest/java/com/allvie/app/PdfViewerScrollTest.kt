package com.allvie.app

import android.graphics.Color as AndroidColor
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.net.Uri
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.click
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.printToLog
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.swipeUp
import androidx.test.platform.app.InstrumentationRegistry
import com.allvie.app.domain.model.FileCategory
import com.allvie.app.domain.model.FileItem
import com.allvie.app.ui.screen.viewer.NativePdfViewer
import java.io.File
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

class PdfViewerScrollTest {
    @get:Rule
    val compose = createComposeRule()

    private lateinit var fixture: File
    private lateinit var file: FileItem

    @Before
    fun setUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "com.allvie.app.qa")
        fixture = File(context.cacheDir, "pdf-scroll-${System.nanoTime()}.pdf")
        val document = PdfDocument()
        try {
            repeat(12) { index ->
                val page = document.startPage(PdfDocument.PageInfo.Builder(320, if (index % 3 == 0) 480 else 440, index + 1).create())
                page.canvas.drawColor(AndroidColor.WHITE)
                page.canvas.drawText("Page ${index + 1}", 24f, 72f, Paint().apply {
                    color = AndroidColor.BLACK
                    textSize = 26f
                })
                page.canvas.drawRect(24f, 110f, 280f, 260f, Paint().apply { color = AndroidColor.rgb(30, 90 + index * 8, 150) })
                document.finishPage(page)
            }
            fixture.outputStream().use(document::writeTo)
        } finally {
            document.close()
        }
        file = FileItem(Uri.fromFile(fixture).toString(), fixture.name, "application/pdf", FileCategory.PDF, fixture.length(), 0, "QA")
    }

    @After
    fun tearDown() {
        if (::fixture.isInitialized) fixture.delete()
    }

    @Test
    fun continuousScrollUpdatesFloatingPageCount() {
        val opened = mutableStateOf(false)
        val deltas = mutableListOf<Int>()
        compose.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                NativePdfViewer(file, onScrollDelta = { deltas += it }, onOpened = { opened.value = true }, onOpenExternally = {})
            }
        }
        try {
            compose.waitUntil(timeoutMillis = 15_000) { opened.value }
        } catch (failure: Exception) {
            compose.onRoot().printToLog("PdfScrollTest")
            throw failure
        }
        compose.onNodeWithTag("pdf-page-list").performTouchInput { click(center) }
        compose.waitForIdle()
        compose.onNodeWithText("1/12").assertIsDisplayed()
        compose.onNodeWithTag("pdf-page-list").performTouchInput { swipeUp(durationMillis = 400) }
        compose.waitForIdle()
        assertTrue("Continuous swipe must report real forward scrolling", deltas.any { it > 0 })
        compose.onNodeWithTag("pdf-page-handle").performSemanticsAction(SemanticsActions.SetProgress) { it(11f) }
        compose.waitForIdle()
        compose.onNodeWithText("12/12").assertIsDisplayed()
        compose.onNodeWithTag("pdf-page-counter").assertHasNoClickAction().assertHeightIsEqualTo(28.dp)
        compose.mainClock.autoAdvance = false
        compose.mainClock.advanceTimeBy(3_300)
        compose.onNodeWithTag("pdf-page-counter").assertDoesNotExist()
        compose.onNodeWithTag("pdf-page-handle").assertDoesNotExist()
        compose.onNodeWithTag("pdf-page-list").performTouchInput { click(center) }
        compose.mainClock.advanceTimeBy(200)
        compose.onNodeWithText("12/12").assertIsDisplayed()
        compose.mainClock.autoAdvance = true
        compose.onNodeWithTag("pdf-page-list").performTouchInput { doubleClick(center) }
        compose.waitForIdle()
        compose.onNodeWithTag("pdf-page-list").assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Zoom 200%"))
        compose.onNodeWithTag("pdf-page-list").performTouchInput { doubleClick(center) }
        compose.waitForIdle()
        compose.onNodeWithTag("pdf-page-list").assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Zoom 100%"))
    }
}
