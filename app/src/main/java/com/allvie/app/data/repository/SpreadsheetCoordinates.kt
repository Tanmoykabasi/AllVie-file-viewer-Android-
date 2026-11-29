package com.allvie.app.data.repository

import java.util.Locale
import java.util.SortedMap

internal data class CellReference(val row: Int, val column: Int)

internal object SpreadsheetCoordinates {
    const val MAX_ROWS = 1_048_576
    const val MAX_COLUMNS = 16_384
    private val referencePattern = Regex("[A-Za-z]{1,3}[1-9][0-9]{0,6}")

    fun columnIndex(reference: String): Int = reference(reference).column

    fun reference(reference: String): CellReference {
        require(referencePattern.matches(reference)) { "Invalid XLSX cell reference: $reference" }
        val letters = reference.takeWhile { it in 'A'..'Z' || it in 'a'..'z' }
        var column = 0
        letters.uppercase(Locale.ROOT).forEach { char ->
            column = column * 26 + (char - 'A' + 1)
            require(column <= MAX_COLUMNS) { "XLSX column is outside A..XFD." }
        }
        val row = reference.substring(letters.length).toInt()
        require(row in 1..MAX_ROWS) { "XLSX row is outside 1..$MAX_ROWS." }
        return CellReference(row, column - 1)
    }

    fun serializeRow(cells: SortedMap<Int, String>, maxBytes: Int): String? {
        require(maxBytes >= 0)
        if (cells.isEmpty()) return ""
        require(cells.firstKey() >= 0 && cells.lastKey() < MAX_COLUMNS) { "Invalid XLSX column." }
        val normalized = cells.mapValues { (_, value) -> value.replace('\t', ' ').replace('\r', ' ').replace('\n', ' ') }
        var bytes = cells.lastKey().toLong()
        for (value in normalized.values) {
            bytes += value.toByteArray(Charsets.UTF_8).size
            if (bytes > maxBytes) return null
        }
        if (bytes > maxBytes) return null
        return buildString(bytes.toInt()) {
            for (column in 0..cells.lastKey()) {
                if (column > 0) append('\t')
                append(normalized[column].orEmpty())
            }
        }
    }
}
