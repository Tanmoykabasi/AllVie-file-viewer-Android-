package com.allvie.app.util

import java.util.Locale

object ExternalImportPolicy {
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

    private fun extension(name: String): String = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
}
