package minty.emanata.ai

import minty.emanata.reader.Plan
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which models of a chain run at a page's display size ([AiPages.steps]), as the AI thresholds' two handles say. */
class AiStepsTest {

    private val up = ChainModel(AiStep.UPSCALE, 2)
    private val clean = ChainModel(AiStep.ARTIFACTS, 1)
    private val descreen = ChainModel(AiStep.DESCREEN, 1)

    /** A 1000 x 1500 input shown at [pct] % of its side. */
    private fun shown(pct: Int) = Plan(10 * pct, 15 * pct, 0.0, 0.0, 1000.0, 1500.0)

    /** True when [m] alone runs on a page shown at [pct] % under [t]. */
    private fun runs(m: ChainModel, pct: Int, t: AiThresholds) = AiPages.steps(listOf(m), 1000, 1500, shown(pct), t).isNotEmpty()

    private fun upscaleAt(handle: Int) = AiThresholds.of(handle, AiThresholds.CLEANUP_DEFAULT)

    private fun cleanupAt(handle: Int) = AiThresholds.of(AiThresholds.UPSCALE_DEFAULT, handle)

    @Test
    fun upscaleRunsAboveItsHandle() {
        for (handle in listOf(100, 99, 50)) {
            assertEquals("handle $handle, page above", true, runs(up, handle + 1, upscaleAt(handle)))
            assertEquals("handle $handle, page at it", false, runs(up, handle, upscaleAt(handle)))
            assertEquals("handle $handle, page below", false, runs(up, handle - 1, upscaleAt(handle)))
        }
    }

    @Test
    fun upscaleHandleStopsAtTheFloor() {
        val t = upscaleAt(49)
        assertEquals(AiThresholds.UPSCALE_FLOOR, t.upscalePct)
        assertEquals(false, runs(up, 50, t))
        assertEquals(false, runs(up, 49, t))
        assertEquals(true, runs(up, 51, t))
        for (pct in 1..50) assertEquals("$pct %", false, runs(up, pct, upscaleAt(0)))
    }

    @Test
    fun cleanupRunsAboveItsHandle() {
        assertEquals(true, runs(clean, 51, cleanupAt(50)))
        assertEquals(false, runs(clean, 50, cleanupAt(50)))
        assertEquals(true, runs(clean, 50, cleanupAt(49)))
        assertEquals(false, runs(clean, 49, cleanupAt(49)))
    }

    @Test
    fun cleanupAtTheLeftEndRunsAlways() {
        val t = cleanupAt(AiThresholds.ALWAYS)
        for (pct in listOf(1, 10, 25, 50, 100, 200)) assertEquals("$pct %", true, runs(clean, pct, t))
    }

    @Test
    fun descreenRunsAboveTheCleanupHandle() {
        for (handle in listOf(50, 100, 200)) {
            assertEquals("handle $handle, page above", true, runs(descreen, handle + 1, cleanupAt(handle)))
            assertEquals("handle $handle, page at it", false, runs(descreen, handle, cleanupAt(handle)))
        }
        for (pct in listOf(1, 10, 50)) assertEquals("always, $pct %", true, runs(descreen, pct, cleanupAt(AiThresholds.ALWAYS)))
    }

    @Test
    fun theHandlesMayCross() {
        val t = AiThresholds(upscalePct = 60, cleanupPct = 150)
        val steps = AiPages.steps(listOf(clean, descreen, up), 1000, 1500, shown(100), t)
        assertEquals(listOf(2), steps.map { it.index })
    }

    @Test
    fun aModelAfterAnUpscalerIsMeasuredAgainstItsEnlargedInput() {
        // Shown at 300 %: 150 % of the first 2x model's output, 75 % of the second's.
        val steps = AiPages.steps(listOf(up, up, up), 1000, 1500, shown(300), AiThresholds())
        assertEquals(listOf(ChainStep(0, 1_500_000L), ChainStep(1, 6_000_000L)), steps)
        val after = AiPages.steps(listOf(up, clean), 1000, 1500, shown(90), AiThresholds(upscalePct = 50, cleanupPct = 50))
        assertEquals("the cleanup sees 45 % of the upscaled page", listOf(0), after.map { it.index })
    }

