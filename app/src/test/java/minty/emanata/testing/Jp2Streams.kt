package minty.emanata.testing

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/** JPEG 2000 codestream main headers made in tests, and files around them: no image data, enough for header reads. */
object Jp2Streams {
    /**
     * A bare codestream of [width] x [height] whose components have [bits] bits per sample,
     * coded by the reversible 5/3 wavelet when [reversible], else the irreversible 9/7 one
     * (the COD transform byte); [cocLossy] adds a COC giving that component the 9/7 wavelet.
     * [steps] are how many pixels across and rows down each component has a sample for, 1 and 1
     * without them; the image starts [left] and [top] from its grid's origin.
     */
    fun codestream(
        width: Int, height: Int, bits: List<Int> = listOf(8, 8, 8), reversible: Boolean = true, levels: Int = 5, cocLossy: Int? = null,
        steps: List<Pair<Int, Int>>? = null, left: Int = 0, top: Int = 0
    ): ByteArray {
        val out = ByteArrayOutputStream()
        fun u16(v: Int) = out.write(ByteBuffer.allocate(2).putShort(v.toShort()).array())
        fun u32(v: Int) = out.write(ByteBuffer.allocate(4).putInt(v).array())
        u16(0xFF4F)
        // SIZ: capabilities, size, offsets, one tile of the whole image, then each component.
        u16(0xFF51)
        u16(38 + 3 * bits.size)
        u16(0)
        repeat(2) { u32(left + width); u32(top + height); u32(if (it == 0) left else 0); u32(if (it == 0) top else 0) }
        u16(bits.size)
        for ((i, b) in bits.withIndex()) out.write(byteArrayOf((b - 1).toByte(), (steps?.get(i)?.first ?: 1).toByte(), (steps?.get(i)?.second ?: 1).toByte()))
        // COD: style, progression, one layer, color transform; levels, code blocks 64 x 64, style, wavelet.
        u16(0xFF52)
        u16(12)
        out.write(byteArrayOf(0, 0, 0, 1, if (bits.size >= 3) 1 else 0, levels.toByte(), 4, 4, 0, if (reversible) 1 else 0))
        if (cocLossy != null) {
            u16(0xFF53)
            u16(9)
            out.write(byteArrayOf(cocLossy.toByte(), 0, levels.toByte(), 4, 4, 0, 0))
        }
        // A tile part of no data, then the end.
        u16(0xFF90); u16(10); u16(0); u32(14); out.write(byteArrayOf(0, 1))
        u16(0xFF93)
        u16(0xFFD9)
        return out.toByteArray()
    }

    /** A JP2 file of [codestream], its colors in the restricted ICC profile [icc], else sRGB by number. */
    fun file(codestream: ByteArray, icc: ByteArray? = null): ByteArray =
        boxed(codestream, listOf(if (icc != null) colr(2, icc) else colr(1, byteArrayOf(0, 0, 0, 16))))

    /** A color specification box of [method] holding [data]. */
    fun colr(method: Int, data: ByteArray): ByteArray = box("colr", byteArrayOf(method.toByte(), 0, 0) + data)

    /** A JP2 file of [codestream], its header box holding the image size, [colr] boxes, [more] of them and an (empty) [palette] box; [after] goes between it and the codestream. */
    fun boxed(codestream: ByteArray, colr: List<ByteArray>, palette: Boolean = false, more: List<ByteArray> = emptyList(), after: ByteArray = ByteArray(0)): ByteArray {
        val size = ByteBuffer.wrap(codestream)
        val width = size.getInt(8) - size.getInt(16)
        val height = size.getInt(12) - size.getInt(20)
        val components = ByteBuffer.wrap(codestream, 40, 2).short
        val ihdr = box("ihdr", ByteBuffer.allocate(14).putInt(height).putInt(width).putShort(components).put(byteArrayOf(7, 7, 0, 0)).array())
        val header = (colr + more).fold(ihdr) { a, b -> a + b } + if (palette) box("pclr", ByteArray(4)) else ByteArray(0)
        return box("jP  ", byteArrayOf(0x0D, 0x0A, 0x87.toByte(), 0x0A)) + box("ftyp", "jp2 ".toByteArray() + ByteArray(4) + "jp2 ".toByteArray()) +
            box("jp2h", header) + after + box("jp2c", codestream)
    }

    /** A color specification box naming color space [number]. */
    fun space(number: Int): ByteArray = colr(1, byteArrayOf(0, 0, 0, number.toByte()))

    /** A channel definition box: each channel's number, kind (0 a color, 1 transparency) and color, from 1 (0 for all). */
    fun channels(vararg entries: Triple<Int, Int, Int>): ByteArray = box("cdef", ByteBuffer.allocate(2 + 6 * entries.size).putShort(entries.size.toShort()).apply {
        for ((channel, type, color) in entries) putShort(channel.toShort()).putShort(type.toShort()).putShort(color.toShort())
    }.array())

    /** A palette of one color with channels of [bits], and the box that maps component 0 to each. */
    fun palette(vararg bits: Int): ByteArray = box("pclr", byteArrayOf(0, 1, bits.size.toByte()) + ByteArray(bits.size) { (bits[it] - 1).toByte() } + ByteArray(bits.sumOf { (it + 7) / 8 })) +
        box("cmap", ByteArray(4 * bits.size) { if (it % 4 == 2) 1 else if (it % 4 == 3) (it / 4).toByte() else 0 })

    /** Where the codestream of [file], one of these, starts. */
    fun codestreamOf(file: ByteArray): Int = if (file[0] == 0xFF.toByte()) 0 else String(file, Charsets.ISO_8859_1).indexOf("jp2c") + 4

    fun box(type: String, data: ByteArray): ByteArray = ByteBuffer.allocate(8).putInt(8 + data.size).put(type.toByteArray()).array() + data
}
