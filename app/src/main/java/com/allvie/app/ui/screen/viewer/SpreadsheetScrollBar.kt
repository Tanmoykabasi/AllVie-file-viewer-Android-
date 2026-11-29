package com.allvie.app.ui.screen.viewer

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DragIndicator
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

@Composable
internal fun SpreadsheetScrollBar(
    viewport: State<SpreadsheetPosition>,
    gridSize: SpreadsheetGridSize,
    rowCount: Int,
    visible: Boolean,
    onSeek: (Int) -> Unit,
    onInteraction: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    approximate: Boolean = false,
    showRow: Boolean = false
) {
    val latestSeek by rememberUpdatedState(onSeek)
    val latestInteraction by rememberUpdatedState(onInteraction)
    val rowOffset by remember(viewport) { derivedStateOf { viewport.value.row } }
    val latestRowCount by rememberUpdatedState(rowCount)
    var dragging by remember { mutableStateOf(false) }
    var dragProgress by remember { mutableStateOf(0.0) }
    var focused by remember { mutableStateOf(false) }
    val position = if (dragging) dragProgress else if (rowCount > 1) (rowOffset / (rowCount - 1.0)).coerceIn(0.0, 1.0) else 0.0
    val percentage = (position * 100.0).roundToInt()
    val currentRow = if (dragging) SpreadsheetGridMath.rowForProgress(position, rowCount) else rowOffset.toInt().coerceAtLeast(0) + 1
    val bubble = when {
        showRow -> "Row $currentRow"
        approximate -> "~$percentage%"
        else -> "$percentage%"
    }
    val bubbleWidth = if (showRow) 96.dp else 54.dp
    val shown = visible || dragging || focused
    BoxWithConstraints(modifier.fillMaxHeight().width(bubbleWidth + 52.dp)) {
        val travel = with(LocalDensity.current) { (maxHeight - 48.dp).coerceAtLeast(0.dp).toPx().toDouble() }
        Box(Modifier.align(Alignment.CenterEnd).padding(end = 23.dp).width(2.dp).fillMaxHeight()
            .alpha(if (shown) 1f else 0f).background(MaterialTheme.colorScheme.outline.copy(alpha = .18f)))
        Row(Modifier.align(Alignment.TopEnd).offset { IntOffset(0, (travel * position).roundToInt()) },
            horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
            if (shown) {
                Surface(shape = CircleShape, color = MaterialTheme.colorScheme.surfaceContainerHighest,
                    shadowElevation = 2.dp, modifier = Modifier.requiredWidth(bubbleWidth).height(28.dp)) {
                    Box(contentAlignment = Alignment.Center) {
                        Text(bubble, style = MaterialTheme.typography.labelSmall, maxLines = 1, modifier = Modifier.testTag("spreadsheet-percentage"))
                    }
                }
            }
            Surface(shape = CircleShape, color = MaterialTheme.colorScheme.surfaceContainerHighest,
                contentColor = MaterialTheme.colorScheme.onSurfaceVariant, shadowElevation = 3.dp,
                modifier = Modifier.size(48.dp).alpha(if (shown) 1f else 0f)
                    .then(if (focused) Modifier.border(2.dp, MaterialTheme.colorScheme.primary, CircleShape) else Modifier)
                    .testTag("spreadsheet-scroll-handle")
                    .semantics {
                        contentDescription = "Spreadsheet row position. Drag or use arrow and page keys to seek."
                        stateDescription = when {
                            showRow -> "Row $currentRow. Total rows not yet known."
                            approximate -> "Approximately $percentage percent, row $currentRow."
                            else -> "$percentage percent, row $currentRow of $rowCount"
                        }
                        progressBarRangeInfo = if (showRow) {
                            ProgressBarRangeInfo(currentRow.coerceIn(1, rowCount).toFloat(), 1f..rowCount.toFloat())
                        } else ProgressBarRangeInfo(percentage.toFloat(), 0f..100f)
                        setProgress { target ->
                            latestInteraction(false)
                            latestSeek(if (showRow) target.roundToInt().coerceIn(1, rowCount)
                                else SpreadsheetGridMath.rowForProgress(target.toDouble() / 100.0, rowCount))
                            true
                        }
                    }
                    .onFocusChanged { focused = it.isFocused }
                    .onKeyEvent { event ->
                        if (event.type != KeyEventType.KeyDown) false else {
                            val viewportPosition = viewport.value
                        val current = viewportPosition.row.toLong() + 1L
                        val pageRows = (gridSize.height / (SpreadsheetGridMath.ROW_DP * gridSize.density * viewportPosition.zoom)).toInt().coerceAtLeast(1)
                            val target = when (event.key) {
                                Key.DirectionUp, Key.DirectionLeft -> current - 1L
                                Key.DirectionDown, Key.DirectionRight -> current + 1L
                                Key.PageUp -> current - pageRows.coerceAtLeast(1).toLong()
                                Key.PageDown -> current + pageRows.coerceAtLeast(1).toLong()
                                Key.MoveHome -> 1L
                                Key.MoveEnd -> rowCount.toLong()
                                else -> null
                            }
                            if (target == null) false else {
                                latestInteraction(false)
                                latestSeek(target.coerceIn(1L, rowCount.coerceAtLeast(1).toLong()).toInt())
                                true
                            }
                        }
                    }.focusable()
            ) { Box(contentAlignment = Alignment.Center) { Icon(Icons.Rounded.DragIndicator, contentDescription = null) } }
        }
        // Keep the touch target above the focusable handle and active after fading.
        Box(Modifier.align(Alignment.TopEnd).width(48.dp).fillMaxHeight().testTag("spreadsheet-scroll-track")
            .semantics { contentDescription = "Spreadsheet row seek track" }
            .pointerInput(travel) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    latestInteraction(true)
                    dragging = true
                    try {
                        fun seek(y: Float) {
                            dragProgress = ((y.toDouble() - 24.dp.toPx()) / travel.coerceAtLeast(1.0)).coerceIn(0.0, 1.0)
                            latestSeek(SpreadsheetGridMath.rowForProgress(dragProgress, latestRowCount))
                        }
                        seek(down.position.y)
                        down.consume()
                        do {
                            val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                            seek(change.position.y)
                            change.consume()
                        } while (change.pressed)
                    } finally {
                        dragging = false
                        latestInteraction(false)
                    }
                }
            }
        )
    }
}
