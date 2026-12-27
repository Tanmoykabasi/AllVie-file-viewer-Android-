package com.allvie.app.data.repository

import android.content.ContentUris
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.MediaStore
import com.allvie.app.domain.model.FileCategory
import com.allvie.app.domain.model.FileItem
import java.io.File
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Resolves a stable identity for files opened through Files (scanned MediaStore entries) and
 * through external intents. Identities are only confirmed from an exact URI, a verified MediaStore
 * row / equivalent document ID, or an accessible canonical filesystem path. Filenames and sizes
 * alone are never used to merge two files.
 */
internal class FileIdentityResolver(private val context: Context) {

    data class Resolution(
        val tokens: Set<String>,
        val canonicalPath: String?,
        val scannedFile: FileItem?,
        val documentKey: String? = null
    )

    private data class MediaCandidate(val volume: String, val id: Long)

    private data class MediaRow(
        val id: Long,
        val uriString: String,
        val displayName: String,
        val mimeType: String,
        val category: FileCategory,
        val size: Long,
        val lastModified: Long,
        val pathLabel: String,
        val canonicalPath: String?,
        val relativePath: String? = null,
        val volumeName: String? = null
    ) {
        fun toFileItem(): FileItem = FileItem(
            uriString = uriString,
            displayName = displayName,
            mimeType = mimeType,
            category = category,
            size = size,
            lastModified = lastModified,
            pathLabel = pathLabel
        )
    }

    suspend fun resolve(uriString: String): Resolution = withContext(Dispatchers.IO) {
        resolveUnsafe(uriString)
    }

    suspend fun identityTokens(uriString: String): Set<String> = resolve(uriString).tokens

    /** Returns the scanned reference and metadata when an existing MediaStore file is confirmed. */
    suspend fun findScannedFile(uriString: String): FileItem? = withContext(Dispatchers.IO) {
        val resolution = resolveUnsafe(uriString)
        val scanned = resolution.scannedFile
        if (scanned != null && isUriReadable(scanned.uriString)) return@withContext scanned
        val path = resolution.canonicalPath
        if (path != null) {
            val legacy = legacyScannedFile(path)
            if (legacy != null && isUriReadable(legacy.uriString)) return@withContext legacy
        }
        null
    }

    private fun resolveUnsafe(uriString: String): Resolution {
        val uri = runCatching { Uri.parse(uriString) }.getOrNull()
            ?: return Resolution(emptySet(), null, null)
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        val tokens = LinkedHashSet<String>()
        tokens += "uri:${normalizeUri(uri)}"
        var canonicalPath: String? = null
        var mediaRow: MediaRow? = null

        when (scheme) {
            "file" -> {
                val path = uri.path
                if (!path.isNullOrBlank()) {
                    val canonical = File(path).accessibleCanonicalPath()
                    if (canonical != null) {
                        canonicalPath = canonical
                        tokens += pathToken(canonical)
                        mediaRow = findMediaRowByPath(canonical)
                        if (mediaRow != null) tokens += mediaToken(mediaRow.id)
                    }
                }
            }

            "content" -> {
                val candidate = mediaCandidateFromUri(uri)
                if (candidate != null) {
                    val row = queryMediaRowById(candidate.volume, candidate.id)
                    if (row != null) {
                        mediaRow = row
                        tokens += mediaToken(row.id)
                        row.derivedPath()?.let { path ->
                            canonicalPath = path
                            tokens += pathToken(path)
                        }
                    }
                }

                val documentPath = pathFromDocumentUri(uri)
                if (documentPath != null) {
                    canonicalPath = documentPath
                    tokens += pathToken(documentPath)
                    if (mediaRow == null) {
                        mediaRow = findMediaRowByPath(documentPath)
                        if (mediaRow != null) tokens += mediaToken(mediaRow.id)
                    }
                }

                if (canonicalPath == null) {
                    val dataPath = queryDataColumn(uri)
                    if (!dataPath.isNullOrBlank()) {
                        val canonical = canonicalPathOrNull(dataPath)
                        if (canonical != null) {
                            canonicalPath = canonical
                            tokens += pathToken(canonical)
                            if (mediaRow == null) {
                                mediaRow = findMediaRowByPath(canonical)
                                if (mediaRow != null) tokens += mediaToken(mediaRow.id)
                            }
                        }
                    }
                }

                if (mediaRow != null && canonicalPath == null) {
                    mediaRow.derivedPath()?.let { path ->
                        canonicalPath = path
                        tokens += pathToken(path)
                    }
                }
            }
        }

        val documentKey = tokens.firstOrNull { it.startsWith("media:") }
            ?: tokens.firstOrNull { it.startsWith("path:") }
            ?: tokens.firstOrNull { it.startsWith("uri:") }

        return Resolution(
            tokens = tokens,
            canonicalPath = canonicalPath,
            scannedFile = mediaRow?.takeIf { isUriReadable(it.uriString) }?.toFileItem(),
            documentKey = documentKey
        )
    }

