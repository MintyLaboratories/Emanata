package minty.emanata.reader

import android.app.Application
import android.graphics.Bitmap
import android.graphics.ColorSpace
import minty.emanata.testing.IccProfiles
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.CancellationException

/** [PngPages] and its place in [Decoders], on a stand-in for native code, beside the platform's own decoder. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PngPagesTest {

    /** Native code as the JVM can have it: opens as [head] says, paints red as it decodes, and records what is left open. */
    private class FakeKernel(val head: (Int, Int) -> PngHead = { w, h -> PngHead(7, PngKernel.DONE, w, h) }, val result: Int = PngKernel.DONE) : PngKernel {
        var opened = 0
        var closed = 0
        var read: ByteArray? = null
        var out: Bitmap? = null
        var colors: ByteArray? = null

        override fun open(png: ByteArray, mostPixels: Long): PngHead {
            assertEquals(PixelLimits.WHOLE, mostPixels)
            read = png
            val (w, h) = ImageHeaders.pngSize(png)!!
            return head(w, h).also { if (it.handle != 0L) opened++ }
        }

        override fun decode(handle: Long, png: ByteArray, out: Bitmap, colors: ByteArray?, stop: PixelKernels.Stop): Int {
            assertEquals(7L, handle)
            assertSame(read, png)
            this.out = out
            this.colors = colors
            if (stop.stop()) return PngKernel.CANCELED
            out.eraseColor(RED)
            return result
        }

        override fun close(handle: Long) {
            assertEquals(7L, handle)
            closed++
        }
    }

    @get:Rule
    val temp = TemporaryFolder()

    private val whole = PngPages.whole

    @After
    fun restore() {
        PngPages.whole = whole
        PngPages.use = PngPages.Use.FASTER
        PngPages.kernel = null
        PlatformPages.pin = null
        PlatformPages.device = null
    }

    /** RGBA of 8 bits, a kind the decoder is given. */
    private val png = TestImages.png(40, 30)

    /** Gray with alpha, a kind it is not. */
    private val left = TestImages.pngOf(40, 30, 8, 4, ByteArray(81 * 30))

    /** [block] with every PNG left to the platform. */
    private fun <T> platform(block: () -> T): T {
        PngPages.use = PngPages.Use.NONE
        return try {
            block()
        } finally {
            PngPages.use = PngPages.Use.FASTER
        }
    }

    private fun candidate(kernel: FakeKernel): FakeKernel = kernel.also { PngPages.kernel = it }

    /** True when the page shown is the candidate's red, not the fixture's translucent gray. */
    private fun red(b: Bitmap) = b.getPixel(3, 4) == RED

    @Test
    fun turnedOffItGetsNone() {
        val k = candidate(FakeKernel())
        platform {
            assertFalse(red(Decoders.decode(png, Target.NATIVE)))
            assertFalse(PngPages.takes(png, Target.DEFAULT_CAP_PIXELS))
            assertNull(PngPages.decode(png))
        }
        assertEquals(0, k.opened)
    }

    @Test
    fun withoutNativeCodeThePlatformDecodes() {
        // As on this JVM, which has no library to load.
        assertFalse(PngPages.takes(png, Target.DEFAULT_CAP_PIXELS))
        assertFalse(red(Decoders.decode(png, Target.NATIVE)))
    }

    @Test
    fun aKindItIsSlowerForIsLeftByItsHeader() {
        val k = candidate(FakeKernel())
        val file = temp.newFile().apply { writeBytes(left) }
        assertFalse(red(Decoders.decode(left, Target.NATIVE)))
        assertFalse(red(Decoders.decode(file, Target.NATIVE)))
        assertNull("not even opened", k.read)
        PngPages.use = PngPages.Use.ALL
        assertTrue(red(Decoders.decode(left, Target.NATIVE)))
        assertTrue(red(Decoders.decode(file, Target.NATIVE)))
        assertEquals(2, k.opened)
    }

    @Test
    fun onlyAFileOfAKindTakenIsReadWhole() {
        val k = candidate(FakeKernel())
        val read = ArrayList<File>()
        PngPages.whole = { file -> whole(file).also { read += file } }
        val (streamed, taken) = listOf(left, png).map { page -> temp.newFile().apply { writeBytes(page) } }
        assertFalse(red(Decoders.decode(streamed, Target.NATIVE)))
        assertFalse(red(Decoders.decode(taken, Target(20, 0, capPixels = 600))))
        assertEquals("of a kind left, or sampled", emptyList<File>(), read)
        assertTrue(red(Decoders.decode(taken, Target.NATIVE)))
        assertEquals(listOf(taken), read)
        assertArrayEquals(png, k.read)
    }

    @Test
    fun aFileMemoryIsTooShortForIsStreamed() {
        val k = candidate(FakeKernel())
        val file = temp.newFile().apply { writeBytes(png) }
        val want = platform { Decoders.decode(file, Target.NATIVE) }
        var asked = 0
        PngPages.whole = {
            asked++
            throw OutOfMemoryError()
        }
        assertTrue(want.sameAs(Decoders.decode(file, Target.NATIVE)))
        assertEquals(1, asked)
        assertNull(k.read)
    }

    /** One longer than is read into memory still shows, of either kind. */
    @Test
    fun aFileTooLongToReadWholeIsStreamed() {
        val k = candidate(FakeKernel())
        for (page in listOf(left, png)) {
            val file = temp.newFile().apply { writeBytes(page) }
            RandomAccessFile(file, "rw").use { it.setLength(BitmapUtils.MAX_ENTRY_BYTES + 1) }
            assertEquals(40, Decoders.decode(file, Target.NATIVE).width)
            assertTrue(file.delete())
        }
        assertNull(k.read)
    }

    @Test
    fun aHeaderCutShortIsNotTaken() {
        candidate(FakeKernel())
        assertTrue(PngPages.takes(png.copyOf(26), Target.DEFAULT_CAP_PIXELS))
        for (n in 0 until 26) assertFalse("$n bytes", PngPages.takes(png.copyOf(n), Target.DEFAULT_CAP_PIXELS))
    }

    /**
     * The device's figures the choice of kinds rests on: of 186 pages, those that took over 100% of the platform's time in the first
     * run when shown at their own size, their share in each of four runs and the time lost at the median, in ms. A page
     * is slower when it was in three runs and by 1 ms; a kind is left when that is true of more than one page.
     */
    @Test
    fun theKindsLeftAreThoseThatLostRepeatedly() {
        val gray = 0 to 8
        val grayAlpha = 4 to 8
        val palette = 3 to 8
        class Page(val kind: Pair<Int, Int>, val lost: Double, vararg val shares: Double)
        val pages = listOf(
            Page(palette, 0.2, 1.02, 1.05, 1.04, 1.04), Page(palette, 0.8, 1.11, 1.07, 1.10, 1.11), Page(palette, 1.8, 1.13, 1.08, 1.10, 1.11), Page(palette, 4.7, 1.08, 1.07, 1.07, 1.06),
            Page(0 to 1, 0.2, 1.04, 1.00, 1.03, 1.03), Page(0 to 1, 0.1, 1.03, 0.99, 1.01, 1.00), Page(2 to 8, 0.1, 1.02, 0.99, 1.02, 1.00),
            Page(gray, 0.6, 1.13, 1.14, 1.14, 1.11), Page(gray, 0.2, 1.04, 1.06, 1.04, 1.02), Page(gray, 0.6, 1.16, 1.14, 1.13, 1.10), Page(gray, -0.5, 1.01, 0.89, 0.94, 0.95),
            Page(gray, -0.9, 1.00, 0.86, 0.92, 0.90), Page(gray, -0.4, 1.00, 0.95, 0.95, 0.96), Page(gray, 0.7, 1.05, 1.02, 1.02, 1.05), Page(gray, -0.5, 1.01, 0.97, 0.95, 0.97),
            Page(gray, 1.0, 1.12, 1.06, 1.05, 1.04), Page(gray, -0.1, 1.00, 0.96, 0.99, 1.00), Page(gray, -0.2, 1.05, 1.01, 0.95, 0.96), Page(gray, -0.4, 1.05, 0.96, 0.96, 0.99),
            Page(grayAlpha, 0.6, 1.09, 1.08, 1.07, 1.07), Page(grayAlpha, 1.9, 1.14, 1.14, 1.17, 1.11), Page(grayAlpha, 1.2, 1.09, 1.07, 1.13, 1.05),
            Page(grayAlpha, 2.0, 1.17, 1.15, 1.14, 1.15), Page(grayAlpha, 1.6, 1.07, 1.03, 1.03, 1.06)
        )
        val slower = pages.filter { p -> p.lost >= 1 && p.shares.count { it > 1 } >= 3 }.groupingBy { it.kind }.eachCount()
        assertEquals(mapOf(palette to 2, gray to 1, grayAlpha to 4), slower)
        for ((color, depth) in pages.map { it.kind }.distinct() + listOf(0 to 2, 0 to 4, 0 to 16, 3 to 1, 3 to 2, 3 to 4, 6 to 8)) {
            val head = png.copyOf(26).also { it[24] = depth.toByte(); it[25] = color.toByte() }
            assertEquals("color type $color, $depth bits", (slower[color to depth] ?: 0) <= 1, PngPages.faster(head))
        }
    }

    @Test
    fun pagesGoThroughIt() {
        val k = candidate(FakeKernel())
        val page = Decoders.decode(png, Target.NATIVE)
        assertTrue(red(page))
        assertEquals(1, k.opened)
        assertEquals(1, k.closed)
        assertEquals(20, Decoders.decode(png, Target(20, 0)).width)
    }

    @Test
    fun otherFormatsDoNot() {
        val k = candidate(FakeKernel())
        Decoders.decode(TestImages.bmp(40, 30, 0x123456), Target.NATIVE)
        assertEquals(0, k.opened)
    }

    @Test
    fun aBitmapIsLikeThePlatforms() {
        val want = platform { Decoders.decode(png, Target.NATIVE) }
        candidate(FakeKernel({ w, h -> PngHead(7, PngKernel.DONE, w, h, rows = h + 1, alpha = true) }))
        val got = Decoders.decode(png, Target.NATIVE)
        assertEquals(listOf(want.width, want.height, want.byteCount, want.rowBytes), listOf(got.width, got.height, got.byteCount, got.rowBytes))
        assertEquals(listOf(want.config, want.colorSpace, want.hasAlpha(), want.isPremultiplied, want.density), listOf(got.config, got.colorSpace, got.hasAlpha(), got.isPremultiplied, got.density))
        assertTrue(red(got))
    }

    @Test
    fun itDecodesIntoABitmapWithRoomForTheInflatedRows() {
        val k = candidate(FakeKernel({ w, h -> PngHead(7, PngKernel.DONE, w, h, rows = h + 2) }))
        val page = PngPages.decode(png)!!
        assertEquals(30, page.height)
        assertEquals(40 * 32 * 4, page.allocationByteCount)
        assertFalse(page.hasAlpha())
        assertEquals(page, k.out)
    }

    @Test
    fun whatItRefusesThePlatformDecodes() {
        val refusals = mapOf(
            PngHead(0, PngKernel.DAMAGED) to "damaged", PngHead(0, PngKernel.CHUNK, chunk = "eXIf") to "chunk eXIf",
            PngHead(0, PngKernel.TOO_LARGE) to "size", PngHead(0, PngKernel.NO_MEMORY) to "memory", PngHead(0, PngKernel.DEEP) to "16-bit color"
        )
        for ((head, why) in refusals) {
            val k = candidate(FakeKernel({ _, _ -> head }))
            assertFalse(red(Decoders.decode(png, Target.NATIVE)))
            assertEquals(why, PngPages.refusal.get())
            assertEquals(0, k.closed)
        }
        // Found damaged only as it inflates: the bitmap goes too.
        val k = candidate(FakeKernel(result = PngKernel.DAMAGED))
        assertFalse(red(Decoders.decode(png, Target.NATIVE)))
        assertEquals("damaged", PngPages.refusal.get())
        assertEquals(1, k.closed)
        assertTrue(k.out!!.isRecycled)
        candidate(FakeKernel())
        assertNotNull(PngPages.decode(png))
        assertNull(PngPages.refusal.get())
    }

    @Test
    fun aCutPageStillShowsThePartThatDecodes() {
        candidate(FakeKernel({ _, _ -> PngHead(0, PngKernel.DAMAGED) }))
        val page = Decoders.decode(png.copyOf(png.size - 20), Target.NATIVE)
        assertEquals(40, page.width)
        assertEquals(30, page.height)
    }

    @Test
    fun aPageNoLongerWantedStops() {
        val k = candidate(FakeKernel())
        assertThrows(CancellationException::class.java) { Cancellation.during({ true }) { Decoders.decode(png, Target.NATIVE) } }
        assertEquals(1, k.closed)
        assertTrue(k.out!!.isRecycled)
    }

    @Test
    fun sampledDecodesStayWithThePlatform() {
        val k = candidate(FakeKernel())
        val page = Decoders.decode(png, Target(20, 0, capPixels = 600))
        assertEquals(20, page.width)
        assertEquals(0, k.opened)
        assertTrue(PngPages.takes(png, 1200))
        assertFalse(PngPages.takes(png, 1199))
    }

    @Test
    fun aFileGoesThroughItToo() {
        val k = candidate(FakeKernel())
        val file = temp.newFile().apply { writeBytes(png) }
        assertTrue(red(Decoders.decode(file, Target.NATIVE)))
        assertEquals(1, k.opened)
    }

    @Test
    fun itRunsOnThePlatformPagesCores() {
        val pins = ArrayList<Long>()
        PlatformPages.device = CpuCores(intArrayOf(261, 261, 261, 261, 805, 805, 805, 1024))
        PlatformPages.pin = { mask -> pins += mask; 0xFF }
        candidate(FakeKernel())
        Urgency.during({ true }) { Decoders.decode(png, Target.NATIVE) }
        assertEquals(0xF0L, pins.first())
    }

    /** [png] under a gamma of 2.2 and no sRGB chunk. */
    private val gamma = TestImages.png(40, 30, extra = listOf("gAMA" to byteArrayOf(0, 0, 0xB1.toByte(), 0x8F.toByte())))

    @Test
    fun colorsOfItsOwnComeFromThePlatform() {
        val want = platform { Decoders.decode(gamma, Target.NATIVE) }.colorSpace as ColorSpace.Rgb
        val plain = ColorSpace.get(ColorSpace.Named.SRGB)
        assertEquals("the platform reads the gamma", 2.2, want.transferParameters!!.g, 1e-3)
        candidate(FakeKernel({ w, h -> PngHead(7, PngKernel.DONE, w, h, alpha = true, tagged = true) }))
        val got = Decoders.decode(gamma, Target.NATIVE).colorSpace as ColorSpace.Rgb
        // A color space handed to a bitmap comes back within a float's rounding.
        assertArrayEquals(want.transform, got.transform, 1e-6f)
        assertEquals(want.transferParameters, got.transferParameters)
        candidate(FakeKernel())
        assertEquals(plain, PngPages.decode(png)!!.colorSpace)
    }

    private val profiled = FakeKernel({ w, h -> PngHead(7, PngKernel.DONE, w, h, profiled = true) })

    @Test
    fun aProfiledGrayPageGetsThePlatformsColors() {
        for (profile in listOf(IccProfiles.dotGain(), IccProfiles.gray(563), IccProfiles.srgbGray())) {
            val page = TestImages.pngOf(40, 30, 8, 0, ByteArray(41 * 30), listOf(TestImages.iccp(profile)))
            val want = platform { Decoders.decode(page, Target.NATIVE) }.colorSpace as ColorSpace.Rgb
            val k = candidate(profiled)
            val got = Decoders.decode(page, Target.NATIVE).colorSpace as ColorSpace.Rgb
            assertNull(PngPages.refusal.get())
            assertArrayEquals(PngColors.of(page)!!.pixels, k.colors)
            assertArrayEquals(want.transform, got.transform, 1e-6f)
            assertEquals(want.transferParameters, got.transferParameters)
        }
        candidate(FakeKernel()).let {
            PngPages.decode(png)
            assertNull(it.colors)
        }
    }

    @Test
    fun aProfiledColorPageIsTakenOnlyWhenNotConverted() {
        fun page(profile: ByteArray) = TestImages.pngOf(40, 30, 8, 2, ByteArray(121 * 30), listOf(TestImages.iccp(profile)))
        val k = candidate(profiled)
        assertTrue(red(Decoders.decode(page(IccProfiles.srgb()), Target.NATIVE)))
        assertNull(k.colors)
        assertEquals(1, k.closed)
        k.out = null
        assertFalse(red(Decoders.decode(page(IccProfiles.rgbTable()), Target.NATIVE)))
        assertNull("its pixels are not read for it", k.out)
        assertEquals("profile", PngPages.refusal.get())
        assertEquals(2, k.closed)
    }

    private companion object {
        const val RED = 0xFFFF0000.toInt()
    }
}
