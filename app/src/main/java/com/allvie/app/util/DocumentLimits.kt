package com.allvie.app.util

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipInputStream
import kotlin.math.min

internal data class OfficeZipLimits(
    val maxEntryBytes: Long = DocumentLimits.MAX_OFFICE_ENTRY_BYTES,
    val maxExpandedBytes: Long = DocumentLimits.MAX_OFFICE_EXPANDED_BYTES,
    val maxEntries: Int = 2_048
)

object DocumentLimits {
    const val MAX_DOCUMENT_BYTES = 64L * 1024 * 1024
    const val MAX_OFFICE_ENTRY_BYTES = 8L * 1024 * 1024
    const val MAX_OFFICE_EXPANDED_BYTES = 32L * 1024 * 1024

    // Callers own both streams and must remove partial output when copying fails.
    @Throws(IOException::class)
    fun copy(
        input: InputStream,
        output: OutputStream,
        maxBytes: Long,
        checkCancelled: () -> Unit = {},
        onProgress: (Long) -> Unit = {}
    ): Long {
        require(maxBytes >= 0) { "Byte limit must not be negative." }
        val chunk = ByteArray(8_192)
        var total = 0L
        while (true) {
            checkCancelled()
            val remaining = maxBytes - total
            val requested = if (remaining >= chunk.size) chunk.size else (remaining + 1).toInt()
            var count = input.read(chunk, 0, requested)
            if (count < 0) return total
            if (count == 0) {
                val next = input.read()
                if (next < 0) return total
                chunk[0] = next.toByte()
                count = 1
            }
            if (count.toLong() > remaining) {
                throw IOException("Document exceeds the $maxBytes byte limit.")
            }
            output.write(chunk, 0, count)
            total += count
            onProgress(total)
        }
    }

    internal fun readOfficeEntries(
        input: InputStream,
        limits: OfficeZipLimits = OfficeZipLimits(),
        maxSelectedEntries: Int = Int.MAX_VALUE,
        onSelectedEntriesTruncated: () -> Unit = {},
        include: (String) -> Boolean
    ): Map<String, ByteArray> {
        require(limits.maxEntryBytes >= 0 && limits.maxExpandedBytes >= 0 && limits.maxEntries > 0)
        require(maxSelectedEntries > 0)
        val result = linkedMapOf<String, ByteArray>()
        val selectedNames = hashSetOf<String>()
        var selectedEntriesTruncated = false
        val discard = object : OutputStream() {
            override fun write(value: Int) = Unit
            override fun write(bytes: ByteArray, offset: Int, length: Int) = Unit
        }
        var expandedBytes = 0L
        var visitedEntries = 0
        ZipInputStream(BufferedInputStream(input)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (++visitedEntries > limits.maxEntries) {
                    throw IOException("Office archive exceeds the ${limits.maxEntries} entry limit.")
                }
                val selected = !entry.isDirectory && include(entry.name)
                if (selected && !selectedNames.add(entry.name)) {
                    throw IOException("Office archive contains duplicate entry ${entry.name}.")
                }
                // The preview cap limits retention, not validation of the archive suffix.
                val retained = selected && result.size < maxSelectedEntries
                if (selected && !retained) selectedEntriesTruncated = true
                val output = if (retained) ByteArrayOutputStream() else null
                // Consume excluded entries too: nextEntry/closeEntry would otherwise drain them uncounted.
                expandedBytes += copy(zip, output ?: discard,
                    min(limits.maxEntryBytes, limits.maxExpandedBytes - expandedBytes))
                if (output != null) result[entry.name] = output.toByteArray()
            }
        }
        if (selectedEntriesTruncated) onSelectedEntriesTruncated()
        return result
    }
}
