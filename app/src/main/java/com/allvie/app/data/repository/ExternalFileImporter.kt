package com.allvie.app.data.repository

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import com.allvie.app.domain.model.FileCategory
import com.allvie.app.domain.model.FileItem
import com.allvie.app.util.ExternalImportPolicy
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** Opens external documents directly from their original URI; never copies them into app storage. */
@Singleton
class ExternalFileImporter @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val activeUris = ConcurrentHashMap<String, Int>()
    private val identityResolver = FileIdentityResolver(context)

    fun retain(uri: String) { activeUris.merge(uri, 1, Int::plus) }
    fun release(uri: String) {
        activeUris.computeIfPresent(uri) { _, count -> (count - 1).takeIf { it > 0 } }
    }

    suspend fun import(
        uri: Uri,
        suppliedMime: String?,
        persistFlags: Int,
        onProgress: (Long, Long?) -> Unit = { _, _ -> }
    ): FileItem = withTimeout(60_000L) {
        withContext(Dispatchers.IO) {
            currentCoroutineContext().ensureActive()
            val resolver = context.contentResolver
            val local = when (uri.scheme?.lowercase()) {
                ContentResolver.SCHEME_FILE -> File(uri.path ?: throw IOException(SELECTED_FILE_NOT_FOUND)).canonicalFile
                ContentResolver.SCHEME_CONTENT -> null
                else -> throw IOException(SELECTED_FILE_NOT_FOUND)
            }
            if (local != null && (!local.isFile || !local.canRead())) throw IOException(SELECTED_FILE_NOT_FOUND)
            if (local == null && persistFlags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0 &&
                persistFlags and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION != 0) {
                try { resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                catch (_: SecurityException) { /* The temporary grant still covers this open. */ }
            }

            var name = local?.name ?: uri.lastPathSegment ?: "Document"
            var size = local?.length()?.coerceAtLeast(0L) ?: 0L
            val modified = local?.lastModified() ?: 0L
            if (local == null) {
                try {
                    resolver.query(
                        uri,
                        arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                        null,
                        null,
                        null
                    )?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                            val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                            if (nameIndex >= 0 && !cursor.isNull(nameIndex)) {
                                name = cursor.getString(nameIndex).takeIf { it.isNotBlank() } ?: name
                            }
                            if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) {
                                size = cursor.getLong(sizeIndex).coerceAtLeast(0L)
                            }
                        }
                    }
                } catch (_: SecurityException) {
                    throw IOException(SELECTED_FILE_NOT_FOUND)
                }
                runCatching {
                    resolver.openAssetFileDescriptor(uri, "r")?.use { } ?: throw IOException(SELECTED_FILE_NOT_FOUND)
                }.getOrElse { failure ->
                    if (failure is IOException) throw failure
                    throw IOException(SELECTED_FILE_NOT_FOUND, failure)
                }
            }

            val providerMime = if (local == null) {
                try { resolver.getType(uri) } catch (_: SecurityException) { throw IOException(SELECTED_FILE_NOT_FOUND) }
            } else null
            val mime = ExternalImportPolicy.mimeType(suppliedMime, providerMime, name)
            val category = FileCategory.from(mime, name) ?: throw IOException("This document type is not supported in AllVie.")
            onProgress(0, size.takeIf { it > 0 })
            val opened = FileItem(
                uriString = uri.toString(),
                displayName = name,
                mimeType = mime,
                category = category,
                size = size,
                lastModified = modified,
                pathLabel = local?.parentFile?.name?.takeIf { it.isNotBlank() } ?: "External file"
            )
            // Reuse the scanned reference when the same physical file is already listed by Files.
            canonicalizeWithScanned(opened)
        }
    }

    private suspend fun canonicalizeWithScanned(file: FileItem): FileItem {
        return try {
            identityResolver.findScannedFile(file.uriString) ?: file
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            file
        }
    }

    companion object {
        const val SELECTED_FILE_NOT_FOUND = "Selected file not found."
    }
}
