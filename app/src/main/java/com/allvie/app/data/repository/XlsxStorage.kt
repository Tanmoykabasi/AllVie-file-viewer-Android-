package com.allvie.app.data.repository

import java.io.*
import java.util.Locale
import org.apache.poi.ss.usermodel.BuiltinFormats
import org.apache.poi.ss.usermodel.DataFormatter

/** These limits fail explicitly; no value or metadata is silently discarded. */
internal object XlsxLimits {
    const val DISK_BYTES = 128L * 1024 * 1024
    const val INDEX_BYTES = 16L * 1024 * 1024
    const val RECORD_BYTES = 64L * 1024 * 1024
    const val SHARED_BYTES = 16L * 1024 * 1024
    const val SHARED_COUNT = 262_144
    const val METADATA_BYTES = 2L * 1024 * 1024
    const val CACHE_BYTES = 4L * 1024 * 1024
    const val RESULT_BYTES = 8L * 1024 * 1024
    const val RESULT_CELLS = 20_000
    const val TEXT_CHARS = 1_048_576
    const val XML_DEPTH = 64
    const val SHEETS = 256
    const val STYLES = 8_192
    const val FORMAT_CHARS = 4_096
    const val RELATIONSHIPS = 2_048
    const val ENTRIES = 2_048
}

internal object XlsxPaths {
    fun entry(name: String): String {
        require(name.isNotEmpty() && name.length <= 1_024 && !name.startsWith('/')) { "Invalid XLSX package path." }
        require(name.none { it == '\\' || it == ':' || it == '%' || it == '#' || it == '?' || it.code < 32 }) { "Unsafe XLSX package path." }
        val parts = name.split('/')
        require(parts.all { it.isNotEmpty() && it != "." && it != ".." }) { "XLSX package path escapes or is not canonical." }
        return name
    }

    fun resolve(source: String, target: String): String {
        if (source.isNotEmpty()) entry(source)
        require(target.isNotEmpty() && target.length <= 1_024 && !target.startsWith("//")) { "Invalid/external XLSX relationship target." }
        require(target.none { it == '\\' || it == ':' || it == '%' || it == '#' || it == '?' || it.code < 32 }) { "Unsafe XLSX relationship target." }
        val segments = ArrayList<String>()
        if (!target.startsWith('/')) {
            val parent = source.substringBeforeLast('/', "")
            if (parent.isNotEmpty()) segments.addAll(parent.split('/'))
        }
        val relative = if (target.startsWith('/')) target.substring(1) else target
        for (segment in relative.split('/')) {
            require(segment.isNotEmpty()) { "Non-canonical XLSX relationship target." }
            when (segment) {
                "." -> Unit
                ".." -> {
                    require(segments.isNotEmpty()) { "XLSX relationship escapes the package root." }
                    segments.removeAt(segments.lastIndex)
                }
                else -> segments.add(segment)
            }
        }
        return entry(segments.joinToString("/"))
    }

    fun relationships(part: String): String {
        val parent = part.substringBeforeLast('/', "")
        val file = part.substringAfterLast('/')
        return if (parent.isEmpty()) "_rels/$file.rels" else "$parent/_rels/$file.rels"
    }
}

/** ST_Xstring escapes are decoded once, so _x005F_x000D_ stays literal _x000D_. */
internal object XlsxStrings {
    fun decode(source: String, check: () -> Unit = {}): String {
        require(source.length <= XlsxLimits.TEXT_CHARS) { "XLSX text exceeds the safe text limit." }
        if (!source.contains("_x")) return source
        val output = StringBuilder(source.length)
        scanEscapes(source, check) { output.append(it) }
        return output.toString()
    }

    fun validate(source: String, check: () -> Unit) {
        require(source.length <= XlsxLimits.TEXT_CHARS) { "XLSX text exceeds the safe text limit." }
        if (source.contains("_x")) scanEscapes(source, check) {}
    }

