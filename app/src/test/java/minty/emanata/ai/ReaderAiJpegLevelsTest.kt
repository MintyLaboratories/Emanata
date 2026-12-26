package minty.emanata.ai

import android.app.Application
import android.graphics.Bitmap
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import minty.emanata.data.BookId
import minty.emanata.data.Prefs
import minty.emanata.reader.Decoders
import minty.emanata.reader.PageSource
import minty.emanata.reader.Target
import minty.emanata.testing.CompactedPage
import minty.emanata.testing.awaitJob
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
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.Executor

/**
 * The reader's AI with Artifact removal on waifu2x vgg_7 art by JPEG quality: each page runs the
 * level its file's quality calls for, from the set's own folder; a stand-in model runs for it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ReaderAiJpegLevelsTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @get:Rule
    internal val compacted = CompactedPage()

    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val auto = ModelCatalog.VGG7_AUTO
    private lateinit var prefs: Prefs
    private lateinit var models: ModelStore
    private lateinit var ai: ReaderAi
    private val downloads = ArrayList<String>()

    /** The weights file of each open, in order, and the models opened. */
    private val opens = ArrayList<File>()
    private val opened = ArrayList<FakeModel>()

    /** When set, no model opens. */
    private var refuse = false

    /** Opens a 1x stand-in for any files, noting which. */
    private val runtime = object : InferenceRuntime {
        override val available = true

        override fun gpu(): GpuInfo? = null

        override fun open(files: ModelFiles, gpu: Boolean, threads: Int, fp16: Boolean): TileModel? {
            if (gpu || refuse) return null
            opens += files.bin
            return FakeModel(scale = 1, onGpu = false).also { opened += it }
        }
    }

    private val art = DeJpegTest.art()
    private val png = ByteArrayOutputStream().also { art.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()

    @Before
    fun setUp() {
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        prefs = Prefs(context)
        prefs.aiEnabled = true
        prefs.setAiModel(AiStep.ARTIFACTS, auto.id)
        prefs.setAiModel(AiStep.UPSCALE, null)
        models = ModelStore(tmp.newFolder("models"))
        ai = ReaderAi(
            prefs, { null }, models, ProcessedStore(tmp.newFolder(), PngPageCodec, Executor { it.run() }), runtime,
            { null }, { downloads += it.id }, threads = 2
        )
    }

    @After
    fun tearDown() = ai.close()

    /** A book whose pages are the files [pages], decoded as the reader decodes them. */
    private class Book(val pages: List<ByteArray>) : PageSource {
        override val pageCount get() = pages.size
        override val bookKey = "id:${BookId(0x5b).hex}"

        override fun pageSize(index: Int) = intArrayOf(DeJpegTest.W, DeJpegTest.H)

        override fun pageName(index: Int) = "p$index"

        override fun pageBytes(index: Int): ByteArray = pages[index]

        override fun loadPage(index: Int, target: Target): Bitmap = Decoders.decode(pages[index], target)

        override fun close() {}
    }

    private val target = Target(DeJpegTest.W, DeJpegTest.H)

    /** [auto]'s files in place in its folder, as a finished download leaves them. */
    private fun install() {
        models.dir(auto).mkdirs()
        for (f in auto.files) {
            RandomAccessFile(File(models.dir(auto), f.name), "rw").use { it.setLength(f.bytes) }
            File(models.dir(auto), f.name + ModelStore.STAMP).writeText(f.sha256)
        }
    }

    private fun enhance(book: PageSource, index: Int) = ai.enhance(book, index, target, DeJpegTest.W, DeJpegTest.H) { false }

    private fun drain(what: String) = awaitJob(what, CoroutineScope(ai.worker).launch {})

    @Test
    fun eachPageRunsTheLevelOfItsQualityFromTheSetsFolder() {
        install()
        val book = Book(listOf(DeJpegTest.jpeg(art, 90), DeJpegTest.jpeg(art, 50), png, DeJpegTest.jpeg(art, 70), DeJpegTest.jpeg(art, 20)))
        val levels = ArrayList<String>()
        for (i in 0 until book.pageCount) {
            val done = enhance(book, i)
            assertTrue("page $i: $done", done is AiOutcome.Done)
            levels += opens.last().name
        }
        assertEquals(listOf(0, 2, 1, 1, 3).map { "waifu2x-vgg7-art-noise$it.bin" }, levels)
        // Each level opens once, from the set's own folder; nothing downloads.
        assertEquals(listOf(0, 2, 1, 3).map { "waifu2x-vgg7-art-noise$it.bin" }, opens.map { it.name }.distinct())
        assertTrue(opens.all { it.parentFile == models.dir(auto) })
        assertEquals(emptyList<String>(), downloads)
        // The stand-in's output shows: the page is the model's.
        val plain = Decoders.decode(book.pages[2], Target())
        val shown = (enhance(book, 2) as AiOutcome.Done).bitmap
        assertFalse(plain.sameAs(shown))
    }

    @Test
    fun aCompactedPageRunsTheLevelOfTheJpegItHolds() {
        val book = object : PageSource by Book(listOf(compacted.jxl, compacted.without, compacted.jpeg)) {
            override fun pageSize(index: Int) = intArrayOf(CompactedPage.W, CompactedPage.H)
        }
        fun made(index: Int) = ai.enhance(book, index, Target(CompactedPage.W, CompactedPage.H), CompactedPage.W, CompactedPage.H) { false }
        assertEquals(AiOutcome.Later, made(0))
        assertEquals("not rebuilt while the levels are missing", 0, compacted.rebuilds.get())
        install()
        val levels = (0..2).map { i ->
            assertTrue("page $i", made(i) is AiOutcome.Done)
            opens.last().name
        }
        assertEquals(listOf(2, 1, 2).map { "waifu2x-vgg7-art-noise$it.bin" }, listOf(levels[0], levels[1], opens.first().name))
        assertEquals("the JPEG page runs the level open already", 2, opens.size)
        assertEquals(1, compacted.rebuilds.get())
    }

    @Test
    fun artifactRemovalRunsItOnlyOnceChosen() {
        assertEquals("a pick stays", auto.id, Prefs(context).aiModel(AiStep.ARTIFACTS))
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        for (kind in ChainKind.entries) {
            assertNull(Prefs(context).aiModel(AiStep.ARTIFACTS, kind))
            assertTrue(AiPicks.of(Prefs(context), kind).models.none { it.step == AiStep.ARTIFACTS })
        }
        for (m in Models.forStep(AiStep.ARTIFACTS)) assertFalse(m.id, ModelCatalog.isDefault(m.id))
    }

    @Test
    fun theSetDownloadsAsOneBeforeAnyLevelRuns() {
        val out = enhance(Book(listOf(DeJpegTest.jpeg(art, 50))), 0)
        assertEquals(AiOutcome.Later, out)
        assertEquals(listOf(auto.id), downloads)
        assertTrue(opens.isEmpty())
        assertFalse(models.installed(auto))
        install()
        assertTrue(models.installed(auto))
        // A level's own folder stays empty: its files are the set's.
        assertFalse(models.installed(auto.levels[2]))
        assertEquals(File(models.dir(auto), "waifu2x-vgg7-art-noise2.param"), models.files(auto, auto.levels[2])!!.param)
    }

    @Test
    fun aLevelThatDoesNotOpenIsTheSetsRefusal() {
        install()
        refuse = true
        assertNull(ai.refusal(auto.id))
        val out = enhance(Book(listOf(DeJpegTest.jpeg(art, 50))), 0)
        assertEquals(Fallback.UNOPENED, (out as AiOutcome.Skipped).why)
        assertEquals(ModelRefusal.NOT_LOADED, ai.refusal(auto.id))
    }

    @Test
    fun keepingTheSetKeepsItsLevelsOpen() {
        install()
        val book = Book(listOf(DeJpegTest.jpeg(art, 50), DeJpegTest.jpeg(art, 50)))
        assertTrue(enhance(book, 0) is AiOutcome.Done)
        val model = opened.last()
        ai.closeModels(keep = setOf(auto.id))
        drain("the closes")
        assertFalse(model.closed)
        val count = opens.size
        assertTrue(enhance(book, 1) is AiOutcome.Done)
        assertEquals("not opened again", count, opens.size)
        ai.closeModels(keep = setOf("another"))
        drain("the closes")
        assertTrue(model.closed)
    }
}
