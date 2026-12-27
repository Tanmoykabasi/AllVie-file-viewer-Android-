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
import java.nio.charset.Charset
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.min
import kotlin.math.sqrt

/** Best-effort playback of the basic vector records used in static Office chart previews. */
internal object LegacyEmfPreview {
    private const val MAX_PIXELS = 2_000_000
    private const val MAX_EDGE = 8192
    private const val MAX_BYTES = 16 * 1024 * 1024
    private const val MAX_RECORDS = 20_000
    private const val MAX_HANDLES = 4096
    private const val MAX_SAVED_STATES = 32
    private const val MAX_RECORD_POINTS = 8192
    private const val MAX_POINTS = 100_000
    private const val MAX_TEXT_RECORD = 4096
    private const val MAX_TEXT = 32_768
    private const val MAX_RASTER_AREA = 128_000_000L
    private const val MAX_COORDINATE = 32_768.0
    private val ansi = Charset.forName("windows-1252")

    fun render(bytes: ByteArray, requestedWidth: Int, requestedHeight: Int): Bitmap? {
        if (bytes.size !in 108..MAX_BYTES || requestedWidth <= 0 || requestedHeight <= 0) return null
        val data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val length = data.getInt(48)
        val recordCount = data.getInt(52)
        val handles = data.getShort(56).toInt() and 0xffff
        val headerSize = data.getInt(4)
        val left = data.getInt(8)
        val top = data.getInt(12)
        val spanX = data.getInt(16).toDouble() - left
        val spanY = data.getInt(20).toDouble() - top
        if (data.getInt(0) != 1 || data.getInt(40) != 0x464d4520 || length !in 108..bytes.size ||
            headerSize !in 88..length - 20 || headerSize % 4 != 0 || recordCount !in 2..MAX_RECORDS ||
            handles !in 1..MAX_HANDLES || spanX <= 0 || spanY <= 0
        ) return null

        val scale = minOf(1.0, sqrt(MAX_PIXELS / (requestedWidth.toDouble() * requestedHeight)),
            MAX_EDGE.toDouble() / maxOf(requestedWidth, requestedHeight))
        val width = (requestedWidth * scale).toInt().coerceAtLeast(1)
        val height = (requestedHeight * scale).toInt().coerceIn(1, MAX_PIXELS / width)
        val player = Player(width, height, left, top, spanX, spanY, handles)
        var complete = false
        return try {
            var offset = headerSize
            // Some exporters omit the header itself from nRecords. Still bound traversal
            // and require a correctly framed EOF at the end of the declared byte stream.
            for (index in 1..minOf(recordCount, MAX_RECORDS - 1)) {
                if (length - offset < 8) return null
                val type = data.getInt(offset)
                val size = data.getInt(offset + 4)
                if (size !in 8..length - offset || size % 4 != 0 || type == 1) return null
                val record = Record(data, offset, size)
                if (type == 14) { // Accept the standard count or an exporter count excluding the header.
                    if (index < recordCount - 1 || offset + size != length || size < 20 ||
                        record.int(size - 4) != size
                    ) return null
                    complete = true
                    return player.bitmap
                }
                player.play(type, record)
                offset += size
            }
            null
        } catch (_: InvalidEmf) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } finally {
            if (!complete) player.bitmap?.recycle()
        }
    }

    private class InvalidEmf : RuntimeException()
    private fun checkEmf(valid: Boolean) {
        if (!valid) throw InvalidEmf()
    }

    /** Offsets are record-relative; even a well-framed record cannot read into the next one. */
    private class Record(val data: ByteBuffer, private val start: Int, val size: Int) {
        fun fits(offset: Int, count: Int): Boolean = offset >= 0 && count >= 0 && offset <= size - count

        fun int(offset: Int): Int {
            checkEmf(fits(offset, 4))
            return data.getInt(start + offset)
        }

        fun short(offset: Int): Int {
            checkEmf(fits(offset, 2))
            return data.getShort(start + offset).toInt()
        }

        fun string(offset: Int, length: Int, charset: Charset): String {
            checkEmf(fits(offset, length))
            return String(data.array(), start + offset, length, charset)
        }
    }

    private sealed interface GdiObject
    private data class Pen(val color: Int, val width: Double, val cosmetic: Boolean = false) : GdiObject
    private data class Brush(val color: Int) : GdiObject
    private data class Font(val height: Double, val bold: Boolean, val italic: Boolean) : GdiObject
    private val blackPen = Pen(Color.BLACK, 0.0)
    private val whiteBrush = Brush(Color.WHITE)
    private val defaultFont = Font(12.0, false, false)

    private data class Transform(
        val a: Double = 1.0, val b: Double = 0.0, val c: Double = 0.0, val d: Double = 1.0,
        val x: Double = 0.0, val y: Double = 0.0,
    ) {
        operator fun times(other: Transform) = Transform(
            a * other.a + c * other.b, b * other.a + d * other.b,
            a * other.c + c * other.d, b * other.c + d * other.d,
            a * other.x + c * other.y + x, b * other.x + d * other.y + y,
        )

        fun bounded() = listOf(a, b, c, d, x, y).all { abs(it) <= 1e12 }
    }

    private data class State(
        var pen: Pen? = blackPen, var brush: Brush? = whiteBrush, var font: Font = defaultFont,
        var textColor: Int = Color.BLACK, var textAlign: Int = 0, var winding: Boolean = false,
        var mapMode: Int = 1, var world: Transform = Transform(),
        var windowX: Int = 0, var windowY: Int = 0, var viewportX: Int = 0, var viewportY: Int = 0,
        var windowW: Double = 1.0, var windowH: Double = 1.0,
        var viewportW: Double = 1.0, var viewportH: Double = 1.0,
        var currentX: Int = 0, var currentY: Int = 0,
    )

    private class Player(
        private val width: Int, private val height: Int, private val left: Int, private val top: Int,
        spanX: Double, spanY: Double, handles: Int,
    ) {
        var bitmap: Bitmap? = null
            private set
        private var canvas: Canvas? = null
        private var state = State()
        private val saved = ArrayList<State>()
        private val objects = arrayOfNulls<GdiObject>(handles)
        private val paint by lazy { Paint(Paint.ANTI_ALIAS_FLAG) }
        private val bounds by lazy { RectF() }
        private var pointsLeft = MAX_POINTS
        private var textLeft = MAX_TEXT
        private var areaLeft = MAX_RASTER_AREA
        private val outputX = width / spanX
        private val outputY = height / spanY
        private var pathBracket = false

        fun play(type: Int, r: Record) {
            when (type) {
                2, 3, 4, 5, 6, 7, 8 -> poly(type, r, 8)
                85, 86, 87, 88, 89, 90, 91 -> poly(type - 83, r, 4)
                9 -> { // SETWINDOWEXTEX
                    val x = r.int(8); val y = r.int(12)
                    if (state.mapMode in 7..8 && x != 0 && y != 0) {
                        state.windowW = x.toDouble(); state.windowH = y.toDouble()
                    }
                }
                10 -> { state.windowX = r.int(8); state.windowY = r.int(12) }
                11 -> { // SETVIEWPORTEXTEX
                    val x = r.int(8); val y = r.int(12)
                    if (state.mapMode in 7..8 && x != 0 && y != 0) {
                        state.viewportW = x.toDouble(); state.viewportH = y.toDouble()
                    }
                }
                12 -> { state.viewportX = r.int(8); state.viewportY = r.int(12) }
                17 -> { state.mapMode = r.int(8) }
                19 -> { state.winding = r.int(8) == 2 }
                22 -> { state.textAlign = r.int(8) }
                24 -> { state.textColor = colorRef(r.int(8)) }
                27 -> { state.currentX = r.int(8); state.currentY = r.int(12) }
                33 -> { // SAVEDC
                    checkEmf(saved.size < MAX_SAVED_STATES)
                    saved.add(state.copy())
                }
                34 -> { // RESTOREDC, relative to the latest save (or absolute save level).
                    val level = r.int(8)
                    val index = if (level < 0) saved.size + level else level - 1
                    if (index in saved.indices) {
                        state = saved[index]
                        while (saved.size > index) saved.removeAt(saved.lastIndex)
                    }
                }
                35, 36 -> worldTransform(r, type == 36)
                37 -> select(r.int(8))
                38 -> { // CREATEPEN
                    val style = r.int(12)
                    val penWidth = r.int(16).toDouble()
                    val color = colorRef(r.int(24))
                    putObject(r.int(8), Pen(if (style and 0xf == 5) Color.TRANSPARENT else color, abs(penWidth)))
                }
                39 -> { // CREATEBRUSHINDIRECT; brush styles other than solid are not emulated.
                    val style = r.int(12)
                    val color = colorRef(r.int(16))
                    r.int(20) // hatch field
                    putObject(r.int(8), Brush(if (style == 0) color else Color.TRANSPARENT))
                }
                40 -> { val slot = r.int(8); if (slot in 1 until objects.size) objects[slot] = null }
                42, 43 -> shape(r, type == 42)
                54 -> { // LINETO
                    val endX = r.int(8); val endY = r.int(12)
                    val map = mapping()
                    val path = Path()
                    path.moveTo(map.x(state.currentX, state.currentY), map.y(state.currentX, state.currentY))
                    path.lineTo(map.x(endX, endY), map.y(endX, endY))
                    state.currentX = endX; state.currentY = endY
                    drawPath(path, fill = false, map)
                }
                // Do not paint construction records as free-standing shapes inside an unsupported GDI path.
                59 -> pathBracket = true
                60, 68 -> pathBracket = false
                82 -> { // EXTCREATEFONTINDIRECTW: the LOGFONTW prefix suffices for fallback text.
                    checkEmf(r.fits(12, 92))
                    putObject(r.int(8), Font(abs(r.int(12).toDouble()), r.int(28) >= 600, r.short(32) and 0xff != 0))
                }
                83, 84 -> text(r, wide = type == 84)
                95 -> { // EXTCREATEPEN; do not dereference optional bitmap or pattern data.
                    val entries = r.int(48)
                    checkEmf(entries in 0..MAX_RECORD_POINTS && r.fits(52, entries * 4))
                    val style = r.int(28)
                    val color = if ((style and 0xf) == 5 || r.int(36) != 0) Color.TRANSPARENT else colorRef(r.int(40))
                    putObject(r.int(8), Pen(color, abs(r.int(32).toDouble()), cosmetic = style and 0xf0000 == 0))
                }
                // Skip unknown records, including bitmap transfers, escapes, comments and EMF+ payloads.
            }
        }

        private fun putObject(slot: Int, item: GdiObject) {
            checkEmf(slot in 1 until objects.size)
            objects[slot] = item
        }

        private fun select(index: Int) {
            if (index < 0) {
                when (index and Int.MAX_VALUE) {
                    0 -> state.brush = whiteBrush
                    1 -> state.brush = Brush(Color.LTGRAY)
                    2 -> state.brush = Brush(Color.GRAY)
                    3 -> state.brush = Brush(Color.DKGRAY)
                    4 -> state.brush = Brush(Color.BLACK)
                    5 -> state.brush = null
                    6 -> state.pen = Pen(Color.WHITE, 0.0)
                    7 -> state.pen = blackPen
                    8 -> state.pen = null
                    10, 11, 12, 13, 14, 16, 17 -> state.font = defaultFont
                }
            } else if (index in objects.indices) {
                when (val selected = objects[index]) {
                    is Pen -> state.pen = selected
                    is Brush -> state.brush = selected
                    is Font -> state.font = selected
                    null -> Unit
                }
            }
        }

        private fun worldTransform(r: Record, modify: Boolean) {
            fun component(offset: Int) = Float.fromBits(r.int(offset)).toDouble()
            val transform = Transform(component(8), component(12), component(16), component(20), component(24), component(28))
            val result = when (if (modify) r.int(32) else 4) {
                1 -> Transform()
                // GDI describes multiplication with row vectors; Transform uses columns.
                2 -> state.world * transform
                3 -> transform * state.world
                4 -> transform
                else -> return
            }
            checkEmf(result.bounded())
            state.world = result
        }

        private class Mapping(val t: Transform) {
            fun x(x: Int, y: Int) = (t.a * x + t.c * y + t.x).coerceIn(-MAX_COORDINATE, MAX_COORDINATE).toFloat()
            fun y(x: Int, y: Int) = (t.b * x + t.d * y + t.y).coerceIn(-MAX_COORDINATE, MAX_COORDINATE).toFloat()
        }

        private fun mapping(): Mapping {
            var sx = 1.0
            var sy = 1.0
            if (state.mapMode in 7..8) {
                sx = state.viewportW / state.windowW
                sy = state.viewportH / state.windowH
                if (state.mapMode == 7) { // Approximate isotropic mapping while keeping axis directions.
                    val uniform = min(abs(sx), abs(sy))
                    sx = if (sx < 0) -uniform else uniform
                    sy = if (sy < 0) -uniform else uniform
                }
            }
            return Mapping(Transform(a = sx * outputX, d = sy * outputY,
                x = (state.viewportX.toDouble() - left - sx * state.windowX) * outputX,
                y = (state.viewportY.toDouble() - top - sy * state.windowY) * outputY) * state.world)
        }

        private fun poly(kind: Int, r: Record, stride: Int) {
            val grouped = kind == 7 || kind == 8
            val groups = if (grouped) r.int(24) else 1
            val count = r.int(if (grouped) 28 else 24)
            checkEmf(groups in 1..MAX_RECORD_POINTS && count in 0..min(MAX_RECORD_POINTS, pointsLeft))
            val first = if (grouped) 32 + groups * 4 else 28
            checkEmf(r.fits(first, count * stride))
            pointsLeft -= count
            val close = kind == 3 || kind == 8
            val bezier = kind == 2 || kind == 5
            val continuation = kind == 5 || kind == 6
            val map = mapping()
            val path = Path()
            var offset = first
            var remaining = count
            fun coord(at: Int): Int = if (stride == 4) r.short(at) else r.int(at)
            fun x(at: Int) = map.x(coord(at), coord(at + stride / 2))
            fun y(at: Int) = map.y(coord(at), coord(at + stride / 2))
            repeat(groups) { group ->
                val groupSize = if (grouped) r.int(32 + group * 4) else count
                checkEmf(groupSize in 0..remaining)
                remaining -= groupSize
                if (groupSize != 0) {
                    if (continuation) path.moveTo(map.x(state.currentX, state.currentY), map.y(state.currentX, state.currentY))
                    else path.moveTo(x(offset), y(offset))
                    val end = offset + groupSize * stride
                    if (!continuation) offset += stride
                    if (bezier) {
                        checkEmf((end - offset) % (3 * stride) == 0)
                        while (offset < end) {
                            val next = offset + stride
                            val last = next + stride
                            path.cubicTo(x(offset), y(offset), x(next), y(next), x(last), y(last))
                            offset = last + stride
                        }
                    } else while (offset < end) {
                        path.lineTo(x(offset), y(offset))
                        offset += stride
                    }
                    if (close) path.close()
                    if (continuation) {
                        state.currentX = coord(end - stride)
                        state.currentY = coord(end - stride / 2)
                    }
                }
            }
            checkEmf(remaining == 0)
            drawPath(path, close, map)
        }

        private fun shape(r: Record, oval: Boolean) {
            val l = r.int(8); val t = r.int(12); val right = r.int(16); val bottom = r.int(20)
            if (l == right || t == bottom) return
            val map = mapping()
            val path = Path()
            if (oval) { // Axis-aligned approximation for transformed ellipses.
                val x1 = map.x(l, t); val y1 = map.y(l, t)
                val x2 = map.x(right, bottom); val y2 = map.y(right, bottom)
                path.addOval(minOf(x1, x2), minOf(y1, y2), maxOf(x1, x2), maxOf(y1, y2), Path.Direction.CW)
            } else {
                path.moveTo(map.x(l, t), map.y(l, t))
                path.lineTo(map.x(right, t), map.y(right, t))
                path.lineTo(map.x(right, bottom), map.y(right, bottom))
                path.lineTo(map.x(l, bottom), map.y(l, bottom))
                path.close()
            }
            drawPath(path, fill = true, map)
        }

        private fun drawPath(path: Path, fill: Boolean, map: Mapping) {
            val brush = state.brush?.takeIf { fill && it.color != Color.TRANSPARENT }
            val pen = state.pen?.takeIf { it.color != Color.TRANSPARENT }
            if (pathBracket || path.isEmpty || (brush == null && pen == null)) return
            val stroke = if (pen == null || pen.cosmetic || pen.width == 0.0) 1f else
                (pen.width * Math.hypot(map.t.a, map.t.b)).toFloat().coerceIn(1f, 256f)
            @Suppress("DEPRECATION")
            path.computeBounds(bounds, true)
            val pad = if (pen == null) 1f else stroke * 2 + 1f
            if (!charge(bounds.left - pad, bounds.top - pad, bounds.right + pad, bounds.bottom + pad,
                    if (brush != null && pen != null) 2 else 1)) return
            val target = target()
            if (brush != null) {
                path.fillType = if (state.winding) Path.FillType.WINDING else Path.FillType.EVEN_ODD
                paint.style = Paint.Style.FILL
                paint.color = brush.color
                target.drawPath(path, paint)
            }
            if (pen != null) { // Non-solid pen styles use a solid fallback.
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = stroke
                paint.color = pen.color
                target.drawPath(path, paint)
            }
        }

        private fun text(r: Record, wide: Boolean) {
            val refX = r.int(36); val refY = r.int(40); val count = r.int(44)
            val offset = r.int(48); val options = r.int(52); val advances = r.int(72)
            checkEmf(count in 0..min(MAX_TEXT_RECORD, textLeft))
            if (count == 0) return
            val byteCount = count * if (wide) 2 else 1
            checkEmf(offset >= 76 && r.fits(offset, byteCount))
            checkEmf(advances == 0 || (advances >= 76 && r.fits(advances, count * if (options and 0x2000 != 0) 8 else 4)))
            textLeft -= count
            if (pathBracket || (options and 0x10) != 0 || (state.textAlign and 1) != 0) return // glyph indices / TA_UPDATECP
            val label = r.string(offset, byteCount, if (wide) Charsets.UTF_16LE else ansi).trimEnd('\u0000')
            if (label.isBlank()) return
            val map = mapping()
            var x = map.x(refX, refY)
            var y = map.y(refX, refY)
            paint.style = Paint.Style.FILL
            paint.color = state.textColor
            paint.textSize = (state.font.height * Math.hypot(map.t.c, map.t.d)).toFloat().coerceIn(1f, 512f)
            val fontStyle = when {
                state.font.bold && state.font.italic -> Typeface.BOLD_ITALIC
                state.font.bold -> Typeface.BOLD
                state.font.italic -> Typeface.ITALIC
                else -> Typeface.NORMAL
            }
            paint.typeface = Typeface.defaultFromStyle(fontStyle)
            val measured = paint.measureText(label)
            x -= when (state.textAlign and 6) { 6 -> measured / 2; 2 -> measured; else -> 0f }
            val metrics = paint.fontMetrics
            y -= when (state.textAlign and 24) { 24 -> 0f; 8 -> metrics.descent; else -> metrics.ascent }
            val pad = paint.textSize
            if (!charge(x - pad, y + metrics.top, x + measured + pad, y + metrics.bottom)) return
            target().drawText(label, x, y, paint)
        }

        private fun charge(l: Float, t: Float, r: Float, b: Float, passes: Int = 1): Boolean {
            val w = minOf(width.toFloat(), r) - maxOf(0f, l)
            val h = minOf(height.toFloat(), b) - maxOf(0f, t)
            if (w <= 0f || h <= 0f) return false
            areaLeft -= ceil(w).toLong() * ceil(h).toLong() * passes
            checkEmf(areaLeft >= 0)
            return true
        }

        private fun target(): Canvas = canvas ?: Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            .also { bitmap = it }.let { Canvas(it).also { result -> canvas = result } }
    }

    private fun colorRef(value: Int): Int = Color.rgb(value and 0xff, (value ushr 8) and 0xff, (value ushr 16) and 0xff)
}