    private fun mediaCandidateFromUri(uri: Uri): MediaCandidate? {
        val authority = uri.authority?.lowercase(Locale.ROOT) ?: return null
        val segments = uri.pathSegments

        return when (authority) {
            MediaStore.AUTHORITY -> {
                if (segments.size < 3) return null
                if (segments.any { it.equals("picker", ignoreCase = true) }) return null
                val volume = when (segments.first().lowercase(Locale.ROOT)) {
                    "external", "external_primary" -> "external"
                    else -> return null
                }
                val collection = segments[1].lowercase(Locale.ROOT)
                val isFileCollection = when (collection) {
                    "file", "downloads" -> segments.size == 3
                    "images", "video", "audio" -> segments.size == 4 && segments[2].equals("media", ignoreCase = true)
                    else -> false
                }
                if (!isFileCollection) return null
                val id = segments.last().toLongOrNull() ?: return null
                MediaCandidate(volume, id)
            }

            "com.android.providers.media.documents" -> {
                // Document-provider IDs only map reliably onto MediaStore.Files rows on
                // Android 10+ (unified files table). Older versions fall back to paths.
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
                val docId = uri.lastPathSegment ?: return null
                val parts = docId.split(':')
                if (parts.size < 2) return null
                val id = parts.lastOrNull()?.toLongOrNull() ?: return null
                val qualifiers = parts.dropLast(1).map { it.lowercase(Locale.ROOT) }
                val isMediaDocument = qualifiers.any { it in mediaDocumentQualifiers }
                if (!isMediaDocument) return null
                MediaCandidate("external", id)
            }

            "com.android.providers.downloads.documents" -> {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
                val docId = uri.lastPathSegment ?: return null
                if (!docId.startsWith("msf:", ignoreCase = true)) return null
                val id = docId.substringAfter(':').toLongOrNull() ?: return null
                MediaCandidate("external", id)
            }

            else -> null
        }
    }

    private fun pathFromDocumentUri(uri: Uri): String? {
        val authority = uri.authority?.lowercase(Locale.ROOT) ?: return null
        val docId = uri.lastPathSegment ?: return null
        val rawPath = when (authority) {
            "com.android.externalstorage.documents" -> {
                val colon = docId.indexOf(':')
                if (colon <= 0) return null
                val volume = docId.substring(0, colon)
                val relative = docId.substring(colon + 1)
                if (relative.isBlank()) return null
                if (relative.split('/', '\\').any { it == ".." }) return null
                val root = storageRootForDocumentVolume(volume) ?: return null
                File(root, relative).absolutePath
            }

            "com.android.providers.downloads.documents" -> {
                if (!docId.startsWith("raw:", ignoreCase = true)) return null
                val path = docId.substringAfter(':')
                if (!path.startsWith("/")) return null
                path
            }

            else -> return null
        }
        return canonicalPathOrNull(rawPath)
    }

