package minty.emanata.files

import minty.emanata.ai.AiModel
import minty.emanata.ai.AiStep
import minty.emanata.ai.BuiltInModels
import minty.emanata.ai.ModelCatalog
import minty.emanata.ai.Oversize
import minty.emanata.ai.ReaderAi
import minty.emanata.ai.UpscaleChain
import minty.emanata.compact.LossyJxl
import minty.emanata.compact.UpscalePage
import minty.emanata.compact.UpscaleWork
import minty.emanata.compact.UpscaledPages
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What upscaled pages run through, take and come to: from the models' own times first, then as made here. */
class UpscaleEstimateTest {
    private val two = ModelCatalog.byId(ModelCatalog.DEFAULT_UPSCALE)!!
    private val four = ModelCatalog.byId("opencomic-ai-upscale-4x-compact-v2")!!
    private val half = ModelCatalog.twoX(four)!!
    private val clean = ModelCatalog.forStep(AiStep.ARTIFACTS).first { it.scale == 1 }
    private val rates = WorkRates()

    /** Each model takes a second for a page of [ReaderAi.REFERENCE_MP], the 4x one ten. */
    private val pageMs: (AiModel) -> Long = { if (it.id == four.id) 10_000 else 1_000 }

    private fun estimate(chain: UpscaleChain, effort: Int = 7, finished: Set<String> = emptySet()) = UpscaleEstimate(rates, chain, 90, effort, pageMs, finished)

    private fun page(w: Int, h: Int, bytes: Long = 1_000_000, animated: Boolean = false, content: String? = null) = UpscalePage("1.png", bytes, w, h, animated, content)

    @Test
    fun aPagesRunFollowsTheOutputCap() {
        val chain = UpscaleChain(listOf(clean, four))
        // 4x of 1000 x 1500 is 24 MP.
        val whole = chain.runOf(1000, 1500)!!
        assertEquals(listOf(clean.id, four.id), whole.steps.map { it.first.id })
        assertEquals(24_000_000L, whole.output)
        // 4x of 2000 x 3000 is past the cap: the same network's 2x.
        val stepped = chain.runOf(2000, 3000)!!
        assertEquals(listOf(clean.id, half.id), stepped.steps.map { it.first.id })
        assertEquals(24_000_000L, stepped.output)
        assertNotEquals("told apart", whole.key, stepped.key)
        // Past it even so: kept, or as the fallback says.
        assertNull(chain.runOf(3000, 4000))
        assertFalse(chain.enlarges(3000, 4000))
        val fallback = UpscaleChain(listOf(four), Oversize.TwoX(two)).runOf(3000, 4000)!!
        assertEquals(two.id, fallback.steps.single().first.id)
        assertTrue(fallback.shrunk)
        assertTrue(fallback.output in 33_000_000L..(32L shl 20))
        val main = UpscaleChain(listOf(four), Oversize.Main).runOf(3000, 4000)!!
        assertEquals(four.id, main.steps.single().first.id)
        assertNotEquals("reduced ones take their own time", UpscaleChain(listOf(four)).runOf(1000, 1500)!!.key, main.key)
        assertNull("a size nothing tells", chain.runOf(0, 0))
        assertEquals(setOf(half.id, two.id), UpscaleChain(listOf(clean, four), Oversize.TwoX(two)).alternates.map { it.id }.toSet())
    }

    @Test
    fun xbrzFollowsTheOutputCapAndIsFoundAgainByItsId() {
        val chain = UpscaleChain(listOf(BuiltInModels.XBRZ_4X))
        assertEquals(24_000_000L, chain.runOf(1000, 1500)!!.output)
        val stepped = chain.runOf(2000, 3000)!!
        assertEquals("its own 2x", listOf(BuiltInModels.XBRZ_2X.id), stepped.steps.map { it.first.id })
        assertEquals(24_000_000L, stepped.output)
        assertNull(chain.runOf(3000, 4000))
        assertEquals(listOf(BuiltInModels.XBRZ_2X), chain.alternates)
        assertEquals("4x", 4_000_000L, estimate(chain).of(page(1000, 1500)).bytes)
        val fallback = UpscaleChain(listOf(four), Oversize.TwoX(BuiltInModels.XBRZ_2X))
        assertEquals(BuiltInModels.XBRZ_2X.id, fallback.runOf(3000, 4000)!!.steps.single().first.id)
        for (c in listOf(chain, fallback)) assertEquals(c, UpscaleChain.of(c.ids, c.overId))
        assertNotEquals(chain.signature, UpscaleChain(listOf(BuiltInModels.XBRZ_2X)).signature)
    }

    @Test
    fun beforeAnyPageTheModelsTimesAndThePixelsTell() {
        fun seconds(chain: UpscaleChain, w: Int, h: Int) = estimate(chain).of(page(w, h)).seconds
        // A second for the model, and 6 MP encoded.
        val one = seconds(UpscaleChain(listOf(two)), 1000, 1500)
        assertEquals(1 + 6 * UpscaleEstimate.encodeSeconds(7), one, 1e-6)
        assertEquals("four times the pixels", 4 * one, seconds(UpscaleChain(listOf(two)), 2000, 3000), 1e-6)
        assertEquals("another model's second", one + 1, seconds(UpscaleChain(listOf(clean, two)), 1000, 1500), 1e-6)
        assertTrue("more effort takes longer", estimate(UpscaleChain(listOf(two)), effort = 9).of(page(1000, 1500)).seconds > one)
    }

