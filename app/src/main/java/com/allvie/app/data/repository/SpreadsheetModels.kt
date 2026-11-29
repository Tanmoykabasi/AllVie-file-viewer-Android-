package com.allvie.app.data.repository

/** Only the bounded window-result quota was exceeded; callers may split the request. */
class XlsxWindowLimitException(message: String) : java.io.IOException(message)

/** Read-only metadata. Rows are one-based; columns are zero-based. */
data class SpreadsheetWorkbook(
    val sheets: List<SpreadsheetSheet>,
    val notices: List<String> = emptyList()
)

data class SpreadsheetSheet(
    val id: String,
    val name: String,
    val state: String = "visible",
    val rowCount: Int = 0,
    val columnCount: Int = 0,
    /** All rows through this coordinate are known, including proved sparse gaps. */
    val indexedThroughRow: Int = rowCount,
    /** Session snapshots are complete only after worksheet XML validation reaches EOF. */
    val isComplete: Boolean = true,
    /** Optional dimension hint; never a cap on actual row extent. */
    val estimatedRowCount: Int? = null
)

data class SpreadsheetCell(
    val row: Int,
    val column: Int,
    val value: String,
    val rawValue: String = "",
    val formula: String? = null,
    val formulaResultAvailable: Boolean = true,
    val bold: Boolean = false,
    val foreground: Long? = null,
    val background: Long? = null,
    val horizontalAlignment: String? = null
)

data class SpreadsheetWindow(
    val sheetId: String,
    val firstRow: Int,
    val lastRow: Int,
    val firstColumn: Int,
    val lastColumn: Int,
    val cells: List<SpreadsheetCell>,
    val sheet: SpreadsheetSheet? = null,
    /** Requested rows are verified, but worksheet validation failed after the last legal row. */
    val tailError: String? = null
)
