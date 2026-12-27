package com.allvie.app

import android.graphics.Color as AndroidColor
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.net.Uri
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pinch
import androidx.test.platform.app.InstrumentationRegistry
import com.allvie.app.domain.model.FileCategory
import com.allvie.app.domain.model.FileItem
import com.allvie.app.ui.screen.viewer.NativePdfViewer
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

class PdfZoomPositionTest {
    @get:Rule
    val compose = createComposeRule()

    private lateinit var fixture: File
    private lateinit var file: FileItem

    @Before
    fun setUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "com.allvie.app.qa")
        fixture = File(context.cacheDir, "pdf-focal-zoom-${System.nanoTime()}.pdf")
        val document = PdfDocument()
        try {
            listOf(480, 360, 600).forEachIndexed { index, height ->
                val page = document.startPage(PdfDocument.PageInfo.Builder(320, height, index + 1).create())
                page.canvas.drawColor(AndroidColor.WHITE)
                page.canvas.drawRect(82f, height * 0.4f - 8f, 98f, height * 0.4f + 8f,
                    Paint().apply { color = AndroidColor.MAGENTA })
                document.finishPage(page)
            }
            fixture.outputStream().use(document::writeTo)
        } finally {
            document.close()
        }
        file = FileItem(Uri.fromFile(fixture).toString(), fixture.name, "application/pdf", FileCategory.PDF,
            fixture.length(), 0, "QA")
    }

    @After
    fun tearDown() {
        if (::fixture.isInitialized) fixture.delete()
    }

    @Test
    fun offCenterPinchKeepsTheTargetAtThePinchMidpoint() {
        showViewer()
        val target = markerCenter()
        pinchAt(target)
        assertSameTarget(target)
        assertTrue(zoomPercent() > 100)
    }

    @Test
    fun offCenterDoubleTapKeepsTheTappedTargetInPlace() {
        showViewer()
        val target = markerCenter()
        compose.onNodeWithTag("pdf-page-list").performTouchInput { doubleClick(target) }
        assertEquals(200, zoomPercent())
        assertSameTarget(target)
    }

    @Test
    fun consecutivePinchesKeepTheAnchorOnAScrolledPage() {
        showViewer()
        compose.onNodeWithTag("pdf-page-list").performScrollToIndex(1)
        waitForPage(2)
        val target = markerCenter()
        pinchAt(target, factor = 1.5f)
        assertSameTarget(target)
        pinchAt(target, factor = 1.5f)
        assertSameTarget(target)
        assertTrue(zoomPercent() > 180)
    }

    @Test
    fun movingPinchMovesTheTargetWithTheFingers() {
        showViewer()
        val target = markerCenter()
        val movement = Offset(36f, -48f)
        pinchAt(target, movement = movement)
        assertSameTarget(target + movement)
    }

    @Test
    fun thirdFingerDoesNotMoveTheOriginalPinchTarget() {
        showViewer()
        val target = markerCenter()
        compose.onNodeWithTag("pdf-page-list").performTouchInput {
            down(0, target - Offset(36f, 0f))
            down(1, target + Offset(36f, 0f))
            updatePointerTo(0, target - Offset(72f, 0f))
            updatePointerTo(1, target + Offset(72f, 0f))
            move(600)
            down(2, target + Offset(180f, 120f))
            updatePointerTo(2, target + Offset(180f, 121f))
            move()
        }
        try {
            assertSameTarget(target)
        } finally {
            compose.onNodeWithTag("pdf-page-list").performTouchInput {
                up(2)
                up(1)
                up(0)
            }
        }
        assertSameTarget(target)
    }

    @Test
    fun replacingAFingerDoesNotJumpTheExistingPinch() {
        showViewer()
        val target = markerCenter()
        compose.onNodeWithTag("pdf-page-list").performTouchInput {
            down(0, target - Offset(36f, 0f))
            down(1, target + Offset(36f, 0f))
            updatePointerTo(0, target - Offset(72f, 0f))
            updatePointerTo(1, target + Offset(72f, 0f))
            move(600)
            up(1)
            down(2, target + Offset(180f, 120f))
            updatePointerTo(2, target + Offset(180f, 121f))
            move()
        }
        try {
            assertSameTarget(target)
        } finally {
            compose.onNodeWithTag("pdf-page-list").performTouchInput {
                up(2)
                up(0)
            }
        }
        pinchAt(target, factor = 1.2f)
        assertSameTarget(target)
    }

    private fun showViewer() {
        val opened = mutableStateOf(false)
        compose.setContent {
            MaterialTheme {
                NativePdfViewer(file, onScrollDelta = {}, onOpened = { opened.value = true }, onOpenExternally = {})
            }
        }
        compose.waitUntil(timeoutMillis = 15_000) { opened.value }
        waitForPage(1)
    }

    private fun waitForPage(page: Int) {
        compose.waitUntil(timeoutMillis = 15_000) {
            compose.onAllNodesWithContentDescription("PDF page $page").fetchSemanticsNodes().isNotEmpty()
        }
        compose.waitForIdle()
    }

    private fun pinchAt(target: Offset, factor: Float = 2f, movement: Offset = Offset.Zero) {
        compose.onNodeWithTag("pdf-page-list").performTouchInput {
            val radius = 36f
            pinch(
                start0 = target - Offset(radius, 0f),
                start1 = target + Offset(radius, 0f),
                end0 = target + movement - Offset(radius * factor, 0f),
                end1 = target + movement + Offset(radius * factor, 0f),
                durationMillis = 600
            )
        }
        compose.waitForIdle()
    }

    private fun markerCenter(): Offset {
        val image = compose.onNodeWithTag("pdf-page-list").captureToImage().toPixelMap()
        var sumX = 0L
        var sumY = 0L
        var count = 0
        for (y in 0 until image.height) {
            var rowCount = 0
            for (x in 0 until image.width) {
                val color = image[x, y]
                if (color.red > 0.85f && color.blue > 0.85f && color.green < 0.15f) {
                    sumX += x
                    sumY += y
                    count++
                    rowCount++
                }
            }
            if (count > 0 && rowCount == 0) break
        }
        assertTrue("The real PDF target must be visible", count > 20)
        return Offset(sumX.toFloat() / count, sumY.toFloat() / count)
    }

    private fun assertSameTarget(expected: Offset) {
        val actual = markerCenter()
        assertEquals("Pinch must preserve horizontal focus at ${zoomPercent()}%", expected.x, actual.x, 12f)
        assertEquals("Pinch must preserve vertical focus at ${zoomPercent()}%", expected.y, actual.y, 12f)
    }

    private fun zoomPercent(): Int = compose.onNodeWithTag("pdf-page-list").fetchSemanticsNode()
        .config[SemanticsProperties.StateDescription].removePrefix("Zoom ").removeSuffix("%").toInt()
}