    private fun queryDataColumn(uri: Uri): String? {
        val authority = uri.authority?.lowercase(Locale.ROOT) ?: return null
        // Only ask providers that are known to expose a filesystem data column.
        if (authority != MediaStore.AUTHORITY &&
            authority != "com.android.providers.media.documents" &&
            authority != "com.android.externalstorage.documents" &&
            authority != "com.android.providers.downloads.documents"
        ) {
            return null
        }
        return try {
            context.contentResolver.query(
                uri,
                arrayOf(MediaStore.MediaColumns.DATA),
                null,
                null,
                null
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return null
                val index = cursor.getColumnIndex(MediaStore.MediaColumns.DATA)
                if (index >= 0 && !cursor.isNull(index)) {
                    cursor.getString(index)?.takeIf { it.isNotBlank() }
                } else {
                    null
                }
            }
        } catch (_: SecurityException) {
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun queryMediaRowById(volume: String, id: Long): MediaRow? {
        if (volume != "external") return null
        val collection = MediaStore.Files.getContentUri("external")
        return try {
            context.contentResolver.query(
                collection,
                mediaRowProjection(includeData = false),
                "${MediaStore.Files.FileColumns._ID} = ?",
                arrayOf(id.toString()),
                null
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return null
                rowFromCursor(cursor)
            }
        } catch (_: SecurityException) {
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun findMediaRowByPath(canonicalPath: String): MediaRow? {
        queryMediaRowByDataPath(canonicalPath)?.let { return it }
        return queryMediaRowByRelativePath(canonicalPath)
    }

    private fun queryMediaRowByDataPath(canonicalPath: String): MediaRow? {
        val collection = MediaStore.Files.getContentUri("external")
        return try {
            context.contentResolver.query(
                collection,
                mediaRowProjection(includeData = true),
                "${MediaStore.MediaColumns.DATA} = ?",
                arrayOf(canonicalPath),
                null
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    val dataIndex = cursor.getColumnIndex(MediaStore.MediaColumns.DATA)
                    if (dataIndex < 0 || cursor.isNull(dataIndex)) continue
                    val data = cursor.getString(dataIndex) ?: continue
                    if (canonicalPathOrNull(data) != canonicalPath) continue
                    return rowFromCursor(cursor, knownCanonicalPath = canonicalPath)
                }
                null
            }
        } catch (_: SecurityException) {
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun queryMediaRowByRelativePath(canonicalPath: String): MediaRow? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val primaryRoot = primaryExternalRoot() ?: return null
        val prefix = "$primaryRoot/"
        if (!canonicalPath.startsWith(prefix)) return null
        val relative = canonicalPath.removePrefix(prefix)
        val displayName = relative.substringAfterLast('/')
        if (displayName.isBlank()) return null
        val folder = relative.substringBeforeLast('/', "")
        val relativePath = if (folder.isBlank()) "" else "$folder/"
        val relativeCandidates = if (relativePath.isEmpty()) arrayOf("", "/") else arrayOf(relativePath)

        val selection = "${MediaStore.MediaColumns.RELATIVE_PATH} IN (?, ?) AND " +
            "${MediaStore.Files.FileColumns.DISPLAY_NAME} = ?"
        val args = arrayOf(
            relativeCandidates[0],
            relativeCandidates.last(),
            displayName
        )
        return try {
            context.contentResolver.query(
                MediaStore.Files.getContentUri("external"),
                mediaRowProjection(includeData = false),
                selection,
                args,
                null
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    val nameIndex = cursor.getColumnIndex(MediaStore.Files.FileColumns.DISPLAY_NAME)
                    val relativeIndex = cursor.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
                    val rowName = if (nameIndex >= 0 && !cursor.isNull(nameIndex)) cursor.getString(nameIndex) else null
                    val rowRelative = if (relativeIndex >= 0 && !cursor.isNull(relativeIndex)) {
                        cursor.getString(relativeIndex)
                    } else {
                        null
                    }
                    if (rowName != displayName || rowRelative !in relativeCandidates) continue
                    val rebuilt = canonicalPathOrNull(File(primaryRoot, relativePath + displayName).absolutePath)
                    if (rebuilt != canonicalPath) continue
                    return rowFromCursor(cursor, knownCanonicalPath = canonicalPath)
                }
                null
            }
        } catch (_: SecurityException) {
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun mediaRowProjection(includeData: Boolean): Array<String> {
        val columns = mutableListOf(
            MediaStore.Files.FileColumns._ID,
            MediaStore.Files.FileColumns.DISPLAY_NAME,
            MediaStore.Files.FileColumns.MIME_TYPE,
            MediaStore.Files.FileColumns.SIZE,
            MediaStore.Files.FileColumns.DATE_MODIFIED
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            columns += MediaStore.MediaColumns.RELATIVE_PATH
            columns += MediaStore.MediaColumns.VOLUME_NAME
            if (includeData) columns += MediaStore.MediaColumns.DATA
        } else {
            columns += MediaStore.MediaColumns.DATA
        }
        return columns.toTypedArray()
    }

    private fun rowFromCursor(cursor: Cursor, knownCanonicalPath: String? = null): MediaRow? {
        val idIndex = cursor.getColumnIndex(MediaStore.Files.FileColumns._ID)
        val nameIndex = cursor.getColumnIndex(MediaStore.Files.FileColumns.DISPLAY_NAME)
        if (idIndex < 0 || nameIndex < 0) return null
        if (cursor.isNull(idIndex) || cursor.isNull(nameIndex)) return null
        val id = cursor.getLong(idIndex)
        val name = cursor.getString(nameIndex)?.takeIf { it.isNotBlank() } ?: return null
        val mimeIndex = cursor.getColumnIndex(MediaStore.Files.FileColumns.MIME_TYPE)
        val mime = if (mimeIndex >= 0 && !cursor.isNull(mimeIndex)) {
            cursor.getString(mimeIndex).orEmpty()
        } else {
            ""
        }
        val category = FileCategory.from(mime, name) ?: return null
        val sizeIndex = cursor.getColumnIndex(MediaStore.Files.FileColumns.SIZE)
        val size = if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) {
            cursor.getLong(sizeIndex).coerceAtLeast(0L)
        } else {
            0L
        }
        val modifiedIndex = cursor.getColumnIndex(MediaStore.Files.FileColumns.DATE_MODIFIED)
        val modifiedSeconds = if (modifiedIndex >= 0 && !cursor.isNull(modifiedIndex)) {
            cursor.getLong(modifiedIndex)
        } else {
            0L
        }
        val dataIndex = cursor.getColumnIndex(MediaStore.MediaColumns.DATA)
        val dataPath = if (dataIndex >= 0 && !cursor.isNull(dataIndex)) {
            cursor.getString(dataIndex)?.takeIf { it.isNotBlank() }
        } else {
            null
        }
        val relativeIndex = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            cursor.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
        } else {
            -1
        }
        val relativePath = if (relativeIndex >= 0 && !cursor.isNull(relativeIndex)) {
            cursor.getString(relativeIndex)
        } else {
            null
        }
        val volumeIndex = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            cursor.getColumnIndex(MediaStore.MediaColumns.VOLUME_NAME)
        } else {
            -1
        }
        val volumeName = if (volumeIndex >= 0 && !cursor.isNull(volumeIndex)) {
            cursor.getString(volumeIndex)
        } else {
            null
        }
        val pathColumnValue = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) relativePath else dataPath
        val canonical = knownCanonicalPath
            ?: dataPath?.let { canonicalPathOrNull(it) }
            ?: derivePrimaryRowPath(relativePath, name, volumeName)
        return MediaRow(
            id = id,
            uriString = ContentUris.withAppendedId(
                MediaStore.Files.getContentUri("external"),
                id
            ).toString(),
            displayName = name,
            mimeType = mime,
            category = category,
            size = size,
            lastModified = if (modifiedSeconds > 0) modifiedSeconds * 1000 else 0L,
            pathLabel = normalizePathLabel(pathColumnValue),
            canonicalPath = canonical,
            relativePath = relativePath,
            volumeName = volumeName
        )
    }

    private fun MediaRow.derivedPath(): String? {
        return canonicalPath ?: derivePrimaryRowPath(relativePath, displayName, volumeName)
    }

    private fun derivePrimaryRowPath(relativePath: String?, name: String, volumeName: String?): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        if (relativePath == null) return null
        if (!volumeName.equals(MediaStore.VOLUME_EXTERNAL_PRIMARY, ignoreCase = true) &&
            !volumeName.equals(MediaStore.VOLUME_EXTERNAL, ignoreCase = true)
        ) {
            return null
        }
        val root = primaryExternalRoot() ?: return null
        return canonicalPathOrNull(File(root, relativePath.trimStart('/') + name).absolutePath)
    }

