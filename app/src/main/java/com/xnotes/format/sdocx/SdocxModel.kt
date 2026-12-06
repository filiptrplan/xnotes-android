package com.xnotes.format.sdocx

/** Thrown when a file is not a Samsung Notes `.sdocx` this reader understands. */
class SdocxFormatException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * What the import takes from a Samsung Notes `.sdocx`: the pages in order, with their PDF
 * backgrounds and handwriting, and enough about everything else to say what was left out.
 * Units are Samsung's page units, about 1752 across a page.
 */
class SdocxNote(
    val pages: List<SdocxPage>,
    /** Media bind id → the entry's file name under `media/`. */
    val media: Map<Int, String>,
    /** The note's typed title and body text, when it has any; not imported, only reported. */
    val title: String?,
    val bodyText: String?,
)

class SdocxPage(
    val uuid: String,
    val width: Int,
    val height: Int,
    /** The page's own background colour as ARGB, when it sets one. */
    val background: Int?,
    /** Where pages of embedded PDFs are drawn on this page; usually none or one. */
    val pdf: List<PdfPaper>,
    /** True when the page has a PDF background stored in an older layout this reader skips. */
    val pdfUnreadable: Boolean,
    val layers: List<SdocxLayer>,
)

/** Page [pageIndex] of the PDF bound as media [mediaId], drawn in the given rectangle. */
data class PdfPaper(
    val mediaId: Int,
    val pageIndex: Int,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
)

class SdocxLayer(
    val visible: Boolean,
    /** The layer's strokes in stored (drawing) order, including those inside groups. */
    val strokes: List<SdocxStroke>,
    /** Objects that are not strokes, by object type id, with how many there were. */
    val skipped: Map<Int, Int>,
)

/**
 * One handwritten stroke. Points are in page units; [pressures] are 0..1 and [times] are
 * milliseconds from the stroke's first point, when the stroke has them.
 */
class SdocxStroke(
    val xs: DoubleArray,
    val ys: DoubleArray,
    val pressures: FloatArray?,
    val times: IntArray?,
    /** ARGB, or null when the stroke does not store one. */
    val argb: Int?,
    /** The pen size in page units, or null when not stored. */
    val size: Float?,
    /** The pen's class name, e.g. `com.samsung.android.sdk.pen.pen.preload.FountainPen`. */
    val penName: String?,
    /** Drawn with Samsung's straight-line mode. */
    val straight: Boolean,
    /**
     * Drawn with the pen's taper turned off, so pressure does not change its width. Samsung stores
     * this as "fixed width" on most pens and as "fixed opacity" on the pencil.
     */
    val fixedWidth: Boolean = false,
    /** Samsung's line type: [LINE_SOLID], [LINE_DASHED] or [LINE_DOTTED]; other values draw solid. */
    val lineType: Int = LINE_SOLID,
) {
    val count: Int get() = xs.size

    companion object {
        const val LINE_SOLID = 0
        const val LINE_DASHED = 1
        const val LINE_DOTTED = 2
    }
}

/** Names for the object type ids, for reports. */
internal object SdocxObjectTypes {
    const val STROKE = 1
    const val CONTAINER = 4
    const val STROKE_GROUP = 100

    fun displayName(type: Int): String = when (type) {
        1 -> "stroke"
        2 -> "text box"
        3 -> "image"
        4 -> "container"
        7 -> "shape"
        8 -> "line"
        9, 15, 18 -> "special stroke"
        10 -> "voice recording"
        11 -> "formula"
        12, 22 -> "table"
        13 -> "web link"
        14 -> "painting"
        16 -> "video"
        17 -> "link"
        20 -> "plot"
        21 -> "math"
        23 -> "code block"
        24 -> "attached file"
        100 -> "stroke group"
        else -> "object type $type"
    }
}
