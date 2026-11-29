package com.allvie.app.ui.screen.viewer

import android.content.Context
import androidx.compose.runtime.saveable.Saver
import java.security.MessageDigest

internal val SpreadsheetPositionSaver = Saver<SpreadsheetPosition, List<Double>>(
    save = { listOf(it.zoom, it.row, it.column) },
    restore = { SpreadsheetPosition(it[0], it[1], it[2]) }
)

/** Called on Dispatchers.IO. URI and sheet ID are hashed, never used as filesystem names. */
internal class SpreadsheetPositionStore(context: Context, documentKey: String, sheetId: String) {
    private val preferences = context.applicationContext.getSharedPreferences("spreadsheet_viewports", Context.MODE_PRIVATE)
    private val key = MessageDigest.getInstance("SHA-256")
        .digest("${documentKey.length}:$documentKey:$sheetId".toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

    fun read(): SpreadsheetPosition {
        val parts = preferences.getString(key, null)?.split('|') ?: return SpreadsheetPosition()
        if (parts.size != 3) return SpreadsheetPosition()
        val numbers = parts.map { it.toDoubleOrNull() ?: return SpreadsheetPosition() }
        if (numbers.any { !it.isFinite() }) return SpreadsheetPosition()
        return SpreadsheetPosition(numbers[0].coerceIn(1.0, 4.0), numbers[1], numbers[2])
    }

    fun write(position: SpreadsheetPosition) {
        preferences.edit().putString(key, "${position.zoom}|${position.row}|${position.column}").apply()
    }
}
