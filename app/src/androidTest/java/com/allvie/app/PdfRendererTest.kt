package com.allvie.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.allvie.app.data.repository.PdfPageRenderer
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PdfRendererTest {
    @Test
    fun twoPageDocumentRendersAndReleasedRendererDoesNotRecycleUiBitmap() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        check(context.packageName.endsWith(".qa"))
        val file = File(context.cacheDir, "pdf-renderer-regression.pdf")
        val document = PdfDocument()
        try {
            repeat(2) { index ->
                val page = document.startPage(PdfDocument.PageInfo.Builder(320, 440, index + 1).create())
                page.canvas.drawColor(Color.WHITE)
                page.canvas.drawRect(20f, 20f, 140f, 140f, Paint().apply { color = Color.BLACK })
                page.canvas.drawText("QA PDF page ${index + 1}", 20f, 180f, Paint().apply { color = Color.BLACK; textSize = 18f })
                document.finishPage(page)
            }
            file.outputStream().use(document::writeTo)
        } finally {
            document.close()
        }
        val renderer = PdfPageRenderer.open(context, Uri.fromFile(file))
        assertEquals(2, renderer.pageCount)
        val bitmap = renderer.renderPage(0, 640)
        assertSame("Revisiting a page must reuse its live cached bitmap", bitmap, renderer.renderPage(0, 640))
        assertEquals(640, bitmap.width)
        assertEquals(Color.BLACK, bitmap.getPixel(60, 60))
        val secondPage = renderer.renderPage(1, 640)
        assertEquals(640, secondPage.width)
        assertEquals(Color.BLACK, secondPage.getPixel(60, 60))
        renderer.close()
        assertFalse(bitmap.isRecycled)
        assertFalse(secondPage.isRecycled)
        bitmap.recycle()
        secondPage.recycle()
        assertTrue(file.delete())
    }
}
