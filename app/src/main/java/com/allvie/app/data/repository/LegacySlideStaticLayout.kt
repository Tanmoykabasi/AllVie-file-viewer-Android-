package com.allvie.app.data.repository

import org.apache.poi.ddf.AbstractEscherOptRecord
import org.apache.poi.ddf.EscherArrayProperty
import org.apache.poi.ddf.EscherBSERecord
import org.apache.poi.ddf.EscherChildAnchorRecord
import org.apache.poi.ddf.EscherClientAnchorRecord
import org.apache.poi.ddf.EscherContainerRecord
import org.apache.poi.ddf.EscherPropertyTypes
import org.apache.poi.ddf.EscherPropertyTypes.*
import org.apache.poi.ddf.EscherRecordTypes
import org.apache.poi.ddf.EscherSimpleProperty
import org.apache.poi.ddf.EscherSpRecord
import org.apache.poi.ddf.EscherSpgrRecord
import org.apache.poi.ddf.EscherTextboxRecord
import org.apache.poi.hslf.model.textproperties.CharFlagsTextProp
import org.apache.poi.hslf.model.textproperties.TextProp
import org.apache.poi.hslf.model.textproperties.TextPropCollection
import org.apache.poi.hslf.record.ColorSchemeAtom
import org.apache.poi.hslf.record.Document
import org.apache.poi.hslf.record.EscherTextboxWrapper
import org.apache.poi.hslf.record.FontEntityAtom
import org.apache.poi.hslf.record.HSLFEscherClientDataRecord
import org.apache.poi.hslf.record.MainMaster
import org.apache.poi.hslf.record.OEPlaceholderAtom
import org.apache.poi.hslf.record.OutlineTextRefAtom
import org.apache.poi.hslf.record.PersistPtrHolder
import org.apache.poi.hslf.record.PositionDependentRecord
import org.apache.poi.hslf.record.Record
import org.apache.poi.hslf.record.SheetContainer
import org.apache.poi.hslf.record.Slide
import org.apache.poi.hslf.record.StyleTextPropAtom
import org.apache.poi.hslf.record.TextBytesAtom
import org.apache.poi.hslf.record.TextCharsAtom
import org.apache.poi.hslf.record.TextHeaderAtom
import org.apache.poi.hslf.record.UserEditAtom
import org.apache.poi.hslf.usermodel.HSLFSlideShowImpl
import org.apache.poi.sl.usermodel.ShapeType
import org.apache.poi.sl.usermodel.StrokeStyle.LineDash
import org.apache.poi.util.LittleEndian
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.zip.InflaterInputStream
import kotlin.math.abs
import kotlin.math.roundToLong

internal data class LegacySlideStaticLayout(
    val widthEmu: Long,
    val heightEmu: Long,
    val background: LegacySlideBackground,
    val elements: List<LegacySlideElement>
)

internal sealed interface LegacySlideBackground {
    data class Solid(val color: Int) : LegacySlideBackground
    data class Gradient(val colors: List<Int>, val angleDeg: Float) : LegacySlideBackground
    data class Image(val image: LegacySlideImage) : LegacySlideBackground
}

internal data class LegacySlideRect(val x: Long, val y: Long, val width: Long, val height: Long)
internal data class LegacySlideImage(val bytes: ByteArray, val contentType: String?)
internal data class LegacySlideCrop(val left: Float, val top: Float, val right: Float, val bottom: Float)
internal data class LegacySlideTableRow(val height: Long, val cells: List<LegacySlideTableCell>)
internal enum class LegacySlideTableBorderSide { LEFT, RIGHT, TOP, BOTTOM }
internal data class LegacySlideTableBorder(val color: Int, val widthEmu: Long, val dash: String?)

// Offsets are UTF-16, end-exclusive, and refer to the normalized text on the parent.
internal data class LegacySlideTextRun(
    val start: Int,
    val end: Int,
    val fontFamily: String?,
    val isBold: Boolean,
    val isItalic: Boolean,
    val fontSize: Float,
    val textColor: Int
)

internal data class LegacySlideTableCell(
    val text: String = "",
    val fillColor: Int? = null,
    val fontSize: Float = 14f,
    val isBold: Boolean = false,
    val textColor: Int = BLACK,
    val align: String? = null,
    val verticalAnchor: String? = null,
    val colSpan: Int = 1,
    val rowSpan: Int = 1,
    val hMerge: Boolean = false,
    val vMerge: Boolean = false,
    // Each slot (including a continuation) owns just its segment of a cell's perimeter.
    val borders: Map<LegacySlideTableBorderSide, LegacySlideTableBorder> = emptyMap(),
    val fontFamily: String? = null,
    val isItalic: Boolean = false,
    val textRuns: List<LegacySlideTextRun> = emptyList()
)

internal data class LegacySlideTransform(
    val rect: LegacySlideRect, val rotation: Float, val flipH: Boolean, val flipV: Boolean, val scaleRatio: Double
)

internal sealed interface LegacySlideElement {
    val rect: LegacySlideRect
    val transforms: List<LegacySlideTransform>

    data class Shape(
        override val rect: LegacySlideRect,
        val preset: String?,
        val fillColor: Int?,
        val strokeColor: Int?,
        val strokeWidthEmu: Long?,
        val isDashedStroke: Boolean,
        val text: String,
        val fontSize: Float,
        val isBold: Boolean,
        val textColor: Int,
        val align: String?,
        val verticalAnchor: String?,
        override val transforms: List<LegacySlideTransform> = emptyList(),
        val fontFamily: String? = null,
        val isItalic: Boolean = false,
        val textRuns: List<LegacySlideTextRun> = emptyList()
    ) : LegacySlideElement

    data class Picture(
        override val rect: LegacySlideRect,
        val image: LegacySlideImage,
        val crop: LegacySlideCrop?,
        val strokeColor: Int?,
        val strokeWidthEmu: Long?,
        override val transforms: List<LegacySlideTransform> = emptyList()
    ) : LegacySlideElement

    data class Table(
        override val rect: LegacySlideRect,
        val rows: List<LegacySlideTableRow>,
        val columnWidths: List<Long>,
        override val transforms: List<LegacySlideTransform> = emptyList()
    ) : LegacySlideElement

