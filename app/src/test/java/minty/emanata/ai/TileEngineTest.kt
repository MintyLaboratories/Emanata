package minty.emanata.ai

import android.app.Application
import android.graphics.Bitmap
import minty.emanata.reader.BitmapUtils
import minty.emanata.reader.Plan
import minty.emanata.reader.Scaling
import minty.emanata.testing.awaitUntil
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import kotlin.random.Random

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TileEngineTest {

    private fun page(w: Int, h: Int, seed: Int = w * 31 + h): Bitmap {
        val r = Random(seed)
        val px = IntArray(w * h) { 0xFF000000.toInt() or r.nextInt(1 shl 24) }
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
            setPixels(px, 0, w, 0, 0, w, h)
            setHasAlpha(false)
        }
    }

    private fun pixels(b: Bitmap): IntArray = IntArray(b.width * b.height).also { b.getPixels(it, 0, b.width, 0, 0, b.width, b.height) }

    private fun session(model: FakeModel, size: Int = 48) = Session(model, ModelProbe.measure(model), size)

    @Test
    fun tiledOutputMatchesTheWholePageRunAtOnce() {
        for (padded in listOf(true, false)) for (scale in listOf(1, 2, 3)) {
            for ((w, h) in listOf(5 to 7, 40 to 40, 97 to 61, 130 to 211)) {
                val model = FakeModel(scale = scale, reach = 3, padded = padded)
                val src = page(w, h)
                val run = TileEngine.run(session(model), src)
                val out = run.bitmap
                assertNotNull("fell back: ${run.fallback}", out)
                assertEquals(w * scale, out!!.width)
                assertEquals(h * scale, out.height)
                assertArrayEquals("padded=$padded x$scale ${w}x$h", FakeModel.reference(src, scale, 3), pixels(out))
                assertEquals(run.stats.planned, run.stats.tiles)
                assertNull(run.fallback)
            }
        }
    }

    @Test
    fun everyTileInputHasTheSameSize() {
        val model = FakeModel()
        val s = session(model, size = 40)
        model.inputs.clear()
        TileEngine.run(s, page(150, 100))
        assertTrue(model.inputs.isNotEmpty())
        assertTrue(model.inputs.all { it.width == 40 && it.height == 40 })
    }

    @Test
    fun anUntiledSessionRunsAPageThatFitsInOneGo() {
        val model = FakeModel(scale = 1, reach = 3)
        val s = Session(model, ModelProbe.measure(model), 48, untiled = { w, h -> w * h <= 136 * 216 })
        val src = page(130, 211)
        // The model on the whole page at once, its input widened to a multiple of 8 by the edge repeated: black past that, as its own padding gives.
        val whole = Bitmap.createBitmap(130, 211, Bitmap.Config.ARGB_8888)
        model.run(src, Box(0, 0, 136, 216), whole, Box(0, 0, 130, 211), 0, 0)
        model.inputs.clear()
        val run = TileEngine.run(s, src)
        assertEquals(listOf(Box(0, 0, 136, 216)), model.inputs)
        assertEquals(1, run.stats.planned)
        assertArrayEquals(pixels(whole), pixels(run.bitmap!!))
    }

    /** [src] through a [FakeModel] like [model] as one run of [TilePlan.whole]'s input: what pieces must join to. */
    private fun wholeRun(src: Bitmap, reach: Int = 3, taps: IntArray = intArrayOf(reach), g: Geometry? = null): IntArray {
        val model = FakeModel(scale = 1, reach = reach, taps = taps)
        val t = TilePlan.whole(src.width, src.height, g ?: ModelProbe.measure(model))
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        model.run(src, t.input, out, t.crop, t.dx, t.dy)
        return pixels(out)
    }

    @Test
    fun anUntiledSessionTilesAPageWhosePiecesWouldTakeMoreThanItsTiles() {
        val model = FakeModel(scale = 1, reach = 3)
        // Pieces of at most 48 x 48 hold more pixels in all than the page's 24 tiles.
        val s = Session(model, Geometry(1, 0, 3), 48, untiled = { w, h -> w * h <= 48 * 48 })
        val src = page(130, 211)
        assertNull(s.pieces(130, 211))
        model.inputs.clear()
        val run = TileEngine.run(s, src)
        assertEquals(24, model.inputs.size)
        assertTrue(model.inputs.all { it.width == 48 && it.height == 48 })
        assertArrayEquals(FakeModel.reference(src, 1, 3), pixels(run.bitmap!!))
    }

    @Test
    fun aPageTooLargeForOneRunRunsInPiecesThatJoinAsTheWholeRun() {
        // Taps at 1 and 8 px: a reach of exactly the 8 px each piece reads past a cut.
        val model = FakeModel(scale = 1, reach = 8, taps = intArrayOf(1, 8))
        val s = Session(model, Geometry(1, 0, 8), 48, untiled = { w, h -> w * h <= 100 * 100 })
        for ((w, h) in listOf(130 to 211, 211 to 130, 197 to 61, 300 to 41)) {
            val src = page(w, h)
            val pieces = s.pieces(w, h)!!
            assertTrue("${w}x$h in pieces", pieces.size > 1)
            model.inputs.clear()
            val run = TileEngine.run(s, src)
            assertEquals(pieces.map { it.input }, model.inputs)
            assertEquals(pieces.size, run.stats.planned)
            assertArrayEquals("${w}x$h", wholeRun(src, 8, intArrayOf(1, 8), s.geometry), pixels(run.bitmap!!))
        }
    }

    @Test
    fun piecesJoinExactlyOnAGradientThroughAnIdentityModel() {
        // Reach 0: each output pixel is its input pixel. The margin is the catalog's 120 px.
        val model = FakeModel(scale = 1, reach = 0)
        val s = Session(model, Geometry(1, 0, 120), 256, untiled = { w, h -> w.toLong() * h <= 300_000 })
        val w = 700
        val h = 900
        val px = IntArray(w * h) { i ->
            val x = i % w
            val y = i / w
            0xFF000000.toInt() or ((x * 255 / (w - 1)) shl 16) or ((y * 255 / (h - 1)) shl 8) or ((x + y) and 0xFF)
        }
        val src = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { setPixels(px, 0, w, 0, 0, w, h); setHasAlpha(false) }
        model.inputs.clear()
        val run = TileEngine.run(s, src)
        assertEquals(4, model.inputs.size)
        assertTrue(model.inputs.all { it.width.toLong() * it.height <= 300_000 })
        assertArrayEquals(px, pixels(run.bitmap!!))
    }

    @Test
    fun piecesRunOneAfterAnotherEachFreedBeforeTheNext() {
        val model = FakeModel(scale = 1, reach = 3)
        val s = Session(model, ModelProbe.measure(model), 48, untiled = { w, h -> w * h <= 100 * 100 })
        val n = s.pieces(130, 211)!!.size
        assertTrue(n > 1)
        model.trims.set(0)
        TileEngine.run(s, page(130, 211))
        // Before each piece after the first, and once after the page.
        assertEquals(n, model.trims.get())
        assertEquals(1, model.mostInside)
    }

    /** [inner], noting each output bitmap it is given to write into. */
    private class Recording(val inner: FakeModel) : TileModel by inner {
        val outs = ArrayList<Bitmap>()

        override fun run(src: Bitmap, input: Box, dst: Bitmap?, crop: Box?, dx: Int, dy: Int): Dims? {
            if (dst != null && outs.none { it === dst }) outs += dst
            return inner.run(src, input, dst, crop, dx, dy)
        }
    }

    @Test
    fun aPieceCanceledFailedOrOutOfMemoryFreesThePageAndFallsBack() {
        fun session(model: TileModel) = Session(model, Geometry(1, 0, 3), 48, untiled = { w, h -> w * h <= 100 * 100 })
        val src = page(130, 211)
        // Canceled before the third piece.
        val canceled = Recording(FakeModel(scale = 1, reach = 3))
        assertThrows(CancellationException::class.java) { TileEngine.run(session(canceled), src, canceled = { canceled.inner.runs.get() >= 2 }) }
        assertEquals(2, canceled.inner.runs.get())
        assertTrue(canceled.outs.single().isRecycled)
        assertTrue(canceled.inner.trims.get() >= 1)
        // The second piece fails (an allocation past the GPU's memory): the page falls back.
        val failed = Recording(FakeModel(scale = 1, reach = 3, failAt = 1))
        val run = TileEngine.run(session(failed), src)
        assertNull(run.bitmap)
        assertEquals(Fallback.FAILED, run.fallback)
        assertTrue(failed.outs.single().isRecycled)
        // Out of memory in the second piece: thrown on, nothing kept.
        val oom = Recording(FakeModel(scale = 1, reach = 3, onRun = { if (it == 1) throw OutOfMemoryError("test") }))
        assertThrows(OutOfMemoryError::class.java) { TileEngine.run(session(oom), src) }
        assertTrue(oom.outs.single().isRecycled)
        assertTrue(oom.inner.trims.get() >= 1)
    }

    @Test
    fun aRunPastTheGpusLargestBufferRunsInSmallerPiecesFromThenOn() {
        val model = FakeModel(scale = 1, reach = 3, bufferAbove = 100, onRun = ::bounded)
        val s = Session(model, ModelProbe.measure(model), 48, untiled = { _, _ -> true })
        val src = page(130, 211)
        model.inputs.clear()
        val run = TileEngine.run(s, src)
        // The whole page first, then pieces until they are narrow enough; the tile size is kept.
        assertEquals(Box(0, 0, 136, 216), model.inputs.first())
        val last = s.pieces(130, 211)!!
        assertTrue(last.size > 1)
        assertTrue(last.all { it.input.width <= 100 })
        assertEquals(last.map { it.input }, model.inputs.takeLast(last.size))
        assertEquals(48, s.ceiling)
        assertArrayEquals(wholeRun(src), pixels(run.bitmap!!))
        // Pages that large run in pieces at once; smaller ones still in one go.
        assertFalse(s.whole(130, 211))
        assertTrue(s.whole(90, 90))
    }

    @Test
    fun piecesPastTheGpusLargestBufferGiveWayToTiles() {
        // 32 px tiles fit the buffer; pieces that narrow hold more pixels in all than the page's 54 tiles.
        val model = FakeModel(scale = 1, reach = 3, bufferAbove = 32, onRun = ::bounded)
        val s = Session(model, Geometry(1, 0, 3), 32, untiled = { _, _ -> true })
        val src = page(130, 211)
        model.inputs.clear()
        val run = TileEngine.run(s, src)
        assertNull(s.pieces(130, 211))
        assertTrue(model.inputs.size > 54)
        assertTrue(model.inputs.takeLast(54).all { it.width == 32 && it.height == 32 })
        assertArrayEquals(FakeModel.reference(src, 1, 3), pixels(run.bitmap!!))
    }

    @Test
    fun piecesHoldingAsManyPixelsAsTheTilesGiveWayToThem() {
        // 80 x 80 in 48 px tiles (core 40): 4 tiles of 2,304 px. Pieces of at most 48 x 48: 4 of the same 2,304.
        val s = Session(FakeModel(scale = 1, reach = 3), Geometry(1, 0, 3), 48, untiled = { w, h -> w * h <= 48 * 48 })
        assertNull(s.pieces(80, 80))
    }

    @Test
    fun aPiecePastTheGpusLargestBufferBarsInputsAsLargeAsTheLargestPiece() {
        // The first run (the first of four pieces: 80 x 120, 72 x 120, 80 x 112, 72 x 112) passes the buffer.
        val model = FakeModel(scale = 1, reach = 3, onRun = { if (it == 0) throw BufferTooLarge(1, 0) })
        val s = Session(model, Geometry(1, 0, 3), 48, untiled = { w, h -> w * h <= 100 * 100 })
        assertEquals(listOf(Box(0, 0, 80, 120), Box(64, 0, 72, 120), Box(0, 104, 80, 112), Box(64, 104, 72, 112)), s.pieces(130, 211)!!.map { it.input })
        val src = page(130, 211)
        model.inputs.clear()
        val run = TileEngine.run(s, src)
        // Then inputs under 80 x 120 px: five rows of the page's width, the largest 136 x 64 (the failed run is not noted).
        assertEquals(5, model.inputs.size)
        assertTrue(model.inputs.all { it.width == 136 })
        assertNotNull(run.bitmap)
    }

    @Test
    fun aPageInPiecesCountsTheirOverlapsAsItsWork() {
        val model = FakeModel(scale = 1, reach = 3)
        val s = Session(model, ModelProbe.measure(model), 48, untiled = { w, h -> w * h <= 100 * 100 })
        val pieces = s.pieces(130, 211)!!
        val inputs = pieces.sumOf { it.input.width.toLong() * it.input.height }
        assertTrue(inputs > 130L * 211)
        assertEquals(inputs, s.workPixels(130L * 211, 130, 211))
        // A page run whole, or in tiles, counts its own pixels.
        assertEquals(90L * 90, s.workPixels(90L * 90, 90, 90))
        assertEquals(130L * 211, session(model).workPixels(130L * 211, 130, 211))
        // An input four times the page's pixels (after a 2x model), shaped as the page: 260 x 422.
        assertEquals(s.pieces(260, 422)!!.sumOf { it.input.width.toLong() * it.input.height }, s.workPixels(4L * 130 * 211, 130, 211))
    }

    @Test
    fun anUntiledModelWithATrimReadsJustThatMuchPastThePage() {
        val model = FakeModel(scale = 1, reach = 3, padded = false)
        val s = Session(model, ModelProbe.measure(model), 48, untiled = { _, _ -> true })
        val src = page(97, 61)
        model.inputs.clear()
        val run = TileEngine.run(s, src)
        assertEquals(listOf(Box(-3, -3, 104, 72)), model.inputs)
        assertArrayEquals(FakeModel.reference(src, 1, 3), pixels(run.bitmap!!))
    }

    @Test
    fun anUpscalerNeverRunsUntiled() {
        val model = FakeModel(scale = 2, reach = 3)
        val s = Session(model, ModelProbe.measure(model), 48, untiled = { _, _ -> true })
        model.inputs.clear()
        TileEngine.run(s, page(130, 211))
        assertTrue(model.inputs.all { it.width == 48 })
    }

    @Test
    fun pagesShareGpuBuffersWhereMemoryNeedsIt() {
        val g = Geometry(1, 0, 3)
        val s = Session(FakeModel(scale = 1, reach = 3), g, 48, tight = setOf(48))
        assertTrue("tiles near the budget", s.shares(1000, 1500, 48))
        assertFalse(s.shares(1000, 1500, 32))
        val roomy = Session(FakeModel(scale = 1, reach = 3), g, 48)
        assertFalse(roomy.shares(1000, 1500, 48))
        assertFalse(roomy.shares(4096, 4095, 48))
        assertTrue("16 MP", roomy.shares(4096, 4096, 48))
        assertTrue(roomy.shares(4000, 5750, 48))
        // An output larger than its page counts too, and a shrunk one as it is made.
        val twice = Session(FakeModel(scale = 2, reach = 3), Geometry(2, 0, 3), 48)
        assertFalse(twice.shares(2000, 3000, 48))
        assertTrue("8 MP to 32 MP", twice.shares(2048, 4096, 48))
        val four = Session(FakeModel(scale = 4, reach = 3), Geometry(4, 0, 3), 48)
        assertFalse(four.shares(1000, 1500, 48))
        assertTrue(four.shares(1448, 2048, 48, shrinkTo = intArrayOf(4096, 8192)))
        assertFalse(four.shares(1448, 2048, 48, shrinkTo = intArrayOf(1448, 2048)))
        // Pieces: near the memory one run may take, or well within it.
        val untiled = Session(FakeModel(scale = 1, reach = 3), g, 48, untiled = { w, h -> w * h <= 100 * 100 }, crowded = { it * 1.6 > 100 * 100 })
        fun pieces(w: Int, h: Int) = untiled.pieces(w, h).also { assertNotNull(it) }
        assertTrue(untiled.shares(130, 211, 48, pieces(130, 211)))
        assertTrue(untiled.shares(82, 82, 48, pieces(82, 82)))
        assertFalse(untiled.shares(66, 66, 48, pieces(66, 66)))
    }

    @Test
    fun onlyMemoryDecidesWhetherPiecesShareGpuBuffersNotTheLargestBuffer() {
        // The untiled model as measured on the reference tablet: 295 working bytes and 54 of the largest buffer a pixel, 824 MB, 128 MiB buffers.
        val budget = 824L shl 20
        val s = Session(
            FakeModel(scale = 1, reach = 70, taps = intArrayOf(70)), Geometry(1, 0, 120), 512,
            untiled = Sessions.wholeFits(295, 54, budget, 128L shl 20), crowded = { TileSizing.tight(it * 295, budget) }
        )
        fun shares(w: Int, h: Int, count: Int): Boolean {
            val p = s.pieces(w, h)!!
            assertEquals("$w x $h", count, p.size)
            return s.shares(w, h, 512, p)
        }
        // The pool may hold 677, 681 and 818 MB for these, though 1.6 times their largest buffers would pass one buffer.
        assertFalse(shares(1000, 1500, 1))
        assertFalse(shares(1350, 2000, 2))
        assertFalse(shares(2000, 3000, 4))
        // One piece of 2.3 MP: 648 MB used at once, up to 1,037 in the pool.
        assertTrue(shares(1350, 1700, 1))
    }

    @Test
    fun aPagesTilesTakeBuffersAsItsSessionOrTheBenchSaysAndTheModelIsPutBack() {
        fun runs(tight: Set<Int>): List<Boolean> {
            val model = FakeModel(scale = 1, reach = 3)
            assertNotNull(TileEngine.run(Session(model, Geometry(1, 0, 3), 48, tight = tight), page(97, 61)).bitmap)
            assertFalse("put back after the page", model.sharing)
            return model.shared.distinct()
        }
        assertEquals(listOf(true), runs(setOf(48)))
        assertEquals(listOf(false), runs(emptySet()))
        try {
            TileEngine.sharing = false
            assertEquals(listOf(false), runs(setOf(48)))
            TileEngine.sharing = true
            assertEquals(listOf(true), runs(emptySet()))
        } finally {
            TileEngine.sharing = null
        }
        val failing = FakeModel(scale = 1, reach = 3, failAt = 1)
        assertEquals(Fallback.FAILED, TileEngine.run(Session(failing, Geometry(1, 0, 3), 48, tight = setOf(48)), page(97, 61)).fallback)
        assertFalse(failing.sharing)
    }

    /** [inner], compiled for one tile size, as LiteRT compiles a model for one input shape. */
    private class OneSize(val inner: FakeModel, override val fixedSize: Int) : TileModel by inner

    @Test
    fun aModelOfOneTileSizeRunsOnlyAtThatSize() {
        val inner = FakeModel(scale = 1, reach = 3)
        val model = OneSize(inner, 48)
        val g = ModelProbe.measure(inner)
        assertThrows(IllegalArgumentException::class.java) { Session(model, g, 64) }
        val s = Session(model, g, 48, pick = { _, _ -> 32 })
        assertEquals("a page's pick does not shrink it", 48, s.sizeFor(300, 400))
        inner.inputs.clear()
        val src = page(97, 61)
        val out = TileEngine.run(s, src).bitmap
        assertNotNull(out)
        assertArrayEquals(FakeModel.reference(src, 1, 3), pixels(out!!))
        assertTrue(inner.inputs.isNotEmpty())
        assertTrue(inner.inputs.all { it.width == 48 && it.height == 48 })
    }

    @Test
    fun cancelingStopsBetweenTiles() {
        val model = FakeModel()
        val s = session(model)
        val before = model.runs.get()
        val trims = model.trims.get()
        var done = 0
        assertThrows(CancellationException::class.java) {
            TileEngine.run(s, page(200, 200), canceled = { done >= 3 }, onTile = { d, _, _ -> done = d })
        }
        assertEquals(3, model.runs.get() - before)
        assertEquals(trims + 1, model.trims.get())
    }

    @Test
    fun aCanceledRunTellsTheTilesItRanAndTheirTimeAlone() {
        var now = 0L
        val model = FakeModel(onRun = { now += 100 })
        val s = session(model)
        val tiles = TilePlan.tiles(200, 200, s.size, s.geometry).size
        val cuts = ArrayList<RunStats>()
        fun runTo(canceled: () -> Boolean, hold: () -> Boolean = { false }, onTile: (Int, Int, Long) -> Unit) = assertThrows(CancellationException::class.java) {
            TileEngine.run(s, page(200, 200), canceled = canceled, clock = { now }, hold = hold, onTile = onTile, onCut = { cuts += it })
        }
        var done = 0
        runTo({ done >= 5 }) { d, _, _ -> done = d }
        assertEquals(5, cuts.single().tiles)
        assertEquals(500L, cuts.single().totalMs)
        assertEquals("the whole page at that pace", tiles * 100L, cuts.single().fullMs)
        // Canceled while held for the reader, 9 s in: the wait is no part of the page's pace.
        cuts.clear()
        done = 0
        var held = 0
        runTo({ held >= 3 }, { (done >= 5).also { if (it) { held++; now += 3_000 } } }) { d, _, _ -> done = d }
        assertEquals(tiles * 100L, cuts.single().fullMs)
        // Canceled before its first tile: nothing to tell.
        cuts.clear()
        runTo({ true }) { _, _, _ -> }
        assertTrue(cuts.isEmpty())
    }

    @Test
    fun aPageOverItsTimeFallsBack() {
        val model = FakeModel()
        val s = session(model)
        var now = 0L
        val tiles = TilePlan.tiles(200, 200, s.size, s.geometry).size
        assertTrue(tiles > 10)
        // 100 ms a tile: the pace after four tiles predicts a miss of 800 ms, so no fifth runs.
        val run = TileEngine.run(
            s, page(200, 200), PageLimits(timeoutMs = 800), clock = { now }, onTile = { _, _, _ -> now += 100 }
        )
        assertNull(run.bitmap)
        assertEquals(Fallback.TIMEOUT, run.fallback)
        assertEquals(4, run.stats.tiles)
        assertEquals(tiles, run.stats.planned)
    }

    @Test
    fun aStoppedRunsFullTimeCountsItsFirstTileOnce() {
        // 50 ms outside tiles, a 2 s warm-up tile, then 100 ms a tile: 66 more to go.
        assertEquals(50L + 2_000 + 69 * 100, RunStats(4, 70, longArrayOf(2_000, 100, 100, 100), 2_350).fullMs)
        assertEquals("finished: as it took", 3_210L, RunStats(3, 3, longArrayOf(3_000, 100, 100), 3_210).fullMs)
        assertNull("one tile tells no pace", RunStats(1, 70, longArrayOf(2_000), 2_050).fullMs)
        assertNull("two or three tell too little", RunStats(2, 70, longArrayOf(2_000, 100), 2_150).fullMs)
        assertNull(RunStats(3, 70, longArrayOf(2_000, 100, 100), 2_250).fullMs)
        assertNull(RunStats.NONE.fullMs)
        // Of a few large pieces, half tell.
        assertEquals(10_000L, RunStats(1, 2, longArrayOf(5_000), 5_000).fullMs)
        assertEquals(6_000L + 2 * 4_000, RunStats(2, 3, longArrayOf(6_000, 4_000), 10_000).fullMs)
        assertNull(RunStats(1, 3, longArrayOf(5_000), 5_000).fullMs)
    }

    @Test
    fun aSlowFirstTileDoesNotSetThePace() {
        val s = session(FakeModel())
        var now = 0L
        val tiles = TilePlan.tiles(200, 200, s.size, s.geometry).size
        // The first tile takes 2 s (warm-up), the rest 100 ms: the page fits its time.
        val run = TileEngine.run(
            s, page(200, 200), PageLimits(timeoutMs = 2_000L + tiles * 100L), clock = { now },
            onTile = { d, _, _ -> now += if (d == 1) 2_000 else 100 }
        )
        assertNotNull(run.bitmap)
    }

    @Test
    fun aPageOnPaceRunsToTheEnd() {
        val model = FakeModel()
        val s = session(model)
        var now = 0L
        val tiles = TilePlan.tiles(200, 200, s.size, s.geometry).size
        val run = TileEngine.run(
            s, page(200, 200), PageLimits(timeoutMs = tiles * 100L + 50), clock = { now }, onTile = { _, _, _ -> now += 100 }
        )
        assertNotNull(run.bitmap)
        assertEquals(tiles, run.stats.tiles)
        assertEquals(tiles * 100L, run.stats.totalMs)
    }

    @Test
    fun aVeryLongLimitNeverOverflowsThePace() {
        val model = FakeModel()
        val s = session(model)
        var now = 0L
        val run = TileEngine.run(s, page(200, 200), PageLimits(timeoutMs = Long.MAX_VALUE / 2), clock = { now }, onTile = { _, _, _ -> now += 100 })
        assertNotNull(run.bitmap)
    }

    @Test
    fun aSlowFirstTileStopsOnceTimeRunsOut() {
        val model = FakeModel()
        val s = session(model)
        var now = 0L
        val run = TileEngine.run(s, page(200, 200), PageLimits(timeoutMs = 500), clock = { now }, onTile = { _, _, _ -> now += 600 })
        assertEquals(Fallback.TIMEOUT, run.fallback)
        assertEquals(1, run.stats.tiles)
    }

    @Test
    fun aHeldRunWaitsAndTheTimeHeldCountsTowardNeitherLimitNorPace() {
        val model = FakeModel()
        val s = session(model)
        val tiles = TileEngine.run(s, page(200, 200)).stats.planned
        var now = 0L
        var holds = 0
        // Each tile takes 100 ms; before each the run is held twice, 1 s a time, far past the limit.
        val run = TileEngine.run(
            s, page(200, 200), PageLimits(timeoutMs = tiles * 100L + 50), clock = { now },
            hold = { (holds++ % 3 != 2).also { if (it) now += 1_000 } },
            onTile = { _, _, _ -> now += 100 }
        )
        assertNotNull(run.bitmap)
        assertTrue(holds > 3)
        assertEquals("held time is left out", tiles * 100L, run.stats.totalMs)
    }

    @Test
    fun aRunCanceledWhileHeldStops() {
        val s = session(FakeModel())
        assertThrows(CancellationException::class.java) {
            TileEngine.run(s, page(60, 60), canceled = { true }, hold = { true })
        }
    }

    @Test
    fun theGateStopsARun() {
        val model = FakeModel()
        val s = session(model)
        val before = model.runs.get()
        assertEquals(Fallback.PAUSED, TileEngine.run(s, page(100, 100), gate = { Fallback.PAUSED }).fallback)
        assertEquals(before, model.runs.get())
        var done = 0
        val run = TileEngine.run(s, page(200, 200), gate = { if (done >= 2) Fallback.PAUSED else null }, onTile = { d, _, _ -> done = d })
        assertEquals(Fallback.PAUSED, run.fallback)
        assertEquals(2, run.stats.tiles)
    }

    @Test
    fun aShrunkRunMatchesTheWholeOutputResampledAtOnce() {
        // Sizes whose pixel centers never land halfway between source pixels, where rounding may pick either.
        for (padded in listOf(true, false)) for ((scale, to) in listOf(4 to intArrayOf(150, 94), 2 to intArrayOf(169, 107), 1 to intArrayOf(60, 38))) {
            val model = FakeModel(scale = scale, reach = 3, padded = padded)
            val src = page(97, 61)
            val run = TileEngine.run(session(model), src, PageLimits(maxOutputPixels = to[0].toLong() * to[1]), shrinkTo = to)
            val out = run.bitmap
            assertNotNull("fell back: ${run.fallback}", out)
            assertEquals(to[0], out!!.width)
            assertEquals(to[1], out.height)
            val fullW = 97 * scale
            val fullH = 61 * scale
            val full = Bitmap.createBitmap(fullW, fullH, Bitmap.Config.ARGB_8888).apply {
                setPixels(FakeModel.reference(src, scale, 3), 0, fullW, 0, 0, fullW, fullH)
            }
            val plan = Plan(to[0], to[1], 0.0, 0.0, fullW.toDouble(), fullH.toDouble())
            val expected = pixels(BitmapUtils.resample(full, plan, false, Scaling.DEFAULT.unsharpened))
            val got = pixels(out)
            // Away from the page's edges, where a tile's output past the page is the model's, not the edge repeated.
            val edge = 4
            for (y in edge until to[1] - edge) for (x in edge until to[0] - edge) {
                assertEquals("padded=$padded x$scale at $x,$y", expected[y * to[0] + x], got[y * to[0] + x])
            }
        }
    }

    @Test
    fun aShrinkLargerThanTheFullOutputFallsBack() {
        val run = TileEngine.run(session(FakeModel(scale = 2)), page(50, 40), shrinkTo = intArrayOf(101, 80))
        assertEquals(Fallback.TOO_LARGE, run.fallback)
    }

    @Test
    fun anOutputOverTheLimitFallsBackBeforeAnyTile() {
        val model = FakeModel(scale = 2)
        val s = session(model)
        val before = model.runs.get()
        val run = TileEngine.run(s, page(100, 100), PageLimits(maxOutputPixels = 200L * 200 - 1))
        assertEquals(Fallback.TOO_LARGE, run.fallback)
        assertEquals(before, model.runs.get())
        assertNotNull(TileEngine.run(s, page(100, 100), PageLimits(maxOutputPixels = 200L * 200)).bitmap)
    }

    @Test
    fun aTranslucentPageFallsBack() {
        val model = FakeModel()
        val src = page(50, 150).apply {
            setHasAlpha(true)
            setPixel(20, 140, 0x80FFFFFF.toInt())
        }
        val s = session(model)
        val before = model.runs.get()
        assertEquals(Fallback.TRANSLUCENT, TileEngine.run(s, src).fallback)
        assertEquals(before, model.runs.get())
    }

    @Test
    fun anOpaquePageMarkedAsHavingAlphaRuns() {
        // As decoders mark opaque RGBA pages: every pixel opaque, the bitmap saying it has alpha.
        val src = page(50, 150).apply { setHasAlpha(true) }
        assertTrue(src.hasAlpha())
        val run = TileEngine.run(session(FakeModel()), src)
        assertNull(run.fallback)
        assertTrue(TileEngine.opaque(page(3, 3)))
    }

    @Test
    fun anUnreadablePageFallsBackBeforeAnyTile() {
        val model = FakeModel()
        val s = session(model)
        val before = model.runs.get()
        val small = Bitmap.createBitmap(40, 40, Bitmap.Config.RGB_565)
        assertEquals(Fallback.UNREADABLE, TileEngine.run(s, small).fallback)
        val recycled = page(40, 40).apply { recycle() }
        assertEquals(Fallback.UNREADABLE, TileEngine.run(s, recycled).fallback)
        assertEquals(before, model.runs.get())
    }

    @Test
    fun closingTheSessionMidRunFallsBack() {
        lateinit var s: Session
        var done = 0
        val model = FakeModel(onRun = { if (done == 2) s.close() })
        s = session(model)
        val run = TileEngine.run(s, page(200, 200), onTile = { d, _, _ -> done = d })
        // The tile running when it closed still ends; the next finds it closed.
        assertEquals(Fallback.FAILED, run.fallback)
        assertEquals(3, run.stats.tiles)
    }

    @Test
    fun aFailedTileFallsBack() {
        // Measuring takes two runs for the scale and two per pattern and direction for the reach.
        val probeRuns = 10
        val model = FakeModel(failAt = probeRuns + 4)
        val s = session(model)
        assertEquals(probeRuns, model.runs.get())
        val run = TileEngine.run(s, page(200, 200))
        assertEquals(Fallback.FAILED, run.fallback)
        assertEquals(4, run.stats.tiles)
        assertEquals(1, model.trims.get())
    }

    @Test
    fun pagesRunOneAtATime() {
        val model = FakeModel(onRun = { Thread.sleep(1) })
        val s = session(model)
        val threads = (0 until 4).map { i -> thread { TileEngine.run(s, page(120, 90, seed = i)) } }
        threads.forEach { it.join() }
        assertEquals(1, model.mostInside)
    }

    @Test
    fun aRunWaitingForAnotherCanBeCanceled() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        var armed = false
        val blocking = FakeModel(onRun = { if (armed) { started.countDown(); release.await() } })
        val s = session(blocking)
        armed = true
        val first = thread { TileEngine.run(s, page(60, 60)) }
        try {
            awaitUntil("the first page to start") { started.count == 0L }
            val other = FakeModel()
            val o = session(other)
            val before = other.runs.get()
            assertThrows(CancellationException::class.java) { TileEngine.run(o, page(60, 60), canceled = { true }) }
            assertEquals(before, other.runs.get())
        } finally {
            release.countDown()
        }
        first.join()
    }

    /** Fails runs past [MAX_RUNS]: a page retried without end fails the test instead of hanging it. */
    private fun bounded(i: Int) = check(i < MAX_RUNS) { "run $i: the page was retried without end" }

    @Test
    fun aTilePastTheGpuBufferRunsThePageInSmallerTiles() {
        val model = FakeModel(scale = 1, reach = 3, bufferAbove = 100, onRun = ::bounded)
        var gaveUp = 0
        val s = Session(model, ModelProbe.measure(FakeModel(scale = 1, reach = 3)), 128, tooLarge = { failed -> assertEquals(128, failed); gaveUp++; true })
        model.inputs.clear()
        val src = page(200, 150)
        val run = TileEngine.run(s, src)
        assertNotNull("fell back: ${run.fallback}", run.bitmap)
        assertArrayEquals(FakeModel.reference(src, 1, 3), pixels(run.bitmap!!))
        assertEquals("one 128 px tile, then 96 px ones", listOf(128) + List(model.inputs.size - 1) { 96 }, model.inputs.map { it.width })
        assertEquals(96, s.ceiling)
        assertEquals(96, s.sizeFor(200, 150))
        assertEquals(1, gaveUp)
        model.inputs.clear()
        assertNotNull(TileEngine.run(s, src).bitmap)
        assertTrue("the next page starts smaller", model.inputs.all { it.width == 96 })
    }

    @Test
    fun aTilePastTheGpuBufferAtEverySizeFallsBack() {
        val model = FakeModel(scale = 1, reach = 3, bufferAbove = 10, onRun = ::bounded)
        val s = Session(model, ModelProbe.measure(FakeModel(scale = 1, reach = 3)), 128)
        model.inputs.clear()
        val run = TileEngine.run(s, page(200, 150))
        assertNull(run.bitmap)
        assertEquals(Fallback.FAILED, run.fallback)
        assertEquals(listOf(128, 96, 64), model.inputs.map { it.width })
        val inner = FakeModel(scale = 1, reach = 3, bufferAbove = 10, onRun = ::bounded)
        val one = Session(OneSize(inner, 128), ModelProbe.measure(FakeModel(scale = 1, reach = 3)), 128)
        inner.inputs.clear()
        assertEquals(Fallback.FAILED, TileEngine.run(one, page(200, 150)).fallback)
        assertEquals("a model of one size has no smaller", 1, inner.inputs.size)
        assertEquals(128, one.ceiling)
    }

    @Test
    fun aPagesOwnTileSizeStaysWithinTheCeilingAGpuBufferLowered() {
        val model = FakeModel(scale = 1, reach = 3, bufferAbove = 100, onRun = ::bounded)
        val s = Session(model, ModelProbe.measure(FakeModel(scale = 1, reach = 3)), 128, pick = { w, _ -> if (w > 100) 128 else 64 })
        model.inputs.clear()
        val src = page(200, 150)
        val run = TileEngine.run(s, src)
        assertArrayEquals(FakeModel.reference(src, 1, 3), pixels(run.bitmap!!))
        assertEquals(listOf(128) + List(model.inputs.size - 1) { 96 }, model.inputs.map { it.width })
        assertEquals("a pick past the ceiling takes the ceiling", 96, s.sizeFor(200, 150))
        assertEquals("a pick within it stays", 64, s.sizeFor(80, 80))
    }

    private companion object {
        const val MAX_RUNS = 1000
    }
}