    private fun legacyScannedFile(canonicalPath: String): FileItem? {
        if (Build.VERSION.SDK_INT > Build.VERSION_CODES.P) return null
        val file = File(canonicalPath)
        if (!file.isFile || !file.canRead()) return null
        if (!legacyScanRoots().any { root ->
                val rootPath = runCatching { File(root).canonicalPath }.getOrElse { root }
                canonicalPath == rootPath || canonicalPath.startsWith(rootPath + File.separator)
            }
        ) {
            return null
        }
        val extension = file.extension.lowercase(Locale.ROOT)
        if (extension !in supportedExtensions) return null
        val name = file.name
        val mime = mimeTypeFromExtension(extension)
        val category = FileCategory.from(mime, name) ?: return null
        return FileItem(
            uriString = Uri.fromFile(file).toString(),
            displayName = name,
            mimeType = mime,
            category = category,
            size = file.length().coerceAtLeast(0L),
            lastModified = file.lastModified().coerceAtLeast(0L),
            pathLabel = normalizePathLabel(file.absolutePath)
        )
    }

    private fun legacyScanRoots(): List<String> {
        val roots = LinkedHashSet<String>()
        runCatching { Environment.getExternalStorageDirectory()?.absolutePath }.getOrNull()
            ?.takeIf { it.isNotBlank() }?.let(roots::add)
        context.getExternalFilesDirs(null)
            .mapNotNull { it?.absolutePath }
            .forEach { path ->
                val rootPath = path.substringBefore("/Android/", path)
                if (rootPath.isNotBlank()) roots.add(rootPath)
            }
        return roots.toList()
    }

