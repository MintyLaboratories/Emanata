package minty.emanata.ai

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.random.Random

/** Pixel-art pages: the blocks they were enlarged in found and undone, then xBRZ to the size asked for. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PixelArtTest {
    @Test
    fun theBlocksOfAPageEnlargedAreFoundAtTheirLargest() {
        val art = art(W, H)
        assertEquals(PixelArt.Cells(1), PixelArt.cells(art))
        for (k in 2..12) assertEquals(PixelArt.Cells(k), PixelArt.cells(blown(art, k)))
        // Enlarged unevenly, only squares count.
        assertEquals(PixelArt.Cells(2), PixelArt.cells(blown(art, 4, 6)))
        assertEquals(PixelArt.Cells(1), PixelArt.cells(blown(art, 2, 3)))
    }

    @Test
    fun onePixelOffHidesTheBlocks() {
        val page = blown(art(W, H), 4)
        for ((x, y) in listOf(0 to 0, 5 to 3, page.width - 1 to page.height - 1)) {
            val noisy = page.copy(Bitmap.Config.ARGB_8888, true)
            noisy.setPixel(x, y, noisy.getPixel(x, y) xor 1)
            assertEquals("$x, $y", PixelArt.Cells(1), PixelArt.cells(noisy))
        }
    }

    @Test
    fun aPageCroppedThroughItsBlocksKeepsThem() {
        val page = blown(art(W, H), 5)
        for ((x, y) in listOf(0 to 0, 1 to 0, 3 to 4, 4 to 2, 10 to 5)) {
            val crop = Bitmap.createBitmap(page, x, y, page.width - x - 2, page.height - y - 1)
            assertEquals(PixelArt.Cells(5, x % 5, y % 5), PixelArt.cells(crop))
        }
    }

    @Test
    fun aFewEdgesThatLineUpAreNoGridOfTheirOwn() {
        // Two panels, their edges 40 apart but 7 from the page's: blocks of 40 would round them off.
        val page = page(160, 160) { x, y -> if (x in 7 until 47 && y in 7 until 127) Color.BLACK else Color.WHITE }
        assertEquals(PixelArt.Cells(1), PixelArt.cells(page))
        for ((w, h) in listOf(60 to 90, 1 to 1)) assertEquals(PixelArt.Cells(1), PixelArt.cells(page(w, h) { _, _ -> Color.RED }))
        // Both sides need the changes: stripes and bands that meet in a cross, one short of a grid on one side.
        val n = PixelArt.GRID_CHANGES
        fun crossed(columns: Int, rows: Int) = page((columns + 1) * 6, (rows + 1) * 6) { x, y -> if ((x / 6 + y / 6) % 2 == 0) Color.BLACK else Color.WHITE }
        assertEquals(PixelArt.Cells(6), PixelArt.cells(crossed(n, n)))
        assertEquals(PixelArt.Cells(1), PixelArt.cells(crossed(n - 1, 3 * n)))
        assertEquals(PixelArt.Cells(1), PixelArt.cells(crossed(3 * n, n - 1)))
    }

    @Test
    fun framesAtRoundCoordinatesKeepTheirCorners() {
        // A title card, and a page of six panels in frames 10 thick: every edge on a multiple of 20 or 10 from the page's own.
        val card = page(500, 760) { x, y -> if (x in 60 until 440 && y in 60 until 700) Color.rgb(200, 200, 200) else Color.rgb(60, 60, 60) }
        val panels = page(500, 740) { x, y ->
            val inX = (x - 20) % 240
            val inY = (y - 20) % 240
            when {
                x < 20 || y < 20 || inX >= 220 || inY >= 220 -> Color.WHITE
                inX in 10 until 210 && inY in 10 until 210 -> Color.rgb(250, 220, 90)
                else -> Color.BLACK
            }
        }
        for (page in listOf(card, panels)) {
            assertEquals(PixelArt.Cells(1), PixelArt.cells(page))
            val out = PixelArt.scale(page, 1000, page.height * 2, gray = false, threads = 2)
            val px = pixels(page)
            val made = pixels(out)
            // Only one pixel at each corner of a frame may be blended.
            val changed = made.indices.count { made[it] != px[it / 1000 / 2 * 500 + it % 1000 / 2] }
            assertTrue("$changed pixels", changed <= 6 * 8)
        }
    }

    @Test
    fun aPageComesOutAsXbrzMakesItsArt() {
        val art = art(W, H)
        // To twice or four times the page's size: the factor is that times the blocks', up to 6.
        for ((k, scale) in listOf(1 to 2, 2 to 2, 3 to 2, 1 to 4, 1 to 6, 5 to 1)) {
            val page = blown(art, k)
            val out = PixelArt.scale(page, page.width * scale, page.height * scale, gray = false, threads = 3)
            assertEquals(W * k * scale, out.width)
            assertFalse(out.hasAlpha())
            assertArrayEquals("blocks of $k to ${scale}x", xbrz(art, k * scale), pixels(out))
        }
    }

    @Test
    fun aLongPageScaledInStripsHasNoSeams() {
        // Several strips on several threads; four colors anywhere, so that a rule reads across every strip's edge.
        val random = Random(4)
        val colors = intArrayOf(Color.rgb(240, 200, 40), Color.rgb(200, 30, 60), Color.rgb(20, 40, 160), Color.rgb(230, 240, 250))
        val art = page(W, 1500) { _, _ -> colors[random.nextInt(4)] }
        for ((k, scale) in listOf(1 to 2, 2 to 2)) {
            val page = blown(art, k)
            val out = PixelArt.scale(page, page.width * scale, page.height * scale, gray = false, threads = 4)
            assertArrayEquals("blocks of $k", xbrz(art, k * scale), pixels(out))
        }
    }

    @Test
    fun aCroppedPageComesOutAsThatPartOfTheWhole() {
        // Blocks of 4 and 7 at twice the size: 12x and 18x, reduced to 8x and 14x.
        for (k in listOf(3, 4, 7)) {
            val page = blown(art(W, H), k)
            val whole = PixelArt.scale(page, page.width * 2, page.height * 2, gray = false)
            val crop = Bitmap.createBitmap(page, 2 * k + 1, k + 2, page.width - 4 * k, page.height - 3 * k)
            assertEquals(PixelArt.Cells(k, 1, 2), PixelArt.cells(crop))
            val out = PixelArt.scale(crop, crop.width * 2, crop.height * 2, gray = false, threads = 2)
            // The art's pixels cut through are whole again: only what is wholly cut off is missed at the edges.
            val edge = 6 * k
            val inner = Bitmap.createBitmap(whole, 4 * k + 2 + edge, 2 * k + 4 + edge, out.width - 2 * edge, out.height - 2 * edge)
            assertArrayEquals("blocks of $k", pixels(inner), pixels(Bitmap.createBitmap(out, edge, edge, out.width - 2 * edge, out.height - 2 * edge)))
        }
    }

    @Test
    fun pastTheLargestFactorItRunsTwice() {
        assertEquals(listOf(listOf(2), listOf(2), listOf(6)), listOf(1, 2, 6).map(PixelArt::passes))
        assertEquals(listOf(listOf(6, 2), listOf(6, 2), listOf(6, 3), listOf(6, 6), listOf(6, 6)), listOf(7, 12, 13, 36, 200).map(PixelArt::passes))
        val art = art(W, H)
        for ((k, scale) in listOf(6 to 2, 9 to 2, 3 to 4, 6 to 4)) {
            val page = blown(art, k)
            val (first, second) = PixelArt.passes(k * scale)
            assertEquals(k * scale, first * second)
            val expected = xbrz(Bitmap.createBitmap(xbrz(art, first), W * first, H * first, Bitmap.Config.ARGB_8888), second)
            // In strips of two rows of the art too: no seams.
            for (strip in listOf(1 shl 20, 1)) {
                val out = PixelArt.scale(page, page.width * scale, page.height * scale, gray = false, threads = 3, stripPixels = strip)
                assertArrayEquals("blocks of $k to ${scale}x, strips of $strip", expected, pixels(out))
            }
        }
    }

    @Test
    fun straightEdgesStaySharpHoweverLargeTheBlocks() {
        val dark = Color.rgb(60, 60, 60)
        val light = Color.rgb(200, 200, 200)
        // Vertical edges in the upper half, 1 to 3 of the art's pixels apart; the rest gives the rows their changes.
        fun color(x: Int, y: Int) = if (y >= 8 && y % 2 == 0) light else if (x * 2 / 3 % 2 == 0) dark else light
        val art = page(40, 40, ::color)
        for ((k, scale) in listOf(1 to 2, 4 to 2, 5 to 4, 7 to 2, 8 to 4, 10 to 2, 10 to 4, 12 to 4)) {
            val page = blown(art, k)
            assertEquals(PixelArt.Cells(k), PixelArt.cells(page))
            val out = PixelArt.scale(page, page.width * scale, page.height * scale, gray = false, threads = 2)
            val row = IntArray(out.width).also { out.getPixels(it, 0, out.width, 0, 3 * k * scale, out.width, 1) }
            assertArrayEquals("blocks of $k to ${scale}x", IntArray(out.width) { color(it / (k * scale), 3) }, row)
        }
    }

    @Test
    fun aSizeBetweenTheFactorsIsTheMeanOfTheAreaCovered() {
        val art = art(W, H)
        // As the output cap asks: 1.5 times the page. Then blocks of 4, 12x to 8x, of 7, 18x to 14x, and of 10, 36x to 40x.
        val sizes = listOf(Triple(art, listOf(2), 1.5), Triple(blown(art, 4), listOf(6, 2), 8.0), Triple(blown(art, 7), listOf(6, 3), 14.0), Triple(blown(art, 10), listOf(6, 6), 40.0))
        for ((page, passes, times) in sizes) {
            val whole = passes.fold(art) { a, f -> Bitmap.createBitmap(xbrz(a, f), a.width * f, a.height * f, Bitmap.Config.ARGB_8888) }
            val expected = covered(whole, (W * times).toInt(), (H * times).toInt())
            for (strip in listOf(1 shl 20, 1)) {
                val out = PixelArt.scale(page, (W * times).toInt(), (H * times).toInt(), gray = false, threads = 2, stripPixels = strip)
                assertTrue("$times times, strips of $strip: ${apart(expected, pixels(out))}", apart(expected, pixels(out)) <= 1)
            }
        }
    }

    @Test
    fun aGrayPageStaysGray() {
        // A code off gray in one channel, as a gray profile decodes.
        val page = page(W, H) { x, y -> if ((x / 2 + y / 2) % 2 == 0) Color.rgb(200, 200, 201) else Color.rgb(20, 20, 20) }
        assertEquals(0, GrayPages.spread(PixelArt.scale(page, W * 2, H * 2, gray = true)))
        assertEquals("reduced too", 0, GrayPages.spread(PixelArt.scale(blown(page, 7), W * 14, H * 14, gray = true)))
        assertTrue(GrayPages.spread(PixelArt.scale(page, W * 2, H * 2, gray = false)) > 0)
    }

    @Test
    fun aPageItCannotTakeIsRefusedAndACanceledOneStops() {
        val clear = page(W, H) { x, _ -> if (x == 3) 0x80FF0000.toInt() else Color.WHITE }
        assertEquals(Fallback.TRANSLUCENT, assertThrows(PageRefused::class.java) { PixelArt.scale(clear, W * 2, H * 2, gray = false) }.why)
        val small = Bitmap.createBitmap(W, H, Bitmap.Config.RGB_565)
        assertEquals(Fallback.UNREADABLE, assertThrows(PageRefused::class.java) { PixelArt.scale(small, W * 2, H * 2, gray = false) }.why)
        val asked = AtomicInteger()
        assertThrows(CancellationException::class.java) { PixelArt.scale(art(W, H), W * 2, H * 2, gray = false, threads = 2, canceled = { asked.incrementAndGet() > 1 }) }
    }

    companion object {
        private const val W = 48
        private const val H = 64

        fun page(w: Int, h: Int, color: (Int, Int) -> Int): Bitmap =
            Bitmap.createBitmap(IntArray(w * h) { color(it % w, it / w) }, w, h, Bitmap.Config.ARGB_8888)

        /** Art of four colors: a disc, slanted lines and scattered pixels. */
        fun art(w: Int, h: Int): Bitmap {
            val random = Random(w * h)
            return page(w, h) { x, y ->
                when {
                    random.nextInt(11) == 0 -> Color.rgb(240, 200, 40)
                    (x - w / 2) * (x - w / 2) + (y - h / 2) * (y - h / 2) < w * w / 9 -> Color.rgb(200, 30, 60)
                    (x + 2 * y) % 13 < 2 -> Color.rgb(20, 40, 160)
                    else -> Color.rgb(230, 240, 250)
                }
            }
        }

        /** [art] with each pixel a [kx] x [ky] block. */
        fun blown(art: Bitmap, kx: Int, ky: Int = kx): Bitmap {
            val px = pixels(art)
            return page(art.width * kx, art.height * ky) { x, y -> px[y / ky * art.width + x / kx] }
        }

        fun pixels(b: Bitmap) = IntArray(b.width * b.height).also { b.getPixels(it, 0, b.width, 0, 0, b.width, b.height) }

        fun xbrz(art: Bitmap, factor: Int) =
            IntArray(art.width * art.height * factor * factor).also { Xbrz(factor, art.width, art.height).scale(pixels(art), 0, art.height, it) }

        /** [src] at [w] x [h], each pixel the mean of the area of [src] it covers. */
        private fun covered(src: Bitmap, w: Int, h: Int): IntArray {
            val px = pixels(src)
            val sx = src.width.toDouble() / w
            val sy = src.height.toDouble() / h
            return IntArray(w * h) { at ->
                val x0 = at % w * sx
                val y0 = at / w * sy
                val sum = DoubleArray(3)
                for (y in y0.toInt() until min(src.height, ceil(y0 + sy).toInt())) for (x in x0.toInt() until min(src.width, ceil(x0 + sx).toInt())) {
                    val area = max(0.0, min(x + 1.0, x0 + sx) - max(x.toDouble(), x0)) * max(0.0, min(y + 1.0, y0 + sy) - max(y.toDouble(), y0))
                    for (c in 0..2) sum[c] += area * (px[y * src.width + x] shr 16 - 8 * c and 0xFF)
                }
                sum.fold(0xFF) { argb, v -> argb shl 8 or (v / (sx * sy)).roundToInt() }
            }
        }

        /** The largest difference of a channel between [a] and [b]. */
        fun apart(a: IntArray, b: IntArray): Int {
            assertEquals(a.size, b.size)
            return a.indices.maxOf { i -> (0..24 step 8).maxOf { abs((a[i] ushr it and 0xFF) - (b[i] ushr it and 0xFF)) } }
        }
    }
}
