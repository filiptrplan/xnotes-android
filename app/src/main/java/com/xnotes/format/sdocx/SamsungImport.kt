package com.xnotes.format.sdocx

import com.xnotes.core.model.Document
import com.xnotes.core.model.Orientation
import com.xnotes.core.model.Page
import com.xnotes.core.model.PageSize
import com.xnotes.core.model.PageStyle
import com.xnotes.core.model.PageTemplates
import com.xnotes.core.model.Rgba
import com.xnotes.core.model.Stroke
import com.xnotes.core.tools.Tool
import com.xnotes.core.tools.ToolConfig
import com.xnotes.core.tools.ToolDefaults
import java.io.File
import kotlin.math.abs
import kotlin.math.min

/**
 * Turns a parsed Samsung Notes file into an xnotes [Document].
 *
 * An xnotes note has one background PDF, while a Samsung note can draw on pages of several. The
 * caller joins them first, in the order [pdfMediaIdsToJoin] gives, and tells [buildDocument] where each landed
 * in the joined file and how big its pages are; [buildDocument] then points every page at its page of the
 * joined PDF and sizes it the way a PDF import does, so the ink lands where it was drawn.
 *
 * Samsung's page colour comes over as the paper colour. Like Samsung, xnotes draws a PDF on
 * white over it, so it shows on the pages without one.
 */
object SamsungImport {

    /** Where the PDF bound as [mediaId] starts in the joined file, and its page sizes in points (width, height pairs). */
    class JoinedPdf(val mediaId: Int, val firstPage: Int, val pageSizes: FloatArray)

    class Result(val document: Document, val report: Report)

    /** What came over and what was left out, for the line the app shows after an import. */
    data class Report(
        val pages: Int,
        val strokes: Int,
        /** Objects that are not handwriting, by kind ("image", "text box"), with counts. */
        val skippedObjects: Map<String, Int>,
        /** Pen names that are not recognised; drawn as a plain pen. */
        val unknownPens: Set<String>,
        /** The note has typed text, which is not imported. */
        val typedTextSkipped: Boolean,
        /** Strokes on hidden layers, which are not imported. */
        val hiddenStrokes: Int,
        /** Pages whose PDF background could not be found or read, imported without it. */
        val pdfPagesMissing: Int,
        /** Pages whose PDF background does not fill the page, or that draw on several; their PDF may sit differently. */
        val pdfPagesApproximate: Int,
    )

    /** How far, in page units, a PDF rectangle may be off the page edge and still fill it. */
    private const val EDGE_SLACK = 2

    /** The media ids of the background PDFs, in order of first use: what to join, in this order. */
    fun pdfMediaIdsToJoin(note: SdocxNote): List<Int> =
        visiblePages(note).flatMap { p -> p.pdf.map { it.mediaId } }.distinct()

