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
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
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

    @Before
    fun on() {
        PngPages.enabled = true
    }

    @After
    fun off() {
        PngPages.enabled = false
        PngPages.kernel = null
        PlatformPages.pin = null
        PlatformPages.device = null
    }

    private val png = TestImages.png(40, 30)

    private fun candidate(kernel: FakeKernel): FakeKernel = kernel.also { PngPages.kernel = it }

    /** True when the page shown is the candidate's red, not the fixture's translucent gray. */
    private fun red(b: Bitmap) = b.getPixel(3, 4) == RED

    @Test
    fun offUntilTurnedOn() {
        PngPages.enabled = false
        val k = candidate(FakeKernel())
        assertFalse(red(Decoders.decode(png, Target.NATIVE)))
        assertEquals(0, k.opened)
        assertFalse(PngPages.takes(Target.DEFAULT_CAP_PIXELS) { error("nothing is read for it") })
        assertNull(PngPages.decode(png))
    }

    @Test
    fun pagesGoThroughItWhenOn() {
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
        PngPages.enabled = false
        val want = Decoders.decode(png, Target.NATIVE)
        PngPages.enabled = true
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
        assertTrue(PngPages.takes(1200) { intArrayOf(40, 30) })
        assertFalse(PngPages.takes(1199) { intArrayOf(40, 30) })
        assertFalse(PngPages.takes(1200) { null })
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
        PngPages.enabled = false
        val want = Decoders.decode(gamma, Target.NATIVE).colorSpace as ColorSpace.Rgb
        val plain = ColorSpace.get(ColorSpace.Named.SRGB)
        assertEquals("the platform reads the gamma", 2.2, want.transferParameters!!.g, 1e-3)
        PngPages.enabled = true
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
            PngPages.enabled = false
            val want = Decoders.decode(page, Target.NATIVE).colorSpace as ColorSpace.Rgb
            PngPages.enabled = true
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
