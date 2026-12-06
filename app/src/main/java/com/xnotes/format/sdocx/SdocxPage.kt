package com.xnotes.format.sdocx

import java.security.MessageDigest

/** Decodes a `<UUID>.page` entry: its header, PDF backgrounds and the strokes in its layers. */
internal object PageDecoder {

    private const val FIELD_BOUNDS = 0
    private const val FIELD_TAGS = 1
    private const val FIELD_TEMPLATE_URI = 2
    private const val FIELD_BACKGROUND_COLOR = 5
    private const val FIELD_PDF = 8

    /** From this page format on, PDF rectangles are stored as integers. */
    private const val INTEGER_PDF_RECT_FORMAT = 2034

    private const val HASH_BYTES = 32

    fun decodePage(buf: ByteArray, strings: Map<Int, String>): SdocxPage {
        val r = LittleEndianReader(buf)
        val layerOffset = r.size()
        val flexOffset = r.size()
        r.mask() // properties
        val fields = r.mask()
        r.skip(4) // orientation
        val width = r.i32()
        val height = r.i32()
        r.skip(8) // content offset x, y
        val uuid = r.utf16()
        r.skip(8) // modified time
        val format = r.i32()

        // The optional fields this import needs come first in bit order, so reading stops after
        // the PDF records; the layers start at their own offset whatever follows.
        r.seek(flexOffset)
        var background: Int? = null
        var pdf = emptyList<PdfPaper>()
        var pdfUnreadable = false
        if (fields.hasBit(FIELD_BOUNDS)) r.skip(4 * 8)
        if (fields.hasBit(FIELD_TAGS)) repeat(r.u16()) { r.utf16() }
        if (fields.hasBit(FIELD_TEMPLATE_URI)) r.utf16()
        if (fields.hasBit(3)) r.skip(4) // background image id
        if (fields.hasBit(4)) r.skip(4) // background image mode
        if (fields.hasBit(FIELD_BACKGROUND_COLOR)) background = r.i32()
        if (fields.hasBit(6)) r.skip(4) // background width
        if (fields.hasBit(7)) r.skip(4) // background rotation
        if (fields.hasBit(FIELD_PDF)) {
            if (format >= INTEGER_PDF_RECT_FORMAT) {
                pdf = List(r.u16()) {
                    PdfPaper(mediaId = r.i32(), pageIndex = r.i32(), left = r.i32(), top = r.i32(), right = r.i32(), bottom = r.i32())
                }
            } else {
                pdfUnreadable = true
            }
        }

        r.seek(layerOffset)
        val layerCount = r.u16()
        r.u16() // current layer index
        val layers = List(layerCount) { readLayer(r, strings) }
        return SdocxPage(uuid, width, height, background, pdf, pdfUnreadable, layers)
    }

    private fun readLayer(r: LittleEndianReader, strings: Map<Int, String>): SdocxLayer {
        val start = r.pos
        val headerSize = r.size()
        r.size() // flexible field offset
        val props = r.mask()
        r.seek(start + headerSize)
        val strokes = ArrayList<SdocxStroke>()
        val skipped = HashMap<Int, Int>()
        repeat(r.size()) { readObject(r, strings, strokes, skipped) }
        r.skip(HASH_BYTES)
        return SdocxLayer(visible = !props.hasBit(0), strokes = strokes, skipped = skipped)
    }

    /**
     * Reads one object record and, after it, its children. Strokes anywhere in the tree are kept,
     * so strokes inside groups and containers come along; other objects are counted.
     */
    private fun readObject(r: LittleEndianReader, strings: Map<Int, String>, strokes: MutableList<SdocxStroke>, skipped: MutableMap<Int, Int>) {
        val type = r.u8()
        val children = r.u16()
        val declared = r.size()
        if (declared < HASH_BYTES) throw SdocxFormatException("object of $declared bytes at ${r.pos}")
        val payload = r.pos
        val payloadEnd = findPayloadEnd(r.buf, payload, payload + declared - HASH_BYTES, r.end)
        r.seek(payloadEnd)
        r.skip(HASH_BYTES)

        if (type == SdocxObjectTypes.STROKE) {
            Frame.readChain(r.buf, payload, payloadEnd).firstOrNull { it.type == 1 }
                ?.let { StrokeDecoder.decodeStroke(r.buf, it, strings) }
                ?.let { strokes.add(it) }
        } else if (type != SdocxObjectTypes.CONTAINER && type != SdocxObjectTypes.STROKE_GROUP) {
            skipped[type] = (skipped[type] ?: 0) + 1
        }
        repeat(children) { readObject(r, strings, strokes, skipped) }
    }

    /**
     * Where an object's payload really ends. Its record ends in a hash of the object's id and
     * modified time; some shapes declare a size 4 bytes short, so when the hash is not where the
     * size puts it but is 4 bytes on, that is where the payload ends. Otherwise the size stands.
     */
    private fun findPayloadEnd(buf: ByteArray, payload: Int, declaredEnd: Int, limit: Int): Int {
        val expected = runCatching { computeIdentityHash(buf, payload, limit) }.getOrNull() ?: return declaredEnd
        if (hashMatchesAt(buf, declaredEnd, limit, expected)) return declaredEnd
        if (hashMatchesAt(buf, declaredEnd + 4, limit, expected)) return declaredEnd + 4
        return declaredEnd
    }

    private fun hashMatchesAt(buf: ByteArray, at: Int, limit: Int, expected: ByteArray): Boolean {
        if (at < 0 || at + HASH_BYTES > limit) return false
        for (i in 0 until HASH_BYTES) if (buf[at + i] != expected[i]) return false
        return true
    }

    /** SHA-256 of the base frame's UUID followed by its modified time in decimal. */
    private fun computeIdentityHash(buf: ByteArray, payload: Int, limit: Int): ByteArray {
        val base = Frame.readAt(buf, payload, limit)
        val r = LittleEndianReader(buf, base.fixedStart, base.end)
        r.skip(4) // format version
        val uuid = String(r.bytes(r.u16()), Charsets.UTF_8)
        val modified = r.i64()
        return MessageDigest.getInstance("SHA-256").digest((uuid + modified.toString()).toByteArray(Charsets.UTF_8))
    }
}
