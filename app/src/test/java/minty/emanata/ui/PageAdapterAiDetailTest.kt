package minty.emanata.ui

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import minty.emanata.ai.AiOutcome
import minty.emanata.ai.Fallback
import minty.emanata.ai.PageEnhancer
import minty.emanata.reader.BitmapDetail
import minty.emanata.reader.Half
import minty.emanata.reader.PageDetail
import minty.emanata.reader.PageSource
import minty.emanata.reader.ProcessedDetail
import minty.emanata.reader.Region
import minty.emanata.reader.Scaling
import minty.emanata.reader.Target
import minty.emanata.testing.awaitUntil
import minty.emanata.testing.idleUntil
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Duration
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/** Zoomed views of processed pages draw from the model's full-size output, kept near the page read, made again when let go of. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PageAdapterAiDetailTest {
    private val plain = Color.rgb(200, 200, 200)
    private val processed = Color.rgb(10, 120, 30)

    /** A page every model ran on whole, told from one made at its reading size. */
    private val whole = Color.rgb(30, 40, 160)

    private fun filled(w: Int, h: Int, color: Int): Bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }

    /** Plain pages, counting the plain details loaded for zooms. */
    private inner class Source(override val pageCount: Int) : PageSource {
        val detailLoads = AtomicInteger()

        override fun loadPage(index: Int, target: Target): Bitmap {
            val plan = target.plan(1000.0, 1500.0)
            return filled(plan.width, plan.height, plain)
        }

        override fun loadDetail(index: Int, target: Target, maxBytes: Long): PageDetail {
            detailLoads.incrementAndGet()
            return BitmapDetail(filled(200, 300, plain))
        }

        override fun close() {}
    }

    /** A model's output for [page]: it says when it is freed, and fails if drawn from after. */
    private class Output(val page: Int, bitmap: Bitmap) : PageDetail {
        private val inner = BitmapDetail(bitmap)

        @Volatile
        var released = false
        override val byteCount: Long get() = inner.byteCount

        override fun render(region: Region, width: Int, height: Int, linear: Boolean, scaling: Scaling): Bitmap {
            check(!released) { "drawn from after it was freed" }
            return inner.render(region, width, height, linear, scaling)
        }

        override fun release() {
            released = true
            inner.release()
        }
    }

    private data class Ask(val page: Int, val remake: Boolean, val detailBytes: Long)

    /**
     * A model stand-in: every page [color], its output at twice the size kept as its detail when
     * asked for ([times] the size); pages [kept] read back from disk with none, unless remade; [later] puts pages off.
     * Pages remade take [remadeColor]; none is with [refused].
     * Pages with a gate in [slow] run until it opens or they are stopped, off the main thread ([worker]).
     */
    private inner class Enhancer(
        private val color: Int, private val times: Int = 2, private val pageMs: Long = 0,
        // On the main looper: the work runs as the tests idle it.
        override val worker: CoroutineDispatcher = Dispatchers.Main,
        private val remadeColor: Int = color
    ) : PageEnhancer {
        val asked: MutableList<Ask> = Collections.synchronizedList(ArrayList())
        val outputs: MutableList<Output> = Collections.synchronizedList(ArrayList())
        val kept: MutableSet<Int> = Collections.synchronizedSet(HashSet())

        /** The pages whose outputs were held as each page's was made, by its index. */
        val heldAsMade: MutableMap<Int, Set<Int>> = Collections.synchronizedMap(HashMap())

        /** Pages made with no detail unless remade, as those a model takes at their reading size. */
        val small: MutableSet<Int> = Collections.synchronizedSet(HashSet())

        /** Pages whose output, made at their printed size, is kept as their detail. */
        val printed: MutableSet<Int> = Collections.synchronizedSet(HashSet())

        val slow = ConcurrentHashMap<Int, CountDownLatch>()

        @Volatile
        var later = false

        /** Why pages are not remade; null: they are. */
        @Volatile
        var refused: Fallback? = null

        override fun enhances(source: PageSource): Boolean = true

        override fun readsReduced(source: PageSource, index: Int, target: Target, width: Int, height: Int): Boolean = index in small

        override fun chainKey(source: PageSource): String = "chain"

        override fun stored(source: PageSource, index: Int, target: Target, width: Int, height: Int): Boolean = index in kept

        override fun pageMs(source: PageSource): Long = pageMs

        /** The pages whose processed details are held. */
        fun pagesHeld(): Set<Int> = synchronized(outputs) { outputs.filter { !it.released }.map { it.page }.toSet() }

        override fun enhance(
            source: PageSource, index: Int, target: Target, width: Int, height: Int, held: () -> Boolean, models: () -> Unit,
            making: (Long) -> Unit, detailBytes: Long, remake: Boolean, canceled: () -> Boolean
        ): AiOutcome {
            asked += Ask(index, remake, detailBytes)
            if (later) return AiOutcome.Later
            if (remake) refused?.let { return AiOutcome.Skipped(it) }
            val color = if (remake) remadeColor else color
            models()
            making(minOf(width.toLong() * times * height * times * 4, detailBytes))
            heldAsMade[index] = pagesHeld()
            slow[index]?.let { gate -> while (!gate.await(5, TimeUnit.MILLISECONDS)) if (canceled()) return AiOutcome.Later }
            val output = if (detailBytes > 0 && (remake || index !in small || index in printed)) Output(index, filled(width * times, height * times, color)).also { outputs += it } else null
            return AiOutcome.Done(filled(width, height, color), detail = output?.let { ProcessedDetail(it, if (index in printed && !remake) width * times else 0) })
        }

        override fun readKept(
            source: PageSource, index: Int, target: Target, width: Int, height: Int, detailBytes: Long, canceled: () -> Boolean
        ): AiOutcome.Done = AiOutcome.Done(filled(width, height, color), stored = true)
    }

    private val context get() = ApplicationProvider.getApplicationContext<Application>()

    /** The detail budget the adapter reads from the device's RAM. */
    private val budget: Long
        get() = DetailStore.budget(ActivityManager.MemoryInfo().also { context.getSystemService(ActivityManager::class.java).getMemoryInfo(it) }.totalMem)

    private fun RecyclerView.layOut(w: Int, h: Int) {
        measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
        layout(0, 0, w, h)
    }

    private fun near(a: Int, b: Int): Boolean =
        abs(Color.red(a) - Color.red(b)) <= 2 && abs(Color.green(a) - Color.green(b)) <= 2 && abs(Color.blue(a) - Color.blue(b)) <= 2

    private fun middle(b: Bitmap?): Int? = b?.getPixel(b.width / 2, b.height / 2)

    private fun image(rv: RecyclerView, position: Int, slot: Int = 0): ZoomImageView? =
        (rv.findViewHolderForAdapterPosition(position) as? PageAdapter.PageHolder)?.images?.get(slot)

    private fun shownColor(rv: RecyclerView, position: Int, slot: Int = 0): Int? = middle((image(rv, position, slot)?.drawable as? BitmapDrawable)?.bitmap)

    /** The middle of a tile rendered for a zoom on [image], as its view asks for one. */
    private fun tileColor(image: ZoomImageView): Int {
        var tile: Bitmap? = null
        image.detailSource!!.render(Region(0.25, 0.25, 0.5, 0.5), 60, 90) { tile = it }
        idleUntil("the tile") { tile != null }
        return middle(tile)!!
    }

    private fun pass(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    private fun reader(source: Source, enhancer: Enhancer, twoPage: Boolean = false, w: Int = 600, h: Int = 900, preload: Int = 1): Pair<PageAdapter, RecyclerView> {
        val adapter = PageAdapter(
            source = source, mode = PageAdapter.Mode.PAGED, onTap = { _, _ -> }, doubleTapZoom = true, twoPage = twoPage, preload = preload,
            enhancer = enhancer
        )
        val rv = RecyclerView(context).apply {
            layoutManager = LinearLayoutManager(context, LinearLayoutManager.HORIZONTAL, false)
            itemAnimator = null
            this.adapter = adapter
            layOut(w, h)
        }
        return adapter to rv
    }

    private fun turnTo(adapter: PageAdapter, rv: RecyclerView, item: Int) {
        rv.scrollToPosition(item)
        rv.layOut(600, 900)
        adapter.reading(item)
        idleUntil("item $item shown processed") { shownColor(rv, item)?.let { near(it, processed) } == true }
    }

    @Test
    fun aSettledZoomOnAProcessedPageDrawsTheModelsOutput() {
        val source = Source(4)
        val enhancer = Enhancer(processed)
        val (adapter, rv) = reader(source, enhancer)
        idleUntil("page 0 shown plain") { shownColor(rv, 0) == plain }
        adapter.reading(0)
        idleUntil("page 0 shown processed") { shownColor(rv, 0)?.let { near(it, processed) } == true }
        assertEquals("a page alone has the whole budget", budget, enhancer.asked.first { it.page == 0 }.detailBytes)

        val image = image(rv, 0)!!
        image.zoomTo(3f, 300f, 450f)
        idleUntil("the zoom's tile", step = { pass(50) }) { image.detailShown != null }
        assertTrue(near(middle(image.detailShown)!!, processed))
        assertEquals("no plain page loaded for the zoom", 0, source.detailLoads.get())
        adapter.release()
        assertTrue(enhancer.outputs.all { it.released })
    }

    @Test
    fun bothPagesOfASpreadZoomFromTheirOwnProcessedPages() {
        val source = Source(4)
        val enhancer = Enhancer(processed)
        val (adapter, rv) = reader(source, enhancer, twoPage = true, w = 1200, h = 900)
        idleUntil("both pages shown plain") { shownColor(rv, 0, 0) == plain && shownColor(rv, 0, 1) == plain }
        adapter.reading(0)
        idleUntil("both pages shown processed") {
            listOf(0, 1).all { slot -> shownColor(rv, 0, slot)?.let { near(it, processed) } == true }
        }
        for (slot in 0..1) assertTrue(near(tileColor(image(rv, 0, slot)!!), processed))
        assertEquals(0, source.detailLoads.get())
        // Each page of the spread has half the budget, as a plain page's detail.
        val shares = enhancer.asked.filter { it.page in 0..1 }.map { it.detailBytes }
        assertEquals(listOf(budget / 2, budget / 2), shares)
        assertTrue(enhancer.outputs.none { it.released })
        adapter.release()
    }

    @Test
    fun turningOnLetsGoOfTheProcessedPagesLeftBehind() {
        // RAM enough for the largest budget: room for 10 outputs, so the budget lets none go.
        shadowOf(context.getSystemService(ActivityManager::class.java)).setMemoryInfo(ActivityManager.MemoryInfo().apply { totalMem = 8L shl 30 })
        assertTrue(budget >= 10 * 1200L * 1800 * 4)
        val source = Source(8)
        val enhancer = Enhancer(processed)
        val (adapter, rv) = reader(source, enhancer)
        idleUntil("page 0 shown plain") { shownColor(rv, 0) == plain }
        adapter.reading(0)
        idleUntil("page 0 shown processed") { shownColor(rv, 0)?.let { near(it, processed) } == true }
        idleUntil("item 1 processed") { enhancer.outputs.any { it.page == 1 && !it.released } }
        fun held() = enhancer.outputs.filter { !it.released }.map { it.page }.toSet()
        for (item in 1..5) {
            // The next page put off: no new output lets go of anything, only the turn itself.
            enhancer.later = true
            turnTo(adapter, rv, item)
            assertEquals("turned to item $item", setOf(item - 1, item), held())
            enhancer.later = false
            adapter.aiWake()
            idleUntil("item ${item + 1} processed") { enhancer.outputs.any { it.page == item + 1 && !it.released } }
            // Kept: the page before, the page read and the next.
            assertEquals("at item $item", setOf(item - 1, item, item + 1), held())
        }
        assertTrue((0..3).all { p -> enhancer.outputs.filter { it.page == p }.all { it.released } })
        adapter.release()
    }

    @Test
    fun theDetailAPageBeingMadeWillReplaceIsLetGoOfBeforeItsModelsRun() {
        // The least budget, 32 MB: one output of 1800 x 2700, not two.
        shadowOf(context.getSystemService(ActivityManager::class.java)).setMemoryInfo(ActivityManager.MemoryInfo().apply { totalMem = 256L shl 20 })
        val size = 1800L * 2700 * 4
        assertTrue(budget in size until 2 * size)
        val source = Source(4)
        val enhancer = Enhancer(processed, times = 3)
        val (adapter, rv) = reader(source, enhancer)
        idleUntil("page 0 shown plain") { shownColor(rv, 0) == plain }
        adapter.reading(0)
        idleUntil("item 1 processed") { enhancer.outputs.any { it.page == 1 } }
        // Farther than the page read, item 1's own output is the one that goes.
        assertEquals("page 0 keeps its own while item 1 is made", setOf(0), enhancer.heldAsMade[1])
        turnTo(adapter, rv, 1)
        idleUntil("item 2 processed") { enhancer.outputs.any { it.page == 2 } }
        assertEquals("the page before gave way as item 2 was made", emptySet<Int>(), enhancer.heldAsMade[2])
        adapter.release()
    }

    @Test
    fun aPageStartedTwoItemsAheadTakesTheRoomOfThePageBeforeAtTheNextTurn() {
        // RAM for 45 MB of details: two outputs of 1800 x 2700, not three.
        shadowOf(context.getSystemService(ActivityManager::class.java)).setMemoryInfo(ActivityManager.MemoryInfo().apply { totalMem = 720L shl 20 })
        val size = 1800L * 2700 * 4
        assertTrue(budget in 2 * size until 3 * size)
        val thread = Executors.newSingleThreadExecutor()
        val enhancer = Enhancer(processed, times = 3, pageMs = 31_000, worker = thread.asCoroutineDispatcher())
        try {
            val (adapter, rv) = reader(Source(8), enhancer, preload = 2)
            idleUntil("page 0 shown plain") { shownColor(rv, 0) == plain }
            adapter.reading(0)
            for (item in 1..2) {
                idleUntil("item $item processed") { item in enhancer.pagesHeld() }
                pass(40_000)
                if (item == 2) enhancer.slow += mapOf(3 to CountDownLatch(1), 4 to CountDownLatch(1))
                turnTo(adapter, rv, item)
            }
            // A page takes 31 s, a turn comes every 40 s: done 9 s before the turn, item 3 is followed by item 4.
            idleUntil("item 3 under way") { 3 in enhancer.heldAsMade }
            pass(31_000)
            enhancer.slow.getValue(3).countDown()
            idleUntil("item 4 under way") { 4 in enhancer.heldAsMade }
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("the page read and the next, both nearer than item 4", setOf(2, 3), enhancer.pagesHeld())
            pass(9_000)
            turnTo(adapter, rv, 3)
            assertEquals("the page before gave way at the turn", setOf(3), enhancer.pagesHeld())
            assertTrue("item 4 still under way", enhancer.outputs.none { it.page == 4 })
            enhancer.slow.getValue(4).countDown()
            idleUntil("item 4 processed") { 4 in enhancer.pagesHeld() }
            assertEquals(setOf(3, 4), enhancer.pagesHeld())
            adapter.release()
        } finally {
            enhancer.slow.values.forEach { it.countDown() }
            thread.shutdown()
        }
    }

    @Test
    fun aheadDetailsStayAfterAiWorkEnds() {
        // RAM enough for the largest budget: the budget lets none go.
        shadowOf(context.getSystemService(ActivityManager::class.java)).setMemoryInfo(ActivityManager.MemoryInfo().apply { totalMem = 8L shl 30 })
        val source = Source(8)
        val enhancer = Enhancer(processed)
        val (adapter, rv) = reader(source, enhancer)
        idleUntil("page 0 shown plain") { shownColor(rv, 0) == plain }
        adapter.reading(0)
        idleUntil("item 1 processed") { enhancer.outputs.any { it.page == 1 } }
        turnTo(adapter, rv, 1)
        idleUntil("item 2 processed") { enhancer.outputs.any { it.page == 2 } }
        // Back to item 0: items 0 and 1 are done, so AI work has nothing left to do.
        turnTo(adapter, rv, 0)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(3, enhancer.outputs.size)
        // Item 2, two ahead, keeps its detail.
        assertEquals(setOf(0, 1, 2), enhancer.outputs.filter { !it.released }.map { it.page }.toSet())
        adapter.release()
    }

    @Test
    fun turningBackLetsGoOfTheProcessedPagesFarAhead() {
        shadowOf(context.getSystemService(ActivityManager::class.java)).setMemoryInfo(ActivityManager.MemoryInfo().apply { totalMem = 8L shl 30 })
        assertTrue(budget >= 10 * 1200L * 1800 * 4)
        val source = Source(8)
        val enhancer = Enhancer(processed)
        val (adapter, rv) = reader(source, enhancer)
        idleUntil("page 0 shown plain") { shownColor(rv, 0) == plain }
        adapter.reading(0)
        idleUntil("page 0 shown processed") { shownColor(rv, 0)?.let { near(it, processed) } == true }
        for (item in 1..7) turnTo(adapter, rv, item)
        idleUntil("item 7 processed") { enhancer.outputs.any { it.page == 7 } }
        for (item in 6 downTo 0) {
            turnTo(adapter, rv, item)
            shadowOf(Looper.getMainLooper()).idle()
            val far = enhancer.outputs.filter { it.page > item + AiLead.MAX + 1 || it.page < item - 1 }
            assertTrue("at item $item, held far: ${far.filter { !it.released }.map { it.page }}", far.all { it.released })
        }
        // By the end, items 6 and 7 were among those far ahead.
        assertTrue(enhancer.outputs.any { it.page == 6 } && enhancer.outputs.any { it.page == 7 })
        adapter.release()
    }

    @Test
    fun aLetGoProcessedPageZoomsPlainUntilMadeAgainThenTheTileIsRedrawn() {
        val source = Source(4)
        val enhancer = Enhancer(processed)
        val (adapter, rv) = reader(source, enhancer)
        idleUntil("page 0 shown plain") { shownColor(rv, 0) == plain }
        adapter.reading(0)
        idleUntil("page 0 shown processed") { shownColor(rv, 0)?.let { near(it, processed) } == true }
        adapter.trimMemory()
        assertTrue(enhancer.outputs.single { it.page == 0 }.released)

        // Put off for now: the zoom shows the plain page meanwhile, and asks for the processed one again.
        enhancer.later = true
        val image = image(rv, 0)!!
        image.zoomTo(3f, 300f, 450f)
        idleUntil("the zoom's tile", step = { pass(50) }) { image.detailShown != null }
        assertTrue(near(middle(image.detailShown)!!, plain))
        assertEquals(1, source.detailLoads.get())
        assertEquals(Ask(0, remake = true, detailBytes = budget), enhancer.asked.last())

        enhancer.later = false
        adapter.aiWake()
        idleUntil("the tile drawn from the page made again", step = { pass(50) }) {
            middle(image.detailShown)?.let { near(it, processed) } == true
        }
        assertEquals(2, enhancer.outputs.count { it.page == 0 })
        assertEquals("loaded once, for the fallback", 1, source.detailLoads.get())
        // Made once: further zooms draw from it.
        val asks = enhancer.asked.size
        assertTrue(near(tileColor(image), processed))
        assertEquals(asks, enhancer.asked.size)
        adapter.release()
    }

    @Test
    fun aPageMadeAtItsReadingSizeIsMadeAgainWholeAtItsFirstZoom() {
        val source = Source(4)
        val enhancer = Enhancer(processed).apply { small += 0 }
        val (adapter, rv) = reader(source, enhancer)
        idleUntil("page 0 shown plain") { shownColor(rv, 0) == plain }
        adapter.reading(0)
        idleUntil("page 0 shown processed") { shownColor(rv, 0)?.let { near(it, processed) } == true }
        idleUntil("page 1 processed") { enhancer.outputs.any { it.page == 1 } }
        assertTrue("not made again while it is read as it fits", enhancer.asked.none { it.remake })
        val image = image(rv, 0)!!
        image.zoomTo(3f, 300f, 450f)
        idleUntil("the zoom drawn from the page made whole", step = { pass(50) }) { image.detailShown?.let { near(middle(it)!!, processed) } == true }
        assertEquals(listOf(Ask(0, remake = true, detailBytes = budget)), enhancer.asked.filter { it.remake })
        assertTrue(near(tileColor(image), processed))
        assertEquals("once", 1, enhancer.asked.count { it.remake })
        adapter.release()
    }

    /** Item 0 of [adapter] laid out as [name], [w] x [h]; its pages are in [slots], and [zoomed] of them take the zoom. */
    private class Layout(val name: String, val adapter: PageAdapter, val w: Int, val h: Int, val slots: IntRange = 0..0, val zoomed: IntRange = slots)

    private fun layouts(source: PageSource, enhancer: Enhancer): List<() -> Layout> {
        fun adapter(mode: PageAdapter.Mode = PageAdapter.Mode.PAGED, twoPage: Boolean = false, layout: PageLayout? = null) = PageAdapter(
            source = source, mode = mode, onTap = { _, _ -> }, doubleTapZoom = true, twoPage = twoPage, preload = 1, enhancer = enhancer, pageLayout = layout
        )
        return listOf(
            { Layout("paged", adapter(), 600, 900) },
            { Layout("continuous", adapter(PageAdapter.Mode.CONTINUOUS), 600, 900) },
            { Layout("a pair", adapter(twoPage = true), 1200, 900, 0..1) },
            {
                val halves = PageLayout.of(listOf(intArrayOf(0, 1), intArrayOf(2, 3)), spread = true, rtl = false, joined = setOf(0))
                Layout("a picture in two files", adapter(layout = halves), 1200, 900, 0..1, zoomed = 0..0)
            },
            {
                val split = PageLayout(false, views = listOf(listOf(PageLayout.Part(0, Half.LEFT)), listOf(PageLayout.Part(0, Half.RIGHT)), listOf(PageLayout.Part(1))))
                Layout("half a page", adapter(layout = split), 600, 900)
            },
            { Layout("a turned picture", adapter().also { it.turnsImage = { true } }, 600, 900) }
        )
    }

    private fun show(layout: Layout): RecyclerView = RecyclerView(context).apply {
        layoutManager = LinearLayoutManager(context, if (layout.name == "continuous") LinearLayoutManager.VERTICAL else LinearLayoutManager.HORIZONTAL, false)
        itemAnimator = null
        adapter = layout.adapter
        layOut(layout.w, layout.h)
    }

    /** What item 0 shows in [slots]: each page's bitmap and the zoom's tile over it, if any. */
    private fun shown(rv: RecyclerView, slots: IntRange): List<Int> =
        slots.flatMap { slot -> listOfNotNull(shownColor(rv, 0, slot), middle(image(rv, 0, slot)!!.detailShown)) }

    @Test
    fun aZoomOnAPageMadeAtItsReadingSizeNeverShowsThePlainPage() {
        val count = layouts(Source(4), Enhancer(processed)).size
        for (i in 0 until count) {
            val source = Source(4)
            val enhancer = Enhancer(processed, remadeColor = whole).apply { small += 0..3 }
            val layout = layouts(source, enhancer)[i]()
            val name = layout.name
            val rv = show(layout)
            fun images() = layout.zoomed.map { image(rv, 0, it)!! }
            fun assertNeverPlain() {
                val colors = shown(rv, layout.slots)
                assertTrue("$name: a page in each slot", colors.size >= layout.slots.count())
                assertTrue("$name shows ${colors.map(Integer::toHexString)}", colors.all { near(it, processed) || near(it, whole) })
                assertEquals("$name: no plain page loaded", 0, source.detailLoads.get())
            }
            idleUntil("$name shown plain") { layout.slots.all { shownColor(rv, 0, it) == plain } }
            layout.adapter.reading(0)
            idleUntil("$name shown processed") { layout.slots.all { s -> shownColor(rv, 0, s)?.let { near(it, processed) } == true } }

            // The whole page is put off: zoomed, still, panned and zoomed further, the page made shows, enlarged.
            enhancer.later = true
            // Two pages as one picture are zoomed where they meet, so both show.
            val across = if (layout.zoomed == layout.slots) 100f else layout.w / 2f
            for (image in images()) {
                image.detailSource!!.prepare()
                image.zoomTo(3f, across, 200f)
            }
            for (step in 1..20) {
                pass(40)
                if (step == 10) images().forEach { it.zoomTo(4f, across, 500f) }
                assertNeverPlain()
            }
            assertTrue("$name: no tile yet", layout.slots.all { image(rv, 0, it)!!.detailShown == null })
            assertEquals("$name: made whole for the zoom", 0, enhancer.asked.last { it.remake }.page)

            val places = images().map { it.place()!! }
            enhancer.later = false
            layout.adapter.aiWake()
            idleUntil("$name zoomed into the page made whole", step = {
                pass(20)
                assertNeverPlain()
            }) { layout.slots.all { s -> middle(image(rv, 0, s)!!.detailShown)?.let { near(it, whole) } == true } }
            for ((image, before) in images().zip(places)) {
                val now = image.place()!!
                assertEquals("$name: zoom", before.zoom, now.zoom, 0.01f)
                assertEquals("$name: across", before.x, now.x, 0.01f)
                assertEquals("$name: down", before.y, now.y, 0.01f)
            }
            // Panned on, and back to fit.
            images().forEach { it.zoomTo(3.5f, 50f, 50f) }
            repeat(10) {
                pass(40)
                assertNeverPlain()
            }
            images().forEach { it.zoomTo(0f, 50f, 50f) }
            pass(400)
            assertNeverPlain()
            layout.adapter.release()
        }
    }

    @Test
    fun aPageMadeAtItsReadingSizeStaysEnlargedWhereItIsNotMadeWhole() {
        for (why in listOf(Fallback.TIMEOUT, Fallback.FAILED, Fallback.UNOPENED)) {
            val source = Source(4)
            val enhancer = Enhancer(processed).apply {
                small += 0
                refused = why
            }
            val (adapter, rv) = reader(source, enhancer)
            idleUntil("page 0 shown plain") { shownColor(rv, 0) == plain }
            adapter.reading(0)
            idleUntil("page 0 shown processed") { shownColor(rv, 0)?.let { near(it, processed) } == true }
            val image = image(rv, 0)!!
            image.zoomTo(3f, 300f, 450f)
            idleUntil("asked for whole", step = { pass(50) }) { enhancer.asked.any { it.remake } }
            for (step in 1..10) {
                image.zoomTo(3f + step % 2, 60f * step, 450f)
                pass(300)
                assertEquals("$why", null, image.detailShown)
                assertTrue(near(shownColor(rv, 0)!!, processed))
            }
            assertEquals("asked for once", 1, enhancer.asked.count { it.remake })
            assertEquals("no plain page loaded", 0, source.detailLoads.get())
            adapter.release()
        }
    }

    @Test
    fun aPageMadeAtItsReadingSizeAndReadBackFromDiskIsEnlargedUntilMadeWhole() {
        val source = Source(4)
        val enhancer = Enhancer(processed, remadeColor = whole).apply {
            small += 0
            kept += 0
        }
        val (adapter, rv) = reader(source, enhancer)
        idleUntil("page 0 shown plain") { shownColor(rv, 0) == plain }
        adapter.reading(0)
        idleUntil("page 0 shown processed") { shownColor(rv, 0)?.let { near(it, processed) } == true }
        enhancer.later = true
        val image = image(rv, 0)!!
        image.zoomTo(3f, 300f, 450f)
        pass(1_000)
        assertEquals(null, image.detailShown)
        enhancer.later = false
        adapter.aiWake()
        idleUntil("the zoom drawn from the page made whole", step = { pass(50) }) { middle(image.detailShown)?.let { near(it, whole) } == true }
        assertEquals(0, source.detailLoads.get())
        adapter.release()
    }

    @Test
    fun aPageMadeAtItsPrintedSizeZoomsFromThatOutputUpToItsSize() {
        val source = Source(4)
        val enhancer = Enhancer(processed, remadeColor = whole).apply {
            small += 0
            printed += 0
        }
        val (adapter, rv) = reader(source, enhancer)
        idleUntil("page 0 shown plain") { shownColor(rv, 0) == plain }
        adapter.reading(0)
        idleUntil("page 0 shown processed") { shownColor(rv, 0)?.let { near(it, processed) } == true }
        val image = image(rv, 0)!!
        for (zoom in listOf(1.5f, 2f)) {
            image.detailSource!!.prepare()
            image.zoomTo(zoom, 300f, 450f)
            pass(1_000)
            idleUntil("a tile at $zoom", step = { pass(50) }) { middle(image.detailShown)?.let { near(it, processed) } == true }
            assertTrue("sharp at $zoom, no model run", enhancer.asked.none { it.remake })
        }
        // Past it: enlarged until the page is made whole.
        enhancer.later = true
        image.zoomTo(3f, 300f, 450f)
        pass(1_000)
        assertTrue(near(middle(image.detailShown)!!, processed))
        assertTrue(enhancer.asked.any { it.page == 0 && it.remake })
        enhancer.later = false
        adapter.aiWake()
        idleUntil("the zoom drawn from the page made whole", step = { pass(50) }) { middle(image.detailShown)?.let { near(it, whole) } == true }
        // Let go of, the page as it shows is enlarged.
        enhancer.later = true
        adapter.trimMemory()
        image.zoomTo(3.5f, 100f, 100f)
        pass(1_000)
        assertEquals(null, image.detailShown)
        assertEquals(0, source.detailLoads.get())
        adapter.release()
    }

    @Test
    fun aPageMadeAtItsPrintedSizeIsMadeAnewAtANewFit() {
        val source = Source(4)
        val enhancer = Enhancer(processed).apply {
            small += 0
            printed += 0
        }
        val (adapter, rv) = reader(source, enhancer)
        idleUntil("page 0 shown plain") { shownColor(rv, 0) == plain }
        adapter.reading(0)
        idleUntil("page 0 shown processed") { shownColor(rv, 0)?.let { near(it, processed) } == true }
        enhancer.later = true
        rv.layOut(900, 600)
        idleUntil("page 0 plain at the turned screen's size", step = { rv.layOut(900, 600) }) { shownColor(rv, 0) == plain }
        assertTrue("its output of the other fit let go of", enhancer.outputs.single { it.page == 0 }.released)
        enhancer.later = false
        adapter.aiWake()
        idleUntil("page 0 processed anew", step = { rv.layOut(900, 600) }) { shownColor(rv, 0)?.let { near(it, processed) } == true }
        assertTrue("for no zoom", enhancer.asked.none { it.remake })
        assertEquals("its own output kept", 1, enhancer.outputs.count { it.page == 0 && !it.released })
        adapter.release()
    }

    @Test
    fun aPageMadeAtItsReadingSizeWhileZoomedTakesThePlainTilesPlace() {
        val source = Source(4)
        val enhancer = Enhancer(processed).apply {
            small += 0
            refused = Fallback.TIMEOUT
            later = true
        }
        val (adapter, rv) = reader(source, enhancer)
        idleUntil("page 0 shown plain") { shownColor(rv, 0) == plain }
        adapter.reading(0)
        val image = image(rv, 0)!!
        image.zoomTo(3f, 300f, 450f)
        idleUntil("the plain page's tile", step = { pass(50) }) { image.detailShown != null }
        enhancer.later = false
        adapter.aiWake()
        // Panned without a rest: the view never settles.
        var panned = 0f
        fun pan() {
            panned = 30f - panned
            image.zoomTo(3f + panned / 100f, 300f, 450f)
        }
        idleUntil("page 0 shown processed", step = ::pan) { shownColor(rv, 0)?.let { near(it, processed) } == true }
        assertEquals("the plain tile went with the plain page", null, image.detailShown)
        repeat(20) {
            pan()
            pass(50)
            assertEquals("no tile while panned", null, image.detailShown)
        }
        pass(1_000)
        assertEquals("nor at rest", null, image.detailShown)
        assertTrue(image.isZoomed)
        adapter.release()
    }

    @Test
    fun aPageMadeAtItsPrintedSizeWhileZoomedTakesThePlainTilesPlace() {
        val source = Source(4)
        val enhancer = Enhancer(processed).apply {
            small += 0
            printed += 0
            later = true
        }
        val (adapter, rv) = reader(source, enhancer)
        idleUntil("page 0 shown plain") { shownColor(rv, 0) == plain }
        adapter.reading(0)
        val image = image(rv, 0)!!
        image.zoomTo(1.5f, 300f, 450f)
        idleUntil("the plain page's tile", step = { pass(50) }) { image.detailShown != null }
        enhancer.later = false
        adapter.aiWake()
        idleUntil("page 0 shown processed") { shownColor(rv, 0)?.let { near(it, processed) } == true }
        assertEquals("the plain tile went with the plain page", null, image.detailShown)
        idleUntil("a tile of its own output", step = { pass(50) }) { middle(image.detailShown)?.let { near(it, processed) } == true }
        adapter.release()
    }

    /** Attaches [rv] to a window. */
    private fun putOnScreen(rv: RecyclerView, w: Int, h: Int) {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        activity.setContentView(FrameLayout(activity).apply { addView(rv, FrameLayout.LayoutParams(w, h)) })
    }

    /** Item 0 of a reader on screen, [h] px high, made at its reading size and zoomed, its page made whole put off so far. */
    private fun zoomedOnScreen(enhancer: Enhancer, mode: PageAdapter.Mode, h: Int, check: (PageAdapter, RecyclerView, () -> Unit) -> Unit) {
        enhancer.small += 0..5
        val source = Source(6)
        val adapter = PageAdapter(source = source, mode = mode, onTap = { _, _ -> }, doubleTapZoom = true, preload = 1, enhancer = enhancer)
        val rv = RecyclerView(context).apply {
            layoutManager = LinearLayoutManager(context, if (mode == PageAdapter.Mode.CONTINUOUS) LinearLayoutManager.VERTICAL else LinearLayoutManager.HORIZONTAL, false)
            itemAnimator = null
            this.adapter = adapter
        }
        putOnScreen(rv, 600, h)
        fun layOut() = rv.layOut(600, h)
        layOut()
        idleUntil("page 0 shown plain", step = ::layOut) { shownColor(rv, 0) == plain }
        adapter.reading(0)
        idleUntil("pages 0 and 1 processed", step = ::layOut) {
            shownColor(rv, 0)?.let { near(it, processed) } == true && enhancer.asked.any { it.page == 1 }
        }
        enhancer.later = true
        image(rv, 0)!!.zoomTo(3f, 300f, 450f)
        idleUntil("asked for whole", step = { pass(50) }) { enhancer.asked.any { it.page == 0 && it.remake } }
        check(adapter, rv, ::layOut)
        assertEquals("no plain page loaded", 0, source.detailLoads.get())
        adapter.release()
    }

    /** Waits, the view left alone, until item 0's zoom is drawn from the page made whole. */
    private fun awaitWhole(rv: RecyclerView) =
        idleUntil("the zoom drawn from the page made whole", step = { pass(50) }) { middle(image(rv, 0)?.detailShown)?.let { near(it, whole) } == true }

    @Test
    fun aZoomedPageSwipedBackToIsMadeWholeWithoutBeingMoved() {
        // Dragged back in for that long before the pager says it is read.
        for (dragMs in listOf(0L, 50L, 1_000L)) {
            val enhancer = Enhancer(processed, remadeColor = whole)
            zoomedOnScreen(enhancer, PageAdapter.Mode.PAGED, 900) { adapter, rv, layOut ->
                rv.scrollToPosition(1)
                layOut()
                adapter.reading(1)
                enhancer.later = false
                adapter.aiWake()
                idleUntil("page 2 made ahead", step = { pass(50) }) { enhancer.asked.any { it.page == 2 } }
                pass(1_000)
                assertTrue("not made while turned away from", enhancer.outputs.none { it.page == 0 })

                rv.scrollToPosition(0)
                layOut()
                assertTrue("zoomed still", image(rv, 0)!!.isZoomed)
                pass(dragMs)
                assertTrue("not made before it is read", enhancer.outputs.none { it.page == 0 })
                adapter.reading(0)
                awaitWhole(rv)
                assertEquals("made whole once", 1, enhancer.outputs.count { it.page == 0 })
            }
        }
    }

    @Test
    fun aZoomedPageOfAColumnIsMadeWholeWhileAnotherIsRead() {
        val enhancer = Enhancer(processed, remadeColor = whole)
        zoomedOnScreen(enhancer, PageAdapter.Mode.CONTINUOUS, 1400) { adapter, rv, layOut ->
            // Its lower part stays on screen above page 1, which is read now.
            rv.scrollBy(0, 500)
            layOut()
            adapter.reading(1)
            assertTrue(image(rv, 0)!!.isAttachedToWindow)
            enhancer.later = false
            adapter.aiWake()
            awaitWhole(rv)
            val asked = enhancer.asked.toList()
            assertTrue("after the page read ahead", asked.indexOfFirst { it.page == 2 } in 0 until asked.indexOfLast { it.page == 0 && it.remake })
            assertEquals("made whole once", 1, enhancer.outputs.count { it.page == 0 })
        }
    }

    @Test
    fun aZoomedPageOfAColumnNotMadeWholeIsAskedForOnce() {
        val enhancer = Enhancer(processed)
        zoomedOnScreen(enhancer, PageAdapter.Mode.CONTINUOUS, 1400) { adapter, rv, layOut ->
            rv.scrollBy(0, 500)
            layOut()
            adapter.reading(1)
            enhancer.refused = Fallback.TIMEOUT
            enhancer.later = false
            adapter.aiWake()
            idleUntil("page 2 made ahead", step = { pass(50) }) { enhancer.asked.any { it.page == 2 } }
            pass(1_000)
            val asks = enhancer.asked.count { it.page == 0 && it.remake }
            repeat(5) {
                image(rv, 0)!!.zoomTo(3f + it % 2, 300f, 450f)
                pass(300)
            }
            assertEquals("not again while it stays on screen", asks, enhancer.asked.count { it.page == 0 && it.remake })
            assertEquals(null, image(rv, 0)!!.detailShown)
        }
    }

    @Test
    fun aZoomBeforeTheEndOfThePagesNewDecodeIsHandledHasItProcessedOnce() {
        val source = Source(40)
        // Each page is done at once, before anything queued on the main thread runs.
        val enhancer = Enhancer(processed, worker = Dispatchers.Unconfined)
        val (adapter, rv) = reader(source, enhancer, preload = 0)
        putOnScreen(rv, 600, 900)
        idleUntil("page 0 shown plain", step = { rv.layOut(600, 900) }) { shownColor(rv, 0) == plain }
        adapter.reading(0)
        idleUntil("page 0 shown processed") { shownColor(rv, 0)?.let { near(it, processed) } == true }
        adapter.trimMemory()
        val asks = enhancer.asked.size
        fun bind(item: Int) = adapter.onBindViewHolder(adapter.onCreateViewHolder(rv, adapter.getItemViewType(item)), item)
        fun cached(page: Int) = adapter.decoded(source).keys.any { it.page == page }
        // Page 0 leaves the smallest cache for others and is decoded again, the main thread not yet told.
        adapter.heapBytes = 1
        for (item in 2 until 40) bind(item)
        awaitUntil("the others decoded") { adapter.running == 0 }
        assertFalse("page 0 out of the cache", cached(0))
        bind(0)
        awaitUntil("page 0 decoded again") { adapter.running == 0 }
        assertTrue("page 0 cached, its decode's end not handled", cached(0) && adapter.decoding)
        image(rv, 0)!!.zoomTo(3f, 300f, 450f)
        image(rv, 0)!!.detailSource!!.prepare()
        idleUntil("the decodes handled") { !adapter.decoding }
        assertEquals(listOf(Ask(0, remake = false, detailBytes = budget)), enhancer.asked.drop(asks))
        adapter.release()
    }

    @Test
    fun aPageMadeAgainForAZoomCountsAsShownSinceItFirstShowedForTheAiPace() {
        val source = Source(4)
        val enhancer = Enhancer(processed)
        val (adapter, rv) = reader(source, enhancer)
        val finished = ArrayList<Boolean>()
        adapter.onAiSample = { _, done -> finished += done }
        idleUntil("page 0 shown plain") { shownColor(rv, 0) == plain }
        adapter.reading(0)
        idleUntil("page 0 shown processed") { shownColor(rv, 0)?.let { near(it, processed) } == true }
        turnTo(adapter, rv, 1)
        pass(4_000)
        adapter.trimMemory()
        val image = image(rv, 1)!!
        image.zoomTo(3f, 300f, 450f)
        idleUntil("page 1 made again for the zoom", step = { pass(50) }) { enhancer.outputs.count { it.page == 1 } == 2 }
        // Left right after the remake: page 1 still showed processed for over 3 s.
        turnTo(adapter, rv, 2)
        assertEquals(listOf(true), finished)
        adapter.release()
    }

    @Test
    fun aPageReadBackFromDiskAndMadeAgainForAZoomIsNoSampleForTheAiPace() {
        val source = Source(4)
        val enhancer = Enhancer(processed)
        enhancer.kept += 1
        val (adapter, rv) = reader(source, enhancer)
        val finished = ArrayList<Boolean>()
        adapter.onAiSample = { _, done -> finished += done }
        idleUntil("page 0 shown plain") { shownColor(rv, 0) == plain }
        adapter.reading(0)
        idleUntil("page 0 shown processed") { shownColor(rv, 0)?.let { near(it, processed) } == true }
        turnTo(adapter, rv, 1)
        pass(2_000)
        val image = image(rv, 1)!!
        image.zoomTo(3f, 300f, 450f)
        idleUntil("page 1 made for the zoom", step = { pass(50) }) { enhancer.outputs.any { it.page == 1 } }
        turnTo(adapter, rv, 2)
        assertEquals("page 1 needed no run to show", emptyList<Boolean>(), finished)
        adapter.release()
    }

    @Test
    fun aPageReadBackFromDiskHasItsProcessedDetailMadeForAZoom() {
        val source = Source(4)
        val enhancer = Enhancer(processed)
        enhancer.kept += 0
        val (adapter, rv) = reader(source, enhancer)
        idleUntil("page 0 shown plain") { shownColor(rv, 0) == plain }
        adapter.reading(0)
        idleUntil("page 0 shown processed") { shownColor(rv, 0)?.let { near(it, processed) } == true }
        assertTrue(enhancer.outputs.none { it.page == 0 })

        enhancer.later = true
        val image = image(rv, 0)!!
        assertTrue(near(tileColor(image), plain))
        assertTrue(enhancer.asked.last().let { it.page == 0 && it.remake })
        enhancer.later = false
        adapter.aiWake()
        idleUntil("page 0 made again") { enhancer.outputs.any { it.page == 0 } }
        assertTrue(near(tileColor(image), processed))
        adapter.release()
    }

    @Test
    fun aNewShapeLetsGoOfTheProcessedDetailsOfThePagesProcessedAnewOnly() {
        // RAM enough for the largest budget: the budget lets none go.
        shadowOf(context.getSystemService(ActivityManager::class.java)).setMemoryInfo(ActivityManager.MemoryInfo().apply { totalMem = 8L shl 30 })
        val source = Source(4)
        val enhancer = Enhancer(processed)
        val (adapter, rv) = reader(source, enhancer)
        idleUntil("page 0 shown plain") { shownColor(rv, 0) == plain }
        adapter.reading(0)
        idleUntil("pages 0 and 1 processed") { listOf(0, 1).all { p -> enhancer.outputs.any { it.page == p } } }

        // Page 0 is read otherwise now, and put off: until it is processed anew it shows and zooms plain.
        enhancer.later = true
        adapter.aiReplanned { _, index, _, _, _ -> index == 0 }
        idleUntil("page 0 shown plain again", step = { rv.layOut(600, 900) }) { shownColor(rv, 0) == plain }
        idleUntil("page 0 asked for anew") { enhancer.asked.count { it.page == 0 } == 2 }
        assertTrue("page 0's detail let go of", enhancer.outputs.single { it.page == 0 }.released)
        assertTrue(near(tileColor(image(rv, 0)!!), plain))

        enhancer.later = false
        adapter.aiWake()
        idleUntil("page 0 processed anew") { enhancer.outputs.count { it.page == 0 } == 2 }
        assertTrue(near(tileColor(image(rv, 0)!!), processed))
        shadowOf(Looper.getMainLooper()).idle()
        // Page 1, read as before, keeps its detail and is not made again.
        assertFalse("page 1's detail kept", enhancer.outputs.single { it.page == 1 }.released)
        assertEquals(1, enhancer.asked.count { it.page == 1 })
        adapter.release()
    }

    @Test
    fun aNewShapeLetsGoOfTheProcessedDetailOfAPageNotShownProcessedThatItReadsOtherwise() {
        // RAM enough for the largest budget: the budget lets none go.
        shadowOf(context.getSystemService(ActivityManager::class.java)).setMemoryInfo(ActivityManager.MemoryInfo().apply { totalMem = 8L shl 30 })
        val source = Source(4)
        val enhancer = Enhancer(processed)
        val (adapter, rv) = reader(source, enhancer)
        idleUntil("page 0 shown plain") { shownColor(rv, 0) == plain }
        adapter.reading(0)
        idleUntil("pages 0 and 1 processed") { listOf(0, 1).all { p -> enhancer.outputs.any { it.page == p } } }

        // A turned screen: page 1, off screen, is decoded afresh at the new size and put off, so it
        // shows plain there while its output, made at the old size, is still held.
        enhancer.later = true
        rv.layOut(900, 600)
        idleUntil("page 1 asked for at the new size", step = { rv.layOut(900, 600) }) { enhancer.asked.count { it.page == 1 } == 2 }
        assertFalse(enhancer.outputs.single { it.page == 1 }.released)

        // Page 1 is read otherwise now, and its new output is on disk, read back with no detail.
        enhancer.kept += 1
        adapter.aiReplanned { _, index, _, _, _ -> index == 1 }
        assertTrue("page 1's old output let go of", enhancer.outputs.single { it.page == 1 }.released)
        assertFalse("page 0's output kept", enhancer.outputs.single { it.page == 0 }.released)

        enhancer.later = false
        adapter.aiWake()
        rv.scrollToPosition(1)
        rv.layOut(900, 600)
        adapter.reading(1)
        idleUntil("page 1 shown processed", step = { rv.layOut(900, 600) }) { shownColor(rv, 1)?.let { near(it, processed) } == true }
        assertEquals("read back from disk", 1, enhancer.outputs.count { it.page == 1 })

        // Its zoom has the output made again rather than drawing the old models' output.
        enhancer.later = true
        val image = image(rv, 1)!!
        assertTrue(near(tileColor(image), plain))
        assertTrue(enhancer.asked.any { it.page == 1 && it.remake })
        enhancer.later = false
        adapter.aiWake()
        idleUntil("page 1 made again") { enhancer.outputs.count { it.page == 1 } == 2 }
        assertTrue(near(tileColor(image), processed))
        adapter.release()
    }

    @Test
    fun aNewShapeForTheSizeAPageIsRedrawnAtLetsGoOfTheDetailItWasDrawnFrom() {
        val source = Source(4)
        val enhancer = Enhancer(processed)
        val (adapter, rv) = reader(source, enhancer)
        idleUntil("page 0 shown plain") { shownColor(rv, 0) == plain }
        adapter.reading(0)
        idleUntil("page 0 shown processed") { shownColor(rv, 0)?.let { near(it, processed) } == true }
        val before = (image(rv, 0)!!.drawable as BitmapDrawable).bitmap

        // A turned screen: page 0 is drawn from its output at the new size.
        rv.layOut(900, 600)
        idleUntil("page 0 at the turned screen's size", step = { rv.layOut(900, 600) }) {
            (image(rv, 0)?.drawable as? BitmapDrawable)?.bitmap?.let { it.width != before.width } == true
        }
        assertTrue(near(shownColor(rv, 0)!!, processed))

        // Read otherwise at the new size only, not at the size its models were given: it shows plain until processed anew.
        enhancer.later = true
        adapter.aiReplanned { _, index, _, width, _ -> index == 0 && width != before.width }
        idleUntil("page 0 shown plain again", step = { rv.layOut(900, 600) }) { shownColor(rv, 0) == plain }
        assertTrue("page 0's detail let go of", enhancer.outputs.single { it.page == 0 }.released)
        adapter.release()
    }

    @Test
    fun aTurnedScreenOrPictureShowsAndZoomsTheProcessedPageWithoutAModel() {
        val source = Source(4)
        val enhancer = Enhancer(processed)
        val (adapter, rv) = reader(source, enhancer)
        idleUntil("page 0 shown plain") { shownColor(rv, 0) == plain }
        adapter.reading(0)
        idleUntil("page 0 shown processed") { shownColor(rv, 0)?.let { near(it, processed) } == true }
        idleUntil("page 1 processed") { enhancer.asked.any { it.page == 1 } }
        val before = (image(rv, 0)!!.drawable as BitmapDrawable).bitmap
        // AI stays on: what shows processed comes from the output kept, and page 0 needs no model at the new sizes.
        val asks = enhancer.asked.count { it.page == 0 }

        /** Waits until page 1 is processed at the new size: AI work has looked at the pages wanted since, page 0 first. */
        fun nextProcessedAnew(asked: Int) {
            idleUntil("page 1 processed at the new size") { enhancer.asked.count { it.page == 1 } > asked }
            shadowOf(Looper.getMainLooper()).idle()
        }

        var nextAsks = enhancer.asked.count { it.page == 1 }
        rv.layOut(900, 600)
        // Laid out again as a window would after items change.
        idleUntil("page 0 at the turned screen's size", step = { rv.layOut(900, 600) }) {
            (image(rv, 0)?.drawable as? BitmapDrawable)?.bitmap?.let { it.width != before.width || it.height != before.height } == true
        }
        assertTrue(near(shownColor(rv, 0)!!, processed))
        assertTrue(near(tileColor(image(rv, 0)!!), processed))
        nextProcessedAnew(nextAsks)
        assertEquals("page 0 at the turned screen's size", asks, enhancer.asked.count { it.page == 0 })

        nextAsks = enhancer.asked.count { it.page == 1 }
        val turned = (image(rv, 0)!!.drawable as BitmapDrawable).bitmap
        adapter.turnsImage = { true }
        rv.layOut(900, 600)
        idleUntil("page 0 at the turned picture's size", step = { rv.layOut(900, 600) }) {
            (image(rv, 0)?.drawable as? BitmapDrawable)?.bitmap?.let { it.width != turned.width || it.height != turned.height } == true
        }
        assertTrue(near(shownColor(rv, 0)!!, processed))
        assertTrue(near(tileColor(image(rv, 0)!!), processed))
        nextProcessedAnew(nextAsks)
        assertEquals("page 0 at the turned picture's size", asks, enhancer.asked.count { it.page == 0 })
        assertEquals(0, source.detailLoads.get())
        adapter.release()
    }

    @Test
    fun rolledOnIntoTheNextBookTheProcessedPagesNearTheOneReadAreKept() {
        shadowOf(context.getSystemService(ActivityManager::class.java)).setMemoryInfo(ActivityManager.MemoryInfo().apply { totalMem = 8L shl 30 })
        val enhancer = Enhancer(processed)
        val adapter = PageAdapter(source = Source(7), mode = PageAdapter.Mode.CONTINUOUS, onTap = { _, _ -> }, doubleTapZoom = true, preload = 1, enhancer = enhancer)
        val rv = RecyclerView(context).apply {
            layoutManager = LinearLayoutManager(context)
            itemAnimator = null
            this.adapter = adapter
            layOut(600, 900)
        }
        turnTo(adapter, rv, 6)
        val last = enhancer.outputs.single { it.page == 6 }
        assertTrue(adapter.append(Source(7)))
        rv.scrollToPosition(7)
        rv.layOut(600, 900)
        // The first book, read past, is trimmed away: the second one's first page is item 0.
        adapter.dropTo(7)
        rv.layOut(600, 900)
        turnTo(adapter, rv, 0)
        turnTo(adapter, rv, 1)
        for (page in 0..1) assertFalse("page $page of the second book", enhancer.outputs.last { it.page == page }.released)
        assertTrue("the first book's last page", last.released)
        adapter.release()
    }
}
