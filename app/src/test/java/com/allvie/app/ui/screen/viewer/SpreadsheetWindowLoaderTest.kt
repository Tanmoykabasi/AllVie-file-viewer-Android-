package com.allvie.app.ui.screen.viewer

import com.allvie.app.data.repository.SpreadsheetCell
import com.allvie.app.data.repository.SpreadsheetWindow
import com.allvie.app.data.repository.XlsxWindowLimitException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SpreadsheetWindowLoaderTest {
    @Test fun cacheEvictsOldPreviewsToStayWithinItsByteBudget() {
        val windows = (1..5).fold(emptyList<LoadedSpreadsheetWindow>()) { cache, row ->
            cache.cachePreview(LoadedSpreadsheetWindow(SpreadsheetViewportWindow(row..row, 0..0), emptyMap(), 2L * 1024 * 1024))
        }
        assertEquals(listOf(5, 4, 3, 2), windows.map { it.bounds.rows.first })
        assertEquals(8L * 1024 * 1024, windows.sumOf { it.retainedBytes })
    }

    @Test fun cacheBoundsTheNumberOfVerifiedBlankWindows() {
        val windows = (1..65).fold(emptyList<LoadedSpreadsheetWindow>()) { cache, row ->
            cache.cachePreview(LoadedSpreadsheetWindow(SpreadsheetViewportWindow(row..row, 0..0), emptyMap(), 0))
        }
        assertEquals(64, windows.size)
        assertTrue(windows.none { it.bounds.rows.first == 1 })
        assertTrue(windows.first().bounds.covers(SpreadsheetViewportWindow(65..65, 0..0)))
    }

    @Test fun quotaBisectionProjectsEachPartitionWithoutKeepingFullValues() = runBlocking {
        val calls = mutableListOf<Pair<IntRange, IntRange>>()
        val full = "value ".repeat(20_000) + "END"
        val loaded = loadSpreadsheetPreviewWindow("sheet", SpreadsheetViewportWindow(1..8, 0..7)) { id, rows, columns ->
            calls += rows to columns
            if (rows.count() * columns.count() > 4) throw XlsxWindowLimitException("Result quota")
            SpreadsheetWindow(id, rows.first, rows.last, columns.first, columns.last,
                rows.flatMap { row -> columns.map { col -> SpreadsheetCell(row, col, full, rawValue = full, formula = full) } })
        }
        assertTrue(calls.size > 1)
        assertEquals(64, loaded.cells.size)
        assertEquals(SpreadsheetViewportWindow(1..8, 0..7), loaded.bounds)
        assertTrue(loaded.cells.values.all { it.value.length <= 256 && it.rawValue.isEmpty() && it.formula == null })
        assertTrue(loaded.retainedBytes <= 4L * 1024 * 1024)
    }

    @Test fun singleCellQuotaFailureIsNotRetriedForeverOrReportedBlank() = runBlocking {
        var calls = 0
        try {
            loadSpreadsheetPreviewWindow("sheet", SpreadsheetViewportWindow(1..1, 0..0)) { _, _, _ ->
                calls++; throw XlsxWindowLimitException("Single cell exceeds quota")
            }
            fail("A failed single cell must never become a blank loaded region")
        } catch (expected: XlsxWindowLimitException) { assertEquals(1, calls) }
    }

    @Test fun unrelatedReadErrorsAreNotSplitOrHidden() = runBlocking {
        var calls = 0
        try {
            loadSpreadsheetPreviewWindow("sheet", SpreadsheetViewportWindow(1..8, 0..7)) { _, _, _ ->
                calls++; error("Permission lost")
            }
            fail("Read failure must reach the actionable UI")
        } catch (expected: IllegalStateException) { assertEquals("Permission lost", expected.message); assertEquals(1, calls) }
    }
}
