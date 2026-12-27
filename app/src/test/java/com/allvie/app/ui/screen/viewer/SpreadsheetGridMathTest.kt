package com.allvie.app.ui.screen.viewer

import org.junit.Assert.*
import org.junit.Test

class SpreadsheetGridMathTest {
    @Test fun labelsKeepOriginalRowsAndColumns() {
        assertEquals("XFD1048576", SpreadsheetGridMath.label(1_048_576, 16_383))
    }

    @Test fun hugeSparseExtentOnlyRequestsViewportWindow() {
        val window = SpreadsheetGridMath.window(SpreadsheetPosition(2.0, 900_000.25, 15_000.5), 1080.0, 1800.0, 3.0, 1_048_576, 16_384)
        assertTrue(window.rows.first > 899_990)
        assertTrue(window.columns.first > 14_990)
        assertTrue(window.rows.count() <= 128)
        assertTrue(window.columns.count() <= 64)
        assertTrue(window.rows.last <= 1_048_576)
        assertTrue(window.columns.last < 16_384)
    }

    @Test fun renderRangeIncludesPartialCellsButNotOffscreenReadPadding() {
        val position = SpreadsheetPosition(row = 2.5, column = 1.25)
        val visible = SpreadsheetGridMath.visibleCells(position, 284.0, 108.0, 1.0, 100, 100)
        assertEquals(3..5, visible.rows)
        assertEquals(1..3, visible.columns)
        val read = SpreadsheetGridMath.window(position, 284.0, 108.0, 1.0, 100, 100)
        assertTrue(read.rows.first < visible.rows.first && read.rows.last > visible.rows.last)
        assertTrue(read.columns.first < visible.columns.first && read.columns.last > visible.columns.last)
    }

    @Test fun renderRangeStopsAtTheLastCellOnASparseSheet() {
        val position = SpreadsheetPosition(row = 1_048_575.0, column = 16_383.0)
        val visible = SpreadsheetGridMath.visibleCells(position, 1080.0, 1800.0, 3.0, 1_048_576, 16_384)
        assertEquals(1_048_576..1_048_576, visible.rows)
        assertEquals(16_383..16_383, visible.columns)
    }

    @Test fun panningTowardEarlierRowsStopsAtRowOne() {
        val after = SpreadsheetGridMath.transform(SpreadsheetPosition(row = 3.0),
            300.0, 200.0, 300.0, 500.0, 1.0, 800.0, 1.0, 100, 10)
        assertEquals(0.0, after.row, 0.0)
    }

    @Test fun panningTowardEarlierColumnsStopsAtColumnA() {
        val after = SpreadsheetGridMath.transform(SpreadsheetPosition(column = 1.0),
            200.0, 300.0, 500.0, 300.0, 1.0, 800.0, 1.0, 100, 10)
        assertEquals(0.0, after.column, 0.0)
    }

    @Test fun panningPastTheLastUsedRowStopsAtTheLastRow() {
        val after = SpreadsheetGridMath.transform(SpreadsheetPosition(),
            300.0, 500.0, 300.0, 200.0, 1.0, 800.0, 1.0, 2, 10)
        assertEquals(1.0, after.row, 0.0)
    }

    @Test fun movingPinchKeepsLogicalCellUnderFingers() {
        val before = SpreadsheetPosition(1.5, 120.25, 50.5)
        val oldX = 440.0; val oldY = 580.0
        val after = SpreadsheetGridMath.transform(before, oldX, oldY, oldX + 32.0, oldY - 41.0, 1.4, 900.0, 2.0, 1_048_576, 16_384)
        assertEquals(SpreadsheetGridMath.logicalX(before, oldX, 2.0), SpreadsheetGridMath.logicalX(after, oldX + 32.0, 2.0), 0.000001)
        assertEquals(SpreadsheetGridMath.logicalY(before, oldY, 2.0), SpreadsheetGridMath.logicalY(after, oldY - 41.0, 2.0), 0.000001)
        assertEquals(2.1, after.zoom, 0.000001)
    }

    @Test fun pinchInEmptySpaceKeepsTheOnlyRowAnchored() {
        val before = SpreadsheetPosition()
        val after = SpreadsheetGridMath.transform(before, 650.0, 450.0, 650.0, 450.0, 2.0, 1000.0, 1.0, 1, 1)
        assertEquals(SpreadsheetGridMath.logicalX(before, 650.0, 1.0), SpreadsheetGridMath.logicalX(after, 650.0, 1.0), 0.000001)
        assertEquals(0.0, after.row, 0.0)
        assertEquals(2.0, after.zoom, 0.0)
    }

    @Test fun zoomLimitsDoNotResetPosition() {
        val before = SpreadsheetPosition(4.0, 940_000.75, 16_000.25)
        val after = SpreadsheetGridMath.transform(before, 400.0, 500.0, 400.0, 500.0, 2.0, 1080.0, 3.0, 1_048_576, 16_384)
        assertEquals(before, after)
    }

    @Test fun scrubberUsesRowAnchorsAndTrueEndpointsWithoutIntProducts() {
        assertEquals(1, SpreadsheetGridMath.rowForProgress(0.0, 1_048_576))
        assertEquals(1_048_576, SpreadsheetGridMath.rowForProgress(1.0, 1_048_576))
        assertEquals(100, SpreadsheetGridMath.percentage(1_048_575.0, 1_048_576))
        assertEquals(0, SpreadsheetGridMath.percentage(0.0, 0))
        assertEquals(50, SpreadsheetGridMath.percentage(524_287.5, 1_048_576))
    }

    @Test fun restoringAfterSameDocumentShrinksAlwaysKeepsARealCellVisible() {
        val restored = SpreadsheetGridMath.restore(SpreadsheetPosition(3.0, 900_000.25, 15_000.5), 1080.0, 3.0, 1, 1)
        assertEquals(3.0, restored.zoom, 0.0)
        assertEquals(0.0, restored.row, 0.0)
        assertEquals(0.0, restored.column, 0.0)
        assertEquals(SpreadsheetPosition(2.0, 100.25, 5.5), SpreadsheetGridMath.restore(SpreadsheetPosition(2.0, 100.25, 5.5), 1080.0, 3.0, 1000, 100))
    }

    @Test fun emptyExtentsHaveNoBackendWindow() {
        assertTrue(SpreadsheetGridMath.window(SpreadsheetPosition(), 800.0, 1000.0, 2.0, 0, 0).rows.isEmpty())
    }
}
