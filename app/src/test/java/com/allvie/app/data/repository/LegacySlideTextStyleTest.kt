package com.allvie.app.data.repository

import org.apache.poi.hslf.usermodel.HSLFSlideShowImpl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LegacySlideTextStyleTest {
    @Test
    fun preservesMixedStylesAtUtf16OffsetsAcrossLineBreaks() {
        val shape = readSlide().elements.filterIsInstance<LegacySlideElement.Shape>()
            .single { it.text.startsWith("A") }
        assertEquals("A😀\nBC", shape.text)
        assertEquals("Georgia", shape.fontFamily)
        assertTrue(shape.isBold)
        assertTrue(shape.isItalic)
        assertEquals(
            listOf(
                LegacySlideTextRun(0, 4, "Georgia", true, true, 24f, 0xff325078.toInt()),
                LegacySlideTextRun(4, 6, "Courier New", false, false, 16f, 0xff804020.toInt())
            ),
            shape.textRuns
        )
    }

    @Test
    fun resolvesInheritedTypefaceAndItalicFromTheDocumentStyle() {
        val shape = readSlide().elements.filterIsInstance<LegacySlideElement.Shape>()
            .single { it.text == "Inherited" }
        assertEquals("Georgia", shape.fontFamily)
        assertTrue(shape.isItalic)
        assertTrue(shape.textRuns.isEmpty())
    }

    @Test
    fun preservesUniformStylingInTableCells() {
        val cell = readSlide().elements.filterIsInstance<LegacySlideElement.Table>().single()
            .rows.single().cells.single()
        assertEquals("Uniform", cell.text)
        assertEquals("Times New Roman", cell.fontFamily)
        assertEquals(20f, cell.fontSize)
        assertTrue(cell.isItalic)
        assertTrue(cell.textRuns.isEmpty())
    }

    private fun readSlide(): LegacySlideStaticLayout =
        requireNotNull(javaClass.getResourceAsStream("/legacy-ppt-text-styles.ppt")).use { stream ->
            HSLFSlideShowImpl(stream).use { requireNotNull(readLegacySlideStaticLayout(it, 0, 0, 0)) }
        }
}