    data class Line(
        override val rect: LegacySlideRect,
        val color: Int,
        val strokeWidthEmu: Long,
        val hasStartArrow: Boolean,
        val hasEndArrow: Boolean,
        val isDashed: Boolean,
        val flipH: Boolean,
        val flipV: Boolean,
        override val transforms: List<LegacySlideTransform> = emptyList()
    ) : LegacySlideElement
}

private const val EMU_PER_MASTER_UNIT = 1587.5 // 576 master units/inch; 914400 EMU/inch.
private const val FIXED_ONE = 65536f
private const val WHITE = -1
private const val BLACK = -16777216
private const val MAX_GROUP_DEPTH = 32
private const val MAX_TABLE_CELLS = 10_000
private const val MAX_TEXT_RUNS = 4096
private const val MAX_METAFILE_BYTES = 2 * 1024 * 1024
private const val MAX_RETAINED_PICTURE_BYTES = 24L * 1024 * 1024

internal fun countLegacyStaticSlides(show: HSLFSlideShowImpl): Int = LegacyRecordIndex(show).slides.size

internal fun readLegacySlideStaticLayout(
    show: HSLFSlideShowImpl,
    position: Int,
    maxImageBytes: Int,
    maxImages: Int,
    maxSlides: Int = 512
): LegacySlideStaticLayout? {
    val index = LegacyRecordIndex(show)
    check(index.slides.size <= maxSlides) { "Presentation exceeds the $maxSlides slide limit." }
    val (slide, outline) = index.slides.getOrNull(position) ?: index.slides.firstOrNull() ?: return null
    val size = index.document.documentAtom
    val width = size.slideSizeX.takeIf { it > 0 } ?: 5760L
    val height = size.slideSizeY.takeIf { it > 0 } ?: 4320L
    val master = index.masters[slide.slideAtom.masterID]
    val baseMaster = master as? MainMaster
        ?: (master as? Slide)?.slideAtom?.masterID?.let { index.masters[it] as? MainMaster }
    return LegacySlideReader(show, index.document, maxImageBytes, maxImages)
        .read(slide, master, baseMaster, outline, width.toDouble().emu(), height.toDouble().emu())
}

// The order comes from the active Document's SlideListWithText, not file offsets: a save
// can append edited slides at the end of the stream without moving them in the deck.
private class LegacyRecordIndex(show: HSLFSlideShowImpl) {
    private val records = show.records
    private val byOffset = records.filterIsInstance<PositionDependentRecord>().associateBy { it.lastOnDiskOffset }
    private val byPersistId = buildMap {
        for (record in records.filterIsInstance<PersistPtrHolder>().sortedBy { it.lastOnDiskOffset }) {
            putAll(record.slideLocationsLookup)
        }
    }
    private fun record(id: Int): PositionDependentRecord? = byOffset[byPersistId[id]]

    val document = records.filterIsInstance<UserEditAtom>().maxByOrNull { it.lastOnDiskOffset }
        ?.let { record(it.docPersistRef) as? Document }
        ?: records.filterIsInstance<Document>().lastOrNull()
        ?: throw IllegalStateException("Legacy presentation has no document record.")

    val slides = document.slideSlideListWithText?.slideAtomsSets.orEmpty().mapNotNull { entry ->
        val slide = record(entry.slidePersistAtom.refID) as? Slide ?: return@mapNotNull null
        if (slide.slideAtom == null) null else slide to entry.slideRecords
    }

    val masters by lazy {
        document.masterSlideListWithText?.slideAtomsSets.orEmpty().mapNotNull { entry ->
            val master = record(entry.slidePersistAtom.refID) as? SheetContainer ?: return@mapNotNull null
            entry.slidePersistAtom.slideIdentifier to master
        }.toMap()
    }
}

private class LegacySheet(
    val record: SheetContainer,
    val colorScheme: ColorSchemeAtom?,
    val baseMaster: MainMaster?,
    outline: Array<Record> = emptyArray()
) {
    val outlines by lazy {
        val indices = outline.indices.filter { outline[it] is TextHeaderAtom } + outline.size
        indices.zipWithNext { start, end -> outline.asList().subList(start, end) }
    }
    val textStyles by lazy { baseMaster?.txMasterStyleAtoms.orEmpty().associateBy { it.textType } }
}

