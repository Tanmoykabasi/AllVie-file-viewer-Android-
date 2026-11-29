package com.allvie.app.data.repository

import java.io.Closeable
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import org.xmlpull.v1.XmlPullParser

/** Owns one resumable worksheet parser and its sparse disk records. No work happens between demands. */
internal class XlsxSheetReader private constructor(
    private val metadata: SpreadsheetSheet,
    private val styles: XlsxStyles,
    private val shared: XlsxSharedStrings?,
    private var xml: XlsxXml.Cursor?,
    val index: XlsxSheetIndex
) : Closeable {
    private class Pending(val row: Int, val column: Int, val type: XlsxCellType, val style: Int) {
        var valueSeen = false
        var formulaSeen = false
        var inlineSeen = false
        var ended = false
        val raw = StringBuilder()
        val formula = StringBuilder()
        val text = StringBuilder()
    }
    private data class ColumnStyle(val first: Int, val last: Int, val style: Int)
    private val columnStyles = ArrayList<ColumnStyle>()
    private var rowStyle: Int? = null
    private var current: Pending? = null
    private var row = 0
    private var previousRow = 0
    private var rowExplicit = false
    private var previousColumn = -1
    private var maxRow = 0
    private var maxColumn = 0
    private var frontier = 0
    private var estimatedRows: Int? = null
    private var completedRows = 0L
    private var dataSeen = false
    private var complete = false
    private var failure: IOException? = null

    val id get() = metadata.id
    fun snapshot() = metadata.copy(rowCount = maxRow, columnCount = maxColumn,
        indexedThroughRow = frontier, isComplete = complete, estimatedRowCount = estimatedRows)
    fun covers(targetRow: Int?) = complete || (targetRow != null && frontier >= targetRow)
    fun loadedCount(check: () -> Unit) = index.firstAtRow(frontier + 1, check)
    fun requireReadablePrefix() {
        if (frontier == 0) failure?.let { throw it }
    }

    fun prime(check: () -> Unit) {
        try {
            advance(PRIME_ROWS, check)
        } catch (problem: IOException) {
            // Priming is optional once the reader has a proven prefix. Further demand still sees the stored failure.
            if (frontier == 0) throw problem
        }
    }

    /** A target of null is explicit EOF demand. Each call spends at most one cooperative work slice. */
    fun advance(targetRow: Int?, check: () -> Unit) {
        if (covers(targetRow)) return
        failure?.let { throw it }
        val cursor = requireNotNull(xml)
        val startRows = completedRows
        val startCells = index.count
        val startRecords = index.recordBytes
        val startInput = cursor.bytesRead
        var tokens = 0
        try {
            while (!covers(targetRow)) {
                check()
                val cells = index.count - startCells
                val workBytes = cursor.bytesRead - startInput + index.recordBytes - startRecords + cells * XlsxSheetIndex.ENTRY_BYTES
                // A single parser token or atomic cell append can exceed a soft slice. Their hard XML/record limits still apply.
                if (completedRows - startRows >= SLICE_ROWS || cells >= SLICE_CELLS || workBytes >= SLICE_BYTES || tokens >= SLICE_TOKENS) return
                val ending = current?.takeIf { it.ended }
                if (ending != null) {
                    val cell = prepare(ending, check)
                    val bytes = XlsxCellCodec.encode(cell)
                    check()
                    index.append(cell, bytes)
                    current = null
                } else {
                    // Do not throw cancellation from inside the pull parser: it cannot resume a half-read token.
                    tokens++
                    if (!cursor.next(::event)) {
                        require(dataSeen && current == null) { "XLSX worksheet is missing a complete sheetData section." }
                        closeXml()
                        complete = true
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (problem: Exception) {
            val error = IOException("Could not read XLSX worksheet '${metadata.name}': ${problem.message ?: "invalid worksheet data"}", problem)
            failure = error
            current = null
            try { closeXml() } catch (closeFailure: Exception) { error.addSuppressed(closeFailure) }
            throw error
        }
    }

    private fun event(parser: XmlPullParser, path: List<String>, event: Int) {
        when (event) {
            XmlPullParser.START_TAG -> when (path.last()) {
                "dimension" -> if (path == DIMENSION && !dataSeen && estimatedRows == null) {
                    val ref = XlsxXml.attribute(parser, "ref")
                    // This is an optional hint only; observed rows and validated EOF are authoritative.
                    if (ref != null) estimatedRows = dimensionRows(ref)
                }
                "col" -> {
                    require(path == COLUMN && !dataSeen) { "Invalid XLSX column definition location." }
                    require(columnStyles.size < XlsxLimits.STYLES) { "XLSX column-style ranges exceed the 8192-entry quota." }
                    val first = int(XlsxXml.attribute(parser, "min") ?: error("XLSX column min is missing."), "column min") - 1
                    val last = int(XlsxXml.attribute(parser, "max") ?: error("XLSX column max is missing."), "column max") - 1
                    require(first in 0 until SpreadsheetCoordinates.MAX_COLUMNS && last in first until SpreadsheetCoordinates.MAX_COLUMNS &&
                        (columnStyles.isEmpty() || first > columnStyles.last().last)) { "Invalid, overlapping, or unordered XLSX column-style ranges." }
                    val style = XlsxXml.attribute(parser, "style")?.let { int(it, "column style") } ?: 0
                    styles.style(style)
                    columnStyles.add(ColumnStyle(first, last, style))
                }
                "sheetData" -> {
                    require(path == DATA && !dataSeen) { "Invalid/duplicate XLSX sheetData." }
                    dataSeen = true
                }
                "row" -> {
                    require(path == ROW) { "XLSX row is outside sheetData." }
                    val explicit = XlsxXml.attribute(parser, "r")
                    rowExplicit = explicit != null
                    row = explicit?.let { int(it, "row") } ?: (previousRow + 1)
                    require(row in 1..SpreadsheetCoordinates.MAX_ROWS && row > previousRow) { "Invalid, duplicate, or unordered XLSX row." }
                    previousColumn = -1
                    val customFormat = XlsxXml.attribute(parser, "customFormat")
                    require(customFormat == null || customFormat in listOf("0", "1", "false", "true")) { "Invalid XLSX row customFormat." }
                    val defaultStyle = XlsxXml.attribute(parser, "s")?.let { int(it, "row style") }
                    if (defaultStyle != null) styles.style(defaultStyle)
                    rowStyle = if (customFormat == "1" || customFormat == "true") defaultStyle ?: 0 else null
                    if (rowExplicit) observeRowHeader()
                }
                "c" -> {
                    require(path == CELL && current == null) { "XLSX cell is outside a row." }
                    val ref = XlsxXml.attribute(parser, "r")?.let { SpreadsheetCoordinates.reference(it) }
                        ?: CellReference(row, previousColumn + 1)
                    val identifiesRow = !rowExplicit && previousColumn == -1
                    if (identifiesRow) row = ref.row
                    require(row > previousRow && ref.row == row && ref.column in 0 until SpreadsheetCoordinates.MAX_COLUMNS && ref.column > previousColumn) {
                        "Invalid, mismatched, duplicate, or unordered XLSX cell coordinates."
                    }
                    val type = XlsxCellType.parse(XlsxXml.attribute(parser, "t") ?: "n")
                    val style = XlsxXml.attribute(parser, "s")?.let { int(it, "style") } ?: rowStyle ?: columnStyle(ref.column)
                    styles.style(style)
                    if (identifiesRow) observeRowHeader()
                    previousColumn = ref.column
                    maxColumn = maxOf(maxColumn, ref.column + 1)
                    current = Pending(row, ref.column, type, style)
                }
                "v" -> current?.let {
                    require(path == VALUE && !it.valueSeen) { "Invalid/duplicate XLSX cell value." }
                    it.valueSeen = true
                }
                "f" -> current?.let {
                    require(path == FORMULA && !it.formulaSeen) { "Invalid/duplicate XLSX cell formula." }
                    it.formulaSeen = true
                }
                "is" -> current?.let {
                    require(path == INLINE && !it.inlineSeen) { "Invalid/duplicate XLSX inline string." }
                    it.inlineSeen = true
                }
            }
            XmlPullParser.TEXT -> current?.let {
                when (path) {
                    VALUE -> XlsxXml.append(it.raw, parser.text)
                    FORMULA -> XlsxXml.append(it.formula, parser.text)
                    INLINE_TEXT, INLINE_RICH_TEXT -> XlsxXml.append(it.text, parser.text)
                }
            }
            XmlPullParser.END_TAG -> when (path) {
                ROW -> {
                    previousRow = row
                    maxRow = maxOf(maxRow, row)
                    frontier = row
                    completedRows++
                }
                CELL -> requireNotNull(current).ended = true
            }
        }
    }

    private fun observeRowHeader() {
        maxRow = maxOf(maxRow, row)
        // Only a real next row coordinate proves the gap; neither a dimension nor a request does.
        frontier = row - 1
    }

    private fun prepare(pending: Pending, check: () -> Unit): XlsxRawCell {
        require(!pending.inlineSeen || (pending.type == XlsxCellType.INLINE && !pending.valueSeen)) { "Ambiguous XLSX inline/cached value." }
        val raw = if (pending.type == XlsxCellType.INLINE) pending.text.toString() else pending.raw.toString()
        val cached = !pending.formulaSeen || when (pending.type) {
            XlsxCellType.STRING -> pending.valueSeen
            XlsxCellType.INLINE -> pending.inlineSeen
            else -> pending.valueSeen && raw.isNotBlank()
        }
        if (cached) when (pending.type) {
            XlsxCellType.INLINE, XlsxCellType.STRING -> XlsxStrings.validate(raw, check)
            XlsxCellType.SHARED -> if (pending.valueSeen) {
                val id = int(raw.trim(), "shared-string index")
                val table = shared ?: error("XLSX shared strings part is missing.")
                require(id in 0 until table.count) { "XLSX cell refers to a missing shared string." }
            }
            else -> Unit
        }
        return XlsxRawCell(pending.row, pending.column, pending.type, pending.style, raw,
            if (pending.formulaSeen) pending.formula.toString() else null, pending.valueSeen, cached)
    }

    private fun columnStyle(column: Int): Int {
        var low = 0; var high = columnStyles.size
        while (low < high) {
            val middle = (low + high) ushr 1
            if (columnStyles[middle].first <= column) low = middle + 1 else high = middle
        }
        return columnStyles.getOrNull(low - 1)?.takeIf { column <= it.last }?.style ?: 0
    }

    private fun closeXml() {
        val cursor = xml
        xml = null
        cursor?.close()
    }

    override fun close() { try { closeXml() } finally { index.close() } }

    companion object {
        const val PRIME_ROWS = 24
        private const val SLICE_ROWS = 24
        private const val SLICE_CELLS = 128
        private const val SLICE_BYTES = 128L * 1024
        private const val SLICE_TOKENS = 2_048
        private val DIMENSION = listOf("worksheet", "dimension")
        private val COLUMN = listOf("worksheet", "cols", "col")
        private val DATA = listOf("worksheet", "sheetData")
        private val ROW = DATA + "row"
        private val CELL = ROW + "c"
        private val VALUE = CELL + "v"
        private val FORMULA = CELL + "f"
        private val INLINE = CELL + "is"
        private val INLINE_TEXT = INLINE + "t"
        private val INLINE_RICH_TEXT = INLINE + listOf("r", "t")

        fun open(file: File, metadata: SpreadsheetSheet, styles: XlsxStyles, shared: XlsxSharedStrings?,
            recordsFile: File, indexFile: File, disk: XlsxDiskBudget): XlsxSheetReader {
            val cursor = XlsxXml.Cursor(file, "worksheet")
            try {
                return XlsxSheetReader(metadata, styles, shared, cursor, XlsxSheetIndex.open(recordsFile, indexFile, disk))
            } catch (problem: Throwable) {
                try { cursor.close() } catch (closeFailure: Exception) { problem.addSuppressed(closeFailure) }
                throw problem
            }
        }

        private fun dimensionRows(value: String): Int? {
            if (value.length > 21) return null
            val bounds = value.split(':', limit = 3)
            if (bounds.size > 2) return null
            return try {
                val start = SpreadsheetCoordinates.reference(bounds.first())
                val end = SpreadsheetCoordinates.reference(bounds.last())
                end.row.takeIf { it >= start.row && end.column >= start.column }
            } catch (_: IllegalArgumentException) { null }
        }

        private fun int(value: String, label: String): Int = value.toIntOrNull() ?: error("Invalid XLSX $label.")
    }
}
