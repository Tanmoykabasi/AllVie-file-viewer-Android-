package com.allvie.app.ui.screen.viewer

import com.allvie.app.data.repository.SpreadsheetWindow

/** Reload one cell so the clipboard gets the full value, not the grid preview. */
internal suspend fun loadSpreadsheetCellValue(
    sheetId: String,
    address: SpreadsheetAddress,
    load: suspend (String, IntRange, IntRange) -> SpreadsheetWindow
): String {
    val response = load(sheetId, address.row..address.row, address.column..address.column)
    check(response.sheetId == sheetId && address.row in response.firstRow..response.lastRow &&
        address.column in response.firstColumn..response.lastColumn) {
        "The selected cell was not fully loaded."
    }
    return response.cells.firstOrNull { it.row == address.row && it.column == address.column }?.value.orEmpty()
}
