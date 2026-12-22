package minty.emanata.ai

import android.app.Application
import android.graphics.Bitmap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
import java.util.concurrent.CancellationException

/** The GPU timed against the CPU: the rule, the timing and its cut-off, what is kept and under which key, and how opening uses it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class EngineChoiceTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val now = longArrayOf(0)
    private val used = longArrayOf(0)
    private val wall = longArrayOf(1_000_000)
    private var cpuReads = 0

    /** [inner], each run moving the wall clock by [wall] ms and the CPU clock by [cpu] ms, by the run's index. */
    private inner class Timed(val inner: FakeModel, val wall: (Int) -> Long, val cpu: (Int) -> Long = { 0 }) : TileModel by inner {
        var runs = 0

        override fun run(src: Bitmap, input: Box, dst: Bitmap?, crop: Box?, dx: Int, dy: Int): Dims? {
            val i = runs++
            now[0] += wall(i)
            used[0] += cpu(i)
            return inner.run(src, input, dst, crop, dx, dy)
        }
    }

    private fun engines(settleMs: Long = 0) = EngineTiming(cpuClock = { cpuReads++; used[0] }, settleMs = settleMs, wallClock = { wall[0] })

    private val g = Geometry(2, 0, 5)
    private val tiles192 = TileTiming.tilesFor(TileTiming.PAGE, 192, g)

    private fun page(pageMs: Long, cpuMs: Long = pageMs) = PageTime(192, pageMs, cpuMs)

    // ------------------------------------------------------------------ the rule

    @Test
    fun theCpuMustBe1Point7TimesAsFastToBeChosen() {
        val gpu = page(1700, 100)
        assertEquals("CPU 1,000 ms: 1,700 = 1,000 x 1.7", Engine.CPU, EngineTiming.pick(gpu, page(1000, 4000)))
        assertEquals("CPU 1,001 ms: not 1.7x as fast", Engine.GPU, EngineTiming.pick(gpu, page(1001, 4000)))
        assertEquals(Engine.GPU, EngineTiming.pick(gpu, page(1400, 4000)))
        assertEquals("the GPU faster", Engine.GPU, EngineTiming.pick(gpu, page(2000, 50)))
        assertEquals("no CPU tile", Engine.GPU, EngineTiming.pick(gpu, null))
    }

    @Test
    fun theCpuClearsTheSameBarForModelsAsForPlainPages() {
        assertEquals(minty.emanata.reader.Calibration.CPU_FASTER, EngineTiming.CPU_FASTER, 0.0)
    }

    @Test
    fun withinTheBarTheGpuRunsWhateverTheCpuTimes() {
        val gpu = page(1000, 300)
        assertEquals("1.6x as fast, a tenth of the GPU's CPU time", Engine.GPU, EngineTiming.pick(gpu, page(625, 30)))
        assertEquals(Engine.GPU, EngineTiming.pick(gpu, page(900, 299)))
        assertEquals(Engine.GPU, EngineTiming.pick(gpu, page(1200, 100)))
    }

    /**
     * The reference tablet's figures (batch 26 AICPU), ms a page: the GPU's figure against the
     * CPU's timing (s1, s2 on the earlier rule; s4, and s5 for the compact model) and, for the
     * one CPU pick, its trial pages. At 1.2x the light upscaler went to the CPU on its pages
     * (712 against 438: 1.63x), and the compact model at s1/s2 on its timing (1.49-1.51x).
     */
    @Test
    fun theRecordedModelsStayOnTheGpu() {
        val timed = mapOf(
            "faster s1" to (763L to 648L), "faster s2" to (746L to 702L), "faster s4" to (712L to 513L),
            "compact s1" to (14_120L to 9_504L), "compact s2" to (14_237L to 9_450L), "compact s5" to (10_137L to 9_072L),
            "8x32 s1" to (2_527L to 3_132L), "8x32 s2" to (2_198L to 2_052L), "8x32 s4" to (2_011L to 2_268L),
            "c4f32 s1" to (1_615L to 1_674L), "c4f32 s2" to (1_581L to 1_620L), "c4f32 s4" to (1_649L to 1_458L)
        )
        for ((run, t) in timed) {
            assertEquals("$run: no trial", Engine.GPU, EngineTiming.pick(page(t.first), page(t.second)))
        }
        // Had its trial run: its pages at 6.0 and 10.2 ms a tile, 438 ms a page.
        val tiles = 54
        val onTrial = EngineChoice(Engine.CPU, page(712, 289), page(513, 792), false, 1427)
        val one = EngineTiming.tried(onTrial, 6_000, tiles, wall[0])
        val done = EngineTiming.tried(one, 10_240, tiles, wall[0])
        assertEquals(438L, done.cpu!!.pageMs)
        assertEquals(Engine.GPU, done.engine)
        assertEquals(0L, done.heldAt)
        assertEquals("at the old 1.2x it held", true, 712 > 438 * 1.2)
    }

    @Test
    fun aCpuOnTrialMustHoldTwiceAtLeastTheGapApart() {
        val gpu = page(1800, 100)
        // Its timing: 900 ms, twice as fast: on trial.
        val timed = EngineChoice(Engine.CPU, gpu, page(900, 4000), false, 1500)
        assertTrue(timed.onTrial)
        val tiles = 50
        val one = EngineTiming.tried(timed, 18_000, tiles, wall[0])
        assertTrue("one page of ${EngineTiming.TRIAL_PAGES}", one.onTrial)
        assertEquals(listOf(18_000L), one.pages)
        // Pages at 18 and 20 ms a tile: 950 ms a page, still 1.89x as fast: held once, the GPU until the second trial.
        val held = EngineTiming.tried(one, 20_000, tiles, wall[0])
        assertEquals(Engine.GPU, held.engine)
        assertEquals(wall[0], held.heldAt)
        assertEquals(PageTime(192, 950, 4000), held.cpu)
        assertFalse(held.onTrial)
        val gap = EngineTiming.TRIAL_GAP_MS
        assertFalse(EngineTiming.secondTrialDue(held, wall[0] + gap - 1))
        assertTrue(EngineTiming.secondTrialDue(held, wall[0] + gap))
        assertTrue("a clock set back", EngineTiming.secondTrialDue(held, wall[0] - 1))
        assertEquals("an hour", 3_600_000L, gap)
        // The second: on trial with the first's time; its pages hold again: the CPU kept.
        val second = EngineChoice(Engine.CPU, gpu, page(900, 4000), false, 1500, heldAt = held.heldAt)
        assertTrue(second.onTrial)
        val kept = EngineTiming.tried(EngineTiming.tried(second, 18_000, tiles, wall[0] + gap), 20_000, tiles, wall[0] + gap)
        assertEquals(Engine.CPU, kept.engine)
        assertFalse(kept.onTrial)
        assertEquals(held.heldAt, kept.heldAt)
        assertFalse(EngineTiming.secondTrialDue(kept, wall[0] + 10 * gap))
        // Pages at 20 and 22 ms: 1,050 ms, 1.71x: held; at 21 and 23, 1,100 ms, 1.64x: the GPU for good, first or second.
        assertEquals(wall[0], EngineTiming.tried(EngineTiming.tried(timed, 20_000, tiles, wall[0]), 22_000, tiles, wall[0]).heldAt)
        for (trial in listOf(timed, second)) {
            val lost = EngineTiming.tried(EngineTiming.tried(trial, 21_000, tiles, wall[0] + gap), 23_000, tiles, wall[0] + gap)
            assertEquals(Engine.GPU, lost.engine)
            assertEquals(0L, lost.heldAt)
            assertEquals(1100L, lost.cpu!!.pageMs)
            assertFalse(EngineTiming.secondTrialDue(lost, wall[0] + 10 * gap))
            assertEquals("decided: later pages change nothing", lost, EngineTiming.tried(lost, 1_000, tiles, wall[0]))
        }
        assertEquals(kept, EngineTiming.tried(kept, 90_000, tiles, wall[0]))
        val gpuPick = EngineChoice(Engine.GPU, gpu, page(1500, 4000), true, 900)
        assertEquals(gpuPick, EngineTiming.tried(gpuPick, 1_000, tiles, wall[0]))
        assertFalse(EngineTiming.secondTrialDue(gpuPick, wall[0] + 10 * gap))
        assertEquals("pages that keep running out of time: the GPU", Engine.GPU, EngineTiming.stalled(one).engine)
        assertEquals("for good, on a second trial too", 0L, EngineTiming.stalled(second).heldAt)
        assertEquals(kept, EngineTiming.stalled(kept))
    }

    /**
     * The sessions [EngineTiming.TRIAL_GAP_MS] rests on: OpenComic AI Upscale 2x compact on the
     * reference tablet (batch 26 AICPU), its explore opens at 21:23:15 and 21:53:22 with GPU
     * pages at 285-350 MHz (13.0-13.8 s a page, the CPU's 11.0-11.6 s), and at 23:21:06 at
     * 421 MHz (8.1-10.3 s), copied in as times of day.
     */
    @Test
    fun theTrialGapReplaysTheRecordedSessions() {
        fun at(h: Int, m: Int, s: Int) = ((h * 60L + m) * 60 + s) * 1000
        val s1 = at(21, 23, 15)
        val s2 = at(21, 53, 22)
        val s5 = at(23, 21, 6)
        val gpu = page(13_400, 2_000)
        fun heldAt(t: Long) = EngineChoice(Engine.GPU, gpu, page(11_300, 30_000), false, 2_100, heldAt = t)
        // A first trial held in s1, the GPU still slow: s2 is too soon for the second.
        assertFalse(EngineTiming.secondTrialDue(heldAt(s1), s2))
        // s5, the clock changed: due, from s1 and from s2 alike.
        assertTrue(EngineTiming.secondTrialDue(heldAt(s1), s5))
        assertTrue(EngineTiming.secondTrialDue(heldAt(s2), s5))
        // The gap lies between the recorded ones: over 30 minutes, under 88.
        assertTrue(EngineTiming.TRIAL_GAP_MS in (s2 - s1 + 1)..(s5 - s2))
    }

    @Test
    fun anUntimedGpuIsKeptAsOneLineAndReadBack() {
        val c = EngineChoice.untimed(256, 40)
        assertTrue(c.failed)
        assertEquals(c, EngineChoice.parse(c.text()))
        assertFalse(EngineChoice(Engine.GPU, page(100), page(200), false, 40).failed)
        assertFalse(EngineChoice(Engine.GPU, page(100), null, false, 40).failed)
    }

    @Test
    fun aChoiceIsKeptAsOneLineAndReadBack() {
        val c = EngineChoice(Engine.CPU, PageTime(384, 1900, 40), PageTime(192, 1400, 5600), cut = false, tookMs = 2100)
        assertEquals("cpu 384 1900 40 192 1400 5600 0 2100 - 0", c.text())
        assertEquals(c, EngineChoice.parse(c.text()))
        val held = c.copy(engine = Engine.GPU, pages = listOf(26_000, 27_500), heldAt = 1_797_541_479_830)
        assertEquals("gpu 384 1900 40 192 1400 5600 0 2100 26000,27500 1797541479830", held.text())
        assertEquals(held, EngineChoice.parse(held.text()))
        val kept = held.copy(engine = Engine.CPU)
        assertEquals(kept, EngineChoice.parse(kept.text()))
        val cut = EngineChoice(Engine.GPU, PageTime(192, 900, 30), PageTime(192, 2000, 8000), cut = true, tookMs = 1200)
        assertEquals(cut, EngineChoice.parse(cut.text()))
        val noCpu = EngineChoice(Engine.GPU, PageTime(192, 900, 30), null, cut = false, tookMs = 800)
        assertEquals(noCpu, EngineChoice.parse(noCpu.text()))
        for (
            bad in listOf(
                null, "", "gpu 192 900", "gpu 192 900 30 0 -1 -1 0 800 -", "npu 192 900 30 0 -1 -1 0 800 - 0", "gpu 0 900 30 0 -1 -1 0 800 - 0",
                "gpu 192 900 30 0 -1 -1 2 800 - 0", "gpu 192 x 30 0 -1 -1 0 800 - 0", "cpu 192 900 30 192 500 900 0 800 1,x 0", "cpu 192 900 30 192 500 900 0 800 -5 0",
                "gpu 192 900 30 0 -1 -1 0 800 - -1", "gpu 192 900 30 0 -1 -1 0 800 - x",
                // A CPU kept that held no trial.
                "cpu 192 900 30 192 500 900 0 800 100,200 0"
            )
        ) {
            assertNull(bad, EngineChoice.parse(bad))
        }
    }

    @Test
    fun theChoiceIsKeptPerGpuPrecisionAndModelKey() {
        val choices = TileChoices(tmp.newFolder())
        val key = TileTuning.keyOf("model-a", "build-1")
        val tuning = TileTuning(emptyList(), choices, key, engines = engines())
        val c = EngineChoice(Engine.CPU, page(1000), page(500), false, 900)
        tuning.engineChosen("GPU A", "fp32", c)
        assertEquals(c, tuning.engine("GPU A", "fp32"))
        assertNull("another precision", tuning.engine("GPU A", "fp16"))
        assertNull("another GPU", tuning.engine("GPU B", "fp32"))
        assertNull("another OS build", TileTuning(emptyList(), choices, TileTuning.keyOf("model-a", "build-2")).engine("GPU A", "fp32"))
        assertNull("other model files", TileTuning(emptyList(), choices, TileTuning.keyOf("model-b", "build-1")).engine("GPU A", "fp32"))
        assertEquals("GPU A|fp32|engine v${EngineTiming.VERSION}|v${TileTuning.VERSION}|build-1|model-a", EngineTiming.key("GPU A", "fp32", key))
        assertEquals("not a tile choice", TileChoice(), choices.get("GPU A|fp32|$key"))
    }

    // ------------------------------------------------------------------ the timing

    @Test
    fun tilesSettleThenAreTimedAtTheirMean() {
        // A first run of 50 ms, then 30 ms tiles, one of 90 among them.
        val m = Timed(FakeModel(), { i -> if (i == 0) 50 else if (i == 6) 90 else 30 }, { i -> if (i == 0) 9 else 2 })
        val r = engines(settleMs = 100).time(m, 192, g, { now[0] }, { false })
        // Settling: 50, 80, 110 ms; then at least 3 tiles over at least 300 ms: 8 of them, the 90 ms one included.
        assertEquals(1 + 2 + 8, r.ran)
        assertEquals("300 ms over 8 tiles", PageTime(192, 300L * tiles192 / 8, 2L * tiles192), r.page)
        assertEquals(410L, r.tookMs)
        assertFalse(r.cut)
        assertFalse(r.failed)
        assertEquals(1 + 2 + 8, m.runs)
        assertEquals("its buffers freed after", 1, m.inner.trims.get())
    }

    @Test
    fun aCpuThatFallsBehindIsCutOffOnceItsTimedTilesAreIn() {
        val gpu = page(30L * tiles192, 10L * tiles192)
        // 40 ms tiles: 1.33 times the GPU's page, past a fifth.
        val m = Timed(FakeModel(onGpu = false), { 40 }, { 160 })
        val r = engines().time(m, 192, g, { now[0] }, { false }, against = gpu)
        assertTrue(r.cut)
        assertEquals("the first and ${EngineTiming.TIMED_TILES} timed", 1 + EngineTiming.TIMED_TILES, r.ran)
        assertEquals("the page it was cut off at", PageTime(192, 40L * tiles192, 160L * tiles192), r.page)
        assertEquals(160L, r.tookMs)
    }

    @Test
    fun oneSlowTimedTileAmongFastOnesDoesNotCutTheCpu() {
        // The CPU must be 1.7x as fast, under 17.6 ms a tile.
        val gpu = page(30L * tiles192, 1L * tiles192)
        // A 40 ms tile (another thread ran) first among 2 ms ones: 14.7 ms a tile over three.
        val m = Timed(FakeModel(onGpu = false), { i -> if (i == 1) 40 else 2 }, { 20 })
        val r = engines().time(m, 192, g, { now[0] }, { false }, against = gpu)
        assertFalse(r.cut)
        // Timed on past the third tile, the 40 ms one among them.
        assertTrue(r.ran > 1 + EngineTiming.TIMED_TILES)
        assertEquals(Engine.CPU, EngineTiming.pick(gpu, r.page))
    }

    @Test
    fun theMeanOverTheTimedSpanKeepsTheMsClocksRoundingSmall() {
        // Tiles of 5.5 ms as a ms clock reads them: 5 and 6 in turn. A median would say 5 or 6, 9 % off.
        val m = Timed(FakeModel(onGpu = false), { i -> if (i % 2 == 0) 5 else 6 }, { 1 })
        val r = engines().time(m, 192, g, { now[0] }, { false })
        val timed = r.ran - 1
        val wall = (1..timed).sumOf { i -> if (i % 2 == 0) 5L else 6L }
        assertEquals(wall * tiles192 / timed, r.page!!.pageMs)
        assertTrue(kotlin.math.abs(r.page.pageMs - 55L * tiles192 / 10) <= tiles192 / 10)
    }

    @Test
    fun aCpuWhoseFirstTileAloneTakesPastTheGpuPageOverTheBarIsCutOffAtOnce() {
        val gpu = page(1000, 100)
        // 600 ms: past 1,000 / 1.7.
        val m = Timed(FakeModel(onGpu = false), { i -> if (i == 0) 600 else 5 }, { 4000 })
        val r = engines().time(m, 192, g, { now[0] }, { false }, against = gpu)
        assertTrue(r.cut)
        assertEquals(1, r.ran)
        assertEquals(PageTime(192, 600, 4000), r.page)
        // A first tile within it runs on.
        val fast = Timed(FakeModel(onGpu = false), { i -> if (i == 0) 580 else 5 }, { 20 })
        val on = engines().time(fast, 192, g, { now[0] }, { false }, against = gpu)
        assertFalse(on.cut)
        assertEquals(PageTime(192, 5L * tiles192, 20L * tiles192), on.page)
    }

    @Test
    fun aCpuSlowWhileSettlingIsJudgedOnlyOnceTimed() {
        val gpu = page(30L * tiles192, 10L * tiles192)
        // 60 ms tiles while the clock ramps (200 ms), then 15 ms: it wins.
        val m = Timed(FakeModel(onGpu = false), { i -> if (i < 4) 60 else 15 }, { 80 })
        val r = engines(settleMs = 200).time(m, 192, g, { now[0] }, { false }, against = gpu)
        assertFalse(r.cut)
        assertEquals(PageTime(192, 15L * tiles192, 80L * tiles192), r.page)
        // Slow once settled too (20 ms: 1.5x as fast): cut off once its timed tiles are in.
        val slow = Timed(FakeModel(onGpu = false), { i -> if (i < 4) 60 else 20 }, { 160 })
        val cut = engines(settleMs = 200).time(slow, 192, g, { now[0] }, { false }, against = gpu)
        assertTrue(cut.cut)
        assertEquals("the first, 3 settling, 3 timed", 7, cut.ran)
    }

    @Test
    fun aHoldWhileSettlingStartsSettlingAgainOnceTheReaderLetsGo() {
        val gpu = page(30L * tiles192, 10L * tiles192)
        var holding = false
        // Settled at 15 ms tiles, then the reader holds for 300 ms during run 2; after it the clock has dropped: 3 tiles of 60 ms, then 15 again.
        val m = Timed(FakeModel(onGpu = false), { i -> if (i == 2) 300L.also { holding = true } else if (i in 3..5) 60L else 15L }, { 80 })
        val r = engines(settleMs = 200).time(m, 192, g, { now[0] }, { false }, hold = { holding.also { holding = false } }, against = gpu)
        assertFalse("the cold tiles settle again rather than judge it", r.cut)
        assertEquals(PageTime(192, 15L * tiles192, 80L * tiles192), r.page)
    }

    @Test
    fun aFirstRunTheReaderHeldDuringDoesNotCutTheCpu() {
        val gpu = page(1000, 100)
        var holding = false
        // The first run takes past the GPU's page, but the reader held meanwhile.
        val m = Timed(FakeModel(onGpu = false), { i -> if (i == 0) 1300L.also { holding = true } else 5L }, { 4 })
        val r = engines().time(m, 192, g, { now[0] }, { false }, hold = { holding.also { holding = false } }, against = gpu)
        assertFalse(r.cut)
        assertEquals(PageTime(192, 5L * tiles192, 4L * tiles192), r.page)
    }

    @Test
    fun aCpuInTheRunningTakesAtMostAPageOfTiles() {
        val gpu = page(30L * tiles192, 1000L * tiles192)
        // 1 ms tiles would take 300 timed runs; a page holds fewer.
        assertTrue(tiles192 < EngineTiming.MAX_RUNS)
        val m = Timed(FakeModel(onGpu = false), { 1 }, { 4 })
        val r = engines(settleMs = 20).time(m, 192, g, { now[0] }, { false }, against = gpu)
        assertFalse(r.cut)
        assertEquals(tiles192, r.ran)
        assertEquals(PageTime(192, 1L * tiles192, 4L * tiles192), r.page)
        // Without a GPU to beat, the timed tiles are bounded alone.
        val free = Timed(FakeModel(), { 1 }, { 1 })
        assertEquals(1 + 19 + EngineTiming.MAX_RUNS, engines(settleMs = 20).time(free, 192, g, { now[0] }, { false }).ran)
    }

    @Test
    fun aCpuWithinTheBarIsCutOffWhateverItsCpuTime() {
        // 1.5x as fast, less CPU time than the GPU.
        val gpu = page(30L * tiles192, 50L * tiles192)
        val m = Timed(FakeModel(onGpu = false), { 20 }, { 40 })
        val r = engines().time(m, 192, g, { now[0] }, { false }, against = gpu)
        assertTrue(r.cut)
        assertEquals(1 + EngineTiming.TIMED_TILES, r.ran)
        assertEquals(Engine.GPU, EngineTiming.pick(gpu, r.page))
    }

    @Test
    fun aRunDuringWhichTheReaderHeldIsNotCounted() {
        var holding = false
        // Run 2 takes 500 ms, and the reader holds as it ends.
        val m = Timed(FakeModel(), { i -> if (i == 2) 500L.also { holding = true } else 30L }, { 1 })
        val r = engines().time(m, 192, g, { now[0] }, { false }, hold = { holding.also { holding = false } })
        assertEquals(PageTime(192, 30L * tiles192, 1L * tiles192), r.page)
        // Timed: 30, 500 (held: not counted, timing starts over), then ten of 30 ms, the 300 ms span.
        assertEquals(1 + 2 + 10, r.ran)
    }

    @Test
    fun aFailedRunTimesNothing() {
        val r = engines().time(Timed(FakeModel(failAt = 2), { 30 }), 192, g, { now[0] }, { false })
        assertTrue(r.failed)
        assertNull(r.page)
        assertEquals(3, r.ran)
    }

    @Test
    fun aCancelStopsTheTiming() {
        var runs = 0
        val m = Timed(FakeModel(), { runs++; 30 })
        assertThrows(CancellationException::class.java) { engines().time(m, 192, g, { now[0] }, { runs >= 2 }) }
        assertEquals(2, m.runs)
        assertEquals(1, m.inner.trims.get())
    }

    // ------------------------------------------------------------------ opening

    /** GPU tiles at [gpuMs] using [gpuCpu] ms of CPU time; CPU tiles at [cpuMs] on 4 threads. */
    private fun runtime(gpuMs: Long, cpuMs: Long, gpuCpu: Long = 1, cpuCpu: Long = cpuMs * 4, gpuModel: () -> FakeModel = { FakeModel() }) =
        FakeRuntime(make = { onGpu, _ -> if (onGpu) Timed(gpuModel(), { gpuMs }, { gpuCpu }) else Timed(FakeModel(onGpu = false), { cpuMs }, { cpuCpu }) })

    private fun tuning(dir: java.io.File, key: String = "model-a", candidates: List<Int> = emptyList()) =
        TileTuning(candidates, TileChoices(dir), key, engines = engines())

    private fun open(runtime: FakeRuntime, tuning: TileTuning?, canceled: () -> Boolean = { false }, untiled: Untiled? = null) =
        Sessions.open(runtime, fakeFiles(tmp.root), threads = 4, tuning = tuning, clock = { now[0] }, canceled = canceled, untiled = untiled)!!

    @Test
    fun aFasterGpuRunsAndIsKept() {
        val dir = tmp.newFolder()
        val s = open(runtime(gpuMs = 20, cpuMs = 100), tuning(dir))
        assertTrue(s.model.onGpu)
        val c = tuning(dir).engine("Test GPU", "fp16")!!
        assertEquals(Engine.GPU, c.engine)
        assertTrue("the CPU cut off", c.cut)
        assertEquals(PageTime(192, 20L * TileTiming.tilesFor(TileTiming.PAGE, 192, s.geometry), 1L * TileTiming.tilesFor(TileTiming.PAGE, 192, s.geometry)), c.gpu)
        assertTrue(c.tookMs > 0)
    }

    @Test
    fun aCpuTwiceAsFastRunsOnTrialAndLaterOpensSkipTheGpu() {
        val dir = tmp.newFolder()
        val first = runtime(gpuMs = 100, cpuMs = 50)
        val s = open(first, tuning(dir))
        assertFalse(s.model.onGpu)
        assertSame(first.opened[0], s.model)
        assertTrue("the GPU closed", (first.opened[1] as Timed).inner.closed)
        assertEquals(TileSizing.DEFAULT_MAX, s.size)
        val c = tuning(dir).engine("Test GPU", "fp16")!!
        assertEquals(Engine.CPU, c.engine)
        assertTrue(c.onTrial)
        cpuReads = 0
        val again = runtime(gpuMs = 100, cpuMs = 50)
        val s2 = open(again, tuning(dir))
        assertFalse(s2.model.onGpu)
        assertEquals("no GPU opened", listOf(false), again.asked)
        assertEquals("nothing timed", 0, cpuReads)
        // The trial goes on at this open: its pages decide.
        repeat(3) { s2.heard(pageOn(s2, 50)) }
        assertFalse(tuning(dir).engine("Test GPU", "fp16")!!.onTrial)
    }

    /** A page's run on [s] of [n] tiles, each [tileMs]. */
    private fun pageOn(s: Session, tileMs: Long, n: Int = 10, stop: Fallback? = null) =
        RunStats(if (stop == null) n else n / 2, n, LongArray(n) { tileMs }, tileMs * n, s.size, stop)

    @Test
    fun theCpusPagesOnTrialDecideAndTheSessionsFirstPageDoesNotCount() {
        val dir = tmp.newFolder()
        val s = open(runtime(gpuMs = 100, cpuMs = 50), tuning(dir))
        val tiles = TileTiming.tilesFor(TileTiming.PAGE, s.size, s.geometry)
        // The first page warms up; two at 50 and 60 ms a tile follow: 55 ms against the GPU's 100, 1.8x as fast: held once.
        s.heard(pageOn(s, 500))
        assertEquals(emptyList<Long>(), tuning(dir).engine("Test GPU", "fp16")!!.pages)
        s.heard(pageOn(s, 50))
        assertTrue(tuning(dir).engine("Test GPU", "fp16")!!.onTrial)
        s.heard(pageOn(s, 60))
        val held = tuning(dir).engine("Test GPU", "fp16")!!
        assertEquals(Engine.GPU, held.engine)
        assertEquals(wall[0], held.heldAt)
        assertEquals(55L * tiles, held.cpu!!.pageMs)
        // Pages in another size, or that ran out of time, do not count.
        val other = tmp.newFolder()
        val s2 = open(runtime(gpuMs = 100, cpuMs = 50), tuning(other))
        s2.heard(pageOn(s2, 50))
        s2.heard(RunStats(10, 10, LongArray(10) { 50 }, 500, s2.size / 2))
        s2.heard(pageOn(s2, 50, stop = Fallback.TIMEOUT))
        assertEquals(emptyList<Long>(), tuning(other).engine("Test GPU", "fp16")!!.pages)
    }

    @Test
    fun aCpuWhosePagesOnTrialAreSlowerHandsTheModelBackToTheGpu() {
        val dir = tmp.newFolder()
        val s = open(runtime(gpuMs = 100, cpuMs = 50), tuning(dir))
        // Its timing said 50 ms a tile; its pages run 90.
        repeat(3) { s.heard(pageOn(s, 90)) }
        val c = tuning(dir).engine("Test GPU", "fp16")!!
        assertEquals(Engine.GPU, c.engine)
        cpuReads = 0
        val again = runtime(gpuMs = 100, cpuMs = 50)
        assertTrue("the GPU at the next open, untimed", open(again, tuning(dir)).model.onGpu)
        assertEquals(0, cpuReads)
    }

    @Test
    fun cpuPagesOnTrialThatKeepRunningOutOfTimeHandTheModelBackToTheGpu() {
        val dir = tmp.newFolder()
        val s = open(runtime(gpuMs = 100, cpuMs = 50), tuning(dir))
        repeat(TileTiming.STOPPED_PAGES - 1) { s.heard(pageOn(s, 50, stop = Fallback.TIMEOUT)) }
        assertTrue(tuning(dir).engine("Test GPU", "fp16")!!.onTrial)
        s.heard(pageOn(s, 50, stop = Fallback.TIMEOUT))
        assertEquals(Engine.GPU, tuning(dir).engine("Test GPU", "fp16")!!.engine)
    }

    @Test
    fun aTimingThatThrowsKeepsTheGpuUntimedAndLaterOpensSkipIt() {
        val dir = tmp.newFolder()
        val runtime = runtime(gpuMs = 100, cpuMs = 50)
        val failing = TileTuning(emptyList(), TileChoices(dir), "model-a", engines = EngineTiming(cpuClock = { throw IllegalStateException("no clock") }))
        val s = open(runtime, failing)
        assertTrue(s.model.onGpu)
        assertFalse((runtime.opened[1] as Timed).inner.closed)
        val kept = failing.engine("Test GPU", "fp16")!!
        assertEquals(Engine.GPU, kept.engine)
        assertTrue(kept.failed)
        assertEquals(s.size, kept.gpu.size)
        // The next open, whose CPU would win, goes straight to the GPU.
        cpuReads = 0
        assertTrue(open(runtime(gpuMs = 100, cpuMs = 50), tuning(dir)).model.onGpu)
        assertEquals(0, cpuReads)
    }

    @Test
    fun aGpuWhoseTilesFailWhileTimedIsKeptUntimed() {
        val dir = tmp.newFolder()
        var timing = false
        val engines = EngineTiming(cpuClock = { timing = true; cpuReads++; used[0] }, settleMs = 0)
        val runtime = FakeRuntime(make = { onGpu, _ ->
            if (!onGpu) Timed(FakeModel(onGpu = false), { 50 }, { 200 })
            else {
                val inner = Timed(FakeModel(), { 100 }, { 1 })
                object : TileModel by inner {
                    override fun run(src: Bitmap, input: Box, dst: Bitmap?, crop: Box?, dx: Int, dy: Int): Dims? =
                        if (timing) null else inner.run(src, input, dst, crop, dx, dy)
                }
            }
        })
        assertTrue(open(runtime, TileTuning(emptyList(), TileChoices(dir), "model-a", engines = engines)).model.onGpu)
        val kept = tuning(dir).engine("Test GPU", "fp16")!!
        assertTrue(kept.failed)
        assertEquals("GPU: its timing against the CPU failed (${kept.gpu.size} px, in ${kept.tookMs} ms)", kept.toString())
        cpuReads = 0
        assertTrue(open(runtime(gpuMs = 100, cpuMs = 50), tuning(dir)).model.onGpu)
        assertEquals(0, cpuReads)
    }

    @Test
    fun anErrorWhileTimingClosesTheGpuAndPassesOn() {
        val dir = tmp.newFolder()
        val runtime = runtime(gpuMs = 100, cpuMs = 50)
        val failing = TileTuning(emptyList(), TileChoices(dir), "model-a", engines = EngineTiming(cpuClock = { throw LinkageError("no clock") }))
        assertThrows(LinkageError::class.java) { open(runtime, failing) }
        assertTrue("the GPU closed", (runtime.opened[1] as Timed).inner.closed)
        assertTrue("the CPU closed", (runtime.opened[0] as Timed).inner.closed)
        assertNull(failing.engine("Test GPU", "fp16"))
    }

    @Test
    fun anInterruptWhileTimingKeepsTheGpuAndTheInterrupt() {
        val dir = tmp.newFolder()
        val runtime = runtime(gpuMs = 100, cpuMs = 50)
        val failing = TileTuning(emptyList(), TileChoices(dir), "model-a", engines = EngineTiming(cpuClock = { throw InterruptedException() }))
        try {
            assertTrue(open(runtime, failing).model.onGpu)
            assertTrue("the interrupt kept", Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
        assertNull(failing.engine("Test GPU", "fp16"))
    }

    @Test
    fun aCpuWithinTheBarKeepsTheGpuWithNoTrial() {
        val dir = tmp.newFolder()
        assertTrue(open(runtime(gpuMs = 100, cpuMs = 90), tuning(dir)).model.onGpu)
        assertEquals(Engine.GPU, tuning(dir).engine("Test GPU", "fp16")!!.engine)
        // A GPU whose driver takes more CPU time than the CPU's threads would: the GPU too.
        assertTrue(open(runtime(gpuMs = 100, cpuMs = 90, gpuCpu = 400, cpuCpu = 300), tuning(tmp.newFolder())).model.onGpu)
        // 1.6x as fast: the GPU, its session kept, no CPU pages on trial.
        val near = tmp.newFolder()
        val runtime = runtime(gpuMs = 100, cpuMs = 62)
        val s = open(runtime, tuning(near))
        assertTrue(s.model.onGpu)
        assertFalse((runtime.opened[1] as Timed).inner.closed)
        val c = tuning(near).engine("Test GPU", "fp16")!!
        assertEquals(Engine.GPU, c.engine)
        assertTrue("cut off once behind the bar", c.cut)
        assertEquals(0L, c.heldAt)
    }

    @Test
    fun aCpuHeldOnceRunsTheGpuUntilItsSecondTrialAnHourLater() {
        val dir = tmp.newFolder()
        val first = open(runtime(gpuMs = 100, cpuMs = 50), tuning(dir))
        assertFalse(first.model.onGpu)
        repeat(3) { first.heard(pageOn(first, 50)) }
        val held = tuning(dir).engine("Test GPU", "fp16")!!
        assertEquals(Engine.GPU to wall[0], held.engine to held.heldAt)
        // Within the hour: the GPU, untimed.
        for (later in listOf(0L, EngineTiming.TRIAL_GAP_MS - 1)) {
            cpuReads = 0
            wall[0] = held.heldAt + later
            val runtime = runtime(gpuMs = 100, cpuMs = 50)
            assertTrue(open(runtime, tuning(dir)).model.onGpu)
            assertEquals(0, cpuReads)
            assertEquals(held, tuning(dir).engine("Test GPU", "fp16"))
        }
        // An hour on: timed again, the CPU on its second trial, the first's time kept.
        wall[0] = held.heldAt + EngineTiming.TRIAL_GAP_MS
        cpuReads = 0
        val second = open(runtime(gpuMs = 100, cpuMs = 50), tuning(dir))
        assertTrue(cpuReads > 0)
        assertFalse(second.model.onGpu)
        val onTrial = tuning(dir).engine("Test GPU", "fp16")!!
        assertTrue(onTrial.onTrial)
        assertEquals(held.heldAt, onTrial.heldAt)
        repeat(3) { second.heard(pageOn(second, 50)) }
        val kept = tuning(dir).engine("Test GPU", "fp16")!!
        assertEquals(Engine.CPU, kept.engine)
        assertFalse(kept.onTrial)
        // Kept: later opens skip the GPU, untimed.
        cpuReads = 0
        val again = runtime(gpuMs = 100, cpuMs = 50)
        assertFalse(open(again, tuning(dir)).model.onGpu)
        assertEquals(listOf(false), again.asked)
        assertEquals(0, cpuReads)
    }

    @Test
    fun aSecondTrialTheCpuLosesKeepsTheGpuForGood() {
        val dir = tmp.newFolder()
        val first = open(runtime(gpuMs = 100, cpuMs = 50), tuning(dir))
        repeat(3) { first.heard(pageOn(first, 50)) }
        wall[0] += EngineTiming.TRIAL_GAP_MS
        // The GPU at 60 now: the CPU's timing not 1.7x as fast.
        assertTrue(open(runtime(gpuMs = 60, cpuMs = 50), tuning(dir)).model.onGpu)
        val c = tuning(dir).engine("Test GPU", "fp16")!!
        assertEquals(Engine.GPU to 0L, c.engine to c.heldAt)
        wall[0] += 10 * EngineTiming.TRIAL_GAP_MS
        cpuReads = 0
        assertTrue(open(runtime(gpuMs = 100, cpuMs = 50), tuning(dir)).model.onGpu)
        assertEquals(0, cpuReads)
        // Its timing holds but its pages do not: the GPU for good too.
        val other = tmp.newFolder()
        val a = open(runtime(gpuMs = 100, cpuMs = 50), tuning(other))
        repeat(3) { a.heard(pageOn(a, 50)) }
        wall[0] += EngineTiming.TRIAL_GAP_MS
        val b = open(runtime(gpuMs = 100, cpuMs = 50), tuning(other))
        repeat(3) { b.heard(pageOn(b, 90)) }
        assertEquals(Engine.GPU to 0L, tuning(other).engine("Test GPU", "fp16")!!.let { it.engine to it.heldAt })
    }

    @Test
    fun aSecondTrialWhoseTimingFailsKeepsTheGpuUntimedForGood() {
        for (throws in listOf(true, false)) {
            val dir = tmp.newFolder()
            val first = open(runtime(gpuMs = 100, cpuMs = 50), tuning(dir))
            repeat(3) { first.heard(pageOn(first, 50)) }
            assertTrue(tuning(dir).engine("Test GPU", "fp16")!!.heldAt > 0)
            wall[0] += EngineTiming.TRIAL_GAP_MS
            // The second trial's timing: its clock throws, or the GPU's tiles fail once timed.
            var timing = false
            val engines = EngineTiming(cpuClock = { if (throws) throw IllegalStateException("no clock"); timing = true; cpuReads++; used[0] }, settleMs = 0, wallClock = { wall[0] })
            val runtime = FakeRuntime(make = { onGpu, _ ->
                if (!onGpu) Timed(FakeModel(onGpu = false), { 50 }, { 200 })
                else {
                    val inner = Timed(FakeModel(), { 100 }, { 1 })
                    object : TileModel by inner {
                        override fun run(src: Bitmap, input: Box, dst: Bitmap?, crop: Box?, dx: Int, dy: Int): Dims? =
                            if (timing) null else inner.run(src, input, dst, crop, dx, dy)
                    }
                }
            })
            assertTrue(open(runtime, TileTuning(emptyList(), TileChoices(dir), "model-a", engines = engines)).model.onGpu)
            val kept = tuning(dir).engine("Test GPU", "fp16")!!
            assertTrue("throws=$throws", kept.failed)
            assertEquals(Engine.GPU to 0L, kept.engine to kept.heldAt)
            // Hours on, a CPU that would win is not timed again.
            wall[0] += 10 * EngineTiming.TRIAL_GAP_MS
            cpuReads = 0
            assertTrue(open(runtime(gpuMs = 100, cpuMs = 50), tuning(dir)).model.onGpu)
            assertEquals(0, cpuReads)
        }
    }

    @Test
    fun aKeptGpuChoiceOpensWithoutTiming() {
        val dir = tmp.newFolder()
        open(runtime(gpuMs = 20, cpuMs = 100), tuning(dir))
        cpuReads = 0
        assertTrue(open(runtime(gpuMs = 20, cpuMs = 100), tuning(dir)).model.onGpu)
        assertEquals(0, cpuReads)
        // Another model key times afresh.
        assertTrue(open(runtime(gpuMs = 20, cpuMs = 100), tuning(dir, key = "model-b")).model.onGpu)
        assertTrue(cpuReads > 0)
    }

    @Test
    fun aGpuNowFailingFp16IsTimedAgainInFp32() {
        val dir = tmp.newFolder()
        tuning(dir).engineChosen("Test GPU", "fp16", EngineChoice(Engine.CPU, page(1000), page(500), false, 900))
        tuning(dir).fp16Failed("Test GPU")
        // fp16 known to fail: the kept fp16 choice says nothing of fp32.
        val runtime = runtime(gpuMs = 20, cpuMs = 100)
        assertTrue(open(runtime, tuning(dir)).model.onGpu)
        assertEquals(listOf(false, true), runtime.asked)
        assertEquals(Engine.GPU, tuning(dir).engine("Test GPU", "fp32")!!.engine)
    }

    @Test
    fun withoutEngineTimingTheGpuRunsAsBefore() {
        cpuReads = 0
        val dir = tmp.newFolder()
        assertTrue(open(runtime(gpuMs = 100, cpuMs = 10), TileTuning(emptyList(), TileChoices(dir), "model-a")).model.onGpu)
        assertTrue(open(runtime(gpuMs = 100, cpuMs = 10), null).model.onGpu)
        assertEquals(0, cpuReads)
        assertNull(TileTuning(emptyList(), TileChoices(dir), "model-a").engine("Test GPU", "fp16"))
    }

    @Test
    fun anUntiledModelIsNotTimed() {
        cpuReads = 0
        val runtime = FakeRuntime(make = { onGpu, _ ->
            Timed(FakeModel(scale = 1, reach = 70, taps = intArrayOf(10, 40, 70), onGpu = onGpu, bytesPerPixel = 1000), { if (onGpu) 100 else 10 })
        })
        assertTrue(open(runtime, tuning(tmp.newFolder()), untiled = Untiled(reach = 120)).model.onGpu)
        assertEquals(0, cpuReads)
    }

    @Test
    fun aCancelWhileTimingClosesTheGpuAndKeepsNothing() {
        val dir = tmp.newFolder()
        val runtime = runtime(gpuMs = 100, cpuMs = 50)
        assertThrows(CancellationException::class.java) { open(runtime, tuning(dir), canceled = { cpuReads > 3 }) }
        assertTrue((runtime.opened[1] as Timed).inner.closed)
        assertTrue((runtime.opened[0] as Timed).inner.closed)
        assertNull(tuning(dir).engine("Test GPU", "fp16"))
    }

    @Test
    fun theCpuNeverTakesTheGpuTileChoiceAndAGpuRunLaterExploresAfresh() {
        val dir = tmp.newFolder()
        val candidates = TileSizing.CANDIDATES
        val slot = "Test GPU|fp16|model-a"
        // The GPU chose 384 px at earlier opens, and 512 px once failed to run.
        val gpuChoice = TileChoice(size = 384, ceiling = 511, timings = 1, order = listOf(192, 256, 384), pages = mapOf(384 to List(6) { PagePace(90, 90_000) }))
        TileChoices(dir).put(slot, gpuChoice)
        val runtime = runtime(gpuMs = 400, cpuMs = 5)
        val s = open(runtime, tuning(dir, candidates = candidates))
        assertFalse(s.model.onGpu)
        assertEquals("the CPU's own size", TileSizing.DEFAULT_MAX, s.size)
        val c = tuning(dir).engine("Test GPU", "fp16")!!
        assertEquals(Engine.CPU, c.engine)
        assertEquals("timed in the GPU's choice", 384, c.gpu.size)
        assertEquals(192, c.cpu!!.size)
        assertEquals("kept while the CPU is on trial", gpuChoice, TileChoices(dir).get(slot))
        repeat(3) { s.heard(pageOn(s, 5)) }
        assertEquals("held once: the GPU", Engine.GPU, tuning(dir).engine("Test GPU", "fp16")!!.engine)
        assertEquals("kept while the GPU runs until the second trial", gpuChoice, TileChoices(dir).get(slot))
        wall[0] += EngineTiming.TRIAL_GAP_MS
        val second = open(runtime(gpuMs = 400, cpuMs = 5), tuning(dir, candidates = candidates))
        assertFalse(second.model.onGpu)
        repeat(3) { second.heard(pageOn(second, 5)) }
        assertEquals(Engine.CPU, tuning(dir).engine("Test GPU", "fp16")!!.engine)
        assertEquals("forgotten but the ceiling once its pages kept the CPU", TileChoice(ceiling = 511), TileChoices(dir).get(slot))
    }

    @Test
    fun aCpuTrialThatFailsLeavesTheGpuTileChoiceAsItWas() {
        val dir = tmp.newFolder()
        val slot = "Test GPU|fp16|model-a"
        val gpuChoice = TileChoice(size = 384, ceiling = 511, timings = 1, order = listOf(192, 256, 384), pages = mapOf(384 to List(6) { PagePace(90, 90_000) }))
        TileChoices(dir).put(slot, gpuChoice)
        val s = open(runtime(gpuMs = 400, cpuMs = 5), tuning(dir, candidates = TileSizing.CANDIDATES))
        assertFalse("on trial", s.model.onGpu)
        repeat(3) { s.heard(pageOn(s, 2000)) }
        assertEquals(Engine.GPU, tuning(dir).engine("Test GPU", "fp16")!!.engine)
        assertEquals(gpuChoice, TileChoices(dir).get(slot))
    }

    @Test
    fun whilePagesExploreTheGpuSizesNothingIsTimed() {
        val dir = tmp.newFolder()
        val s = open(runtime(gpuMs = 100, cpuMs = 20), tuning(dir, candidates = TileSizing.CANDIDATES))
        assertTrue(s.model.onGpu)
        assertTrue(TileChoices(dir).get("Test GPU|fp16|model-a").exploring)
        assertEquals(0, cpuReads)
        assertNull(tuning(dir).engine("Test GPU", "fp16"))
    }

    @Test
    fun onceChosenTheGpuIsJudgedByItsPagesNotATimingBurst() {
        val dir = tmp.newFolder()
        val slot = "Test GPU|fp16|model-a"
        // Pages chose 384 px at 50 ms a tile and set its pace; a timing burst runs it at 400 ms, slower than the CPU's page.
        TileChoices(dir).put(slot, TileChoice(size = 384, timings = 1, order = listOf(192, 384), pages = mapOf(384 to List(6) { PagePace(50, 50_000) })))
        val s = open(runtime(gpuMs = 400, cpuMs = 20), tuning(dir, candidates = TileSizing.CANDIDATES))
        assertTrue(s.model.onGpu)
        val c = tuning(dir).engine("Test GPU", "fp16")!!
        assertEquals(Engine.GPU, c.engine)
        assertEquals(TileTiming.pageMsOf(TileChoices(dir).get(slot), 384, s.geometryFor(384)), c.gpu.pageMs)
        assertEquals(384, c.gpu.size)
        // Chosen but no page counted at it yet, or only those that explored it: not timed.
        for (pages in listOf(emptyMap(), mapOf(384 to List(2) { PagePace(50, 50_000) }), mapOf(384 to List(5) { PagePace(50, 50_000) }))) {
            val waiting = tmp.newFolder()
            TileChoices(waiting).put(slot, TileChoice(size = 384, timings = 1, order = listOf(192, 384), pages = pages))
            cpuReads = 0
            assertTrue(open(runtime(gpuMs = 400, cpuMs = 20), tuning(waiting, candidates = TileSizing.CANDIDATES)).model.onGpu)
            assertEquals("${pages[384]?.size} pages", 0, cpuReads)
        }
    }

    @Test
    fun aSecondTrialTimesTheGpuAgainRatherThanTakeItsPagesFromBefore() {
        val dir = tmp.newFolder()
        val slot = "Test GPU|fp16|model-a"
        // Pages chose 384 px while the GPU ran slow (300 ms a tile): the CPU's first trial holds against them.
        TileChoices(dir).put(slot, TileChoice(size = 384, timings = 1, order = listOf(192, 384), pages = mapOf(384 to List(6) { PagePace(300, 300_000) })))
        val first = open(runtime(gpuMs = 20, cpuMs = 20), tuning(dir, candidates = TileSizing.CANDIDATES))
        assertFalse(first.model.onGpu)
        repeat(3) { first.heard(pageOn(first, 20)) }
        val held = tuning(dir).engine("Test GPU", "fp16")!!
        assertEquals(384, held.gpu.size)
        assertTrue(held.heldAt > 0)
        // An hour on the GPU runs its tiles at 20 ms: timed now, it wins; its pages from before do not decide.
        wall[0] += EngineTiming.TRIAL_GAP_MS
        assertTrue(open(runtime(gpuMs = 20, cpuMs = 20), tuning(dir, candidates = TileSizing.CANDIDATES)).model.onGpu)
        val c = tuning(dir).engine("Test GPU", "fp16")!!
        assertEquals(Engine.GPU to 0L, c.engine to c.heldAt)
        assertTrue("${c.gpu.pageMs} against ${held.gpu.pageMs}", c.gpu.pageMs < held.gpu.pageMs)
        // While pages explore its sizes again, the second trial waits, the GPU running.
        val exploring = tmp.newFolder()
        TileChoices(exploring).put(slot, TileChoice(timings = 2, order = listOf(192, 384)))
        tuning(exploring).engineChosen("Test GPU", "fp16", held)
        cpuReads = 0
        assertTrue(open(runtime(gpuMs = 20, cpuMs = 20), tuning(exploring, candidates = TileSizing.CANDIDATES)).model.onGpu)
        assertEquals(0, cpuReads)
        assertEquals(held, tuning(exploring).engine("Test GPU", "fp16"))
    }

    // ------------------------------------------------------------------ the GPU's size

    @Test
    fun theGpuIsTimedInItsChoiceElseItsBestKnownSize() {
        val m = FakeModel()
        val geometries = mapOf(192 to g, 256 to g, 384 to g, 512 to g.copy(context = 13))
        val s = Session(m, g, 512, geometries = geometries)
        assertEquals(setOf(192, 256, 384, 512), s.sizes)
        assertEquals(256, Sessions.gpuSizeToTime(s, TileChoice(size = 256)))
        // Screened: 192 px tiles at 20 ms against 384 px at 50, by the page they take through.
        val screened = mapOf(192 to 20L, 384 to 50L)
        assertTrue(TileTiming.pageMs(50, 384, g) < TileTiming.pageMs(20, 192, g))
        assertEquals(384, Sessions.gpuSizeToTime(s, TileChoice(tileMs = screened)))
        assertEquals("a chosen size it may not run", 384, Sessions.gpuSizeToTime(s, TileChoice(size = 128, tileMs = screened)))
        assertEquals(192, Sessions.gpuSizeToTime(s, TileChoice(tileMs = mapOf(192 to 10L, 384 to 50L))))
        // Explored pages rank before the screen.
        val explored = TileChoice(tileMs = mapOf(192 to 1L), order = listOf(192, 512), pages = mapOf(512 to List(2) { PagePace(100, 100_000) }))
        assertEquals(512, Sessions.gpuSizeToTime(s, explored))
        assertEquals("nothing known: the size its pages run in", 512, Sessions.gpuSizeToTime(s, TileChoice()))
        assertEquals(setOf(192), Session(m, g, 192).sizes)
        assertNotNull(s)
    }

    private fun assertSame(expected: Any?, actual: Any?) = org.junit.Assert.assertSame(expected, actual)
}
