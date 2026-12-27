package com.allvie.app

import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.allvie.app.data.repository.ExternalFileImporter
import com.allvie.app.data.repository.FileRepository
import com.allvie.app.domain.model.FileCategory
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Exercises original document references through a real provider without touching user files. */
@RunWith(AndroidJUnit4::class)
class ExternalImportDeviceTest {
    private lateinit var context: Context
    private lateinit var root: File
    private lateinit var importer: ExternalFileImporter
    private val fixtureIds = mutableListOf<String>()

    @Before fun setUp() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        assertEquals("Never mutate the production package", "com.allvie.app.qa", target.packageName)
        root = File(target.cacheDir, "external-reference-${UUID.randomUUID()}").apply { check(mkdirs()) }
        val files = File(root, "files").apply { check(mkdirs()) }
        val cache = File(root, "cache").apply { check(mkdirs()) }
        context = object : ContextWrapper(target) {
            override fun getFilesDir(): File = files
            override fun getCacheDir(): File = cache
        }
        importer = ExternalFileImporter(context)
    }

    @After fun tearDown() {
        fixtureIds.forEach { command("release", it); command("remove", it) }
        if (::root.isInitialized) assertTrue(root.deleteRecursively())
    }

    @Test fun providerReferenceKeepsItsUriAndMetadataWithoutCopying() = blocking {
        val bytes = "Original provider text: café 雪".toByteArray()
        for (declaredSize in listOf<Long?>(null, 0L, bytes.size.toLong())) {
            val uri = register(bytes, declaredSize)
            val item = importer.import(uri, null, 0)
            assertEquals(uri.toString(), item.uriString)
            assertEquals("fixture.txt", item.displayName)
            assertEquals("text/plain", item.mimeType)
            assertEquals(FileCategory.TEXT, item.category)
            assertEquals(declaredSize ?: 0L, item.size)
            assertTrue(context.filesDir.listFiles().orEmpty().isEmpty())
            assertTrue(context.cacheDir.listFiles().orEmpty().isEmpty())
        }
    }

    @Test fun viewerReadsCurrentProviderBytesFromTheOriginalReference() = blocking {
        val uri = register("Version one".toByteArray(), null)
        val first = importer.import(uri, null, 0)
        assertEquals("Version one", FileRepository(context).loadTextContent(first.uriString))
        register("Version two".toByteArray(), null, uri.lastPathSegment!!)
        val reopened = importer.import(uri, null, 0)
        assertEquals(first.uriString, reopened.uriString)
        assertEquals("Version two", FileRepository(context).loadTextContent(reopened.uriString))
        assertTrue(context.filesDir.listFiles().orEmpty().isEmpty())
    }

    @Test fun equalProviderNamesDoNotCollapseDifferentSources() = blocking {
        val first = importer.import(register("one".toByteArray(), 3), null, 0)
        val second = importer.import(register("two".toByteArray(), 3), null, 0)
        assertEquals(first.displayName, second.displayName)
        assertNotEquals(first.uriString, second.uriString)
    }

    @Test fun directFileKeepsItsIdentityAndDeletionPreventsReopening() = blocking {
        val source = File(root, "direct.txt").apply { writeText("original bytes") }
        val uri = Uri.fromFile(source.canonicalFile)
        val item = importer.import(uri, null, 0)
        assertEquals(uri.toString(), item.uriString)
        assertEquals(source.length(), item.size)
        source.writeText("edited bytes")
        assertEquals("edited bytes", FileRepository(context).loadTextContent(item.uriString))
        assertTrue(source.delete())
        assertFalse(FileRepository(context).isFileAccessible(item.uriString))
        try {
            importer.import(uri, null, 0)
            fail("A deleted original must not reopen from a hidden snapshot")
        } catch (failure: IOException) {
            assertEquals(ExternalFileImporter.SELECTED_FILE_NOT_FOUND, failure.message)
        }
    }

    @Test fun largeDeclaredSizeDoesNotTriggerAnObsoleteSnapshotQuota() = blocking {
        val uri = register("small text".toByteArray(), 100L * 1024 * 1024)
        val item = importer.import(uri, null, 0)
        assertEquals(uri.toString(), item.uriString)
        assertEquals(100L * 1024 * 1024, item.size)
        assertEquals("small text", FileRepository(context).loadTextContent(item.uriString))
    }

    @Test fun openingDoesNotSweepUnrelatedManagedOrStagedFiles() = blocking {
        val managed = File(context.filesDir, "imports/legacy.part").apply { parentFile!!.mkdirs(); writeText("keep managed") }
        val staged = File(context.cacheDir, "import_staging/legacy.part").apply { parentFile!!.mkdirs(); writeText("keep staged") }
        importer.import(register("text".toByteArray(), 4), null, 0)
        assertEquals("keep managed", managed.readText())
        assertEquals("keep staged", staged.readText())
    }

    private fun register(bytes: ByteArray, size: Long?, id: String = UUID.randomUUID().toString()): Uri {
        if (id !in fixtureIds) fixtureIds.add(id)
        command("register", id, Bundle().apply {
            putByteArray("bytes", bytes)
            if (size != null) putLong("size", size)
        })
        return Uri.withAppendedPath(PROVIDER, id)
    }

    private fun command(method: String, id: String, extras: Bundle? = null): Bundle =
        checkNotNull(context.contentResolver.call(PROVIDER, method, id, extras))

    private fun blocking(block: suspend () -> Unit): Unit = runBlocking { withTimeout(10_000) { block() } }

    private companion object {
        val PROVIDER: Uri = Uri.parse("content://com.allvie.app.qa.test.externalimportfixture")
    }
}
