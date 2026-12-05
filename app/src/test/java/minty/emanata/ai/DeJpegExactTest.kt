package minty.emanata.ai

import android.app.Application
import android.graphics.Bitmap
import minty.emanata.ai.DeJpegTest.Companion.art
import minty.emanata.ai.DeJpegTest.Companion.grain
import minty.emanata.ai.DeJpegTest.Companion.ink
import minty.emanata.ai.DeJpegTest.Companion.jpeg
import minty.emanata.ai.DeJpegTest.Companion.pixels
import minty.emanata.reader.Decoders
import minty.emanata.reader.Target
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The fast de-JPEG filter gives the frozen baseline's pixels bit for bit, on pages of every kind it meets. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DeJpegExactTest {

    @Test
    fun colorPagesAtEachQuality() {
        for (quality in intArrayOf(30, 70, 90)) same(art(), quality, gray = false, threads = 2)
    }

    @Test
    fun aTallPageOverManyStripsOnOneAndOnManyThreads() {
        val page = art(97, DeJpeg.STRIP * 3 + 41)
        same(page, 70, gray = false, threads = 1)
        same(page, 70, gray = false, threads = 3)
    }

    @Test
    fun aCropOffTheGridWithOddSides() {
        val bytes = jpeg(art(), 60)
        val page = Decoders.decode(bytes, Target())
        val crop = Bitmap.createBitmap(page, 3, 5, page.width - 10, page.height - 9)
        compare(crop, JpegTables.parse(bytes)!!, gray = false, threads = 2)
    }

    @Test
    fun grainInkAndGrayPages() {
        same(grain(), 70, gray = false, threads = 2)
        same(ink(), 50, gray = false, threads = 2)
        same(ink(), 50, gray = true, threads = 2)
    }

    private fun same(clean: Bitmap, quality: Int, gray: Boolean, threads: Int) {
        val bytes = jpeg(clean, quality)
        compare(Decoders.decode(bytes, Target()), JpegTables.parse(bytes)!!, gray, threads)
    }

    private fun compare(page: Bitmap, tables: JpegTables, gray: Boolean, threads: Int) {
        val expected = DeJpegBaseline.filter(page, tables, gray, 1)
        assertNotNull("the baseline cleans the page", expected)
        val actual = DeJpeg.filter(page, tables, gray, threads)!!
        assertArrayEquals(pixels(expected!!), pixels(actual))
    }
}
