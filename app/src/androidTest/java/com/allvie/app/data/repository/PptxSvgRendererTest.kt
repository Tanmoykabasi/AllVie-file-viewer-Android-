package com.allvie.app.data.repository

import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PptxSvgRendererTest {
    @Test
    fun fitsViewBoxAndRendersTransformedPathWithInheritedStyle() {
        val svg = """
            <svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 20 20" overflow="hidden">
              <g color="#f00" style="fill:currentColor" transform="translate(4, 3) scale(2)">
                <path d="M0 0h4v4H0z"/>
              </g>
            </svg>
        """.trimIndent()
        val bitmap = checkNotNull(PptxSvgRenderer.render(svg.toByteArray(), 40, 20))
        try {
            assertEquals(Color.RED, bitmap.getPixel(16, 5))
            assertEquals(Color.TRANSPARENT, bitmap.getPixel(4, 5))
            assertEquals(Color.TRANSPARENT, bitmap.getPixel(13, 5))
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun supportsCompactArcFlagsAndEvenOddFill() {
        val svg = """
            <svg viewBox="0 0 20 20">
              <path fill-rule="evenodd" d="M1 1h18v18H1z M6 10a4 4 0 018 0a4 4 0 01-8 0z"/>
            </svg>
        """.trimIndent()
        val bitmap = checkNotNull(PptxSvgRenderer.render(svg.toByteArray(), 40, 40))
        try {
            assertEquals(Color.BLACK, bitmap.getPixel(6, 6))
            assertEquals(Color.TRANSPARENT, bitmap.getPixel(20, 20))
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun limitsOutputAndPreservesAspectRatio() {
        val svg = "<svg viewBox=\"0 0 2 1\"><rect width=\"2\" height=\"1\"/></svg>"
        val bitmap = checkNotNull(PptxSvgRenderer.render(svg.toByteArray(), 2_000_000, 1_000_000))
        try {
            assertEquals(2048, bitmap.width)
            assertEquals(1024, bitmap.height)
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun rejectsUnsupportedOrMalformedDocumentsInsteadOfDrawingPartially() {
        val svgStart = "<svg viewBox=\"0 0 20 20\"><rect width=\"4\" height=\"4\"/>"
        val unsupported = listOf(
            "<!DOCTYPE svg [<!ENTITY x 'bad'>]>$svgStart<title>&x;</title></svg>",
            "<?xml-stylesheet href='file:///tmp/example.css'?>$svgStart</svg>",
            "$svgStart<script>ignored</script></svg>",
            "$svgStart<image href='data:image/png;base64,AAAA'/></svg>",
            "$svgStart<use href='#local'/></svg>",
            "$svgStart<path onclick='ignored' d='M0 0H4'/></svg>",
            "$svgStart<path fill='url(#gradient)' d='M0 0H4'/></svg>",
            "$svgStart<path d='M0 0L4'/></svg>",
            "$svgStart<path d='M0 0A4 4 0 2 1 8 0'/></svg>",
            "$svgStart<path d='M0 0L1e99 4'/></svg>",
            "$svgStart<g transform='scale(1000)'><g transform='scale(1000)'/></g></svg>",
            "$svgStart${"<g>".repeat(40)}${"</g>".repeat(40)}</svg>",
            "$svgStart<path d='M0 0${"l1 1".repeat(8193)}'/></svg>",
            svgStart,
        )
        for (svg in unsupported) assertNull(svg.take(150), PptxSvgRenderer.render(svg.toByteArray(), 20, 20))
        assertNull(PptxSvgRenderer.render(ByteArray(PptxSvgRenderer.MAX_INPUT_BYTES + 1), 20, 20))
        assertNull(PptxSvgRenderer.render("$svgStart</svg>".toByteArray(), 0, 20))
    }
}
