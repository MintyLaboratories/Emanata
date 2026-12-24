package minty.emanata.ai

import android.app.Application
import android.graphics.Bitmap
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import minty.emanata.ai.PixelArtTest.Companion.art
import minty.emanata.ai.PixelArtTest.Companion.blown
import minty.emanata.ai.PixelArtTest.Companion.page
import minty.emanata.ai.PixelArtTest.Companion.pixels
import minty.emanata.ai.PixelArtTest.Companion.xbrz
import minty.emanata.data.BookId
import minty.emanata.data.Prefs
import minty.emanata.reader.BitmapUtils
import minty.emanata.reader.Decoders
import minty.emanata.reader.PageSource
import minty.emanata.reader.Plan
import minty.emanata.reader.Target
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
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
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.CancellationException
import java.util.concurrent.Executor

/** xBRZ picked at Upscale: pages read and whole books go through it by the rules of every upscaler, nothing opened or downloaded. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ReaderAiPixelArtTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val two = BuiltInModels.XBRZ_2X
    private val four = BuiltInModels.XBRZ_4X

    /** A catalog 4x without a 2x of its own. */
    private val lsdir = ModelCatalog.byId("4x-lsdir-compact-c3")!!
    private val waifu2x = ModelCatalog.byId(ModelCatalog.DEFAULT_UPSCALE)!!
    private lateinit var prefs: Prefs
    private lateinit var models: ModelStore
    private lateinit var kept: File
    private lateinit var ai: ReaderAi
    private val downloads = ArrayList<String>()
    private val opens = ArrayList<String>()
    private var stop: Fallback? = null

    private val runtime = object : InferenceRuntime {
        override val available = true
        override fun gpu(): GpuInfo? = null
        override fun open(files: ModelFiles, gpu: Boolean, threads: Int, fp16: Boolean): TileModel? {
            if (gpu) return null
            opens += files.bin.name
            return FakeModel(scale = if (files.bin.name.startsWith("4x")) 4 else 2, reach = 1, onGpu = false)
        }
    }

    @Before
    fun setUp() {
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        prefs = Prefs(context)
        prefs.aiEnabled = true
        prefs.setAiModel(AiStep.UPSCALE, two.id)
        models = ModelStore(tmp.newFolder("models"))
        kept = tmp.newFolder("kept")
        ai = reader()
    }

    @After
    fun tearDown() = ai.close()

    private fun reader(limits: PageLimits = PageLimits()) = ReaderAi(
        prefs, { null }, models, ProcessedStore(kept, PngPageCodec, Executor { it.run() }), runtime, { stop }, { downloads += it.id }, threads = 2, limits = limits
    )

    private fun limited(pixels: Long) {
        ai.close()
        ai = reader(PageLimits(maxOutputPixels = pixels))
    }

    private fun install(m: CatalogModel) {
        models.dir(m).mkdirs()
        for (f in m.files) {
            RandomAccessFile(File(models.dir(m), f.name), "rw").use { it.setLength(f.bytes) }
            File(models.dir(m), f.name + ModelStore.STAMP).writeText(f.sha256)
        }
    }

    private fun file(page: Bitmap, format: Bitmap.CompressFormat = Bitmap.CompressFormat.PNG, quality: Int = 100): ByteArray =
        ByteArrayOutputStream().also { page.compress(format, quality, it) }.toByteArray()

    private class Book(val page: ByteArray, val w: Int, val h: Int) : PageSource {
        override val pageCount get() = 1
        override val bookKey = "id:${BookId(0x71).hex}"
        override fun pageSize(index: Int) = intArrayOf(w, h)
        override fun pageBytes(index: Int): ByteArray = page
        override fun loadPage(index: Int, target: Target): Bitmap = Decoders.decode(page, target)
        override fun close() {}
    }

    private fun read(page: Bitmap, w: Int, h: Int) = ai.enhance(Book(file(page), page.width, page.height), 0, Target(w, h), w, h) { false }

    private fun upscale(page: ByteArray, vararg chain: AiModel, over: Oversize = Oversize.Skip, canceled: () -> Boolean = { false }) =
        ai.upscale(page, UpscaleChain(chain.toList(), over), { false }, canceled)

    @Test
    fun theStartingTimesBoundTheMeasuredOnes() {
        // Reference tablet, debug build: a 1000 x 1500 JPEG page read, shown at 1848 x 2772; ms a page.
        val measured = mapOf(
            two to listOf(1225, 1079, 1259, 1230, 1199, 1245, 1175, 1188, 1216, 1203, 1243, 1234, 1206, 1221),
            four to listOf(1137, 1057, 1210, 1226, 1189, 1200, 1250, 1199, 1224, 1233, 1219, 1210, 1217, 1194)
        )
        for ((model, times) in measured) {
            assertTrue(model.id, model.pageMs >= times.max())
            assertTrue("${model.id}: not far above", model.pageMs <= times.sorted()[times.size / 2] * 1.1)
        }
    }

    @Test
    fun itRunsOnlyWherePicked() {
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        assertEquals(ModelCatalog.DEFAULT_UPSCALE, Prefs(context).aiModel(AiStep.UPSCALE))
        assertTrue(AiChain.chosen(Prefs(context)).none { it is BuiltInModel })
        assertEquals(listOf(two, four), Models.forStep(AiStep.UPSCALE).filterIsInstance<BuiltInModel>())
        assertEquals(two, Models.byId("xbrz-2x"))
        assertTrue(models.installed(four))
        assertEquals("the 4x one steps down to it", two, Models.twoX(four))
        assertNull(Models.twoX(two))
        assertNotEquals(AiChain.signature(listOf(two)), AiChain.signature(listOf(four)))
        assertEquals(setOf(two.id, four.id), ReaderAi.runsOf(listOf(four)))
    }

    @Test
    fun aPageReadShowsItsArtScaledAndFittedToItsSize() {
        val art = art(40, 60)
        val page = blown(art, 2)
        val done = read(page, 120, 180) as AiOutcome.Done
        // The blocks undone, 4x its art is twice the page: that, fitted to the size shown.
        val whole = Bitmap.createBitmap(xbrz(art, 4), 160, 240, Bitmap.Config.ARGB_8888)
        val target = Target(120, 180)
        val expected = BitmapUtils.resample(whole, Plan(120, 180, 0.0, 0.0, 160.0, 240.0), target.linear, target.scaling.unsharpened)
        assertArrayEquals(pixels(expected), pixels(done.bitmap))
        assertTrue(opens.isEmpty() && downloads.isEmpty())
        // Kept under its own key: read back, and not for the 4x one.
        val book = Book(file(page), page.width, page.height)
        assertTrue(ai.stored(book, 0, target, 120, 180))
        prefs.setAiModel(AiStep.UPSCALE, four.id)
        ai.refresh()
        assertFalse(ai.stored(book, 0, target, 120, 180))
    }

    @Test
    fun aPageShownNoLargerThanItIsIsLeftAlone() {
        assertEquals(Fallback.UNNEEDED, (read(blown(art(40, 60), 4), 160, 240) as AiOutcome.Skipped).why)
    }

    @Test
    fun aBooksPageComesOutTheScaleLargerWhateverItsBlocks() {
        val art = art(40, 60)
        for (k in listOf(1, 2, 3, 6)) {
            val made = upscale(file(blown(art, k)), two) as Upscaled.Made
            assertEquals("blocks of $k", listOf(80 * k, 120 * k), listOf(made.bitmap.width, made.bitmap.height))
            // Blocks of 6: 12x, in two runs.
            val expected = if (k < 6) xbrz(art, 2 * k) else xbrz(Bitmap.createBitmap(xbrz(art, 6), 240, 360, Bitmap.Config.ARGB_8888), 2)
            assertArrayEquals("blocks of $k", expected, pixels(made.bitmap))
        }
        assertArrayEquals(xbrz(art, 4), pixels((upscale(file(art), four) as Upscaled.Made).bitmap))
        assertTrue(opens.isEmpty())
    }

    @Test
    fun aJpegPageIsScaledPixelByPixel() {
        val jpeg = file(blown(art(40, 60), 4), Bitmap.CompressFormat.JPEG, 60)
        val decoded = Decoders.decode(jpeg, Target())
        assertEquals(PixelArt.Cells(1), PixelArt.cells(decoded))
        assertArrayEquals(xbrz(decoded, 2), pixels((upscale(jpeg, two) as Upscaled.Made).bitmap))
    }

    @Test
    fun aResultPastTheOutputCapFollowsTheRulesOfEveryUpscaler() {
        val art = art(40, 60)
        val png = file(art)
        // 4x is 38,400 pixels, 2x 9,600.
        limited(10_000)
        assertArrayEquals("its 2x", xbrz(art, 2), pixels((upscale(png, four) as Upscaled.Made).bitmap))
        limited(9_000)
        assertEquals(Fallback.TOO_LARGE, (upscale(png, four) as Upscaled.Kept).why)
        val shrunk = (upscale(png, two, over = Oversize.Main) as Upscaled.Made).bitmap
        assertTrue("${shrunk.width} x ${shrunk.height}", shrunk.width * shrunk.height in 8_700..9_000)
        assertTrue(opens.isEmpty())
    }

    @Test
    fun itAndACatalogModelStandInForEachOther() {
        install(lsdir)
        install(waifu2x)
        val art = art(40, 60)
        limited(10_000)
        assertArrayEquals("xBRZ in place of the 4x", xbrz(art, 2), pixels((upscale(file(art), lsdir, over = Oversize.TwoX(two)) as Upscaled.Made).bitmap))
        // 4x and 2x of 41 x 61 pass 10,000 pixels: the fallback's output is reduced.
        opens.clear()
        val made = upscale(file(art(41, 61)), four, over = Oversize.TwoX(waifu2x)) as Upscaled.Made
        assertTrue(made.bitmap.width * made.bitmap.height <= 10_000)
        assertEquals(listOf(waifu2x.bin.name), opens)
        // In the reader too.
        prefs.setAiModel(AiStep.UPSCALE, lsdir.id)
        prefs.setAiFallback(two.id)
        ai.refresh()
        assertArrayEquals(xbrz(art, 2), pixels((read(art, 80, 120) as AiOutcome.Done).bitmap))
    }

    @Test
    fun whyAPageIsNotMadeIsTold() {
        val clear = page(40, 60) { x, y -> if (x == y) 0x40FF0000 else -1 }
        assertEquals(Fallback.TRANSLUCENT, (upscale(file(clear), two) as Upscaled.Kept).why)
        assertEquals(Fallback.TRANSLUCENT, (read(clear, 80, 120) as AiOutcome.Skipped).why)
        assertThrows(CancellationException::class.java) { upscale(file(art(40, 60)), two) { true } }
        stop = Fallback.PAUSED
        assertTrue(upscale(file(art(40, 60)), two) is Upscaled.Paused)
        assertEquals(AiOutcome.Later, read(art(40, 60), 80, 120))
    }
}
