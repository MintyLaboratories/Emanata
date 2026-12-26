package minty.emanata.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.os.Looper
import android.view.View
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import minty.emanata.ai.AiOutcome
import minty.emanata.ai.AiStep
import minty.emanata.ai.FakeModel
import minty.emanata.ai.FakeRuntime
import minty.emanata.ai.ModelCatalog
import minty.emanata.ai.ModelStore
import minty.emanata.ai.PageEnhancer
import minty.emanata.ai.PngPageCodec
import minty.emanata.ai.ProcessedStore
import minty.emanata.ai.ReaderAi
import minty.emanata.data.Prefs
import minty.emanata.reader.PageSource
import minty.emanata.reader.Target
import minty.emanata.testing.Waits
import minty.emanata.testing.awaitUntil
import minty.emanata.testing.idleUntil
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.RandomAccessFile
import java.util.Collections
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/** Pages kept on disk show beside the models: while one opens, and while tiles of another page run. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PageAdapterAiKeptPagesTest {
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

    /** Lets held models and reads go on; opened for good after each test. */
    private val gate = CountDownLatch(1)

    @Before
    fun setUp() {
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        prefs = Prefs(context)
        prefs.aiEnabled = true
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

    @After
    fun tearDown() = gate.countDown()

    /** A book of 30 x 45 pages, a plain color. */
    private inner class Book(override val pageCount: Int = 5) : PageSource {
        override val bookKey = "id:00000000000000aa"

        override fun pageSize(index: Int) = intArrayOf(30, 45)

        override fun pageName(index: Int) = "p$index.png"

        override fun loadPage(index: Int, target: Target): Bitmap {
            val plan = target.plan(30.0, 45.0)
            return Bitmap.createBitmap(plan.width, plan.height, Bitmap.Config.ARGB_8888).apply { eraseColor(plain) }
        }

        override fun close() {}
    }

    /** A reader's AI on the store in [pages], its model tinting every pixel; [onOpen] runs as the model opens, [onRun] at each of its tiles. */
    private fun readerAi(onOpen: () -> Unit = {}, onRun: () -> Unit = {}): ReaderAi = ReaderAi(
        prefs, { null }, models, ProcessedStore(pages, PngPageCodec, Executor { it.run() }),
        FakeRuntime(make = { onGpu, _ ->
            onOpen()
            FakeModel(onGpu = onGpu, tint = tint, onRun = { onRun() })
        }),
        { null }, {}, threads = 2
    )

    private fun holdHere() {
        gate.await(Waits.LIVENESS_MS, TimeUnit.MILLISECONDS)
    }

    private fun near(a: Int, b: Int): Boolean =
        abs(Color.red(a) - Color.red(b)) <= 2 && abs(Color.green(a) - Color.green(b)) <= 2 && abs(Color.blue(a) - Color.blue(b)) <= 2

    private fun RecyclerView.layOut(w: Int, h: Int) {
        measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
        layout(0, 0, w, h)
    }

    private fun shownColor(rv: RecyclerView, item: Int): Int? {
        val image = (rv.findViewHolderForAdapterPosition(item) as? PageAdapter.PageHolder)?.images?.get(0)
        return (image?.drawable as? BitmapDrawable)?.bitmap?.let { it.getPixel(it.width / 2, it.height / 2) }
    }

    private fun showsProcessed(rv: RecyclerView, item: Int): Boolean = shownColor(rv, item)?.let { near(it, processed) } == true

    /** A paged reader of [book] at 60 x 90, page 0 shown plain. */
    private fun reader(book: PageSource, ai: PageEnhancer, preload: Int = 1): Pair<PageAdapter, RecyclerView> {
        val adapter = PageAdapter(
            source = book, mode = PageAdapter.Mode.PAGED, onTap = { _, _ -> }, doubleTapZoom = true, twoPage = false, preload = preload, enhancer = ai
        )
        val rv = RecyclerView(context).apply {
            layoutManager = LinearLayoutManager(context, LinearLayoutManager.HORIZONTAL, false)
            itemAnimator = null
            this.adapter = adapter
            layOut(60, 90)
        }
        idleUntil("page 0 shown plain") { shownColor(rv, 0)?.let { near(it, plain) } == true }
        return adapter to rv
    }

    private fun turnTo(adapter: PageAdapter, rv: RecyclerView, item: Int) {
        rv.scrollToPosition(item)
        rv.layOut(60, 90)
        adapter.reading(item)
    }

    /** The pages of [book] shown or cached processed. */
    private fun processedPages(adapter: PageAdapter, book: PageSource): Set<Int> = adapter.processedOf(adapter.decoded(book)).map { it.page }.toSet()

    /** Has an earlier reader process pages 1 and 2 of the book, and no other, and keep them on disk. */
    private fun keepPages1And2() {
        val ai = readerAi()
        val book = Book()
        val (adapter, rv) = reader(book, ai)
        turnTo(adapter, rv, 1)
        idleUntil("pages 1 and 2 processed") { processedPages(adapter, book) == setOf(1, 2) }
        awaitUntil("both on disk") { pages.listFiles().orEmpty().count { it.isFile } == 2 }
        adapter.release()
        ai.close()
    }

    @Test
    fun aKeptPageTurnedToShowsWhileTheModelStillOpensForThePageBefore() {
        keepPages1And2()
        val opening = CountDownLatch(1)
        val ai = readerAi(onOpen = {
            opening.countDown()
            holdHere()
        })
        val book = Book()
        val (adapter, rv) = reader(book, ai)
        adapter.reading(0)
        idleUntil("the model opening for page 0") { opening.count == 0L }
        turnTo(adapter, rv, 1)
        idleUntil("page 1 shown processed", step = { rv.layOut(60, 90) }) { showsProcessed(rv, 1) }
        assertEquals("the model still opens", 1L, gate.count)
        assertNotNull("its Page info says what was done to it", ai.note(book, 1))
        assertNull(ai.note(book, 0))
        gate.countDown()
        adapter.release()
        ai.close()
    }

    @Test
    fun aKeptPageAheadIsReadBackWhileThePageReadIsAtItsTiles() {
        keepPages1And2()
        val armed = AtomicBoolean()
        val running = CountDownLatch(1)
        val ai = readerAi(onRun = {
            if (armed.get()) {
                running.countDown()
                holdHere()
            }
        })
        val book = Book()
        val (adapter, rv) = reader(book, ai)
        // Pages 3 and 4 made: the model is open.
        turnTo(adapter, rv, 3)
        idleUntil("pages 3 and 4 made") { processedPages(adapter, book) == setOf(3, 4) }
        armed.set(true)
        turnTo(adapter, rv, 0)
        idleUntil("page 0's model at work") { running.count == 0L }
        idleUntil("page 1 read back") { 1 in processedPages(adapter, book) }
        assertEquals("page 0 still under way", 1L, gate.count)
        gate.countDown()
        idleUntil("page 0 shown processed", step = { rv.layOut(60, 90) }) { showsProcessed(rv, 0) }
        adapter.release()
        ai.close()
    }

    /**
     * An AI stand-in of [Book]: pages [kept] read back on [keptWorker], the rest made on [worker],
     * each a plain [color]. Pages [slow] wait there until [gate] opens or they are stopped.
     */
    private inner class Stand(override val worker: CoroutineDispatcher, override val keptWorker: CoroutineDispatcher) : PageEnhancer {
        val kept: MutableSet<Int> = ConcurrentHashMap.newKeySet()
        val slow: MutableSet<Int> = ConcurrentHashMap.newKeySet()

        /** Pages kept whose files do not read. */
        val broken: MutableSet<Int> = ConcurrentHashMap.newKeySet()

        /** Pages put off. */
        val late: MutableSet<Int> = ConcurrentHashMap.newKeySet()

        /** The pages asked for of the models and of the disk, in order, and those stopped there. */
        val made: MutableList<Int> = Collections.synchronizedList(ArrayList())
        val read: MutableList<Int> = Collections.synchronizedList(ArrayList())
        val stopped: MutableList<Int> = Collections.synchronizedList(ArrayList())

        @Volatile
        var color = processed

        override fun enhances(source: PageSource) = true

        override fun stored(source: PageSource, index: Int, target: Target, width: Int, height: Int) = index in kept

        override fun readKept(
            source: PageSource, index: Int, target: Target, width: Int, height: Int, detailBytes: Long, canceled: () -> Boolean
        ): AiOutcome.Done? {
            val color = color
            read += index
            wait(index, canceled)
            return if (index in broken) null else AiOutcome.Done(filled(width, height, color), stored = true)
        }

        override fun enhance(
            source: PageSource, index: Int, target: Target, width: Int, height: Int, held: () -> Boolean, models: () -> Unit,
            making: (Long) -> Unit, detailBytes: Long, remake: Boolean, canceled: () -> Boolean
        ): AiOutcome {
            made += index
            if (index in late) return AiOutcome.Later
            models()
            wait(index, canceled)
            return AiOutcome.Done(filled(width, height, color))
        }

        private fun wait(index: Int, canceled: () -> Boolean) {
            if (index !in slow) return
            while (!gate.await(POLL_MS, TimeUnit.MILLISECONDS)) {
                if (canceled()) {
                    stopped += index
                    throw CancellationException("stopped")
                }
            }
        }

        private fun filled(w: Int, h: Int, color: Int) = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
    }

    /** Runs [check] on a reader of a book of five pages at page 0, all of them decoded, with a [Stand] as [set] up; ends both. */
    private fun withStand(set: (Stand) -> Unit, check: (Stand, PageAdapter, RecyclerView, PageSource) -> Unit) {
        val threads = List(2) { Executors.newSingleThreadExecutor() }
        try {
            val stand = Stand(threads[0].asCoroutineDispatcher(), threads[1].asCoroutineDispatcher()).also(set)
            val book = Book()
            val (adapter, rv) = reader(book, stand, preload = 4)
            idleUntil("every page decoded") { !adapter.decoding && adapter.decoded(book).size == 5 }
            check(stand, adapter, rv, book)
            adapter.release()
        } finally {
            gate.countDown()
            threads.forEach { it.shutdownNow() }
        }
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    @Test
    fun aKeptPageTurnedPastStopsBeingReadForThePageTurnedTo() =
        withStand({ it.kept += listOf(0, 3); it.slow += 0 }) { stand, adapter, rv, book ->
            adapter.reading(0)
            idleUntil("page 0 being read") { stand.read.toList() == listOf(0) }
            turnTo(adapter, rv, 3)
            idleUntil("page 3 shown processed", step = { rv.layOut(60, 90) }) { showsProcessed(rv, 3) }
            assertEquals(listOf(0), stand.stopped.toList())
            assertFalse(0 in processedPages(adapter, book))
        }

    @Test
    fun theModelsStartOnNoPagePastAKeptPageReadUntilItShows() =
        withStand({ it.kept += 0; it.slow += 0 }) { stand, adapter, _, book ->
            adapter.reading(0)
            idleUntil("page 0 being read") { stand.read.toList() == listOf(0) }
            idle()
            assertEquals(emptyList<Int>(), stand.made.toList())
            gate.countDown()
            idleUntil("pages 0 and 1 processed") { processedPages(adapter, book) == setOf(0, 1) }
            assertEquals(listOf(1), stand.made.toList())
        }

    @Test
    fun aKeptPageThatDoesNotReadIsMadeByTheModelsBeforeTheNext() =
        withStand({ it.kept += 0; it.broken += 0 }) { stand, adapter, _, book ->
            adapter.reading(0)
            idleUntil("pages 0 and 1 processed") { processedPages(adapter, book) == setOf(0, 1) }
            assertEquals("tried once", listOf(0), stand.read.toList())
            assertEquals(listOf(0, 1), stand.made.toList())
        }

    @Test
    fun aPageTheModelsWorkOnStaysTheirsWhenACopyOfItIsKeptMeanwhile() =
        withStand({ it.slow += 0 }) { stand, adapter, _, book ->
            var busy = false
            adapter.onAiBusy = { busy = it }
            adapter.reading(0)
            idleUntil("page 0's models at work") { busy }
            stand.kept += 0
            // Any later ask for AI work.
            adapter.aiReplanned { _, _, _, _, _ -> false }
            idle()
            gate.countDown()
            idleUntil("page 0 processed") { 0 in processedPages(adapter, book) }
            assertEquals("not read", emptyList<Int>(), stand.read.toList())
            assertEquals("made once", 1, stand.made.count { it == 0 })
        }

    @Test
    fun aChainChangedWhileAKeptPageIsReadHasItReadAnew() =
        withStand({ it.kept += 0; it.slow += 0; it.color = Color.RED }) { stand, adapter, rv, _ ->
            adapter.reading(0)
            idleUntil("page 0 being read") { stand.read.toList() == listOf(0) }
            stand.color = processed
            adapter.aiChanged()
            idleUntil("the read before stopped") { stand.stopped.toList() == listOf(0) }
            gate.countDown()
            idleUntil("page 0 shown as the chain now makes it", step = { rv.layOut(60, 90) }) { showsProcessed(rv, 0) }
            assertEquals(listOf(0, 0), stand.read.toList())
        }

    @Test
    fun aReaderOutOfSightReadsNoKeptPageUntilItsReturn() =
        withStand({ it.kept += 0; it.slow += 0 }) { stand, adapter, _, book ->
            adapter.reading(0)
            idleUntil("page 0 being read") { stand.read.toList() == listOf(0) }
            adapter.pauseAi()
            idleUntil("stopped") { stand.stopped.toList() == listOf(0) }
            idle()
            assertEquals(listOf(0), stand.read.toList())
            gate.countDown()
            adapter.resumeAi()
            idleUntil("page 0 processed") { 0 in processedPages(adapter, book) }
        }

    @Test
    fun aKeptPageAheadShowsWhileThePageReadIsPutOff() =
        withStand({ it.kept += 1; it.late += 0 }) { stand, adapter, _, book ->
            var heard = false
            adapter.onAiBusy = { heard = true }
            adapter.reading(0)
            idleUntil("page 1 read back") { processedPages(adapter, book) == setOf(1) }
            idle()
            assertEquals("put off, not tried again for it", listOf(0), stand.made.toList())
            assertFalse("no model at work", heard)
        }

    private companion object {
        /** How often a slow page looks whether it was stopped. */
        const val POLL_MS = 5L
    }
}
