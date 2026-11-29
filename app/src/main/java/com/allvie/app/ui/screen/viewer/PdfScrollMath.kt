package com.allvie.app.ui.screen.viewer

import kotlin.math.ceil
import kotlin.math.roundToInt

internal fun pdfPageForProgress(progress: Float, pageCount: Int): Int {
    if (pageCount <= 1 || !progress.isFinite()) return 0
    return (progress.coerceIn(0f, 1f) * (pageCount - 1)).roundToInt()
}

internal fun pdfClampedPan(pan: Float, viewportWidth: Float, zoom: Float): Float {
    val limit = (viewportWidth * (zoom.coerceIn(1f, 4f) - 1f) / 2f).coerceAtLeast(0f)
    return pan.coerceIn(-limit, limit)
}

internal data class PdfZoomAnchor(val pageIndex: Int, val pageX: Float, val pageY: Float) {
    fun panX(centroidX: Float, zoom: Float, viewportWidth: Float): Float =
        pdfClampedPan(centroidX - pageX * zoom, viewportWidth, zoom)

    fun scrollOffset(centroidY: Float, zoom: Float): Int =
        (pageY * zoom - centroidY).roundToInt()
}

internal fun pdfZoomAnchor(
    pageIndex: Int,
    pageOffset: Int,
    centroidX: Float,
    centroidY: Float,
    zoom: Float,
    panX: Float
): PdfZoomAnchor? {
    if (!centroidX.isFinite() || !centroidY.isFinite() || !zoom.isFinite() || zoom <= 0f || !panX.isFinite()) return null
    return PdfZoomAnchor(pageIndex, (centroidX - panX) / zoom, (centroidY - pageOffset) / zoom)
}

internal fun pdfRenderWidth(viewportWidth: Float, zoom: Float): Int =
    (ceil(viewportWidth.coerceAtLeast(0f) * zoom.coerceIn(1f, 4f) / 160f).toInt() * 160).coerceIn(320, 1440)
