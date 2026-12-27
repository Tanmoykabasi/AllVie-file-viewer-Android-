package com.allvie.app.data.repository

import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FileRepositoryTextTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val repository = FileRepository(context)

    @Test fun preservesUnicodeLineEndingsAndTabs() = runBlocking {
        val text = "first\tCafé\r\nsecond\t雪 😀\n"
        val versions = listOf(
            text.toByteArray(),
            "\uFEFF$text".toByteArray(),
            "\uFEFF$text".toByteArray(Charsets.UTF_16LE),
            "\uFEFF$text".toByteArray(Charsets.UTF_16BE)
        )
        for (bytes in versions) withTextFile(bytes) { uri ->
            assertEquals(text, repository.loadTextContent(uri))
        }
    }

    @Test fun readsWindows1252WhenTextIsNotUtf8() = runBlocking {
        val text = "Café\t€\r\n“hello”"
        withTextFile(text.toByteArray(charset("windows-1252"))) { uri ->
            assertEquals(text, repository.loadTextContent(uri))
        }
    }

    @Test fun emptyFileReturnsEmptyText() = runBlocking {
        withTextFile(ByteArray(0)) { uri ->
            assertEquals("", repository.loadTextContent(uri))
        }
    }

    @Test fun truncatedPreviewDoesNotShowHalfACharacter() = runBlocking {
        val limit = 1024
        val utf8Prefix = "x".repeat(limit - 1)
        val utf16Prefix = "x".repeat((limit - 4) / 2)
        val notice = "\n\n[Preview truncated at 1 KB]"
        withTextFile("$utf8Prefix😀".toByteArray()) { uri ->
            assertEquals(utf8Prefix + notice, repository.loadTextContent(uri, limit))
        }
        withTextFile("\uFEFF$utf16Prefix😀".toByteArray(Charsets.UTF_16LE)) { uri ->
            assertEquals(utf16Prefix + notice, repository.loadTextContent(uri, limit))
        }
    }

    @Test fun missingFileIsReportedAsAnErrorNotDocumentContent() {
        val missing = File(context.cacheDir, "missing-txt-${System.nanoTime()}.txt")
        val error = assertThrows(IOException::class.java) {
            runBlocking { repository.loadTextContent(Uri.fromFile(missing).toString()) }
        }
        assertEquals("Unable to read this text file.", error.message)
    }

    private suspend fun withTextFile(bytes: ByteArray, action: suspend (String) -> Unit) {
        val source = File.createTempFile("txt-reader-", ".txt", context.cacheDir)
        try {
            source.writeBytes(bytes)
            action(Uri.fromFile(source).toString())
        } finally {
            source.delete()
        }
    }
}
