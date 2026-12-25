package minty.emanata.reader

import android.app.Application
import android.graphics.Bitmap
import java.nio.ByteBuffer
import java.nio.ByteOrder
import minty.emanata.compact.PageProbe
import minty.emanata.compact.Pixels
import minty.emanata.compact.Png
import minty.emanata.testing.IccProfiles
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs

/** TIFF through [Decoders]: the built-in decoder, with JPEG chunks on the platform's. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DecodersTiffTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun fixture(name: String): ByteArray =
        javaClass.getResourceAsStream("/tiff/$name")?.use { it.readBytes() } ?: error("missing fixture $name")

    private fun rgb(x: Int, y: Int) = intArrayOf((x * 6) and 0xFF, (y * 10) and 0xFF, (x * 3 + y * 5) and 0xFF)

    private fun assertNear(name: String, bitmap: Bitmap, tolerance: Int) {
        for (y in 0 until bitmap.height) for (x in 0 until bitmap.width) {
            val p = bitmap.getPixel(x, y)
            val got = intArrayOf((p shr 16) and 0xFF, (p shr 8) and 0xFF, p and 0xFF)
            val want = rgb(x, y)
            for (c in 0..2) assertTrue("$name at $x,$y: ${got.toList()} vs ${want.toList()}", abs(got[c] - want[c]) <= tolerance)
        }
    }

    @Test
    fun sniffedAndSizedFromHeaders() {
        val bytes = fixture("rgb-lzw-predictor-msb.tif")
        assertEquals(ImageKind.TIFF, ImageKind.sniff(bytes))
        assertEquals(ImageKind.TIFF, ImageKind.sniff(fixture("rgb-lzw-bigtiff.tif")))
        assertArrayEquals(intArrayOf(37, 23), Decoders.size(bytes))
        val file = temp.newFile("page.tif").apply { writeBytes(bytes) }
        assertArrayEquals(intArrayOf(37, 23), Decoders.size(file))
    }

    @Test
    fun losslessDecodeIsExact() {
        val bitmap = Decoders.decode(fixture("rgb-deflate-tiles.tif"), Target.NATIVE)
        assertEquals(37, bitmap.width)
        assertEquals(23, bitmap.height)
        assertFalse(bitmap.hasAlpha())
        assertNear("tiles", bitmap, 0)
    }

    @Test
    fun fileDecodeAndResample() {
        val file = temp.newFile("page.tif").apply { writeBytes(fixture("rgb-lzw-planar.tif")) }
        assertNear("file", Decoders.decode(file, Target.NATIVE), 0)
        val small = Decoders.decode(file, Target(20, 0))
        assertEquals(20, small.width)
        assertEquals(12, small.height)
    }

    @Test
    fun capSamplesBeforeResampling() {
        // 37 x 23 = 851 pixels over a cap of 300: every second pixel of every second row.
        val bitmap = Decoders.decode(fixture("rgb-none-strips.tif"), Target(capPixels = 300))
        assertEquals(19, bitmap.width)
        assertEquals(12, bitmap.height)
        val p = bitmap.getPixel(3, 2)
        assertEquals(rgb(6, 4).toList(), listOf((p shr 16) and 0xFF, (p shr 8) and 0xFF, p and 0xFF))
    }

    @Test
    fun jpegInTiff() {
        for (name in listOf("jpeg-rgb.tif", "jpeg-ycbcr.tif", "jpeg-tiles.tif")) {
            val bitmap = Decoders.decode(fixture(name), Target.NATIVE)
            assertEquals(37, bitmap.width)
            assertEquals(23, bitmap.height)
            assertNear(name, bitmap, 16)
        }
    }

    @Test
    fun jpegInTiffSampledUnderCap() {
        // 37 x 23 over a cap of 300: libjpeg-turbo halves each strip, averaging 2 x 2 blocks.
        val bitmap = Decoders.decode(fixture("jpeg-rgb.tif"), Target(capPixels = 300))
        assertEquals(19, bitmap.width)
        assertEquals(12, bitmap.height)
        for (y in 0 until bitmap.height) for (x in 0 until bitmap.width) {
            val p = bitmap.getPixel(x, y)
            val got = intArrayOf((p shr 16) and 0xFF, (p shr 8) and 0xFF, p and 0xFF)
            val want = rgb(2 * x, 2 * y)
            for (c in 0..2) assertTrue("at $x,$y: ${got.toList()} vs ${want.toList()}", abs(got[c] - want[c]) <= 24)
        }
    }

    /** A 2 x 1 TIFF of [samples], one strip as it is, in color profile [icc]. */
    private fun profiled(samples: ByteArray, icc: ByteArray): ByteArray {
        val channels = samples.size / 2
        val tags = listOf(256 to 2, 257 to 1, 258 to 8, 259 to 1, 262 to if (channels == 1) 1 else 2, 273 to 8, 277 to channels, 278 to 1, 279 to samples.size, 34675 to icc.size)
        val ifd = 8 + samples.size
        val end = ifd + 2 + 12 * tags.size + 4
        val out = ByteBuffer.allocate(end + icc.size).order(ByteOrder.LITTLE_ENDIAN).put("II".toByteArray()).putShort(42).putInt(ifd).put(samples).putShort(tags.size.toShort())
        for ((tag, value) in tags) {
            val profile = tag == 34675
            out.putShort(tag.toShort()).putShort(if (profile) 7 else 4).putInt(if (profile) value else 1).putInt(if (profile) end else value)
        }
        return out.putInt(0).put(icc).array()
    }

    @Test
    fun aColorProfileCountsAsInAPng() {
        for ((samples, icc) in listOf(byteArrayOf(-56, 40, 40, 30, -100, 60) to IccProfiles.adobeRgb(), byteArrayOf(40, -90) to IccProfiles.gray(256))) {
            val png = Decoders.decode(Png.encode(Pixels(2, 1, samples.size / 2, 8, samples), icc), Target.NATIVE)
            val tiff = Decoders.decode(profiled(samples, icc), Target.NATIVE)
            for (x in 0..1) for (s in 0..16 step 8) {
                val want = png.getPixel(x, 0) shr s and 0xFF
                val got = tiff.getPixel(x, 0) shr s and 0xFF
                assertTrue("$got, not $want", abs(got - want) <= 1)
            }
        }
        // One for other samples than the image's changes nothing.
        val gray = Decoders.decode(profiled(byteArrayOf(40, 90), IccProfiles.adobeRgb()), Target.NATIVE)
        assertEquals(listOf(40, 90), (0..1).map { gray.getPixel(it, 0) and 0xFF })
    }

    @Test
    fun unsupportedCompressionSaysWhy() {
        val bytes = fixture("rgb-none-strips.tif")
        // The Compression entry's value (big-endian SHORT) becomes 4, CCITT Group 4.
        val ifd = ((bytes[4].toInt() and 0xFF) shl 24) or ((bytes[5].toInt() and 0xFF) shl 16) or
            ((bytes[6].toInt() and 0xFF) shl 8) or (bytes[7].toInt() and 0xFF)
        val n = ((bytes[ifd].toInt() and 0xFF) shl 8) or (bytes[ifd + 1].toInt() and 0xFF)
        val entry = (0 until n).map { ifd + 2 + it * 12 }.first { ((bytes[it].toInt() and 0xFF) shl 8 or (bytes[it + 1].toInt() and 0xFF)) == 259 }
        bytes[entry + 9] = 4
        val e = org.junit.Assert.assertThrows(DecodeException::class.java) { Decoders.decode(bytes, Target.NATIVE) }
        assertEquals("TIFF compression CCITT G4 is not supported", e.message)
    }

    /** An uncompressed 2 x 3 gray TIFF of [pixels], with an Orientation tag of [orientation]. */
    private fun gray(orientation: Int, pixels: ByteArray): ByteArray {
        val tags = listOf(256 to 2, 257 to 3, 258 to 8, 259 to 1, 262 to 1, 273 to 8, 274 to orientation, 277 to 1, 278 to 3, 279 to 6)
        val out = ByteBuffer.allocate(16 + 2 + tags.size * 12 + 4).order(ByteOrder.LITTLE_ENDIAN)
        out.put("II".toByteArray()).putShort(42).putInt(16).put(pixels).position(16)
        out.putShort(tags.size.toShort())
        for ((tag, value) in tags) out.putShort(tag.toShort()).putShort(4).putInt(1).putInt(value)
        return out.putInt(0).array()
    }

    @Test
    fun aPageIsSizedAndShownTurnedAsItsOrientationTagSays() {
        // Stored as the rows 0 1 / 2 3 / 4 5, told apart by their gray.
        val pixels = ByteArray(6) { (it * 40).toByte() }
        val shown = mapOf(
            1 to listOf(listOf(0, 1), listOf(2, 3), listOf(4, 5)), 2 to listOf(listOf(1, 0), listOf(3, 2), listOf(5, 4)),
            3 to listOf(listOf(5, 4), listOf(3, 2), listOf(1, 0)), 4 to listOf(listOf(4, 5), listOf(2, 3), listOf(0, 1)),
            5 to listOf(listOf(0, 2, 4), listOf(1, 3, 5)), 6 to listOf(listOf(4, 2, 0), listOf(5, 3, 1)),
            7 to listOf(listOf(5, 3, 1), listOf(4, 2, 0)), 8 to listOf(listOf(1, 3, 5), listOf(0, 2, 4)),
            // Not one of them: as stored.
            9 to listOf(listOf(0, 1), listOf(2, 3), listOf(4, 5))
        )
        for ((orientation, rows) in shown) {
            val bytes = gray(orientation, pixels)
            val file = temp.newFile("$orientation.tif").apply { writeBytes(bytes) }
            val size = listOf(rows[0].size, rows.size)
            for (told in listOf(Decoders.size(bytes), Decoders.size(file), PageProbe.shownSize(bytes))) assertEquals("$orientation", size, told!!.toList())
            for (bitmap in listOf(Decoders.decode(bytes, Target.NATIVE), Decoders.decode(file, Target.NATIVE))) {
                assertEquals("$orientation", rows, (0 until bitmap.height).map { y -> (0 until bitmap.width).map { x -> (bitmap.getPixel(x, y) and 0xFF) / 40 } })
            }
        }
    }
}
