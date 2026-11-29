package com.allvie.app.ui.screen.viewer

import com.allvie.app.data.repository.SpreadsheetCell
import com.allvie.app.data.repository.SpreadsheetSheet
import com.allvie.app.data.repository.SpreadsheetWindow
import com.allvie.app.data.repository.XlsxWindowLimitException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.util.ArrayDeque

internal data class LoadedSpreadsheetWindow(
    val bounds: SpreadsheetViewportWindow,
    val cells: Map<Long, SpreadsheetCell>,
    val retainedBytes: Long,
    val sheet: SpreadsheetSheet? = null,
    val tailError: String? = null
)

private const val MAX_CACHED_PREVIEW_BYTES = 8L * 1024 * 1024
private const val MAX_CACHED_PREVIEW_WINDOWS = 64

internal fun SpreadsheetViewportWindow.covers(other: SpreadsheetViewportWindow): Boolean =
    other.rows.first in rows && other.rows.last in rows &&
        other.columns.first in columns && other.columns.last in columns

/** Newest windows first. The window count also bounds sparse and entirely blank windows. */
internal fun List<LoadedSpreadsheetWindow>.cachePreview(window: LoadedSpreadsheetWindow): List<LoadedSpreadsheetWindow> = buildList {
    var bytesLeft = MAX_CACHED_PREVIEW_BYTES - window.retainedBytes
    add(window)
    for (previous in this@cachePreview) {
        if (size == MAX_CACHED_PREVIEW_WINDOWS) break
        if (window.bounds.covers(previous.bounds)) continue
        if (previous.retainedBytes > bytesLeft) break
        add(previous)
        bytesLeft -= previous.retainedBytes
    }
}

/** One cancellable worker, bounded DFS stack, and preview-only aggregation, never full-value merging. */
internal suspend fun loadSpreadsheetPreviewWindow(
    sheetId: String,
    bounds: SpreadsheetViewportWindow,
    load: suspend (String, IntRange, IntRange) -> SpreadsheetWindow
): LoadedSpreadsheetWindow {
    require(bounds.rows.count() <= 128 && bounds.columns.count() <= 64)
    val pending = ArrayDeque<SpreadsheetViewportWindow>().apply { add(bounds) }
    val previews = HashMap<Long, SpreadsheetCell>()
    val maxCells = bounds.rows.count().toLong() * bounds.columns.count().toLong()
    val previewChars = ((4L * 1024L * 1024L / maxCells.coerceAtLeast(1L) - 224L) / 2L).toInt().coerceIn(0, 256)
    var retainedBytes = 0L
    var sheet: SpreadsheetSheet? = null
    var tailError: String? = null
    while (pending.isNotEmpty()) {
        currentCoroutineContext().ensureActive()
        val part = pending.removeLast()
        try {
            // The full response goes out of scope before the next partition is loaded.
            val response = load(sheetId, part.rows, part.columns)
            check(response.sheetId == sheetId) { "The loaded cells did not match the selected sheet." }
            response.sheet?.let {
                check(it.id == sheetId) { "The loaded sheet progress did not match the selected sheet." }
                sheet = it
            }
            check(response.firstRow <= part.rows.first && response.lastRow >= part.rows.last &&
                response.firstColumn <= part.columns.first && response.lastColumn >= part.columns.last) {
                "The requested cells were not fully loaded. Try again."
            }
            tailError = response.tailError ?: tailError
            for (cell in response.cells) {
                currentCoroutineContext().ensureActive()
                if (cell.row !in part.rows || cell.column !in part.columns) continue
                val key = spreadsheetCellKey(cell.row, cell.column)
                if (previews.containsKey(key)) continue
                val preview = cell.copy(value = cell.value.take(previewChars), rawValue = "", formula = null,
                    horizontalAlignment = cell.horizontalAlignment?.take(16))
                val cost = 192L + preview.value.length.toLong() * 2L + (preview.horizontalAlignment?.length ?: 0).toLong() * 2L
                check(retainedBytes + cost <= 4L * 1024L * 1024L) { "The visible cell previews exceed the safe memory limit. Zoom in to view fewer cells." }
                previews[key] = preview
                retainedBytes += cost
            }
        } catch (quota: XlsxWindowLimitException) {
            val rowCount = part.rows.count()
            val columnCount = part.columns.count()
            if (rowCount <= 1 && columnCount <= 1) throw quota
            if (rowCount >= columnCount && rowCount > 1) {
                val middle = part.rows.first + (rowCount - 1) / 2
                pending.add(SpreadsheetViewportWindow((middle + 1)..part.rows.last, part.columns))
                pending.add(SpreadsheetViewportWindow(part.rows.first..middle, part.columns))
            } else {
                val middle = part.columns.first + (columnCount - 1) / 2
                pending.add(SpreadsheetViewportWindow(part.rows, (middle + 1)..part.columns.last))
                pending.add(SpreadsheetViewportWindow(part.rows, part.columns.first..middle))
            }
        }
    }
    // Only completely successful coverage is advertised as loaded; missing entries then really are blank.
    return LoadedSpreadsheetWindow(bounds, previews, retainedBytes, sheet, tailError)
}
