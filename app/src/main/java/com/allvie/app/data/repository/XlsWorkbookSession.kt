package com.allvie.app.data.repository

import android.content.Context
import android.net.Uri
import com.allvie.app.util.DocumentLimits
import java.io.File
import java.io.IOException
import java.util.TreeMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.apache.poi.hssf.record.BOFRecord
import org.apache.poi.hssf.record.BoundSheetRecord
import org.apache.poi.hssf.record.FilePassRecord
import org.apache.poi.hssf.record.MulBlankRecord
import org.apache.poi.hssf.record.MulRKRecord
import org.apache.poi.hssf.record.RecordInputStream
import org.apache.poi.hssf.record.SSTRecord
import org.apache.poi.hssf.usermodel.HSSFCell
import org.apache.poi.hssf.usermodel.HSSFWorkbook
import org.apache.poi.poifs.filesystem.POIFSFileSystem
import org.apache.poi.ss.usermodel.CellType
import org.apache.poi.ss.usermodel.FillPatternType
import org.apache.poi.ss.usermodel.FormulaError
import org.apache.poi.ss.usermodel.IndexedColors
import org.apache.poi.ss.usermodel.SheetVisibility
import org.apache.poi.util.LittleEndian

/** A bounded, read-only snapshot of an Excel 97–2003 workbook. No formulas or macros are executed. */
internal class XlsWorkbookSession private constructor(
    val workbook: SpreadsheetWorkbook,
    private val sheets: Map<String, Sheet>
) {
    private data class Sheet(val metadata: SpreadsheetSheet, val rows: java.util.NavigableMap<Int, List<SpreadsheetCell>>)

    suspend fun loadSheet(id: String): SpreadsheetSheet = sheet(id).metadata

    suspend fun loadWindow(id: String, rows: IntRange, columns: IntRange): SpreadsheetWindow = withContext(Dispatchers.IO) {
        require(!rows.isEmpty() && rows.first >= 1 && rows.last <= MAX_ROWS) { "Invalid XLS row window." }
        require(!columns.isEmpty() && columns.first >= 0 && columns.last < MAX_COLUMNS) { "Invalid XLS column window." }
        val selected = sheet(id)
        val cells = ArrayList<SpreadsheetCell>()
        var bytes = 0L
        for (row in selected.rows.subMap(rows.first, true, rows.last, true).values) {
            ensureActive()
            for (cell in row) {
                if (cell.column !in columns) continue
                bytes += XlsxCellCodec.decodedBytes(cell)
                if (bytes > XlsxLimits.RESULT_BYTES || cells.size >= XlsxLimits.RESULT_CELLS) {
                    throw XlsxWindowLimitException("XLS window exceeds the preview quota. Request a smaller window.")
                }
                cells.add(cell)
            }
        }
        SpreadsheetWindow(id, rows.first, rows.last, columns.first, columns.last, cells)
    }

    suspend fun search(id: String, query: String, limit: Int): List<SpreadsheetCell> = withContext(Dispatchers.IO) {
        require(query.length in 1..4096 && limit in 1..1000) { "Invalid XLS search request." }
        val job = currentCoroutineContext()
        val check = { job.ensureActive() }
        val matcher = XlsxTextMatcher(query, check)
        val results = ArrayList<SpreadsheetCell>()
        var bytes = 0L
        for (row in sheet(id).rows.values) {
            for (cell in row) {
                check()
                if (!matcher.contains(cell.value, check)) continue
                bytes += XlsxCellCodec.decodedBytes(cell)
                require(bytes <= XlsxLimits.RESULT_BYTES) { "XLS search results exceed the preview quota." }
                results.add(cell)
                if (results.size == limit) return@withContext results
            }
        }
        results
    }

    private fun sheet(id: String): Sheet = sheets[id] ?: throw IOException("XLS sheet not found.")

    companion object {
        private const val MAX_ROWS = 65_536
        private const val MAX_COLUMNS = 256
        private const val MAX_SHEETS = 256
        private const val MAX_CELLS = 100_000
        private const val MAX_RECORDS = 200_000
        private const val MAX_MODEL_BYTES = 24L * 1024 * 1024
        private const val MAX_FILE_BYTES = DocumentLimits.MAX_OFFICE_ENTRY_BYTES

        suspend fun open(context: Context, uriString: String): XlsWorkbookSession = withContext(Dispatchers.IO) {
            val job = currentCoroutineContext()
            val staged = File.createTempFile("legacy-workbook-", ".xls", context.cacheDir)
            try {
                val uri = Uri.parse(uriString)
                val input = context.contentResolver.openInputStream(uri) ?: throw IOException("Unable to read this XLS workbook.")
                input.use { source -> staged.outputStream().use { target ->
                    DocumentLimits.copy(source, target, MAX_FILE_BYTES, checkCancelled = { job.ensureActive() })
                } }
                read(staged) { job.ensureActive() }
            } finally {
                staged.delete()
            }
        }

        internal fun read(file: File, check: () -> Unit = {}): XlsWorkbookSession {
            require(file.length() in 1L..MAX_FILE_BYTES) { "XLS workbook is empty or exceeds the 8 MiB reader limit." }
            return POIFSFileSystem(file, true).use { system ->
                validateRecords(system, check)
                HSSFWorkbook(system.root, false).use { source -> snapshot(source, check) }
            }
        }

        private fun validateRecords(system: POIFSFileSystem, check: () -> Unit) {
            val name = HSSFWorkbook.getWorkbookDirEntryName(system.root)
            system.createDocumentInputStream(name).use { input ->
                val records = RecordInputStream(input)
                val buffer = ByteArray(8_224)
                var recordCount = 0
                var sheetCount = 0
                var packedCells = 0
                while (records.hasNextRecord()) {
                    check()
                    records.nextRecord()
                    val length = records.remaining()
                    records.readFully(buffer, 0, length)
                    require(++recordCount <= MAX_RECORDS) { "XLS workbook contains too many records to preview safely." }
                    if (recordCount == 1 && (records.sid != BOFRecord.sid || length < 4 ||
                            LittleEndian.getUShort(buffer, 0) != 0x0600 || LittleEndian.getUShort(buffer, 2) != BOFRecord.TYPE_WORKBOOK)) {
                        throw IOException("Only Excel 97–2003 XLS workbooks are supported.")
                    }
                    when (records.sid) {
                        FilePassRecord.sid -> throw IOException("Password-protected XLS workbooks cannot be previewed.")
                        BoundSheetRecord.sid -> require(++sheetCount <= MAX_SHEETS) { "XLS workbook has too many sheets." }
                        SSTRecord.sid -> require(length >= 8 && LittleEndian.getUInt(buffer, 4) <= MAX_CELLS) {
                            "XLS workbook has too many shared strings."
                        }
                        MulBlankRecord.sid, MulRKRecord.sid -> {
                            val cellSize = if (records.sid == MulBlankRecord.sid) 2 else 6
                            require(length >= 6 + cellSize && (length - 6) % cellSize == 0) { "Invalid packed XLS cells." }
                            packedCells += (length - 6) / cellSize
                            require(packedCells <= MAX_CELLS) { "XLS workbook has too many packed cells." }
                        }
                    }
                }
                require(recordCount > 0 && sheetCount > 0) { "XLS workbook has no sheets." }
            }
        }

        private fun snapshot(source: HSSFWorkbook, check: () -> Unit): XlsWorkbookSession {
            val formatter = XlsxScalarFormatter(source.workbook.isUsing1904DateWindowing)
            val palette = source.customPalette
            var cellCount = 0
            var bytes = 0L
            fun color(index: Short): Long? {
                if (index == IndexedColors.AUTOMATIC.index) return null
                return palette.getColor(index)?.triplet?.let { rgb ->
                    0xFF000000L or (rgb[0].toLong() shl 16) or (rgb[1].toLong() shl 8) or rgb[2].toLong()
                }
            }
            val sheets = (0 until source.numberOfSheets).associate { index ->
                check()
                val native = source.getSheetAt(index)
                val rows = TreeMap<Int, List<SpreadsheetCell>>()
                var columns = 0
                for (row in native) {
                    check()
                    val cells = ArrayList<SpreadsheetCell>()
                    for (entry in row) {
                        check()
                        require(++cellCount <= MAX_CELLS) { "XLS workbook exceeds the 100,000-cell preview limit." }
                        val cell = entry as HSSFCell
                        val style = cell.cellStyle
                        val value = cell.previewValue(formatter)
                        val font = source.getFontAt(style.fontIndex)
                        val preview = SpreadsheetCell(row.rowNum + 1, cell.columnIndex, value, bold = font.bold,
                            foreground = color(font.color),
                            background = if (style.fillPattern == FillPatternType.SOLID_FOREGROUND) color(style.fillForegroundColor) else null,
                            horizontalAlignment = style.alignment.name)
                        bytes += XlsxCellCodec.decodedBytes(preview)
                        require(bytes <= MAX_MODEL_BYTES) { "XLS cell data exceeds the safe preview limit." }
                        columns = maxOf(columns, cell.columnIndex + 1)
                        cells.add(preview)
                    }
                    if (cells.isNotEmpty()) rows[row.rowNum + 1] = cells
                }
                val id = (index + 1).toString()
                val state = when (source.getSheetVisibility(index)) {
                    SheetVisibility.HIDDEN -> "hidden"
                    SheetVisibility.VERY_HIDDEN -> "veryHidden"
                    else -> "visible"
                }
                id to Sheet(SpreadsheetSheet(id, native.sheetName, state,
                    rowCount = if (rows.isEmpty()) 0 else rows.lastKey(), columnCount = columns), rows)
            }
            return XlsWorkbookSession(SpreadsheetWorkbook(sheets.values.map { it.metadata }), sheets)
        }

        private fun HSSFCell.previewValue(formatter: XlsxScalarFormatter): String {
            val type = if (cellType == CellType.FORMULA) cachedFormulaResultType else cellType
            return when (type) {
                CellType.STRING -> stringCellValue
                CellType.NUMERIC -> formatter.format(numericCellValue.toString(), cellStyle.dataFormat.toInt(), cellStyle.dataFormatString)
                CellType.BOOLEAN -> if (booleanCellValue) "TRUE" else "FALSE"
                CellType.ERROR -> FormulaError.forInt(errorCellValue).string
                else -> ""
            }
        }
    }
}
