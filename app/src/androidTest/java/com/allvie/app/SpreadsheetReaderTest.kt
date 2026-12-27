package com.allvie.app

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.lifecycle.Lifecycle
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.allvie.app.data.repository.SpreadsheetCell
import com.allvie.app.data.repository.SpreadsheetSheet
import com.allvie.app.data.repository.SpreadsheetWindow
import com.allvie.app.data.repository.SpreadsheetWorkbook
import com.allvie.app.data.repository.XlsxWindowLimitException
import com.allvie.app.ui.screen.viewer.NativeSpreadsheetReader
import com.allvie.app.ui.screen.viewer.SpreadsheetPositionStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.delay
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class SpreadsheetReaderTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val requests = CopyOnWriteArrayList<Triple<String, IntRange, IntRange>>()
    private val searches = CopyOnWriteArrayList<Pair<String, String>>()
    private val scrollDeltas = CopyOnWriteArrayList<Int>()
    private val copiedValues = CopyOnWriteArrayList<String>()
    private val clipboard = object : ClipboardManager {
        override fun setText(annotatedString: AnnotatedString) { copiedValues += annotatedString.text }
        override fun getText(): AnnotatedString? = copiedValues.lastOrNull()?.let { AnnotatedString(it) }
    }
    private val fullValue = "Full value\n" + "selectable text ".repeat(150) + "FULL-VALUE-END"
    private val sheets = listOf(
        SpreadsheetSheet("budget", "Annual budget", rowCount = 1_048_576, columnCount = 16_384),
        SpreadsheetSheet("notes", "Notes", rowCount = 10, columnCount = 4),
        SpreadsheetSheet("private", "Private notes", state = "hidden", rowCount = 5, columnCount = 3)
    )

    private fun show(
        workbook: SpreadsheetWorkbook = SpreadsheetWorkbook(sheets),
        failWindow: Boolean = false,
        failSheet: Boolean = false,
        slowFirst: Boolean = false,
        failSearch: Boolean = false,
        quota: Boolean = false,
        searchHit: SpreadsheetCell = SpreadsheetCell(900_001, 15_000, "Far sparse cell"),
        searchEntireSheet: (suspend (String, String, Int) -> List<SpreadsheetCell>)? = null
    ) {
        val documentKey = "fixture:${System.nanoTime()}"
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.setContent {
            CompositionLocalProvider(LocalClipboardManager provides clipboard) {
            MaterialTheme {
                NativeSpreadsheetReader(workbook, documentKey,
                    loadSheet = { id ->
                        assertNotEquals(android.os.Looper.getMainLooper(), android.os.Looper.myLooper())
                        if (failSheet) error("Index unavailable") else workbook.sheets.first { it.id == id }
                    },
                    loadWindow = { id, rows, columns ->
                        assertNotEquals(android.os.Looper.getMainLooper(), android.os.Looper.myLooper())
                        requests += Triple(id, rows, columns)
                        if (quota && rows.count().toLong() * columns.count().toLong() > 8L) throw XlsxWindowLimitException("Fixture result quota")
                        if (slowFirst && id == "budget") delay(800)
                        if (failWindow) error("Window unavailable")
                        val candidates = listOf(
                            SpreadsheetCell(1, 0, if (id == "budget") fullValue else "Note sheet", formula = "SUM(B1:B2)", formulaResultAvailable = false),
                            SpreadsheetCell(900_001, 15_000, "Far sparse cell")
                        ).filter { it.row in rows && it.column in columns }
                        SpreadsheetWindow(id, rows.first, rows.last, columns.first, columns.last, candidates)
                    },
                    search = { id, query, limit ->
                        assertNotEquals(android.os.Looper.getMainLooper(), android.os.Looper.myLooper())
                        assertEquals(100, limit)
                        searches += id to query
                        if (failSearch) error("Search unavailable")
                        listOf(searchHit)
                    }, onScrollDelta = { scrollDeltas += it }, onOpened = {}, onOpenExternally = {}, searchEntireSheet = searchEntireSheet)
            }
            }
        }
        compose.waitUntil(10_000) {
            runCatching { compose.onAllNodesWithTag("spreadsheet-reader").fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false)
        }
    }

    private fun searchFor(query: String) {
        compose.onNodeWithContentDescription("Search this sheet").performClick()
        compose.onNodeWithTag("spreadsheet-search").performTextInput(query)
        compose.onNodeWithTag("spreadsheet-search-button").performClick()
    }

    private fun openSearchHit(query: String) {
        searchFor(query)
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("spreadsheet-search-hit-0").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("spreadsheet-search-hit-0").performClick()
    }

    private fun awaitCell(tag: String = "spreadsheet-cell-A1") {
        compose.waitUntil(10_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().any { it.config.contains(SemanticsActions.OnLongClick) } }
        compose.waitForIdle()
    }

    private fun assertCopiedValue(expected: String) {
        compose.onNodeWithTag("spreadsheet-cell-A1").performSemanticsAction(SemanticsActions.OnLongClick)
        compose.waitUntil(10_000) { copiedValues.isNotEmpty() }
        assertEquals(listOf(expected), copiedValues.toList())
    }

    private fun fullCellCenter(tag: String): Offset {
        val node = compose.onNodeWithTag(tag).fetchSemanticsNode()
        // boundsInRoot is its visible clipped intersection, not the geometric center of a zoomed cell.
        return node.positionInRoot + Offset(node.size.width / 2f, node.size.height / 2f)
    }

    @Test fun rootSuppliesThemeBackgroundAndReadableContentColor() {
        val background = androidx.compose.ui.graphics.Color(0xFFFAF3E8)
        val foreground = androidx.compose.ui.graphics.Color(0xFF17212B)
        compose.setContent {
            MaterialTheme(colorScheme = androidx.compose.material3.lightColorScheme(background = background, onBackground = foreground)) {
                androidx.compose.runtime.CompositionLocalProvider(androidx.compose.material3.LocalContentColor provides androidx.compose.ui.graphics.Color.Magenta) {
                    NativeSpreadsheetReader(SpreadsheetWorkbook(emptyList()), "root-colors", loadSheet = { error("No sheets") },
                        loadWindow = { _, _, _ -> error("No cells") }, search = { _, _, _ -> emptyList() },
                        onScrollDelta = {}, onOpened = {}, onOpenExternally = {})
                }
            }
        }
        val message = compose.onNodeWithText("This workbook has no sheets.").assertIsDisplayed()
        val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        message.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        assertEquals(foreground, layouts.single().layoutInput.style.color)
        val pixels = compose.onNodeWithTag("spreadsheet-surface").captureToImage().toPixelMap()
        assertEquals(background, pixels[2, 2])
    }

    @Test fun readerHasNoGoToCellControl() {
        show(); awaitCell()
        compose.onNodeWithTag("spreadsheet-goto").assertDoesNotExist()
        compose.onNodeWithTag("spreadsheet-goto-button").assertDoesNotExist()
        compose.onNodeWithText("Go to cell (A1)").assertDoesNotExist()
    }

    @Test fun incompleteSheetOnlyRequestsVisibleRowsUntilNavigation() {
        val partial = sheets.first().copy(rowCount = 24, columnCount = 1, indexedThroughRow = 24,
            isComplete = false, estimatedRowCount = 5000)
        show(SpreadsheetWorkbook(listOf(partial)))
        awaitCell()
        assertTrue(requests.all { it.second.last <= 128 })
        val firstRequests = requests.toList()
        compose.mainClock.advanceTimeBy(3500)
        compose.waitForIdle()
        assertEquals(firstRequests, requests.toList())
        compose.onNodeWithTag("spreadsheet-scroll-handle").performSemanticsAction(SemanticsActions.SetProgress) { assertTrue(it(100f)) }
        compose.waitUntil(10_000) { requests.any { 5_000 in it.second } }
    }

    @Test fun searchButtonBesideTabsReplacesTheWholeRowUntilClosed() {
        show(); awaitCell()
        compose.onNodeWithTag("spreadsheet-search").assertDoesNotExist()
        val tab = compose.onNodeWithTag("spreadsheet-tab-budget")
        compose.onNodeWithContentDescription("Search this sheet").assertIsDisplayed()
        val button = compose.onNodeWithTag("spreadsheet-open-search")
        val tabBounds = tab.fetchSemanticsNode().boundsInRoot
        val buttonBounds = button.fetchSemanticsNode().boundsInRoot
        assertEquals(buttonBounds.width, buttonBounds.height, 1f)
        assertEquals(tabBounds.center.y, buttonBounds.center.y, 2f)
        assertTrue(buttonBounds.left >= tabBounds.right)
        button.performClick()
        tab.assertDoesNotExist()
        compose.onNodeWithTag("spreadsheet-search").assertIsFocused()
        val searchBounds = compose.onNodeWithTag("spreadsheet-search-row").fetchSemanticsNode().boundsInRoot
        assertTrue("Search row $searchBounds should start at or before the first tab $tabBounds",
            searchBounds.left <= tabBounds.left + 1f)
        assertEquals(buttonBounds.right, searchBounds.right, 1f)
        compose.onNodeWithContentDescription("Close search").performClick()
        tab.assertIsDisplayed().assertIsSelected()
        button.assertIsDisplayed()
        compose.onNodeWithTag("spreadsheet-search").assertDoesNotExist()
    }

    @Test fun dragAtRowOneDoesNotOpenABlankGapAboveCells() {
        show(); awaitCell()
        val cell = compose.onNodeWithTag("spreadsheet-cell-A1")
        val initialTop = cell.fetchSemanticsNode().boundsInRoot.top
        compose.onNodeWithTag("spreadsheet-grid").performTouchInput {
            swipe(Offset(width * .5f, height * .25f), Offset(width * .5f, height * .75f))
        }
        cell.assertIsDisplayed()
        assertEquals(initialTop, cell.fetchSemanticsNode().boundsInRoot.top, 1f)
        assertTrue("The blocked drag should still reveal the viewer toolbar", scrollDeltas.any { it < -8 })
    }

    @Test fun dragAtColumnADoesNotOpenABlankGapBesideCells() {
        show(); awaitCell()
        val cell = compose.onNodeWithTag("spreadsheet-cell-A1")
        val initialLeft = cell.fetchSemanticsNode().boundsInRoot.left
        compose.onNodeWithTag("spreadsheet-grid").performTouchInput {
            swipe(Offset(width * .22f, height * .25f), Offset(width * .66f, height * .25f))
        }
        cell.assertIsDisplayed()
        assertEquals(initialLeft, cell.fetchSemanticsNode().boundsInRoot.left, 1f)
    }

    @Test fun searchBeyondLoadedRowsRequiresTheExplicitAction() {
        val partial = sheets.first().copy(rowCount = 24, columnCount = 1, isComplete = false)
        val fullSearches = CopyOnWriteArrayList<String>()
        show(SpreadsheetWorkbook(listOf(partial)), searchEntireSheet = { _, text, _ ->
            fullSearches += text
            listOf(SpreadsheetCell(900_001, 15_000, "Full search result"))
        })
        awaitCell()
        searchFor("sparse")
        compose.waitUntil(10_000) { searches.isNotEmpty() }
        assertTrue(fullSearches.isEmpty())
        compose.onNodeWithText("Up to 100 matches · loaded rows only").assertIsDisplayed()
        compose.onNodeWithText("Search entire sheet").performClick()
        compose.waitUntil(10_000) { fullSearches.isNotEmpty() }
        assertEquals(listOf("sparse"), fullSearches.toList())
    }

    @Test fun adaptiveQuotaWindowsStillCopyTheFullUntruncatedCell() {
        show(quota = true); awaitCell()
        assertTrue(requests.size > 1)
        compose.onNodeWithTag("spreadsheet-retry-window").assertDoesNotExist()
        assertCopiedValue(fullValue)
        assertTrue(requests.any { it.second == 1..1 && it.third == 0..0 })
    }

    @Test fun sameUriReopenAfterWorkbookShrinksShowsARealCell() {
        val documentKey = "same-uri:${System.nanoTime()}"
        val currentSheet = mutableStateOf(sheets.first())
        val visible = mutableStateOf(true)
        val store = SpreadsheetPositionStore(compose.activity, documentKey, sheets.first().id)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.setContent {
            if (visible.value) MaterialTheme {
                NativeSpreadsheetReader(SpreadsheetWorkbook(listOf(currentSheet.value)), documentKey,
                    loadSheet = { currentSheet.value },
                    loadWindow = { id, rows, columns ->
                        requests += Triple(id, rows, columns)
                        SpreadsheetWindow(id, rows.first, rows.last, columns.first, columns.last,
                            listOf(SpreadsheetCell(1, 0, "REOPENED-REAL-CELL")).filter { it.row in rows && it.column in columns })
                    }, search = { _, _, _ -> listOf(SpreadsheetCell(900_001, 16_383, "Far cell")) },
                    onScrollDelta = {}, onOpened = {}, onOpenExternally = {})
            }
        }
        awaitCell()
        openSearchHit("Far cell")
        compose.waitUntil(10_000) { requests.any { 900_001 in it.second } }
        compose.waitUntil(10_000) { runBlocking(Dispatchers.IO) { store.read().row > 800_000.0 } }
        compose.runOnIdle { visible.value = false }
        compose.waitForIdle()
        compose.runOnIdle { currentSheet.value = sheets.first().copy(rowCount = 1, columnCount = 1); visible.value = true }
        awaitCell()
        compose.onNodeWithTag("spreadsheet-cell-A1").assertIsDisplayed()
        compose.onNodeWithText("REOPENED-REAL-CELL").assertIsDisplayed()
    }

    @Test fun viewportWindowsStayBoundedWhenSeekingAcrossLargeLogicalGaps() {
        show(searchHit = SpreadsheetCell(900_001, 16_382, "Far cell")); awaitCell()
        openSearchHit("Far cell")
        compose.waitUntil(10_000) { requests.any { 900_001 in it.second && 16_382 in it.third } }
        assertTrue(requests.all { it.second.count() <= 128 && it.third.count() <= 64 })
    }

    @Test fun cellTapDoesNothingAndOnePointFiveSecondHoldCopiesTheFullValueOnce() {
        show(); awaitCell()
        val cell = compose.onNodeWithTag("spreadsheet-cell-A1")
        cell.performTouchInput { click() }
        compose.onNodeWithTag("spreadsheet-cell-full-value").assertDoesNotExist()
        assertTrue(copiedValues.isEmpty())

        cell.performTouchInput { down(center) }
        compose.mainClock.autoAdvance = false
        try {
            compose.mainClock.advanceTimeBy(1200)
            assertTrue(copiedValues.isEmpty())
            compose.mainClock.advanceTimeBy(400)
            compose.waitUntil(2000) { copiedValues.isNotEmpty() }
            assertEquals(listOf(fullValue), copiedValues.toList())
        } finally {
            compose.mainClock.autoAdvance = true
            cell.performTouchInput { up() }
        }
        compose.onNodeWithTag("spreadsheet-cell-full-value").assertDoesNotExist()
    }

    @Test fun incompleteSheetHasNoExtraHeaderOrLoadingRowAndUsesFindLabel() {
        val partial = sheets.first().copy(rowCount = 24, columnCount = 1, indexedThroughRow = 24, isComplete = false)
        show(SpreadsheetWorkbook(listOf(partial), notices = listOf("Fixture notice")))
        awaitCell()
        compose.onNodeWithText("Read-only").assertDoesNotExist()
        compose.onNodeWithText("Notices (1)").assertDoesNotExist()
        compose.onNodeWithText("Scroll for more rows").assertDoesNotExist()
        val grid = compose.onNodeWithTag("spreadsheet-grid").fetchSemanticsNode().boundsInRoot
        val tab = compose.onNodeWithTag("spreadsheet-tab-budget").fetchSemanticsNode().boundsInRoot
        assertEquals(tab.bottom, grid.top, 1f)
        compose.onNodeWithContentDescription("Search this sheet").performClick()
        compose.onNodeWithTag("spreadsheet-search-button").assertTextEquals("Find")
    }

    @Test fun namedTabsNeverAutoRevealHiddenSheetsAndSearchOnlySelectedSheet() {
        show(); awaitCell()
        compose.onNodeWithText("Private notes (hidden)").assertDoesNotExist()
        compose.onNodeWithTag("spreadsheet-tab-notes").performClick(); awaitCell()
        searchFor("sparse")
        compose.waitUntil(10_000) { searches.isNotEmpty() }
        assertEquals(listOf("notes" to "sparse"), searches.toList())
        compose.onNodeWithText("First 100 matches at most · selected sheet only").assertExists()
        compose.onNodeWithContentDescription("Close search").performClick()
        compose.onNodeWithTag("spreadsheet-show-hidden").performClick()
        compose.onNodeWithText("Private notes (hidden)").assertExists()
    }

    @Test fun searchHitNavigationRequestsItsOriginalCoordinates() {
        show(); awaitCell()
        searchFor("sparse")
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("spreadsheet-search-hit-0").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("spreadsheet-search-hit-0").performClick()
        compose.waitUntil(10_000) { requests.any { 900_001 in it.second && 15_000 in it.third } }
    }

    @Test fun switchingSheetsCannotDisplayLatePreviousWindow() {
        show(slowFirst = true)
        compose.waitUntil(10_000) { requests.isNotEmpty() }
        compose.onNodeWithTag("spreadsheet-tab-notes").performClick(); awaitCell()
        assertCopiedValue("Note sheet")
    }

    @Test fun pinchAndTwoDirectionPanKeepFocusAndDoNotReset() {
        show(searchHit = SpreadsheetCell(120, 49, "Focus cell")); awaitCell()
        openSearchHit("Focus cell")
        compose.waitUntil(10_000) { requests.any { 120 in it.second && 49 in it.third } }
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("spreadsheet-cell-AY121").fetchSemanticsNodes().isNotEmpty() }
        val grid = compose.onNodeWithTag("spreadsheet-grid")
        val before = grid.fetchSemanticsNode().config[SemanticsProperties.StateDescription]
        val gridOrigin = grid.fetchSemanticsNode().boundsInRoot.topLeft
        val clippedBefore = compose.onNodeWithTag("spreadsheet-cell-AY121").fetchSemanticsNode().boundsInRoot
        val targetBefore = fullCellCenter("spreadsheet-cell-AY121")
        val target = targetBefore - gridOrigin
        grid.performTouchInput {
            pinch(
                start0 = target - Offset(30f, 0f),
                end0 = target - Offset(60f, 0f),
                start1 = target + Offset(30f, 0f),
                end1 = target + Offset(60f, 0f),
                durationMillis = 500
            )
        }
        compose.waitForIdle()
        val targetAfter = fullCellCenter("spreadsheet-cell-AY121")
        val after = grid.fetchSemanticsNode().config[SemanticsProperties.StateDescription]
        val clippedAfter = compose.onNodeWithTag("spreadsheet-cell-AY121").fetchSemanticsNode().boundsInRoot
        val diagnostics = "before=$before after=$after clippedBefore=$clippedBefore clippedAfter=$clippedAfter fullBefore=$targetBefore fullAfter=$targetAfter"
        assertEquals("Horizontal cell focus stays under pinch centroid: $diagnostics", targetBefore.x, targetAfter.x, 8f)
        assertEquals("Vertical cell focus stays under pinch centroid: $diagnostics", targetBefore.y, targetAfter.y, 8f)
        assertNotEquals(before, after)
        assertFalse(after.contains("Row 1, column A;"))
        grid.performTouchInput { swipe(Offset(width * .7f, height * .7f), Offset(width * .3f, height * .3f), 500) }
        compose.waitForIdle()
        assertNotEquals(after, grid.fetchSemanticsNode().config[SemanticsProperties.StateDescription])
    }

    @Test fun draggingScrollbarHandleSeeksWithoutDraggingTheGrid() {
        show(); awaitCell()
        val track = compose.onNodeWithTag("spreadsheet-scroll-track")
        val trackBounds = track.fetchSemanticsNode().boundsInRoot
        val handleBounds = compose.onNodeWithTag("spreadsheet-scroll-handle").fetchSemanticsNode().boundsInRoot
        track.performTouchInput {
            swipe(handleBounds.center - trackBounds.topLeft, Offset(width / 2f, height * .75f))
        }
        compose.waitUntil(3000) { requests.lastOrNull()?.second?.first?.let { it > 500_000 } == true }
        assertTrue(copiedValues.isEmpty())
    }

    @Test fun returningToTheTopReusesLoadedValuesAndBlanks() {
        show(); awaitCell()
        val rows = compose.onNodeWithTag("spreadsheet-logical-rows")
        rows.performSemanticsAction(SemanticsActions.ScrollToIndex) { assertTrue(it(80)) }
        awaitCell("spreadsheet-cell-A81")
        val requestsBeforeReturn = requests.toList()
        rows.performSemanticsAction(SemanticsActions.ScrollToIndex) { assertTrue(it(0)) }
        awaitCell()
        compose.onNodeWithTag("spreadsheet-cell-A1").assertIsDisplayed()
        compose.onNodeWithTag("spreadsheet-cell-B1").assertContentDescriptionEquals("B1, Blank")
        compose.mainClock.advanceTimeBy(400)
        compose.waitForIdle()
        assertEquals("Returning to the top must not reread the cached cells", requestsBeforeReturn, requests.toList())
    }

    @Test fun scrubberHasNumericEndpointsAndHiddenTrackRemainsSeekable() {
        show(); awaitCell()
        compose.onNodeWithTag("spreadsheet-scroll-handle").performSemanticsAction(SemanticsActions.SetProgress) { assertTrue(it(100f)) }
        awaitCell("spreadsheet-cell-A1048576")
        compose.onNodeWithTag("spreadsheet-percentage").assertTextEquals("100%")
        compose.onNodeWithTag("spreadsheet-scroll-handle").performSemanticsAction(SemanticsActions.SetProgress) { it(0f) }
        awaitCell()
        compose.onNodeWithTag("spreadsheet-percentage").assertTextEquals("0%")
        compose.mainClock.advanceTimeBy(3_500)
        compose.onNodeWithTag("spreadsheet-scroll-track").performTouchInput { click(Offset(width / 2f, height * .75f)) }
        compose.waitUntil(10_000) { requests.lastOrNull()?.second?.first?.let { it > 500_000 } == true }
    }

    @Test fun emptyWorkbookAndAllHiddenHaveClearAccessibleStates() {
        show(SpreadsheetWorkbook(emptyList()))
        compose.onNodeWithText("This workbook has no sheets.").assertIsDisplayed()
    }

    @Test fun allHiddenWorkbookRequiresExplicitReveal() {
        show(SpreadsheetWorkbook(listOf(sheets.last())))
        compose.onNodeWithText("All sheets are hidden. Reveal them only if you intend to view their contents.").assertIsDisplayed()
        assertTrue(requests.isEmpty())
    }

    @Test fun emptySheetIsNotPresentedAsALoadingGrid() {
        show(SpreadsheetWorkbook(listOf(SpreadsheetSheet("empty", "Empty sheet"))))
        compose.waitUntil(10_000) { compose.onAllNodesWithText("This sheet is empty. It has no used cells.").fetchSemanticsNodes().isNotEmpty() }
        assertTrue(requests.isEmpty())
    }

    @Test fun indexedSheetFailureIsActionable() {
        show(failSheet = true)
        compose.waitUntil(10_000) { compose.onAllNodesWithText("Index unavailable").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("spreadsheet-retry-sheet").assertIsDisplayed()
        compose.onNodeWithText("Open with app").assertIsDisplayed()
    }

    @Test fun windowFailureIsVisibleWithoutPretendingCellsAreBlank() {
        show(failWindow = true)
        compose.waitUntil(10_000) { compose.onAllNodesWithText("Window unavailable").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("spreadsheet-retry-window").assertIsDisplayed()
    }

    @Test fun searchFailureIsNotReportedAsNoMatches() {
        show(failSearch = true); awaitCell()
        searchFor("query")
        compose.waitUntil(10_000) { compose.onAllNodesWithText("Search unavailable").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("No matches in this sheet.").assertDoesNotExist()
    }
}
