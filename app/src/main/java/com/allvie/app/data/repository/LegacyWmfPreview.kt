package com.allvie.app.data.repository

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sqrt

/** Static subset of classic WMF drawing records used by saved chart previews. */
internal object LegacyWmfPreview {
    private const val MAX_RECORDS = 16_384
    private const val MAX_POINTS = 65_536
    private const val MAX_PIXELS = 2 * 1024 * 1024
    private const val MAX_BYTES = 2 * 1024 * 1024
    private val textEncoding = charset("windows-1252")

    fun render(bytes: ByteArray, requestedWidth: Int, requestedHeight: Int): Bitmap? {
        if (bytes.size !in 24..MAX_BYTES || requestedWidth <= 0 || requestedHeight <= 0) return null
        val source = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var bitmap: Bitmap? = null
        return try {
            val placeable = source.getInt(0) == 0x9ac6cdd7.toInt()
            val header = if (placeable) 22 else 0
            if (bytes.size < header + 18 || source.word(header + 2) != 9 || source.word(header) !in 1..2) return null
            val length = source.getInt(header + 6).toLong() * 2
            if (length !in 24L..(bytes.size - header).toLong()) return null
            val end = header + length.toInt()
            var at = header + 18
            var x = 0
            var y = 0
            var window: RectF? = null
            val records = ArrayList<Record>()
            var sawEnd = false
            while (at + 6 <= end && records.size < MAX_RECORDS) {
                val size = source.getInt(at).toLong() * 2
                if (size !in 6L..(end - at).toLong()) return null
                val record = Record(source, source.word(at + 4), at + 6, at + size.toInt())
                if (record.kind == 0) { sawEnd = true; break }
                if (window == null) when (record.kind) {
                    0x020b -> { x = record.short(2); y = record.short(0) }
                    0x020c -> window = RectF(x.toFloat(), y.toFloat(), (x + record.short(2)).toFloat(), (y + record.short(0)).toFloat())
                }
                records.add(record)
                at += size.toInt()
            }
            if (!sawEnd) return null
            val bounds = (if (placeable) RectF(source.getShort(6).toFloat(), source.getShort(8).toFloat(),
                source.getShort(10).toFloat(), source.getShort(12).toFloat()).takeIf { it.width() > 0 && it.height() > 0 }
                else null) ?: window ?: return null
            if (bounds.width() <= 0f || bounds.height() <= 0f) return null
            val scale = minOf(1.0, 2048.0 / requestedWidth, 2048.0 / requestedHeight,
                sqrt(MAX_PIXELS / (requestedWidth.toDouble() * requestedHeight)))
            val width = (requestedWidth * scale).toInt().coerceAtLeast(1)
            val height = (requestedHeight * scale).toInt().coerceAtLeast(1)
            val output = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            bitmap = output
            val canvas = Canvas(output)
            canvas.scale(width / bounds.width(), height / bounds.height())
            canvas.translate(-bounds.left, -bounds.top)
            val painter = Painter(canvas, source.word(header + 10).coerceAtMost(4096))
            for (record in records) painter.draw(record)
            if (painter.drawn) output else { output.recycle(); null }
        } catch (_: RuntimeException) {
            bitmap?.recycle()
            null
        }
    }

    private data class Record(val buffer: ByteBuffer, val kind: Int, val start: Int, val end: Int) {
        fun short(offset: Int): Int = buffer.getShort(checked(offset, 2)).toInt()
        fun word(offset: Int): Int = short(offset) and 0xffff
        fun color(offset: Int): Int {
            val rgb = buffer.getInt(checked(offset, 4))
            return Color.rgb(rgb and 255, (rgb shr 8) and 255, (rgb shr 16) and 255)
        }
        fun text(offset: Int, length: Int): String {
            require(length in 0..4096)
            val data = ByteArray(length) { buffer.get(checked(offset + it, 1)) }
            return String(data, textEncoding).trimEnd('\u0000')
        }
        private fun checked(offset: Int, count: Int): Int {
            require(offset >= 0 && offset <= end - start - count)
            return start + offset
        }
    }

    private sealed interface GdiObject
    private data class Pen(val color: Int?, val width: Float) : GdiObject
    private data class Brush(val color: Int?) : GdiObject
    private data class Font(val size: Float, val bold: Boolean, val italic: Boolean) : GdiObject

    private class Painter(private val canvas: Canvas, capacity: Int) {
        private val objects = arrayOfNulls<GdiObject>(capacity)
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private var pen = Pen(Color.BLACK, 1f)
        private var brush = Brush(Color.WHITE)
        private var font = Font(12f, false, false)
        private var textColor = Color.BLACK
        private var textAlign = 0
        private var currentX = 0f
        private var currentY = 0f
        private var points = 0
        private var characters = 0
        var drawn = false
            private set

        private fun add(obj: GdiObject) {
            val slot = objects.indexOfFirst { it == null }
            if (slot >= 0) objects[slot] = obj
        }

