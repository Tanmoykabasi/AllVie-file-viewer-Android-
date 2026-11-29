package com.allvie.app.data.repository

import android.content.Context
import android.net.Uri
import com.allvie.app.util.DocumentLimits
import java.io.*
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.xmlpull.v1.XmlPullParser

/** Native read-only XLSX session. It never instantiates a POI workbook or evaluates formulas.
 * All source, XML and index I/O is dispatched to IO and serialized per session.
 * close() marks the session closed immediately; owned-cache deletion runs on IO, not the UI thread.
 */
class XlsxWorkbookSession private constructor(
    private val directory: File,
    private val disk: XlsxDiskBudget,
    val workbook: SpreadsheetWorkbook,
    private val parts: Map<String, SheetPart>,
    private val styles: XlsxStyles,
    private val sharedStrings: XlsxSharedStrings?,
    private val date1904: Boolean
) : Closeable {
    private data class SheetPart(val metadata: SpreadsheetSheet, val file: File, val worksheet: Boolean)
    private val lock = Any()
    private val gate = Mutex()
    private val closed = AtomicBoolean(false)
    private var selected: XlsxSheetReader? = null
    private val cache = XlsxDecodedCache()
    private val formatter by lazy(LazyThreadSafetyMode.NONE) { XlsxScalarFormatter(date1904) }
    private var xmlParses = 0L
    private val recordsFile = File(directory, "selected.cells")
    private val indexFile = File(directory, "selected.index")

    /** Optional diagnostics for regression tests; not needed by the viewer. */
    data class Diagnostics(
        val sheetXmlParses: Long, val decodedCacheBytes: Long, val ownedDirectory: String,
        val indexedCells: Long, val diskBytes: Long
    )
    val diagnostics: Diagnostics get() = synchronized(lock) {
        Diagnostics(xmlParses, cache.bytes, directory.absolutePath, selected?.index?.count ?: 0, disk.bytes)
    }
    internal val indexEntriesRead: Long get() = synchronized(lock) { selected?.index?.entriesRead ?: 0L }

    suspend fun loadSheet(sheetId: String): SpreadsheetSheet = reading { check ->
        access(check) {
            val needsPrime = selected?.id != sheetId
            val ready = select(sheetId)
            if (needsPrime) ready.prime(check)
            ready.requireReadablePrefix()
            ready.snapshot()
        }
    }

    /** Reports only the current sheet, without selecting it, indexing rows or rethrowing a stored parse error. */
    internal suspend fun sheetProgress(sheetId: String): SpreadsheetSheet? = reading { check ->
        access(check) { selected?.takeIf { it.id == sheetId }?.snapshot() }
    }

    suspend fun loadWindow(sheetId: String, rows: IntRange, columns: IntRange): SpreadsheetWindow = reading { check ->
        require(!rows.isEmpty() && rows.first >= 1 && rows.last <= SpreadsheetCoordinates.MAX_ROWS) { "Invalid XLSX row window." }
        require(!columns.isEmpty() && columns.first >= 0 && columns.last < SpreadsheetCoordinates.MAX_COLUMNS) { "Invalid XLSX column window." }
        val ready = access(check) { select(sheetId) }
        // The last legal viewport cannot scroll farther to trigger validation of the worksheet suffix.
        val finalRow = rows.last == SpreadsheetCoordinates.MAX_ROWS
        val tailError = try {
            ensureCoverage(ready, if (finalRow) null else rows.last, check)
            null
        } catch (problem: IOException) {
            if (!finalRow) throw problem
            access(check) {
                requireSelected(ready)
                if (!ready.covers(rows.last)) throw problem
                problem.message ?: "Could not validate the XLSX worksheet suffix."
            }
        }
        val cells = ArrayList<SpreadsheetCell>()
        var bytes = 0L
        val (first, end) = access(check) {
            requireSelected(ready)
            val index = ready.index
            index.firstAtRow(rows.first, check) to index.firstAtRow(rows.last + 1, check)
        }
        scan(ready, first, end, check, columns = columns) { entry, index ->
            val cell = readCell(index, entry, check)
            val cost = XlsxCellCodec.decodedBytes(cell)
            bytes += cost
            if (bytes > XlsxLimits.RESULT_BYTES || cells.size >= XlsxLimits.RESULT_CELLS) {
                throw XlsxWindowLimitException("XLSX window exceeds the 8 MiB/20,000-cell result quota. Request a smaller window; no values were truncated.")
            }
            cells.add(cell)
            cost
        }
        access(check) {
            requireSelected(ready)
            SpreadsheetWindow(sheetId, rows.first, rows.last, columns.first, columns.last,
                Collections.unmodifiableList(cells), ready.snapshot(), tailError)
        }
    }

    suspend fun search(sheetId: String, query: String, limit: Int = 100, entireSheet: Boolean = false): List<SpreadsheetCell> = reading { check ->
        require(query.isNotEmpty() && query.length <= 4_096) { "Enter a search query of 1..4096 characters." }
        require(limit in 1..1_000) { "XLSX search limit must be 1..1000." }
        val matcher = XlsxTextMatcher(query, check)
        val (ready, loadedEnd) = access(check) {
            val part = worksheet(sheetId)
            if (entireSheet) select(part) to 0L
            else {
                val current = selected?.takeIf { it.id == sheetId }
                current to (current?.loadedCount(check) ?: 0L)
            }
        }
        if (ready == null) return@reading emptyList()
        val end = if (entireSheet) {
            ensureCoverage(ready, null, check)
            access(check) { requireSelected(ready); ready.index.count }
        } else loadedEnd
        val cells = ArrayList<SpreadsheetCell>()
        var bytes = 0L
        scan(ready, 0L, end, check, done = { cells.size >= limit }) { entry, index ->
            val cell = readCell(index, entry, check)
            val cost = XlsxCellCodec.decodedBytes(cell)
            if (matcher.contains(cell.value, check)) {
                bytes += cost
                require(bytes <= XlsxLimits.RESULT_BYTES) { "XLSX search result exceeds the 8 MiB quota. Reduce the requested limit." }
                cells.add(cell)
            }
            cost
        }
        Collections.unmodifiableList(cells)
    }

    private suspend fun <T> reading(action: suspend (() -> Unit) -> T): T = withContext(Dispatchers.IO) {
        val job = currentCoroutineContext()
        val check = { job.ensureActive(); check(!closed.get()) { "XLSX session is closed." } }
        check()
        action(check).also { check() }
    }

    // Mutex queues competing demands between slices. The short monitor also protects synchronous diagnostics and teardown.
    private suspend fun <T> access(check: () -> Unit, action: () -> T): T = gate.withLock {
        synchronized(lock) { check(); action().also { check() } }
    }

    private suspend fun ensureCoverage(ready: XlsxSheetReader, targetRow: Int?, check: () -> Unit) {
        while (!access(check) {
            requireSelected(ready)
            ready.advance(targetRow, check)
            ready.covers(targetRow)
        }) yield()
    }

    private suspend fun scan(ready: XlsxSheetReader, first: Long, end: Long, check: () -> Unit,
        columns: IntRange? = null, done: () -> Boolean = { false }, visit: (XlsxSheetIndex.Entry, XlsxSheetIndex) -> Long) {
        var position = first
        var skippedRow = 0
        var skippedCount = 0
        while (position < end && !done()) {
            access(check) {
                requireSelected(ready)
                val index = ready.index
                val startReads = index.entriesRead
                var decodedBytes = 0L
                while (position < end && !done()) {
                    val reads = index.entriesRead - startReads
                    if (reads >= 128L || decodedBytes + reads * XlsxSheetIndex.ENTRY_BYTES >= 128L * 1024) break
                    check()
                    val entry = index.entry(position++)
                    if (columns == null || entry.column in columns) {
                        skippedCount = 0
                        decodedBytes += visit(entry, index)
                        continue
                    }
                    if (skippedRow != entry.row) {
                        skippedRow = entry.row
                        skippedCount = 0
                    }
                    // Keep short offscreen runs sequential. Seek over a long row's prefix or suffix.
                    if (++skippedCount == 8) {
                        position = if (entry.column < columns.first) {
                            index.seekAtOrAfter(entry.row, columns.first, position, end, check)
                        } else {
                            index.seekAtOrAfter(entry.row + 1, 0, position, end, check)
                        }
                        skippedCount = 0
                    }
                }
            }
            if (position < end && !done()) yield()
        }
    }

    private fun requireSelected(reader: XlsxSheetReader) {
        if (selected !== reader) throw CancellationException("The selected XLSX worksheet changed.")
    }

    private fun worksheet(sheetId: String): SheetPart {
        val part = parts[sheetId] ?: throw IllegalArgumentException("Unknown XLSX sheet Id.")
        require(part.worksheet) { "This sheet is a chart sheet, not a cell worksheet. Charts are not supported by the native reader." }
        return part
    }

    private fun select(sheetId: String) = select(worksheet(sheetId))

    private fun select(part: SheetPart): XlsxSheetReader {
        selected?.takeIf { it.id == part.metadata.id }?.let { return it }
        val previous = selected
        selected = null
        cache.clear()
        previous?.close()
        disk.delete(recordsFile); disk.delete(indexFile)
        try {
            val result = XlsxSheetReader.open(part.file, part.metadata, styles, sharedStrings, recordsFile, indexFile, disk)
            xmlParses++
            selected = result
            return result
        } catch (failure: Exception) {
            try { disk.delete(recordsFile); disk.delete(indexFile) } catch (cleanup: Exception) { failure.addSuppressed(cleanup) }
            throw IOException("Could not open XLSX worksheet '${part.metadata.name}': ${failure.message}", failure)
        }
    }

    private fun readCell(index: XlsxSheetIndex, entry: XlsxSheetIndex.Entry, check: () -> Unit): SpreadsheetCell {
        check()
        cache.get(entry.offset)?.let { return it }
        require(entry.size in 1..(XlsxLimits.TEXT_CHARS * 8 + 256) && entry.offset >= 0 && entry.offset + entry.size <= index.recordBytes) { "Corrupt XLSX cell cache." }
        val bytes = ByteArray(entry.size)
        index.records.seek(entry.offset)
        var copied = 0
        while (copied < bytes.size) {
            check()
            val count = index.records.read(bytes, copied, minOf(8_192, bytes.size - copied))
            if (count < 0) throw EOFException("Incomplete XLSX cell cache.")
            copied += count
        }
        val raw = XlsxCellCodec.decode(bytes)
        require(raw.row == entry.row && raw.column == entry.column) { "Corrupt XLSX cell coordinates." }
        val cell = raw.display(styles, sharedStrings, formatter, check)
        cache.put(entry.offset, cell)
        return cell
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        CoroutineScope(Dispatchers.IO).launch {
            try {
                synchronized(lock) {
                    try { selected?.close() } finally {
                        selected = null; cache.clear()
                        try { sharedStrings?.close() } finally { cleanupOwned(directory) }
                    }
                }
            } catch (failure: Exception) {
                android.util.Log.w("XlsxWorkbookSession", "Could not completely close owned XLSX cache", failure)
            }
        }
    }

    companion object {
        suspend fun open(context: Context, uriString: String): XlsxWorkbookSession {
            var opened: XlsxWorkbookSession? = null
            try {
                return withContext(Dispatchers.IO) {
            val job = currentCoroutineContext()
            val check = { job.ensureActive() }
            check()
            val directory = Files.createTempDirectory(context.cacheDir.toPath(), "xlsx-session-").toFile()
            val disk = XlsxDiskBudget(directory)
            var strings: XlsxSharedStrings? = null
            try {
                val source = File(directory, "source.zip")
                openSource(context, uriString).use { input ->
                    disk.output(source).use { output -> DocumentLimits.copy(input, output, DocumentLimits.MAX_DOCUMENT_BYTES, check) }
                }
                val archive = validateArchive(source, directory, disk, check)
                disk.delete(source)
                val budget = XlsxMetadataBudget()
                val rootFile = archive["_rels/.rels"] ?: throw IOException("XLSX package has no root relationships. Open it with another app.")
                val rootRelations = readXlsxRelationships(rootFile, "", budget, check)
                val roots = rootRelations.values.filter { it.isType("officeDocument") }
                require(roots.size == 1 && !roots.single().external) { "XLSX package must have one internal workbook relationship." }
                val workbookPath = requireNotNull(roots.single().target)
                val workbookFile = archive[workbookPath] ?: throw IOException("XLSX workbook part is missing.")
                val relationFile = archive[XlsxPaths.relationships(workbookPath)] ?: throw IOException("XLSX workbook relationships are missing.")
                val relations = readXlsxRelationships(relationFile, workbookPath, budget, check)
                val sheets = ArrayList<SpreadsheetSheet>()
                val parts = linkedMapOf<String, SheetPart>()
                val notices = ArrayList<String>()
                var date1904 = false
                var propertiesSeen = false
                var sheetsSeen = false
                val targets = HashSet<String>()
                XlsxXml.read(workbookFile, "workbook", check) { parser, path, type ->
                    if (type == XmlPullParser.START_TAG && path == listOf("workbook", "workbookPr")) {
                        require(!propertiesSeen) { "Duplicate XLSX workbook properties." }; propertiesSeen = true
                        val value = XlsxXml.attribute(parser, "date1904")
                        require(value == null || value in listOf("0", "1", "false", "true")) { "Invalid XLSX date system." }
                        date1904 = value == "1" || value == "true"
                    }
                    if (type == XmlPullParser.START_TAG && path == listOf("workbook", "sheets")) {
                        require(!sheetsSeen) { "Duplicate XLSX sheets table." }; sheetsSeen = true
                    }
                    if (type == XmlPullParser.START_TAG && path.last() == "sheet") {
                        require(path == listOf("workbook", "sheets", "sheet")) { "Invalid XLSX sheet location." }
                        require(sheets.size < XlsxLimits.SHEETS) { "XLSX workbook exceeds the 256-sheet quota." }
                        val id = XlsxXml.attribute(parser, "sheetId") ?: error("XLSX sheetId is missing.")
                        require(id.toLongOrNull()?.let { it in 1..4_294_967_295L } == true) { "Invalid XLSX sheetId." }
                        val name = XlsxStrings.decode(XlsxXml.attribute(parser, "name") ?: error("XLSX sheet name is missing."), check)
                        require(name.isNotEmpty()) { "XLSX sheet name is empty." }
                        val state = XlsxXml.attribute(parser, "state") ?: "visible"
                        require(state in listOf("visible", "hidden", "veryHidden")) { "Invalid XLSX sheet visibility." }
                        val relationId = XlsxXml.relationshipId(parser) ?: error("XLSX sheet relationship Id is missing.")
                        val relation = relations[relationId] ?: error("XLSX sheet relationship is missing.")
                        require(!relation.external) { "External XLSX sheet relationships are not followed." }
                        require(relation.isType("worksheet") || relation.isType("chartsheet")) { "Unsupported XLSX sheet relationship type." }
                        val target = requireNotNull(relation.target)
                        require(targets.add(target)) { "Duplicate XLSX sheet target." }
                        val file = archive[target] ?: error("XLSX worksheet part is missing.")
                        budget.add(id, name, state, relationId, target)
                        val sheet = SpreadsheetSheet(id, name, state, isComplete = false)
                        require(parts.put(id, SheetPart(sheet, file, relation.isType("worksheet"))) == null) { "Duplicate XLSX sheetId." }
                        sheets.add(sheet)
                    }
                }
                require(sheetsSeen && sheets.isNotEmpty()) { "XLSX workbook has no sheets." }
                fun optionalPart(type: String): File? {
                    val matches = relations.values.filter { it.isType(type) }
                    require(matches.size <= 1) { "Duplicate XLSX $type relationship." }
                    val relation = matches.singleOrNull() ?: return null
                    require(!relation.external) { "External XLSX $type relationship is not followed." }
                    return archive[relation.target] ?: error("XLSX $type part is missing.")
                }
                val styles = optionalPart("styles")?.let { readXlsxStyles(it, budget, check) } ?: XlsxStyles.EMPTY
                optionalPart("sharedStrings")?.let { xml ->
                    strings = XlsxSharedStrings.create(xml, File(directory, "strings.data"), File(directory, "strings.index"), disk, check)
                }
                if (parts.values.any { !it.worksheet }) notices.add("Chart sheets are listed but cannot be rendered by this read-only reader.")
                if (rootRelations.values.any { it.external } || relations.values.any { it.external }) notices.add("External workbook relationships are not followed.")
                notices.add("Read-only cached values; formulas are not recalculated. Missing formula results are marked explicitly.")
                notices.add("Basic cell styles only. Theme colors, merged-cell layout, drawings, charts and conditional formatting are not rendered.")
                // Discard metadata XML and unrelated retained parts after parsing; only sheet XML needs to survive for sheet selection.
                val sheetFiles = parts.values.map { it.file }.toSet()
                archive.values.filter { it !in sheetFiles }.forEach { check(); disk.delete(it) }
                check()
                XlsxWorkbookSession(directory, disk,
                    SpreadsheetWorkbook(Collections.unmodifiableList(sheets), Collections.unmodifiableList(notices)),
                    Collections.unmodifiableMap(parts), styles, strings, date1904).also { opened = it }
            } catch (failure: Throwable) {
                try { strings?.close() } finally { cleanupOwned(directory) }
                throw failure
            }
                }
            } catch (failure: Throwable) {
                // withContext's prompt cancellation can discard an already-created result.
                opened?.close()
                throw failure
            }
        }

        private fun openSource(context: Context, uriString: String): InputStream {
            require(uriString.isNotBlank()) { "XLSX source URI is empty." }
            val uri = Uri.parse(uriString)
            return when (uri.scheme?.lowercase()) {
                "content" -> context.contentResolver.openInputStream(uri) ?: throw IOException("Cannot read XLSX source.")
                "file" -> {
                    require(uri.authority.isNullOrEmpty() && uri.query == null && uri.fragment == null) { "Invalid XLSX file URI." }
                    File(requireNotNull(uri.path)).inputStream()
                }
                null -> File(uriString).inputStream()
                else -> throw IOException("Unsupported XLSX source URI. Use a local file or content provider.")
            }
        }

        private fun validateArchive(source: File, directory: File, disk: XlsxDiskBudget, check: () -> Unit): Map<String, File> {
            // Central metadata verifies that every local entry belongs to the same complete ZIP.
            // Decompression/CRC validation still happens exactly once, including every excluded entry.
            data class Central(val size: Long, val crc: Long)
            val central = HashMap<String, Central>()
            ZipFile(source).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    check()
                    val entry = entries.nextElement()
                    require(central.size < XlsxLimits.ENTRIES) { "XLSX archive exceeds the 2048-entry limit." }
                    XlsxPaths.entry(if (entry.isDirectory) entry.name.removeSuffix("/") else entry.name)
                    require(central.put(entry.name, Central(entry.size, entry.crc)) == null) { "Duplicate XLSX ZIP entry." }
                    require(entry.size in 0..DocumentLimits.MAX_OFFICE_ENTRY_BYTES) { "XLSX ZIP entry exceeds the 8 MiB limit." }
                }
            }
            require(central.isNotEmpty()) { "Empty XLSX ZIP archive." }
            val result = linkedMapOf<String, File>()
            val visited = HashSet<String>()
            val discard = object : OutputStream() { override fun write(value: Int) {} ; override fun write(bytes: ByteArray, offset: Int, length: Int) {} }
            var expanded = 0L
            ZipInputStream(source.inputStream().buffered()).use { zip ->
                while (true) {
                    check()
                    val entry = zip.nextEntry ?: break
                    require(visited.size < XlsxLimits.ENTRIES && visited.add(entry.name)) { "Too many or duplicate XLSX ZIP entries." }
                    val metadata = central[entry.name] ?: error("XLSX ZIP local/central entries disagree.")
                    XlsxPaths.entry(if (entry.isDirectory) entry.name.removeSuffix("/") else entry.name)
                    // OPC relationships, not filename extensions, identify XML parts.
                    val retained = !entry.isDirectory
                    val file = if (retained) File(directory, "part-${visited.size}") else null
                    val output = file?.let { disk.output(it) }
                    val bytes = try {
                        DocumentLimits.copy(zip, output ?: discard,
                            minOf(DocumentLimits.MAX_OFFICE_ENTRY_BYTES, DocumentLimits.MAX_OFFICE_EXPANDED_BYTES - expanded), check)
                    } finally { output?.close() }
                    require(bytes == metadata.size && entry.crc == metadata.crc) { "XLSX ZIP entry size/CRC mismatch." }
                    expanded += bytes
                    if (file != null) result[entry.name] = file
                }
            }
            require(visited.size == central.size) { "Incomplete XLSX ZIP archive." }
            return result
        }

        private fun cleanupOwned(directory: File) {
            // All files are generated flat names in this newly-created directory, never source paths.
            directory.listFiles()?.forEach { file -> if (!file.isDirectory) file.delete() }
            directory.delete()
        }
    }
}
