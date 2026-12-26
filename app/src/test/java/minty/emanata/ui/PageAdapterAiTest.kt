package minty.emanata.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.os.Handler
import android.os.Looper
import android.view.View
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import minty.emanata.ai.AiOutcome
import minty.emanata.ai.Fallback
import minty.emanata.ai.PageEnhancer
import minty.emanata.reader.PageSource
import minty.emanata.reader.Target
import minty.emanata.testing.Waits
import minty.emanata.testing.awaitUntil
import minty.emanata.testing.idleUntil
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLog
import java.io.IOException
import java.time.Duration
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext

/** Pages shown plain at once, then swapped in place for their AI version, the page read first, then the next. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PageAdapterAiTest {
    private val plain = Color.rgb(200, 200, 200)
    private val processed = Color.rgb(10, 120, 30)

    private class Source(override val pageCount: Int, private val color: Int) : PageSource {
        /** Pages whose loads wait until their latch opens. */
        val held = ConcurrentHashMap<Int, CountDownLatch>()

        /** Pages whose loads without a crop box (a paired page's auto-crop measure) wait until their latch opens. */
        val measureHeld = ConcurrentHashMap<Int, CountDownLatch>()

        /** Pages whose next load fails with a read error, one that may pass on a later try. */
        val failing: MutableSet<Int> = ConcurrentHashMap.newKeySet()

        override fun loadPage(index: Int, target: Target): Bitmap {
            held[index]?.await(Waits.LIVENESS_MS, TimeUnit.MILLISECONDS)
            if (target.box == null) measureHeld[index]?.await(Waits.LIVENESS_MS, TimeUnit.MILLISECONDS)
            if (failing.remove(index)) throw IOException("read error")
            val plan = target.plan(1000.0, 1500.0)
            return Bitmap.createBitmap(plan.width, plan.height, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
        }

        override fun close() {}
    }

    /** Makes every page [color] at the size asked, or reads it back, listing the pages asked for; [on] false makes it process none. */
    private class Enhancer(
        private val color: Int,
        // On the main looper: the work runs as the tests idle it, with no thread of its own to wait for.
        override val worker: CoroutineDispatcher = Dispatchers.Main,
        override val keptWorker: CoroutineDispatcher = worker
    ) : PageEnhancer {
        val asked: MutableList<Int> = Collections.synchronizedList(ArrayList())

        /** What each page's work was told to stop on, by page, as last asked. */
        val canceled = ConcurrentHashMap<Int, () -> Boolean>()

        /** Runs as each page is processed, before it is done. */
        @Volatile
        var onEnhance: (Int) -> Unit = {}

        @Volatile
        var on = true

        /** What [pageMs] says. */
        @Volatile
        var ms = 0L

        /** Pages [stored] says are kept on disk: read back without a model. */
        val kept: MutableSet<Int> = Collections.synchronizedSet(HashSet())

        /** True: every page is skipped as needing no model, none of its models opened. */
        @Volatile
        var unneeded = false

        override fun enhances(source: PageSource): Boolean = on

        override fun pageMs(source: PageSource): Long = ms

        override fun stored(source: PageSource, index: Int, target: Target, width: Int, height: Int): Boolean = index in kept

        override fun readKept(
            source: PageSource, index: Int, target: Target, width: Int, height: Int, detailBytes: Long, canceled: () -> Boolean
        ): AiOutcome.Done {
            asked += index
            this.canceled[index] = canceled
            onEnhance(index)
            return AiOutcome.Done(Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }, stored = true)
        }

        override fun enhance(
            source: PageSource, index: Int, target: Target, width: Int, height: Int, held: () -> Boolean, models: () -> Unit,
            making: (Long) -> Unit, detailBytes: Long, remake: Boolean, canceled: () -> Boolean
        ): AiOutcome {
            asked += index
            this.canceled[index] = canceled
            if (!on || unneeded) return AiOutcome.Skipped(Fallback.UNNEEDED)
            models()
            onEnhance(index)
            return AiOutcome.Done(Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(color) })
        }

        fun close() = Unit
    }

    /** Runs the first work inline, as a worker that ends a page before the main thread waits for it; later work on the main looper. */
    private class InlineOnce : CoroutineDispatcher() {
        private val inline = AtomicBoolean(true)
        private val main = Handler(Looper.getMainLooper())

        override fun isDispatchNeeded(context: CoroutineContext): Boolean = !inline.getAndSet(false)

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            main.post(block)
        }
    }

    private val context get() = ApplicationProvider.getApplicationContext<Application>()
    private val enhancer = Enhancer(processed)

    @After
    fun tearDown() {
        enhancer.close()
    }

    /**
     * Idles until no decode of [adapter] is under way. Decodes are asked for on the main thread
     * only, AI work runs on it here, and a decode is under way until the main thread has handled
     * its end: once none is, nothing more is processed until the test acts.
     */
    private fun settled(adapter: PageAdapter) = idleUntil("the decodes under way to end") { !adapter.decoding }

    private fun RecyclerView.layOut(w: Int, h: Int) {
        measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
        layout(0, 0, w, h)
    }

    private fun shownBitmap(rv: RecyclerView, position: Int): Bitmap? =
        ((rv.findViewHolderForAdapterPosition(position) as? PageAdapter.PageHolder)?.images?.get(0)?.drawable as? BitmapDrawable)?.bitmap

    private fun colorAt(rv: RecyclerView, position: Int): Int? = shownBitmap(rv, position)?.let { it.getPixel(it.width / 2, it.height / 2) }

    private fun reader(
        preload: Int = 1, pages: Int = 4, enhancer: Enhancer = this.enhancer, source: Source = Source(pages, plain)
    ): Pair<PageAdapter, RecyclerView> {
        val adapter = PageAdapter(
            source = source, mode = PageAdapter.Mode.PAGED, onTap = { _, _ -> }, doubleTapZoom = false,
            preload = preload, enhancer = enhancer
        )
        val rv = RecyclerView(context).apply {
            layoutManager = LinearLayoutManager(context, LinearLayoutManager.HORIZONTAL, false)
            this.adapter = adapter
            layOut(600, 900)
        }
        return adapter to rv
    }

    @Test
    fun thePlainPageShowsThenTheProcessedOneTakesItsPlaceAtTheSameSize() {
        val (adapter, rv) = reader()
        idleUntil("page 0 shown plain") { colorAt(rv, 0) == plain }
        val before = shownBitmap(rv, 0)!!
        adapter.reading(0)
        idleUntil("page 0 shown processed") { colorAt(rv, 0) == processed }
        assertEquals(processed, colorAt(rv, 0))
        val after = shownBitmap(rv, 0)!!
        assertEquals(before.width, after.width)
        assertEquals(before.height, after.height)
        adapter.release()
    }

    @Test
    fun anItemProcessedWhileOffScreenShowsProcessedOnceAttachedAgain() {
        val (adapter, rv) = reader()
        idleUntil("page 0 shown plain") { colorAt(rv, 0) == plain }
        val holder = rv.findViewHolderForAdapterPosition(0) as PageAdapter.PageHolder
        val image = holder.images[0]
        // Off screen and still bound, as an item laid out ahead is kept: no longer a child the swap reaches.
        val lm = rv.layoutManager!!
        lm.detachView(holder.itemView)
        adapter.reading(0)
        idleUntil("page 0 processed") { 0 in enhancer.asked }
        settled(adapter)
        shadowOf(Looper.getMainLooper()).idle()
        val color = { (image.drawable as BitmapDrawable).bitmap.let { it.getPixel(it.width / 2, it.height / 2) } }
        assertEquals(plain, color())
        // Shown again without a new bind.
        lm.attachView(holder.itemView)
        adapter.onViewAttachedToWindow(holder)
        assertEquals(processed, color())
        adapter.release()
    }

    @Test
    fun zoomsSharpenThePlainPageButNotTheProcessedOne() {
        val (adapter, rv) = reader()
        idleUntil("page 0 shown plain") { colorAt(rv, 0) == plain }
        val image = (rv.findViewHolderForAdapterPosition(0) as PageAdapter.PageHolder).images[0]
        assertTrue(image.sharpensPage)
        adapter.reading(0)
        idleUntil("page 0 shown processed") { colorAt(rv, 0) == processed }
        assertFalse(image.sharpensPage)
        adapter.release()
    }

    @Test
    fun thePageReadGoesFirstThenTheNextAndNoFurther() {
        val (adapter, rv) = reader(preload = 2)
        idleUntil("page 0 shown plain") { colorAt(rv, 0) == plain }
        // Reading ahead decodes the pages after it.
        settled(adapter)
        adapter.reading(0)
        idleUntil("two pages processed") { enhancer.asked.size >= 2 }
        settled(adapter)
        assertEquals(listOf(0, 1), enhancer.asked.toList())
        adapter.release()
    }

    @Test
    fun nothingIsProcessedUntilThePageReadHasDecoded() {
        val source = Source(4, plain)
        val held = CountDownLatch(1).also { source.held[0] = it }
        val loaded = ArrayList<Int>()
        val adapter = PageAdapter(
            source = source, mode = PageAdapter.Mode.PAGED, onTap = { _, _ -> }, doubleTapZoom = false, preload = 0, enhancer = enhancer,
            onLoaded = { loaded += it }
        )
        val rv = RecyclerView(context).apply {
            layoutManager = LinearLayoutManager(context, LinearLayoutManager.HORIZONTAL, false)
            this.adapter = adapter
            layOut(600, 900)
        }
        // The next page decodes first, as when a turn lands before the page read.
        val next = adapter.onCreateViewHolder(rv, 0)
        adapter.onBindViewHolder(next, 1)
        adapter.reading(0)
        idleUntil("the next page shown") { (next.images[0].drawable as? BitmapDrawable) != null }
        // Its end handled, where AI work is asked for: still none while the page read decodes.
        idleUntil("the next page's decode handled") { 1 in loaded }
        assertTrue("the next page waits for the page read", enhancer.asked.isEmpty())
        held.countDown()
        idleUntil("two pages processed") { enhancer.asked.size >= 2 }
        assertEquals(listOf(0, 1), enhancer.asked.toList())
        adapter.release()
    }

    /** A paged reader of [source] laid out at 600x900, adding each page whose decode ended to [loaded]. */
    private fun loadingReader(
        source: Source, preload: Int, loaded: MutableList<Int>, enhancer: Enhancer = this.enhancer, pageLayout: PageLayout? = null,
        autoCrop: Boolean = false
    ): Pair<PageAdapter, RecyclerView> {
        val adapter = PageAdapter(
            source = source, mode = PageAdapter.Mode.PAGED, onTap = { _, _ -> }, doubleTapZoom = false, twoPage = pageLayout != null,
            autoCrop = autoCrop, preload = preload, enhancer = enhancer, onLoaded = { loaded += it }, pageLayout = pageLayout
        )
        val rv = RecyclerView(context).apply {
            layoutManager = LinearLayoutManager(context, LinearLayoutManager.HORIZONTAL, false)
            this.adapter = adapter
            layOut(600, 900)
        }
        return adapter to rv
    }

    @Test
    fun atOpeningThePageReadWaitsForTheNextScreensDecode() {
        val source = Source(4, plain)
        val held = CountDownLatch(1).also { source.held[1] = it }
        val loaded = ArrayList<Int>()
        try {
            val (adapter, _) = loadingReader(source, preload = 2, loaded = loaded)
            adapter.reading(0)
            // Page 2 decodes beside page 1, its end asking for AI work too.
            idleUntil("pages 0 and 2 decoded") { 0 in loaded && 2 in loaded }
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse("page 1 still decoding", 1 in loaded)
            assertEquals("page 0 waits while page 1 decodes", emptyList<Int>(), enhancer.asked.toList())
            held.countDown()
            idleUntil("pages 0 and 1 processed") { enhancer.asked.size >= 2 }
            settled(adapter)
            assertEquals(listOf(0, 1), enhancer.asked.toList())
            adapter.release()
        } finally {
            held.countDown()
        }
    }

    @Test
    fun atOpeningThePageReadCachedBeforeItsDecodeEndIsHandledWaitsForTheNextScreen() {
        val source = Source(4, plain)
        val held = CountDownLatch(1).also { source.held[1] = it }
        val loaded = ArrayList<Int>()
        try {
            val (adapter, _) = loadingReader(source, preload = 2, loaded = loaded)
            // Page 0 in the cache, the main thread not yet told: reading ahead is not asked for yet.
            awaitUntil("page 0 cached") { adapter.decoded(source).keys.any { it.page == 0 } }
            adapter.reading(0)
            // Cached before its decode ends: the end may still be on its way to the main thread.
            idleUntil("page 0's decode handled") { 0 in loaded }
            assertFalse("page 1 still decoding", 1 in loaded)
            assertEquals("page 0 waits while page 1 decodes", emptyList<Int>(), enhancer.asked.toList())
            held.countDown()
            idleUntil("pages 0 and 1 processed") { enhancer.asked.size >= 2 }
            settled(adapter)
            assertEquals(listOf(0, 1), enhancer.asked.toList())
            adapter.release()
        } finally {
            held.countDown()
        }
    }

    @Test
    fun thePageReadWaitsForNoPageReadAheadPastTheNextScreen() {
        val source = Source(4, plain)
        val held = CountDownLatch(1).also { source.held[2] = it }
        val loaded = ArrayList<Int>()
        try {
            val (adapter, _) = loadingReader(source, preload = 2, loaded = loaded)
            adapter.reading(0)
            idleUntil("pages 0 and 1 decoded") { 0 in loaded && 1 in loaded }
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse("page 2 still decoding", 2 in loaded)
            assertEquals("page 0 goes on while page 2 decodes, page 1 waits", listOf(0), enhancer.asked.toList())
            held.countDown()
            idleUntil("page 1 processed") { enhancer.asked.size >= 2 }
            settled(adapter)
            assertEquals(listOf(0, 1), enhancer.asked.toList())
            adapter.release()
        } finally {
            held.countDown()
        }
    }

    @Test
    fun thePageReadWaitsForBothPagesOfANextSpread() {
        val source = Source(4, plain)
        val held = CountDownLatch(1).also { source.held[2] = it }
        val loaded = ArrayList<Int>()
        try {
            val layout = PageLayout.of(listOf(intArrayOf(0), intArrayOf(1, 2), intArrayOf(3)), spread = true, rtl = false, joined = emptySet())
            val (adapter, _) = loadingReader(source, preload = 2, loaded = loaded, pageLayout = layout)
            adapter.reading(0)
            idleUntil("pages 0 and 1 decoded") { 0 in loaded && 1 in loaded }
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse("page 2 still decoding", 2 in loaded)
            assertEquals("page 0 waits while the spread's second page decodes", emptyList<Int>(), enhancer.asked.toList())
            held.countDown()
            idleUntil("the spread processed") { enhancer.asked.size >= 3 }
            settled(adapter)
            assertEquals(listOf(0, 1, 2), enhancer.asked.toList())
            adapter.release()
        } finally {
            held.countDown()
        }
    }

    @Test
    fun thePageReadWaitsWhileANextSpreadIsMeasuredForItsCrop() {
        val source = Source(4, plain)
        val held = CountDownLatch(1).also { source.measureHeld[1] = it }
        val loaded = ArrayList<Int>()
        var pairDecodedFirst = false
        enhancer.onEnhance = { if (it == 0) pairDecodedFirst = 1 in loaded && 2 in loaded }
        try {
            val layout = PageLayout.of(listOf(intArrayOf(0), intArrayOf(1, 2), intArrayOf(3)), spread = true, rtl = false, joined = emptySet())
            val (adapter, _) = loadingReader(source, preload = 2, loaded = loaded, pageLayout = layout, autoCrop = true)
            // Page 0 decoded; the pair after it has no key until measured, page 1's measure held.
            idleUntil("page 0 decoded, only page 1's measure left") { 0 in loaded && adapter.measures == 1 }
            adapter.reading(0)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("no decode under way", 0, adapter.running)
            assertEquals("page 0 waits while the next spread is measured", emptyList<Int>(), enhancer.asked.toList())
            // The measure's end asks for the pair's decodes; their ends let page 0 go on.
            held.countDown()
            idleUntil("the spread processed") { enhancer.asked.size >= 3 }
            settled(adapter)
            assertEquals(listOf(0, 1, 2), enhancer.asked.toList())
            assertTrue("page 0 processed once the pair decoded", pairDecodedFirst)
            adapter.release()
        } finally {
            held.countDown()
        }
    }

    @Test
    fun aNextSpreadPartlyReadAheadGoesNoSoonerThanThePageRead() {
        val source = Source(4, plain)
        val held = CountDownLatch(1).also { source.held[2] = it }
        val loaded = ArrayList<Int>()
        try {
            val layout = PageLayout.of(listOf(intArrayOf(0), intArrayOf(1, 2), intArrayOf(3)), spread = true, rtl = false, joined = emptySet())
            val (adapter, rv) = loadingReader(source, preload = 1, loaded = loaded, pageLayout = layout)
            idleUntil("page 1 read ahead") { 0 in loaded && 1 in loaded }
            // The spread shown too: its second page, past the read-ahead, decodes.
            adapter.onBindViewHolder(adapter.onCreateViewHolder(rv, adapter.getItemViewType(1)), 1)
            adapter.reading(0)
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse("page 2 still decoding", 2 in loaded)
            assertEquals("page 1 waits with page 0", emptyList<Int>(), enhancer.asked.toList())
            held.countDown()
            idleUntil("the spread processed") { enhancer.asked.size >= 3 }
            settled(adapter)
            assertEquals(listOf(0, 1, 2), enhancer.asked.toList())
            adapter.release()
        } finally {
            held.countDown()
        }
    }

    @Test
    fun aNextScreenFailingToDecodeLetsThePageReadGoOn() {
        val source = Source(4, plain)
        val held = CountDownLatch(1).also { source.held[1] = it }
        source.failing += 1
        val loaded = ArrayList<Int>()
        try {
            val (adapter, _) = loadingReader(source, preload = 1, loaded = loaded)
            adapter.reading(0)
            idleUntil("page 0 decoded") { 0 in loaded }
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("page 0 waits while page 1 decodes", emptyList<Int>(), enhancer.asked.toList())
            held.countDown()
            idleUntil("page 1's failed decode handled") { 1 in loaded }
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf(0), enhancer.asked.toList())
            adapter.release()
        } finally {
            held.countDown()
        }
    }

    @Test
    fun aNextScreenDecodeStoppedLetsThePageReadGoOn() {
        val source = Source(4, plain)
        val held = CountDownLatch(1).also { source.held[1] = it }
        val loaded = ArrayList<Int>()
        try {
            val (adapter, rv) = loadingReader(source, preload = 0, loaded = loaded)
            // Page 1 asked for by an image showing it, so dropping the image stops its decode.
            val next = adapter.onCreateViewHolder(rv, 0)
            adapter.onBindViewHolder(next, 1)
            adapter.reading(0)
            idleUntil("page 0 decoded") { 0 in loaded }
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("page 0 waits while page 1 decodes", emptyList<Int>(), enhancer.asked.toList())
            // Stopped, page 1's decode no longer holds page 0 back, though its load has not ended.
            adapter.onViewRecycled(next)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf(0), enhancer.asked.toList())
            adapter.release()
        } finally {
            held.countDown()
        }
    }

    @Test
    fun thePageReadKeptOnDiskIsReadBackWhileTheNextScreenDecodes() {
        val source = Source(4, plain)
        val held = CountDownLatch(1).also { source.held[1] = it }
        enhancer.kept += 0
        val loaded = ArrayList<Int>()
        try {
            val (adapter, _) = loadingReader(source, preload = 1, loaded = loaded)
            adapter.reading(0)
            idleUntil("page 0 decoded") { 0 in loaded }
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse("page 1 still decoding", 1 in loaded)
            assertEquals("page 0 read back at once", listOf(0), enhancer.asked.toList())
            held.countDown()
            idleUntil("page 1 processed") { enhancer.asked.size >= 2 }
            settled(adapter)
            assertEquals(listOf(0, 1), enhancer.asked.toList())
            adapter.release()
        } finally {
            held.countDown()
        }
    }

    @Test
    fun thePageReadUnderWayGoesOnWhileTheNextScreenDecodesAgain() {
        val worker = Executors.newSingleThreadExecutor()
        val held = CountDownLatch(1)
        val going = CountDownLatch(1)
        try {
            val enhancer = Enhancer(processed, worker.asCoroutineDispatcher())
            enhancer.onEnhance = { if (it == 0) going.await(Waits.LIVENESS_MS, TimeUnit.MILLISECONDS) }
            val source = Source(4, plain)
            source.failing += listOf(1, 2)
            val loaded = ArrayList<Int>()
            val (adapter, rv) = loadingReader(source, preload = 2, loaded = loaded, enhancer = enhancer)
            adapter.reading(0)
            // Pages 1 and 2 fail to read: once page 1's decode ends, page 0 goes to its models.
            idleUntil("page 0 under way") { enhancer.canceled.containsKey(0) }
            settled(adapter)
            // Read ahead again: page 2 decodes, page 1 is still decoding as page 2's end is handled.
            source.held[1] = held
            loaded.clear()
            adapter.onBindViewHolder(adapter.onCreateViewHolder(rv, 0), 0)
            idleUntil("page 2 decoded") { 2 in loaded }
            assertFalse("page 1 still decoding", 1 in loaded)
            assertFalse("the page under way goes on", enhancer.canceled.getValue(0)())
            held.countDown()
            going.countDown()
            idleUntil("pages 0 and 1 processed") { adapter.processedOf(adapter.decoded(source)).size == 2 }
            assertEquals(listOf(0, 1), enhancer.asked.toList())
            adapter.release()
        } finally {
            held.countDown()
            going.countDown()
            worker.shutdownNow()
        }
    }

    @Test
    fun theNextPageWaitsWhileThePagesReadAheadDecode() {
        val source = Source(4, plain)
        val held = CountDownLatch(1).also { source.held[2] = it }
        val loaded = ArrayList<Int>()
        try {
            val adapter = PageAdapter(
                source = source, mode = PageAdapter.Mode.PAGED, onTap = { _, _ -> }, doubleTapZoom = false, preload = 2, enhancer = enhancer,
                onLoaded = { loaded += it }
            )
            val rv = RecyclerView(context).apply {
                layoutManager = LinearLayoutManager(context, LinearLayoutManager.HORIZONTAL, false)
                this.adapter = adapter
                layOut(600, 900)
            }
            idleUntil("page 1 read ahead") { 1 in loaded }
            adapter.reading(0)
            idleUntil("page 0 shown processed") { colorAt(rv, 0) == processed }
            // Where the next page would start: once the page read is done.
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("page 1 waits while page 2 decodes", listOf(0), enhancer.asked.toList())
            held.countDown()
            idleUntil("page 1 processed") { enhancer.asked.size >= 2 }
            settled(adapter)
            assertEquals(listOf(0, 1), enhancer.asked.toList())
            adapter.release()
        } finally {
            held.countDown()
        }
    }

    @Test
    fun theNextPageCachedBeforeItsDecodeEndIsHandledIsProcessedOnce() {
        // Each page is done at once, before anything queued on the main thread runs.
        val e = Enhancer(processed, Dispatchers.Unconfined)
        val (adapter, rv) = reader(enhancer = e)
        idleUntil("page 0 shown plain") { colorAt(rv, 0) == plain }
        settled(adapter)
        adapter.reading(0)
        assertEquals(listOf(0, 1), e.asked.toList())
        // Page 2, read ahead, in the cache, the main thread not yet told.
        rv.scrollToPosition(1)
        rv.layOut(600, 900)
        awaitUntil("page 2's decode to end") { adapter.running == 0 }
        assertTrue("page 2's decode end not handled", adapter.decoding)
        adapter.reading(1)
        settled(adapter)
        assertEquals(listOf(0, 1, 2), e.asked.toList())
        adapter.release()
    }

    @Test
    fun thePageReadKeptOnDiskCachedBeforeItsDecodeEndIsHandledIsReadBackOnce() {
        val e = Enhancer(processed, Dispatchers.Unconfined)
        e.kept += 0
        val (adapter, _) = reader(preload = 0, enhancer = e)
        awaitUntil("page 0's decode to end") { adapter.running == 0 }
        assertTrue("page 0's decode end not handled", adapter.decoding)
        adapter.reading(0)
        settled(adapter)
        assertEquals(listOf(0), e.asked.toList())
        adapter.release()
    }

    /**
     * Turns to item 2 at a turn each [gapMs] with pages taking [pageMs], page 3, kept on disk, in
     * the cache but its decode's end not handled: it is read back once.
     */
    private fun turnsToAKeptPageNotHandled(pageMs: Long, gapMs: Long) {
        val e = Enhancer(processed, Dispatchers.Unconfined)
        e.ms = pageMs
        e.kept += 3
        val (adapter, rv) = reader(pages = 6, enhancer = e)
        idleUntil("page 0 shown plain") { colorAt(rv, 0) == plain }
        settled(adapter)
        adapter.reading(0)
        for (item in 1..2) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(gapMs))
            rv.scrollToPosition(item)
            rv.layOut(600, 900)
            awaitUntil("page ${item + 1}'s decode to end") { adapter.running == 0 }
            assertTrue("page ${item + 1}'s decode end not handled", adapter.decoding)
            adapter.reading(item)
            if (item == 1) settled(adapter)
        }
        settled(adapter)
        assertEquals(1, e.asked.count { it == 3 })
        adapter.release()
    }

    @Test
    fun aKeptPageNotHandledIsReadBackOnceWhileFlipping() = turnsToAKeptPageNotHandled(pageMs = 2_000, gapMs = 100)

    @Test
    fun aKeptPageNotHandledIsReadBackOnceWhileAiSkipsAhead() = turnsToAKeptPageNotHandled(pageMs = 3_500, gapMs = 2_000)

    @Test
    fun debugBuildsLogWhyTheNextPageWaitsAndWhenItGoes() {
        val source = Source(4, plain)
        val held = CountDownLatch(1).also { source.held[2] = it }
        val loaded = ArrayList<Int>()
        try {
            val (adapter, rv) = loadingReader(source, preload = 2, loaded = loaded)
            idleUntil("page 1 read ahead") { 1 in loaded }
            adapter.reading(0)
            idleUntil("page 0 shown processed") { colorAt(rv, 0) == processed }
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(aheadLines().last().startsWith("read 0 wants [] next [1:cached] ahead decoding [2] "))
            adapter.pauseAi()
            assertEquals("paused", aheadLines().last())
            adapter.resumeAi()
            assertEquals("resumed", aheadLines().last())
            held.countDown()
            idleUntil("page 1 processed") { enhancer.asked.size >= 2 }
            settled(adapter)
            assertTrue(aheadLines().any { it.startsWith("read 0 wants [1] next [1:cached] ahead decoding [] ") })
            assertTrue(aheadLines().last().startsWith("read 0 wants [] next [1:processed] "))
            assertTrue("a line is logged only when it changes", aheadLines().zipWithNext().none { (a, b) -> a == b })
            adapter.release()
        } finally {
            held.countDown()
        }
    }

    /** What the adapter logged of why the next page waits (debug and bench builds). */
    private fun aheadLines(): List<String> = ShadowLog.getLogsForTag("AiAhead").map { it.msg }

    @Test
    fun aPageReadAheadStoppedLetsTheNextPageGoOn() {
        val source = Source(4, plain)
        val held = CountDownLatch(1).also { source.held[3] = it }
        try {
            val (adapter, rv) = reader(preload = 2, source = source)
            idleUntil("page 0 shown plain") { colorAt(rv, 0) == plain }
            // Pages 1 and 2 read ahead.
            settled(adapter)
            // Page 3, read ahead of page 1, asked for by an image showing it, so dropping the image stops its decode.
            val fourth = adapter.onCreateViewHolder(rv, 0)
            adapter.onBindViewHolder(fourth, 3)
            adapter.reading(1)
            idleUntil("page 1 processed") { enhancer.asked.isNotEmpty() }
            // Where the next page would start: once the page read is done.
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("page 2 waits while page 3 decodes", listOf(1), enhancer.asked.toList())
            // Stopped, page 3's decode no longer holds page 2 back, though its load has not ended.
            adapter.onViewRecycled(fourth)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf(1, 2), enhancer.asked.toList())
            adapter.release()
        } finally {
            held.countDown()
        }
    }

    @Test
    fun aPageReadAheadDecodingAgainLetsTheNextPageUnderWayGoOn() = theNextPageUnderWayGoesOn(emptyList())

    @Test
    fun aPageReadAheadDecodingAgainLetsTheNextPageBeingReadBackGoOn() = theNextPageUnderWayGoesOn(listOf(1))

    /** Page 1, made or, among [kept], read back, is under way as page 2 behind it decodes again: it goes on. */
    private fun theNextPageUnderWayGoesOn(kept: List<Int>) {
        val worker = Executors.newSingleThreadExecutor()
        val disk = Executors.newSingleThreadExecutor()
        val held = CountDownLatch(1)
        val going = CountDownLatch(1)
        try {
            val enhancer = Enhancer(processed, worker.asCoroutineDispatcher(), disk.asCoroutineDispatcher())
            enhancer.kept += kept
            enhancer.onEnhance = { if (it == 1) going.await(Waits.LIVENESS_MS, TimeUnit.MILLISECONDS) }
            val source = Source(5, plain)
            source.failing += listOf(2, 3)
            val loaded = ArrayList<Int>()
            val adapter = PageAdapter(
                source = source, mode = PageAdapter.Mode.PAGED, onTap = { _, _ -> }, doubleTapZoom = false, preload = 3, enhancer = enhancer,
                onLoaded = { loaded += it }
            )
            val rv = RecyclerView(context).apply {
                layoutManager = LinearLayoutManager(context, LinearLayoutManager.HORIZONTAL, false)
                this.adapter = adapter
                layOut(600, 900)
            }
            idleUntil("page 0 shown plain") { colorAt(rv, 0) == plain }
            // Pages 2 and 3 fail to read: nothing read ahead decodes.
            settled(adapter)
            adapter.reading(0)
            idleUntil("page 0 processed, page 1 under way") {
                adapter.processedOf(adapter.decoded(source)).map { it.page } == listOf(0) && enhancer.asked.sorted() == listOf(0, 1)
            }
            // Read ahead again: page 2 decodes, page 3 is still decoding as page 2's end is handled.
            source.held[3] = held
            loaded.clear()
            adapter.onBindViewHolder(adapter.onCreateViewHolder(rv, 0), 0)
            idleUntil("page 2 decoded") { 2 in loaded }
            assertFalse("the page under way goes on", enhancer.canceled.getValue(1)())
            held.countDown()
            going.countDown()
            idleUntil("page 1 processed") { adapter.processedOf(adapter.decoded(source)).size == 2 }
            assertEquals("each asked for once", listOf(0, 1), enhancer.asked.sorted())
            adapter.release()
        } finally {
            held.countDown()
            going.countDown()
            worker.shutdownNow()
            disk.shutdownNow()
        }
    }

    @Test
    fun theNextPageWaitsWhileAPageReadAheadIsMeasured() {
        val source = Source(4, plain)
        val held = CountDownLatch(1).also { source.measureHeld[2] = it }
        val loaded = ArrayList<Int>()
        try {
            val adapter = PageAdapter(
                source = source, mode = PageAdapter.Mode.PAGED, onTap = { _, _ -> }, doubleTapZoom = false,
                twoPage = true, autoCrop = true, preload = 3, enhancer = enhancer, onLoaded = { loaded += it },
                pageLayout = PageLayout.of(listOf(intArrayOf(0), intArrayOf(1), intArrayOf(2, 3)), spread = true, rtl = false, joined = emptySet())
            )
            val rv = RecyclerView(context).apply {
                layoutManager = LinearLayoutManager(context, LinearLayoutManager.HORIZONTAL, false)
                this.adapter = adapter
                layOut(600, 900)
            }
            // Page 1 read ahead; pair 2-3 measured for its crop, page 2's measure held.
            idleUntil("page 1 read ahead, only page 2's measure left") { 1 in loaded && adapter.measures == 1 }
            adapter.reading(0)
            idleUntil("page 0 shown processed") { colorAt(rv, 0) == processed }
            // Where the next page would start: once the page read is done.
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("no decode under way", 0, adapter.running)
            assertEquals("page 1 waits while page 2 is measured", listOf(0), enhancer.asked.toList())
            // The measure's end asks for the pair's decodes; their ends let page 1 go on.
            held.countDown()
            idleUntil("page 1 processed") { enhancer.asked.size >= 2 }
            settled(adapter)
            assertEquals(listOf(0, 1), enhancer.asked.toList())
            assertTrue("the pair decoded", 2 in loaded && 3 in loaded)
            adapter.release()
        } finally {
            held.countDown()
        }
    }

    /**
     * Turns 3, 3 and 6 s apart with nothing to process, then makes [enhancer]'s pages take 5 s:
     * a pace of 3 s, the last turn too slow for a hold ([AiHold]), so on the next turn AI work
     * skips two items ahead ([AiLead]).
     */
    private fun turnFast(adapter: PageAdapter, enhancer: Enhancer) {
        enhancer.on = false
        turns(adapter, 0 to 3_000L, 1 to 3_000L, 2 to 6_000L)
        enhancer.on = true
        enhancer.ms = 5_000
        assertEquals("no hold at this pace", 0L, AiHold.of(5_000, listOf(3_000L, 3_000L, 6_000L), 0))
        assertEquals("the skip-ahead's lead at this pace", 2, AiLead.of(5_000, 3_000, 0))
    }

    @Test
    fun turningFastTheItemsSkippedToWaitWhileThePagesReadAheadDecode() {
        val source = Source(9, plain)
        val held = CountDownLatch(1).also { source.held[8] = it }
        val loaded = ArrayList<Int>()
        try {
            val adapter = PageAdapter(
                source = source, mode = PageAdapter.Mode.PAGED, onTap = { _, _ -> }, doubleTapZoom = false, preload = 8, enhancer = enhancer,
                onLoaded = { loaded += it }
            )
            RecyclerView(context).apply {
                layoutManager = LinearLayoutManager(context, LinearLayoutManager.HORIZONTAL, false)
                this.adapter = adapter
                layOut(600, 900)
            }
            // Pages 1 to 7 read ahead; page 8 still decoding.
            idleUntil("pages 0 to 7 decoded") { (0..7).all { it in loaded } }
            turnFast(adapter, enhancer)
            enhancer.kept += 4
            adapter.reading(3)
            // Page 4 is kept on disk: read back at once; the work skips to pages 5 and 6.
            idleUntil("page 4 read back") { enhancer.asked.isNotEmpty() }
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("pages 5 and 6 wait while page 8 decodes", listOf(4), enhancer.asked.toList())
            held.countDown()
            idleUntil("pages 5 and 6 processed") { enhancer.asked.size >= 3 }
            settled(adapter)
            assertEquals(listOf(4, 5, 6), enhancer.asked.toList())
            adapter.release()
        } finally {
            held.countDown()
        }
    }

    @Test
    fun turningFastAPageSkippedToUnderWayGoesOnWhileAPageReadAheadDecodesAgain() {
        val worker = Executors.newSingleThreadExecutor()
        val held = CountDownLatch(1)
        val going = CountDownLatch(1)
        try {
            val enhancer = Enhancer(processed, worker.asCoroutineDispatcher())
            enhancer.onEnhance = { if (it == 5) going.await(Waits.LIVENESS_MS, TimeUnit.MILLISECONDS) }
            val source = Source(9, plain)
            source.failing += listOf(7, 8)
            val loaded = ArrayList<Int>()
            val adapter = PageAdapter(
                source = source, mode = PageAdapter.Mode.PAGED, onTap = { _, _ -> }, doubleTapZoom = false, preload = 8, enhancer = enhancer,
                onLoaded = { loaded += it }
            )
            val rv = RecyclerView(context).apply {
                layoutManager = LinearLayoutManager(context, LinearLayoutManager.HORIZONTAL, false)
                this.adapter = adapter
                layOut(600, 900)
            }
            idleUntil("page 0 shown plain") { colorAt(rv, 0) == plain }
            // Pages 7 and 8 fail to read: nothing read ahead decodes.
            settled(adapter)
            turnFast(adapter, enhancer)
            enhancer.kept += 4
            adapter.reading(3)
            idleUntil("page 5 under way") { enhancer.asked.toList() == listOf(4, 5) }
            // Read ahead again: page 7 decodes, page 8 is still decoding as page 7's end is handled.
            source.held[8] = held
            loaded.clear()
            adapter.onBindViewHolder(adapter.onCreateViewHolder(rv, 0), 0)
            idleUntil("page 7 decoded") { 7 in loaded }
            assertFalse("the page under way goes on", enhancer.canceled.getValue(5)())
            held.countDown()
            going.countDown()
            idleUntil("pages 4 to 6 processed") { adapter.processedOf(adapter.decoded(source)).size == 3 }
            assertEquals(listOf(4, 5, 6), enhancer.asked.toList())
            adapter.release()
        } finally {
            held.countDown()
            going.countDown()
            worker.shutdownNow()
        }
    }

    @Test
    fun flippingFastTheNextPageKeptOnDiskIsReadBackWhileThePagesReadAheadDecode() {
        val source = Source(8, plain)
        val held = CountDownLatch(1).also { source.held[7] = it }
        val loaded = ArrayList<Int>()
        try {
            val adapter = PageAdapter(
                source = source, mode = PageAdapter.Mode.PAGED, onTap = { _, _ -> }, doubleTapZoom = false, preload = 7, enhancer = enhancer,
                onLoaded = { loaded += it }
            )
            RecyclerView(context).apply {
                layoutManager = LinearLayoutManager(context, LinearLayoutManager.HORIZONTAL, false)
                this.adapter = adapter
                layOut(600, 900)
            }
            // Pages 1 to 6 read ahead; page 7 still decoding.
            idleUntil("pages 0 to 6 decoded") { (0..6).all { it in loaded } }
            // Turns 1 s apart with nothing to process, then pages taking 5 s: the next turn holds AI for 1.2 s.
            enhancer.on = false
            turns(adapter, 0 to 1_000L, 1 to 1_000L, 2 to 1_000L)
            enhancer.on = true
            enhancer.ms = 5_000
            enhancer.kept += listOf(4, 5)
            adapter.reading(3)
            idleUntil("the next item's kept page read back") { enhancer.asked.isNotEmpty() }
            assertFalse("page 7 still decoding as page 4 is read back", 7 in loaded)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("nothing else while held", listOf(4), enhancer.asked.toList())
            held.countDown()
            idleUntil("page 7 decoded") { 7 in loaded }
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1_200))
            idleUntil("the page read processed") { enhancer.asked.size >= 2 }
            settled(adapter)
            assertEquals("the page dwelt on goes next", listOf(4, 3), enhancer.asked.toList())
            adapter.release()
        } finally {
            held.countDown()
        }
    }

    @Test
    fun aProcessedPageShowsAtOnceWhenBoundAgain() {
        val (adapter, rv) = reader()
        idleUntil("page 0 shown plain") { colorAt(rv, 0) == plain }
        adapter.reading(0)
        idleUntil("page 0 shown processed") { colorAt(rv, 0) == processed }
        val holder = adapter.onCreateViewHolder(rv, 0)
        adapter.onBindViewHolder(holder, 0)
        val bitmap = (holder.images[0].drawable as BitmapDrawable).bitmap
        assertEquals(processed, bitmap.getPixel(bitmap.width / 2, bitmap.height / 2))
        assertSame(shownBitmap(rv, 0), bitmap)
        adapter.release()
    }

    @Test
    fun anAdapterTakingProcessedPagesShowsThemPlainOnceTheChainChanges() {
        val source = Source(4, plain)
        fun adapterOf() = PageAdapter(
            source = source, mode = PageAdapter.Mode.PAGED, onTap = { _, _ -> }, doubleTapZoom = false, preload = 0, enhancer = enhancer
        )
        val first = adapterOf()
        val rv = RecyclerView(context).apply {
            layoutManager = LinearLayoutManager(context, LinearLayoutManager.HORIZONTAL, false)
            this.adapter = first
            layOut(600, 900)
        }
        idleUntil("page 0 shown plain") { colorAt(rv, 0) == plain }
        first.reading(0)
        idleUntil("page 0 shown processed") { colorAt(rv, 0) == processed }
        val decoded = first.decoded(source)
        val done = first.processedOf(decoded)
        first.release(closeSources = false)
        val second = adapterOf()
        second.adopt(decoded, done)
        rv.adapter = second
        rv.layOut(600, 900)
        second.reading(0)
        idleUntil("page 0 shown processed") { colorAt(rv, 0) == processed }
        settled(second)
        assertEquals("taken as processed, not processed again", 1, enhancer.asked.size)
        enhancer.on = false
        second.aiChanged()
        rv.layOut(600, 900)
        idleUntil("page 0 shown plain") { colorAt(rv, 0) == plain }
        assertEquals(plain, colorAt(rv, 0))
        second.release()
    }

    @Test
    fun aChangedChainShowsPagesPlainAgain() {
        val (adapter, rv) = reader()
        idleUntil("page 0 shown plain") { colorAt(rv, 0) == plain }
        adapter.reading(0)
        idleUntil("page 0 shown processed") { colorAt(rv, 0) == processed }
        enhancer.on = false
        adapter.aiChanged()
        rv.layOut(600, 900)
        idleUntil("page 0 shown plain") { colorAt(rv, 0) == plain }
        assertEquals(plain, colorAt(rv, 0))
        assertTrue(enhancer.asked.size >= 1)
        // Back on, the plain page goes through AI again without a decode.
        enhancer.on = true
        adapter.aiChanged()
        rv.layOut(600, 900)
        idleUntil("page 0 shown processed") { colorAt(rv, 0) == processed }
        assertEquals(processed, colorAt(rv, 0))
        adapter.release()
    }

    @Test
    fun aReplanRedoesOnlyThePagesPickedThePageUnderWayGoingOn() {
        val worker = Executors.newSingleThreadExecutor()
        try {
            val enhancer = Enhancer(processed, worker.asCoroutineDispatcher())
            val going = CountDownLatch(1)
            enhancer.onEnhance = { if (it == 1) going.await(Waits.LIVENESS_MS, TimeUnit.MILLISECONDS) }
            val source = Source(4, plain)
            val adapter = PageAdapter(
                source = source, mode = PageAdapter.Mode.PAGED, onTap = { _, _ -> }, doubleTapZoom = false, preload = 1, enhancer = enhancer
            )
            val rv = RecyclerView(context).apply {
                layoutManager = LinearLayoutManager(context, LinearLayoutManager.HORIZONTAL, false)
                this.adapter = adapter
                layOut(600, 900)
            }
            idleUntil("page 0 shown plain") { colorAt(rv, 0) == plain }
            settled(adapter)
            adapter.reading(0)
            idleUntil("page 0 processed, page 1 under way") { colorAt(rv, 0) == processed && enhancer.asked.toList() == listOf(0, 1) }
            val judged = ArrayList<Int>()
            adapter.aiReplanned { _, index, _, _, _ -> judged += index; false }
            assertEquals("the page processed and the one under way judged", setOf(0, 1), judged.toSet())
            assertFalse("the page under way goes on", enhancer.canceled.getValue(1)())
            assertEquals(processed, colorAt(rv, 0))
            going.countDown()
            idleUntil("page 1 processed") { adapter.processedOf(adapter.decoded(source)).size == 2 }
            assertEquals(listOf(0, 1), enhancer.asked.toList())

            // Picked, page 0 is processed anew; page 1 stays. Its image keeps the old bitmap until a new one arrives.
            val old = shownBitmap(rv, 0)
            adapter.aiReplanned { _, index, _, _, _ -> index == 0 }
            rv.layOut(600, 900)
            idleUntil("page 0 processed anew") { enhancer.asked.toList() == listOf(0, 1, 0) && adapter.processedOf(adapter.decoded(source)).size == 2 }
            assertEquals(processed, colorAt(rv, 0))
            assertTrue("the new bitmap shows", shownBitmap(rv, 0) !== old)
            adapter.release()
        } finally {
            worker.shutdownNow()
        }
    }

    @Test
    fun aPausedReaderProcessesNothingUntilResumed() {
        val (adapter, rv) = reader()
        idleUntil("page 0 shown plain") { colorAt(rv, 0) == plain }
        adapter.pauseAi()
        adapter.reading(0)
        settled(adapter)
        assertTrue("out of sight, nothing is processed", enhancer.asked.isEmpty())
        assertEquals(plain, colorAt(rv, 0))
        adapter.resumeAi()
        idleUntil("page 0 shown processed") { colorAt(rv, 0) == processed }
        assertEquals(processed, colorAt(rv, 0))
        adapter.release()
    }

    @Test
    fun turningFasterThanPagesAreProcessedSkipsToThePagesReachedOnceDone() {
        val (adapter, rv) = reader(preload = 7, pages = 8)
        idleUntil("page 0 shown plain") { colorAt(rv, 0) == plain }
        settled(adapter)
        // Turns 3, 3 and 6 s apart with nothing to process: a pace of 3 s, the last turn too slow for a hold.
        enhancer.on = false
        turns(adapter, 0 to 3_000L, 1 to 3_000L, 2 to 6_000L)
        enhancer.on = true
        enhancer.ms = 5_000
        enhancer.kept += 4
        adapter.reading(3)
        idleUntil("three pages processed") { enhancer.asked.size >= 3 }
        settled(adapter)
        // Page 4 is kept on disk: read back first; 3 would be done after the reader left it.
        assertEquals(listOf(4, 5, 6), enhancer.asked.toList())
        adapter.release()
    }

    /** Reads each item for its milliseconds, in turn, on the looper's clock. */
    private fun turns(adapter: PageAdapter, vararg items: Pair<Int, Long>) {
        for ((item, ms) in items) {
            adapter.reading(item)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
        }
    }

    @Test
    fun flippingFasterThanPagesAreProcessedHoldsAiUntilThePageReadStaysUp() {
        val (adapter, rv) = reader(preload = 7, pages = 8)
        idleUntil("page 0 shown plain") { colorAt(rv, 0) == plain }
        settled(adapter)
        enhancer.on = false
        turns(adapter, 0 to 1_000L, 1 to 1_000L, 2 to 1_000L)
        enhancer.on = true
        enhancer.ms = 5_000
        enhancer.kept += listOf(4, 6)
        adapter.reading(3)
        idleUntil("the next item's kept page read back") { enhancer.asked.isNotEmpty() }
        // Held for the last turn's 1 s plus a fifth; meanwhile only the next item's kept page is read back.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1_199))
        settled(adapter)
        assertEquals(listOf(4), enhancer.asked.toList())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1))
        idleUntil("the page read processed") { enhancer.asked.size >= 2 }
        settled(adapter)
        assertEquals("the page dwelt on goes first", listOf(4, 3), enhancer.asked.toList())
        adapter.release()
    }

    @Test
    fun afterAHoldTheWorkSkipsAhead() {
        val (adapter, rv) = reader(preload = 9, pages = 10)
        idleUntil("page 0 shown plain") { colorAt(rv, 0) == plain }
        settled(adapter)
        enhancer.on = false
        turns(adapter, 0 to 3_000L, 1 to 1_400L, 2 to 1_000L)
        enhancer.on = true
        enhancer.ms = 5_000
        adapter.reading(3)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1_199))
        settled(adapter)
        assertTrue("held: the last turn's 1 s plus a fifth", enhancer.asked.isEmpty())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1))
        idleUntil("two pages processed") { enhancer.asked.size >= 2 }
        settled(adapter)
        // 1.2 s into page 3 at a pace of 1.4 s and 5 s a page: the work starts the farthest on.
        assertEquals(listOf(7, 8), enhancer.asked.toList())
        adapter.release()
    }

    @Test
    fun aHoldIsAtMostAPagesTime() {
        val (adapter, rv) = reader(preload = 7, pages = 8)
        idleUntil("page 0 shown plain") { colorAt(rv, 0) == plain }
        settled(adapter)
        enhancer.on = false
        turns(adapter, 0 to 1_000L, 1 to 1_000L, 2 to 1_000L)
        enhancer.on = true
        enhancer.ms = 1_100
        adapter.reading(3)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1_099))
        settled(adapter)
        assertTrue("held: 1 s plus a fifth is past a page's 1.1 s", enhancer.asked.isEmpty())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1))
        idleUntil("two pages processed") { enhancer.asked.size >= 2 }
        settled(adapter)
        // Past the pace on page 3: the page read, then the next.
        assertEquals(listOf(3, 4), enhancer.asked.toList())
        adapter.release()
    }

    @Test
    fun readingSlowerThanFlippingIsNotHeldHoweverSlowTheChain() {
        val (adapter, rv) = reader(preload = 7, pages = 8)
        idleUntil("page 0 shown plain") { colorAt(rv, 0) == plain }
        settled(adapter)
        enhancer.on = false
        turns(adapter, 0 to 20_000L, 1 to 20_000L, 2 to 20_000L)
        enhancer.on = true
        enhancer.ms = 27_000
        adapter.reading(3)
        idleUntil("two pages processed") { enhancer.asked.size >= 2 }
        settled(adapter)
        // A page every 20 s at 27 s a page: page 3 would be done after the reader left it.
        assertEquals(listOf(4, 5), enhancer.asked.toList())
        adapter.release()
    }

    @Test
    fun flippingSteadilyProcessesNothingUntilAPageIsDweltOn() {
        val (adapter, rv) = reader(preload = 9, pages = 10)
        idleUntil("page 0 shown plain") { colorAt(rv, 0) == plain }
        settled(adapter)
        enhancer.on = false
        turns(adapter, 0 to 1_000L, 1 to 1_000L, 2 to 1_000L)
        enhancer.on = true
        enhancer.ms = 5_000
        // A turn every second: each hold, 1.2 s, outlasts the turn.
        turns(adapter, 3 to 1_000L, 4 to 1_000L, 5 to 1_000L)
        settled(adapter)
        assertTrue("nothing processed while flipping", enhancer.asked.isEmpty())
        adapter.reading(6)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1_199))
        settled(adapter)
        assertTrue("held until page 6 has stayed up 1.2 s", enhancer.asked.isEmpty())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1))
        idleUntil("two pages processed") { enhancer.asked.size >= 2 }
        settled(adapter)
        assertEquals("the page dwelt on, then the next", listOf(6, 7), enhancer.asked.toList())
        adapter.release()
    }

    @Test
    fun aHoldLetsThePageUnderWayGoOnWhileTheReaderHasNotPassedIt() {
        val worker = Executors.newSingleThreadExecutor()
        try {
            val e = Enhancer(processed, worker.asCoroutineDispatcher())
            val going = CountDownLatch(1)
            e.onEnhance = { if (it == 3) going.await(Waits.LIVENESS_MS, TimeUnit.MILLISECONDS) }
            val source = Source(8, plain)
            val adapter = PageAdapter(
                source = source, mode = PageAdapter.Mode.PAGED, onTap = { _, _ -> }, doubleTapZoom = false, preload = 7, enhancer = e
            )
            val rv = RecyclerView(context).apply {
                layoutManager = LinearLayoutManager(context, LinearLayoutManager.HORIZONTAL, false)
                this.adapter = adapter
                layOut(600, 900)
            }
            idleUntil("page 0 shown plain") { colorAt(rv, 0) == plain }
            settled(adapter)
            // Turns 1 s apart, pages taking half that: no hold; the page read and the next are processed.
            e.on = false
            e.ms = 500
            turns(adapter, 0 to 1_000L, 1 to 1_000L)
            e.on = true
            adapter.reading(2)
            idleUntil("page 3 under way") { 3 in e.asked }
            // Pages take 5 s now: the next turn, 1 s on, holds AI.
            e.ms = 5_000
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1_000))
            adapter.reading(3)
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse("the page under way goes on", e.canceled.getValue(3)())
            going.countDown()
            idleUntil("page 3 processed") { adapter.processedOf(adapter.decoded(source)).size == 2 }
            // Whatever the queue starts next reaches the worker before this.
            shadowOf(Looper.getMainLooper()).idle()
            worker.submit {}.get(Waits.LIVENESS_MS, TimeUnit.MILLISECONDS)
            assertEquals("nothing new while held", listOf(2, 3), e.asked.toList())
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1_200))
            idleUntil("page 4 processed") { adapter.processedOf(adapter.decoded(source)).size == 3 }
            assertEquals(listOf(2, 3, 4), e.asked.toList())
            adapter.release()
        } finally {
            worker.shutdownNow()
        }
    }

    @Test
    fun aHoldLetsASkippedAheadPageUnderWayGoOn() {
        val worker = Executors.newSingleThreadExecutor()
        try {
            val e = Enhancer(processed, worker.asCoroutineDispatcher())
            val going = CountDownLatch(1)
            e.onEnhance = { if (it == 5) going.await(Waits.LIVENESS_MS, TimeUnit.MILLISECONDS) }
            val source = Source(10, plain)
            val adapter = PageAdapter(
                source = source, mode = PageAdapter.Mode.PAGED, onTap = { _, _ -> }, doubleTapZoom = false, preload = 9, enhancer = e
            )
            val rv = RecyclerView(context).apply {
                layoutManager = LinearLayoutManager(context, LinearLayoutManager.HORIZONTAL, false)
                this.adapter = adapter
                layOut(600, 900)
            }
            idleUntil("page 0 shown plain") { colorAt(rv, 0) == plain }
            settled(adapter)
            // Turns 3, 6 and 1 s apart: a pace of 3 s, no hold; at 5 s a page the work starts two items on, at 5.
            e.on = false
            turns(adapter, 0 to 3_000L, 1 to 6_000L, 2 to 1_000L)
            e.on = true
            e.ms = 5_000
            adapter.reading(3)
            idleUntil("page 5 under way") { 5 in e.asked }
            // Pages take 7 s now: the next turn, 1 s on, holds AI with page 5 still ahead of the reader.
            e.ms = 7_000
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1_000))
            adapter.reading(4)
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse("the page under way goes on", e.canceled.getValue(5)())
            going.countDown()
            idleUntil("page 5 processed") { adapter.processedOf(adapter.decoded(source)).size == 1 }
            // Whatever the queue starts next reaches the worker before this.
            shadowOf(Looper.getMainLooper()).idle()
            worker.submit {}.get(Waits.LIVENESS_MS, TimeUnit.MILLISECONDS)
            assertEquals("nothing new while held", listOf(5), e.asked.toList())
            adapter.release()
        } finally {
            worker.shutdownNow()
        }
    }

    @Test
    fun aHoldLetsAPageUnderWayAsFarAheadAsTheSkipAheadGoesOn() {
        val worker = Executors.newSingleThreadExecutor()
        try {
            val e = Enhancer(processed, worker.asCoroutineDispatcher())
            val going = CountDownLatch(1)
            e.onEnhance = { if (it == 8) going.await(Waits.LIVENESS_MS, TimeUnit.MILLISECONDS) }
            val source = Source(10, plain)
            val adapter = PageAdapter(
                source = source, mode = PageAdapter.Mode.PAGED, onTap = { _, _ -> }, doubleTapZoom = false, preload = 9, enhancer = e
            )
            val rv = RecyclerView(context).apply {
                layoutManager = LinearLayoutManager(context, LinearLayoutManager.HORIZONTAL, false)
                this.adapter = adapter
                layOut(600, 900)
            }
            idleUntil("page 0 shown plain") { colorAt(rv, 0) == plain }
            settled(adapter)
            // Turns 1, 10 and 1 s apart: a pace of 1 s, no hold; at 8 s a page the work starts the farthest on, at 7, then 8.
            e.on = false
            turns(adapter, 0 to 1_000L, 1 to 10_000L, 2 to 1_000L)
            e.on = true
            e.ms = 8_000
            adapter.reading(3)
            idleUntil("page 7 processed, page 8 under way") { adapter.processedOf(adapter.decoded(source)).size == 1 && 8 in e.asked }
            assertEquals(listOf(7, 8), e.asked.toList())
            // Pages take 12 s now: the next turn, 1 s on, holds AI with page 8 four items ahead of the reader.
            e.ms = 12_000
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1_000))
            adapter.reading(4)
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse("the page under way goes on", e.canceled.getValue(8)())
            going.countDown()
            idleUntil("page 8 processed") { adapter.processedOf(adapter.decoded(source)).size == 2 }
            // Whatever the queue starts next reaches the worker before this.
            shadowOf(Looper.getMainLooper()).idle()
            worker.submit {}.get(Waits.LIVENESS_MS, TimeUnit.MILLISECONDS)
            assertEquals("nothing new while held", listOf(7, 8), e.asked.toList())
            adapter.release()
        } finally {
            worker.shutdownNow()
        }
    }

    @Test
    fun aHoldStopsThePageUnderWayOnceTheReaderHasPassedIt() {
        val worker = Executors.newSingleThreadExecutor()
        try {
            val e = Enhancer(processed, worker.asCoroutineDispatcher())
            val going = CountDownLatch(1)
            e.onEnhance = { if (it == 3) going.await(Waits.LIVENESS_MS, TimeUnit.MILLISECONDS) }
            val source = Source(8, plain)
            val adapter = PageAdapter(
                source = source, mode = PageAdapter.Mode.PAGED, onTap = { _, _ -> }, doubleTapZoom = false, preload = 7, enhancer = e
            )
            val rv = RecyclerView(context).apply {
                layoutManager = LinearLayoutManager(context, LinearLayoutManager.HORIZONTAL, false)
                this.adapter = adapter
                layOut(600, 900)
            }
            idleUntil("page 0 shown plain") { colorAt(rv, 0) == plain }
            settled(adapter)
            // Turns 1 s apart, pages taking half that: no hold; the page read and the next are processed.
            e.on = false
            e.ms = 500
            turns(adapter, 0 to 1_000L, 1 to 1_000L)
            e.on = true
            adapter.reading(2)
            idleUntil("page 2 processed, page 3 under way") { adapter.processedOf(adapter.decoded(source)).size == 1 && 3 in e.asked }
            // Pages take 5 s now: the next turn, 1 s on, holds AI for 1.2 s; page 3 is read and goes on.
            e.ms = 5_000
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1_000))
            adapter.reading(3)
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse("the page read goes on", e.canceled.getValue(3)())
            // Half a second on, still held, the reader passes page 3.
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
            adapter.reading(4)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue("the page passed stops", e.canceled.getValue(3)())
            going.countDown()
            // Whatever the queue starts next reaches the worker before this.
            worker.submit {}.get(Waits.LIVENESS_MS, TimeUnit.MILLISECONDS)
            shadowOf(Looper.getMainLooper()).idle()
            worker.submit {}.get(Waits.LIVENESS_MS, TimeUnit.MILLISECONDS)
            assertEquals("nothing new while held", listOf(2, 3), e.asked.toList())
            adapter.release()
        } finally {
            worker.shutdownNow()
        }
    }

    @Test
    fun thePagesAskedForAsAPageDoneAtOnceArrivesAreProcessed() {
        val e = Enhancer(processed, InlineOnce())
        val (adapter, rv) = reader(preload = 7, pages = 8, enhancer = e)
        idleUntil("page 0 shown plain") { colorAt(rv, 0) == plain }
        settled(adapter)
        // Turns 3, 3 and 6 s apart with nothing to process: a pace of 3 s, the last turn too slow for a hold.
        e.on = false
        turns(adapter, 0 to 3_000L, 1 to 3_000L, 2 to 6_000L)
        e.on = true
        // Page 3 ends before the main thread waits for it; its time then puts the work two items on, at 5 and 6.
        e.onEnhance = { e.ms = 5_000 }
        adapter.reading(3)
        idleUntil("three pages processed") { e.asked.size >= 3 }
        settled(adapter)
        assertEquals(listOf(3, 5, 6), e.asked.toList())
        adapter.release()
    }

    @Test
    fun aPageProcessedBeforeItsImageGetsItsDecodeShowsProcessed() {
        val source = Source(1, plain)
        val held = CountDownLatch(1).also { source.held[0] = it }
        try {
            // The page is processed as its decode's end is handled, ahead of the image waiting for that decode.
            val (adapter, rv) = reader(preload = 0, enhancer = Enhancer(processed, InlineOnce()), source = source)
            adapter.reading(0)
            held.countDown()
            idleUntil("page 0 shown") { shownBitmap(rv, 0) != null }
            assertEquals(processed, colorAt(rv, 0))
            adapter.release()
        } finally {
            held.countDown()
        }
    }

    @Test
    fun aContinuousColumnProcessesThePageReadThenTheNext() {
        val adapter = PageAdapter(
            source = Source(4, plain), mode = PageAdapter.Mode.CONTINUOUS, onTap = { _, _ -> }, doubleTapZoom = false,
            preload = 2, enhancer = enhancer
        )
        val rv = RecyclerView(context).apply {
            layoutManager = LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false)
            this.adapter = adapter
            layOut(600, 900)
        }
        idleUntil("page 0 shown plain") { colorAt(rv, 0) == plain }
        settled(adapter)
        adapter.reading(0)
        idleUntil("page 0 shown processed") { colorAt(rv, 0) == processed }
        assertEquals(processed, colorAt(rv, 0))
        assertEquals(0, enhancer.asked.first())
        adapter.release()
    }

    @Test
    fun aColumnWhosePagesOutgrowTheCacheStillProcessesThePageRead() {
        val adapter = PageAdapter(
            source = Source(4, plain), mode = PageAdapter.Mode.CONTINUOUS, onTap = { _, _ -> }, doubleTapZoom = false,
            preload = 2, enhancer = enhancer
        )
        // The cache stays at its least, room for one of the pages at 1600 x 2400.
        adapter.heapBytes = 1
        val rv = RecyclerView(context).apply {
            layoutManager = LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false)
            this.adapter = adapter
            layOut(1600, 1200)
        }
        idleUntil("page 0 shown plain") { colorAt(rv, 0) == plain }
        settled(adapter)
        adapter.reading(0)
        idleUntil("page 0 shown processed") { colorAt(rv, 0) == processed }
        settled(adapter)
        assertEquals("page 0 processed once", 1, enhancer.asked.count { it == 0 })
        adapter.release()
    }

    @Test
    fun busyIsHeardOnceWhileModelsWorkOnThePagesQueued() {
        val heard = ArrayList<Boolean>()
        val (adapter, rv) = reader()
        adapter.onAiBusy = { heard += it }
        val during = ArrayList<List<Boolean>>()
        enhancer.onEnhance = { during += heard.toList() }
        idleUntil("page 0 shown plain") { colorAt(rv, 0) == plain }
        settled(adapter)
        adapter.reading(0)
        idleUntil("two pages processed, busy over") { enhancer.asked.size >= 2 && heard.lastOrNull() == false }
        assertEquals(listOf(0, 1), enhancer.asked.toList())
        assertEquals("busy through both pages, the next screen's included", listOf(listOf(true), listOf(true)), during)
        assertEquals(listOf(true, false), heard)
        adapter.release()
        assertEquals(listOf(true, false), heard)
    }

    @Test
    fun pagesReadBackFromDiskAreNotBusy() {
        val heard = ArrayList<Boolean>()
        enhancer.kept += listOf(0, 1)
        val (adapter, rv) = reader()
        adapter.onAiBusy = { heard += it }
        idleUntil("page 0 shown plain") { colorAt(rv, 0) == plain }
        settled(adapter)
        adapter.reading(0)
        idleUntil("two pages processed") { enhancer.asked.size >= 2 }
        settled(adapter)
        assertEquals(processed, colorAt(rv, 0))
        assertTrue(heard.isEmpty())
        adapter.release()
    }

    @Test
    fun pagesNeedingNoModelAreNotBusy() {
        val heard = ArrayList<Boolean>()
        enhancer.unneeded = true
        val (adapter, rv) = reader()
        adapter.onAiBusy = { heard += it }
        idleUntil("page 0 shown plain") { colorAt(rv, 0) == plain }
        settled(adapter)
        adapter.reading(0)
        idleUntil("two pages processed") { enhancer.asked.size >= 2 }
        settled(adapter)
        assertTrue(heard.isEmpty())
        adapter.release()
    }

    @Test
    fun withAiOffNothingIsBusy() {
        val heard = ArrayList<Boolean>()
        enhancer.on = false
        val (adapter, rv) = reader()
        adapter.onAiBusy = { heard += it }
        idleUntil("page 0 shown plain") { colorAt(rv, 0) == plain }
        adapter.reading(0)
        settled(adapter)
        adapter.release()
        assertTrue(heard.isEmpty())
    }
}
