package com.allvie.app.data.repository

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.net.Uri
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.AbsoluteSizeSpan
import android.text.style.ForegroundColorSpan
import android.text.style.UnderlineSpan
import android.util.LruCache
import android.util.Xml
import com.allvie.app.util.DocumentLimits
import com.allvie.app.util.OfficeZipLimits
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.Locale
import javax.inject.Inject
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.apache.poi.hslf.usermodel.HSLFSlideShowImpl
import org.apache.poi.poifs.filesystem.POIFSFileSystem
import org.apache.poi.openxml4j.opc.OPCPackage
import org.apache.poi.openxml4j.opc.PackagePart
import org.apache.poi.openxml4j.opc.PackagingURIHelper
import org.apache.poi.openxml4j.opc.TargetMode
import org.xmlpull.v1.XmlPullParser

class PoiSlideBitmapRenderer @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val renderDir: File = File(context.cacheDir, "presentation_render_cache_v13").apply { mkdirs() }

    // Values are shared with UI consumers. Eviction only releases the cache's reference;
    // recycling here would invalidate bitmaps still displayed by Compose.
    private val bitmapCache = object : LruCache<String, Bitmap>(bitmapCacheKb()) {
        override fun sizeOf(key: String, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }

    suspend fun readSlideCount(
        uriString: String,
        displayName: String,
        mimeType: String
    ): Int = withContext(Dispatchers.IO) {
        bitmapCache.evictAll()
        clearDiskCache()
        val uri = Uri.parse(uriString)
        if (isLegacyPpt(displayName, mimeType)) {
            return@withContext countLegacyPptSlides(uri)
        }

        countPptxSlides(uri)
    }

    suspend fun renderSlideBitmap(
        uriString: String,
        displayName: String,
        mimeType: String,
        position: Int,
        targetWidth: Int = TARGET_WIDTH,
        targetHeight: Int = TARGET_HEIGHT
    ): Bitmap? = withContext(Dispatchers.IO) {
        val safePosition = position.coerceAtLeast(0)
        val safeWidth = targetWidth.coerceAtLeast(320)
        val safeHeight = targetHeight.coerceAtLeast(240)
        val sourceKey = sourceCacheKey(uriString, displayName, mimeType)
        val key = cacheKey(sourceKey, safePosition, safeWidth, safeHeight)

        bitmapCache.get(key)?.takeIf { !it.isRecycled }?.let { return@withContext it }

        readBitmapFromDisk(sourceKey, safePosition, safeWidth, safeHeight)?.let { bitmap ->
            bitmapCache.put(key, bitmap)
            return@withContext bitmap
        }

        val rendered = try {
            val uri = Uri.parse(uriString)
            if (isLegacyPpt(displayName, mimeType)) {
                renderLegacyPptSlide(uri, safePosition, safeWidth, safeHeight)
            } else {
                renderPptxSlide(uri, safePosition, safeWidth, safeHeight)
            }
        } catch (failure: IOException) {
            throw failure
        } catch (failure: IllegalStateException) {
            throw failure
        } catch (_: Throwable) {
            runCatching {
                renderUnsupportedSlide(
                    position = safePosition,
                    targetWidth = safeWidth,
                    targetHeight = safeHeight,
                    detail = "Unsupported content"
                )
            }.getOrNull()
        } ?: return@withContext null

        try {
            writeBitmapToDisk(sourceKey, safePosition, safeWidth, safeHeight, rendered)
            bitmapCache.put(key, rendered)
            rendered
        } catch (_: Throwable) {
            bitmapCache.put(key, rendered)
            rendered
        }
    }

    suspend fun preloadAround(
        uriString: String,
        displayName: String,
        mimeType: String,
        centerPosition: Int,
        slideCount: Int,
        targetWidth: Int = TARGET_WIDTH,
        targetHeight: Int = TARGET_HEIGHT
    ) = withContext(Dispatchers.IO) {
        val first = (centerPosition - PRELOAD_RADIUS).coerceAtLeast(0)
        val last = (centerPosition + PRELOAD_RADIUS).coerceAtMost(slideCount - 1)
        for (index in first..last) {
            renderSlideBitmap(uriString, displayName, mimeType, index, targetWidth, targetHeight)
        }
    }

    fun clear() {
        bitmapCache.evictAll()
        clearDiskCache()
    }

    private fun clearDiskCache() {
        renderDir.listFiles()?.forEach { file ->
            runCatching { file.delete() }
        }
    }

    private fun renderPptxSlide(
        uri: Uri,
        position: Int,
        targetWidth: Int,
        targetHeight: Int
    ): Bitmap {
        val extraction = extractPptxSlideWithPoi(uri, position)
        return renderExtractionToBitmap(extraction, position, targetWidth, targetHeight)
    }

    private fun renderLegacyPptSlide(
        uri: Uri,
        position: Int,
        targetWidth: Int,
        targetHeight: Int
    ): Bitmap {
        val extraction = extractLegacyPptWithPoi(uri, position)
        return renderExtractionToBitmap(extraction, position, targetWidth, targetHeight)
    }

    private fun extractPptxSlideWithPoi(uri: Uri, position: Int): SlideExtraction {
        val input = ByteArrayInputStream(validateOfficeArchive(uri))
        var packageHandle: OPCPackage? = null

        return try {
            val openedPackage = OPCPackage.open(input)
            packageHandle = openedPackage

            val presentationBytes = readPartOrNull(openedPackage, "/ppt/presentation.xml", MAX_SLIDE_XML_BYTES)
            val size = parsePresentationSize(presentationBytes)
            val themeBytes = readDefaultTheme(openedPackage)
            val themeColors = parseThemeColors(themeBytes)

            val slidePart = resolveSlidePart(openedPackage, presentationBytes, position)
                ?: return SlideExtraction.unsupported()

            val layoutPart = findRelatedPartByTypeSuffix(slidePart, "/slideLayout")
            val masterPart = layoutPart?.let { findRelatedPartByTypeSuffix(it, "/slideMaster") }
                ?: findRelatedPartByTypeSuffix(slidePart, "/slideMaster")
            val masterTheme = masterPart?.let { findRelatedPartByTypeSuffix(it, "/theme") }
            val fontTheme = PptxFontTheme.parse(if (masterTheme != null && masterTheme.partName.name != "/ppt/theme/theme1.xml") {
                readPartBytes(masterTheme, MAX_SLIDE_XML_BYTES)
            } else themeBytes)

            val masterPlaceholders = mutableMapOf<String, PlaceholderSpec>()
            val masterDecorElements = mutableListOf<RenderElement>()
            var inheritedBackground: SlideBackground? = null

            if (masterPart != null) {
                val masterXml = readPartBytes(masterPart, MAX_SLIDE_XML_BYTES)
                if (masterXml != null) {
                    val masterImages = extractPptxImages(masterPart)
                    val masterParsed = parsePptxSlideXml(
                        xmlBytes = masterXml,
                        slidePart = masterPart,
                        imagesByRelationship = masterImages,
                        slideSize = size,
                        themeColors = themeColors,
                        fontTheme = fontTheme,
                        inheritedPlaceholders = emptyMap(),
                        isMasterOrLayout = true
                    )
                    masterPlaceholders.putAll(masterParsed.placeholders)
                    masterDecorElements.addAll(masterParsed.elements)
                    if (masterParsed.background != null) {
                        inheritedBackground = masterParsed.background
                    }
                }
            }

            val layoutPlaceholders = HashMap(masterPlaceholders)
            val layoutDecorElements = mutableListOf<RenderElement>()
            var showMasterShapesOnLayout = true

            if (layoutPart != null) {
                val layoutXml = readPartBytes(layoutPart, MAX_SLIDE_XML_BYTES)
                if (layoutXml != null) {
                    val layoutImages = extractPptxImages(layoutPart)
                    val layoutParsed = parsePptxSlideXml(
                        xmlBytes = layoutXml,
                        slidePart = layoutPart,
                        imagesByRelationship = layoutImages,
                        slideSize = size,
                        themeColors = themeColors,
                        fontTheme = fontTheme,
                        inheritedPlaceholders = masterPlaceholders,
                        isMasterOrLayout = true
                    )
                    layoutParsed.placeholders.forEach { (key, spec) ->
                        val prev = layoutPlaceholders[key]
                        layoutPlaceholders[key] = if (prev != null) spec.mergeWithFallback(prev) else spec
                    }
                    layoutDecorElements.addAll(layoutParsed.elements)
                    showMasterShapesOnLayout = layoutParsed.showMasterSp
                    if (layoutParsed.background != null) {
                        inheritedBackground = layoutParsed.background
                    }
                }
            }

            val slideXml = readPartBytes(slidePart, MAX_SLIDE_XML_BYTES)
            val imagesByRelationship = extractPptxImages(slidePart)
            val slideParsed = parsePptxSlideXml(
                xmlBytes = slideXml,
                slidePart = slidePart,
                imagesByRelationship = imagesByRelationship,
                slideSize = size,
                themeColors = themeColors,
                fontTheme = fontTheme,
                inheritedPlaceholders = layoutPlaceholders,
                isMasterOrLayout = false
            )

            val combinedElements = mutableListOf<RenderElement>()
            if (slideParsed.showMasterSp) {
                if (showMasterShapesOnLayout) {
                    combinedElements.addAll(masterDecorElements)
                }
                combinedElements.addAll(layoutDecorElements)
            }
            combinedElements.addAll(slideParsed.elements)

            SlideExtraction(
                slideWidthEmu = size.widthEmu,
                slideHeightEmu = size.heightEmu,
                background = slideParsed.background ?: inheritedBackground ?: SlideBackground.Solid(Color.WHITE),
                elements = combinedElements,
                unsupported = slideParsed.unsupported && combinedElements.isEmpty()
            )
        } catch (failure: IOException) {
            throw failure
        } catch (failure: IllegalStateException) {
            throw failure
        } catch (_: Throwable) {
            SlideExtraction.unsupported()
        } finally {
            runCatching { packageHandle?.close() }
            runCatching { input.close() }
        }
    }

    private fun resolveSlidePart(
        openedPackage: OPCPackage,
        presentationBytes: ByteArray?,
        position: Int
    ): PackagePart? {
        val presentationPart = runCatching {
            openedPackage.getPart(PackagingURIHelper.createPartName("/ppt/presentation.xml"))
        }.getOrNull()

        if (presentationPart != null && presentationBytes != null) {
            val orderedRelIds = parseOrderedSlideRelIds(presentationBytes)
            if (orderedRelIds != null) {
                val relId = orderedRelIds.getOrNull(position) ?: return null
                val relation = presentationPart.getRelationship(relId) ?: return null
                if (relation.targetMode != TargetMode.INTERNAL || !relation.relationshipType.endsWith("/slide")) return null
                return presentationPart.getRelatedPart(relation)
            }
        }

        val direct = runCatching {
            openedPackage.getPart(PackagingURIHelper.createPartName("/ppt/slides/slide${position + 1}.xml"))
        }.getOrNull()
        if (direct != null) return direct

        val allSlideParts = runCatching {
            openedPackage.parts
                .filter { part ->
                    val name = part.partName.name
                    name.startsWith("/ppt/slides/slide") && name.endsWith(".xml")
                }
                .sortedBy { part ->
                    part.partName.name
                        .substringAfterLast("slide")
                        .removeSuffix(".xml")
                        .toIntOrNull() ?: Int.MAX_VALUE
                }
        }.getOrDefault(emptyList())

        return allSlideParts.getOrNull(position)
    }

    private fun parseOrderedSlideRelIds(presentationBytes: ByteArray): List<String>? {
        val parser = Xml.newPullParser()
        parser.setInput(ByteArrayInputStream(presentationBytes), null)
        var listDepth = -1
        val relIds = mutableListOf<String>()
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType == XmlPullParser.END_TAG && parser.depth == listDepth) return relIds
            if (parser.eventType != XmlPullParser.START_TAG) continue
            if (parser.depth == 2 && localName(parser.name) == "sldIdLst") listDepth = parser.depth
            if (listDepth >= 0 && parser.depth == listDepth + 1 && localName(parser.name) == "sldId") {
                val relationship = parser.getAttributeValue("http://schemas.openxmlformats.org/officeDocument/2006/relationships", "id")
                    ?: parser.getAttributeValue("http://purl.oclc.org/ooxml/officeDocument/relationships", "id")
                // Preserve a broken entry's position instead of silently substituting a different slide.
                relIds.add(relationship.orEmpty())
                check(relIds.size <= MAX_SLIDES) { "Presentation exceeds the $MAX_SLIDES slide limit." }
            }
        }
        return null
    }

    private fun findRelatedPartByTypeSuffix(sourcePart: PackagePart, suffix: String): PackagePart? {
        val relationships = runCatching { sourcePart.relationships }.getOrNull() ?: return null
        for (rel in relationships) {
            if (rel.targetMode != TargetMode.INTERNAL) continue
            if (rel.relationshipType.orEmpty().endsWith(suffix, ignoreCase = true)) {
                val part = runCatching { sourcePart.getRelatedPart(rel) }.getOrNull()
                if (part != null) return part
            }
        }
        return null
    }

    private fun readDefaultTheme(openedPackage: OPCPackage): ByteArray? =
        readPartOrNull(openedPackage, "/ppt/theme/theme1.xml", MAX_SLIDE_XML_BYTES)
            ?: openedPackage.parts.firstOrNull {
                it.partName.name.startsWith("/ppt/theme/theme") && it.partName.name.endsWith(".xml")
            }?.let { readPartBytes(it, MAX_SLIDE_XML_BYTES) }

    private fun parseThemeColors(themeBytes: ByteArray?): Map<String, Int> {
        val map = mutableMapOf(
            "dk1" to Color.rgb(18, 18, 18),
            "lt1" to Color.WHITE,
            "dk2" to Color.rgb(55, 65, 81),
            "lt2" to Color.rgb(241, 245, 249),
            "accent1" to Color.rgb(68, 114, 196),
            "accent2" to Color.rgb(237, 125, 49),
            "accent3" to Color.rgb(165, 165, 165),
            "accent4" to Color.rgb(255, 192, 0),
            "accent5" to Color.rgb(91, 155, 213),
            "accent6" to Color.rgb(112, 173, 71),
            "hlink" to Color.rgb(5, 99, 193),
            "folhlink" to Color.rgb(149, 79, 114)
        )

        if (themeBytes != null) {
            runCatching {
                val parser = Xml.newPullParser()
                parser.setInput(ByteArrayInputStream(themeBytes), null)
                var insideClrScheme = false
                var currentSchemeSlot: String? = null
                var event = parser.eventType
                while (event != XmlPullParser.END_DOCUMENT) {
                    val tag = localName(parser.name)
                    when (event) {
                        XmlPullParser.START_TAG -> {
                            when {
                                tag == "clrScheme" -> insideClrScheme = true
                                insideClrScheme && tag in map.keys -> currentSchemeSlot = tag
                                insideClrScheme && currentSchemeSlot != null && tag == "srgbClr" -> {
                                    parser.attr("val")?.toAndroidColorOrNull()?.let { c ->
                                        map[currentSchemeSlot!!] = c
                                    }
                                }
                                insideClrScheme && currentSchemeSlot != null && tag == "sysClr" -> {
                                    val c = parser.attr("lastClr")?.toAndroidColorOrNull()
                                        ?: parser.attr("val").toSysColorOrNull()
                                    if (c != null) {
                                        map[currentSchemeSlot!!] = c
                                    }
                                }
                            }
                        }
                        XmlPullParser.END_TAG -> {
                            if (tag == "clrScheme") insideClrScheme = false
                            else if (tag == currentSchemeSlot) currentSchemeSlot = null
                        }
                    }
                    event = parser.next()
                }
            }
        }

        map["tx1"] = map["dk1"] ?: Color.rgb(18, 18, 18)
        map["tx2"] = map["dk2"] ?: Color.rgb(55, 65, 81)
        map["bg1"] = map["lt1"] ?: Color.WHITE
        map["bg2"] = map["lt2"] ?: Color.rgb(241, 245, 249)
        map["phclr"] = map["accent1"] ?: Color.rgb(68, 114, 196)
        return map
    }

    private fun countLegacyPptSlides(uri: Uri): Int =
        withLegacyPresentation(uri) { show ->
            countLegacyStaticSlides(show).also { check(it <= MAX_SLIDES) { "Presentation exceeds the $MAX_SLIDES slide limit." } }
        }

    private fun extractLegacyPptWithPoi(uri: Uri, position: Int): SlideExtraction =
        withLegacyPresentation(uri) { show ->
            val layout = readLegacySlideStaticLayout(show, position, MAX_IMAGE_BYTES, MAX_IMAGES_PER_LEGACY_SLIDE, MAX_SLIDES)
                ?: return@withLegacyPresentation SlideExtraction.unsupported()
            fun LegacySlideRect.emu() = EmuRect(x, y, width, height)
            fun LegacySlideImage.payload() = ImagePayload(bytes, contentType)
            fun align(value: String?) = when (value) {
                "CENTER" -> TextAlignMode.CENTER
                "RIGHT" -> TextAlignMode.END
                else -> TextAlignMode.START
            }
            fun anchor(value: String?) = when (value) {
                "MIDDLE" -> VerticalAnchor.CENTER
                "BOTTOM" -> VerticalAnchor.BOTTOM
                else -> VerticalAnchor.TOP
            }
            fun pointSize(points: Float) = points * 960f * 12_700f / layout.widthEmu
            fun paragraphs(text: String, styles: List<LegacySlideTextRun>, size: Float, family: String?,
                bold: Boolean, italic: Boolean, color: Int, alignment: TextAlignMode): List<TextParagraphData> {
                var start = 0
                var index = 0
                return text.lineSequence().map { line ->
                    val end = start + line.length
                    val runs = mutableListOf<TextRunData>()
                    while (index < styles.size && styles[index].end <= start) index++
                    var offset = start
                    fun fallback(first: Int, last: Int) {
                        if (last > first) runs += TextRunData(text.substring(first, last), pointSize(size), family,
                            isBold = bold, isItalic = italic, color = color)
                    }
                    while (index < styles.size && styles[index].start < end) {
                        val style = styles[index]
                        val first = maxOf(offset, style.start)
                        val last = minOf(end, style.end)
                        fallback(offset, first)
                        if (last > first) runs += TextRunData(text.substring(first, last), pointSize(style.fontSize),
                            style.fontFamily ?: family, isBold = style.isBold, isItalic = style.isItalic, color = style.textColor)
                        offset = maxOf(offset, last)
                        if (style.end > end) break
                        index++
                    }
                    fallback(offset, end)
                    start = end + 1
                    TextParagraphData(runs, alignment)
                }.toList()
            }
            val background = when (val source = layout.background) {
                is LegacySlideBackground.Solid -> SlideBackground.Solid(source.color)
                is LegacySlideBackground.Gradient -> SlideBackground.Gradient(source.colors, source.angleDeg)
                is LegacySlideBackground.Image -> SlideBackground.Image(source.image.payload())
            }
            val elements = layout.elements.map { element ->
                val rect = element.rect.emu()
                val transforms = element.transforms.map { DrawingTransform(it.rect.emu(), it.rotation, it.flipH, it.flipV, it.scaleRatio) }
                when (element) {
                    is LegacySlideElement.Shape -> RenderElement.ShapeWithText(
                        rect, preset = element.preset, fillColor = element.fillColor, strokeColor = element.strokeColor,
                        strokeWidthEmu = element.strokeWidthEmu, isDashedStroke = element.isDashedStroke,
                        text = element.text, fontSize = pointSize(element.fontSize), fontFamily = element.fontFamily, isBold = element.isBold,
                        paragraphs = paragraphs(element.text, element.textRuns, element.fontSize, element.fontFamily,
                            element.isBold, element.isItalic, element.textColor, align(element.align)),
                        textColor = element.textColor, align = align(element.align), verticalAnchor = anchor(element.verticalAnchor),
                        transforms = transforms
                    )
                    is LegacySlideElement.Picture -> RenderElement.Image(rect, element.image.payload(),
                        element.crop?.let { CropFractions(it.left, it.top, it.right, it.bottom) }, element.strokeColor, element.strokeWidthEmu,
                        transforms = transforms)
                    is LegacySlideElement.Table -> RenderElement.Table(rect, element.rows.map { row ->
                        MutableTableRow(row.height, row.cells.mapTo(mutableListOf()) { cell ->
                            MutableTableCell(text = StringBuilder(cell.text), fillColor = cell.fillColor, textColor = cell.textColor,
                                fontSize = pointSize(cell.fontSize), textAlign = align(cell.align), verticalAnchor = anchor(cell.verticalAnchor),
                                gridSpan = cell.colSpan, rowSpan = cell.rowSpan, isMergedContinuation = cell.hMerge || cell.vMerge,
                                borders = cell.borders.entries.associateTo(mutableMapOf()) { (side, border) ->
                                    TableBorderSide.valueOf(side.name) to TableCellBorder(border.widthEmu, border.color, border.dash)
                                },
                                paragraphs = paragraphs(cell.text, cell.textRuns, cell.fontSize, cell.fontFamily,
                                    cell.isBold, cell.isItalic, cell.textColor, align(cell.align)).toMutableList())
                        })
                    }, element.columnWidths, transforms, style = TableStyle(legacy = true))
                    is LegacySlideElement.Line -> RenderElement.Connector(rect, element.color, element.strokeWidthEmu,
                        element.hasStartArrow, element.hasEndArrow, element.isDashed, element.flipH, element.flipV, transforms)
                }
            }
            SlideExtraction(layout.widthEmu, layout.heightEmu, background, elements, unsupported = false)
        }

    private fun <T> withLegacyPresentation(uri: Uri, read: (HSLFSlideShowImpl) -> T): T {
        val local = if (uri.scheme.equals("file", ignoreCase = true)) uri.path?.let(::File) else null
        val staged = if (local == null) File.createTempFile("presentation-", ".ppt", context.cacheDir) else null
        try {
            if (staged != null) {
                (openInputStream(uri) ?: throw IOException("Unable to open presentation file.")).use { input ->
                    staged.outputStream().use { output -> DocumentLimits.copy(input, output, DocumentLimits.MAX_DOCUMENT_BYTES) }
                }
            }
            val file = local ?: requireNotNull(staged)
            if (file.length() > DocumentLimits.MAX_DOCUMENT_BYTES) throw IOException("Presentation exceeds the document size limit.")
            return POIFSFileSystem(file, true).use { filesystem ->
                HSLFSlideShowImpl(filesystem.root).use(read)
            }
        } finally {
            staged?.delete()
        }
    }

    private fun extractPptxImages(slidePart: PackagePart): Map<String, ImagePayload> {
        val images = linkedMapOf<String, ImagePayload>()
        val relationships = runCatching { slidePart.relationships }.getOrNull() ?: return images

        for (relationship in relationships) {
            val type = relationship.relationshipType.orEmpty()
            if (!type.endsWith("/image", ignoreCase = true)) continue
            if (relationship.targetMode != TargetMode.INTERNAL) continue

            val relatedPart = runCatching { slidePart.getRelatedPart(relationship) }.getOrNull() ?: continue
            val isSvg = relatedPart.contentType.equals("image/svg+xml", ignoreCase = true)
            if (isSvg && relatedPart.size > PptxSvgRenderer.MAX_INPUT_BYTES.toLong()) continue
            val bytes = readPartBytes(relatedPart, MAX_IMAGE_BYTES)
            if (bytes.isNotEmpty() && (!isSvg || bytes.size <= PptxSvgRenderer.MAX_INPUT_BYTES)) {
                images[relationship.id] = ImagePayload(bytes, relatedPart.contentType)
            }
        }

        return images
    }

    private fun parsePptxSlideXml(
        xmlBytes: ByteArray,
        slidePart: PackagePart,
        imagesByRelationship: Map<String, ImagePayload>,
        slideSize: SlideSize,
        themeColors: Map<String, Int>,
        fontTheme: PptxFontTheme = PptxFontTheme(),
        inheritedPlaceholders: Map<String, PlaceholderSpec>,
        isMasterOrLayout: Boolean
    ): ParsedSlideXml {
        val parser = Xml.newPullParser()
        parser.setInput(ByteArrayInputStream(xmlBytes), null)

        val elements = mutableListOf<RenderElement>()
        val discoveredPlaceholders = mutableMapOf<String, PlaceholderSpec>()
        val groupStack = mutableListOf<MutableGroupTransform>()
        var currentShape: MutableRenderShape? = null
        var currentGraphic: MutableGraphicFrame? = null
        var currentTable: MutableTable? = null
        var currentRow: MutableTableRow? = null
        var currentCell: MutableTableCell? = null
        var currentParagraphRuns = mutableListOf<TextRunData>()
        var currentParagraphAlign: TextAlignMode? = null
        var currentParagraphLevel = 0
        var currentParagraphBullet: String? = null
        var currentParagraphSuppressBullet = false
        var currentParagraphAutoNumType: String? = null
        var currentParagraphAutoNumIndex = 0
        var currentRunStyle = MutableTextRunStyle()
        val currentRunText = StringBuilder()

        var captureText = false
        var insideTransform = false
        var insideTextStyle = false
        var insideDefRPr = false
        var insideBackground = false
        var insideLine = false
        var cellPropertiesDepth = 0
        var currentCellBorder: TableCellBorder? = null
        var insideGradientFill = false
        var insideCustGeom = false
        var currentCustomPath: MutableCustomPath? = null
        var currentPathCommand: String? = null
        val currentPathPoints = mutableListOf<Pair<Float, Float>>()

        var transformTarget = TransformTarget.NONE
        var colorTarget: ColorTarget? = null
        var activeColorBuilder: PendingColorBuilder? = null

        var background: SlideBackground? = null
        val bgGradientStops = mutableListOf<Int>()
        var bgGradientAngle = 45f
        var bgImageRelId: String? = null

        var showMasterSp = true
        var unsupported = false
        var fallbackBodyPlaceholderCounter = 0

        fun tableFlag(name: String) = parser.attr(name).let { it == "1" || it.equals("true", ignoreCase = true) }

        fun commitPendingColor(color: Int) {
            if (insideGradientFill) {
                when (colorTarget) {
                    ColorTarget.BACKGROUND -> bgGradientStops.add(color)
                    ColorTarget.SHAPE_FILL -> currentShape?.gradientColors?.add(color)
                    ColorTarget.CELL_FILL -> {
                        if (currentCell?.fillColor == null) currentCell?.fillColor = color
                    }
                    else -> Unit
                }
                return
            }

            when (colorTarget) {
                ColorTarget.BACKGROUND -> background = SlideBackground.Solid(color)
                ColorTarget.TEXT -> {
                    currentRunStyle.color = color
                    if (insideDefRPr) {
                        currentShape?.defaultTextColor = color
                        currentCell?.textColor = color
                    }
                }
                ColorTarget.BULLET -> Unit
                ColorTarget.SHAPE_FILL -> currentShape?.fillColor = color
                ColorTarget.STROKE -> currentShape?.strokeColor = color
                ColorTarget.CELL_BORDER -> currentCellBorder?.color = color
                ColorTarget.CELL_FILL -> currentCell?.fillColor = color
                null -> Unit
            }
        }

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            val name = localName(parser.name)
            when (event) {
                XmlPullParser.START_TAG -> {
                    when (name) {
                        "sld", "sldLayout" -> {
                            val showAttr = parser.attr("showMasterSp")
                            if (showAttr == "0" || showAttr.equals("false", ignoreCase = true)) {
                                showMasterSp = false
                            }
                        }
                        "bg" -> {
                            insideBackground = true
                            bgGradientStops.clear()
                            bgImageRelId = null
                        }
                        "grpSp" -> groupStack += MutableGroupTransform()
                        "sp" -> {
                            currentShape = MutableRenderShape(kind = MutableRenderKind.SHAPE)
                            currentParagraphAutoNumIndex = 0
                        }
                        "pic" -> currentShape = MutableRenderShape(kind = MutableRenderKind.PICTURE)
                        "cxnSp" -> currentShape = MutableRenderShape(kind = MutableRenderKind.CONNECTOR)
                        "graphicFrame" -> currentGraphic = MutableGraphicFrame()
                        "oleObj", "control", "videoFile", "audioFile" -> unsupported = true
                        "chart" -> {
                            if (currentGraphic != null) {
                                currentGraphic?.chartRelId = parser.attr("id")
                            }
                        }
                        "relIds" -> {
                            if (currentGraphic != null) {
                                currentGraphic?.diagramDataRelId = parser.attr("dm")
                                currentGraphic?.diagramDrawingRelId = parser.attr("lo") ?: parser.attr("qs")
                            }
                        }
                        "xfrm" -> {
                            insideTransform = true
                            val flipH = parser.attr("flipH").let { it == "1" || it.equals("true", ignoreCase = true) }
                            val flipV = parser.attr("flipV").let { it == "1" || it.equals("true", ignoreCase = true) }
                            val rotDeg = (parser.attr("rot")?.toLongOrNull() ?: 0L) / 60_000f
                            transformTarget = when {
                                currentShape != null -> {
                                    currentShape?.flipH = flipH
                                    currentShape?.flipV = flipV
                                    currentShape?.rotationDeg = rotDeg
                                    TransformTarget.SHAPE
                                }
                                currentGraphic != null -> {
                                    currentGraphic?.apply { rotation = rotDeg; this.flipH = flipH; this.flipV = flipV }
                                    TransformTarget.GRAPHIC
                                }
                                groupStack.isNotEmpty() -> {
                                    groupStack.last().apply { rotation = rotDeg; this.flipH = flipH; this.flipV = flipV }
                                    TransformTarget.GROUP
                                }
                                else -> TransformTarget.NONE
                            }
                        }
                        "off" -> if (insideTransform) {
                            val x = parser.attr("x")?.toLongOrNull() ?: 0L
                            val y = parser.attr("y")?.toLongOrNull() ?: 0L
                            when (transformTarget) {
                                TransformTarget.SHAPE -> {
                                    currentShape?.x = x
                                    currentShape?.y = y
                                    currentShape?.hasExplicitPosition = true
                                }
                                TransformTarget.GRAPHIC -> {
                                    currentGraphic?.x = x
                                    currentGraphic?.y = y
                                }
                                TransformTarget.GROUP -> groupStack.lastOrNull()?.apply {
                                    if (!hasGroupPos) {
                                        this.x = x
                                        this.y = y
                                        this.hasGroupPos = true
                                    }
                                }
                                TransformTarget.NONE -> Unit
                            }
                        }
                        "ext" -> if (insideTransform) {
                            val width = parser.attr("cx")?.toLongOrNull() ?: 0L
                            val height = parser.attr("cy")?.toLongOrNull() ?: 0L
                            when (transformTarget) {
                                TransformTarget.SHAPE -> {
                                    currentShape?.width = width
                                    currentShape?.height = height
                                    if (width > 0L && height > 0L) {
                                        currentShape?.hasExplicitSize = true
                                    }
                                }
                                TransformTarget.GRAPHIC -> {
                                    currentGraphic?.width = width
                                    currentGraphic?.height = height
                                }
                                TransformTarget.GROUP -> groupStack.lastOrNull()?.apply {
                                    if (!hasGroupExt && width > 0L && height > 0L) {
                                        this.width = width
                                        this.height = height
                                        this.hasGroupExt = true
                                    }
                                }
                                TransformTarget.NONE -> Unit
                            }
                        }
                        "chOff" -> if (transformTarget == TransformTarget.GROUP) {
                            groupStack.lastOrNull()?.childX = parser.attr("x")?.toLongOrNull() ?: 0L
                            groupStack.lastOrNull()?.childY = parser.attr("y")?.toLongOrNull() ?: 0L
                        }
                        "chExt" -> if (transformTarget == TransformTarget.GROUP) {
                            groupStack.lastOrNull()?.childWidth = parser.attr("cx")?.toLongOrNull()?.takeIf { it > 0L } ?: slideSize.widthEmu
                            groupStack.lastOrNull()?.childHeight = parser.attr("cy")?.toLongOrNull()?.takeIf { it > 0L } ?: slideSize.heightEmu
                        }
                        "ph" -> {
                            currentShape?.isPlaceholder = true
                            currentShape?.placeholderType = parser.attr("type")
                            currentShape?.placeholderIdx = parser.attr("idx")
                        }
                        "prstGeom" -> {
                            currentShape?.shapePreset = parser.attr("prst")
                        }
                        "gd" -> {
                            if (currentShape != null && !insideCustGeom) {
                                val fmla = parser.attr("fmla").orEmpty()
                                if (fmla.startsWith("val ")) {
                                    val adjVal = fmla.removePrefix("val ").trim().toFloatOrNull()
                                    if (adjVal != null) {
                                        currentShape?.adjustValue = adjVal / 100_000f
                                    }
                                }
                            }
                        }
                        "custGeom" -> {
                            insideCustGeom = true
                        }
                        "path" -> if (insideCustGeom && currentShape != null) {
                            val w = parser.attr("w")?.toFloatOrNull()?.takeIf { it > 0f } ?: 1f
                            val h = parser.attr("h")?.toFloatOrNull()?.takeIf { it > 0f } ?: 1f
                            currentCustomPath = MutableCustomPath(width = w, height = h)
                        }
                        "moveTo", "lnTo", "cubicBezTo", "quadBezTo" -> if (currentCustomPath != null) {
                            currentPathCommand = name
                            currentPathPoints.clear()
                        }
                        "pt" -> if (currentCustomPath != null && currentPathCommand != null) {
                            val px = parser.attr("x")?.toFloatOrNull() ?: 0f
                            val py = parser.attr("y")?.toFloatOrNull() ?: 0f
                            currentPathPoints.add(px to py)
                        }
                        "close" -> if (currentCustomPath != null) {
                            currentCustomPath?.commands?.add(CustomPathCmd.Close)
                        }
                        "bodyPr" -> {
                            val anchor = parseVerticalAnchor(parser.attr("anchor"))
                            currentShape?.verticalAnchor = anchor
                        }
                        "ln" -> {
                            insideLine = true
                            val w = parser.attr("w")?.toLongOrNull()
                            if (w != null) currentShape?.strokeWidthEmu = w
                            colorTarget = ColorTarget.STROKE
                        }
                        "lnL", "lnR", "lnT", "lnB", "lnTlToBr", "lnBlToTr" -> {
                            if (cellPropertiesDepth > 0 && parser.depth == cellPropertiesDepth + 1) {
                                val border = TableCellBorder(widthEmu = parser.attr("w")?.toLongOrNull()?.takeIf { it >= 0L })
                                // Keep diagonal line fills out of the cell fill; only orthogonal lines are drawn.
                                currentCellBorder = border
                                TableBorderSide.entries.firstOrNull { it.tag == name }?.let { side ->
                                    currentCell?.borders?.set(side, border)
                                }
                                colorTarget = ColorTarget.CELL_BORDER
                            }
                        }
                        "prstDash" -> {
                            val dashVal = parser.attr("val").orEmpty().lowercase(Locale.ROOT)
                            if (insideLine) currentShape?.isDashedStroke = dashVal.isNotEmpty() && dashVal != "solid"
                            currentCellBorder?.dash = dashVal
                        }
                        "noFill" -> {
                            when {
                                insideLine -> {
                                    currentShape?.hasNoStroke = true
                                    currentShape?.strokeColor = null
                                }
                                currentCellBorder != null -> currentCellBorder?.color = Color.TRANSPARENT
                                currentCell != null && cellPropertiesDepth > 0 && parser.depth == cellPropertiesDepth + 1 -> {
                                    currentCell?.fillColor = Color.TRANSPARENT
                                }
                                currentShape != null && !insideTextStyle -> {
                                    currentShape?.hasNoFill = true
                                    currentShape?.fillColor = null
                                }
                            }
                        }
                        "headEnd" -> currentShape?.hasStartArrow = parser.attr("type").orEmpty().let { it.isNotEmpty() && it != "none" }
                        "tailEnd" -> currentShape?.hasEndArrow = parser.attr("type").orEmpty().let { it.isNotEmpty() && it != "none" }
                        "tbl" -> if (currentGraphic != null) currentTable = MutableTable()
                        "tblPr" -> currentTable?.style = TableStyle(
                            firstRow = tableFlag("firstRow"),
                            lastRow = tableFlag("lastRow"),
                            firstCol = tableFlag("firstCol"),
                            lastCol = tableFlag("lastCol"),
                            bandRows = tableFlag("bandRow"),
                            bandCols = tableFlag("bandCol"),
                            accent = themeColors["accent1"]
                        )
                        "gridCol" -> currentTable?.columnWidths?.add(parser.attr("w")?.toLongOrNull() ?: 0L)
                        "tr" -> if (currentTable != null) currentRow = MutableTableRow(height = parser.attr("h")?.toLongOrNull() ?: 0L)
                        "tc" -> if (currentRow != null) {
                            val gridSpan = parser.attr("gridSpan")?.toIntOrNull()?.coerceAtLeast(1) ?: 1
                            val rowSpan = parser.attr("rowSpan")?.toIntOrNull()?.coerceAtLeast(1) ?: 1
                            val hMerge = parser.attr("hMerge").let { it == "1" || it.equals("true", ignoreCase = true) }
                            val vMerge = parser.attr("vMerge").let { it == "1" || it.equals("true", ignoreCase = true) }
                            currentCell = MutableTableCell(
                                gridSpan = gridSpan,
                                rowSpan = rowSpan,
                                isMergedContinuation = hMerge || vMerge
                            )
                        }
                        "tcPr" -> if (currentCell != null) {
                            cellPropertiesDepth = parser.depth
                            currentCell?.verticalAnchor = parseVerticalAnchor(parser.attr("anchor"))
                            colorTarget = ColorTarget.CELL_FILL
                        }
                        "buClr" -> colorTarget = ColorTarget.BULLET
                        "buNone" -> currentParagraphSuppressBullet = true
                        "buChar" -> {
                            val ch = parser.attr("char")
                            if (!ch.isNullOrBlank()) currentParagraphBullet = ch
                        }
                        "buAutoNum" -> {
                            currentParagraphAutoNumType = parser.attr("type") ?: "arabicPeriod"
                        }
                        "solidFill" -> {
                            insideGradientFill = false
                            colorTarget = when {
                                insideBackground -> ColorTarget.BACKGROUND
                                colorTarget == ColorTarget.BULLET -> ColorTarget.BULLET
                                insideTextStyle -> ColorTarget.TEXT
                                insideLine -> ColorTarget.STROKE
                                currentCellBorder != null -> ColorTarget.CELL_BORDER
                                cellPropertiesDepth > 0 && parser.depth == cellPropertiesDepth + 1 -> ColorTarget.CELL_FILL
                                currentShape != null -> ColorTarget.SHAPE_FILL
                                else -> null
                            }
                        }
                        "gradFill" -> {
                            insideGradientFill = true
                            colorTarget = when {
                                insideBackground -> {
                                    bgGradientStops.clear()
                                    ColorTarget.BACKGROUND
                                }
                                cellPropertiesDepth > 0 && parser.depth == cellPropertiesDepth + 1 -> ColorTarget.CELL_FILL
                                currentShape != null && !insideLine && !insideTextStyle -> {
                                    currentShape?.gradientColors?.clear()
                                    ColorTarget.SHAPE_FILL
                                }
                                else -> null
                            }
                        }
                        "lin" -> if (insideGradientFill) {
                            val ang = (parser.attr("ang")?.toLongOrNull() ?: 0L) / 60_000f
                            if (insideBackground) bgGradientAngle = ang
                            else currentShape?.gradientAngle = ang
                        }
                        "srgbClr" -> {
                            val baseColor = parser.attr("val")?.toAndroidColorOrNull()
                            if (baseColor != null) {
                                activeColorBuilder = PendingColorBuilder(baseColor)
                            }
                        }
                        "schemeClr", "prstClr" -> {
                            val key = parser.attr("val")?.trim()?.lowercase(Locale.ROOT)
                            val baseColor = themeColors[key] ?: key.toThemeColorOrNull()
                            if (baseColor != null) {
                                activeColorBuilder = PendingColorBuilder(baseColor)
                            }
                        }
                        "sysClr" -> {
                            val baseColor = parser.attr("lastClr")?.toAndroidColorOrNull()
                                ?: parser.attr("val").toSysColorOrNull()
                            if (baseColor != null) {
                                activeColorBuilder = PendingColorBuilder(baseColor)
                            }
                        }
                        "lumMod" -> activeColorBuilder?.lumMod = (parser.attr("val")?.toFloatOrNull() ?: 100_000f) / 100_000f
                        "lumOff" -> activeColorBuilder?.lumOff = (parser.attr("val")?.toFloatOrNull() ?: 0f) / 100_000f
                        "tint" -> activeColorBuilder?.tint = (parser.attr("val")?.toFloatOrNull() ?: 100_000f) / 100_000f
                        "shade" -> activeColorBuilder?.shade = (parser.attr("val")?.toFloatOrNull() ?: 100_000f) / 100_000f
                        "alpha" -> activeColorBuilder?.alpha = (parser.attr("val")?.toFloatOrNull() ?: 100_000f) / 100_000f
                        "p" -> {
                            currentParagraphRuns = mutableListOf()
                            currentParagraphAlign = null
                            currentParagraphLevel = 0
                            currentParagraphBullet = null
                            currentParagraphSuppressBullet = false
                            currentParagraphAutoNumType = null
                        }
                        "pPr" -> {
                            val algnAttr = parser.attr("algn")
                            if (algnAttr != null) {
                                val parsedAlign = parseTextAlign(algnAttr, currentShape?.placeholderType)
                                currentParagraphAlign = parsedAlign
                                if (currentShape?.textAlign == null) currentShape?.textAlign = parsedAlign
                                currentCell?.textAlign = parsedAlign
                            }
                            currentParagraphLevel = parser.attr("lvl")?.toIntOrNull()?.coerceIn(0, 6) ?: 0
                        }
                        "r", "fld" -> {
                            currentRunText.clear()
                            currentRunStyle = MutableTextRunStyle(
                                fontSize = currentShape?.defaultFontSize ?: currentCell?.fontSize,
                                fontFamily = currentShape?.defaultFontFamily ?: currentCell?.fontFamily,
                                isBold = currentShape?.defaultBold ?: false,
                                isItalic = false,
                                isUnderline = false,
                                color = currentShape?.defaultTextColor ?: currentCell?.textColor
                            )
                        }
                        "rPr", "defRPr", "endParaRPr" -> {
                            insideTextStyle = true
                            insideDefRPr = (name == "defRPr")
                            val runSize = parser.attr("sz")?.toFloatOrNull()?.div(100f)
                            if (runSize != null) {
                                currentRunStyle.fontSize = runSize
                                if (insideDefRPr || currentShape?.defaultFontSize == null) {
                                    currentShape?.defaultFontSize = currentShape?.defaultFontSize ?: runSize
                                }
                                if (insideDefRPr || currentCell?.fontSize == null) {
                                    currentCell?.fontSize = runSize
                                }
                            }
                            val bold = parser.attr("b")
                            if (bold == "1" || bold.equals("true", ignoreCase = true)) {
                                currentRunStyle.isBold = true
                                if (insideDefRPr) currentShape?.defaultBold = true
                            } else if (bold == "0" || bold.equals("false", ignoreCase = true)) {
                                currentRunStyle.isBold = false
                            }
                            val italic = parser.attr("i")
                            if (italic == "1" || italic.equals("true", ignoreCase = true)) {
                                currentRunStyle.isItalic = true
                            }
                            val underline = parser.attr("u")
                            if (!underline.isNullOrBlank() && underline != "none") {
                                currentRunStyle.isUnderline = true
                            }
                        }
                        "latin", "ea", "cs" -> if (insideTextStyle) {
                            val family = parser.attr("typeface")?.let(fontTheme::resolve)
                            if (family != null && (name == "latin" || currentRunStyle.fontFamily == null)) {
                                currentRunStyle.fontFamily = family
                                if (insideDefRPr) {
                                    currentShape?.defaultFontFamily = family
                                    currentCell?.fontFamily = family
                                }
                            }
                        }
                        "blip" -> {
                            val relId = parser.attr("embed") ?: parser.attr("link")
                            if (insideBackground) {
                                bgImageRelId = relId
                            } else if (currentShape != null) {
                                currentShape?.imageRelationshipId = relId
                            }
                        }
                        "svgBlip" -> if (parser.namespace == "http://schemas.microsoft.com/office/drawing/2016/SVG/main") {
                            currentShape?.svgRelationshipId = parser.attr("embed")
                        }
                        "srcRect" -> if (currentShape != null) {
                            val l = (parser.attr("l")?.toFloatOrNull() ?: 0f) / 100_000f
                            val t = (parser.attr("t")?.toFloatOrNull() ?: 0f) / 100_000f
                            val r = (parser.attr("r")?.toFloatOrNull() ?: 0f) / 100_000f
                            val b = (parser.attr("b")?.toFloatOrNull() ?: 0f) / 100_000f
                            if (l > 0f || t > 0f || r > 0f || b > 0f) {
                                currentShape?.cropRect = CropFractions(l, t, r, b)
                            }
                        }
                        "t" -> if (currentShape != null || currentCell != null) captureText = true
                        "br" -> if (currentShape != null || currentCell != null) {
                            currentParagraphRuns += currentRunStyle.toTextRun("\n")
                            appendLineBreak(currentShape?.text ?: currentCell?.text)
                        }
                    }
                }

                XmlPullParser.TEXT -> if (captureText) {
                    val text = parser.text.orEmpty()
                    currentRunText.append(text)
                    (currentShape?.text ?: currentCell?.text)?.append(text)
                }

                XmlPullParser.END_TAG -> {
                    when (name) {
                        "srgbClr", "schemeClr", "prstClr", "sysClr" -> {
                            activeColorBuilder?.build()?.let { commitPendingColor(it) }
                            activeColorBuilder = null
                        }
                        "bg" -> {
                            val bgImg = bgImageRelId?.let { imagesByRelationship[it] }
                            if (bgImg != null) {
                                background = SlideBackground.Image(bgImg)
                            } else if (bgGradientStops.size >= 2) {
                                background = SlideBackground.Gradient(bgGradientStops.toList(), bgGradientAngle)
                            }
                            insideBackground = false
                        }
                        "solidFill", "buClr" -> colorTarget = null
                        "gradFill" -> {
                            insideGradientFill = false
                            colorTarget = null
                        }
                        "custGeom" -> insideCustGeom = false
                        "path" -> if (insideCustGeom) {
                            currentCustomPath?.let { currentShape?.customPaths?.add(it) }
                            currentCustomPath = null
                        }
                        "moveTo" -> if (currentCustomPath != null && currentPathPoints.isNotEmpty()) {
                            val (px, py) = currentPathPoints.first()
                            currentCustomPath?.commands?.add(CustomPathCmd.MoveTo(px, py))
                            currentPathCommand = null
                        }
                        "lnTo" -> if (currentCustomPath != null && currentPathPoints.isNotEmpty()) {
                            val (px, py) = currentPathPoints.first()
                            currentCustomPath?.commands?.add(CustomPathCmd.LineTo(px, py))
                            currentPathCommand = null
                        }
                        "quadBezTo" -> if (currentCustomPath != null && currentPathPoints.size >= 2) {
                            val (x1, y1) = currentPathPoints[0]
                            val (x2, y2) = currentPathPoints[1]
                            currentCustomPath?.commands?.add(CustomPathCmd.QuadTo(x1, y1, x2, y2))
                            currentPathCommand = null
                        }
                        "cubicBezTo" -> if (currentCustomPath != null && currentPathPoints.size >= 3) {
                            val (x1, y1) = currentPathPoints[0]
                            val (x2, y2) = currentPathPoints[1]
                            val (x3, y3) = currentPathPoints[2]
                            currentCustomPath?.commands?.add(CustomPathCmd.CubicTo(x1, y1, x2, y2, x3, y3))
                            currentPathCommand = null
                        }
                        "t" -> captureText = false
                        "r", "fld" -> {
                            if (currentRunText.isNotEmpty()) {
                                currentParagraphRuns += currentRunStyle.toTextRun(currentRunText.toString())
                                currentRunText.clear()
                            }
                        }
                        "p" -> {
                            if (currentRunText.isNotEmpty()) {
                                currentParagraphRuns += currentRunStyle.toTextRun(currentRunText.toString())
                                currentRunText.clear()
                            }
                            val hasNonBlankText = currentParagraphRuns.any { it.text.isNotBlank() }
                            if (hasNonBlankText) {
                                val resolvedBulletPrefix = when {
                                    currentParagraphSuppressBullet -> null
                                    currentParagraphAutoNumType != null -> {
                                        currentParagraphAutoNumIndex += 1
                                        "$currentParagraphAutoNumIndex. "
                                    }
                                    currentParagraphBullet != null -> "${currentParagraphBullet} "
                                    else -> null
                                }
                                val indentPrefix = if (currentParagraphLevel > 0) {
                                    "    ".repeat(currentParagraphLevel)
                                } else {
                                    ""
                                }
                                val prefix = indentPrefix + (resolvedBulletPrefix ?: "")
                                val finalRuns = if (prefix.isNotEmpty()) {
                                    val firstStyle = currentParagraphRuns.first()
                                    listOf(firstStyle.copy(text = prefix)) + currentParagraphRuns
                                } else {
                                    currentParagraphRuns.toList()
                                }
                                val align = currentParagraphAlign
                                    ?: currentShape?.textAlign
                                    ?: currentCell?.textAlign
                                    ?: parseTextAlign(null, currentShape?.placeholderType)
                                val paragraph = TextParagraphData(finalRuns, align)
                                currentShape?.paragraphs?.add(paragraph)
                                currentCell?.paragraphs?.add(paragraph)
                            }
                            if (currentShape != null || currentCell != null) {
                                appendLineBreak(currentShape?.text ?: currentCell?.text)
                            }
                        }
                        "xfrm" -> {
                            insideTransform = false
                            transformTarget = TransformTarget.NONE
                        }
                        "ln" -> {
                            insideLine = false
                            colorTarget = null
                        }
                        "lnL", "lnR", "lnT", "lnB", "lnTlToBr", "lnBlToTr" -> {
                            if (cellPropertiesDepth > 0 && parser.depth == cellPropertiesDepth + 1) {
                                currentCellBorder = null
                                colorTarget = null
                            }
                        }
                        "tcPr" -> {
                            cellPropertiesDepth = 0
                            colorTarget = null
                        }
                        "rPr", "defRPr", "endParaRPr" -> {
                            insideTextStyle = false
                            insideDefRPr = false
                        }
                        "sp", "pic", "cxnSp" -> {
                            val shape = currentShape
                            if (shape != null) {
                                if (isMasterOrLayout && shape.isPlaceholder) {
                                    val spec = shape.toPlaceholderSpec()
                                    spec.keys().forEach { k -> discoveredPlaceholders[k] = spec }
                                } else {
                                    val inherited = shape.resolveInheritedPlaceholder(inheritedPlaceholders)
                                    if (shape.isPlaceholder && !shape.hasExplicitSize && inherited == null) {
                                        val pType = shape.placeholderType?.lowercase(Locale.ROOT).orEmpty()
                                        if (pType == "body" || pType == "obj" || pType.isEmpty()) {
                                            fallbackBodyPlaceholderCounter += 1
                                        }
                                    }
                                    shape.toRenderElement(
                                        imagesByRelationship = imagesByRelationship,
                                        groupStack = groupStack,
                                        slideSize = slideSize,
                                        inherited = inherited,
                                        bodyIndex = fallbackBodyPlaceholderCounter,
                                        fontTheme = fontTheme
                                    )?.let(elements::add)
                                }
                            }
                            currentShape = null
                            captureText = false
                            insideTransform = false
                            insideTextStyle = false
                            insideDefRPr = false
                        }
                        "tc" -> {
                            currentCell?.let { currentRow?.cells?.add(it) }
                            currentCell = null
                        }
                        "tr" -> {
                            currentRow?.let { currentTable?.rows?.add(it) }
                            currentRow = null
                        }
                        "graphicFrame" -> {
                            val table = currentTable
                            val graphic = currentGraphic
                            if (graphic != null) {
                                val frameRect = transformEmuRect(graphic.toRect().withFallback(slideSize), groupStack)
                                val transforms = groupStack.drawingTransforms() + listOfNotNull(
                                    DrawingTransform.create(frameRect, graphic.rotation, graphic.flipH, graphic.flipV, groupStack.scaleRatio())
                                )
                                when {
                                    table != null && table.rows.isNotEmpty() -> {
                                        elements += RenderElement.Table(
                                            rect = frameRect,
                                            rows = table.rows.toList(),
                                            columnWidths = table.columnWidths.toList(),
                                            transforms = transforms,
                                            style = table.style
                                        )
                                    }
                                    !graphic.chartRelId.isNullOrBlank() -> {
                                        val chartElem = parseChartElement(slidePart, graphic.chartRelId!!, frameRect, themeColors)
                                        if (chartElem != null) {
                                            elements += chartElem.copy(transforms = transforms)
                                        }
                                    }
                                    !graphic.diagramDrawingRelId.isNullOrBlank() || !graphic.diagramDataRelId.isNullOrBlank() -> {
                                        val diagElements = parseDiagramElements(
                                            slidePart = slidePart,
                                            drawingRelId = graphic.diagramDrawingRelId,
                                            dataRelId = graphic.diagramDataRelId,
                                            frameRect = frameRect,
                                            slideSize = slideSize,
                                            themeColors = themeColors
                                        )
                                        elements.addAll(diagElements)
                                    }
                                }
                            }
                            currentTable = null
                            currentGraphic = null
                        }
                        "grpSp" -> if (groupStack.isNotEmpty()) groupStack.removeAt(groupStack.lastIndex)
                    }
                }
            }
            event = parser.next()
        }

        return ParsedSlideXml(
            background = background,
            elements = elements,
            placeholders = discoveredPlaceholders,
            showMasterSp = showMasterSp,
            unsupported = unsupported && elements.isEmpty()
        )
    }

    private fun parseChartElement(
        slidePart: PackagePart,
        chartRelId: String,
        rect: EmuRect,
        themeColors: Map<String, Int>
    ): RenderElement.Chart? {
        val rel = runCatching { slidePart.getRelationship(chartRelId) }.getOrNull() ?: return null
        val chartPart = runCatching { slidePart.getRelatedPart(rel) }.getOrNull() ?: return null
        val xmlBytes = readPartBytes(chartPart, MAX_SLIDE_XML_BYTES)

        val parser = Xml.newPullParser()
        parser.setInput(ByteArrayInputStream(xmlBytes), null)

        var chartTitle = ""
        var chartType = ChartKind.BAR
        var horizontal = false
        var stacked = false
        var hole = .5f
        var firstAngle = 0f
        var showLegend = false
        var varyColors: Boolean? = null
        val palette = listOf(0xff4472c4.toInt(), 0xffed7d31.toInt(), 0xffa5a5a5.toInt(),
            0xffffc000.toInt(), 0xff5b9bd5.toInt(), 0xff70ad47.toInt()).mapIndexed { index, fallback ->
            themeColors["accent${index + 1}"] ?: fallback
        }
        var axisPosition: String? = null
        var axisMin: Double? = null
        var axisMax: Double? = null
        var insideValueAxis = false
        var xAxis = ChartAxisBounds()
        var yAxis = ChartAxisBounds()
        val seriesList = mutableListOf<ChartSeriesData>()
        val currentX = mutableMapOf<Int, Float>()
        var insideX = false
        var seriesDepth = -1
        var seriesIndex: Long? = null
        var seriesPropertiesDepth = -1
        var lineDepth = -1
        var pointDepth = -1
        var styledPointIndex: Int? = null
        var pointColor: Int? = null
        val pointColors = mutableMapOf<Int, Int>()
        var seriesColor: Int? = null
        var strokeColor: Int? = null
        var currentSeriesName = ""
        val currentCategories = mutableMapOf<Int, String>()
        val currentValues = mutableMapOf<Int, Float>()
        var categoryCount = 0
        var valueCount = 0
        var pointIndex: Int? = null

        var insideTitle = false
        var insideSer = false
        var insideSerTx = false
        var insideCat = false
        var insideVal = false
        var captureV = false

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            val name = localName(parser.name)
            when (event) {
                XmlPullParser.START_TAG -> {
                    when (name) {
                        "title" -> if (!insideSer && parser.depth == 3) insideTitle = true
                        "legend" -> showLegend = true
                        "varyColors" -> if (!insideSer) varyColors = parser.attr("val") !in listOf("0", "false", "off")
                        "valAx" -> { insideValueAxis = true; axisPosition = null; axisMin = null; axisMax = null }
                        "axPos" -> if (insideValueAxis) axisPosition = parser.attr("val")
                        "min" -> if (insideValueAxis) axisMin = parser.attr("val")?.toDoubleOrNull()?.takeIf { it.isFinite() }
                        "max" -> if (insideValueAxis) axisMax = parser.attr("val")?.toDoubleOrNull()?.takeIf { it.isFinite() }
                        "pieChart", "pie3DChart" -> chartType = ChartKind.PIE
                        "doughnutChart" -> chartType = ChartKind.DOUGHNUT
                        "barDir" -> horizontal = parser.attr("val") == "bar"
                        "grouping" -> stacked = parser.attr("val") == "stacked"
                        "holeSize" -> hole = (parser.attr("val")?.toIntOrNull() ?: 50).coerceIn(10, 90) / 100f
                        "firstSliceAng" -> firstAngle = (parser.attr("val")?.toIntOrNull() ?: 0).mod(360).toFloat()
                        "lineChart", "line3DChart" -> chartType = ChartKind.LINE
                        "areaChart" -> chartType = ChartKind.AREA
                        "scatterChart" -> chartType = ChartKind.SCATTER
                        "barChart", "bar3DChart" -> chartType = ChartKind.BAR
                        "ser" -> {
                            insideSer = true
                            seriesDepth = parser.depth
                            seriesIndex = null
                            seriesColor = null
                            strokeColor = null
                            pointColors.clear()
                            currentX.clear()
                            currentSeriesName = ""
                            currentCategories.clear()
                            currentValues.clear()
                            categoryCount = 0
                            valueCount = 0
                        }
                        "tx" -> if (insideSer) insideSerTx = true
                        "cat" -> if (insideSer) insideCat = true
                        "xVal" -> if (insideSer) insideX = true
                        "dPt" -> if (insideSer && parser.depth == seriesDepth + 1) {
                            pointDepth = parser.depth
                            styledPointIndex = null
                            pointColor = null
                        }
                        "idx" -> when {
                            pointDepth >= 0 && parser.depth == pointDepth + 1 -> {
                                styledPointIndex = parser.attr("val")?.toIntOrNull()?.takeIf { it in 0..511 }
                            }
                            insideSer && parser.depth == seriesDepth + 1 -> {
                                seriesIndex = parser.attr("val")?.toLongOrNull()?.takeIf { it in 0..0xffffffffL }
                            }
                        }
                        "spPr" -> if (insideSer && parser.depth == (if (pointDepth < 0) seriesDepth else pointDepth) + 1) {
                            seriesPropertiesDepth = parser.depth
                        }
                        "ln" -> if (seriesPropertiesDepth >= 0 && parser.depth == seriesPropertiesDepth + 1 && pointDepth < 0) {
                            lineDepth = parser.depth
                        }
                        "solidFill", "noFill" -> if (seriesPropertiesDepth >= 0 && (parser.depth == seriesPropertiesDepth + 1 ||
                            lineDepth >= 0 && parser.depth == lineDepth + 1)
                        ) {
                            val isStroke = lineDepth >= 0 && parser.depth == lineDepth + 1
                            val color = if (name == "noFill") Color.TRANSPARENT else readChartColor(parser, themeColors)
                            if (color != null) when {
                                isStroke -> strokeColor = color
                                pointDepth >= 0 -> pointColor = color
                                else -> seriesColor = color
                            }
                        }
                        "val", "yVal" -> if (insideSer) insideVal = true
                        "pt" -> if (insideCat || insideVal || insideX) pointIndex = parser.attr("idx")?.toIntOrNull()
                        "ptCount" -> {
                            val count = parser.attr("val")?.toIntOrNull()?.coerceIn(0, 512) ?: 0
                            if (insideCat) categoryCount = count
                            if (insideVal) valueCount = count
                        }
                        "v", "t" -> captureV = true
                    }
                }
                XmlPullParser.TEXT -> if (captureV) {
                    val txt = parser.text.orEmpty().trim()
                    if (txt.isNotEmpty()) {
                        when {
                            insideTitle -> chartTitle = if (chartTitle.isEmpty()) txt else "$chartTitle $txt".take(160)
                            insideSerTx -> currentSeriesName = txt.take(80)
                            insideCat -> pointIndex?.takeIf { it in 0..511 }?.let { currentCategories[it] = txt.take(80) }
                            insideX -> pointIndex?.takeIf { it in 0..511 }?.let { index ->
                                txt.toFloatOrNull()?.takeIf { it.isFinite() }?.let { currentX[index] = it }
                            }
                            insideVal -> pointIndex?.takeIf { it in 0..511 }?.let { index ->
                                txt.toFloatOrNull()?.takeIf { it.isFinite() }?.let { currentValues[index] = it }
                            }
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    when (name) {
                        "title" -> insideTitle = false
                        "tx" -> insideSerTx = false
                        "cat" -> insideCat = false
                        "xVal" -> insideX = false
                        "valAx" -> {
                            val bounds = ChartAxisBounds(axisMin, axisMax)
                            if (axisPosition == "b" || axisPosition == "t") xAxis = bounds else yAxis = bounds
                            insideValueAxis = false
                        }
                        "ln" -> if (parser.depth == lineDepth) lineDepth = -1
                        "spPr" -> if (parser.depth == seriesPropertiesDepth) seriesPropertiesDepth = -1
                        "dPt" -> if (parser.depth == pointDepth) {
                            val index = styledPointIndex
                            val color = pointColor
                            if (index != null && color != null) pointColors[index] = color
                            pointDepth = -1
                        }
                        "val", "yVal" -> insideVal = false
                        "pt" -> pointIndex = null
                        "v", "t" -> captureV = false
                        "ser" -> {
                            if (currentValues.isNotEmpty() && seriesList.size < 32) {
                                val count = maxOf(categoryCount, valueCount,
                                    (currentCategories.keys.maxOrNull() ?: -1) + 1, currentValues.keys.max() + 1)
                                seriesList += ChartSeriesData(
                                    name = currentSeriesName.ifBlank { "Series ${seriesList.size + 1}" },
                                    categories = List(count) { currentCategories[it].orEmpty() },
                                    values = List(count) { currentValues[it] ?: Float.NaN },
                                    // Series identity selects the theme accent; iteration still controls stack order.
                                    color = seriesColor ?: palette[((seriesIndex ?: seriesList.size.toLong()) % palette.size).toInt()],
                                    strokeColor = strokeColor,
                                    pointColors = pointColors.toMap(),
                                    xValues = if (currentX.isEmpty()) emptyList() else List(count) { currentX[it] ?: Float.NaN }
                                )
                            }
                            insideSer = false
                        }
                    }
                }
            }
            event = parser.next()
        }

        if (seriesList.isEmpty() && chartTitle.isBlank()) return null
        return RenderElement.Chart(
            rect = rect,
            title = chartTitle,
            kind = chartType,
            series = seriesList,
            horizontal = horizontal,
            stacked = stacked,
            hole = hole,
            firstAngle = firstAngle,
            showLegend = showLegend,
            palette = palette,
            varyColors = varyColors ?: (chartType == ChartKind.PIE || chartType == ChartKind.DOUGHNUT),
            xAxis = xAxis,
            yAxis = yAxis
        )
    }

    private fun readChartColor(parser: XmlPullParser, theme: Map<String, Int>): Int? {
        val depth = parser.depth
        var color: PendingColorBuilder? = null
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType == XmlPullParser.END_TAG && parser.depth == depth) return color?.build()
            if (parser.eventType != XmlPullParser.START_TAG) continue
            val name = localName(parser.name)
            val value = parser.attr("val")
            if (parser.depth == depth + 1) {
                val base = when (name) {
                    "srgbClr", "prstClr" -> value.toAndroidColorOrNull() ?: value.toThemeColorOrNull()
                    "schemeClr" -> theme[value] ?: value.toThemeColorOrNull()
                    "sysClr" -> parser.attr("lastClr").toAndroidColorOrNull()
                    else -> null
                }
                color = base?.let(::PendingColorBuilder)
            } else if (parser.depth == depth + 2) {
                val amount = value?.toIntOrNull()?.div(100_000f) ?: continue
                when (name) {
                    "lumMod" -> color?.lumMod = amount
                    "lumOff" -> color?.lumOff = amount
                    "shade" -> color?.shade = amount
                    "tint" -> color?.tint = amount
                    "alpha" -> color?.alpha = amount
                }
            }
        }
        return null
    }

    private fun parseDiagramElements(
        slidePart: PackagePart,
        drawingRelId: String?,
        dataRelId: String?,
        frameRect: EmuRect,
        slideSize: SlideSize,
        themeColors: Map<String, Int>
    ): List<RenderElement> {
        if (!drawingRelId.isNullOrBlank()) {
            val rel = runCatching { slidePart.getRelationship(drawingRelId) }.getOrNull()
            val drawingPart = rel?.let { runCatching { slidePart.getRelatedPart(it) }.getOrNull() }
            val bytes = drawingPart?.let { readPartBytes(it, MAX_SLIDE_XML_BYTES) }
            if (bytes != null && drawingPart != null) {
                val parsed = parsePptxSlideXml(
                    xmlBytes = bytes,
                    slidePart = drawingPart,
                    imagesByRelationship = extractPptxImages(drawingPart),
                    slideSize = slideSize,
                    themeColors = themeColors,
                    inheritedPlaceholders = emptyMap(),
                    isMasterOrLayout = false
                )
                if (parsed.elements.isNotEmpty()) {
                    return parsed.elements.map { elem ->
                        offsetElementRect(elem, frameRect.x, frameRect.y)
                    }
                }
            }
        }

        if (!dataRelId.isNullOrBlank()) {
            val rel = runCatching { slidePart.getRelationship(dataRelId) }.getOrNull()
            val dataPart = rel?.let { runCatching { slidePart.getRelatedPart(it) }.getOrNull() }
            val bytes = dataPart?.let { readPartBytes(it, MAX_SLIDE_XML_BYTES) }
            if (bytes != null) {
                val nodes = mutableListOf<String>()
                runCatching {
                    val parser = Xml.newPullParser()
                    parser.setInput(ByteArrayInputStream(bytes), null)
                    var currentNode = StringBuilder()
                    var inT = false
                    var ev = parser.eventType
                    while (ev != XmlPullParser.END_DOCUMENT) {
                        val tag = localName(parser.name)
                        when (ev) {
                            XmlPullParser.START_TAG -> {
                                if (tag == "pt") currentNode = StringBuilder()
                                else if (tag == "t") inT = true
                            }
                            XmlPullParser.TEXT -> if (inT) {
                                currentNode.append(parser.text.orEmpty())
                            }
                            XmlPullParser.END_TAG -> {
                                if (tag == "t") inT = false
                                else if (tag == "pt") {
                                    val clean = currentNode.toString().trim()
                                    if (clean.isNotEmpty()) nodes.add(clean)
                                }
                            }
                        }
                        ev = parser.next()
                    }
                }
                if (nodes.isNotEmpty()) {
                    val cols = nodes.size.coerceIn(1, 4)
                    val rows = ((nodes.size + cols - 1) / cols).coerceAtLeast(1)
                    val gapX = frameRect.width / 30
                    val gapY = frameRect.height / 20
                    val itemW = ((frameRect.width - gapX * (cols - 1)) / cols).coerceAtLeast(1L)
                    val itemH = ((frameRect.height - gapY * (rows - 1)) / rows).coerceAtLeast(1L)
                    val accent = themeColors["accent1"] ?: Color.rgb(68, 114, 196)
                    return nodes.mapIndexed { idx, label ->
                        val c = idx % cols
                        val r = idx / cols
                        val nodeRect = EmuRect(
                            x = frameRect.x + c * (itemW + gapX),
                            y = frameRect.y + r * (itemH + gapY),
                            width = itemW,
                            height = itemH
                        )
                        RenderElement.ShapeWithText(
                            rect = nodeRect,
                            fillColor = accent,
                            preset = "roundRect",
                            text = label,
                            paragraphs = listOf(
                                TextParagraphData(
                                    runs = listOf(
                                        TextRunData(
                                            text = label,
                                            fontSize = 16f,
                                            isBold = true,
                                            color = Color.WHITE
                                        )
                                    ),
                                    align = TextAlignMode.CENTER
                                )
                            ),
                            verticalAnchor = VerticalAnchor.CENTER
                        )
                    }
                }
            }
        }

        return emptyList()
    }

    private fun offsetElementRect(element: RenderElement, dx: Long, dy: Long): RenderElement {
        if (dx == 0L && dy == 0L) return element
        val shifted = element.rect.copy(x = (element.rect.x + dx).coerceAtLeast(0L), y = (element.rect.y + dy).coerceAtLeast(0L))
        return when (element) {
            is RenderElement.ShapeWithText -> element.copy(rect = shifted)
            is RenderElement.Image -> element.copy(rect = shifted)
            is RenderElement.Connector -> element.copy(rect = shifted)
            is RenderElement.Table -> element.copy(rect = shifted)
            is RenderElement.Chart -> element.copy(rect = shifted)
        }
    }

    private fun MutableRenderShape.toPlaceholderSpec(): PlaceholderSpec {
        return PlaceholderSpec(
            type = placeholderType?.lowercase(Locale.ROOT),
            idx = placeholderIdx,
            rect = if (hasExplicitSize) EmuRect(x, y, width, height) else null,
            fontSize = defaultFontSize,
            fontFamily = defaultFontFamily,
            textColor = defaultTextColor,
            textAlign = textAlign,
            verticalAnchor = verticalAnchor
        )
    }

    private fun MutableRenderShape.resolveInheritedPlaceholder(
        inheritedPlaceholders: Map<String, PlaceholderSpec>
    ): PlaceholderSpec? {
        if (!isPlaceholder) return null
        val idxKey = placeholderIdx?.let { "idx:$it" }
        val typeKey = placeholderType?.lowercase(Locale.ROOT)?.let { "type:$it" }
        val byIdx = idxKey?.let { inheritedPlaceholders[it] }
        val byType = typeKey?.let { inheritedPlaceholders[it] }
        return when {
            byIdx != null && byType != null -> byIdx.mergeWithFallback(byType)
            byIdx != null -> byIdx
            byType != null -> byType
            placeholderType == null && placeholderIdx != null -> inheritedPlaceholders["type:body"]
            else -> null
        }
    }

    private fun MutableRenderShape.toRenderElement(
        imagesByRelationship: Map<String, ImagePayload>,
        groupStack: List<MutableGroupTransform>,
        slideSize: SlideSize,
        inherited: PlaceholderSpec?,
        bodyIndex: Int,
        fontTheme: PptxFontTheme
    ): RenderElement? {
        val rawRect = when {
            hasExplicitSize -> EmuRect(
                x = x.coerceAtLeast(0L),
                y = y.coerceAtLeast(0L),
                width = width,
                height = height
            )
            inherited?.rect != null -> inherited.rect
            isPlaceholder -> defaultPlaceholderRect(placeholderType, placeholderIdx, slideSize, bodyIndex)
            else -> EmuRect(
                x = x.coerceAtLeast(0L),
                y = y.coerceAtLeast(0L),
                width = width,
                height = height
            ).withFallback(slideSize)
        }

        val rect = transformEmuRect(rawRect, groupStack)
        val transforms = groupStack.drawingTransforms() + listOfNotNull(DrawingTransform.create(rect, rotationDeg, flipH, flipV, groupStack.scaleRatio()))

        val presetLower = shapePreset?.lowercase(Locale.ROOT).orEmpty()
        val isLineShape = kind == MutableRenderKind.CONNECTOR ||
            presetLower == "line" ||
            presetLower.startsWith("straightconnector") ||
            presetLower.startsWith("bentconnector") ||
            presetLower.startsWith("curvedconnector")

        if (isLineShape && normalizeText(text.toString()).isBlank() && imageRelationshipId == null) {
            if (hasNoStroke && strokeColor == null) return null
            return RenderElement.Connector(
                rect = rect,
                color = strokeColor ?: fillColor ?: Color.rgb(80, 80, 80),
                strokeWidthEmu = (strokeWidthEmu ?: 18_000L).coerceAtLeast(9_525L),
                hasStartArrow = hasStartArrow,
                hasEndArrow = hasEndArrow,
                isDashed = isDashedStroke,
                transforms = transforms
            )
        }

        if (kind == MutableRenderKind.PICTURE) {
            val raster = imageRelationshipId?.let(imagesByRelationship::get)
            val svg = svgRelationshipId?.let(imagesByRelationship::get)?.takeIf { it.contentType == "image/svg+xml" }
            val payload = svg ?: raster ?: return null
            return RenderElement.Image(
                rect = rect,
                image = payload,
                crop = cropRect,
                fallbackImage = if (svg != null) raster else null,
                strokeColor = if (hasNoStroke) null else strokeColor,
                strokeWidthEmu = strokeWidthEmu,
                transforms = transforms
            )
        }

        val shapeImagePayload = imageRelationshipId?.let(imagesByRelationship::get)
        val cleanText = normalizeText(text.toString())
        val effectiveFill = if (hasNoFill) null else fillColor
        val effectiveGradient = if (hasNoFill || gradientColors.size < 2) emptyList() else gradientColors.toList()
        val effectiveStroke = if (hasNoStroke) null else strokeColor

        if (cleanText.isBlank() &&
            effectiveFill == null &&
            effectiveGradient.isEmpty() &&
            effectiveStroke == null &&
            shapeImagePayload == null
        ) {
            return null
        }

        val resolvedPlaceholderType = placeholderType ?: inherited?.type
        val resolvedFontSize = defaultFontSize
            ?: inherited?.fontSize
            ?: defaultFontSize(resolvedPlaceholderType, rect.height)
        val resolvedTextColor = defaultTextColor
            ?: inherited?.textColor
            ?: defaultContrastTextColor(effectiveFill ?: effectiveGradient.firstOrNull())
        val resolvedAlign = textAlign
            ?: inherited?.textAlign
            ?: parseTextAlign(null, resolvedPlaceholderType)
        val resolvedVerticalAnchor = verticalAnchor
            ?: inherited?.verticalAnchor
            ?: defaultVerticalAnchor(resolvedPlaceholderType, shapePreset)

        val resolvedFamily = defaultFontFamily ?: inherited?.fontFamily
            ?: fontTheme.defaultFamily(isTitlePlaceholder(resolvedPlaceholderType))
        return RenderElement.ShapeWithText(
            rect = rect,
            fillColor = effectiveFill,
            gradientColors = effectiveGradient,
            gradientAngle = gradientAngle,
            backgroundImage = shapeImagePayload,
            preset = shapePreset,
            adjustValue = adjustValue,
            customPaths = customPaths.toList(),
            strokeColor = effectiveStroke,
            strokeWidthEmu = strokeWidthEmu,
            isDashedStroke = isDashedStroke,
            text = cleanText,
            paragraphs = paragraphs.map { paragraph ->
                paragraph.copy(runs = paragraph.runs.map { run ->
                    if (run.fontFamily == null) run.copy(fontFamily = resolvedFamily) else run
                })
            },
            fontSize = resolvedFontSize,
            fontFamily = resolvedFamily,
            isBold = defaultBold || isTitlePlaceholder(resolvedPlaceholderType),
            textColor = resolvedTextColor,
            align = resolvedAlign,
            verticalAnchor = resolvedVerticalAnchor,
            transforms = transforms
        )
    }

    private fun renderExtractionToBitmap(
        extraction: SlideExtraction,
        position: Int,
        targetWidth: Int,
        targetHeight: Int
    ): Bitmap {
        val slideAspect = (extraction.slideWidthEmu.toFloat() / extraction.slideHeightEmu.coerceAtLeast(1L).toFloat())
            .takeIf { it.isFinite() && it > 0.2f } ?: (16f / 9f)
        val outWidth = targetWidth
        val outHeight = (outWidth / slideAspect).roundToInt().coerceIn(240, targetHeight * 2)

        val bitmap = Bitmap.createBitmap(outWidth, outHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)

        return try {
            drawSlideBackground(canvas, extraction.background, outWidth, outHeight)
            if (extraction.unsupported && extraction.elements.isEmpty()) {
                drawUnsupportedContent(canvas, position, outWidth, outHeight)
                return bitmap
            }

            extraction.elements.forEach { element ->
                val rect = scaleEmuRect(
                    rect = element.rect,
                    sourceWidthEmu = extraction.slideWidthEmu,
                    sourceHeightEmu = extraction.slideHeightEmu,
                    targetWidth = outWidth,
                    targetHeight = outHeight
                )
                if (rect.width() < 0.5f && rect.height() < 0.5f) return@forEach

                val saved = if (element.transforms.isNotEmpty()) canvas.save() else null
                try {
                    for (transform in element.transforms) {
                        val pivot = scaleEmuRect(transform.rect, extraction.slideWidthEmu, extraction.slideHeightEmu, outWidth, outHeight)
                        val x = pivot.centerX()
                        val y = pivot.centerY()
                        if (transform.rotation != 0f) {
                            // Conjugate the local rotation into the flattened pixel space.
                            val ratio = (transform.scaleRatio * outWidth * extraction.slideHeightEmu /
                                (outHeight.toDouble() * extraction.slideWidthEmu)).toFloat()
                            if (ratio.isFinite() && ratio > 0f) {
                                canvas.scale(ratio, 1f, x, y)
                                canvas.rotate(transform.rotation, x, y)
                                canvas.scale(1f / ratio, 1f, x, y)
                            }
                        }
                        if (transform.flipH || transform.flipV) canvas.scale(
                            if (transform.flipH) -1f else 1f, if (transform.flipV) -1f else 1f, x, y
                        )
                    }
                    when (element) {
                    is RenderElement.Connector -> runCatching {
                        drawConnector(canvas, rect, element, outWidth)
                    }
                    is RenderElement.Image -> runCatching {
                        drawImageElement(canvas, rect, element, outWidth)
                    }
                    is RenderElement.ShapeWithText -> runCatching {
                        drawShapeWithText(canvas, rect, element, outWidth)
                    }
                    is RenderElement.Table -> runCatching {
                        drawTable(canvas, rect, element, outWidth)
                    }
                    is RenderElement.Chart -> runCatching {
                        drawChart(canvas, rect, element, outWidth)
                    }
                    }
                } finally {
                    if (saved != null) canvas.restoreToCount(saved)
                }
            }

            if (extraction.elements.isEmpty() && extraction.background is SlideBackground.Solid &&
                extraction.background.color == Color.WHITE
            ) {
                drawUnsupportedContent(canvas, position, outWidth, outHeight)
            }
            bitmap
        } catch (throwable: Throwable) {
            bitmap.recycle()
            throw throwable
        }
    }

    private fun drawSlideBackground(
        canvas: Canvas,
        background: SlideBackground?,
        width: Int,
        height: Int
    ) {
        val fullRect = RectF(0f, 0f, width.toFloat(), height.toFloat())
        when (background) {
            is SlideBackground.Solid -> canvas.drawColor(background.color)
            is SlideBackground.Gradient -> {
                if (background.colors.size >= 2) {
                    val rad = Math.toRadians(background.angleDeg.toDouble())
                    val cx = width / 2f
                    val cy = height / 2f
                    val dx = (cos(rad) * cx).toFloat()
                    val dy = (sin(rad) * cy).toFloat()
                    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        shader = LinearGradient(
                            cx - dx,
                            cy - dy,
                            cx + dx,
                            cy + dy,
                            background.colors.toIntArray(),
                            null,
                            Shader.TileMode.CLAMP
                        )
                        style = Paint.Style.FILL
                    }
                    canvas.drawRect(fullRect, paint)
                } else {
                    canvas.drawColor(background.colors.firstOrNull() ?: Color.WHITE)
                }
            }
            is SlideBackground.Image -> {
                canvas.drawColor(Color.WHITE)
                drawImagePayload(canvas, fullRect, background.image, null)
            }
            null -> canvas.drawColor(Color.WHITE)
        }
    }

    private fun renderUnsupportedSlide(
        position: Int,
        targetWidth: Int,
        targetHeight: Int,
        detail: String
    ): Bitmap {
        val bitmap = Bitmap.createBitmap(targetWidth, targetHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)
        drawUnsupportedContent(canvas, position, targetWidth, targetHeight, detail)
        return bitmap
    }

    private fun drawUnsupportedContent(
        canvas: Canvas,
        position: Int,
        targetWidth: Int,
        targetHeight: Int,
        detail: String = "Blank Slide"
    ) {
        val rect = RectF(
            targetWidth * 0.08f,
            targetHeight * 0.34f,
            targetWidth * 0.92f,
            targetHeight * 0.66f
        )
        val panelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(248, 245, 237)
            style = Paint.Style.FILL
        }
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(224, 211, 176)
            style = Paint.Style.STROKE
            strokeWidth = 2f
        }
        canvas.drawRoundRect(rect, 28f, 28f, panelPaint)
        canvas.drawRoundRect(rect, 28f, 28f, strokePaint)
        drawCenteredText(
            canvas = canvas,
            text = "Slide ${position + 1}",
            y = rect.top + rect.height() * 0.38f,
            targetWidth = targetWidth,
            textSize = 30f,
            color = Color.rgb(20, 20, 20),
            bold = true
        )
        drawCenteredText(
            canvas = canvas,
            text = detail,
            y = rect.top + rect.height() * 0.58f,
            targetWidth = targetWidth,
            textSize = 20f,
            color = Color.rgb(86, 76, 58),
            bold = false
        )
    }

    private fun drawCenteredText(
        canvas: Canvas,
        text: String,
        y: Float,
        targetWidth: Int,
        textSize: Float,
        color: Int,
        bold: Boolean
    ) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            this.color = color
            this.textSize = textSize * (targetWidth / 1080f).coerceIn(0.75f, 1.6f)
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.DEFAULT, if (bold) Typeface.BOLD else Typeface.NORMAL)
        }
        canvas.drawText(text, targetWidth / 2f, y, paint)
    }

    private fun drawShapeWithText(
        canvas: Canvas,
        rect: RectF,
        element: RenderElement.ShapeWithText,
        targetWidth: Int
    ) {
        val shapePath = buildShapePath(rect, element.preset, element.adjustValue, element.customPaths)

        if (element.backgroundImage != null) {
            canvas.save()
            canvas.clipPath(shapePath)
            drawImagePayload(canvas, rect, element.backgroundImage, null)
            canvas.restore()
        } else if (element.gradientColors.size >= 2) {
            val rad = Math.toRadians(element.gradientAngle.toDouble())
            val cx = rect.centerX()
            val cy = rect.centerY()
            val dx = (cos(rad) * (rect.width() / 2f)).toFloat()
            val dy = (sin(rad) * (rect.height() / 2f)).toFloat()
            val gradPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = LinearGradient(
                    cx - dx,
                    cy - dy,
                    cx + dx,
                    cy + dy,
                    element.gradientColors.toIntArray(),
                    null,
                    Shader.TileMode.CLAMP
                )
                style = Paint.Style.FILL
            }
            canvas.drawPath(shapePath, gradPaint)
        } else if (element.fillColor != null && element.fillColor != Color.TRANSPARENT) {
            val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = element.fillColor
                style = Paint.Style.FILL
            }
            canvas.drawPath(shapePath, fillPaint)
        }

        element.strokeColor?.let { stroke ->
            val strokePx = (((element.strokeWidthEmu ?: 12_700L).toFloat() / DEFAULT_SLIDE_WIDTH_EMU.toFloat()) * targetWidth)
                .coerceIn(1.5f, 16f)
            val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = stroke
                style = Paint.Style.STROKE
                strokeWidth = strokePx
                if (element.isDashedStroke) {
                    pathEffect = DashPathEffect(floatArrayOf(strokePx * 3f, strokePx * 2f), 0f)
                }
            }
            canvas.drawPath(shapePath, strokePaint)
        }

        if (element.text.isNotBlank() || element.paragraphs.isNotEmpty()) {
            val padX = (rect.width() * 0.03f).coerceIn(6f, 22f)
            val padY = (rect.height() * 0.04f).coerceIn(4f, 18f)
            val textRect = if (rect.width() > padX * 2.5f && rect.height() > padY * 2.5f) {
                RectF(rect.left + padX, rect.top + padY, rect.right - padX, rect.bottom - padY)
            } else {
                rect
            }

            drawParagraphsWithStaticLayout(
                canvas = canvas,
                rect = textRect,
                paragraphs = element.paragraphs.ifEmpty {
                    listOf(
                        TextParagraphData(
                            runs = listOf(
                                TextRunData(
                                    text = element.text,
                                    fontSize = element.fontSize,
                                    fontFamily = element.fontFamily,
                                    isBold = element.isBold,
                                    color = element.textColor
                                )
                            ),
                            align = element.align
                        )
                    )
                },
                defaultFontSize = element.fontSize,
                defaultColor = element.textColor,
                verticalAnchor = element.verticalAnchor,
                targetWidth = targetWidth
            )
        }
    }

    private fun buildShapePath(
        rect: RectF,
        preset: String?,
        adjustValue: Float?,
        customPaths: List<MutableCustomPath>
    ): Path {
        if (customPaths.isNotEmpty()) {
            val path = Path()
            for (custom in customPaths) {
                val sx = rect.width() / custom.width.coerceAtLeast(1f)
                val sy = rect.height() / custom.height.coerceAtLeast(1f)
                for (cmd in custom.commands) {
                    when (cmd) {
                        is CustomPathCmd.MoveTo -> path.moveTo(rect.left + cmd.x * sx, rect.top + cmd.y * sy)
                        is CustomPathCmd.LineTo -> path.lineTo(rect.left + cmd.x * sx, rect.top + cmd.y * sy)
                        is CustomPathCmd.QuadTo -> path.quadTo(
                            rect.left + cmd.x1 * sx,
                            rect.top + cmd.y1 * sy,
                            rect.left + cmd.x2 * sx,
                            rect.top + cmd.y2 * sy
                        )
                        is CustomPathCmd.CubicTo -> path.cubicTo(
                            rect.left + cmd.x1 * sx,
                            rect.top + cmd.y1 * sy,
                            rect.left + cmd.x2 * sx,
                            rect.top + cmd.y2 * sy,
                            rect.left + cmd.x3 * sx,
                            rect.top + cmd.y3 * sy
                        )
                        CustomPathCmd.Close -> path.close()
                    }
                }
            }
            return path
        }

        val path = Path()
        val p = preset?.lowercase(Locale.ROOT).orEmpty()
        when (p) {
            "ellipse", "oval" -> path.addOval(rect, Path.Direction.CW)
            "roundrect", "round1rect", "round2samerect", "sniproundrect" -> {
                val minSide = min(rect.width(), rect.height())
                val radius = (minSide * (adjustValue ?: 0.166f).coerceIn(0.02f, 0.5f))
                path.addRoundRect(rect, radius, radius, Path.Direction.CW)
            }
            "triangle", "isoscelestriangle" -> {
                path.moveTo(rect.centerX(), rect.top)
                path.lineTo(rect.right, rect.bottom)
                path.lineTo(rect.left, rect.bottom)
                path.close()
            }
            "rttriangle" -> {
                path.moveTo(rect.left, rect.top)
                path.lineTo(rect.right, rect.bottom)
                path.lineTo(rect.left, rect.bottom)
                path.close()
            }
            "diamond" -> {
                path.moveTo(rect.centerX(), rect.top)
                path.lineTo(rect.right, rect.centerY())
                path.lineTo(rect.centerX(), rect.bottom)
                path.lineTo(rect.left, rect.centerY())
                path.close()
            }
            "parallelogram" -> {
                val offset = rect.width() * 0.2f
                path.moveTo(rect.left + offset, rect.top)
                path.lineTo(rect.right, rect.top)
                path.lineTo(rect.right - offset, rect.bottom)
                path.lineTo(rect.left, rect.bottom)
                path.close()
            }
            "trapezoid" -> {
                val offset = rect.width() * 0.18f
                path.moveTo(rect.left + offset, rect.top)
                path.lineTo(rect.right - offset, rect.top)
                path.lineTo(rect.right, rect.bottom)
                path.lineTo(rect.left, rect.bottom)
                path.close()
            }
            "hexagon" -> {
                val dx = rect.width() * 0.22f
                path.moveTo(rect.left + dx, rect.top)
                path.lineTo(rect.right - dx, rect.top)
                path.lineTo(rect.right, rect.centerY())
                path.lineTo(rect.right - dx, rect.bottom)
                path.lineTo(rect.left + dx, rect.bottom)
                path.lineTo(rect.left, rect.centerY())
                path.close()
            }
            "chevron", "homeplate" -> {
                val tip = min(rect.width() * 0.25f, rect.height() * 0.45f)
                path.moveTo(rect.left, rect.top)
                path.lineTo(rect.right - tip, rect.top)
                path.lineTo(rect.right, rect.centerY())
                path.lineTo(rect.right - tip, rect.bottom)
                path.lineTo(rect.left, rect.bottom)
                if (p == "chevron") {
                    path.lineTo(rect.left + tip * 0.65f, rect.centerY())
                }
                path.close()
            }
            "rightarrow", "notchedrightarrow" -> {
                val headW = min(rect.width() * 0.35f, rect.height() * 0.8f)
                val shaftInset = rect.height() * 0.25f
                path.moveTo(rect.left, rect.top + shaftInset)
                path.lineTo(rect.right - headW, rect.top + shaftInset)
                path.lineTo(rect.right - headW, rect.top)
                path.lineTo(rect.right, rect.centerY())
                path.lineTo(rect.right - headW, rect.bottom)
                path.lineTo(rect.right - headW, rect.bottom - shaftInset)
                path.lineTo(rect.left, rect.bottom - shaftInset)
                path.close()
            }
            else -> path.addRect(rect, Path.Direction.CW)
        }
        return path
    }

    private fun drawConnector(canvas: Canvas, rect: RectF, element: RenderElement.Connector, targetWidth: Int) {
        val connectorStrokeWidth = ((element.strokeWidthEmu / DEFAULT_SLIDE_WIDTH_EMU.toFloat()) * targetWidth)
            .coerceIn(2f, 16f)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = element.color
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeWidth = connectorStrokeWidth
            if (element.isDashed) {
                pathEffect = DashPathEffect(floatArrayOf(connectorStrokeWidth * 3f, connectorStrokeWidth * 2f), 0f)
            }
        }
        val startX = if (element.flipH) rect.right else rect.left
        val endX = if (element.flipH) rect.left else rect.right
        val startY = if (element.flipV) rect.bottom else rect.top
        val endY = if (element.flipV) rect.top else rect.bottom

        canvas.drawLine(startX, startY, endX, endY, paint)
        if (element.hasStartArrow) drawArrowHead(canvas, endX, endY, startX, startY, element.color, connectorStrokeWidth)
        if (element.hasEndArrow) drawArrowHead(canvas, startX, startY, endX, endY, element.color, connectorStrokeWidth)
    }

    private fun drawArrowHead(
        canvas: Canvas,
        fromX: Float,
        fromY: Float,
        tipX: Float,
        tipY: Float,
        color: Int,
        strokeWidth: Float
    ) {
        val angle = atan2((tipY - fromY).toDouble(), (tipX - fromX).toDouble())
        val length = (strokeWidth * 4.5f).coerceIn(10f, 32f)
        val spread = 0.52
        val p1x = tipX - (length * cos(angle - spread)).toFloat()
        val p1y = tipY - (length * sin(angle - spread)).toFloat()
        val p2x = tipX - (length * cos(angle + spread)).toFloat()
        val p2y = tipY - (length * sin(angle + spread)).toFloat()
        val path = Path().apply {
            moveTo(tipX, tipY)
            lineTo(p1x, p1y)
            lineTo(p2x, p2y)
            close()
        }
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.FILL
        }
        canvas.drawPath(path, paint)
    }

    private fun drawTable(canvas: Canvas, rect: RectF, element: RenderElement.Table, targetWidth: Int) {
        val rows = element.rows
        if (rows.isEmpty()) return
        val columnCount = rows.maxOfOrNull { it.cells.size }?.coerceAtLeast(1) ?: 1
        val totalColumnWidth = element.columnWidths.takeIf { it.size >= columnCount }?.sum()?.takeIf { it > 0L }
        val fallbackColumnWidth = rect.width() / columnCount
        val totalRowHeight = rows.sumOf { it.height.coerceAtLeast(0L) }.takeIf { it > 0L }

        val colWidthsPx = FloatArray(columnCount) { colIdx ->
            if (totalColumnWidth != null) {
                rect.width() * ((element.columnWidths.getOrNull(colIdx) ?: 0L).coerceAtLeast(1L).toFloat() / totalColumnWidth.toFloat())
            } else {
                fallbackColumnWidth
            }
        }
        val rowHeightsPx = FloatArray(rows.size) { rowIdx ->
            if (totalRowHeight != null) {
                rect.height() * (rows[rowIdx].height.coerceAtLeast(1L).toFloat() / totalRowHeight.toFloat())
            } else {
                rect.height() / rows.size
            }
        }

        val xEdges = FloatArray(columnCount + 1).apply {
            this[0] = rect.left
            for (i in colWidthsPx.indices) this[i + 1] = this[i] + colWidthsPx[i]
        }
        val yEdges = FloatArray(rows.size + 1).apply {
            this[0] = rect.top
            for (i in rowHeightsPx.indices) this[i + 1] = this[i] + rowHeightsPx[i]
        }

        // Two rolling rows track the owning cell of each slot without a dense copy of the grid.
        fun forEachGridRow(visit: (Int, Array<TableCellPlacement?>, Array<TableCellPlacement?>) -> Unit) {
            var above = arrayOfNulls<TableCellPlacement>(columnCount)
            var current = arrayOfNulls<TableCellPlacement>(columnCount)
            for ((rowIndex, row) in rows.withIndex()) {
                var column = 0
                while (column < columnCount) {
                    val carried = above[column]?.takeIf { it.endRow > rowIndex }
                    val cell = row.cells.getOrNull(column)
                    val placement = carried ?: if (cell?.isMergedContinuation == true) null else TableCellPlacement(
                        cell, rowIndex, column,
                        rowIndex + (cell?.rowSpan ?: 1).coerceIn(1, rows.size - rowIndex),
                        column + (cell?.gridSpan ?: 1).coerceIn(1, columnCount - column)
                    )
                    val end = placement?.endCol ?: (column + 1)
                    while (column < end) current[column++] = placement
                }
                visit(rowIndex, above, current)
                val swap = above
                above = current
                current = swap
            }
        }

        val style = element.style
        val headerFill = style.accent?.let { PendingColorBuilder(it).apply { tint = .20f }.build() }
            ?: Color.rgb(226, 232, 240)
        val bandFill = style.accent?.let { PendingColorBuilder(it).apply { tint = .06f }.build() }
            ?: Color.rgb(248, 250, 252)
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        forEachGridRow { row, _, slots ->
            for (column in slots.indices) {
                val placement = slots[column] ?: continue
                if (placement.row != row || placement.col != column) continue
                val cell = placement.cell
                val isHeader = style.isHeader(row, column, rows.lastIndex, slots.lastIndex)
                val resolvedFill = cell?.fillColor ?: when {
                    isHeader -> headerFill
                    style.isBanded(row, column) -> bandFill
                    style.legacy -> Color.TRANSPARENT
                    else -> Color.WHITE
                }
                val cellRect = RectF(xEdges[column], yEdges[row], xEdges[placement.endCol], yEdges[placement.endRow])
                if (Color.alpha(resolvedFill) != 0) {
                    fillPaint.color = resolvedFill
                    canvas.drawRect(cellRect, fillPaint)
                }

                cell?.let { tableCell ->
                    val defaultCellColor = tableCell.textColor
                        ?: defaultContrastTextColor(resolvedFill)
                    drawParagraphsWithStaticLayout(
                        canvas = canvas,
                        rect = RectF(cellRect.left + 8f, cellRect.top + 6f, cellRect.right - 8f, cellRect.bottom - 6f),
                        paragraphs = tableCell.paragraphs.ifEmpty {
                            val clean = normalizeText(tableCell.text.toString())
                            if (clean.isBlank()) {
                                emptyList()
                            } else {
                                listOf(
                                    TextParagraphData(
                                        runs = listOf(
                                            TextRunData(
                                                text = clean,
                                                fontSize = tableCell.fontSize ?: 13f,
                                                isBold = isHeader,
                                                color = defaultCellColor
                                            )
                                        ),
                                        align = tableCell.textAlign
                                    )
                                )
                            }
                        },
                        defaultFontSize = tableCell.fontSize ?: 13f,
                        defaultColor = defaultCellColor,
                        verticalAnchor = tableCell.verticalAnchor ?: VerticalAnchor.CENTER,
                        targetWidth = targetWidth
                    )
                }
            }
        }

        fun borderAt(owner: TableCellPlacement?, row: Int, col: Int, side: TableBorderSide): TableCellBorder? {
            if (owner == null) return null
            if (style.legacy) return rows[row].cells.getOrNull(col)?.borders?.get(side)
            return owner.cell?.borders?.get(side) ?: rows[row].cells.getOrNull(col)
                ?.takeIf { it.isMergedContinuation }?.borders?.get(side)
        }

        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.style = Paint.Style.STROKE }
        val emuToPx = rect.width() / element.rect.width.coerceAtLeast(1L)
        fun widthOf(border: TableCellBorder?) = border?.widthEmu?.let { (it * emuToPx).coerceIn(1f, 64f) } ?: 1.5f

        fun drawEdge(x1: Float, y1: Float, x2: Float, y2: Float, first: TableCellBorder?, second: TableCellBorder?) {
            // A visible authored edge beats a hidden one; both beat the fallback grid.
            val border = when {
                first?.isVisible == true && second?.isVisible == true -> if (widthOf(first) >= widthOf(second)) first else second
                second?.isVisible == true -> second
                else -> first ?: second
            }
            if (border?.isVisible == false || (border == null && style.legacy)) return
            val width = widthOf(border)
            borderPaint.color = border?.color ?: Color.rgb(203, 213, 225)
            borderPaint.strokeWidth = width
            val dash = when (border?.dash) {
                "dot", "sysdot" -> floatArrayOf(width, 2f * width)
                "dash", "sysdash" -> floatArrayOf(3f * width, 2f * width)
                "lgdash" -> floatArrayOf(6f * width, 2f * width)
                "dashdot", "sysdashdot", "lgdashdot" -> floatArrayOf(4f * width, 2f * width, width, 2f * width)
                "sysdashdotdot", "lgdashdotdot" -> floatArrayOf(4f * width, 2f * width, width, 2f * width, width, 2f * width)
                else -> null
            }
            val offset = if (x1 == x2) y1 - rect.top else x1 - rect.left
            borderPaint.pathEffect = dash?.let { DashPathEffect(it, offset % it.sum()) }
            canvas.drawLine(x1, y1, x2, y2, borderPaint)
        }

        // Draw shared edges once, after all fills, and never draw a seam within a merge.
        forEachGridRow { row, above, slots ->
            for (column in 0..columnCount) {
                val left = slots.getOrNull(column - 1)
                val right = slots.getOrNull(column)
                if (left !== right) drawEdge(
                    xEdges[column], yEdges[row], xEdges[column], yEdges[row + 1],
                    borderAt(left, row, column - 1, TableBorderSide.RIGHT),
                    borderAt(right, row, column, TableBorderSide.LEFT)
                )
                if (column == columnCount) continue
                val top = above[column]
                if (top !== right) drawEdge(
                    xEdges[column], yEdges[row], xEdges[column + 1], yEdges[row],
                    borderAt(top, row - 1, column, TableBorderSide.BOTTOM),
                    borderAt(right, row, column, TableBorderSide.TOP)
                )
                if (row == rows.lastIndex && right != null) drawEdge(
                    xEdges[column], yEdges[row + 1], xEdges[column + 1], yEdges[row + 1],
                    borderAt(right, row, column, TableBorderSide.BOTTOM), null
                )
            }
        }
    }

    private fun drawChart(canvas: Canvas, rect: RectF, chart: RenderElement.Chart, targetWidth: Int) {
        val scale = (targetWidth / 1280f).coerceIn(0.6f, 2f)
        val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(242, 255, 255, 255)
            style = Paint.Style.FILL
        }
        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(226, 232, 240)
            style = Paint.Style.STROKE
            strokeWidth = 2f * scale
        }
        canvas.drawRoundRect(rect, 12f * scale, 12f * scale, cardPaint)
        canvas.drawRoundRect(rect, 12f * scale, 12f * scale, borderPaint)

        var topOffset = rect.top + 16f * scale
        if (chart.title.isNotBlank()) {
            val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
                color = Color.rgb(30, 41, 59)
                textSize = 18f * scale
                typeface = Typeface.DEFAULT_BOLD
                textAlign = Paint.Align.CENTER
            }
            canvas.drawText(chart.title, rect.centerX(), topOffset + 16f * scale, titlePaint)
            topOffset += 32f * scale
        }

        val plotRect = RectF(
            rect.left + (if (chart.horizontal) 76f else 44f) * scale,
            topOffset + 8f * scale,
            rect.right - 20f * scale,
            rect.bottom - (if (chart.showLegend) 60f else 38f) * scale
        )
        if (plotRect.width() <= 20f || plotRect.height() <= 20f || chart.series.isEmpty()) return

        if (chart.showLegend) drawChartLegend(canvas, rect, chart, scale)
        when (chart.kind) {
            ChartKind.PIE, ChartKind.DOUGHNUT -> {
                val firstSeries = chart.series.first()
                if (firstSeries.values.any { it < 0f }) return
                val total = firstSeries.values.sumOf { if (it.isFinite()) it.toDouble() else 0.0 }.takeIf { it > 0.0 } ?: return
                val radius = min(plotRect.width(), plotRect.height()) * 0.42f
                val oval = RectF(
                    plotRect.centerX() - radius,
                    plotRect.centerY() - radius,
                    plotRect.centerX() + radius,
                    plotRect.centerY() + radius
                )
                val pie = chart.kind == ChartKind.PIE
                val thickness = radius * (1 - chart.hole)
                if (!pie) oval.inset(thickness / 2, thickness / 2)
                var startAngle = chart.firstAngle - 90f
                firstSeries.values.forEachIndexed { idx, value ->
                    if (!value.isFinite() || value == 0f) return@forEachIndexed
                    val sweep = (value / total * 360).toFloat()
                    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = chart.pointColor(firstSeries, idx)
                        style = if (pie) Paint.Style.FILL else Paint.Style.STROKE
                        strokeWidth = thickness
                    }
                    canvas.drawArc(oval, startAngle, sweep, pie, paint)
                    startAngle += sweep
                }
            }
            ChartKind.SCATTER -> drawScatterChart(canvas, plotRect, chart, scale)
            ChartKind.LINE, ChartKind.AREA, ChartKind.BAR -> {
                val count = chart.series.maxOf { it.values.size }.coerceAtLeast(1)
                val positive = DoubleArray(count)
                val negative = DoubleArray(count)
                var low = 0.0
                var high = 0.0
                val stacked = chart.stacked && chart.kind == ChartKind.BAR
                val horizontal = chart.horizontal && chart.kind == ChartKind.BAR
                chart.series.forEach { series -> series.values.forEachIndexed { i, value ->
                    if (!value.isFinite()) return@forEachIndexed
                    val sums = if (value >= 0f) positive else negative
                    val end = if (stacked) sums[i] + value else value.toDouble()
                    sums[i] = end
                    low = minOf(low, end)
                    high = maxOf(high, end)
                } }
                val resolved = (if (horizontal) chart.xAxis else chart.yAxis).resolve(low, high)
                low = resolved.first
                high = resolved.second
                positive.fill(0.0)
                negative.fill(0.0)
                fun axis(value: Double): Float {
                    val t = ((value - low) / (high - low)).toFloat()
                    return if (horizontal) plotRect.left + t * plotRect.width() else plotRect.bottom - t * plotRect.height()
                }
                val rule = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = scale }
                val tickPaint = chartLabelPaint(scale).apply { textAlign = if (horizontal) Paint.Align.CENTER else Paint.Align.RIGHT }
                fun drawRule(value: Double, color: Int, label: Boolean = false) {
                    rule.color = color
                    val offset = axis(value)
                    if (horizontal) canvas.drawLine(offset, plotRect.top, offset, plotRect.bottom, rule)
                    else canvas.drawLine(plotRect.left, offset, plotRect.right, offset, rule)
                    if (label) {
                        if (horizontal) canvas.drawText(chartNumber(value), offset, plotRect.bottom + 16f * scale, tickPaint)
                        else canvas.drawText(chartNumber(value), plotRect.left - 4f * scale, offset + 4f * scale, tickPaint)
                    }
                }
                for (step in 0..4) drawRule(low + (high - low) * step / 4, Color.rgb(226, 232, 240), label = true)
                if (0.0 in low..high) drawRule(0.0, Color.rgb(148, 163, 184))
                val band = (if (horizontal) plotRect.height() else plotRect.width()) / count
                val barSize = band * .7f / if (stacked) 1 else chart.series.size
                val paint = Paint(Paint.ANTI_ALIAS_FLAG)
                val clipped = canvas.save()
                canvas.clipRect(plotRect)
                chart.series.forEachIndexed { seriesIndex, series ->
                    paint.color = series.color
                    paint.style = Paint.Style.FILL
                    val path = Path()
                    val area = if (chart.kind == ChartKind.AREA) Path() else null
                    val floor = axis(0.0.coerceIn(low, high))
                    var lastX = 0f
                    var joinsPrevious = false
                    series.values.forEachIndexed point@{ i, value ->
                        if (!value.isFinite()) {
                            if (joinsPrevious && area != null) { area.lineTo(lastX, floor); area.close() }
                            joinsPrevious = false
                            return@point
                        }
                        if (chart.kind == ChartKind.BAR) {
                            paint.color = chart.pointColor(series, i)
                            val sums = if (value >= 0f) positive else negative
                            val start = if (stacked) sums[i] else 0.0
                            val end = start + value
                            sums[i] = end
                            val first = axis(start)
                            val last = axis(end)
                            val group = (i + .15f) * band + if (stacked) 0f else seriesIndex * barSize
                            val thickness = if (stacked) barSize else barSize * .9f
                            if (horizontal) {
                                val bottom = plotRect.bottom - group
                                canvas.drawRect(minOf(first, last), bottom - thickness, maxOf(first, last), bottom, paint)
                            } else {
                                val left = plotRect.left + group
                                canvas.drawRect(left, minOf(first, last), left + thickness, maxOf(first, last), paint)
                            }
                        } else {
                            val x = plotRect.left + (i + .5f) * band
                            val y = axis(value.toDouble())
                            if (joinsPrevious) path.lineTo(x, y) else path.moveTo(x, y)
                            if (area != null) {
                                if (!joinsPrevious) area.moveTo(x, floor)
                                area.lineTo(x, y)
                                lastX = x
                            } else {
                                paint.color = series.pointColors[i] ?: series.strokeColor?.takeIf { Color.alpha(it) > 0 } ?: series.color
                                canvas.drawCircle(x, y, 3f * scale, paint)
                            }
                            joinsPrevious = true
                        }
                    }
                    if (area != null) {
                        if (joinsPrevious) { area.lineTo(lastX, floor); area.close() }
                        paint.alpha = Color.alpha(series.color) * 2 / 3
                        canvas.drawPath(area, paint)
                    }
                    if (chart.kind != ChartKind.BAR) {
                        paint.color = series.strokeColor ?: series.color
                        paint.style = Paint.Style.STROKE
                        paint.strokeWidth = 2f * scale
                        canvas.drawPath(path, paint)
                    }
                }
                canvas.restoreToCount(clipped)
                val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.rgb(100, 116, 139)
                    textSize = 11f * scale
                    textAlign = if (horizontal) Paint.Align.RIGHT else Paint.Align.CENTER
                }
                val categories = chart.series.first().categories
                for (i in 0 until count step (count / 8).coerceAtLeast(1)) {
                    val text = (categories.getOrNull(i)?.ifBlank { null } ?: "${i + 1}").take(16)
                    if (horizontal) canvas.drawText(text, plotRect.left - 4f * scale,
                        plotRect.bottom - (i + .5f) * band + 4f * scale, label)
                    else canvas.drawText(text, plotRect.left + (i + .5f) * band, plotRect.bottom + 18f * scale, label)
                }
            }
        }
    }

    private fun chartLabelPaint(scale: Float) = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        color = Color.rgb(71, 85, 105)
        textSize = 11f * scale
    }

    private fun chartNumber(value: Double): String = when {
        value == 0.0 -> "0"
        kotlin.math.abs(value) < .01 || kotlin.math.abs(value) >= 1_000_000 -> String.format(Locale.ROOT, "%.1e", value)
        else -> String.format(Locale.ROOT, "%.2f", value).trimEnd('0').trimEnd('.')
    }

    private fun drawChartLegend(canvas: Canvas, rect: RectF, chart: RenderElement.Chart, scale: Float) {
        val entries = if (chart.kind == ChartKind.PIE || chart.kind == ChartKind.DOUGHNUT ||
            chart.kind == ChartKind.BAR && chart.varyColors && chart.series.size == 1 && chart.series[0].categories.any { it.isNotBlank() }
        ) {
            val series = chart.series.first()
            series.categories.mapIndexedNotNull { index, name ->
                name.takeIf { it.isNotBlank() }?.let { it to chart.pointColor(series, index) }
            }
        } else chart.series.map { it.name to if (chart.kind == ChartKind.LINE) it.strokeColor ?: it.color else it.color }
        if (entries.isEmpty()) return
        val label = chartLabelPaint(scale)
        val swatch = Paint()
        val baseline = rect.bottom - 9f * scale
        var x = rect.left + 12f * scale
        val maxX = rect.right - 12f * scale
        for ((name, color) in entries) {
            val text = if (name.length > 22) name.take(21) + "…" else name
            val width = label.measureText(text) + 22f * scale
            if (x + width > maxX - 8f * scale) {
                if (x + label.measureText("…") <= maxX) canvas.drawText("…", x, baseline, label)
                break
            }
            swatch.color = color
            canvas.drawRect(x, baseline - 8f * scale, x + 8f * scale, baseline, swatch)
            canvas.drawText(text, x + 11f * scale, baseline, label)
            x += width
        }
    }

    private fun drawScatterChart(canvas: Canvas, plot: RectF, chart: RenderElement.Chart, scale: Float) {
        var minX = Double.POSITIVE_INFINITY
        var maxX = Double.NEGATIVE_INFINITY
        var minY = Double.POSITIVE_INFINITY
        var maxY = Double.NEGATIVE_INFINITY
        for (series in chart.series) for (i in 0 until minOf(series.values.size, series.xValues.size)) {
            val x = series.xValues[i].toDouble()
            val y = series.values[i].toDouble()
            if (!x.isFinite() || !y.isFinite()) continue
            minX = minOf(minX, x); maxX = maxOf(maxX, x)
            minY = minOf(minY, y); maxY = maxOf(maxY, y)
        }
        if (!minX.isFinite()) return
        val (left, right) = chart.xAxis.resolve(minX, maxX)
        val (bottom, top) = chart.yAxis.resolve(minY, maxY)
        fun px(x: Double) = plot.left + ((x - left) / (right - left)).toFloat() * plot.width()
        fun py(y: Double) = plot.bottom - ((y - bottom) / (top - bottom)).toFloat() * plot.height()
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(226, 232, 240); strokeWidth = scale }
        val label = chartLabelPaint(scale)
        for (step in 0..4) {
            val x = left + (right - left) * step / 4
            val y = bottom + (top - bottom) * step / 4
            val xPixel = px(x)
            val yPixel = py(y)
            canvas.drawLine(xPixel, plot.top, xPixel, plot.bottom, paint)
            canvas.drawLine(plot.left, yPixel, plot.right, yPixel, paint)
            label.textAlign = Paint.Align.CENTER
            canvas.drawText(chartNumber(x), xPixel, plot.bottom + 16f * scale, label)
            label.textAlign = Paint.Align.RIGHT
            canvas.drawText(chartNumber(y), plot.left - 4f * scale, yPixel + 4f * scale, label)
        }
        val clipped = canvas.save()
        try {
            canvas.clipRect(plot)
            for (series in chart.series) {
                paint.color = series.color
                for (i in 0 until minOf(series.xValues.size, series.values.size)) {
                    val x = series.xValues[i].toDouble()
                    val y = series.values[i].toDouble()
                    if (x in left..right && y in bottom..top) {
                        paint.color = series.pointColors[i] ?: series.color
                        canvas.drawCircle(px(x), py(y), 4f * scale, paint)
                    }
                }
            }
        } finally { canvas.restoreToCount(clipped) }
    }

    private fun drawParagraphsWithStaticLayout(
        canvas: Canvas,
        rect: RectF,
        paragraphs: List<TextParagraphData>,
        defaultFontSize: Float,
        defaultColor: Int,
        verticalAnchor: VerticalAnchor,
        targetWidth: Int
    ) {
        val textWidth = rect.width().roundToInt().coerceAtLeast(1)
        val availHeight = rect.height().coerceAtLeast(1f)
        if (paragraphs.isEmpty()) return

        var fontScale = 1.0f
        var builtLayout: StaticLayout? = null

        for (attempt in 0..4) {
            val builder = SpannableStringBuilder()
            var resolvedAlignment = TextAlignMode.START
            paragraphs.forEachIndexed { paragraphIndex, paragraph ->
                if (paragraphIndex == 0) resolvedAlignment = paragraph.align
                paragraph.runs.forEach { run ->
                    val start = builder.length
                    builder.append(run.text)
                    val end = builder.length
                    if (end > start) {
                        val style = when {
                            run.isBold && run.isItalic -> Typeface.BOLD_ITALIC
                            run.isBold -> Typeface.BOLD
                            run.isItalic -> Typeface.ITALIC
                            else -> Typeface.NORMAL
                        }
                        builder.setSpan(PresentationFontSpan(PresentationFonts.typeface(run.fontFamily, style)),
                            start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        if (run.isUnderline) {
                            builder.setSpan(UnderlineSpan(), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        }
                        builder.setSpan(
                            ForegroundColorSpan(run.color ?: defaultColor),
                            start,
                            end,
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                        )
                        val px = (((run.fontSize ?: defaultFontSize) * (targetWidth / 960f) * fontScale))
                            .coerceIn(9f, 96f)
                            .roundToInt()
                        builder.setSpan(AbsoluteSizeSpan(px), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                }
                if (paragraphIndex < paragraphs.lastIndex) builder.append('\n')
            }
            if (builder.isEmpty()) return

            val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
                color = defaultColor
                textSize = (defaultFontSize * (targetWidth / 960f) * fontScale).coerceIn(9f, 96f)
                typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            }
            val alignment = when (resolvedAlignment) {
                TextAlignMode.CENTER -> Layout.Alignment.ALIGN_CENTER
                TextAlignMode.END -> Layout.Alignment.ALIGN_OPPOSITE
                TextAlignMode.START -> Layout.Alignment.ALIGN_NORMAL
            }
            val candidate = StaticLayout.Builder.obtain(builder, 0, builder.length, textPaint, textWidth)
                .setAlignment(alignment)
                .setIncludePad(false)
                .setLineSpacing(0f, 1.08f)
                .build()

            builtLayout = candidate
            if (candidate.height <= availHeight * 1.05f || fontScale <= 0.55f) {
                break
            }
            val ratio = (availHeight / candidate.height.toFloat()).coerceIn(0.65f, 0.88f)
            fontScale = (fontScale * ratio).coerceAtLeast(0.52f)
        }

        val layout = builtLayout ?: return
        val dy = when (verticalAnchor) {
            VerticalAnchor.CENTER -> ((rect.height() - layout.height) / 2f).coerceAtLeast(0f)
            VerticalAnchor.BOTTOM -> (rect.height() - layout.height).coerceAtLeast(0f)
            VerticalAnchor.TOP -> 0f
        }

        canvas.save()
        canvas.clipRect(RectF(rect.left - 2f, rect.top - 2f, rect.right + 2f, rect.bottom + 4f))
        canvas.translate(rect.left, rect.top + dy)
        layout.draw(canvas)
        canvas.restore()
    }

    private fun drawImageElement(
        canvas: Canvas,
        rect: RectF,
        element: RenderElement.Image,
        targetWidth: Int
    ) {
        drawImagePayload(canvas, rect, element.image, element.crop, element.fallbackImage)
        element.strokeColor?.let { stroke ->
            val strokePx = (((element.strokeWidthEmu ?: 12_700L).toFloat() / DEFAULT_SLIDE_WIDTH_EMU.toFloat()) * targetWidth)
                .coerceIn(1.5f, 12f)
            val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = stroke
                style = Paint.Style.STROKE
                strokeWidth = strokePx
            }
            canvas.drawRect(rect, strokePaint)
        }
    }

    private fun drawImagePayload(
        canvas: Canvas,
        rect: RectF,
        image: ImagePayload,
        crop: CropFractions?,
        fallback: ImagePayload? = null
    ) {
        val width = rect.width().roundToInt()
        val height = rect.height().roundToInt()
        val bitmap = when (image.contentType?.lowercase(Locale.ROOT)) {
            "image/svg+xml" -> PptxSvgRenderer.render(image.bytes, width, height)
                ?: fallback?.let { decodePictureBytes(it.bytes, width, height) }
            "image/emf", "image/x-emf" -> LegacyEmfPreview.render(image.bytes, width, height)
            "image/wmf", "image/x-wmf" -> LegacyWmfPreview.render(image.bytes, width, height)
            else -> decodePictureBytes(image.bytes, width, height)
        } ?: return
        try {
            val srcRect = if (crop != null) {
                val left = (bitmap.width * crop.left.coerceIn(0f, 0.9f)).roundToInt()
                val top = (bitmap.height * crop.top.coerceIn(0f, 0.9f)).roundToInt()
                val right = (bitmap.width * (1f - crop.right.coerceIn(0f, 0.9f))).roundToInt().coerceAtLeast(left + 1)
                val bottom = (bitmap.height * (1f - crop.bottom.coerceIn(0f, 0.9f))).roundToInt().coerceAtLeast(top + 1)
                Rect(left, top, right, bottom)
            } else {
                null
            }
            canvas.drawBitmap(bitmap, srcRect, rect, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
        } finally {
            bitmap.recycle()
        }
    }

    private fun decodePictureBytes(bytes: ByteArray, targetWidth: Int, targetHeight: Int): Bitmap? {
        if (bytes.isEmpty()) return null
        val boundsStream = ByteArrayInputStream(bytes)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        try {
            BitmapFactory.decodeStream(boundsStream, null, bounds)
        } finally {
            boundsStream.close()
        }

        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        val sample = slideImageSampleSize(bounds.outWidth, bounds.outHeight, targetWidth, targetHeight)

        val decodeStream = ByteArrayInputStream(bytes)
        return try {
            BitmapFactory.decodeStream(
                decodeStream,
                null,
                BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
            )
        } finally {
            decodeStream.close()
        }
    }

    private fun scaleEmuRect(
        rect: EmuRect,
        sourceWidthEmu: Long,
        sourceHeightEmu: Long,
        targetWidth: Int,
        targetHeight: Int
    ): RectF {
        val safeSourceWidth = sourceWidthEmu.coerceAtLeast(1L).toFloat()
        val safeSourceHeight = sourceHeightEmu.coerceAtLeast(1L).toFloat()
        return RectF(
            targetWidth * (rect.x.toFloat() / safeSourceWidth),
            targetHeight * (rect.y.toFloat() / safeSourceHeight),
            targetWidth * ((rect.x + rect.width).toFloat() / safeSourceWidth),
            targetHeight * ((rect.y + rect.height).toFloat() / safeSourceHeight)
        )
    }

    private fun parsePresentationSize(xmlBytes: ByteArray?): SlideSize {
        if (xmlBytes == null) return SlideSize()
        val parser = Xml.newPullParser()
        parser.setInput(ByteArrayInputStream(xmlBytes), null)

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG && localName(parser.name) == "sldSz") {
                return SlideSize(
                    widthEmu = parser.attr("cx")?.toLongOrNull()?.takeIf { it > 0 } ?: DEFAULT_SLIDE_WIDTH_EMU,
                    heightEmu = parser.attr("cy")?.toLongOrNull()?.takeIf { it > 0 } ?: DEFAULT_SLIDE_HEIGHT_EMU
                )
            }
            event = parser.next()
        }
        return SlideSize()
    }

    private fun countPptxSlides(uri: Uri): Int {
        val bytes = validateOfficeArchive(uri)
        return countValidatedPptxSlides(bytes)
    }

    private fun countValidatedPptxSlides(bytes: ByteArray): Int {
        val slideEntryPattern = Regex("""ppt/slides/slide\d+\.xml""")
        var count = 0
        val presentation = DocumentLimits.readOfficeEntries(ByteArrayInputStream(bytes), include = { name ->
            if (slideEntryPattern.matches(name)) {
                count++
                check(count <= MAX_SLIDES) { "Presentation exceeds the $MAX_SLIDES slide limit." }
            }
            name == "ppt/presentation.xml"
        })["ppt/presentation.xml"]
        return presentation?.let(::parseOrderedSlideRelIds)?.size ?: count
    }

    private fun readBoundedPresentation(uri: Uri): ByteArray = ByteArrayOutputStream().use { output ->
        (openInputStream(uri) ?: throw IllegalStateException("Unable to open presentation file.")).use { input ->
            DocumentLimits.copy(input, output, DocumentLimits.MAX_DOCUMENT_BYTES)
        }
        output.toByteArray()
    }

    private fun validateOfficeArchive(uri: Uri, limits: OfficeZipLimits = OfficeZipLimits()): ByteArray {
        val bytes = readBoundedPresentation(uri)
        // No early exit: unused XML/media must also fit expansion/count budgets.
        val entries = DocumentLimits.readOfficeEntries(ByteArrayInputStream(bytes), limits, include = { true })
        entries.forEach { (name, content) ->
            if (name.endsWith(".xml", ignoreCase = true) && content.size > MAX_SLIDE_XML_BYTES) {
                throw IOException("Presentation XML exceeds the $MAX_SLIDE_XML_BYTES byte limit: $name")
            }
        }
        check(entries.keys.count { Regex("""ppt/slides/slide\d+\.xml""").matches(it) } <= MAX_SLIDES) {
            "Presentation exceeds the $MAX_SLIDES slide limit."
        }
        return bytes
    }

    private fun readPartOrNull(
        packageHandle: OPCPackage,
        partName: String,
        maxBytes: Int
    ): ByteArray? {
        val part = packageHandle.getPart(PackagingURIHelper.createPartName(partName)) ?: return null
        return readPartBytes(part, maxBytes)
    }

    private fun readPartBytes(part: PackagePart, maxBytes: Int): ByteArray {
        return part.inputStream.use { input ->
            input.readBoundedBytes(maxBytes)
        }
    }

    private fun readBitmapFromDisk(sourceKey: String, position: Int, targetWidth: Int, targetHeight: Int): Bitmap? {
        val file = cacheFile(sourceKey, position, targetWidth, targetHeight)
        if (!file.exists() || file.length() <= 0L) return null

        return BitmapFactory.decodeFile(
            file.absolutePath,
            BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
        )
    }

    private fun writeBitmapToDisk(sourceKey: String, position: Int, targetWidth: Int, targetHeight: Int, bitmap: Bitmap) {
        cacheFile(sourceKey, position, targetWidth, targetHeight).outputStream().use { stream ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, 92, stream)
        }
    }

    private fun sourceCacheKey(uriString: String, displayName: String, mimeType: String): String {
        return (uriString + "|" + displayName + "|" + mimeType).hashCode().toUInt().toString(16)
    }

    private fun cacheKey(sourceKey: String, position: Int, targetWidth: Int, targetHeight: Int): String {
        return "$sourceKey:$position:${targetWidth}x$targetHeight"
    }

    private fun cacheFile(sourceKey: String, position: Int, targetWidth: Int, targetHeight: Int): File {
        return File(renderDir, "${sourceKey}_slide_${position}_${targetWidth}x$targetHeight.jpg")
    }

    private fun openInputStream(uri: Uri): InputStream? {
        if (uri.scheme.equals("file", ignoreCase = true)) {
            val path = uri.path ?: return null
            return runCatching { File(path).inputStream() }.getOrNull()
        }
        return context.contentResolver.openInputStream(uri)
    }

    private fun isLegacyPpt(displayName: String, mimeType: String): Boolean {
        val extension = displayName.substringAfterLast('.', missingDelimiterValue = "").lowercase(Locale.ROOT)
        return extension == "ppt" || mimeType.equals("application/vnd.ms-powerpoint", ignoreCase = true)
    }

    private fun bitmapCacheKb(): Int {
        val maxMemoryKb = (Runtime.getRuntime().maxMemory() / 1024).toInt()
        return (maxMemoryKb / 10).coerceIn(16 * 1024, 96 * 1024)
    }

    private companion object {
        const val TARGET_WIDTH = 1920
        const val TARGET_HEIGHT = 1080
        const val PRELOAD_RADIUS = 2
        const val MAX_SLIDE_XML_BYTES = 4 * 1024 * 1024
        const val MAX_IMAGE_BYTES = 12 * 1024 * 1024
        const val MAX_SLIDES = 300
        const val MAX_IMAGES_PER_LEGACY_SLIDE = 64
    }
}

