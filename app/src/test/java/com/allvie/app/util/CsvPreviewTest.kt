package com.allvie.app.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class CsvPreviewTest {
    @Test fun quotedCommaAndEscapedQuoteStayInsideCell() {
        assertEquals(listOf(listOf("name", "value"), listOf("a,b", "say \"hi\"")),
            CsvPreview.parse("name,value\r\n\"a,b\",\"say \"\"hi\"\"\""))
    }
    @Test fun blankCellsPreserveColumnPositions() {
        assertEquals(listOf(listOf("", "B", "", "D", "")), CsvPreview.parse(",B,,D,"))
    }
    @Test fun quotedNewlineIsCellContent() {
        assertEquals(listOf(listOf("line\nnext", "x")), CsvPreview.parse("\"line\nnext\",x"))
    }
    @Test fun unclosedQuotedCellIsExplicitError() {
        assertThrows(IllegalArgumentException::class.java) { CsvPreview.parse("a,\"broken") }
    }
}
