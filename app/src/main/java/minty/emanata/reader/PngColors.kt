package minty.emanata.reader

import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.os.Build
import androidx.annotation.RequiresApi
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.zip.CRC32
import java.util.zip.Deflater

/**
 * What the platform makes of the samples of a PNG with a color profile: the [space] of its bitmap and,
 * for one of a single channel, [pixels], the pixel (R, G, B and A, as in the bitmap) of each sample
 * value; null for RGB, whose pixels are its samples.
 */
@RequiresApi(Build.VERSION_CODES.P)
internal class PngColors(val space: ColorSpace, val pixels: ByteArray?) {
    companion object {
        /** The chunks that decide what color a sample gets. */
        private val COLOR_CHUNKS = setOf("iCCP", "sRGB", "gAMA", "cHRM", "sBIT", "PLTE", "tRNS")
        private const val RGB = 2
        private const val PALETTE = 3
        private val SIGNATURE = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 10)

        /** What was asked last, [question] being the header's bits and color type and the color chunks, and its answer. */
        internal class Asked(val question: ByteArray, val colors: PngColors?)

        /** Kept for the next page: those of a book mostly share a profile. Not of palettes, which each page has its own of. */
        @Volatile
        internal var last: Asked? = null

        /**
         * Asked of the platform itself, unless the page before had the same color chunks: it
         * decodes a small PNG with the color chunks of [png], of each sample value there is, or of
         * RGB, 4352 colors from all over. Null when it converts RGB, for which these few do not
         * tell the others, or does not decode it. [png] is one whose chunks [PngKernel.open] found
         * sound and `profiled`.
         */
        fun of(png: ByteArray): PngColors? {
            val depth = png[24].toInt()
            val color = png[25].toInt()
            val chunks = colorChunks(png)
            if (color == PALETTE) return asked(depth, color, chunks)
            val question = byteArrayOf(png[24], png[25]) + chunks
            last?.let { if (it.question.contentEquals(question)) return it.colors }
            return asked(depth, color, chunks).also { last = Asked(question, it) }
        }

        private fun asked(depth: Int, color: Int, chunks: ByteArray): PngColors? {
            if (color != RGB) return decoded(1 shl depth, 1, depth, color, chunks, values(depth))
            val colors = decoded(256, 17, depth, color, chunks, rgbRows()) ?: return null
            return if (colors.pixels.contentEquals(plain ?: return null)) PngColors(colors.space, null) else null
        }

        /** The pixels of [rgbRows] as stored. */
        private val plain: ByteArray? by lazy { decoded(256, 17, 8, RGB, ByteArray(0), rgbRows())?.pixels }

        /** Pixels and color space of a PNG of [rows], [width] x [height], after [chunks]; null when the platform does not decode it to 8 bits a channel. */
        private fun decoded(width: Int, height: Int, depth: Int, color: Int, chunks: ByteArray, rows: ByteArray): PngColors? {
            val header = ByteBuffer.allocate(13).putInt(width).putInt(height).put(depth.toByte()).put(color.toByte()).array()
            val out = ByteArrayOutputStream(rows.size + chunks.size + 128)
            out.write(SIGNATURE)
            chunk(out, "IHDR", header)
            out.write(chunks)
            chunk(out, "IDAT", stored(rows))
            chunk(out, "IEND", ByteArray(0))
            val probe = out.toByteArray()
            val made = try {
                Decoders.decodePlatform(ImageDecoder.createSource(ByteBuffer.wrap(probe)), Long.MAX_VALUE, ImageKind.PNG) { probe }
            } catch (e: IOException) {
                return null
            }
            try {
                val space = made.colorSpace ?: return null
                if (made.config != Bitmap.Config.ARGB_8888 || made.width != width || made.rowBytes != width * 4) return null
                return PngColors(space, ByteArray(made.byteCount).also { made.copyPixelsToBuffer(ByteBuffer.wrap(it)) })
            } finally {
                made.recycle()
            }
        }

        /** A row of every sample value of [depth] bits, after its filter byte. */
        private fun values(depth: Int): ByteArray {
            val row = ByteArray(1 + ((depth shl depth) + 7) / 8)
            for (v in 0 until (1 shl depth)) {
                val bit = v * depth
                row[1 + bit / 8] = (row[1 + bit / 8].toInt() or (v shl (8 - depth - bit % 8))).toByte()
            }
            return row
        }

        /** 17 rows of 256 colors, each after its filter byte: 16 levels of each channel, then every gray. */
        private fun rgbRows(): ByteArray = ByteArray(17 * (1 + 3 * 256)).also { out ->
            var o = 0
            for (y in 0 until 17) {
                o++
                for (x in 0 until 256) {
                    out[o++] = (if (y < 16) y * 17 else x).toByte()
                    out[o++] = (if (y < 16) (x shr 4) * 17 else x).toByte()
                    out[o++] = (if (y < 16) (x and 15) * 17 else x).toByte()
                }
            }
        }

        /** The [COLOR_CHUNKS] of [png] before its pixels, in their order. */
        private fun colorChunks(png: ByteArray): ByteArray {
            val source = ByteBuffer.wrap(png)
            val out = ByteArrayOutputStream()
            var at = 33
            while (true) {
                val type = String(png, at + 4, 4, Charsets.ISO_8859_1)
                if (type == "IDAT") return out.toByteArray()
                val size = 12 + source.getInt(at)
                if (type in COLOR_CHUNKS) out.write(png, at, size)
                at += size
            }
        }

        /** [data] as a zlib stream, uncompressed. */
        private fun stored(data: ByteArray): ByteArray {
            val deflater = Deflater(Deflater.NO_COMPRESSION)
            try {
                deflater.setInput(data)
                deflater.finish()
                val packed = ByteArray(data.size + 64)
                return packed.copyOf(deflater.deflate(packed))
            } finally {
                deflater.end()
            }
        }

        private fun chunk(out: ByteArrayOutputStream, type: String, data: ByteArray) {
            val named = type.toByteArray(Charsets.ISO_8859_1) + data
            out.write(ByteBuffer.allocate(4).putInt(data.size).array())
            out.write(named)
            out.write(ByteBuffer.allocate(4).putInt(CRC32().apply { update(named) }.value.toInt()).array())
        }
    }
}
