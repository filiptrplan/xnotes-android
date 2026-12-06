package com.xnotes.platform

import android.content.Context
import com.xnotes.core.model.PageSize
import com.xnotes.format.sdocx.SamsungImport
import com.xnotes.format.sdocx.SdocxArchive
import java.io.File
import java.io.InterruptedIOException

/**
 * Imports a Samsung Notes export (`.sdocx`): reads it, joins the PDFs its pages are drawn on into
 * one, the way a note holds a single PDF, and builds the note with [SamsungImport].
 *
 * The joined PDF is written in [workDir] and set as the document's PDF; the caller saves the
 * document, which copies the PDF into the note, then deletes it. Everything else written in
 * [workDir] is deleted here, also when the import fails or [isCancelled] stops it.
 */
object SamsungNotesImport {

    /**
     * Throws [com.xnotes.format.sdocx.SdocxFormatException] for a file that is not a readable
     * Samsung Notes note, and [InterruptedIOException] when cancelled. IO.
     */
    fun importSdocx(
        context: Context,
        sdocx: File,
        workDir: File,
        isCancelled: () -> Boolean,
        dpi: Int = PageSize.DEFAULT_DPI,
    ): SamsungImport.Result {
        workDir.mkdirs()
        val temps = ArrayList<File>()
        var joinedFile: File? = null
        try {
            SdocxArchive.open(sdocx).use { archive ->
                var joinedSizes = FloatArray(0)
                val joined = ArrayList<SamsungImport.JoinedPdf>()
                for (id in SamsungImport.pdfMediaIdsToJoin(archive.note)) {
                    if (isCancelled()) throw InterruptedIOException()
                    val part = File.createTempFile("sdocx-pdf-$id-", ".pdf", workDir).also { temps += it }
                    val copied = archive.openMedia(id)?.use { input -> part.outputStream().use { input.copyTo(it) } }
                    // A PDF that is missing or will not open leaves its pages without a background.
                    val sizes = copied?.let { readPdfPageSizes(part) } ?: continue
                    val base = joinedFile
                    if (base == null) {
                        joinedFile = part
                        temps -= part
                    } else {
                        val out = File.createTempFile("sdocx-joined-", ".pdf", workDir).also { temps += it }
                        if (!PdfJoin.append(context, base, part, out, joinedSizes, sizes, isCancelled)) {
                            if (isCancelled()) throw InterruptedIOException()
                            continue
                        }
                        base.delete()
                        joinedFile = out
                        temps -= out
                    }
                    joined += SamsungImport.JoinedPdf(id, joinedSizes.size / 2, sizes)
                    joinedSizes += sizes
                }
                if (isCancelled()) throw InterruptedIOException()
                return SamsungImport.buildDocument(archive.note, joinedFile, joined, dpi)
            }
        } catch (e: Throwable) {
            joinedFile?.delete()
            throw e
        } finally {
            temps.forEach { it.delete() }
        }
    }

    /** The page sizes of [pdf] in points, or null when PDFium cannot open it or it has no pages. */
    private fun readPdfPageSizes(pdf: File): FloatArray? {
        val source = PdfSource.open(pdf)
        try {
            if (source.openError != null) return null
            return source.allPageSizePoints()?.takeIf { it.isNotEmpty() }
        } finally {
            source.close()
        }
    }
}