    @Test
    fun theRenderSizeChangesWhichModelsRun() {
        val chain = listOf(clean, descreen, up)
        val t = AiThresholds()
        assertEquals(emptyList<Int>(), AiPages.steps(chain, 1000, 1500, shown(40), t).map { it.index })
        assertEquals(listOf(0, 1), AiPages.steps(chain, 1000, 1500, shown(80), t).map { it.index })
        assertEquals(listOf(0, 1, 2), AiPages.steps(chain, 1000, 1500, shown(160), t).map { it.index })
    }

    @Test
    fun aModelIsDecidedByWhatItDoes() {
        assertEquals(AiStep.UPSCALE, up.rule)
        assertEquals(AiStep.ARTIFACTS, clean.rule)
        assertEquals("descreen cleans up", AiStep.ARTIFACTS, descreen.rule)
        assertEquals("a 1x model picked as Upscale cleans up", AiStep.ARTIFACTS, ChainModel(AiStep.UPSCALE, 1).rule)
        assertEquals("an enlarging model upscales", AiStep.UPSCALE, ChainModel(AiStep.DESCREEN, 2).rule)
    }

    @Test
    fun theFallbackKeyHoldsOnlyTheHandlesThatDecideTheChain() {
        val t = AiThresholds(upscalePct = 80, cleanupPct = AiThresholds.ALWAYS)
        assertEquals("u80c0@own", AiPages.handles(listOf(clean, descreen, up), t))
        assertEquals("u80@own", AiPages.handles(listOf(up), t))
        assertEquals("c0@own", AiPages.handles(listOf(clean), t))
        assertEquals("c0@own", AiPages.handles(listOf(descreen), t))
        assertEquals("", AiPages.handles(emptyList(), t))
        assertTrue(AiPages.handles(listOf(up), t) != AiPages.handles(listOf(up), AiThresholds(upscalePct = 81)))
    }

    @Test
    fun aModelPastTheOutputCapRunsAsItsTwoXChoiceElseAsTheFallbackSays() {
        val four = ChainModel(AiStep.UPSCALE, 4)
        val fourWithTwo = ChainModel(AiStep.UPSCALE, 4, half = true)
        // 6 MP: 96 MP at 4x, past the 32 MP cap; 24 MP at 2x.
        val big = Plan(4000, 6000, 0.0, 0.0, 2000.0, 3000.0)
        assertEquals(listOf(ChainStep(0, 6_000_000, half = true)), AiPages.steps(listOf(fourWithTwo), 2000, 3000, big))
        // No 2x choice, the fallback None: left out, never run on a reduced input.
        val skipped = ArrayList<Int>()
        assertEquals(emptyList<ChainStep>(), AiPages.steps(listOf(four), 2000, 3000, big, skipped = skipped))
        assertEquals(listOf(0), skipped)
        // The upscaler anyway: on the whole input, its output shrunk.
        assertEquals(listOf(ChainStep(0, 6_000_000, shrunk = true)), AiPages.steps(listOf(four.copy(over = Oversize.Main)), 2000, 3000, big))
        // A fallback 2x model: as it is where its output fits.
        val two = ModelCatalog.byId("opencomic-ai-upscale-2x-compact-v2")!!
        val withTwo = four.copy(over = Oversize.TwoX(two))
        assertEquals(listOf(ChainStep(0, 6_000_000, fallback = true)), AiPages.steps(listOf(withTwo), 2000, 3000, big))
        // Within the cap: as it is.
        val small = Plan(2000, 3000, 0.0, 0.0, 1000.0, 1500.0)
        assertEquals(listOf(ChainStep(0, 1_500_000)), AiPages.steps(listOf(fourWithTwo), 1000, 1500, small))
        // A model after one run at 2x sees its output.
        val after = AiPages.steps(listOf(fourWithTwo, clean), 2000, 3000, big, AiThresholds(cleanupPct = AiThresholds.ALWAYS))
        assertEquals(listOf(ChainStep(0, 6_000_000, half = true), ChainStep(1, 24_000_000)), after)
        assertEquals(after, AiPages.stepsOf(listOf(0, 1), listOf(fourWithTwo, clean), 2000, 3000))
    }

