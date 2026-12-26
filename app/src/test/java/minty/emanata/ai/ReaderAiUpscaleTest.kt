package minty.emanata.ai

import android.app.Application
import android.graphics.Bitmap
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import minty.emanata.data.BookId
import minty.emanata.data.Prefs
import minty.emanata.reader.Decoders
import minty.emanata.reader.PageSource
import minty.emanata.reader.Region
import minty.emanata.reader.Target
import minty.emanata.testing.CompactedPage
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import kotlin.random.Random

/** Pages of a book made anew ([ReaderAi.upscale]): the models' whole output, as the reader's own chain makes it, by the output cap's rules. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ReaderAiUpscaleTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @get:Rule
    internal val compacted = CompactedPage()

    private val context = ApplicationProvider.getApplicationContext<Application>()
    private lateinit var prefs: Prefs
    private lateinit var models: ModelStore
    private lateinit var ai: ReaderAi
    private lateinit var kept: File
    private var stop: Fallback? = null
    private var now = 0L
    private val downloads = ArrayList<String>()

    /** The files opened, in order. */
    private val opens = ArrayList<String>()

    /** Milliseconds a run takes, and whether runs fail. */
    private var runMs = 0L
    private var failing = false

    private val two = ModelCatalog.byId(ModelCatalog.DEFAULT_UPSCALE)!!
    private val four = ModelCatalog.byId("opencomic-ai-upscale-4x-compact-v2")!!
    private val clean = ModelCatalog.forStep(AiStep.ARTIFACTS).first { it.scale == 1 }

    /** A stand-in of each catalog model's own scale. */
    private val runtime = object : InferenceRuntime {
        override val available = true

        override fun gpu(): GpuInfo? = null

        override fun open(files: ModelFiles, gpu: Boolean, threads: Int, fp16: Boolean): TileModel? {
            if (gpu) return null
            opens += files.bin.name
            val scale = (ModelCatalog.all + ModelCatalog.jpegLevels.flatMap { it.levels }).first { m -> m.files.any { it.name == files.bin.name } }.scale
            val inner = FakeModel(scale = scale, reach = 1, onGpu = false, onRun = { now += runMs })
            return object : TileModel by inner {
                override fun run(src: Bitmap, input: Box, dst: Bitmap?, crop: Box?, dx: Int, dy: Int): Dims? =
                    if (failing) null else inner.run(src, input, dst, crop, dx, dy)
            }
        }
    }

    @Before
    fun setUp() {
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        prefs = Prefs(context)
        prefs.aiEnabled = true
        models = ModelStore(tmp.newFolder("models"))
        kept = tmp.newFolder("kept")
        ai = reader()
    }

    @After
    fun tearDown() = ai.close()

    private fun reader(limits: PageLimits = PageLimits(), picks: AiPicks? = null) = ReaderAi(
        prefs, { picks }, models, ProcessedStore(kept, PngPageCodec, Executor { it.run() }), runtime,
        { stop }, { downloads += it.id }, threads = 2, limits = limits, clock = { now }
    )

    private fun install(m: FileSet) {
        models.dir(m).mkdirs()
        for (f in m.files) {
            RandomAccessFile(File(models.dir(m), f.name), "rw").use { it.setLength(f.bytes) }
            File(models.dir(m), f.name + ModelStore.STAMP).writeText(f.sha256)
        }
    }

    /** A PNG page of reddish noise: noise of every color passes for gray. */
    private fun png(w: Int, h: Int, alpha: Int = 0xFF): ByteArray {
        val r = Random(w + h)
        val px = IntArray(w * h) { (alpha shl 24) or 0x800000 or (r.nextInt(1 shl 24) and 0xFF3F3F) }
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { setPixels(px, 0, w, 0, 0, w, h) }
        return ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
    }

    private fun upscale(page: ByteArray, chain: UpscaleChain, canceled: () -> Boolean = { false }) = ai.upscale(page, chain, { false }, canceled)

    private fun pixels(b: Bitmap) = IntArray(b.width * b.height).also { b.getPixels(it, 0, b.width, 0, 0, b.width, b.height) }

    @Test
    fun aPageComesOutExactlyTheModelsTimesLargerAndNothingIsKeptOnDisk() {
        install(two)
        val page = png(60, 90)
        val made = upscale(page, UpscaleChain(listOf(two))) as Upscaled.Made
        assertEquals(120, made.bitmap.width)
        assertEquals(180, made.bitmap.height)
        assertArrayEquals(FakeModel.reference(Decoders.decode(page, Target()), 2, 1), pixels(made.bitmap))
        assertFalse(made.gray)
        val sides = Decoders.sidesOf(Decoders.decode(page, Target()))!!
        assertArrayEquals("the page's own, not the new one's", sides.left.outer, made.sides!!.left.outer, 0f)
        assertArrayEquals(sides.right.outer, made.sides.right.outer, 0f)
        assertTrue("no processed page kept", kept.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun aPageTellsHowLongItsModelsTook() {
        install(two)
        runMs = 700
        var holds = 3
        // Held for a reader three times, ten seconds each.
        val made = ai.upscale(png(60, 90), UpscaleChain(listOf(two)), { (holds-- > 0).also { if (it) now += 10_000 } }, { false }) as Upscaled.Made
        assertTrue("held", holds < 0)
        assertTrue("${made.ms}", made.ms in 700L..9_999L)
    }

    /** What the reader's own chain of [picks] makes of [page] at full size: its zoom detail. */
    private fun asRead(page: ByteArray, picks: AiPicks, w: Int, h: Int, scale: Int): IntArray {
        val book = object : PageSource {
            override val pageCount = 1
            override val bookKey = "id:${BookId(0x71).hex}"
            override fun pageSize(index: Int) = intArrayOf(w, h)
            override fun pageBytes(index: Int) = page
            override fun loadPage(index: Int, target: Target) = Decoders.decode(page, target)
            override fun close() {}
        }
        val reader = reader(picks = picks)
        try {
            val out = reader.enhance(book, 0, Target(w * 2, h * 2), w * 2, h * 2, detailBytes = Long.MAX_VALUE) { false } as AiOutcome.Done
            return pixels(out.detail!!.render(Region(0.0, 0.0, 1.0, 1.0), w * scale, h * scale, false)).also { out.detail!!.release() }
        } finally {
            reader.close()
        }
    }

    @Test
    fun jpegFiltersAndModelsInLevelsRunAsTheyDoInTheReader() {
        val auto = ModelCatalog.VGG7_AUTO
        install(auto)
        install(two)
        val filter = BuiltInModels.forStep(AiStep.ARTIFACTS).first { it.jpegOnly }
        val page = DeJpegTest.jpeg(DeJpegTest.art(), 50)
        val (w, h) = DeJpegTest.W to DeJpegTest.H
        for (first in listOf(auto, filter)) {
            opens.clear()
            val picks = AiPicks.NONE.with(AiStep.ARTIFACTS, first.id).with(AiStep.UPSCALE, two.id)
            val read = asRead(page, picks, w, h, 2)
            val asRead = opens.toList()
            opens.clear()
            val made = upscale(page, UpscaleChain(listOf(first, two))) as Upscaled.Made
            assertArrayEquals(first.id, read, pixels(made.bitmap))
            assertEquals("the same level", asRead, opens)
            val plain = upscale(page, UpscaleChain(listOf(two))) as Upscaled.Made
            assertFalse("${first.id} ran", pixels(plain.bitmap).contentEquals(pixels(made.bitmap)))
            ai.close()
            ai = reader()
        }
    }

    @Test
    fun aCompactedPageIsMadeAsItsJpegIs() {
        val auto = ModelCatalog.VGG7_AUTO
        install(auto)
        install(two)
        upscale(compacted.jxl, UpscaleChain(listOf(auto, two))) as Upscaled.Made
        assertEquals("the level of quality 50", auto.levels[2].bin.name, opens.first())
        val cleaned = DeJpeg.filter(compacted.pixels, JpegTables.parse(compacted.jpeg)!!, gray = false, variant = DeJpeg.Variant.HALF)!!
        val quick = UpscaleChain(listOf(BuiltInModels.QUICK, two))
        assertArrayEquals(FakeModel.reference(cleaned, 2, 1), pixels((upscale(compacted.jxl, quick) as Upscaled.Made).bitmap))
        assertEquals(2, compacted.rebuilds.get())
        // No JPEG inside, or one that can't be rebuilt: the models after the filter alone.
        val plain = FakeModel.reference(compacted.pixels, 2, 1)
        assertArrayEquals(plain, pixels((upscale(compacted.without, quick) as Upscaled.Made).bitmap))
        compacted.rebuild = { null }
        assertArrayEquals(plain, pixels((upscale(compacted.jxl, quick) as Upscaled.Made).bitmap))
        var canceled = false
        compacted.rebuild = { p -> compacted.held(p).also { canceled = true } }
        assertThrows(CancellationException::class.java) { upscale(compacted.jxl, quick) { canceled } }
    }

    @Test
    fun aJpegFilterLeavesAPageOfAnotherFormatToTheModelsAfterIt() {
        install(two)
        val filter = BuiltInModels.forStep(AiStep.ARTIFACTS).first { it.jpegOnly }
        val page = png(60, 90)
        val made = upscale(page, UpscaleChain(listOf(filter, two))) as Upscaled.Made
        assertArrayEquals(FakeModel.reference(Decoders.decode(page, Target()), 2, 1), pixels(made.bitmap))
    }

    @Test
    fun aResultPastTheOutputCapFollowsItsRulesAndElseThePageIsKept() {
        for (m in listOf(two, four, clean)) install(m)
        val half = ModelCatalog.twoX(four)!!
        install(half)
        ai.close()
        // 60 x 90 at 2x is 21600 pixels, at 4x 86400.
        ai = reader(limits = PageLimits(maxOutputPixels = 30_000))
        val page = png(60, 90)
        val stepped = upscale(page, UpscaleChain(listOf(four))) as Upscaled.Made
        assertEquals("the same network's 2x", 120, stepped.bitmap.width)
        assertTrue(half.bin.name in opens)
        opens.clear()
        ai.close()
        ai = reader(limits = PageLimits(maxOutputPixels = 20_000))
        // Its cleanup alone would run: kept as it is all the same, no model opened.
        val none = upscale(page, UpscaleChain(listOf(clean, two)))
        assertEquals(Fallback.TOO_LARGE, (none as Upscaled.Kept).why)
        assertTrue(opens.isEmpty())
        val main = upscale(page, UpscaleChain(listOf(two), Oversize.Main)) as Upscaled.Made
        assertTrue(main.bitmap.width.toLong() * main.bitmap.height in 19_000..20_000)
    }

    @Test
    fun aPageTakingTenMinutesIsNotCutShort() {
        install(two)
        upscale(png(30, 45), UpscaleChain(listOf(two)))
        runMs = 10 * 60_000L
        assertTrue(upscale(png(30, 45), UpscaleChain(listOf(two))) is Upscaled.Made)
        assertTrue("past the reader's limit", now >= 10 * 60_000L)
    }

    @Test
    fun whyAPageIsNotMadeIsTold() {
        val chain = UpscaleChain(listOf(two))
        assertEquals(listOf(two.id), (upscale(png(60, 90), chain) as Upscaled.Missing).models.map { it.id })
        assertEquals("the job downloads nothing by itself", emptyList<String>(), downloads)
        install(two)
        assertEquals(Fallback.TRANSLUCENT, (upscale(png(60, 90, alpha = 0x80), chain) as Upscaled.Kept).why)
        assertEquals(Fallback.UNREADABLE, (upscale(ByteArray(50) { 3 }, chain) as Upscaled.Kept).why)
        val cut = png(60, 90).let { it.copyOf(it.size / 2) }
        assertTrue("half a page is no page", upscale(cut, chain) is Upscaled.Kept)
        stop = Fallback.PAUSED
        assertTrue(upscale(png(60, 90), chain) is Upscaled.Paused)
        stop = null
        assertThrows(CancellationException::class.java) { upscale(png(60, 90), chain) { true } }
        failing = true
        assertEquals(Fallback.FAILED, (upscale(png(60, 90), chain) as Upscaled.Failed).why)
        failing = false
        assertTrue(upscale(png(60, 90), chain) is Upscaled.Made)
    }

    @Test
    fun aChainIsNamedByItsModelsFilesAndItsFallback() {
        val chain = UpscaleChain(listOf(clean, two))
        assertTrue(chain.enlarges)
        assertFalse(UpscaleChain(listOf(clean)).enlarges)
        assertEquals(2, chain.scale)
        val signatures = listOf(chain, UpscaleChain(listOf(two)), chain.copy(over = Oversize.Main), chain.copy(over = Oversize.TwoX(two))).map { it.signature }
        assertEquals(4, signatures.toSet().size)
        // From picks, with the fallback set for that kind of book.
        prefs.setAiFallback(two.id, ChainKind.MANGA)
        val picks = AiPicks.NONE.with(AiStep.ARTIFACTS, clean.id).with(AiStep.UPSCALE, two.id)
        assertEquals(chain.copy(over = Oversize.TwoX(two)), UpscaleChain.of(prefs, picks, ChainKind.MANGA))
        assertEquals(chain, UpscaleChain.of(prefs, picks, ChainKind.OTHER))
        // Pages over about 8.4 megapixels stay as they are, with nothing chosen in place.
        assertTrue(chain.enlarges(2000, 3000))
        assertFalse(chain.enlarges(3000, 4200))
        assertTrue(chain.copy(over = Oversize.Main).enlarges(3000, 4200))
    }

    @Test
    fun aPageItsTwoXStandInRunsNeedsAndOpensNotTheMainUpscaler() {
        val half = ModelCatalog.twoX(four)!!
        install(half)
        ai.close()
        ai = reader(limits = PageLimits(maxOutputPixels = 30_000))
        val made = upscale(png(60, 90), UpscaleChain(listOf(four))) as Upscaled.Made
        assertEquals(120, made.bitmap.width)
        assertEquals(listOf(half.bin.name), opens)
        // A page the upscaler itself runs still needs it.
        assertEquals(listOf(four.id), (upscale(png(30, 45), UpscaleChain(listOf(four))) as Upscaled.Missing).models.map { it.id })
    }
}
