package com.allvie.app.data.repository

import java.io.*
import kotlin.math.roundToInt
import org.apache.poi.hssf.util.HSSFColor
import org.xmlpull.v1.XmlPullParser

internal data class XlsxFont(val bold: Boolean = false, val color: Long? = null)
internal data class XlsxStyle(
    val formatId: Int = 0, val bold: Boolean = false, val foreground: Long? = null,
    val background: Long? = null, val alignment: String? = null
)
internal data class XlsxStyles(val cells: List<XlsxStyle>, val formats: Map<Int, String>) {
    fun style(index: Int): XlsxStyle {
        require(index >= 0 && (index < cells.size || (cells.isEmpty() && index == 0))) { "XLSX cell refers to a missing style." }
        return cells.getOrNull(index) ?: XlsxStyle()
    }
    companion object { val EMPTY = XlsxStyles(emptyList(), emptyMap()) }
}

internal fun readXlsxStyles(file: File, budget: XlsxMetadataBudget, check: () -> Unit): XlsxStyles {
    val fonts = ArrayList<XlsxFont>()
    val fills = ArrayList<Long?>()
    val formats = linkedMapOf<Int, String>()
    data class Xf(val format: Int, val font: Int, val fill: Int, var alignment: String? = null)
    val xfs = ArrayList<Xf>()
    var font = XlsxFont()
    var fill: Long? = null
    var solidFill = false
    var xf: Xf? = null
    fun bounded(size: Int) { require(size < XlsxLimits.STYLES) { "XLSX style table exceeds ${XlsxLimits.STYLES} entries." }; budget.add() }
    fun intAttribute(parser: XmlPullParser, name: String, default: Int = 0): Int {
        val value = XlsxXml.attribute(parser, name) ?: return default
        return value.toIntOrNull()?.also { require(it >= 0) { "Invalid XLSX style index." } } ?: error("Invalid XLSX style index.")
    }
    XlsxXml.read(file, "styleSheet", check) { parser, path, type ->
        if (type == XmlPullParser.START_TAG) when {
            path == listOf("styleSheet", "numFmts", "numFmt") -> {
                bounded(formats.size)
                val id = intAttribute(parser, "numFmtId")
                val code = XlsxXml.attribute(parser, "formatCode") ?: error("XLSX number format has no formatCode.")
                require(code.length <= XlsxLimits.FORMAT_CHARS) { "XLSX number format exceeds the 4096-character safe limit; no format was truncated." }
                budget.add(code)
                require(formats.put(id, code) == null) { "Duplicate XLSX number format." }
            }
            path == listOf("styleSheet", "fonts", "font") -> { bounded(fonts.size); font = XlsxFont() }
            path == listOf("styleSheet", "fonts", "font", "b") -> {
                val value = XlsxXml.attribute(parser, "val")
                font = font.copy(bold = value == null || value == "1" || value == "true")
            }
            path == listOf("styleSheet", "fonts", "font", "color") -> font = font.copy(color = xlsxColor(parser))
            path == listOf("styleSheet", "fills", "fill") -> { bounded(fills.size); fill = null; solidFill = false }
            path == listOf("styleSheet", "fills", "fill", "patternFill") -> solidFill = XlsxXml.attribute(parser, "patternType") == "solid"
            path == listOf("styleSheet", "fills", "fill", "patternFill", "fgColor") -> if (solidFill) fill = xlsxColor(parser)
            path == listOf("styleSheet", "cellXfs", "xf") -> {
                bounded(xfs.size)
                xf = Xf(intAttribute(parser, "numFmtId"), intAttribute(parser, "fontId"), intAttribute(parser, "fillId"))
            }
            path == listOf("styleSheet", "cellXfs", "xf", "alignment") -> {
                val alignment = XlsxXml.attribute(parser, "horizontal")
                if (alignment != null) { budget.add(alignment); xf?.alignment = alignment }
            }
        }
        if (type == XmlPullParser.END_TAG) when (path) {
            listOf("styleSheet", "fonts", "font") -> fonts.add(font)
            listOf("styleSheet", "fills", "fill") -> fills.add(fill)
            listOf("styleSheet", "cellXfs", "xf") -> { xfs.add(requireNotNull(xf)); xf = null }
        }
    }
    return XlsxStyles(xfs.map { item ->
        check()
        require(item.font < fonts.size || (fonts.isEmpty() && item.font == 0)) { "XLSX style refers to a missing font." }
        require(item.fill < fills.size || (fills.isEmpty() && item.fill == 0)) { "XLSX style refers to a missing fill." }
        val selected = fonts.getOrNull(item.font) ?: XlsxFont()
        XlsxStyle(item.format, selected.bold, selected.color, fills.getOrNull(item.fill), item.alignment)
    }, formats)
}

