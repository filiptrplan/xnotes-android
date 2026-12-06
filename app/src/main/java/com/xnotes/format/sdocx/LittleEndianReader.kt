package com.xnotes.format.sdocx

/**
 * A little-endian cursor over [buf] between [pos] and [end], for the binary entries of a Samsung
 * Notes file. Every read is bounds-checked against [end] and fails with [SdocxFormatException], so
 * a damaged or unexpected file stops the import with a message instead of reading past its data.
 */
internal class LittleEndianReader(val buf: ByteArray, var pos: Int = 0, val end: Int = buf.size) {

    init {
        if (pos < 0 || end > buf.size || pos > end) throw SdocxFormatException("bad window $pos..$end of ${buf.size}")
    }

    /** Bytes left before [end]. */
    val remaining: Int get() = end - pos

    /** Throws unless [n] more bytes can be read. */
    private fun need(n: Int) {
        if (n < 0 || n > end - pos) throw SdocxFormatException("needs $n bytes at $pos, $remaining left")
    }

    /** Moves the cursor to offset [to] in [buf]. */
    fun seek(to: Int) {
        if (to < 0 || to > end) throw SdocxFormatException("seek to $to outside 0..$end")
        pos = to
    }

    /** Moves past [n] bytes without reading them. */
    fun skip(n: Int) {
        need(n)
        pos += n
    }

    /** Reads an unsigned 8-bit integer. */
    fun u8(): Int {
        need(1)
        return buf[pos++].toInt() and 0xFF
    }

    /** Reads an unsigned 16-bit integer. */
    fun u16(): Int {
        need(2)
        val v = (buf[pos].toInt() and 0xFF) or ((buf[pos + 1].toInt() and 0xFF) shl 8)
        pos += 2
        return v
    }

    /** Reads a signed 32-bit integer. */
    fun i32(): Int {
        need(4)
        val v = (buf[pos].toInt() and 0xFF) or
            ((buf[pos + 1].toInt() and 0xFF) shl 8) or
            ((buf[pos + 2].toInt() and 0xFF) shl 16) or
            ((buf[pos + 3].toInt() and 0xFF) shl 24)
        pos += 4
        return v
    }

    /** An unsigned 32-bit count or size that must fit an Int, as every length in these files does. */
    fun size(): Int {
        val v = i32()
        if (v < 0) throw SdocxFormatException("size ${v.toUInt()} at ${pos - 4} is too large")
        return v
    }

    /** Reads a signed 64-bit integer. */
    fun i64(): Long {
        val lo = i32().toLong() and 0xFFFF_FFFFL
        val hi = i32().toLong()
        return (hi shl 32) or lo
    }

    /** Reads a 32-bit IEEE float. */
    fun f32(): Float = Float.fromBits(i32())

    /** Reads a 64-bit IEEE double. */
    fun f64(): Double = Double.fromBits(i64())

    /** Reads the next [n] bytes as a copy. */
    fun bytes(n: Int): ByteArray {
        need(n)
        return buf.copyOfRange(pos, pos + n).also { pos += n }
    }

    /** `utf16_u16`: a u16 count of UTF-16 code units, then the units. */
    fun utf16(): String = utf16Units(u16())

    /** `utf16_u32`: a u32 count of UTF-16 code units, then the units. */
    fun utf16Long(): String = utf16Units(size())

    /** Reads [count] UTF-16LE code units as a string. */
    private fun utf16Units(count: Int): String {
        if (count > Int.MAX_VALUE / 2) throw SdocxFormatException("string of $count units")
        need(count * 2)
        val s = String(buf, pos, count * 2, Charsets.UTF_16LE)
        pos += count * 2
        return s
    }

    /**
     * A length-prefixed bit mask: a u8 byte count, then that many bytes, lowest bit first. Masks
     * wider than 64 bits are refused; no field in the files has more than 26.
     */
    fun mask(): Long {
        val n = u8()
        if (n > 8) throw SdocxFormatException("mask of $n bytes at ${pos - 1}")
        need(n)
        var v = 0L
        for (i in 0 until n) v = v or ((buf[pos + i].toLong() and 0xFF) shl (8 * i))
        pos += n
        return v
    }
}

/** Whether bit [index] (0 = lowest) is set, for the field masks [LittleEndianReader.mask] reads. */
internal fun Long.hasBit(index: Int): Boolean = (this ushr index) and 1L != 0L
