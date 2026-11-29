package com.allvie.app.ui.screen.viewer

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.allvie.app.data.repository.SpreadsheetCell
import com.allvie.app.data.repository.SpreadsheetSheet
import com.allvie.app.data.repository.SpreadsheetWindow
import com.allvie.app.data.repository.XlsxWindowLimitException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToInt

private data class SpreadsheetSeek(val row: Int, val column: Double? = null)

@OptIn(FlowPreview::class)
@Composable
internal fun SpreadsheetSheetContent(
    initialSheet: SpreadsheetSheet,
    documentKey: String,
    loadWindow: suspend (String, IntRange, IntRange) -> SpreadsheetWindow,
    search: suspend (String, String, Int) -> List<SpreadsheetCell>,
    onScrollDelta: (Int) -> Unit,
    onOpenExternally: () -> Unit,
    sheetTabs: @Composable (Modifier) -> Unit,
    searchEntireSheet: (suspend (String, String, Int) -> List<SpreadsheetCell>)? = null,
    sheetProgress: (suspend (String) -> SpreadsheetSheet?)? = null
) {
    var sheet by remember(initialSheet.id) { mutableStateOf(initialSheet) }
    // While the extent is unknown, coordinates are legal XLSX addresses, not a claim that cells exist.
    val gridSheet = if (sheet.isComplete) sheet else sheet.copy(
        rowCount = SpreadsheetGridMath.MAX_ROWS,
        columnCount = SpreadsheetGridMath.MAX_COLUMNS
    )
    var lastLoaded by rememberSaveable(documentKey, sheet.id, stateSaver = SpreadsheetPositionSaver) { mutableStateOf(SpreadsheetPosition()) }
    var position by remember(sheet.id) { mutableStateOf(lastLoaded) }
    var hasLoadedViewport by remember(sheet.id) { mutableStateOf(false) }
    var size by remember(sheet.id) { mutableStateOf(SpreadsheetGridSize()) }
    var restored by remember(sheet.id) { mutableStateOf(false) }
    var changedBeforeRestore by remember(sheet.id) { mutableStateOf(false) }
    var windows by remember(documentKey, sheet.id) { mutableStateOf(emptyList<LoadedSpreadsheetWindow>()) }
    var lastRowWarning by remember(documentKey, sheet.id) { mutableStateOf<String?>(null) }
    var loading by remember(sheet.id) { mutableStateOf(false) }
    var windowError by remember(sheet.id) { mutableStateOf<String?>(null) }
    var terminalQuota by remember(sheet.id) { mutableStateOf(false) }
    var retry by remember(sheet.id) { mutableIntStateOf(0) }
    var cellToCopy by remember(sheet.id) { mutableStateOf<SpreadsheetAddress?>(null) }
    var controlsVisible by remember(sheet.id) { mutableStateOf(true) }
    var touching by remember(sheet.id) { mutableStateOf(false) }
    var interaction by remember(sheet.id) { mutableIntStateOf(0) }
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val store = remember(context, documentKey, sheet.id) { SpreadsheetPositionStore(context, documentKey, sheet.id) }
    val currentLoad by rememberUpdatedState(loadWindow)
    val currentProgress by rememberUpdatedState(sheetProgress)
    val currentScroll by rememberUpdatedState(onScrollDelta)
    val seeks = remember(sheet.id) { Channel<SpreadsheetSeek>(Channel.CONFLATED) }
    DisposableEffect(seeks) { onDispose { seeks.close() } }
    fun interact(active: Boolean) { touching = active; controlsVisible = true; interaction++ }
    fun applyProgress(next: SpreadsheetSheet) {
        if (next.id != sheet.id || next.indexedThroughRow < sheet.indexedThroughRow || sheet.isComplete) return
        sheet = next
        if (next.isComplete && (position.row > (next.rowCount - 1).coerceAtLeast(0) ||
                position.column > (next.columnCount - 1).coerceAtLeast(0))) {
            position = SpreadsheetGridMath.restore(position, size.width, size.density, next.rowCount, next.columnCount)
        }
    }
    fun changePosition(target: SpreadsheetPosition) {
        changedBeforeRestore = true
        position = SpreadsheetGridMath.clamp(target, size.width, size.density, gridSheet.rowCount, gridSheet.columnCount)
    }
    LaunchedEffect(sheet.id, cellToCopy) {
        val address = cellToCopy ?: return@LaunchedEffect
        try {
            val value = withContext(Dispatchers.IO) { loadSpreadsheetCellValue(sheet.id, address, currentLoad) }
            withContext(Dispatchers.Main.immediate) {
                clipboard.setText(AnnotatedString(value))
                Toast.makeText(context, "cell copied", Toast.LENGTH_SHORT).show()
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) {
            withContext(Dispatchers.Main.immediate) {
                Toast.makeText(context, "Unable to copy this cell.", Toast.LENGTH_SHORT).show()
            }
        }
        cellToCopy = null
    }
    suspend fun refreshProgress() {
        val read = currentProgress ?: return
        try {
            read(initialSheet.id)?.let(::applyProgress)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { /* Leave the last confirmed extent in place. */ }
    }
    LaunchedEffect(store) {
        val saved = withContext(Dispatchers.IO) { store.read() }
        val indexedSize = snapshotFlow { size }.first {
            (it.width > 0.0 && it.height > 0.0) || (sheet.isComplete && (sheet.rowCount == 0 || sheet.columnCount == 0))
        }
        // A restored position is an explicit viewport request. Clamp it to real extents once known.
        val source = if (!changedBeforeRestore && lastLoaded == SpreadsheetPosition()) saved else position
        position = SpreadsheetGridMath.restore(source, indexedSize.width, indexedSize.density, gridSheet.rowCount, gridSheet.columnCount)
        restored = true
        try {
            snapshotFlow { lastLoaded.takeIf { hasLoadedViewport } }.distinctUntilChanged().debounce(350).collectLatest { latest ->
                if (latest != null) withContext(Dispatchers.IO) { store.write(latest) }
            }
        } finally {
            // Cancellation on tab switch still flushes only a confirmed viewport off-main.
            if (hasLoadedViewport) {
                val latest = lastLoaded
                withContext(NonCancellable + Dispatchers.IO) { store.write(latest) }
            }
        }
    }
    LaunchedEffect(size, restored) {
        if (restored && size.width > 0.0 && size.height > 0.0) {
            position = SpreadsheetGridMath.clamp(position, size.width, size.density, gridSheet.rowCount, gridSheet.columnCount)
        }
    }
    LaunchedEffect(seeks) {
        for (address in seeks) {
            changePosition(position.copy(row = (address.row - 1).toDouble(), column = address.column ?: position.column))
            interact(false)
        }
    }
    LaunchedEffect(sheet.id) {
        var previous = position
        snapshotFlow { position }.collect { next ->
            val delta = (next.row - previous.row) * SpreadsheetGridMath.ROW_DP * size.density * next.zoom
            if (abs(delta) >= 1.0) currentScroll(delta.coerceIn(-10000.0, 10000.0).roundToInt())
            previous = next
        }
    }
    LaunchedEffect(interaction, touching) {
        controlsVisible = true
        if (!touching) { delay(3000); controlsVisible = false }
    }
    LaunchedEffect(documentKey, sheet.id) {
        snapshotFlow {
            val current = position
            current.takeIf {
                restored && windows.any { window ->
                    current.row.toInt() + 1 in window.bounds.rows && current.column.toInt() in window.bounds.columns
                }
            }
        }.collect { confirmed ->
            if (confirmed != null) {
                lastLoaded = confirmed
                hasLoadedViewport = true
            }
        }
    }
    LaunchedEffect(documentKey, sheet.id, restored) {
        if (!restored) return@LaunchedEffect
        var handledRetry = 0
        snapshotFlow {
            val current = sheet
            val bounds = SpreadsheetGridMath.window(position, size.width, size.height, size.density,
                if (current.isComplete) current.rowCount else SpreadsheetGridMath.MAX_ROWS,
                if (current.isComplete) current.columnCount else SpreadsheetGridMath.MAX_COLUMNS)
            bounds to retry
        }.distinctUntilChanged().collectLatest { (bounds, attempt) ->
            if (size.width <= 0.0 || size.height <= 0.0 || bounds.rows.isEmpty() || bounds.columns.isEmpty()) return@collectLatest
            val forceReload = attempt != handledRetry
            handledRetry = attempt
            val cached = if (forceReload) null else windows.firstOrNull { it.bounds.covers(bounds) }
            if (cached != null) {
                if (windows.first() !== cached) windows = windows.cachePreview(cached)
                windowError = lastRowWarning.takeIf { bounds.rows.last == SpreadsheetGridMath.MAX_ROWS }
                terminalQuota = windowError != null
                return@collectLatest
            }
            // Cancel obsolete demand immediately; only starting its replacement is debounced.
            delay(65)
            loading = true; windowError = null; terminalQuota = false
            try {
                val loaded = withContext(Dispatchers.IO) {
                    loadSpreadsheetPreviewWindow(sheet.id, bounds) { id, rows, columns -> currentLoad(id, rows, columns) }
                }
                windows = windows.cachePreview(loaded)
                loaded.sheet?.let(::applyProgress)
                loaded.tailError?.let { lastRowWarning = it }
                windowError = lastRowWarning.takeIf { bounds.rows.last == SpreadsheetGridMath.MAX_ROWS }
                terminalQuota = windowError != null
            } catch (cancelled: CancellationException) {
                withContext(NonCancellable) { refreshProgress() }
                throw cancelled
            }
            catch (failure: Exception) {
                refreshProgress()
                if (!sheet.isComplete && sheet.indexedThroughRow in bounds.rows && sheet.indexedThroughRow < bounds.rows.last) {
                    // A broken suffix must not turn a successfully parsed prefix into fake blanks.
                    val prefix = bounds.copy(rows = bounds.rows.first..sheet.indexedThroughRow)
                    try {
                        val loaded = withContext(Dispatchers.IO) {
                            loadSpreadsheetPreviewWindow(sheet.id, prefix) { id, rows, columns -> currentLoad(id, rows, columns) }
                        }
                        windows = windows.cachePreview(loaded)
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { /* Keep the previous viewport and report the original error. */ }
                }
                terminalQuota = failure is XlsxWindowLimitException
                windowError = failure.message ?: "Unable to load these cells. Try again."
            } finally { loading = false }
        }
    }
    var searchOpen by rememberSaveable(sheet.id) { mutableStateOf(false) }
    var restoreSearchButtonFocus by remember(sheet.id) { mutableStateOf(false) }
    val searchButtonFocus = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    fun closeSearch(restoreFocus: Boolean = true) {
        keyboard?.hide()
        focusManager.clearFocus()
        restoreSearchButtonFocus = restoreFocus
        searchOpen = false
    }
    BackHandler(enabled = searchOpen) { closeSearch() }
    LaunchedEffect(searchOpen) {
        if (!searchOpen && restoreSearchButtonFocus) {
            searchButtonFocus.requestFocus()
            restoreSearchButtonFocus = false
        }
    }
    val displayedPosition = remember(gridSheet.rowCount, gridSheet.columnCount) {
        derivedStateOf {
            if (restored) position else SpreadsheetGridMath.restore(position, size.width, size.density, gridSheet.rowCount, gridSheet.columnCount)
        }
    }
    Column(Modifier.fillMaxSize()) {
        if (searchOpen) {
            SpreadsheetNavigation(sheet, search, onNavigate = {
                closeSearch(restoreFocus = false)
                seeks.trySend(SpreadsheetSeek(it.row, it.column.toDouble()))
            }, onClose = { closeSearch() }, modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                searchEntireSheet = searchEntireSheet?.let { fullSearch ->
                    { id, text, limit ->
                        try {
                            fullSearch(id, text, limit)
                        } finally {
                            withContext(NonCancellable + Dispatchers.Main) { refreshProgress() }
                        }
                    }
                })
        } else {
            SpreadsheetTabBar(sheetTabs, onOpenSearch = { searchOpen = true }, searchModifier = Modifier.focusRequester(searchButtonFocus))
        }
        if (sheet.isComplete && (sheet.rowCount == 0 || sheet.columnCount == 0)) {
            SpreadsheetMessage("This sheet is empty. It has no used cells.", onOpenExternally = onOpenExternally)
        } else {
            Box(Modifier.weight(1f).fillMaxWidth()) {
            SpreadsheetGrid(gridSheet, displayedPosition, windows,
                onPosition = { changePosition(it) }, onSize = { size = it }, onInteraction = { interact(it) },
                onBlockedUpwardScroll = { currentScroll(it) }, onCopyCell = { cellToCopy = it })
            if (loading || !restored) LinearProgressIndicator(Modifier.fillMaxWidth().align(Alignment.TopCenter).testTag("spreadsheet-window-loading"))
            if (windowError != null) Surface(Modifier.align(Alignment.BottomCenter).padding(12.dp), tonalElevation = 6.dp, shape = MaterialTheme.shapes.medium) {
                Column(Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(windowError.orEmpty(), color = MaterialTheme.colorScheme.error)
                    if (!terminalQuota) TextButton(onClick = { retry++ }, modifier = Modifier.testTag("spreadsheet-retry-window")) { Text("Retry cells") }
                    TextButton(onClick = onOpenExternally) { Text("Open with app") }
                }
            }
            val estimate = sheet.estimatedRowCount?.takeIf { it > sheet.indexedThroughRow && it >= sheet.rowCount }
            SpreadsheetScrollBar(displayedPosition, size, if (sheet.isComplete) sheet.rowCount else estimate ?: sheet.indexedThroughRow.coerceAtLeast(1),
                visible = controlsVisible, onSeek = { row -> seeks.trySend(SpreadsheetSeek(row)) },
                onInteraction = { interact(it) }, modifier = Modifier.align(Alignment.CenterEnd).padding(vertical = 12.dp),
                approximate = !sheet.isComplete && estimate != null,
                showRow = !sheet.isComplete && estimate == null)
            }
        }
    }
}
