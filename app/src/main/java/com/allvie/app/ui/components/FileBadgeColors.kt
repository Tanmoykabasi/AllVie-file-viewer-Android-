package com.allvie.app.ui.components

internal object FileBadgeColors {
    fun colorArgb(badgeType: String, darkTheme: Boolean): Long = when (badgeType) {
        "PDF" -> if (darkTheme) 0xFFF87171L else 0xFFD32F2FL
        "PPT" -> if (darkTheme) 0xFFFB923CL else 0xFFEF6C00L
        "DOC" -> if (darkTheme) 0xFF60A5FAL else 0xFF1565C0L
        "XLS", "CSV" -> if (darkTheme) 0xFF4ADE80L else 0xFF2E7D32L
        else -> if (darkTheme) 0xFF9CA3AFL else 0xFF616161L
    }
}
