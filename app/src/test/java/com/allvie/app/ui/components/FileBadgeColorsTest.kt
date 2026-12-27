package com.allvie.app.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class FileBadgeColorsTest {
    @Test
    fun lightThemeUsesRequestedFileTypeColors() {
        assertEquals(0xFFD32F2FL, FileBadgeColors.colorArgb("PDF", false))
        assertEquals(0xFFEF6C00L, FileBadgeColors.colorArgb("PPT", false))
        assertEquals(0xFF1565C0L, FileBadgeColors.colorArgb("DOC", false))
        assertEquals(0xFF616161L, FileBadgeColors.colorArgb("TXT", false))
        assertEquals(0xFF2E7D32L, FileBadgeColors.colorArgb("XLS", false))
    }

    @Test
    fun darkThemeUsesReadableShadesOfTheSameColors() {
        assertEquals(0xFFF87171L, FileBadgeColors.colorArgb("PDF", true))
        assertEquals(0xFFFB923CL, FileBadgeColors.colorArgb("PPT", true))
        assertEquals(0xFF60A5FAL, FileBadgeColors.colorArgb("DOC", true))
        assertEquals(0xFF9CA3AFL, FileBadgeColors.colorArgb("TXT", true))
        assertEquals(0xFF4ADE80L, FileBadgeColors.colorArgb("XLS", true))
    }

    @Test
    fun spreadsheetCsvUsesGreenAndUnknownTypesUseGray() {
        for (darkTheme in listOf(false, true)) {
            assertEquals(FileBadgeColors.colorArgb("XLS", darkTheme), FileBadgeColors.colorArgb("CSV", darkTheme))
            assertEquals(FileBadgeColors.colorArgb("TXT", darkTheme), FileBadgeColors.colorArgb("UNKNOWN", darkTheme))
            assertNotEquals(FileBadgeColors.colorArgb("PDF", darkTheme), FileBadgeColors.colorArgb("DOC", darkTheme))
        }
    }
}