    private inline fun scanEscapes(source: String, check: () -> Unit, character: (Char) -> Unit) {
        var position = 0
        var expectLow = false
        var steps = 0
        while (position < source.length) {
            if (steps++ and 1_023 == 0) check()
            val escaped = position + 6 < source.length && source[position] == '_' &&
                source[position + 1] == 'x' && source[position + 6] == '_' &&
                (position + 2..position + 5).all { source[it].digitToIntOrNull(16) != null }
            val decoded = if (escaped) {
                var code = 0
                for (i in position + 2..position + 5) code = code * 16 + source[i].digitToInt(16)
                position += 7
                code.toChar()
            } else source[position++]
            require(Character.isLowSurrogate(decoded) == expectLow) { "XLSX escaped text contains an unpaired surrogate; no text was replaced." }
            expectLow = Character.isHighSurrogate(decoded)
            character(decoded)
        }
        require(!expectLow) { "XLSX escaped text contains an unpaired surrogate; no text was replaced." }
    }
}

internal class XlsxScalarFormatter(private val date1904: Boolean) {
    private val formatter = DataFormatter(Locale.US)
    fun formatDate(raw: String, formatId: Int, custom: String?): String {
        if (formatId == 0 && custom == null) return raw
        val date = try {
            try { java.time.OffsetDateTime.parse(raw).toLocalDateTime() }
            catch (_: java.time.format.DateTimeParseException) {
                try { java.time.LocalDateTime.parse(raw) }
                catch (_: java.time.format.DateTimeParseException) { java.time.LocalDate.parse(raw).atStartOfDay() }
            }
        } catch (_: java.time.format.DateTimeParseException) { return raw }
        val epoch = if (date1904) java.time.LocalDate.of(1904, 1, 1) else java.time.LocalDate.of(1899, 12, 31)
        var days = java.time.temporal.ChronoUnit.DAYS.between(epoch, date.toLocalDate())
        if (!date1904 && date.toLocalDate() >= java.time.LocalDate.of(1900, 3, 1)) days++
        val serial = days.toDouble() + date.toLocalTime().toNanoOfDay() / 86_400_000_000_000.0
        return format(serial.toString(), formatId, custom)
    }
    fun format(raw: String, formatId: Int, custom: String?): String {
        val number = raw.toDoubleOrNull() ?: return raw
        if (!number.isFinite()) return raw
        val format = custom ?: BuiltinFormats.getBuiltinFormat(formatId)
        // Unknown/custom formats never replace the original scalar with a false blank.
        if (format == null) return raw
        return try {
            formatter.formatRawCellContents(number, formatId, format, date1904).ifEmpty { raw }
        } catch (_: RuntimeException) { raw }
    }
}

internal enum class XlsxCellType(val xml: String) {
    NUMBER("n"), SHARED("s"), INLINE("inlineStr"), STRING("str"), BOOLEAN("b"), ERROR("e"), DATE("d");

    companion object {
        private val byXml = entries.associateBy { it.xml }
        fun parse(value: String): XlsxCellType = byXml[value] ?: error("Unsupported XLSX cell type: $value.")
    }
}

/** Raw records do not expand shared strings, format scalars or duplicate long inline values. */
internal data class XlsxRawCell(
    val row: Int, val column: Int, val type: XlsxCellType, val style: Int,
    val raw: String, val formula: String?, val valueSeen: Boolean, val cached: Boolean
) {
    fun display(styles: XlsxStyles, shared: XlsxSharedStrings?, formatter: XlsxScalarFormatter, check: () -> Unit): SpreadsheetCell {
        val style = styles.style(style)
        val value = when {
            !cached -> "#No cached result"
            type == XlsxCellType.INLINE || type == XlsxCellType.STRING -> XlsxStrings.decode(raw, check)
            type == XlsxCellType.SHARED && valueSeen -> requireNotNull(shared).get(raw.trim().toInt(), check)
            type == XlsxCellType.BOOLEAN && valueSeen -> when (raw.trim()) { "1" -> "TRUE"; "0" -> "FALSE"; else -> raw }
            type == XlsxCellType.NUMBER && valueSeen -> formatter.format(raw.trim(), style.formatId, styles.formats[style.formatId])
            type == XlsxCellType.DATE && valueSeen -> formatter.formatDate(raw.trim(), style.formatId, styles.formats[style.formatId])
            else -> raw
        }
        require(value.length <= XlsxLimits.TEXT_CHARS) { "Formatted XLSX cell exceeds the safe text limit; no value was truncated." }
        return SpreadsheetCell(row, column, value, raw, formula, cached,
            style.bold, style.foreground, style.background, style.alignment)
    }
}

