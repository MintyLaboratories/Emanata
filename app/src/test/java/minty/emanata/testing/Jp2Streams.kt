package minty.emanata.testing

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/** JPEG 2000 codestream main headers made in tests: no image data, enough for header reads. */
object Jp2Streams {
    /**
     * A bare codestream of [width] x [height] whose components have [bits] bits per sample,
     * coded by the reversible 5/3 wavelet when [reversible], else the irreversible 9/7 one
     * (the COD transform byte); [cocLossy] adds a COC giving that component the 9/7 wavelet.
     */
    fun codestream(width: Int, height: Int, bits: List<Int> = listOf(8, 8, 8), reversible: Boolean = true, levels: Int = 5, cocLossy: Int? = null): ByteArray {
        val out = ByteArrayOutputStream()
        fun u16(v: Int) = out.write(ByteBuffer.allocate(2).putShort(v.toShort()).array())
        fun u32(v: Int) = out.write(ByteBuffer.allocate(4).putInt(v).array())
        u16(0xFF4F)
        // SIZ: capabilities, size, offsets, one tile of the whole image, then each component.
        u16(0xFF51)
        u16(38 + 3 * bits.size)
        u16(0)
        u32(width); u32(height); u32(0); u32(0)
        u32(width); u32(height); u32(0); u32(0)
        u16(bits.size)
        for (b in bits) out.write(byteArrayOf((b - 1).toByte(), 1, 1))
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
}
