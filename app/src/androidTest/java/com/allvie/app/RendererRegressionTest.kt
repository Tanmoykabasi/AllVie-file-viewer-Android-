package com.allvie.app

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.text.StaticLayout
import android.util.LruCache
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.allvie.app.data.repository.DocxRenderer
import com.allvie.app.data.repository.LegacySlideElement
import com.allvie.app.data.repository.readLegacySlideStaticLayout
import com.allvie.app.data.repository.slideImageSampleSize
import com.allvie.app.data.repository.PoiSlideBitmapRenderer
import com.allvie.app.util.OfficeZipLimits
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.ByteArrayOutputStream
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.apache.poi.hslf.usermodel.HSLFSlideShowImpl
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RendererRegressionTest {
    private lateinit var context: Context
    private lateinit var fixtureDir: File

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        assertEquals("Renderer tests must only run in the QA package", "com.allvie.app.qa", context.packageName)
        fixtureDir = File(context.cacheDir, "renderer-fixtures-${System.nanoTime()}").apply {
            assertTrue(mkdirs())
        }
    }

    @After
    fun tearDown() {
        if (::fixtureDir.isInitialized) fixtureDir.deleteRecursively()
    }

    @Test
    fun docxCacheClearKeepsConsumerBitmapAlive() {
        val renderer = DocxRenderer(context)
        assertClearKeepsBitmapAlive(renderer) { renderer.clear() }
    }

    @Test
    fun slideCacheClearKeepsConsumerBitmapAlive() {
        val renderer = PoiSlideBitmapRenderer(context)
        assertClearKeepsBitmapAlive(renderer) { renderer.clear() }
    }

    @Test
    fun docxCacheEvictionKeepsConsumerBitmapAlive() {
        assertEvictionKeepsBitmapAlive(DocxRenderer(context))
    }

    @Test
    fun slideCacheEvictionKeepsConsumerBitmapAlive() {
        assertEvictionKeepsBitmapAlive(PoiSlideBitmapRenderer(context))
    }

    @Test
    fun actualDocxTextTableAndImageRenderAndSurvivePreloadAndClear() = runBlocking {
        val file = writeDocx("smoke.docx", """
            <w:p><w:r><w:t>Benign native DOCX fixture</w:t></w:r></w:p>
            <w:tbl><w:tr><w:tc><w:p><w:r><w:t>Table cell</w:t></w:r></w:p></w:tc></w:tr></w:tbl>
            <w:p><w:r><w:drawing><wp:inline>
              <wp:extent cx="914400" cy="914400"/><wp:docPr id="1" name="Test square"/>
              <a:graphic><a:graphicData uri="http://schemas.openxmlformats.org/drawingml/2006/picture">
                <pic:pic><pic:nvPicPr><pic:cNvPr id="1" name="square.png"/><pic:cNvPicPr/></pic:nvPicPr>
                  <pic:blipFill><a:blip r:embed="rIdImage"/><a:stretch><a:fillRect/></a:stretch></pic:blipFill>
                  <pic:spPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="914400" cy="914400"/></a:xfrm>
                    <a:prstGeom prst="rect"><a:avLst/></a:prstGeom></pic:spPr>
                </pic:pic>
              </a:graphicData></a:graphic>
            </wp:inline></w:drawing></w:r></w:p>
        """.trimIndent(), withImage = true)
        val renderer = DocxRenderer(context)
        val uri = Uri.fromFile(file).toString()
        val count = renderer.readPageCount(uri, file.name, DOCX_MIME, PAGE_WIDTH, PAGE_HEIGHT)
        assertTrue(count > 0)
        val retained = mutableListOf<Bitmap>()
        try {
            for (page in 0 until count) {
                val bitmap = renderer.renderPageBitmap(uri, file.name, DOCX_MIME, page, PAGE_WIDTH, PAGE_HEIGHT, false)
                assertNotNull("Valid DOCX page must render instead of being swallowed", bitmap)
                retained += requireNotNull(bitmap)
            }
            assertTrue("Embedded fixture image must be drawn", retained.any { containsColor(it, Color.RED) })
            renderer.preloadAround(uri, file.name, DOCX_MIME, 0, count, PAGE_WIDTH, PAGE_HEIGHT, false)
            renderer.clear()
            retained.forEach { assertFalse("Displayed DOCX bitmap was recycled", it.isRecycled) }
        } finally {
            renderer.clear()
            retained.forEach { if (!it.isRecycled) it.recycle() }
        }
    }

    @Test
    fun docxDefaultRenderInNightModePreservesOriginalColorsAcrossMemoryAndDiskCache() = runBlocking {
        assertDefaultDocxColorsSurviveCaches(preload = false)
    }

    @Test
    fun docxDefaultPreloadInNightModePreservesOriginalColorsAcrossMemoryAndDiskCache() = runBlocking {
        assertDefaultDocxColorsSurviveCaches(preload = true)
    }

    @Test
    fun actualPptxSlidesRenderTheirBackgroundsAndSurviveCountPreloadAndClear() = runBlocking {
        val file = writePptx()
        val renderer = PoiSlideBitmapRenderer(context)
        val uri = Uri.fromFile(file).toString()
        assertEquals(3, renderer.readSlideCount(uri, file.name, PPTX_MIME))
        val retained = mutableListOf<Bitmap>()
        try {
            listOf(Color.RED, Color.GREEN, Color.BLUE).forEachIndexed { index, color ->
                val bitmap = renderer.renderSlideBitmap(uri, file.name, PPTX_MIME, index, 640, 360)
                assertNotNull(bitmap)
                retained += requireNotNull(bitmap)
                assertEquals("Real slide background, not an unsupported placeholder", color, bitmap.getPixel(2, 2))
            }
            renderer.preloadAround(uri, file.name, PPTX_MIME, 1, 3, 640, 360)
            assertEquals(3, renderer.readSlideCount(uri, file.name, PPTX_MIME))
            renderer.clear()
            retained.forEach { assertFalse("Displayed slide bitmap was recycled", it.isRecycled) }
        } finally {
            renderer.clear()
            retained.forEach { if (!it.isRecycled) it.recycle() }
        }
    }

    @Test
    fun pptxUsesRelationshipOrderAndIgnoresUnlistedSlideParts() = runBlocking {
        val file = writePptx(listOf(3, 1))
        val renderer = PoiSlideBitmapRenderer(context)
        val uri = Uri.fromFile(file).toString()
        try {
            assertEquals(2, renderer.readSlideCount(uri, file.name, PPTX_MIME))
            listOf(Color.BLUE, Color.RED).forEachIndexed { index, color ->
                val bitmap = requireNotNull(renderer.renderSlideBitmap(uri, file.name, PPTX_MIME, index, 640, 360))
                assertEquals(color, bitmap.getPixel(2, 2))
            }
        } finally {
            renderer.clear()
        }
    }

    @Test
    fun pptxKeepsMissingChartValuesInTheirOwnCategories() = runBlocking {
        val chart = """<c:chartSpace xmlns:c="http://schemas.openxmlformats.org/drawingml/2006/chart"><c:chart><c:plotArea>
            <c:barChart><c:barDir val="col"/><c:grouping val="clustered"/><c:ser>
            <c:cat><c:strLit><c:ptCount val="3"/><c:pt idx="0"><c:v>A</c:v></c:pt><c:pt idx="1"><c:v>B</c:v></c:pt><c:pt idx="2"><c:v>C</c:v></c:pt></c:strLit></c:cat>
            <c:val><c:numLit><c:ptCount val="3"/><c:pt idx="0"><c:v>5</c:v></c:pt><c:pt idx="2"><c:v>5</c:v></c:pt></c:numLit></c:val>
            </c:ser></c:barChart></c:plotArea></c:chart></c:chartSpace>""".trimIndent()
        val frame = """<p:graphicFrame><p:xfrm>${slideTransform(80, 40, 480, 270)}</p:xfrm>
            <a:graphic><a:graphicData uri="http://schemas.openxmlformats.org/drawingml/2006/chart"><c:chart xmlns:c="http://schemas.openxmlformats.org/drawingml/2006/chart" r:id="chart"/></a:graphicData></a:graphic></p:graphicFrame>"""
        val parts = mapOf("ppt/charts/chart1.xml" to chart.toByteArray())
        val rels = """<Relationship Id="chart" Type="$OFFICE_REL/chart" Target="../charts/chart1.xml"/>"""
        val image = renderVisualFixture(frame, parts, rels)
        val accent = Color.rgb(68, 114, 196)
        assertEquals(accent, image.getPixel(164, 150))
        assertEquals("A missing point must leave an empty bar slot", Color.WHITE, image.getPixel(318, 150))
        assertEquals("The third value belongs to the third category", accent, image.getPixel(505, 150))
    }

    @Test
    fun pptxScatterUsesSavedNumericXPositionsAndSeriesColor() = runBlocking {
        val image = renderChartFixture("""<c:scatterChart><c:scatterStyle val="marker"/><c:ser>
            <c:spPr><a:solidFill><a:srgbClr val="8020C0"/></a:solidFill></c:spPr>
            <c:xVal>${chartPoints(10, 90)}</c:xVal><c:yVal>${chartPoints(20, 20)}</c:yVal>
            </c:ser></c:scatterChart>
            <c:valAx><c:scaling><c:min val="0"/><c:max val="100"/></c:scaling><c:axPos val="b"/></c:valAx>
            <c:valAx><c:scaling><c:min val="0"/><c:max val="100"/></c:scaling><c:axPos val="l"/></c:valAx>""")
        val purple = Color.rgb(128, 32, 192)
        assertEquals(purple, image.getPixel(151, 241))
        assertEquals(purple, image.getPixel(504, 241))
        assertNotEquals("Scatter points must not be joined by a line", purple, image.getPixel(327, 241))
    }

    @Test
    fun pptxFilledAreaPaintsBelowItsSeries() = runBlocking {
        val image = renderChartFixture("""<c:areaChart><c:grouping val="standard"/><c:ser>
            <c:val>${chartPoints(4, 5, 4)}</c:val></c:ser></c:areaChart>""")
        assertNotEquals("The area under the series must be filled", Color.WHITE, image.getPixel(320, 151))
        assertNotEquals("The fill covers more than one narrow line", Color.WHITE, image.getPixel(320, 168))
    }

    @Test
    fun pptxLegendUsesTheAuthoredSeriesColor() = runBlocking {
        val image = renderChartFixture("""<c:barChart><c:barDir val="col"/><c:ser>
            <c:tx><c:v>Revenue</c:v></c:tx><c:spPr><a:solidFill><a:srgbClr val="8020C0"/></a:solidFill></c:spPr>
            <c:val>${chartPoints(2, 4)}</c:val></c:ser></c:barChart>""", legend = true)
        assertEquals(Color.rgb(128, 32, 192), image.getPixel(89, 302))
    }

    @Test
    fun pptxVariesBarColorsAndHonorsIndexedOverrides() = runBlocking {
        val image = renderChartFixture("""<c:barChart><c:barDir val="col"/><c:varyColors val="1"/><c:ser>
            <c:dPt><c:idx val="2"/><c:spPr><a:solidFill><a:srgbClr val="00B050"/></a:solidFill></c:spPr></c:dPt>
            <c:val>${chartPoints(5, 5, 5)}</c:val></c:ser></c:barChart>""")
        assertEquals(Color.rgb(68, 114, 196), image.getPixel(164, 150))
        assertEquals(Color.rgb(237, 125, 49), image.getPixel(318, 150))
        assertEquals(Color.rgb(0, 176, 80), image.getPixel(505, 150))
    }

    @Test
    fun pptxPieUsesTheSameAuthoredColorsInSlicesAndLegend() = runBlocking {
        val image = renderChartFixture("""<c:pieChart><c:varyColors val="1"/><c:ser>
            <c:dPt><c:idx val="0"/><c:spPr><a:solidFill><a:srgbClr val="CC0088"/></a:solidFill></c:spPr></c:dPt>
            <c:dPt><c:idx val="1"/><c:spPr><a:solidFill><a:srgbClr val="00B050"/></a:solidFill></c:spPr></c:dPt>
            <c:cat><c:strLit><c:pt idx="0"><c:v>First</c:v></c:pt><c:pt idx="1"><c:v>Second</c:v></c:pt></c:strLit></c:cat>
            <c:val>${chartPoints(5, 5)}</c:val></c:ser></c:pieChart>""", legend = true)
        val magenta = Color.rgb(204, 0, 136)
        assertEquals(magenta, image.getPixel(374, 160))
        assertEquals(Color.rgb(0, 176, 80), image.getPixel(274, 160))
        assertEquals(magenta, image.getPixel(89, 302))
    }

    @Test
    fun pptxLineUsesTheAuthoredStrokeNotTheSeriesFill() = runBlocking {
        val image = renderChartFixture("""<c:lineChart><c:ser>
            <c:spPr><a:noFill/><a:ln><a:solidFill><a:srgbClr val="A020C0"/></a:solidFill></a:ln></c:spPr>
            <c:val>${chartPoints(5, 5)}</c:val></c:ser></c:lineChart>
            <c:valAx><c:scaling><c:min val="0"/><c:max val="10"/></c:scaling><c:axPos val="l"/></c:valAx>""")
        assertTrue("The series stroke should use the authored purple", (169..172).any { y ->
            image.getPixel(327, y).let { Color.red(it) > 130 && Color.green(it) < 100 && Color.blue(it) > 130 }
        })
    }

    @Test
    fun pptxUsesSavedSeriesIndexForDefaultColorWithoutReorderingTheStack() = runBlocking {
        val image = renderChartFixture("""<c:barChart><c:barDir val="col"/><c:grouping val="stacked"/>
            <c:ser><c:idx val="2"/><c:order val="0"/><c:spPr><a:solidFill><a:srgbClr val="888888"/></a:solidFill></c:spPr>
            <c:val>${chartPoints(5, 5)}</c:val></c:ser>
            <c:ser><c:idx val="0"/><c:order val="1"/><c:val>${chartPoints(5, 5)}</c:val></c:ser></c:barChart>""")
        assertEquals("Explicit bottom-series fill must be preserved", Color.rgb(136, 136, 136), image.getPixel(170, 210))
        assertEquals("Unstyled series idx=0 uses accent1 even when plotted second", Color.rgb(68, 114, 196), image.getPixel(170, 110))
    }

    private fun chartPoints(vararg points: Int): String = points.mapIndexed { index, value ->
        """<c:pt idx="$index"><c:v>$value</c:v></c:pt>"""
    }.joinToString("", prefix = """<c:numLit><c:ptCount val="${points.size}"/>""", postfix = "</c:numLit>")

    private suspend fun renderChartFixture(plot: String, legend: Boolean = false): Bitmap {
        val chartNamespace = "http://schemas.openxmlformats.org/drawingml/2006/chart"
        val frame = """<p:graphicFrame><p:xfrm>${slideTransform(80, 40, 480, 270)}</p:xfrm>
            <a:graphic><a:graphicData uri="$chartNamespace"><c:chart xmlns:c="$chartNamespace" r:id="chart"/></a:graphicData></a:graphic></p:graphicFrame>"""
        val legendXml = if (legend) """<c:legend><c:legendPos val="b"/></c:legend>""" else ""
        val xml = """<c:chartSpace xmlns:c="$chartNamespace" xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main"><c:chart><c:plotArea>$plot</c:plotArea>$legendXml</c:chart></c:chartSpace>"""
        return renderVisualFixture(frame, mapOf("ppt/charts/chart1.xml" to xml.toByteArray()),
            """<Relationship Id="chart" Type="$OFFICE_REL/chart" Target="../charts/chart1.xml"/>""")
    }

    @Test
    fun pptxRotatesGroupChildrenBeforeApplyingUnequalAxisScales() = runBlocking {
        val group = """<p:grpSp><p:grpSpPr><a:xfrm>${slideTransform(100, 100, 320, 160)}
                <a:chOff x="0" y="0"/><a:chExt cx="2286000" cy="2286000"/></a:xfrm></p:grpSpPr>
            <p:sp><p:spPr><a:xfrm rot="5400000">${slideTransform(40, 40, 80, 20)}</a:xfrm>
            <a:prstGeom prst="rect"/><a:solidFill><a:srgbClr val="FF0000"/></a:solidFill><a:ln><a:noFill/></a:ln></p:spPr></p:sp></p:grpSp>"""
        val image = renderVisualFixture(group)
        assertEquals(Color.RED, image.getPixel(243, 150))
        assertEquals(Color.WHITE, image.getPixel(260, 95))
    }

    @Test
    fun pptxPrefersAnOfficeSvgAndKeepsItsRasterFallback() = runBlocking {
        val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        val png = try {
            bitmap.eraseColor(Color.RED)
            ByteArrayOutputStream().also { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }.toByteArray()
        } finally { bitmap.recycle() }
        fun picture(x: Int, id: String) = """<p:pic><p:blipFill><a:blip r:embed="fallback"><a:extLst>
            <a:ext uri="{96DAC541-7B7A-43D3-8B79-37D633B846F1}"><asvg:svgBlip xmlns:asvg="http://schemas.microsoft.com/office/drawing/2016/SVG/main" r:embed="$id"/></a:ext>
            </a:extLst></a:blip></p:blipFill><p:spPr><a:xfrm>${slideTransform(x, 80, 100, 100)}</a:xfrm></p:spPr></p:pic>"""
        val svg = """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 16 16"><rect width="16" height="16" fill="#00ff00"/></svg>"""
        val rejected = """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 16 16"><text x="0" y="10">Not supported</text></svg>"""
        val rels = listOf("fallback" to "fallback.png", "vector" to "icon.svg", "unsupported" to "unsupported.svg").joinToString("") { (id, file) ->
            """<Relationship Id="$id" Type="$OFFICE_REL/image" Target="../media/$file"/>"""
        }
        val image = renderVisualFixture(picture(80, "vector") + picture(240, "unsupported"), mapOf(
            "ppt/media/fallback.png" to png, "ppt/media/icon.svg" to svg.toByteArray(),
            "ppt/media/unsupported.svg" to rejected.toByteArray()), rels)
        assertEquals(Color.GREEN, image.getPixel(130, 130))
        assertEquals(Color.RED, image.getPixel(290, 130))
    }

    @Test
    fun legacyPptRendersSavedWmfAndEmfBarPreviews() = runBlocking {
        val file = File(fixtureDir, "legacy-metafile-preview.ppt")
        InstrumentationRegistry.getInstrumentation().context.assets.open(file.name).use { input ->
            file.outputStream().use { output -> input.copyTo(output) }
        }
        val renderer = PoiSlideBitmapRenderer(context)
        try {
            val uri = Uri.fromFile(file).toString()
            val image = requireNotNull(renderer.renderSlideBitmap(uri, file.name, "application/vnd.ms-powerpoint", 0, 640, 360))
            assertEquals("WMF left bar", Color.RED, image.getPixel(115, 155))
            assertEquals("WMF right bar", Color.BLUE, image.getPixel(185, 195))
            assertEquals("EMF left bar", Color.RED, image.getPixel(382, 155))
            assertEquals("EMF right bar", Color.BLUE, image.getPixel(452, 195))
        } finally { renderer.clear() }
    }

    @Test
    fun legacyPptRetainsGroupedImageTransformAndTableAlignment() = runBlocking {
        val file = File(fixtureDir, "legacy-ppt-review.ppt")
        InstrumentationRegistry.getInstrumentation().context.assets.open(file.name).use { input ->
            file.outputStream().use { output -> input.copyTo(output) }
        }
        val uri = Uri.fromFile(file).toString()
        val mime = "application/vnd.ms-powerpoint"
        val renderer = PoiSlideBitmapRenderer(context)
        try {
            assertEquals(2, renderer.readSlideCount(uri, file.name, mime))
            val first = requireNotNull(renderer.renderSlideBitmap(uri, file.name, mime, 0, 640, 360))
            assertEquals(360, first.height)
            assertEquals(Color.BLUE, first.getPixel(320, 175))
            assertEquals(Color.RED, first.getPixel(320, 230))
            val table = requireNotNull(renderer.renderSlideBitmap(uri, file.name, mime, 1, 640, 360))
            fun firstInk(left: Int, right: Int): Int = (left until right).firstOrNull { x ->
                (117..167).any { y -> table.getPixel(x, y) == Color.BLACK }
            }?.minus(left) ?: -1
            val left = firstInk(55, 224)
            val middle = firstInk(233, 402)
            val right = firstInk(411, 580)
            assertTrue("Expected distinct text alignments: $left, $middle, $right",
                left >= 0 && middle > left + 20 && right > middle + 20)
        } finally { renderer.clear() }
    }

    @Test
    fun legacyPictureBudgetSkipsThePictureWithoutLosingLaterSlides() {
        InstrumentationRegistry.getInstrumentation().context.assets.open("legacy-ppt-review.ppt").use { input ->
            HSLFSlideShowImpl(input).use { show ->
                assertTrue(requireNotNull(readLegacySlideStaticLayout(show, 0, 1_024, 8))
                    .elements.any { it is LegacySlideElement.Picture })
                assertFalse(requireNotNull(readLegacySlideStaticLayout(show, 0, 1, 8))
                    .elements.any { it is LegacySlideElement.Picture })
                assertTrue(requireNotNull(readLegacySlideStaticLayout(show, 1, 1, 8))
                    .elements.any { it is LegacySlideElement.Table })
            }
        }
    }

    @Test
    fun pictureSamplingCapsDecodeEvenWhenThePictureExtendsPastTheSlide() {
        assertEquals(1, slideImageSampleSize(640, 360, 640, 360))
        assertEquals(16, slideImageSampleSize(20_000, 20_000, Int.MAX_VALUE, Int.MAX_VALUE))
    }

    @Test
    fun pptxResolvesMixedThemeFontRunsAndOfficeFontFallbacks() = runBlocking {
        val theme = """<a:theme xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main"><a:themeElements>
            <a:fontScheme name="Fixture"><a:majorFont><a:latin typeface="Times New Roman"/></a:majorFont>
            <a:minorFont><a:latin typeface="Courier New"/></a:minorFont></a:fontScheme></a:themeElements></a:theme>"""
        fun shape(major: String, minor: String) = """<p:sp><p:nvSpPr><p:cNvPr id="2" name="Font fixture"/><p:cNvSpPr/><p:nvPr/></p:nvSpPr>
            <p:spPr><a:xfrm>${slideTransform(60, 75, 520, 180)}</a:xfrm><a:prstGeom prst="rect"/></p:spPr>
            <p:txBody><a:bodyPr/><a:lstStyle/><a:p><a:r><a:rPr sz="4400" b="1"><a:latin typeface="$major"/></a:rPr><a:t>Font </a:t></a:r>
            <a:r><a:rPr sz="4400" i="1"><a:latin typeface="$minor"/></a:rPr><a:t>sample 123</a:t></a:r></a:p></p:txBody></p:sp>"""
        val themed = renderVisualFixture(shape("+mj-lt", "+mn-lt"), mapOf("ppt/theme/theme1.xml" to theme.toByteArray()), filename = "theme-font.pptx")
        val direct = renderVisualFixture(shape("serif", "monospace"), filename = "direct-font.pptx")
        val sans = renderVisualFixture(shape("sans-serif", "sans-serif"), filename = "sans-font.pptx")
        try {
            assertFalse("The fixture should distinguish serif/monospace from sans-serif", direct.sameAs(sans))
            assertTrue("Theme tokens should produce the same glyphs as their Android fallback families", themed.sameAs(direct))
        } finally { themed.recycle(); direct.recycle(); sans.recycle() }
    }

    private fun slideTransform(x: Int, y: Int, width: Int, height: Int) =
        """<a:off x="${x * 14288L}" y="${y * 14288L}"/><a:ext cx="${width * 14288L}" cy="${height * 14288L}"/>"""

    private suspend fun renderVisualFixture(
        body: String,
        extraParts: Map<String, ByteArray> = emptyMap(),
        relationships: String = "",
        filename: String = "visual-regression.pptx"
    ): Bitmap {
        val parts = linkedMapOf(
            "[Content_Types].xml" to """<Types xmlns="$CONTENT_TYPES"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Default Extension="png" ContentType="image/png"/><Default Extension="svg" ContentType="image/svg+xml"/><Override PartName="/ppt/presentation.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.presentation.main+xml"/><Override PartName="/ppt/slides/slide1.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.slide+xml"/></Types>""".toByteArray(),
            "_rels/.rels" to """<Relationships xmlns="$RELATIONSHIPS"><Relationship Id="doc" Type="$OFFICE_REL/officeDocument" Target="ppt/presentation.xml"/></Relationships>""".toByteArray(),
            "ppt/presentation.xml" to """<p:presentation xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main" xmlns:r="$OFFICE_REL"><p:sldIdLst><p:sldId id="256" r:id="slide"/></p:sldIdLst><p:sldSz cx="9144000" cy="5143500"/></p:presentation>""".toByteArray(),
            "ppt/_rels/presentation.xml.rels" to """<Relationships xmlns="$RELATIONSHIPS"><Relationship Id="slide" Type="$OFFICE_REL/slide" Target="slides/slide1.xml"/></Relationships>""".toByteArray(),
            "ppt/slides/slide1.xml" to """<p:sld xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main" xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" xmlns:r="$OFFICE_REL"><p:cSld><p:spTree>$body</p:spTree></p:cSld></p:sld>""".toByteArray(),
            "ppt/slides/_rels/slide1.xml.rels" to """<Relationships xmlns="$RELATIONSHIPS">$relationships</Relationships>""".toByteArray()
        )
        val file = writeZip(filename, parts + extraParts)
        val renderer = PoiSlideBitmapRenderer(context)
        return try {
            requireNotNull(renderer.renderSlideBitmap(Uri.fromFile(file).toString(), file.name, PPTX_MIME, 0, 640, 360))
        } finally { renderer.clear() }
    }

    @Test
    fun tallDocxCellsContinueOnWholeLinesWithNoMissingOrRepeatedContent() = runBlocking {
        val firstLines = (1..120).map { "Left-${it.toString().padStart(3, '0')}" }
        val secondLines = (1..17).map { "Right-${it.toString().padStart(3, '0')}" }
        fun cell(lines: List<String>, fontHalfPoints: Int): String {
            val runs = lines.joinToString("<w:br/>") { "<w:t>$it</w:t>" }
            return "<w:tc><w:p><w:r><w:rPr><w:sz w:val=\"$fontHalfPoints\"/></w:rPr>$runs</w:r></w:p></w:tc>"
        }
        val file = writeDocx("tall-cell.docx", """
            <w:p><w:r><w:t>Before table</w:t></w:r></w:p>
            <w:tbl><w:tr>${cell(firstLines, 24)}${cell(secondLines, 40)}</w:tr></w:tbl>
            <w:p><w:r><w:t>After table</w:t></w:r></w:p>
        """.trimIndent())
        val renderer = DocxRenderer(context)
        val uri = Uri.fromFile(file)
        val parsed = invokePrivate(renderer, "parseDocx", uri)!!
        @Suppress("UNCHECKED_CAST")
        val pages = invokePrivate(renderer, "paginate", parsed, PAGE_WIDTH, PAGE_HEIGHT) as List<Any>
        assertTrue("Tall table must continue across pages, not clamp and clip the row", pages.size > 1)
        val collected = listOf(StringBuilder(), StringBuilder())
        val scale = PAGE_WIDTH / 1440f
        val padding = 10f * scale
        val bottom = PAGE_HEIGHT - 78f * scale
        var fragments = 0
        var sawAfterTable = false
        for (page in pages) {
            @Suppress("UNCHECKED_CAST")
            val items = field(page, "items") as List<Any>
            for (item in items) {
                if (item.javaClass.simpleName == "Text" && field(item, "text").toString().contains("After table")) {
                    sawAfterTable = true
                }
                if (item.javaClass.simpleName != "TableRow") continue
                fragments++
                val rowHeight = field(item, "rowHeight") as Float
                val y = field(item, "y") as Float
                assertTrue("Continuation row must remain inside page content", y + rowHeight <= bottom + 0.1f)
                @Suppress("UNCHECKED_CAST")
                val cells = field(item, "cells") as List<Any>
                cells.forEachIndexed { index, cell ->
                    val text = field(cell, "text") as CharSequence
                    val width = field(cell, "layoutWidth") as Int
                    val alignmentClass = Class.forName("com.allvie.app.data.repository.DocxTextAlignMode")
                    val alignment = alignmentClass.enumConstants.first { (it as Enum<*>).name == "START" }
                    val layout = invokePrivate(renderer, "buildStaticLayout", text, alignment, width) as StaticLayout
                    // The baseline has no ranges and displays the full cell in one clipped row.
                    val startLine = optionalIntField(cell, "startLine") ?: 0
                    val endLine = optionalIntField(cell, "endLine") ?: layout.lineCount
                    assertTrue(startLine in 0..layout.lineCount && endLine in startLine..layout.lineCount)
                    if (startLine < endLine) {
                        val height = layout.getLineBottom(endLine - 1) - layout.getLineTop(startLine)
                        assertTrue("Every retained line must fit, including cell padding", height + 2 * padding <= rowHeight + 0.1f)
                        collected[index].append(text.subSequence(layout.getLineStart(startLine), layout.getLineEnd(endLine - 1)))
                    }
                }
            }
        }
        assertTrue(fragments > 1)
        assertEquals(firstLines.joinToString("\n"), collected[0].toString())
        assertEquals(secondLines.joinToString("\n"), collected[1].toString())
        assertTrue("Content following the continued table must remain present", sawAfterTable)
        assertEquals(pages.size, renderer.readPageCount(uri.toString(), file.name, DOCX_MIME, PAGE_WIDTH, PAGE_HEIGHT))
        try {
            for (position in pages.indices) {
                val bitmap = renderer.renderPageBitmap(uri.toString(), file.name, DOCX_MIME, position, PAGE_WIDTH, PAGE_HEIGHT, false)
                assertNotNull("Every continuation page must render", bitmap)
                renderer.clear()
                requireNotNull(bitmap).recycle()
            }
        } finally {
            renderer.clear()
        }
    }

    @Test
    fun officeRendererValidationCountsExcludedEntriesAndEnforcesTinyBudgets() {
        val file = writeZip("budget.pptx", linkedMapOf(
            "unused.bin" to ByteArray(9) { 1 },
            "ppt/slides/slide1.xml" to "<slide/>".toByteArray()
        ))
        val uri = Uri.fromFile(file)
        listOf(DocxRenderer(context), PoiSlideBitmapRenderer(context)).forEach { renderer ->
            val method = renderer.javaClass.declaredMethods.firstOrNull { it.name == "validateOfficeArchive" }
            assertNotNull("Every Office renderer must validate before POI or slide counting", method)
            requireNotNull(method).isAccessible = true
            val limits = listOf(
                OfficeZipLimits(maxEntryBytes = 8, maxExpandedBytes = 32, maxEntries = 4),
                OfficeZipLimits(maxEntryBytes = 16, maxExpandedBytes = 12, maxEntries = 4),
                OfficeZipLimits(maxEntryBytes = 16, maxExpandedBytes = 32, maxEntries = 1)
            )
            limits.forEach { budget ->
                val failure = runCatching {
                    try { method.invoke(renderer, uri, budget) }
                    catch (error: InvocationTargetException) { throw (error.cause ?: error) }
                }.exceptionOrNull()
                assertTrue("Excluded entries, total expansion, and entry counts must be bounded", failure is IOException)
            }
            method.invoke(renderer, uri, OfficeZipLimits(maxEntryBytes = 16, maxExpandedBytes = 32, maxEntries = 4))
        }
    }

    @Test
    fun slidePartByteReaderReturnsCompleteXmlOrThrowsAtLimitPlusOne() {
        val helper = Class.forName("com.allvie.app.data.repository.PoiSlideBitmapRendererKt")
            .declaredMethods.single { it.name == "readBoundedBytes" }.apply { isAccessible = true }
        val xml = "<root>small benign fixture</root>".toByteArray()
        assertTrue(xml.contentEquals(helper.invoke(null, ByteArrayInputStream(xml), xml.size) as ByteArray))
        val failure = runCatching {
            try { helper.invoke(null, ByteArrayInputStream(xml), xml.size - 1) }
            catch (error: InvocationTargetException) { throw (error.cause ?: error) }
        }.exceptionOrNull()
        assertTrue("Over-budget XML must never return a parseable or incomplete prefix", failure is IOException)
    }

    @Test
    fun docxTwentyFiveCellParagraphsAreCompleteOrExplicitlyRejected() = runBlocking {
        val paragraphs = (1..25).map { "Cell paragraph $it" }
        val body = "<w:tbl><w:tr><w:tc>" + paragraphs.joinToString("") {
            "<w:p><w:r><w:t>$it</w:t></w:r></w:p>"
        } + "</w:tc></w:tr></w:tbl>"
        val file = writeDocx("25-paragraphs.docx", body)
        val renderer = DocxRenderer(context)
        val uri = Uri.fromFile(file)
        val result = runCatching { invokePrivate(renderer, "parseDocx", uri) }
        if (result.isFailure) {
            val failure = result.exceptionOrNull()
            assertTrue(failure is IllegalStateException)
            assertTrue("Honest extraction failure must identify its limit", failure?.message.orEmpty().contains("limit", true))
        } else {
            @Suppress("UNCHECKED_CAST")
            val blocks = field(requireNotNull(result.getOrNull()), "blocks") as List<Any>
            val table = field(blocks.single(), "table")!!
            @Suppress("UNCHECKED_CAST")
            val rows = field(table, "rows") as List<Any>
            @Suppress("UNCHECKED_CAST")
            val cells = field(rows.single(), "cells") as List<Any>
            val text = invokePrivate(renderer, "buildCellText", cells.single()).toString()
            assertEquals("Paragraph 25 must not silently disappear", paragraphs.joinToString("\n"), text)
        }
        renderer.clear()
    }

    @Test
    fun docxRunOverTextLimitIsExplicitlyRejectedInsteadOfReturningPrefix() {
        val file = writeDocx("long-run.docx", "<w:p><w:r><w:t>${"a".repeat(8001)}</w:t></w:r></w:p>")
        val renderer = DocxRenderer(context)
        val failure = runCatching { invokePrivate(renderer, "parseDocx", Uri.fromFile(file)) }.exceptionOrNull()
        assertTrue("A run exceeding the extraction budget must fail, not truncate", failure is IllegalStateException)
        assertTrue(failure?.message.orEmpty().contains("limit", true))
        renderer.clear()
    }

    @Test
    fun docxUnfittableSingleCellLineFailsExplicitlyInsteadOfClipping() = runBlocking {
        val file = writeDocx("oversize-line.docx", """
            <w:tbl><w:tr><w:tc><w:p><w:r><w:rPr><w:sz w:val="144"/></w:rPr>
            <w:t>Oversize line</w:t></w:r></w:p></w:tc></w:tr></w:tbl>
        """.trimIndent())
        val renderer = DocxRenderer(context)
        val uri = Uri.fromFile(file).toString()
        // Wide/short target deliberately leaves less content height than one 72sp line.
        val countFailure = runCatching { renderer.readPageCount(uri, file.name, DOCX_MIME, 4000, 480) }.exceptionOrNull()
        assertTrue("Unfittable cells must have an explicit overflow failure", countFailure is IllegalStateException)
        assertTrue(countFailure?.message.orEmpty().contains("overflow", ignoreCase = true))
        val renderFailure = runCatching { renderer.renderPageBitmap(uri, file.name, DOCX_MIME, 0, 4000, 480, false) }.exceptionOrNull()
        assertTrue("Render must expose the same overflow failure, not silently return null", renderFailure is IllegalStateException)
        renderer.clear()
    }

    @Test
    fun legacyDocNonContentSchemeIsRejected() {
        val renderer = DocxRenderer(context)
        val failure = runCatching {
            invokePrivate(renderer, "shareableUri", Uri.parse("https://example.invalid/benign.doc"))
        }.exceptionOrNull()
        assertTrue("External DOC handoff must grant a local readable content URI", failure is IllegalStateException)
    }

    @Test
    fun legacyDocMissingFileNeverFallsBackToFileUri() {
        val renderer = DocxRenderer(context)
        val missing = Uri.fromFile(File(fixtureDir, "missing.doc"))
        val failure = runCatching { invokePrivate(renderer, "shareableUri", missing) }.exceptionOrNull()
        assertTrue("Missing DOC must fail explicitly instead of returning an exposed file URI", failure is IllegalStateException)
    }

    @Test
    fun legacyDocViewIntentUsesContentClipDataAndReadGrant() {
        val file = File(fixtureDir, "handoff.doc").apply { writeText("Benign handoff attachment fixture") }
        val renderer = DocxRenderer(context)
        val method = renderer.javaClass.declaredMethods.firstOrNull { it.name == "createLegacyDocIntent" }
        assertNotNull("DOC handoff needs a safely constructed attachment intent before resolving an external viewer", method)
        requireNotNull(method).isAccessible = true
        val intent = method.invoke(renderer, Uri.fromFile(file), "application/octet-stream") as Intent
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals("application/msword", intent.type)
        assertEquals("content", intent.data?.scheme)
        assertNotNull(intent.clipData)
        assertEquals(intent.data, intent.clipData!!.getItemAt(0).uri)
        assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        assertNull("Self-excluding external resolution happens separately", intent.component)
        context.contentResolver.openInputStream(requireNotNull(intent.data)).use { input ->
            assertEquals(file.readText(), requireNotNull(input).bufferedReader().readText())
        }
    }

    private suspend fun assertDefaultDocxColorsSurviveCaches(preload: Boolean) {
        // Override only this context; do not change device settings or shared resources.
        val nightConfiguration = Configuration(context.resources.configuration).apply {
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or Configuration.UI_MODE_NIGHT_YES
        }
        val nightContext = context.createConfigurationContext(nightConfiguration)
        assertEquals(Configuration.UI_MODE_NIGHT_YES,
            nightContext.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK)
        val file = writeOriginalColorDocx(if (preload) "night-default-preload.docx" else "night-default-render.docx")
        val uri = Uri.fromFile(file).toString()
        val renderer = DocxRenderer(nightContext)
        var reopenedRenderer: DocxRenderer? = null
        val retained = mutableListOf<Bitmap>()
        try {
            val count = renderer.readPageCount(uri, file.name, DOCX_MIME, PAGE_WIDTH, PAGE_HEIGHT)
            assertEquals("All original-color samples must fit on one page", 1, count)
            assertEquals(0, cache(renderer).size())
            val original = if (preload) {
                // Omit darkMode, and inspect the preload result before any foreground render.
                renderer.preloadAround(uri, file.name, DOCX_MIME, 0, count, PAGE_WIDTH, PAGE_HEIGHT)
                val cached = cache(renderer).snapshot().values
                assertEquals("Default preload must populate the cold page cache", 1, cached.size)
                cached.single()
            } else {
                val bitmap = renderer.renderPageBitmap(uri, file.name, DOCX_MIME, 0, PAGE_WIDTH, PAGE_HEIGHT)
                assertNotNull("Default DOCX render must return a page", bitmap)
                requireNotNull(bitmap)
            }
            retained += original
            assertOriginalDocxColors(original, if (preload) "Default preload" else "Default render")

            // With the test-owned source gone, neither reopen can silently rerender it.
            assertTrue("Remove only this test's DOCX fixture to prove cache hits", file.delete())
            val memory = renderer.renderPageBitmap(uri, file.name, DOCX_MIME, 0, PAGE_WIDTH, PAGE_HEIGHT)
            assertNotNull("Default reopen must find the memory cache without the source", memory)
            assertTrue("Memory reopen must reuse the cached bitmap", original === memory)
            assertOriginalDocxColors(requireNotNull(memory), "Memory reopen")
            cache(renderer).evictAll() // clear() would delete the disk cache needed below.
            assertFalse("Memory eviction must leave the retained bitmap alive", original.isRecycled)

            val reopened = DocxRenderer(nightContext)
            reopenedRenderer = reopened
            assertEquals("New renderer must have no memory cache", 0, cache(reopened).size())
            val disk = reopened.renderPageBitmap(uri, file.name, DOCX_MIME, 0, PAGE_WIDTH, PAGE_HEIGHT)
            assertNotNull("Default reopen must find the disk cache without the source", disk)
            retained += requireNotNull(disk)
            assertFalse("Disk reopen must decode a new bitmap", original === disk)
            assertOriginalDocxColors(disk, "Disk reopen")
            assertTrue("Disk caching must preserve every original page pixel", original.sameAs(disk))
        } finally {
            // QA-package clear follows the existing convention; fixture deletion is test-owned.
            retained += cache(renderer).snapshot().values
            reopenedRenderer?.let { retained += cache(it).snapshot().values; it.clear() }
            renderer.clear()
            retained.distinct().forEach { if (!it.isRecycled) it.recycle() }
        }
    }

    private fun assertOriginalDocxColors(bitmap: Bitmap, stage: String) {
        assertEquals("$stage must keep the page white despite night configuration", Color.WHITE, bitmap.getPixel(2, 2))
        assertTrue("$stage must keep explicit run text #336699", containsColor(bitmap, Color.rgb(0x33, 0x66, 0x99)))
        assertTrue("$stage must keep the table fill yellow", containsColor(bitmap, Color.YELLOW))
        listOf(Color.RED, Color.GREEN, Color.BLUE).forEach { color ->
            assertTrue("$stage must keep embedded RGB image color ${Integer.toHexString(color)}", containsColor(bitmap, color))
        }
    }

    private fun writeOriginalColorDocx(name: String): File = writeDocx(name, """
        <w:p><w:r><w:rPr><w:b/><w:sz w:val="48"/><w:color w:val="336699"/></w:rPr>
          <w:t>Original colors MMMM</w:t></w:r></w:p>
        <w:tbl><w:tr><w:tc><w:tcPr><w:shd w:val="clear" w:color="auto" w:fill="FFFF00"/></w:tcPr>
          <w:p><w:r><w:t>Yellow table cell</w:t></w:r></w:p></w:tc></w:tr></w:tbl>
        <w:p><w:r><w:drawing><wp:inline>
          <wp:extent cx="2743200" cy="914400"/><wp:docPr id="1" name="Original RGB stripes"/>
          <a:graphic><a:graphicData uri="http://schemas.openxmlformats.org/drawingml/2006/picture">
            <pic:pic><pic:nvPicPr><pic:cNvPr id="1" name="square.png"/><pic:cNvPicPr/></pic:nvPicPr>
              <pic:blipFill><a:blip r:embed="rIdImage"/><a:stretch><a:fillRect/></a:stretch></pic:blipFill>
              <pic:spPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="2743200" cy="914400"/></a:xfrm>
                <a:prstGeom prst="rect"><a:avLst/></a:prstGeom></pic:spPr>
            </pic:pic>
          </a:graphicData></a:graphic>
        </wp:inline></w:drawing></w:r></w:p>
    """.trimIndent(), withImage = true, imagePalette = listOf(Color.RED, Color.GREEN, Color.BLUE))

    private fun assertClearKeepsBitmapAlive(renderer: Any, clear: () -> Unit) {
        val cache = cache(renderer)
        val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.RED)
        try {
            cache.put("retained", bitmap)
            clear()
            assertEquals(0, cache.size())
            assertFalse("Cache does not own bitmaps retained by its consumers", bitmap.isRecycled)
            assertEquals(Color.RED, bitmap.getPixel(0, 0))
        } finally {
            cache.evictAll()
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    private fun assertEvictionKeepsBitmapAlive(renderer: Any) {
        val cache = cache(renderer)
        cache.resize(1)
        val retained = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        val replacement = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        try {
            cache.put("retained", retained)
            cache.put("replacement", replacement)
            assertNull("The test must actually evict the earlier cache entry", cache.get("retained"))
            assertFalse("Eviction must not invalidate a consumer's bitmap", retained.isRecycled)
        } finally {
            cache.evictAll()
            if (!retained.isRecycled) retained.recycle()
            if (!replacement.isRecycled) replacement.recycle()
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun cache(renderer: Any): LruCache<String, Bitmap> = field(renderer, "bitmapCache") as LruCache<String, Bitmap>

    private fun field(instance: Any, name: String): Any? = instance.javaClass.getDeclaredField(name).apply {
        isAccessible = true
    }.get(instance)

    private fun optionalIntField(instance: Any, name: String): Int? = instance.javaClass.declaredFields
        .firstOrNull { it.name == name }?.apply { isAccessible = true }?.get(instance) as? Int

    private fun invokePrivate(instance: Any, name: String, vararg args: Any): Any? {
        val method = instance.javaClass.declaredMethods.single { it.name == name && it.parameterTypes.size == args.size }
        method.isAccessible = true
        return try {
            method.invoke(instance, *args)
        } catch (failure: InvocationTargetException) {
            throw (failure.cause ?: failure)
        }
    }

    private fun containsColor(bitmap: Bitmap, color: Int): Boolean {
        for (y in 0 until bitmap.height step 4) {
            for (x in 0 until bitmap.width step 4) if (bitmap.getPixel(x, y) == color) return true
        }
        return false
    }

    private fun writeDocx(
        name: String,
        body: String,
        withImage: Boolean = false,
        imagePalette: List<Int> = listOf(Color.RED)
    ): File {
        val parts = linkedMapOf(
            "[Content_Types].xml" to """<Types xmlns="$CONTENT_TYPES"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Default Extension="png" ContentType="image/png"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>""".toByteArray(),
            "_rels/.rels" to """<Relationships xmlns="$RELATIONSHIPS"><Relationship Id="rId1" Type="$OFFICE_REL/officeDocument" Target="word/document.xml"/></Relationships>""".toByteArray(),
            "word/document.xml" to """<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main" xmlns:r="$OFFICE_REL" xmlns:wp="http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing" xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" xmlns:pic="http://schemas.openxmlformats.org/drawingml/2006/picture"><w:body>$body<w:sectPr><w:pgSz w:w="12240" w:h="15840"/></w:sectPr></w:body></w:document>""".toByteArray()
        )
        if (withImage) {
            parts["word/_rels/document.xml.rels"] = """<Relationships xmlns="$RELATIONSHIPS"><Relationship Id="rIdImage" Type="$OFFICE_REL/image" Target="media/square.png"/></Relationships>""".toByteArray()
            require(imagePalette.isNotEmpty())
            val stripeWidth = 8
            val image = Bitmap.createBitmap(stripeWidth * imagePalette.size, 8, Bitmap.Config.ARGB_8888)
            try {
                imagePalette.forEachIndexed { index, color ->
                    for (y in 0 until image.height) {
                        for (x in index * stripeWidth until (index + 1) * stripeWidth) image.setPixel(x, y, color)
                    }
                }
                parts["word/media/square.png"] = ByteArrayOutputStream().use { output ->
                    assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, output))
                    output.toByteArray()
                }
            } finally {
                image.recycle()
            }
        }
        return writeZip(name, parts)
    }

    private fun writePptx(order: List<Int> = listOf(1, 2, 3)): File {
        val parts = linkedMapOf(
            "[Content_Types].xml" to """<Types xmlns="$CONTENT_TYPES"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/ppt/presentation.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.presentation.main+xml"/>${(1..3).joinToString("") { "<Override PartName=\"/ppt/slides/slide$it.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.presentationml.slide+xml\"/>" }}</Types>""".toByteArray(),
            "_rels/.rels" to """<Relationships xmlns="$RELATIONSHIPS"><Relationship Id="rId1" Type="$OFFICE_REL/officeDocument" Target="ppt/presentation.xml"/></Relationships>""".toByteArray(),
            "ppt/presentation.xml" to """<p:presentation xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main" xmlns:r="$OFFICE_REL"><p:sldIdLst>${order.joinToString("") { "<p:sldId id=\"${255 + it}\" r:id=\"rId$it\"/>" }}</p:sldIdLst><p:sldSz cx="9144000" cy="5143500"/><p:notesSz cx="6858000" cy="9144000"/></p:presentation>""".toByteArray(),
            "ppt/_rels/presentation.xml.rels" to """<Relationships xmlns="$RELATIONSHIPS">${(1..3).joinToString("") { "<Relationship Id=\"rId$it\" Type=\"$OFFICE_REL/slide\" Target=\"slides/slide$it.xml\"/>" }}</Relationships>""".toByteArray()
        )
        listOf("FF0000", "00FF00", "0000FF").forEachIndexed { index, color ->
            parts["ppt/slides/slide${index + 1}.xml"] = """
                <p:sld xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main" xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main">
                  <p:cSld><p:bg><p:bgPr><a:solidFill><a:srgbClr val="$color"/></a:solidFill><a:effectLst/></p:bgPr></p:bg>
                    <p:spTree><p:nvGrpSpPr><p:cNvPr id="1" name=""/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr>
                      <p:grpSpPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="0" cy="0"/><a:chOff x="0" y="0"/><a:chExt cx="0" cy="0"/></a:xfrm></p:grpSpPr>
                      <p:sp><p:nvSpPr><p:cNvPr id="2" name="Fixture text"/><p:cNvSpPr/><p:nvPr/></p:nvSpPr>
                        <p:spPr><a:xfrm><a:off x="914400" y="914400"/><a:ext cx="7315200" cy="1828800"/></a:xfrm><a:prstGeom prst="rect"><a:avLst/></a:prstGeom></p:spPr>
                        <p:txBody><a:bodyPr/><a:lstStyle/><a:p><a:r><a:rPr sz="2400"/><a:t>Benign slide ${index + 1}</a:t></a:r></a:p></p:txBody>
                      </p:sp>
                    </p:spTree>
                  </p:cSld><p:clrMapOvr><a:masterClrMapping/></p:clrMapOvr>
                </p:sld>
            """.trimIndent().toByteArray()
        }
        return writeZip("smoke.pptx", parts)
    }

    private fun writeZip(name: String, parts: Map<String, ByteArray>): File = File(fixtureDir, name).apply {
        ZipOutputStream(outputStream()).use { zip ->
            parts.forEach { (path, bytes) ->
                zip.putNextEntry(ZipEntry(path))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
    }

    private companion object {
        const val PAGE_WIDTH = 640
        const val PAGE_HEIGHT = 800
        const val DOCX_MIME = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        const val PPTX_MIME = "application/vnd.openxmlformats-officedocument.presentationml.presentation"
        const val CONTENT_TYPES = "http://schemas.openxmlformats.org/package/2006/content-types"
        const val RELATIONSHIPS = "http://schemas.openxmlformats.org/package/2006/relationships"
        const val OFFICE_REL = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
    }
}
