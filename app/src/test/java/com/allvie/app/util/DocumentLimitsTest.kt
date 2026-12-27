package com.allvie.app.util

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CancellationException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DocumentLimitsTest {
    @Test fun exactLimitCopiesCompleteStream() {
        val output = ByteArrayOutputStream()
        assertEquals(4L, DocumentLimits.copy(ByteArrayInputStream(byteArrayOf(1, 2, 3, 4)), output, 4))
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), output.toByteArray())
    }

    @Test fun oneByteOverLimitFailsWithoutWritingOverLimit() {
        val output = ByteArrayOutputStream()
        assertThrows(IOException::class.java) {
            DocumentLimits.copy(ByteArrayInputStream(ByteArray(9)), output, 8)
        }
        assertTrue(output.size() <= 8)
    }

    @Test fun emptyStreamFitsZeroLimit() {
        assertEquals(0L, DocumentLimits.copy(ByteArrayInputStream(byteArrayOf()), ByteArrayOutputStream(), 0))
        assertThrows(IOException::class.java) {
            DocumentLimits.copy(ByteArrayInputStream(byteArrayOf(1)), ByteArrayOutputStream(), 0)
        }
    }

    @Test fun shortAndZeroReadsDoNotLoseBytesOrCloseCallerStreams() {
        var closed = false
        var position = 0
        var zeroRead = true
        val input = object : InputStream() {
            override fun read(): Int = if (position < 3) ++position else -1
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                if (zeroRead) { zeroRead = false; return 0 }
                val next = read()
                if (next < 0) return -1
                bytes[offset] = next.toByte()
                return 1
            }
            override fun close() { closed = true }
        }
        val output = ByteArrayOutputStream()
        assertEquals(3L, DocumentLimits.copy(input, output, Long.MAX_VALUE))
        assertArrayEquals(byteArrayOf(1, 2, 3), output.toByteArray())
        assertTrue(!closed)
    }

    @Test fun progressAndCancellationRemainCallerControlled() {
        var progress = 0L
        DocumentLimits.copy(ByteArrayInputStream(ByteArray(7)), ByteArrayOutputStream(), 8, onProgress = { progress = it })
        assertEquals(7L, progress)
        assertThrows(CancellationException::class.java) {
            DocumentLimits.copy(ByteArrayInputStream(ByteArray(4)), ByteArrayOutputStream(), 4,
                checkCancelled = { throw CancellationException("cancelled") })
        }
    }

    @Test fun officeEntriesAreCompleteAtExactLimit() {
        val entries = DocumentLimits.readOfficeEntries(archive("sheet.xml" to "1234"),
            limits = OfficeZipLimits(4, 4, 2), include = { true })
        assertArrayEquals("1234".toByteArray(), entries.getValue("sheet.xml"))
    }

    @Test fun oversizedExcludedEntryFailsBeforeSelectedEntry() {
        assertThrows(IOException::class.java) {
            DocumentLimits.readOfficeEntries(archive("ignored.bin" to "12345", "sheet.xml" to "ok"),
                limits = OfficeZipLimits(4, 20, 3), include = { it == "sheet.xml" })
        }
    }

    @Test fun totalExpansionAndVisitedEntryCountAreBounded() {
        assertThrows(IOException::class.java) {
            DocumentLimits.readOfficeEntries(archive("a" to "123", "b" to "456"),
                limits = OfficeZipLimits(4, 5, 3), include = { true })
        }
        assertThrows(IOException::class.java) {
            DocumentLimits.readOfficeEntries(archive("ignored" to "", "sheet.xml" to "x"),
                limits = OfficeZipLimits(4, 8, 1), include = { it == "sheet.xml" })
        }
    }

    @Test fun selectedCapDoesNotBypassTrailingExcludedEntryLimit() {
        assertThrows(IOException::class.java) {
            DocumentLimits.readOfficeEntries(archive("sheet.xml" to "ok", "ignored.bin" to "12345"),
                limits = OfficeZipLimits(4, 20, 3), maxSelectedEntries = 1, include = { it == "sheet.xml" })
        }
    }

    @Test fun selectedCapDoesNotBypassTrailingTotalOrVisitedLimits() {
        assertThrows(IOException::class.java) {
            DocumentLimits.readOfficeEntries(archive("sheet.xml" to "123", "ignored.bin" to "456"),
                limits = OfficeZipLimits(4, 5, 3), maxSelectedEntries = 1, include = { it == "sheet.xml" })
        }
        assertThrows(IOException::class.java) {
            DocumentLimits.readOfficeEntries(archive("sheet.xml" to "x", "ignored.bin" to ""),
                limits = OfficeZipLimits(4, 8, 1), maxSelectedEntries = 1, include = { it == "sheet.xml" })
        }
    }

    @Test fun selectedCapRetainsOnlyRequestedEntries() {
        val entries = DocumentLimits.readOfficeEntries(archive("first.xml" to "one", "second.xml" to "two"),
            limits = OfficeZipLimits(4, 8, 3), maxSelectedEntries = 1, include = { true })
        assertEquals(setOf("first.xml"), entries.keys)
    }

    @Test fun selectedCapReportsOnlyActualOmittedSelectedEntries() {
        var truncated = false
        DocumentLimits.readOfficeEntries(archive("first.xml" to "one", "second.xml" to "two"),
            limits = OfficeZipLimits(4, 8, 3), maxSelectedEntries = 1,
            onSelectedEntriesTruncated = { truncated = true }, include = { true })
        assertTrue(truncated)
        truncated = false
        DocumentLimits.readOfficeEntries(archive("first.xml" to "one", "ignored.bin" to "two"),
            limits = OfficeZipLimits(4, 8, 3), maxSelectedEntries = 1,
            onSelectedEntriesTruncated = { truncated = true }, include = { it.endsWith(".xml") })
        assertTrue(!truncated)
    }

    private fun archive(vararg entries: Pair<String, String>): InputStream {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            entries.forEach { (name, text) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(text.toByteArray())
                zip.closeEntry()
            }
        }
        return ByteArrayInputStream(output.toByteArray())
    }
}