    /**
     * Builds the document. [joinedPdf] is the joined file, stored on the document as its PDF;
     * it is not opened here. [joined] says where each PDF's pages are in it.
     */
    fun buildDocument(note: SdocxNote, joinedPdf: File?, joined: List<JoinedPdf>, dpi: Int = PageSize.DEFAULT_DPI): Result {
        val byMedia = joined.associateBy { it.mediaId }
        val doc = Document(dpi = dpi)
        doc.pdfFile = joinedPdf.takeIf { joined.isNotEmpty() }
        val plainWidth = PageSize.A4.pixels(Orientation.PORTRAIT, dpi).first

        val pages = visiblePages(note)
        val noteColor = mostCommonColor(pages)
        doc.style = doc.style.copy(pageColor = noteColor)

        var strokes = 0
        var hidden = 0
        var missing = 0
        var approximate = 0
        val skipped = HashMap<String, Int>()
        val unknownPens = HashSet<String>()

        for (sp in pages) {
            val background = sp.pdf.firstOrNull()
            val joinedPage = background?.let { pageInJoinedPdf(it, byMedia[it.mediaId], dpi) }
            if (sp.pdfUnreadable || background != null && joinedPage == null) missing++
            if (joinedPage != null && (sp.pdf.size > 1 || !coversWholePage(background, sp))) approximate++

            val width = joinedPage?.width ?: plainWidth
            val scale = width / sp.width
            val height = joinedPage?.height ?: (sp.height * scale)
            val page = Page(width, height, pdfPage = joinedPage?.index)
            pageColor(sp)?.takeIf { it != noteColor }?.let { page.style = page.style.copy(pageColor = it) }

            for (layer in sp.layers) {
                if (!layer.visible) {
                    hidden += layer.strokes.size
                    continue
                }
                for ((type, n) in layer.skipped) {
                    val kind = SdocxObjectTypes.displayName(type)
                    skipped[kind] = (skipped[kind] ?: 0) + n
                }
                for (s in layer.strokes) {
                    val (mapping, known) = SamsungPens.mapPenName(s.penName)
                    if (!known) unknownPens.add(s.penName?.substringAfterLast('.') ?: "(unnamed)")
                    page.items.add(toXnotesStroke(s, mapping, scale))
                    strokes++
                }
            }
            doc.pages.add(page)
        }
        if (doc.pages.isEmpty()) doc.pages.add(Page.blank(PageSize.A4, Orientation.PORTRAIT, dpi))

        val report = Report(
            pages = doc.pages.size,
            strokes = strokes,
            skippedObjects = skipped,
            unknownPens = unknownPens,
            typedTextSkipped = note.bodyText != null,
            hiddenStrokes = hidden,
            pdfPagesMissing = missing,
            pdfPagesApproximate = approximate,
        )
        return Result(doc, report)
    }

    /** The page's colour as an opaque paper colour, or null when it sets none. */
    private fun pageColor(page: SdocxPage): Rgba? = page.background?.let { Rgba.fromArgb(it).copy(a = 255) }

    /**
     * The colour most pages have, set on the whole note so pages added later match; null when no
     * page sets one. A tie goes to the colour that comes first.
     */
    private fun mostCommonColor(pages: List<SdocxPage>): Rgba? =
        pages.mapNotNull(::pageColor).groupingBy { it }.eachCount().maxByOrNull { it.value }?.key

    /**
     * The note's style once the app's new-note [defaults] are laid over the [imported] one: no
     * ruling, since Samsung's pages are drawn on their own paper, and Samsung's colour over the
     * default one.
     */
    fun styleOverDefaults(imported: PageStyle, defaults: PageStyle): PageStyle {
        val style = defaults.withTemplate(PageTemplates.NONE, PageTemplates.NONE)
        return imported.pageColor?.let { style.copy(pageColor = it) } ?: style
    }

    /** A page of the joined PDF: its index there, and its size in document pixels. */
    private class JoinedPage(val index: Int, val width: Double, val height: Double)

    /**
     * Finds the page of the joined PDF that [background] names, and converts its size from PDF
     * points to document pixels. Null when the PDF was not joined or has no such page.
     */
    private fun pageInJoinedPdf(background: PdfPaper, pdf: JoinedPdf?, dpi: Int): JoinedPage? {
        if (pdf == null || background.pageIndex < 0 || background.pageIndex >= pdf.pageSizes.size / 2) return null
        val w = pdf.pageSizes[2 * background.pageIndex]
        val h = pdf.pageSizes[2 * background.pageIndex + 1]
        if (w < 1f || h < 1f) return null
        return JoinedPage(pdf.firstPage + background.pageIndex, w / 72.0 * dpi, h / 72.0 * dpi)
    }

    /** Whether the PDF is drawn over the whole page, give or take [EDGE_SLACK]. */
    private fun coversWholePage(p: PdfPaper, page: SdocxPage): Boolean =
        abs(p.left) <= EDGE_SLACK && abs(p.top) <= EDGE_SLACK &&
            abs(p.right - page.width) <= EDGE_SLACK && abs(p.bottom - page.height) <= EDGE_SLACK