private data class SlideSize(
    val widthEmu: Long = DEFAULT_SLIDE_WIDTH_EMU,
    val heightEmu: Long = DEFAULT_SLIDE_HEIGHT_EMU
)

private sealed interface SlideBackground {
    data class Solid(val color: Int) : SlideBackground
    data class Gradient(val colors: List<Int>, val angleDeg: Float = 45f) : SlideBackground
    data class Image(val image: ImagePayload) : SlideBackground
}

private data class ParsedSlideXml(
    val background: SlideBackground?,
    val elements: List<RenderElement>,
    val placeholders: Map<String, PlaceholderSpec>,
    val showMasterSp: Boolean,
    val unsupported: Boolean
)

private data class PlaceholderSpec(
    val type: String?,
    val idx: String?,
    val rect: EmuRect?,
    val fontSize: Float?,
    val fontFamily: String?,
    val textColor: Int?,
    val textAlign: TextAlignMode?,
    val verticalAnchor: VerticalAnchor?
) {
    fun keys(): List<String> {
        val list = mutableListOf<String>()
        if (!idx.isNullOrBlank()) list += "idx:$idx"
        if (!type.isNullOrBlank()) list += "type:${type.lowercase(Locale.ROOT)}"
        return list
    }

    fun mergeWithFallback(fallback: PlaceholderSpec): PlaceholderSpec {
        return PlaceholderSpec(
            type = type ?: fallback.type,
            idx = idx ?: fallback.idx,
            rect = rect ?: fallback.rect,
            fontSize = fontSize ?: fallback.fontSize,
            fontFamily = fontFamily ?: fallback.fontFamily,
            textColor = textColor ?: fallback.textColor,
            textAlign = textAlign ?: fallback.textAlign,
            verticalAnchor = verticalAnchor ?: fallback.verticalAnchor
        )
    }
}

