package com.allvie.app.ui.screen.viewer

import android.content.Context
import com.allvie.app.data.repository.FileIdentityResolver
import java.security.MessageDigest

internal data class PdfReadingPosition(
    val pageIndex: Int = 0,
    val offset: Int = 0
)

internal data class PdfIdentity(
    val tokens: Set<String>
)

internal suspend fun resolvePdfIdentity(context: Context, uriString: String): PdfIdentity {
    val resolver = FileIdentityResolver(context.applicationContext)
    val resolution = try {
        resolver.resolve(uriString)
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }
    val tokens = resolution?.tokens.orEmpty().filter { it.isNotBlank() }.toSet()
    val fallback = tokens.ifEmpty { setOf("uri:$uriString") }
    // Every resolved alias is persisted so the same PDF opened by another method finds it.
    val storageTokens = fallback + listOfNotNull(resolution?.documentKey).filter { it.isNotBlank() }
    return PdfIdentity(tokens = storageTokens)
}

/**
 * Persistent per-document PDF reading position keyed by verified identity tokens. Writing every
 * known alias (MediaStore ID, canonical path, URI) lets files opened from Files and external
 * intents resolve the same reading position for the same physical PDF.
 */
internal class PdfPositionStore(context: Context, tokens: Collection<String>) {
    private val preferences = context.applicationContext
        .getSharedPreferences("pdf_reading_positions", Context.MODE_PRIVATE)
    private val keys: List<String> = tokens
        .filter { it.isNotBlank() }
        // Shared aliases must win over a method-specific URI so every opening method reads
        // the latest position for the physical document.
        .sortedBy { token ->
            when {
                token.startsWith("media:") -> 0
                token.startsWith("path:") -> 1
                else -> 2
            }
        }
        .map(::hashKey)
        .distinct()

    fun read(pageCount: Int): PdfReadingPosition {
        if (pageCount <= 0 || keys.isEmpty()) return PdfReadingPosition()
        keys.forEach { key ->
            val parts = preferences.getString(key, null)?.split('|') ?: return@forEach
            if (parts.size != 2) return@forEach
            val page = parts[0].toIntOrNull() ?: return@forEach
            val offset = parts[1].toIntOrNull() ?: return@forEach
            if (page < 0 || offset < 0) return@forEach
            return PdfReadingPosition(page.coerceIn(0, pageCount - 1), offset)
        }
        return PdfReadingPosition()
    }

    fun write(pageIndex: Int, offset: Int) {
        if (pageIndex < 0 || offset < 0 || keys.isEmpty()) return
        val value = "$pageIndex|$offset"
        val editor = preferences.edit()
        keys.forEach { key -> editor.putString(key, value) }
        editor.apply()
    }

    private fun hashKey(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
}
