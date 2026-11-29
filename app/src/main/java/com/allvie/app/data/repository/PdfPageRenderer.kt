package com.allvie.app.data.repository

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.LruCache
import java.io.Closeable
import java.io.File
import java.io.IOException
import kotlin.math.roundToInt

data class PdfPageSize(val width: Int, val height: Int)

class PdfPageRenderer private constructor(
    private val descriptor: ParcelFileDescriptor,
    private val renderer: PdfRenderer,
    val pageSizes: List<PdfPageSize>
) : Closeable {
    private var closed = false
    val pageCount: Int = pageSizes.size
    internal val cacheMaxBytes = minOf(24 * 1024 * 1024L, Runtime.getRuntime().maxMemory() / 8).toInt().coerceAtLeast(1024 * 1024)
    private val bitmapCache = object : LruCache<String, Bitmap>(cacheMaxBytes) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }
    internal val cacheByteCount: Int get() = bitmapCache.size()

    @Synchronized
    fun renderPage(index: Int, targetWidth: Int): Bitmap {
        check(!closed) { "PDF renderer is closed." }
        require(index in 0 until pageCount) { "PDF page is unavailable." }
        val width = targetWidth.coerceIn(320, 1440)
        val key = "$index:$width"
        bitmapCache.get(key)?.takeUnless { it.isRecycled }?.let { return it }
        return renderer.openPage(index).use { page ->
            val height = (width.toDouble() * page.height / page.width).roundToInt().coerceAtLeast(1)
            if (height > 8192 || width.toLong() * height > 8_000_000L) {
                throw IOException("This PDF page is too large to render safely.")
            }
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            try {
                bitmap.eraseColor(Color.WHITE)
                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                if (bitmap.byteCount <= cacheMaxBytes) bitmapCache.put(key, bitmap)
                bitmap
            } catch (failure: Throwable) {
                bitmap.recycle()
                throw failure
            }
        }
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        // Cached images can still be displayed by Compose after eviction or close.
        bitmapCache.evictAll()
        try {
            renderer.close()
        } finally {
            descriptor.close()
        }
    }

    companion object {
        fun open(context: Context, uri: Uri, checkCancellation: () -> Unit = {}): PdfPageRenderer {
            val descriptor = when (uri.scheme) {
                "file" -> ParcelFileDescriptor.open(File(uri.path.orEmpty()), ParcelFileDescriptor.MODE_READ_ONLY)
                "content" -> context.contentResolver.openFileDescriptor(uri, "r")
                    ?: throw IOException("Unable to read this PDF.")
                else -> throw IOException("Unsupported PDF file location.")
            }
            var opened: PdfRenderer? = null
            try {
                val renderer = PdfRenderer(descriptor)
                opened = renderer
                if (renderer.pageCount < 1) throw IOException("This PDF contains no pages.")
                val sizes = List(renderer.pageCount) { index ->
                    checkCancellation()
                    renderer.openPage(index).use { PdfPageSize(it.width, it.height) }
                }
                return PdfPageRenderer(descriptor, renderer, sizes)
            } catch (failure: Throwable) {
                runCatching { opened?.close() }
                descriptor.close()
                throw failure
            }
        }
    }
}
