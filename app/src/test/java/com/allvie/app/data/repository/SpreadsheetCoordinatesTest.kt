package com.allvie.app.data.repository

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class SpreadsheetCoordinatesTest {
    @Test fun referencesRespectExcelBoundaries() {
        assertEquals(0, SpreadsheetCoordinates.columnIndex("A1"))
        assertEquals(2, SpreadsheetCoordinates.columnIndex("c2"))
        assertEquals(16_383, SpreadsheetCoordinates.columnIndex("XFD1048576"))
        assertEquals(1_048_576, SpreadsheetCoordinates.reference("XFD1048576").row)
    }

    @Test fun malformedAndOutOfRangeReferencesAreRejected() {
        listOf("", "XFE1", "A0", "A1048577", "ZZZZZZ1", "A999999999999999999", "1", "A", "A01", "A1junk", "\u00c51", "$" + "A$" + "1", "A-1").forEach { reference ->
            assertThrows(reference, IllegalArgumentException::class.java) { SpreadsheetCoordinates.columnIndex(reference) }
        }
    }

    @Test fun sparseRowsKeepLeadingAndInteriorColumns() {
        assertEquals("Hello\t\t42", SpreadsheetCoordinates.serializeRow(sortedMapOf(0 to "Hello", 2 to "42"), 100))
        assertEquals("\tvalue", SpreadsheetCoordinates.serializeRow(sortedMapOf(1 to "value"), 100))
    }

    @Test fun rowSerializationChecksBudgetBeforeLargeGapExpansion() {
        assertNull(SpreadsheetCoordinates.serializeRow(sortedMapOf(16_383 to "x"), 20))
        assertEquals("\u00e9", SpreadsheetCoordinates.serializeRow(sortedMapOf(0 to "\u00e9"), 2))
        assertNull(SpreadsheetCoordinates.serializeRow(sortedMapOf(0 to "\u00e9"), 1))
    }

    @Test fun cellWhitespaceCannotCreateExtraRowsOrColumns() {
        assertEquals("a b c d", SpreadsheetCoordinates.serializeRow(sortedMapOf(0 to "a\tb\nc\rd"), 100))
    }
}
