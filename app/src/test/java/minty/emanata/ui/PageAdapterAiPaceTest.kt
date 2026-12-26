package minty.emanata.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Looper
import android.view.View
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import minty.emanata.ai.AiOutcome
import minty.emanata.ai.Fallback
import minty.emanata.ai.PageEnhancer
import minty.emanata.reader.PageSource
import minty.emanata.reader.Target
import minty.emanata.testing.idleUntil
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Duration
import java.util.Collections

/** Each item read tells whether AI kept up with it: dwelt on, after a turn to it, with a page needing a model run. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PageAdapterAiPaceTest {
    private val context get() = ApplicationProvider.getApplicationContext<Application>()

    private class Source(override val pageCount: Int) : PageSource {
        override fun loadPage(index: Int, target: Target): Bitmap {
            val plan = target.plan(1000.0, 1500.0)
            return Bitmap.createBitmap(plan.width, plan.height, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GRAY) }
        }

        override fun close() {}
    }

    /** Processes pages at once on the main looper, but those [late] (put off, as a chain too slow or hot) and those otherwise set. */
    private class Enhancer : PageEnhancer {
        override val worker: CoroutineDispatcher = Dispatchers.Main

        /** What [chainKey] says; null: no chain. */
        @Volatile
        var chain: String? = "chain-a"

        /** Pages put off each time they are tried. */
        val late: MutableSet<Int> = Collections.synchronizedSet(HashSet())

        /** Pages kept on disk: read back without a model. */
        val kept: MutableSet<Int> = Collections.synchronizedSet(HashSet())

        /** Pages skipped, and why. */
        val skipped: MutableMap<Int, Fallback> = Collections.synchronizedMap(HashMap())

        /** What [heldBack] says. */
        @Volatile
        var held = false

        override fun enhances(source: PageSource): Boolean = chain != null

        override fun chainKey(source: PageSource): String? = chain

        override fun stored(source: PageSource, index: Int, target: Target, width: Int, height: Int): Boolean = index in kept

        /** Unknown but for pages kept on disk: what AI skips is learned from its outcomes. */
        override fun runs(source: PageSource, index: Int, target: Target, width: Int, height: Int): Boolean? = if (index in kept) false else null

        override fun heldBack(): Boolean = held

        override fun enhance(
            source: PageSource, index: Int, target: Target, width: Int, height: Int, held: () -> Boolean, models: () -> Unit,
            making: (Long) -> Unit, detailBytes: Long, remake: Boolean, canceled: () -> Boolean
        ): AiOutcome {
            skipped[index]?.let { return AiOutcome.Skipped(it) }
            if (index in late) return AiOutcome.Later
            models()
            return AiOutcome.Done(filled(width, height))
        }

        override fun readKept(
            source: PageSource, index: Int, target: Target, width: Int, height: Int, detailBytes: Long, canceled: () -> Boolean
        ): AiOutcome.Done = AiOutcome.Done(filled(width, height), stored = true)

        private fun filled(width: Int, height: Int) = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GREEN) }
    }

    private val enhancer = Enhancer()

    /** Each sample heard: its chain, and whether it finished. */
    private val samples = ArrayList<Pair<String, Boolean>>()

    /** The list the last [reader] shows its pages in. */
    private lateinit var list: RecyclerView

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun idleFor(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    /** A paged reader of [pages] pages, all read ahead into its cache, its samples going to [samples]; [before] runs before it is shown. */
    private fun reader(pages: Int = 14, source: Source = Source(pages), before: (PageAdapter) -> Unit = {}): PageAdapter {
        val adapter = PageAdapter(
            source = source, mode = PageAdapter.Mode.PAGED, onTap = { _, _ -> }, doubleTapZoom = false, preload = pages - 1, enhancer = enhancer
        )
        adapter.onAiSample = { chain, finished -> samples += chain to finished }
        before(adapter)
        list = RecyclerView(context).apply {
            layoutManager = LinearLayoutManager(context, LinearLayoutManager.HORIZONTAL, false)
            this.adapter = adapter
            layOut(600, 900)
        }
        idleUntil("every page read ahead") { !adapter.decoding && adapter.decoded(source).size == pages }
        return adapter
    }

    private fun RecyclerView.layOut(w: Int, h: Int) {
        measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
        layout(0, 0, w, h)
    }

    /** Reads each item for its milliseconds, in turn, on the looper's clock. */
    private fun turns(adapter: PageAdapter, vararg items: Pair<Int, Long>) {
        for ((item, ms) in items) {
            adapter.reading(item)
            idleFor(ms)
        }
    }

    private fun unfinished(count: Int, chain: String = "chain-a") = List(count) { chain to false }

    @Test
    fun itemsDweltOnWhileAiCannotKeepUpAreUnfinishedSamplesOfTheirChain() {
        enhancer.late += 0 until 14
        val adapter = reader()
        turns(adapter, *(0..11).map { it to 2_000L }.toTypedArray())
        // Item 0, opened, is none; items 1 to 10, left, are.
        assertEquals(unfinished(10), samples)
        adapter.release()
    }

    @Test
    fun itemsProcessedBeforeTheReaderReachesThemFinish() {
        val adapter = reader()
        // A short stay: each next item is done while the one before is read.
        turns(adapter, *(0..5).map { it to 1_600L }.toTypedArray())
        assertEquals(List(4) { "chain-a" to true }, samples)
        adapter.release()
    }

    @Test
    fun aPageProcessedWhileReadFinishesOnlyOnceShownForOverThreeSeconds() {
        enhancer.late += 0 until 14
        val adapter = reader()
        turns(adapter, 0 to 2_000L, 1 to 1_000L)
        // Page 1 done 1 s in, shown 3 s: not long enough.
        enhancer.late -= 1
        adapter.aiWake()
        idle()
        idleFor(3_000)
        adapter.reading(2)
        assertEquals(listOf("chain-a" to false), samples)
        idleFor(1_000)
        // Page 2 done 1 s in, shown just over 3 s.
        enhancer.late -= 2
        adapter.aiWake()
        idle()
        idleFor(3_001)
        adapter.reading(3)
        assertEquals(listOf("chain-a" to false, "chain-a" to true), samples)
        adapter.release()
    }

    @Test
    fun quickFlipsTurnsBackJumpsAndItemsReadAgainAreNoSamples() {
        enhancer.late += 0 until 14
        val adapter = reader()
        // 1: a flip. 2: a sample. 1: a turn back. 2: read again. 6: a jump. 7: a sample.
        turns(adapter, 0 to 2_000L, 1 to AiHold.FLIP_MS - 1, 2 to 2_000L, 1 to 2_000L, 2 to 2_000L, 6 to 2_000L, 7 to 2_000L, 8 to 0L)
        assertEquals(unfinished(2), samples)
        adapter.release()
    }

    @Test
    fun pagesReadBackOrSkippedAreNoSamplesButPagesTimedOutAre() {
        enhancer.late += 0 until 14
        enhancer.late -= listOf(2, 3, 4)
        enhancer.kept += 2
        enhancer.skipped[3] = Fallback.UNNEEDED
        enhancer.skipped[4] = Fallback.TIMEOUT
        val adapter = reader()
        turns(adapter, 0 to 2_000L, 1 to 2_000L, 2 to 2_000L, 3 to 2_000L, 4 to 2_000L, 5 to 2_000L, 6 to 0L)
        // 1, 4 (out of time) and 5; not 2 (read back) nor 3 (no model at its size).
        assertEquals(unfinished(3), samples)
        adapter.release()
    }

    @Test
    fun aBookWithoutAChainMakesNoSamples() {
        enhancer.chain = null
        val adapter = reader()
        turns(adapter, *(0..11).map { it to 2_000L }.toTypedArray())
        assertEquals(emptyList<Pair<String, Boolean>>(), samples)
        adapter.release()
    }

    @Test
    fun anItemReadWhileAiIsHeldBackOrTheReaderHiddenIsNoSample() {
        enhancer.late += 0 until 14
        val adapter = reader()
        turns(adapter, 0 to 2_000L, 1 to 2_000L)
        // Still put off for battery saver or a download as item 2 is left; put off so while item 3 is up.
        adapter.reading(2)
        enhancer.held = true
        idleFor(2_000)
        adapter.reading(3)
        enhancer.held = false
        idleFor(1_000)
        enhancer.held = true
        adapter.aiWake()
        idle()
        enhancer.held = false
        idleFor(1_000)
        turns(adapter, 4 to 2_000L)
        // Hidden while item 5 is up.
        adapter.reading(5)
        adapter.pauseAi()
        idleFor(1_000)
        adapter.resumeAi()
        turns(adapter, 5 to 1_000L, 6 to 2_000L, 7 to 0L)
        // Items 1, 4 and 6.
        assertEquals(unfinished(3), samples)
        adapter.release()
    }

    @Test
    fun aChangedChainLeavesOutTheItemReadAndNamesTheNewChain() {
        enhancer.late += 0 until 14
        val adapter = reader()
        turns(adapter, 0 to 2_000L, 1 to 2_000L, 2 to 1_000L)
        enhancer.chain = "chain-b"
        adapter.aiChanged()
        idleFor(1_000)
        turns(adapter, 3 to 2_000L, 4 to 0L)
        // Item 1, then item 3; item 2 was up as the chain changed.
        assertEquals(listOf("chain-a" to false, "chain-b" to false), samples)
        adapter.release()
    }

    @Test
    fun anItemUpAsThePagesAreResizedIsNoSample() {
        enhancer.late += 0 until 14
        val adapter = reader()
        var width = 600
        /** Shows item [item] in the list, as the reader does, and reads it for [ms]. */
        fun show(item: Int, ms: Long) {
            list.scrollToPosition(item)
            list.layOut(width, 900)
            adapter.reading(item)
            // Runs the resize a new size posts, then lays out again to rebind the items at it.
            idle()
            list.layOut(width, 900)
            idleUntil("item $item decoded at its size") { !adapter.decoding }
            idleFor(ms)
        }
        show(0, 2_000L)
        show(1, 2_000L)
        show(2, 500L)
        // The items change size: the pages are decoded again at the new one, item 2's too.
        width = 700
        show(2, 2_000L)
        show(3, 2_000L)
        show(4, 0L)
        // Items 1 and 3; item 2 was up through the resize.
        assertEquals(unfinished(2), samples)
        adapter.release()
    }

    @Test
    fun anItemWhosePagesAreRedoneForMovedThresholdsIsNoSample() {
        val source = Source(14)
        val adapter = reader(source = source)
        turns(adapter, 0 to 2_000L)
        list.scrollToPosition(1)
        list.layOut(600, 900)
        adapter.reading(1)
        idleFor(500)
        // The thresholds moved: page 1, shown processed, is decoded and processed again.
        adapter.aiReplanned { _, index, _, _, _ -> index == 1 }
        list.layOut(600, 900)
        idleUntil("page 1 processed again") { !adapter.decoding && adapter.processedOf(adapter.decoded(source)).any { it.page == 1 } }
        idleFor(4_000)
        turns(adapter, 2 to 2_000L, 3 to 0L)
        // Item 2 only, done before it came up.
        assertEquals(listOf("chain-a" to true), samples)
        adapter.release()
    }

    @Test
    fun theChainOfEachItemReadIsToldSampleOrNot() {
        val chains = ArrayList<String>()
        val adapter = reader { it.onAiChain = { chain -> chains += chain } }
        turns(adapter, 0 to 0L)
        assertEquals("the item opened at, no sample", listOf("chain-a"), chains)
        enhancer.chain = "chain-b"
        turns(adapter, 1 to 0L)
        enhancer.chain = null
        turns(adapter, 2 to 0L)
        assertEquals("a book running no chain tells none", listOf("chain-a", "chain-b"), chains)
        adapter.release()
    }

    @Test
    fun pagesMadeAheadStayMadeInAnAdapterThatTakesThem() {
        val source = Source(8)
        val first = reader(8, source)
        turns(first, 0 to 2_000L, 1 to 2_000L)
        idleUntil("page 2 made ahead") { first.processedOf(first.decoded(source)).size == 3 }
        val decoded = first.decoded(source)
        val processed = first.processedOf(decoded)
        val made = first.madeOf(decoded)
        first.release(closeSources = false)
        samples.clear()
        // The layout changed: a new adapter takes the pages, as the reader does.
        val second = reader(8, source) { it.adopt(decoded, processed, made) }
        turns(second, 1 to 2_000L, 2 to 2_000L, 3 to 0L)
        // Page 2 was made, not read back: a sample, finished as it came up.
        assertEquals(listOf("chain-a" to true), samples)
        second.release()
    }
}
