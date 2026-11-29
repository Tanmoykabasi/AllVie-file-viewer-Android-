package com.allvie.app.data.repository

import android.util.Xml
import java.io.*
import org.xmlpull.v1.XmlPullParser

/** Streaming XML, deliberately never enabling DTD or arbitrary entity processing. */
internal object XlsxXml {
    const val MAIN = "http://schemas.openxmlformats.org/spreadsheetml/2006/main"
    const val STRICT_MAIN = "http://purl.oclc.org/ooxml/spreadsheetml/main"
    const val REL = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
    const val STRICT_REL = "http://purl.oclc.org/ooxml/officeDocument/relationships"
    const val PACKAGE_REL = "http://schemas.openxmlformats.org/package/2006/relationships"
    private val predefinedEntities = setOf("amp", "lt", "gt", "apos", "quot")
    private val numericReference = Regex("#(?:[0-9]+|x[0-9A-Fa-f]+)")

    fun read(file: File, root: String, check: () -> Unit, event: (XmlPullParser, List<String>, Int) -> Unit) {
        Cursor(file, root, check).use { cursor ->
            while (true) {
                check()
                if (!cursor.next(event, check)) return
            }
        }
    }

    /** The caller may pause a worksheet at a token boundary, but must not interrupt nextToken(). */
    class Cursor(file: File, private val root: String, readCheck: () -> Unit = {}) : Closeable {
        var bytesRead = 0L; private set
        private val input = object : FilterInputStream(file.inputStream().buffered()) {
            override fun read(): Int {
                readCheck()
                return super.read().also { if (it >= 0) bytesRead++ }
            }
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                readCheck()
                return `in`.read(bytes, offset, length).also { if (it > 0) bytesRead += it }
            }
        }
        private val parser: XmlPullParser
        private val path = ArrayList<String>()
        private var roots = 0

        init {
            try {
                parser = Xml.newPullParser()
                parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
                // Android's KXml parser supports this feature; never enable declaration processing.
                parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
                require(!parser.getFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL)) { "Unsafe XLSX XML parser configuration." }
                parser.setInput(input, null)
            } catch (failure: Throwable) {
                try { input.close() } catch (closeFailure: Exception) { failure.addSuppressed(closeFailure) }
                throw failure
            }
        }

        fun next(event: (XmlPullParser, List<String>, Int) -> Unit, check: () -> Unit = {}): Boolean {
            val type = parser.nextToken()
            when (type) {
                XmlPullParser.START_TAG -> {
                    require(path.size < XlsxLimits.XML_DEPTH) { "XLSX XML nesting exceeds ${XlsxLimits.XML_DEPTH}." }
                    require(parser.attributeCount <= 64) { "Too many XLSX XML attributes." }
                    for (i in 0 until parser.attributeCount) {
                        check()
                        require(parser.getAttributeValue(i).length <= XlsxLimits.TEXT_CHARS) { "XLSX XML attribute is too long." }
                    }
                    if (path.isEmpty()) {
                        require(++roots == 1 && parser.name == root) { "Invalid XLSX $root root." }
                        val namespace = parser.namespace.orEmpty()
                        require(namespace.isEmpty() || namespace == MAIN || namespace == STRICT_MAIN ||
                            (root == "Relationships" && namespace == PACKAGE_REL)) { "Unsupported XLSX XML namespace." }
                    }
                    path.add(parser.name)
                    event(parser, path, type)
                }
                XmlPullParser.END_TAG -> {
                    require(path.isNotEmpty() && path.last() == parser.name) { "Malformed XLSX XML." }
                    event(parser, path, type)
                    path.removeAt(path.lastIndex)
                }
                XmlPullParser.DOCDECL -> throw IOException("XLSX XML document declarations/entities are not allowed.")
                XmlPullParser.ENTITY_REF -> {
                    val name = parser.name.orEmpty()
                    require((name in predefinedEntities || numericReference.matches(name)) && parser.text != null) { "XLSX XML entities are not allowed." }
                    event(parser, path, XmlPullParser.TEXT)
                }
                XmlPullParser.TEXT, XmlPullParser.CDSECT, XmlPullParser.IGNORABLE_WHITESPACE -> {
                    require(parser.text.length <= XlsxLimits.TEXT_CHARS) { "XLSX XML text exceeds the safe text limit." }
                    if (path.isEmpty()) require(parser.text.isBlank()) { "Text outside XLSX XML root." }
                    event(parser, path, XmlPullParser.TEXT)
                }
                XmlPullParser.END_DOCUMENT -> {
                    require(roots == 1 && path.isEmpty()) { "Incomplete XLSX XML." }
                    return false
                }
            }
            return true
        }

        override fun close() = input.close()
    }

    fun attribute(parser: XmlPullParser, name: String): String? = parser.getAttributeValue(null, name)
    fun relationshipId(parser: XmlPullParser): String? = parser.getAttributeValue(REL, "id")
        ?: parser.getAttributeValue(STRICT_REL, "id") ?: attribute(parser, "id")
    fun append(target: StringBuilder, text: String) {
        require(target.length.toLong() + text.length <= XlsxLimits.TEXT_CHARS) { "XLSX cell text exceeds ${XlsxLimits.TEXT_CHARS} characters; nothing was truncated." }
        target.append(text)
    }
}

