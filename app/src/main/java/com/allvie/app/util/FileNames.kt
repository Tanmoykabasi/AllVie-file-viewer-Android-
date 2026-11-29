package com.allvie.app.util

import java.io.File

object FileNames {
    fun requireBasename(name: String): String {
        require(name.none { it.isISOControl() }) { "Name must not contain control characters." }
        val cleaned = name.trim()
        require(cleaned.isNotBlank()) { "Name cannot be empty." }
        require(cleaned != "." && cleaned != ".." && cleaned.none { it == '/' || it == '\\' || it == ':' }) {
            "Name must not contain a path."
        }
        return cleaned
    }

    fun renameName(requestedName: String, originalName: String): String {
        val cleaned = requireBasename(requestedName)
        val originalExtension = originalName.substringAfterLast('.', missingDelimiterValue = "")
        val normalized = if (originalExtension.isNotBlank() && !cleaned.contains('.')) "$cleaned.$originalExtension" else cleaned
        return requireBasename(normalized)
    }

    internal fun pathIdentity(path: String): String {
        val file = File(path)
        return "path:${runCatching { file.canonicalPath }.getOrElse { file.absolutePath }}"
    }
}
