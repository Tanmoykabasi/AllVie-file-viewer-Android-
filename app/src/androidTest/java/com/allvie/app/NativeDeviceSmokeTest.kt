package com.allvie.app

import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.provider.Settings
import android.util.Log
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.Lifecycle
import androidx.room.Room
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.pressBack
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.allvie.app.data.local.AppDatabase
import com.allvie.app.data.repository.FileRepository
import com.allvie.app.data.repository.HistoryRepository
import com.allvie.app.domain.model.FileCategory
import com.allvie.app.domain.model.FileItem
import java.io.File
import java.util.Collections
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.apache.poi.hssf.usermodel.HSSFWorkbook
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Native QA smoke tests for the approved real Android 13 phone run. The coordinator must
 * select the authorized physical device; these tests neither invoke adb nor select a device.
 * No application data is cleared. Cleanup removes only this invocation's unique fixtures/rows.
 */
@RunWith(AndroidJUnit4::class)
class NativeDeviceSmokeTest {
    // An empty rule is intentional: the QA guard runs before any ActivityScenario is launched.
    @get:Rule val composeRule = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private lateinit var context: Context
    private lateinit var database: AppDatabase
    private lateinit var history: HistoryRepository
    private lateinit var cacheFixtures: File
    private lateinit var fileFixtures: File
    private lateinit var fixtureId: String
    private var scenario: ActivityScenario<MainActivity>? = null
    private val fixtureUris = mutableSetOf<String>()
    private val outbound = Collections.synchronizedList(mutableListOf<Intent>())
    private var monitor: Instrumentation.ActivityMonitor? = null
    private var qaGuardPassed = false
    private var actionStage: String? = null
    private var actionFiles: List<File> = emptyList()
    private var lastActionDaoSnapshot = "not queried"

