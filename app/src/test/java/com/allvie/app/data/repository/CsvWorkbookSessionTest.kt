package com.allvie.app.data.repository

import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class CsvWorkbookSessionTest {
    @Test fun opensOneSheetWithOriginalCellTextAndBlankColumns() = runBlocking {
        val text = "\uFEFFItem,,Count\r\n\"Café, tea\",,007\r\n"
        val source = CsvWorkbookSession.read(text.byteInputStream(Charsets.UTF_16LE))
        val sheet = source.workbook.sheets.single()
        assertEquals(sheet, source.loadSheet(sheet.id))
        assertEquals(2, sheet.rowCount)
        assertEquals(3, sheet.columnCount)
        assertEquals(listOf(SpreadsheetCell(2, 0, "Café, tea"), SpreadsheetCell(2, 2, "007")),
            source.loadWindow(sheet.id, 2..2, 0..2).cells)
        assertEquals(emptyList<SpreadsheetCell>(), source.loadWindow(sheet.id, 2..2, 1..1).cells)
    }

    @Test fun searchesTheSheetCaseInsensitively() = runBlocking {
        val source = CsvWorkbookSession.read("alpha,beta\nGamma,alpha".byteInputStream())
        val id = source.workbook.sheets.single().id
        assertEquals(listOf(SpreadsheetCell(1, 0, "alpha"), SpreadsheetCell(2, 1, "alpha")),
            source.search(id, "ALPHA", 10))
        assertEquals(listOf(SpreadsheetCell(1, 0, "alpha")), source.search(id, "ALPHA", 1))
    }

    @Test fun rejectsOversizedInputInsteadOfRenderingATruncationNoticeAsACell() {
        assertThrows(IOException::class.java) {
            CsvWorkbookSession.read(ByteArray(512 * 1024 + 1) { 'a'.code.toByte() }.inputStream())
        }
    }
}
