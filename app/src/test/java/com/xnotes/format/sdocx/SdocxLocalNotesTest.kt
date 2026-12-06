package com.xnotes.format.sdocx

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Imports real Samsung Notes exports from the folder in `XNOTES_SDOCX_DIR`, which stay out of the
 * repo, and prints a line per note to compare with other readers. Skipped when it is unset.
 */
class SdocxLocalNotesTest {

    private val dir = System.getenv("XNOTES_SDOCX_DIR")?.let(::File)

    @Test
    fun importsLocalNotes() {
        assumeTrue(dir != null && dir.isDirectory)
        val files = dir!!.listFiles { f -> f.name.endsWith(".sdocx") }!!.sortedBy { it.name }
        for (file in files) {
            SdocxArchive.open(file).use { a ->
                val note = a.note
                for (p in note.pages) for (l in p.layers) for (s in l.strokes) {
                    // Ink can run a little past the edge; anything far outside means a misread.
                    val slack = 100.0
                    assertTrue("${file.name} ${p.uuid}", s.xs.all { it > -slack && it < p.width + slack })
                    assertTrue("${file.name} ${p.uuid}", s.ys.all { it > -slack && it < p.height + slack })
                    assertTrue("${file.name} ${p.uuid}", s.pressures!!.all { it in 0f..1f })
                }
                // Pretend every PDF has pages shaped like the Samsung pages drawn on them.
                var first = 0
                val joined = SamsungImport.pdfMediaIdsToJoin(note).map { id ->
                    val count = note.pages.flatMap { it.pdf }.filter { it.mediaId == id }.maxOf { it.pageIndex } + 1
                    val shape = note.pages.first { p -> p.pdf.any { it.mediaId == id } }
                    val sizes = FloatArray(2 * count) { if (it % 2 == 0) shape.width * 0.5f else shape.height * 0.5f }
                    SamsungImport.JoinedPdf(id, first, sizes).also { first += count }
                }
                val r = SamsungImport.buildDocument(note, File("joined.pdf"), joined).report
                assertEquals(0, r.pdfPagesMissing)
                val pens = note.pages.flatMap { p -> p.layers.flatMap { it.strokes } }
                    .groupingBy { it.penName?.substringAfterLast('.') ?: "?" }.eachCount()
                println("${file.name}: ${note.pages.size} stored / ${r.pages} shown pages, ${r.strokes} strokes, " +
                    "${joined.size} PDFs, pens $pens, skipped ${r.skippedObjects}, unknown pens ${r.unknownPens}, " +
                    "typed text ${r.typedTextSkipped}, hidden ${r.hiddenStrokes}, approximate PDFs ${r.pdfPagesApproximate}, " +
                    "backgrounds ${note.pages.map { p -> (p.background?.let { "%08x".format(it) } ?: "none") + if (p.pdf.isEmpty()) "" else "+pdf" }.distinct()}")
            }
        }
    }
}