    /** The encoder's seconds per megapixel at effort 7, and a whole page's seconds with the app away and in front. */
    @Test
    fun theSeedsMatchWhatTheReferenceTabletMeasured() {
        for (measured in listOf(0.50, 0.57, 0.58, 0.60)) assertEquals(measured, UpscaleEstimate.encodeSeconds(7), 0.2 * measured)
        assertEquals(30.2 / 8.6, WorkRates().slowdown(upscaling = true), 0.05)
    }

    @Test
    fun whatWasMadeHereReplacesTheSeedForThatChainAlone() {
        val chain = UpscaleChain(listOf(two))
        val other = UpscaleChain(listOf(clean, two))
        val before = estimate(other).of(page(1000, 1500)).seconds
        repeat(200) { estimate(chain).learn(1000, 1500, 1_000_000, 3_000_000, 30.0, front = true) }
        assertEquals(30.0, estimate(chain).of(page(1000, 1500)).seconds, 1.0)
        assertEquals("by its pixels", 60.0, estimate(chain).of(page(2000, 1500)).seconds, 2.0)
        assertEquals(before, estimate(other).of(page(1000, 1500)).seconds, 1e-9)
        assertEquals("another effort", estimate(chain, effort = 5).of(page(1000, 1500)).seconds, 1 + 6 * UpscaleEstimate.encodeSeconds(5), 1e-6)
        // The record keeps it.
        val again = WorkRates.decode(rates.encode())
        assertEquals(estimate(chain).of(page(1000, 1500)).seconds, UpscaleEstimate(again, chain, 90, 7, pageMs).of(page(1000, 1500)).seconds, 1e-6)
    }

    @Test
    fun withTheAppAwayOnlyItsOwnSlowdownIsLearned() {
        val chain = UpscaleChain(listOf(two))
        val before = estimate(chain).of(page(1000, 1500)).seconds
        repeat(500) { estimate(chain).learn(1000, 1500, 1_000_000, 3_000_000, 2 * before, front = false) }
        assertEquals(before, estimate(chain).of(page(1000, 1500)).seconds, 1e-9)
        assertEquals(2.0, rates.slowdown(upscaling = true), 0.1)
        assertEquals("other work's stands", WorkRates.BACK_SLOWDOWN, rates.slowdown(), 0.0)
        rates.away(100.0, 1000.0)
        assertEquals(2.0, rates.slowdown(upscaling = true), 0.1)
    }

    @Test
    fun theNewSizeGrowsByTheScaleUntilLearned() {
        val chain = UpscaleChain(listOf(four))
        assertEquals("4x", 4_000_000L, estimate(chain).of(page(1000, 1500)).bytes)
        assertEquals("its 2x near the cap", 2_000_000L, estimate(chain).of(page(2000, 3000)).bytes)
        repeat(300) { estimate(chain).learn(1000, 1500, 1_000_000, 6_000_000, 1.0, front = true) }
        assertEquals(6_000_000.0, estimate(chain).of(page(1000, 1500)).bytes.toDouble(), 300_000.0)
        assertEquals("not by what the 4x made", 2_000_000L, estimate(chain).of(page(2000, 3000)).bytes)
    }

    @Test
    fun pagesKeptOrFinishedBeforeTakeNextToNothing() {
        val chain = UpscaleChain(listOf(two))
        for (kept in listOf(page(3000, 4000), page(1000, 1500, animated = true), page(0, 0), page(1000, 1500, bytes = 65L shl 20))) {
            val e = estimate(chain).of(kept)
            assertFalse(e.enlarged)
            assertEquals(UpscaleEstimate.GLANCE, e.seconds, 0.0)
            assertEquals("its size stays", kept.bytes, e.bytes)
        }
        val content = UpscaledPages.contentOf(byteArrayOf(1, 2, 3))
        val key = UpscaledPages.keyOf(content, UpscaleWork.recipeOf(chain, 90, LossyJxl.EFFORT))
        val done = estimate(chain, finished = setOf(key)).of(page(1000, 1500, content = content))
        assertTrue(done.enlarged)
        assertEquals(UpscaleEstimate.GLANCE, done.seconds, 0.0)
        assertTrue("made with other settings", estimate(chain, effort = 5, finished = setOf(key)).of(page(1000, 1500, content = content)).seconds > 1)
        assertTrue("another page", estimate(chain, finished = setOf(key)).of(page(1000, 1500, content = "x")).seconds > 1)
    }

    @Test
    fun aBooksPagesKnownTimesAndSizeCountAsTheyAre() {
        val pages = listOf(PagePlan(null, 1_000_000, seconds = 100.0), PagePlan(null, 1_000_000, seconds = 0.0))
        val (small, large) = listOf(0L, 300_000_000L).map { made ->
            ConvertEstimate(rates).forecast(ConvertOp.UPSCALE, listOf(BookPlan(2_000_000, pages = pages, made = made))).single()
        }
        assertEquals(100.0 + rates.bookSeconds("upscale"), small, 0.01)
        assertEquals("the new file written", 300e6 / WorkRates.DEVICE_WRITE, large - small, 0.01)
        // One not listed is taken to be like it, by bytes.
        val both = ConvertEstimate(rates).forecast(ConvertOp.UPSCALE, listOf(BookPlan(2_000_000, pages = pages), BookPlan(4_000_000)))
        assertEquals(200.0, both[1], 1.0)
    }
}
