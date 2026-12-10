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

/**
 * The GPU keeping its output on the GPU ([NativeResampler.resampleKept]) and who gets it:
 * only pages decoded for the screen ([Decoders.forScreen]) through [BitmapUtils.resample]
 * while calibration picked it, never with sharpening; any failure falls back to the usual
 * path and stops keeping for the process. The JVM has no hardware bitmaps: [Kernels] hands
 * out a plain one as the kept output.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ResampleKeptTest {

    /** Native code as the JVM can have it: kept jobs [keptBitmap] a plain bitmap, every call counted. */
    private class Kernels(var keepUsable: Boolean = true, var beginKept: Boolean = true, var keptBand: Int = PixelKernels.BAND_DONE) : PixelKernels {
        var usableAsked = 0
        var keptBegun = 0
        var copiedBegun = 0
        var ended = 0
        val cores = ArrayList<Long>()
        val made = ArrayList<Bitmap>()
        private val sizes = HashMap<Long, Pair<Int, Int>>()
        private var next = 1L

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
            return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { made += it }
        }

        override fun gpuKeepUsable(): Boolean {
            usableAsked++
            return keepUsable
        }
    }

    private lateinit var k: Kernels

    @Before
    fun setUp() {
        k = Kernels()
        NativeResampler.kernels = k
        NativeResampler.forgetKeep()
        NativeResampler.cores = CpuCores(intArrayOf(261, 261, 261, 261, 805, 805, 805, 1024))
        NativeResampler.engine = PixelEngine.GPU
        NativeResampler.gpuKeep = true
        NativeResampler.gpuPinned = true
    }

    @After
    fun tearDown() {
        NativeResampler.kernels = null
        NativeResampler.forgetKeep()
        NativeResampler.cores = null
        NativeResampler.engine = PixelEngine.NATIVE
        NativeResampler.gpuKeep = false
    }

    private fun page(w: Int = 40, h: Int = 60) = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)

    private fun kept(src: Bitmap = page(), canceled: () -> Boolean = { false }) =
        NativeResampler.resampleKept(src, Resampler.Window.of(src.width, src.height), 20, 30, false, Scaling.DEFAULT, canceled, urgent = { true })

    @Test
    fun aKeptJobHandsOverItsOutputOnTheLargeCoresAndEnds() {
        val out = kept()!!
        assertSame(k.made.single(), out)
        assertEquals(20 to 30, out.width to out.height)
        assertEquals(listOf(NativeResampler.cores!!.big), k.cores)
        assertEquals(1 to 1, k.keptBegun to k.ended)
        // Asked once whether the GPU can keep its output, then remembered.
        kept()
        assertEquals(1, k.usableAsked)
    }

    @Test
    fun whereTheGpuCannotKeepItsOutputNothingIsTried() {
        k.keepUsable = false
        assertNull(kept())
        assertNull(kept())
        assertEquals(0, k.keptBegun)
        assertEquals(1, k.usableAsked)
        assertFalse(NativeResampler.keepUsable())
    }

    @Test
    fun aFailedKeptJobStopsKeepingForTheProcess() {
        k.keptBand = PixelKernels.BAND_FAILED
        assertNull(kept())
        assertEquals(1 to 1, k.keptBegun to k.ended)
        k.keptBand = PixelKernels.BAND_DONE
        assertNull(kept())
        assertEquals(1, k.keptBegun)
        // A job that could not begin does the same.
        NativeResampler.forgetKeep()
        k.beginKept = false
        assertNull(kept())
        k.beginKept = true
        assertNull(kept())
        assertEquals(2, k.keptBegun)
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
    fun onlyPagesForTheScreenUnsharpenedAndPickedByCalibrationStayOnTheGpu() {
        val plan = Plan(20, 30, 0.0, 0.0, 40.0, 60.0)
        val src = page()
        val shown = BitmapUtils.resample(src, plan, false, Scaling.DEFAULT, onScreen = true)
        assertSame(k.made.single(), shown)
        // Read by other code: copied back as ever.
        assertNotSame(k.made.single(), BitmapUtils.resample(src, plan, false, Scaling.DEFAULT))
        // Sharpened after scaling on the CPU.
        BitmapUtils.resample(src, plan, false, Scaling.DEFAULT.copy(sharpen = 50), onScreen = true)
        // Not picked: the GPU copying back, or the CPU.
        NativeResampler.gpuKeep = false
        BitmapUtils.resample(src, plan, false, Scaling.DEFAULT, onScreen = true)
        NativeResampler.gpuKeep = true
        NativeResampler.engine = PixelEngine.NATIVE
        BitmapUtils.resample(src, plan, false, Scaling.DEFAULT, onScreen = true)
        assertEquals(1, k.keptBegun)
        assertEquals(4, k.copiedBegun)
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
