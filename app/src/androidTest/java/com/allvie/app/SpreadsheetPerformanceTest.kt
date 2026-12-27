package com.allvie.app

import android.os.Debug
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.MotionEvent
import android.view.FrameMetrics
import android.view.Window
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.platform.app.InstrumentationRegistry
import com.allvie.app.data.repository.XlsxWorkbookSession
import com.allvie.app.ui.screen.viewer.NativeSpreadsheetReader
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class SpreadsheetPerformanceTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()
    private val visible = mutableStateOf(true)
    private var session: XlsxWorkbookSession? = null
    private var fixture: File? = null
    private val frames = CopyOnWriteArrayList<Long>()
    private val frameThread = HandlerThread("xlsx-frame-metrics")
    private var listener: Window.OnFrameMetricsAvailableListener? = null

    @After
    fun tearDown() {
        compose.runOnIdle {
            visible.value = false
            listener?.let { compose.activity.window.removeOnFrameMetricsAvailableListener(it) }
        }
        compose.waitForIdle()
        frameThread.quitSafely()
        session?.close()
        fixture?.delete()
    }

    @Test
    fun largeWorkbookUsesBoundedViewportReadsAndReportsHardwareFrameTimes() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertEquals("com.allvie.app.qa", context.packageName)
        val file = writeFixture(context.cacheDir)
        fixture = file
        val memoryBefore = Debug.getPss()
        val started = System.nanoTime()
        val active = runBlocking(Dispatchers.IO) { XlsxWorkbookSession.open(context, android.net.Uri.fromFile(file).toString()) }
        session = active
        val sheet = runBlocking(Dispatchers.IO) { active.loadSheet(active.workbook.sheets.first().id) }
        val indexedMs = (System.nanoTime() - started) / 1_000_000.0
        assertTrue("First screen must not wait for the full worksheet", !sheet.isComplete && sheet.indexedThroughRow in 1..24)
        val initialCells = active.diagnostics.indexedCells
        assertTrue("Only the initial worksheet slice may be indexed at open", initialCells in 1L..480L)
        assertEquals(20, sheet.columnCount)
        val reads = AtomicInteger()
        val requestedCells = CopyOnWriteArrayList<Int>()
        compose.setContent {
            if (visible.value) MaterialTheme {
                NativeSpreadsheetReader(
                    workbook = active.workbook,
                    documentKey = "perf-${file.name}",
                    loadSheet = active::loadSheet,
                    loadWindow = { id, rows, columns ->
                        reads.incrementAndGet()
                        requestedCells.add(rows.count() * columns.count())
                        active.loadWindow(id, rows, columns)
                    },
                    search = { id, query, limit -> active.search(id, query, limit) },
                    onScrollDelta = {}, onOpened = {}, onOpenExternally = {}
                )
            }
        }
        compose.waitUntil(20_000) {
            compose.onAllNodes(hasTestTag("spreadsheet-cell-A1")).fetchSemanticsNodes().isNotEmpty() && reads.get() > 0
        }
        compose.waitForIdle()
        val memoryOpen = Debug.getPss()
        frameThread.start()
        listener = Window.OnFrameMetricsAvailableListener { _, metrics, _ ->
            if (metrics.getMetric(FrameMetrics.FIRST_DRAW_FRAME) == 0L) frames.add(metrics.getMetric(FrameMetrics.TOTAL_DURATION))
        }
        compose.runOnIdle { compose.activity.window.addOnFrameMetricsAvailableListener(requireNotNull(listener), Handler(frameThread.looper)) }
        repeat(12) { realSwipe(vertical = true) }
        realSwipe(vertical = false)
        realSwipe(vertical = false, reverse = true)
        compose.waitForIdle()
        assertTrue("Viewport requests must be bounded, not a whole-sheet read", requestedCells.all { it in 1..8192 })
        assertTrue("The fixture must exercise multiple viewport reads", reads.get() > 1)
        val afterScroll = active.diagnostics
        assertTrue("Scrolling should index another portion, not the whole worksheet", afterScroll.indexedCells in (initialCells + 1) until 100_000L)
        assertEquals("Scrolling must reuse the original XML cursor", 1L, afterScroll.sheetXmlParses)
        compose.mainClock.advanceTimeBy(3500)
        compose.waitForIdle()
        assertEquals("Indexing must stop once the viewport stops requesting rows", afterScroll.indexedCells, active.diagnostics.indexedCells)
        val recorded = frames.sorted()
        assertTrue("Collect real hardware frame metrics rather than assuming smoothness", recorded.isNotEmpty())
        val p95Ms = recorded[((recorded.size - 1) * 0.95).toInt()] / 1_000_000.0
        val slow32 = recorded.count { it > 32_000_000L }
        android.util.Log.i("XlsxPerformance", "cells=100000 firstSliceMs=$indexedMs firstSliceCells=$initialCells afterScrollCells=${afterScroll.indexedCells} memoryBeforePssKiB=$memoryBefore memoryOpenPssKiB=$memoryOpen windowReads=${reads.get()} maxWindowCells=${requestedCells.maxOrNull()} frames=${recorded.size} p95Ms=$p95Ms framesOver32ms=$slow32")
        compose.runOnIdle { listener?.let { compose.activity.window.removeOnFrameMetricsAvailableListener(it) }; listener = null }
        val additional = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")
        val output = additional?.let { File(it).apply { mkdirs() } } ?: context.getExternalFilesDir(null)
        val screenshot = File(output, "xlsx-grid-review.png")
        screenshot.outputStream().use { compose.onRoot().captureToImage().asAndroidBitmap().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        android.util.Log.i("XlsxPerformance", "screenshot=${screenshot.absolutePath}")
    }

    private fun realSwipe(vertical: Boolean, reverse: Boolean = false) {
        val bounds = compose.onNodeWithTag("spreadsheet-grid").fetchSemanticsNode().boundsInRoot
        val origin = IntArray(2)
        compose.runOnIdle {
            val decor = IntArray(2)
            compose.activity.window.decorView.getLocationOnScreen(decor)
            compose.activity.findViewById<android.view.ViewGroup>(android.R.id.content)
                .getChildAt(0).getLocationOnScreen(origin)
            origin[0] -= decor[0]
            origin[1] -= decor[1]
        }
        val startX = origin[0] + bounds.left + bounds.width * if (vertical) 0.45f else if (reverse) 0.3f else 0.7f
        val startY = origin[1] + bounds.top + bounds.height * if (vertical) 0.7f else 0.5f
        val endX = if (vertical) startX else origin[0] + bounds.left + bounds.width * if (reverse) 0.7f else 0.3f
        val endY = if (vertical) origin[1] + bounds.top + bounds.height * 0.3f else startY
        val downTime = SystemClock.uptimeMillis()
        fun send(action: Int, fraction: Float) {
            val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action,
                startX + (endX - startX) * fraction, startY + (endY - startY) * fraction, 0)
            event.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
            // Pace input on the real window without depending on system overlays or input focus.
            try { compose.runOnIdle { compose.activity.dispatchTouchEvent(event) } } finally { event.recycle() }
        }
        android.util.Log.i("XlsxPerformance", "touchGrid=$bounds origin=${origin.toList()} start=$startX,$startY end=$endX,$endY")
        send(MotionEvent.ACTION_DOWN, 0f)
        for (step in 1..25) {
            SystemClock.sleep(16)
            send(MotionEvent.ACTION_MOVE, step / 25f)
            compose.mainClock.advanceTimeBy(16)
        }
        send(MotionEvent.ACTION_UP, 1f)
        compose.waitForIdle()
    }

    private fun writeFixture(directory: File): File {
        val file = File(directory, "xlsx-perf-${System.nanoTime()}.xlsx")
        ZipOutputStream(file.outputStream()).use { zip ->
            fun part(name: String, xml: String) { zip.putNextEntry(ZipEntry(name)); zip.write(xml.toByteArray()); zip.closeEntry() }
            part("_rels/.rels", """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/></Relationships>""")
            part("xl/workbook.xml", """<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets><sheet name="Performance" sheetId="1" r:id="rId1"/></sheets></workbook>""")
            part("xl/_rels/workbook.xml.rels", """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/></Relationships>""")
            zip.putNextEntry(ZipEntry("xl/worksheets/sheet1.xml"))
            zip.write("<worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\"><sheetData>".toByteArray())
            for (row in 1..5000) {
                val xml = buildString {
                    append("<row r=\"").append(row).append("\">")
                    for (column in 0 until 20) {
                        append("<c r=\"").append('A' + column).append(row).append("\"><v>")
                            .append(row * 100 + column).append("</v></c>")
                    }
                    append("</row>")
                }
                zip.write(xml.toByteArray())
            }
            zip.write("</sheetData></worksheet>".toByteArray())
            zip.closeEntry()
        }
        return file
    }
}