internal object XlsxCellCodec {
    fun encode(cell: XlsxRawCell): ByteArray {
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).use { out ->
            out.writeInt(cell.row); out.writeInt(cell.column); out.writeByte(cell.type.ordinal); out.writeInt(cell.style)
            out.string(cell.raw)
            out.writeBoolean(cell.formula != null); cell.formula?.let { out.string(it) }
            out.writeBoolean(cell.valueSeen); out.writeBoolean(cell.cached)
        }
        return buffer.toByteArray()
    }
    fun decode(bytes: ByteArray): XlsxRawCell = DataInputStream(ByteArrayInputStream(bytes)).use { input ->
        val cell = XlsxRawCell(input.readInt(), input.readInt(), XlsxCellType.entries[input.readUnsignedByte()], input.readInt(),
            input.string(), if (input.readBoolean()) input.string() else null, input.readBoolean(), input.readBoolean())
        require(input.available() == 0) { "Corrupt XLSX cache record." }
        cell
    }
    fun decodedBytes(cell: SpreadsheetCell): Long = 160L + 2L *
        (cell.value.length + cell.rawValue.length + (cell.formula?.length ?: 0) + (cell.horizontalAlignment?.length ?: 0))

    private fun DataOutputStream.string(value: String) {
        require(value.length <= XlsxLimits.TEXT_CHARS) { "XLSX cell text exceeds the safe text limit." }
        val bytes = value.toByteArray(Charsets.UTF_8)
        writeInt(bytes.size); write(bytes)
    }
    private fun DataInputStream.string(): String {
        val size = readInt()
        require(size in 0..(XlsxLimits.TEXT_CHARS * 4) && size <= available()) { "Corrupt XLSX text record." }
        return ByteArray(size).also { readFully(it) }.toString(Charsets.UTF_8)
    }
}

/** Append-only sparse records and a fixed-width disk index. Serialized by the session. */
internal class XlsxSheetIndex private constructor(
    val records: RandomAccessFile, private val index: RandomAccessFile, private val disk: XlsxDiskBudget
) : Closeable {
    private val entryBytes = java.nio.ByteBuffer.allocate(ENTRY_BYTES.toInt())
    var count = 0L; private set
    var recordBytes = 0L; private set
    var entriesRead = 0L; private set
    data class Entry(val row: Int, val column: Int, val offset: Long, val size: Int)

    fun append(cell: XlsxRawCell, bytes: ByteArray) {
        val indexBytes = count * ENTRY_BYTES
        require(recordBytes + bytes.size <= XlsxLimits.RECORD_BYTES && indexBytes + ENTRY_BYTES <= XlsxLimits.INDEX_BYTES) {
            "XLSX sparse cell records exceed the 64 MiB record/16 MiB index quota; no cells were truncated."
        }
        val added = bytes.size + ENTRY_BYTES
        disk.reserve(added)
        try {
            records.seek(recordBytes); records.write(bytes)
            entryBytes.clear()
            entryBytes.putInt(cell.row).putInt(cell.column).putLong(recordBytes).putInt(bytes.size)
            index.seek(indexBytes); index.write(entryBytes.array())
        } catch (failure: Exception) {
            // Readers only see the published count. On I/O failure also roll back the reserved tails.
            try {
                records.setLength(recordBytes); index.setLength(indexBytes); disk.release(added)
            } catch (rollback: Exception) { failure.addSuppressed(rollback) }
            throw failure
        }
        // No cancellable work between the record, index and publishing their new lengths.
        recordBytes += bytes.size; count++
    }

    fun entry(position: Long): Entry {
        require(position in 0 until count)
        index.seek(position * ENTRY_BYTES)
        index.readFully(entryBytes.array())
        entriesRead++
        entryBytes.rewind()
        return Entry(entryBytes.int, entryBytes.int, entryBytes.long, entryBytes.int)
    }
    fun firstAtRow(row: Int, check: () -> Unit): Long = lowerBound(row, 0, 0L, count, check)

    /** Seek from the current scan position; nearby row boundaries cost only a few probes. */
    fun seekAtOrAfter(row: Int, column: Int, from: Long, until: Long, check: () -> Unit): Long {
        var low = from
        var high = from
        var step = 1L
        while (high < until) {
            check()
            if (!isBefore(high, row, column)) break
            low = high + 1
            high = minOf(until, high + step)
            step *= 2
        }
        return lowerBound(row, column, low, high, check)
    }

    private fun lowerBound(row: Int, column: Int, from: Long, until: Long, check: () -> Unit): Long {
        var low = from; var high = until
        while (low < high) {
            check()
            val mid = (low + high) ushr 1
            if (isBefore(mid, row, column)) low = mid + 1 else high = mid
        }
        return low
    }

    private fun isBefore(position: Long, row: Int, column: Int): Boolean {
        val entry = entry(position)
        return entry.row < row || (entry.row == row && entry.column < column)
    }
    override fun close() { try { records.close() } finally { index.close() } }
    companion object {
        const val ENTRY_BYTES = 20L
        fun open(recordsFile: File, indexFile: File, disk: XlsxDiskBudget): XlsxSheetIndex {
            val records = RandomAccessFile(recordsFile, "rw")
            try { return XlsxSheetIndex(records, RandomAccessFile(indexFile, "rw"), disk) }
            catch (failure: Throwable) { records.close(); throw failure }
        }
    }
}

