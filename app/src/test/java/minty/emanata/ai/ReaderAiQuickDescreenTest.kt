package minty.emanata.ai

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import minty.emanata.data.BookId
import minty.emanata.data.Prefs
import minty.emanata.reader.Decoders
import minty.emanata.reader.PageSource
import minty.emanata.reader.Target
import minty.emanata.testing.Waits
import minty.emanata.testing.awaitJob
import minty.emanata.testing.awaitUntil
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.Collections
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * The reader's AI with Emanata Quick Descreen at Descreen: screened pages go to the GPU with the
 * screens found, other pages and a GPU that cannot run pass as they are. The GPU is a stand-in
 * that fills the page with one gray: the passes themselves run on the device only.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ReaderAiQuickDescreenTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Application>()
    private lateinit var prefs: Prefs
    private lateinit var ai: ReaderAi
    private val gpu = FakeGpu()

    /** Stands in for the GPU: records each run, writes [GRAY] over the page. */
    internal class FakeGpu : DescreenGpu {
        var unusableBecause: String? = null
        override var lacking = false
        var fail = false
        val runs = ArrayList<List<DescreenPlan.Tile>>()

        @Volatile
        var releases = 0

        /** Runs in the middle of a page. */
        var during: () -> Unit = {}

        /** The page's end and each release, as they come. */
        val ended: MutableList<String> = Collections.synchronizedList(ArrayList())

        override val unusable: String? get() = unusableBecause
        override val maxSide: Int get() = 4096
        override val accumulator get() = DescreenPlan.Format.RGBA32F

        override fun run(
            tiles: List<DescreenPlan.Tile>, rgba: ByteBuffer, out: ByteBuffer, width: Int, height: Int, canceled: () -> Boolean, split: DescreenSplit?
        ): Boolean {
            if (canceled()) throw CancellationException()
            runs += tiles
            during()
            ended += "page"
            if (fail) return false
            out.rewind()
            repeat(width * height) { out.put(GRAY.toByte()).put(GRAY.toByte()).put(GRAY.toByte()).put(-1) }
            return true
        }

        override fun release() {
            releases++
            ended += "release"
        }

        /** The period of the first screen the last run planned for, from its passes. */
        val period: Float get() = periods.first()

        /** The periods of the screens the last run planned for, from their passes, in the order they run. */
        val periods: List<Float> get() = runs.last().first().passes.filter { it.program == "rules" }.map { it.uniforms.getValue("uP").floats!![0] }
    }

    @Before
    fun setUp() {
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        prefs = Prefs(context)
        prefs.aiEnabled = true
        prefs.setAiModel(AiStep.UPSCALE, null)
        prefs.setAiModel(AiStep.DESCREEN, BuiltInModels.QUICK_DESCREEN.id)
        ai = ReaderAi(
            prefs, { null }, ModelStore(tmp.newFolder("models")), ProcessedStore(tmp.newFolder(), PngPageCodec, Executor { it.run() }), FakeRuntime(),
            { null }, { }, threads = 2, descreen = gpu
        )
    }

    @After
    fun tearDown() = ai.close()

    private class Book(val page: ByteArray, val w: Int = W, val h: Int = H) : PageSource {
        override val pageCount get() = 1
        override val bookKey = "id:${BookId(0x5b).hex}"

        override fun pageSize(index: Int) = intArrayOf(w, h)

        override fun pageName(index: Int) = "p$index"

        override fun pageBytes(index: Int): ByteArray = page

        override fun loadPage(index: Int, target: Target): Bitmap = Decoders.decode(page, target)

        override fun close() {}
    }

    private fun png(luma: FloatArray, w: Int = W, h: Int = H): ByteArray {
        val px = IntArray(w * h) { val v = (luma[it] * 255).toInt(); Color.rgb(v, v, v) }
        val b = Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
        return ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
    }

    private val screened by lazy { png(Pages.screened(W, H, 7.5, 45.0) { x, _ -> 0.15 + 0.5 * x / W }) }
    private val plain by lazy { png(FloatArray(W * H) { if ((it % W) in 100..110) 0f else 1f }) }

    private fun enhance(page: ByteArray) = ai.enhance(Book(page), 0, Target(W, H), W, H) { false }

    @Test
    fun aDetailIsToldOfOnlyForAPageTheFilterChanges() {
        val told = ArrayList<Long>()
        fun outcome(page: ByteArray) = ai.enhance(Book(page), 0, Target(W, H), W, H, making = { told += it }, detailBytes = Long.MAX_VALUE) { false }
        assertEquals(Fallback.UNNEEDED, (outcome(plain) as AiOutcome.Skipped).why)
        assertEquals("no dot screen: no detail comes", emptyList<Long>(), told)
        val detail = (outcome(screened) as AiOutcome.Done).detail!!
        assertEquals(listOf(detail.byteCount), told)
        detail.release()
    }

    @Test
    fun descreenStaysNoneUntilPickedAndListsTheFilter() {
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        val fresh = Prefs(context)
        assertNull(fresh.aiModel(AiStep.DESCREEN))
        assertTrue(AiChain.chosen(fresh).none { it == BuiltInModels.QUICK_DESCREEN })
        assertTrue(BuiltInModels.QUICK_DESCREEN in Models.forStep(AiStep.DESCREEN))
        assertEquals(BuiltInModels.QUICK_DESCREEN, Models.byId("quick-descreen"))
        assertTrue(ModelStore(tmp.newFolder()).installed(BuiltInModels.QUICK_DESCREEN))
    }

    @Test
    fun aScreenedPageGoesToTheGpuWithItsScreen() {
        val done = enhance(screened) as AiOutcome.Done
        assertEquals(1, gpu.runs.size)
        assertEquals(7.5f, gpu.period, 0.3f)
        assertEquals(GRAY, Color.red(done.bitmap.getPixel(W / 2, H / 2)))
    }

    @Test
    fun aScreenedPageShownReducedAtFitShowsTheFilterOutputAtThatSize() {
        // Two thirds of its side: above the default cleanup handle, below the page's own pixels.
        val w = W * 2 / 3
        val h = H * 2 / 3
        val done = ai.enhance(Book(screened), 0, Target(w, h), w, h) { false } as AiOutcome.Done
        assertEquals(1, gpu.runs.size)
        assertEquals(w, done.bitmap.width)
        assertEquals(h, done.bitmap.height)
        assertEquals(GRAY, Color.red(done.bitmap.getPixel(w / 2, h / 2)))
    }

    @Test
    fun aFineScreenUnderSpeckledBlackMarginsRunsAtFit() {
        // A 4.76 px 45 degree screen under wide black margins whose faint specks form a coarse lattice, shown reduced at fit.
        val w = 768
        val h = 512
        val screen = Pages.screened(w, h, 4.76, 45.0) { _, _ -> 0.3 }
        val margin = Pages.specks(w, h, 128.0 / 11, 6.5f / 255)
        val page = png(FloatArray(w * h) { if (it / w < 192) margin[it] else screen[it] }, w, h)
        val done = ai.enhance(Book(page, w, h), 0, Target(w * 2 / 3, h * 2 / 3), w * 2 / 3, h * 2 / 3) { false } as AiOutcome.Done
        assertEquals(listOf(4.76f), gpu.periods.map { if (abs(it - 4.76f) < 0.2f) 4.76f else it })
        assertEquals(GRAY, Color.red(done.bitmap.getPixel(w / 3, h / 2)))
    }

    @Test
    fun closingTheReaderLetsGoOfTheGpuAfterItsPages() {
        val started = CountDownLatch(1)
        val gate = CountDownLatch(1)
        gpu.during = {
            started.countDown()
            gate.await(Waits.LIVENESS_MS, TimeUnit.MILLISECONDS)
        }
        // On the AI thread, as the reader's pages.
        val page = CoroutineScope(ai.worker).launch { enhance(screened) }
        try {
            assertTrue(started.await(Waits.LIVENESS_MS, TimeUnit.MILLISECONDS))
            ai.close()
            assertEquals("a page is in progress", 0, gpu.releases)
        } finally {
            gate.countDown()
        }
        awaitJob("the page", page)
        awaitUntil("the release") { gpu.releases > 0 }
        assertEquals(listOf("page", "release"), gpu.ended)
    }

    @Test
    fun aPageWithoutAScreenPassesAsItIs() {
        val out = enhance(plain)
        assertEquals(Fallback.UNNEEDED, (out as AiOutcome.Skipped).why)
        assertTrue(gpu.runs.isEmpty())
    }

    @Test
    fun aGpuThatCannotRunOrFailsLeavesThePageAsItIs() {
        gpu.unusableBecause = "no OpenGL ES 3"
        gpu.lacking = true
        assertEquals(Fallback.UNNEEDED, (enhance(screened) as AiOutcome.Skipped).why)
        gpu.lacking = false
        gpu.unusableBecause = "failed 3 pages in a row"
        assertEquals(Fallback.FAILED, (enhance(screened) as AiOutcome.Skipped).why)
        assertEquals("Page info tells it alone, as nothing ran", Fallback.FAILED to emptyList<AiModel>(), told())
        assertEquals("needs none", Fallback.UNNEEDED, (enhance(plain) as AiOutcome.Skipped).why)
        assertTrue(gpu.runs.isEmpty())
        gpu.unusableBecause = null
        gpu.fail = true
        assertEquals(Fallback.FAILED, (enhance(screened) as AiOutcome.Skipped).why)
        assertEquals(1, gpu.runs.size)
    }

    /** What Page info is told of the page: why it shows unprocessed, and what failed on one processed. */
    private fun told() = ai.note(Book(screened), 0)!!.let { it.why to it.failed }

    /** [page] shown enlarged, so an upscaler runs after the descreen. */
    private fun enlarged(page: ByteArray = screened) = ai.enhance(Book(page), 0, Target(2 * W, 2 * H), 2 * W, 2 * H) { false } as AiOutcome.Done

    @Test
    fun aPageTheGpuFailedOnIsNotKeptWithoutItsDescreen() {
        prefs.setAiModel(AiStep.UPSCALE, BuiltInModels.XBRZ_2X.id)
        gpu.fail = true
        val without = enlarged()
        assertTrue("its other models ran", Color.red(without.bitmap.getPixel(W, H)) != GRAY)
        assertEquals("Page info tells what failed", null to listOf(BuiltInModels.QUICK_DESCREEN), told())
        gpu.fail = false
        gpu.unusableBecause = "failed 3 pages in a row"
        assertFalse(enlarged().stored)
        gpu.unusableBecause = null
        val whole = enlarged()
        assertFalse("made again", whole.stored)
        assertEquals(GRAY, Color.red(whole.bitmap.getPixel(W, H)))
        assertEquals(null to emptyList<AiModel>(), told())
        assertTrue("that one is kept", enlarged().stored)
    }

    @Test
    fun aPageIsKeptWithoutItsDescreenWhereNoGpuCanRunIt() {
        prefs.setAiModel(AiStep.UPSCALE, BuiltInModels.XBRZ_2X.id)
        gpu.unusableBecause = "no OpenGL ES 3"
        gpu.lacking = true
        assertFalse(enlarged().stored)
        assertTrue(enlarged().stored)
    }

    @Test
    fun aPageWithoutAScreenIsKeptAndMadeForABookWhileTheDescreenIsOff() {
        prefs.setAiModel(AiStep.UPSCALE, BuiltInModels.XBRZ_2X.id)
        gpu.unusableBecause = "failed 3 pages in a row"
        assertFalse(enlarged(plain).stored)
        assertTrue(enlarged(plain).stored)
        val chain = UpscaleChain(listOf(BuiltInModels.QUICK_DESCREEN, BuiltInModels.XBRZ_2X))
        assertTrue(ai.upscale(plain, chain, { false }) { false } is Upscaled.Made)
        assertEquals(Fallback.FAILED, (ai.upscale(screened, chain, { false }) { false } as Upscaled.Failed).why)
    }

    @Test
    fun aPageMadeForABookIsNoneWhereTheGpuFailedOnIt() {
        val chain = UpscaleChain(listOf(BuiltInModels.QUICK_DESCREEN, BuiltInModels.XBRZ_2X))
        fun upscaled(page: ByteArray) = ai.upscale(page, chain, { false }) { false }
        gpu.fail = true
        assertEquals(Fallback.FAILED, (upscaled(screened) as Upscaled.Failed).why)
        assertTrue("a page with no dot screen needs none", upscaled(plain) is Upscaled.Made)
        gpu.fail = false
        assertEquals(GRAY, Color.red((upscaled(screened) as Upscaled.Made).bitmap.getPixel(W, H)))
        gpu.unusableBecause = "no OpenGL ES 3"
        gpu.lacking = true
        assertTrue(upscaled(screened) is Upscaled.Made)
    }

    @Test
    fun theJpegFilterBeforeItSkipsAPngWhileTheDescreenRuns() {
        prefs.setAiModel(AiStep.ARTIFACTS, BuiltInModels.QUICK.id)
        assertTrue(enhance(screened) is AiOutcome.Done)
        assertEquals(1, gpu.runs.size)
    }

    @Test
    fun theFilterHandsBackNothingForAPageItCannotTake() {
        val b = Bitmap.createBitmap(W, H, Bitmap.Config.RGB_565)
        assertNull(QuickDescreen.filter(b, 1, { false }, gpu))
        assertTrue(gpu.runs.isEmpty())
    }

    companion object {
        const val W = 384
        const val H = 320
        const val GRAY = 0x77
    }
}
