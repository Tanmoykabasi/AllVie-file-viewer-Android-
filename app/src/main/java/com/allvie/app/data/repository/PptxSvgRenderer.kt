package com.allvie.app.data.repository

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.Xml
import java.io.IOException
import java.io.StringReader
import java.nio.ByteBuffer
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException
import kotlin.math.*

/** Renders a static, allowlisted SVG subset. Null means the caller should use the PPTX raster fallback. */
internal object PptxSvgRenderer {
    const val MAX_INPUT_BYTES = 256 * 1024
    private const val MAX_SIDE = 2048
    private const val MAX_PIXELS = 2048 * 1024
    private const val MAX_DEPTH = 32
    private const val MAX_ELEMENTS = 512
    private const val MAX_SEGMENTS = 8192
    private const val MAX_OVERDRAW_PIXELS = 32.0 * 1024 * 1024
    private const val MAX_COORD = 1_000_000.0
    private const val MAX_DEVICE_COORD = 65_536f
    private const val SVG_NS = "http://www.w3.org/2000/svg"
    private const val XML_NS = "http://www.w3.org/XML/1998/namespace"

    fun render(bytes: ByteArray, requestedWidth: Int, requestedHeight: Int): Bitmap? {
        if (bytes.isEmpty() || bytes.size > MAX_INPUT_BYTES || requestedWidth <= 0 || requestedHeight <= 0) return null
        val scale = minOf(
            1.0, MAX_SIDE.toDouble() / requestedWidth, MAX_SIDE.toDouble() / requestedHeight,
            sqrt(MAX_PIXELS.toDouble() / (requestedWidth.toDouble() * requestedHeight)),
        )
        val width = (requestedWidth * scale).toInt().coerceAtLeast(1)
        val height = (requestedHeight * scale).toInt().coerceAtLeast(1)
        return try {
            val drawings = Document(width, height).parse(bytes)
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            var success = false
            try {
                val canvas = Canvas(bitmap)
                val paint = Paint(Paint.ANTI_ALIAS_FLAG)
                for (drawing in drawings) drawing.draw(canvas, paint)
                success = true
                bitmap
            } finally {
                if (!success) bitmap.recycle()
            }
        } catch (_: XmlPullParserException) {
            null
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private val presentation = setOf(
        "fill", "stroke", "color", "fill-rule", "fill-opacity", "stroke-opacity", "opacity",
        "stroke-width", "stroke-linecap", "stroke-linejoin", "stroke-miterlimit", "display", "visibility",
    )
    private val common = presentation + setOf(
        "id", "class", "style", "transform", "clip-rule", "aria-hidden", "aria-label", "aria-labelledby", "role", "focusable",
    )
    private val geometryAttributes = mapOf(
        "svg" to setOf("viewBox", "width", "height", "preserveAspectRatio", "version", "baseProfile", "overflow"),
        "g" to emptySet(),
        "path" to setOf("d"),
        "rect" to setOf("x", "y", "width", "height", "rx", "ry"),
        "circle" to setOf("cx", "cy", "r"),
        "ellipse" to setOf("cx", "cy", "rx", "ry"),
        "line" to setOf("x1", "y1", "x2", "y2"),
        "polygon" to setOf("points"),
        "polyline" to setOf("points"),
        "title" to emptySet(), "desc" to emptySet(), "defs" to emptySet(),
    )
    private val metadata = setOf("title", "desc")
    private val containers = setOf("svg", "g")
    private val basicEntities = setOf("amp", "lt", "gt", "quot", "apos")
    private val numericEntity = Regex("#(?:[0-9]+|x[0-9a-fA-F]+)")

    private class Document(private val width: Int, private val height: Int) {
        private val stack = ArrayList<Frame>()
        private val drawings = ArrayList<Drawing>()
        private val matrixValues = FloatArray(9)
        private var rootNamespace: String? = null
        private var elements = 0
        private var segments = 0
        private var overdrawPixels = 0.0

        fun parse(bytes: ByteArray): List<Drawing> {
            // PPTX icons are UTF-8. Reject DTDs before handing any text to the XML parser.
            val source = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString().removePrefix("\uFEFF")
            require('<' in source && '\u0000' !in source && !source.contains("<!DOCTYPE"))
            val xml = Xml.newPullParser()
            xml.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
            xml.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
            require(!xml.getFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL))
            xml.setInput(StringReader(source))
            while (true) when (xml.nextToken()) {
                XmlPullParser.START_TAG -> start(xml)
                XmlPullParser.END_TAG -> {
                    require(stack.isNotEmpty() && stack.last().tag == xml.name)
                    stack.removeAt(stack.lastIndex)
                }
                XmlPullParser.TEXT, XmlPullParser.CDSECT, XmlPullParser.IGNORABLE_WHITESPACE ->
                    require(stack.lastOrNull()?.tag in metadata || xml.text.orEmpty().all(::xmlSpace))
                XmlPullParser.ENTITY_REF -> {
                    val name = xml.name.orEmpty()
                    require(stack.lastOrNull()?.tag in metadata && xml.text != null &&
                        (name in basicEntities || numericEntity.matches(name)))
                }
                XmlPullParser.DOCDECL, XmlPullParser.PROCESSING_INSTRUCTION -> invalid()
                XmlPullParser.END_DOCUMENT -> {
                    require(rootNamespace != null && stack.isEmpty())
                    return drawings
                }
            }
        }

        private fun start(xml: XmlPullParser) {
            require(++elements <= MAX_ELEMENTS && stack.size < MAX_DEPTH && xml.attributeCount <= 40)
            val tag = xml.name
            val parent = stack.lastOrNull()
            val namespace = xml.namespace.orEmpty()
            if (parent == null) {
                require(rootNamespace == null && tag == "svg" && (namespace.isEmpty() || namespace == SVG_NS))
                rootNamespace = namespace
            } else {
                require(namespace == rootNamespace && tag != "svg")
                require(parent.tag in containers || (tag in metadata && parent.tag in geometryAttributes &&
                    parent.tag !in metadata && parent.tag != "defs"))
            }
            val geometry = geometryAttributes[tag] ?: invalid()
            val attributes = HashMap<String, String>()
            for (i in 0 until xml.attributeCount) {
                val attr = xml.getAttributeName(i)
                val attrNamespace = xml.getAttributeNamespace(i).orEmpty()
                if (attrNamespace == XML_NS && (attr == "lang" || attr == "space")) continue
                require(attrNamespace.isEmpty() && (attr in common || attr in geometry))
                attributes[attr] = xml.getAttributeValue(i)
            }
            val values = HashMap(attributes)
            attributes["style"]?.let { inline ->
                require(inline.length <= 4096)
                for (declaration in inline.split(';')) {
                    if (declaration.isBlank()) continue
                    val colon = declaration.indexOf(':')
                    require(colon > 0)
                    val key = declaration.substring(0, colon).trim().lowercase()
                    require(key in presentation || key == "clip-rule" || (tag == "svg" && key == "overflow"))
                    values[key] = declaration.substring(colon + 1).trim()
                }
            }
            // The bitmap is the clip for the outer SVG viewport.
            values["overflow"]?.let { require(it.trim() == "hidden") }
            val matrix = if (parent == null) viewport(attributes, width, height) else Matrix(parent.matrix)
            attributes["transform"]?.let { transforms(matrix, it) }
            checkMatrix(matrix)
            val style = (parent?.style ?: Style()).derive(values)
            val opacity = values["opacity"]?.let(::alpha) ?: 1f
            // Partial group opacity needs a compositing layer. Prefer the original raster instead.
            require(tag !in containers || opacity == 0f || opacity == 1f)
            val displayNone = when (values["display"]?.trim()) {
                null, "inline" -> false
                "none" -> true
                else -> invalid()
            }
            val hidden = parent?.hidden == true || opacity == 0f || displayNone
            stack.add(Frame(tag, matrix, style, hidden))
            val path = shape(tag, attributes) ?: return
            if (hidden || !style.visible || path.isEmpty) return
            val fill = if (tag == "line") null else style.resolve(style.fill, style.fillOpacity * opacity)
            val stroke = if (style.strokeWidth == 0f) null else style.resolve(style.stroke, style.strokeOpacity * opacity)
            // Fill and stroke overlap; scaling alpha on both would not implement object opacity.
            require(opacity == 1f || fill == null || stroke == null)
            if (fill == null && stroke == null) return
            path.fillType = style.fillType
            val bounds = RectF()
            path.computeBounds(bounds, true)
            if (stroke != null) {
                val pad = style.strokeWidth / 2f * maxOf(1.5f, style.miter.takeIf { style.join == Paint.Join.MITER } ?: 1f)
                bounds.inset(-pad, -pad)
            }
            matrix.mapRect(bounds)
            require(listOf(bounds.left, bounds.top, bounds.right, bounds.bottom).all { abs(it) <= MAX_DEVICE_COORD })
            val visibleWidth = min(width.toFloat(), bounds.right + 1) - max(0f, bounds.left - 1)
            val visibleHeight = min(height.toFloat(), bounds.bottom + 1) - max(0f, bounds.top - 1)
            if (visibleWidth <= 0f || visibleHeight <= 0f) return
            overdrawPixels += visibleWidth.toDouble() * visibleHeight * if (fill != null && stroke != null) 2 else 1
            require(overdrawPixels <= MAX_OVERDRAW_PIXELS)
            drawings.add(Drawing(matrix, path, fill, stroke, style))
        }

        private fun checkMatrix(matrix: Matrix) {
            matrix.getValues(matrixValues)
            require(matrixValues.all { abs(it) <= MAX_DEVICE_COORD })
        }

        private fun transforms(matrix: Matrix, value: String) {
            require(value.length <= 2048)
            val input = Numbers(value)
            var count = 0
            while (input.more()) {
                require(++count <= 16)
                if (count > 1 && input.peek() == ',') input.index++
                val name = input.word()
                require(input.more() && input.take() == '(')
                val end = value.indexOf(')', input.index)
                require(end >= 0)
                val args = numberList(value.substring(input.index, end), 6).map(Double::toFloat)
                input.index = end + 1
                val transform = Matrix()
                when (name) {
                    "matrix" -> {
                        require(args.size == 6)
                        val (a, b, c, d, e) = args
                        transform.setValues(floatArrayOf(a, c, e, b, d, args[5], 0f, 0f, 1f))
                    }
                    "translate" -> {
                        require(args.size in 1..2)
                        transform.setTranslate(args[0], args.getOrElse(1) { 0f })
                    }
                    "scale" -> {
                        require(args.size in 1..2)
                        transform.setScale(args[0], args.getOrElse(1) { args[0] })
                    }
                    "rotate" -> when (args.size) {
                        1 -> transform.setRotate(args[0] % 360f)
                        3 -> transform.setRotate(args[0] % 360f, args[1], args[2])
                        else -> invalid()
                    }
                    "skewX", "skewY" -> {
                        require(args.size == 1)
                        val skew = tan(Math.toRadians(args[0].toDouble())).toFloat()
                        transform.setSkew(if (name == "skewX") skew else 0f, if (name == "skewY") skew else 0f)
                    }
                    else -> invalid()
                }
                checkMatrix(transform)
                matrix.preConcat(transform)
                checkMatrix(matrix)
            }
            require(count > 0)
        }

        private fun spend(count: Int = 1) {
            segments += count
            require(segments <= MAX_SEGMENTS)
        }

        private fun shape(tag: String, attrs: Map<String, String>): Path? {
            if (tag in containers || tag in metadata || tag == "defs") return null
            fun coord(key: String) = attrs[key]?.let(::length) ?: 0f
            fun size(key: String) = coord(key).also { require(it >= 0f) }
            val path = Path()
            when (tag) {
                "path" -> parsePath(attrs["d"].orEmpty(), path, ::spend)
                "rect" -> {
                    val w = size("width"); val h = size("height")
                    val x = coord("x"); val y = coord("y")
                    val rx = (if ("rx" in attrs) size("rx") else size("ry")).coerceAtMost(w / 2)
                    val ry = (if ("ry" in attrs) size("ry") else size("rx")).coerceAtMost(h / 2)
                    if (w > 0f && h > 0f) {
                        spend(10)
                        path.addRoundRect(x, y, checked(x.toDouble() + w), checked(y.toDouble() + h), rx, ry, Path.Direction.CW)
                    }
                }
                "circle", "ellipse" -> {
                    val cx = coord("cx"); val cy = coord("cy")
                    val rx = size(if (tag == "circle") "r" else "rx")
                    val ry = if (tag == "circle") rx else size("ry")
                    if (rx > 0f && ry > 0f) {
                        spend(6)
                        path.addOval(checked(cx.toDouble() - rx), checked(cy.toDouble() - ry),
                            checked(cx.toDouble() + rx), checked(cy.toDouble() + ry), Path.Direction.CW)
                    }
                }
                "line" -> {
                    spend(2)
                    path.moveTo(coord("x1"), coord("y1"))
                    path.lineTo(coord("x2"), coord("y2"))
                }
                "polygon", "polyline" -> {
                    val numbers = Numbers(attrs["points"].orEmpty())
                    var first = true
                    while (numbers.more()) {
                        spend()
                        val x = numbers.number(!first).toFloat(); val y = numbers.number().toFloat()
                        if (first) path.moveTo(x, y) else path.lineTo(x, y)
                        first = false
                    }
                    if (tag == "polygon" && !first) { spend(); path.close() }
                }
                else -> invalid()
            }
            return path
        }
    }

    private data class Frame(val tag: String, val matrix: Matrix, val style: Style, val hidden: Boolean)

    private data class Style(
        val color: Int = Color.BLACK,
        val fill: Ink? = Ink(Color.BLACK),
        val stroke: Ink? = null,
        val fillOpacity: Float = 1f,
        val strokeOpacity: Float = 1f,
        val strokeWidth: Float = 1f,
        val fillType: Path.FillType = Path.FillType.WINDING,
        val cap: Paint.Cap = Paint.Cap.BUTT,
        val join: Paint.Join = Paint.Join.MITER,
        val miter: Float = 4f,
        val visible: Boolean = true,
    ) {
        fun derive(attrs: Map<String, String>): Style {
            fun value(key: String) = attrs[key]?.trim()?.takeUnless { it == "inherit" }
            fun ink(key: String, prior: Ink?): Ink? = when (val text = value(key)) {
                null -> prior
                "none" -> null
                "currentColor" -> Ink(null)
                else -> Ink(parseColor(text))
            }
            value("clip-rule")?.let { require(it == "evenodd" || it == "nonzero") }
            return Style(
                color = value("color")?.takeUnless { it == "currentColor" }?.let(::parseColor) ?: color,
                fill = ink("fill", fill), stroke = ink("stroke", stroke),
                fillOpacity = value("fill-opacity")?.let(::alpha) ?: fillOpacity,
                strokeOpacity = value("stroke-opacity")?.let(::alpha) ?: strokeOpacity,
                strokeWidth = value("stroke-width")?.let(::length)?.also { require(it in 0f..10_000f) } ?: strokeWidth,
                fillType = when (value("fill-rule")) {
                    null -> fillType
                    "nonzero" -> Path.FillType.WINDING
                    "evenodd" -> Path.FillType.EVEN_ODD
                    else -> invalid()
                },
                cap = when (value("stroke-linecap")) {
                    null -> cap
                    "butt" -> Paint.Cap.BUTT
                    "round" -> Paint.Cap.ROUND
                    "square" -> Paint.Cap.SQUARE
                    else -> invalid()
                },
                join = when (value("stroke-linejoin")) {
                    null -> join
                    "miter" -> Paint.Join.MITER
                    "round" -> Paint.Join.ROUND
                    "bevel" -> Paint.Join.BEVEL
                    else -> invalid()
                },
                miter = value("stroke-miterlimit")?.let(::single)?.also { require(it in 1.0..32.0) }?.toFloat() ?: miter,
                visible = when (value("visibility")) {
                    null -> visible
                    "visible" -> true
                    "hidden", "collapse" -> false
                    else -> invalid()
                },
            )
        }

        fun resolve(ink: Ink?, opacity: Float): Int? {
            ink ?: return null
            val argb = ink.color ?: color
            val alpha = (Color.alpha(argb) * opacity).roundToInt()
            return if (alpha == 0) null else (argb and 0x00ffffff) or (alpha shl 24)
        }
    }

    /** Null inside Ink represents currentColor. Null Ink represents none. */
    private data class Ink(val color: Int?)

    private data class Drawing(val matrix: Matrix, val path: Path, val fill: Int?, val stroke: Int?, val style: Style) {
        fun draw(canvas: Canvas, paint: Paint) {
            val saved = canvas.save()
            canvas.concat(matrix)
            if (fill != null) {
                paint.style = Paint.Style.FILL
                paint.color = fill
                canvas.drawPath(path, paint)
            }
            if (stroke != null) {
                paint.style = Paint.Style.STROKE
                paint.color = stroke
                paint.strokeWidth = style.strokeWidth
                paint.strokeCap = style.cap
                paint.strokeJoin = style.join
                paint.strokeMiter = style.miter
                canvas.drawPath(path, paint)
            }
            canvas.restoreToCount(saved)
        }
    }

    private val alignment = Regex("x(Min|Mid|Max)Y(Min|Mid|Max)")
    private val whitespace = Regex("[ \\t\\r\\n]+")
    private fun viewport(attrs: Map<String, String>, width: Int, height: Int): Matrix {
        val box = attrs["viewBox"]?.let { numberList(it, 4).also { values -> require(values.size == 4) } }
        val intrinsicWidth = attrs["width"]?.let { viewportLength(it, box != null) }
        val intrinsicHeight = attrs["height"]?.let { viewportLength(it, box != null) }
        val x = box?.get(0) ?: 0.0
        val y = box?.get(1) ?: 0.0
        val sourceWidth = box?.get(2) ?: intrinsicWidth ?: 300.0
        val sourceHeight = box?.get(3) ?: intrinsicHeight ?: 150.0
        require(sourceWidth > 0.0 && sourceHeight > 0.0)
        val fit = attrs["preserveAspectRatio"]?.trim()?.split(whitespace) ?: listOf("xMidYMid")
        require(fit.size in 1..2 && (fit.size == 1 || fit[1] == "meet" || fit[1] == "slice"))
        val match = if (fit[0] == "none") null else alignment.matchEntire(fit[0]) ?: invalid()
        var sx = width / sourceWidth
        var sy = height / sourceHeight
        var tx = 0.0
        var ty = 0.0
        if (box != null && match != null) {
            val scale = if (fit.getOrNull(1) == "slice") max(sx, sy) else min(sx, sy)
            sx = scale
            sy = scale
            fun offset(key: String) = when (key) { "Min" -> 0.0; "Mid" -> 0.5; else -> 1.0 }
            tx = (width - sourceWidth * scale) * offset(match.groupValues[1])
            ty = (height - sourceHeight * scale) * offset(match.groupValues[2])
        }
        return Matrix().apply {
            setValues(floatArrayOf(checked(sx), 0f, checked(tx - sx * x), 0f, checked(sy), checked(ty - sy * y), 0f, 0f, 1f))
        }
    }

    private fun viewportLength(value: String, hasViewBox: Boolean): Double {
        val text = value.trim()
        val result = if (text.endsWith('%') && hasViewBox) single(text.dropLast(1)) else length(text).toDouble()
        require(result > 0)
        return result
    }

    private val namedColors = mapOf(
        "black" to 0x000000, "silver" to 0xc0c0c0, "gray" to 0x808080, "grey" to 0x808080,
        "white" to 0xffffff, "maroon" to 0x800000, "red" to 0xff0000, "purple" to 0x800080,
        "fuchsia" to 0xff00ff, "magenta" to 0xff00ff, "green" to 0x008000, "lime" to 0x00ff00,
        "olive" to 0x808000, "yellow" to 0xffff00, "navy" to 0x000080, "blue" to 0x0000ff,
        "teal" to 0x008080, "aqua" to 0x00ffff, "cyan" to 0x00ffff, "orange" to 0xffa500,
        "darkgray" to 0xa9a9a9, "darkgrey" to 0xa9a9a9, "lightgray" to 0xd3d3d3, "lightgrey" to 0xd3d3d3,
    )

    private fun parseColor(value: String): Int {
        require(value.length <= 128)
        val text = value.lowercase()
        if (text == "transparent") return Color.TRANSPARENT
        if (text.startsWith('#')) {
            val hex = text.drop(1)
            require(hex.length in setOf(3, 4, 6, 8) && hex.all { it in '0'..'9' || it in 'a'..'f' })
            val rgba = if (hex.length <= 4) hex.map { it.digitToInt(16) * 17 }
                else hex.chunked(2).map { it.toInt(16) }
            return Color.argb(rgba.getOrElse(3) { 255 }, rgba[0], rgba[1], rgba[2])
        }
        if ((text.startsWith("rgb(") || text.startsWith("rgba(")) && text.endsWith(')')) {
            val parts = text.substringAfter('(').dropLast(1).split(',').map(String::trim)
            require(parts.size == if (text.startsWith("rgba")) 4 else 3)
            fun channel(value: String): Int = (if (value.endsWith('%')) single(value.dropLast(1)) * 255 / 100
                else single(value)).coerceIn(0.0, 255.0).roundToInt()
            return Color.argb(parts.getOrNull(3)?.let { (alpha(it) * 255).roundToInt() } ?: 255,
                channel(parts[0]), channel(parts[1]), channel(parts[2]))
        }
        return (namedColors[text] ?: invalid()) or 0xff000000.toInt()
    }

    private val numberPattern = Regex("[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][+-]?[0-9]+)?")
    private fun xmlSpace(c: Char) = c == ' ' || c == '\t' || c == '\r' || c == '\n'
    private fun invalid(): Nothing = throw IllegalArgumentException("Unsupported or invalid SVG")
    private fun checked(value: Double): Float {
        require(abs(value) <= MAX_COORD)
        return value.toFloat()
    }

    private class Numbers(private val source: String) {
        var index = 0
        fun peek(): Char? = source.getOrNull(index)
        fun take(): Char = peek()?.also { index++ } ?: invalid()
        fun more(): Boolean {
            while (peek()?.let(::xmlSpace) == true) index++
            return index < source.length
        }
        fun word(): String {
            more()
            val start = index
            while (peek()?.let { it in 'a'..'z' || it in 'A'..'Z' } == true) index++
            return source.substring(start, index)
        }
        private fun separator(comma: Boolean) {
            if (more() && comma && peek() == ',') { index++; more() }
        }
        fun number(comma: Boolean = true): Double {
            separator(comma)
            val token = numberPattern.matchAt(source, index)?.value ?: invalid()
            require(token.length <= 48)
            index += token.length
            return token.toDouble().also { require(abs(it) <= MAX_COORD) }
        }
        fun flag(): Boolean {
            separator(true)
            return when (take()) { '0' -> false; '1' -> true; else -> invalid() }
        }
    }

    private fun numberList(value: String, limit: Int): List<Double> {
        val numbers = Numbers(value)
        val result = ArrayList<Double>(limit)
        while (numbers.more()) {
            require(result.size < limit)
            result.add(numbers.number(result.isNotEmpty()))
        }
        return result
    }

    private fun single(value: String): Double = numberList(value, 1).singleOrNull() ?: invalid()
    private fun length(value: String): Float = single(value.trim().removeSuffix("px")).toFloat()
    private fun alpha(value: String): Float {
        val text = value.trim()
        return (if (text.endsWith('%')) single(text.dropLast(1)) / 100 else single(text)).coerceIn(0.0, 1.0).toFloat()
    }

    private fun parsePath(value: String, path: Path, spend: (Int) -> Unit) {
        val input = Numbers(value)
        var command = ' '
        var previous = ' '
        var x = 0.0; var y = 0.0
        var moveX = 0.0; var moveY = 0.0
        var controlX = 0.0; var controlY = 0.0
        while (input.more()) {
            spend(1)
            val explicit = input.peek()?.let { it in 'a'..'z' || it in 'A'..'Z' } == true
            if (explicit) command = input.take()
            val op = command.uppercaseChar()
            require(previous != ' ' || op == 'M')
            val relative = command.isLowerCase()
            var comma = !explicit
            fun number(): Double = input.number(comma).also { comma = true }
            fun nextX() = number() + if (relative) x else 0.0
            fun nextY() = number() + if (relative) y else 0.0
            var endX = x; var endY = y
            fun end() { endX = nextX(); endY = nextY() }
            fun line() = path.lineTo(checked(endX), checked(endY))
            fun cubic(firstX: Double, firstY: Double, secondX: Double, secondY: Double) {
                end()
                path.cubicTo(checked(firstX), checked(firstY), checked(secondX), checked(secondY), checked(endX), checked(endY))
                controlX = secondX; controlY = secondY
            }
            fun quad(cx: Double, cy: Double) {
                end()
                path.quadTo(checked(cx), checked(cy), checked(endX), checked(endY))
                controlX = cx; controlY = cy
            }
            when (op) {
                'M' -> {
                    end()
                    path.moveTo(checked(endX), checked(endY))
                    moveX = endX; moveY = endY
                    command = if (relative) 'l' else 'L'
                }
                'Z' -> {
                    require(explicit)
                    path.close()
                    endX = moveX; endY = moveY
                }
                'L' -> { end(); line() }
                'H' -> { endX = nextX(); line() }
                'V' -> { endY = nextY(); line() }
                'C' -> cubic(nextX(), nextY(), nextX(), nextY())
                'S' -> cubic(
                    if (previous == 'C' || previous == 'S') 2 * x - controlX else x,
                    if (previous == 'C' || previous == 'S') 2 * y - controlY else y,
                    nextX(), nextY(),
                )
                'Q' -> quad(nextX(), nextY())
                'T' -> quad(
                    if (previous == 'Q' || previous == 'T') 2 * x - controlX else x,
                    if (previous == 'Q' || previous == 'T') 2 * y - controlY else y,
                )
                'A' -> {
                    val rx = number(); val ry = number(); val rotation = number()
                    val large = input.flag(); val sweep = input.flag()
                    end()
                    checked(endX); checked(endY)
                    require(rx >= 0 && ry >= 0)
                    when {
                        x == endX && y == endY -> Unit
                        rx == 0.0 || ry == 0.0 -> line()
                        else -> {
                            spend(4)
                            arc(path, x, y, endX, endY, rx, ry, rotation, large, sweep)
                        }
                    }
                }
                else -> invalid()
            }
            x = endX; y = endY; previous = op
        }
    }

    // SVG endpoint-to-center conversion; flatten to at most four cubic segments (each <= 90 degrees).
    private fun arc(path: Path, x: Double, y: Double, endX: Double, endY: Double,
                    radiusX: Double, radiusY: Double, rotation: Double, large: Boolean, sweep: Boolean) {
        require(radiusX >= 1e-6 && radiusY >= 1e-6)
        val angle = Math.toRadians(rotation % 360)
        val cosAngle = cos(angle); val sinAngle = sin(angle)
        val dx = (x - endX) / 2; val dy = (y - endY) / 2
        val px = cosAngle * dx + sinAngle * dy
        val py = -sinAngle * dx + cosAngle * dy
        val correction = max(1.0, hypot(px / radiusX, py / radiusY))
        val rx = radiusX * correction; val ry = radiusY * correction
        checked(rx); checked(ry)
        val nx = px / rx; val ny = py / ry
        val norm = nx * nx + ny * ny
        require(norm > 0.0)
        val factor = sqrt(max(0.0, (1.0 - norm) / norm)) * if (large == sweep) -1 else 1
        val cx0 = factor * ny; val cy0 = -factor * nx
        val cx = cosAngle * rx * cx0 - sinAngle * ry * cy0 + (x + endX) / 2
        val cy = sinAngle * rx * cx0 + cosAngle * ry * cy0 + (y + endY) / 2
        var from = atan2(ny - cy0, nx - cx0)
        val to = atan2(-ny - cy0, -nx - cx0)
        var delta = to - from
        if (sweep && delta < 0) delta += 2 * PI
        if (!sweep && delta > 0) delta -= 2 * PI
        val steps = ceil(abs(delta) / (PI / 2)).toInt().coerceIn(1, 4)
        val step = delta / steps
        fun pxAt(t: Double) = cx + cosAngle * rx * cos(t) - sinAngle * ry * sin(t)
        fun pyAt(t: Double) = cy + sinAngle * rx * cos(t) + cosAngle * ry * sin(t)
        fun dxAt(t: Double) = -cosAngle * rx * sin(t) - sinAngle * ry * cos(t)
        fun dyAt(t: Double) = -sinAngle * rx * sin(t) + cosAngle * ry * cos(t)
        val k = 4.0 / 3 * tan(step / 4)
        var startX = x; var startY = y
        for (i in 1..steps) {
            val finish = from + step
            val nextX = if (i == steps) endX else pxAt(finish)
            val nextY = if (i == steps) endY else pyAt(finish)
            path.cubicTo(checked(startX + k * dxAt(from)), checked(startY + k * dyAt(from)),
                checked(nextX - k * dxAt(finish)), checked(nextY - k * dyAt(finish)), checked(nextX), checked(nextY))
            from = finish; startX = nextX; startY = nextY
        }
    }
}
