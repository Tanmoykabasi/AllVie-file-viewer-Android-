package com.allvie.app.data.repository

import android.net.Uri
import com.allvie.app.data.local.BookmarkDao
import com.allvie.app.data.local.BookmarkEntity
import com.allvie.app.data.local.RecentDao
import com.allvie.app.data.local.RecentEntity
import com.allvie.app.domain.model.FileCategory
import com.allvie.app.domain.model.FileItem
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

@Singleton
class HistoryRepository @Inject constructor(
    private val bookmarkDao: BookmarkDao,
    private val recentDao: RecentDao,
    private val fileRepository: FileRepository
) {
    private val recordingScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val recordingMutex = Mutex()

    /** A successful open belongs to the app history even after its viewer is closed. */
    fun recordRecent(file: FileItem): Deferred<Unit> =
        recordingScope.async(start = CoroutineStart.UNDISPATCHED) {
            // Acquire in submission order before the first I/O suspension so quick opens
            // cannot finish identity lookups out of order and reverse the Recents list.
            recordingMutex.withLock {
                withContext(Dispatchers.IO) { addRecent(file) }
            }
        }

    fun observeBookmarks(): Flow<List<FileItem>> {
        return bookmarkDao.observeAll().map { entities ->
            entities.map { entity -> entity.toFileItem().copy(isBookmarked = true) }
        }
    }

    fun observeRecents(): Flow<List<FileItem>> {
        return recentDao.observeAll().map { entities ->
            entities.mapNotNull { entity ->
                when (val resolution = resolveRecent(entity)) {
                    is RecentResolution.Present -> resolution.file
                    is RecentResolution.Unavailable -> resolution.file
                    RecentResolution.Missing -> {
                        deleteMissingRecent(entity.uri)
                        null
                    }
                }
            }
        }.flowOn(Dispatchers.IO)
    }

    fun observeBookmarkedUris(): Flow<Set<String>> {
        return bookmarkDao.observeAll().map { entities -> entities.mapTo(mutableSetOf()) { it.uri } }
    }

    suspend fun toggleBookmark(file: FileItem): Boolean {
        val existing = bookmarkDao.findByUri(file.uriString)
        return if (existing == null) {
            bookmarkDao.insert(file.toBookmarkEntity())
            true
        } else {
            bookmarkDao.deleteByUri(file.uriString)
            false
        }
    }

    suspend fun referencedUris(): Set<String> =
        (bookmarkDao.allUris() + recentDao.allUris()).toSet()

    suspend fun addRecent(file: FileItem) {
        val canonical = canonicalRecentFile(file)
        val identity = confirmedIdentity(canonical.uriString)
        val now = System.currentTimeMillis()

        // Reuse and update an existing entry for the same confirmed file instead of adding another.
        val existing = recentDao.all()
        val matches = existing.filter { entity ->
            entity.uri == canonical.uriString ||
                (identity.isNotEmpty() && confirmedIdentity(entity.uri).any { it in identity })
        }
        if (matches.isNotEmpty()) {
            // Prefer an existing scanned reference so Files, Recents and Bookmarks align.
            val targetUri = matches.firstOrNull { isScannedReference(it.uri) }?.uri
                ?: canonical.uriString
            val lastOpenedAt = matches.maxOf { it.lastOpenedAt }.coerceAtLeast(now)
            matches.forEach { entity ->
                if (entity.uri != targetUri) recentDao.deleteByUri(entity.uri)
            }
            recentDao.insert(RecentEntity(uri = targetUri, lastOpenedAt = lastOpenedAt))
            return
        }
        recentDao.insert(RecentEntity(uri = canonical.uriString, lastOpenedAt = now))
    }

    /**
     * Removes duplicate Recents entries for the same physical file when their identity is
     * confirmed. Confirmation requires matching MediaStore IDs, document IDs, or accessible
     * canonical paths; filename and size alone are never enough. The kept entry keeps the most
     * recent timestamp and prefers the scanned reference so Files and Recents stay aligned.
     */
    suspend fun deduplicateRecents() {
        val entries = recentDao.all()
        if (entries.size < 2) return

        val tokensByUri = mutableMapOf<String, Set<String>>()
        entries.forEach { entity ->
            tokensByUri[entity.uri] = try {
                confirmedIdentity(entity.uri)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                emptySet()
            }
        }

        val seen = mutableSetOf<String>()
        for (entity in entries) {
            if (entity.uri in seen) continue
            // Transitive group: A~B via MediaStore ID and B~C via canonical path all collapse.
            val group = mutableListOf(entity)
            seen += entity.uri
            var index = 0
            while (index < group.size) {
                val current = tokensByUri[group[index].uri].orEmpty()
                if (current.isNotEmpty()) {
                    entries.forEach { candidate ->
                        if (candidate.uri !in seen && tokensByUri[candidate.uri].orEmpty().any { it in current }) {
                            group += candidate
                            seen += candidate.uri
                        }
                    }
                }
                index++
            }
            if (group.size < 2) continue

            val preferred = group.firstOrNull { isScannedReference(it.uri) }
                ?: group.maxByOrNull { it.lastOpenedAt }
                ?: group.first()
            val lastOpenedAt = group.maxOf { it.lastOpenedAt }
            group.forEach { entry ->
                if (entry.uri != preferred.uri) recentDao.deleteByUri(entry.uri)
            }
            if (preferred.lastOpenedAt != lastOpenedAt) {
                recentDao.insert(RecentEntity(uri = preferred.uri, lastOpenedAt = lastOpenedAt))
            }
        }
    }

    private suspend fun canonicalRecentFile(file: FileItem): FileItem {
        return try {
            fileRepository.findScannedFile(file.uriString) ?: file
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            file
        }
    }

    private suspend fun confirmedIdentity(uriString: String): Set<String> {
        return try {
            fileRepository.identityTokens(uriString)
                .filterNot { it.startsWith("uri:") }
                .toSet()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            emptySet()
        }
    }

    private fun isScannedReference(uriString: String): Boolean {
        val uri = runCatching { Uri.parse(uriString) }.getOrNull() ?: return false
        return uri.authority == android.provider.MediaStore.AUTHORITY
    }

    suspend fun removeFile(uriString: String) {
        bookmarkDao.deleteByUri(uriString)
        recentDao.deleteByUri(uriString)
    }

    suspend fun replaceFile(oldUri: String, file: FileItem) {
        val bookmarkedAt = bookmarkDao.findTimestamp(oldUri) ?: bookmarkDao.findTimestamp(file.uriString)
        val recentAt = recentDao.findTimestamp(oldUri) ?: recentDao.findTimestamp(file.uriString)

        if (oldUri != file.uriString) {
            bookmarkDao.deleteByUri(oldUri)
            recentDao.deleteByUri(oldUri)
        }

        bookmarkedAt?.let { timestamp ->
            bookmarkDao.insert(file.toBookmarkEntity(timestamp))
        }
        recentAt?.let { timestamp ->
            recentDao.insert(RecentEntity(uri = file.uriString, lastOpenedAt = timestamp))
        }
    }

    /**
     * Checks every stored recent reference against its original file and deletes only the
     * entries whose file is confirmed to no longer exist. Temporary permission or storage
     * failures leave the entry in place so it can be retried on the next launch.
     */
    suspend fun pruneMissingRecents() {
        recentDao.all().forEach { entity ->
            try {
                if (fileRepository.resolveFileDetails(entity.uri).first == FileRepository.FileDetailState.MISSING) {
                    recentDao.deleteByUri(entity.uri)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Temporary provider or storage failures keep the reference for a later check.
            }
        }
        deduplicateRecents()
    }

    private suspend fun deleteMissingRecent(uri: String) {
        try {
            recentDao.deleteByUri(uri)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // The entry is already hidden from the visible list; retry on the next check.
        }
    }

    private suspend fun resolveRecent(entity: RecentEntity): RecentResolution {
        return try {
            val (state, item) = fileRepository.resolveFileDetails(entity.uri)
            when (state) {
                FileRepository.FileDetailState.MISSING -> RecentResolution.Missing
                FileRepository.FileDetailState.UNAVAILABLE ->
                    RecentResolution.Unavailable(item ?: fallbackRecentFile(entity.uri))
                FileRepository.FileDetailState.PRESENT ->
                    if (item != null) {
                        RecentResolution.Present(item)
                    } else {
                        // Keep the entry visible when its details cannot be read right now.
                        RecentResolution.Unavailable(fallbackRecentFile(entity.uri))
                    }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            RecentResolution.Unavailable(fallbackRecentFile(entity.uri))
        }
    }
}

private sealed interface RecentResolution {
    data class Present(val file: FileItem) : RecentResolution
    data class Unavailable(val file: FileItem) : RecentResolution
    data object Missing : RecentResolution
}

private fun BookmarkEntity.toFileItem(): FileItem {
    return FileItem(
        uriString = uri,
        displayName = displayName,
        mimeType = mimeType,
        category = FileCategory.fromPersistedValue(category),
        size = size,
        lastModified = lastModified,
        pathLabel = pathLabel,
        isBookmarked = true
    )
}

private fun fallbackRecentFile(uriString: String): FileItem {
    val uri = runCatching { Uri.parse(uriString) }.getOrNull()
    val name = uri?.lastPathSegment
        ?.substringAfterLast('/')
        ?.takeIf { it.isNotBlank() }
        ?: uriString.substringAfterLast('/').takeIf { it.isNotBlank() }
        ?: "Document"
    return FileItem(
        uriString = uriString,
        displayName = name,
        mimeType = "",
        category = FileCategory.from(null, name) ?: FileCategory.ALL,
        size = 0L,
        lastModified = 0L,
        pathLabel = ""
    )
}

private fun FileItem.toBookmarkEntity(bookmarkedAt: Long = System.currentTimeMillis()): BookmarkEntity {
    return BookmarkEntity(
        uri = uriString,
        displayName = displayName,
        mimeType = mimeType,
        category = category.name,
        size = size,
        lastModified = lastModified,
        pathLabel = pathLabel,
        bookmarkedAt = bookmarkedAt
    )
}
