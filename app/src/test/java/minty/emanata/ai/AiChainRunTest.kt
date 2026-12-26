package minty.emanata.ai

import android.app.Application
import android.graphics.Bitmap
import minty.emanata.reader.BitmapUtils
import minty.emanata.reader.Plan
import minty.emanata.reader.Scaling
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CancellationException
import kotlin.random.Random

/** A page through a chain of models ([AiPages.chain]): each in turn, then resampled; nothing made when it falls back. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AiChainRunTest {

    private fun page(w: Int, h: Int): Bitmap {
        val r = Random(w * 7 + h)
        val px = IntArray(w * h) { 0xFF000000.toInt() or r.nextInt(1 shl 24) }
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
            setPixels(px, 0, w, 0, 0, w, h)
            setHasAlpha(false)
        }
    }

    private fun pixels(b: Bitmap): IntArray = IntArray(b.width * b.height).also { b.getPixels(it, 0, b.width, 0, 0, b.width, b.height) }

    private fun bitmapOf(px: IntArray, w: Int, h: Int) = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
        setPixels(px, 0, w, 0, 0, w, h)
        setHasAlpha(false)
    }

    private fun session(model: FakeModel) = Session(model, ModelProbe.measure(model), 48)

    /** Shows a 60 x 90 page at 70 x 105: enlarged. */
    private val plan = Plan(70, 105, 0.0, 0.0, 60.0, 90.0)

    @Test
    fun eachModelRunsOnTheOneBeforesOutputThenThePageIsResampled() {
        val clean = FakeModel(scale = 1, reach = 1)
        val up = FakeModel(scale = 2, reach = 2)
        val src = page(60, 90)
        val run = AiPages.chain(listOf(session(clean), session(up)), src, plan)
        assertNull(run.fallback)
        assertEquals(2, run.ran)
        val once = bitmapOf(FakeModel.reference(src, 1, 1), 60, 90)
        val twice = bitmapOf(FakeModel.reference(once, 2, 2), 120, 180)
        val expected = BitmapUtils.resample(twice, AiPages.scaled(plan, 2), false, Scaling.DEFAULT)
        assertEquals(70, run.bitmap!!.width)
        assertArrayEquals(pixels(expected), pixels(run.bitmap!!))
        assertFalse("the page itself is only read", src.isRecycled)
    }

    @Test
    fun aModelAtTheReadingSizeRunsOnTheOutputBeforeItReducedAsDrawn() {
        val clean = FakeModel(scale = 1, reach = 1)
        val descreen = FakeModel(scale = 1, reach = 2)
        val src = page(60, 90)
        val steps = listOf(ChainStep(0, 5_400), ChainStep(1, 2_400, reading = Dims(40, 60)))
        val fit = Plan(40, 60, 0.0, 0.0, 60.0, 90.0)
        val heard = ArrayList<Long>()
        for (linear in listOf(false, true)) {
            heard.clear()
            val run = AiPages.chain(listOf(session(clean), session(descreen)), src, fit, linear = linear, steps = steps, onStep = { _, px, _ -> heard += px })
            assertNull(run.fallback)
            val once = bitmapOf(FakeModel.reference(src, 1, 1), 60, 90)
            // In the page's own values, also where pages are shrunk in linear light.
            val small = BitmapUtils.resample(once, fit, false, Scaling.DEFAULT.unsharpened)
            assertArrayEquals("shown as the model made it", FakeModel.reference(small, 1, 2), pixels(run.bitmap!!))
            assertEquals("each paced by its own input", listOf(5_400L, 2_400L), heard)
        }
        assertFalse("the page itself is only read", src.isRecycled)
        assertNull(AiPages.chain(listOf(null, session(descreen)), src, fit, steps = steps.drop(1), consume = true).fallback)
        assertTrue("reduced, the whole page is let go of", src.isRecycled)
    }

    @Test
    fun aPageKeptWholeIsNeverReducedFirst() {
        val models = listOf(ChainModel(AiStep.DESCREEN, 1, reading = true), ChainModel(AiStep.UPSCALE, 2))
        assertEquals(listOf(ChainStep(0, 6_000_000), ChainStep(1, 6_000_000)), AiPages.wholeSteps(models, 2000, 3000))
    }

    @Test
    fun withoutAPlanTheLastModelsOutputComesOutWholeAndUnresampled() {
        val src = page(60, 90)
        val alone = AiPages.chain(listOf(session(FakeModel(scale = 2, reach = 2))), src, null)
        assertEquals(120, alone.bitmap!!.width)
        assertEquals(180, alone.bitmap!!.height)
        assertArrayEquals(FakeModel.reference(src, 2, 2), pixels(alone.bitmap!!))
        assertFalse(alone.gray)
        // Every model runs, the 1x ones too, whatever size the page would show at.
        val both = AiPages.chain(listOf(session(FakeModel(scale = 1, reach = 1)), session(FakeModel(scale = 3, reach = 2))), src, null)
        val once = bitmapOf(FakeModel.reference(src, 1, 1), 60, 90)
        assertEquals(2, both.ran)
        assertEquals(180, both.bitmap!!.width)
        assertArrayEquals(FakeModel.reference(once, 3, 2), pixels(both.bitmap!!))
        assertNull(both.detail)
        assertFalse("the page itself is only read", src.isRecycled)
    }

    @Test
    fun aWholeOutputOfAGrayPageIsToldGray() {
        val gray = bitmapOf(IntArray(60 * 90) { 0xFF000000.toInt() or (it % 251) * 0x010101 }, 60, 90)
        val run = AiPages.chain(listOf(session(FakeModel(scale = 2, reach = 1, tint = 9))), gray, null)
        assertTrue(run.gray)
        assertTrue(pixels(run.bitmap!!).all { (it shr 16 and 0xFF) == (it and 0xFF) })
    }

    @Test
    fun aWholeRunCutShortFreesWhatItMade() {
        val made = ArrayList<Bitmap>()
        // The first model's output is the second one's input: held here to see it freed.
        fun second(onRun: () -> Unit) = object : TileModel by FakeModel(scale = 2, reach = 1) {
            var measuring = true
            override fun run(src: Bitmap, input: Box, dst: Bitmap?, crop: Box?, dx: Int, dy: Int): Dims? {
                if (!measuring) {
                    made += src
                    onRun()
                    return null
                }
                return Dims(input.width * 2, input.height * 2)
            }
        }
        for (cancels in listOf(false, true)) {
            made.clear()
            val m = second { if (cancels) throw CancellationException("turned") }
            val s = Session(m, Geometry(2, 0, 1), 48)
            m.measuring = false
            val src = page(60, 90)
            val run = runCatching { AiPages.chain(listOf(session(FakeModel(scale = 1, reach = 1)), s), src, null, consume = true) }
            if (cancels) assertTrue(run.exceptionOrNull() is CancellationException) else assertEquals(Fallback.FAILED, run.getOrThrow().fallback)
            assertTrue("freed, cancels $cancels", made.single().isRecycled)
            assertTrue("consumed", src.isRecycled)
        }
    }

    @Test
    fun everyModelStepsOnAPageKeptWholeUnlessItComesOutNoLarger() {
        val clean = ChainModel(AiStep.ARTIFACTS, 1)
        fun up(scale: Int, half: Boolean = false, over: Oversize = Oversize.Skip) = ChainModel(AiStep.UPSCALE, scale, half, over)
        assertEquals(listOf(0, 1), AiPages.wholeSteps(listOf(clean, up(2)), 2000, 3000)!!.map { it.index })
        // 10 MP: a 2x passes 32 MP. Nothing in its place: the page stays as it is, not only cleaned.
        assertNull(AiPages.wholeSteps(listOf(clean, up(2)), 2500, 4000))
        assertNull(AiPages.wholeSteps(listOf(clean), 2000, 3000))
        // 4 MP through a 4x: its 2x where it has one.
        assertNull(AiPages.wholeSteps(listOf(up(4)), 1600, 2500))
        assertTrue(AiPages.wholeSteps(listOf(up(4, half = true)), 1600, 2500)!!.single().half)
        // Else as the fallback setting says.
        assertTrue(AiPages.wholeSteps(listOf(up(2, over = Oversize.Main)), 2500, 4000)!!.single().shrunk)
        assertNull("past the cap itself", AiPages.wholeSteps(listOf(up(2, over = Oversize.Main)), 6000, 6000))
        assertNull(AiPages.wholeSteps(listOf(up(2)), 0, 100))
    }

    @Test
    fun anUpscalerIsSkippedWhereThePageShowsNoLarger() {
        val clean = FakeModel(scale = 1, reach = 1)
        val up = FakeModel(scale = 2, reach = 1)
        val upSession = session(up)
        val before = up.runs.get()
        val shrink = Plan(50, 75, 0.0, 0.0, 60.0, 90.0)
        val run = AiPages.chain(listOf(session(clean), upSession), page(60, 90), shrink)
        assertNull(run.fallback)
        assertEquals(1, run.ran)
        assertEquals(before, up.runs.get())
    }

    @Test
    fun aSecondUpscalerIsSkippedOnceTheFirstMadeThePageLargeEnough() {
        val first = FakeModel(scale = 2, reach = 1)
        val second = FakeModel(scale = 2, reach = 1)
        val secondSession = session(second)
        val before = second.runs.get()
        val run = AiPages.chain(listOf(session(first), secondSession), page(60, 90), plan)
        assertEquals(1, run.ran)
        assertEquals(before, second.runs.get())
    }

    @Test
    fun onlyUpscalersOnAShrunkPageMakeNothing() {
        val up = FakeModel(scale = 2, reach = 1)
        val run = AiPages.chain(listOf(session(up)), page(60, 90), Plan(30, 45, 0.0, 0.0, 60.0, 90.0))
        assertEquals(Fallback.UNNEEDED, run.fallback)
        assertNull(run.bitmap)
        assertEquals(0, run.ran)
    }

    @Test
    fun aModelThatFallsBackMakesNothing() {
        val clean = FakeModel(scale = 1, reach = 1)
        val up = FakeModel(scale = 2, reach = 1)
        val sessions = listOf(session(clean), session(up))
        var gateCalls = 0
        // The gate is asked before a page's first tile and between tiles: the first model passes, the second stops.
        val tilesOfFirst = TilePlan.tiles(60, 90, 48, sessions[0].geometry).size
        val run = AiPages.chain(sessions, page(60, 90), plan, gate = { if (++gateCalls > tilesOfFirst) Fallback.PAUSED else null })
        assertEquals(Fallback.PAUSED, run.fallback)
        assertNull(run.bitmap)
        assertEquals(1, run.ran)
    }

    @Test
    fun theModelsShareOnePagesTime() {
        val clean = FakeModel(scale = 1, reach = 1)
        val up = FakeModel(scale = 2, reach = 1)
        var now = 0L
        // Every clock reading moves time on by 400 ms: the first model alone takes more than the 1 s allowed.
        val run = AiPages.chain(
            listOf(session(clean), session(up)), page(60, 90), plan, limits = PageLimits(timeoutMs = 1_000), clock = { now.also { now += 400 } }
        )
        assertEquals(Fallback.TIMEOUT, run.fallback)
        assertNull(run.bitmap)
    }

    @Test
    fun cancelingThrows() {
        val up = FakeModel(scale = 2, reach = 1)
        assertThrows(CancellationException::class.java) { AiPages.chain(listOf(session(up)), page(60, 90), plan, canceled = { true }) }
    }

    @Test
    fun aChainExpectedToRunPastItsTimeFallsBackBeforeAnyModelRuns() {
        val clean = FakeModel(scale = 1, reach = 1)
        val up = FakeModel(scale = 2, reach = 1)
        val steps = ArrayList<Int>()
        val run = AiPages.chain(
            listOf(session(clean), session(up)), page(60, 90), plan, limits = PageLimits(timeoutMs = 1_000),
            expect = { _, _ -> 600 }, onStep = { i, _, _ -> steps += i }
        )
        assertEquals(Fallback.TIMEOUT, run.fallback)
        assertTrue(run.early)
        assertEquals(0, run.ran)
        assertTrue("no model ran", steps.isEmpty())
    }

    @Test
    fun aModelLeavesTheModelsAfterItTheirExpectedTime() {
        val up = FakeModel(scale = 2, reach = 1)
        var t = 0L
        val first = session(FakeModel(scale = 1, reach = 1, onRun = { t += 100 }))
        val tiles = TilePlan.tiles(60, 90, 48, first.geometry).size
        val seen = ArrayList<Pair<Int, Long>>()
        // The first model alone fits the limit at 100 ms a tile, but not with the 600 ms kept for the second.
        val run = AiPages.chain(
            listOf(first, session(up)), page(60, 90), plan, limits = PageLimits(timeoutMs = tiles * 100L + 500), clock = { t },
            expect = { i, _ -> if (i == 0) 0 else 600 },
            onStep = { i, px, stats ->
                seen += i to px
                assertTrue(stats.tiles < stats.planned)
            }
        )
        assertEquals(Fallback.TIMEOUT, run.fallback)
        assertEquals(listOf(0 to 60L * 90), seen)
    }

    @Test
    fun stepsLeaveOutAnUpscalerWhereThePageShowsNoLarger() {
        val shrink = Plan(40, 60, 0.0, 0.0, 60.0, 90.0)
        val clean = ChainModel(AiStep.ARTIFACTS, 1)
        val up = ChainModel(AiStep.UPSCALE, 2)
        assertEquals(listOf(ChainStep(0, 5400L)), AiPages.steps(listOf(clean, up), 60, 90, shrink))
        assertEquals(listOf(ChainStep(0, 5400L), ChainStep(1, 5400L)), AiPages.steps(listOf(clean, up), 60, 90, plan))
        // A second upscaler reads the first's output, four times the pixels.
        val big = Plan(240, 360, 0.0, 0.0, 60.0, 90.0)
        assertEquals(listOf(ChainStep(0, 5400L), ChainStep(1, 21600L)), AiPages.steps(listOf(up, up), 60, 90, big))
    }

    @Test
    fun theChainRunsOnlyTheStepsItIsGiven() {
        val clean = FakeModel(scale = 1, reach = 1)
        val up = FakeModel(scale = 2, reach = 1)
        val sessions = listOf(session(clean), session(up))
        val before = clean.runs.get()
        val run = AiPages.chain(sessions, page(60, 90), plan, steps = listOf(ChainStep(1, 5400L)))
        assertNull(run.fallback)
        assertEquals(1, run.ran)
        assertEquals(before, clean.runs.get())
        assertEquals(Fallback.UNNEEDED, AiPages.chain(sessions, page(60, 90), plan, steps = emptyList()).fallback)
    }

    @Test
    fun theLastModelsOutputIsKeptAtFullSizeWhenAskedFor() {
        val clean = FakeModel(scale = 1, reach = 1)
        val up = FakeModel(scale = 2, reach = 2)
        val src = page(60, 90)
        val plain = AiPages.chain(listOf(session(clean), session(up)), src, plan)
        assertNull("none unless asked for", plain.detail)
        val kept = AiPages.chain(listOf(session(clean), session(up)), src, plan, keepBytes = Long.MAX_VALUE)
        val once = bitmapOf(FakeModel.reference(src, 1, 1), 60, 90)
        val full = FakeModel.reference(once, 2, 2)
        val detail = kept.detail!!
        assertEquals(120, detail.width)
        assertEquals(180, detail.height)
        assertArrayEquals(full, pixels(detail))
        // The page shown is the same either way.
        assertArrayEquals(pixels(plain.bitmap!!), pixels(kept.bitmap!!))
        assertFalse(src.isRecycled)
    }

    @Test
    fun aKeptOutputOverItsShareIsReducedEvenlyByTheSameResampler() {
        val up = FakeModel(scale = 2, reach = 1)
        val src = page(60, 90)
        val run = AiPages.chain(listOf(session(up)), src, plan, keepBytes = 120L * 180 * 4 / 4)
        val detail = run.detail!!
        assertEquals(60, detail.width)
        assertEquals(90, detail.height)
        val full = bitmapOf(FakeModel.reference(src, 2, 1), 120, 180)
        val expected = BitmapUtils.resample(full, Plan(60, 90, 0.0, 0.0, 120.0, 180.0), false, Scaling.DEFAULT)
        assertArrayEquals(pixels(expected), pixels(detail))
    }

    @Test
    fun aShrunkStepRunsOnTheWholePageItsOutputReducedToTheCap() {
        val up = FakeModel(scale = 4, reach = 1)
        val src = page(60, 90)
        // Room for the 4x output of half the page's side.
        val limits = PageLimits(maxOutputPixels = 120L * 180)
        val steps = listOf(ChainStep(0, 60L * 90, shrunk = true))
        val run = AiPages.chain(listOf(session(up)), src, plan, limits = limits, steps = steps, keepBytes = Long.MAX_VALUE)
        assertNull(run.fallback)
        val unsharp = Scaling.DEFAULT.unsharpened
        val full = bitmapOf(FakeModel.reference(src, 4, 1), 240, 360)
        val expected = pixels(BitmapUtils.resample(full, Plan(120, 180, 0.0, 0.0, 240.0, 360.0), false, unsharp))
        val detail = run.detail!!
        assertEquals(120, detail.width)
        val got = pixels(detail)
        // Away from the page's edges, where a tile's output past the page is the model's, not the edge repeated.
        for (y in 4 until 176) for (x in 4 until 116) assertEquals("at $x,$y", expected[y * 120 + x], got[y * 120 + x])
        assertFalse(src.isRecycled)
    }

    @Test
    fun aConsumingChainLetsItsPageGoOnceAModelReplacedIt() {
        val src = page(60, 90)
        val run = AiPages.chain(listOf(session(FakeModel(scale = 2, reach = 1))), src, plan, consume = true)
        assertNull(run.fallback)
        assertTrue(src.isRecycled)
        val kept = page(60, 90)
        AiPages.chain(listOf(session(FakeModel(scale = 2, reach = 1))), kept, plan, gate = { Fallback.PAUSED }, consume = true)
        assertFalse("no model ran: the caller's still", kept.isRecycled)
    }

    @Test
    fun aFallenBackChainKeepsNoOutput() {
        val up = FakeModel(scale = 2, reach = 1)
        val run = AiPages.chain(listOf(session(up)), page(60, 90), plan, gate = { Fallback.PAUSED }, keepBytes = Long.MAX_VALUE)
        assertEquals(Fallback.PAUSED, run.fallback)
        assertNull(run.detail)
    }
}
