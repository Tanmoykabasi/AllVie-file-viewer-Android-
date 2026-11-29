package com.allvie.app.util

import java.io.IOException
import java.security.MessageDigest
import java.util.Locale

data class ManagedImport(val name: String, val bytes: Long, val modified: Long)

object ExternalImportPolicy {
    const val MAX_DOCUMENT_BYTES = 64L * 1024 * 1024
    const val MAX_MANAGED_BYTES = 256L * 1024 * 1024
    const val MAX_MANAGED_FILES = 32

    private val extensions = mapOf(
        "pdf" to "application/pdf", "txt" to "text/plain", "csv" to "text/csv",
        "doc" to "application/msword", "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "xls" to "application/vnd.ms-excel", "xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "ppt" to "application/vnd.ms-powerpoint", "pptx" to "application/vnd.openxmlformats-officedocument.presentationml.presentation"
    )

    fun mimeType(incoming: String?, provider: String?, displayName: String): String {
        fun useful(value: String?): String? = value?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
            ?.takeIf { it.contains('/') && it !in setOf("application/octet-stream", "*/*") }
        return useful(incoming) ?: useful(provider) ?: extensions[extension(displayName)] ?: "application/octet-stream"
    }

    fun snapshotName(source: String, displayName: String, mimeType: String, contentDigest: String): String =
        storageName(source + "\u0000" + contentDigest, displayName, mimeType)

    fun storageName(source: String, displayName: String, mimeType: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(source.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val extension = extension(displayName).takeIf { it in extensions }
            ?: extensions.entries.firstOrNull { it.value == mimeType }?.key
        return digest + (extension?.let { ".$it" } ?: ".bin")
    }

    fun requireCapacity(files: List<ManagedImport>, destination: String, incomingBytes: Long,
                        maxFiles: Int = MAX_MANAGED_FILES, maxBytes: Long = MAX_MANAGED_BYTES) {
        require(incomingBytes >= 0 && maxFiles > 0 && maxBytes >= 0)
        if (files.any { it.name == destination }) return
        val bytes = files.fold(0L) { total, file -> Math.addExact(total, file.bytes.coerceAtLeast(0)) }
        if (files.size >= maxFiles || incomingBytes > maxBytes || bytes > maxBytes - incomingBytes) {
            throw IOException("Imported storage is full. Delete unneeded imported documents before opening another document.")
        }
    }

    private fun extension(name: String): String = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
}