    private fun storageRootForDocumentVolume(volume: String): String? {
        if (volume.equals("primary", ignoreCase = true)) {
            return primaryExternalRoot()
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val manager = context.getSystemService(StorageManager::class.java)
            val matching = manager?.storageVolumes?.firstOrNull { storageVolume ->
                storageVolume.uuid.equals(volume, ignoreCase = true) ||
                    storageVolume.directory?.name.equals(volume, ignoreCase = true)
            }
            matching?.directory?.let { dir ->
                return runCatching { dir.canonicalPath }.getOrElse { dir.absolutePath }
            }
        }
        val fallback = File("/storage", volume)
        return if (fallback.isDirectory) fallback.absolutePath else null
    }

    private fun primaryExternalRoot(): String? {
        val dir = Environment.getExternalStorageDirectory() ?: return null
        return runCatching { dir.canonicalPath }.getOrElse { dir.absolutePath }
    }

    private fun canonicalPathOrNull(path: String): String? {
        if (path.isBlank()) return null
        return runCatching { File(path).canonicalPath }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    private fun File.accessibleCanonicalPath(): String? {
        if (!isFile || !canRead()) return null
        return canonicalPathOrNull(absolutePath)
    }

    private fun isUriReadable(uriString: String): Boolean {
        val uri = runCatching { Uri.parse(uriString) }.getOrNull() ?: return false
        return when (uri.scheme?.lowercase(Locale.ROOT)) {
            "file" -> File(uri.path.orEmpty()).let { it.isFile && it.canRead() }
            "content" -> contentUriReadable(uri)
            else -> false
        }
    }

    private fun contentUriReadable(uri: Uri): Boolean {
        val descriptorOpen = runCatching {
            context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { return true }
        }
        if (descriptorOpen.isSuccess && descriptorOpen.getOrNull() == true) return true
        return runCatching {
            context.contentResolver.openInputStream(uri)?.use { true } ?: false
        }.getOrDefault(false)
    }

    @Suppress("DEPRECATION")
    private fun normalizePathLabel(rawPath: String?): String {
        val candidate = when {
            rawPath.isNullOrBlank() -> null
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> rawPath.trimEnd('/')
            else -> rawPath.substringBeforeLast('/', missingDelimiterValue = rawPath).trimEnd('/')
        }
        return candidate?.takeIf { it.isNotBlank() } ?: "Device storage"
    }

    private fun mimeTypeFromExtension(extension: String): String {
        return when (extension.lowercase(Locale.ROOT)) {
            "pdf" -> "application/pdf"
            "txt" -> "text/plain"
            "doc" -> "application/msword"
            "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
            "xls" -> "application/vnd.ms-excel"
            "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
            "csv" -> "text/csv"
            "ppt" -> "application/vnd.ms-powerpoint"
            "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
            else -> "application/octet-stream"
        }
    }

    private fun pathToken(canonicalPath: String): String = "path:$canonicalPath"

    private fun mediaToken(id: Long): String = "media:external:$id"

    private companion object {
        val supportedExtensions = setOf("pdf", "txt", "doc", "docx", "xls", "xlsx", "csv", "ppt", "pptx")
        val mediaDocumentQualifiers = setOf(
            "document", "files", "msf", "image", "images", "video", "audio",
            "pdf", "downloads", "primary", "external", "external_primary"
        )

        fun normalizeUri(uri: Uri): String = uri.normalizeScheme().toString()
    }
}