        fun draw(record: Record) = with(record) {
            when (kind) {
                0x02fa -> add(Pen(if (word(0) and 0xf == 5) null else color(6), abs(short(2)).toFloat().coerceAtLeast(1f)))
                0x02fc -> add(Brush(if (word(0) == 1) null else color(2)))
                0x02fb -> add(Font(abs(short(0)).toFloat().coerceIn(1f, 2048f), word(8) >= 700, word(10) and 255 != 0))
                0x01f0 -> { val index = word(0); if (index in objects.indices) objects[index] = null }
                0x012d -> when (val obj = stock(word(0)) ?: objects.getOrNull(word(0))) {
                    is Pen -> pen = obj
                    is Brush -> brush = obj
                    is Font -> font = obj
                    null -> Unit
                }
                0x0209 -> textColor = color(0)
                0x012e -> textAlign = word(0)
                0x0214 -> { currentY = short(0).toFloat(); currentX = short(2).toFloat() }
                0x0213 -> {
                    val x = short(2).toFloat(); val y = short(0).toFloat()
                    stroke { canvas.drawLine(currentX, currentY, x, y, paint) }
                    currentX = x; currentY = y
                }
                0x0418, 0x041b, 0x061c -> {
                    val offset = if (kind == 0x061c) 4 else 0
                    val rect = RectF(short(offset + 6).toFloat(), short(offset + 4).toFloat(),
                        short(offset + 2).toFloat(), short(offset).toFloat())
                    val path = Path()
                    when (kind) {
                        0x0418 -> path.addOval(rect, Path.Direction.CW)
                        0x061c -> path.addRoundRect(rect, abs(short(2)) / 2f, abs(short(0)) / 2f, Path.Direction.CW)
                        else -> path.addRect(rect, Path.Direction.CW)
                    }
                    drawPath(path, true)
                }
                0x0324, 0x0325 -> {
                    val path = Path()
                    appendPoints(record, path, 2, word(0), kind == 0x0324)
                    drawPath(path, kind == 0x0324)
                }
                0x0538 -> {
                    val count = word(0)
                    require(count <= 1024)
                    val path = Path().apply { fillType = Path.FillType.EVEN_ODD }
                    var offset = 2 + count * 2
                    for (i in 0 until count) offset = appendPoints(record, path, offset, word(2 + i * 2), true)
                    drawPath(path, true)
                }
                0x0521 -> {
                    val length = word(0)
                    val coord = 2 + (length + 1 and -2)
                    writeText(text(2, length), short(coord + 2), short(coord))
                }
                0x0a32 -> {
                    val options = word(6)
                    writeText(text(if (options and 6 != 0) 16 else 8, word(4)), short(2), short(0))
                }
            }
        }

        private fun stock(index: Int): GdiObject? = when (index) {
            0x8000 -> Brush(Color.WHITE)
            0x8004 -> Brush(Color.BLACK)
            0x8005 -> Brush(null)
            0x8006 -> Pen(Color.WHITE, 1f)
            0x8007 -> Pen(Color.BLACK, 1f)
            0x8008 -> Pen(null, 1f)
            else -> null
        }

        private fun appendPoints(record: Record, path: Path, start: Int, count: Int, closed: Boolean): Int {
            points += count
            require(points <= MAX_POINTS)
            for (i in 0 until count) {
                val offset = start + i * 4
                val x = record.short(offset).toFloat()
                val y = record.short(offset + 2).toFloat()
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            if (closed) path.close()
            return start + count * 4
        }

        private fun drawPath(path: Path, filled: Boolean) {
            if (path.isEmpty) return
            if (filled) brush.color?.let { color ->
                paint.style = Paint.Style.FILL
                paint.color = color
                canvas.drawPath(path, paint)
                drawn = true
            }
            stroke { canvas.drawPath(path, paint) }
        }

        private fun stroke(draw: () -> Unit) {
            val color = pen.color ?: return
            paint.style = Paint.Style.STROKE
            paint.color = color
            paint.strokeWidth = pen.width
            draw()
            drawn = true
        }

        private fun writeText(text: String, x: Int, y: Int) {
            if (text.isEmpty()) return
            characters += text.length
            require(characters <= MAX_POINTS)
            paint.style = Paint.Style.FILL
            paint.color = textColor
            paint.textSize = font.size
            val fontStyle = when {
                font.bold && font.italic -> Typeface.BOLD_ITALIC
                font.bold -> Typeface.BOLD
                font.italic -> Typeface.ITALIC
                else -> Typeface.NORMAL
            }
            paint.typeface = Typeface.create(Typeface.SANS_SERIF, fontStyle)
            paint.textAlign = when (textAlign and 6) {
                6 -> Paint.Align.CENTER
                2 -> Paint.Align.RIGHT
                else -> Paint.Align.LEFT
            }
            val baseline = when (textAlign and 24) {
                24 -> y.toFloat()
                8 -> y - paint.descent()
                else -> y - paint.ascent()
            }
            canvas.drawText(text, x.toFloat(), baseline, paint)
            drawn = true
        }
    }

    private fun ByteBuffer.word(offset: Int): Int = getShort(offset).toInt() and 0xffff
}
