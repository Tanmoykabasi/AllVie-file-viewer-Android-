package com.allvie.app

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import com.allvie.app.ui.screen.viewer.ViewerScreenContent
import com.allvie.app.ui.screen.viewer.ViewerUiState
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import org.apache.poi.hssf.usermodel.HSSFWorkbook
import org.apache.poi.ss.usermodel.SheetVisibility
import androidx.test.platform.app.InstrumentationRegistry
import com.allvie.app.domain.model.FileCategory
import com.allvie.app.domain.model.FileItem
import com.allvie.app.ui.screen.viewer.NativeWorkbookViewer
import com.allvie.app.ui.screen.viewer.SpreadsheetFormat
import com.allvie.app.ui.screen.viewer.spreadsheetFormat
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

class XlsxViewerIntegrationTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()
    private val visible = mutableStateOf(true)
    private val selected = mutableStateOf<FileItem?>(null)
    private lateinit var directory: File
    private var opened = 0
    private var external = 0

    @Before
    fun setUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertEquals("com.allvie.app.qa", context.packageName)
        directory = File(context.cacheDir, "xlsx-integration-${System.nanoTime()}").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        compose.runOnIdle { visible.value = false }
        compose.waitForIdle()
        directory.deleteRecursively()
    }

    @Test
    fun workbookRoutingKeepsXlsXlsxAndCsvSeparate() {
        assertEquals(SpreadsheetFormat.XLSX, spreadsheetFormat("Budget.XLSX", "application/octet-stream"))
        assertEquals(SpreadsheetFormat.XLSX, spreadsheetFormat("Budget", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet; charset=UTF-8"))
        assertEquals(SpreadsheetFormat.XLS, spreadsheetFormat("Budget.xls", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
        assertEquals(SpreadsheetFormat.XLS, spreadsheetFormat("Budget", "application/vnd.ms-excel"))
        assertEquals(SpreadsheetFormat.CSV, spreadsheetFormat("Budget.CSV", "application/vnd.ms-excel"))
        assertEquals(SpreadsheetFormat.CSV, spreadsheetFormat("Budget", "application/csv; charset=UTF-8"))
    }

    @Test
    fun missingFileOffersExternalRecoveryWithoutRecordingOpened() {
        show(item(File(directory, "missing.xlsx")))
        compose.waitUntil(10_000) {
            compose.onAllNodes(androidx.compose.ui.test.hasText("Open in another app")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Open in another app").assertIsDisplayed().performClick()
        assertEquals(1, external)
        assertEquals(0, opened)
    }

    @Test
    fun validWorkbookOpensAndSwitchingDocumentDoesNotKeepOldCell() {
        val first = workbook("first.xlsx", "First workbook", "FIRST-CELL")
        val second = workbook("second.xlsx", "Second workbook", "SECOND-CELL")
        show(item(first))
        waitForText("FIRST-CELL")
        assertTrue(opened > 0)
        compose.runOnIdle { selected.value = item(second) }
        waitForText("SECOND-CELL")
        compose.onNodeWithText("FIRST-CELL").assertDoesNotExist()
    }

    @Test
    fun sheetTabsTouchThePinnedFileToolbar() {
        val file = item(workbook("pinned.xlsx", "Budget", "START-CELL", rowCount = 80))
        compose.setContent {
            if (visible.value) MaterialTheme { ViewerScreenContent(ViewerUiState(file), onBack = {}) }
        }
        waitForText("START-CELL")
        compose.onNodeWithText("Spreadsheet").assertDoesNotExist()
        val toolbar = compose.onNodeWithTag("viewer-header")
        val headerBounds = toolbar.fetchSemanticsNode().boundsInRoot
        val tab = compose.onNodeWithTag("spreadsheet-tab-1")
        val tabTop = tab.fetchSemanticsNode().boundsInRoot.top
        assertEquals(headerBounds.bottom, tabTop, 1f)
        compose.onNodeWithTag("spreadsheet-grid").performTouchInput { swipeUp(durationMillis = 500) }
        compose.onNodeWithContentDescription("Back").assertIsDisplayed()
        assertEquals(headerBounds, toolbar.fetchSemanticsNode().boundsInRoot)
    }

    @Test
    fun legacyXlsUsesTheNativeGridTabsAndSearch() {
        val source = File(directory, "Legacy.xls")
        HSSFWorkbook().use { workbook ->
            val sheet = workbook.createSheet("Budget")
            val row = sheet.createRow(0)
            row.createCell(0).setCellValue("LEGACY-CELL")
            row.createCell(2).apply {
                setCellValue(.25)
                cellStyle = workbook.createCellStyle().apply { dataFormat = workbook.createDataFormat().getFormat("0%") }
            }
            sheet.createRow(399).createCell(1).setCellValue("LEGACY-SEARCH-HIT")
            workbook.createSheet("Notes").createRow(0).createCell(0).setCellValue("LEGACY-NOTES")
            workbook.createSheet("Private").createRow(0).createCell(0).setCellValue("LEGACY-PRIVATE")
            workbook.setSheetVisibility(2, SheetVisibility.HIDDEN)
            source.outputStream().use(workbook::write)
        }
        val file = item(source).copy(mimeType = "application/vnd.ms-excel")
        compose.setContent {
            if (visible.value) MaterialTheme { ViewerScreenContent(ViewerUiState(file, textContent = "Old fallback"), onBack = {}) }
        }
        waitForText("LEGACY-CELL")
        compose.onNodeWithTag("spreadsheet-grid").assertIsDisplayed()
        compose.onNodeWithText("Spreadsheet Preview").assertDoesNotExist()
        compose.onNodeWithText("25%").assertIsDisplayed()
        compose.onNodeWithText("Private (hidden)").assertDoesNotExist()
        compose.onNodeWithContentDescription("Search this sheet").performClick()
        compose.onNodeWithTag("spreadsheet-search").performTextInput("legacy-search-hit")
        compose.onNodeWithTag("spreadsheet-search-button").performClick()
        waitForText("B400")
        compose.onNodeWithTag("spreadsheet-search-hit-0").performClick()
        waitForText("LEGACY-SEARCH-HIT")
        compose.onNodeWithContentDescription("Back").assertIsDisplayed()
        compose.onNodeWithText("Notes").performClick()
        waitForText("LEGACY-NOTES")
    }

    private fun show(file: FileItem) {
        selected.value = file
        compose.setContent {
            if (visible.value) MaterialTheme {
                NativeWorkbookViewer(
                    file = requireNotNull(selected.value),
                    onScrollDelta = {},
                    onOpened = { opened++ },
                    onOpenExternally = { external++ }
                )
            }
        }
    }

    private fun waitForText(text: String) {
        compose.waitUntil(15_000) {
            compose.onAllNodes(androidx.compose.ui.test.hasText(text)).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText(text).assertIsDisplayed()
    }

    private fun item(file: File) = FileItem(
        uriString = android.net.Uri.fromFile(file).toString(), displayName = file.name,
        mimeType = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        category = FileCategory.OFFICE, size = file.length(), lastModified = 0L, pathLabel = "QA fixture"
    )

    private fun workbook(name: String, sheet: String, value: String, rowCount: Int = 1): File {
        val rows = (1..rowCount).joinToString("") { row ->
            val text = if (row == 1) value else "Row $row"
            """<row r="$row"><c r="A$row" t="inlineStr"><is><t>$text</t></is></c></row>"""
        }
        val parts = mapOf(
            "[Content_Types].xml" to """<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/><Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/></Types>""",
            "_rels/.rels" to """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/></Relationships>""",
            "xl/workbook.xml" to """<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets><sheet name="$sheet" sheetId="1" r:id="rId1"/></sheets></workbook>""",
            "xl/_rels/workbook.xml.rels" to """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/></Relationships>""",
            "xl/worksheets/sheet1.xml" to """<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData>$rows</sheetData></worksheet>"""
        )
        return File(directory, name).apply {
            ZipOutputStream(outputStream()).use { zip ->
                parts.forEach { (path, xml) -> zip.putNextEntry(ZipEntry(path)); zip.write(xml.toByteArray()); zip.closeEntry() }
            }
        }
    }
}