private data class SlideExtraction(
    val slideWidthEmu: Long,
    val slideHeightEmu: Long,
    val background: SlideBackground?,
    val elements: List<RenderElement>,
    val unsupported: Boolean
) {
    companion object {
        fun unsupported(): SlideExtraction {
            return SlideExtraction(
                slideWidthEmu = DEFAULT_SLIDE_WIDTH_EMU,
                slideHeightEmu = DEFAULT_SLIDE_HEIGHT_EMU,
                background = SlideBackground.Solid(Color.WHITE),
                elements = emptyList(),
                unsupported = true
            )
        }
    }
}

private data class ImagePayload(
    val bytes: ByteArray,
    val contentType: String?
)

private data class CropFractions(
    val left: Float = 0f,
    val top: Float = 0f,
    val right: Float = 0f,
    val bottom: Float = 0f
)

private data class EmuRect(
    val x: Long = 0L,
    val y: Long = 0L,
    val width: Long = 0L,
    val height: Long = 0L
) {
    fun withFallback(slideSize: SlideSize = SlideSize()): EmuRect {
        return copy(
            width = width.takeIf { it > 0L } ?: (slideSize.widthEmu - slideSize.widthEmu / 8),
            height = height.takeIf { it > 0L } ?: (slideSize.heightEmu / 4)
        )
    }
}

