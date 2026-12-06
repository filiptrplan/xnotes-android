package com.xnotes.format.sdocx

import com.xnotes.core.model.PageStyle
import com.xnotes.core.model.PageTemplates
import com.xnotes.core.model.Rgba
import com.xnotes.core.model.Stroke
import com.xnotes.core.tools.Tool
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class SamsungImportTest {

    private fun stroke(
        pen: String?,
        argb: Int = 0xFF102030.toInt(),
        size: Float = 4f,
        vararg pts: Pair<Double, Double> = arrayOf(100.0 to 200.0, 300.0 to 400.0),
        fixedWidth: Boolean = false,
        lineType: Int = SdocxStroke.LINE_SOLID,
    ) =
        SdocxStroke(
            xs = pts.map { it.first }.toDoubleArray(),
            ys = pts.map { it.second }.toDoubleArray(),
            pressures = FloatArray(pts.size) { 0.5f },
            times = IntArray(pts.size) { it * 10 },
            argb = argb,
            size = size,
            penName = pen?.let { "com.samsung.android.sdk.pen.pen.preload.$it" },
            straight = false,
            fixedWidth = fixedWidth,
            lineType = lineType,
        )

    private fun page(
        uuid: String,
        pdf: List<PdfPaper> = emptyList(),
        strokes: List<SdocxStroke> = emptyList(),
        skipped: Map<Int, Int> = emptyMap(),
        height: Int = 2000,
        visible: Boolean = true,
        background: Int? = null,
    ) = SdocxPage(uuid, 1752, height, background, pdf, false, listOf(SdocxLayer(visible, strokes, skipped)))

    private fun paper(media: Int, index: Int, height: Int = 2000) = PdfPaper(media, index, 0, 0, 1752, height)

    private fun note(vararg pages: SdocxPage, body: String? = null) = SdocxNote(pages.toList(), emptyMap(), "t", body)

    // A 1752 x 2000-unit page as PDF points (width, height) that keep its shape.
    private val sizeA = floatArrayOf(876f, 1000f, 876f, 1000f, 876f, 1000f)
    private val sizeB = floatArrayOf(438f, 500f)

    @Test
    fun pdfsAreJoinedInOrderOfFirstUse() {
        val n = note(page("1", listOf(paper(5, 0))), page("2", listOf(paper(2, 0))), page("3", listOf(paper(5, 2))))
        assertEquals(listOf(5, 2), SamsungImport.pdfMediaIdsToJoin(n))
    }

    @Test
    fun pagesPointAtTheirPageOfTheJoinedPdf() {
        val n = note(
            page("1", listOf(paper(5, 2)), listOf(stroke("FountainPen"))),
            page("2", listOf(paper(2, 0))),
            page("3", listOf(paper(5, 2))),
        )
        val joined = File("joined.pdf")
        val r = SamsungImport.buildDocument(n, joined, listOf(SamsungImport.JoinedPdf(5, 0, sizeA), SamsungImport.JoinedPdf(2, 3, sizeB)), dpi = 144)
        val pages = r.document.pages
        assertSame(joined, r.document.pdfFile)
        assertEquals(listOf(2, 3, 2), pages.map { it.pdfPage })
        // 876 pt at 144 dpi is 1752 px: Samsung's units at scale 1.
        assertEquals(1752.0, pages[0].width, 1e-9)
        assertEquals(2000.0, pages[0].height, 1e-9)
        assertEquals(876.0, pages[1].width, 1e-9)
        val s = pages[0].items.single() as Stroke
        assertEquals(100.0, s.xAt(0), 1e-6)
        assertEquals(400.0, s.yAt(1), 1e-6)
        assertEquals(0, r.report.pdfPagesMissing)
    }

    @Test
    fun inkIsScaledWithThePage() {
        val n = note(page("1", listOf(paper(0, 0)), listOf(stroke("FountainPen", size = 4f))))
        // A PDF page half as big in points: everything is drawn at half scale.
        val r = SamsungImport.buildDocument(n, File("j.pdf"), listOf(SamsungImport.JoinedPdf(0, 0, sizeB)), dpi = 144)
        val s = r.document.pages.single().items.single() as Stroke
        assertEquals(50.0, s.xAt(0), 1e-6)
        assertEquals(200.0, s.yAt(1), 1e-6)
        assertEquals(2.0, s.config.baseWidth, 1e-6)
    }

    @Test
    fun pensMapToTools() {
        val n = note(page("1", strokes = listOf(
            stroke("FountainPen"),
            stroke("Marker4", argb = 0x47FFEE00),
            stroke("MontblancCalligraphyPen"),
            stroke("Pencil2"),
            stroke("SomethingNew"),
            stroke("BrushPen"),
        )))
        val r = SamsungImport.buildDocument(n, null, emptyList())
        val tools = r.document.pages.single().items.map { (it as Stroke).tool }
        assertEquals(listOf(Tool.PEN, Tool.HIGHLIGHTER, Tool.CALLIGRAPHY, Tool.PEN, Tool.PEN, Tool.PEN), tools)
        val brush = r.document.pages.single().items[5] as Stroke
        assertEquals(0.1, brush.config.pressureMinFactor, 1e-9)
        val marker = r.document.pages.single().items[1] as Stroke
        assertEquals(255, marker.config.rgba.a)
        assertEquals(0x47 / 255.0, marker.config.highlighterAlpha, 1e-9)
        val pencil = r.document.pages.single().items[3] as Stroke
        assertTrue(pencil.config.opacityEnabled)
        assertEquals(0.85, pencil.config.opacity, 1e-9)
        val pen = r.document.pages.single().items[0] as Stroke
        assertFalse(pen.config.opacityEnabled)
        assertEquals(setOf("SomethingNew"), r.report.unknownPens)
    }

    @Test
    fun anUntaperedPenIgnoresPressure() {
        val n = note(page("1", strokes = listOf(stroke("InkPen2"), stroke("InkPen2", fixedWidth = true))))
        val (tapered, fixed) = SamsungImport.buildDocument(n, null, emptyList()).document.pages.single().items.map { it as Stroke }
        assertTrue(tapered.config.pressureEnabled)
        assertFalse(fixed.config.pressureEnabled)
    }

    @Test
    fun dashedAndDottedLinesBecomeTheDashedPen() {
        val n = note(page("1", strokes = listOf(
            stroke("InkPen2", lineType = SdocxStroke.LINE_DASHED),
            stroke("InkPen2", lineType = SdocxStroke.LINE_DOTTED),
            stroke("Marker4", argb = 0x47FFEE00, lineType = SdocxStroke.LINE_DASHED),
        )))
        val (dashed, dotted, marker) = SamsungImport.buildDocument(n, null, emptyList()).document.pages.single().items.map { it as Stroke }
        assertEquals(Tool.DASHED, dashed.tool)
        assertEquals(Tool.DASHED, dotted.tool)
        assertTrue(dotted.config.dashLength < dotted.config.baseWidth)
        assertTrue(dashed.config.dashLength > dashed.config.baseWidth)
        assertEquals(Tool.HIGHLIGHTER, marker.tool)
    }

    @Test
    fun aPageWithoutPdfIsAPlainA4WidePage() {
        val r = SamsungImport.buildDocument(note(page("1", strokes = listOf(stroke("FountainPen")))), null, emptyList())
        val p = r.document.pages.single()
        assertNull(p.pdfPage)
        assertNull(r.document.pdfFile)
        assertEquals(1240.157, p.width, 1e-3)
        assertEquals(2000 * p.width / 1752, p.height, 1e-9)
    }

    @Test
    fun thePageColourComesOver() {
        val grey = 0xFFE6E6E6.toInt()
        val orange = 0xFFF4E4D7.toInt()
        val n = note(
            page("1", strokes = listOf(stroke("FountainPen")), background = grey),
            page("2", strokes = listOf(stroke("FountainPen")), background = orange),
            page("3", strokes = listOf(stroke("FountainPen")), background = grey),
            page("4", strokes = listOf(stroke("FountainPen"))),
        )
        val doc = SamsungImport.buildDocument(n, null, emptyList()).document
        // The colour most pages have is the note's, so pages added later match; the others keep their own.
        assertEquals(Rgba(0xE6, 0xE6, 0xE6), doc.style.pageColor)
        assertEquals(listOf(null, Rgba(0xF4, 0xE4, 0xD7), null, null), doc.pages.map { it.style.pageColor })
    }

    @Test
    fun thePageColourOutlivesTheNewNoteDefaults() {
        val doc = SamsungImport.buildDocument(note(page("1", background = 0xFFF4E4D7.toInt())), null, emptyList()).document
        val defaults = PageStyle(pageColor = Rgba(255, 255, 255), template = PageTemplates.BUILT_IN.first(), spacing = 40.0)
        val style = SamsungImport.styleOverDefaults(doc.style, defaults)
        assertEquals(Rgba(0xF4, 0xE4, 0xD7), style.pageColor)
        assertEquals(PageTemplates.NONE, style.template)
        // Without a colour of its own, the note takes the default one.
        assertEquals(Rgba(255, 255, 255), SamsungImport.styleOverDefaults(PageStyle(), defaults).pageColor)
    }

    @Test
    fun aNoteWithoutPageColoursKeepsTheThemePaper() {
        val doc = SamsungImport.buildDocument(note(page("1", strokes = listOf(stroke("FountainPen")))), null, emptyList()).document
        assertNull(doc.style.pageColor)
        assertNull(doc.pages.single().style.pageColor)
    }

    @Test
    fun aHiddenRepeatOfTheLastPageIsDropped() {
        val n = note(page("1", listOf(paper(0, 0)), listOf(stroke("FountainPen"))), page("2", listOf(paper(0, 0))))
        assertEquals(1, SamsungImport.visiblePages(n).size)
        // A last page that differs from the one before it is shown, empty or not.
        val m = note(page("1", listOf(paper(0, 0))), page("2", listOf(paper(0, 1))))
        assertEquals(2, SamsungImport.visiblePages(m).size)
    }

    @Test
    fun theReportSaysWhatWasLeftOut() {
        val n = note(
            page("1", listOf(paper(9, 0)), listOf(stroke("FountainPen")), skipped = mapOf(3 to 2, 2 to 1)),
            page("2", strokes = listOf(stroke("FountainPen")), visible = false, height = 1000),
            body = "typed",
        )
        val r = SamsungImport.buildDocument(n, null, emptyList())
        assertEquals(mapOf("image" to 2, "text box" to 1), r.report.skippedObjects)
        assertEquals(1, r.report.hiddenStrokes)
        assertEquals(1, r.report.strokes)
        assertEquals(1, r.report.pdfPagesMissing)
        assertTrue(r.report.typedTextSkipped)
        assertNull(r.document.pages[0].pdfPage)
    }
}
