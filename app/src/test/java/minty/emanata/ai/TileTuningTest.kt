package minty.emanata.ai

import android.app.Application
import android.graphics.Bitmap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.concurrent.CancellationException

/** Tile sizes chosen per model and device: the selection rule, the timing, what is kept, and how opening uses them. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TileTuningTest {
    @get:Rule
    val tmp = TemporaryFolder()

    /** A size's timing with one tile per window, the windows' times [ms]. */
    private fun timing(size: Int, vararg ms: Long, peak: Long = 0) = TileTiming.Timing(size, ms.map { listOf(it) }, peakBytes = peak)

    // ------------------------------------------------------------------ the rule, on the reference tablet's times

    @Test
    fun theTabletsTimesPickEachModelsOwnSize() {
        // Per-tile times on the reference tablet (GPU fp16, 1000 x 1500 page time over its tiles).
        val cunny = Geometry(2, 0, 17)
        assertEquals("CuNNy: 384 px, 512 px a page as slow", 384, TileTiming.rank(listOf(timing(192, 42, 42, 43), timing(384, 97, 96, 98), timing(512, 185, 184, 186)), cunny).first())
        val artcnn = Geometry(2, 0, 8)
        assertEquals("ArtCNN: 512 px", listOf(512, 384, 192), TileTiming.rank(listOf(timing(192, 37, 36, 37), timing(384, 116, 117, 116), timing(512, 128, 127, 129)), artcnn))
        val compact = Geometry(2, 0, 20)
        assertEquals(
            "OpenComic 2x compact: 192 px; 256 px within the timed bound but a slower page; 384 px past it", listOf(192, 256),
            TileTiming.rank(listOf(timing(192, 77, 77, 78), timing(256, 164, 163, 165), timing(384, 396, 395, 397)), compact)
        )
        val waifu2x = Geometry(2, 0, 15)
        assertEquals("waifu2x: 192 px", listOf(192), TileTiming.rank(listOf(timing(192, 56, 56, 57), timing(384, 233, 232, 234)), waifu2x))
    }

    @Test
    fun sizesRankByAPagesTimeNotByTimePerPixel() {
        // Synthetic times: 512 px tiles cost less per core pixel, but a 1000 x 1500 page takes 12 of them against 15 of 384 px.
        val g = Geometry(2, 0, 9)
        val t = listOf(timing(384, 70, 70), timing(512, 118, 118))
        assertTrue("cheaper per pixel", 118.0 / (TilePlan.core(512, g) * TilePlan.core(512, g)) < 70.0 / (TilePlan.core(384, g) * TilePlan.core(384, g)))
        assertEquals(15, TileTiming.tilesFor(TileTiming.PAGE, 384, g))
        assertEquals(TilePlan.tiles(1000, 1500, 512, g).size, TileTiming.tilesFor(TileTiming.PAGE, 512, g))
        assertEquals(1050L, TileTiming.pageMs(t[0], g))
        assertEquals(1416L, TileTiming.pageMs(t[1], g))
        assertEquals(listOf(384, 512), TileTiming.rank(t, g))
        // A page 512 px tiles cover in 2 x 3: 512 px is faster there.
        assertEquals(listOf(512, 384), TileTiming.rank(t, g, page = Dims(976, 1464)))
    }

    @Test
    fun slowTilesRuleASizeOut() {
        val g = Geometry(2, 0, 8)
        val bound = TileTiming.TIMED_MS
        val spike = TileTiming.TILE_MS * TileTiming.SPIKE
        assertEquals("a tile's time past the bound", listOf(192), TileTiming.rank(listOf(timing(192, 37, 37), timing(512, 100, bound + 1)), g))
        assertEquals("a tile's time at the bound", setOf(192, 512), TileTiming.rank(listOf(timing(192, 37, 37), timing(512, 100, bound)), g).toSet())
        assertEquals("past the pages' bound is within the timed one", listOf(512, 192), TileTiming.rank(listOf(timing(192, 37, 37), timing(512, 100, TileTiming.TILE_MS + 1)), g))
        val spiking = TileTiming.Timing(512, listOf(listOf(100L, 100L, spike + 1), listOf(100L, 100L, 100L)))
        assertEquals("one tile past the spike", listOf(192), TileTiming.rank(listOf(timing(192, 37, 37), spiking), g))
        val within = TileTiming.Timing(512, listOf(listOf(100L, TileTiming.TILE_MS, spike), listOf(100L, 100L, 100L)))
        assertEquals(TileTiming.TILE_MS, within.ms)
        assertEquals(listOf(512, 192), TileTiming.rank(listOf(timing(192, 37, 37), within), g))
        // Only the last two windows count: an early slow one, before the clock settled, does not.
        val early = TileTiming.Timing(512, listOf(listOf(spike + 50, spike + 50, spike + 50), listOf(100L, 100L, 100L), listOf(100L, 101L, 100L)))
        assertEquals(100L, early.ms)
        assertEquals(listOf(512, 192), TileTiming.rank(listOf(timing(192, 37, 37), early), g))
    }

    @Test
    fun pagesSayWhenTheNextSizeWouldEndInTime() {
        // 192 px tiles at 60 ms: 256 px about 107 ms, 384 px about 240 ms.
        val fast = RunStats(6, 70, longArrayOf(300, 60, 60, 61, 59, 60), 640)
        assertTrue(TileTiming.roomFor(fast, 192, 256))
        assertFalse(TileTiming.roomFor(fast, 192, 384))
        assertFalse("too few tiles past the first", TileTiming.roomFor(RunStats(3, 70, longArrayOf(300, 10, 10), 320), 192, 256))
        assertFalse(TileTiming.roomFor(RunStats(6, 70, longArrayOf(300, 90, 90, 90, 90, 90), 750), 192, 256))
    }

    @Test
    fun nearlyEqualPageTimesGoToTheSmallerSize() {
        val g = Geometry(1, 0, 0)
        // A page takes 24 tiles of 256 px, 6 of 512: 512 at 134 ms is 4.7 % slower a page, at 115 ms 10 % faster.
        assertEquals(listOf(256, 512), TileTiming.rank(listOf(timing(256, 32), timing(512, 134)), g))
        assertEquals(listOf(512, 256), TileTiming.rank(listOf(timing(256, 32), timing(512, 115)), g))
    }

    @Test
    fun aSizeLeftOutOnlyForItsTimedTimeGoesOnTrial() {
        val g = Geometry(2, 0, 5)
        // 256 px picked (2.45 s a page); 384 px timed past the bound, but 15 tiles at 150 ms would take a page in 2.25 s.
        val t = listOf(timing(192, 50), timing(256, 70), timing(384, 210), timing(512, 400))
        assertEquals(listOf(256, 192), TileTiming.rank(t, g))
        assertEquals(15, TileTiming.tilesFor(TileTiming.PAGE, 384, g))
        assertEquals(384, TileTiming.trial(t, g, Long.MAX_VALUE, 256, emptySet()))
        assertEquals("not one given up before", 0, TileTiming.trial(t, g, Long.MAX_VALUE, 256, setOf(384)))
        assertEquals("the smallest that could win", 384, TileTiming.trial(t + timing(512, 250), g, Long.MAX_VALUE, 256, emptySet()))
        val past384 = listOf(timing(192, 50), timing(256, 70), timing(512, 250))
        assertEquals("a larger one, when the smaller is not left out for time", 512, TileTiming.trial(past384, g, Long.MAX_VALUE, 256, emptySet()))
    }

    @Test
    fun noTrialForASizeThatCouldNotWinOrWasLeftOutForMoreThanTime() {
        val g = Geometry(2, 0, 5)
        val fast256 = listOf(timing(192, 50), timing(256, 50), timing(384, 210))
        assertEquals("1.75 s a page at 256 px: 384 px at 150 ms a tile could not beat it", 0, TileTiming.trial(fast256, g, Long.MAX_VALUE, 256, emptySet()))
        val trial = { t: List<TileTiming.Timing> -> TileTiming.trial(t, g, Long.MAX_VALUE, 256, emptySet()) }
        assertEquals("lost on cost, within the timed bound", 0, trial(listOf(timing(192, 50), timing(256, 70), timing(384, TileTiming.TIMED_MS))))
        assertEquals("past the spike bound", 0, trial(listOf(timing(192, 50), timing(256, 70), timing(384, TileTiming.TILE_MS * TileTiming.SPIKE + 1))))
        assertEquals("at the spike bound", 384, trial(listOf(timing(192, 50), timing(256, 70), timing(384, TileTiming.TILE_MS * TileTiming.SPIKE))))
        val failed = TileTiming.Timing(384, emptyList(), failed = true)
        assertEquals("failed", 0, trial(listOf(timing(192, 50), timing(256, 70), failed)))
        val t = listOf(timing(192, 50), timing(256, 70, peak = 10), timing(384, 210, peak = 101))
        assertEquals("over the memory budget", 0, TileTiming.trial(t, g, 100, 256, emptySet()))
        assertEquals("only past the chosen size", 0, TileTiming.trial(t, g, Long.MAX_VALUE, 384, emptySet()))
        assertEquals("no timing of the chosen size", 0, TileTiming.trial(listOf(timing(384, 210)), g, Long.MAX_VALUE, 256, emptySet()))
    }

    @Test
    fun aPageOnTrialPassesWhenItsTilesEndInTimeAndSooner() {
        val g = Geometry(2, 0, 5)
        // 256 px timed at 70 ms: 2.45 s a page; 384 px pages take 15 tiles.
        val c = TileChoice(256, tileMs = mapOf(192 to 50L, 256 to 70L, 384 to 210L), trial = 384)
        fun page(ms: Long) = RunStats(8, 15, LongArray(8) { if (it == 0) 400 else ms }, 2000)
        assertEquals(true, TileTiming.trialPasses(c, page(96), g))
        assertEquals("at the pages' bound", true, TileTiming.trialPasses(c, page(TileTiming.TILE_MS), g))
        assertEquals("past it, though sooner", false, TileTiming.trialPasses(c, page(TileTiming.TILE_MS + 1), g))
        val fast = c.copy(tileMs = mapOf(256 to 60L))
        assertEquals("in time, not sooner than 2.1 s", false, TileTiming.trialPasses(fast, page(140), g))
        assertEquals("in time and sooner", true, TileTiming.trialPasses(fast, page(139), g))
        assertNull("too few tiles say nothing", TileTiming.trialPasses(c, RunStats(3, 15, longArrayOf(400, 90, 90), 600), g))
        assertEquals("the chosen size's time unknown", false, TileTiming.trialPasses(c.copy(tileMs = emptyMap()), page(96), g))
        assertEquals("the chosen size's time past the spike", false, TileTiming.trialPasses(c.copy(tileMs = mapOf(256 to Long.MAX_VALUE)), page(96), g))
    }

    @Test
    fun aTrialIsGivenUpAfterPagesThatMissAndNotTriedAgain() {
        var c = TileChoice(256, trial = 384)
        repeat(TileTiming.TRIAL_PAGES - 1) { n ->
            c = c.trialMissed()
            assertEquals(TileChoice(256, trial = 384, misses = n + 1), c)
        }
        assertEquals(TileChoice(256, tried = setOf(384)), c.trialMissed())
        assertEquals("no trial: nothing to miss", TileChoice(256), TileChoice(256).trialMissed())
        assertEquals(TileChoice(256, tried = setOf(384, 512)), TileChoice(256, trial = 512, misses = 1, tried = setOf(384)).trialFailed())
        assertEquals(TileChoice(256, tried = setOf(384)), TileChoice(256, tried = setOf(384)).trialFailed())
        // A size that fails to run at or below the trial drops it under the ceiling; one past it leaves it.
        assertEquals(TileChoice(256, 383), TileChoice(256, trial = 384, misses = 1).below(384))
        assertEquals(TileChoice(256, 511, trial = 384, misses = 1), TileChoice(256, trial = 384, misses = 1).below(512))
    }

    @Test
    fun aTrialIsJudgedAgainstTheChosenSizesPagesWhereKnown() {
        val g = Geometry(2, 0, 5)
        // 256 px timed at 70 ms (2.45 s a page), its pages at 50 (1.75 s); 384 px pages at 140 ms take 2.1 s.
        val c = TileChoice(256, tileMs = mapOf(256 to 70L), trial = 384)
        fun page(ms: Long) = RunStats(8, 15, LongArray(8) { if (it == 0) 400 else ms }, 2000)
        assertEquals("sooner than the timed tiles", true, TileTiming.trialPasses(c, page(140), g))
        assertEquals("not sooner than its pages", false, TileTiming.trialPasses(c.copy(paces = mapOf(256 to 50L)), page(140), g))
        assertEquals("another size's pace says nothing of it", true, TileTiming.trialPasses(c.copy(paces = mapOf(192 to 10L)), page(140), g))
    }

    @Test
    fun sizesGivenUpOnPagesAreNotRanked() {
        val g = Geometry(2, 0, 5)
        val t = listOf(timing(192, 50), timing(256, 70), timing(384, 150))
        assertEquals(listOf(384, 256, 192), TileTiming.rank(t, g))
        assertEquals(listOf(256, 192), TileTiming.rank(t, g, tried = setOf(384)))
    }

    @Test
    fun aChoiceTimedPastThePagesBoundIsJudgedByItsPages() {
        val g = Geometry(2, 0, 5)
        val timed = mapOf(192 to 60L, 256 to 119L, 384 to 231L, 512 to 200L)
        val c = TileChoice(512, tileMs = timed)
        assertTrue(c.proving)
        assertFalse("within the pages' bound", c.copy(tileMs = timed + (512 to TileTiming.TILE_MS)).proving)
        assertFalse("a size on trial is judged instead", c.copy(trial = 768).proving)
        assertFalse("no choice", c.copy(size = 0).proving)
        assertFalse("past the spike (never ranked)", c.copy(tileMs = timed + (512 to Long.MAX_VALUE)).proving)
        fun page(ms: Long) = RunStats(8, 12, LongArray(8) { if (it == 0) 400 else ms }, 2000)
        assertEquals(true, TileTiming.pickPasses(page(TileTiming.TILE_MS)))
        assertEquals(false, TileTiming.pickPasses(page(TileTiming.TILE_MS + 1)))
        assertNull(TileTiming.pickPasses(RunStats(3, 12, longArrayOf(400, 90, 90), 600)))
        // Falls back to the smaller size that takes a page through soonest within the bound, by its pages' pace where known.
        assertEquals("384 px, 80 ms in pages", 384, TileTiming.fallback(c.copy(paces = mapOf(384 to 80L)), g))
        assertEquals("as timed: 192 px (54 tiles at 60 ms against 35 at 119)", 192, TileTiming.fallback(c, g))
        assertEquals("not one given up", 192, TileTiming.fallback(c.copy(paces = mapOf(384 to 80L), tried = setOf(384)), g))
        assertEquals("only smaller ones", 0, TileTiming.fallback(c.copy(size = 192), g))
        assertEquals("none within the bound", 0, TileTiming.fallback(c.copy(tileMs = mapOf(192 to 151L, 512 to 200L)), g))
        // Misses count to the given up, which takes the fallback in its place.
        var m = c
        repeat(TileTiming.TRIAL_PAGES - 1) { n ->
            m = m.pickMissed(384)
            assertEquals(c.copy(misses = n + 1), m)
        }
        assertEquals(c.copy(size = 384, tried = setOf(512)), m.pickMissed(384))
        assertEquals("0: timed again", c.copy(size = 0, tried = setOf(512)), m.pickMissed(0))
        val within = TileChoice(384, tileMs = mapOf(384 to 97L))
        assertEquals("not proving: nothing to miss", within, within.pickMissed(256))
    }

    @Test
    fun onlyASizeLeftOutForItsTimedTimeIsTimedAgainForFastPages() {
        val fast = RunStats(6, 70, longArrayOf(300, 40, 40, 40, 40, 40), 500)
        assertFalse("within the timed bound: lost on cost", TileTiming.roomGrew(TileChoice(192, tileMs = mapOf(256 to TileTiming.TIMED_MS)), fast, 192, 256))
        assertTrue(TileTiming.roomGrew(TileChoice(192, tileMs = mapOf(256 to TileTiming.TIMED_MS + 1)), fast, 192, 256))
        assertTrue("not timed", TileTiming.roomGrew(TileChoice(192), fast, 192, 256))
    }

    @Test
    fun sizesThatFailedOrHeldTooMuchAreLeftOut() {
        val g = Geometry(2, 0, 8)
        val failed = TileTiming.Timing(512, emptyList(), failed = true)
        assertEquals(listOf(192), TileTiming.rank(listOf(timing(192, 37), failed), g))
        assertEquals(listOf(192), TileTiming.rank(listOf(timing(192, 37, peak = 10), timing(384, 80, peak = 101)), g, budgetBytes = 100))
        assertTrue(TileTiming.rank(emptyList(), g).isEmpty())
        assertTrue("none within the stop bound", TileTiming.rank(listOf(timing(192, 400)), g).isEmpty())
    }

    @Test
    fun windowsAgreeWithinAShareOrTheClocksStep() {
        assertTrue(TileTiming.agree(100, 115))
        assertTrue(TileTiming.agree(115, 100))
        assertFalse(TileTiming.agree(100, 116))
        assertTrue("whole ms", TileTiming.agree(10, 12))
        assertFalse(TileTiming.agree(10, 13))
        assertTrue(timing(384, 90, 100).agreed)
        assertFalse(timing(384, 90, 110).agreed)
        assertFalse("one window", timing(384, 90).agreed)
        assertEquals("the slower of the last two", 110L, timing(384, 40, 90, 110).ms)
    }

    @Test
    fun catalogModelsOfferEveryCandidateSize() {
        assertEquals(listOf(192, 256, 384, 512), TileSizing.CANDIDATES)
        // Untiled models skip tile timing: one go where a page fits, else the largest tiles that fit.
        val (untiled, tiled) = ModelCatalog.all.partition { it.untiled != null }
        assertTrue(tiled.all { it.tiles == TileSizing.CANDIDATES })
        assertTrue(untiled.all { it.tiles.isEmpty() })
        assertTrue("past the default, so devices choose", TileSizing.CANDIDATES.any { it > TileSizing.DEFAULT_MAX })
    }

    // ------------------------------------------------------------------ timing

    /** [inner], whose runs move [now] on by [ms] of their input's width. */
    private class Clocked(val inner: FakeModel, val now: LongArray, val ms: (Int) -> Long) : TileModel by inner {
        val widths = ArrayList<Int>()

        override fun run(src: Bitmap, input: Box, dst: Bitmap?, crop: Box?, dx: Int, dy: Int): Dims? {
            widths += input.width
            now[0] += ms(input.width)
            return inner.run(src, input, dst, crop, dx, dy)
        }
    }

    /** About a light 2x model's tile times on the reference tablet: 384 px the cheapest per pixel, 512 px past the stop bound. */
    private fun lightMs(width: Int): Long = when {
        width <= 192 -> 42
        width <= 256 -> 60
        width <= 384 -> 97
        else -> 185
    }

    /** No settling, windows of three tiles. */
    private val bare = TileTiming.Pacing(settleMs = 0, windowRuns = 3, windowMs = 0)

    @Test
    fun eachSizeSettlesThenIsTimedInWindowsUntilTwoAgree() {
        val now = longArrayOf(0)
        val m = Clocked(FakeModel(), now, ::lightMs)
        val tried = ArrayList<Int>()
        val pacing = TileTiming.Pacing(settleMs = 200, windowRuns = 3, windowMs = 0)
        val t = TileTiming.time(m, listOf(512, 192, 384, 256), Geometry(2, 0, 5), { now[0] }, { false }, pacing = pacing) { tried += it }
        assertEquals(listOf(192, 256, 384, 512), tried)
        // Smallest first, each back to back: untimed until 200 ms have passed, then two windows of three that agree.
        val runs = mapOf(192 to 5 + 6, 256 to 4 + 6, 384 to 3 + 6, 512 to 2 + 6)
        assertEquals(runs.flatMap { (size, n) -> List(n) { size } }, m.widths)
        assertEquals(listOf(listOf(42L, 42L, 42L), listOf(42L, 42L, 42L)), t.first { it.size == 192 }.windows)
        assertEquals(185L, t.first { it.size == 512 }.ms)
        assertTrue(t.all { it.agreed })
        assertEquals("freed before each other size, and at the end", m.widths.zipWithNext().count { (a, b) -> a != b } + 1, m.inner.trims.get())
        assertEquals(384, TileTiming.rank(t, Geometry(2, 0, 5)).first())
    }

    @Test
    fun aSizeIsTimedOnceItsClockHasSettled() {
        // A synthetic clock that follows the load: small tiles start fast and settle slower (192 px: 21 then 46 ms),
        // large ones start slow and settle faster (384 px: 160 then 90 ms). It models the rule, not a device's result.
        val now = longArrayOf(0)
        var shape = 0
        var since = 0L
        val m = Clocked(FakeModel(), now) { w ->
            if (w != shape) {
                shape = w
                since = now[0]
            }
            val settled = now[0] - since >= 300
            when {
                w <= 192 -> if (settled) 46 else 21
                w <= 256 -> if (settled) 91 else 43
                w <= 384 -> if (settled) 90 else 160
                else -> 186
            }
        }
        val g = Geometry(2, 0, 9)
        val t = TileTiming.time(m, TileSizing.CANDIDATES, g, { now[0] }, { false })
        assertEquals(46L, t.single { it.size == 192 }.ms)
        assertEquals(90L, t.single { it.size == 384 }.ms)
        assertEquals("1.35 s a page in 384 px tiles, 2.5 s in 192", 384, TileTiming.rank(t, g).first())
        // Timed as each size first ran, as before: 192 px would win, 384 px past the stop bound.
        val unsettled = listOf(timing(192, 21), timing(256, 43), timing(384, 160))
        assertEquals(192, TileTiming.rank(unsettled, g).first())
    }

    @Test
    fun aNoisyFirstWindowDoesNotWin() {
        val now = longArrayOf(0)
        // 384 px tiles run 40 ms in their first window (a clock left high), then their settled 210 ms, past the timed bound.
        var runs384 = 0
        val m = Clocked(FakeModel(), now) { w -> if (w <= 192) 42 else if (++runs384 <= 4) 40 else 210 }
        val g = Geometry(2, 0, 5)
        val t = TileTiming.time(m, listOf(192, 384), g, { now[0] }, { false }, pacing = bare)
        val big = t.single { it.size == 384 }
        assertEquals("timed on until two windows agree", listOf(40L, 210L, 210L), big.medians)
        assertEquals(210L, big.ms)
        assertEquals(listOf(192), TileTiming.rank(t, g))
        // Believed, the first window would have won.
        assertEquals(384, TileTiming.rank(listOf(timing(192, 42, 42), timing(384, 40)), g).first())
    }

    @Test
    fun windowsThatNeverAgreeEndAtTheLimitAndTakeTheSlower() {
        val now = longArrayOf(0)
        // Each window of 384 px alternates 50 and 80 ms a tile.
        var runs = 0
        val m = Clocked(FakeModel(), now) { w -> if (w <= 192) 42 else if ((runs++ - 1) / 3 % 2 == 0) 50 else 80 }
        val t = TileTiming.time(m, listOf(192, 384), Geometry(2, 0, 5), { now[0] }, { false }, pacing = bare)
        val big = t.single { it.size == 384 }
        assertEquals(bare.maxWindows, big.windows.size)
        assertFalse(big.agreed)
        assertEquals(80L, big.ms)
    }

    @Test
    fun oneSlowRunDoesNotRuleASizeOut() {
        val now = longArrayOf(0)
        // One timed 384 px tile takes 160 ms, the others their usual 97.
        var runs384 = 0
        val m = Clocked(FakeModel(), now) { w -> if (w == 384 && ++runs384 == 3) 160 else lightMs(w) }
        val t = TileTiming.time(m, TileSizing.CANDIDATES, Geometry(2, 0, 5), { now[0] }, { false }, pacing = bare)
        assertEquals(97L, t.single { it.size == 384 }.ms)
        assertEquals(160L, t.single { it.size == 384 }.worst)
        assertTrue("climbed past it", 512 in m.widths)
        assertEquals(384, TileTiming.rank(t, Geometry(2, 0, 5)).first())
    }

    @Test
    fun aSizeTheReaderTookTheGpuDuringSettlesAgain() {
        val now = longArrayOf(0)
        // The first timed run is slowed by the reader turning a page, which holds the GPU from then on, once.
        var calls = 0
        var holds = 0
        val m = Clocked(FakeModel(), now) { w -> if (++calls == 2) 500L.also { holds = 1 } else lightMs(w) }
        val t = TileTiming.time(m, listOf(192, 256), Geometry(2, 0, 5), { now[0] }, { false }, hold = { (holds > 0).also { if (it) holds-- } }, pacing = bare)
        // Settle, the held run; settle again, two windows of three.
        assertEquals(List(2 + 1 + 6) { 192 }, m.widths.take(9))
        assertEquals(listOf(42L, 42L), t.single { it.size == 192 }.medians)
        assertEquals(42L, t.single { it.size == 192 }.worst)
    }

    @Test
    fun noRunStartsWhileTheReaderHoldsTheGpuDuringSettling() {
        val now = longArrayOf(0)
        // The reader takes the GPU during the second settling run and lets go after three polls.
        var holding = false
        var polls = 0
        var runs = 0
        var ranHeld = 0
        val m = Clocked(FakeModel(), now) { w ->
            if (holding) ranHeld++
            if (++runs == 2) holding = true
            lightMs(w)
        }
        val hold = {
            if (holding && ++polls > 3) holding = false
            holding
        }
        val pacing = TileTiming.Pacing(settleMs = 200, windowRuns = 3, windowMs = 0)
        val t = TileTiming.time(m, listOf(192), Geometry(2, 0, 5), { now[0] }, { false }, hold = hold, pacing = pacing)
        assertEquals("no run while held", 0, ranHeld)
        assertTrue("waited until it let go", polls > 3)
        // Two runs, the wait, then settling afresh (200 ms at 42 ms a tile: 5 runs) and two windows of three.
        assertEquals(List(2 + 5 + 6) { 192 }, m.widths)
        assertEquals(42L, t.single().ms)
    }

    @Test
    fun aSizeFarPastTheBoundIsNotTried() {
        val now = longArrayOf(0)
        // 192 at 100 ms: 384 would take about 400, past twice the bound.
        val m = Clocked(FakeModel(), now) { w -> if (w <= 192) 100 else 1000 }
        val t = TileTiming.time(m, listOf(192, 384), Geometry(2, 0, 5), { now[0] }, { false })
        assertFalse(384 in m.widths)
        assertEquals(listOf(192), t.map { it.size })
    }

    @Test
    fun aSizeFarPastTheSpikeBoundEndsItsWindowsEarly() {
        val now = longArrayOf(0)
        // 256 px windows alternate 400 and 700 ms a tile: never agreeing, both far past the bound.
        var runs = 0
        val m = Clocked(FakeModel(), now) { w -> if (w <= 192) 30 else if ((runs++ - 1) / 3 % 2 == 0) 400 else 700 }
        val t = TileTiming.time(m, listOf(192, 256, 384), Geometry(2, 0, 5), { now[0] }, { false }, pacing = bare)
        assertEquals(2, t.single { it.size == 256 }.windows.size)
        assertFalse("the climb ends", 384 in m.widths)
    }

    @Test
    fun aSizeThatFailsEndsTheTimingOfItAndLarger() {
        val now = longArrayOf(0)
        val m = Clocked(FakeModel(failsAbove = 256), now, ::lightMs)
        val t = TileTiming.time(m, TileSizing.CANDIDATES, Geometry(2, 0, 5), { now[0] }, { false })
        assertEquals(listOf(192, 256, 384), t.map { it.size })
        assertTrue(t.single { it.size == 384 }.failed)
        assertFalse(512 in m.widths)
        assertEquals(256, TileTiming.rank(t, Geometry(2, 0, 5)).first())
    }

    @Test
    fun aSizePastTheGpuBufferFailsItsTimingAndEndsTheClimb() {
        val now = longArrayOf(0)
        val m = Clocked(FakeModel(bufferAbove = 256), now, ::lightMs)
        val t = TileTiming.time(m, TileSizing.CANDIDATES, Geometry(2, 0, 5), { now[0] }, { false })
        assertTrue(t.single { it.size == 384 }.failed)
        assertFalse(512 in m.widths)
        assertEquals(256, TileTiming.rank(t, Geometry(2, 0, 5)).first())
    }

    @Test
    fun aFailureAtTheDefaultSizeBlamesNoSize() {
        val now = longArrayOf(0)
        // A timed 192 px run fails.
        val m = Clocked(FakeModel(failAt = 3), now, ::lightMs)
        val t = TileTiming.time(m, TileSizing.CANDIDATES, Geometry(2, 0, 5), { now[0] }, { false }, pacing = bare)
        assertEquals(listOf(192), t.filter { it.failed }.map { it.size })
        assertTrue(m.widths.all { it == 192 })
        assertNull("the GPU failed, not a size", TileTiming.blamed(t, TileSizing.DEFAULT_MAX))
    }

    @Test
    fun failuresBlameTheSmallestFailedSizePastTheCap() {
        val failed = { size: Int -> TileTiming.Timing(size, emptyList(), failed = true) }
        assertEquals(384, TileTiming.blamed(listOf(timing(192, 40), timing(256, 60), failed(384)), 192))
        assertEquals(256, TileTiming.blamed(listOf(timing(192, 40), failed(256), failed(384)), 192))
        assertNull(TileTiming.blamed(listOf(failed(192), failed(384)), 192))
        assertNull(TileTiming.blamed(listOf(timing(192, 40), timing(384, 90)), 192))
    }

    @Test
    fun aFailedReferenceIsNotBlamedOnTheModelChecked() {
        val e = assertThrows(ModelProbe.Unfit::class.java) {
            ModelProbe.verify(FakeModel(), FakeModel(onGpu = false, failsAbove = 0), Geometry(2, 0, 5), 128, 64)
        }
        assertTrue(e.reference)
        val own = assertThrows(ModelProbe.Unfit::class.java) {
            ModelProbe.verify(FakeModel(failsAbove = 0), FakeModel(onGpu = false), Geometry(2, 0, 5), 128, 64)
        }
        assertFalse(own.reference)
    }

    @Test
    fun timingCanBeCanceled() {
        val now = longArrayOf(0)
        val m = Clocked(FakeModel(), now, ::lightMs)
        assertThrows(CancellationException::class.java) { TileTiming.time(m, TileSizing.CANDIDATES, Geometry(2, 0, 5), { now[0] }, { m.widths.size >= 3 }) }
        assertEquals(3, m.widths.size)
    }

    @Test
    fun aClockThatStandsStillEndsEachBurstAtItsLimit() {
        val m = Clocked(FakeModel(), longArrayOf(0)) { 0 }
        val t = TileTiming.time(m, listOf(192), Geometry(2, 0, 5), { 0L }, { false })
        assertEquals(TileTiming.MAX_BURST * 3, m.widths.size)
        assertEquals(0L, t.single().ms)
    }

    // ------------------------------------------------------------------ what is kept

    @Test
    fun choicesAreKeptPerKeyAndSurviveUnreadableFiles() {
        val dir = tmp.newFolder()
        val choices = TileChoices(dir)
        assertEquals(TileChoice(), choices.get("a"))
        choices.put("a", TileChoice(384, 511, 0, 2, mapOf(192 to 42L, 384 to 97L, 512 to Long.MAX_VALUE)))
        choices.put("b", TileChoice(256))
        assertEquals(TileChoice(384, 511, 0, 2, mapOf(192 to 42L, 384 to 97L, 512 to Long.MAX_VALUE)), TileChoices(dir).get("a"))
        assertEquals(TileChoice(256), TileChoices(dir).get("b"))
        dir.listFiles()!!.forEach { it.writeText("nonsense") }
        assertEquals(TileChoice(), choices.get("a"))
    }

    @Test
    fun aTrialAndTheSizesTriedSurviveTheFile() {
        val dir = tmp.newFolder()
        val choices = TileChoices(dir)
        val onTrial = TileChoice(256, 511, 0, 2, mapOf(192 to 50L, 256 to 70L, 384 to 210L), trial = 384, misses = 2, tried = setOf(512))
        choices.put("a", onTrial)
        assertEquals(onTrial, TileChoices(dir).get("a"))
        val file = dir.listFiles()!!.single()
        assertEquals("256 511 0 2 192:50 256:70 384:210 trial=384 misses=2 tried=512", file.readText().trim())
        val given = TileChoice(256, timings = 1, tried = setOf(512, 384))
        choices.put("a", given)
        assertEquals(given, TileChoices(dir).get("a"))
        assertEquals("no trial written when none", "256 2147483647 0 1 tried=384 tried=512", file.readText().trim())
        val paced = TileChoice(384, 511, 0, 2, mapOf(384 to 231L), misses = 1, opens = 2, paces = mapOf(384 to 94L, 256 to 60L))
        choices.put("a", paced)
        assertEquals(paced, TileChoices(dir).get("a"))
        assertEquals("384 511 0 2 384:231 misses=1 opens=2 pace=256:60 pace=384:94", file.readText().trim())
        file.writeText("256 511 0 2 384:210 trial=384 opens=-1\n")
        assertEquals(TileChoice(), choices.get("a"))
        file.writeText("256 511 0 2 384:210 trial=384 misses=-1\n")
        assertEquals(TileChoice(), choices.get("a"))
        file.writeText("256 511 0 2 384:210\n")
        assertEquals("written before trials", TileChoice(256, 511, 0, 2, mapOf(384 to 210L)), choices.get("a"))
    }

    @Test
    fun aSizeGivenUpStaysGivenUpWhenAnotherSessionSaves() {
        val choices = TileChoices(tmp.newFolder())
        choices.put("a", TileChoice(256, timings = 1, trial = 384))
        val older = TileSlot(choices, "a")
        val newer = TileSlot(choices, "a")
        newer.save(newer.choice.trialFailed())
        assertEquals(TileChoice(256, timings = 1, tried = setOf(384)), choices.get("a"))
        older.retime()
        assertEquals(TileChoice(0, timings = 1, tried = setOf(384)), choices.get("a"))
        assertEquals(setOf(384), older.choice.tried)
    }

    @Test
    fun anotherSystemBuildKeepsItsOwnChoices() {
        val a = TileTuning.keyOf("model-a", "build-1")
        assertTrue(a != TileTuning.keyOf("model-a", "build-2"))
        assertTrue(a != TileTuning.keyOf("model-b", "build-1"))
        assertTrue("${TileTuning.VERSION}" in a)
    }

    @Test
    fun aSizeLeftTryingLowersTheCeiling() {
        assertEquals(TileChoice(0, 383, 0), TileChoice(384, Int.MAX_VALUE, 384).settled())
        assertEquals(TileChoice(256, 511, 0), TileChoice(256, Int.MAX_VALUE, 512).settled())
        assertEquals(TileChoice(256), TileChoice(256).settled())
        assertEquals(TileChoice(0, 255, 0), TileChoice(384, 511).below(256))
    }

    // ------------------------------------------------------------------ opening

    private val now = longArrayOf(0)

    private fun runtime(gpuMs: (Int) -> Long = ::lightMs, gpuModel: () -> FakeModel = { FakeModel() }) =
        FakeRuntime(make = { onGpu, _ -> if (onGpu) Clocked(gpuModel(), now, gpuMs) else FakeModel(onGpu = false) })

    private fun tuning(dir: File, candidates: List<Int> = TileSizing.CANDIDATES) = TileTuning(candidates, TileChoices(dir), "model-a")

    private fun open(runtime: FakeRuntime, tuning: TileTuning?) =
        Sessions.open(runtime, fakeFiles(tmp.root), threads = 4, tuning = tuning, clock = { now[0] })!!

    private fun gpuWidths(runtime: FakeRuntime) = (runtime.opened.last() as Clocked).widths

    /** What is kept for the model in fp16, less its tile times ([TileChoice.tileMs], [TileChoice.paces]). */
    private fun kept(dir: File) = keptTimes(dir).copy(tileMs = emptyMap(), paces = emptyMap())

    private fun keptTimes(dir: File) = TileChoices(dir).get("Test GPU|fp16|model-a")

    @Test
    fun aTunedModelTakesItsFastestSizeAndKeepsIt() {
        val dir = tmp.newFolder()
        val runtime = runtime()
        val s = open(runtime, tuning(dir))
        assertTrue(s.model.onGpu)
        assertEquals(384, s.size)
        assertEquals(TileChoice(384, timings = 1), kept(dir))
        assertEquals("the stop bound's view of each size", mapOf(192 to 42L, 256 to 60L, 384 to 97L, 512 to 185L), keptTimes(dir).tileMs)
        // Opened again: the kept size, checked, not timed again.
        val again = runtime()
        assertEquals(384, open(again, tuning(dir)).size)
        assertTrue(gpuWidths(again).all { it == 384 })
    }

    @Test
    fun aModelWithoutCandidatesBehavesAsToday() {
        val dir = tmp.newFolder()
        val plain = runtime()
        assertEquals(TileSizing.DEFAULT_MAX, open(plain, null).size)
        assertTrue("nothing timed", gpuWidths(plain).all { it == TileSizing.DEFAULT_MAX })
        val none = runtime()
        assertEquals(TileSizing.DEFAULT_MAX, open(none, tuning(dir, emptyList())).size)
        val capped = runtime()
        assertEquals(TileSizing.DEFAULT_MAX, open(capped, tuning(dir, listOf(128, 192))).size)
        assertTrue(gpuWidths(capped).all { it == TileSizing.DEFAULT_MAX })
        assertTrue("nothing kept", dir.listFiles()!!.isEmpty())
        assertFalse(open(runtime(), null).shrink())
    }

    @Test
    fun slowTilesKeepTheDefaultForTheStopBound() {
        val dir = tmp.newFolder()
        // 256 px tiles timed just past the bound: 192 px, and 256 px on trial (it could take a page through sooner).
        val s = open(runtime(gpuMs = { w -> if (w <= 192) 120 else TileTiming.TIMED_MS + 1 }), tuning(dir))
        assertEquals(192, s.size)
        assertEquals(TileChoice(192, timings = 1, trial = 256), kept(dir))
        assertFalse(s.shrink())
    }

    @Test
    fun aSizeThatFailsToRunFallsBackAndIsRemembered() {
        val dir = tmp.newFolder()
        val runtime = runtime(gpuModel = { FakeModel(failsAbove = 256) })
        val s = open(runtime, tuning(dir))
        assertTrue(s.model.onGpu)
        assertTrue("fp16 kept", s.fp16)
        assertEquals(256, s.size)
        assertEquals(TileChoice(256, 383, 0, 1), kept(dir))
        // Opened again: nothing past the ceiling is tried.
        val again = runtime(gpuModel = { FakeModel(failsAbove = 256) })
        assertEquals(256, open(again, tuning(dir)).size)
        assertTrue(gpuWidths(again).all { it <= 256 })
    }

    @Test
    fun aKeptSizeThatNoLongerRunsFallsBack() {
        val dir = tmp.newFolder()
        TileChoices(dir).put("Test GPU|fp16|model-a", TileChoice(512))
        val s = open(runtime(gpuModel = { FakeModel(failsAbove = 384) }), tuning(dir))
        assertEquals(384, s.size)
        assertEquals(TileChoice(384, 511, 0), kept(dir))
    }

    @Test
    fun aKeptSizePastTheGpuBufferFallsBackAndIsRemembered() {
        val dir = tmp.newFolder()
        TileChoices(dir).put("Test GPU|fp16|model-a", TileChoice(512))
        val s = open(runtime(gpuModel = { FakeModel(bufferAbove = 384) }), tuning(dir))
        assertEquals(384, s.size)
        assertEquals(TileChoice(384, 511, 0), kept(dir))
    }

    @Test
    fun aSizeTheAppEndedOnIsNotTriedAgain() {
        val dir = tmp.newFolder()
        TileChoices(dir).put("Test GPU|fp16|model-a", TileChoice(trying = 384))
        val runtime = runtime()
        val s = open(runtime, tuning(dir))
        assertEquals(256, s.size)
        assertTrue(gpuWidths(runtime).none { it >= 384 })
        assertEquals(TileChoice(256, 383, 0, 1), kept(dir))
    }

    @Test
    fun aCancelWhileTimingLowersNoCeiling() {
        val dir = tmp.newFolder()
        // Canceled while 384 px tiles, past the cap, are timed.
        var big = false
        val canceling = runtime(gpuMs = { w -> if (w >= 384) big = true; lightMs(w) })
        assertThrows(CancellationException::class.java) {
            Sessions.open(canceling, fakeFiles(tmp.root), threads = 4, tuning = tuning(dir), clock = { now[0] }, canceled = { big })
        }
        assertEquals(TileChoice(), kept(dir))
        val s = open(runtime(), tuning(dir))
        assertEquals("the largest sizes still tried", 384, s.size)
        assertEquals(Int.MAX_VALUE, kept(dir).ceiling)
    }

    @Test
    fun aSizeWhoseCheckFailsGivesWayToTheNext() {
        val dir = tmp.newFolder()
        // Wrong output on tiles wider than 256, as a feature map past a GPU buffer gives: seams and the CPU's check catch it.
        val s = open(runtime(gpuModel = { FakeModel(breaksAbove = 256) }), tuning(dir))
        assertEquals(256, s.size)
        assertEquals(TileChoice(256, timings = 1), kept(dir))
    }

    @Test
    fun aSessionInATunedSizeShrinksAfterAFailure() {
        val dir = tmp.newFolder()
        val s = open(runtime(), tuning(dir))
        assertEquals(384, s.size)
        assertTrue(s.shrink())
        assertEquals(TileChoice(0, 383, 0, 1), kept(dir))
        assertEquals("timed again below the ceiling", 256, open(runtime(), tuning(dir)).size)
        assertNull(dir.listFiles()!!.firstOrNull { it.name.endsWith(".tmp") })
    }

    @Test
    fun aChoiceTimedWhileSlowIsTimedAgainOncePagesAreFaster() {
        val dir = tmp.newFolder()
        // Slow when first opened: 256 px past the spike bound (not on trial), so 192 px.
        val slow = open(runtime(gpuMs = { w -> if (w <= 192) 120 else 320 }), tuning(dir))
        assertEquals(192, slow.size)
        // A page at 120 ms a tile leaves no room; one at 42 ms does.
        slow.heard(RunStats(8, 70, LongArray(8) { 120 }, 1000))
        assertEquals(TileChoice(192, timings = 1), kept(dir))
        slow.heard(RunStats(8, 70, LongArray(8) { 42 }, 400))
        assertEquals(TileChoice(0, timings = 1), kept(dir))
        assertEquals("timed again, now fast", 384, open(runtime(), tuning(dir)).size)
        assertEquals(TileChoice(384, timings = 2), kept(dir))
        // Timed at most three times in all.
        TileChoices(dir).put("Test GPU|fp16|model-a", TileChoice(192, timings = TileTiming.MAX_TIMINGS))
        val done = open(runtime(), tuning(dir))
        assertEquals(192, done.size)
        done.heard(RunStats(8, 70, LongArray(8) { 42 }, 400))
        assertEquals(TileChoice(192, timings = TileTiming.MAX_TIMINGS), kept(dir))
    }

    @Test
    fun aPrecisionWhereNoSizePassesIsTimedOnce() {
        val dir = tmp.newFolder()
        // fp16 seams show at every size and margin: fp32 runs.
        val noisy = { FakeRuntime(make = { onGpu, half -> if (onGpu) Clocked(FakeModel(edgeNoise = half), now, ::lightMs) else FakeModel(onGpu = false) }) }
        val first = noisy()
        val s = open(first, tuning(dir))
        assertFalse(s.fp16)
        assertEquals(384, s.size)
        assertEquals(TileChoice(TileChoice.NONE, timings = 1), kept(dir))
        assertTrue("fp16 timed", 512 in (first.opened[1] as Clocked).widths)
        // Opened again: fp16 checked at the usual sizes, not timed; fp32 at its kept size.
        val again = noisy()
        assertEquals(384, open(again, tuning(dir)).size)
        assertFalse(512 in (again.opened[1] as Clocked).widths)
        assertEquals(TileChoice(TileChoice.NONE, timings = 1), kept(dir))
    }

    @Test
    fun sizesTimedAsOftenAsMayBeAreNotTimedAgain() {
        val dir = tmp.newFolder()
        // Shrunk after its last timing: no choice, no timings left.
        TileChoices(dir).put("Test GPU|fp16|model-a", TileChoice(0, 383, 0, TileTiming.MAX_TIMINGS))
        val runtime = runtime()
        assertEquals(TileSizing.DEFAULT_MAX, open(runtime, tuning(dir)).size)
        assertTrue(gpuWidths(runtime).all { it == TileSizing.DEFAULT_MAX })
        assertEquals(TileChoice(TileSizing.DEFAULT_MAX, 383, 0, TileTiming.MAX_TIMINGS), kept(dir))
    }

    @Test
    fun aSizeThatLostOnCostIsNotTimedAgainForFastPages() {
        val dir = tmp.newFolder()
        // 256 px tiles end in time but cost more per pixel than 192 px ones; 384 px ones end past the spike bound.
        val s = open(runtime(gpuMs = { w -> if (w <= 192) 42 else if (w <= 256) 100 else 400 }), tuning(dir))
        assertEquals(192, s.size)
        repeat(3) { s.heard(RunStats(8, 70, LongArray(8) { 42 }, 400)) }
        assertEquals(TileChoice(192, timings = 1), kept(dir))
    }

    @Test
    fun tilesTooSlowForSeveralPagesAreTimedAgain() {
        val dir = tmp.newFolder()
        val s = open(runtime(), tuning(dir))
        assertEquals(384, s.size)
        val slow = RunStats(8, 70, LongArray(8) { TileTiming.TILE_MS * TileTiming.SPIKE + 20 }, 3000)
        val usual = RunStats(8, 70, LongArray(8) { 97 }, 800)
        // Slow pages not in a row do not count.
        repeat(TileTiming.SLOW_PAGES - 1) { s.heard(slow) }
        s.heard(usual)
        repeat(TileTiming.SLOW_PAGES - 1) { s.heard(slow) }
        assertEquals(TileChoice(384, timings = 1), kept(dir))
        s.heard(slow)
        assertEquals(TileChoice(0, timings = 1), kept(dir))
    }

    @Test
    fun eachPrecisionKeepsItsOwnChoice() {
        val dir = tmp.newFolder()
        val runtime = FakeRuntime(
            gpu = GpuInfo("Test GPU", 2048, Fp16Modes.NONE, Long.MAX_VALUE),
            make = { onGpu, _ -> if (onGpu) Clocked(FakeModel(), now, ::lightMs) else FakeModel(onGpu = false) }
        )
        assertEquals(384, open(runtime, tuning(dir)).size)
        assertEquals(TileChoice(384, timings = 1), TileChoices(dir).get("Test GPU|fp32|model-a").copy(tileMs = emptyMap()))
        assertEquals(TileChoice(), kept(dir))
    }
    // ------------------------------------------------------------------ sizes on trial

    /** Tile times whose timing picks 256 px and puts 384 px on trial: 210 ms, past the timed bound, though 150 ms would win. */
    private fun trialMs(width: Int): Long = when {
        width <= 192 -> 50
        width <= 256 -> 70
        width <= 384 -> 210
        else -> 400
    }

    /** A page's run whose tiles past the first took [ms] each. */
    private fun page(ms: Long) = RunStats(8, 15, LongArray(8) { if (it == 0) 400 else ms }, 2000)

    /** Opened once with [trialMs]: 256 px chosen, 384 px on trial. */
    private fun timedWithTrial(dir: File): Session {
        val s = open(runtime(::trialMs), tuning(dir))
        assertEquals(256, s.size)
        assertEquals(TileChoice(256, timings = 1, trial = 384), kept(dir))
        assertEquals(210L, keptTimes(dir).tileMs[384])
        return s
    }

    @Test
    fun aTrialPageThatEndsItsTilesInTimeKeepsTheSize() {
        val dir = tmp.newFolder()
        val first = timedWithTrial(dir)
        // Pages at 256 px fast enough for 384 px: the trial answers that, not a new timing.
        first.heard(page(60))
        assertEquals(TileChoice(256, timings = 1, trial = 384), kept(dir))
        assertEquals("the page's pace kept", 60L, keptTimes(dir).paces[256])
        val trial = runtime(::trialMs)
        val s = open(trial, tuning(dir))
        assertEquals("the next open runs pages in the trial size", 384, s.size)
        assertTrue(gpuWidths(trial).all { it == 384 })
        s.heard(RunStats(3, 15, longArrayOf(400, 90, 90), 600))
        assertEquals("too few tiles say nothing", TileChoice(256, timings = 1, trial = 384, opens = 1), kept(dir))
        s.heard(page(96))
        assertEquals(TileChoice(384, timings = 1), kept(dir))
        assertEquals("the page's tile time", 96L, keptTimes(dir).tileMs[384])
        s.heard(page(400))
        assertEquals("judged once", TileChoice(384, timings = 1), kept(dir))
        val later = runtime(::trialMs)
        assertEquals(384, open(later, tuning(dir)).size)
        assertTrue(gpuWidths(later).all { it == 384 })
        assertEquals(TileChoice(384, timings = 1), kept(dir))
        // Timed again later (pages too slow, a new OS build): it may go on trial again.
        TileSlot(TileChoices(dir), "Test GPU|fp16|model-a").retime()
        assertEquals(256, open(runtime(::trialMs), tuning(dir)).size)
        assertEquals(TileChoice(256, timings = 2, trial = 384), kept(dir))
    }

    @Test
    fun trialPagesThatMissGiveTheSizeUpForGood() {
        val dir = tmp.newFolder()
        timedWithTrial(dir)
        val s = open(runtime(::trialMs), tuning(dir))
        assertEquals(384, s.size)
        s.heard(page(TileTiming.TILE_MS + 10))
        assertEquals(TileChoice(256, timings = 1, trial = 384, misses = 1, opens = 1), kept(dir))
        // Misses count across opens.
        val again = open(runtime(::trialMs), tuning(dir))
        assertEquals(384, again.size)
        repeat(TileTiming.TRIAL_PAGES - 2) { again.heard(page(160)) }
        assertEquals(TileChoice(256, timings = 1, trial = 384, misses = TileTiming.TRIAL_PAGES - 1, opens = 2), kept(dir))
        again.heard(page(160))
        assertEquals(TileChoice(256, timings = 1, tried = setOf(384)), kept(dir))
        again.heard(page(96))
        assertEquals("given up: later pages say nothing", TileChoice(256, timings = 1, tried = setOf(384)), kept(dir))
        val back = runtime(::trialMs)
        val backAt = open(back, tuning(dir))
        assertEquals(256, backAt.size)
        assertTrue("not tried again", gpuWidths(back).none { it > 256 })
        // Pages with room for 384 px (60 ms x 2.25) do not have it timed again; 512 px, the next not given up, has none.
        backAt.heard(page(60))
        assertEquals(TileChoice(256, timings = 1, tried = setOf(384)), kept(dir))
        // Timed again: 384 px is still past the bound, and not put on trial again.
        TileSlot(TileChoices(dir), "Test GPU|fp16|model-a").retime()
        val retimed = runtime(::trialMs)
        assertEquals(256, open(retimed, tuning(dir)).size)
        assertTrue("timed", 384 in gpuWidths(retimed))
        assertEquals(TileChoice(256, timings = 2, tried = setOf(384)), kept(dir))
    }

    @Test
    fun aTrialWhoseCheckFailsIsGivenUp() {
        val dir = tmp.newFolder()
        timedWithTrial(dir)
        val s = open(runtime(::trialMs, gpuModel = { FakeModel(breaksAbove = 256) }), tuning(dir))
        assertEquals(256, s.size)
        assertEquals(TileChoice(256, timings = 1, tried = setOf(384)), kept(dir))
    }

    @Test
    fun aTrialThatFailsToRunIsGivenUpBelowTheCeiling() {
        val dir = tmp.newFolder()
        timedWithTrial(dir)
        assertEquals(256, open(runtime(::trialMs, gpuModel = { FakeModel(failsAbove = 256) }), tuning(dir)).size)
        assertEquals(TileChoice(256, 383, 0, 1), kept(dir))
        val next = runtime(::trialMs)
        assertEquals(256, open(next, tuning(dir)).size)
        assertTrue(gpuWidths(next).none { it > 256 })
        val buffer = tmp.newFolder()
        timedWithTrial(buffer)
        assertEquals(256, open(runtime(::trialMs, gpuModel = { FakeModel(bufferAbove = 256) }), tuning(buffer)).size)
        assertEquals(TileChoice(256, 383, 0, 1), kept(buffer))
    }

    @Test
    fun aShrinkDuringATrialKeepsTheChosenSize() {
        val dir = tmp.newFolder()
        timedWithTrial(dir)
        val s = open(runtime(::trialMs), tuning(dir))
        assertEquals(384, s.size)
        assertTrue(s.shrink())
        assertEquals(TileChoice(256, 383, 0, 1), kept(dir))
        s.heard(page(96))
        assertEquals("pages after it say nothing", TileChoice(256, 383, 0, 1), kept(dir))
        val next = runtime(::trialMs)
        assertEquals(256, open(next, tuning(dir)).size)
        assertTrue(gpuWidths(next).none { it > 256 })
    }

    @Test
    fun aSizeGivenUpIsNotTakenWhenTimedWithinTheBoundAgain() {
        val dir = tmp.newFolder()
        timedWithTrial(dir)
        val s = open(runtime(::trialMs), tuning(dir))
        repeat(TileTiming.TRIAL_PAGES) { s.heard(page(160)) }
        assertEquals(TileChoice(256, timings = 1, tried = setOf(384)), kept(dir))
        // Timed again with 384 px now at 150 ms: it would take a page through sooner (15 x 150 against 35 x 70), but its pages gave it up.
        TileSlot(TileChoices(dir), "Test GPU|fp16|model-a").retime()
        val retimed = runtime({ w -> if (w in 257..384) TileTiming.TILE_MS else trialMs(w) })
        assertEquals(256, open(retimed, tuning(dir)).size)
        assertEquals(TileChoice(256, timings = 2, tried = setOf(384)), kept(dir))
    }

    @Test
    fun aChoiceTimedPastThePagesBoundIsKeptOrGivenUpByItsPages() {
        val dir = tmp.newFolder()
        // 384 px timed at 188 ms: within the timed bound, past the pages'; 512 px estimated past 300 ms, not timed.
        val first = runtime({ w -> if (w <= 192) 90 else if (w <= 256) 110 else if (w <= 384) 188 else 400 })
        val s = open(first, tuning(dir))
        assertEquals(384, s.size)
        assertFalse("512 px not timed", 512 in gpuWidths(first))
        assertEquals(TileChoice(384, timings = 1), kept(dir))
        assertTrue(keptTimes(dir).proving)
        // Its first page ends its tiles within 150 ms: kept, at the page's time.
        s.heard(page(80))
        assertEquals(80L, keptTimes(dir).tileMs[384])
        assertFalse(keptTimes(dir).proving)
        // The next has room for 512 px (80 ms x 1.78 = 142): timed again, and 512 px at 170 ms is taken.
        s.heard(page(80))
        assertEquals(TileChoice(0, timings = 1), kept(dir))
        val slowly = { w: Int -> if (w <= 192) 41L else if (w <= 256) 119L else if (w <= 384) 231L else 170L }
        val big = open(runtime(slowly), tuning(dir))
        assertEquals(512, big.size)
        assertEquals(TileChoice(512, timings = 2), kept(dir))
        // Its pages run its tiles at 205 ms: after three it is given up, for 384 px, which its pages ran at 80 ms.
        repeat(TileTiming.TRIAL_PAGES - 1) { big.heard(page(205)) }
        assertEquals(TileChoice(512, timings = 2, misses = TileTiming.TRIAL_PAGES - 1), kept(dir))
        big.heard(page(205))
        assertEquals(TileChoice(384, timings = 2, tried = setOf(512)), kept(dir))
        big.heard(page(205))
        assertEquals("given up: later pages say nothing", TileChoice(384, timings = 2, tried = setOf(512)), kept(dir))
        // Next open: 384 px, untimed; timed at 231 ms, it proves itself on its pages; 512 px is not timed again for pages with room for it.
        val back = runtime(slowly)
        val again = open(back, tuning(dir))
        assertEquals(384, again.size)
        assertTrue(gpuWidths(back).all { it == 384 })
        assertTrue(keptTimes(dir).proving)
        again.heard(page(94))
        again.heard(page(60))
        assertEquals(TileChoice(384, timings = 2, tried = setOf(512)), kept(dir))
        assertEquals(94L, keptTimes(dir).tileMs[384])
    }

    @Test
    fun aChoiceGivenUpWithNoSmallerSizeInTimeIsTimedAgain() {
        val dir = tmp.newFolder()
        // Every size past the pages' bound; 256 px the fastest page, within the timed one.
        val s = open(runtime({ w -> if (w <= 192) 155 else if (w <= 256) 160 else 400 }), tuning(dir))
        assertEquals(256, s.size)
        repeat(TileTiming.TRIAL_PAGES) { s.heard(page(170)) }
        assertEquals(TileChoice(0, timings = 1, tried = setOf(256)), kept(dir))
        assertEquals("timed again: 256 px left out", 192, open(runtime({ w -> if (w <= 192) 155 else if (w <= 256) 160 else 400 }), tuning(dir)).size)
        assertEquals(TileChoice(192, timings = 2, tried = setOf(256)), kept(dir))
    }

    @Test
    fun aTrialShortOfMemoryWaitsForALaterOpen() {
        val dir = tmp.newFolder()
        timedWithTrial(dir)
        // 200 MB: 384 px tiles (about 226 MB by the estimate) do not fit.
        val low = runtime(::trialMs)
        val s = Sessions.open(low, fakeFiles(tmp.root), threads = 4, memoryBytes = 200L shl 20, tuning = tuning(dir), clock = { now[0] })!!
        assertEquals(256, s.size)
        assertTrue(gpuWidths(low).none { it > 256 })
        assertEquals(TileChoice(256, timings = 1, trial = 384), kept(dir))
        val full = runtime(::trialMs)
        assertEquals("run at the next open with the memory", 384, open(full, tuning(dir)).size)
        assertEquals(TileChoice(256, timings = 1, trial = 384, opens = 1), kept(dir))
    }

    @Test
    fun aTrialHoldingMoreThanTheBudgetWaitsForALaterOpen() {
        val dir = tmp.newFolder()
        // 3,000 bytes a pixel: 384 px tiles hold 442 MB, within 512 MB, past 300.
        val heavy = { FakeModel(bytesPerPixel = 3000) }
        assertEquals(256, open(runtime(::trialMs, heavy), tuning(dir)).size)
        assertEquals(TileChoice(256, timings = 1, trial = 384), kept(dir))
        val low = runtime(::trialMs, heavy)
        val s = Sessions.open(low, fakeFiles(tmp.root), threads = 4, memoryBytes = 300L shl 20, tuning = tuning(dir), clock = { now[0] })!!
        assertEquals(256, s.size)
        assertTrue("checked, over the budget", 384 in gpuWidths(low))
        assertEquals(TileChoice(256, timings = 1, trial = 384), kept(dir))
        assertEquals(384, open(runtime(::trialMs, heavy), tuning(dir)).size)
    }

    @Test
    fun aTrialThatFailsAtOrBelowTheCapIsGivenUpAndTheCeilingStays() {
        // Tiles up to 384 px without tuning; 512 px may be chosen, so the sizes are timed.
        fun openAt(rt: FakeRuntime, dir: File) = Sessions.open(rt, fakeFiles(tmp.root), threads = 4, maxTile = 384, tuning = tuning(dir), clock = { now[0] })!!
        for (failing in listOf({ FakeModel(bufferAbove = 256) }, { FakeModel(failsAbove = 256) })) {
            val dir = tmp.newFolder()
            assertEquals(256, openAt(runtime(::trialMs), dir).size)
            assertEquals(TileChoice(256, timings = 1, trial = 384), kept(dir))
            val s = openAt(runtime(::trialMs, failing), dir)
            assertTrue("fp16 kept", s.fp16)
            assertEquals(256, s.size)
            assertEquals(TileChoice(256, timings = 1, tried = setOf(384)), kept(dir))
        }
    }

    @Test
    fun aTrialUndecidedAfterSeveralOpensIsDropped() {
        val dir = tmp.newFolder()
        timedWithTrial(dir)
        repeat(TileTiming.TRIAL_OPENS) { n ->
            val s = open(runtime(::trialMs), tuning(dir))
            assertEquals(384, s.size)
            // Pages too small for a pace.
            s.heard(RunStats(3, 15, longArrayOf(400, 90, 90), 600))
            assertEquals(TileChoice(256, timings = 1, trial = 384, opens = n + 1), kept(dir))
        }
        val last = runtime(::trialMs)
        assertEquals(256, open(last, tuning(dir)).size)
        assertTrue(gpuWidths(last).none { it > 256 })
        assertEquals("dropped, not given up", TileChoice(256, timings = 1), kept(dir))
    }

    @Test
    fun aTrialThatPassesHandsItsSessionToTheChoicesHearing() {
        val dir = tmp.newFolder()
        timedWithTrial(dir)
        val s = open(runtime(::trialMs), tuning(dir))
        s.heard(page(96))
        assertEquals(TileChoice(384, timings = 1), kept(dir))
        // Its next page has room for 512 px (50 ms x 1.78 = 89), left out at 400 ms: timed again.
        s.heard(page(50))
        assertEquals(TileChoice(0, timings = 1), kept(dir))
    }
}
