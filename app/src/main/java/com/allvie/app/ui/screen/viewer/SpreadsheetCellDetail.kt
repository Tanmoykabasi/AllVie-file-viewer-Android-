package com.allvie.app.ui.screen.viewer

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics

private const val CELL_COPY_HOLD_MILLIS = 1500L

internal fun Modifier.spreadsheetCellCopy(
    sheetId: String,
    address: SpreadsheetAddress,
    onCopy: (SpreadsheetAddress) -> Unit
): Modifier = semantics {
    onLongClick(label = "Copy cell value") { onCopy(address); true }
}.pointerInput(sheetId, address) {
    awaitEachGesture {
        val down = awaitFirstDown()
        val held = withTimeoutOrNull(CELL_COPY_HOLD_MILLIS) {
            while (true) {
                val event = awaitPointerEvent()
                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                if (!change.pressed || change.isConsumed ||
                    event.changes.any { it.id != down.id && it.pressed } ||
                    (change.position - down.position).getDistance() > viewConfiguration.touchSlop) break
            }
            false
        } ?: true
        if (held) onCopy(address)
    }
}
