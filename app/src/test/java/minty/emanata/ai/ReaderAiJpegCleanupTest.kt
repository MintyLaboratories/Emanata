package minty.emanata.ai

import android.app.Application
import android.graphics.Bitmap
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import minty.emanata.data.BookId
import minty.emanata.data.Prefs
import minty.emanata.reader.Decoders
import minty.emanata.reader.PageSource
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
import java.util.concurrent.atomic.AtomicInteger

/** The reader's AI with the light de-JPEG filter at Artifact removal: JPEG pages and the JPEGs in JPEG XL pages cleaned, other pages skipping it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ReaderAiJpegCleanupTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @get:Rule
    internal val compacted = CompactedPage()

    private val context = ApplicationProvider.getApplicationContext<Application>()
    private lateinit var prefs: Prefs
    private lateinit var models: ModelStore
    private lateinit var ai: ReaderAi
    private val downloads = ArrayList<String>()
    private var stop: Fallback? = null
    private val runtime = FakeRuntime()

    private val clean = DeJpegTest.art()
    private val jpeg = DeJpegTest.jpeg(clean, 50)
    private val png = ByteArrayOutputStream().also { clean.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()

    @Before
    fun setUp() {
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        prefs = Prefs(context)
        prefs.aiEnabled = true
        prefs.setAiModel(AiStep.ARTIFACTS, BuiltInModels.QUICK.id)
        models = ModelStore(tmp.newFolder("models"))
        ai = ReaderAi(
            prefs, { null }, models, ProcessedStore(tmp.newFolder(), PngPageCodec, Executor { it.run() }), runtime,
            { stop }, { downloads += it.id }, threads = 2
        )
    }

    @After
    fun tearDown() = ai.close()

    /** A book whose pages are the files [pages], decoded as the reader decodes them, counting decodes. */
    private class Book(val pages: List<ByteArray>) : PageSource {
        val loads = AtomicInteger()
        override val pageCount get() = pages.size
        override val bookKey = "id:${BookId(0x5a).hex}"

        override fun pageSize(index: Int) = intArrayOf(DeJpegTest.W, DeJpegTest.H)

        override fun pageName(index: Int) = "p$index"

        override fun pageBytes(index: Int): ByteArray = pages[index]

        override fun loadPage(index: Int, target: Target): Bitmap {
            loads.incrementAndGet()
            return Decoders.decode(pages[index], target)
        }

        override fun close() {}
    }

    /** The page at its own size: shown above the cleanup handle. */
    private val target = Target(DeJpegTest.W, DeJpegTest.H)

    @Test
    fun artifactRemovalRunsTheFilterOnceChosen() {
        assertEquals(BuiltInModels.QUICK.id, prefs.aiModel(AiStep.ARTIFACTS))
        assertEquals(listOf(BuiltInModels.QUICK, ModelCatalog.byId(ModelCatalog.DEFAULT_UPSCALE)), AiChain.chosen(prefs))
        assertTrue("nothing to download", models.installed(BuiltInModels.QUICK))
    }

    @Test
    fun aJpegPageIsCleanedByTheChain() {
        prefs.setAiModel(AiStep.UPSCALE, null)
        val book = Book(listOf(jpeg))
        val done = ai.enhance(book, 0, target, DeJpegTest.W, DeJpegTest.H) { false } as AiOutcome.Done
        val plain = Decoders.decode(jpeg, Target())
        val before = DeJpegTest.psnr(clean, plain)
        val after = DeJpegTest.psnr(clean, done.bitmap)
        assertTrue("$before -> $after dB", after > before + DeJpegTest.MIN_GAIN)
        val chromaBefore = DeJpegTest.chromaPsnr(clean, plain)
        val chromaAfter = DeJpegTest.chromaPsnr(clean, done.bitmap)
        assertTrue("chroma: $chromaBefore -> $chromaAfter dB", chromaAfter > chromaBefore + DeJpegTest.CHROMA_GAIN)
        for ((name, at) in DeJpegTest.FILLS) {
            assertEquals("$name: hue", 0.0, DeJpegTest.angle(DeJpegTest.hue(clean, at), DeJpegTest.hue(done.bitmap, at)), DeJpegTest.MAX_HUE_TURN)
        }
    }

    @Test
    fun eachQuickFilterRunsItsOwnVariant() {
        prefs.setAiModel(AiStep.UPSCALE, null)
        val plain = Decoders.decode(jpeg, Target())
        val tables = JpegTables.parse(jpeg)!!
        val made = ArrayList<List<Int>>()
        for (m in BuiltInModels.forStep(AiStep.ARTIFACTS)) {
            // A pick changed: the reader reads the chain again, as the app has it do.
            prefs.setAiModel(AiStep.ARTIFACTS, m.id)
            ai.refresh()
            val book = Book(listOf(jpeg))
            assertEquals(listOf<AiModel>(m), ai.chainFor(book.bookKey))
            val done = ai.enhance(book, 0, target, DeJpegTest.W, DeJpegTest.H) { false } as AiOutcome.Done
            assertFalse(m.id, done.stored)
            val want = DeJpeg.filter(plain, tables, gray = false, variant = m.variant!!)!!
            assertArrayEquals(m.id, DeJpegTest.pixels(want), DeJpegTest.pixels(done.bitmap))
            made += DeJpegTest.pixels(done.bitmap).toList()
        }
        // Each filter's page is its own.
        assertEquals(3, made.size)
        assertEquals(made.size, made.distinct().size)
    }

    @Test
    fun aSavedPickOfTheOldSingleFilterIsEmanataQuickAndEachFilterKeysItsOwnPages() {
        prefs.setAiModel(AiStep.ARTIFACTS, "quick-jpeg-cleanup")
        assertEquals(BuiltInModels.QUICK, AiChain.chosen(prefs).first())
        assertEquals("Emanata Quick", BuiltInModels.QUICK.name)
        // Pages made while JPEG XL pages skipped the filters are made again; each filter's pages have a chain key of their own.
        assertEquals(listOf("builtin4", "builtin2", "builtin2"), listOf(BuiltInModels.QUICK, BuiltInModels.QUICK_MANGA, BuiltInModels.QUICK_STRONG).map { it.fingerprint })
        val keys = BuiltInModels.all.map { AiChain.signature(listOf(it)) }
        assertEquals(keys.distinct(), keys)
    }

    /** [Book] of pages of the size of [compacted]. */
    private fun small(vararg pages: ByteArray): Pair<Book, PageSource> {
        val book = Book(pages.toList())
        return book to object : PageSource by book {
            override fun pageSize(index: Int) = intArrayOf(CompactedPage.W, CompactedPage.H)
        }
    }

    private fun enhanceSmall(book: PageSource, index: Int = 0, canceled: () -> Boolean = { false }) =
        ai.enhance(book, index, Target(CompactedPage.W, CompactedPage.H), CompactedPage.W, CompactedPage.H, canceled = canceled)

    @Test
    fun aCompactedPageIsCleanedFromItsOwnPixelsOnce() {
        prefs.setAiModel(AiStep.UPSCALE, null)
        val (_, book) = small(compacted.jxl)
        stop = Fallback.PAUSED
        assertEquals(AiOutcome.Later, enhanceSmall(book))
        assertEquals("not rebuilt while paused", 0, compacted.rebuilds.get())
        stop = null
        val done = enhanceSmall(book) as AiOutcome.Done
        val want = DeJpeg.filter(compacted.pixels, JpegTables.parse(compacted.jpeg)!!, gray = false, variant = DeJpeg.Variant.HALF)!!
        assertArrayEquals(DeJpegTest.pixels(want), DeJpegTest.pixels(done.bitmap))
        assertFalse(done.bitmap.sameAs(compacted.pixels))
        assertEquals(1, compacted.rebuilds.get())
        assertTrue("kept", (enhanceSmall(book) as AiOutcome.Done).stored)
        assertEquals("rebuilt once", 1, compacted.rebuilds.get())
    }

    @Test
    fun eachPageOfAMixedBookIsJudgedByItsOwnFile() {
        prefs.setAiModel(AiStep.UPSCALE, null)
        val plain = ByteArrayOutputStream().also { compacted.pixels.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        val (loads, book) = small(compacted.jpeg, compacted.without, compacted.jxl, plain)
        val out = (0 until 4).map { enhanceSmall(book, it) }
        assertEquals(listOf(true, false, true, false), out.map { it is AiOutcome.Done })
        for (i in listOf(1, 3)) assertEquals("page $i", Fallback.UNNEEDED, (out[i] as AiOutcome.Skipped).why)
        assertEquals("the pages skipped are not decoded", 2, loads.loads.get())
        assertEquals("the others' JPEG is not asked for", 1, compacted.rebuilds.get())
    }

    @Test
    fun aCompactedPageWhoseJpegCannotBeRebuiltSkipsTheFilterOnly() {
        compacted.rebuild = { null }
        installUpscaler()
        val (loads, book) = small(compacted.jxl)
        assertEquals(Fallback.UNNEEDED, (enhanceSmall(book) as AiOutcome.Skipped).why)
        assertEquals("not decoded", 0, loads.loads.get())
        // Shown enlarged, the upscaler still runs on it.
        val (w, h) = CompactedPage.W * 2 to CompactedPage.H * 2
        assertTrue(ai.enhance(book, 0, Target(w, h), w, h) { false } is AiOutcome.Done)
    }

    @Test
    fun aPageOfFineStepsSkipsTheFilterUndecodedAsAJpegAndCompacted() {
        val fine = DeJpegTest.jpeg(compacted.pixels, 97)
        compacted.rebuild = { fine }
        installUpscaler()
        val (loads, book) = small(fine, compacted.jxl)
        for (i in 0..1) assertEquals("page $i", Fallback.UNNEEDED, (enhanceSmall(book, i) as AiOutcome.Skipped).why)
        assertEquals("not decoded", 0, loads.loads.get())
        // Shown enlarged, the upscaler still runs on them.
        val (w, h) = CompactedPage.W * 2 to CompactedPage.H * 2
        for (i in 0..1) assertTrue("page $i", ai.enhance(book, i, Target(w, h), w, h) { false } is AiOutcome.Done)
    }

    @Test
    fun aCompactedPageTurnedPastWhileItsJpegIsRebuiltIsNotDecoded() {
        prefs.setAiModel(AiStep.UPSCALE, null)
        var past = false
        compacted.rebuild = { p -> compacted.held(p).also { past = true } }
        val (loads, book) = small(compacted.jxl)
        assertThrows(CancellationException::class.java) { enhanceSmall(book) { past } }
        assertEquals(1, compacted.rebuilds.get())
        assertEquals(0, loads.loads.get())
        past = false
        compacted.rebuild = compacted::held
        assertTrue("made when it is read again", enhanceSmall(book) is AiOutcome.Done)
    }

    @Test
    fun aPageOfAnotherFormatSkipsTheFilterUndecoded() {
        prefs.setAiModel(AiStep.UPSCALE, null)
        val book = Book(listOf(png))
        val out = ai.enhance(book, 0, target, DeJpegTest.W, DeJpegTest.H) { false }
        assertEquals(Fallback.UNNEEDED, (out as AiOutcome.Skipped).why)
        assertEquals(0, book.loads.get())
    }

    @Test
    fun aPageOnlyTheFilterWouldRunOnIsSkippedWithoutDownloadingTheRestAndNotReadWhilePaused() {
        // The default upscaler, not downloaded, is not needed for a page shown at its own size.
        val reads = AtomicInteger()
        val book = object : PageSource by Book(listOf(png)) {
            override fun pageBytes(index: Int): ByteArray = png.also { reads.incrementAndGet() }
        }
        stop = Fallback.PAUSED
        assertEquals(AiOutcome.Later, ai.enhance(book, 0, target, DeJpegTest.W, DeJpegTest.H) { false })
        assertEquals("not read while paused", 0, reads.get())
        stop = null
        val out = ai.enhance(book, 0, target, DeJpegTest.W, DeJpegTest.H) { false }
        assertEquals(Fallback.UNNEEDED, (out as AiOutcome.Skipped).why)
        assertEquals(1, reads.get())
        assertEquals(emptyList<String>(), downloads)
    }

    @Test
    fun aJpegPageOnlyTheFilterRunsOnIsCleanedWithoutTheRestOfItsChain() {
        // The default upscaler is not downloaded, then downloaded: a page shown at its own size needs neither its files nor its memory.
        for (id in listOf(0, 1)) {
            if (id == 1) installUpscaler()
            val book = object : PageSource by Book(listOf(jpeg)) {
                override val bookKey = "id:${BookId(id.toLong()).hex}"
            }
            val out = ai.enhance(book, 0, target, DeJpegTest.W, DeJpegTest.H) { false }
            assertTrue("$out", out is AiOutcome.Done)
        }
        assertEquals(emptyList<String>(), downloads)
        assertEquals(emptySet<String>(), ai.started.value)
        assertTrue("not opened", runtime.asked.isEmpty())
    }

    /** Puts the default upscaler's files in place. */
    private fun installUpscaler() {
        val upscale = ModelCatalog.byId(ModelCatalog.DEFAULT_UPSCALE)!!
        for (f in upscale.files) {
            models.dir(upscale).mkdirs()
            RandomAccessFile(File(models.dir(upscale), f.name), "rw").use { it.setLength(f.bytes) }
            File(models.dir(upscale), f.name + ModelStore.STAMP).writeText(f.sha256)
        }
    }

    @Test
    fun aJpegPageOverEightMegapixelsIsStillFilteredAtFullSize() {
        prefs.setAiModel(AiStep.UPSCALE, null)
        val book = object : PageSource by Book(listOf(jpeg)) {
            override fun pageSize(index: Int) = intArrayOf(4000, 3000)
        }
        val out = ai.enhance(book, 0, Target(4000, 3000), 4000, 3000) { false }
        assertTrue("$out", out is AiOutcome.Done)
    }

    @Test
    fun theModelsAfterItStillRunOnAPageItSkips() {
        installUpscaler()
        val book = Book(listOf(png))
        val shown = Target(DeJpegTest.W * 2, DeJpegTest.H * 2)
        val out = ai.enhance(book, 0, shown, DeJpegTest.W * 2, DeJpegTest.H * 2) { false }
        assertTrue(out is AiOutcome.Done)
        assertEquals(1, book.loads.get())
    }

    @Test
    fun aJpegPageShownReducedAtFitShowsTheFilterOutputAtThatSize() {
        prefs.setAiModel(AiStep.UPSCALE, null)
        // Two thirds of its side: above the default cleanup handle, fewer pixels than the page.
        val fit = Target(DeJpegTest.W * 2 / 3, DeJpegTest.H * 2 / 3)
        val plain = Decoders.decode(jpeg, fit)
        val done = ai.enhance(Book(listOf(jpeg)), 0, fit, plain.width, plain.height) { false } as AiOutcome.Done
        assertEquals(plain.width, done.bitmap.width)
        assertEquals(plain.height, done.bitmap.height)
        // Against the clean page at the same size: the filter's output, not the plain decode, is what shows at fit.
        val ref = Decoders.decode(png, fit)
        val before = DeJpegTest.psnr(ref, plain)
        val after = DeJpegTest.psnr(ref, done.bitmap)
        assertTrue("$before -> $after dB", after > before)
    }
}