private sealed interface CustomPathCmd {
    data class MoveTo(val x: Float, val y: Float) : CustomPathCmd
    data class LineTo(val x: Float, val y: Float) : CustomPathCmd
    data class QuadTo(val x1: Float, val y1: Float, val x2: Float, val y2: Float) : CustomPathCmd
    data class CubicTo(val x1: Float, val y1: Float, val x2: Float, val y2: Float, val x3: Float, val y3: Float) : CustomPathCmd
    data object Close : CustomPathCmd
}

private data class MutableCustomPath(
    val width: Float,
    val height: Float,
    val commands: MutableList<CustomPathCmd> = mutableListOf()
)

private enum class ChartKind {
    BAR,
    LINE,
    AREA,
    SCATTER,
    PIE,
    DOUGHNUT
}

private data class ChartAxisBounds(val min: Double? = null, val max: Double? = null) {
    fun resolve(dataMin: Double, dataMax: Double): Pair<Double, Double> {
        val low = min ?: dataMin
        val high = max ?: dataMax
        if ((high - low).isFinite() && high > low) return low to high
        if (dataMax > dataMin) return dataMin to dataMax
        val padding = kotlin.math.abs(dataMin).coerceAtLeast(1.0) * .1
        return dataMin - padding to dataMax + padding
    }
}

