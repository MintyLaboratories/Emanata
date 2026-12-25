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
import kotlin.random.Random

/** Tile sizes chosen per model and device: the screen, pages' exploration and choice, the timing, what is kept, and how opening uses them. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TileTuningTest {
    @get:Rule
    val tmp = TemporaryFolder()

    /** A size's timing with one tile per window, the windows' times [ms]. */
    private fun timing(size: Int, vararg ms: Long, peak: Long = 0) = TileTiming.Timing(size, ms.map { listOf(it) }, peakBytes = peak)

    /** Counted pages at tile paces [pace], each taking its pace per tile in all. */
    private fun pp(vararg pace: Long) = pace.map { PagePace(it, it * 1000) }

    /** [TileTiming.heard] for a page whose time per tile is its tile [pace]. */
    private fun TileTiming.heard(c: TileChoice, size: Int, pace: Long, g: Geometry, available: Collection<Int>) = heard(c, size, PagePace(pace, pace * 1000), g, available)

    private val bound = TileTiming.TILE_MS
    private val spike = TileTiming.SCREEN_MS

    @Test
    fun theBoundsArePagesTwoHundredMsAndTheScreensThreeHundred() {
        assertEquals(200L, TileTiming.TILE_MS)
        assertEquals(300L, TileTiming.SCREEN_MS)
        assertEquals(450L, TileTiming.SKIP_MS)
        assertEquals("shader chains keep theirs", 150L, ShaderSessions.TILE_MS)
    }

    // ------------------------------------------------------------------ the screen

    @Test
    fun theScreenLetsThroughWhatAPageMayMeetAndDoesNotRank() {
        val g = Geometry(2, 0, 8)
        // 8x32 in bench sessions: 384 px timed at 188-231 ms ran about 96 ms in pages; such a timing does not rule it out.
        assertEquals(listOf(192, 256, 384, 512), TileTiming.screen(listOf(timing(512, 200), timing(384, 231), timing(256, 119), timing(192, 41)), g))
        assertEquals("at the spike bound", listOf(192, 512), TileTiming.screen(listOf(timing(192, 37), timing(512, 100, spike)), g))
        assertEquals("past it", listOf(192), TileTiming.screen(listOf(timing(192, 37), timing(512, 100, spike + 1)), g))
        // One tile past it among the timed ones: the tile's time, not its worst, is screened.
        val spiking = TileTiming.Timing(512, listOf(listOf(100L, 100L, spike + 1), listOf(100L, 100L, 100L)))
        assertEquals(listOf(192, 512), TileTiming.screen(listOf(timing(192, 37), spiking), g))
        assertEquals("failed", listOf(192), TileTiming.screen(listOf(timing(192, 37), TileTiming.Timing(512, emptyList(), failed = true)), g))
        assertEquals("over the memory budget", listOf(192), TileTiming.screen(listOf(timing(192, 37, peak = 10), timing(384, 80, peak = 101)), g, budgetBytes = 100))
        assertEquals("no core left at the margin", listOf(192), TileTiming.screen(listOf(timing(192, 37), timing(16, 1)), g))
        assertTrue(TileTiming.screen(emptyList(), g).isEmpty())
    }

    @Test
    fun pagesExploreTheDefaultSizeFirstThenTheOthersSmallestFirst() {
        assertEquals(listOf(192, 256, 384, 512), TileTiming.order(listOf(512, 192, 384, 256), 192))
        assertEquals(listOf(256, 192, 384), TileTiming.order(listOf(192, 384, 256), 256))
        assertEquals("the default not screened", listOf(256, 384), TileTiming.order(listOf(384, 256), 192))
        assertTrue(TileTiming.order(emptyList(), 192).isEmpty())
    }

    // ------------------------------------------------------------------ pages: pace, exploration, choice

    @Test
    fun aPagesPaceIsItsLaterTilesMedianAndAPageTimeComparesSizes() {
        assertEquals(60L, TileTiming.pace(RunStats(6, 6, longArrayOf(300, 60, 61, 59, 60, 90), 700)))
        assertEquals("the first tile, the GPU's warm-up, left out", 20L, TileTiming.pace(RunStats(4, 4, longArrayOf(900, 20, 20, 20), 960)))
        assertNull("too few tiles past the first", TileTiming.pace(RunStats(3, 3, longArrayOf(300, 10, 10), 320)))
        assertNull("tiles not run", TileTiming.pace(RunStats(2, 70, longArrayOf(300, 10), 310)))
        val g = Geometry(2, 0, 9)
        // A 1000 x 1500 page takes 15 tiles of 384 px and 12 of 512: a size cheaper per pixel can make a slower page.
        assertEquals(15, TileTiming.tilesFor(TileTiming.PAGE, 384, g))
        assertEquals(TilePlan.tiles(1000, 1500, 512, g).size, TileTiming.tilesFor(TileTiming.PAGE, 512, g))
        assertEquals(1050L, TileTiming.pageMs(70, 384, g))
        assertEquals(118L * TileTiming.tilesFor(TileTiming.PAGE, 512, g), TileTiming.pageMs(118, 512, g))
        assertEquals("a page 512 px tiles cover in 2 x 3", 6 * 118L, TileTiming.pageMs(118, 512, g, Dims(976, 1464)))
        // A size's pace in pages: the median of its counted pages', of two their mean.
        assertEquals(95L, TileChoice(pages = mapOf(384 to pp(90L, 100L))).pace(384))
        assertEquals(100L, TileChoice(pages = mapOf(384 to pp(140L, 90L, 100L))).pace(384))
        assertEquals(90L, TileChoice(pages = mapOf(384 to pp(90L))).pace(384))
        assertNull(TileChoice(pages = mapOf(384 to pp(90L))).pace(512))
    }

    /** A choice whose pages explored [paces] (two pages each at that pace), in [order]. */
    private fun explored(paces: Map<Int, Long>, order: List<Int> = paces.keys.sorted(), dropped: Set<Int> = emptySet()) =
        TileChoice(order = order, pages = paces.mapValues { pp(it.value, it.value) }, dropped = dropped)

    @Test
    fun pagesChooseTheSizeThatTakesAPageThroughSoonestWithinTheBound() {
        val g = Geometry(2, 0, 9)
        // 8x32's bench pages: 192 px 49 ms (54 tiles), 256 px 95 (35), 384 px 96 (15), 512 px 191 (12).
        val cunny = explored(mapOf(192 to 49L, 256 to 95L, 384 to 96L, 512 to 191L))
        assertEquals(384, TileTiming.commit(cunny, g))
        // 512 px at 118 ms (12 tiles: 1,416 ms) against 384 px at 70 (15: 1,050 ms).
        assertEquals(384, TileTiming.commit(explored(mapOf(384 to 70L, 512 to 118L)), g))
        assertEquals(512, TileTiming.commit(explored(mapOf(384 to 70L, 512 to 80L)), g))
        // The bound is held to pages: 512 px faster a page, but its tiles past it.
        assertEquals(384, TileTiming.commit(explored(mapOf(384 to 170L, 512 to bound + 1)), g))
        assertEquals("at the bound", 512, TileTiming.commit(explored(mapOf(384 to 170L, 512 to bound)), g))
        // Page times within 5 % go to the smaller size: 24 tiles of 256 px against 6 of 512 on a 1x model without margin.
        val plain = Geometry(1, 0, 0)
        assertEquals(256, TileTiming.commit(explored(mapOf(256 to 32L, 512 to 134L)), plain))
        assertEquals(512, TileTiming.commit(explored(mapOf(256 to 32L, 512 to 115L)), plain))
        // None within the bound: the smallest, dropped or not.
        assertEquals(256, TileTiming.commit(explored(mapOf(256 to bound + 10, 384 to bound + 50)), g))
        assertEquals(256, TileTiming.commit(explored(mapOf(256 to 400L, 384 to bound + 50), dropped = setOf(256)), g))
        // Only sizes explored count: one page, or dropped, is not enough to be chosen.
        assertEquals(384, TileTiming.commit(TileChoice(order = listOf(384, 512), pages = mapOf(384 to pp(140L, 140L), 512 to pp(40L))), g))
        assertEquals(384, TileTiming.commit(explored(mapOf(384 to 140L, 512 to 40L), dropped = setOf(512)), g))
        assertEquals("among those a session may run", 384, TileTiming.commit(explored(mapOf(384 to 140L, 512 to 40L)), g, among = listOf(192, 384)))
        assertEquals("no sizes", 0, TileTiming.commit(TileChoice(), g))
        // Pages compare by their time per tile with all between tiles, not the tiles' median alone: CuNNy 4x12 in a bench session,
        // 192 px tiles at 22 ms (1,188 ms a page, within 5 % of 384 px's 1,140) took 23.4 ms each in all, 384 px ones 74.3.
        val m7 = Geometry(2, 0, 7)
        val cunny4x12 = TileChoice(order = listOf(192, 384), pages = mapOf(192 to List(2) { PagePace(22, 23_400) }, 384 to List(2) { PagePace(76, 74_300) }))
        assertEquals(54, TileTiming.tilesFor(TileTiming.PAGE, 192, m7))
        assertEquals(15, TileTiming.tilesFor(TileTiming.PAGE, 384, m7))
        assertEquals(384, TileTiming.commit(cunny4x12, m7))
        assertEquals(1263L, TileTiming.pageMsOf(cunny4x12, 192, m7))
        // Each size's page at its own margin.
        val wide384 = TileChoice(order = listOf(192, 384), pages = mapOf(192 to pp(22, 22), 384 to pp(70, 70)))
        assertEquals(384, TileTiming.commit(wide384, m7))
        assertEquals("384 px at a margin of 40: more tiles", 192, TileTiming.commit(wide384, { s -> if (s == 384) Geometry(2, 0, 40) else m7 }))
        // A size not checked at this open: at the margin its pages ran at, when they say.
        val ranWide = wide384.copy(pages = wide384.pages + (384 to List(2) { PagePace(70, 70_000, 40) }))
        assertEquals(40, ranWide.margin(384))
        assertNull(ranWide.margin(192))
        assertEquals(Geometry(2, 0, 40), TileTiming.atMargin(ranWide, 384, m7))
        assertEquals("no margin kept", m7, TileTiming.atMargin(ranWide, 192, m7))
        assertEquals(192, TileTiming.commit(ranWide, { s -> TileTiming.atMargin(ranWide, s, m7) }))
        assertEquals(70L * TileTiming.tilesFor(TileTiming.PAGE, 384, Geometry(2, 0, 40)), TileTiming.pageMsOf(ranWide, 384, TileTiming.atMargin(ranWide, 384, m7)))
    }

    @Test
    fun theChoiceIsTheOneAnExhaustiveSearchFinds() {
        val random = Random(383)
        val sizes = TileSizing.CANDIDATES
        repeat(2000) {
            val g = Geometry(2, 0, random.nextInt(0, 24))
            // Three pages per size at random paces, some past the bound, some past the spike; the third counts when the first two disagree.
            val pages = sizes.associateWith { s -> List(TileTiming.EXPLORE_PAGES + 1) { random.nextLong(5, 350) * s / 256 }.map { PagePace(it, it * random.nextLong(900, 1400)) } }
            var c = TileChoice(order = TileTiming.order(sizes, 192))
            var n = 0
            while (c.size == 0) {
                val s = c.next(sizes)
                c = TileTiming.heard(c, s, pages.getValue(s)[c.pages[s]?.size ?: 0], g, sizes)
                n++
            }
            // The oracle: every size whose first page was not past the spike and whose pages' median pace is within the bound
            // (two pages, or three when the first two's times per tile differ past 15 %), each page time; the smallest of
            // those within 5 % of the least; else the smallest size.
            val kept = sizes.filter { pages.getValue(it)[0].pace <= spike }
            fun counted(s: Int) = pages.getValue(s).let { p -> if (Math.abs(p[0].wallUs - p[1].wallUs) <= minOf(p[0].wallUs, p[1].wallUs) * 0.15) p.take(2) else p }
            fun mid(v: List<Long>) = v.sorted().let { (it[(it.size - 1) / 2] + it[it.size / 2]) / 2 }
            val mean = kept.associateWith { mid(counted(it).map { p -> p.pace }) }
            val wall = kept.associateWith { mid(counted(it).map { p -> p.wallUs }) }
            val cost = kept.filter { mean.getValue(it) <= bound }.associateWith { wall.getValue(it) * TileTiming.tilesFor(TileTiming.PAGE, it, g) / 1000 }
            val best = cost.values.minOrNull()
            val oracle = if (best == null) sizes.min() else cost.filter { (_, ms) -> ms <= best * (1 + TileTiming.TIE) }.keys.min()
            assertEquals("paces $pages, margin ${g.margin}", oracle, c.size)
            assertEquals("a dropped size takes one page", sizes.sumOf { if (it in kept) counted(it).size else 1 }, n)
        }
    }

    @Test
    fun onlyTheSizeExploredNextCountsAndASizeFarPastTheBoundIsDroppedAtOnce() {
        val g = Geometry(2, 0, 9)
        val all = listOf(192, 256, 384, 512)
        var c = TileChoice(order = all)
        assertTrue(c.exploring)
        assertEquals(192, c.next(all))
        assertEquals("another size's page says nothing", c, TileTiming.heard(c, 384, 90, g, all))
        c = TileTiming.heard(c, 192, 49, g, all)
        assertEquals(mapOf(192 to pp(49L)), c.pages)
        c = TileTiming.heard(c, 192, 51, g, all)
        assertEquals(256, c.next(all))
        // 256 px's first counted page past the spike bound: dropped, no second page.
        c = TileTiming.heard(c, 256, spike + 1, g, all)
        assertEquals(setOf(256), c.dropped)
        assertEquals(384, c.next(all))
        // At the spike bound it stays, for its second page.
        c = TileTiming.heard(c, 384, spike, g, all)
        assertEquals(384, c.next(all))
        c = TileTiming.heard(c, 384, 90, g, all)
        // Its two pages disagree: a third.
        assertEquals(384, c.next(all))
        c = TileTiming.heard(c, 384, spike, g, all)
        assertEquals(mapOf(192 to pp(49L, 51L), 256 to pp(spike + 1), 384 to pp(spike, 90L, spike)), c.pages)
        // A later page past the spike does not drop: only the first counted one.
        c = TileTiming.heard(c, 512, 191, g, all)
        assertEquals(0, c.size)
        c = TileTiming.heard(c, 512, spike + 5, g, all)
        assertEquals(0, c.size)
        c = TileTiming.heard(c, 512, spike + 5, g, all)
        assertEquals(setOf(256), c.dropped)
        assertEquals("all explored: 192 px, the only one within the bound", 192, c.size)
        assertFalse(c.exploring)
        // A size a session may not run waits: the others are explored, and nothing is chosen while it waits.
        val two = listOf(192, 384)
        val partial = TileTiming.heard(TileTiming.heard(TileChoice(order = listOf(192, 384, 512)), 192, 40, g, two), 192, 40, g, two)
        assertEquals(384, partial.next(two))
        val done = TileTiming.heard(TileTiming.heard(partial, 384, 80, g, two), 384, 80, g, two)
        assertEquals(0, done.size)
        assertTrue(done.exploring)
        assertEquals("the session runs the best explored so far", 384, TileTiming.sizeToRun(done, g, two, 192))
        assertEquals("its pages count for nothing", done, TileTiming.heard(done, 384, 80, g, two))
        // A later session that may run it explores it, then chooses.
        val all3 = listOf(192, 384, 512)
        assertEquals(512, TileTiming.sizeToRun(done, g, all3, 192))
        val after = TileTiming.heard(TileTiming.heard(done, 512, 90, g, all3), 512, 90, g, all3)
        assertEquals("12 tiles of 512 px at 90 ms against 15 of 384 at 80", 512, after.size)
    }

    @Test
    fun twoExploredPagesThatDisagreeTakeAThird() {
        val g = Geometry(2, 0, 5)
        val all = listOf(192, 384)
        // CuNNy faster in a bench session: one 192 px page at 10 ms tiles among pages at 16; 384 px pages at 52 and 47 ms.
        var c = TileChoice(order = all)
        c = TileTiming.heard(c, 192, PagePace(16, 15_700), { g }, all)
        c = TileTiming.heard(c, 192, PagePace(10, 10_800), { g }, all)
        assertEquals("15.7 against 10.8 µs a tile: a third page", 3, c.needs(192))
        assertFalse(c.explored(192))
        assertEquals(192, c.next(all))
        c = TileTiming.heard(c, 192, PagePace(16, 15_900), { g }, all)
        assertTrue(c.explored(192))
        assertEquals("the median of three", 15_700L, c.wallUs(192))
        c = TileTiming.heard(c, 384, PagePace(52, 52_000), { g }, all)
        c = TileTiming.heard(c, 384, PagePace(47, 47_100), { g }, all)
        assertEquals("within 15 %: two pages", 2, c.needs(384))
        assertEquals(384, c.size)
        assertTrue(TileTiming.agrees(100_000, 115_000))
        assertFalse(TileTiming.agrees(100_000, 115_001))
        // Chosen after three pages: four more join its pace, and the bound is read from the three.
        assertEquals(3 + TileTiming.BASE_PAGES, (1..6).fold(c.copy(size = 192)) { x, _ -> TileTiming.heard(x, 192, PagePace(16, 16_000), { g }, all) }.pages[192]?.size)
        assertTrue(c.copy(size = 192).bounded)
    }

    /** [TileTiming.stopped] for a page in [size] that ran out of its time. */
    private fun timedOut(c: TileChoice, size: Int, g: Geometry, available: Collection<Int>) = TileTiming.stopped(c, size, Fallback.TIMEOUT, { g }, available)

    @Test
    fun aSizeWhosePagesKeepRunningOutOfTimeIsDropped() {
        val g = Geometry(2, 0, 9)
        val all = listOf(192, 256, 384)
        var c = TileChoice(order = all, pages = mapOf(192 to pp(40L, 40L)))
        assertEquals("another size's page says nothing", c, timedOut(c, 384, g, all))
        repeat(TileTiming.STOPPED_PAGES - 1) { c = timedOut(c, 256, g, all) }
        assertEquals(mapOf(256 to TileTiming.STOPPED_PAGES - 1), c.stopped)
        // A counted page between: the count starts over.
        val counted = TileTiming.heard(c, 256, 50, g, all)
        assertTrue(counted.stopped.isEmpty())
        assertEquals(mapOf(256 to 1), timedOut(counted, 256, g, all).stopped)
        // The fifth in a row: dropped, the next size explored.
        c = timedOut(c, 256, g, all)
        assertEquals(setOf(256), c.dropped)
        assertTrue(c.stalled(256))
        assertEquals(384, c.next(all))
        // The last size to explore dropped so: the explored ones choose.
        repeat(TileTiming.STOPPED_PAGES) { c = timedOut(c, 384, g, all) }
        assertEquals(192, c.size)
        assertEquals("chosen: nothing counts", c, timedOut(c, 192, g, all))
    }

    @Test
    fun onlyPagesThatRanOutOfTimeCountTowardDroppingASize() {
        val g = Geometry(2, 0, 9)
        val all = listOf(192, 256)
        val c = TileChoice(order = all)
        // Paused by heat or battery saver, a failed model, or no reason given: nothing counts, however many in a row.
        for (why in listOf(Fallback.PAUSED, Fallback.FAILED, Fallback.TOO_LARGE, null)) {
            var x = c
            repeat(3 * TileTiming.STOPPED_PAGES) { x = TileTiming.stopped(x, 192, why, { g }, all) }
            assertEquals("$why", c, x)
        }
        assertEquals(mapOf(192 to 1), timedOut(c, 192, g, all).stopped)
    }

    @Test
    fun eachSizeKeepsItsOwnCountOfPagesThatRanOutOfTime() {
        val g = Geometry(2, 0, 9)
        val all = listOf(192, 256, 384)
        var c = TileChoice(order = all)
        repeat(TileTiming.STOPPED_PAGES - 1) { c = timedOut(c, 192, g, all) }
        // A session that cannot run 192 px explores 256 px: its pages start a count of their own.
        val without = listOf(256, 384)
        repeat(TileTiming.STOPPED_PAGES - 1) { c = timedOut(c, 256, g, without) }
        assertTrue(c.dropped.isEmpty())
        assertEquals(mapOf(192 to TileTiming.STOPPED_PAGES - 1, 256 to TileTiming.STOPPED_PAGES - 1), c.stopped)
        // 192 px leaves, short of memory at every open: its count leaves with it, and 256 px's goes on.
        repeat(TileTiming.WAIT_OPENS) { c = TileTiming.waited(c, without, { g }) }
        assertEquals(listOf(256, 384), c.order)
        assertEquals(mapOf(256 to TileTiming.STOPPED_PAGES - 1), c.stopped)
        assertEquals(setOf(256), timedOut(c, 256, g, without).dropped)
        // So does a size taken out (failed to run): with what it ran.
        assertEquals(mapOf(192 to TileTiming.STOPPED_PAGES - 1), TileChoice(order = all, stopped = mapOf(192 to 4, 384 to 2)).below(384).stopped)
        assertTrue(TileChoice(order = all, stopped = mapOf(192 to 4)).again().stopped.isEmpty())
    }

    @Test
    fun anExplorationWhoseEverySizeRanOutOfTimeChoosesNoneAndCountsForNothing() {
        val g = Geometry(2, 0, 9)
        val all = listOf(192, 256)
        var c = TileChoice(timings = TileTiming.MAX_TIMINGS, tileMs = mapOf(192 to 40L, 256 to 60L), order = all)
        repeat(TileTiming.STOPPED_PAGES) { c = timedOut(c, 192, g, all) }
        assertTrue(c.exploring)
        repeat(TileTiming.STOPPED_PAGES - 1) { c = timedOut(c, 256, g, all) }
        assertTrue(c.exploring)
        c = timedOut(c, 256, g, all)
        assertEquals("none chosen; the next open explores afresh, as if this one had not begun", TileChoice(timings = TileTiming.MAX_TIMINGS - 1, tileMs = mapOf(192 to 40L, 256 to 60L)), c)
        // One size explored, or dropped for its pace, among sizes that ran out of time: the exploration chooses.
        val explored = TileChoice(order = all, pages = mapOf(192 to pp(40L, 40L)))
        assertEquals(192, (1..TileTiming.STOPPED_PAGES).fold(explored) { x, _ -> timedOut(x, 256, g, all) }.size)
        val slow = TileTiming.heard(TileChoice(order = all), 192, spike + 1, g, all)
        assertEquals(setOf(192), slow.dropped)
        assertEquals(192, (1..TileTiming.STOPPED_PAGES).fold(slow) { x, _ -> timedOut(x, 256, g, all) }.size)
    }

    @Test
    fun aSizeNoOpenCanHoldLeavesTheExplorationAfterThreeOpens() {
        val g = Geometry(2, 0, 9)
        val two = listOf(192, 384)
        val c = TileChoice(order = listOf(192, 384, 512), pages = mapOf(192 to pp(40L, 40L), 384 to pp(80L, 80L)))
        assertEquals("every size held: nothing counts", c, TileTiming.waited(c, listOf(192, 384, 512), { g }))
        assertEquals("explored sizes need not be held: with none left to explore, one is chosen", 384, TileTiming.waited(c.copy(order = listOf(192, 384)), listOf(192), { g }).size)
        var w = c
        repeat(TileTiming.WAIT_OPENS - 1) { w = TileTiming.waited(w, two, { g }) }
        assertEquals(TileTiming.WAIT_OPENS - 1, w.waited)
        assertEquals("still waiting", 0, w.size)
        val out = TileTiming.waited(w, two, { g })
        assertEquals(listOf(192, 384), out.order)
        assertEquals(0, out.waited)
        assertEquals("chosen among the sizes explored", 384, out.size)
        // Given up while others are still to explore: they go on.
        val early = TileChoice(order = listOf(192, 384, 512), pages = mapOf(192 to pp(40L, 40L)), waited = TileTiming.WAIT_OPENS - 1)
        val goOn = TileTiming.waited(early, listOf(192, 384), { g })
        assertEquals(TileChoice(order = listOf(192, 384), pages = mapOf(192 to pp(40L, 40L))), goOn)
        // Nothing explored and nothing held: the exploration empties.
        assertFalse(TileTiming.waited(TileChoice(order = listOf(512), waited = TileTiming.WAIT_OPENS - 1), emptyList(), { g }).exploring)
        assertEquals("a chosen size: nothing to wait for", TileChoice(384), TileTiming.waited(TileChoice(384), emptyList(), { g }))
    }

    @Test
    fun anExplorationWithNothingLeftToExploreChooses() {
        val g = Geometry(2, 0, 9)
        // 512 px, the last size to explore, taken out (it failed to run, or the app ended while trying it), the others explored.
        val c = TileChoice(timings = 1, order = listOf(192, 256, 384, 512), pages = mapOf(192 to pp(60L, 60L), 256 to pp(50L, 50L), 384 to pp(90L, 90L))).below(512)
        assertTrue(c.exploring)
        assertEquals(0, c.next(c.order))
        val best = TileTiming.commit(c, g)
        assertTrue(best > 0)
        val chosen = c.copy(size = best)
        assertEquals("the next open chooses", chosen, TileTiming.waited(c, listOf(192, 256, 384), { g }))
        assertEquals("so does an open that holds none of them", chosen, TileTiming.waited(c, emptyList(), { g }))
        assertEquals("so does the next counted page, whatever its size", chosen, TileTiming.heard(c, 192, 60, g, listOf(192, 256, 384)))
        assertEquals(chosen, TileTiming.heard(c, best, 60, g, listOf(192, 256, 384)))
        // With nothing explored left either, nothing is chosen: the next open explores afresh.
        assertFalse(TileChoice(timings = 1, order = listOf(512), pages = mapOf(512 to pp(90L))).below(512).exploring)
    }

    @Test
    fun aSessionRunsTheChosenSizeOrTheNextToExplore() {
        val g = Geometry(2, 0, 9)
        val c = TileChoice(order = listOf(192, 256, 384), pages = mapOf(192 to pp(49L, 49L), 256 to pp(95L, 95L)))
        assertEquals(384, TileTiming.sizeToRun(c, g, listOf(192, 256, 384), 192))
        assertEquals("the next one not available: the best explored so far", 192, TileTiming.sizeToRun(c, g, listOf(192, 256), 192))
        assertEquals(384, TileTiming.sizeToRun(TileChoice(384), g, listOf(192, 384), 192))
        assertEquals("the chosen size not available", 192, TileTiming.sizeToRun(TileChoice(384), g, listOf(192, 256), 192))
        assertEquals("nothing explored", 192, TileTiming.sizeToRun(TileChoice(), g, listOf(192), 192))
    }

    @Test
    fun aChosenSizeThatDriftsIsExploredAgainAtMostThreeTimesInAll() {
        val g = Geometry(2, 0, 9)
        val one = listOf(384)
        fun TileChoice.page(pace: Long) = TileTiming.heard(this, 384, PagePace(pace, pace * 1000), { g }, one)
        // Its first pages once chosen join its pace, slow or not; drift is counted after them.
        var b = explored(mapOf(192 to 49L, 384 to 80L)).copy(size = 384, timings = 1)
        repeat(TileTiming.BASE_PAGES) { b = b.page(110) }
        assertEquals(pp(80L, 80L, 110L, 110L, 110L, 110L), b.pages[384])
        assertEquals(0, b.misses)
        assertEquals("the pace the size keeps", 110L, b.pace(384))
        assertFalse("37 % past its exploration's pace, within 25 % of the pace it keeps", TileTiming.drifted(b, 110))
        assertEquals(1, b.page(140).misses)
        assertEquals("its pages are kept", b.pages, b.page(140).pages)
        val chosen = explored(mapOf(192 to 49L)).copy(size = 384, timings = 1, order = listOf(192, 384), pages = mapOf(192 to pp(49L, 49L), 384 to pp(96L, 96L, 96L, 96L, 96L, 96L)))
        assertFalse(TileTiming.drifted(chosen, 96))
        assertFalse("within 25 % and the bound", TileTiming.drifted(chosen, 120))
        assertTrue("past 25 %", TileTiming.drifted(chosen, 121))
        val near = chosen.copy(pages = mapOf(384 to pp(180L, 180L)))
        assertTrue(near.bounded)
        assertFalse("at the bound, within 25 %", TileTiming.drifted(near, bound))
        assertTrue("past the bound, within 25 %", TileTiming.drifted(near, bound + 1))
        val slow = chosen.copy(size = 192, pages = mapOf(192 to pp(bound + 40, bound + 40)))
        assertFalse(slow.bounded)
        assertFalse("chosen past the bound: only 25 % slower counts", TileTiming.drifted(slow, 300))
        assertTrue(TileTiming.drifted(slow, 301))
        assertFalse("no page measured it", TileTiming.drifted(TileChoice(192), 400))
        // Pages in a row: a page that does not drift clears the count; another size's page says nothing.
        var c = chosen
        repeat(TileTiming.SLOW_PAGES - 1) { c = c.page(200) }
        assertEquals(TileTiming.SLOW_PAGES - 1, c.misses)
        assertEquals(c, TileTiming.heard(c, 192, 400, g, listOf(192, 384)))
        assertEquals(0, c.page(96).misses)
        // The third in a row: explored again at the next open; the size runs on meanwhile.
        val redo = c.page(200)
        assertEquals(chosen.copy(redo = true), redo)
        assertEquals(384, TileTiming.sizeToRun(redo, g, listOf(192, 384), 192))
        assertEquals("nothing heard once to redo", redo, redo.page(400))
        assertEquals("the next open explores afresh", TileChoice(timings = 1), redo.settled())
        // Explored as often as may be: the choice stays.
        val last = chosen.copy(timings = TileTiming.MAX_TIMINGS)
        var kept = last
        repeat(TileTiming.SLOW_PAGES) { kept = kept.page(200) }
        assertEquals(last, kept)
        // A size that fails to run, chosen and to redo: the ceiling falls, nothing is left to redo, and the size explored before chooses.
        val lost = redo.below(384)
        assertEquals(TileChoice(ceiling = 383, timings = 1, order = listOf(192), pages = mapOf(192 to pp(49L, 49L))), lost)
        assertEquals(192, TileTiming.waited(lost, listOf(192), { g }).size)
    }

    @Test
    fun aSizeChosenWithinTheBoundIsHeldToItFromItsFirstPagesOn() {
        val g = Geometry(2, 0, 9)
        fun TileChoice.page(pace: Long) = TileTiming.heard(this, size, PagePace(pace, pace * 1000), { g }, listOf(size))
        val chosen = explored(mapOf(192 to 49L, 384 to bound - 10)).copy(size = 384, timings = 1)
        assertTrue(chosen.bounded)
        // Its first pages once chosen run past the bound: each counts, though they join its pace; the third in a row explores again.
        var c = chosen
        repeat(TileTiming.SLOW_PAGES - 1) { c = c.page(bound + 10) }
        assertEquals(TileTiming.SLOW_PAGES - 1, c.misses)
        assertEquals(TileTiming.EXPLORE_PAGES + TileTiming.SLOW_PAGES - 1, c.pages[384]?.size)
        assertTrue(c.page(bound + 10).redo)
        // Not in a row: they set its pace (past the bound), and later pages past the bound still count, though within 25 % of it.
        var b = chosen
        listOf(bound + 10, bound - 10, bound + 10, bound - 10).forEach { b = b.page(it) }
        assertEquals(0, b.misses)
        assertEquals(TileTiming.EXPLORE_PAGES + TileTiming.BASE_PAGES, b.pages[384]?.size)
        assertFalse("within 25 % of its pace", bound + 10 > b.pace(384)!! * (1 + TileTiming.DRIFT))
        repeat(TileTiming.SLOW_PAGES - 1) { b = b.page(bound + 10) }
        assertEquals(TileTiming.SLOW_PAGES - 1, b.misses)
        assertTrue(b.page(bound + 10).redo)
        // A size explored past the bound (none within it) is held to 25 % alone, its first pages included.
        val past = explored(mapOf(192 to bound + 20, 384 to bound + 50)).copy(size = 192, timings = 1)
        assertFalse(past.bounded)
        var p = past
        repeat(TileTiming.BASE_PAGES) { p = p.page(bound + 60) }
        assertEquals(0, p.misses)
        assertEquals(TileTiming.EXPLORE_PAGES + TileTiming.BASE_PAGES, p.pages[192]?.size)
        assertFalse(TileTiming.drifted(p, bound + 60))
    }

    @Test
    fun onlyExploringPagesHoldAChosenSizeToTheBound() {
        val g = Geometry(2, 0, 9)
        val all = listOf(192, 384)
        // 192 px dropped at its first page (past the screen), 384 px explored past the bound: none within it, the smallest chosen.
        var c = TileTiming.heard(TileChoice(order = all), 192, spike + 10, g, all)
        c = TileTiming.heard(TileTiming.heard(c, 384, bound + 50, g, all), 384, bound + 50, g, all)
        assertEquals(192, c.size)
        assertEquals(setOf(192), c.dropped)
        // Its pages once chosen run fast: they do not hold it to the bound.
        repeat(3) { c = TileTiming.heard(c, 192, 60, g, all) }
        assertEquals(listOf(spike + 10, 60L, 60L, 60L), c.pages[192]?.map { it.pace })
        assertFalse(c.bounded)
        // Chosen with no exploration (the only size whose check passed): neither.
        assertFalse(TileChoice(size = 192, pages = mapOf(192 to pp(60L, 60L))).bounded)
        assertTrue("explored within it", explored(mapOf(192 to 60L)).copy(size = 192).bounded)
    }

    @Test
    fun basePagesThatPushItsPacePastTheBoundDoNotLetPagesOffIt() {
        val g = Geometry(2, 0, 9)
        fun TileChoice.page(pace: Long) = TileTiming.heard(this, size, PagePace(pace, pace * 1000), { g }, listOf(size))
        var c = explored(mapOf(384 to 190L)).copy(size = 384, timings = 1)
        assertTrue(c.bounded)
        listOf(230L, 230L, 190L, 230L).forEach { c = c.page(it) }
        assertEquals(TileTiming.EXPLORE_PAGES + TileTiming.BASE_PAGES, c.pages[384]?.size)
        assertEquals("the pace it keeps, past the bound", 210L, c.pace(384))
        assertEquals(1, c.misses)
        // Past the bound and within 25 % of that pace: still counts.
        assertTrue(TileTiming.drifted(c, 220))
        assertEquals(2, c.page(220).misses)
        assertFalse(TileTiming.drifted(c, bound))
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

    /** About a light 2x model's timed tiles in bench sessions. */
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
        assertEquals(listOf(192, 256, 384, 512), TileTiming.screen(t, Geometry(2, 0, 5)))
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
    }

    @Test
    fun aNoisyFirstWindowDoesNotWin() {
        val now = longArrayOf(0)
        // 384 px tiles run 40 ms in their first window (a clock left high), then their settled 210 ms.
        var runs384 = 0
        val m = Clocked(FakeModel(), now) { w -> if (w <= 192) 42 else if (++runs384 <= 4) 40 else 210 }
        val g = Geometry(2, 0, 5)
        val t = TileTiming.time(m, listOf(192, 384), g, { now[0] }, { false }, pacing = bare)
        val big = t.single { it.size == 384 }
        assertEquals("timed on until two windows agree", listOf(40L, 210L, 210L), big.medians)
        assertEquals(210L, big.ms)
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
        assertEquals(TileSizing.CANDIDATES, TileTiming.screen(t, Geometry(2, 0, 5)))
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
        // 192 at 160 ms: 384 would take about 640, past the skip's bound.
        val m = Clocked(FakeModel(), now) { w -> if (w <= 192) 160 else 1000 }
        val t = TileTiming.time(m, listOf(192, 384), Geometry(2, 0, 5), { now[0] }, { false })
        assertFalse(384 in m.widths)
        assertEquals(listOf(192), t.map { it.size })
        // 192 at 112 ms puts 384 at 448, within it; at 113, 452, past it.
        val within = Clocked(FakeModel(), now) { w -> if (w <= 192) 112 else 250 }
        assertEquals(listOf(192, 384), TileTiming.time(within, listOf(192, 384), Geometry(2, 0, 5), { now[0] }, { false }).map { it.size })
        val past = Clocked(FakeModel(), now) { w -> if (w <= 192) 113 else 250 }
        assertEquals(listOf(192), TileTiming.time(past, listOf(192, 384), Geometry(2, 0, 5), { now[0] }, { false }).map { it.size })
        // ArtCNN C4F32's second timing: 384 px at 169 ms put 512 px at 300 ms by its pace per pixel, and 512 px ran faster a tile.
        val c4f32 = Clocked(FakeModel(), now) { w -> if (w <= 192) 39 else if (w <= 384) 169 else 140 }
        val sizes = TileTiming.time(c4f32, listOf(192, 384, 512), Geometry(2, 0, 5), { now[0] }, { false }).map { it.size }
        assertEquals(listOf(192, 384, 512), sizes)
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
        assertEquals(listOf(192, 256), TileTiming.screen(t, Geometry(2, 0, 5)))
    }

    @Test
    fun aSizePastTheGpuBufferFailsItsTimingAndEndsTheClimb() {
        val now = longArrayOf(0)
        val m = Clocked(FakeModel(bufferAbove = 256), now, ::lightMs)
        val t = TileTiming.time(m, TileSizing.CANDIDATES, Geometry(2, 0, 5), { now[0] }, { false })
        assertTrue(t.single { it.size == 384 }.failed)
        assertFalse(512 in m.widths)
        assertEquals(listOf(192, 256), TileTiming.screen(t, Geometry(2, 0, 5)))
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
        choices.put("a", TileChoice(384, 511, 0, 2, mapOf(192 to 42L, 384 to 97L, 512 to 400L)))
        choices.put("b", TileChoice(256))
        assertEquals(TileChoice(384, 511, 0, 2, mapOf(192 to 42L, 384 to 97L, 512 to 400L)), TileChoices(dir).get("a"))
        assertEquals(TileChoice(256), TileChoices(dir).get("b"))
        dir.listFiles()!!.forEach { it.writeText("nonsense") }
        assertEquals(TileChoice(), choices.get("a"))
    }

    @Test
    fun anExplorationSurvivesTheFile() {
        val dir = tmp.newFolder()
        val choices = TileChoices(dir)
        val exploring = TileChoice(
            0, 511, 0, 2, mapOf(192 to 41L, 384 to 231L), order = listOf(192, 256, 384), pages = mapOf(192 to pp(49L, 51L), 256 to pp(310L)), dropped = setOf(256)
        )
        choices.put("a", exploring)
        assertEquals(exploring, TileChoices(dir).get("a"))
        val file = dir.listFiles()!!.single()
        assertEquals("0 511 0 2 192:41 384:231 order=192 order=256 order=384 page=192:49:49000 page=192:51:51000 page=256:310:310000 drop=256", file.readText().trim())
        val chosen = exploring.copy(size = 192, misses = 2)
        choices.put("a", chosen)
        assertEquals(chosen, TileChoices(dir).get("a"))
        val marks = exploring.copy(waited = 2, redo = true)
        choices.put("a", marks)
        assertEquals(marks, TileChoices(dir).get("a"))
        assertTrue(file.readText().trim().endsWith(" drop=256 waited=2 redo=1"))
        // Pages with the margin they ran at, and pages that stopped short.
        val margins = exploring.copy(pages = mapOf(192 to listOf(PagePace(49, 50_000, 9), PagePace(51, 52_000, 17))), stopped = mapOf(384 to 3, 256 to 5))
        choices.put("a", margins)
        assertEquals(margins, TileChoices(dir).get("a"))
        assertTrue(file.readText().trim().endsWith(" page=192:49:50000:9 page=192:51:52000:17 drop=256 stopped=256:5 stopped=384:3"))
        file.writeText("0 511 0 2 order=192 stopped=192:-1\n")
        assertEquals(TileChoice(), choices.get("a"))
        file.writeText("0 511 0 2 order=192 stopped=3\n")
        assertEquals("a count without its size", TileChoice(), choices.get("a"))
        file.writeText("0 511 0 2 order=192 page=192:49:49000:-9\n")
        assertEquals(TileChoice(), choices.get("a"))
        file.writeText("0 511 0 2 order=192 waited=-1\n")
        assertEquals(TileChoice(), choices.get("a"))
        assertEquals("0 2147483647 0 1", TileChoice(timings = 1).let { choices.put("a", it); file.readText().trim() })
        file.writeText("192 511 0 2 misses=-1\n")
        assertEquals(TileChoice(), choices.get("a"))
        file.writeText("192 511 0 2 page=192:-5\n")
        assertEquals(TileChoice(), choices.get("a"))
        file.writeText("0 511 0 2 order=192 page=192:49\n")
        assertEquals("a page without its time per tile: its tile pace", TileChoice(0, 511, 0, 2, order = listOf(192), pages = mapOf(192 to pp(49))), choices.get("a"))
        file.writeText("256 511 0 2 384:210 trial=384 tried=512 pace=384:94 struck=7000000000123\n")
        assertEquals("written by an earlier rule: what it names unknown is left out", TileChoice(256, 511, 0, 2, mapOf(384 to 210L)), choices.get("a"))
    }

    @Test
    fun sessionsOfOneModelUpdateTheChoiceInTurn() {
        val choices = TileChoices(tmp.newFolder())
        choices.put("a", TileChoice(order = listOf(192, 384), timings = 1))
        val older = TileSlot(choices, "a")
        val newer = TileSlot(choices, "a")
        newer.update { it.copy(pages = mapOf(192 to pp(40L))) }
        // The older slot read the choice first: its change is made to the one kept, not to what it read.
        older.update { it.copy(pages = it.pages + (384 to pp(90L))) }
        assertEquals(mapOf(192 to pp(40L), 384 to pp(90L)), choices.get("a").pages)
        assertEquals(choices.get("a"), older.choice)
    }

    @Test
    fun anotherSystemBuildKeepsItsOwnChoices() {
        val a = TileTuning.keyOf("model-a", "build-1")
        assertTrue(a != TileTuning.keyOf("model-a", "build-2"))
        assertTrue(a != TileTuning.keyOf("model-b", "build-1"))
        assertTrue("${TileTuning.VERSION}" in a)
        assertEquals(6, TileTuning.VERSION)
    }

    @Test
    fun aSizeLeftTryingLowersTheCeiling() {
        assertEquals(TileChoice(0, 383, 0), TileChoice(384, Int.MAX_VALUE, 384).settled())
        assertEquals(TileChoice(256, 511, 0), TileChoice(256, Int.MAX_VALUE, 512).settled())
        assertEquals(TileChoice(256), TileChoice(256).settled())
        assertEquals(TileChoice(0, 255, 0), TileChoice(384, 511).below(256))
        // Sizes at or past the failed one leave the exploration, with their pages.
        val exploring = TileChoice(order = listOf(192, 384, 512), pages = mapOf(192 to pp(40L), 512 to pp(90L)), dropped = setOf(512))
        assertEquals(TileChoice(ceiling = 383, order = listOf(192), pages = mapOf(192 to pp(40L))), exploring.below(384))
    }

    // ------------------------------------------------------------------ opening

    private val now = longArrayOf(0)

    private fun runtime(gpuMs: (Int) -> Long = ::lightMs, gpuModel: () -> FakeModel = { FakeModel() }) =
        FakeRuntime(make = { onGpu, _ -> if (onGpu) Clocked(gpuModel(), now, gpuMs) else FakeModel(onGpu = false) })

    private fun tuning(dir: File, candidates: List<Int> = TileSizing.CANDIDATES, key: String = "model-a") = TileTuning(candidates, TileChoices(dir), key)

    private fun open(runtime: FakeRuntime, tuning: TileTuning?, memoryBytes: Long = Long.MAX_VALUE) =
        Sessions.open(runtime, fakeFiles(tmp.root), threads = 4, memoryBytes = memoryBytes, tuning = tuning, clock = { now[0] })!!

    private fun gpuWidths(runtime: FakeRuntime) = (runtime.opened.last() as Clocked).widths

    /** What is kept for the model in fp16, less its timed tiles ([TileChoice.tileMs]) and its pages' margins ([PagePace.margin]). */
    private fun kept(dir: File, key: String = "model-a") =
        keptTimes(dir, key).let { c -> c.copy(tileMs = emptyMap(), pages = c.pages.mapValues { (_, p) -> p.map { it.copy(margin = null) } }) }

    private fun keptTimes(dir: File, key: String = "model-a") = TileChoices(dir).get("Test GPU|fp16|$key")

    /**
     * A 1000 x 1500 page heard by [s] as if run in the size it gives the page: its tiles past the
     * first at [ms] of that size each, [tiles] of them (by default as many as the page needs);
     * [stop]: the run ended a tile early, for that reason. Returns the size.
     */
    private fun page(s: Session, ms: (Int) -> Long, tiles: Int? = null, stop: Fallback? = null): Int {
        val size = s.sizeFor(1000, 1500)
        val planned = tiles ?: TileTiming.tilesFor(TileTiming.PAGE, size, s.geometry)
        val ran = if (stop != null) planned - 1 else planned
        s.heard(RunStats(ran, planned, LongArray(ran) { if (it == 0) 400 else ms(size) }, 400 + ms(size) * (ran - 1), size, stop))
        return size
    }

    /** Tile paces in pages for which 384 px takes a page through soonest; 512 px tiles past the bound. */
    private fun pageMs(size: Int): Long = when {
        size <= 192 -> 60
        size <= 256 -> 50
        size <= 384 -> 90
        else -> TileTiming.TILE_MS + 10
    }

    /** The sizes pages explore, in order: a page while the clock ramps after each switch, then two counted. */
    private val exploration = listOf(192, 256, 384, 512).flatMap { s -> List(1 + TileTiming.EXPLORE_PAGES) { s } }

    @Test
    fun theFirstOpenChecksEveryScreenedSizeAndPagesChooseOne() {
        val dir = tmp.newFolder()
        val runtime = runtime()
        val s = open(runtime, tuning(dir))
        assertTrue(s.model.onGpu)
        assertEquals("the largest it may run", 512, s.size)
        assertEquals(TileChoice(0, timings = 1, order = listOf(192, 256, 384, 512)), kept(dir))
        assertEquals("the screen's view of each size", mapOf(192 to 42L, 256 to 60L, 384 to 97L, 512 to 185L), keptTimes(dir).tileMs)
        val ran = exploration.map { page(s, ::pageMs) }
        assertEquals(exploration, ran)
        val c = kept(dir)
        assertEquals(384, c.size)
        assertEquals(TileSizing.CANDIDATES.associateWith { size -> List(TileTiming.EXPLORE_PAGES) { PagePace(pageMs(size), pageMs(size) * 1000) } }, c.pages)
        assertEquals("then pages run in it", listOf(384, 384), List(2) { page(s, ::pageMs) })
        // The first after the switch runs while the clock ramps; the next joins its pace.
        val held = kept(dir)
        assertEquals(c.copy(pages = c.pages + (384 to pp(90L, 90L, 90L))), held)
        // Opened again: the size chosen, checked alone, not timed or explored.
        val again = runtime()
        val next = open(again, tuning(dir))
        assertEquals(384, next.size)
        assertEquals(384, next.sizeFor(1000, 1500))
        assertTrue(gpuWidths(again).all { it == 384 })
        assertEquals(held, kept(dir))
    }

    @Test
    fun eachCountedPageIsKeptAndAProcessDeathAtAnyStepGoesOnFromThere() {
        // One session, what it has kept copied after each page: what a process ending there leaves.
        val alive = tmp.newFolder()
        val s = open(runtime(), tuning(alive))
        for (cut in 0..exploration.size) {
            if (cut > 0) page(s, ::pageMs)
            // Each counted page is kept as it is heard: two per size explored so far, none for the page after a switch.
            val counted = exploration.take(cut).withIndex().count { (i, size) -> i > 0 && exploration[i - 1] == size }
            assertEquals("after $cut pages", counted, kept(alive).pages.values.sumOf { it.size })
            // The app ends; the next open goes on: the page after it runs while the clock ramps, then pages count.
            val dir = tmp.newFolder().also { alive.copyRecursively(it, overwrite = true) }
            val again = open(runtime(), tuning(dir))
            var n = 0
            while (kept(dir).size == 0 && n++ < 20) page(again, ::pageMs)
            val c = kept(dir)
            assertEquals("cut after $cut", 384, c.size)
            assertEquals(1, c.timings)
            assertTrue(c.pages.values.all { it.size == TileTiming.EXPLORE_PAGES })
        }
    }

    @Test
    fun pagesThatTellNoPaceOrRanPartlyDoNotCount() {
        val dir = tmp.newFolder()
        val s = open(runtime(), tuning(dir))
        // Too few tiles for a pace: neither counted nor the page after a switch.
        page(s, ::pageMs, tiles = TileTiming.PACED_TILES)
        page(s, ::pageMs)
        assertTrue(kept(dir).pages.isEmpty())
        // Stopped before its last tile (heat, its time): not counted, nor kept.
        page(s, ::pageMs, stop = Fallback.PAUSED)
        page(s, ::pageMs, stop = Fallback.TIMEOUT)
        assertTrue(kept(dir).pages.isEmpty())
        page(s, ::pageMs)
        assertEquals(mapOf(192 to pp(60L)), kept(dir).pages)
        // A page in pieces (no tile size) says nothing.
        s.heard(RunStats(8, 8, LongArray(8) { 30 }, 300, 0))
        assertEquals(mapOf(192 to pp(60L)), kept(dir).pages)
    }

    @Test
    fun aSizeWhosePagesRunFarPastTheBoundIsDroppedAtOnce() {
        val dir = tmp.newFolder()
        val s = open(runtime(), tuning(dir))
        val slow384 = { size: Int -> if (size == 384) spike + 20 else pageMs(size) }
        val ran = List(10) { page(s, slow384) }
        assertEquals(listOf(192, 192, 192, 256, 256, 256, 384, 384, 512, 512), ran)
        page(s, slow384)
        val c = kept(dir)
        assertEquals(setOf(384), c.dropped)
        assertEquals("512 px past the bound, 384 dropped: 256 px, a faster page than 192", 256, c.size)
    }

    @Test
    fun withNoSizeWithinTheBoundPagesTakeTheSmallest() {
        val dir = tmp.newFolder()
        val s = open(runtime(), tuning(dir))
        exploration.forEach { _ -> page(s, { bound + 10 }) }
        assertEquals(192, kept(dir).size)
    }

    @Test
    fun pagesThatDriftExploreAgainAtTheNextOpen() {
        val dir = tmp.newFolder()
        val s = open(runtime(), tuning(dir))
        exploration.forEach { _ -> page(s, ::pageMs) }
        assertEquals(384, kept(dir).size)
        // The session that explored: its first page in the size chosen runs while the clock ramps, the next ones join its pace.
        assertEquals(384, page(s, ::pageMs))
        repeat(TileTiming.BASE_PAGES) { page(s, ::pageMs) }
        assertEquals(TileTiming.EXPLORE_PAGES + TileTiming.BASE_PAGES, kept(dir).pages[384]?.size)
        val slow = { _: Int -> 130L }
        val held = open(runtime(), tuning(dir))
        // The first page while the clock ramps; then pages 44 % slower than its pace, not all in a row.
        page(held, slow)
        repeat(TileTiming.SLOW_PAGES - 1) { page(held, slow) }
        page(held, ::pageMs)
        repeat(TileTiming.SLOW_PAGES - 1) { page(held, slow) }
        assertEquals(384, kept(dir).size)
        assertEquals(TileTiming.SLOW_PAGES - 1, kept(dir).misses)
        assertFalse(kept(dir).redo)
        // The third in a row: explored again at the next open; until then pages of every session keep the size chosen.
        page(held, slow)
        assertTrue(kept(dir).redo)
        assertEquals(384, kept(dir).size)
        assertEquals(listOf(384, 384), List(2) { page(s, slow) })
        assertEquals(384, held.sizeFor(1000, 1500))
        // The next open screens and explores afresh.
        val again = runtime()
        val next = open(again, tuning(dir))
        assertEquals(TileChoice(timings = 2, order = listOf(192, 256, 384, 512)), kept(dir))
        assertEquals(512, next.size)
    }

    @Test
    fun anotherKeyExploresAfresh() {
        val dir = tmp.newFolder()
        val s = open(runtime(), tuning(dir))
        exploration.forEach { _ -> page(s, ::pageMs) }
        assertEquals(384, kept(dir).size)
        val other = open(runtime(), tuning(dir, key = "model-a-new-build"))
        assertEquals(512, other.size)
        assertEquals(TileChoice(timings = 1, order = listOf(192, 256, 384, 512)), kept(dir, "model-a-new-build"))
        assertEquals(192, other.sizeFor(1000, 1500))
    }

    @Test
    fun aSizeWhoseFp16SeamsShowIsCheckedAgainAtAWiderMarginAndRunsThere() {
        val base = open(runtime(), null).geometry.margin
        val dir = tmp.newFolder()
        // fp16 rounding shows within base + 4 px of the edge of tiles past 256 px: hidden by one widening, 8 px.
        val runtime = runtime(gpuModel = { FakeModel(borderNoise = base + 4, borderNoiseAbove = 256) })
        val s = open(runtime, tuning(dir))
        assertTrue(s.fp16)
        assertEquals(listOf(192, 256, 384, 512), kept(dir).order)
        assertEquals(base, s.geometryFor(192).margin)
        assertEquals(base, s.geometryFor(256).margin)
        assertEquals(base + TilePlan.ALIGN, s.geometryFor(384).margin)
        assertEquals(base + TilePlan.ALIGN, s.geometryFor(512).margin)
        // Pages in 384 px tiles run at its margin: a page takes that many of them.
        exploration.take(6).forEach { _ -> page(s, ::pageMs) }
        assertEquals(384, s.sizeFor(1000, 1500))
        val src = Bitmap.createBitmap(1000, 1500, Bitmap.Config.ARGB_8888).apply { eraseColor(0xFF808080.toInt()) }
        val model = runtime.opened.last() as Clocked
        val from = model.widths.size
        TileEngine.run(s, src, clock = { now[0] }).bitmap?.recycle()
        assertEquals(TileTiming.tilesFor(Dims(1000, 1500), 384, s.geometryFor(384)), model.widths.size - from)
        src.recycle()
        // Each page is kept with the margin it ran at.
        repeat(1 + TileTiming.EXPLORE_PAGES) { page(s, ::pageMs) }
        assertEquals(listOf(base, base), keptTimes(dir).pages[256]?.map { it.margin })
        assertEquals(listOf(base + TilePlan.ALIGN, base + TilePlan.ALIGN), keptTimes(dir).pages[384]?.map { it.margin })
    }

    /** Opens a 1x model whose fp16 rounding on the GPU shows within [noise] px of the edge of tiles past [above] px. */
    private fun seamed(noise: Int, above: Int = 128, gpuMs: (Int) -> Long = ::lightMs) = FakeRuntime(make = { onGpu, fp16 ->
        if (onGpu) Clocked(FakeModel(scale = 1, reach = 6, borderNoise = if (fp16) noise else 0, borderNoiseAbove = above), now, gpuMs) else FakeModel(scale = 1, reach = 6, onGpu = false)
    })

    /** The margin [seamed]'s models measure. */
    private fun measuredMargin() = open(seamed(0), null).geometry.margin

    /** Tile times recorded for a compact 1x model on the reference tablet: 192 px 140 ms, 256 px 255 ms. */
    private fun recordedMs(width: Int): Long = if (width <= 192) 140 else 255L * width * width / (256 * 256)

    /** The tile sizes [model], by default [runtime]'s last, was checked in, each with the margin it was checked at (what its tiles read past the page's edge). */
    private fun checks(runtime: FakeRuntime, model: TileModel = runtime.opened.last()): Set<Pair<Int, Int>> =
        (model as Clocked).inner.inputs.filter { it.x < 0 }.map { it.width to -it.x }.toSet()

    @Test
    fun sizesWithSeamsGetAWiderMarginBeforeASmallerSizeIsTaken() {
        val base = measuredMargin()
        val dir = tmp.newFolder()
        // 128 px passes at the measured margin; the screened sizes at one 8 px wider, where 384 px still takes a page through sooner.
        val runtime = seamed(base + 4)
        val s = open(runtime, tuning(dir))
        assertTrue(s.fp16)
        assertEquals(TileChoice(timings = 1, order = listOf(192, 256, 384, 512)), kept(dir))
        assertEquals(512, s.size)
        for (size in TileSizing.CANDIDATES) assertEquals(base + TilePlan.ALIGN, s.geometryFor(size).margin)
        assertTrue("128 px not checked", checks(runtime).none { it.first == 128 })
    }

    @Test
    fun pagesDecideBetweenAWiderMarginAndASmallerSizeThatMayBeSooner() {
        val base = measuredMargin()
        val wide = base + TilePlan.ALIGN
        // The recorded case: at the wider margin 256 px takes a page through no sooner than 128 px may at the measured one.
        fun chosen(ms128: Long): Int {
            val dir = tmp.newFolder()
            val first = seamed(base + 4, gpuMs = ::recordedMs)
            val s = open(first, tuning(dir))
            assertEquals(TileChoice(timings = 1, order = listOf(192, 256, 128)), kept(dir))
            assertEquals(listOf(wide, wide, base), listOf(192, 256, 128).map { s.geometryFor(it).margin })
            assertEquals("one check more for each size with seams, one for 128 px", setOf(192 to base, 256 to base, 192 to wide, 256 to wide, 128 to base), checks(first))
            val ran = List(9) { page(s, { if (it == 128) ms128 else recordedMs(it) }) }
            assertEquals(listOf(192, 192, 192, 256, 256, 256, 128, 128, 128), ran)
            // Later opens check the chosen size alone, at the margin its pages ran at.
            val size = kept(dir).size
            val again = seamed(base + 4, gpuMs = ::recordedMs)
            assertEquals(size, open(again, tuning(dir)).size)
            assertEquals(setOf(size to if (size == 128) base else wide), checks(again))
            return size
        }
        assertEquals("128 px tiles at the time per pixel of 192 px", 128, chosen(62))
        assertEquals("128 px tiles that cost more per pixel", 192, chosen(100))
    }

    @Test
    fun aSmallerSizeWithSeamsTooIsNotWidenedBesideLargerOnesThatPass() {
        val base = measuredMargin()
        val wide = base + TilePlan.ALIGN
        val dir = tmp.newFolder()
        repeat(2) {
            val runtime = seamed(base + 4, above = 0, gpuMs = ::recordedMs)
            open(runtime, tuning(dir))
            assertEquals("open ${it + 1}", setOf(192 to base, 256 to base, 192 to wide, 256 to wide, 128 to base), checks(runtime))
            assertEquals(TileChoice(timings = 1, order = listOf(192, 256)), kept(dir))
        }
    }

    @Test
    fun aSizeExploredAtAWiderMarginIsCheckedFromThereOn() {
        val base = measuredMargin()
        val wide = base + TilePlan.ALIGN
        val dir = tmp.newFolder()
        val s = open(seamed(base + 4, gpuMs = ::recordedMs), tuning(dir))
        assertEquals(List(3) { 192 }, List(3) { page(s, ::recordedMs) })
        assertTrue("still exploring", kept(dir).exploring)
        val again = seamed(base + 4, gpuMs = ::recordedMs)
        assertEquals(wide, open(again, tuning(dir)).geometryFor(192).margin)
        assertEquals(setOf(192 to wide, 256 to base, 256 to wide, 128 to base), checks(again))
    }

    @Test
    fun everySizeWithSeamsAtEveryMarginTakesElevenChecksThenFp32() {
        val base = measuredMargin()
        val runtime = seamed(base + 40, above = 0, gpuMs = ::recordedMs)
        assertFalse(open(runtime, tuning(tmp.newFolder())).fp16)
        val margins = List(Sessions.MAX_WIDENINGS + 1) { base + it * TilePlan.ALIGN }
        val screened = listOf(192, 256).flatMap { size -> margins.map { size to it } }
        // At the last margin 128 px in fp16 would cost more than in fp32.
        assertEquals((screened + margins.dropLast(1).map { 128 to it }).toSet(), checks(runtime, runtime.opened[runtime.askedFp16.indexOf(true)]))
    }

    @Test
    fun sizesWhoseSeamsNoMarginHidesLeaveAndOnlyMemoryWaits() {
        val base = measuredMargin()
        val seams = { seamed(base + 40) }
        val dir = tmp.newFolder()
        val first = seams()
        val s = open(first, tuning(dir))
        assertTrue(s.fp16)
        assertEquals(128, s.size)
        assertEquals("the smaller size keeps the measured margin", base, s.geometry.margin)
        assertTrue((192 to base + Sessions.MAX_WIDENINGS * TilePlan.ALIGN) in checks(first))
        assertEquals("chosen at once, nothing blamed on memory", TileChoice(128, timings = 1), kept(dir))
        val again = seams()
        assertEquals(128, open(again, tuning(dir)).size)
        assertEquals(setOf(128 to base), checks(again))
        // 512 px is past this open's memory: it alone waits.
        val low = tmp.newFolder()
        TileChoices(low).put("Test GPU|fp16|model-a", TileChoice(timings = 1, order = listOf(192, 256, 512)))
        assertEquals(128, open(seams(), tuning(low), memoryBytes = 80L shl 20).size)
        assertEquals(TileChoice(timings = 1, order = listOf(512), waited = 1), kept(low))
    }

    @Test
    fun aSmallerSizeIsTriedOnlyWhereItMayTakeAPageThroughSooner() {
        val at8 = Geometry(1, 0, 8)
        val at16 = Geometry(1, 0, 16)
        val recorded = mapOf(192 to 140L, 256 to 255L)
        // The larger sizes at 16 px: 70 tiles of 140 ms, 35 of 255; 128 px at 8 px: 126 of about 62 ms.
        assertEquals(listOf(9800L, 8925L), listOf(192, 256).map { TileTiming.pageMs(recorded.getValue(it), it, at16) })
        assertEquals(126, TileTiming.tilesFor(TileTiming.PAGE, 128, at8))
        assertTrue(TileTiming.maySooner(recorded, 128, at8, mapOf(192 to at16, 256 to at16)))
        // At 8 px 192 px takes 7.6 s: no reason to try 128 px.
        assertFalse(TileTiming.maySooner(recorded, 128, at8, mapOf(192 to at8, 256 to at16)))
        // Larger tiles that cost less per pixel win by more than their margin.
        assertFalse(TileTiming.maySooner(mapOf(192 to 42L, 384 to 97L), 128, at8, mapOf(192 to at16, 384 to at16)))
        assertFalse("nothing timed", TileTiming.maySooner(emptyMap(), 128, at8, mapOf(192 to at16)))
    }

    @Test
    fun aSizeShortOfMemoryAtAnOpenWaitsWhileOthersAreExplored() {
        val dir = tmp.newFolder()
        open(runtime(), tuning(dir))
        // 300 MB: 512 px tiles (about 402 MB by the estimate) do not fit; the others are explored.
        val low = runtime()
        val s = open(low, tuning(dir), memoryBytes = 300L shl 20)
        assertEquals(384, s.size)
        assertTrue(gpuWidths(low).none { it > 384 })
        assertEquals("kept for a later open", listOf(192, 256, 384, 512), kept(dir).order)
        assertEquals(1, kept(dir).waited)
        // The others are explored in this session; nothing is chosen while 512 px waits, and pages run in the best so far.
        val ran = List(9) { page(s, ::pageMs) }
        assertEquals(exploration.take(9), ran)
        assertEquals(0, kept(dir).size)
        assertEquals(listOf(384, 384), List(2) { page(s, ::pageMs) })
        assertEquals(6, kept(dir).pages.values.sumOf { it.size })
        // A later open that holds it explores it, then chooses.
        val roomy = open(runtime(), tuning(dir))
        assertEquals(512, roomy.sizeFor(1000, 1500))
        repeat(1 + TileTiming.EXPLORE_PAGES) { page(roomy, ::pageMs) }
        assertEquals(384, kept(dir).size)
        assertEquals(pp(pageMs(512), pageMs(512)), kept(dir).pages[512])
        assertEquals(0, kept(dir).waited)
    }

    @Test
    fun anExploredSizeNotCheckedAtAnOpenCountsAtTheMarginItsPagesRanAt() {
        val g = open(runtime(), null).geometry
        val t384 = TileTiming.tilesFor(TileTiming.PAGE, 384, g)
        val t512 = TileTiming.tilesFor(TileTiming.PAGE, 512, g)
        // 512 px explored at a margin wide enough to take more tiles a page than at this open's.
        val wide = (1..20).map { g.copy(context = g.margin + it * TilePlan.ALIGN) }.first { TileTiming.tilesFor(TileTiming.PAGE, 512, it) * 4 >= t512 * 5 }
        val page384 = pageMs(384) * t384
        // Its tiles' pace: a faster page than 384 px's at this open's margin, a slower one at its own.
        val pace = page384 / t512 * 100 / 108
        assertTrue(pace * t512 * (1 + TileTiming.TIE) < page384)
        assertTrue(pace * TileTiming.tilesFor(TileTiming.PAGE, 512, wide) > page384)
        assertTrue(pace <= TileTiming.TILE_MS)
        val dir = tmp.newFolder()
        TileChoices(dir).put(
            "Test GPU|fp16|model-a",
            TileChoice(
                timings = 1, order = listOf(192, 256, 384, 512),
                pages = mapOf(192 to pp(60L, 60L), 256 to pp(50L, 50L), 512 to List(2) { PagePace(pace, pace * 1000, wide.margin) })
            )
        )
        // 300 MB: 512 px is not held, so not checked; pages explore 384 px and choose.
        val s = open(runtime(), tuning(dir), memoryBytes = 300L shl 20)
        assertEquals(listOf(384, 384, 384), List(1 + TileTiming.EXPLORE_PAGES) { page(s, ::pageMs) })
        val c = keptTimes(dir)
        assertEquals("512 px at the margin it ran at: more tiles, a slower page", 384, c.size)
        assertEquals("pages keep the margin they ran at", listOf(g.margin, g.margin), c.pages[384]?.map { it.margin })
    }

    @Test
    fun ofTheSizesPagesExploreOnlyThoseNearTheBudgetShareBuffers() {
        // In 400 MiB a 512 px tile holds 300, a 384 px one 169; the pool up to 480 and 270 for them.
        val s = open(runtime(gpuModel = { FakeModel(bytesPerPixel = 1200) }), tuning(tmp.newFolder()), memoryBytes = 400L shl 20)
        assertEquals(setOf(192, 256, 384, 512), s.sizes)
        assertEquals(setOf(512), s.sizes.filter { s.shares(1000, 1500, it) }.toSet())
    }

    @Test
    fun pagesThatAlwaysRunOutOfTimeDropTheirSizeAndTheExplorationGoesOn() {
        val dir = tmp.newFolder()
        val s = open(runtime(), tuning(dir))
        page(s, ::pageMs)
        page(s, ::pageMs)
        assertEquals(mapOf(192 to pp(60L)), kept(dir).pages)
        // Pages paused by heat or battery saver mid-page, however many: nothing counts.
        repeat(3 * TileTiming.STOPPED_PAGES) { page(s, ::pageMs, stop = Fallback.PAUSED) }
        assertTrue(kept(dir).stopped.isEmpty())
        assertTrue(kept(dir).dropped.isEmpty())
        // 192 px pages run out of time from now on: none counts; at the fifth in a row it is dropped.
        repeat(TileTiming.STOPPED_PAGES - 1) { page(s, ::pageMs, stop = Fallback.TIMEOUT) }
        assertEquals(mapOf(192 to TileTiming.STOPPED_PAGES - 1), kept(dir).stopped)
        assertEquals(192, s.sizeFor(1000, 1500))
        page(s, ::pageMs, stop = Fallback.TIMEOUT)
        assertEquals(setOf(192), kept(dir).dropped)
        assertEquals(256, s.sizeFor(1000, 1500))
        // Every page runs out of time: each size is dropped in turn, and with none explored none is chosen; the exploration counts for nothing.
        var n = 0
        while (kept(dir).exploring && n++ < 3 * TileTiming.STOPPED_PAGES + 3) page(s, ::pageMs, stop = Fallback.TIMEOUT)
        assertEquals(TileChoice(), kept(dir))
        assertEquals("pages run in the usual size meanwhile", 192, s.sizeFor(1000, 1500))
        // The next open screens and explores afresh, its first exploration.
        open(runtime(), tuning(dir))
        assertEquals(TileChoice(timings = 1, order = listOf(192, 256, 384, 512)), kept(dir))
    }

    @Test
    fun aSizeShortOfMemoryAtEveryOpenLeavesTheExplorationAtTheThird() {
        val dir = tmp.newFolder()
        open(runtime(), tuning(dir))
        val low = 300L shl 20
        val s = open(runtime(), tuning(dir), memoryBytes = low)
        repeat(9) { page(s, ::pageMs) }
        repeat(TileTiming.WAIT_OPENS - 2) { open(runtime(), tuning(dir), memoryBytes = low) }
        assertEquals(TileTiming.WAIT_OPENS - 1, kept(dir).waited)
        assertEquals(0, kept(dir).size)
        // The third open short of memory: 512 px leaves, and the sizes explored choose.
        val last = open(runtime(), tuning(dir), memoryBytes = low)
        val c = kept(dir)
        assertEquals(384, c.size)
        assertEquals(listOf(192, 256, 384), c.order)
        assertEquals(384, last.sizeFor(1000, 1500))
    }

    @Test
    fun aSizeHoldingMoreThanTheBudgetAtItsCheckWaitsForALaterOpen() {
        val dir = tmp.newFolder()
        // 3,000 bytes a pixel: 384 px tiles hold 442 MB, within the 512 MB a tile may take, past 300 MB; 512 px ones 786 MB.
        val heavy = { FakeModel(bytesPerPixel = 3000) }
        assertEquals(384, open(runtime(gpuModel = heavy), tuning(dir)).size)
        assertEquals("512 px over the budget when timed", listOf(192, 256, 384), kept(dir).order)
        val low = runtime(gpuModel = heavy)
        val s = open(low, tuning(dir), memoryBytes = 300L shl 20)
        assertTrue("checked, over the budget", 384 in gpuWidths(low))
        assertEquals(256, s.size)
        assertEquals(listOf(192, 256, 384), kept(dir).order)
        assertEquals(384, open(runtime(gpuModel = heavy), tuning(dir)).size)
    }

    // ------------------------------------------------------------------ opening: crash protection and fallbacks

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
        // Sizes past 192 timed past the spike bound: only 192 px is screened, and pages run it.
        val s = open(runtime(gpuMs = { w -> if (w <= 192) 120 else spike + 1 }), tuning(dir))
        assertEquals(192, s.size)
        assertEquals(TileChoice(0, timings = 1, order = listOf(192)), kept(dir))
        assertFalse(s.shrink())
        repeat(3) { page(s, { 120L }) }
        assertEquals(192, kept(dir).size)
    }

    @Test
    fun aSizeThatFailsToRunFallsBackAndIsRemembered() {
        val dir = tmp.newFolder()
        val runtime = runtime(gpuModel = { FakeModel(failsAbove = 256) })
        val s = open(runtime, tuning(dir))
        assertTrue(s.model.onGpu)
        assertTrue("fp16 kept", s.fp16)
        assertEquals(256, s.size)
        assertEquals(TileChoice(0, 383, 0, 1, order = listOf(192, 256)), kept(dir))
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
    fun aSizeAtTheCapPastTheGpuBufferLowersNoCeiling() {
        val dir = tmp.newFolder()
        // Every size from 192 px up takes a buffer past the GPU's: the GPU's limit, not a size too large for the device.
        val s = open(runtime(gpuModel = { FakeModel(bufferAbove = 128) }), tuning(dir))
        assertEquals(128, s.size)
        assertEquals(TileChoice(128, timings = 1), kept(dir))
    }

    @Test
    fun aSizeTheAppEndedOnIsNotTriedAgain() {
        val dir = tmp.newFolder()
        TileChoices(dir).put("Test GPU|fp16|model-a", TileChoice(trying = 384))
        val runtime = runtime()
        val s = open(runtime, tuning(dir))
        assertEquals(256, s.size)
        assertTrue(gpuWidths(runtime).none { it >= 384 })
        assertEquals(TileChoice(0, 383, 0, 1, order = listOf(192, 256)), kept(dir))
        // Ended while exploring 512 px pages for the first time: settled below it at the next open.
        TileChoices(dir).put("Test GPU|fp16|model-a", TileChoice(0, trying = 512, timings = 1, order = listOf(192, 256, 384, 512), pages = mapOf(512 to pp(90L))))
        assertEquals(384, open(runtime(), tuning(dir)).size)
        assertEquals(TileChoice(0, 511, 0, 1, order = listOf(192, 256, 384)), kept(dir))
    }

    /** An exploration kept with 192 to 384 px explored at [pageMs] and 512 px still to explore, [trying] it. */
    private fun allButLargest(dir: File, trying: Int = 0) = TileChoices(dir).put(
        "Test GPU|fp16|model-a",
        TileChoice(0, trying = trying, timings = 1, order = listOf(192, 256, 384, 512), pages = listOf(192, 256, 384).associateWith { pp(pageMs(it), pageMs(it)) })
    )

    /** The size chosen with 192 to 384 px explored at [pageMs]: 384 px, as when 512 px runs past the bound. */
    private val explored3 = 384

    @Test
    fun theAppEndingOnTheLastSizeToExploreLeavesTheOthersToChoose() {
        val dir = tmp.newFolder()
        allButLargest(dir, trying = 512)
        assertEquals(explored3, open(runtime(), tuning(dir)).sizeFor(1000, 1500))
        val c = kept(dir)
        assertEquals(explored3, c.size)
        assertEquals(511, c.ceiling)
        assertEquals(listOf(192, 256, 384), c.order)
        // The next open checks the size chosen alone.
        val again = runtime()
        assertEquals(explored3, open(again, tuning(dir)).sizeFor(1000, 1500))
        assertTrue(gpuWidths(again).all { it == explored3 })
        assertEquals(c, kept(dir))
    }

    @Test
    fun aSizeKnownToRunIsNotMarkedAtLaterChecksAndADroppedOneIsNotChecked() {
        val dir = tmp.newFolder()
        val key = "Test GPU|fp16|model-a"
        // What is kept as each tile past the cap runs.
        val seen = ArrayList<Pair<Int, Int>>()
        val watched = { runtime(gpuMs = { w -> if (w > TileSizing.DEFAULT_MAX) seen += w to TileChoices(dir).get(key).trying; lightMs(w) }) }
        open(watched(), tuning(dir))
        assertTrue("timed: marked while it first runs", (512 to 512) in seen)
        seen.clear()
        // A later open while exploring: every size ran in the timing, none marked at its check.
        open(watched(), tuning(dir))
        assertTrue(seen.map { it.first }.containsAll(listOf(256, 384, 512)))
        assertTrue(seen.all { it.second == 0 })
        // A size neither timed nor run on pages is marked at its check; one with pages is known to run.
        TileChoices(dir).put(key, kept(dir).copy(pages = mapOf(384 to pp(90L))))
        seen.clear()
        open(watched(), tuning(dir))
        assertTrue((512 to 512) in seen)
        assertTrue((256 to 256) in seen)
        assertTrue(seen.filter { it.first == 384 }.let { r -> r.isNotEmpty() && r.all { it.second == 0 } })
        // A dropped size is not checked again.
        TileChoices(dir).put(key, kept(dir).copy(pages = mapOf(384 to pp(spike + 1)), dropped = setOf(384)))
        val dropped = runtime()
        open(dropped, tuning(dir))
        assertTrue(384 !in gpuWidths(dropped))
        assertTrue(512 in gpuWidths(dropped))
    }

    @Test
    fun theLastSizeToExploreFailingItsCheckLeavesTheOthersToChoose() {
        val dir = tmp.newFolder()
        allButLargest(dir)
        open(runtime(gpuModel = { FakeModel(breaksAbove = 384) }), tuning(dir))
        assertEquals(explored3, kept(dir).size)
        assertEquals(listOf(192, 256, 384), kept(dir).order)
    }

    @Test
    fun theLastSizeToExploreFailingOnAPageLeavesTheOthersToChoose() {
        val dir = tmp.newFolder()
        val s = open(runtime(), tuning(dir))
        repeat(9) { page(s, ::pageMs) }
        assertEquals(512, s.sizeFor(1000, 1500))
        // 512 px fails on its first page: given up; the next counted page chooses among the others.
        assertTrue(s.shrink(512))
        assertEquals(0, kept(dir).size)
        assertEquals(explored3, page(s, ::pageMs))
        assertEquals(explored3, kept(dir).size)
        val again = runtime()
        assertEquals(explored3, open(again, tuning(dir)).sizeFor(1000, 1500))
        assertTrue(gpuWidths(again).all { it == explored3 })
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
        assertEquals("the largest sizes still tried", 512, s.size)
        assertEquals(Int.MAX_VALUE, kept(dir).ceiling)
    }

    @Test
    fun aSizeWhoseCheckFailsLeavesTheExploration() {
        val dir = tmp.newFolder()
        // Wrong output on tiles wider than 256, as a feature map past a GPU buffer gives: seams and the CPU's check catch it.
        val s = open(runtime(gpuModel = { FakeModel(breaksAbove = 256) }), tuning(dir))
        assertEquals(256, s.size)
        assertEquals(TileChoice(0, timings = 1, order = listOf(192, 256)), kept(dir))
    }

    @Test
    fun whenNoSizeToExplorePassesItsCheckAUsualOneIsChosen() {
        val dir = tmp.newFolder()
        // Every candidate breaks; 128 px tiles do not.
        val s = open(runtime(gpuModel = { FakeModel(breaksAbove = 128) }), tuning(dir))
        assertEquals(128, s.size)
        assertEquals(TileChoice(128, timings = 1), kept(dir))
        // One still to explore, past this open's memory: it waits, and nothing is chosen yet.
        val waiting = tmp.newFolder()
        TileChoices(waiting).put("Test GPU|fp16|model-a", TileChoice(timings = 1, order = listOf(192, 256, 512)))
        val low = open(runtime(gpuModel = { FakeModel(breaksAbove = 128) }), tuning(waiting), memoryBytes = 300L shl 20)
        assertEquals(128, low.size)
        assertEquals(TileChoice(timings = 1, order = listOf(512), waited = 1), kept(waiting))
    }

    @Test
    fun aSessionShrinksAfterAFailureOfASizePastTheCap() {
        val dir = tmp.newFolder()
        val s = open(runtime(), tuning(dir))
        assertEquals(512, s.size)
        assertFalse("at the cap: nothing to give up", s.shrink(192))
        assertTrue(s.shrink(384))
        assertEquals(TileChoice(0, 383, 0, 1, order = listOf(192, 256)), kept(dir))
        assertNull(dir.listFiles()!!.firstOrNull { it.name.endsWith(".tmp") })
        // A page past the GPU's buffer: smaller tiles from then on, the size given up.
        val again = open(runtime(), tuning(dir))
        assertTrue(again.smaller(256))
        assertEquals(TileChoice(0, 255, 0, 1, order = listOf(192)), kept(dir))
    }

    @Test
    fun aPrecisionWhereNoSizePassesIsTimedOnce() {
        val dir = tmp.newFolder()
        // fp16 seams show at every size and margin: fp32 runs.
        val noisy = { FakeRuntime(make = { onGpu, half -> if (onGpu) Clocked(FakeModel(edgeNoise = half), now, ::lightMs) else FakeModel(onGpu = false) }) }
        val first = noisy()
        val s = open(first, tuning(dir))
        assertFalse(s.fp16)
        assertEquals(512, s.size)
        assertEquals(TileChoice(TileChoice.NONE, timings = 1), kept(dir))
        assertTrue("fp16 timed", 512 in (first.opened[1] as Clocked).widths)
        // Opened again: fp16 not tried; fp32 goes on exploring, not timed again.
        val again = noisy()
        assertEquals(512, open(again, tuning(dir)).size)
        assertTrue(again.askedFp16.none { it })
        assertEquals(TileChoice(TileChoice.NONE, timings = 1), kept(dir))
        assertEquals(1, TileChoices(dir).get("Test GPU|fp32|model-a").timings)
    }

    @Test
    fun sizesExploredAsOftenAsMayBeAreNotExploredAgain() {
        val dir = tmp.newFolder()
        // Shrunk after its last exploration: no choice, no explorations left.
        TileChoices(dir).put("Test GPU|fp16|model-a", TileChoice(0, 383, 0, TileTiming.MAX_TIMINGS))
        val runtime = runtime()
        assertEquals(TileSizing.DEFAULT_MAX, open(runtime, tuning(dir)).size)
        assertTrue(gpuWidths(runtime).all { it == TileSizing.DEFAULT_MAX })
        assertEquals(TileChoice(TileSizing.DEFAULT_MAX, 383, 0, TileTiming.MAX_TIMINGS), kept(dir))
    }

    @Test
    fun eachPrecisionKeepsItsOwnChoice() {
        val dir = tmp.newFolder()
        val runtime = FakeRuntime(
            gpu = GpuInfo("Test GPU", 2048, Fp16Modes.NONE, Long.MAX_VALUE),
            make = { onGpu, _ -> if (onGpu) Clocked(FakeModel(), now, ::lightMs) else FakeModel(onGpu = false) }
        )
        assertEquals(512, open(runtime, tuning(dir)).size)
        assertEquals(TileChoice(0, timings = 1, order = listOf(192, 256, 384, 512)), TileChoices(dir).get("Test GPU|fp32|model-a").copy(tileMs = emptyMap()))
        assertEquals(TileChoice(), kept(dir))
    }

    // ------------------------------------------------------------------ pages run through the engine

    /** A gray page small enough to run fast, of 9 tiles or more in sizes up to 256 px: past the [TileTiming.PACED_TILES] and the first a pace takes. */
    private fun smallPage() = Bitmap.createBitmap(500, 700, Bitmap.Config.ARGB_8888).apply { eraseColor(0xFF808080.toInt()) }

    @Test
    fun pagesRunInTheSizeExploredAndACanceledOrHeldPageBehavesAsBefore() {
        val dir = tmp.newFolder()
        val runtime = runtime(gpuMs = { w -> pageMs(w) })
        val s = open(runtime, tuning(dir))
        val model = runtime.opened.last() as Clocked
        val src = smallPage()
        fun run(canceled: () -> Boolean = { false }, hold: () -> Boolean = { false }): Int {
            val from = model.widths.size
            TileEngine.run(s, src, canceled = canceled, clock = { now[0] }, hold = hold).also { r ->
                r.bitmap?.recycle()
                s.heard(r.stats)
            }
            return model.widths.drop(from).max()
        }
        assertEquals(listOf(192, 192), List(2) { run() })
        // Canceled after two tiles: nothing heard, the page does not count.
        val from = model.widths.size
        assertThrows(CancellationException::class.java) { run(canceled = { model.widths.size - from >= 2 }) }
        assertEquals(mapOf(192 to pp(60L)), kept(dir).pages)
        // Held by the reader for a while before a tile: the hold is waited out, the page counts at its tiles' pace.
        var polls = 0
        assertEquals(192, run(hold = { polls++ in 2..4 }))
        assertTrue(polls > 4)
        assertEquals(mapOf(192 to pp(60L, 60L)), kept(dir).pages)
        assertEquals("the next size explored", 256, run())
        src.recycle()
    }

    @Test
    fun aShrunkPageNeitherExploresNorDrifts() {
        val dir = tmp.newFolder()
        var slow = false
        val fresh = { runtime(gpuMs = { w -> if (slow) 200 else pageMs(w) }) }
        val src = smallPage()
        // A page shrunk as it is made: tiles at wider margins, each tile's time with its resample.
        fun run(s: Session, shrunk: Boolean): RunStats =
            TileEngine.run(s, src, clock = { now[0] }, shrinkTo = if (shrunk) intArrayOf(src.width, src.height) else null).let { r -> r.bitmap?.recycle(); s.heard(r.stats); r.stats }
        val s = open(fresh(), tuning(dir))
        repeat(2) { run(s, false) }
        assertEquals(mapOf(192 to pp(60L)), kept(dir).pages)
        val shrunk = run(s, true)
        assertEquals(0, shrunk.size)
        assertTrue(shrunk.tiles >= TileTiming.PACED_TILES + 1)
        assertEquals("not counted", mapOf(192 to pp(60L)), kept(dir).pages)
        run(s, false)
        assertEquals("the page after it runs while the clock ramps", mapOf(192 to pp(60L)), kept(dir).pages)
        run(s, false)
        assertEquals(mapOf(192 to pp(60L, 60L)), kept(dir).pages)
        // Chosen, its pace set: shrunk pages far slower than it count no drift.
        TileChoices(dir).put("Test GPU|fp16|model-a", kept(dir).copy(size = 192, pages = mapOf(192 to List(TileTiming.EXPLORE_PAGES + TileTiming.BASE_PAGES) { PagePace(60, 60_000) })))
        val held = open(fresh(), tuning(dir))
        repeat(2) { run(held, false) }
        slow = true
        repeat(TileTiming.SLOW_PAGES) { run(held, true) }
        assertEquals(0, kept(dir).misses)
        repeat(2) { run(held, false) }
        assertEquals("a plain slow page after the clock ramps does", 1, kept(dir).misses)
        src.recycle()
    }
}
