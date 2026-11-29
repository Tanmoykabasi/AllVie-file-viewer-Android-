package com.allvie.app.ui.screen.viewer

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.allvie.app.data.repository.SpreadsheetCell
import com.allvie.app.data.repository.SpreadsheetSheet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.withContext

private data class SpreadsheetSearch(val text: String, val entireSheet: Boolean)

@Composable
internal fun SpreadsheetNavigation(
    sheet: SpreadsheetSheet,
    search: suspend (String, String, Int) -> List<SpreadsheetCell>,
    onNavigate: (SpreadsheetAddress) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    searchEntireSheet: (suspend (String, String, Int) -> List<SpreadsheetCell>)? = null
) {
    var query by rememberSaveable(sheet.id) { mutableStateOf("") }
    var results by remember(sheet.id) { mutableStateOf<List<SpreadsheetCell>?>(null) }
    var searchError by remember(sheet.id) { mutableStateOf<String?>(null) }
    var searching by remember(sheet.id) { mutableStateOf(false) }
    val currentSearch by rememberUpdatedState(search)
    val currentEntireSearch by rememberUpdatedState(searchEntireSheet)
    val complete by rememberUpdatedState(sheet.isComplete)
    var searchedOnlyLoadedRows by remember(sheet.id) { mutableStateOf(false) }
    val requests = remember(sheet.id) { Channel<SpreadsheetSearch>(Channel.CONFLATED) }
    fun submit(entireSheet: Boolean = false, text: String = query.trim()) {
        requests.trySend(SpreadsheetSearch(text, entireSheet))
    }
    DisposableEffect(requests) { onDispose { requests.close() } }
    LaunchedEffect(requests, sheet.id) {
        requests.receiveAsFlow().collectLatest { (text, entireSheet) ->
            results = null
            searchError = null
            if (text.isBlank()) { searching = false; return@collectLatest }
            searchedOnlyLoadedRows = !complete && !entireSheet
            searching = true
            try {
                results = withContext(Dispatchers.IO) {
                    val find = if (entireSheet) requireNotNull(currentEntireSearch) else currentSearch
                    find(sheet.id, text, 100).asSequence().filter {
                        it.row in 1..SpreadsheetGridMath.MAX_ROWS && it.column in 0 until SpreadsheetGridMath.MAX_COLUMNS
                    }.take(100).toList()
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { searchError = failure.message ?: "Unable to search this sheet. Try again." }
            finally { searching = false }
        }
    }
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    fun findLoaded() {
        keyboard?.hide()
        submit()
    }
    LaunchedEffect(focus) { focus.requestFocus() }
    Column(modifier.onPreviewKeyEvent {
        if (it.type == KeyEventType.KeyDown && it.key == Key.Escape) {
            onClose()
            true
        } else false
    }, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth().testTag("spreadsheet-search-row"), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(query, {
                query = it; results = null; searchError = null
                // A new query invalidates an in-flight result even before the next explicit search.
                submit(text = "")
            }, label = { Text("Search this sheet") }, singleLine = true, modifier = Modifier.weight(1f).focusRequester(focus).testTag("spreadsheet-search"),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions(onSearch = { findLoaded() }))
            TextButton(onClick = ::findLoaded, modifier = Modifier.heightIn(min = 48.dp).testTag("spreadsheet-search-button")) {
                Text("Find")
            }
            IconButton(onClick = onClose) { Icon(Icons.Rounded.Close, contentDescription = "Close search") }
        }
        if (!sheet.isComplete && searchEntireSheet != null && query.isNotBlank() && !searching) {
            TextButton(onClick = { submit(entireSheet = true) }) { Text("Search entire sheet") }
        }
        if (searching || results != null || searchError != null) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(if (searchedOnlyLoadedRows) "Up to 100 matches · loaded rows only" else "First 100 matches at most · selected sheet only",
                    style = MaterialTheme.typography.labelSmall, modifier = Modifier.weight(1f))
                TextButton(onClick = { submit(text = ""); results = null; searchError = null }, contentPadding = PaddingValues(horizontal = 8.dp)) {
                    Text(if (searching) "Cancel search" else "Clear")
                }
            }
        }
        if (searching) LinearProgressIndicator(Modifier.fillMaxWidth().testTag("spreadsheet-search-loading"))
        searchError?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
        results?.let { hits ->
            if (hits.isEmpty()) Text(if (searchedOnlyLoadedRows) "No matches in loaded rows." else "No matches in this sheet.", style = MaterialTheme.typography.bodySmall)
            else LazyColumn(Modifier.fillMaxWidth().heightIn(max = 144.dp).testTag("spreadsheet-search-results")) {
                items(hits.size) { index ->
                    val cell = hits[index]
                    ListItem(headlineContent = { Text(SpreadsheetGridMath.label(cell.row, cell.column)) },
                        supportingContent = { Text(cell.value.take(512), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        modifier = Modifier.testTag("spreadsheet-search-hit-$index").clickable {
                            onNavigate(SpreadsheetAddress(cell.row, cell.column)); results = null
                        })
                }
            }
        }
    }
}