/** Bounded KMP search with Kotlin Char ignore-case folding and cancellable linear work. */
internal class XlsxTextMatcher(query: String, check: () -> Unit = {}) {
    private val needle: CharArray
    private val prefix: IntArray
    init {
        require(query.isNotEmpty() && query.length <= 4_096) { "Invalid XLSX search query." }
        needle = CharArray(query.length)
        prefix = IntArray(query.length)
        for (position in query.indices) {
            if (position and 1_023 == 0) check()
            needle[position] = fold(query[position])
        }
        var matched = 0
        var fallbackSteps = 0
        for (position in 1 until needle.size) {
            if (position and 1_023 == 0) check()
            while (matched > 0 && needle[position] != needle[matched]) {
                if (fallbackSteps++ and 1_023 == 0) check()
                matched = prefix[matched - 1]
            }
            if (needle[position] == needle[matched]) matched++
            prefix[position] = matched
        }
        check()
    }

    fun contains(text: String, check: () -> Unit = {}): Boolean {
        var matched = 0
        var fallbackSteps = 0
        for (position in text.indices) {
            if (position and 1_023 == 0) check()
            val character = fold(text[position])
            while (matched > 0 && character != needle[matched]) {
                if (fallbackSteps++ and 1_023 == 0) check()
                matched = prefix[matched - 1]
            }
            if (character == needle[matched]) matched++
            if (matched == needle.size) return true
        }
        check()
        return false
    }
    private fun fold(character: Char): Char = character.uppercaseChar().lowercaseChar()
}

internal class XlsxDecodedCache {
    private val cells = LinkedHashMap<Long, SpreadsheetCell>(32, 0.75f, true)
    var bytes: Long = 0; private set
    fun get(key: Long): SpreadsheetCell? = cells[key]
    fun put(key: Long, cell: SpreadsheetCell) {
        val cost = XlsxCellCodec.decodedBytes(cell)
        if (cost > XlsxLimits.CACHE_BYTES) return
        cells.remove(key)?.let { bytes -= XlsxCellCodec.decodedBytes(it) }
        while (bytes + cost > XlsxLimits.CACHE_BYTES && cells.isNotEmpty()) {
            val iterator = cells.entries.iterator()
            bytes -= XlsxCellCodec.decodedBytes(iterator.next().value); iterator.remove()
        }
        cells[key] = cell; bytes += cost
    }
    fun clear() { cells.clear(); bytes = 0 }
}
