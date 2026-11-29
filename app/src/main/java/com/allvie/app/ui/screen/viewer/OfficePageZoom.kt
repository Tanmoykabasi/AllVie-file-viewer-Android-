package com.allvie.app.ui.screen.viewer

internal data class OfficePageZoom(
    val zoom: Float = 1f,
    val panX: Float = 0f,
    val panY: Float = 0f
) {
    fun transform(zoomChange: Float, dx: Float, dy: Float, width: Int, height: Int): OfficePageZoom {
        if (!zoomChange.isFinite() || !dx.isFinite() || !dy.isFinite()) return this
        val target = (zoom * zoomChange).coerceIn(1f, 5f)
        if (target <= 1.01f) return OfficePageZoom()
        return OfficePageZoom(target, panX + dx, panY + dy).clamp(width, height)
    }

    fun clamp(width: Int, height: Int): OfficePageZoom {
        val maxX = width.coerceAtLeast(0) * (zoom - 1f) / 2f
        val maxY = height.coerceAtLeast(0) * (zoom - 1f) / 2f
        return copy(panX = panX.coerceIn(-maxX, maxX), panY = panY.coerceIn(-maxY, maxY))
    }
}
