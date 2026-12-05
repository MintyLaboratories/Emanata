package minty.emanata.ai

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import minty.emanata.data.BookId
import minty.emanata.data.Prefs
import minty.emanata.reader.Decoders
import minty.emanata.reader.PageSource
import minty.emanata.reader.Target
import org.junit.After
import org.junit.Assert.assertEquals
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
import java.util.concurrent.CancellationException
import java.util.concurrent.Executor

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
        var fail = false
        val runs = ArrayList<List<DescreenPlan.Tile>>()

        override val unusable: String? get() = unusableBecause
        override val maxSide: Int get() = 4096
        override val accumulator get() = DescreenPlan.Format.RGBA32F

        override fun run(
            tiles: List<DescreenPlan.Tile>, rgba: ByteBuffer, out: ByteBuffer, width: Int, height: Int, canceled: () -> Boolean, split: DescreenSplit?
        ): Boolean {
            if (canceled()) throw CancellationException()
            runs += tiles
            if (fail) return false
            out.rewind()
            repeat(width * height) { out.put(GRAY.toByte()).put(GRAY.toByte()).put(GRAY.toByte()).put(-1) }
            return true
        }

        /** The period of the first screen the last run planned for, from its passes. */
        val period: Float get() = runs.last().first().passes.first { it.program == "rules" }.uniforms.getValue("uP").floats!![0]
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

    private class Book(val page: ByteArray) : PageSource {
        override val pageCount get() = 1
        override val bookKey = "id:${BookId(0x5b).hex}"

        override fun pageSize(index: Int) = intArrayOf(W, H)

        override fun pageName(index: Int) = "p$index"

        override fun pageBytes(index: Int): ByteArray = page

        override fun loadPage(index: Int, target: Target): Bitmap = Decoders.decode(page, target)

        override fun close() {}
    }

    private fun png(luma: FloatArray): ByteArray {
        val px = IntArray(W * H) { val v = (luma[it] * 255).toInt(); Color.rgb(v, v, v) }
        val b = Bitmap.createBitmap(px, W, H, Bitmap.Config.ARGB_8888)
        return ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
    }

    private val screened by lazy { png(Pages.screened(W, H, 7.5, 45.0) { x, _ -> 0.15 + 0.5 * x / W }) }
    private val plain by lazy { png(FloatArray(W * H) { if ((it % W) in 100..110) 0f else 1f }) }

    private fun enhance(page: ByteArray) = ai.enhance(Book(page), 0, Target(W, H), W, H) { false }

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
    fun aPageWithoutAScreenPassesAsItIs() {
        val out = enhance(plain)
        assertEquals(Fallback.UNNEEDED, (out as AiOutcome.Skipped).why)
        assertTrue(gpu.runs.isEmpty())
    }

    @Test
    fun aGpuThatCannotRunOrFailsLeavesThePageAsItIs() {
        gpu.unusableBecause = "no OpenGL ES 3"
        assertEquals(Fallback.UNNEEDED, (enhance(screened) as AiOutcome.Skipped).why)
        assertTrue(gpu.runs.isEmpty())
        gpu.unusableBecause = null
        gpu.fail = true
        assertEquals(Fallback.UNNEEDED, (enhance(screened) as AiOutcome.Skipped).why)
        assertEquals(1, gpu.runs.size)
    }

    @Test
    fun theJpegFilterBeforeItSkipsAPngWhileTheDescreenRuns() {
        prefs.setAiModel(AiStep.ARTIFACTS, BuiltInModels.JPEG_CLEANUP.id)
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
