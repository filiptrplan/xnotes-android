package com.xnotes.format.sdocx

/**
 * One typed frame of an object's payload. Every object is a chain of these (a stroke is a base
 * frame, type 0, then a stroke frame, type 1); each starts with its size, type, the offset of its
 * optional fields and two length-prefixed masks: [properties] (flags) and [fields] (which
 * optional fields follow, in bit order, from [flexStart]).
 */
internal class Frame(
    val start: Int,
    val end: Int,
    val type: Int,
    val flexStart: Int,
    val properties: Long,
    val fields: Long,
    /** Where the frame's fixed fields begin, just after the masks. */
    val fixedStart: Int,
) {
    companion object {
        /** Reads the frame header at [at], which must end by [limit]. */
        fun readAt(buf: ByteArray, at: Int, limit: Int): Frame {
            val r = LittleEndianReader(buf, at, limit)
            val size = r.size()
            val type = r.u16().toShort().toInt()
            val flex = r.size()
            val props = r.mask()
            val fields = r.mask()
            if (size < r.pos - at || size > limit - at) throw SdocxFormatException("frame of $size bytes at $at")
            // An offset of 0 marks a frame with no optional fields.
            val flexStart = if (flex == 0) at + size else at + flex
            if (flex != 0 && (flex < r.pos - at || flex > size)) throw SdocxFormatException("frame field offset $flex at $at")
            return Frame(at, at + size, type, flexStart, props, fields, r.pos)
        }

        /** The frames of the payload [start]..[end], in order. */
        fun readChain(buf: ByteArray, start: Int, end: Int): List<Frame> {
            val out = ArrayList<Frame>(3)
            var at = start
            while (at < end) {
                val f = readAt(buf, at, end)
                if (f.end <= at) break
                out.add(f)
                at = f.end
            }
            return out
        }
    }
}

/** Decodes the stroke frame (type 1) of a stroke object. */
internal object StrokeDecoder {

    private const val PROP_COMPRESSED = 0
    private const val PROP_TILT = 2
    private const val PROP_ERASER = 3
    private const val PROP_FIXED_WIDTH = 4
    private const val PROP_FIXED_OPACITY = 11
    private const val PROP_STRAIGHT = 13

    private const val FIELD_LEGACY_PEN_NAME = 0
    private const val FIELD_ADVANCED_SETTINGS = 1
    private const val FIELD_COLOR = 2
    private const val FIELD_SIZE = 3
    private const val FIELD_PEN_NAME = 7
    private const val FIELD_LINE_TYPE = 14

    /** Four-byte fields between the pen name and the line type: fixed width, size level, particle density, initial tolerance. */
    private val FOUR_BYTE_FIELDS_BEFORE_LINE_TYPE = intArrayOf(8, 9, 10, 13)

    /**
     * The stroke in [frame], or null for one that draws nothing here: no points, or an eraser
     * stroke. [strings] resolves pen-name ids.
     */
    fun decodeStroke(buf: ByteArray, frame: Frame, strings: Map<Int, String>): SdocxStroke? {
        val r = LittleEndianReader(buf, frame.fixedStart, frame.end)
        val n = r.u16()
        if (n == 0 || frame.properties.hasBit(PROP_ERASER)) return null
        val xs = DoubleArray(n)
        val ys = DoubleArray(n)
        val ps = FloatArray(n)
        val ts = IntArray(n)
        val tilt = frame.properties.hasBit(PROP_TILT)
        if (frame.properties.hasBit(PROP_COMPRESSED)) {
            xs[0] = r.f64()
            ys[0] = r.f64()
            for (i in 1 until n) {
                xs[i] = xs[i - 1] + decodeCoordinateDelta(r.u16())
                ys[i] = ys[i - 1] + decodeCoordinateDelta(r.u16())
            }
            ps[0] = r.f32()
            for (i in 1 until n) ps[i] = ps[i - 1] + decodeUnitDelta(r.u16())
            r.skip(4) // first timestamp; only the offsets from it are kept
            for (i in 1 until n) ts[i] = ts[i - 1] + r.u16()
            if (tilt) r.skip(2 * (4 + 2 * (n - 1)))
        } else {
            for (i in 0 until n) {
                xs[i] = r.f64()
                ys[i] = r.f64()
            }
            for (i in 0 until n) ps[i] = r.f32()
            val t0 = r.i32()
            for (i in 1 until n) ts[i] = r.i32() - t0
            if (tilt) r.skip(2 * 4 * n)
        }
        r.skip(2) // tool and input type
        for (i in 0 until n) ps[i] = ps[i].coerceIn(0f, 1f)

        val style = readStyle(buf, frame, strings)
        return SdocxStroke(
            xs = xs,
            ys = ys,
            pressures = ps,
            times = ts,
            argb = style.argb,
            size = style.size,
            penName = style.penName,
            straight = frame.properties.hasBit(PROP_STRAIGHT),
            fixedWidth = frame.properties.hasBit(PROP_FIXED_WIDTH) || frame.properties.hasBit(PROP_FIXED_OPACITY),
            lineType = style.lineType,
        )
    }

    private class Style(val argb: Int?, val size: Float?, val penName: String?, val lineType: Int)

    /**
     * The optional style fields, read in bit order up to the line type. Fields 0 to 3, 7 to 10 and
     * 13 are four bytes each, and the line type is two. 4 to 6, 11 and 12 have layouts that are not
     * settled, so when one of them is present the fields that would follow it are not read.
     */
    private fun readStyle(buf: ByteArray, frame: Frame, strings: Map<Int, String>): Style {
        val f = frame.fields
        val r = LittleEndianReader(buf, frame.flexStart, frame.end)
        var argb: Int? = null
        var size: Float? = null
        var legacyName: String? = null
        var name: String? = null
        var lineType = SdocxStroke.LINE_SOLID
        try {
            if (f.hasBit(FIELD_LEGACY_PEN_NAME)) legacyName = strings[r.i32()]
            if (f.hasBit(FIELD_ADVANCED_SETTINGS)) r.skip(4)
            if (f.hasBit(FIELD_COLOR)) argb = r.i32()
            if (f.hasBit(FIELD_SIZE)) size = r.f32()
            if (!f.hasBit(4) && !f.hasBit(5) && !f.hasBit(6)) {
                if (f.hasBit(FIELD_PEN_NAME)) name = strings[r.i32()]
                if (!f.hasBit(11) && !f.hasBit(12)) {
                    for (bit in FOUR_BYTE_FIELDS_BEFORE_LINE_TYPE) if (f.hasBit(bit)) r.skip(4)
                    if (f.hasBit(FIELD_LINE_TYPE)) lineType = r.u16()
                }
            }
        } catch (_: SdocxFormatException) {
            // A short field area keeps what was read before it.
        }
        return Style(argb, size?.takeIf { it.isFinite() && it > 0f }, name ?: legacyName, lineType)
    }

    /** A coordinate delta: sign bit, then a magnitude with 5 fraction bits. */
    fun decodeCoordinateDelta(raw: Int): Double {
        val m = (raw and 0x7FFF) / 32.0
        return if (raw and 0x8000 != 0) -m else m
    }

    /** A pressure, tilt or orientation delta: sign bit, then a magnitude with 12 fraction bits. */
    fun decodeUnitDelta(raw: Int): Float {
        val m = (raw and 0x7FFF) / 4096f
        return if (raw and 0x8000 != 0) -m else m
    }
}
