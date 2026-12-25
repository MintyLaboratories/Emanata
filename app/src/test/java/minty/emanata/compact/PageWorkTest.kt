package minty.emanata.compact

import minty.emanata.reader.SpreadSeams
import minty.emanata.testing.FakeImages
import minty.emanata.testing.FakeJxl
import minty.emanata.testing.IccProfiles
import minty.emanata.testing.Jp2Streams
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.random.Random

/**
 * Pages made anew: Compact keeps a page made smaller only once it checks out (the JPEG
 * rebuilt byte for byte, the pixels decoded back the same); Make compatible gives back the
 * JPEG, or WebP or PNG.
 */
class PageWorkTest {
    private val jxl = FakeJxl()
    private val images = FakeImages()
    private val work = PageWork(jxl, images)

    /** A JPEG as far as its first bytes tell, that deflates well. */
    private val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()) + ByteArray(4000) { (it % 50).toByte() }

    private fun pixels(channels: Int, width: Int = 40, height: Int = 30, fill: (Int) -> Int = { it / 9 }) =
        Pixels(width, height, channels, 8, ByteArray(width * height * channels) { fill(it).toByte() })

    /** RGBA pixels, each row of one color: gray when [gray], opaque unless [alpha]. */
    private fun rgba(gray: Boolean, alpha: Boolean): Pixels {
        val p = pixels(4)
        for (i in p.data.indices step 4) {
            val row = i / (4 * p.width)
            val v = (row * 7).toByte()
            p.data[i] = v
            p.data[i + 1] = if (gray) v else (v + 9).toByte()
            p.data[i + 2] = if (gray) v else (v + 3).toByte()
            p.data[i + 3] = if (alpha) (100 + row).toByte() else (-1).toByte()
        }
        return p
    }

    @Test
    fun aJpegBecomesItsTranscodeOnceItRebuildsByteForByte() {
        val made = work.compact(jpeg)!!
        assertEquals("jxl", made.ext)
        assertFalse(made.reencoded)
        assertArrayEquals(jpeg, jxl.reconstruct(made.bytes))
        assertEquals(listOf(PageWork.EFFORT_TRANSCODE), jxl.efforts)
        jxl.badReconstruct = true
        assertNull(work.compact(jpeg))
    }

    @Test
    fun aPageIsReplacedOnlyWhenSmaller() {
        val random = Random(7)
        val noise = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()) + ByteArray(3000) { random.nextInt().toByte() }
        assertNull(work.compact(noise))
        assertEquals(1, jxl.transcodes)
    }

    @Test
    fun aLosslessPageIsStoredInTheFewestChannelsThatHoldIt() {
        for ((pixels, channels) in listOf(rgba(gray = true, alpha = false) to 1, rgba(gray = false, alpha = false) to 3, rgba(gray = true, alpha = true) to 2, rgba(gray = false, alpha = true) to 4)) {
            val made = work.compact(Png.encode(pixels))
            assertEquals(channels, jxl.channelsEncoded.last())
            // Kept only when smaller: in sRGB, decoded back the same.
            if (made == null) continue
            assertTrue(jxl.info(made.bytes)!!.srgb)
            assertArrayEquals(PageWork.reduced(pixels).data, jxl.decode(made.bytes, channels, 8))
        }
        assertNotNull(work.compact(Png.encode(rgba(gray = true, alpha = false))))
        assertEquals(PageWork.EFFORT_LOSSLESS, jxl.efforts.last())
    }

    @Test
    fun aLosslessPageThatDecodesBackOtherwiseIsKept() {
        jxl.badDecode = true
        assertNull(work.compact(Png.encode(rgba(gray = false, alpha = false))))
        assertEquals(1, jxl.encodes)
    }

    @Test
    fun aJpegXlHoldingAJpegIsRepackedAndALosslessOneRecompressedHarder() {
        val held = jxl.transcode(jpeg, PageWork.EFFORT_TRANSCODE)
        // The fake packs the same at any effort: no smaller, so kept.
        assertNull(work.compact(held))
        assertEquals(PageWork.EFFORT_REPACK, jxl.efforts.last())
        val lossless = jxl.encode(pixels(3).data, 40, 30, 3, 8, null, PageWork.EFFORT_LOSSLESS)
        assertNull(work.compact(lossless))
        assertEquals(PageWork.EFFORT_RECOMPRESS, jxl.efforts.last())
        // A lossy one is never touched.
        val encodes = jxl.encodes
        assertNull(work.compact(jxl.lossy(rgba(gray = false, alpha = false))))
        assertEquals(encodes, jxl.encodes)
    }

    @Test
    fun losslessPagesAreEncodedToDecodeFaster() {
        assertNotNull(work.compact(Png.encode(rgba(gray = true, alpha = false))))
        assertEquals(listOf(1), jxl.tiers)
        // A PNG with a color profile, read as stored.
        val random = Random(5)
        assertNotNull(work.compact(Png.encode(pixels(3) { random.nextInt() }, "a profile".toByteArray())))
        assertEquals(listOf(1, 1), jxl.tiers)
        // A TIFF.
        work.compact(javaClass.getResourceAsStream("/tiff/rgb-none-strips.tif")!!.use { it.readBytes() })
        assertEquals(listOf(1, 1, 1), jxl.tiers)
        // A lossless JPEG XL encoded again, at its higher effort.
        val lossless = jxl.encode(pixels(3).data, 40, 30, 3, 8, null, PageWork.EFFORT_LOSSLESS)
        work.compact(lossless)
        assertEquals(PageWork.EFFORT_RECOMPRESS, jxl.efforts.last())
        assertEquals(listOf(1, 1, 1, 0, 1), jxl.tiers)
        // A JPEG's transcode asks for none.
        assertNotNull(work.compact(jpeg))
        assertEquals(5, jxl.tiers.size)
    }

    @Test
    fun aPageLargerForDecodingFasterIsKept() {
        val png = Png.encode(rgba(gray = true, alpha = false))
        jxl.tierGrowth = png.size
        assertNull(work.compact(png))
        assertEquals(listOf(1), jxl.tiers)
    }

    @Test
    fun theMemoryAPageTakesCountsItsPixels() {
        assertEquals(jpeg.size * 3L, work.memoryFor(jpeg))
        val png = Png.encode(pixels(3))
        assertEquals(png.size * 3L + 40 * 30 * PageWork.BYTES_PER_PIXEL, work.memoryFor(png))
        assertEquals(Long.MAX_VALUE, work.memoryFor("GIF89a....".toByteArray()))
    }

    @Test
    fun aPngWithAColorProfileKeepsItsSamplesAndProfile() {
        val icc = "a profile Android may not read".toByteArray()
        // Noise, which PNG's filters do not help.
        val random = Random(5)
        val stored = pixels(3) { random.nextInt() }
        val made = work.compact(Png.encode(stored, icc))!!
        assertEquals("jxl", made.ext)
        assertArrayEquals(icc, jxl.iccOfPixels(made.bytes))
        assertArrayEquals(stored.data, jxl.decode(made.bytes, 3, 8))
        // Read as stored, not through the platform.
        assertEquals(listOf(3), jxl.channelsEncoded)
        // With a transparent color, which that reading leaves out, it stays.
        val png = Png.encode(stored, icc)
        val trns = byteArrayOf(0, 0, 0, 2, 't'.code.toByte(), 'R'.code.toByte(), 'N'.code.toByte(), 'S'.code.toByte(), 0, 1, 0, 0, 0, 0)
        val withTrns = png.copyOfRange(0, 33) + trns + png.copyOfRange(33, png.size)
        assertNull(work.compact(withTrns))
    }

    @Test
    fun makeCompatibleGivesBackTheJpegByteForByte() {
        val made = work.compatible(jxl.transcode(jpeg, 7))!!
        assertEquals("jpg", made.ext)
        assertArrayEquals(jpeg, made.bytes)
        // Pages not JPEG XL are left alone.
        assertNull(work.compatible(jpeg))
        assertNull(work.compatible(Png.encode(pixels(3))))
    }

    @Test
    fun aLosslessJpegXlBecomesLosslessWebpCheckedPixelForPixel() {
        val source = rgba(gray = false, alpha = true)
        val made = work.compatible(jxl.encode(source.data, 40, 30, 4, 8, null, 7))!!
        assertEquals("webp", made.ext)
        assertFalse(made.reencoded)
        assertTrue(source.same(images.decode(made.bytes)))
    }

    @Test
    fun aWebpThatDoesNotDecodeBackTheSameGivesWayToPng() {
        val source = rgba(gray = false, alpha = true)
        images.badWebp = true
        val made = work.compatible(jxl.encode(source.data, 40, 30, 4, 8, null, 7))!!
        assertEquals("png", made.ext)
        assertTrue(source.same(Png.decode(made.bytes)))
    }

    /** A minimal ISO-BMFF image of [brand]: its `ftyp`, then an `ispe` of [width] x [height]. */
    private fun iso(brand: String, width: Int, height: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val b = java.nio.ByteBuffer.allocate(64)
        b.putInt(16).put("ftyp".toByteArray()).put(brand.toByteArray()).putInt(0)
        b.putInt(20).put("ispe".toByteArray()).putInt(0).putInt(width).putInt(height)
        out.write(b.array(), 0, b.position())
        return out.toByteArray()
    }

    @Test
    fun avifAndHeifPagesBecomeVeryHighQualityWebp() {
        for (brand in listOf("avif", "heic", "mif1")) {
            val made = work.compatible(iso(brand, 300, 200))!!
            assertEquals("webp", made.ext)
            assertTrue(made.reencoded)
            assertEquals("RIFF", String(made.bytes, 0, 4))
        }
        assertEquals(PageWork.LOSSY_QUALITY, 90)
        // Compact leaves them alone.
        assertNull(work.compact(iso("avif", 300, 200)))
    }

    @Test
    fun aPageTooTallForWebpBecomesAJpegOrAPng() {
        // Opaque: a very-high-quality JPEG.
        val tall = work.compatible(iso("avif", 10, PageWork.WEBP_MAX_SIDE + 1))!!
        assertEquals("jpg", tall.ext)
        assertTrue(tall.reencoded)
        assertEquals(listOf(PageWork.JPEG_QUALITY), images.jpegQualities)
        // Lossy JPEG XL too.
        val source = Pixels(2, PageWork.WEBP_MAX_SIDE + 1, 4, 8, ByteArray(2 * (PageWork.WEBP_MAX_SIDE + 1) * 4) { if (it % 4 == 3) -1 else 7 })
        assertEquals("jpg", work.compatible(jxl.lossy(source))!!.ext)
        // Transparent, or too tall for JPEG: a PNG of the decoded pixels, which changes none.
        val alpha = PageWork(jxl, FakeImages().apply { isoAlpha = true }).compatible(iso("heic", 3, PageWork.WEBP_MAX_SIDE + 1))!!
        assertEquals("png", alpha.ext)
        assertFalse(alpha.reencoded)
        assertEquals(2, Png.decode(alpha.bytes)!!.channels)
        assertEquals("png", work.compatible(iso("avif", 1, PageWork.JPEG_MAX_SIDE + 1))!!.ext)
        // In a profile of its own that does not convert, kept: all its channels, in that profile.
        jxl.convertsLossy = false
        val own = work.compatible(jxl.lossy(source, srgb = false))!!
        assertEquals("png", own.ext)
        assertEquals(4, Png.decode(own.bytes)!!.channels)
        assertNotNull(PageProbe.pngIcc(own.bytes))
    }

    @Test
    fun jpeg2000PagesBecomeWebpByTheirWavelet() {
        val reversible = Jp2Streams.codestream(30, 20)
        assertTrue(PageWork.needsCompatible(reversible))
        // Reversible (5/3): lossless WebP of the decoded pixels.
        val lossless = work.compatible(reversible)!!
        assertEquals("webp", lossless.ext)
        assertFalse(lossless.reencoded)
        assertEquals("VP8L", String(lossless.bytes, 12, 4))
        assertTrue(images.jp2Pixels(reversible, asStored = true)!!.same(images.decode(lossless.bytes)))
        // Irreversible (9/7), in COD or a COC: very-high-quality lossy WebP.
        for (page in listOf(Jp2Streams.codestream(30, 20, reversible = false), Jp2Streams.codestream(30, 20, cocLossy = 2))) {
            val lossy = work.compatible(page)!!
            assertEquals("webp", lossy.ext)
            assertTrue(lossy.reencoded)
            assertEquals("VP8 ", String(lossy.bytes, 12, 4))
        }
        // Without lossless WebP, or where it decodes back otherwise: PNG, gray as it is.
        for (other in listOf(PageWork(jxl, FakeImages(losslessWebp = false)), PageWork(jxl, FakeImages().apply { badWebp = true }))) {
            val png = other.compatible(reversible)!!
            assertEquals("png", png.ext)
            assertFalse(png.reencoded)
            assertEquals(1, Png.decode(png.bytes)!!.channels)
        }
        // Over 8 bits: cut to 8 by the decoder, so no longer as stored.
        assertTrue(work.compatible(Jp2Streams.codestream(30, 20, bits = listOf(12, 12, 12)))!!.reencoded)
        // Undecodable (no OpenJPEG, too large for the heap) or unreadable: stays and says so.
        assertThrows(PageWork.Unconverted::class.java) { PageWork(jxl, FakeImages().apply { decodesJp2 = false }).compatible(reversible) }
        assertThrows(PageWork.Unconverted::class.java) { work.compatible(reversible.copyOf(20)) }
        // Compact leaves them alone.
        assertNull(work.compact(reversible))
    }

    @Test
    fun aJpeg2000ColorProfileGoesWithItsSamplesOrIsConverted() {
        val adobe = IccProfiles.adobeRgb()
        val page = Jp2Streams.file(Jp2Streams.codestream(30, 20), adobe)
        // Reversible: the samples stored, the profile embedded.
        val lossless = work.compatible(page)!!
        assertEquals("webp", lossless.ext)
        assertFalse(lossless.reencoded)
        val text = String(lossless.bytes, Charsets.ISO_8859_1)
        assertTrue(text.contains("ICCP") && text.contains(String(adobe, Charsets.ISO_8859_1)))
        assertEquals(PageForm.OTHER, PageProbe.formOf(lossless.bytes))
        // The same where the encoder tags its WebPs as sRGB.
        assertArrayEquals(lossless.bytes, PageWork(jxl, FakeImages().apply { tagsWebp = true }).compatible(page)!!.bytes)
        // As PNG: color channels, which an RGB profile takes, though every pixel is gray.
        val png = PageWork(jxl, FakeImages(losslessWebp = false)).compatible(page)!!
        assertEquals("png", png.ext)
        assertArrayEquals(adobe, PageProbe.pngIcc(png.bytes))
        assertEquals(3, Png.decode(png.bytes)!!.channels)
        assertEquals(images.jp2Sample, Png.decode(png.bytes)!!.data[0].toInt())
        // A gray profile: a gray PNG.
        val gray = work.compatible(Jp2Streams.file(Jp2Streams.codestream(30, 20, listOf(8)), IccProfiles.gray(256)))!!
        assertEquals("png", gray.ext)
        assertArrayEquals(IccProfiles.gray(256), PageProbe.pngIcc(gray.bytes))
        assertEquals(1, Png.decode(gray.bytes)!!.channels)
        // Irreversible: made sRGB, no profile. Here as PNG, whose samples can be read back.
        val tall = Jp2Streams.file(Jp2Streams.codestream(2, PageWork.JPEG_MAX_SIDE + 1, reversible = false), adobe)
        val lossy = work.compatible(tall)!!
        assertNull(PageProbe.pngIcc(lossy.bytes))
        assertEquals(images.jp2Srgb, Png.decode(lossy.bytes)!!.data[0].toInt())
        // An sRGB profile goes without saying.
        val plain = PageWork(jxl, FakeImages().apply { srgbProfiles = true }).compatible(page)!!
        assertFalse(String(plain.bytes, Charsets.ISO_8859_1).contains("ICCP"))
    }

    @Test
    fun cmykAndLabJpeg2000PagesBecomeSrgbAndCountAsReencoded() {
        val lab = IccProfiles.tables("CMYK", "Lab ", "A2B0" to IccProfiles.lut(4, wide = false) { doubleArrayOf(1.0 - it[3], 0.5, 0.5) })
        val four = listOf(8, 8, 8, 8)
        fun colr(space: Int) = Jp2Streams.colr(1, byteArrayOf(0, 0, 0, space.toByte()))
        for (reversible in listOf(true, false)) {
            fun stream(bits: List<Int>) = Jp2Streams.codestream(30, 20, bits, reversible)
            for (page in listOf(Jp2Streams.file(stream(four), lab), Jp2Streams.boxed(stream(listOf(8, 8, 8)), listOf(colr(14))), Jp2Streams.boxed(stream(four), listOf(colr(12))))) {
                val made = work.compatible(page)!!
                assertTrue(made.reencoded)
                assertFalse(String(made.bytes, Charsets.ISO_8859_1).contains("ICCP"))
                assertEquals(if (reversible) "VP8L" else "VP8 ", String(made.bytes, 12, 4))
            }
            // A fifth component, as transparency, is decoded where the library makes the page RGB itself.
            assertTrue(work.compatible(Jp2Streams.boxed(stream(four + 8), listOf(colr(12))))!!.reencoded)
            assertThrows(PageWork.Unconverted::class.java) { work.compatible(Jp2Streams.file(stream(four + 8), lab)) }
        }
    }

    @Test
    fun aPageTooLargeToHoldStaysUndecoded() {
        val side = 15_000
        assertThrows(PageWork.Unconverted::class.java) { work.compatible(Jp2Streams.codestream(side, side)) }
        assertThrows(PageWork.Unconverted::class.java) { work.compatible(iso("heic", side, side)) }
    }

    @Test
    fun aJpeg2000PageWhoseColorProfileCannotBeUsedStays() {
        for (reversible in listOf(true, false)) {
            val stream = Jp2Streams.codestream(30, 20, reversible = reversible)
            for (icc in listOf(ByteArray(10), IccProfiles.adobeRgb().copyOf(200), IccProfiles.table("CMYK"), IccProfiles.gray(256))) {
                assertThrows(PageWork.Unconverted::class.java) { work.compatible(Jp2Streams.file(stream, icc)) }
            }
            assertNotNull(work.compatible(Jp2Streams.file(stream)))
        }
        // Sound, but it does not convert: samples not kept as stored would lose their colors.
        images.convertsProfiles = false
        val adobe = IccProfiles.adobeRgb()
        assertThrows(PageWork.Unconverted::class.java) { work.compatible(Jp2Streams.file(Jp2Streams.codestream(30, 20, reversible = false), adobe)) }
        assertTrue(String(work.compatible(Jp2Streams.file(Jp2Streams.codestream(30, 20), adobe))!!.bytes, Charsets.ISO_8859_1).contains(String(adobe, Charsets.ISO_8859_1)))
    }

    @Test
    fun animatedOrUndecodableAvifStaysAndSaysSo() {
        assertThrows(PageWork.Unconverted::class.java) { work.compatible(iso("avis", 30, 20)) }
        assertThrows(PageWork.Unconverted::class.java) { PageWork(jxl, FakeImages().apply { decodesIso = false }).compatible(iso("avif", 30, 20)) }
    }

    /** One ISO-BMFF box of [kind] holding [body]. */
    private fun box(kind: String, vararg body: ByteArray): ByteArray {
        val content = body.fold(ByteArray(0)) { a, b -> a + b }
        return ByteBuffer.allocate(8).putInt(8 + content.size).put(kind.toByteArray()).array() + content
    }

    /**
     * A minimal AVIF: `ftyp`, then `meta` holding an `ispe` of [width] x [height], an `av1C`
     * whose third byte is [av1Flags] (0: 4:4:4 of 8 bits), and an `nclx` `colr` of [matrix],
     * [full] range, primaries 1 and transfer 13; [icc] adds a `prof` `colr`.
     */
    private fun avif(width: Int, height: Int, av1Flags: Int = 0, matrix: Int = 0, full: Boolean = true, icc: Boolean = false): ByteArray {
        val ispe = box("ispe", ByteBuffer.allocate(12).putInt(0).putInt(width).putInt(height).array())
        val av1c = box("av1C", byteArrayOf(0x81.toByte(), 0, av1Flags.toByte(), 0))
        val nclx = box("colr", "nclx".toByteArray(), ByteBuffer.allocate(7).putShort(1).putShort(13).putShort(matrix.toShort()).put((if (full) 0x80 else 0).toByte()).array())
        val props = if (icc) arrayOf(ispe, av1c, nclx, box("colr", "prof".toByteArray(), ByteArray(4))) else arrayOf(ispe, av1c, nclx)
        return box("ftyp", "avif".toByteArray(), ByteArray(4)) + box("meta", ByteArray(4), box("iprp", box("ipco", *props)))
    }

    @Test
    fun anAvifStoredLosslessBecomesLosslessWebpCheckedPixelForPixel() {
        assertTrue(PageProbe.avifLossless(avif(30, 20)))
        val made = work.compatible(avif(30, 20))!!
        assertEquals("webp", made.ext)
        assertFalse(made.reencoded)
        assertEquals("VP8L", String(made.bytes, 12, 4))
        assertTrue(images.isoPixels(avif(30, 20))!!.same(images.decode(made.bytes)))
        // Without lossless WebP, for a side too long, or where the WebP decodes back otherwise: PNG.
        for (other in listOf(PageWork(jxl, FakeImages(losslessWebp = false)), PageWork(jxl, FakeImages().apply { badWebp = true }))) {
            val png = other.compatible(avif(30, 20))!!
            assertEquals("png", png.ext)
            assertFalse(png.reencoded)
        }
        assertEquals("png", work.compatible(avif(2, PageWork.WEBP_MAX_SIDE + 1))!!.ext)
    }

    @Test
    fun anAvifStoredOtherwiseIsReencoded() {
        // 4:2:0, 10 bits, monochrome (gray or alpha), other matrix coefficients, limited range, an ICC profile.
        for (page in listOf(avif(30, 20, av1Flags = 0x0C), avif(30, 20, av1Flags = 0x40), avif(30, 20, av1Flags = 0x1C), avif(30, 20, matrix = 1), avif(30, 20, full = false), avif(30, 20, icc = true))) {
            assertFalse(PageProbe.avifLossless(page))
            val made = work.compatible(page)!!
            assertEquals("webp", made.ext)
            assertTrue(made.reencoded)
        }
        // Stored lossless all the same at 10 or 12 bits, limited range or with a profile; never 4:2:0 nor another matrix.
        for (page in listOf(avif(30, 20, av1Flags = 0x40), avif(30, 20, av1Flags = 0x60), avif(30, 20, full = false), avif(30, 20, icc = true))) {
            assertTrue(PageProbe.avifLossless(page, anyDepth = true))
        }
        // Gray, whatever its matrix.
        assertTrue(PageProbe.avifLossless(avif(30, 20, av1Flags = 0x1C, matrix = 6), anyDepth = true))
        assertFalse(PageProbe.avifLossless(avif(30, 20, av1Flags = 0x0C), anyDepth = true))
        assertFalse(PageProbe.avifLossless(avif(30, 20, matrix = 1), anyDepth = true))
        // Without its properties.
        assertFalse(PageProbe.avifLossless(iso("avif", 30, 20)))
        assertFalse(PageProbe.avifLossless(avif(30, 20).copyOf(40)))
    }

    @Test
    fun anAvifsSizeComesFromItsLargestIspe() {
        assertArrayEquals(intArrayOf(300, 200), PageProbe.sizeOf(iso("avif", 300, 200)))
        assertEquals(iso("avif", 300, 200).size * 3L + 300L * 200 * PageWork.BYTES_PER_PIXEL, work.memoryFor(iso("avif", 300, 200)))
    }

    @Test
    fun aJpegXlThatCannotBeMadeCompatibleSaysSo() {
        assertThrows(PageWork.Unconverted::class.java) { work.compatible(FakeJxl.CONTAINER + ByteArray(20)) }
    }

    @Test
    fun aGrayLosslessJpegXlInItsOwnProfileKeepsItInTheWebp() {
        val gray = pixels(1)
        val made = work.compatible(jxl.encode(gray.data, 40, 30, 1, 8, "own".toByteArray(), 7))!!
        assertEquals("VP8X", String(made.bytes, 12, 4))
        assertTrue(String(made.bytes, Charsets.ISO_8859_1).contains("ICCP\u0003\u0000\u0000\u0000icc"))
    }

    @Test
    fun aGrayProfileGoesIntoAPngAndBackThroughCompact() {
        val random = Random(7)
        val stored = pixels(1) { random.nextInt() }
        val icc = IccProfiles.gray(460)
        val compacted = work.compact(Png.encode(stored, icc))!!
        assertEquals("jxl", compacted.ext)
        val made = work.compatible(compacted.bytes)!!
        assertEquals("png", made.ext)
        assertArrayEquals(icc, PageProbe.pngIcc(made.bytes))
        assertTrue(stored.same(Png.decode(made.bytes)))
        assertFalse(made.reencoded)
    }

    @Test
    fun withoutLosslessWebpOrForSixteenBitsItIsAPng() {
        images.losslessWebp = false
        val made = work.compatible(jxl.encode(pixels(3).data, 40, 30, 3, 8, null, 7))!!
        assertEquals("png", made.ext)
        assertTrue(pixels(3).same(Png.decode(made.bytes)))
        val deep = Pixels(10, 4, 2, 16, ByteArray(160) { (it * 11).toByte() })
        val made16 = PageWork(jxl, FakeImages()).compatible(jxl.encode(deep.data, 10, 4, 2, 16, null, 7))!!
        assertEquals("png", made16.ext)
        assertTrue(deep.same(Png.decode(made16.bytes)))
    }

    @Test
    fun aLossyJpegXlIsReencodedAsWebpAtQualityNinety() {
        val source = rgba(gray = false, alpha = false)
        val made = work.compatible(jxl.lossy(source))!!
        assertEquals("webp", made.ext)
        assertTrue(made.reencoded)
        assertEquals("VP8 ", String(made.bytes, 12, 4))
        // Its size as in its frame.
        assertEquals(40, ByteBuffer.wrap(made.bytes, 26, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt())
    }

    /** The sides [work] kept of [page] after [make] had it; null where it saw none. */
    private fun sidesAfter(page: ByteArray, make: (ByteArray) -> PageWork.Made?) = runCatching { make(page) }.let { work.sides(page) }

    private fun assertSides(expected: Pixels, found: SpreadSeams.Sides?) {
        val argb = IntArray(expected.width * expected.height) { i ->
            fun sample(c: Int) = expected.data[i * expected.channels + if (expected.channels < 3) 0 else c].toInt() and 0xFF
            (0xFF shl 24) or (sample(0) shl 16) or (sample(1) shl 8) or sample(2)
        }
        val sides = SpreadSeams.sides(argb, expected.width, expected.height)!!
        for ((a, b) in listOf(sides.left to found!!.left, sides.right to found.right)) for ((x, y) in a.bands.zip(b.bands)) assertArrayEquals(x, y, 0f)
    }

    @Test
    fun aPageDecodedToBeMadeAnewGivesItsSides() {
        val color = pixels(3) { it * 7 }
        assertSides(color, sidesAfter(Png.encode(color), work::compact))
        val gray = pixels(1) { it * 3 }
        assertSides(gray, sidesAfter(Png.encode(gray), work::compact))
        // One already JPEG XL, encoded again; a lossy and a lossless one made compatible.
        assertSides(color, sidesAfter(jxl.encode(color.data, 40, 30, 3, 8, null, PageWork.EFFORT_LOSSLESS, 0), work::compact))
        assertSides(color, sidesAfter(jxl.encode(color.data, 40, 30, 3, 8, null, PageWork.EFFORT_LOSSLESS, 0), work::compatible))
        val opaque = rgba(gray = false, alpha = false)
        assertSides(opaque, sidesAfter(jxl.lossy(opaque), work::compatible))
    }

    @Test
    fun aPageNotDecodedOrNotAsItShowsGivesNoSides() {
        val color = pixels(3) { it * 7 }
        assertNull("transcoded from its bytes", sidesAfter(jpeg, work::compact))
        assertNull("the JPEG it holds", sidesAfter(jxl.transcode(jpeg, 7), work::compatible))
        assertNull("in a color profile", sidesAfter(Png.encode(color, "a profile".toByteArray()), work::compact))
        assertNull("not in sRGB", sidesAfter(jxl.encode(color.data, 40, 30, 3, 8, "a profile".toByteArray(), PageWork.EFFORT_LOSSLESS, 0), work::compatible))
        assertNull("seen through", sidesAfter(Png.encode(rgba(gray = false, alpha = true)), work::compact))
        assertNull("left alone", sidesAfter(Png.encode(color), work::compatible))
        // Told once, and only for the page last looked at.
        val page = Png.encode(color)
        work.compact(page)
        assertNull(work.sides(page.copyOf()))
        work.compact(page)
        work.compact(jpeg)
        assertNull(work.sides(page))
    }

    @Test
    fun aPageTheReaderWouldRefuseAsJpegXlIsKept() {
        /** A JPEG whose frame header says [width] x 5000. */
        fun jpeg(width: Int) = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xC0.toByte(), 0, 17, 8, (5000 shr 8).toByte(), 5000.toByte(), (width shr 8).toByte(), width.toByte(), 3) +
            ByteArray(4000)
        assertArrayEquals(intArrayOf(8000, 5000), PageProbe.sizeOf(jpeg(8000)))
        assertNotNull(work.compact(jpeg(8000)))
        assertNull(work.compact(jpeg(8001)))
        assertEquals("not even tried", 1, jxl.transcodes)
    }
}
