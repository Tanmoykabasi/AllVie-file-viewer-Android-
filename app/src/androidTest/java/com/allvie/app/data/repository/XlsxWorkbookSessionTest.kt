package com.allvie.app.data.repository

import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class XlsxWorkbookSessionTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun namesOrderVisibilitySparseCoordinatesAndFullText() = runBlocking {
        val full = "line one\nline two\t" + "long text ".repeat(8_000)
        fixture(listOf(
            "Hidden first" to "<row r=\"5\"><c r=\"XFD5\" t=\"inlineStr\"><is><t>$full</t></is></c></row>",
            "Visible second" to "<row r=\"1000000\"><c r=\"C1000000\"><v>42</v></c></row>"
        ), states = listOf("hidden", "visible")) { file ->
            val before = file.readBytes()
            XlsxWorkbookSession.open(context, Uri.fromFile(file).toString()).use { session ->
                assertEquals(listOf("Hidden first", "Visible second"), session.workbook.sheets.map { it.name })
                assertEquals("hidden", session.workbook.sheets.first().state)
                val first = session.workbook.sheets.first().id
                assertEquals(16_384, session.loadSheet(first).columnCount)
                val window = session.loadWindow(first, 1..5, 0..16_383)
                assertEquals(1, window.cells.size)
                assertEquals(5, window.cells.single().row)
                assertEquals(16_383, window.cells.single().column)
                assertEquals(full, window.cells.single().value)
                assertEquals(1, session.search(first, "line two").size)
                val second = session.workbook.sheets.last().id
                assertEquals(1_000_000, session.loadSheet(second).rowCount)
                assertEquals("42", session.loadWindow(second, 999_998..1_000_000, 0..5).cells.single().value)
                assertEquals(full, session.loadWindow(first, 5..5, 16_383..16_383).cells.single().value)
            }
            assertArrayEquals(before, file.readBytes())
        }
    }

    @Test fun cachedFormulasFormatsRichStringsAndBasicStyles() = runBlocking {
        val rows = """<row r="1"><c r="A1" s="1"><v>0.125</v></c><c r="B1" s="2"><v>45292</v></c><c r="C1" s="3"><v>1234.5</v></c><c r="D1"><f>1+1</f><v>2</v></c><c r="E1"><f>2+2</f></c><c r="F1" t="str"><f>""</f><v></v></c><c r="G1" t="s"><v>0</v></c><c r="H1" t="inlineStr"><is><r><t>Hello</t></r><r><t> world</t></r></is></c></row>"""
        val styles = """<styleSheet><numFmts count="2"><numFmt numFmtId="164" formatCode="yyyy-mm-dd"/><numFmt numFmtId="165" formatCode="&quot;$&quot;#,##0.00"/></numFmts><fonts count="2"><font/><font><b/><color rgb="FF123456"/></font></fonts><fills count="2"><fill/><fill><patternFill patternType="solid"><fgColor rgb="FFABCDEF"/></patternFill></fill></fills><cellXfs count="4"><xf numFmtId="0"/><xf numFmtId="10" fontId="1" fillId="1"><alignment horizontal="right"/></xf><xf numFmtId="164"/><xf numFmtId="165"/></cellXfs></styleSheet>"""
        fixture(listOf("Data" to rows), extras = mapOf("xl/styles.xml" to styles, "xl/sharedStrings.xml" to "<sst><si><r><t>shared</t></r><r><t> text</t></r><rPh><t>not value</t></rPh></si></sst>")) { file ->
            XlsxWorkbookSession.open(context, file.path).use { session ->
                val id = session.workbook.sheets.single().id
                val cells = session.loadWindow(id, 1..1, 0..7).cells
                assertEquals(listOf("12.50%", "2024-01-01", "$1,234.50", "2", "#No cached result", "", "shared text", "Hello world"), cells.map { it.value })
                assertTrue(cells.first().bold)
                assertEquals(0xff123456L, cells.first().foreground)
                assertEquals(0xffabcdefL, cells.first().background)
                assertFalse(cells[4].formulaResultAvailable)
                assertTrue(cells[5].formulaResultAvailable)
                assertEquals("1+1", cells[3].formula)
            }
        }
    }

    @Test fun windowsAreDiskIndexedAndDecodedCacheIsBounded() = runBlocking {
        val rows = (1..250).joinToString("") { "<row r=\"$it\"><c r=\"A$it\" t=\"inlineStr\"><is><t>${"x".repeat(10_000)}-$it</t></is></c></row>" }
        fixture(listOf("Data" to rows)) { file ->
            XlsxWorkbookSession.open(context, file.path).use { session ->
                val id = session.workbook.sheets.single().id
                session.loadSheet(id)
                repeat(3) { session.loadWindow(id, 1..20, 0..3) }
                assertEquals(1L, session.diagnostics.sheetXmlParses)
                for (row in 1..250 step 10) session.loadWindow(id, row..minOf(250, row + 9), 0..0)
                assertEquals(1L, session.diagnostics.sheetXmlParses)
                assertTrue(session.diagnostics.decodedCacheBytes <= 4L * 1024 * 1024)
                assertEquals(7, session.search(id, "x", 7).size)
            }
        }
    }

    @Test fun absentRowAndCellReferencesRemainSparseAndExact() = runBlocking {
        fixture(listOf("Data" to "<row><c r=\"B8\"/><c t=\"inlineStr\"><is><t>third</t></is></c></row><row><c><v>9</v></c></row>")) { file ->
            XlsxWorkbookSession.open(context, file.path).use { session ->
                val id = session.workbook.sheets.single().id
                val cells = session.loadWindow(id, 1..10, 0..3).cells
                assertEquals(listOf(8, 8, 9), cells.map { it.row })
                assertEquals(listOf(1, 2, 0), cells.map { it.column })
                assertEquals("third", cells[1].value)
            }
        }
    }

    @Test fun workbookDate1904AndIsoDatesUseScalarDateFormatting() = runBlocking {
        val styles = "<styleSheet><numFmts><numFmt numFmtId=\"164\" formatCode=\"yyyy-mm-dd\"/></numFmts><cellXfs><xf numFmtId=\"164\"/></cellXfs></styleSheet>"
        fixture(listOf("Data" to "<row><c><v>0</v></c><c t=\"d\"><v>2024-01-01T00:00:00Z</v></c></row>"), date1904 = true, extras = mapOf("xl/styles.xml" to styles)) { file ->
            XlsxWorkbookSession.open(context, file.path).use { session ->
                assertEquals(listOf("1904-01-01", "2024-01-01"), session.loadWindow(session.workbook.sheets.single().id, 1..1, 0..1).cells.map { it.value })
            }
        }
    }

    @Test fun rowAndColumnDefaultNumberStylesAreRespected() = runBlocking {
        val sheet = "<worksheet><cols><col min=\"1\" max=\"3\" style=\"1\"/></cols><sheetData><row r=\"1\"><c><v>0.125</v></c></row><row r=\"2\" s=\"2\" customFormat=\"1\"><c><v>45292</v></c><c s=\"0\"><v>42</v></c></row></sheetData></worksheet>"
        val styles = "<styleSheet><numFmts><numFmt numFmtId=\"164\" formatCode=\"yyyy-mm-dd\"/></numFmts><cellXfs><xf/><xf numFmtId=\"10\"/><xf numFmtId=\"164\"/></cellXfs></styleSheet>"
        fixture(listOf("Data" to ""), extras = mapOf("xl/worksheets/sheet1.xml" to sheet, "xl/styles.xml" to styles)) { file ->
            XlsxWorkbookSession.open(context, file.path).use { session ->
                assertEquals(listOf("12.50%", "2024-01-01", "42"), session.loadWindow(session.workbook.sheets.single().id, 1..2, 0..2).cells.map { it.value })
            }
        }
    }

    @Test fun emptyErrorAndDateFormulaCachesAreMissingButEmptyStringIsAvailable() = runBlocking {
        fixture(listOf("Data" to "<row><c t=\"e\"><f>1/0</f><v/></c><c t=\"d\"><f>TODAY()</f><v> </v></c><c t=\"str\"><f>&quot;&quot;</f><v/></c></row>")) { file ->
            XlsxWorkbookSession.open(context, file.path).use { session ->
                val cells = session.loadWindow(session.workbook.sheets.single().id, 1..1, 0..2).cells
                assertEquals(listOf(false, false, true), cells.map { it.formulaResultAvailable })
                assertEquals(listOf("#No cached result", "#No cached result", ""), cells.map { it.value })
            }
        }
    }

    @Test fun numericCharacterReferencesAndSpreadsheetEscapesPreserveCellText() = runBlocking {
        val text = "A&#13;&#10;&#x9;&amp;_x000D__x005F_x000A_"
        val expected = "A\r\n\t&\r_x000A_"
        fixture(listOf("Literal _x005F_x000D_" to "<row><c t=\"inlineStr\"><is><t>$text</t></is></c><c t=\"s\"><v>0</v></c><c t=\"str\"><f>&quot;text&quot;</f><v>$text</v></c></row>"),
            extras = mapOf("xl/sharedStrings.xml" to "<sst><si><t>$text</t></si></sst>")) { file ->
            XlsxWorkbookSession.open(context, file.path).use { session ->
                assertEquals("Literal _x000D_", session.workbook.sheets.single().name)
                assertEquals(listOf(expected, expected, expected), session.loadWindow(session.workbook.sheets.single().id, 1..1, 0..2).cells.map { it.value })
            }
        }
    }

    @Test fun internalParentRelationshipTargetsResolveWithoutEscapingPackage() = runBlocking {
        fixture(listOf("Data" to "<row><c><v>42</v></c></row>"), target = "worksheets/../worksheets/sheet1.xml") { file ->
            XlsxWorkbookSession.open(context, file.path).use { session ->
                assertEquals("42", session.loadWindow(session.workbook.sheets.single().id, 1..1, 0..0).cells.single().value)
            }
        }
    }

    @Test fun uppercaseAndExtensionlessRelationshipPartsAreReadWithoutParsingUnusedBinary() = runBlocking {
        val rows = "<worksheet><sheetData><row><c><v>42</v></c></row></sheetData></worksheet>"
        for (target in listOf("worksheets/SHEET.XML", "worksheets/sheet-data")) {
            fixture(listOf("Data" to ""), target = target, extras = mapOf("xl/$target" to rows,
                "unused.BIN" to "not XML <broken and binary payload")) { file ->
                XlsxWorkbookSession.open(context, file.path).use { session ->
                    assertEquals("42", session.loadWindow(session.workbook.sheets.single().id, 1..1, 0..0).cells.single().value)
                }
            }
        }
        // The root officeDocument relationship is authoritative even without a workbook extension.
        val root = "<Relationships><Relationship Id=\"root\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" Target=\"book\"/></Relationships>"
        val book = "<workbook xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\"><sheets><sheet name=\"Data\" sheetId=\"1\" r:id=\"sheet\"/></sheets></workbook>"
        val relations = "<Relationships><Relationship Id=\"sheet\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet\" Target=\"xl/worksheets/SHEET.XML\"/></Relationships>"
        fixture(listOf("Data" to ""), extras = mapOf("_rels/.rels" to root, "book" to book,
            "_rels/book.rels" to relations, "xl/worksheets/SHEET.XML" to rows)) { file ->
            XlsxWorkbookSession.open(context, file.path).use { session ->
                assertEquals("42", session.loadWindow(session.workbook.sheets.single().id, 1..1, 0..0).cells.single().value)
            }
        }
    }

    @Test fun excessiveCustomNumberFormatsFailBeforeScalarFormatting() = runBlocking {
        val styles = "<styleSheet><numFmts><numFmt numFmtId=\"164\" formatCode=\"${"0".repeat(4_097)}\"/></numFmts><cellXfs><xf numFmtId=\"164\"/></cellXfs></styleSheet>"
        fixture(listOf("Data" to ""), extras = mapOf("xl/styles.xml" to styles)) { file ->
            assertSuspendFails { XlsxWorkbookSession.open(context, file.path) }
        }
    }

    @Test fun oversizedWindowsThrowTheSpecificQuotaExceptionWithoutTruncation() = runBlocking {
        val rows = (1..20_001).joinToString("") { "<row r=\"$it\"><c><v>1</v></c></row>" }
        fixture(listOf("Data" to rows)) { file ->
            XlsxWorkbookSession.open(context, file.path).use { session ->
                val id = session.workbook.sheets.single().id
                try {
                    session.loadWindow(id, 1..20_001, 0..0)
                    fail("Expected the specific window quota exception")
                } catch (_: XlsxWindowLimitException) { }
                assertEquals(20_000, session.loadWindow(id, 1..20_000, 0..0).cells.size)
                assertEquals(20_001, session.loadWindow(id, 20_001..20_001, 0..0).cells.single().row)
            }
        }
    }

    @Test fun selectedSheetOnlyAdvancesOnForwardWindowDemand() = runBlocking {
        val rows = (1..200).joinToString("") { "<row r=\"$it\"><c t=\"str\"><v>value-$it</v></c></row>" }
        fixture(listOf("Data" to ""), extras = mapOf("xl/worksheets/sheet1.xml" to
            "<worksheet><dimension ref=\"A1:A3\"/><sheetData>$rows</sheetData></worksheet>")) { file ->
            XlsxWorkbookSession.open(context, file.path).use { session ->
                val id = session.workbook.sheets.single().id
                val first = session.loadSheet(id)
                assertTrue("The first response must not index the whole sheet", first.rowCount in 1..24)
                assertEquals(first.rowCount, first.indexedThroughRow)
                assertEquals(3, first.estimatedRowCount)
                assertFalse(first.isComplete)
                val initial = session.diagnostics
                assertEquals(0L, initial.decodedCacheBytes)
                delay(30)
                assertEquals(initial, session.diagnostics)
                assertEquals(first, session.loadSheet(id))
                val forward = session.loadWindow(id, 69..70, 0..0)
                assertEquals("value-70", forward.cells.last().value)
                assertEquals(70, requireNotNull(forward.sheet).indexedThroughRow)
                assertFalse(requireNotNull(forward.sheet).isComplete)
                assertEquals(70L, session.diagnostics.indexedCells)
                assertEquals("value-90", session.loadWindow(id, 89..90, 0..0).cells.last().value)
                assertEquals(90L, session.diagnostics.indexedCells)
                assertEquals("value-1", session.loadWindow(id, 1..1, 0..0).cells.single().value)
                assertEquals(90L, session.diagnostics.indexedCells)
                val eof = session.loadWindow(id, 199..205, 0..0)
                assertEquals(199, eof.firstRow)
                assertEquals(205, eof.lastRow)
                assertEquals(listOf(199, 200), eof.cells.map { it.row })
                assertTrue(requireNotNull(eof.sheet).isComplete)
                assertEquals(200, requireNotNull(eof.sheet).indexedThroughRow)
                assertEquals(1L, session.diagnostics.sheetXmlParses)
            }
        }
    }

    @Test fun onlyExplicitWholeSheetSearchAdvancesTheCursor() = runBlocking {
        val prefix = (1..80).joinToString("") { "<row><c><v>$it</v></c></row>" }
        fixture(listOf("Data" to "$prefix<row><c t=\"str\"><v>tail-marker</v></c></row>", "Other" to "")) { file ->
            XlsxWorkbookSession.open(context, file.path).use { session ->
                val id = session.workbook.sheets.first().id
                val other = session.workbook.sheets.last().id
                assertTrue(session.search(id, "1").isEmpty())
                assertEquals(0L, session.diagnostics.sheetXmlParses)
                session.loadSheet(id)
                val before = session.diagnostics.indexedCells
                assertTrue(session.search(id, "tail-marker").isEmpty())
                assertTrue(session.search(other, "1").isEmpty())
                assertEquals(before, session.diagnostics.indexedCells)
                assertEquals(1L, session.diagnostics.sheetXmlParses)
                assertEquals(81, session.search(id, "tail-marker", entireSheet = true).single().row)
                val after = session.loadSheet(id)
                assertTrue(after.isComplete)
                assertEquals(81, after.rowCount)
                assertEquals(81, after.indexedThroughRow)
                assertEquals(81, session.search(id, "tail-marker").single().row)
                assertEquals(1L, session.diagnostics.sheetXmlParses)
            }
        }
    }

    @Test fun sparseGapIsProvenByNextActualRowWithoutParsingItsBody() = runBlocking {
        for (header in listOf("<row r=\"1000000\"><c>", "<row><c r=\"A1000000\">")) {
            fixture(listOf("Sparse" to "<row><c><v>1</v></c></row>$header<v>2</v></c></row>")) { file ->
                XlsxWorkbookSession.open(context, file.path).use { session ->
                    val id = session.workbook.sheets.single().id
                    val sheet = session.loadSheet(id)
                    assertNull(sheet.estimatedRowCount)
                    assertFalse(sheet.isComplete)
                    assertEquals(1_000_000, sheet.rowCount)
                    assertEquals(999_999, sheet.indexedThroughRow)
                    assertTrue(session.loadWindow(id, 400_000..400_030, 0..0).cells.isEmpty())
                    assertEquals(1L, session.diagnostics.indexedCells)
                    assertEquals("2", session.loadWindow(id, 1_000_000..1_000_001, 0..0).cells.single().value)
                    assertTrue(session.loadSheet(id).isComplete)
                    assertEquals(1L, session.diagnostics.sheetXmlParses)
                }
            }
        }
    }

    @Test fun primeStopsOnCellAndByteBudgetsEvenInsideTheFirstRow() = runBlocking {
        val narrowPayload = "<c><v>1</v></c>".repeat(400)
        val long = "xyz漢🙂".repeat(18_000)
        val widePayload = "<c t=\"inlineStr\"><is><t>$long</t></is></c>".repeat(5)
        for ((payload, lastColumn) in listOf(narrowPayload to 399, widePayload to 4)) {
            fixture(listOf("Wide" to "<row>$payload</row>")) { file ->
                XlsxWorkbookSession.open(context, file.path).use { session ->
                    val id = session.workbook.sheets.single().id
                    val first = session.loadSheet(id)
                    assertFalse(first.isComplete)
                    assertEquals(1, first.rowCount)
                    assertEquals(0, first.indexedThroughRow)
                    assertTrue(first.columnCount in 1..lastColumn)
                    assertTrue(session.diagnostics.indexedCells <= 128L)
                    assertEquals(0L, session.diagnostics.decodedCacheBytes)
                    val window = session.loadWindow(id, 1..2, lastColumn..lastColumn)
                    assertEquals(if (lastColumn == 4) long else "1", window.cells.single().value)
                    assertEquals(lastColumn + 1, requireNotNull(window.sheet).columnCount)
                    assertTrue(requireNotNull(window.sheet).isComplete)
                    assertEquals(1L, session.diagnostics.sheetXmlParses)
                }
            }
        }
    }

    @Test fun narrowWindowSkipsOffscreenIndexEntriesWithoutSkippingOtherRows() = runBlocking {
        val wide = "<c><v>9</v></c>".repeat(8_000)
        val rows = "<row r=\"1\">$wide</row><row r=\"7\"><c r=\"CCG7\"><v>7</v></c></row><row r=\"13\">$wide</row>"
        fixture(listOf("Wide" to rows)) { file ->
            XlsxWorkbookSession.open(context, file.path).use { session ->
                val id = session.workbook.sheets.single().id
                assertTrue(session.search(id, "missing", entireSheet = true).isEmpty())
                for (column in listOf(0, 2112, 7999, 8000)) {
                    val before = session.indexEntriesRead
                    val window = session.loadWindow(id, 1..13, column..column)
                    assertEquals(when (column) {
                        2112 -> listOf(1, 7, 13)
                        8000 -> emptyList()
                        else -> listOf(1, 13)
                    }, window.cells.map { it.row })
                    assertTrue("Narrow read visited ${session.indexEntriesRead - before} of 16001 index entries",
                        session.indexEntriesRead - before < 200)
                }
            }
        }
    }

    @Test fun corruptionDuringOptionalPrimePreservesTheEstablishedPrefix() = runBlocking {
        val broken = "<row><c><v>7</v></c></row><row><c><v>8</v><v>duplicate</v></c></row>"
        fixture(listOf("Broken prime" to broken)) { file ->
            XlsxWorkbookSession.open(context, file.path).use { session ->
                val id = session.workbook.sheets.single().id
                val sheet = session.loadSheet(id)
                assertEquals(1, sheet.indexedThroughRow)
                assertFalse(sheet.isComplete)
                assertEquals("7", session.loadWindow(id, 1..1, 0..0).cells.single().value)
                repeat(2) {
                    try {
                        session.loadWindow(id, 2..2, 0..0)
                        fail("Expected sticky worksheet error beyond the valid prefix")
                    } catch (failure: java.io.IOException) {
                        assertTrue(failure.message.orEmpty().contains("Invalid/duplicate XLSX cell value"))
                    }
                }
                assertEquals(sheet, session.loadSheet(id))
                assertEquals(1L, session.diagnostics.sheetXmlParses)
            }
        }
    }

    @Test fun sheetProgressIsPassiveAndAvailableAfterTerminalFailure() = runBlocking {
        val rows = (1..30).joinToString("") { "<row><c><v>$it</v></c></row>" }
        fixture(listOf("Current" to "$rows<row><c><v>31</v><v>duplicate</v></c></row>", "Other" to "")) { file ->
            XlsxWorkbookSession.open(context, file.path).use { session ->
                val id = session.workbook.sheets.first().id
                val other = session.workbook.sheets.last().id
                assertNull(session.sheetProgress(id))
                assertEquals(0L, session.diagnostics.sheetXmlParses)
                val initial = session.loadSheet(id)
                assertEquals(initial, session.sheetProgress(id))
                assertSuspendFails { session.loadWindow(id, 32..32, 0..0) }
                val before = session.diagnostics
                val after = requireNotNull(session.sheetProgress(id))
                assertEquals(30, after.indexedThroughRow)
                assertFalse(after.isComplete)
                assertNull(session.sheetProgress(other))
                assertEquals(before, session.diagnostics)
            }
        }
    }

    @Test fun finalLegalRowDemandValidatesTheWorksheetSuffix() = runBlocking {
        val last = SpreadsheetCoordinates.MAX_ROWS
        val prefix = "<worksheet><sheetData><row r=\"$last\"><c><v>42</v></c></row></sheetData>"
        for ((suffix, valid) in listOf("</worksheet>" to true, "<broken></worksheet>" to false)) {
            fixture(listOf("Final row" to ""), extras = mapOf("xl/worksheets/sheet1.xml" to prefix + suffix)) { file ->
                XlsxWorkbookSession.open(context, file.path).use { session ->
                    val id = session.workbook.sheets.single().id
                    val primed = session.loadSheet(id)
                    assertEquals(last - 1, primed.indexedThroughRow)
                    assertFalse(primed.isComplete)
                    if (valid) {
                        val window = session.loadWindow(id, last..last, 0..0)
                        assertEquals("42", window.cells.single().value)
                        assertTrue(requireNotNull(window.sheet).isComplete)
                        assertNull(window.tailError)
                    } else {
                        repeat(2) {
                            val window = session.loadWindow(id, last..last, 0..0)
                            assertEquals("42", window.cells.single().value)
                            assertFalse(requireNotNull(window.sheet).isComplete)
                            assertTrue(window.tailError.orEmpty().contains("Final row"))
                        }
                        try {
                            session.search(id, "42", entireSheet = true)
                            fail("An entire-sheet search must report the malformed suffix")
                        } catch (failure: java.io.IOException) {
                            assertTrue(failure.message.orEmpty().contains("Final row"))
                        }
                        assertEquals(last, session.loadSheet(id).indexedThroughRow)
                        assertFalse(session.loadSheet(id).isComplete)
                        assertTrue(session.loadWindow(id, last - 1..last - 1, 0..0).cells.isEmpty())
                    }
                    assertEquals(1L, session.diagnostics.sheetXmlParses)
                }
            }
        }
    }

    @Test fun actionableLateCorruptionDoesNotDelayTheFirstWindow() = runBlocking {
        val prefix = (1..80).joinToString("") { "<row><c><v>$it</v></c></row>" }
        fixture(listOf("Broken" to ""), extras = mapOf("xl/worksheets/sheet1.xml" to
            "<worksheet><sheetData>$prefix</sheetData><broken></worksheet>")) { file ->
            XlsxWorkbookSession.open(context, file.path).use { session ->
                val id = session.workbook.sheets.single().id
                assertEquals("1", session.loadWindow(id, 1..1, 0..0).cells.single().value)
                try {
                    session.loadWindow(id, 81..81, 0..0)
                    fail("Expected malformed worksheet suffix to fail when read")
                } catch (failure: java.io.IOException) {
                    assertTrue(failure.message.orEmpty().contains("Broken"))
                }
                assertEquals("1", session.loadWindow(id, 1..1, 0..0).cells.single().value)
                assertEquals(1L, session.diagnostics.sheetXmlParses)
            }
        }
    }

    @Test fun cancelledForwardDemandRetainsItsPrefixAndResumesWithoutRescan() = runBlocking {
        val size = 15_000
        val rows = (1..size).joinToString("") { "<row r=\"$it\"><c r=\"A$it\" t=\"inlineStr\"><is><t>${"z".repeat(300)}-$it</t></is></c></row>" }
        fixture(listOf("Data" to rows)) { file ->
            XlsxWorkbookSession.open(context, file.path).use { session ->
                val id = session.workbook.sheets.single().id
                session.loadSheet(id)
                val initial = session.diagnostics.indexedCells
                val build = launch(start = CoroutineStart.UNDISPATCHED) { session.loadWindow(id, size..size, 0..0) }
                try {
                    withTimeout(5_000) { while (session.diagnostics.indexedCells <= initial) delay(1) }
                    assertTrue(session.loadWindow(id, 1..1, 0..0).cells.single().value.endsWith("-1"))
                } finally { build.cancelAndJoin() }
                val retained = session.diagnostics.indexedCells
                assertTrue("Expected a published prefix, not rollback or full indexing", retained > initial && retained < size)
                val paused = requireNotNull(session.sheetProgress(id))
                assertFalse(paused.isComplete)
                assertTrue(paused.indexedThroughRow in 2 until size)
                delay(20)
                assertEquals(retained, session.diagnostics.indexedCells)
                assertTrue(session.loadWindow(id, size..size, 0..0).cells.single().value.endsWith("-$size"))
                assertEquals(size.toLong(), session.diagnostics.indexedCells)
                assertEquals(1L, session.diagnostics.sheetXmlParses)
            }
        }
    }

    @Test fun invalidCoordinatesPathsEntitiesAndMalformedXmlFailExplicitly() = runBlocking {
        for (reference in listOf("XFE1", "A0", "A1048577", "A2")) {
            fixture(listOf("Data" to "<row r=\"1\"><c r=\"$reference\"><v>1</v></c></row>")) { file ->
                XlsxWorkbookSession.open(context, file.path).use { session ->
                    assertSuspendFails { session.loadSheet(session.workbook.sheets.single().id) }
                }
            }
        }
        fixture(listOf("Data" to "<row r=\"1\"><c><v>1</v></c></row>"), target = "../../evil.xml") { file ->
            assertSuspendFails { XlsxWorkbookSession.open(context, file.path) }
        }
        for (xml in listOf("<!DOCTYPE worksheet [<!ENTITY x 'bad'>]><worksheet><sheetData><row><c t=\"inlineStr\"><is><t>&x;</t></is></c></row></sheetData></worksheet>", "<worksheet><sheetData><row>")) {
            fixture(listOf("Data" to ""), extras = mapOf("xl/worksheets/sheet1.xml" to xml)) { file ->
                XlsxWorkbookSession.open(context, file.path).use { session ->
                    assertSuspendFails { session.loadSheet(session.workbook.sheets.single().id) }
                }
            }
        }
    }

    @Test fun archiveSuffixLimitsIncludeUnselectedParts() = runBlocking {
        fixture(listOf("Data" to ""), extras = mapOf("unused.bin" to "z".repeat(8 * 1024 * 1024 + 1))) { file ->
            assertSuspendFails { XlsxWorkbookSession.open(context, file.path) }
        }
    }

    @Test fun crcOfUnselectedZipEntryIsValidatedBeforeAnyWorksheetDemand() = runBlocking {
        fixture(listOf("Data" to ""), extras = mapOf("unused.bin" to "not a worksheet")) { file ->
            val bytes = java.nio.ByteBuffer.wrap(file.readBytes()).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            // The unused part is the final central directory entry. Change its central CRC only.
            val central = (bytes.capacity() - 46 downTo 0).first { bytes.getInt(it) == 0x02014b50 }
            bytes.putInt(central + 16, bytes.getInt(central + 16) xor 1)
            file.writeBytes(bytes.array())
            assertSuspendFails { XlsxWorkbookSession.open(context, file.path) }
        }
    }

    @Test fun closeCancelsReadsRejectsReentryAndOnlyRemovesOwnedCache() = runBlocking {
        val sentinel = File(context.cacheDir, "xlsx-unowned-sentinel").apply { writeText("keep") }
        try {
            fixture(listOf("Data" to "<row><c><v>1</v></c></row>")) { file ->
                val session = XlsxWorkbookSession.open(context, file.path)
                val directory = session.diagnostics.ownedDirectory
                coroutineScope {
                    val requests = (1..8).map { async { session.loadWindow(session.workbook.sheets.single().id, 1..2, 0..1) } }
                    requests.awaitAll()
                }
                session.close()
                session.close()
                assertSuspendFails { session.loadSheet(session.workbook.sheets.single().id) }
                withTimeout(5_000) { while (File(directory).exists()) delay(10) }
                assertTrue(file.exists())
                assertEquals("keep", sentinel.readText())
            }
        } finally { sentinel.delete() }
    }

    private suspend fun assertSuspendFails(action: suspend () -> Unit) {
        var failed = false
        try { action() } catch (_: Exception) { failed = true }
        assertTrue("Expected an explicit failure", failed)
    }

    private suspend fun fixture(
        sheets: List<Pair<String, String>>, states: List<String> = sheets.map { "visible" },
        extras: Map<String, String> = emptyMap(), target: String = "worksheets/sheet1.xml", date1904: Boolean = false,
        action: suspend (File) -> Unit
    ) {
        val file = File.createTempFile("xlsx-session-test-", ".xlsx", context.cacheDir)
        try {
            val entries = linkedMapOf(
                "_rels/.rels" to "<Relationships><Relationship Id=\"root\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" Target=\"xl/workbook.xml\"/></Relationships>",
                "xl/workbook.xml" to "<workbook xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\"><workbookPr date1904=\"${if (date1904) 1 else 0}\"/><sheets>${sheets.mapIndexed { i, sheet -> "<sheet name=\"${sheet.first}\" sheetId=\"${i + 1}\" state=\"${states[i]}\" r:id=\"r${i + 1}\"/>" }.joinToString("")}</sheets></workbook>",
                "xl/_rels/workbook.xml.rels" to "<Relationships>${sheets.mapIndexed { i, _ -> "<Relationship Id=\"r${i + 1}\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet\" Target=\"${if (i == 0) target else "worksheets/sheet${i + 1}.xml"}\"/>" }.joinToString("")}<Relationship Id=\"styles\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles\" Target=\"styles.xml\"/><Relationship Id=\"strings\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/sharedStrings\" Target=\"sharedStrings.xml\"/></Relationships>"
            )
            sheets.forEachIndexed { i, sheet -> entries["xl/worksheets/sheet${i + 1}.xml"] = "<worksheet><sheetData>${sheet.second}</sheetData></worksheet>" }
            // Optional parts must have a relationship only when present.
            if (!extras.containsKey("xl/styles.xml")) entries["xl/_rels/workbook.xml.rels"] = entries.getValue("xl/_rels/workbook.xml.rels").replace(Regex("<Relationship Id=\"styles\"[^>]*/>"), "")
            if (!extras.containsKey("xl/sharedStrings.xml")) entries["xl/_rels/workbook.xml.rels"] = entries.getValue("xl/_rels/workbook.xml.rels").replace(Regex("<Relationship Id=\"strings\"[^>]*/>"), "")
            entries.putAll(extras)
            ZipOutputStream(file.outputStream()).use { zip ->
                entries.forEach { (name, xml) ->
                    zip.putNextEntry(ZipEntry(name)); zip.write(xml.toByteArray(Charsets.UTF_8)); zip.closeEntry()
                }
            }
            action(file)
        } finally { file.delete() }
    }
}
