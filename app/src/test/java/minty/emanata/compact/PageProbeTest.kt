package minty.emanata.compact

import minty.emanata.reader.TestImages
import minty.emanata.reader.Tiff
import minty.emanata.testing.FakeImages
import minty.emanata.testing.FakeJxl
import minty.emanata.testing.Iso
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Random
import java.util.zip.CRC32
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam

/** Pages are told apart by their bytes: what may be stored anew losslessly, and what is left alone. */
class PageProbeTest {

    private fun tiff(name: String): ByteArray = javaClass.getResourceAsStream("/tiff/$name")!!.use { it.readBytes() }

    private fun pixels(channels: Int, bits: Int) = Pixels(3, 2, channels, bits, ByteArray(3 * 2 * channels * bits / 8) { (it * 37).toByte() })

    /** [png] with an `acTL` chunk before its image data: an animation. */
    private fun animated(png: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(png, 0, 33)
        val data = ByteArray(8)
        val type = "acTL".toByteArray()
        out.write(ByteBuffer.allocate(4).putInt(data.size).array())
        out.write(type)
        out.write(data)
        out.write(ByteBuffer.allocate(4).putInt(CRC32().apply { update(type); update(data) }.value.toInt()).array())
        out.write(png, 33, png.size - 33)
        return out.toByteArray()
    }

    @Test
    fun stillPngsOfEightBitsAreLosslessPagesOthersAreLeftAlone() {
        val png = Png.encode(pixels(3, 8))
        assertEquals(PageForm.LOSSLESS, PageProbe.formOf(png))
        assertEquals(PageForm.OTHER, PageProbe.formOf(Png.encode(pixels(4, 16))))
        assertEquals(PageForm.OTHER, PageProbe.formOf(animated(png)))
        assertTrue(PageProbe.pngPlain(Png.encode(pixels(1, 8))))
    }

    @Test
    fun onlyStillLosslessWebpIsALosslessPage() {
        val rgba = pixels(4, 8)
        assertEquals(PageForm.LOSSLESS, PageProbe.formOf(FakeImages().webp(rgba, lossless = true, quality = 100)!!))
        assertEquals(PageForm.OTHER, PageProbe.formOf(FakeImages().webp(rgba, lossless = false, quality = 90)!!))
        // An extended header marking an animation.
        val animation = "RIFF\u0000\u0000\u0000\u0000WEBPVP8X\u000a\u0000\u0000\u0000\u0002\u0000\u0000\u0000\u0000\u0000\u0000\u0000\u0000\u0000ANIM".toByteArray(Charsets.ISO_8859_1)
        assertFalse(PageProbe.webpLossless(animation))
    }

    /** A chunk length of 0x7FFFFFFF after a short first chunk, little-endian for WebP, else big-endian. */
    private fun hugeChunk(little: Boolean): ByteArray =
        ByteBuffer.allocate(4).order(if (little) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN).putInt(Int.MAX_VALUE).array()

    @Test
    fun chunkLengthsPastTheEndStopTheWalk() {
        val webp = "RIFF\u0000\u0000\u0000\u0000WEBPXTRA\u0002\u0000\u0000\u0000\u0000\u0000XTRA".toByteArray(Charsets.ISO_8859_1) +
            hugeChunk(little = true) + ByteArray(16)
        assertFalse(PageProbe.webpLossless(webp))
        assertNull(WebpIcc.embed(webp, ByteArray(4)))
        val png = Png.encode(pixels(3, 8))
        val broken = png.copyOf(33) + hugeChunk(little = false) + "teXt".toByteArray() + ByteArray(16)
        assertFalse(PageProbe.pngPlain(broken))
        assertNull(PageProbe.pngChunk(broken, "acTL"))
        assertNull(Png.decode(broken))
    }

    @Test
    fun colorProfilesAreFound() {
        val icc = ByteArray(300) { (it * 7).toByte() }
        assertArrayEquals(icc, PageProbe.pngIcc(Png.encode(pixels(3, 8), icc)))
        assertNull(PageProbe.pngIcc(Png.encode(pixels(3, 8))))
        // A lossless WebP with a profile is left alone.
        val webp = FakeImages().webp(pixels(4, 8), lossless = true, quality = 100)!!
        assertEquals(PageForm.OTHER, PageProbe.formOf(WebpIcc.embed(webp, icc)!!))
    }

    @Test
    fun tiffsAreLosslessPagesOnlyWhenTheyDecodeExactly() {
        assertTrue(Tiff.exact(Tiff.ByteInput(tiff("rgb-none-strips.tif"))))
        assertEquals(PageForm.LOSSLESS, PageProbe.formOf(tiff("rgb-lzw-predictor-msb.tif")))
        // Reduced to 8 bits, JPEG-compressed, or more than one page.
        assertEquals(PageForm.OTHER, PageProbe.formOf(tiff("gray16-lzw-msb.tif")))
        assertEquals(PageForm.OTHER, PageProbe.formOf(tiff("jpeg-rgb.tif")))
        assertEquals(PageForm.OTHER, PageProbe.formOf(tiff("two-pages.tif")))
    }

