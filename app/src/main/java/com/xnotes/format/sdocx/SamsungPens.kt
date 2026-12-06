package com.xnotes.format.sdocx

import com.xnotes.core.tools.Tool

/**
 * How a Samsung pen becomes an xnotes tool. Samsung has dozens of pens, most of them textures
 * xnotes does not draw, so they are mapped by family, matched on the root of the pen's class
 * name (`…preload.Marker4` is a marker), which also catches numbered versions not seen yet.
 *
 * [widthFactor] scales Samsung's pen size, after it is scaled to the page, into the xnotes base
 * width; [opacity] is multiplied into the colour's own alpha. [pressureMinFactor], when set, is the
 * width at the lightest touch in place of the tool's own.
 */
data class PenMapping(val tool: Tool, val widthFactor: Double = 1.0, val opacity: Double = 1.0, val pressureMinFactor: Double? = null)

object SamsungPens {

    private val PEN = PenMapping(Tool.PEN)

    private val families: List<Pair<String, PenMapping>> = listOf(
        // Order matters: the first root found in the name wins.
        "highlighter" to PenMapping(Tool.HIGHLIGHTER),
        "marker" to PenMapping(Tool.HIGHLIGHTER),
        "calligraphy" to PenMapping(Tool.CALLIGRAPHY),
        "oblique" to PenMapping(Tool.CALLIGRAPHY),
        "chinesebrush" to PenMapping(Tool.CALLIGRAPHY),
        // Samsung's brush is round and thins almost to nothing at a light touch; the calligraphy
        // pen would widen it on every downstroke.
        "brushpen" to PenMapping(Tool.PEN, pressureMinFactor = 0.1),
        "pencil" to PenMapping(Tool.PEN, opacity = 0.85),
        "crayon" to PenMapping(Tool.PEN, opacity = 0.85),
        "fountainpen" to PEN,
        "inkpen" to PEN,
        "defaultpen" to PEN,
        "brush" to PEN,
        "airbrush" to PEN,
        "magicpen" to PEN,
    )

    /** The mapping for [penName], and whether the name was recognised; unknown names draw as a pen. */
    fun mapPenName(penName: String?): Pair<PenMapping, Boolean> {
        val root = penName?.substringAfterLast('.')?.lowercase() ?: return PEN to false
        for ((key, mapping) in families) if (key in root) return mapping to true
        return PEN to false
    }
}
