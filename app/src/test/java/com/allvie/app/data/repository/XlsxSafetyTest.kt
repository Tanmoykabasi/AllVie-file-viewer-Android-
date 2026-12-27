package com.allvie.app.data.repository

import org.junit.Assert.*
import org.junit.Test

class XlsxSafetyTest {
    @Test fun packageTargetsStayWithinRoot() {
        assertEquals("xl/worksheets/sheet1.xml", XlsxPaths.resolve("xl/workbook.xml", "worksheets/sheet1.xml"))
        assertEquals("xl/styles.xml", XlsxPaths.resolve("xl/workbook.xml", "/xl/styles.xml"))
        assertEquals("custom/workbook.xml", XlsxPaths.resolve("", "custom/workbook.xml"))
        assertEquals("xl/styles.xml", XlsxPaths.resolve("xl/worksheets/sheet1.xml", "../styles.xml"))
        assertEquals("evil.xml", XlsxPaths.resolve("xl/workbook.xml", "../evil.xml"))
        assertEquals("xl/evil.xml", XlsxPaths.resolve("xl/workbook.xml", "worksheets/../evil.xml"))
        assertEquals("xl/a/evil", XlsxPaths.resolve("xl/workbook.xml", "a/./evil"))
        listOf("../../evil.xml", "a/../../../evil", "/../evil", "//host/evil", "https://host/evil", "C:/evil", "a\\evil", "a/%2e%2e/evil", "a//evil", "evil#fragment").forEach {
            assertThrows(Exception::class.java) { XlsxPaths.resolve("xl/workbook.xml", it) }
        }
        assertThrows(Exception::class.java) { XlsxPaths.resolve("", "../evil.xml") }
        listOf("../evil", "/evil", "a\\evil", "a/../evil", "a//evil").forEach {
            assertThrows(Exception::class.java) { XlsxPaths.entry(it) }
        }
    }

    @Test fun scalarFormattingUsesBuiltInAndCustomFormats() {
        val formatter = XlsxScalarFormatter(false)
        assertEquals("12.50%", formatter.format("0.125", 10, null))
        assertEquals("$1,234.50", formatter.format("1234.5", 164, "\"$\"#,##0.00"))
        assertEquals("2024-01-01", formatter.format("45292", 165, "yyyy-mm-dd"))
        assertEquals("1904-01-01", XlsxScalarFormatter(true).format("0", 165, "yyyy-mm-dd"))
        assertEquals("2024-01-01", formatter.formatDate("2024-01-01T00:00:00Z", 165, "yyyy-mm-dd"))
        assertEquals("not-a-date", formatter.formatDate("not-a-date", 165, "yyyy-mm-dd"))
        assertEquals("not-a-number", formatter.format("not-a-number", 0, null))
    }

    @Test fun escapedSpreadsheetStringsDecodeOnceAndProtectLiteralPrefixes() {
        assertEquals("a\rb\nc\td", XlsxStrings.decode("a_x000D_b_x000A_c_x0009_d"))
        assertEquals("literal _x000D_", XlsxStrings.decode("literal _x005F_x000D_"))
        assertEquals("🙂", XlsxStrings.decode("_xD83D__xDE42_"))
        assertEquals("_xNOT4_", XlsxStrings.decode("_xNOT4_"))
        assertThrows(Exception::class.java) { XlsxStrings.decode("_xD800_") }
    }

    @Test fun linearSearchMatchesOrdinaryUnicodeIgnoreCaseSemantics() {
        val text = "İstanbul Σςσ Kelvin CAFÉ"
        for (query in listOf("istanbul", "ΣΣΣ", "kelvin", "café", "missing")) {
            assertEquals(text.contains(query, ignoreCase = true), XlsxTextMatcher(query).contains(text))
        }
        assertTrue(XlsxTextMatcher("AaA").contains("baaa"))
        assertFalse(XlsxTextMatcher("longer").contains("short"))
    }

    @Test(timeout = 5_000) fun adversarialRepeatedPrefixSearchRemainsLinear() {
        var checks = 0
        val query = "a".repeat(4_095) + "b"
        val matcher = XlsxTextMatcher(query) { checks++ }
        assertFalse(matcher.contains("a".repeat(1_048_576)) { checks++ })
        assertTrue(checks in 1_000..5_000)
        assertTrue(matcher.contains("a".repeat(1_048_575) + "b"))
    }

    @Test fun linearSearchChecksCancellationDuringPrefixAndTextLoops() {
        var prefixChecks = 0
        assertThrows(java.util.concurrent.CancellationException::class.java) {
            XlsxTextMatcher("a".repeat(4_095) + "b") {
                if (++prefixChecks == 5) throw java.util.concurrent.CancellationException()
            }
        }
        assertEquals(5, prefixChecks)
        val matcher = XlsxTextMatcher("a".repeat(4_095) + "b")
        var checks = 0
        assertThrows(java.util.concurrent.CancellationException::class.java) {
            matcher.contains("a".repeat(1_048_576)) {
                if (++checks == 3) throw java.util.concurrent.CancellationException()
            }
        }
        assertEquals(3, checks)
    }

    @Test fun recordsPreserveFullTextAndFormulaAvailability() {
        val text = "first\n\t" + "漢字🙂".repeat(20_000)
        val cell = XlsxRawCell(1_048_576, 16_383, XlsxCellType.INLINE, 0, text, "SUM(A1:A2)", false, false)
        val encoded = XlsxCellCodec.encode(cell)
        assertEquals(cell, XlsxCellCodec.decode(encoded))
        assertThrows(Exception::class.java) { XlsxCellCodec.decode(encoded.copyOf(encoded.size - 1)) }
    }
}
