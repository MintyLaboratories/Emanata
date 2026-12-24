package minty.emanata.reader

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorSpace
import minty.emanata.compact.AndroidImages
import minty.emanata.compact.PageWork
import minty.emanata.testing.FakeJxl
import minty.emanata.testing.IccProfiles
import minty.emanata.testing.Jp2Streams
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.roundToInt

/** JPEG 2000 pages with an ICC profile shown in sRGB; Android converts, OpenJPEG is stood in for. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class Jp2ColorTest {

    private val realOpenJpeg = Jp2.openJpeg

    /** The color of every pixel OpenJPEG gives. */
    private var sample = 0xFFC83C28.toInt()

    @Before
    fun standIn() {
        Jp2.openJpeg = { bytes, reduce, area, raw ->
            val header = Jp2.header(bytes)!!
            val a = area ?: intArrayOf(0, 0, header.width, header.height)
            val w = Jp2.reduced(a[2], reduce) - Jp2.reduced(a[0], reduce)
            val h = Jp2.reduced(a[3], reduce) - Jp2.reduced(a[1], reduce)
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
                // As the library: not premultiplied where asked, then its samples, the fourth as alpha.
                isPremultiplied = !raw
                setPixels(IntArray(w * h) { sample }, 0, w, 0, 0, w, h)
                setHasAlpha(header.bits.size == 2 || header.bits.size >= 4)
            }
        }
    }

    @After
    fun restore() {
        Jp2.openJpeg = realOpenJpeg
    }

    private fun page(icc: ByteArray?, w: Int = 30, h: Int = 20, bits: List<Int> = listOf(8, 8, 8)) = Jp2Streams.file(Jp2Streams.codestream(w, h, bits), icc)

    private fun colorOf(bitmap: Bitmap): Int = bitmap.getPixel(bitmap.width / 2, bitmap.height / 2)

    /** [color] of Adobe RGB in sRGB, by the platform's color space math. */
    private fun fromAdobe(color: Int): Int {
        val v = ColorSpace.connect(ColorSpace.get(ColorSpace.Named.ADOBE_RGB), ColorSpace.get(ColorSpace.Named.SRGB))
            .transform((color shr 16 and 0xFF) / 255f, (color shr 8 and 0xFF) / 255f, (color and 0xFF) / 255f)
        fun byte(f: Float) = (f.coerceIn(0f, 1f) * 255).roundToInt()
        return (0xFF shl 24) or (byte(v[0]) shl 16) or (byte(v[1]) shl 8) or byte(v[2])
    }

    private fun assertNear(expected: Int, actual: Int, most: Int = 2) {
        val off = (0..24 step 8).maxOf { abs((expected ushr it and 0xFF) - (actual ushr it and 0xFF)) }
        assertTrue("%08x, not %08x".format(actual, expected), off <= most)
    }

    @Test
    fun aProfiledPageIsShownInSrgb() {
        val bytes = page(IccProfiles.adobeRgb())
        val expected = fromAdobe(sample)
        assertTrue("the profile matters here", abs((expected shr 16 and 0xFF) - 0xC8) > 10)
        assertNear(expected, colorOf(Decoders.decode(bytes, Target.NATIVE)))
        // Zoom detail and previews too.
        assertNear(expected, colorOf(Jp2.regions(bytes, 30, 20)!!.read(4, 4, 20, 16, 1)))
        assertNear(expected, colorOf(Decoders.preview(page(IccProfiles.adobeRgb(), 2000, 3000))!!))
        // The profile's own samples where asked for.
        assertEquals(sample, colorOf(Jp2.decode(bytes, Long.MAX_VALUE, asStored = true)))
        val stored = AndroidImages.jp2Pixels(bytes, asStored = true)!!
        assertEquals(listOf(0xC8, 0x3C, 0x28, 0xFF), (0..3).map { stored.data[it].toInt() and 0xFF })
        val shown = AndroidImages.jp2Pixels(bytes, asStored = false)!!
        assertNear(expected, (0xFF shl 24) or (0..2).fold(0) { c, i -> (c shl 8) or (shown.data[i].toInt() and 0xFF) })
    }

    @Test
    fun everyStripOfALargePageIsConvertedWithItsAlpha() {
        // Over 2^19 pixels, so in more than one strip, the last one short.
        val w = 1000
        val h = 1100
        val colors = IntArray(w * h) { i -> ((i / w % 2 * 0x7F + 0x80) shl 24) or (((i / w) % 256) shl 16) or ((i % w % 256) shl 8) or 0x40 }
        val source = Bitmap.createBitmap(colors, w, h, Bitmap.Config.ARGB_8888)
        val read = IntArray(w * h).also { source.getPixels(it, 0, w, 0, 0, w, h) }
        val out = IccProfile.of(IccProfiles.adobeRgb())!!.toSrgb(source)
        assertTrue(source.isRecycled)
        for (y in listOf(0, 523, 524, 525, 1047, 1048, 1099)) for (x in listOf(0, 501, 999)) {
            val from = read[y * w + x]
            val to = out.getPixel(x, y)
            assertEquals(from ushr 24, to ushr 24)
            // Opaque rows alone: premultiplying rounds the others.
            if (from ushr 24 == 0xFF) assertNear(fromAdobe(from), to)
        }
    }

    @Test
    fun cmykPagesAreShownInSrgbThroughTheirProfile() {
        // Inks on white paper, by their lightness and tint; red as much as blue, as [compatiblePagesKeepTheirColorsThroughAndroidsCodecs] says.
        val icc = IccProfiles.tables("CMYK", "Lab ", "A2B0" to IccProfiles.lut(4, wide = false) { p ->
            doubleArrayOf((1 - 0.4 * p[0] - 0.1 * p[1]) * (1 - p[3]), 128 / 255.0 + 0.2 * p[1] * (1 - p[3]), 128 / 255.0)
        })
        val table = IccTable.of(icc)!!
        val four = listOf(8, 8, 8, 8)
        // No black at all, where alpha would be 0 and the other inks lost; half; all.
        for (black in listOf(0, 128, 255)) {
            sample = (black shl 24) or 0xC83C28
            val expected = table.srgbOf(sample)
            assertEquals(0xFF, expected ushr 24)
            val bytes = page(icc, bits = four)
            assertEquals("$black", expected, colorOf(Decoders.decode(bytes, Target.NATIVE)))
            assertEquals("$black", expected, colorOf(Jp2.regions(bytes, 30, 20)!!.read(4, 4, 20, 16, 1)))
            assertNear(expected, colorOf(Decoders.preview(page(icc, 2000, 3000, four))!!))
            for (stored in listOf(true, false)) {
                val pixels = AndroidImages.jp2Pixels(bytes, asStored = stored)!!.data
                assertEquals("$black", expected, (pixels[3].toInt() shl 24) or (0..2).fold(0) { c, i -> (c shl 8) or (pixels[i].toInt() and 0xFF) })
            }
        }
        // With three components the profile is of other samples, and with uneven or signed ones or a palette it is not applied.
        assertNull(Jp2.header(page(icc))!!.table)
        assertTrue(Jp2.header(page(icc))!!.colorsUnknown)
        val stream = Jp2Streams.codestream(30, 20, four)
        assertNotNull(Jp2.header(Jp2Streams.file(stream, icc))!!.table)
        assertNull(Jp2.header(Jp2Streams.file(stream.copyOf().also { it[52] = 2 }, icc))!!.table)
        assertNull(Jp2.header(Jp2Streams.file(stream.copyOf().also { it[42] = 0x87.toByte() }, icc))!!.table)
        assertNull(Jp2.header(Jp2Streams.boxed(stream, listOf(Jp2Streams.colr(2, icc)), palette = true))!!.table)
    }

    @Test
    fun labPagesAreShownInSrgbByProfileOrNumber() {
        // L 78, a 0 and b 0 by the profile; by the standard's own ranges, b is 25.
        sample = 0xFFC88080.toInt()
        val straight = IccProfiles.lut(3, wide = true) { p -> DoubleArray(3) { p[it].toDouble() } }
        val shown = colorOf(Decoders.decode(page(IccProfiles.tables("Lab ", "Lab ", "A2B0" to straight, kind = "abst")), Target.NATIVE))
        assertEquals(1, setOf(shown shr 16 and 0xFF, shown shr 8 and 0xFF, shown and 0xFF).size)
        // L of 78.4 is gray 194 in sRGB.
        assertNear(0xFFC2C2C2.toInt(), shown, most = 1)
        fun numbered(vararg more: Int) = Jp2Streams.boxed(
            Jp2Streams.codestream(30, 20), listOf(Jp2Streams.colr(1, ByteBuffer.allocate(4 + 4 * more.size).putInt(14).apply { more.forEach { putInt(it) } }.array()))
        )
        val d50 = 0x00443530
        val warm = colorOf(Decoders.decode(numbered(), Target.NATIVE))
        assertTrue("yellowish: %08x".format(warm), (warm shr 16 and 0xFF) > (warm and 0xFF) + 30)
        assertEquals(warm, colorOf(Decoders.decode(numbered(100, 0, 170, 128, 200, 96, d50), Target.NATIVE)))
        assertNear(shown, colorOf(Decoders.decode(numbered(100, 0, 255, 128, 255, 128, d50), Target.NATIVE)))
        // Against another white, or cut short: as stored, and known not to be right.
        for (page in listOf(numbered(100, 0, 170, 128, 200, 96, 0x00443635), numbered(100, 0, 170))) {
            assertTrue(Jp2.header(page)!!.colorsUnknown)
            assertEquals(sample, colorOf(Decoders.decode(page, Target.NATIVE)))
            assertThrows(PageWork.Unconverted::class.java) { PageWork(FakeJxl(), AndroidImages).compatible(page) }
        }
        assertFalse(Jp2.header(Jp2Streams.file(Jp2Streams.codestream(30, 20)))!!.colorsUnknown)
    }

    @Test
    fun aColorPageTheLibraryGivesAsGrayIsLeftAsItIs() {
        val cmyk = IccProfiles.tables("CMYK", "Lab ", "A2B0" to IccProfiles.lut(4, wide = false) { doubleArrayOf(1.0 - it[3], 0.5, 0.5) })
        fun named(space: Int, bits: List<Int>) = Jp2Streams.boxed(Jp2Streams.codestream(30, 20, bits), listOf(Jp2Streams.colr(1, byteArrayOf(0, 0, 0, space.toByte()))))
        val work = PageWork(FakeJxl(), AndroidImages)
        // OpenJPEG gives the first component alone where the first three differ in depth.
        for (page in listOf(named(14, listOf(12, 8, 8)), named(14, listOf(8, 8, 12)), page(cmyk, bits = listOf(8, 12, 8, 8)), named(16, listOf(12, 8, 8)))) {
            val header = Jp2.header(page)!!
            assertNull(header.table)
            assertTrue(header.colorsUnknown)
            assertThrows(PageWork.Unconverted::class.java) { work.compatible(page) }
        }
        // Black's depth is its own, and CMYK by number is made RGB before.
        assertNotNull(Jp2.header(page(cmyk, bits = listOf(8, 8, 8, 12)))!!.table)
        assertFalse(Jp2.header(named(12, listOf(8, 12, 8, 8)))!!.colorsUnknown)
    }

    @Test
    fun aGrayProfileKeepsPagesGray() {
        sample = 0xFF808080.toInt()
        val shown = colorOf(Decoders.decode(page(IccProfiles.gray(256), bits = listOf(8)), Target.NATIVE))
        // Linear half gray is sRGB's 188.
        assertNear(0xFFBCBCBC.toInt(), shown)
        assertEquals(1, setOf(shown shr 16 and 0xFF, shown shr 8 and 0xFF, shown and 0xFF).size)
        // For a color image it says nothing.
        assertNull(Jp2.header(page(IccProfiles.gray(256)))!!.profile)
        assertEquals(sample, colorOf(Decoders.decode(page(IccProfiles.gray(256)), Target.NATIVE)))
    }

    @Test
    fun anSrgbProfileChangesNothing() {
        val profile = IccProfile.of(IccProfiles.srgb())!!
        assertTrue(profile.isSrgb)
        assertTrue(IccProfile.of(IccProfiles.srgb(formula = true))!!.isSrgb)
        assertTrue(IccProfile.of(IccProfiles.srgbGray())!!.isSrgb)
        assertFalse(IccProfile.of(IccProfiles.adobeRgb())!!.isSrgb)
        val bitmap = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        assertSame(bitmap, profile.toSrgb(bitmap))
        assertEquals(sample, colorOf(Decoders.decode(page(IccProfiles.srgb()), Target.NATIVE)))
    }

    @Test
    fun damagedHugeAndForeignProfilesLeaveThePageAsItIs() {
        val good = IccProfiles.adobeRgb()
        fun changed(at: Int, vararg bytes: Int) = good.copyOf().also { b -> bytes.forEachIndexed { i, v -> b[at + i] = v.toByte() } }
        val bad = listOf(
            ByteArray(0), good.copyOf(100), good.copyOf(good.size - 40),
            // Its size, signature, tag count, a tag's place and a tag's size wrong.
            changed(0, 0x7F, 0xFF, 0xFF, 0xFF), changed(0, 0xFF, 0xFF, 0xFF, 0xFF), changed(36, 0, 0, 0, 0),
            changed(128, 0x7F, 0xFF, 0xFF, 0xFF), changed(128, 0, 0, 0, 0), changed(136, 0xFF, 0xFF, 0xFF, 0xF0), changed(140, 0x7F, 0xFF, 0xFF, 0xFF),
            // A tag missing; samples of another kind; over the largest size read.
            changed(144, 'x'.code), IccProfiles.table("CMYK"), IccProfiles.table("Lab "), good + ByteArray(IccProfile.MAX_BYTES)
        )
        for ((i, icc) in bad.withIndex()) {
            val bytes = page(icc)
            val header = Jp2.header(bytes)!!
            assertNotNull("$i", header.icc)
            assertNull("$i", header.profile)
            assertEquals("$i", sample, colorOf(Decoders.decode(bytes, Target.NATIVE)))
        }
        // Sound in structure, but with nothing Android can read in it: no crash, colors as they are.
        for (icc in listOf(IccProfiles.table("RGB "), changed(good.size - 12, 0, 0, 0, 0))) {
            assertEquals(1, Decoders.decode(page(icc), Target.NATIVE).let { it.width / 30 })
        }
        assertEquals(sample, colorOf(Decoders.decode(page(IccProfiles.table("RGB ")), Target.NATIVE)))
    }

    @Test
    fun compatiblePagesKeepTheirColorsThroughAndroidsCodecs() {
        val work = PageWork(FakeJxl(), AndroidImages)
        fun text(b: ByteArray) = String(b, Charsets.ISO_8859_1)
        fun compatible(icc: ByteArray?, reversible: Boolean) = work.compatible(Jp2Streams.file(Jp2Streams.codestream(30, 20, reversible = reversible), icc))!!
        fun shown(b: ByteArray) = colorOf(BitmapFactory.decodeByteArray(b, 0, b.size, BitmapFactory.Options().apply { inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB) }))
        val adobe = IccProfiles.adobeRgb()
        // Red as much as blue: the host's bitmaps hold the two swapped in memory, unlike a device's.
        sample = 0xFFC83CC8.toInt()
        // Reversible: the samples, in the profile alone, not the one the encoder writes.
        val lossless = compatible(adobe, reversible = true)
        assertEquals("webp", lossless.ext)
        assertFalse(lossless.reencoded)
        assertEquals(1, text(lossless.bytes).split("ICCP").size - 1)
        assertTrue(text(lossless.bytes).contains(text(adobe)))
        assertNear(fromAdobe(sample), shown(lossless.bytes))
        // Irreversible: made sRGB.
        val lossy = compatible(adobe, reversible = false)
        assertTrue(lossy.reencoded)
        val pixel = AndroidImages.decode(lossy.bytes)!!.data
        assertNear(fromAdobe(sample), (0xFF shl 24) or (0..2).fold(0) { c, i -> (c shl 8) or (pixel[i].toInt() and 0xFF) }, most = 4)
        // A sound profile Android cannot apply: shown as sRGB, but not written so.
        val badIntent = adobe.copyOf().also { it.fill(0x7F, 64, 68) }
        val unappliedSrgb = IccProfiles.srgb().also { it.fill(0x7F, 64, 68) }
        for (icc in listOf(IccProfiles.unapplied(), IccProfiles.table("RGB "), badIntent, unappliedSrgb)) {
            val profile = IccProfile.of(icc)!!
            assertFalse(profile.isSrgb)
            val bitmap = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
            assertNull(profile.converted(bitmap))
            assertFalse(bitmap.isRecycled)
            assertSame(bitmap, profile.toSrgb(bitmap))
            assertEquals(sample, colorOf(Decoders.decode(page(icc), Target.NATIVE)))
            assertTrue(text(compatible(icc, reversible = true).bytes).contains(text(icc)))
            assertThrows(PageWork.Unconverted::class.java) { compatible(icc, reversible = false) }
        }
        // An sRGB one still converts.
        assertEquals("webp", compatible(IccProfiles.srgb(), reversible = false).ext)
    }

    @Test
    fun brokenBoxesDoNotCrash() {
        val stream = Jp2Streams.codestream(30, 20)
        val good = Jp2Streams.file(stream, IccProfiles.adobeRgb())
        val colr = String(good, Charsets.ISO_8859_1).indexOf("colr") - 4
        // A color box too short for its own fields, or said to be longer than any file.
        for (length in 0..11) Jp2.size(good.copyOf().also { it.fill(0, colr, colr + 3); it[colr + 3] = length.toByte() })
        val huge = good.copyOf().also {
            byteArrayOf(0, 0, 0, 1).copyInto(it, colr)
            it.fill(0xFF.toByte(), colr + 9, colr + 16)
            it[colr + 8] = 0x7F
        }
        assertArrayEquals(intArrayOf(30, 20), Jp2.size(huge))
        assertNull(Jp2.header(huge)!!.profile)
        // A box outside the header that runs to the end of the file.
        val open = good.copyOf().also { it.fill(0, 12, 16) }
        assertNull(Jp2.size(open))
        // Two bytes in a box of its own: no method to read past its end.
        val short = Jp2Streams.boxed(stream, listOf(byteArrayOf(0, 0, 0, 10) + "colr".toByteArray() + byteArrayOf(2, 0)))
        assertNull(Jp2.header(short)!!.icc)
    }

    @Test
    fun theColorBoxOpenJpegTakesCounts() {
        val adobe = IccProfiles.adobeRgb()
        val stream = Jp2Streams.codestream(30, 20)
        fun icc(vararg colr: ByteArray, palette: Boolean = false) = Jp2.header(Jp2Streams.boxed(stream, colr.toList(), palette))!!.icc
        val srgb = Jp2Streams.colr(1, byteArrayOf(0, 0, 0, 16))
        assertNull(icc(srgb))
        assertNull(icc(srgb, Jp2Streams.colr(2, adobe)))
        assertArrayEquals(adobe, icc(Jp2Streams.colr(2, adobe), srgb))
        // Any-ICC and vendor boxes (JPX) are passed over for one it reads, the first else standing in.
        assertNull(icc(Jp2Streams.colr(3, adobe), srgb))
        assertArrayEquals(adobe, icc(Jp2Streams.colr(4, ByteArray(20)), Jp2Streams.colr(3, adobe), Jp2Streams.colr(3, ByteArray(9))))
        // The size still reads from a prefix that ends inside the profile.
        val file = Jp2Streams.file(stream, adobe)
        assertArrayEquals(intArrayOf(30, 20), Jp2.size(file.copyOf(200)))
        assertNull(Jp2.header(stream)!!.icc)
        // A palette gives colors to one component: a gray profile is not its own.
        val indexed = Jp2Streams.codestream(30, 20, listOf(8))
        assertNotNull(Jp2.header(Jp2Streams.boxed(indexed, listOf(Jp2Streams.colr(2, IccProfiles.gray(256))), palette = false))!!.profile)
        assertNull(Jp2.header(Jp2Streams.boxed(indexed, listOf(Jp2Streams.colr(2, IccProfiles.gray(256))), palette = true))!!.profile)
        assertNotNull(Jp2.header(Jp2Streams.boxed(indexed, listOf(Jp2Streams.colr(2, adobe)), palette = true))!!.profile)
    }
}