    @Test
    fun pastEightMegapixelsEvenTheTwoXChoiceFollowsTheFallback() {
        // 10 MP: 40 MP at 2x, past the cap; the 1x model after sees the input as it is.
        val huge = Plan(5000, 8000, 0.0, 0.0, 2500.0, 4000.0)
        val t = AiThresholds(cleanupPct = AiThresholds.ALWAYS)
        val fourWithTwo = ChainModel(AiStep.UPSCALE, 4, half = true)
        val skipped = ArrayList<Int>()
        assertEquals(listOf(ChainStep(1, 10_000_000)), AiPages.steps(listOf(fourWithTwo, clean), 2500, 4000, huge, t, skipped = skipped))
        assertEquals(listOf(0), skipped)
        // A 2x fallback past the cap too: its output shrunk, which the next model sees.
        val two = ModelCatalog.byId("opencomic-ai-upscale-2x-compact-v2")!!
        val steps = AiPages.steps(listOf(fourWithTwo.copy(over = Oversize.TwoX(two)), clean), 2500, 4000, huge, t)
        val out = AiPages.outputSize(2500, 4000, 2, PageLimits.DEFAULT_MAX_OUTPUT_PIXELS)
        assertEquals(listOf(ChainStep(0, 10_000_000, fallback = true, shrunk = true), ChainStep(1, out[0].toLong() * out[1])), steps)
    }

    @Test
    fun anOutputIsReducedEvenlyToTheCap() {
        assertArrayEquals(intArrayOf(4000, 6000), AiPages.outputSize(2000, 3000, 2, 24_000_000))
        assertArrayEquals(intArrayOf(3999, 5999), AiPages.outputSize(2000, 3000, 2, 23_999_999))
        for ((w, h) in listOf(2000 to 3000, 3000 to 4200, 900 to 4109, 1 to 50_000)) {
            val f = AiPages.outputSize(w, h, 4, PageLimits.DEFAULT_MAX_OUTPUT_PIXELS)
            assertTrue("$w x $h", f[0].toLong() * f[1] <= PageLimits.DEFAULT_MAX_OUTPUT_PIXELS)
            assertTrue("$w x $h: evenly", kotlin.math.abs(f[0].toDouble() / (4 * w) - f[1].toDouble() / (4 * h)) < 0.01 || f[0] == 1)
        }
    }

    @Test
    fun aStepsOutputCountsTheScaleThatRunsUpToTheCap() {
        val models = listOf(ChainModel(AiStep.ARTIFACTS, 1), ChainModel(AiStep.UPSCALE, 4))
        assertEquals(23_000_000L, AiPages.outputPixels(ChainStep(0, 23_000_000), models))
        assertEquals(16_000L, AiPages.outputPixels(ChainStep(1, 1_000), models))
        assertEquals(4_000L, AiPages.outputPixels(ChainStep(1, 1_000, half = true), models))
        assertEquals(4_000L, AiPages.outputPixels(ChainStep(1, 1_000, fallback = true), models))
        assertEquals(10_000L, AiPages.outputPixels(ChainStep(1, 1_000, shrunk = true), models, 10_000))
        assertEquals(4_000L, AiPages.outputPixels(ChainStep(1, 1_000, fallback = true, shrunk = true), models, 10_000))
    }

    @Test
    fun aRunKeyNamesWhatRanInPlaceOfAModelPastTheCap() {
        val two = ModelCatalog.byId("opencomic-ai-upscale-2x-compact-v2")!!
        val models = listOf(ChainModel(AiStep.UPSCALE, 4, over = Oversize.TwoX(two)), clean)
        assertEquals("r0~${two.id},1", AiPages.runKey(listOf(ChainStep(0, 1, fallback = true), ChainStep(1, 1)), models))
        assertEquals("r0!", AiPages.runKey(listOf(ChainStep(0, 1, shrunk = true)), listOf(ChainModel(AiStep.UPSCALE, 4, over = Oversize.Main))))
        assertEquals("r0,1", AiPages.runKey(listOf(ChainStep(0, 1, half = true), ChainStep(1, 1)), models))
        assertEquals("u80~${two.id}c0@own", AiPages.handles(models, AiThresholds(upscalePct = 80, cleanupPct = AiThresholds.ALWAYS)))
    }