private data class ChartSeriesData(
    val name: String,
    val categories: List<String>,
    val values: List<Float>,
    val color: Int,
    val xValues: List<Float> = emptyList(),
    val strokeColor: Int? = null,
    val pointColors: Map<Int, Int> = emptyMap()
)

private data class DrawingTransform(
    val rect: EmuRect, val rotation: Float, val flipH: Boolean, val flipV: Boolean, val scaleRatio: Double
) {
    companion object {
        fun create(rect: EmuRect, rotation: Float, flipH: Boolean, flipV: Boolean, scaleRatio: Double): DrawingTransform? =
            if (rotation == 0f && !flipH && !flipV) null else DrawingTransform(rect, rotation % 360f, flipH, flipV, scaleRatio)
    }
}

private sealed interface RenderElement {
    val rect: EmuRect
    val transforms: List<DrawingTransform>

    data class ShapeWithText(
        override val rect: EmuRect,
        val fillColor: Int? = null,
        val gradientColors: List<Int> = emptyList(),
        val gradientAngle: Float = 45f,
        val backgroundImage: ImagePayload? = null,
        val preset: String? = null,
        val adjustValue: Float? = null,
        val customPaths: List<MutableCustomPath> = emptyList(),
        val strokeColor: Int? = null,
        val strokeWidthEmu: Long? = null,
        val isDashedStroke: Boolean = false,
        val text: String = "",
        val paragraphs: List<TextParagraphData> = emptyList(),
        val fontSize: Float = 20f,
        val fontFamily: String? = "sans-serif",
        val isBold: Boolean = false,
        val textColor: Int = Color.rgb(20, 20, 20),
        val align: TextAlignMode = TextAlignMode.START,
        val verticalAnchor: VerticalAnchor = VerticalAnchor.TOP,
        override val transforms: List<DrawingTransform> = emptyList()
    ) : RenderElement

