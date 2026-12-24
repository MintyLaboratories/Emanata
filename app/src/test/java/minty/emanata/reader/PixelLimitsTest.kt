package minty.emanata.reader

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import androidx.test.core.app.ApplicationProvider
import minty.emanata.R
import minty.emanata.testing.Jp2Streams
import minty.emanata.ui.PageFailureText
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.DeflaterOutputStream

/** Images too large to decode are told by their headers and refused; the largest real ones still open. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PixelLimitsTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val realOpenJpeg = Jp2.openJpeg

    @After
    fun restore() {
        Jp2.openJpeg = realOpenJpeg
    }

    private fun encoded(w: Int, h: Int, format: Bitmap.CompressFormat): ByteArray {
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { eraseColor(0xFF336699.toInt()) }
        return ByteArrayOutputStream().also { bitmap.compress(format, 80, it) }.toByteArray().also { bitmap.recycle() }
    }

    /** A black PNG of [w] x [h], one bit a pixel, its rows ending after [rows]. */
    private fun png(w: Int, h: Int, interlaced: Boolean = false, rows: Int = h): ByteArray {
        val out = ByteArrayOutputStream()
        fun chunk(name: String, data: ByteArray) {
            val body = name.toByteArray(Charsets.US_ASCII) + data
            out.write(ByteBuffer.allocate(8 + body.size).putInt(data.size).put(body).putInt(CRC32().apply { update(body) }.value.toInt()).array())
        }
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        chunk("IHDR", ByteBuffer.allocate(13).putInt(w).putInt(h).put(byteArrayOf(1, 0, 0, 0, if (interlaced) 1 else 0)).array())
        val data = ByteArrayOutputStream()
        DeflaterOutputStream(data).use { z -> ByteArray(1 + (w + 7) / 8).let { row -> repeat(rows) { z.write(row) } } }
        chunk("IDAT", data.toByteArray())
        chunk("IEND", ByteArray(0))
        return out.toByteArray()
    }

    /** A JPEG saying it is [w] x [h], [progressive] or not; its image data is of a small one. */
    private fun jpeg(w: Int, h: Int, progressive: Boolean = false): ByteArray = encoded(16, 16, Bitmap.CompressFormat.JPEG).also { b ->
        val at = (0 until b.size - 1).first { b[it] == 0xFF.toByte() && b[it + 1] == 0xC0.toByte() }
        if (progressive) b[at + 1] = 0xC2.toByte()
        ByteBuffer.wrap(b).putShort(at + 5, h.toShort()).putShort(at + 7, w.toShort())
    }

    /** The start of a lossless WebP saying it is [w] x [h]: 14 bits each, less one, after its signature byte. */
    private fun webp(w: Int, h: Int): ByteArray = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN)
        .put("RIFF".toByteArray()).putInt(56).put("WEBPVP8L".toByteArray()).putInt(44).put(0x2F).putInt(((h - 1) shl 14) or (w - 1)).array()

    /** A bilevel TIFF of [w] x [h], its strips of [rowsPerStrip] rows all the same one row of bytes. */
    private fun tiff(w: Int, h: Int, rowsPerStrip: Int = h): ByteArray {
        val row = (w + 7) / 8
        val strips = (h + rowsPerStrip - 1) / rowsPerStrip
        val entries = listOf(256 to w, 257 to h, 258 to 1, 259 to 1, 262 to 1, 277 to 1, 278 to rowsPerStrip)
        val lists = 8 + 2 + 12 * (entries.size + 2) + 4
        val data = lists + 8 * strips
        val out = ByteBuffer.allocate(data + row).order(ByteOrder.LITTLE_ENDIAN)
        out.put("II".toByteArray()).putShort(42).putInt(8).putShort((entries.size + 2).toShort())
        fun entry(tag: Int, count: Int, value: Int) = out.putShort(tag.toShort()).putShort(4).putInt(count).putInt(value)
        for ((tag, value) in entries.take(5)) entry(tag, 1, value)
        entry(273, strips, if (strips == 1) data else lists)
        for ((tag, value) in entries.drop(5)) entry(tag, 1, value)
        entry(279, strips, if (strips == 1) row else lists + 4 * strips)
        out.putInt(0)
        repeat(strips) { out.putInt(data) }
        repeat(strips) { out.putInt(row) }
        return out.array()
    }

    /** A TIFF of [w] x [h], its samples of [bits], in one strip, or in one tile of [tile], of [data] compressed by [compression]. */
    private fun oneChunk(w: Int, h: Int, bits: Int, samples: Int, compression: Int, data: ByteArray, tile: Pair<Int, Int>? = null): ByteArray {
        val at = 8 + 2 + 12 * 10 + 4
        val color = if (samples == 3) 6 else 1
        val entries = listOf(256 to w, 257 to h, 258 to bits, 259 to compression, 262 to color, 277 to samples) +
            (if (tile == null) listOf(273 to at, 278 to h, 279 to data.size) else listOf(322 to tile.first, 323 to tile.second, 324 to at, 325 to data.size))
        val out = ByteBuffer.allocate(at + data.size).order(ByteOrder.LITTLE_ENDIAN)
        out.put("II".toByteArray()).putShort(42).putInt(8).putShort(entries.size.toShort())
        for ((tag, value) in entries.sortedBy { it.first }) out.putShort(tag.toShort()).putShort(4).putInt(1).putInt(value)
        out.position(at)
        return out.put(data).array()
    }

    private fun assertTooLarge(what: String, decode: () -> Unit) {
        val e = assertThrows(what, DecodeException::class.java) { decode() }
        assertEquals(what, DecodeException.Why.TOO_LARGE, e.why)
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertEquals(what, context.getString(R.string.page_too_large, e.format, e.facts[0], e.facts[1]), PageFailureText.of(context, e))
    }

    private val small = Target(200, 200, Fit.SHRINK)

    @Test
    fun aSmallFileSayingItIsHugeIsRefusedByItsHeader() {
        for ((what, bytes) in listOf(
            "PNG" to png(40_000, 30_000, rows = 2),
            "interlaced PNG" to png(20_000, 15_000, interlaced = true, rows = 2),
            "JPEG" to jpeg(40_000, 30_000),
            "progressive JPEG" to jpeg(20_000, 15_000, progressive = true),
            "WebP" to webp(16_000, 16_000),
            "TIFF" to tiff(40_000, 30_000),
            "JPEG 2000" to Jp2Streams.codestream(40_000, 30_000, levels = 32)
        )) {
            assertTrue(what, bytes.size < 200_000)
            assertTooLarge(what) { Decoders.decode(bytes, small) }
            assertNull(what, Decoders.sides(bytes))
            assertNull(what, Decoders.edge(bytes, bottom = true))
        }
        for ((what, bytes) in listOf("JPEG" to jpeg(40_000, 30_000), "WebP" to webp(16_000, 16_000), "JPEG 2000" to Jp2Streams.codestream(40_000, 30_000, levels = 32))) {
            assertTooLarge("$what preview") { Decoders.preview(bytes) }
        }
        assertNull(Jp2.regions(Jp2Streams.codestream(40_000, 30_000, levels = 32), 40_000, 30_000))
    }

    @Test
    @Config(sdk = [27])
    fun filesAndOlderAndroidsRefuseThemToo() {
        for ((what, bytes) in listOf("PNG" to png(40_000, 30_000, rows = 2), "TIFF" to tiff(40_000, 30_000), "WebP" to webp(16_000, 16_000))) {
            assertTooLarge(what) { Decoders.decode(temp.newFile().apply { writeBytes(bytes) }, small) }
        }
        assertTooLarge("preview") { Decoders.preview(webp(16_000, 16_000)) }
    }

    @Test
    fun whatDecodesByRowsMayBeLarger() {
        val side = 15_000
        assertTrue(PixelLimits.allows(ImageKind.PNG, side, side) { png(20, 20) })
        assertFalse(PixelLimits.allows(ImageKind.PNG, side, side) { png(20, 20, interlaced = true) })
        assertTrue(PixelLimits.allows(ImageKind.JPEG, side, side) { jpeg(20, 20) })
        assertFalse(PixelLimits.allows(ImageKind.JPEG, side, side) { jpeg(20, 20, progressive = true) })
        for (kind in listOf(ImageKind.TIFF, ImageKind.BMP, ImageKind.JP2)) assertTrue("$kind", PixelLimits.allows(kind, side, side) { ByteArray(0) })
        for (kind in listOf(ImageKind.WEBP, ImageKind.GIF, ImageKind.HEIF, null)) {
            assertFalse("$kind", PixelLimits.allows(kind, side, side) { ByteArray(0) })
            // Under the lower limit nothing more is read.
            assertTrue("$kind", PixelLimits.allows(kind, 14_000, side) { throw AssertionError("read") })
        }
        for (kind in ImageKind.entries) assertFalse("$kind", PixelLimits.allows(kind, 40_000, 30_000) { png(20, 20) })
        // A width times a height past what an Int holds.
        assertFalse(PixelLimits.allows(ImageKind.TIFF, Int.MAX_VALUE, Int.MAX_VALUE) { ByteArray(0) })
    }

    @Test
    fun theLargestPagesStillOpen() {
        Jp2.openJpeg = { bytes, reduce, _, _ ->
            val header = Jp2.header(bytes)!!
            Bitmap.createBitmap(Jp2.reduced(header.width, reduce), Jp2.reduced(header.height, reduce), Bitmap.Config.ARGB_8888)
        }
        // 41.6 megapixels, 6000 x 6000, a strip of 41.6 megapixels, and one near the longest a JPEG can be.
        for ((w, h) in listOf(5200 to 8000, 6000 to 6000, 1600 to 26_000, 1000 to 65_000)) {
            fun opens(what: String, bytes: ByteArray) {
                val page = Decoders.decode(bytes, Target(200, 0))
                assertEquals("$what $w x $h", 200, page.width)
                assertEquals("$what $w x $h", h * 200.0 / w, page.height.toDouble(), 1.0)
                page.recycle()
            }
            opens("JPEG", encoded(w, h, Bitmap.CompressFormat.JPEG))
            opens("PNG", png(w, h))
            if (w == 6000) opens("color PNG", encoded(w, h, Bitmap.CompressFormat.PNG))
            opens("TIFF", tiff(w, h, rowsPerStrip = 1))
            opens("JPEG 2000", Jp2Streams.codestream(w, h))
            // WebP goes to 16,383 pixels a side.
            if (h <= 16_383) opens("WebP", encoded(w, h, Bitmap.CompressFormat.WEBP_LOSSY))
            if (w == 6000) opens("lossless WebP", encoded(w, h, Bitmap.CompressFormat.WEBP_LOSSLESS))
        }
        // A photo of 200 megapixels, sampled down as it decodes.
        assertArrayEquals(intArrayOf(200, 150), Decoders.decode(png(16_320, 12_240), small).let { intArrayOf(it.width, it.height) })
    }

    @Test
    fun aJpegStripLargerThanItsTiffPageIsRefused() {
        val tiff = javaClass.getResourceAsStream("/tiff/jpeg-rgb.tif")!!.readBytes()
        assertEquals(37, Decoders.decode(tiff, Target.NATIVE).width)
        // Its strip's own frame header says 8000 x 8000, which would decode.
        val at = (0 until tiff.size - 1).first { tiff[it] == 0xFF.toByte() && tiff[it + 1] == 0xC0.toByte() }
        ByteBuffer.wrap(tiff).putShort(at + 5, 8000).putShort(at + 7, 8000)
        val e = assertThrows(DecodeException::class.java) { Decoders.decode(tiff, Target.NATIVE) }
        assertEquals(DecodeException.Why.DAMAGED, e.why)
    }

    @Test
    fun aTileFarLargerThanItsTiffPageIsRefused() {
        fun refused(tiff: ByteArray) = assertEquals(DecodeException.Why.DAMAGED, assertThrows(DecodeException::class.java) { Decoders.decode(tiff, Target.NATIVE) }.why)
        // A JPEG that would decode, its tile as large as it says; and one row of a deflated tile, never read.
        refused(oneChunk(37, 23, 8, 3, compression = 7, jpeg(8000, 8000), tile = 8000 to 8000))
        refused(oneChunk(37, 23, 8, 1, compression = 8, ByteArray(20), tile = 100_000_000 to 1))
        // The same page and JPEG with a tile of a usual size.
        assertEquals(37, Decoders.decode(oneChunk(37, 23, 8, 3, compression = 7, encoded(48, 32, Bitmap.CompressFormat.JPEG), tile = 48 to 32), Target.NATIVE).width)
        // A page over 4096 x 4096 in one tile, whose sides are multiples of 16.
        val padded = Decoders.decode(oneChunk(5000, 5000, 1, 1, compression = 1, ByteArray(626 * 5008), tile = 5008 to 5008), small)
        assertEquals(200, padded.width)
    }

    @Test
    fun aTiffsProgressiveJpegIsHeldWhole() {
        fun page(progressive: Boolean) = oneChunk(15_000, 15_000, 8, 3, compression = 7, jpeg(15_000, 15_000, progressive))
        assertTooLarge("progressive") { Decoders.decode(page(progressive = true), small) }
        val other = runCatching { Decoders.decode(page(progressive = false), small) }.exceptionOrNull()
        assertTrue("$other", (other as? DecodeException)?.why != DecodeException.Why.TOO_LARGE)
    }
}
