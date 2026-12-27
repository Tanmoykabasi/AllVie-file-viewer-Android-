package com.allvie.app

import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.allvie.app.domain.model.FileCategory
import com.allvie.app.domain.model.FileItem
import com.allvie.app.util.buildShareIntent
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ShareIntentTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private fun fixture(name: String): FileItem {
        val file = File(context.filesDir, "share-tests/$name")
        file.parentFile!!.mkdirs()
        file.writeText("benign fixture")
        return FileItem(android.net.Uri.fromFile(file).toString(), name, "text/plain", FileCategory.TEXT, file.length(), 0, "Test")
    }

    @Test fun singleAttachmentHasQaAuthorityAndReadGrant() {
        val intent = buildShareIntent(context, listOf(fixture("one.txt"))).getOrThrow()
        assertEquals(Intent.ACTION_SEND, intent.action)
        assertEquals("text/plain", intent.type)
        val uri = intent.getParcelableExtra<android.net.Uri>(Intent.EXTRA_STREAM)!!
        assertEquals("${context.packageName}.fileprovider", uri.authority)
        assertEquals("content", uri.scheme)
        assertEquals(uri, intent.clipData!!.getItemAt(0).uri)
        assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
    }

    @Test fun batchContainsEveryAttachment() {
        val intent = buildShareIntent(context, listOf(fixture("two.txt"), fixture("three.txt"))).getOrThrow()
        assertEquals(Intent.ACTION_SEND_MULTIPLE, intent.action)
        assertEquals(2, intent.getParcelableArrayListExtra<android.net.Uri>(Intent.EXTRA_STREAM)!!.size)
        assertEquals(2, intent.clipData!!.itemCount)
    }

    @Test fun invalidAttachmentDoesNotProducePartialBatch() {
        val missing = fixture("missing.txt")
        File(android.net.Uri.parse(missing.uriString).path!!).delete()
        assertTrue(buildShareIntent(context, listOf(fixture("valid.txt"), missing)).isFailure)
    }

    @Test fun nonDocumentSchemeIsRejected() {
        assertTrue(buildShareIntent(context, listOf(fixture("url.txt").copy(uriString = "https://example.com/document"))).isFailure)
    }
}
