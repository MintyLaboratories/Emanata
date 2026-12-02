package minty.emanata.ai

import android.app.Application
import android.graphics.Bitmap
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.random.Random

/** Gray pages found ([GrayPages.isGray]) and model output collapsed to gray ([GrayPages.toGray]). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GrayPagesTest {

    private fun bitmapOf(px: IntArray, w: Int, h: Int, opaque: Boolean = true) = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
        setPixels(px, 0, w, 0, 0, w, h)
        setHasAlpha(!opaque)
    }

    private fun pixels(b: Bitmap): IntArray = IntArray(b.width * b.height).also { b.getPixels(it, 0, b.width, 0, 0, b.width, b.height) }

    private fun gray(v: Int, a: Int = 0xFF) = (a shl 24) or (v shl 16) or (v shl 8) or v

    /** A [w] x [h] page of random grays, as a screentone scan is. */
    private fun grayPage(w: Int, h: Int): IntArray {
        val r = Random(w * 31 + h)
        return IntArray(w * h) { gray(r.nextInt(256)) }
    }

    @Test
    fun aPageOfEqualChannelsIsGray() {
        assertTrue(GrayPages.isGray(bitmapOf(grayPage(40, 50), 40, 50)))
        assertTrue(GrayPages.isGray(bitmapOf(IntArray(9) { gray(0) }, 3, 3)))
        assertTrue(GrayPages.isGray(bitmapOf(IntArray(9) { gray(255) }, 3, 3)))
    }

    /** [px] with each channel of each pixel moved by a code from [r] in [-noise, noise], kept within 0..255. */
    private fun chromaNoise(px: IntArray, noise: Int, r: Random) = IntArray(px.size) { i ->
        fun c(shift: Int) = (((px[i] shr shift) and 0xFF) + r.nextInt(-noise, noise + 1)).coerceIn(0, 255) shl shift
        (px[i] and 0xFF000000.toInt()) or c(16) or c(8) or c(0)
    }

    /** [px] with red moved by [dr] and blue by [db], kept within 0..255. */
    private fun tinted(px: IntArray, dr: Int, db: Int) = IntArray(px.size) { i ->
        val v = px[i] and 0xFF
        0xFF000000.toInt() or ((v + dr).coerceIn(0, 255) shl 16) or (v shl 8) or (v + db).coerceIn(0, 255)
    }

    /** [px] (a [w]-wide page) with an [aw] x [ah] area at ([x], [y]) set to [color]. */
    private fun withArea(px: IntArray, w: Int, x: Int, y: Int, aw: Int, ah: Int, color: Int) = px.copyOf().also {
        for (j in y until y + ah) for (i in x until x + aw) it[j * w + i] = color
    }

    @Test
    fun singleColoredPixelsAreNoiseButAColoredAreaIsColor() {
        val w = 200
        val h = 150
        val px = grayPage(w, h)
        px[px.size - 1] = 0xFF0000FF.toInt()
        px[w * 70 + 90] = 0xFFFF0000.toInt()
        val page = bitmapOf(px, w, h)
        assertTrue(GrayPages.isGray(page))
        assertEquals(0xFF, GrayPages.spread(page))
        // A small saturated title: 16 x 16, in one block.
        assertFalse(GrayPages.isGray(bitmapOf(withArea(px, w, 70, 70, 16, 16, RED), w, h)))
        // A pastel area, 48 x 48.
        assertFalse(GrayPages.isGray(bitmapOf(withArea(px, w, 10, 10, 48, 48, PASTEL), w, h)))
    }

    @Test
    fun colorAreasThatCancelOverThePageAreColor() {
        val w = 256
        val h = 256
        val blue = 0xFF305AC8.toInt()
        val orange = 0xFFC8963C.toInt()
        val px = withArea(withArea(grayPage(w, h), w, 0, 0, 64, 64, blue), w, 64, 0, 64, 64, orange)
        assertFalse(GrayPages.isGray(bitmapOf(px, w, h)))
    }

    @Test
    fun chromaNoiseOfAScanIsGray() {
        val w = 300
        val h = 200
        // Up to 12 codes per channel, past what a scan of a black-and-white page carries.
        val page = bitmapOf(chromaNoise(grayPage(w, h), 12, Random(7)), w, h)
        assertTrue(GrayPages.spread(page) > 12)
        assertTrue(GrayPages.isGray(page))
    }

    @Test
    fun colorFringesAroundLinesAreGray() {
        val w = 250
        val h = 192
        // White paper with black vertical lines 3 pixels wide, some split by a block's edge; the
        // scanner's red shifted a pixel right, blue a pixel left.
        val line = IntArray(w) { x -> if ((x + 1) % 32 < 3 && x > 0) 10 else 245 }
        val px = IntArray(w * h) { i ->
            val x = i % w
            val r = line[(x - 1).coerceAtLeast(0)]
            val b = line[(x + 1).coerceAtMost(w - 1)]
            0xFF000000.toInt() or (r shl 16) or (line[x] shl 8) or b
        }
        val page = bitmapOf(px, w, h)
        assertEquals(235, GrayPages.spread(page))
        assertTrue(GrayPages.isGray(page))
    }

    @Test
    fun aSteadyTintIsColorButACodeOffIsGray() {
        val w = 160
        val h = 130
        val px = grayPage(w, h).map { gray((it and 0xFF).coerceIn(4, 251)) }.toIntArray()
        // A decoder's gray profile rounds a channel a code off.
        assertTrue(GrayPages.isGray(bitmapOf(tinted(px, 1, 0), w, h)))
        assertTrue(GrayPages.isGray(bitmapOf(tinted(px, 0, -1), w, h)))
        // A faint warm paper tint: red two codes up, blue one down.
        assertFalse(GrayPages.isGray(bitmapOf(tinted(px, 2, -1), w, h)))
        assertFalse(GrayPages.isGray(bitmapOf(tinted(px, 0, 2), w, h)))
        // Sepia under scan noise.
        assertFalse(GrayPages.isGray(bitmapOf(chromaNoise(tinted(px, 4, -4), 8, Random(3)), w, h)))
    }

    @Test
    fun aSliverOfColorAtTheRightAndBottomEdgesIsNotABlock() {
        // 64 + 4 pixels: the last blocks are 4 pixels wide or tall.
        val w = GrayPages.BLOCK * 3 + 4
        val h = GrayPages.BLOCK * 2 + 4
        val px = grayPage(w, h)
        val right = withArea(px, w, w - 4, 0, 4, 40, RED)
        assertTrue(GrayPages.isGray(bitmapOf(right, w, h)))
        val bottom = withArea(px, w, 0, h - 4, 40, 4, RED)
        assertTrue(GrayPages.isGray(bitmapOf(bottom, w, h)))
        // Filling that edge block's part of the page is color.
        assertFalse(GrayPages.isGray(bitmapOf(withArea(px, w, w - 4, 0, 4, GrayPages.BLOCK, RED), w, h)))
    }

    @Test
    fun theFinderJudgesRowsTheSameInAnyChunks() {
        val w = 150
        val h = 170
        val pages = listOf(
            grayPage(w, h), withArea(grayPage(w, h), w, 100, 130, 20, 20, RED), tinted(grayPage(w, h).map { gray((it and 0xFF).coerceIn(4, 251)) }.toIntArray(), 3, 0)
        )
        for (px in pages) {
            val whole = GrayPages.Finder(w).run { add(px, h); gray() }
            for (chunk in intArrayOf(1, 7, 64, 100)) {
                val f = GrayPages.Finder(w)
                var y = 0
                while (y < h) {
                    val n = minOf(chunk, h - y)
                    f.add(px.copyOfRange(y * w, (y + n) * w), n)
                    y += n
                }
                assertEquals("chunks of $chunk", whole, f.gray())
            }
        }
        assertEquals(listOf(true, false, false), pages.map { GrayPages.isGray(bitmapOf(it, w, h)) })
    }

    @Test
    fun spreadIsTheLargestChannelDifference() {
        val px = grayPage(20, 20)
        px[5] = 0xFF102030.toInt()
        px[300] = 0xFF80807A.toInt()
        assertEquals(0x20, GrayPages.spread(bitmapOf(px, 20, 20)))
        assertEquals(0, GrayPages.spread(bitmapOf(grayPage(20, 20), 20, 20)))
        assertEquals(0x20, GrayPages.spreadOf(0xFF102030.toInt()))
        assertEquals(0, GrayPages.spreadOf(gray(77)))
    }

    @Test
    fun spreadStopsAtTheFirstPixelOverItsLimit() {
        val px = grayPage(20, 20)
        px[0] = 0xFF000005.toInt()
        px[399] = 0xFF0000FF.toInt()
        assertEquals("stopped at the first pixel over 0", 5, GrayPages.spread(bitmapOf(px, 20, 20), stopAbove = 0))
        assertEquals(0xFF, GrayPages.spread(bitmapOf(px, 20, 20)))
    }

    @Test
    fun translucentPixelsCountByTheirColorAlone() {
        val px = IntArray(16) { gray(it * 16, a = 0x80) }
        assertTrue(GrayPages.isGray(bitmapOf(px, 4, 4, opaque = false)))
        px[7] = 0x80FF0000.toInt()
        assertFalse(GrayPages.isGray(bitmapOf(px, 4, 4, opaque = false)))
    }

    @Test
    fun lumaKeepsGrayAsItIsAndAlpha() {
        for (v in 0..255) assertEquals(gray(v), GrayPages.luma(gray(v)))
        assertEquals(gray(0x40, a = 0x80), GrayPages.luma(gray(0x40, a = 0x80)))
    }

    @Test
    fun lumaWeighsGreenMostAndBlueLeast() {
        assertEquals(gray(77), GrayPages.luma(0xFFFF0000.toInt()))
        assertEquals(gray(149), GrayPages.luma(0xFF00FF00.toInt()))
        assertEquals(gray(29), GrayPages.luma(0xFF0000FF.toInt()))
        // A faint tint on mid-gray, as a model may add, comes back near the gray.
        assertEquals(gray(131), GrayPages.luma(0xFF8A8080.toInt()))
    }

    @Test
    fun toGrayCollapsesOnlyItsArea() {
        val w = 12
        val h = 10
        val r = Random(7)
        val px = IntArray(w * h) { 0xFF000000.toInt() or r.nextInt(1 shl 24) }
        val b = bitmapOf(px, w, h)
        GrayPages.toGray(b, Box(3, 2, 5, 4))
        val out = pixels(b)
        for (y in 0 until h) for (x in 0 until w) {
            val i = y * w + x
            val inside = x in 3 until 8 && y in 2 until 6
            assertEquals("($x, $y)", if (inside) GrayPages.luma(px[i]) else px[i], out[i])
        }
    }

    @Test
    fun toGrayOfAWholeBitmapMakesItGray() {
        val r = Random(3)
        // Taller than the rows read at a time.
        val px = IntArray(9 * 40) { 0xFF000000.toInt() or r.nextInt(1 shl 24) }
        val b = bitmapOf(px, 9, 40)
        GrayPages.toGray(b)
        assertTrue(GrayPages.isGray(b))
        assertArrayEquals(px.map(GrayPages::luma).toIntArray(), pixels(b))
    }

    private companion object {
        val RED = 0xFFC81E1E.toInt()
        val PASTEL = 0xFFEBD7D7.toInt()
    }
}