private class LegacySlideReader(
    private val show: HSLFSlideShowImpl,
    private val document: Document,
    private val maxImageBytes: Int,
    private val maxImages: Int
) {
    private val images = mutableMapOf<Int, LegacySlideImage>()
    private var retainedPictureBytes = 0L
    private val missingImages = mutableSetOf<Int>()
    private val fontFamilies by lazy {
        document.environment?.fontCollection?.childRecords.orEmpty().filterIsInstance<FontEntityAtom>()
            .mapNotNull { atom -> atom.fontName.takeIf { it.isNotBlank() }?.let { (atom.fontIndex and 0xfff) to it } }
            .toMap()
    }
    private val defaultTextStyle by lazy { document.environment?.txMasterStyleAtom }
    private val blipStore by lazy {
        document.ppDrawingGroup?.dggContainer
            ?.getChildById<EscherContainerRecord>(EscherContainerRecord.BSTORE_CONTAINER)
    }
    private val picturesEntry by lazy {
        val root = show.directory
        if (show.documentEncryptionAtom != null || !root.hasEntryCaseInsensitive("Pictures")) null
        else root.getEntryCaseInsensitive("Pictures") as? org.apache.poi.poifs.filesystem.DocumentEntry
    }

    fun read(
        slide: Slide,
        master: SheetContainer?,
        baseMaster: MainMaster?,
        outline: Array<Record>,
        widthEmu: Long,
        heightEmu: Long
    ): LegacySlideStaticLayout {
        val slideAtom = slide.slideAtom
        val ownScheme = slide.colorScheme
        val masterScheme = master?.colorScheme ?: baseMaster?.colorScheme
        val scheme = if (slideAtom.followMasterScheme) masterScheme ?: ownScheme else ownScheme
        val masterSheet = master?.let { LegacySheet(it, masterScheme, baseMaster) }
        val sheet = LegacySheet(slide, scheme, baseMaster, outline)
        val backgroundSheet = if (slideAtom.followMasterBackground) masterSheet ?: sheet else sheet
        val background = background(backgroundSheet, scheme)
        val elements = buildList {
            // Masters' placeholder examples are not slide content.
            if (slideAtom.followMasterObjects && masterSheet != null) {
                appendSheet(masterSheet, this, skipPlaceholders = true)
            }
            appendSheet(sheet, this, skipPlaceholders = false)
        }
        return LegacySlideStaticLayout(widthEmu, heightEmu, background, elements)
    }

    private fun background(owner: LegacySheet, scheme: ColorSchemeAtom?): LegacySlideBackground {
        val shape = owner.record.ppDrawing?.dgContainer
            ?.getChildById<EscherContainerRecord>(EscherContainerRecord.SP_CONTAINER)
        val opt = shape?.options()
        val fallback = scheme?.let { bgr(it.backgroundColourRGB) } ?: WHITE
        val foreground = opt?.fillColor(scheme) ?: fallback
        return when (opt?.value(FILL__FILLTYPE)) {
            2, 3 -> image(opt.value(FILL__PATTERNTEXTURE))?.let(LegacySlideBackground::Image)
                ?: LegacySlideBackground.Solid(foreground)
            4, 5, 6, 7, 8 -> {
                val stops = opt.lookup<EscherArrayProperty>(FILL__SHADECOLORS)?.let { array ->
                    (0 until array.numberOfElementsInArray.coerceAtMost(256)).mapNotNull { index ->
                        val stop = array.getElement(index)
                        if (stop.size < 8) return@mapNotNull null
                        escherColor(LittleEndian.getInt(stop, 0), scheme)?.let {
                            LittleEndian.getInt(stop, 4) to it
                        }
                    }.sortedBy { it.first }.map { it.second }
                }.orEmpty()
                val colors = if (stops.size >= 2) stops else listOf(
                    opt.color(FILL__FILLBACKCOLOR, FILL__BACKOPACITY, scheme) ?: fallback,
                    foreground
                )
                LegacySlideBackground.Gradient(colors, -(opt.value(FILL__ANGLE) ?: 0) / FIXED_ONE)
            }
            else -> LegacySlideBackground.Solid(foreground)
        }
    }

    private fun appendSheet(sheet: LegacySheet, out: MutableList<LegacySlideElement>, skipPlaceholders: Boolean) {
        val root = sheet.record.ppDrawing?.dgContainer
            ?.getChildById<EscherContainerRecord>(EscherContainerRecord.SPGR_CONTAINER) ?: return
        appendChildren(root, sheet, Transform(), out, skipPlaceholders, 0)
    }

    private fun appendChildren(
        group: EscherContainerRecord,
        sheet: LegacySheet,
        transform: Transform,
        out: MutableList<LegacySlideElement>,
        skipPlaceholders: Boolean,
        depth: Int
    ) {
        if (depth >= MAX_GROUP_DEPTH) return
        for (shape in group.childContainers.drop(1)) {
            val isGroup = shape.recordId == EscherContainerRecord.SPGR_CONTAINER
            val header = if (isGroup) shape.childContainers.firstOrNull() ?: continue else shape
            val sp = header.getChildById<EscherSpRecord>(EscherSpRecord.RECORD_ID) ?: continue
            if (sp.flags and (EscherSpRecord.FLAG_DELETED or EscherSpRecord.FLAG_BACKGROUND) != 0) continue
            if (skipPlaceholders && header.placeholder() != null) continue
            val opt = header.options()
            if (opt.value(GROUPSHAPE__HIDDEN)?.let { it and 0x00020002 == 0x00020002 } == true) continue
            val anchor = header.masterAnchor() ?: continue
            val rect = transform.rect(anchor)
            if (isGroup) {
                val childTransform = transform.forGroup(anchor, header, sp.flags, rect)
                val tableFlags = header.getChildById<AbstractEscherOptRecord>(EscherRecordTypes.USER_DEFINED.typeID)
                    .value(GROUPSHAPE__TABLEPROPERTIES) ?: opt.value(GROUPSHAPE__TABLEPROPERTIES) ?: 0
                if (tableFlags and 1 != 0) {
                    table(shape, sheet, rect, childTransform)?.let(out::add)
                } else {
                    appendChildren(shape, sheet, childTransform, out, skipPlaceholders, depth + 1)
                }
            } else {
                shape(header, sp, sheet, anchor, transform, rect)?.let(out::add)
            }
        }
    }

    private fun shape(
        shape: EscherContainerRecord,
        sp: EscherSpRecord,
        sheet: LegacySheet,
        anchor: MasterRect,
        transform: Transform,
        rect: LegacySlideRect
    ): LegacySlideElement? {
        val opt = shape.options()
        val scheme = sheet.colorScheme
        val type = ShapeType.forId(sp.shapeType.toInt(), false)
        val isLine = type == ShapeType.LINE || type == ShapeType.STRAIGHT_CONNECTOR_1 ||
            sp.flags and EscherSpRecord.FLAG_CONNECTOR != 0
        if (!isLine && (rect.width <= 0 || rect.height <= 0)) return null
        val preset = when (type) {
            ShapeType.RECT -> "rect"
            ShapeType.ROUND_RECT -> "roundRect"
            ShapeType.ELLIPSE -> "ellipse"
            ShapeType.TRIANGLE -> "triangle"
            ShapeType.DIAMOND -> "diamond"
            ShapeType.HEXAGON -> "hexagon"
            ShapeType.CHEVRON -> "chevron"
            ShapeType.HOME_PLATE -> "homePlate"
            ShapeType.RIGHT_ARROW -> "rightArrow"
            ShapeType.STAR_5 -> "star5"
            else -> null
        }
        val blip = opt.value(BLIP__BLIPTODISPLAY)?.takeIf { it > 0 }
        val line = opt.value(LINESTYLE__NOLINEDRAWDASH)
        val stroke = if (line == null || line and 8 != 0) {
            opt.color(LINESTYLE__COLOR, LINESTYLE__OPACITY, scheme)
                ?: if (isLine || preset != null || line != null && blip == null) scheme.textColor() else null
        } else null
        val strokeWidth = opt.value(LINESTYLE__LINEWIDTH)?.takeIf { it > 0 }?.toLong()
        val dashed = (opt.value(LINESTYLE__LINEDASHING) ?: 0) > 0
        val drawing = transform.withDrawing(rect, sp.flags, opt.value(TRANSFORM__ROTATION))
        if (isLine) {
            return LegacySlideElement.Line(
                rect, stroke ?: return null, strokeWidth ?: 12700L,
                (opt.value(LINESTYLE__LINESTARTARROWHEAD) ?: 0) > 0,
                (opt.value(LINESTYLE__LINEENDARROWHEAD) ?: 0) > 0,
                dashed,
                (anchor.x2 < anchor.x1) xor (transform.sx < 0),
                (anchor.y2 < anchor.y1) xor (transform.sy < 0), drawing
            )
        }
        if (blip != null) {
            val picture = image(blip) ?: return null
            val crop = LegacySlideCrop(
                opt.fraction(BLIP__CROPFROMLEFT), opt.fraction(BLIP__CROPFROMTOP),
                opt.fraction(BLIP__CROPFROMRIGHT), opt.fraction(BLIP__CROPFROMBOTTOM)
            ).takeUnless { it.left == 0f && it.top == 0f && it.right == 0f && it.bottom == 0f }
            return LegacySlideElement.Picture(rect, picture, crop, stroke, strokeWidth, drawing)
        }
        val text = text(shape, sheet)
        val fill = opt.fillColor(scheme)
        if (preset == null && text.text.isBlank() && fill == null) return null
        return LegacySlideElement.Shape(
            rect, preset ?: if (fill != null) "rect" else null, fill, stroke, strokeWidth, dashed,
            text.text, text.fontSize, text.isBold, text.textColor, text.align, text.verticalAnchor, drawing,
            fontFamily = text.fontFamily, isItalic = text.isItalic, textRuns = text.textRuns
        )
    }

    private fun table(
        group: EscherContainerRecord,
        sheet: LegacySheet,
        rect: LegacySlideRect,
        transform: Transform
    ): LegacySlideElement.Table? {
        // Native HSLF tables are groups of cell rectangles plus separate lines. POI's HSLFTable
        // constructor calls getAnchor() during grid initialization; derive the grid from Escher instead.
        val cells = group.childContainers.drop(1).mapNotNull { cell ->
            val anchor = cell.masterAnchor() ?: return@mapNotNull null
            val sp = cell.getChildById<EscherSpRecord>(EscherSpRecord.RECORD_ID) ?: return@mapNotNull null
            if (sp.flags and (EscherSpRecord.FLAG_DELETED or EscherSpRecord.FLAG_CONNECTOR) != 0) return@mapNotNull null
            val type = ShapeType.forId(sp.shapeType.toInt(), false)
            if (type != ShapeType.RECT && type != ShapeType.TEXT_BOX) return@mapNotNull null
            val scaled = transform.rect(anchor)
            if (scaled.width <= 0 || scaled.height <= 0) null else scaled to cell
        }
        if (cells.isEmpty() || cells.size > MAX_TABLE_CELLS) return null
        val xs = cells.flatMap { (r, _) -> listOf(r.x, r.x + r.width) }.distinct().sorted()
        val ys = cells.flatMap { (r, _) -> listOf(r.y, r.y + r.height) }.distinct().sorted()
        val cols = xs.size - 1
        val rowCount = ys.size - 1
        if (cols <= 0 || rowCount <= 0 || cols.toLong() * rowCount > MAX_TABLE_CELLS) return null
        val grid = Array(rowCount) { Array(cols) { LegacySlideTableCell() } }
        for ((bounds, cell) in cells) {
            val col = xs.binarySearch(bounds.x)
            val row = ys.binarySearch(bounds.y)
            val endCol = xs.binarySearch(bounds.x + bounds.width)
            val endRow = ys.binarySearch(bounds.y + bounds.height)
            val text = text(cell, sheet, 14f)
            val fill = tableCellFill(cell.options(), sheet.colorScheme)
            grid[row][col] = text.copy(fillColor = fill, colSpan = endCol - col, rowSpan = endRow - row)
            for (r in row until endRow) for (c in col until endCol) {
                if (r == row && c == col) continue
                grid[r][c] = LegacySlideTableCell(hMerge = c > col, vMerge = r > row)
            }
        }
        applyTableBorders(group, sheet.colorScheme, transform, xs, ys, grid)
        val tableRect = rect.takeIf { it.width > 0 && it.height > 0 }
            ?: LegacySlideRect(xs.first(), ys.first(), xs.last() - xs.first(), ys.last() - ys.first())
        return LegacySlideElement.Table(
            tableRect, ys.zipWithNext().mapIndexed { i, (a, b) -> LegacySlideTableRow(b - a, grid[i].toList()) },
            xs.zipWithNext { a, b -> b - a }, transform.transforms
        )
    }

    private fun tableCellFill(opt: AbstractEscherOptRecord?, scheme: ColorSchemeAtom?): Int? {
        val flags = opt.value(FILL__NOFILLHITTEST) ?: 0
        if (flags and 0x00100000 != 0 && flags and 0x10 == 0) return 0 // fUseFilled, !fFilled
        return opt.fillColor(scheme) ?: WHITE.takeIf {
            // OfficeArt's default solid foreground is white, but don't imply a fill unless enabled.
            flags and 0x00100010 == 0x00100010 && opt.value(FILL__FILLCOLOR) == null &&
                (opt.value(FILL__FILLTYPE) ?: 0) == 0
        }
    }

    private fun applyTableBorders(
        group: EscherContainerRecord,
        scheme: ColorSchemeAtom?,
        transform: Transform,
        xs: List<Long>,
        ys: List<Long>,
        grid: Array<Array<LegacySlideTableCell>>
    ) {
        val rows = grid.size
        val cols = grid[0].size
        // OfficeArt anchors are quantized in master units. Allow two units of rounding drift,
        // scaled into the same coordinate system as the cell edges.
        val toleranceX = (2 * abs(transform.sx)).emu().coerceAtLeast(1)
        val toleranceY = (2 * abs(transform.sy)).emu().coerceAtLeast(1)
        // Flatten each axis with contiguous runs. Even overlapping full-width lines only visit
        // each segment once for a visible line and once for an explicitly hidden line.
        val seen = java.util.BitSet()
        val visible = java.util.BitSet()
        val verticalBase = ys.size * cols

        fun put(row: Int, col: Int, side: LegacySlideTableBorderSide, border: LegacySlideTableBorder) {
            val cell = grid[row][col]
            grid[row][col] = cell.copy(borders = cell.borders + (side to border))
        }

        for (line in group.childContainers.asReversed()) {
            val sp = line.getChildById<EscherSpRecord>(EscherSpRecord.RECORD_ID) ?: continue
            if (sp.flags and EscherSpRecord.FLAG_DELETED != 0) continue
            when (ShapeType.forId(sp.shapeType.toInt(), false)) {
                ShapeType.LINE, ShapeType.STRAIGHT_CONNECTOR_1 -> Unit
                else -> continue
            }
            val anchor = line.masterAnchor() ?: continue
            val bounds = transform.rect(anchor)
            val opt = line.options()
            if ((opt.value(TRANSFORM__ROTATION) ?: 0) != 0) continue
            val isHorizontal = abs(anchor.x2.toLong() - anchor.x1) >= abs(anchor.y2.toLong() - anchor.y1)
            val edge: Int
            val start: Int
            val end: Int
            val base: Int
            if (isHorizontal) {
                if (bounds.height > toleranceY) continue
                edge = ys.tableEdge(bounds.y + bounds.height / 2, toleranceY)
                start = xs.tableEdge(bounds.x, toleranceX)
                end = xs.tableEdge(bounds.x + bounds.width, toleranceX)
                base = edge * cols
            } else {
                if (bounds.width > toleranceX) continue
                edge = xs.tableEdge(bounds.x + bounds.width / 2, toleranceX)
                start = ys.tableEdge(bounds.y, toleranceY)
                end = ys.tableEdge(bounds.y + bounds.height, toleranceY)
                base = verticalBase + edge * rows
            }
            if (edge < 0 || start < 0 || end <= start) continue

            val border = tableLineBorder(opt, scheme)
            val draws = border.color ushr 24 != 0
            val occupied = if (draws) visible else seen
            // A later visible line wins, but an invisible overlay never erases a visible line.
            var index = occupied.nextClearBit(base + start)
            while (index < base + end) {
                seen.set(index)
                if (draws) visible.set(index)
                val slot = index - base
                if (isHorizontal) {
                    if (edge == rows || !grid[edge][slot].vMerge) {
                        if (edge > 0) put(edge - 1, slot, LegacySlideTableBorderSide.BOTTOM, border)
                        if (edge < rows) put(edge, slot, LegacySlideTableBorderSide.TOP, border)
                    }
                } else if (edge == cols || !grid[slot][edge].hMerge) {
                    if (edge > 0) put(slot, edge - 1, LegacySlideTableBorderSide.RIGHT, border)
                    if (edge < cols) put(slot, edge, LegacySlideTableBorderSide.LEFT, border)
                }
                index = occupied.nextClearBit(index + 1)
            }
        }
    }

    private fun List<Long>.tableEdge(coordinate: Long, tolerance: Long): Int {
        val result = binarySearch(coordinate)
        if (result >= 0) return result
        val next = -result - 1
        val before = getOrNull(next - 1)?.let { coordinate - it } ?: Long.MAX_VALUE
        val after = getOrNull(next)?.let { it - coordinate } ?: Long.MAX_VALUE
        return when {
            before <= after && before <= tolerance -> next - 1
            after <= tolerance -> next
            else -> -1
        }
    }

    private fun tableLineBorder(opt: AbstractEscherOptRecord?, scheme: ColorSchemeAtom?): LegacySlideTableBorder {
        val flags = opt.value(LINESTYLE__NOLINEDRAWDASH) ?: 0
        val color = when {
            flags and 0x00080000 != 0 && flags and 0x8 == 0 -> 0 // fUsefLine, !fLine
            else -> opt.color(LINESTYLE__COLOR, LINESTYLE__OPACITY, scheme) ?: scheme.textColor()
        }
        val width = opt.value(LINESTYLE__LINEWIDTH)?.takeIf { it > 0 }?.toLong() ?: 9_525L // 0.75 pt
        val dash = when (opt.value(LINESTYLE__LINEDASHING)?.let(LineDash::fromNativeId)) {
            LineDash.DOT -> "dot"
            LineDash.DASH -> "dash"
            LineDash.DASH_DOT -> "dashdot"
            LineDash.LG_DASH -> "lgdash"
            LineDash.LG_DASH_DOT -> "lgdashdot"
            LineDash.LG_DASH_DOT_DOT -> "lgdashdotdot"
            LineDash.SYS_DASH -> "sysdash"
            LineDash.SYS_DOT -> "sysdot"
            LineDash.SYS_DASH_DOT -> "sysdashdot"
            LineDash.SYS_DASH_DOT_DOT -> "sysdashdotdot"
            else -> null
        }
        return LegacySlideTableBorder(color, width, dash)
    }

    private fun text(shape: EscherContainerRecord, sheet: LegacySheet, defaultSize: Float = 18f): LegacySlideTableCell {
        val textbox = shape.getChildById<EscherTextboxRecord>(EscherTextboxRecord.RECORD_ID)
            ?: return LegacySlideTableCell(fontSize = defaultSize)
        val embedded = EscherTextboxWrapper(textbox).childRecords
        val outlineIndex = embedded.filterIsInstance<OutlineTextRefAtom>().firstOrNull()?.textIndex
        val records = outlineIndex?.let { sheet.outlines.getOrNull(it) } ?: embedded.asList()
        val rawText = records.firstNotNullOfOrNull {
            when (it) {
                is TextCharsAtom -> it.text
                is TextBytesAtom -> it.text
                else -> null
            }
        }.orEmpty()
        val style = records.filterIsInstance<StyleTextPropAtom>().firstOrNull()
        style?.setParentTextSize(rawText.length)
        val characterStyles = style?.characterStyles.orEmpty()
        val paragraphStyles = style?.paragraphStyles.orEmpty()
        val paragraphStyle = paragraphStyles.firstOrNull()
        val type = records.filterIsInstance<TextHeaderAtom>().firstOrNull()?.textType
        val masterStyle = sheet.textStyles[type]
        fun resolveCharacterStyle(local: TextPropCollection?, paragraph: TextPropCollection?): LegacyCharacterStyle {
            val level = paragraph.level()
            val master = masterStyle?.characterStyles.atLevel(level)
            val defaults = defaultTextStyle?.characterStyles.atLevel(level)
            return characterStyle(local, master, defaults, sheet.colorScheme, defaultSize)
        }
        val base = resolveCharacterStyle(characterStyles.firstOrNull(), paragraphStyle)
        val masterParagraph = masterStyle?.paragraphStyles.atLevel(paragraphStyle.level())
        // HSLFTextShape.getVerticalAlignment() can enumerate and instantiate master shapes.
        val anchor = shape.options().value(TEXT__ANCHORTEXT)
        val verticalAnchor = when (anchor) {
            1, 4 -> "MIDDLE"
            2, 5, 7, 9 -> "BOTTOM"
            0, 3, 6, 8 -> "TOP"
            else -> null
        }
        val alignment = (paragraphStyle?.findByName<TextProp>("alignment")
            ?: masterParagraph?.findByName<TextProp>("alignment"))?.value
        return LegacySlideTableCell(
            text = rawText.replace('\r', '\n').replace('\u000b', '\n'),
            fontSize = base.size,
            isBold = base.bold,
            textColor = base.color,
            align = when (alignment) {
                0 -> "LEFT"
                1 -> "CENTER"
                2 -> "RIGHT"
                3, 4, 5, 6 -> "JUSTIFY"
                else -> if (anchor in setOf(3, 4, 5, 8, 9)) "CENTER" else null
            },
            verticalAnchor = verticalAnchor,
            fontFamily = base.family,
            isItalic = base.italic,
            textRuns = textRuns(rawText.length, characterStyles, paragraphStyles, base, ::resolveCharacterStyle)
        )
    }

    private fun characterStyle(
        local: TextPropCollection?,
        master: TextPropCollection?,
        defaults: TextPropCollection?,
        scheme: ColorSchemeAtom?,
        defaultSize: Float
    ): LegacyCharacterStyle {
        val colorIndex = (local?.findByName<TextProp>("font.color") ?: master?.findByName<TextProp>("font.color"))?.value
        val color = colorIndex?.let { value ->
            when (val index = value ushr 24) {
                in 0..7 -> scheme?.getColor(index)?.let(::bgr)
                254 -> bgr(value)
                else -> null
            }
        } ?: scheme.textColor()
        val size = (local?.findByName<TextProp>("font.size") ?: master?.findByName<TextProp>("font.size"))?.value
        val flags = local?.findByName<CharFlagsTextProp>(CharFlagsTextProp.NAME)
        val masterFlags = master?.findByName<CharFlagsTextProp>(CharFlagsTextProp.NAME)
        val defaultFlags = defaults?.findByName<CharFlagsTextProp>(CharFlagsTextProp.NAME)
        val bold = flags.valueIfSpecified(CharFlagsTextProp.BOLD_IDX)
            ?: masterFlags?.getSubValue(CharFlagsTextProp.BOLD_IDX) ?: false
        val italic = flags.valueIfSpecified(CharFlagsTextProp.ITALIC_IDX)
            ?: masterFlags.valueIfSpecified(CharFlagsTextProp.ITALIC_IDX)
            ?: defaultFlags?.getSubValue(CharFlagsTextProp.ITALIC_IDX) ?: false
        return LegacyCharacterStyle(
            fontFamily(local) ?: fontFamily(master) ?: fontFamily(defaults), bold, italic,
            size?.takeIf { it in 1..400 }?.toFloat() ?: defaultSize, color
        )
    }

    private fun fontFamily(style: TextPropCollection?): String? = style?.let {
        fontFamilies[it.findByName<TextProp>("font.index")?.value]
            ?: fontFamilies[it.findByName<TextProp>("ansi.font.index")?.value]
    }

    private fun CharFlagsTextProp?.valueIfSpecified(index: Int): Boolean? =
        if (this != null && writeMask and (1 shl index) != 0) getSubValue(index) else null

    private fun TextPropCollection?.level(): Int = (this?.indentLevel?.toInt() ?: 0).coerceAtLeast(0)

    private fun List<TextPropCollection>?.atLevel(level: Int): TextPropCollection? =
        this?.let { it.getOrNull(level) ?: it.lastOrNull() }

    private data class LegacyCharacterStyle(
        val family: String?, val bold: Boolean, val italic: Boolean, val size: Float, val color: Int
    ) {
        fun run(start: Int, end: Int) = LegacySlideTextRun(start, end, family, bold, italic, size, color)
    }

    private fun textRuns(
        length: Int,
        characters: List<TextPropCollection>,
        paragraphs: List<TextPropCollection>,
        base: LegacyCharacterStyle,
        resolve: (TextPropCollection?, TextPropCollection?) -> LegacyCharacterStyle
    ): List<LegacySlideTextRun> {
        // Both atom streams count UTF-16 units, including a possible extra terminal character.
        // Sweep their boundaries together so inherited styles can change at a paragraph boundary.
        val runs = mutableListOf<LegacySlideTextRun>()
        var index = 0
        var nextCharacter = 0
        var nextParagraph = 0
        var characterEnd = 0
        var paragraphEnd = 0
        var character: TextPropCollection? = null
        var paragraph: TextPropCollection? = null
        var current: LegacyCharacterStyle? = null
        var runStart = 0
        fun end(style: TextPropCollection?) =
            index + (style?.charactersCovered ?: (length - index)).coerceIn(0, length - index)
        while (index < length) {
            while (characterEnd <= index) {
                character = characters.getOrNull(nextCharacter++)
                characterEnd = end(character)
            }
            while (paragraphEnd <= index) {
                paragraph = paragraphs.getOrNull(nextParagraph++)
                paragraphEnd = end(paragraph)
            }
            val resolved = resolve(character, paragraph)
            if (resolved != current) {
                if (current != null) {
                    // Avoid sending an unbounded number of spans to the renderer.
                    if (runs.size == MAX_TEXT_RUNS - 1) return emptyList()
                    runs += current.run(runStart, index)
                }
                current = resolved
                runStart = index
            }
            index = minOf(characterEnd, paragraphEnd)
        }
        if (current != null && (runs.isNotEmpty() || current != base)) runs += current.run(runStart, length)
        return runs
    }

    private fun image(index: Int?): LegacySlideImage? {
        if (index == null || index <= 0 || index in missingImages) return null
        images[index]?.let { return it }
        val store = blipStore ?: return null
        if (index > store.childCount) return null
        val record = store.getChild(index - 1) as? EscherBSERecord ?: return null
        val image = when (val inline = record.blipRecord) {
            is org.apache.poi.ddf.EscherBitmapBlip -> rasterImage(inline.recordId, inline.picturedata)
            is org.apache.poi.ddf.EscherMetafileBlip -> {
                val data = inline.picturedata
                val mime = metafileMime(inline.recordId)
                if (mime != null && data.size in 1..MAX_METAFILE_BYTES && fitsImageBudget(data.size)) LegacySlideImage(data, mime) else null
            }
            else -> streamImage(record.offset)
        }
        if (image == null) missingImages += index else {
            images[index] = image
            retainedPictureBytes += image.bytes.size
        }
        return image
    }

    private fun streamImage(offset: Int): LegacySlideImage? {
        val entry = picturesEntry ?: return null
        if (offset < 0 || offset > entry.size - 8) return null
        return show.directory.createDocumentInputStream(entry).use { input ->
            if (input.skip(offset.toLong()) != offset.toLong()) return@use null
            val header = ByteArray(8)
            input.readFully(header)
            val signature = LittleEndian.getUShort(header, 0)
            val type = LittleEndian.getShort(header, 2)
            val length = LittleEndian.getInt(header, 4)
            if (length <= 0 || length > entry.size - offset - 8) return@use null
            val vectorMime = metafileMime(type)
            if (vectorMime != null) {
                val baseSignature = if (vectorMime == "image/emf") 0x3d40 else 0x2160
                val uidSize = when (signature xor baseSignature) { 0 -> 16; 16 -> 32; else -> return@use null }
                if (length < uidSize + 34 || input.skip(uidSize.toLong()) != uidSize.toLong()) return@use null
                val info = ByteArray(34).also { input.readFully(it) }
                val expanded = LittleEndian.getInt(info, 0)
                val stored = LittleEndian.getInt(info, 28)
                if (expanded !in 1..MAX_METAFILE_BYTES || stored !in 1..MAX_METAFILE_BYTES ||
                    stored > length - uidSize - 34 || !fitsImageBudget(expanded) || info[33].toInt() and 255 != 0xfe
                ) return@use null
                val compressed = info[32].toInt() and 255
                if (compressed != 0 && (compressed != 0xfe || expanded != stored)) return@use null
                val data = ByteArray(stored).also { input.readFully(it) }
                val payload = if (compressed == 0xfe) data else inflateMetafile(data, expanded) ?: return@use null
                return@use LegacySlideImage(payload, vectorMime)
            }
            if (!isRasterBlip(type)) return@use null
            // Raster BLIPs start with one or two 16-byte UIDs and a one-byte tag.
            val prefix = if (signature and 0x10 == 0) 17 else 33
            if (length <= prefix || length > entry.size - offset - 8) return@use null
            val size = length - prefix
            if (!fitsImageBudget(size)) return@use null
            if (input.skip(prefix.toLong()) != prefix.toLong()) return@use null
            rasterImage(type, ByteArray(size).also { input.readFully(it) })
        }
    }

    private fun rasterImage(type: Short, data: ByteArray): LegacySlideImage? {
        if (!isRasterBlip(type) || data.isEmpty()) return null
        if (!fitsImageBudget(data.size)) return null
        val pngType = EscherRecordTypes.BLIP_PNG.typeID
        val bytes = when (type) {
            pngType -> {
                // Some producer variants include an extra UID before the PNG signature.
                if (data.isPng(0)) data else if (data.isPng(16)) data.copyOfRange(16, data.size) else return null
            }
            EscherRecordTypes.BLIP_DIB.typeID -> bmp(data) ?: return null
            else -> data
        }
        if (!fitsImageBudget(bytes.size)) return null
        val mime = when (type) {
            pngType -> "image/png"
            EscherRecordTypes.BLIP_DIB.typeID -> "image/bmp"
            else -> "image/jpeg"
        }
        return LegacySlideImage(bytes, mime)
    }

    // Oversized pictures are omitted from their own slide, not published as a deck-wide failure.
    private fun fitsImageBudget(size: Int): Boolean = size <= maxImageBytes && images.size < maxImages &&
        retainedPictureBytes + size <= MAX_RETAINED_PICTURE_BYTES

}

