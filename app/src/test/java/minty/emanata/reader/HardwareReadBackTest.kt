package minty.emanata.reader

import android.app.Application
import android.graphics.Bitmap
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.Collections
import java.util.IdentityHashMap
import kotlin.random.Random

/**
 * Code that reads pixels reads a bitmap kept on the GPU ([BitmapUtils.isHardware]) only
 * through one read-back ([BitmapUtils.readBack]): [BitmapUtils.resample], [BitmapUtils.crop]
 * and [Previews.make] give from it what they give from its pixels. The JVM has no hardware
 * bitmaps: [Gpu] passes blank stand-ins off as hardware ones, read back as the pixels they
 * stand for, so code reading a stand-in directly gets blank pixels.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HardwareReadBackTest {

    private class Gpu : BitmapUtils.GpuBitmaps {
        val pixels: MutableMap<Bitmap, Bitmap> = Collections.synchronizedMap(IdentityHashMap())
        val reads = ArrayList<Bitmap>()

        /** A blank stand-in for [real] kept on the GPU. */
        fun keep(real: Bitmap): Bitmap = Bitmap.createBitmap(real.width, real.height, Bitmap.Config.ARGB_8888).also { pixels[it] = real }

        override fun isHardware(b: Bitmap): Boolean = b in pixels

        override fun readBack(hardware: Bitmap): Bitmap? =
            pixels[hardware]?.copy(Bitmap.Config.ARGB_8888, false)?.also { synchronized(reads) { reads += it } }
    }

    private lateinit var gpu: Gpu
    private lateinit var platform: BitmapUtils.GpuBitmaps

    @Before
    fun setUp() {
        platform = BitmapUtils.gpuBitmaps
        gpu = Gpu()
        BitmapUtils.gpuBitmaps = gpu
    }

    @After
    fun tearDown() {
        BitmapUtils.gpuBitmaps = platform
    }

    private fun noise(w: Int, h: Int, seed: Int): Bitmap {
        val r = Random(seed)
        val pixels = IntArray(w * h) { 0xFF shl 24 or r.nextInt(1 shl 24) }
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { setPixels(pixels, 0, w, 0, 0, w, h) }
    }

    private fun Bitmap.pixels(): IntArray = IntArray(width * height).also { getPixels(it, 0, width, 0, 0, width, height) }

    private fun assertSamePixels(want: Bitmap, got: Bitmap) {
        assertEquals(want.width to want.height, got.width to got.height)
        assertArrayEquals(want.pixels(), got.pixels())
    }

    /** Each read-back made, freed once used. */
    private fun assertReadOnceAndFreed() {
        assertEquals(1, gpu.reads.size)
        assertTrue(gpu.reads.single().isRecycled)
    }

    @Test
    fun resamplingAKeptPageReadsItBackOnce() {
        val real = noise(40, 60, 1)
        val plan = Plan(20, 30, 0.0, 0.0, 40.0, 60.0)
        for (scaling in listOf(Scaling.DEFAULT, Scaling.DEFAULT.copy(sharpen = 50))) {
            gpu.reads.clear()
            assertSamePixels(BitmapUtils.resample(real, plan, false, scaling), BitmapUtils.resample(gpu.keep(real), plan, false, scaling))
            assertReadOnceAndFreed()
        }
    }

    @Test
    fun croppingAKeptPageReadsItBackOnce() {
        val real = noise(40, 60, 2)
        val part = Plan(20, 30, 5.0, 7.0, 20.0, 30.0)
        for (scaling in listOf(Scaling.PLAIN, Scaling.DEFAULT.copy(sharpen = 50))) {
            gpu.reads.clear()
            assertSamePixels(BitmapUtils.crop(real, part, scaling), BitmapUtils.crop(gpu.keep(real), part, scaling))
            assertReadOnceAndFreed()
        }
    }

    @Test
    fun aWholeCropOfAKeptPageIsTheReadBackItself() {
        val real = noise(40, 60, 3)
        val whole = Plan(40, 60, 0.0, 0.0, 40.0, 60.0)
        val out = BitmapUtils.crop(gpu.keep(real), whole)
        assertFalse(out.isRecycled)
        assertSamePixels(real, out)
    }

    @Test
    fun aPreviewOfAKeptPageReadsItBackOnce() {
        val real = noise(1200, 1800, 4)
        val window = Resampler.Window(100.0, 150.0, 800.0, 1200.0)
        for (w in listOf(null, window)) {
            gpu.reads.clear()
            val size = Previews.sizeOf(real.width, real.height)
            assertSamePixels(Previews.make(real, size, w), Previews.make(gpu.keep(real), size, w))
            assertReadOnceAndFreed()
        }
    }
}
