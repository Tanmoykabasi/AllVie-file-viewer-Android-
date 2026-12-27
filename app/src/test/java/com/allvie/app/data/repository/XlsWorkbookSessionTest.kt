package com.allvie.app.data.repository

import java.io.RandomAccessFile
import kotlinx.coroutines.runBlocking
import org.apache.poi.hssf.usermodel.HSSFWorkbook
import org.apache.poi.ss.usermodel.SheetVisibility
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class XlsWorkbookSessionTest {
    @get:Rule val directory = TemporaryFolder()

    @Test fun readsSparseCellsSavedFormulaValuesAndSheetVisibility() = runBlocking {
        val file = directory.newFile("fixture.xls")
        val value = "Full-cell text ".repeat(1200)
        HSSFWorkbook().use { workbook ->
            val row = workbook.createSheet("Budget").createRow(7)
            row.createCell(3).setCellValue(value)
            row.createCell(4).apply {
                cellFormula = "1+1"
                setCellValue(7.0)
            }
            workbook.createSheet("Private")
            workbook.setSheetVisibility(1, SheetVisibility.VERY_HIDDEN)
            file.outputStream().use(workbook::write)
        }
        val session = XlsWorkbookSession.read(file)
        assertEquals(listOf("Budget", "Private"), session.workbook.sheets.map { it.name })
        assertEquals("veryHidden", session.workbook.sheets.last().state)
        val sheet = session.loadSheet("1")
        assertEquals(8, sheet.rowCount)
        assertEquals(5, sheet.columnCount)
        val window = session.loadWindow("1", 1..8, 0..4)
        assertEquals(1, window.firstRow)
        assertEquals(0, window.firstColumn)
        assertEquals(listOf(3, 4), window.cells.map { it.column })
        assertEquals(listOf(value, "7"), window.cells.map { it.value })
        assertEquals(listOf(8), session.search("1", "full-cell", 100).map { it.row })
        assertTrue(session.search("2", "full-cell", 100).isEmpty())
    }

    @Test fun rejectsOversizedWorkbookBeforeParsing() {
        val file = directory.newFile("oversized.xls")
        RandomAccessFile(file, "rw").use { it.setLength(8L * 1024 * 1024 + 1) }
        val failure = assertThrows(IllegalArgumentException::class.java) { XlsWorkbookSession.read(file) }
        assertTrue(failure.message.orEmpty().contains("8 MiB"))
    }
}