    @Test
    fun pageSizesComeFromTheirHeaders() {
        assertArrayEquals(intArrayOf(3, 2), PageProbe.sizeOf(Png.encode(pixels(3, 8))))
        assertArrayEquals(intArrayOf(3, 2), PageProbe.sizeOf(FakeImages().webp(pixels(4, 8), lossless = true, quality = 100)!!))
        assertArrayEquals(intArrayOf(3, 2), PageProbe.sizeOf(FakeImages().webp(pixels(4, 8), lossless = false, quality = 90)!!))
        val bmp = ByteArray(54).also {
            it[0] = 'B'.code.toByte()
            it[1] = 'M'.code.toByte()
            ByteBuffer.wrap(it, 18, 8).order(ByteOrder.LITTLE_ENDIAN).putInt(1200).putInt(-1700)
        }
        assertArrayEquals(intArrayOf(1200, 1700), PageProbe.sizeOf(bmp))
        // OS/2's header gives its sizes in 16 bits, then the planes and bits.
        val old = ByteArray(26).also {
            it[0] = 'B'.code.toByte()
            it[1] = 'M'.code.toByte()
            ByteBuffer.wrap(it, 14, 12).order(ByteOrder.LITTLE_ENDIAN).putInt(12).putShort(1200).putShort(1700).putShort(1).putShort(24)
        }
        assertArrayEquals(intArrayOf(1200, 1700), PageProbe.sizeOf(old))
        assertArrayEquals(intArrayOf(1200, 1700), PageProbe.shownSize(old))
        assertNull(PageProbe.sizeOf("GIF89a....".toByteArray()))
    }

    @Test
    fun aTurnedPagesSizeIsAsItShows() {
        val sizes = (0..3).map { PageProbe.shownSize(Iso.page(4032, 3024, turns = it))!!.toList() }
        assertEquals(listOf(listOf(4032, 3024), listOf(3024, 4032), listOf(4032, 3024), listOf(3024, 4032)), sizes)
        assertArrayEquals(intArrayOf(4032, 3024), PageProbe.shownSize(Iso.page(4032, 3024)))
        assertArrayEquals("as stored", intArrayOf(4032, 3024), PageProbe.sizeOf(Iso.page(4032, 3024, turns = 1)))
        // A crop, or boxes that do not tell: left to a decoder.
        assertNull(PageProbe.shownSize(Iso.page(4032, 3024, clap = true)))
        assertNull(PageProbe.shownSize(Iso.page(4032, 3024).let { it.copyOf(it.size - 3) }))
        // Nor where metadata may turn a page that says nothing of it in its header.
        val png = Png.encode(pixels(3, 8))
        assertArrayEquals(intArrayOf(3, 2), PageProbe.shownSize(png))
        assertNull(PageProbe.shownSize(TestImages.withEmptyExif(png)))
        val webp = "RIFF\u0000\u0000\u0000\u0000WEBPVP8X\u000a\u0000\u0000\u0000".toByteArray(Charsets.ISO_8859_1)
        assertArrayEquals(intArrayOf(5, 7), PageProbe.shownSize(webp + byteArrayOf(0, 0, 0, 0, 4, 0, 0, 6, 0, 0)))
        assertNull(PageProbe.shownSize(webp + byteArrayOf(8, 0, 0, 0, 4, 0, 0, 6, 0, 0)))
    }

    @Test
    fun aJpegXlHoldingItsJpegIsToldByItsBox() {
        val jxl = FakeJxl()
        val held = jxl.transcode(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 1, 2, 3), 7)
        assertEquals(PageForm.JXL, PageProbe.formOf(held))
        assertTrue(PageProbe.jxlHoldsJpeg(held))
        assertFalse(PageProbe.jxlHoldsJpeg(jxl.encode(ByteArray(6), 2, 1, 3, 8, null, 7)))
        assertEquals(PageForm.JPEG, PageProbe.formOf(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0)))
        assertEquals(PageForm.OTHER, PageProbe.formOf("GIF89a....".toByteArray()))
    }

    private fun written(kind: String, type: Int, interlaced: Boolean = false): ByteArray {
        val image = BufferedImage(61, 47, type)
        val random = Random(3)
        for (y in 0 until 47) for (x in 0 until 61) image.setRGB(x, y, random.nextInt())
        val writer = ImageIO.getImageWritersByFormatName(kind).next()
        val out = ByteArrayOutputStream()
        ImageIO.createImageOutputStream(out).use { stream ->
            writer.output = stream
            val param = writer.defaultWriteParam
            if (interlaced) param.progressiveMode = ImageWriteParam.MODE_DEFAULT
            writer.write(null, IIOImage(image, null, null), param)
        }
        writer.dispose()
        return out.toByteArray()
    }

    @Test
    fun aPageCutShortOrDamagedIsNotWhole() {
        val png = "png"
        val pages = listOf(
            written(png, BufferedImage.TYPE_INT_RGB), written(png, BufferedImage.TYPE_INT_ARGB), written(png, BufferedImage.TYPE_BYTE_GRAY),
            written(png, BufferedImage.TYPE_BYTE_BINARY), written(png, BufferedImage.TYPE_BYTE_INDEXED),
            written(png, BufferedImage.TYPE_INT_RGB, interlaced = true), written(png, BufferedImage.TYPE_BYTE_BINARY, interlaced = true),
            written("bmp", BufferedImage.TYPE_INT_RGB), written("bmp", BufferedImage.TYPE_BYTE_BINARY),
            written("jpg", BufferedImage.TYPE_INT_RGB), tiff("rgb-none-strips.tif"),
            FakeImages().webp(Pixels(9, 9, 4, 8, ByteArray(9 * 9 * 4) { it.toByte() }), lossless = true, quality = 100)!!
        )
        for ((i, page) in pages.withIndex()) {
            assertTrue("page $i", PageProbe.whole(page))
            assertFalse("page $i cut", PageProbe.whole(page.copyOf(page.size * 6 / 10)))
        }
        // One byte of the image data changed.
        val damaged = pages[0].copyOf().also { it[it.size / 2] = (it[it.size / 2] + 1).toByte() }
        assertFalse(PageProbe.whole(damaged))
        assertTrue("not told here", PageProbe.whole("GIF89a....".toByteArray()))
    }
}
