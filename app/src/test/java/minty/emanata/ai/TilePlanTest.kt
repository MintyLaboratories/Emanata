package minty.emanata.ai

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TilePlanTest {

    @Test
    fun marginCoversTrimAndContext() {
        assertEquals(5, Geometry(2, 0, 5).margin)
        assertEquals(4, Geometry(2, 8, 3).margin)
        assertEquals(5, Geometry(2, 9, 3).margin)
        assertEquals(7, Geometry(1, 7, 0).margin)
        assertEquals(0, Geometry(4, 0, 0).margin)
    }

    @Test
    fun badGeometryIsRefused() {
        assertThrows(IllegalArgumentException::class.java) { Geometry(0, 0, 0) }
        assertThrows(IllegalArgumentException::class.java) { Geometry(2, -1, 0) }
        assertThrows(IllegalArgumentException::class.java) { Geometry(2, 0, -1) }
    }

    @Test
    fun startsCoverTheAxisWithTheLastAtItsEnd() {
        assertArrayEquals(intArrayOf(0), TilePlan.starts(50, 100, align = 1))
        assertArrayEquals(intArrayOf(0), TilePlan.starts(100, 100, align = 1))
        assertArrayEquals(intArrayOf(0, 100), TilePlan.starts(200, 100, align = 1))
        assertArrayEquals(intArrayOf(0, 100, 150), TilePlan.starts(250, 100, align = 1))
        assertArrayEquals(intArrayOf(0, 1), TilePlan.starts(101, 100, align = 1))
    }

    @Test
    fun alignedStartsEndTheLastCoreUpToAPeriodPastTheAxis() {
        assertArrayEquals(intArrayOf(0, 96, 160), TilePlan.starts(250, 96))
        assertArrayEquals(intArrayOf(0, 8), TilePlan.starts(97, 96))
        assertArrayEquals(intArrayOf(0, 96), TilePlan.starts(192, 96))
        assertThrows(IllegalArgumentException::class.java) { TilePlan.starts(250, 100) }
    }

    @Test
    fun everyCoreStartsInsideAndTheyCoverEveryPixel() {
        for (length in 1..400 step 7) for (core in listOf(16, 48, 96, 128)) {
            val starts = TilePlan.starts(length, core)
            val seen = BooleanArray(length)
            for (s in starts) {
                assertTrue(s in 0 until length)
                assertEquals(0, s % TilePlan.ALIGN)
                for (p in s until minOf(length, s + core)) seen[p] = true
            }
            assertTrue("gap at length $length core $core", seen.all { it })
            if (length >= core) assertTrue(starts.last() + core - length in 0 until TilePlan.ALIGN)
        }
    }

    @Test
    fun coresAreWholePeriodsAndEveryInputStartsInStep() {
        val g = Geometry(2, 0, 7)
        assertEquals(176, TilePlan.core(192, g))
        assertEquals(-2, TilePlan.core(12, g))
        for (t in TilePlan.tiles(1000, 700, 192, g)) {
            assertEquals(Math.floorMod(-g.margin, TilePlan.ALIGN), Math.floorMod(t.input.x, TilePlan.ALIGN))
            assertEquals(Math.floorMod(-g.margin, TilePlan.ALIGN), Math.floorMod(t.input.y, TilePlan.ALIGN))
        }
    }

    @Test
    fun tilesAreFixedSizeAndWriteInsideTheOutput() {
        for (g in listOf(Geometry(2, 0, 6), Geometry(2, 14, 5), Geometry(1, 0, 3), Geometry(3, 6, 4))) {
            for ((w, h) in listOf(1 to 1, 37 to 91, 128 to 128, 300 to 200, 1000 to 1500)) {
                val size = 96
                val out = TilePlan.outputSize(size, g)
                val covered = BooleanArray(w * g.scale * (h * g.scale))
                for (t in TilePlan.tiles(w, h, size, g)) {
                    assertEquals(size, t.input.width)
                    assertEquals(size, t.input.height)
                    assertTrue("crop $t past a $out tile output", t.crop.x >= 0 && t.crop.x + t.crop.width <= out)
                    assertTrue(t.crop.y >= 0 && t.crop.y + t.crop.height <= out)
                    assertTrue(t.dx + t.crop.width <= w * g.scale && t.dy + t.crop.height <= h * g.scale)
                    // The kept window maps back to the tile's input at the margin: it saw its whole context.
                    assertEquals((g.margin * g.scale - g.trim), t.crop.x)
                    assertEquals(t.input.x + g.margin, t.dx / g.scale)
                    for (y in 0 until t.crop.height) for (x in 0 until t.crop.width) {
                        covered[(t.dy + y) * w * g.scale + t.dx + x] = true
                    }
                }
                assertTrue("uncovered output for $g at ${w}x$h", covered.all { it })
            }
        }
    }

    @Test
    fun tilesRunInRowsTopToBottom() {
        val tiles = TilePlan.tiles(300, 200, 64, Geometry(2, 0, 8))
        val ys = tiles.map { it.dy }
        assertEquals(ys.sorted(), ys)
        val firstRow = tiles.takeWhile { it.dy == 0 }.map { it.dx }
        assertEquals(firstRow.sorted(), firstRow)
        assertEquals(7 * 5, tiles.size)
    }

    @Test
    fun aTileWithoutRoomForItsCoreIsRefused() {
        val g = Geometry(2, 0, 30)
        assertFalse(TilePlan.fits(64, g))
        assertTrue(TilePlan.fits(76, g))
        assertThrows(IllegalArgumentException::class.java) { TilePlan.tiles(100, 100, 64, g) }
    }

    @Test
    fun aTileWhoseFeatureMapIsPastTheGpuBufferIsRefused() {
        val g = Geometry(2, 0, 5)
        // 64 channels of fp32 at 2x: 256 px tiles take 64 MB, 384 px ones 144 MB.
        val limit = BufferLimit(128L shl 20, 64, 4)
        assertEquals(64L shl 20, limit.mapBytes(256, 2))
        assertTrue(TilePlan.fits(256, g, limit))
        assertFalse(TilePlan.fits(384, g, limit))
        assertTrue("no limit given", TilePlan.fits(384, g))
        assertTrue("fp16 halves it", TilePlan.fits(384, g, limit.copy(elementBytes = 2)))
    }

    @Test
    fun aWholePageTileReadsAMultipleOfThePeriodAndKeepsThePage() {
        // No trim: the input starts at the page's corner and ends up to 7 px past its far edges.
        val t = TilePlan.whole(1203, 1799, Geometry(1, 0, 120))
        assertEquals(Box(0, 0, 1208, 1800), t.input)
        assertEquals(Box(0, 0, 1203, 1799), t.crop)
        assertEquals(0 to 0, t.dx to t.dy)
        assertEquals(Box(0, 0, 1200, 1600), TilePlan.whole(1200, 1600, Geometry(1, 0, 120)).input)
        // A trim of 3: that much edge on each side, then aligned; the output's first 3 px dropped.
        val trimmed = TilePlan.whole(97, 61, Geometry(1, 3, 3))
        assertEquals(Box(-3, -3, 104, 72), trimmed.input)
        assertEquals(Box(0, 0, 97, 61), trimmed.crop)
        assertEquals(Box(1, 1, 194, 122), TilePlan.whole(97, 61, Geometry(2, 3, 3)).crop)
        assertTrue(listOf(t, trimmed).all { it.input.width % TilePlan.ALIGN == 0 && it.input.height % TilePlan.ALIGN == 0 })
    }

    /**
     * One run's input limit for Balanced v3: 2,485 kpx, a whole GPU buffer as large as the
     * tablet's. The app plans to 95 % of the buffer, 2,361 kpx there ([plannedLimit]).
     */
    private val limit = 2_485_000L
    private val plannedLimit = 2_361_000L
    private val balanced = Geometry(1, 0, 120)
    private fun fitsLimit(w: Int, h: Int) = w.toLong() * h <= limit
    private fun piecesOf(w: Int, h: Int, g: Geometry = balanced, fits: (Int, Int) -> Boolean = ::fitsLimit) = TilePlan.pieces(w, h, g, 1000, 1000, fits)

    /**
     * Checks [pieces] of a [w] x [h] page for [g]: every output pixel from exactly one core;
     * every core pixel saw [Geometry.margin] past it or the page's edge, read as [TilePlan.whole]
     * reads it; inputs a multiple of [TilePlan.ALIGN] and on its place in the period; each fits.
     */
    private fun assertCovers(pieces: List<Tile>, w: Int, h: Int, g: Geometry = balanced, fits: (Int, Int) -> Boolean = ::fitsLimit) {
        val s = g.scale
        val hits = IntArray(w * s * h * s)
        val whole = TilePlan.whole(w, h, g).input
        for (t in pieces) {
            assertTrue("$t fits", fits(t.input.width, t.input.height))
            assertTrue("$t aligned", t.input.width % TilePlan.ALIGN == 0 && t.input.height % TilePlan.ALIGN == 0)
            assertEquals("$t on the whole page's x phase", Math.floorMod(whole.x, TilePlan.ALIGN), Math.floorMod(t.input.x, TilePlan.ALIGN))
            assertEquals("$t on the whole page's y phase", Math.floorMod(whole.y, TilePlan.ALIGN), Math.floorMod(t.input.y, TilePlan.ALIGN))
            // The crop maps to the input: output pixel (dx, dy) is input pixel dx / s, offset by the trim.
            assertEquals(t.dx, (t.input.x * s + g.trim + t.crop.x))
            assertEquals(t.dy, (t.input.y * s + g.trim + t.crop.y))
            // The core in page pixels, and the context each side must have seen.
            val x0 = t.dx / s
            val y0 = t.dy / s
            val x1 = x0 + t.crop.width / s
            val y1 = y0 + t.crop.height / s
            assertTrue("$t left", if (x0 == 0) t.input.x == whole.x else t.input.x <= x0 - g.margin)
            assertTrue("$t top", if (y0 == 0) t.input.y == whole.y else t.input.y <= y0 - g.margin)
            assertTrue("$t right", if (x1 == w) t.input.x + t.input.width >= w + (g.trim + s - 1) / s else t.input.x + t.input.width >= x1 + g.margin)
            assertTrue("$t bottom", if (y1 == h) t.input.y + t.input.height >= h + (g.trim + s - 1) / s else t.input.y + t.input.height >= y1 + g.margin)
            for (y in t.dy until t.dy + t.crop.height) for (x in t.dx until t.dx + t.crop.width) hits[y * w * s + x]++
        }
        assertTrue("every output pixel from exactly one piece", hits.all { it == 1 })
    }

    @Test
    fun aPageThatFitsIsOnePieceTheWholePage() {
        for ((w, h) in listOf(1000 to 1500, 1600 to 1550, 1203 to 1799, 5 to 7)) {
            assertEquals(listOf(TilePlan.whole(w, h, balanced)), piecesOf(w, h))
        }
        val trimmed = Geometry(2, 3, 3)
        assertEquals(listOf(TilePlan.whole(97, 61, trimmed)), piecesOf(97, 61, trimmed))
    }

    @Test
    fun piecesAroundTheLimitAreTheFewestThatFit() {
        // Just under: 1600 x 1552 input, 2,483 kpx.
        assertEquals(1, piecesOf(1600, 1550)!!.size)
        // Just over: 1600 x 1560 does not fit; two columns of 920 x 1560 (2,870 kpx in all) before two rows of 1600 x 904 and 896 (2,880).
        val over = piecesOf(1600, 1560)!!
        assertEquals(listOf(Box(0, 0, 920, 1560), Box(680, 0, 920, 1560)), over.map { it.input })
        assertEquals(listOf(Box(0, 0, 800, 1560), Box(120, 0, 800, 1560)), over.map { it.crop })
        assertEquals(listOf(0 to 0, 800 to 0), over.map { it.dx to it.dy })
        // Twice the limit: two pieces would take 2000 x 1320 each, past it; three rows.
        assertEquals(3, piecesOf(2000, 2400)!!.size)
        // A 2000 x 3000 page at the whole buffer: three rows, the middle one 2000 x 1240 (2,480 kpx).
        val page = piecesOf(2000, 3000)!!
        assertEquals(listOf(Box(0, 0, 2000, 1120), Box(0, 880, 2000, 1240), Box(0, 1880, 2000, 1120)), page.map { it.input })
        // At the planned 95 % that middle row does not fit: two columns of two rows, as the tablet runs it.
        val planned = piecesOf(2000, 3000, fits = { w, h -> w.toLong() * h <= plannedLimit })!!
        assertEquals(4, planned.size)
        assertEquals(2, planned.map { it.dx }.distinct().size)
        assertCovers(planned, 2000, 3000, fits = { w, h -> w.toLong() * h <= plannedLimit })
        // Four times: six pieces, two columns of three rows, the fewest input pixels of the six-piece layouts.
        val four = piecesOf(3000, 3300)!!
        assertEquals(6, four.size)
        assertEquals(2, four.map { it.dx }.distinct().size)
        // Very tall and very wide: one column, one row.
        val tall = piecesOf(1000, 12000)!!
        assertEquals(6, tall.size)
        assertTrue(tall.all { it.dx == 0 && it.input.width == 1000 })
        val wide = piecesOf(12000, 1000)!!
        assertEquals(6, wide.size)
        assertTrue(wide.all { it.dy == 0 && it.input.height == 1000 })
        // Rows top to bottom, each left to right.
        assertEquals(four.sortedWith(compareBy({ it.dy }, { it.dx })), four)
    }

    @Test
    fun piecesCoverThePageWithTheMarginAtEveryCut() {
        for ((w, h) in listOf(1600 to 1560, 2000 to 2400, 2000 to 3000, 3000 to 3300, 1000 to 12000, 12000 to 1000, 1203 to 1799, 2497 to 3511)) {
            assertCovers(piecesOf(w, h)!!, w, h)
        }
        // A margin not a multiple of the period, a trim, and scales: on the whole page's phase all the same.
        val small: (Int, Int) -> Boolean = { w, h -> w.toLong() * h <= 4000 }
        for (g in listOf(Geometry(1, 0, 3), Geometry(1, 3, 3), Geometry(1, 5, 11), Geometry(2, 3, 3), Geometry(3, 0, 5))) {
            for ((w, h) in listOf(97 to 61, 130 to 211, 211 to 130, 300 to 40)) assertCovers(piecesOf(w, h, g, small)!!, w, h, g, small)
        }
    }

    @Test
    fun noPiecesWhereNoneFitsOrTheLayoutIsCapped() {
        // Pieces at most 100 px wide: no core is left beside two 120 px margins.
        assertEquals(null, piecesOf(2000, 3000, fits = { w, h -> w <= 100 && w.toLong() * h <= 40_000 }))
        // At most two rows of one column: three would be needed.
        assertEquals(null, TilePlan.pieces(2000, 3000, balanced, 1, 2, ::fitsLimit))
        assertEquals(3, TilePlan.pieces(2000, 3000, balanced, 1, 3, ::fitsLimit)!!.size)
    }
}
