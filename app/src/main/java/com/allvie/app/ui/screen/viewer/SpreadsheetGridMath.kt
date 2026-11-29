package com.allvie.app.ui.screen.viewer

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToInt

internal data class SpreadsheetAddress(val row: Int, val column: Int)
internal data class SpreadsheetPosition(val zoom: Double = 1.0, val row: Double = 0.0, val column: Double = 0.0)
internal data class SpreadsheetViewportWindow(val rows: IntRange, val columns: IntRange)

/** Logical offsets avoid converting a million-row sheet to an overflowing pixel Int. */
internal object SpreadsheetGridMath {
    const val MAX_ROWS = 1_048_576
    const val MAX_COLUMNS = 16_384
    const val ROW_DP = 36.0
    const val COLUMN_DP = 120.0
    const val GUTTER_DP = 44.0

    fun columnLabel(column: Int): String {
        var remaining = column.coerceIn(0, MAX_COLUMNS - 1) + 1
        return buildString {
            while (remaining > 0) {
                remaining--
                append(('A'.code + remaining % 26).toChar())
                remaining /= 26
            }
        }.reversed()
    }

    fun label(row: Int, column: Int) = "${columnLabel(column)}$row"
    fun logicalX(position: SpreadsheetPosition, x: Double, density: Double) = position.column +
        (x - GUTTER_DP * density * position.zoom) / (COLUMN_DP * density * position.zoom)
    fun logicalY(position: SpreadsheetPosition, y: Double, density: Double) = position.row +
        (y - ROW_DP * density * position.zoom) / (ROW_DP * density * position.zoom)

    fun transform(
        before: SpreadsheetPosition, oldX: Double, oldY: Double, newX: Double, newY: Double,
        factor: Double, width: Double, density: Double, rows: Int, columns: Int
    ): SpreadsheetPosition {
        val zoom = (before.zoom * factor).coerceIn(1.0, 4.0)
        val x = logicalX(before, oldX, density) - (newX - GUTTER_DP * density * zoom) / (COLUMN_DP * density * zoom)
        val y = logicalY(before, oldY, density) - (newY - ROW_DP * density * zoom) / (ROW_DP * density * zoom)
        return clamp(SpreadsheetPosition(zoom, y, x), width, density, rows, columns)
    }

    fun clamp(position: SpreadsheetPosition, width: Double, density: Double, rows: Int, columns: Int): SpreadsheetPosition {
        val zoom = position.zoom.takeIf { it.isFinite() }?.coerceIn(1.0, 4.0) ?: 1.0
        val safeDensity = density.coerceAtLeast(0.1)
        val spanX = max(1.0, width / (COLUMN_DP * safeDensity * zoom))
        // Preserve pinch focus beyond the last column on narrow sheets, but keep column A flush.
        val x = position.column.takeIf { it.isFinite() } ?: 0.0
        val y = position.row.takeIf { it.isFinite() } ?: 0.0
        return SpreadsheetPosition(zoom,
            y.coerceIn(0.0, (rows.coerceIn(0, MAX_ROWS) - 1).coerceAtLeast(0).toDouble()),
            x.coerceIn(0.0, max(spanX, columns.coerceIn(0, MAX_COLUMNS) - 1.0)))
    }

    /** Restoration also clamps the horizontal gesture margin to real extents. */
    fun restore(position: SpreadsheetPosition, width: Double, density: Double, rows: Int, columns: Int): SpreadsheetPosition {
        val safe = clamp(position, width, density, rows, columns)
        return safe.copy(column = safe.column.coerceAtMost((columns.coerceIn(0, MAX_COLUMNS) - 1).coerceAtLeast(0).toDouble()))
    }

    fun visibleCells(position: SpreadsheetPosition, width: Double, height: Double, density: Double, rows: Int, columns: Int): SpreadsheetViewportWindow {
        val rowPixels = (ROW_DP * density * position.zoom).roundToInt().coerceAtLeast(1)
        val columnPixels = COLUMN_DP * density * position.zoom
        val firstRow = floor(position.row).toInt() + 1
        val firstColumn = floor(position.column).toInt()
        val lastRow = ceil(position.row + max(0.0, height - rowPixels) / rowPixels).toInt()
        val lastColumn = ceil(position.column + max(0.0, width - GUTTER_DP * density * position.zoom) / columnPixels).toInt() - 1
        return SpreadsheetViewportWindow(
            firstRow..minOf(lastRow, rows, firstRow + 127),
            firstColumn..minOf(lastColumn, columns - 1, firstColumn + 63)
        )
    }

    fun window(position: SpreadsheetPosition, width: Double, height: Double, density: Double, rows: Int, columns: Int): SpreadsheetViewportWindow {
        val rowCount = rows.coerceIn(0, MAX_ROWS)
        val columnCount = columns.coerceIn(0, MAX_COLUMNS)
        if (rowCount == 0 || columnCount == 0) return SpreadsheetViewportWindow(IntRange.EMPTY, IntRange.EMPTY)
        val rowPixels = ROW_DP * density * position.zoom
        val columnPixels = COLUMN_DP * density * position.zoom
        val firstRow = (floor(position.row).toLong() + 1L - 2L).coerceIn(1L, rowCount.toLong()).toInt()
        val firstColumn = (floor(position.column).toLong() - 2L).coerceIn(0L, columnCount.toLong() - 1L).toInt()
        val rowEnd = (ceil(position.row + max(0.0, height - rowPixels) / rowPixels).toLong() + 3L)
            .coerceIn(firstRow.toLong(), minOf(rowCount.toLong(), firstRow.toLong() + 127L)).toInt()
        val columnEnd = (ceil(position.column + max(0.0, width - GUTTER_DP * density * position.zoom) / columnPixels).toLong() + 2L)
            .coerceIn(firstColumn.toLong(), minOf(columnCount.toLong() - 1L, firstColumn.toLong() + 63L)).toInt()
        return SpreadsheetViewportWindow(firstRow..rowEnd, firstColumn..columnEnd)
    }

    fun rowForProgress(progress: Double, rows: Int): Int =
        (1L + (progress.coerceIn(0.0, 1.0) * (rows.coerceIn(1, MAX_ROWS) - 1L)).toLong())
            .coerceIn(1L, rows.coerceIn(1, MAX_ROWS).toLong()).toInt()

    fun percentage(rowOffset: Double, rows: Int): Int =
        if (rows <= 1) 0 else (100.0 * (rowOffset / (rows.coerceAtMost(MAX_ROWS) - 1.0)).coerceIn(0.0, 1.0)).roundToInt()
}