    data class Image(
        override val rect: EmuRect,
        val image: ImagePayload,
        val crop: CropFractions? = null,
        val strokeColor: Int? = null,
        val strokeWidthEmu: Long? = null,
        val fallbackImage: ImagePayload? = null,
        override val transforms: List<DrawingTransform> = emptyList()
    ) : RenderElement

    data class Table(
        override val rect: EmuRect,
        val rows: List<MutableTableRow>,
        val columnWidths: List<Long>,
        override val transforms: List<DrawingTransform> = emptyList(),
        val style: TableStyle = TableStyle()
    ) : RenderElement

    data class Connector(
        override val rect: EmuRect,
        val color: Int,
        val strokeWidthEmu: Long,
        val hasStartArrow: Boolean,
        val hasEndArrow: Boolean,
        val isDashed: Boolean = false,
        val flipH: Boolean = false,
        val flipV: Boolean = false,
        override val transforms: List<DrawingTransform> = emptyList()
    ) : RenderElement

    data class Chart(
        override val rect: EmuRect,
        val title: String,
        val kind: ChartKind,
        val series: List<ChartSeriesData>,
        val horizontal: Boolean = false,
        val stacked: Boolean = false,
        val hole: Float = .5f,
        val firstAngle: Float = 0f,
        val showLegend: Boolean = false,
        val palette: List<Int>,
        val varyColors: Boolean = false,
        val xAxis: ChartAxisBounds = ChartAxisBounds(),
        val yAxis: ChartAxisBounds = ChartAxisBounds(),
        override val transforms: List<DrawingTransform> = emptyList()
    ) : RenderElement {
        fun pointColor(series: ChartSeriesData, index: Int): Int = series.pointColors[index]
            ?: if (varyColors && (kind == ChartKind.PIE || kind == ChartKind.DOUGHNUT || kind == ChartKind.BAR && this.series.size == 1)) {
                palette[index % palette.size]
            } else series.color
    }
}

