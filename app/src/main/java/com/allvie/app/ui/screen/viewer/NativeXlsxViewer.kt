package com.allvie.app.ui.screen.viewer

import android.app.Activity
import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.FileProvider
import com.allvie.app.MainActivity
import com.allvie.app.data.repository.CsvWorkbookSession
import com.allvie.app.data.repository.SpreadsheetCell
import com.allvie.app.data.repository.SpreadsheetSheet
import com.allvie.app.data.repository.SpreadsheetWindow
import com.allvie.app.data.repository.SpreadsheetWorkbook
import com.allvie.app.data.repository.XlsWorkbookSession
import com.allvie.app.data.repository.XlsxWorkbookSession
import com.allvie.app.domain.model.FileItem
import com.allvie.app.ui.components.EmptyState
import java.io.File
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withContext

internal enum class SpreadsheetFormat(val mime: String) {
    XLSX("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"),
    XLS("application/vnd.ms-excel"),
    CSV("text/csv")
}

internal fun spreadsheetFormat(displayName: String, mimeType: String): SpreadsheetFormat? =
    when (displayName.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
        "xlsx" -> SpreadsheetFormat.XLSX
        "xls" -> SpreadsheetFormat.XLS
        "csv" -> SpreadsheetFormat.CSV
        else -> when (val mime = mimeType.substringBefore(';').trim().lowercase(Locale.ROOT)) {
            "application/csv" -> SpreadsheetFormat.CSV
            else -> SpreadsheetFormat.entries.firstOrNull { it.mime == mime }
        }
    }

private data class WorkbookSource(
    val workbook: SpreadsheetWorkbook,
    val loadSheet: suspend (String) -> SpreadsheetSheet,
    val loadWindow: suspend (String, IntRange, IntRange) -> SpreadsheetWindow,
    val search: suspend (String, String, Int) -> List<SpreadsheetCell>,
    val searchEntireSheet: (suspend (String, String, Int) -> List<SpreadsheetCell>)? = null,
    val sheetProgress: (suspend (String) -> SpreadsheetSheet?)? = null,
    val close: () -> Unit = {}
)

@Composable
internal fun NativeWorkbookViewer(
    file: FileItem,
    onScrollDelta: (Int) -> Unit,
    onOpened: () -> Unit,
    onOpenExternally: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val format = spreadsheetFormat(file.displayName, file.mimeType)
    var session by remember(file.uriString, format) { mutableStateOf<WorkbookSource?>(null) }
    var error by remember(file.uriString, format) { mutableStateOf<String?>(null) }
    LaunchedEffect(file.uriString, format) {
        var owned: WorkbookSource? = null
        try {
            withContext(Dispatchers.IO) {
                owned = when (format) {
                    SpreadsheetFormat.XLS -> XlsWorkbookSession.open(context.applicationContext, file.uriString).let { source ->
                        WorkbookSource(source.workbook, source::loadSheet, source::loadWindow, source::search)
                    }
                    SpreadsheetFormat.XLSX -> XlsxWorkbookSession.open(context.applicationContext, file.uriString).let { source ->
                        WorkbookSource(source.workbook, source::loadSheet, source::loadWindow,
                            { id, query, limit -> source.search(id, query, limit) },
                            { id, query, limit -> source.search(id, query, limit, entireSheet = true) },
                            source::sheetProgress, source::close)
                    }
                    SpreadsheetFormat.CSV -> CsvWorkbookSession.open(context.applicationContext, file.uriString).let { source ->
                        WorkbookSource(source.workbook, source::loadSheet, source::loadWindow, source::search)
                    }
                    null -> error("This spreadsheet format is not supported.")
                }
            }
            session = requireNotNull(owned)
            awaitCancellation()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = if (isMissingOrUnreadable(failure)) {
                com.allvie.app.data.repository.ExternalFileImporter.SELECTED_FILE_NOT_FOUND
            } else failure.message ?: "Unable to read this workbook. Try opening it in another app."
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { owned?.close?.invoke() }
        }
    }
    val active = session
    when {
        error != null -> EmptyState(
            title = "Unable to open spreadsheet",
            body = error.orEmpty(),
            actionLabel = "Open in another app",
            onAction = onOpenExternally,
            modifier = modifier.fillMaxSize()
        )
        active == null -> Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
        }
        else -> key(file.uriString, format) {
            NativeSpreadsheetReader(
                workbook = active.workbook,
                documentKey = file.uriString,
                loadSheet = active.loadSheet,
                loadWindow = active.loadWindow,
                search = active.search,
                onScrollDelta = onScrollDelta,
                onOpened = onOpened,
                onOpenExternally = onOpenExternally,
                modifier = modifier,
                searchEntireSheet = active.searchEntireSheet,
                sheetProgress = active.sheetProgress
            )
        }
    }
}

private fun isMissingOrUnreadable(failure: Exception): Boolean =
    failure is SecurityException || failure is java.io.FileNotFoundException ||
        failure.message?.contains("No such file", ignoreCase = true) == true ||
        failure.message?.contains("Unable to read this", ignoreCase = true) == true ||
        failure.message?.contains("Cannot read", ignoreCase = true) == true ||
        failure.message?.contains("Unsupported", ignoreCase = true) == true

internal fun openSpreadsheetExternally(context: Context, file: FileItem): Boolean {
    val source = runCatching { Uri.parse(file.uriString) }.getOrNull() ?: return false
    val uri = if (source.scheme?.lowercase(Locale.ROOT) == "file") {
        val local = File(source.path.orEmpty())
        if (!local.isFile) return false
        runCatching { FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", local) }
            .getOrNull() ?: return false
    } else source
    val intent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, spreadsheetFormat(file.displayName, file.mimeType)?.mime ?: file.mimeType)
        clipData = ClipData.newUri(context.contentResolver, file.displayName, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    val chooser = Intent.createChooser(intent, null).apply {
        putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(ComponentName(context, MainActivity::class.java)))
        if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    return runCatching { context.startActivity(chooser); true }.getOrDefault(false)
}
