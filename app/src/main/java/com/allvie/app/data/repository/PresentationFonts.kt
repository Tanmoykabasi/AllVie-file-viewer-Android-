package com.allvie.app.data.repository

import android.graphics.Paint
import android.graphics.Typeface
import android.text.TextPaint
import android.text.style.MetricAffectingSpan
import android.util.LruCache
import android.util.Xml
import java.io.ByteArrayInputStream
import java.util.Locale
import org.xmlpull.v1.XmlPullParser

internal class PresentationFontSpan(private val font: Typeface) : MetricAffectingSpan() {
    override fun updateDrawState(textPaint: TextPaint) { textPaint.typeface = font }
    override fun updateMeasureState(textPaint: TextPaint) { textPaint.typeface = font }
}

internal object PresentationFonts {
    private val faces = LruCache<Pair<String, Int>, Typeface>(128)
    private val serif = setOf("times new roman", "cambria", "georgia", "garamond", "palatino linotype", "book antiqua", "baskerville", "bookman old style")
    private val mono = setOf("courier new", "courier", "consolas", "lucida console", "cascadia mono", "cascadia code")
    private val sans by lazy { Typeface.create("sans-serif", Typeface.NORMAL) }
    private val unknown by lazy { Typeface.create("allvie-font-unavailable", Typeface.NORMAL) }
    private val serifCollapsed by lazy { matchesMetrics(Typeface.create("serif", Typeface.NORMAL), sans) }
    private val monoCollapsed by lazy { matchesMetrics(Typeface.create("monospace", Typeface.NORMAL), sans) }

    fun typeface(name: String?, style: Int): Typeface {
        val requested = name?.trim()?.take(128)?.takeIf { it.isNotEmpty() } ?: "sans-serif"
        val key = requested to style
        faces.get(key)?.let { return it }
        val family = requested.lowercase(Locale.ROOT)
        val resolved = when {
            family == "serif" || family == "monospace" || family == "sans-serif" -> family
            !matchesMetrics(Typeface.create(requested, Typeface.NORMAL), unknown) -> requested
            family in serif -> "serif"
            family in mono -> "monospace"
            else -> "sans-serif"
        }
        val face = when {
            resolved == "serif" && serifCollapsed -> {
                val suffix = when (style) {
                    Typeface.BOLD -> "Bold"
                    Typeface.ITALIC -> "Italic"
                    Typeface.BOLD_ITALIC -> "BoldItalic"
                    else -> "Regular"
                }
                systemFace("NotoSerif-$suffix.ttf", Typeface.NORMAL)
            }
            resolved == "monospace" && monoCollapsed -> systemFace("DroidSansMono.ttf", style)
            else -> null
        } ?: Typeface.create(resolved, style)
        return face.also { faces.put(key, it) }
    }

    // Some system font themes alias every generic family to the same face. Use only known
    // system files in that case, never a path provided by the presentation.
    private fun systemFace(file: String, style: Int): Typeface? = runCatching {
        Typeface.create(Typeface.createFromFile("/system/fonts/$file"), style)
    }.getOrNull()

    private fun matchesMetrics(first: Typeface, second: Typeface): Boolean {
        if (first == second) return true
        val paint = Paint().apply { textSize = 32f }
        return listOf("WWii0123", "PowerPoint Font Check", "ABCDEFG").all { sample ->
            paint.typeface = first
            val width = paint.measureText(sample)
            paint.typeface = second
            width == paint.measureText(sample)
        }
    }
}

internal class PptxFontTheme(private val names: Map<String, String> = emptyMap()) {
    fun resolve(name: String): String? {
        if (!name.startsWith('+')) return name.takeIf { it.isNotBlank() }
        return names[name] ?: when (name) {
            "+mj-ea", "+mj-cs" -> names["+mj-lt"]
            "+mn-ea", "+mn-cs" -> names["+mn-lt"]
            else -> null
        }
    }

    fun defaultFamily(title: Boolean): String? = names[if (title) "+mj-lt" else "+mn-lt"]

    companion object {
        fun parse(bytes: ByteArray?): PptxFontTheme {
            if (bytes == null) return PptxFontTheme()
            return runCatching {
                val names = mutableMapOf<String, String>()
                val parser = Xml.newPullParser()
                parser.setInput(ByteArrayInputStream(bytes), null)
                var scheme = -1
                var family: String? = null
                while (parser.next() != XmlPullParser.END_DOCUMENT) {
                    val name = parser.name?.substringAfter(':')
                    if (parser.eventType == XmlPullParser.END_TAG) {
                        if (parser.depth == scheme) break
                        if (scheme >= 0 && parser.depth == scheme + 1) family = null
                    } else if (parser.eventType == XmlPullParser.START_TAG) {
                        if (name == "fontScheme") scheme = parser.depth
                        if (scheme < 0) continue
                        if (parser.depth == scheme + 1) family = when (name) {
                            "majorFont" -> "+mj"
                            "minorFont" -> "+mn"
                            else -> null
                        }
                        if (parser.depth == scheme + 2 && family != null) {
                            val script = when (name) { "latin" -> "lt"; "ea" -> "ea"; "cs" -> "cs"; else -> null }
                            val face = parser.getAttributeValue(null, "typeface")?.trim()?.take(128)
                            if (script != null && !face.isNullOrBlank()) names["$family-$script"] = face
                        }
                    }
                }
                PptxFontTheme(names)
            }.getOrElse { PptxFontTheme() }
        }
    }
}
