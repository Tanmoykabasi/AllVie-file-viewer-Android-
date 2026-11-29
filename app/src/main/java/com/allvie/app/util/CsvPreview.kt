package com.allvie.app.util

/** Bounded CSV preview. Exceeding the preview budget is explicit, never silent truncation. */
object CsvPreview {
    fun parse(text: String): List<List<String>> {
        if (text.isEmpty()) return emptyList()
        val rows = mutableListOf<List<String>>()
        var row = mutableListOf<String>()
        val cell = StringBuilder()
        var quoted = false
        var closedQuote = false
        var index = if (text.startsWith('\uFEFF')) 1 else 0
        var endedOnRow = false
        fun addCell() {
            require(row.size < 128) { "CSV preview exceeds the 128-column limit." }
            row += cell.toString()
            cell.setLength(0)
            closedQuote = false
        }
        fun addRow() {
            addCell()
            require(rows.size < 240) { "CSV preview exceeds the 240-row limit." }
            rows += row
            row = mutableListOf()
        }
        while (index < text.length) {
            val character = text[index++]
            endedOnRow = false
            if (quoted) {
                if (character == '"') {
                    if (index < text.length && text[index] == '"') { cell.append('"'); index++ }
                    else { quoted = false; closedQuote = true }
                } else cell.append(character)
            } else when (character) {
                '"' -> {
                    require(cell.isEmpty() && !closedQuote) { "Invalid quote in CSV cell." }
                    quoted = true
                }
                ',' -> addCell()
                '\r', '\n' -> {
                    if (character == '\r' && index < text.length && text[index] == '\n') index++
                    addRow()
                    endedOnRow = true
                }
                else -> {
                    require(!closedQuote) { "Unexpected content after quoted CSV cell." }
                    cell.append(character)
                }
            }
            require(cell.length <= 65_536) { "CSV cell exceeds the 64 KiB preview limit." }
        }
        require(!quoted) { "CSV contains an unclosed quoted cell." }
        if (!endedOnRow) addRow()
        return rows
    }
}