internal class XlsxDiskBudget(private val directory: File) {
    var bytes = 0L; private set
    fun reserve(count: Long) {
        require(count >= 0 && bytes + count <= XlsxLimits.DISK_BYTES) { "XLSX session exceeds the 128 MiB disk quota." }
        bytes += count
    }
    fun release(count: Long) {
        check(count in 0..bytes)
        bytes -= count
    }
    fun output(file: File): OutputStream = object : FilterOutputStream(file.outputStream().buffered()) {
        override fun write(value: Int) { reserve(1); out.write(value) }
        override fun write(bytes: ByteArray, offset: Int, length: Int) { reserve(length.toLong()); out.write(bytes, offset, length) }
    }
    fun delete(file: File) {
        require(file.parentFile == directory) { "Not an owned XLSX cache file." }
        val length = file.length()
        if (file.exists()) {
            check(file.delete()) { "Could not remove owned XLSX cache file." }
            bytes -= length
        }
    }
}

internal class XlsxMetadataBudget {
    private var used = 0L
    fun add(vararg strings: String) {
        used += 128L + strings.sumOf { 2L * it.length }
        require(used <= XlsxLimits.METADATA_BYTES) { "XLSX workbook/style metadata exceeds the 2 MiB quota." }
    }
}

internal data class XlsxRelationship(val id: String, val type: String, val target: String?, val external: Boolean)
internal fun readXlsxRelationships(file: File, source: String, budget: XlsxMetadataBudget, check: () -> Unit): Map<String, XlsxRelationship> {
    val result = linkedMapOf<String, XlsxRelationship>()
    XlsxXml.read(file, "Relationships", check) { parser, path, type ->
        if (type == XmlPullParser.START_TAG && path.last() == "Relationship") {
            require(path.size == 2) { "Invalid XLSX relationship location." }
            val id = XlsxXml.attribute(parser, "Id") ?: error("XLSX relationship has no Id.")
            val relationType = XlsxXml.attribute(parser, "Type") ?: error("XLSX relationship has no Type.")
            val target = XlsxXml.attribute(parser, "Target") ?: error("XLSX relationship has no Target.")
            val mode = XlsxXml.attribute(parser, "TargetMode")
            require(mode == null || mode == "Internal" || mode == "External") { "Invalid XLSX relationship mode." }
            require(result.size < XlsxLimits.RELATIONSHIPS && id.isNotEmpty()) { "Too many XLSX relationships or an empty Id." }
            budget.add(id, relationType, target)
            val external = mode == "External"
            val resolved = if (external) null else XlsxPaths.resolve(source, target)
            require(result.put(id, XlsxRelationship(id, relationType, resolved, external)) == null) { "Duplicate XLSX relationship Id." }
        }
    }
    return result
}

internal fun XlsxRelationship.isType(name: String): Boolean = type == "${XlsxXml.REL}/$name" || type == "${XlsxXml.STRICT_REL}/$name"
