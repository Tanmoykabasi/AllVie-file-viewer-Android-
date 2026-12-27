package com.allvie.app.domain.model

import org.junit.Assert.assertEquals
import org.junit.Test

class CsvClassificationTest {
    @Test fun csvExtensionUsesSpreadsheetCategory() {
        assertEquals(FileCategory.OFFICE, FileCategory.from("application/octet-stream", "report.CSV"))
    }

    @Test fun extensionlessCsvMimeUsesSpreadsheetCategory() {
        assertEquals(FileCategory.OFFICE, FileCategory.from("text/csv", "Report"))
    }

    @Test fun persistedTextCsvIsReclassified() {
        assertEquals(FileCategory.OFFICE, FileCategory.resolve("TEXT", "text/csv", "report.csv"))
    }
}