private fun metafileMime(type: Short): String? = when (type) {
    EscherRecordTypes.BLIP_EMF.typeID -> "image/emf"
    EscherRecordTypes.BLIP_WMF.typeID -> "image/wmf"
    else -> null
}

private fun inflateMetafile(input: ByteArray, size: Int): ByteArray? = try {
    InflaterInputStream(ByteArrayInputStream(input)).use { stream ->
        val data = ByteArray(size)
        var offset = 0
        while (offset < size) {
            val read = stream.read(data, offset, size - offset)
            if (read <= 0) return@use null
            offset += read
        }
        if (stream.read() == -1) data else null
    }
} catch (_: IOException) { null }

private fun isRasterBlip(type: Short) = type == EscherRecordTypes.BLIP_JPEG.typeID ||
    type == EscherRecordTypes.BLIP_PNG.typeID || type == EscherRecordTypes.BLIP_DIB.typeID ||
    (type.toInt() and 0xffff) == 0xf02a // OfficeArtBlipJPEG (CMYK).

private fun ByteArray.isPng(offset: Int) = size - offset >= 8 &&
    LittleEndian.getLong(this, offset) == 0x0a1a0a0d474e5089L

private fun bmp(dib: ByteArray): ByteArray? {
    if (dib.size < 40 || dib.size > Int.MAX_VALUE - 14) return null
    val header = LittleEndian.getInt(dib, 0)
    if (header !in 40..dib.size) return null
    val bits = LittleEndian.getUShort(dib, 14)
    val compression = LittleEndian.getInt(dib, 16)
    val colors = LittleEndian.getInt(dib, 32).takeIf { it > 0 } ?: if (bits in 1..8) 1 shl bits else 0
    val masks = if (header == 40 && compression == 3) 12 else if (header == 40 && compression == 6) 16 else 0
    val pixelOffset = 14L + header + masks + colors * 4L
    if (pixelOffset >= dib.size + 14) return null
    return ByteArray(dib.size + 14).also { bmp ->
        LittleEndian.putShort(bmp, 0, 0x4d42.toShort())
        LittleEndian.putInt(bmp, 2, bmp.size)
        LittleEndian.putInt(bmp, 10, pixelOffset.toInt())
        dib.copyInto(bmp, 14)
    }
}

