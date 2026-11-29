package com.allvie.app.data.repository

import android.content.Context
import android.net.Uri
import com.allvie.app.util.CsvPreview
import com.allvie.app.util.DocumentLimits
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** A bounded CSV snapshot exposed as one read-only spreadsheet. */
internal class CsvWorkbookSession private constructor(private val rows: List<List<String>>) {
    private val sheet = SpreadsheetSheet("1", "Sheet 1", rowCount = rows.size,
        columnCount = rows.maxOfOrNull { it.size } ?: 0)
    val workbook = SpreadsheetWorkbook(listOf(sheet))

    suspend fun loadSheet(id: String): SpreadsheetSheet {
        require(id == sheet.id) { "CSV sheet not found." }
        return sheet
    }

    suspend fun loadWindow(id: String, rows: IntRange, columns: IntRange): SpreadsheetWindow = withContext(Dispatchers.IO) {
        loadSheet(id)
        require(!rows.isEmpty() && rows.first >= 1 && !columns.isEmpty() && columns.first >= 0) { "Invalid CSV cell window." }
        val cells = ArrayList<SpreadsheetCell>()
        for (row in rows.first..minOf(rows.last, sheet.rowCount)) {
            ensureActive()
            val values = this@CsvWorkbookSession.rows[row - 1]
            for (column in columns.first..minOf(columns.last, values.lastIndex)) {
                val value = values[column]
                if (value.isEmpty()) continue
                if (cells.size >= XlsxLimits.RESULT_CELLS) {
                    throw XlsxWindowLimitException("CSV window exceeds the preview quota. Request a smaller window.")
                }
                cells.add(SpreadsheetCell(row, column, value))
            }
        }
        SpreadsheetWindow(id, rows.first, rows.last, columns.first, columns.last, cells)
    }

    suspend fun search(id: String, query: String, limit: Int): List<SpreadsheetCell> = withContext(Dispatchers.IO) {
        loadSheet(id)
        require(query.length in 1..4096 && limit in 1..1000) { "Invalid CSV search request." }
        val job = currentCoroutineContext()
        val check = { job.ensureActive() }
        val matcher = XlsxTextMatcher(query, check)
        val results = ArrayList<SpreadsheetCell>()
        for ((row, values) in rows.withIndex()) {
            for ((column, value) in values.withIndex()) {
                if (!matcher.contains(value, check)) continue
                results.add(SpreadsheetCell(row + 1, column, value))
                if (results.size == limit) return@withContext results
            }
        }
        results
    }

    companion object {
        private const val MAX_PREVIEW_BYTES = 512L * 1024

        suspend fun open(context: Context, uriString: String): CsvWorkbookSession = withContext(Dispatchers.IO) {
            val uri = Uri.parse(uriString)
            val job = currentCoroutineContext()
            val input = context.contentResolver.openInputStream(uri) ?: throw IOException("Unable to read this CSV file.")
            input.use { read(it) { job.ensureActive() } }
        }

        internal fun read(input: InputStream, check: () -> Unit = {}): CsvWorkbookSession {
            val output = ByteArrayOutputStream()
            DocumentLimits.copy(input, output, MAX_PREVIEW_BYTES, checkCancelled = check)
            val bytes = output.toByteArray()
            val bom = if (bytes.size >= 2) ((bytes[0].toInt() and 0xFF) shl 8) or (bytes[1].toInt() and 0xFF) else 0
            val charset = if (bom == 0xFEFF || bom == 0xFFFE) Charsets.UTF_16 else Charsets.UTF_8
            return CsvWorkbookSession(CsvPreview.parse(bytes.toString(charset).removePrefix("\uFEFF")))
        }
    }
}