private enum class MutableRenderKind {
    SHAPE,
    PICTURE,
    CONNECTOR
}

private enum class ColorTarget {
    BACKGROUND,
    SHAPE_FILL,
    TEXT,
    BULLET,
    STROKE,
    CELL_BORDER,
    CELL_FILL
}

private enum class TransformTarget {
    NONE,
    SHAPE,
    GRAPHIC,
    GROUP
}

private enum class TextAlignMode {
    START,
    CENTER,
    END
}

private enum class VerticalAnchor {
    TOP,
    CENTER,
    BOTTOM
}

private class PendingColorBuilder(val baseColor: Int) {
    var lumMod: Float? = null
    var lumOff: Float? = null
    var tint: Float? = null
    var shade: Float? = null
    var alpha: Float? = null

    fun build(): Int {
        var r = Color.red(baseColor) / 255f
        var g = Color.green(baseColor) / 255f
        var b = Color.blue(baseColor) / 255f
        val a = ((alpha ?: 1f).coerceIn(0f, 1f) * 255f).roundToInt()

        if (lumMod != null || lumOff != null) {
            val hsl = FloatArray(3)
            rgbToHsl(r, g, b, hsl)
            val m = lumMod ?: 1f
            val o = lumOff ?: 0f
            hsl[2] = (hsl[2] * m + o).coerceIn(0f, 1f)
            val rgb = hslToRgb(hsl[0], hsl[1], hsl[2])
            r = rgb[0]
            g = rgb[1]
            b = rgb[2]
        }

        shade?.let { s ->
            val factor = s.coerceIn(0f, 1f)
            r *= factor
            g *= factor
            b *= factor
        }

        tint?.let { t ->
            val factor = t.coerceIn(0f, 1f)
            r = 1f - (1f - r) * factor
            g = 1f - (1f - g) * factor
            b = 1f - (1f - b) * factor
        }

        return Color.argb(
            a,
            (r * 255f).roundToInt().coerceIn(0, 255),
            (g * 255f).roundToInt().coerceIn(0, 255),
            (b * 255f).roundToInt().coerceIn(0, 255)
        )
    }
}

