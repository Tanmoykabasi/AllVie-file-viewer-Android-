package com.allvie.app

import android.content.ContextWrapper
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Looper
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.allvie.app.data.local.AppDatabase
import com.allvie.app.data.local.RecentDao
import com.allvie.app.data.local.RecentEntity
import com.allvie.app.data.repository.DocxRenderer
import com.allvie.app.data.repository.ExternalFileImporter
import com.allvie.app.data.repository.FileRepository
import com.allvie.app.data.repository.HistoryRepository
import com.allvie.app.data.repository.PoiSlideBitmapRenderer
import com.allvie.app.domain.model.FileCategory
import com.allvie.app.domain.model.FileItem
import com.allvie.app.ui.screen.viewer.ViewerViewModel
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RecentsRealtimeTest {
    @Test
    fun successfulOpenIsSavedEvenWhenViewerClosesDuringHistoryLookup() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val target = instrumentation.targetContext.applicationContext
        assertEquals("com.allvie.app.qa", target.packageName)
        val root = File(target.cacheDir, "recents-realtime-${UUID.randomUUID()}").apply { check(mkdirs()) }
        val context = object : ContextWrapper(target) {
            override fun getCacheDir(): File = root
        }
        val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val lookupStarted = CompletableDeferred<Boolean>()
        val releaseLookup = CompletableDeferred<Unit>()
        val store = ViewModelStore()
        try {
            val source = File(root, "opened.pdf")
            val pdf = PdfDocument()
            try {
                val page = pdf.startPage(PdfDocument.PageInfo.Builder(100, 100, 1).create())
                pdf.finishPage(page)
                source.outputStream().use(pdf::writeTo)
            } finally {
                pdf.close()
            }
            val uri = Uri.fromFile(source).toString()
            val recentDao = object : RecentDao by database.recentDao() {
                override suspend fun all(): List<RecentEntity> {
                    lookupStarted.complete(Looper.myLooper() == Looper.getMainLooper())
                    releaseLookup.await()
                    return database.recentDao().all()
                }
            }
            val repository = FileRepository(context)
            val history = HistoryRepository(database.bookmarkDao(), recentDao, repository)
            instrumentation.runOnMainSync {
                val factory = object : ViewModelProvider.Factory {
                    @Suppress("UNCHECKED_CAST")
                    override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T =
                        ViewerViewModel(
                            SavedStateHandle(mapOf("uri" to uri, "name" to source.name,
                                "mime" to "application/pdf", "category" to "PDF")),
                            repository, DocxRenderer(context), PoiSlideBitmapRenderer(context),
                            history, ExternalFileImporter(context), context
                        ) as T
                }
                ViewModelProvider(store, factory)[ViewerViewModel::class.java].onContentOpened()
            }
            val lookupOnMainThread = withTimeout(10_000) { lookupStarted.await() }
            assertFalse("Recents file lookups must run off the UI thread", lookupOnMainThread)
            instrumentation.runOnMainSync { store.clear() }
            releaseLookup.complete(Unit)
            val saved = withTimeoutOrNull(3_000) {
                database.recentDao().observeAll().first { rows -> rows.any { it.uri == uri } }
            }
            assertTrue("Navigating back after a successful open must not cancel its Recents save", saved != null)
        } finally {
            releaseLookup.complete(Unit)
            instrumentation.runOnMainSync { store.clear() }
            database.close()
            root.deleteRecursively()
        }
    }

    @Test
    fun recentsObserverReceivesNewOpensAndReordersReopenedFileWithoutRestart() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(context.cacheDir, "recents-order-${UUID.randomUUID()}").apply { check(mkdirs()) }
        val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val history = HistoryRepository(database.bookmarkDao(), database.recentDao(), FileRepository(context))
            fun file(name: String): FileItem {
                val source = File(root, name).apply { writeText(name) }
                return FileItem(Uri.fromFile(source).toString(), name, "text/plain", FileCategory.TEXT,
                    source.length(), source.lastModified(), root.path)
            }
            val first = file("first.txt")
            val second = file("second.txt")
            history.addRecent(first)
            val added = async(Dispatchers.IO) {
                withTimeout(10_000) { history.observeRecents().first { it.size == 2 } }
            }
            delay(20)
            history.addRecent(second)
            assertEquals(listOf(second.uriString, first.uriString), added.await().map { it.uriString })
            val reordered = async(Dispatchers.IO) {
                withTimeout(10_000) { history.observeRecents().first { it.firstOrNull()?.uriString == first.uriString } }
            }
            delay(20)
            history.addRecent(first)
            assertEquals(listOf(first.uriString, second.uriString), reordered.await().map { it.uriString })
            assertEquals(2, database.recentDao().all().size)
        } finally {
            database.close()
            root.deleteRecursively()
        }
    }
}
