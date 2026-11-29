package com.allvie.app.ui.screen.viewer

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DragIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

@Composable
internal fun PdfPageScrubber(
    currentPage: Int,
    pageCount: Int,
    onSeek: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    if (pageCount < 1) return
    var dragging by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf(0f) }
    val seek by rememberUpdatedState(onSeek)
    val latestPage by rememberUpdatedState(currentPage)
    val page = if (dragging) pdfPageForProgress(progress, pageCount) else currentPage.coerceIn(0, pageCount - 1)
    val position = if (dragging) progress else if (pageCount > 1) page.toFloat() / (pageCount - 1) else 0f
    BoxWithConstraints(modifier.fillMaxHeight().width(126.dp)) {
        val travelPx = with(LocalDensity.current) { (maxHeight - 48.dp).coerceAtLeast(0.dp).toPx() }
        Box(Modifier.align(Alignment.CenterEnd).padding(end = 23.dp).width(2.dp).fillMaxHeight().background(MaterialTheme.colorScheme.outline.copy(alpha = 0.18f)))
        Row(
            modifier = Modifier.align(Alignment.TopEnd).offset { IntOffset(0, (travelPx * position).roundToInt()) },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.surfaceContainerHighest,
                contentColor = MaterialTheme.colorScheme.onSurface,
                shadowElevation = 2.dp,
                modifier = Modifier.height(28.dp).testTag("pdf-page-counter")
            ) {
                Box(Modifier.padding(horizontal = 8.dp), contentAlignment = Alignment.Center) {
                    Text("${page + 1}/$pageCount", style = MaterialTheme.typography.labelSmall)
                }
            }
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.surfaceContainerHighest,
                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                shadowElevation = 3.dp,
                modifier = Modifier.size(48.dp).testTag("pdf-page-handle")
                    .semantics {
                        contentDescription = "PDF page ${page + 1} of $pageCount. Drag to change page."
                        progressBarRangeInfo = ProgressBarRangeInfo(page.toFloat(), 0f..(pageCount - 1).toFloat(), (pageCount - 2).coerceAtLeast(0))
                        setProgress { target -> seek(target.roundToInt().coerceIn(0, pageCount - 1)); true }
                    }
                    .pointerInput(pageCount, travelPx) {
                        detectVerticalDragGestures(
                            onDragStart = {
                                progress = if (pageCount > 1) latestPage.toFloat() / (pageCount - 1) else 0f
                                dragging = true
                            },
                            onDragCancel = { dragging = false },
                            onDragEnd = { seek(pdfPageForProgress(progress, pageCount)); dragging = false }
                        ) { change, delta ->
                            change.consume()
                            if (travelPx > 0f) progress = (progress + delta / travelPx).coerceIn(0f, 1f)
                            seek(pdfPageForProgress(progress, pageCount))
                        }
                    }
            ) {
                Box(contentAlignment = Alignment.Center) { Icon(Icons.Rounded.DragIndicator, contentDescription = null) }
            }
        }
    }
}