private fun rgbToHsl(r: Float, g: Float, b: Float, outHsl: FloatArray) {
    val maxC = max(r, max(g, b))
    val minC = min(r, min(g, b))
    var h = 0f
    var s = 0f
    val l = (maxC + minC) / 2f

    if (maxC != minC) {
        val d = maxC - minC
        s = if (l > 0.5f) d / (2f - maxC - minC) else d / (maxC + minC)
        h = when (maxC) {
            r -> (g - b) / d + (if (g < b) 6f else 0f)
            g -> (b - r) / d + 2f
            else -> (r - g) / d + 4f
        }
        h /= 6f
    }
    outHsl[0] = h
    outHsl[1] = s
    outHsl[2] = l
}

private fun hslToRgb(h: Float, s: Float, l: Float): FloatArray {
    if (s == 0f) return floatArrayOf(l, l, l)
    fun hue2rgb(p: Float, q: Float, tIn: Float): Float {
        var t = tIn
        if (t < 0f) t += 1f
        if (t > 1f) t -= 1f
        if (t < 1f / 6f) return p + (q - p) * 6f * t
        if (t < 1f / 2f) return q
        if (t < 2f / 3f) return p + (q - p) * (2f / 3f - t) * 6f
        return p
    }
    val q = if (l < 0.5f) l * (1f + s) else l + s - l * s
    val p = 2f * l - q
    return floatArrayOf(
        hue2rgb(p, q, h + 1f / 3f),
        hue2rgb(p, q, h),
        hue2rgb(p, q, h - 1f / 3f)
    )
}

private data class MutableRenderShape(
    val kind: MutableRenderKind,
    var x: Long = 0L,
    var y: Long = 0L,
    var width: Long = 0L,
    var height: Long = 0L,
    var hasExplicitPosition: Boolean = false,
    var hasExplicitSize: Boolean = false,
    var flipH: Boolean = false,
    var flipV: Boolean = false,
    var rotationDeg: Float = 0f,
    val text: StringBuilder = StringBuilder(),
    val paragraphs: MutableList<TextParagraphData> = mutableListOf(),
    var imageRelationshipId: String? = null,
    var svgRelationshipId: String? = null,
    var cropRect: CropFractions? = null,
    var isPlaceholder: Boolean = false,
    var placeholderType: String? = null,
    var placeholderIdx: String? = null,
    var defaultFontSize: Float? = null,
    var defaultFontFamily: String? = null,
    var defaultBold: Boolean = false,
    var textAlign: TextAlignMode? = null,
    var verticalAnchor: VerticalAnchor? = null,
    var defaultTextColor: Int? = null,
    var fillColor: Int? = null,
    var hasNoFill: Boolean = false,
    val gradientColors: MutableList<Int> = mutableListOf(),
    var gradientAngle: Float = 45f,
    var strokeColor: Int? = null,
    var hasNoStroke: Boolean = false,
    var strokeWidthEmu: Long? = null,
    var isDashedStroke: Boolean = false,
    var shapePreset: String? = null,
    var adjustValue: Float? = null,
    val customPaths: MutableList<MutableCustomPath> = mutableListOf(),
    var hasStartArrow: Boolean = false,
    var hasEndArrow: Boolean = false
)

private data class MutableGraphicFrame(
    var x: Long = 0L,
    var y: Long = 0L,
    var width: Long = 0L,
    var height: Long = 0L,
    var chartRelId: String? = null,
    var diagramDataRelId: String? = null,
    var diagramDrawingRelId: String? = null,
    var rotation: Float = 0f,
    var flipH: Boolean = false,
    var flipV: Boolean = false
) {
    fun toRect(): EmuRect = EmuRect(x, y, width, height)
}

private data class MutableGroupTransform(
    var x: Long = 0L,
    var y: Long = 0L,
    var width: Long = DEFAULT_SLIDE_WIDTH_EMU,
    var height: Long = DEFAULT_SLIDE_HEIGHT_EMU,
    var childX: Long = 0L,
    var childY: Long = 0L,
    var childWidth: Long = DEFAULT_SLIDE_WIDTH_EMU,
    var childHeight: Long = DEFAULT_SLIDE_HEIGHT_EMU,
    var hasGroupPos: Boolean = false,
    var hasGroupExt: Boolean = false,
    var rotation: Float = 0f,
    var flipH: Boolean = false,
    var flipV: Boolean = false
)

private data class MutableTable(
    val columnWidths: MutableList<Long> = mutableListOf(),
    val rows: MutableList<MutableTableRow> = mutableListOf(),
    var style: TableStyle = TableStyle()
)

private data class TableStyle(
    val firstRow: Boolean = false,
    val lastRow: Boolean = false,
    val firstCol: Boolean = false,
    val lastCol: Boolean = false,
    val bandRows: Boolean = false,
    val bandCols: Boolean = false,
    val accent: Int? = null,
    val legacy: Boolean = false
) {
    fun isHeader(row: Int, col: Int, lastRowIndex: Int, lastColIndex: Int) =
        (firstRow && row == 0) || (lastRow && row == lastRowIndex) ||
            (firstCol && col == 0) || (lastCol && col == lastColIndex)

    fun isBanded(row: Int, col: Int): Boolean {
        val bodyRow = row - if (firstRow) 1 else 0
        val bodyCol = col - if (firstCol) 1 else 0
        return (bandRows && bodyRow >= 0 && bodyRow % 2 == 0) ||
            (bandCols && bodyCol >= 0 && bodyCol % 2 == 0)
    }
}

private enum class TableBorderSide(val tag: String) {
    LEFT("lnL"), RIGHT("lnR"), TOP("lnT"), BOTTOM("lnB")
}

private data class TableCellBorder(
    val widthEmu: Long?,
    var color: Int? = null,
    var dash: String? = null
) {
    val isVisible: Boolean get() = color?.let { Color.alpha(it) != 0 } ?: true
}

private data class TableCellPlacement(
    val cell: MutableTableCell?,
    val row: Int,
    val col: Int,
    val endRow: Int,
    val endCol: Int
)

private data class MutableTableRow(
    val height: Long,
    val cells: MutableList<MutableTableCell> = mutableListOf()
)

private data class MutableTableCell(
    val text: StringBuilder = StringBuilder(),
    val paragraphs: MutableList<TextParagraphData> = mutableListOf(),
    var fillColor: Int? = null,
    val borders: MutableMap<TableBorderSide, TableCellBorder> = mutableMapOf(),
    var textColor: Int? = null,
    var fontSize: Float? = 13f,
    var fontFamily: String? = "sans-serif",
    var textAlign: TextAlignMode = TextAlignMode.START,
    var verticalAnchor: VerticalAnchor? = null,
    val gridSpan: Int = 1,
    val rowSpan: Int = 1,
    val isMergedContinuation: Boolean = false
)

private data class TextParagraphData(
    val runs: List<TextRunData>,
    val align: TextAlignMode = TextAlignMode.START
)

private data class TextRunData(
    val text: String,
    val fontSize: Float? = null,
    val fontFamily: String? = null,
    val isBold: Boolean = false,
    val isItalic: Boolean = false,
    val isUnderline: Boolean = false,
    val color: Int? = null
)

private data class MutableTextRunStyle(
    var fontSize: Float? = null,
    var fontFamily: String? = null,
    var isBold: Boolean = false,
    var isItalic: Boolean = false,
    var isUnderline: Boolean = false,
    var color: Int? = null
) {
    fun toTextRun(text: String): TextRunData {
        return TextRunData(
            text = text,
            fontSize = fontSize,
            fontFamily = fontFamily,
            isBold = isBold,
            isItalic = isItalic,
            isUnderline = isUnderline,
            color = color
        )
    }
}

private fun defaultPlaceholderRect(
    placeholderType: String?,
    placeholderIdx: String?,
    slideSize: SlideSize,
    bodyIndex: Int
): EmuRect {
    val w = slideSize.widthEmu
    val h = slideSize.heightEmu
    return when (placeholderType?.lowercase(Locale.ROOT)) {
        "ctrtitle" -> EmuRect(
            x = (w * 0.08).toLong(),
            y = (h * 0.24).toLong(),
            width = (w * 0.84).toLong(),
            height = (h * 0.26).toLong()
        )
        "subtitle" -> EmuRect(
            x = (w * 0.12).toLong(),
            y = (h * 0.54).toLong(),
            width = (w * 0.76).toLong(),
            height = (h * 0.20).toLong()
        )
        "title" -> EmuRect(
            x = (w * 0.06).toLong(),
            y = (h * 0.06).toLong(),
            width = (w * 0.88).toLong(),
            height = (h * 0.16).toLong()
        )
        "dt" -> EmuRect(
            x = (w * 0.06).toLong(),
            y = (h * 0.91).toLong(),
            width = (w * 0.22).toLong(),
            height = (h * 0.06).toLong()
        )
        "ftr" -> EmuRect(
            x = (w * 0.34).toLong(),
            y = (h * 0.91).toLong(),
            width = (w * 0.32).toLong(),
            height = (h * 0.06).toLong()
        )
        "sldnum" -> EmuRect(
            x = (w * 0.72).toLong(),
            y = (h * 0.91).toLong(),
            width = (w * 0.22).toLong(),
            height = (h * 0.06).toLong()
        )
        else -> {
            if (placeholderIdx == "0" && bodyIndex <= 1) {
                EmuRect(
                    x = (w * 0.06).toLong(),
                    y = (h * 0.06).toLong(),
                    width = (w * 0.88).toLong(),
                    height = (h * 0.16).toLong()
                )
            } else {
                EmuRect(
                    x = (w * 0.06).toLong(),
                    y = (h * 0.25).toLong(),
                    width = (w * 0.88).toLong(),
                    height = (h * 0.64).toLong()
                )
            }
        }
    }
}

private fun parseTextAlign(rawAlignment: String?, placeholderType: String?): TextAlignMode {
    return when (rawAlignment?.lowercase(Locale.ROOT)) {
        "ctr", "dist", "just" -> TextAlignMode.CENTER
        "r" -> TextAlignMode.END
        "l" -> TextAlignMode.START
        else -> when (placeholderType?.lowercase(Locale.ROOT)) {
            "ctrtitle", "subtitle" -> TextAlignMode.CENTER
            "sldnum" -> TextAlignMode.END
            else -> TextAlignMode.START
        }
    }
}

private fun parseVerticalAnchor(rawAnchor: String?): VerticalAnchor? {
    return when (rawAnchor?.lowercase(Locale.ROOT)) {
        "ctr", "dist" -> VerticalAnchor.CENTER
        "b" -> VerticalAnchor.BOTTOM
        "t" -> VerticalAnchor.TOP
        else -> null
    }
}

private fun defaultVerticalAnchor(placeholderType: String?, shapePreset: String?): VerticalAnchor {
    return when (placeholderType?.lowercase(Locale.ROOT)) {
        "ctrtitle", "title" -> VerticalAnchor.CENTER
        else -> {
            val p = shapePreset?.lowercase(Locale.ROOT).orEmpty()
            if (p in setOf("ellipse", "oval", "roundrect", "diamond", "hexagon", "chevron", "homeplate", "rightarrow")) {
                VerticalAnchor.CENTER
            } else {
                VerticalAnchor.TOP
            }
        }
    }
}

private fun defaultContrastTextColor(backgroundFill: Int?): Int {
    if (backgroundFill == null || Color.alpha(backgroundFill) < 60) {
        return Color.rgb(20, 20, 20)
    }
    val r = Color.red(backgroundFill) / 255.0
    val g = Color.green(backgroundFill) / 255.0
    val b = Color.blue(backgroundFill) / 255.0
    val lum = 0.2126 * r + 0.7152 * g + 0.0722 * b
    return if (lum < 0.48) Color.WHITE else Color.rgb(20, 20, 20)
}

private fun defaultFontSize(placeholderType: String?, heightEmu: Long): Float {
    return when (placeholderType?.lowercase(Locale.ROOT)) {
        "title", "ctrtitle" -> 32f
        "subtitle" -> 22f
        "dt", "ftr", "sldnum" -> 12f
        else -> if (heightEmu >= DEFAULT_SLIDE_HEIGHT_EMU / 3) 20f else 16f
    }
}

private fun isTitlePlaceholder(placeholderType: String?): Boolean {
    return when (placeholderType?.lowercase(Locale.ROOT)) {
        "title", "ctrtitle" -> true
        else -> false
    }
}

private fun List<MutableGroupTransform>.scaleRatio(): Double = fold(1.0) { ratio, group ->
    ratio * (group.width.toDouble() / group.childWidth) / (group.height.toDouble() / group.childHeight)
}

private fun List<MutableGroupTransform>.drawingTransforms(): List<DrawingTransform> = mapIndexedNotNull { index, group ->
    if (group.rotation == 0f && !group.flipH && !group.flipV) null else {
        val bounds = transformEmuRect(EmuRect(group.x, group.y, group.width, group.height), subList(0, index))
        DrawingTransform.create(bounds, group.rotation, group.flipH, group.flipV, subList(0, index).scaleRatio())
    }
}

private fun transformEmuRect(rect: EmuRect, groupStack: List<MutableGroupTransform>): EmuRect {
    var x = rect.x.toFloat()
    var y = rect.y.toFloat()
    var width = rect.width.toFloat()
    var height = rect.height.toFloat()

    groupStack.asReversed().forEach { group ->
        val scaleX = group.width.toFloat() / group.childWidth.coerceAtLeast(1L).toFloat()
        val scaleY = group.height.toFloat() / group.childHeight.coerceAtLeast(1L).toFloat()
        x = group.x + ((x - group.childX) * scaleX)
        y = group.y + ((y - group.childY) * scaleY)
        width *= scaleX
        height *= scaleY
    }

    return EmuRect(
        x = x.toLong().coerceAtLeast(0L),
        y = y.toLong().coerceAtLeast(0L),
        width = width.toLong().coerceAtLeast(1L),
        height = height.toLong().coerceAtLeast(1L)
    )
}

private fun appendLineBreak(buffer: StringBuilder?) {
    if (buffer != null && buffer.isNotEmpty() && buffer.last() != '\n') {
        buffer.append('\n')
    }
}

private fun normalizeText(value: String): String {
    return value
        .replace("\r\n", "\n")
        .lineSequence()
        .map { it.trim() }
        .filter { it.isNotBlank() }
        .joinToString("\n")
        .trim()
}

private fun String?.toAndroidColorOrNull(): Int? {
    val raw = this?.trim()?.removePrefix("#") ?: return null
    if (raw.length != 6 && raw.length != 8) return null
    return runCatching { Color.parseColor("#$raw") }.getOrNull()
}

private fun String?.toSysColorOrNull(): Int? {
    return when (this?.trim()?.lowercase(Locale.ROOT)) {
        "window", "menu", "btnhighlight" -> Color.WHITE
        "windowtext", "menutext", "btntext", "captiontext" -> Color.rgb(18, 18, 18)
        else -> null
    }
}

private fun String?.toThemeColorOrNull(): Int? {
    return when (this?.trim()?.lowercase(Locale.ROOT)) {
        "accent1", "phclr" -> Color.rgb(68, 114, 196)
        "accent2" -> Color.rgb(237, 125, 49)
        "accent3" -> Color.rgb(165, 165, 165)
        "accent4" -> Color.rgb(255, 192, 0)
        "accent5" -> Color.rgb(91, 155, 213)
        "accent6" -> Color.rgb(112, 173, 71)
        "tx1", "dk1", "black" -> Color.rgb(18, 18, 18)
        "tx2", "dk2", "dkgray", "gray" -> Color.rgb(64, 64, 64)
        "bg1", "lt1", "white" -> Color.WHITE
        "bg2", "lt2", "ltgray", "silver" -> Color.rgb(242, 242, 242)
        "blue", "navy", "royalblue" -> Color.rgb(68, 114, 196)
        "red", "crimson", "darkred" -> Color.rgb(192, 0, 0)
        "green", "darkgreen", "forestgreen" -> Color.rgb(0, 128, 0)
        "yellow", "gold" -> Color.rgb(255, 192, 0)
        "orange", "darkorange" -> Color.rgb(237, 125, 49)
        "purple", "violet", "indigo" -> Color.rgb(112, 48, 160)
        "teal", "cyan", "aqua" -> Color.rgb(0, 134, 122)
        else -> null
    }
}

private fun localName(rawName: String?): String = rawName?.substringAfter(':').orEmpty()

private fun XmlPullParser.attr(attributeLocalName: String): String? {
    for (index in 0 until attributeCount) {
        if (localName(getAttributeName(index)) == attributeLocalName) {
            return getAttributeValue(index)
        }
    }
    return null
}

private fun InputStream.readBoundedBytes(limit: Int): ByteArray {
    require(limit >= 0) { "Byte limit must not be negative." }
    return ByteArrayOutputStream().use { output ->
        DocumentLimits.copy(this, output, limit.toLong())
        output.toByteArray()
    }
}

/** Oversized destinations must not make BitmapFactory decode a full-resolution source. */
internal fun slideImageSampleSize(width: Int, height: Int, targetWidth: Int, targetHeight: Int): Int {
    val maxWidth = 2L * targetWidth.coerceAtLeast(1)
    val maxHeight = 2L * targetHeight.coerceAtLeast(1)
    val maxPixels = 4L * 1024 * 1024
    var sample = 1
    while (true) {
        val sampledWidth = (width.toLong() + sample - 1) / sample
        val sampledHeight = (height.toLong() + sample - 1) / sample
        if (sampledWidth <= maxWidth && sampledHeight <= maxHeight && sampledWidth * sampledHeight <= maxPixels) return sample
        sample *= 2
    }
}
