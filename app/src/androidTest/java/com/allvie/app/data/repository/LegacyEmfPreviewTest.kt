package com.allvie.app.data.repository

import android.graphics.Color
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LegacyEmfPreviewTest {
    @Test
    fun rendersMappedAndFilledPolygon16WithAStockNullPen() {
        val metafile = emf(
            record(17, 8), // MM_ANISOTROPIC
            record(10, 100, 200), // window origin
            record(9, 200, 100), // window extent
            record(12, 10, 20), // viewport origin
            record(11, 100, 50), // viewport extent
            record(39, 1, 0, 0x000000ff, 0), // solid red brush (COLORREF)
            record(37, 1),
            record(37, 0x80000008.toInt()),
            record(86, 0, 0, 0, 0, 4, xy16(140, 220), xy16(260, 220), xy16(260, 280), xy16(140, 280)),
            record(70, 0), // opaque comment: no interpretation
        )
        val bitmap = requireNotNull(LegacyEmfPreview.render(metafile, 200, 100))
        try {
            assertEquals(Color.RED, bitmap.getPixel(100, 50))
            assertEquals(Color.TRANSPARENT, bitmap.getPixel(20, 50))
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun drawsLineWithColorrefAndRestoresSelectedPen() {
        val bitmap = requireNotNull(LegacyEmfPreview.render(emf(
            record(38, 1, 0, 4, 0, 0x00ff0000), // blue pen
            record(37, 1),
            record(33),
            record(37, 0x80000008.toInt()), // null pen
            record(27, 20, 35),
            record(54, 100, 35),
            record(34, -1),
            record(27, 20, 45),
            record(54, 100, 45),
        ), 100, 50))
        try {
            assertEquals(Color.TRANSPARENT, bitmap.getPixel(50, 15))
            assertEquals(Color.BLUE, bitmap.getPixel(50, 25))
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun rendersUnicodeLabel() {
        val text = record(84, 0, 0, 0, 0, 1, 1f.toRawBits(), 1f.toRawBits(),
            20, 45, 3, 76, 0, 0, 0, 0, 0, 0, xy16('A'.code, 'B'.code), xy16('C'.code, 0))
        val bitmap = requireNotNull(LegacyEmfPreview.render(emf(text), 200, 100))
        try {
            assertTrue((10 until 80).any { x -> (35 until 80).any { y -> bitmap.getPixel(x, y) != Color.TRANSPARENT } })
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun capsBitmapPixelsWithoutChangingAspectRatio() {
        val bitmap = requireNotNull(LegacyEmfPreview.render(emf(record(43, 20, 25, 100, 65)),
            Int.MAX_VALUE, Int.MAX_VALUE / 2))
        try {
            assertTrue(bitmap.width.toLong() * bitmap.height <= 2_000_000)
            assertTrue(bitmap.width > 1000)
            assertTrue(kotlin.math.abs(bitmap.width - 2 * bitmap.height) <= 2)
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun rejectsInvalidRecordSizesAndIncompleteStreams() {
        val valid = emf(record(43, 20, 25, 100, 65))
        assertNull(LegacyEmfPreview.render(valid.copyOf(valid.size - 4), 100, 50))
        for (size in listOf(0, 7, 9, Int.MAX_VALUE, Int.MIN_VALUE)) {
            val broken = valid.copyOf()
            ByteBuffer.wrap(broken).order(ByteOrder.LITTLE_ENDIAN).putInt(92, size)
            assertNull(LegacyEmfPreview.render(broken, 100, 50))
        }
        assertNull(LegacyEmfPreview.render(valid, 0, 50))
        assertNull(LegacyEmfPreview.render(emf(record(70, 0)), 100, 50))
    }

    @Test
    fun rejectsBadPointAndTextReferencesEvenAfterDrawing() {
        val rectangle = record(43, 20, 25, 100, 65)
        val invalidPolygon = record(86, 0, 0, 0, 0, Int.MAX_VALUE, xy16(20, 25))
        val invalidText = record(84, 0, 0, 0, 0, 1, 1, 1, 20, 30, 1, 4, 0, 0, 0, 0, 0, 0)
        assertNull(LegacyEmfPreview.render(emf(rectangle, invalidPolygon), 100, 50))
        assertNull(LegacyEmfPreview.render(emf(rectangle, invalidText), 100, 50))
    }

    @Test
    fun appliesGdiLeftMultiplicationInWorldCoordinates() {
        val bitmap = requireNotNull(LegacyEmfPreview.render(emf(
            record(35, 2f.toRawBits(), 0, 0, 1f.toRawBits(), 0, 0),
            record(36, 1f.toRawBits(), 0, 0, 1f.toRawBits(), 10f.toRawBits(), 0, 2),
            record(43, 10, 25, 30, 45),
        ), 100, 50))
        try {
            assertEquals(Color.TRANSPARENT, bitmap.getPixel(25, 15))
            assertEquals(Color.WHITE, bitmap.getPixel(65, 15))
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun permitsAnExporterCountThatOmitsOneRecordButStillRequiresFinalEof() {
        val metafile = emf(record(39, 1, 0, 0xff, 0), record(37, 1), record(43, 20, 25, 100, 65))
        val data = ByteBuffer.wrap(metafile).order(ByteOrder.LITTLE_ENDIAN)
        val actual = data.getInt(52)
        data.putInt(52, actual - 1)
        val bitmap = requireNotNull(LegacyEmfPreview.render(metafile, 100, 50))
        try {
            assertEquals(Color.RED, bitmap.getPixel(50, 25))
        } finally { bitmap.recycle() }
        data.putInt(52, actual - 2)
        assertNull(LegacyEmfPreview.render(metafile, 100, 50))
        data.putInt(52, actual - 1)
        data.putInt(metafile.size - 20, 70) // Replace the EOF with an ordinary comment.
        assertNull(LegacyEmfPreview.render(metafile, 100, 50))
    }

    @Test
    fun rejectsExcessiveRecordCount() {
        val bytes = emf(record(43, 20, 25, 100, 65), *Array(50_000) { record(70, 0) })
        assertNull(LegacyEmfPreview.render(bytes, 100, 50))
    }

    @Test
    fun rejectsOversizePointListEvenWhenTheDataFits() {
        val points = IntArray(8193) { xy16(20 + it % 80, 25 + it % 40) }
        val polyline = record(87, 0, 0, 0, 0, points.size, *points)
        assertNull(LegacyEmfPreview.render(emf(record(43, 20, 25, 100, 65), polyline), 100, 50))
    }

    @Test
    fun skipsUnsupportedRecordsInOtherwiseDrawableStream() {
        val bitmap = LegacyEmfPreview.render(emf(record(70, 0), record(43, 20, 25, 100, 65)), 100, 50)
        assertNotNull(bitmap)
        bitmap?.recycle()
    }

    private fun emf(vararg records: ByteArray): ByteArray {
        val eof = record(14, 0, 0, 20)
        val size = 88 + records.sumOf { it.size } + eof.size
        val header = record(1, 10, 20, 110, 70, 0, 0, 1000, 500, 0x464d4520, 0x10000,
            size, records.size + 2, 4, 0, 0, 0, 100, 50, 25, 13)
        return ByteBuffer.allocate(size).put(header).apply { records.forEach { put(it) } }.put(eof).array()
    }

    private fun record(type: Int, vararg fields: Int): ByteArray =
        ByteBuffer.allocate(8 + fields.size * 4).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(type).putInt(8 + fields.size * 4).apply { fields.forEach { putInt(it) } }.array()

    private fun xy16(x: Int, y: Int): Int = (x and 0xffff) or (y shl 16)
}
