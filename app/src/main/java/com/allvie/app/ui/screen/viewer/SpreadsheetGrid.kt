package com.allvie.app.ui.screen.viewer

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.allvie.app.data.repository.SpreadsheetSheet
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt

internal data class SpreadsheetGridSize(val width: Double = 0.0, val height: Double = 0.0, val density: Double = 1.0)
internal fun spreadsheetCellKey(row: Int, column: Int): Long = row.toLong() * SpreadsheetGridMath.MAX_COLUMNS.toLong() + column.toLong()

/** Only logical rows near the viewport and columns intersecting it are composed. */
@Composable
internal fun SpreadsheetGrid(
    sheet: SpreadsheetSheet,
    position: State<SpreadsheetPosition>,
    windows: List<LoadedSpreadsheetWindow>,
    onPosition: (SpreadsheetPosition) -> Unit,
    onSize: (SpreadsheetGridSize) -> Unit,
    onInteraction: (Boolean) -> Unit,
    onBlockedUpwardScroll: (Int) -> Unit,
    onCopyCell: (SpreadsheetAddress) -> Unit,
    modifier: Modifier = Modifier
) {
    val latestPosition by position
    val update by rememberUpdatedState(onPosition)
    val interact by rememberUpdatedState(onInteraction)
    val reportBlockedScroll by rememberUpdatedState(onBlockedUpwardScroll)
    val copyCell by rememberUpdatedState(onCopyCell)
    val zoom by remember(position) { derivedStateOf { position.value.zoom } }
    val sizeChanged by rememberUpdatedState(onSize)
    val colors = MaterialTheme.colorScheme
    val density = LocalDensity.current.density.toDouble()
    BoxWithConstraints(modifier.fillMaxSize().clipToBounds().background(colors.surface)
        .testTag("spreadsheet-grid")
        .semantics {
            contentDescription = "Spreadsheet grid, ${sheet.name}"
            collectionInfo = CollectionInfo(sheet.rowCount, sheet.columnCount)
            verticalScrollAxisRange = ScrollAxisRange({ latestPosition.row.toFloat() }, { (sheet.rowCount - 1).coerceAtLeast(0).toFloat() })
            horizontalScrollAxisRange = ScrollAxisRange({ latestPosition.column.toFloat() }, { (sheet.columnCount - 1).coerceAtLeast(0).toFloat() })
            val current = latestPosition
            stateDescription = "Row ${floor(current.row).toInt() + 1}, column ${SpreadsheetGridMath.columnLabel(floor(current.column).toInt())}; Zoom ${(current.zoom * 100.0).roundToInt()}%"
            scrollBy { x, y ->
                val before = latestPosition
                if (before.row == 0.0 && y < 0f) reportBlockedScroll(y.roundToInt())
                update(before.copy(row = before.row + y / (SpreadsheetGridMath.ROW_DP * density * before.zoom),
                    column = before.column + x / (SpreadsheetGridMath.COLUMN_DP * density * before.zoom)))
                interact(false); true
            }
        }
    ) {
        val size = SpreadsheetGridSize(with(LocalDensity.current) { maxWidth.toPx().toDouble() }, with(LocalDensity.current) { maxHeight.toPx().toDouble() }, density)
        LaunchedEffect(size) { sizeChanged(size) }
        val rowHeight = (SpreadsheetGridMath.ROW_DP * zoom).dp
        val columnWidth = (SpreadsheetGridMath.COLUMN_DP * zoom).dp
        val gutter = (SpreadsheetGridMath.GUTTER_DP * zoom).dp
        val rowPx = with(LocalDensity.current) { rowHeight.roundToPx() }
        val columnPx = SpreadsheetGridMath.COLUMN_DP * density * zoom
        val gutterPx = SpreadsheetGridMath.GUTTER_DP * density * zoom
        // Scroll fractions move existing cells in placement; only viewport edges change composition.
        val visible by remember(position, size, sheet.rowCount, sheet.columnCount) {
            derivedStateOf(structuralEqualityPolicy()) {
                SpreadsheetGridMath.visibleCells(position.value, size.width, size.height, density, sheet.rowCount, sheet.columnCount)
            }
        }
        val columns = visible.columns
        fun columnX(column: Int) = (gutterPx + (column - latestPosition.column) * columnPx).roundToInt()
        Box(Modifier.fillMaxSize().pointerInput(sheet.id, size) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                interact(true)
                var pair: Pair<PointerId, PointerId>? = null
                var panning = false
                var pinched = false
                var accumulated = Offset.Zero
                var blockedDrag = 0f
                // Pointer batches may arrive before recomposition updates rememberUpdatedState.
                var gesturePosition = latestPosition
                try {
                    do {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val pressed = event.changes.filter { it.pressed }
                        if (pressed.size >= 2) {
                            val oldPair = pair
                            val stable = oldPair != null && pressed.any { it.id == oldPair.first } && pressed.any { it.id == oldPair.second }
                            if (!stable) {
                                pair = pressed[0].id to pressed[1].id
                                pinched = true
                            } else {
                                val a = pressed.first { it.id == oldPair!!.first }
                                val b = pressed.first { it.id == oldPair!!.second }
                                if (a.previousPressed && b.previousPressed) {
                                    val previous = (a.previousPosition + b.previousPosition) / 2f
                                    val current = (a.position + b.position) / 2f
                                    val oldDistance = (a.previousPosition - b.previousPosition).getDistance()
                                    val newDistance = (a.position - b.position).getDistance()
                                    val factor = if (oldDistance > 1f) (newDistance / oldDistance).toDouble() else 1.0
                                    gesturePosition = SpreadsheetGridMath.transform(gesturePosition,
                                        previous.x.toDouble(), previous.y.toDouble(), current.x.toDouble(), current.y.toDouble(),
                                        factor, size.width, density, sheet.rowCount, sheet.columnCount)
                                    update(gesturePosition)
                                }
                            }
                            event.changes.forEach { it.consume() }
                        } else if (pressed.size == 1) {
                            pair = null
                            val change = pressed.first()
                            val delta = if (change.previousPressed) change.position - change.previousPosition else Offset.Zero
                            accumulated += delta
                            if (!panning && accumulated.getDistance() > viewConfiguration.touchSlop) panning = true
                            if (panning || pinched) {
                                if (change.previousPressed) {
                                    // A drag at row one can reveal viewer chrome without shifting the cells.
                                    if (gesturePosition.row == 0.0 && delta.y > 0f && !pinched) {
                                        blockedDrag += delta.y
                                        reportBlockedScroll(-blockedDrag.roundToInt())
                                    } else {
                                        blockedDrag = 0f
                                    }
                                    gesturePosition = SpreadsheetGridMath.transform(gesturePosition,
                                        change.previousPosition.x.toDouble(), change.previousPosition.y.toDouble(),
                                        change.position.x.toDouble(), change.position.y.toDouble(), 1.0,
                                        size.width, density, sheet.rowCount, sheet.columnCount)
                                    update(gesturePosition)
                                }
                                event.changes.forEach { it.consume() }
                            }
                        } else if (panning || pinched) event.changes.forEach { it.consume() }
                    } while (event.changes.any { it.pressed })
                } finally { interact(false) }
            }
        }) {
            Box(Modifier.fillMaxSize().padding(top = rowHeight).clipToBounds().testTag("spreadsheet-logical-rows").semantics {
                scrollToIndex { index -> update(latestPosition.copy(row = index.coerceIn(0, (sheet.rowCount - 1).coerceAtLeast(0)).toDouble())); true }
            }) {
                visible.rows.forEach { row -> key(row) {
                    Box(Modifier.offset { IntOffset(0, ((row - 1 - latestPosition.row) * rowPx).roundToInt()) }
                        .fillMaxWidth().height(rowHeight).clipToBounds()) {
                        val rowWindows = windows.filter { row in it.bounds.rows }
                        columns.forEach { column -> key(column) {
                            val loaded = rowWindows.firstOrNull { column in it.bounds.columns }
                            val cell = loaded?.cells?.get(spreadsheetCellKey(row, column))
                            val available = loaded != null
                            val label = SpreadsheetGridMath.label(row, column)
                            val background = cell?.background?.let { Color(it.toInt()) } ?: colors.surface
                            val foreground = cell?.foreground?.let { Color(it.toInt()) } ?: colors.onSurface
                            val align = when (cell?.horizontalAlignment?.lowercase(java.util.Locale.ROOT)) {
                                "right", "end" -> TextAlign.End
                                "center" -> TextAlign.Center
                                else -> TextAlign.Start
                            }
                            Box(Modifier.offset { IntOffset(columnX(column), 0) }.requiredWidth(columnWidth).fillMaxHeight()
                                .background(background).border(.5.dp, colors.outlineVariant)
                                .testTag("spreadsheet-cell-$label")
                                .semantics {
                                    contentDescription = "$label, ${if (available) cell?.value?.take(256).orEmpty().ifEmpty { "Blank" } else "Loading"}"
                                }
                                .then(if (available) Modifier.spreadsheetCellCopy(sheet.id, SpreadsheetAddress(row, column)) { copyCell(it) } else Modifier),
                                contentAlignment = Alignment.CenterStart) {
                                Text(if (available) cell?.value.orEmpty().take(4096) else "…", color = foreground,
                                    fontSize = (14.0 * zoom).sp, fontWeight = if (cell?.bold == true) FontWeight.Bold else FontWeight.Normal,
                                    textAlign = align, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.fillMaxWidth().padding(horizontal = (8.0 * zoom).dp))
                            }
                        } }
                        Box(Modifier.width(gutter).fillMaxHeight().background(colors.surfaceContainer)
                            .border(.5.dp, colors.outlineVariant).semantics { contentDescription = "Row $row" }, contentAlignment = Alignment.Center) {
                            Text(row.toString(), fontSize = (12.0 * zoom).sp, color = colors.onSurfaceVariant, maxLines = 1)
                        }
                    }
                } }
            }
            // Frozen column header uses the same x equation as every data row.
            Box(Modifier.fillMaxWidth().height(rowHeight).background(colors.surfaceContainer).clipToBounds()) {
                columns.forEach { column -> key(column) {
                    Box(Modifier.offset { IntOffset(columnX(column), 0) }.requiredWidth(columnWidth).fillMaxHeight()
                        .background(colors.surfaceContainer).border(.5.dp, colors.outlineVariant)
                        .semantics { heading(); contentDescription = "Column ${SpreadsheetGridMath.columnLabel(column)}" }, contentAlignment = Alignment.Center) {
                        Text(SpreadsheetGridMath.columnLabel(column), fontSize = (12.0 * zoom).sp, color = colors.onSurfaceVariant)
                    }
                } }
                Box(Modifier.width(gutter).fillMaxHeight().background(colors.surfaceContainerHighest).border(.5.dp, colors.outlineVariant), contentAlignment = Alignment.Center) {
                    Text("#", color = colors.onSurfaceVariant, fontSize = (12.0 * zoom).sp)
                }
            }
        }
    }
}
