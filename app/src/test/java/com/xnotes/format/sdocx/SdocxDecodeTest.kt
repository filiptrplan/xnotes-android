package com.xnotes.format.sdocx

import com.xnotes.format.sdocx.SdocxBytes.Companion.baseFrame
import com.xnotes.format.sdocx.SdocxBytes.Companion.frame
import com.xnotes.format.sdocx.SdocxBytes.Companion.objectRecord
import com.xnotes.format.sdocx.SdocxBytes.Companion.page
import com.xnotes.format.sdocx.SdocxBytes.Companion.strokeFrame
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SdocxDecodeTest {

    private val pens = mapOf(7 to "com.samsung.android.sdk.pen.pen.preload.FountainPen")
    private val points = listOf(10.0 to 20.0, 12.5 to 19.0, 15.03125 to 25.5)
    private val pressures = listOf(0.5f, 0.75f, 0.25f)

    private fun stroke(uuid: String, straight: Boolean = false, pts: List<Pair<Double, Double>> = points) =
        objectRecord(1, uuid, 42L, listOf(baseFrame(uuid, 42L), strokeFrame(pts, pressures.take(pts.size), 0x80FF0000.toInt(), 4.5f, 7, straight)))

    @Test
    fun deltas() {
        assertEquals(1.5, StrokeDecoder.decodeCoordinateDelta(48), 0.0)
        assertEquals(-1.5, StrokeDecoder.decodeCoordinateDelta(0x8000 or 48), 0.0)
        assertEquals(0.25f, StrokeDecoder.decodeUnitDelta(1024), 0f)
        assertEquals(-0.25f, StrokeDecoder.decodeUnitDelta(0x8000 or 1024), 0f)
    }

    @Test
    fun decodesACompressedStroke() {
        val bytes = page("p1", 1752, 2000, emptyList(), listOf(stroke("s1", straight = true)))
        val p = PageDecoder.decodePage(bytes, pens)
        assertEquals(1752, p.width)
        assertEquals(2000, p.height)
        val s = p.layers.single().strokes.single()
        assertArrayEquals(doubleArrayOf(10.0, 12.5, 15.03125), s.xs, 0.0)
        assertArrayEquals(doubleArrayOf(20.0, 19.0, 25.5), s.ys, 0.0)
        assertArrayEquals(floatArrayOf(0.5f, 0.75f, 0.25f), s.pressures, 0f)
        assertArrayEquals(intArrayOf(0, 10, 20), s.times)
        assertEquals(0x80FF0000.toInt(), s.argb)
        assertEquals(4.5f, s.size!!, 0f)
        assertEquals(pens[7], s.penName)
        assertTrue(s.straight)
    }

    /** The style fields of a dotted ballpoint stroke, as Samsung Notes 4 wrote them. */
    private val dottedBallpointFields = 0x678EL
    private val dottedBallpointStyle = (
        "05000000" + "030303ff" + "ade70940" + "04000000" + "ade70940" + "04000000" + "01000000" + "c3f5a83e" + "0200"
        ).chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test
    fun readsTheLineTypeAfterTheOtherStyleFields() {
        val pen = mapOf(4 to "com.samsung.android.sdk.pen.pen.preload.InkPen2")
        val frame = strokeFrame(points, pressures, 0, 0f, 0, style = dottedBallpointFields to dottedBallpointStyle)
        val bytes = page("p1", 1752, 2000, emptyList(), listOf(objectRecord(1, "s1", 42L, listOf(baseFrame("s1", 42L), frame))))
        val s = PageDecoder.decodePage(bytes, pen).layers.single().strokes.single()
        assertEquals(SdocxStroke.LINE_DOTTED, s.lineType)
        assertEquals(pen[4], s.penName)
        assertEquals(0xFF030303.toInt(), s.argb)
        assertEquals(2.1547, s.size!!.toDouble(), 1e-4)
    }

    @Test
    fun aStrokeIsSolidAndTaperedUnlessItSaysOtherwise() {
        val s = PageDecoder.decodePage(page("p1", 1752, 2000, emptyList(), listOf(stroke("s1"))), pens).layers.single().strokes.single()
        assertEquals(SdocxStroke.LINE_SOLID, s.lineType)
        assertFalse(s.fixedWidth)
    }

    @Test
    fun fixedWidthAndFixedOpacityBothTurnTheTaperOff() {
        for (bit in listOf(4, 11)) {
            val frame = strokeFrame(points, pressures, 0, 1f, 7, extraProps = 1L shl bit)
            val bytes = page("p1", 1752, 2000, emptyList(), listOf(objectRecord(1, "s1", 42L, listOf(baseFrame("s1", 42L), frame))))
            assertTrue("bit $bit", PageDecoder.decodePage(bytes, pens).layers.single().strokes.single().fixedWidth)
        }
    }

    @Test
    fun readsPdfRecordsAndBackground() {
        val pdf = listOf(PdfPaper(mediaId = 3, pageIndex = 7, left = 0, top = 0, right = 1752, bottom = 2000))
        val p = PageDecoder.decodePage(page("p1", 1752, 2000, pdf, emptyList(), background = 0xFFE6E6E6.toInt()), pens)
        assertEquals(pdf, p.pdf)
        assertEquals(0xFFE6E6E6.toInt(), p.background)
        assertFalse(p.pdfUnreadable)
    }

    @Test
    fun countsObjectsThatAreNotStrokes() {
        val image = objectRecord(3, "img", 1L, listOf(baseFrame("img", 1L), frame(6, 0, 0, ByteArray(8))))
        val p = PageDecoder.decodePage(page("p1", 1752, 2000, emptyList(), listOf(image, stroke("s1"))), pens)
        val layer = p.layers.single()
        assertEquals(mapOf(3 to 1), layer.skipped)
        assertEquals(1, layer.strokes.size)
    }

    @Test
    fun keepsStrokesInsideAGroup() {
        val group = objectRecord(100, "g", 1L, listOf(baseFrame("g", 1L)), children = 2)
        val p = PageDecoder.decodePage(page("p1", 1752, 2000, emptyList(), listOf(group + stroke("a") + stroke("b"), stroke("c"))), pens)
        assertEquals(3, p.layers.single().strokes.size)
        assertTrue(p.layers.single().skipped.isEmpty())
    }

    @Test
    fun findsTheHashOfAShapeThatDeclaresItselfShort() {
        // The record's size is 4 bytes short of its payload, as some shapes' are; the stroke after
        // it is only read if the reader finds where the shape really ends.
        val shape = objectRecord(7, "shape", 9L, listOf(baseFrame("shape", 9L), frame(6, 0, 0, ByteArray(12))), sizeShortBy = 4)
        val p = PageDecoder.decodePage(page("p1", 1752, 2000, emptyList(), listOf(shape, stroke("s1"))), pens)
        assertEquals(mapOf(7 to 1), p.layers.single().skipped)
        assertEquals(1, p.layers.single().strokes.size)
    }

    @Test
    fun hiddenLayersAreMarked() {
        val p = PageDecoder.decodePage(page("p1", 1752, 2000, emptyList(), listOf(stroke("s1")), layerVisible = false), pens)
        assertFalse(p.layers.single().visible)
    }

    @Test
    fun aStrokeWithNoPointsIsDropped() {
        val p = PageDecoder.decodePage(page("p1", 1752, 2000, emptyList(), listOf(stroke("s0", pts = emptyList()))), pens)
        assertTrue(p.layers.single().strokes.isEmpty())
    }

    @Test
    fun unknownPenIdsLeaveTheNameEmpty() {
        val p = PageDecoder.decodePage(page("p1", 1752, 2000, emptyList(), listOf(stroke("s1"))), emptyMap())
        assertNull(p.layers.single().strokes.single().penName)
    }

    @Test
    fun readsPageOrderAndMediaTable() {
        val order = SdocxBytes().bytes(ByteArray(32)).u16(2)
            .utf16("b").bytes(ByteArray(32)).utf16("a").bytes(ByteArray(32)).toByteArray()
        assertEquals(listOf("b", "a"), SdocxArchive.parsePageOrder(order))

        val record = { id: Int, name: String ->
            val body = SdocxBytes().i32(id).utf16(name).u16(0).u16(1).i64(0L).u8(0).toByteArray()
            SdocxBytes().i32(body.size).bytes(body).toByteArray()
        }
        val media = SdocxBytes().i32(5500).u16(2).bytes(record(0, "0@a.pdf")).bytes(record(4, "4@b.spi"))
            .bytes("EOFX".toByteArray(Charsets.US_ASCII)).toByteArray()
        assertEquals(mapOf(0 to "0@a.pdf", 4 to "4@b.spi"), SdocxArchive.parseMediaInfo(media))
    }

    @Test
    fun mediaFallsBackToEntryNames() {
        assertEquals(emptyMap<Int, String>(), SdocxArchive.parseMediaInfo(ByteArray(8)))
        val names = sequenceOf("note.note", "media/mediaInfo.dat", "media/0@a.pdf", "media/12@b c.spi", "p1.page")
        assertEquals(mapOf(0 to "0@a.pdf", 12 to "12@b c.spi"), SdocxArchive.mediaFromEntryNames(names))
    }

    @Test(expected = SdocxFormatException::class)
    fun aTruncatedPageFails() {
        val bytes = page("p1", 1752, 2000, emptyList(), listOf(stroke("s1")))
        PageDecoder.decodePage(bytes.copyOf(bytes.size - 80), pens)
    }
}
