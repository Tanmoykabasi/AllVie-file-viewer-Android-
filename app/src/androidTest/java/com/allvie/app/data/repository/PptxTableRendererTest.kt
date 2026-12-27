package com.allvie.app.data.repository

import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PptxTableRendererTest {
    @Test
    fun rendersEachCellSideWithItsOwnColorAndWidthAcrossSharedEdges() = runBlocking {
        val decorated = cell(properties = """
            ${line("L", "FF0000", width = 114_300)}
            ${line("R", "00FF00")}
            <a:lnT w="57150"><a:solidFill><a:schemeClr val="accent1"/></a:solidFill></a:lnT>
            ${line("B", "FF00FF")}
        """)
        withTable(row(decorated, cell()), row(cell(), cell())) { image ->
            assertEquals(Color.RED, image.getPixel(77, 90))
            assertEquals(Color.rgb(68, 114, 196), image.getPixel(150, 60))
            assertEquals(Color.GREEN, image.getPixel(220, 90))
            assertEquals(Color.MAGENTA, image.getPixel(150, 120))
            assertEquals(Color.WHITE, image.getPixel(150, 123))
        }
    }

    @Test
    fun suppressesTheImplicitNeighborBorderWithNoFillAndRendersDashes() = runBlocking {
        val noRight = cell(properties = "<a:lnR><a:noFill/></a:lnR>")
        val dashedBottom = cell(properties = line("B", "FF0000", dash = "dash"))
        withTable(row(noRight, cell()), row(cell(), dashedBottom)) { image ->
            assertEquals(Color.WHITE, image.getPixel(219, 90))
            assertEquals(Color.WHITE, image.getPixel(220, 90))
            val bottom = (225..345).map { x -> image.getPixel(x, 180) }
            assertTrue("The saved dash pattern needs both ink and gaps", Color.RED in bottom && Color.WHITE in bottom)
        }
    }

    @Test
    fun keepsMergedAreaUndividedAndRendersItsPerimeter() = runBlocking {
        val anchor = cell("gridSpan=\"2\" rowSpan=\"2\"", line("L", "FF0000") + line("T", "0000FF") + fill("00FFFF"))
        val across = cell("hMerge=\"1\" rowSpan=\"2\"", line("L", "FF0000") + line("R", "00FF00"))
        val below = cell("vMerge=\"1\" gridSpan=\"2\"", line("T", "FF0000") + line("B", "FF00FF"))
        val diagonal = cell("hMerge=\"1\" vMerge=\"1\"", line("R", "00FF00") + line("B", "FF00FF"))
        withTable(row(anchor, across, cell()), row(below, diagonal, cell()), row(cell(), cell(), cell()), columns = 3) { image ->
            assertEquals(Color.CYAN, image.getPixel(220, 90))
            assertEquals(Color.CYAN, image.getPixel(150, 120))
            assertEquals(Color.CYAN, image.getPixel(290, 150))
            assertEquals(Color.RED, image.getPixel(80, 90))
            assertEquals(Color.BLUE, image.getPixel(290, 60))
            assertEquals(Color.GREEN, image.getPixel(360, 90))
            assertEquals(Color.MAGENTA, image.getPixel(290, 180))
            assertEquals(Color.WHITE, image.getPixel(410, 150))
        }
    }

    @Test
    fun usesHeaderAndAlternatingRowDefaultsOnlyWhereDirectFillsAreAbsent() = runBlocking {
        val rows = arrayOf(row(cell(), cell()), row(cell(), cell(properties = fill("FFFF00"))),
            row(cell(), cell()), row(cell(), cell(properties = "<a:noFill/>")))
        withTable(*rows, tableProperties = "firstRow=\"1\" bandRow=\"true\"") { image ->
            val firstBand = image.getPixel(150, 150)
            assertNotEquals(Color.WHITE, firstBand)
            assertNotEquals(firstBand, image.getPixel(150, 90))
            assertEquals(Color.WHITE, image.getPixel(150, 210))
            assertEquals(firstBand, image.getPixel(150, 270))
            assertEquals(Color.YELLOW, image.getPixel(280, 150))
            assertEquals(Color.WHITE, image.getPixel(280, 270))
        }
        withTable(*rows, tableProperties = "firstRow=\"0\" bandRow=\"false\"") { image ->
            assertEquals(Color.WHITE, image.getPixel(150, 90))
            assertEquals(Color.WHITE, image.getPixel(150, 150))
        }
    }

    private fun line(side: String, rgb: String, width: Int = 57_150, dash: String? = null): String =
        """<a:ln$side w="$width">${fill(rgb)}${dash?.let { """<a:prstDash val="$it"/>""" }.orEmpty()}</a:ln$side>"""

    private fun fill(rgb: String) = """<a:solidFill><a:srgbClr val="$rgb"/></a:solidFill>"""

    private fun cell(attrs: String = "", properties: String = "") =
        """<a:tc $attrs><a:txBody><a:bodyPr/><a:lstStyle/><a:p/></a:txBody><a:tcPr>$properties</a:tcPr></a:tc>"""

    private fun row(vararg cells: String) = """<a:tr h="${emu(60)}">${cells.joinToString("")}</a:tr>"""

    private suspend fun withTable(
        vararg rows: String,
        columns: Int = 2,
        tableProperties: String = "",
        assertions: (Bitmap) -> Unit
    ) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File.createTempFile("pptx-table-", ".pptx", context.cacheDir)
        val renderer = PoiSlideBitmapRenderer(context)
        var image: Bitmap? = null
        try {
            val table = """<p:graphicFrame><p:xfrm>
                <a:off x="${emu(80)}" y="${emu(60)}"/>
                <a:ext cx="${emu(columns * 140)}" cy="${emu(60 * rows.size)}"/>
                </p:xfrm><a:graphic><a:graphicData uri="$DRAWINGML/table"><a:tbl>
                <a:tblPr $tableProperties/><a:tblGrid>${"""<a:gridCol w="${emu(140)}"/>""".repeat(columns)}</a:tblGrid>
                ${rows.joinToString("")}</a:tbl></a:graphicData></a:graphic></p:graphicFrame>"""
            val parts = mapOf(
                "[Content_Types].xml" to """<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
                    <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
                    <Override PartName="/ppt/presentation.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.presentation.main+xml"/>
                    <Override PartName="/ppt/slides/slide1.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.slide+xml"/>
                    </Types>""",
                "_rels/.rels" to """<Relationships xmlns="$PACKAGE_RELS"><Relationship Id="doc" Type="$OFFICE_RELS/officeDocument" Target="ppt/presentation.xml"/></Relationships>""",
                "ppt/presentation.xml" to """<p:presentation xmlns:p="$PRESENTATIONML" xmlns:r="$OFFICE_RELS"><p:sldIdLst><p:sldId id="256" r:id="slide"/></p:sldIdLst><p:sldSz cx="${emu(640)}" cy="${emu(360)}"/></p:presentation>""",
                "ppt/_rels/presentation.xml.rels" to """<Relationships xmlns="$PACKAGE_RELS"><Relationship Id="slide" Type="$OFFICE_RELS/slide" Target="slides/slide1.xml"/></Relationships>""",
                "ppt/slides/slide1.xml" to """<p:sld xmlns:p="$PRESENTATIONML" xmlns:a="$DRAWINGML"><p:cSld><p:spTree>$table</p:spTree></p:cSld></p:sld>"""
            )
            ZipOutputStream(file.outputStream()).use { zip ->
                for ((path, xml) in parts) {
                    zip.putNextEntry(ZipEntry(path))
                    zip.write(xml.toByteArray())
                    zip.closeEntry()
                }
            }
            image = requireNotNull(renderer.renderSlideBitmap(Uri.fromFile(file).toString(), file.name, PPTX_MIME, 0, 640, 360))
            assertions(image)
        } finally {
            renderer.clear()
            image?.recycle()
            file.delete()
        }
    }

    private fun emu(px: Int) = px * 28_575L / 2

    private companion object {
        const val DRAWINGML = "http://schemas.openxmlformats.org/drawingml/2006/main"
        const val PRESENTATIONML = "http://schemas.openxmlformats.org/presentationml/2006/main"
        const val PACKAGE_RELS = "http://schemas.openxmlformats.org/package/2006/relationships"
        const val OFFICE_RELS = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
        const val PPTX_MIME = "application/vnd.openxmlformats-officedocument.presentationml.presentation"
    }
}
