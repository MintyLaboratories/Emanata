package minty.emanata.reader

import java.io.ByteArrayOutputStream
import java.util.zip.CRC32
import java.util.zip.Deflater

/** Tiny synthetic encoded images for decoder tests. */
object TestImages {
    private val PNG_SIG = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)

    /** A [width] x [height] gray PNG, 8 or 16 bits per channel, RGBA; [extra] chunks go before IDAT. */
    fun png(width: Int, height: Int, bitDepth: Int = 8, extra: List<Pair<String, ByteArray>> = emptyList()): ByteArray {
        val bytesPerPixel = 4 * bitDepth / 8
        val raw = ByteArrayOutputStream()
        repeat(height) {
            raw.write(0) // filter: none
            raw.write(ByteArray(width * bytesPerPixel) { 0x80.toByte() })
        }
        return pngOf(width, height, bitDepth, 6, raw.toByteArray(), extra)
    }

    /** A [width] x [height] PNG of [color] type holding [rows], each after its filter byte, those of each pass in turn when [interlaced]; [extra] chunks go before IDAT. */
    fun pngOf(
        width: Int, height: Int, bitDepth: Int, color: Int, rows: ByteArray, extra: List<Pair<String, ByteArray>> = emptyList(), interlaced: Boolean = false
    ): ByteArray {
        val ihdr = be32(width.toLong()) + be32(height.toLong()) + byteArrayOf(bitDepth.toByte(), color.toByte(), 0, 0, if (interlaced) 1 else 0)
        val out = ByteArrayOutputStream()
        out.write(PNG_SIG)
        chunk(out, "IHDR", ihdr)
        for ((type, data) in extra) chunk(out, type, data)
        chunk(out, "IDAT", deflate(rows))
        chunk(out, "IEND", ByteArray(0))
        return out.toByteArray()
    }

    /**
     * The `iCCP` chunk of [profile], for [png]'s or [pngOf]'s extra chunks. Under the longest name there
     * may be: libpng drops chunks of less than 92 bytes, and these profiles hold no text as real ones do.
     */
    fun iccp(profile: ByteArray): Pair<String, ByteArray> = "iCCP" to ByteArray(79) { 'p'.code.toByte() } + byteArrayOf(0, 0) + deflate(profile)

    /** The APP1 segment of a JPEG holding its EXIF [orientation]. */
    private fun exif(orientation: Int, little: Boolean = true): ByteArray {
        fun u16(v: Int) = if (little) bytes(v, v shr 8) else bytes(v shr 8, v)
        fun u32(v: Int) = if (little) bytes(v, v shr 8, v shr 16, v shr 24) else bytes(v shr 24, v shr 16, v shr 8, v)
        val tiff = (if (little) "II".toByteArray() + u16(42) else "MM".toByteArray() + u16(42)) + u32(8) +
            u16(2) + u16(0x010F) + u16(2) + u32(4) + u32(0) + u16(0x0112) + u16(3) + u32(1) + u16(orientation) + u16(0) + u32(0)
        val body = "Exif".toByteArray() + bytes(0, 0) + tiff
        return bytes(0xFF, 0xE1, (body.size + 2) shr 8, body.size + 2) + body
    }

    /** [jpeg] with an EXIF [orientation], then [padding] segments of 40,000 bytes before the rest. */
    fun oriented(jpeg: ByteArray, orientation: Int, padding: Int = 0): ByteArray {
        val pad = bytes(0xFF, 0xE2, 40_000 shr 8, 40_000) + ByteArray(40_000 - 2)
        return (0 until padding).fold(jpeg.copyOf(2) + exif(orientation)) { out, _ -> out + pad } + jpeg.copyOfRange(2, jpeg.size)
    }

    /** A JPEG's markers up to its frame header: [w] x [h], an EXIF [orientation] when given. */
    fun jpegHead(w: Int, h: Int, orientation: Int? = null, little: Boolean = true, sof: Int = 0xC0): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(bytes(0xFF, 0xD8))
        // JFIF, then a quantization table: segments the parser steps over.
        out.write(bytes(0xFF, 0xE0, 0x00, 0x10) + "JFIF".toByteArray() + ByteArray(10))
        if (orientation != null) out.write(exif(orientation, little))
        out.write(bytes(0xFF, 0xDB, 0x00, 0x43) + ByteArray(0x41))
        out.write(bytes(0xFF, 0xFF, 0xFF, sof, 0x00, 0x11, 0x08, h shr 8, h, w shr 8, w, 0x03) + ByteArray(9))
        out.write(bytes(0xFF, 0xDA, 0x00, 0x0C) + ByteArray(10))
        return out.toByteArray()
    }

    /**
     * [png] with an empty eXIf chunk after its IHDR: refused a region decode, its sides and
     * edges come from a whole decode, as those of formats with no region decode (JPEG XL, AVIF) do.
     */
    fun withEmptyExif(png: ByteArray): ByteArray {
        val at = 8 + 8 + 13 + 4
        val chunk = ByteArrayOutputStream().also { chunk(it, "eXIf", byteArrayOf(0x4D, 0x4D, 0, 0x2A, 0, 0, 0, 8, 0, 0, 0, 0, 0, 0)) }.toByteArray()
        return png.copyOfRange(0, at) + chunk + png.copyOfRange(at, png.size)
    }

    fun chunk(out: ByteArrayOutputStream, type: String, data: ByteArray) {
        val body = type.toByteArray(Charsets.US_ASCII) + data
        out.write(be32(data.size.toLong()))
        out.write(body)
        out.write(be32(CRC32().apply { update(body) }.value))
    }

    fun be32(v: Long) = byteArrayOf((v shr 24).toByte(), (v shr 16).toByte(), (v shr 8).toByte(), v.toByte())

    private fun deflate(data: ByteArray): ByteArray {
        val d = Deflater().apply { setInput(data); finish() }
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (!d.finished()) out.write(buf, 0, d.deflate(buf))
        d.end()
        return out.toByteArray()
    }

    /** A [width] x [height] 24-bit BMP, bottom-up rows, filled with the RGB [color]. */
    fun bmp(width: Int, height: Int, color: Int): ByteArray {
        val stride = (width * 3 + 3) / 4 * 4
        val pixels = stride * height
        val out = Le()
        out.raw("BM".toByteArray()).u32(54L + pixels).u32(0).u32(54)
        // BITMAPINFOHEADER: size, width, height, planes, bits, no compression, image size, 72 dpi, no palette.
        out.u32(40).u32(width.toLong()).u32(height.toLong()).u16(1).u16(24).u32(0).u32(pixels.toLong())
            .u32(2835).u32(2835).u32(0).u32(0)
        val row = ByteArray(stride)
        for (x in 0 until width) {
            row[x * 3] = color.toByte()
            row[x * 3 + 1] = (color shr 8).toByte()
            row[x * 3 + 2] = (color shr 16).toByte()
        }
        repeat(height) { out.raw(row) }
        return out.bytes()
    }

    /**
     * A [width] x [height] GIF89a with one frame per RGB color in [frames], each frame a
     * single color. The LZW data is uncompressed: a clear code before the table would
     * widen codes past 9 bits, so every pixel is one literal code.
     */
    fun gif(width: Int, height: Int, vararg frames: Int): ByteArray {
        val out = Le()
        out.raw("GIF89a".toByteArray()).u16(width).u16(height)
        // Global color table of 256 entries holding the frame colors.
        out.u8(0xF7).u8(0).u8(0)
        for (i in 0 until 256) {
            val c = frames.getOrElse(i) { 0 }
            out.u8(c shr 16).u8(c shr 8).u8(c)
        }
        // Loops forever (NETSCAPE2.0), each frame shown for 0.1 s.
        out.u8(0x21).u8(0xFF).u8(11).raw("NETSCAPE2.0".toByteArray()).u8(3).u8(1).u16(0).u8(0)
        for (index in frames.indices) {
            out.u8(0x21).u8(0xF9).u8(4).u8(0x04).u16(10).u8(0).u8(0)
            out.u8(0x2C).u16(0).u16(0).u16(width).u16(height).u8(0)
            out.u8(8)
            val codes = ArrayList<Int>()
            repeat(width * height) { i ->
                if (i % 250 == 0) codes += 256
                codes += index
            }
            codes += 257
            val data = ByteArrayOutputStream()
            var acc = 0
            var bits = 0
            for (code in codes) {
                acc = acc or (code shl bits)
                bits += 9
                while (bits >= 8) {
                    data.write(acc and 0xFF)
                    acc = acc ushr 8
                    bits -= 8
                }
            }
            if (bits > 0) data.write(acc and 0xFF)
            val packed = data.toByteArray()
            for (at in packed.indices step 255) {
                val n = minOf(255, packed.size - at)
                out.u8(n).raw(packed.copyOfRange(at, at + n))
            }
            out.u8(0)
        }
        out.u8(0x3B)
        return out.bytes()
    }

    /** Little-endian writer. */
    private class Le {
        private val out = ByteArrayOutputStream()
        fun u8(v: Int) = apply { out.write(v and 0xFF) }
        fun u16(v: Int) = apply { u8(v).u8(v ushr 8) }
        fun u32(v: Long) = apply { u16((v and 0xFFFF).toInt()).u16(((v ushr 16) and 0xFFFF).toInt()) }
        fun raw(b: ByteArray) = apply { out.write(b) }
        fun bytes(): ByteArray = out.toByteArray()
    }

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }
}
