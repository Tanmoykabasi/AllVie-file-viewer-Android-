package com.allvie.app.ui.screen.viewer

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.allvie.app.data.repository.SpreadsheetCell
import com.allvie.app.data.repository.SpreadsheetSheet
import com.allvie.app.data.repository.SpreadsheetWindow
import com.allvie.app.data.repository.SpreadsheetWorkbook
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun NativeSpreadsheetReader(
    workbook: SpreadsheetWorkbook,
    documentKey: String,
    loadSheet: suspend (String) -> SpreadsheetSheet,
    loadWindow: suspend (String, IntRange, IntRange) -> SpreadsheetWindow,
    search: suspend (String, String, Int) -> List<SpreadsheetCell>,
    onScrollDelta: (Int) -> Unit,
    onOpened: () -> Unit,
    onOpenExternally: () -> Unit,
    modifier: Modifier = Modifier,
    searchEntireSheet: (suspend (String, String, Int) -> List<SpreadsheetCell>)? = null,
    sheetProgress: (suspend (String) -> SpreadsheetSheet?)? = null
) {
    var selectedId by rememberSaveable(documentKey) { mutableStateOf(workbook.sheets.firstOrNull { it.state == "visible" }?.id) }
    var showHidden by rememberSaveable(documentKey) { mutableStateOf(false) }
    val hasHiddenSheets = workbook.sheets.any { it.state != "visible" }
    val tabs = workbook.sheets.filter { showHidden || it.state == "visible" }
    val selected = tabs.firstOrNull { it.id == selectedId }
    val sheetStateHolder = rememberSaveableStateHolder()
    Surface(
        modifier = modifier.fillMaxSize().testTag("spreadsheet-surface"),
        color = MaterialTheme.colorScheme.background,
        contentColor = MaterialTheme.colorScheme.onBackground
    ) {
    Column(Modifier.fillMaxSize().testTag("spreadsheet-reader")) {
        val sheetTabs: @Composable (Modifier) -> Unit = { tabModifier ->
            Row(tabModifier, verticalAlignment = Alignment.CenterVertically) {
                if (tabs.isNotEmpty()) {
                    @Suppress("DEPRECATION")
                    ScrollableTabRow(selectedTabIndex = tabs.indexOfFirst { it.id == selectedId }.coerceAtLeast(0),
                        modifier = Modifier.weight(1f), edgePadding = 12.dp) {
                        tabs.forEach { sheet ->
                            Tab(selected = sheet.id == selectedId, onClick = { selectedId = sheet.id },
                                text = { Text(sheet.name + if (sheet.state == "visible") "" else if (sheet.state == "veryHidden") " (very hidden)" else " (hidden)") },
                                modifier = Modifier.testTag("spreadsheet-tab-${sheet.id}"))
                        }
                    }
                } else {
                    Spacer(Modifier.weight(1f))
                }
                if (hasHiddenSheets) {
                    IconButton(onClick = {
                        showHidden = !showHidden
                        if (!showHidden && selected?.state != "visible") selectedId = workbook.sheets.firstOrNull { it.state == "visible" }?.id
                    }, modifier = Modifier.testTag("spreadsheet-show-hidden")) {
                        Icon(if (showHidden) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                            contentDescription = if (showHidden) "Hide hidden sheets" else "Show hidden sheets")
                    }
                }
            }
        }
        when {
            workbook.sheets.isEmpty() -> SpreadsheetMessage("This workbook has no sheets.", onOpenExternally = onOpenExternally)
            selected == null -> {
                if (tabs.isNotEmpty() || hasHiddenSheets) sheetTabs(Modifier.fillMaxWidth())
                SpreadsheetMessage(
                    if (workbook.sheets.none { it.state == "visible" }) "All sheets are hidden. Reveal them only if you intend to view their contents."
                    else "Select a sheet to view its contents.", onOpenExternally = onOpenExternally)
            }
            else -> key(documentKey, selected.id) {
                sheetStateHolder.SaveableStateProvider("${documentKey.length}:$documentKey:${selected.id}") {
                    IndexedSpreadsheetSheet(selected, documentKey, loadSheet, loadWindow, search, searchEntireSheet, sheetProgress,
                        onScrollDelta, onOpened, onOpenExternally, sheetTabs)
                }
            }
        }
    }
    }
}