private fun EscherContainerRecord.placeholder(): OEPlaceholderAtom? =
    getChildById<HSLFEscherClientDataRecord>(EscherRecordTypes.CLIENT_DATA.typeID)
        ?.hslfChildRecords?.filterIsInstance<OEPlaceholderAtom>()?.firstOrNull()

private data class MasterRect(val x1: Int, val y1: Int, val x2: Int, val y2: Int)

private fun EscherContainerRecord.masterAnchor(): MasterRect? {
    val child = getChildById<EscherChildAnchorRecord>(EscherChildAnchorRecord.RECORD_ID)
    if (child != null) return MasterRect(child.dx1, child.dy1, child.dx2, child.dy2)
    val client = getChildById<EscherClientAnchorRecord>(EscherClientAnchorRecord.RECORD_ID) ?: return null
    // EscherClientAnchorRecord's generic field names are from spreadsheets; PPT has y1,x1,x2,y2.
    return MasterRect(client.col1.toInt(), client.flag.toInt(), client.dx1.toInt(), client.row1.toInt())
}

private data class Transform(
    val sx: Double = 1.0, val sy: Double = 1.0, val tx: Double = 0.0, val ty: Double = 0.0,
    val transforms: List<LegacySlideTransform> = emptyList()
) {
    fun rect(anchor: MasterRect): LegacySlideRect {
        val x1 = (anchor.x1 * sx + tx).emu()
        val y1 = (anchor.y1 * sy + ty).emu()
        val x2 = (anchor.x2 * sx + tx).emu()
        val y2 = (anchor.y2 * sy + ty).emu()
        return LegacySlideRect(minOf(x1, x2), minOf(y1, y2), abs(x2 - x1), abs(y2 - y1))
    }

    fun withDrawing(rect: LegacySlideRect, flags: Int, rotationValue: Int?): List<LegacySlideTransform> {
        val flipH = flags and EscherSpRecord.FLAG_FLIPHORIZ != 0
        val flipV = flags and EscherSpRecord.FLAG_FLIPVERT != 0
        val rotation = (rotationValue ?: 0) / FIXED_ONE
        if (!flipH && !flipV && rotation == 0f) return transforms
        return transforms + LegacySlideTransform(rect, rotation, flipH, flipV, sx / sy)
    }

    fun forGroup(anchor: MasterRect, group: EscherContainerRecord, flags: Int, rect: LegacySlideRect): Transform {
        val drawing = withDrawing(rect, flags, group.options().value(TRANSFORM__ROTATION))
        val inner = group.getChildById<EscherSpgrRecord>(EscherSpgrRecord.RECORD_ID) ?: return copy(transforms = drawing)
        val width = inner.rectX2.toDouble() - inner.rectX1
        val height = inner.rectY2.toDouble() - inner.rectY1
        val scaleX = if (width == 0.0) sx else sx * (anchor.x2.toDouble() - anchor.x1) / width
        val scaleY = if (height == 0.0) sy else sy * (anchor.y2.toDouble() - anchor.y1) / height
        return Transform(scaleX, scaleY,
            tx + anchor.x1 * sx - inner.rectX1 * scaleX,
            ty + anchor.y1 * sy - inner.rectY1 * scaleY, drawing)
    }

}

