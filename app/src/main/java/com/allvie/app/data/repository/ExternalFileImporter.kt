package com.allvie.app.data.repository

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.CancellationSignal
import android.provider.OpenableColumns
import com.allvie.app.domain.model.FileCategory
import com.allvie.app.domain.model.FileItem
import com.allvie.app.util.DocumentLimits
import com.allvie.app.util.ExternalImportPolicy
import com.allvie.app.util.ManagedImport
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Copies external content into bounded app-owned storage; never returns a transient source URI. */
@Singleton
class ExternalFileImporter @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val mutex = Mutex()
    private val activeUris = ConcurrentHashMap<String, Int>()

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
        suspendCancellableCoroutine { continuation ->
            val signal = CancellationSignal()
            val openHandles = mutableListOf<Closeable>()
            val worker = CoroutineScope(Dispatchers.IO).launch {
                try {
                    val file = mutex.withLock {
                        coroutineContext.ensureActive()
                        val resolver = context.contentResolver
                        val local = when (uri.scheme?.lowercase()) {
                            ContentResolver.SCHEME_FILE -> File(uri.path ?: throw IOException("Invalid file path.")).canonicalFile
                            ContentResolver.SCHEME_CONTENT -> null
                            else -> throw IOException("Only content and file document URIs are supported.")
                        }
                        if (local != null && (!local.isFile || !local.canRead())) throw IOException("The selected file is not readable.")
                        var name = local?.name ?: uri.lastPathSegment ?: "Document"
                        var declaredSize: Long? = local?.length()
                        if (local == null) {
                            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                                null, null, null, signal)?.use { cursor ->
                                if (cursor.moveToFirst()) {
                                    val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                                    val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                                    if (nameIndex >= 0 && !cursor.isNull(nameIndex)) name = cursor.getString(nameIndex).takeIf { it.isNotBlank() } ?: name
                                    if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) declaredSize = cursor.getLong(sizeIndex).takeIf { it >= 0 }
                                }
                            }
                        }
                        val providerMime = if (local == null) resolver.getType(uri) else null
                        val mime = ExternalImportPolicy.mimeType(suppliedMime, providerMime, name)
                        val category = FileCategory.from(mime, name) ?: throw IOException("This document type is not supported in AllVie.")
                        if ((declaredSize ?: 0) > ExternalImportPolicy.MAX_DOCUMENT_BYTES) throw IOException("Document exceeds the 64 MiB import limit.")
                        if (local == null && persistFlags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0 &&
                            persistFlags and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION != 0) {
                            try { resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                            catch (_: SecurityException) { /* A managed copy supplies durable access instead. */ }
                        }
                        val dir = File(context.filesDir, "imports")
                        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Unable to create imported document storage.")
                        val source = local?.let { Uri.fromFile(it).toString() } ?: uri.toString()
                        val stagingName = ExternalImportPolicy.storageName(source, name, mime)
                        val snapshots = dir.listFiles().orEmpty().filter { it.isFile && !it.name.endsWith(".part") }
                        dir.listFiles().orEmpty().filter { it.name.endsWith(".part") }.forEach {
                            if (!it.delete()) throw IOException("Unable to clean an interrupted import.")
                        }
                        val stagingDir = File(context.cacheDir, "import_staging")
                        if (!stagingDir.isDirectory && !stagingDir.mkdirs()) throw IOException("Unable to create temporary import storage.")
                        stagingDir.listFiles().orEmpty().forEach {
                            if (!it.delete()) throw IOException("Unable to clean an interrupted import.")
                        }
                        val copyLimit = ExternalImportPolicy.MAX_DOCUMENT_BYTES
                        val part = File(stagingDir, stagingName + ".part")
                        val digest = MessageDigest.getInstance("SHA-256")
                        try {
                            val input = if (local != null) local.inputStream() else {
                                val descriptor = resolver.openAssetFileDescriptor(uri, "r", signal)
                                    ?: throw IOException("The provider did not supply document content.")
                                synchronized(openHandles) { openHandles += descriptor }
                                descriptor.createInputStream()
                            }
                            synchronized(openHandles) { openHandles += input }
                            var lastProgressAt = 0L
                            input.use { stream ->
                                FileOutputStream(part).use { output ->
                                    synchronized(openHandles) { openHandles += output }
                                    DocumentLimits.copy(DigestInputStream(stream, digest), output, copyLimit,
                                        checkCancelled = { coroutineContext.ensureActive(); if (signal.isCanceled) throw CancellationException("Import cancelled.") },
                                        onProgress = {
                                            val now = android.os.SystemClock.elapsedRealtime()
                                            if (now - lastProgressAt >= 100) {
                                                lastProgressAt = now
                                                onProgress(it, declaredSize)
                                            }
                                        })
                                    output.fd.sync()
                                }
                            }
                            coroutineContext.ensureActive()
                            if (signal.isCanceled) throw CancellationException("Import cancelled.")
                            val contentDigest = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
                            val destination = File(dir, ExternalImportPolicy.snapshotName(source, name, mime, contentDigest))
                            if (destination.isFile) {
                                if (!part.delete()) throw IOException("Unable to clean the duplicate imported snapshot.")
                                destination.setLastModified(System.currentTimeMillis())
                            } else {
                                ExternalImportPolicy.requireCapacity(snapshots.map {
                                    ManagedImport(it.name, it.length(), it.lastModified())
                                }, destination.name, part.length())
                                if (!part.renameTo(destination)) throw IOException("Unable to save the imported document.")
                            }
                            FileItem(Uri.fromFile(destination).toString(), name, mime, category,
                                destination.length(), local?.lastModified() ?: 0, "Imported document")
                        } finally {
                            if (part.exists()) part.delete()
                        }
                    }
                    continuation.resume(file)
                } catch (failure: Throwable) {
                    if (continuation.isActive) continuation.resumeWithException(failure)
                } finally {
                    synchronized(openHandles) { openHandles.forEach { runCatching { it.close() } }; openHandles.clear() }
                }
            }
            continuation.invokeOnCancellation {
                signal.cancel()
                worker.cancel()
                synchronized(openHandles) { openHandles.forEach { runCatching { it.close() } } }
            }
        }
    }
}