private fun xlsxColor(parser: XmlPullParser): Long? {
    val rgb = XlsxXml.attribute(parser, "rgb")
    val indexed = XlsxXml.attribute(parser, "indexed")
    val color = when {
        rgb != null -> {
            require(rgb.length == 8 && rgb.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) { "Invalid XLSX RGB color." }
            rgb.toLong(16)
        }
        indexed != null -> {
            val index = indexed.toIntOrNull() ?: error("Invalid XLSX indexed color.")
            if (index in 0..63) HSSFColor.getIndexHash()[index]?.triplet?.let { triplet ->
                0xff000000L or (triplet[0].toLong() shl 16) or (triplet[1].toLong() shl 8) or triplet[2].toLong()
            } else null
        }
        else -> null // Theme/custom color is deliberately not guessed.
    } ?: return null
    val tintRaw = XlsxXml.attribute(parser, "tint") ?: return color
    val tint = tintRaw.toDoubleOrNull() ?: error("Invalid XLSX color tint.")
    require(tint.isFinite() && tint in -1.0..1.0) { "Invalid XLSX color tint." }
    fun channel(shift: Int): Long {
        val value = ((color shr shift) and 255).toDouble()
        return (if (tint < 0) value * (1 + tint) else value * (1 - tint) + 255 * tint).roundToInt().coerceIn(0, 255).toLong()
    }
    return (color and 0xff000000L) or (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
}

internal class XlsxSharedStrings(private val data: RandomAccessFile, private val index: RandomAccessFile, val count: Int) : Closeable {
    fun get(position: Int, check: () -> Unit): String {
        require(position in 0 until count) { "XLSX cell refers to a missing shared string." }
        check(); index.seek(position * 12L)
        val offset = index.readLong(); val size = index.readInt()
        require(size in 0..XlsxLimits.TEXT_CHARS * 4 && offset >= 0 && offset + size <= data.length()) { "Invalid shared-string cache record." }
        val bytes = ByteArray(size)
        data.seek(offset)
        var copied = 0
        while (copied < size) {
            check()
            val n = data.read(bytes, copied, minOf(8_192, size - copied))
            if (n < 0) throw EOFException("Incomplete XLSX string cache.")
            copied += n
        }
        return XlsxStrings.decode(bytes.toString(Charsets.UTF_8), check)
    }
    override fun close() { try { data.close() } finally { index.close() } }
    companion object {
        fun create(xml: File, dataFile: File, indexFile: File, disk: XlsxDiskBudget, check: () -> Unit): XlsxSharedStrings {
            var count = 0
            var total = 0L
            var text: StringBuilder? = null
            try {
                DataOutputStream(disk.output(dataFile)).use { data ->
                    DataOutputStream(disk.output(indexFile)).use { index ->
                        XlsxXml.read(xml, "sst", check) { parser, path, type ->
                            if (path == listOf("sst", "si") && type == XmlPullParser.START_TAG) {
                                require(count < XlsxLimits.SHARED_COUNT) { "XLSX exceeds the shared-string count quota." }
                                text = StringBuilder()
                            }
                            if (type == XmlPullParser.TEXT && (path == listOf("sst", "si", "t") || path == listOf("sst", "si", "r", "t"))) {
                                XlsxXml.append(requireNotNull(text), parser.text)
                            }
                            if (path == listOf("sst", "si") && type == XmlPullParser.END_TAG) {
                                check()
                                val value = requireNotNull(text).toString()
                                // Validate escapes while reading the shared-string table, without materializing decoded copies.
                                XlsxStrings.validate(value, check)
                                val bytes = value.toByteArray(Charsets.UTF_8)
                                require(total + bytes.size <= XlsxLimits.SHARED_BYTES) { "XLSX shared-string disk quota exceeded." }
                                index.writeLong(total); index.writeInt(bytes.size)
                                var copied = 0
                                while (copied < bytes.size) {
                                    check(); val n = minOf(8_192, bytes.size - copied)
                                    data.write(bytes, copied, n); copied += n
                                }
                                total += bytes.size; count++; text = null
                            }
                        }
                    }
                }
                return XlsxSharedStrings(RandomAccessFile(dataFile, "r"), RandomAccessFile(indexFile, "r"), count)
            } catch (failure: Throwable) {
                disk.delete(dataFile); disk.delete(indexFile); throw failure
            }
        }
    }
}