private fun Double.emu(): Long = (this * EMU_PER_MASTER_UNIT).roundToLong()

private fun EscherContainerRecord.options(): AbstractEscherOptRecord? =
    getChildById<AbstractEscherOptRecord>(EscherRecordTypes.OPT.typeID)
        ?: getChildById<AbstractEscherOptRecord>(EscherRecordTypes.USER_DEFINED.typeID)

private fun AbstractEscherOptRecord?.value(key: EscherPropertyTypes): Int? =
    (this?.lookup<org.apache.poi.ddf.EscherProperty>(key) as? EscherSimpleProperty)?.propertyValue

private fun AbstractEscherOptRecord?.fraction(key: EscherPropertyTypes): Float =
    ((value(key) ?: 0) / FIXED_ONE).coerceIn(0f, 1f)

private fun AbstractEscherOptRecord?.fillColor(scheme: ColorSchemeAtom?): Int? {
    val fillFlags = value(FILL__NOFILLHITTEST) ?: 0
    if (fillFlags and 0x00100000 != 0 && fillFlags and 0x10 == 0) return null
    return color(FILL__FILLCOLOR, FILL__FILLOPACITY, scheme)
}

private fun AbstractEscherOptRecord?.color(
    key: EscherPropertyTypes,
    opacity: EscherPropertyTypes,
    scheme: ColorSchemeAtom?
): Int? {
    val color = value(key)?.let { escherColor(it, scheme) } ?: return null
    val alpha = value(opacity)?.let { ((it / FIXED_ONE).coerceIn(0f, 1f) * 255 + 0.5f).toInt() } ?: 255
    return (color and 0x00ffffff) or (alpha shl 24)
}

private fun escherColor(value: Int, scheme: ColorSchemeAtom?): Int? {
    if (value and 0x08000000 != 0) {
        val index = value and 0xff
        return if (index in 0..7) scheme?.getColor(index)?.let(::bgr) else null
    }
    // Indexed system/palette colors need an OS palette, unlike explicit BGR and scheme colors.
    if (value and 0x11000000 != 0) return null
    return bgr(value)
}

private fun bgr(value: Int): Int = BLACK or ((value and 0xff) shl 16) or
    (value and 0xff00) or ((value ushr 16) and 0xff)

private fun ColorSchemeAtom?.textColor(): Int = this?.let { bgr(it.textAndLinesColourRGB) } ?: BLACK