@Composable
private fun IndexedSpreadsheetSheet(
    metadata: SpreadsheetSheet,
    documentKey: String,
    loadSheet: suspend (String) -> SpreadsheetSheet,
    loadWindow: suspend (String, IntRange, IntRange) -> SpreadsheetWindow,
    search: suspend (String, String, Int) -> List<SpreadsheetCell>,
    searchEntireSheet: (suspend (String, String, Int) -> List<SpreadsheetCell>)?,
    sheetProgress: (suspend (String) -> SpreadsheetSheet?)?,
    onScrollDelta: (Int) -> Unit,
    onOpened: () -> Unit,
    onOpenExternally: () -> Unit,
    sheetTabs: @Composable (Modifier) -> Unit
) {
    var sheet by remember(metadata.id) { mutableStateOf<SpreadsheetSheet?>(null) }
    var error by remember(metadata.id) { mutableStateOf<String?>(null) }
    var retry by remember(metadata.id) { mutableIntStateOf(0) }
    val currentLoad by rememberUpdatedState(loadSheet)
    val currentOpened by rememberUpdatedState(onOpened)
    LaunchedEffect(documentKey, metadata.id, retry) {
        sheet = null; error = null
        try {
            val indexed = withContext(Dispatchers.IO) { currentLoad(metadata.id) }
            check(indexed.id == metadata.id) { "The loaded sheet did not match the selected sheet." }
            sheet = indexed.copy(rowCount = indexed.rowCount.coerceIn(0, SpreadsheetGridMath.MAX_ROWS), columnCount = indexed.columnCount.coerceIn(0, SpreadsheetGridMath.MAX_COLUMNS))
            currentOpened()
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { error = failure.message ?: "Unable to load this sheet." }
    }
    when {
        error != null -> {
            sheetTabs(Modifier.fillMaxWidth())
            SpreadsheetMessage(error.orEmpty(), "Retry sheet", { retry++ }, "spreadsheet-retry-sheet", onOpenExternally)
        }
        sheet == null -> {
            sheetTabs(Modifier.fillMaxWidth())
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator(Modifier.testTag("spreadsheet-sheet-loading")) }
        }
        else -> SpreadsheetSheetContent(
            requireNotNull(sheet), documentKey, loadWindow, search, onScrollDelta, onOpenExternally, sheetTabs,
            searchEntireSheet = searchEntireSheet,
            sheetProgress = sheetProgress
        )
    }
}

@Composable
internal fun SpreadsheetTabBar(sheetTabs: @Composable (Modifier) -> Unit, onOpenSearch: () -> Unit, searchModifier: Modifier = Modifier) {
    Row(Modifier.fillMaxWidth().padding(end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        sheetTabs(Modifier.weight(1f))
        Spacer(Modifier.width(8.dp))
        FilledTonalIconButton(onClick = onOpenSearch, modifier = searchModifier.size(48.dp).testTag("spreadsheet-open-search"),
            shape = MaterialTheme.shapes.small) {
            Icon(Icons.Rounded.Search, contentDescription = "Search this sheet")
        }
    }
}

@Composable
internal fun SpreadsheetMessage(
    message: String,
    retryLabel: String? = null,
    onRetry: () -> Unit = {},
    retryTag: String = "spreadsheet-retry",
    onOpenExternally: () -> Unit
) {
    Column(Modifier.fillMaxSize().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Text(message, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        if (retryLabel != null) TextButton(onClick = onRetry, modifier = Modifier.testTag(retryTag)) { Text(retryLabel) }
        TextButton(onClick = onOpenExternally) { Text("Open with app") }
    }
}