    /** A descreen model, which may take the page at its reading size. */
    private val reading = descreen.copy(reading = true)

    private fun atReading(models: List<ChainModel>, scale: Double, w: Int = 1000, h: Int = 1500) =
        AiPages.atReading(AiPages.stepsOf(models.indices.toList(), models, w, h), models, w, h, scale)

    @Test
    fun aDescreenModelThatRunsLastTakesThePageAtItsReadingSize() {
        assertEquals(listOf(ChainStep(0, 540_000, reading = Dims(600, 900))), atReading(listOf(reading), 0.6))
        assertEquals("artifact removal before it on the whole page", listOf(ChainStep(0, 1_500_000), ChainStep(1, 540_000, reading = Dims(600, 900))), atReading(listOf(clean, reading), 0.6))
        // An upscaler after it is never given a reduced page.
        assertEquals(listOf(ChainStep(0, 1_500_000), ChainStep(1, 1_500_000)), atReading(listOf(reading, up), 0.6))
        assertEquals("nor is one it enlarged reduced", listOf(ChainStep(0, 1_500_000), ChainStep(1, 6_000_000)), atReading(listOf(up, reading), 0.6))
        assertEquals("no other model", listOf(ChainStep(0, 1_500_000)), atReading(listOf(clean), 0.6))
        assertEquals("nor one that is not to", listOf(ChainStep(0, 1_500_000)), atReading(listOf(descreen), 0.6))
        assertEquals(emptyList<ChainStep>(), atReading(emptyList(), 0.6))
    }

    @Test
    fun aPageReadNoSmallerThanItIsStaysWhole() {
        for (scale in listOf(1.0, 1.4, 0.9999)) assertEquals("$scale", listOf(ChainStep(0, 1_500_000)), atReading(listOf(reading), scale))
        assertEquals(Dims(999, 1499), atReading(listOf(reading), 0.999).single().reading)
        assertEquals("never empty", Dims(1, 300), atReading(listOf(reading), 0.1, 2, 3000).single().reading)
    }

    @Test
    fun onlyDescreenModelsTakeAPageAtItsReadingSize() {
        fun imported(step: AiStep, scale: Int) = UserModel("user-1", "Mine", step, scale, 1_000, 1, 1, "a", "b")
        val all = BuiltInModels.all + ModelCatalog.all + ShaderCatalog.all +
            listOf(imported(AiStep.DESCREEN, 1), imported(AiStep.ARTIFACTS, 1), imported(AiStep.UPSCALE, 2))
        val may = all.filter { ChainModel.of(it).reading }
        assertEquals(listOf("opencomic-ai-descreen-hard-compact-v2", "opencomic-ai-descreen-hard-fast-v3-256", "user-1"), may.map { it.id })
        assertEquals(AiStep.DESCREEN, may.last().step)
        for (m in all) assertEquals(m.id, ChainModel.of(m).reading, ChainModel.of(m, Oversize.Skip) { false }.reading)
    }

    @Test
    fun aRunKeyTellsAPageDescreenedAtItsReadingSizeFromAWholeOne() {
        val models = listOf(clean, reading)
        assertEquals("r0,1@", AiPages.runKey(atReading(models, 0.6), models))
        assertEquals("whatever that size", "r0,1@", AiPages.runKey(atReading(models, 0.5), models))
        assertEquals("r0,1", AiPages.runKey(atReading(models, 1.0), models))
    }

    @Test
    fun aRunKeyNamesTheModelsThatRanAndTheirStepsFollowFromIt() {
        assertEquals("r0,2", AiPages.runKey(listOf(0, 2)))
        assertEquals("r", AiPages.runKey(emptyList()))
        val models = listOf(up, clean, up)
        val steps = AiPages.steps(models, 1000, 1500, shown(150))
        assertEquals("the second upscale would show at 75 %", listOf(0, 1), steps.map { it.index })
        assertEquals(listOf(ChainStep(0, 1_500_000), ChainStep(1, 6_000_000)), AiPages.stepsOf(listOf(0, 1), models, 1000, 1500))
        assertEquals(steps, AiPages.stepsOf(steps.map { it.index }, models, 1000, 1500))
    }
}