    /**
     * The pages Samsung Notes shows. It keeps an empty page at the end that repeats the one before
     * it, which it does not show; those are dropped.
     */
    internal fun visiblePages(note: SdocxNote): List<SdocxPage> {
        val pages = note.pages.toMutableList()
        while (pages.size > 1) {
            val last = pages.last()
            val before = pages[pages.size - 2]
            val empty = last.layers.all { it.strokes.isEmpty() && it.skipped.isEmpty() }
            val repeats = last.width == before.width && last.height == before.height && last.pdf == before.pdf &&
                last.background == before.background
            if (!empty || !repeats) break
            pages.removeAt(pages.size - 1)
        }
        return pages
    }

    /** One Samsung stroke as an xnotes stroke, scaled from page units by [scale]. */
    private fun toXnotesStroke(s: SdocxStroke, mapping: PenMapping, scale: Double): Stroke {
        val dashed = s.lineType == SdocxStroke.LINE_DASHED || s.lineType == SdocxStroke.LINE_DOTTED
        val tool = if (dashed && mapping.tool != Tool.HIGHLIGHTER) Tool.DASHED else mapping.tool
        val argb = s.argb ?: 0xFF000000.toInt()
        val color = Rgba.fromArgb(argb)
        val alpha = color.a / 255.0 * mapping.opacity
        val base = ToolDefaults.configFor(tool)
        val width = s.size?.let { it * scale * mapping.widthFactor } ?: base.baseWidth
        val config = if (tool == Tool.HIGHLIGHTER) {
            base.copy(
                baseWidth = width,
                rgba = color.copy(a = 255),
                highlighterAlpha = alpha.coerceIn(ToolConfig.OPACITY_MIN, 1.0),
            )
        } else {
            base.copy(
                baseWidth = width,
                rgba = color.copy(a = 255),
                opacityEnabled = alpha < 1.0,
                opacity = alpha.coerceIn(ToolConfig.OPACITY_MIN, 1.0),
                pressureEnabled = base.pressureEnabled && !s.fixedWidth,
                pressureMinFactor = mapping.pressureMinFactor ?: base.pressureMinFactor,
            ).let { if (tool == Tool.DASHED) withSamsungDashes(it, s.lineType) else it }
        }
        val n = s.count
        val xs = DoubleArray(n) { s.xs[it] * scale }
        val ys = DoubleArray(n) { s.ys[it] * scale }
        val ps = DoubleArray(n) { s.pressures?.get(it)?.toDouble() ?: 1.0 }
        val ts = s.times?.let { t -> DoubleArray(n) { t[it].toDouble() } }
        // The engine's smoothing lengths are measured against the hand: ink drawn at zoom z gets
        // them scaled by 1 / z. Samsung's units are the hand's here, scaled by [scale] onto the
        // page, which is ink drawn at zoom 1 / scale; capped at 1 as the editor caps it.
        val smoothScale = min(1.0, scale)
        val stroke = Stroke(tool, config, emptyList(), straight = s.straight, smoothScale = smoothScale)
        stroke.setSamples(xs, ys, ps, ts, n)
        return stroke
    }

    /**
     * Samsung's dash rhythm, measured on its ballpoint, in pen widths. xnotes caps each dash with a
     * round end half a width long, which lengthens the dash and shortens the gap by a width, so the
     * dot is a dash of almost no length.
     */
    private fun withSamsungDashes(config: ToolConfig, lineType: Int): ToolConfig {
        val w = config.baseWidth
        return if (lineType == SdocxStroke.LINE_DOTTED) {
            config.copy(dashLength = 0.2 * w, dashGap = 2.0 * w)
        } else {
            config.copy(dashLength = 3.0 * w, dashGap = 3.0 * w)
        }
    }
}
