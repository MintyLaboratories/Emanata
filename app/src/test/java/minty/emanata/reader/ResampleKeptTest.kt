package minty.emanata.reader

import android.app.Application
import android.graphics.Bitmap
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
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
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch

/**
 * The GPU keeping its output on the GPU ([NativeResampler.resampleKept]) and who gets it:
 * only pages decoded for the screen ([Decoders.forScreen]) through [BitmapUtils.resample]
 * while calibration picked it for their class, sharpened ones left for the view to sharpen
 * where views can (Android 13+); offered once kept pixels proved equal
 * to copied ones, which no page waits for; a failure falls back to the usual path for that page, and stops keeping for
 * the process when keeping itself broke or failures come in a row. The JVM has no hardware
 * bitmaps: [Kernels] hands out a plain one as the kept output.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ResampleKeptTest {

    /**
     * Native code as the JVM can have it: kept jobs [keptBitmap] a plain bitmap (with one
     * stray pixel when [corrupt]), copied ones write nothing; every call counted.
     */
    private class Kernels(var limit: Int = 4096, var beginKept: Boolean = true, var keptBand: Int = PixelKernels.BAND_DONE) : PixelKernels {
        var corrupt = false

        /** Holds up [gpuKeepLimit] until counted down. */
        var gate: CountDownLatch? = null
        var usableAsked = 0
        var keptBegun = 0
        var copiedBegun = 0
        var ended = 0
        val cores = ArrayList<Long>()
        val made = ArrayList<Bitmap>()
        val sizes = HashMap<Long, Pair<Int, Int>>()

        /** Kept outputs at least this wide have one stray pixel. */
        var corruptFrom = Int.MAX_VALUE

        /** [gpuKeepLimit] throws. */
        var throws = false
        private var next = 1L

        fun reset() {
            usableAsked = 0
            keptBegun = 0
            copiedBegun = 0
            ended = 0
            cores.clear()
            made.clear()
        }

        override fun begin(src: Bitmap, dst: Bitmap, linear: Boolean, workers: Int, gpu: Boolean): Long {
            copiedBegun++
            return next++
        }

        override fun axis(job: Long, vertical: Boolean, axis: Resampler.Axis): Boolean = true

        override fun band(job: Long, worker: Int, y0: Int, y1: Int, cores: Long): Boolean = true

        override fun gpuBand(job: Long, y0: Int, y1: Int, cores: Long, stop: PixelKernels.Stop?): Int {
            this.cores += cores
            if (stop?.stop() == true) return PixelKernels.BAND_CANCELED
            return if (job in sizes) keptBand else PixelKernels.BAND_DONE
        }

        override fun end(job: Long) {
            ended++
        }

        override fun beginKept(src: Bitmap, width: Int, height: Int, linear: Boolean): Long {
            keptBegun++
            if (!beginKept) return 0L
            sizes[next] = width to height
            return next++
        }

        override fun keptBitmap(job: Long, opaque: Boolean): Bitmap? {
            val (w, h) = sizes.getValue(job)
            return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888, !opaque).also {
                if (corrupt || w >= corruptFrom) it.setPixel(0, 0, 0xFF102030.toInt())
                made += it
            }
        }

        override fun gpuKeepLimit(): Int {
            gate?.await()
            if (throws) throw UnsatisfiedLinkError("no GPU")
            usableAsked++
            return limit
        }
    }

    private lateinit var k: Kernels

    @Before
    fun setUp() {
        k = Kernels()
        NativeResampler.kernels = k
        NativeResampler.forgetKeep()
        NativeResampler.forgetDrawSharpening()
        NativeResampler.cores = CpuCores(intArrayOf(261, 261, 261, 261, 805, 805, 805, 1024))
        NativeResampler.engine = PixelEngine.GPU
        NativeResampler.screen = mapOf(PageClass.PLAIN to ScreenPick(PixelEngine.GPU, gpuPinned = true, kept = true))
        NativeResampler.gpuPinned = true
        // Found usable, its check done: the tests count from here.
        assertTrue(NativeResampler.keepUsable())
        k.reset()
    }

    @After
    fun tearDown() {
        NativeResampler.kernels = null
        NativeResampler.forgetKeep()
        NativeResampler.cores = null
        NativeResampler.engine = PixelEngine.NATIVE
        NativeResampler.screen = emptyMap()
    }

    private fun page(w: Int = 40, h: Int = 60) = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)

    private fun kept(src: Bitmap = page(), w: Int = 20, h: Int = 30, canceled: () -> Boolean = { false }) =
        NativeResampler.resampleKept(src, Resampler.Window.of(src.width, src.height), w, h, false, Scaling.DEFAULT, canceled, urgent = { true })

    /** Has [NativeResampler] find out afresh whether the GPU can keep its output, counting from zero. */
    private fun anew() {
        NativeResampler.forgetKeep()
        k.reset()
    }

    @Test
    fun aKeptJobHandsOverItsOutputOnTheLargeCoresAndEnds() {
        val out = kept()!!
        assertSame(k.made.single(), out)
        assertEquals(20 to 30, out.width to out.height)
        assertEquals(listOf(NativeResampler.cores!!.big), k.cores)
        assertEquals(1 to 1, k.keptBegun to k.ended)
        // Whether the GPU can keep its output was found once, then remembered.
        kept()
        assertEquals(0, k.usableAsked)
    }

    @Test
    fun keepingIsOfferedOnceKeptPixelsMatchCopiedOnes() {
        anew()
        assertTrue(NativeResampler.keepUsable())
        // Each check case both ways: kept, and copied back on the GPU.
        assertEquals(1, k.usableAsked)
        assertEquals(5 to 5, k.keptBegun to k.copiedBegun)
        assertEquals(10, k.ended)
        assertTrue(k.made.all { it.isRecycled })
        assertTrue(NativeResampler.keepUsable())
        assertEquals(1 to 5, k.usableAsked to k.keptBegun)
    }

    @Test
    fun theCheckCoversOutputsAsWideAsPagesShown() {
        anew()
        assertTrue(NativeResampler.keepUsable())
        assertTrue(k.sizes.values.toString(), k.sizes.values.any { it.first >= 1200 && it.first % 64 != 0 })
        // Stray pixels in the page-wide outputs alone mean nothing is kept.
        anew()
        k.corruptFrom = 1200
        assertFalse(NativeResampler.keepUsable())
        assertEquals(4, k.keptBegun)
    }

    @Test(timeout = 60_000)
    fun noPageWaitsForTheCheck() {
        anew()
        val gate = CountDownLatch(1).also { k.gate = it }
        // Pages go the usual way while the check is held up, which starts once.
        val plan = Plan(20, 30, 0.0, 0.0, 40.0, 60.0)
        try {
            repeat(2) { assertTrue(BitmapUtils.resample(page(), plan, false, Scaling.DEFAULT, onScreen = true).isMutable) }
            assertEquals(0, k.keptBegun)
        } finally {
            gate.countDown()
        }
        NativeResampler.awaitKeepFound()
        assertEquals(1, k.usableAsked)
        assertSame(kept(), k.made.last())
    }

    @Test
    fun aCheckThatThrowsMeansNothingIsKept() {
        anew()
        k.throws = true
        assertNull(kept())
        NativeResampler.awaitKeepFound()
        k.throws = false
        assertNull(kept())
        assertFalse(NativeResampler.keepUsable())
        assertEquals(0, k.keptBegun)
    }

    @Test
    fun keptPixelsThatDifferFromCopiedOnesMeanNothingIsKept() {
        anew()
        k.corrupt = true
        assertFalse(NativeResampler.keepUsable())
        assertEquals(1, k.keptBegun)
        assertNull(kept())
        assertEquals(1, k.keptBegun)
        // A check that cannot run offers nothing either.
        anew()
        k.corrupt = false
        k.keptBand = PixelKernels.BAND_FAILED
        assertFalse(NativeResampler.keepUsable())
    }

    @Test
    fun whereTheGpuCannotKeepItsOutputNothingIsTried() {
        anew()
        k.limit = 0
        assertNull(kept())
        NativeResampler.awaitKeepFound()
        assertNull(kept())
        assertEquals(0, k.keptBegun)
        assertEquals(1, k.usableAsked)
        assertFalse(NativeResampler.keepUsable())
    }

    @Test
    fun anOutputPastTheLargestSideKeptGoesTheUsualWayAlone() {
        anew()
        k.limit = 25
        assertTrue(NativeResampler.keepUsable())
        k.reset()
        assertNull(kept(w = 20, h = 30))
        assertNull(kept(w = 26, h = 20))
        assertEquals(0, k.keptBegun)
        assertTrue(kept(w = 25, h = 25) != null)
        assertTrue(NativeResampler.keepUsable())
    }

    @Test
    fun aFailedKeptJobFallsBackForThatPageAlone() {
        k.keptBand = PixelKernels.BAND_FAILED
        assertNull(kept())
        assertEquals(1 to 1, k.keptBegun to k.ended)
        // The native side still keeps: only this page went the usual way.
        assertEquals(1, k.usableAsked)
        k.keptBand = PixelKernels.BAND_DONE
        assertTrue(kept() != null)
        assertEquals(2, k.keptBegun)
    }

    @Test
    fun keptJobsFailingInARowStopKeepingForTheProcess() {
        k.keptBand = PixelKernels.BAND_FAILED
        repeat(3) { assertNull(kept()) }
        k.keptBand = PixelKernels.BAND_DONE
        assertNull(kept())
        assertEquals(3, k.keptBegun)
        assertFalse(NativeResampler.keepUsable())
    }

    @Test
    fun failuresApartDoNotStopKeeping() {
        repeat(4) {
            k.keptBand = PixelKernels.BAND_FAILED
            repeat(2) { assertNull(kept()) }
            k.keptBand = PixelKernels.BAND_DONE
            assertTrue(kept() != null)
        }
        assertTrue(NativeResampler.keepUsable())
    }

    @Test
    fun aFailureTheNativeSideGaveUpKeepingOnStopsItAtOnce() {
        k.keptBand = PixelKernels.BAND_FAILED
        // A failed bind turns keeping off natively.
        k.limit = 0
        assertNull(kept())
        k.keptBand = PixelKernels.BAND_DONE
        k.limit = 4096
        assertNull(kept())
        assertEquals(1, k.keptBegun)
        assertFalse(NativeResampler.keepUsable())
    }

    @Test
    fun aJobThatCouldNotBeginGoesTheUsualWayAloneUncounted() {
        k.beginKept = false
        repeat(5) { assertNull(kept()) }
        assertEquals(0, k.usableAsked)
        k.beginKept = true
        assertTrue(kept() != null)
        assertEquals(6, k.keptBegun)
    }

    @Test
    fun aCanceledKeptJobThrowsAndKeepingGoesOn() {
        assertThrows(CancellationException::class.java) { kept(canceled = { true }) }
        assertThrows(CancellationException::class.java) {
            var asked = 0
            kept(canceled = { ++asked > 1 })
        }
        assertEquals(1, k.ended)
        assertTrue(kept() != null)
    }

    @Test
    fun onlyPagesForTheScreenPickedByCalibrationStayOnTheGpu() {
        val plan = Plan(20, 30, 0.0, 0.0, 40.0, 60.0)
        val src = page()
        val shown = BitmapUtils.resample(src, plan, false, Scaling.DEFAULT, onScreen = true)
        assertSame(k.made.single(), shown)
        assertEquals(0, BitmapUtils.sharpenedAtDraw(shown))
        // Read by other code: copied back as ever.
        assertNotSame(k.made.single(), BitmapUtils.resample(src, plan, false, Scaling.DEFAULT))
        // Sharpened pages with no kept pick of their own: sharpened after scaling on the CPU.
        BitmapUtils.resample(src, plan, false, Scaling.DEFAULT.copy(sharpen = 50), onScreen = true)
        // Copying back picked, or no pick: the engine of software bitmaps, whatever another class keeps.
        NativeResampler.screen = mapOf(
            PageClass.PLAIN to ScreenPick(PixelEngine.GPU, gpuPinned = true),
            PageClass.SHARPENED to ScreenPick(PixelEngine.GPU, gpuPinned = true, kept = true)
        )
        assertNull(NativeResampler.keeps(PageClass.PLAIN))
        BitmapUtils.resample(src, plan, false, Scaling.DEFAULT, onScreen = true)
        NativeResampler.screen = emptyMap()
        BitmapUtils.resample(src, plan, false, Scaling.DEFAULT, onScreen = true)
        assertEquals(1, k.keptBegun)
        assertEquals(4, k.copiedBegun)
    }

    @Test
    fun sharpenedPagesKeptAreLeftUnsharpenedForTheViewToSharpenAsItDrawsThem() {
        NativeResampler.screen += PageClass.SHARPENED to ScreenPick(PixelEngine.GPU, gpuPinned = false, kept = true)
        val plan = Plan(20, 30, 0.0, 0.0, 40.0, 60.0)
        val shown = BitmapUtils.resample(page(), plan, false, Scaling.DEFAULT.copy(sharpen = 70), onScreen = true)
        assertSame(k.made.single(), shown)
        assertEquals(listOf(0L), k.cores)
        assertEquals(70, BitmapUtils.sharpenedAtDraw(shown))
        assertFalse(BitmapUtils.isSharpened(shown))
        // Not for the screen: sharpened on the CPU, as ever.
        val read = BitmapUtils.resample(page(), plan, false, Scaling.DEFAULT.copy(sharpen = 70))
        assertTrue(BitmapUtils.isSharpened(read))
        assertEquals(0, BitmapUtils.sharpenedAtDraw(read))
        assertEquals(1, k.keptBegun)
    }

    @Test
    fun sharpenedPagesGoTheUsualWayOnceAViewCannotSharpenAsItDraws() {
        NativeResampler.screen += PageClass.SHARPENED to ScreenPick(PixelEngine.GPU, gpuPinned = true, kept = true)
        try {
            NativeResampler.drawSharpeningFailed()
            assertFalse(NativeResampler.sharpensAtDraw)
            assertNull(NativeResampler.keeps(PageClass.SHARPENED))
            val out = BitmapUtils.resample(page(), Plan(20, 30, 0.0, 0.0, 40.0, 60.0), false, Scaling.DEFAULT.copy(sharpen = 50), onScreen = true)
            assertTrue(BitmapUtils.isSharpened(out))
            assertEquals(0, k.keptBegun)
            // Plain pages stay kept.
            val plain = BitmapUtils.resample(page(), Plan(20, 30, 0.0, 0.0, 40.0, 60.0), false, Scaling.DEFAULT, onScreen = true)
            assertSame(k.made.single(), plain)
        } finally {
            NativeResampler.forgetDrawSharpening()
        }
    }

    @Test
    @Config(sdk = [32])
    fun belowAndroid13SharpenedPagesAreNeverKept() {
        NativeResampler.screen += PageClass.SHARPENED to ScreenPick(PixelEngine.GPU, gpuPinned = true, kept = true)
        assertFalse(NativeResampler.sharpensAtDraw)
        assertNull(NativeResampler.keeps(PageClass.SHARPENED))
        val out = BitmapUtils.resample(page(), Plan(20, 30, 0.0, 0.0, 40.0, 60.0), false, Scaling.DEFAULT.copy(sharpen = 50), onScreen = true)
        assertTrue(BitmapUtils.isSharpened(out))
        assertEquals(0, k.keptBegun)
    }

    @Test
    fun keptOutputPickedForPlainPagesOutranksTheEngineOfSoftwareBitmaps() {
        // The CPU resamples software bitmaps; plain pages shown stay on the GPU, its caller placed as picked.
        NativeResampler.engine = PixelEngine.NATIVE
        NativeResampler.screen = mapOf(
            PageClass.PLAIN to ScreenPick(PixelEngine.GPU, gpuPinned = false, kept = true),
            PageClass.SHARPENED to ScreenPick(PixelEngine.NATIVE, gpuPinned = true)
        )
        val plan = Plan(20, 30, 0.0, 0.0, 40.0, 60.0)
        val shown = BitmapUtils.resample(page(), plan, false, Scaling.DEFAULT, onScreen = true)
        assertSame(k.made.single(), shown)
        assertEquals(listOf(0L), k.cores)
        // Its kept job failing: the engine of software bitmaps, the CPU.
        k.keptBand = PixelKernels.BAND_FAILED
        val fell = BitmapUtils.resample(page(), plan, false, Scaling.DEFAULT, onScreen = true)
        assertTrue(fell.isMutable)
        assertEquals(1, k.made.size)
        assertEquals(2, k.keptBegun)
        assertEquals(listOf(0L, 0L), k.cores)
    }

    @Test
    fun aKeptJobThatFailsFallsBackToTheUsualPath() {
        k.keptBand = PixelKernels.BAND_FAILED
        val out = BitmapUtils.resample(page(), Plan(20, 30, 0.0, 0.0, 40.0, 60.0), false, Scaling.DEFAULT, onScreen = true)
        assertTrue(k.made.isEmpty())
        assertEquals(20 to 30, out.width to out.height)
        assertTrue(out.isMutable)
        assertEquals(1, k.copiedBegun)
    }

    @Test
    fun onlyTheFirstPageDecodedForTheScreenStaysOnTheGpu() {
        val target = Target(20, 30, Fit.STRETCH)
        val (first, second) = Decoders.forScreen { Decoders.fit(page(), target) to Decoders.fit(page(), target) }
        assertSame(k.made.single(), first)
        assertNotSame(k.made.single(), second)
        // Outside, nothing stays.
        Decoders.fit(page(), target)
        // A stand-in never does.
        Decoders.forScreen { Decoders.fit(page(), target, standIn = true) }
        assertEquals(1, k.keptBegun)
    }
}
