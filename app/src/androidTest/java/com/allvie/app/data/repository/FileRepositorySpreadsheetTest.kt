package com.allvie.app.data.repository

import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FileRepositorySpreadsheetTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun leadingAndInteriorSparseColumnsAndRichStringsSurvive() {
        val sheet = """<worksheet><sheetData><row r="1"><c r="A1" t="inlineStr"><is><r><t>Hello</t></r><r><t> world</t></r></is></c><c r="C1"><v>42</v></c></row><row r="2"><c r="B2" t="s"><v>0</v></c></row></sheetData></worksheet>"""
        val shared = """<sst><si><r><t>shared</t></r><r><t> value</t></r></si></sst>"""
        withWorkbook(sheet, shared) { uri ->
            val preview = load(uri)
            assertTrue(preview.contains("Hello world\t\t42\n"))
            assertTrue(preview.contains("\n\tshared value"))
        }
    }

    @Test fun absentReferencesFollowEmptySparseCells() {
        withWorkbook("""<worksheet><sheetData><row r="1"><c r="B1"/><c t="inlineStr"><is><t>third</t></is></c></row></sheetData></worksheet>""") { uri ->
            assertTrue(load(uri).contains("\t\tthird"))
        }
    }

    @Test fun invalidAndMismatchedReferencesFailExplicitly() {
        listOf("XFE1", "A0", "A1048577", "ZZZZZZ1", "A2").forEach { reference ->
            withWorkbook("""<worksheet><sheetData><row r="1"><c r="$reference"><v>1</v></c></row></sheetData></worksheet>""") { uri ->
                assertThrows(IllegalArgumentException::class.java) { load(uri) }
            }
        }
    }

    @Test fun completeXmlAboveOldEntryLimitIsParsedAndRowsAreBounded() {
        val rows = (1..121).joinToString("") { row -> "<row r=\"$row\"><c r=\"A$row\" t=\"inlineStr\"><is><t>marker-$row</t></is></c></row>" }
        val padding = " ".repeat(520 * 1024)
        withWorkbook("<worksheet>$padding<sheetData>$rows</sheetData></worksheet>") { uri ->
            val preview = load(uri)
            assertTrue(preview.contains("marker-120"))
            assertTrue(!preview.contains("marker-121"))
            assertTrue(preview.contains("Preview truncated"))
        }
    }

    @Test fun malformedXmlAfterRetainedRowsIsNotSilentlyAccepted() {
        val rows = (1..120).joinToString("") { row -> "<row r=\"$row\"><c r=\"A$row\"><v>1</v></c></row>" }
        listOf(
            "<worksheet><sheetData>$rows<row>",
            "<worksheet><sheetData>$rows</sheetData><broken>",
            "<worksheet><sheetData>$rows<row><c><v>tail",
            "<worksheet><sheetData>$rows</worksheet>"
        ).forEach { malformed ->
            withWorkbook(malformed) { uri ->
                assertThrows(Exception::class.java) { load(uri) }
            }
        }
    }

    @Test fun previewOutputIsBoundedBeforeSparseGapExpansion() {
        withWorkbook("""<worksheet><sheetData><row r="1"><c r="XFD1"><v>1</v></c></row></sheetData></worksheet>""") { uri ->
            val preview = load(uri, maxBytes = 128)
            assertTrue(preview.toByteArray(Charsets.UTF_8).size <= 128)
            assertTrue(preview.contains("Preview truncated"))
        }
    }

    private fun load(uri: String, maxBytes: Int = 2 * 1024 * 1024): String = runBlocking {
        FileRepository(context).loadOfficeContent(uri, "fixture.xlsx",
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", maxBytes)
    }

    private fun withWorkbook(sheet: String, shared: String? = null, action: (String) -> Unit) {
        val file = File.createTempFile("spreadsheet-regression-", ".xlsx", context.cacheDir)
        try {
            ZipOutputStream(file.outputStream()).use { zip ->
                fun entry(name: String, text: String) {
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(text.toByteArray(Charsets.UTF_8))
                    zip.closeEntry()
                }
                entry("xl/worksheets/sheet1.xml", sheet)
                if (shared != null) entry("xl/sharedStrings.xml", shared)
            }
            action(Uri.fromFile(file).toString())
        } finally {
            file.delete()
        }
    }
}
