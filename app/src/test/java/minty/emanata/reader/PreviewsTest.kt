package minty.emanata.reader

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PreviewsTest {

    @Test
    fun fullSizeOnceEitherSideReachesTheBox() {
        assertTrue(Previews.isFullSize(256, 384))
        assertTrue(Previews.isFullSize(300, 100))
        assertFalse(Previews.isFullSize(100, 150))
        assertFalse(Previews.isFullSize(255, 255))
    }

    @Test
    fun sizeFitsTheBoxWithoutEnlarging() {
        assertArrayEquals(intArrayOf(171, 256), Previews.sizeOf(2000, 3000))
        assertArrayEquals(intArrayOf(256, 128), Previews.sizeOf(4000, 2000))
        assertArrayEquals(intArrayOf(100, 150), Previews.sizeOf(100, 150))
    }

    @Test
    fun halvingsStopAtTwiceThePreview() {
        // 2000x3000 -> 1000x1500 -> 500x750 -> 250x375 would fall under 2 x 171x256.
        assertEquals(2, Previews.halvings(2000, 3000, 171, 256))
        assertEquals(0, Previews.halvings(600, 900, 171, 256))
        assertEquals(0, Previews.halvings(100, 150, 100, 150))
    }

    @Test
    fun sampleKeepsThePreviewCovered() {
        assertEquals(8, Previews.sampleFor(2000, 3000, 171, 256))
        // 1/8 of 1200x1800 is 150x225, short of 171x256.
        assertEquals(4, Previews.sampleFor(1200, 1800, 171, 256))
        assertEquals(1, Previews.sampleFor(171, 256, 171, 256))
        // The decoder rounds up: 1/2 of 341x511 is 171x256.
        assertEquals(2, Previews.sampleFor(341, 511, 171, 256))
        assertEquals(Previews.MAX_SAMPLE, Previews.sampleFor(40_000, 60_000, 171, 256))
    }

    @Test
    fun makeShrinksWholePageAndLeavesSourceAlone() {
        val page = Bitmap.createBitmap(1200, 1800, Bitmap.Config.ARGB_8888)
        page.eraseColor(Color.rgb(200, 40, 90))
        val preview = Previews.make(page)
        assertEquals(171, preview.width)
        assertEquals(256, preview.height)
        assertFalse(page.isRecycled)
        assertNotSame(page, preview)
        val c = preview.getPixel(80, 120)
        assertTrue(abs(Color.red(c) - 200) <= 2 && abs(Color.green(c) - 40) <= 2 && abs(Color.blue(c) - 90) <= 2)
    }

    @Test
    fun makeAveragesFineDetail() {
        // One-pixel stripes average to mid gray instead of aliasing to black or white.
        val page = Bitmap.createBitmap(1024, 1536, Bitmap.Config.ARGB_8888)
        val row = IntArray(1024) { if (it % 2 == 0) Color.BLACK else Color.WHITE }
        for (y in 0 until 1536) page.setPixels(row, 0, 1024, 0, y, 1024, 1)
        val preview = Previews.make(page)
        val gray = Color.red(preview.getPixel(preview.width / 2, preview.height / 2))
        assertTrue("gray $gray", gray in 110..145)
    }

    @Test
    fun smallPageIsCopiedAsIs() {
        val page = Bitmap.createBitmap(120, 90, Bitmap.Config.ARGB_8888)
        val preview = Previews.make(page)
        assertEquals(120, preview.width)
        assertEquals(90, preview.height)
        assertNotSame(page, preview)
    }

    @Test
    fun aWindowMovesWhatThePreviewShows() {
        // Black left of x = 512, white from it: the preview's edge falls near column 128.
        val page = Bitmap.createBitmap(1024, 1024, Bitmap.Config.ARGB_8888)
        page.eraseColor(Color.WHITE)
        val black = IntArray(512) { Color.BLACK }
        for (y in 0 until 1024) page.setPixels(black, 0, 512, 0, y, 512, 1)
        fun edge(preview: Bitmap) = (0 until preview.width).first { Color.red(preview.getPixel(it, 100)) >= 128 }
        val plain = Previews.make(page, intArrayOf(256, 256))
        assertEquals(256 to 256, plain.width to plain.height)
        val whole = Previews.make(page, intArrayOf(256, 256), Resampler.Window.of(1024, 1024))
        assertEquals(edge(plain), edge(whole))
        // A window starting 4 page pixels in, one preview pixel, shows the edge a column earlier.
        val moved = Previews.make(page, intArrayOf(256, 256), Resampler.Window(4.0, 0.0, 1024.0, 1024.0))
        assertEquals(256 to 256, moved.width to moved.height)
        assertEquals(edge(plain) - 1, edge(moved))
    }

    @Test
    fun aWholeWindowOfAnOddPageMatchesNoWindow() {
        // Halving floors 1361 x 2041 to 680 x 1020: the window scales by that, not by 2.
        val w = 1361
        val h = 2041
        val page = Bitmap.createBitmap(IntArray(w * h) { i -> Color.rgb(i % w * 255 / w, i / w * 255 / h, (i % w + i / w) % 256) }, w, h, Bitmap.Config.ARGB_8888)
        val size = Previews.sizeOf(w, h)
        assertEquals(1, Previews.halvings(w, h, size[0], size[1]))
        fun pixels(b: Bitmap) = IntArray(b.width * b.height).also { b.getPixels(it, 0, b.width, 0, 0, b.width, b.height) }
        assertArrayEquals(pixels(Previews.make(page, size)), pixels(Previews.make(page, size, Resampler.Window.of(w, h))))
    }
}
