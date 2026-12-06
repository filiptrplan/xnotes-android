package com.xnotes.format.sdocx

import java.io.ByteArrayOutputStream
import java.security.MessageDigest

/** Writes little-endian Samsung Notes structures for tests. */
internal class SdocxBytes {
    private val out = ByteArrayOutputStream()

    val size: Int get() = out.size()

    fun u8(v: Int) = apply { out.write(v and 0xFF) }
    fun u16(v: Int) = apply { u8(v); u8(v ushr 8) }
    fun i32(v: Int) = apply { u16(v); u16(v ushr 16) }
    fun i64(v: Long) = apply { i32(v.toInt()); i32((v ushr 32).toInt()) }
    fun f32(v: Float) = apply { i32(v.toBits()) }
    fun f64(v: Double) = apply { i64(v.toBits()) }
    fun bytes(b: ByteArray) = apply { out.write(b) }
    fun utf16(s: String) = apply { u16(s.length); bytes(s.toByteArray(Charsets.UTF_16LE)) }

    /** A mask of [width] bytes. */
    fun mask(width: Int, v: Long) = apply {
        u8(width)
        for (i in 0 until width) u8((v ushr (8 * i)).toInt())
    }

    fun toByteArray(): ByteArray = out.toByteArray()

    companion object {
        /** A typed frame: header, [fixed] fields, then [flex] optional fields. */
        fun frame(type: Int, props: Long, fields: Long, fixed: ByteArray, flex: ByteArray = ByteArray(0)): ByteArray {
            val head = 4 + 2 + 4 + 1 + 4 + 1 + 4
            val flexOffset = if (flex.isEmpty()) 0 else head + fixed.size
            return SdocxBytes().i32(head + fixed.size + flex.size).u16(type).i32(flexOffset)
                .mask(4, props).mask(4, fields).bytes(fixed).bytes(flex).toByteArray()
        }

        /** A base frame (type 0) for an object with [uuid] and [modified] time. */
        fun baseFrame(uuid: String, modified: Long): ByteArray {
            val u = uuid.toByteArray(Charsets.UTF_8)
            val fixed = SdocxBytes().i32(5303).u16(u.size).bytes(u).i64(modified)
                .f64(0.0).f64(0.0).f64(0.0).f64(0.0).i32(0).u8(0).toByteArray()
            return frame(0, 0, 0, fixed)
        }

        fun identity(uuid: String, modified: Long): ByteArray =
            MessageDigest.getInstance("SHA-256").digest((uuid + modified).toByteArray(Charsets.UTF_8))

        /**
         * An object record of [type] with [frames] as its payload. [sizeShortBy] declares a size
         * that many bytes too small, as some shapes do.
         */
        fun objectRecord(type: Int, uuid: String, modified: Long, frames: List<ByteArray>, children: Int = 0, sizeShortBy: Int = 0): ByteArray {
            val payload = SdocxBytes().apply { frames.forEach { bytes(it) } }.toByteArray()
            return SdocxBytes().u8(type).u16(children).i32(payload.size + 32 - sizeShortBy)
                .bytes(payload).bytes(identity(uuid, modified)).toByteArray()
        }

        /**
         * A compressed stroke frame through [points] (page units, each a multiple of 1/32), with
         * [pressures], times 0, 10, 20…, and style fields color, size and pen name id 7, unless
         * [style] gives the field mask and bytes. [extraProps] are or-ed into the properties.
         */
        fun strokeFrame(
            points: List<Pair<Double, Double>>,
            pressures: List<Float>,
            argb: Int,
            size: Float,
            penId: Int,
            straight: Boolean = false,
            extraProps: Long = 0L,
            style: Pair<Long, ByteArray>? = null,
        ): ByteArray {
            val n = points.size
            val b = SdocxBytes().u16(n)
            if (n > 0) {
                b.f64(points[0].first).f64(points[0].second)
                for (i in 1 until n) {
                    b.u16(fixed((points[i].first - points[i - 1].first) * 32))
                    b.u16(fixed((points[i].second - points[i - 1].second) * 32))
                }
                b.f32(pressures[0])
                for (i in 1 until n) b.u16(fixed(((pressures[i] - pressures[i - 1]) * 4096).toDouble()))
                b.i32(123_456)
                for (i in 1 until n) b.u16(10)
            }
            b.u8(0).u8(0)
            var props = 0x1L or 0x20L or extraProps
            if (straight) props = props or (1L shl 13)
            val fields = style?.first ?: ((1L shl 2) or (1L shl 3) or (1L shl 7))
            val flex = style?.second ?: SdocxBytes().i32(argb).f32(size).i32(penId).toByteArray()
            return frame(1, props, fields, b.toByteArray(), flex)
        }

        /** Sign bit and magnitude. */
        private fun fixed(v: Double): Int {
            val m = Math.round(Math.abs(v)).toInt()
            require(m <= 0x7FFF)
            return if (v < 0) m or 0x8000 else m
        }

        /** A page of [width] x [height] with [pdf] records and one layer holding [objects]. */
        fun page(uuid: String, width: Int, height: Int, pdf: List<PdfPaper>, objects: List<ByteArray>, layerVisible: Boolean = true, background: Int? = null): ByteArray {
            var fields = 0L
            val flex = SdocxBytes()
            if (background != null) {
                fields = fields or (1L shl 5)
                flex.i32(background)
            }
            if (pdf.isNotEmpty()) {
                fields = fields or (1L shl 8)
                flex.u16(pdf.size)
                for (p in pdf) flex.i32(p.mediaId).i32(p.pageIndex).i32(p.left).i32(p.top).i32(p.right).i32(p.bottom)
            }
            val fixed = SdocxBytes().i32(0).i32(width).i32(height).i32(0).i32(0).utf16(uuid).i64(1L).i32(5303).i32(5303).toByteArray()
            val headerLen = 4 + 4 + 5 + 5
            val flexOffset = headerLen + fixed.size
            val layerOffset = flexOffset + flex.size

            val layerUuid = "layer-$uuid"
            val layerHeader = SdocxBytes().i32(0).mask(1, if (layerVisible) 0L else 1L).mask(1, 0x8).utf16(layerUuid).toByteArray()
            val layer = SdocxBytes().i32(4 + layerHeader.size).bytes(layerHeader).i32(objects.size)
            objects.forEach { layer.bytes(it) }
            layer.bytes(ByteArray(32))

            return SdocxBytes().i32(layerOffset).i32(flexOffset).mask(4, 0).mask(4, fields)
                .bytes(fixed).bytes(flex.toByteArray())
                .u16(1).u16(0).bytes(layer.toByteArray())
                .bytes(ByteArray(32)).bytes("Page for SAMSUNG S-Pen SDK".toByteArray(Charsets.US_ASCII))
                .toByteArray()
        }
    }
}
