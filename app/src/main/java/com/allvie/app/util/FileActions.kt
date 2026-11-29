package com.allvie.app.util

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.format.Formatter
import androidx.core.content.FileProvider
import com.allvie.app.domain.model.FileItem
import java.io.File
import java.io.IOException
import java.text.DateFormat
import java.util.Date

private fun resolveShareUri(context: Context, file: FileItem): Uri {
    val original = Uri.parse(file.uriString)
    return when (original.scheme?.lowercase()) {
        "file" -> {
            val local = File(original.path ?: throw IOException("Invalid path for ${file.displayName}."))
            if (!local.isFile || !local.canRead()) throw IOException("${file.displayName} is missing or unreadable.")
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", local)
        }
        "content" -> {
            context.contentResolver.openAssetFileDescriptor(original, "r")?.use { }
                ?: throw IOException("${file.displayName} is not readable.")
            original
        }
        else -> throw IOException("${file.displayName} does not have a shareable document URI.")
    }
}

/** Resolves every selected attachment or returns an error; never silently shares a subset. */
fun buildShareIntent(context: Context, files: List<FileItem>): Result<Intent> = runCatching {
    if (files.isEmpty()) throw IOException("Select at least one document to share.")
    val uris = files.map { resolveShareUri(context, it) }
    val mimeTypes = files.map { resolvedMimeType(it) }.toSet()
    val commonMime = mimeTypes.singleOrNull() ?: "*/*"
    val clip = ClipData.newRawUri(files.first().displayName, uris.first())
    uris.drop(1).forEach { clip.addItem(ClipData.Item(it)) }
    Intent(if (files.size == 1) Intent.ACTION_SEND else Intent.ACTION_SEND_MULTIPLE).apply {
        type = commonMime
        if (files.size == 1) putExtra(Intent.EXTRA_STREAM, uris.first())
        else putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
        clipData = clip
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
}

fun launchShare(context: Context, files: List<FileItem>): Result<Unit> {
    val shareIntent = buildShareIntent(context, files).getOrElse { return Result.failure(it) }
    val chooser = Intent.createChooser(shareIntent, if (files.size == 1) "Share ${files.first().displayName}" else "Share ${files.size} files").apply {
        if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    return try {
        context.startActivity(chooser)
        Result.success(Unit)
    } catch (failure: ActivityNotFoundException) {
        Result.failure(IOException("No sharing chooser is available.", failure))
    } catch (failure: SecurityException) {
        Result.failure(IOException("Document sharing was denied.", failure))
    } catch (failure: Exception) {
        Result.failure(IOException("Unable to open document sharing.", failure))
    }
}

fun shareFile(context: Context, file: FileItem): Boolean = launchShare(context, listOf(file)).isSuccess
fun shareFiles(context: Context, files: List<FileItem>): Boolean = launchShare(context, files).isSuccess

fun formatFileSize(context: Context, size: Long): String =
    if (size > 0) Formatter.formatShortFileSize(context, size) else "Unknown size"

fun formatTimestamp(timestamp: Long): String =
    if (timestamp > 0) DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(timestamp)) else "Unknown date"

private fun resolvedMimeType(file: FileItem): String =
    ExternalImportPolicy.mimeType(file.mimeType, null, file.displayName).takeUnless { it == "application/octet-stream" } ?: "*/*"
