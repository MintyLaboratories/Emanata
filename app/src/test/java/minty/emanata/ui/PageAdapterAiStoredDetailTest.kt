package minty.emanata.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.view.View
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import minty.emanata.ai.AiStep
import minty.emanata.ai.FakeModel
import minty.emanata.ai.FakeRuntime
import minty.emanata.ai.ModelCatalog
import minty.emanata.ai.ModelStore
import minty.emanata.ai.PngPageCodec
import minty.emanata.ai.ProcessedStore
import minty.emanata.ai.ReaderAi
import minty.emanata.data.Prefs
import minty.emanata.reader.BitmapDetail
import minty.emanata.reader.PageDetail
import minty.emanata.reader.PageSource
import minty.emanata.reader.Region
import minty.emanata.reader.Target
import minty.emanata.testing.awaitUntil
import minty.emanata.testing.idleUntil
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/** The reader's own AI ([ReaderAi]) and disk store behind a reader: a book zoomed in keeps its pages' model outputs on disk, and a page read back from disk zooms from it with no model run. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PageAdapterAiStoredDetailTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val context get() = ApplicationProvider.getApplicationContext<Application>()
    private val plain = Color.rgb(40, 90, 160)

    /** What the stand-in model adds to the red of every pixel. */
    private val tint = 120
    private val processed = Color.rgb(40 + tint, 90, 160)

    private lateinit var prefs: Prefs
    private lateinit var models: ModelStore
    private lateinit var pages: File

    @Before
    fun setUp() {
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        prefs = Prefs(context)
        prefs.aiEnabled = true
        // The upscaler alone: its pages are PNGs, which no artifact removal needs.
        prefs.setAiModel(AiStep.ARTIFACTS, null)
        models = ModelStore(tmp.newFolder("models"))
        val upscale = ModelCatalog.byId(ModelCatalog.DEFAULT_UPSCALE)!!
        for (f in upscale.files) {
            models.dir(upscale).mkdirs()
            RandomAccessFile(File(models.dir(upscale), f.name), "rw").use { it.setLength(f.bytes) }
            File(models.dir(upscale), f.name + ModelStore.STAMP).writeText(f.sha256)
        }
        pages = tmp.newFolder("ai-pages")
    }

    /** A book of 30 x 45 pages, a plain color, counting the plain details loaded for zooms. */
    private class Book : PageSource {
        val detailLoads = AtomicInteger()
        override val pageCount = 3
        override val bookKey = "id:00000000000000aa"

        override fun pageSize(index: Int) = intArrayOf(30, 45)

        override fun pageName(index: Int) = "p$index.png"

        override fun loadPage(index: Int, target: Target): Bitmap {
            val plan = target.plan(30.0, 45.0)
            return Bitmap.createBitmap(plan.width, plan.height, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(40, 90, 160)) }
        }

        override fun loadDetail(index: Int, target: Target, maxBytes: Long): PageDetail {
            detailLoads.incrementAndGet()
            return BitmapDetail(Bitmap.createBitmap(30, 45, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(40, 90, 160)) })
        }

        override fun close() {}
    }

    /** A reader's AI as the app makes one, on a store of [pages], its model tinting every pixel; [runs] counts the model's tiles. */
    private fun readerAi(runs: AtomicInteger, store: ProcessedStore = ProcessedStore(pages, PngPageCodec, Executor { it.run() })): ReaderAi = ReaderAi(
        prefs, { null }, models, store,
        FakeRuntime(make = { onGpu, _ -> FakeModel(onGpu = onGpu, tint = tint, onRun = { runs.incrementAndGet() }) }),
        { null }, {}, threads = 2
    )

    private fun near(a: Int, b: Int): Boolean =
        abs(Color.red(a) - Color.red(b)) <= 2 && abs(Color.green(a) - Color.green(b)) <= 2 && abs(Color.blue(a) - Color.blue(b)) <= 2

    private fun middle(b: Bitmap?): Int? = b?.getPixel(b.width / 2, b.height / 2)

    private fun RecyclerView.layOut(w: Int, h: Int) {
        measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
        layout(0, 0, w, h)
    }

    private fun image(rv: RecyclerView, item: Int = 0): ZoomImageView? = (rv.findViewHolderForAdapterPosition(item) as? PageAdapter.PageHolder)?.images?.get(0)

    private fun shownColor(rv: RecyclerView, item: Int = 0): Int? = middle((image(rv, item)?.drawable as? BitmapDrawable)?.bitmap)

    /** Opens [book] in a reader at 60 x 90 processed by [ai], until page 0 shows processed. */
    private fun open(book: Book, ai: ReaderAi): Pair<PageAdapter, RecyclerView> {
        val adapter = PageAdapter(
            source = book, mode = PageAdapter.Mode.PAGED, onTap = { _, _ -> }, doubleTapZoom = true, twoPage = false, preload = 1, enhancer = ai
        )
        val rv = RecyclerView(context).apply {
            layoutManager = LinearLayoutManager(context, LinearLayoutManager.HORIZONTAL, false)
            itemAnimator = null
            this.adapter = adapter
            layOut(60, 90)
        }
        idleUntil("page 0 shown plain") { shownColor(rv) == plain }
        adapter.reading(0)
        idleUntil("page 0 shown processed") { shownColor(rv)?.let { near(it, processed) } == true }
        return adapter to rv
    }

    /** The middle of a tile rendered for a zoom on page [item], as its view asks for one. */
    private fun tileColor(rv: RecyclerView, item: Int = 0): Int {
        var tile: Bitmap? = null
        image(rv, item)!!.detailSource!!.render(Region(0.25, 0.25, 0.5, 0.5), 60, 90) { tile = it }
        idleUntil("the tile") { tile != null }
        return middle(tile)!!
    }

    @Test
    fun theOutputsOnDiskNearestThePageReadAreKeptLongest() {
        // Room for two outputs of a plain color, a block each, and the pages.
        val store = ProcessedStore(pages, PngPageCodec, Executor { it.run() }, maxBytes = 22_000)
        val ai = readerAi(AtomicInteger(), store)
        val book = Book()
        val (adapter, rv) = open(book, ai)
        rv.scrollToPosition(1)
        rv.layOut(60, 90)
        adapter.reading(1)
        // Shown processed: each page's run is over, its output held for a zoom, not only its page on disk.
        idleUntil("pages 0 to 2 processed") { adapter.processedOf(adapter.decoded(book)).map { it.page }.toSet() == setOf(0, 1, 2) }
        assertEquals(3, pages.listFiles().orEmpty().count { it.isFile && it !in details() })
        assertEquals(0, details().size)
        // Zoomed at page 1: its output is written first, then pages 0 and 2.
        tileColor(rv, 1)
        val kept = { (0..2).filter { i -> details().any { it.name.contains(".$i" + ProcessedStore.DETAIL_MARK + ".") } } }
        idleUntil("two outputs on disk") { kept().size == 2 }
        assertEquals("the one written first stays: it is the page read", listOf(1, 2), kept())
        adapter.release()
        ai.close()
    }

    private fun details(): List<File> = pages.listFiles().orEmpty().filter { it.name.contains(ProcessedStore.DETAIL_MARK + ".") }

    @Test
    fun aBookZoomedInKeepsItsOutputsOnDiskAndAPageReadBackZoomsFromItWithNoModelRun() {
        val made = AtomicInteger()
        val first = readerAi(made)
        val book = Book()
        val (adapter, rv) = open(book, first)
        awaitUntil("pages 0 and 1 made") { pages.listFiles().orEmpty().count { it.isFile && it !in details() } == 2 }
        assertTrue(made.get() > 0)
        assertEquals("a book never zoomed in keeps no output on disk", 0, details().size)
        // Zoomed in: the outputs held are written, and those made from now on.
        tileColor(rv)
        awaitUntil("both pages' outputs on disk") { details().size == 2 }
        adapter.release()
        first.close()

        // The book opened again, as after a restart: a new reader and AI on the same disk.
        val runs = AtomicInteger()
        val again = readerAi(runs)
        val reopened = Book()
        val (adapter2, rv2) = open(reopened, again)
        assertTrue("the zoom draws the model's output", near(tileColor(rv2), processed))
        assertEquals("no plain page loaded for the zoom", 0, reopened.detailLoads.get())
        assertEquals("no model ran", 0, runs.get())
        adapter2.release()
        again.close()
    }
}