    @Before
    fun setUp() {
        context = instrumentation.targetContext.applicationContext
        assertTrue("Never run smoke mutations against a production package", context.packageName.endsWith(".qa"))
        assertEquals("com.allvie.app.qa", context.packageName)
        assertEquals("This smoke suite is scoped to the approved Android 13 run", 33, Build.VERSION.SDK_INT)
        assertFalse("An emulator is not an authorized test device", Build.HARDWARE in setOf("goldfish", "ranchu"))
        assertFalse("An emulator is not an authorized test device", Build.PRODUCT.startsWith("sdk_gphone"))
        qaGuardPassed = true

        val runId = UUID.randomUUID().toString()
        fixtureId = runId
        cacheFixtures = File(context.cacheDir, "native-smoke/$runId").apply { check(mkdirs()) }
        fileFixtures = File(context.filesDir, "native-smoke/$runId").apply { check(mkdirs()) }
        reopenRepository()

        // Cancel outbound UI at the platform boundary, never replace an import/render result.
        // This prevents permission changes, opening another app, or sending an attachment.
        monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                // Explicit in-package launches, including cold ACTION_VIEW, must reach the
                // real Hilt activity. Only outbound picker/permission/share requests cancel.
                if (intent.component?.packageName == context.packageName) return null
                if (intent.action == Intent.ACTION_OPEN_DOCUMENT || isStorageRequest(intent) ||
                    intent.action in setOf(Intent.ACTION_CHOOSER, Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE)) {
                    outbound.add(Intent(intent))
                    return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
                }
                return null
            }
        }.also { instrumentation.addMonitor(it) }
    }

    @After
    fun tearDown() {
        if (!qaGuardPassed) return
        try {
            scenario?.close()
            scenario = null
            if (::history.isInitialized) blocking {
                if (actionFiles.isNotEmpty()) fixtureUris.addAll(scopedActionUris())
                fixtureUris.forEach { history.removeFile(it) }
            }
            // Do not close Hilt's singleton database; this is the separate verification handle.
            if (::database.isInitialized) database.close()
            if (::cacheFixtures.isInitialized) assertTrue(cacheFixtures.deleteRecursively())
            if (::fileFixtures.isInitialized) assertTrue(fileFixtures.deleteRecursively())
            assertTrue("Unexpected automatic storage permission request", outboundSnapshot().none(::isStorageRequest))
        } finally {
            monitor?.let { instrumentation.removeMonitor(it) }
        }
    }

    @Test
    fun startupShowsFilesWithoutDocumentPickerAndAutomaticStoragePrompt() {
        launch()
        awaitFiles()
        assertSelectedTab("Files")
        composeRule.onNodeWithText("Open document").assertDoesNotExist()
        assertTrue("Startup must not launch permission settings or the picker", outboundSnapshot().isEmpty())
        scenario!!.onActivity { assertTrue(it.hasWindowFocus()) }
    }

    @Test
    fun viewTextReopensTheOriginalAndPrunesItsRecentAfterSourceRemoval() {
        val content = "Native smoke text\nReal UTF-8 content: café 雪\n"
        val source = textFixture("report%20&+雪.txt", content)
        val imported = launchView(source, "text/plain")
        awaitText(content)
        composeRule.onNodeWithText(source.name).assertIsDisplayed()
        composeRule.onNodeWithText("Text Preview").assertDoesNotExist()
        val recent = awaitRecent(imported)
        assertEquals(source.name, recent.displayName)
        assertEquals("text/plain", recent.mimeType)
        assertEquals(FileCategory.TEXT, recent.category)
        assertEquals(source.length(), recent.size)
        assertArrayEquals(source.readBytes(), imported.readBytes())
        backToFiles()
        selectTab("Recents", source.name)
        openFileCard(source.name)
        awaitText(content)
        // Exercise both app-header Back and the framework back dispatcher.
        pressBack()
        assertSelectedTab("Recents")
        awaitNode(hasText(source.name) and hasClickAction() and !hasSetTextAction()).assertIsDisplayed()
        assertTrue("Only the disposable original fixture is removed", source.delete())
        blocking { history.pruneMissingRecents() }
        awaitCondition { database.recentDao().findByUri(recent.uriString) == null }
        assertTrue(outboundSnapshot().isEmpty())
    }

    @Test
    fun viewCsvImportsAndDisplaysActualSpreadsheetCells() {
        val source = textFixture("tiny.csv", "Item,Count\r\ncsv-ok,7\r\n")
        val imported = launchView(source, "text/csv")
        awaitNode(hasTestTag("spreadsheet-grid")).assertIsDisplayed()
        awaitNode(hasTestTag("spreadsheet-cell-A2") and hasContentDescription("A2, csv-ok")).assertIsDisplayed()
        awaitNode(hasTestTag("spreadsheet-cell-B2") and hasContentDescription("B2, 7")).assertIsDisplayed()
        awaitNode(hasTestTag("spreadsheet-open-search")).performClick()
        awaitNode(hasTestTag("spreadsheet-search")).performTextReplacement("CSV-OK")
        composeRule.onNode(hasTestTag("spreadsheet-search-button")).performClick()
        awaitNode(hasTestTag("spreadsheet-search-hit-0")).assertIsDisplayed()
        composeRule.onNodeWithText("Text Preview").assertDoesNotExist()
        val recent = awaitRecent(imported)
        assertEquals(FileCategory.OFFICE, recent.category)
        assertEquals("text/csv", recent.mimeType)
        assertArrayEquals(source.readBytes(), imported.readBytes())
        backToFiles()
        assertTrue(outboundSnapshot().isEmpty())
    }

    @Test
    fun scanDiscoversCsvAsAnOfficeFile() {
        val resolver = context.contentResolver
        val name = "$fixtureId-scan.CSV"
        val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = requireNotNull(resolver.insert(collection, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "text/csv")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }))
        try {
            requireNotNull(resolver.openOutputStream(uri)).use { it.write("Item,Count\r\nscan-ok,7\r\n".toByteArray()) }
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            val scanned = blocking { FileRepository(context).scanFiles() }
            assertEquals(FileCategory.OFFICE, scanned.singleOrNull { it.displayName == name }?.category)
        } finally {
            resolver.delete(uri, null, null)
        }
    }

    @Test
    fun viewMinimalXlsxImportsAndDisplaysWorkbookCells() {
        val source = xlsxFixture()
        val imported = launchView(source, XLSX_MIME)
        awaitNode(hasText("Smoke")).assertIsDisplayed()
        awaitNode(hasText("xlsx-ok")).assertIsDisplayed()
        composeRule.onNodeWithText("9").assertIsDisplayed()
        val recent = awaitRecent(imported)
        assertEquals(FileCategory.OFFICE, recent.category)
        assertEquals(XLSX_MIME, recent.mimeType)
        assertEquals(source.length(), recent.size)
        assertArrayEquals(source.readBytes(), imported.readBytes())
        backToFiles()
        assertTrue(outboundSnapshot().isEmpty())
    }

    @Test
    fun viewLegacyXlsImportsAndDisplaysWorkbookCells() {
        val source = File(cacheFixtures, "$fixtureId-tiny.xls")
        HSSFWorkbook().use { workbook ->
            val row = workbook.createSheet("Legacy smoke").createRow(0)
            row.createCell(0).setCellValue("xls-ok")
            row.createCell(2).setCellValue(42.0)
            source.outputStream().use(workbook::write)
        }
        val imported = launchView(source, "application/vnd.ms-excel")
        awaitNode(hasText("Legacy smoke")).assertIsDisplayed()
        awaitNode(hasText("xls-ok")).assertIsDisplayed()
        composeRule.onNodeWithText("42").assertIsDisplayed()
        val recent = awaitRecent(imported)
        assertEquals("application/vnd.ms-excel", recent.mimeType)
        assertArrayEquals(source.readBytes(), imported.readBytes())
        backToFiles()
        assertTrue(outboundSnapshot().isEmpty())
    }

    @Test
    fun uiBookmarksAndHistorySurviveActivityAndOnDiskRepositoryReopening() {
        val content = "Persisted native smoke document\n"
        val source = textFixture("persist.txt", content)
        val imported = launchView(source, "text/plain")
        awaitText(content)
        val recent = awaitRecent(imported)
        backToFiles()
        selectTab("Recents", source.name)
        chooseFileAction("Add bookmark")
        awaitCondition { database.bookmarkDao().findByUri(recent.uriString) != null }
        val bookmark = blocking {
            history.observeBookmarks().first().single { it.uriString == recent.uriString }
        }
        assertEquals(recent.copy(isBookmarked = true), bookmark)

        scenario!!.close()
        scenario = null
        database.close()
        reopenRepository()
        // A new Room connection and repository read the same disk DB, not an in-memory fake.
        assertEquals(recent, blocking { history.observeRecents().first().single { it.uriString == recent.uriString } })
        assertEquals(bookmark, blocking { history.observeBookmarks().first().single { it.uriString == recent.uriString } })
        launch()
        awaitFiles()
        selectTab("Bookmarks", source.name)
        openFileCard(source.name)
        awaitText(content)
        composeRule.onNodeWithContentDescription("Back").performClick()
        assertSelectedTab("Bookmarks")
        chooseFileAction("Remove bookmark")
        awaitCondition { database.bookmarkDao().findByUri(recent.uriString) == null }
        assertNotNull(blocking { database.recentDao().findByUri(recent.uriString) })
        assertTrue(outboundSnapshot().isEmpty())
    }

    @Test
    fun uiRenameAndConfirmedDeleteMutateOnlyQaOwnedFileAndItsHistory() {
        val source = File(fileFixtures, "$fixtureId-action-original.txt").apply { writeText("owned action content") }
        val sentinel = File(fileFixtures, "untouched.txt").apply { writeText("keep sibling") }
        val original = fileItem(source)
        fixtureUris.add(original.uriString)
        actionFiles = listOf(source, sentinel)
        markActionStage("seed fixture Recents/bookmark rows")
        blocking {
            history.addRecent(original)
            assertTrue(history.toggleBookmark(original))
        }
        val renamed = File(fileFixtures, "$fixtureId-action-renamed.txt")
        val renamedUri = Uri.fromFile(renamed).toString()
        fixtureUris.add(renamedUri)
        actionFiles = listOf(source, renamed, sentinel)
        markActionStage("launch Files and filter original fixture in Recents")
        launch()
        awaitFiles()
        selectTab("Recents", source.name)
        markActionStage("open Rename dialog and enter target basename")
        chooseFileAction("Rename")
        awaitNode(hasText("Rename file")).assertIsDisplayed()
        composeRule.onNode(hasSetTextAction() and hasText("File name"))
            .performTextReplacement(renamed.name)
        markActionStage("confirm Rename via UI")
        composeRule.onNodeWithText("Rename").performClick()
        markActionStage("await renamed fixture Recents URI after Rename")
        val recent = awaitRecent(renamed)
        markActionStage("verify renamed bytes and migrated Recents/bookmark rows")
        assertEquals(renamed.name, recent.displayName)
        assertFalse(source.exists())
        assertEquals("owned action content", renamed.readText())
        assertNull(blocking { database.recentDao().findByUri(original.uriString) })
        assertNull(blocking { database.bookmarkDao().findByUri(original.uriString) })
        assertNotNull(blocking { database.bookmarkDao().findByUri(renamedUri) })

        markActionStage("filter renamed fixture and open cancelable Delete dialog")
        filterFiles(renamed.name)
        chooseFileAction("Delete")
        awaitNode(hasText("Delete file")).assertIsDisplayed()
        assertTrue("Opening the delete dialog must not delete the file", renamed.exists())
        markActionStage("verify Cancel preserves file and Recents row")
        composeRule.onNodeWithText("Cancel").performClick()
        assertEquals("owned action content", renamed.readText())
        assertNotNull(blocking { database.recentDao().findByUri(renamedUri) })
        markActionStage("confirm Delete via UI")
        chooseFileAction("Delete")
        awaitNode(hasText("Delete file")).assertIsDisplayed()
        composeRule.onNodeWithText("Delete").performClick()
        markActionStage("await removal of renamed fixture Recents/bookmark rows")
        awaitCondition {
            database.recentDao().findByUri(renamedUri) == null &&
                database.bookmarkDao().findByUri(renamedUri) == null
        }
        assertFalse(renamed.exists())
        assertNull(blocking { database.bookmarkDao().findByUri(renamedUri) })
        assertEquals("keep sibling", sentinel.readText())
        assertTrue(outboundSnapshot().isEmpty())
    }

    @Test
    @Suppress("DEPRECATION")
    fun viewerShareBuildsReadableImportedAttachmentWithoutExternalRecipient() {
        val content = "Native smoke attachment only\n"
        val source = textFixture("attachment.txt", content)
        val imported = launchView(source, "text/plain")
        awaitText(content)
        awaitRecent(imported)
        composeRule.onNodeWithContentDescription("Share").performClick()
        composeRule.waitUntil(TIMEOUT_MS) { outboundSnapshot().isNotEmpty() }
        val chooser = outboundSnapshot().single()
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        val send = chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
        assertNotNull(send)
        assertEquals(Intent.ACTION_SEND, send!!.action)
        assertEquals("text/plain", send.type)
        assertNull("No recipient component may be selected", send.component)
        assertNull("No recipient package may be selected", send.`package`)
        val uri = send.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
        assertNotNull(uri)
        assertEquals("content", uri!!.scheme)
        assertEquals("${context.packageName}.fileprovider", uri.authority)
        assertEquals(uri, send.clipData!!.getItemAt(0).uri)
        assertEquals(1, send.clipData!!.itemCount)
        assertTrue(send.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertEquals(0, send.flags and (Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION))
        val bytes = context.contentResolver.openInputStream(uri)!!.use { it.readBytes() }
        assertArrayEquals(content.toByteArray(Charsets.UTF_8), bytes)
        assertArrayEquals(imported.readBytes(), bytes)
        // The monitor cancels before a chooser/recipient is opened; no content leaves QA.
        awaitText(content)
    }

    private fun reopenRepository() {
        // Match AppModule's database name/DAO flow without installing any test Hilt bindings.
        database = Room.databaseBuilder(context, AppDatabase::class.java, "allvie.db").build()
        history = HistoryRepository(database.bookmarkDao(), database.recentDao(), FileRepository(context))
    }

    private fun launch(intent: Intent = Intent(context, MainActivity::class.java).setAction(Intent.ACTION_MAIN)) {
        check(scenario == null)
        assertEquals("Smoke launches must target QA", context.packageName, intent.component?.packageName)
        assertEquals(MainActivity::class.java.name, intent.component?.className)
        scenario = ActivityScenario.launch<MainActivity>(intent)
        composeRule.waitUntil(TIMEOUT_MS) { scenario!!.state == Lifecycle.State.RESUMED }
        assertEquals("The real QA activity must be resumed", Lifecycle.State.RESUMED, scenario!!.state)
        scenario!!.onActivity { activity ->
            assertEquals(context.packageName, activity.packageName)
            assertFalse("Launch must not finish the activity", activity.isFinishing)
            assertFalse(activity.isDestroyed)
            assertEquals(intent.action, activity.intent.action)
            assertEquals(intent.data, activity.intent.data)
        }
        assertTrue("The outbound monitor must not capture QA launch intents", outboundSnapshot().isEmpty())
    }

    private fun launchView(source: File, mimeType: String): File {
        val uri = Uri.fromFile(source.canonicalFile)
        fixtureUris.add(uri.toString())
        launch(Intent(context, MainActivity::class.java).apply {
            setAction(Intent.ACTION_VIEW)
            setDataAndType(uri, mimeType)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        })
        return source
    }

    private fun textFixture(name: String, content: String): File =
        File(cacheFixtures, "$fixtureId-$name").apply { writeText(content, Charsets.UTF_8) }

    private fun xlsxFixture(): File {
        val parts = linkedMapOf(
            "[Content_Types].xml" to """
                <?xml version="1.0" encoding="UTF-8"?>
                <Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
                  <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
                  <Default Extension="xml" ContentType="application/xml"/>
                  <Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>
                  <Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>
                </Types>
            """.trimIndent(),
            "_rels/.rels" to """
                <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/>
                </Relationships>
            """.trimIndent(),
            "xl/workbook.xml" to """
                <workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
                  <sheets><sheet name="Smoke" sheetId="1" r:id="rId1"/></sheets>
                </workbook>
            """.trimIndent(),
            "xl/_rels/workbook.xml.rels" to """
                <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/>
                </Relationships>
            """.trimIndent(),
            "xl/worksheets/sheet1.xml" to """
                <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
                  <dimension ref="A1:B1"/><sheetData><row r="1">
                    <c r="A1" t="inlineStr"><is><t>xlsx-ok</t></is></c><c r="B1"><v>9</v></c>
                  </row></sheetData>
                </worksheet>
            """.trimIndent()
        )
        return File(cacheFixtures, "$fixtureId-tiny.xlsx").apply {
            ZipOutputStream(outputStream()).use { zip ->
                parts.forEach { (name, xml) ->
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(xml.toByteArray(Charsets.UTF_8))
                    zip.closeEntry()
                }
            }
        }
    }

    private fun fileItem(file: File) = FileItem(
        uriString = Uri.fromFile(file).toString(), displayName = file.name,
        mimeType = "text/plain", category = FileCategory.TEXT,
        size = file.length(), lastModified = file.lastModified(), pathLabel = "QA smoke fixture"
    )

    private fun awaitRecent(file: File): FileItem {
        val uri = Uri.fromFile(file).toString()
        awaitCondition { database.recentDao().findByUri(uri) != null }
        return blocking { history.observeRecents().first().single { it.uriString == uri } }
    }

    private fun awaitCondition(predicate: suspend () -> Boolean) = blocking {
        // Separate Room handles do not share invalidation unless production opts into it.
        // Poll fresh suspend DAO queries, then assert repository snapshots read from disk.
        while (true) {
            if (actionStage != null) captureActionDaoSnapshot()
            if (predicate()) break
            delay(50)
        }
    }

    private fun markActionStage(stage: String) {
        actionStage = stage
        Log.i("NativeDeviceSmoke", "Action stage=$stage; ${actionFileSnapshot()}")
    }

    private fun actionFileSnapshot(): String = actionFiles.joinToString { file ->
        "${file.name}[uri=${Uri.fromFile(file)}, exists=${file.exists()}, bytes=${file.length()}]"
    }

    private suspend fun captureActionDaoSnapshot() {
        val expected = actionFiles.map { file ->
            val uri = Uri.fromFile(file).toString()
            "$uri[recent=${database.recentDao().findByUri(uri)}, bookmark=${database.bookmarkDao().findByUri(uri)}]"
        }.joinToString()
        val actual = scopedActionUris().map { uri ->
            "$uri[recent=${database.recentDao().findByUri(uri)}, bookmark=${database.bookmarkDao().findByUri(uri)}]"
        }.joinToString()
        lastActionDaoSnapshot = "expected=[$expected]; actual fixture aliases=[$actual]"
    }

    private suspend fun scopedActionUris(): Set<String> {
        // Read URI keys only, then filter before fetching/logging entities. UUID + exact
        // generated filename + canonical fixture identity excludes unrelated QA rows.
        return (database.recentDao().allUris() + database.bookmarkDao().allUris())
            .asSequence()
            .filter { it.contains(fixtureId) }
            .filter { value ->
                val uri = Uri.parse(value)
                val path = uri.path
                uri.scheme == "file" && path != null && actionFiles.any { fixture ->
                    val candidate = File(path)
                    candidate.name == fixture.name && candidate.canonicalFile == fixture.canonicalFile
                }
            }
            .toSet()
    }

    private fun awaitFiles() {
        assertSelectedTab("Files")
    }

    private fun awaitText(content: String) {
        awaitNode(hasText(content)).assertIsDisplayed()
        composeRule.onNodeWithText("Unable to open document").assertDoesNotExist()
        composeRule.onNodeWithText("Unable to open file").assertDoesNotExist()
    }

    private fun backToFiles() {
        composeRule.onNodeWithContentDescription("Back").performClick()
        awaitFiles()
    }

    private fun selectTab(tab: String, name: String) {
        awaitNode(isSelectable() and hasText(tab)).performClick()
        assertSelectedTab(tab)
        filterFiles(name)
    }

    private fun assertSelectedTab(tab: String) {
        // NavigationBarItem owns Selected/OnClick and merges its label. Its icon's
        // content description is cleared when a label exists; do not assert on the icon.
        awaitNode(isSelectable() and hasText(tab) and isSelected()).assertIsSelected()
    }

    private fun filterFiles(name: String) {
        awaitNode(hasSetTextAction()).performTextReplacement(name)
        awaitNode(hasText(name) and hasClickAction() and !hasSetTextAction()).assertIsDisplayed()
    }

    private fun openFileCard(name: String) {
        awaitNode(hasText(name) and hasClickAction() and !hasSetTextAction()).performClick()
    }

    private fun chooseFileAction(action: String) {
        // Search scopes the collection to this invocation's fixture before destructive actions.
        awaitNode(hasContentDescription("More actions")).performClick()
        awaitNode(hasText(action)).performClick()
    }

    private fun awaitNode(matcher: SemanticsMatcher) = composeRule.onNode(matcher).also {
        composeRule.waitUntil(TIMEOUT_MS) {
            // ActivityScenario can be RESUMED before its first Compose root is attached.
            // An empty poll must wait, not throw "No compose hierarchies" immediately.
            // Still require the real matching node and propagate app/recomposition failures.
            composeRule.onAllNodes(matcher)
                .fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
        }
    }

    private fun <T> blocking(block: suspend () -> T): T = try {
        runBlocking { withTimeout(TIMEOUT_MS) { block() } }
    } catch (timeout: TimeoutCancellationException) {
        val stage = actionStage ?: throw timeout
        throw AssertionError(
            "Timed out after ${TIMEOUT_MS}ms at action stage '$stage'; " +
                "fixtures=${actionFileSnapshot()}; last scoped DAO snapshot=$lastActionDaoSnapshot",
            timeout
        )
    }

    private fun outboundSnapshot(): List<Intent> = synchronized(outbound) { outbound.toList() }

    private fun isStorageRequest(intent: Intent): Boolean = intent.action in setOf(
        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
        Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION,
        "android.content.pm.action.REQUEST_PERMISSIONS"
    )

    private companion object {
        const val TIMEOUT_MS = 15_000L
        const val XLSX_MIME = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
    }
}
