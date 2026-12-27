package com.allvie.app.data.repository

import org.apache.poi.hslf.usermodel.HSLFSlideShowImpl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LegacySlideTableLayoutTest {
    @Test
    fun retainsAuthoredFillAndDistinguishesExplicitNoFill() {
        // The second cell has fFilled clear but still stores a stale red foreground.
        val table = readTable(0)
        assertEquals(listOf(0x80123456.toInt(), 0), table.rows.single().cells.map { it.fillColor })
    }

    @Test
    fun extractsAuthoredBorderStyleWithoutInventingMissingEdges() {
        // The shared 2.5 pt dash-dot line is partially transparent and has a hidden duplicate.
        val (first, second) = readTable(1).rows.single().cells
        val authored = LegacySlideTableBorder(0x800000ff.toInt(), 31_750, "dashdot")
        assertEquals(mapOf(LegacySlideTableBorderSide.RIGHT to authored), first.borders)
        assertEquals(authored, second.borders[LegacySlideTableBorderSide.LEFT])
        assertEquals(0, second.borders[LegacySlideTableBorderSide.TOP]?.color)
        assertEquals(2, second.borders.size)
    }

    @Test
    fun retainsDistinctPerimeterSegmentsWithoutAddingSeamsInsideAMerge() {
        // A slightly offset blue line overlays half of the long red top border. The fixture also
        // contains lines crossing the merge; neither those nor its diagonals should add borders.
        val table = readTable(2)
        val (owner, right) = table.rows[0].cells
        val (below, diagonal) = table.rows[1].cells
        assertEquals(3, table.columnWidths.size)
        assertEquals(3, table.rows.size)
        assertEquals("Merged", owner.text)
        assertEquals(2, owner.colSpan)
        assertEquals(2, owner.rowSpan)
        assertTrue(right.hMerge)
        assertTrue(below.vMerge)
        assertTrue(diagonal.hMerge && diagonal.vMerge)
        assertEquals(setOf(LegacySlideTableBorderSide.TOP, LegacySlideTableBorderSide.LEFT), owner.borders.keys)
        assertEquals(0xffff0000.toInt(), owner.borders[LegacySlideTableBorderSide.TOP]?.color)
        assertEquals(setOf(LegacySlideTableBorderSide.TOP), right.borders.keys)
        assertEquals(0xff0000ff.toInt(), right.borders[LegacySlideTableBorderSide.TOP]?.color)
        assertEquals(setOf(LegacySlideTableBorderSide.LEFT), below.borders.keys)
        assertEquals(0xffff00ff.toInt(), below.borders[LegacySlideTableBorderSide.LEFT]?.color)
        assertTrue(diagonal.borders.isEmpty())
    }

    private fun readTable(position: Int): LegacySlideElement.Table {
        val input = requireNotNull(javaClass.getResourceAsStream("/legacy-ppt-table-formatting.ppt"))
        return input.use { stream ->
            HSLFSlideShowImpl(stream).use { show ->
                requireNotNull(readLegacySlideStaticLayout(show, position, 0, 0))
                    .elements.filterIsInstance<LegacySlideElement.Table>().single()
            }
        }
    }
}
