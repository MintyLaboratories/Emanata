package minty.emanata.ui

import android.app.ActivityManager
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.os.Looper
import android.view.View
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.asCoroutineDispatcher
import minty.emanata.ai.AiOutcome
import minty.emanata.ai.Fallback
import minty.emanata.ai.PageEnhancer
import minty.emanata.reader.BitmapDetail
import minty.emanata.reader.PageDetail
import minty.emanata.reader.PageSource
import minty.emanata.reader.ProcessedDetail
import minty.emanata.reader.Target
import minty.emanata.testing.idleUntil
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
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
import kotlin.coroutines.CoroutineContext
import kotlin.math.abs

/** A zoomed spread page whose processed detail was let go of gets it back before the page read ahead under way ends. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PageAdapterAiZoomFirstTest {
    private val plain = Color.rgb(200, 200, 200)
    private val processed = Color.rgb(10, 120, 30)
    private val context get() = ApplicationProvider.getApplicationContext<Application>()

    @Before
    fun setUp() {
        // RAM enough for the largest detail budget: the budget lets no detail go.
        shadowOf(context.getSystemService(ActivityManager::class.java)).setMemoryInfo(ActivityManager.MemoryInfo().apply { totalMem = 8L shl 30 })
    }

    private fun filled(w: Int, h: Int, color: Int): Bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }

    private class Source(override val pageCount: Int, private val color: Int) : PageSource {
        override fun loadPage(index: Int, target: Target): Bitmap {
            val plan = target.plan(1000.0, 1500.0)
            return Bitmap.createBitmap(plan.width, plan.height, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
        }

        override fun loadDetail(index: Int, target: Target, maxBytes: Long): PageDetail =
            BitmapDetail(Bitmap.createBitmap(200, 300, Bitmap.Config.ARGB_8888).apply { eraseColor(color) })

        override fun close() {}
    }

    /**
     * A model stand-in on [worker]: every page [processed], its output kept as its detail. Pages
     * [slow] run until [release] opens or they are stopped ([stopped]); pages [keptDetails] are
     * kept on disk with their detail ([readBack]).
     */
    private inner class Enhancer(override val worker: CoroutineDispatcher, private val release: CountDownLatch) : PageEnhancer {
        val asked: MutableList<Pair<Int, Boolean>> = Collections.synchronizedList(ArrayList())
        val slow: MutableSet<Int> = ConcurrentHashMap.newKeySet()
        val running: MutableSet<Int> = ConcurrentHashMap.newKeySet()
        val stopped: MutableSet<Int> = ConcurrentHashMap.newKeySet()
        val keptDetails: MutableSet<Int> = ConcurrentHashMap.newKeySet()
        val readBacks: MutableList<Int> = Collections.synchronizedList(ArrayList())

        /** Pages whose remakes fail. */
        val failRemakes: MutableSet<Int> = ConcurrentHashMap.newKeySet()

        /** Each page's last run's `canceled`: true once it is stopped, at once. */
        val cancels = ConcurrentHashMap<Int, () -> Boolean>()

        override fun enhances(source: PageSource): Boolean = true

        override fun chainKey(source: PageSource): String = "chain"

        override fun keepsDetail(source: PageSource, index: Int, target: Target, width: Int, height: Int): Boolean = index in keptDetails

        override fun readBack(source: PageSource, index: Int, target: Target, width: Int, height: Int, detailBytes: Long): AiOutcome.Done? {
            if (index !in keptDetails) return null
            readBacks += index
            return done(width, height, stored = true)
        }

        override fun enhance(
            source: PageSource, index: Int, target: Target, width: Int, height: Int, held: () -> Boolean, models: () -> Unit,
            making: (Long) -> Unit, detailBytes: Long, remake: Boolean, canceled: () -> Boolean
        ): AiOutcome {
            cancels[index] = canceled
            asked += index to remake
            if (remake && index in failRemakes) return AiOutcome.Skipped(Fallback.FAILED)
            if (index in slow) {
                running += index
                try {
                    while (!release.await(POLL_MS, TimeUnit.MILLISECONDS)) {
                        if (canceled()) {
                            stopped += index
                            return AiOutcome.Later
                        }
                    }
                } finally {
                    running -= index
                }
            }
            return done(width, height, stored = false)
        }

        private fun done(width: Int, height: Int, stored: Boolean) =
            AiOutcome.Done(filled(width, height, processed), stored = stored, detail = ProcessedDetail(BitmapDetail(filled(width * 2, height * 2, processed))))
    }

    private fun RecyclerView.layOut(w: Int, h: Int) {
        measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
        layout(0, 0, w, h)
    }

    private fun near(a: Int, b: Int): Boolean =
        abs(Color.red(a) - Color.red(b)) <= 2 && abs(Color.green(a) - Color.green(b)) <= 2 && abs(Color.blue(a) - Color.blue(b)) <= 2

    private fun middle(b: Bitmap?): Int? = b?.getPixel(b.width / 2, b.height / 2)

    private fun image(rv: RecyclerView, position: Int, slot: Int): ZoomImageView? =
        (rv.findViewHolderForAdapterPosition(position) as? PageAdapter.PageHolder)?.images?.get(slot)

    private fun shownProcessed(rv: RecyclerView, position: Int): Boolean =
        (0..1).all { slot -> middle((image(rv, position, slot)?.drawable as? BitmapDrawable)?.bitmap)?.let { near(it, processed) } == true }

    private fun pass(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    /**
     * A spread reader whose item 1 (pages 2 and 3) shows processed while page 4, read ahead,
     * runs until let go; every processed detail is let go of then, as by the detail budget.
     * Hands [check] the reader and the zoom on item 1's first slot.
     */
    private fun spreadWithPage4UnderWay(enhancer: Enhancer, check: (PageAdapter, ZoomImageView) -> Unit) {
        enhancer.slow += 4
        val adapter = PageAdapter(
            source = Source(8, plain), mode = PageAdapter.Mode.PAGED, onTap = { _, _ -> }, doubleTapZoom = true, twoPage = true, preload = 1,
            enhancer = enhancer
        )
        val rv = RecyclerView(context).apply {
            layoutManager = LinearLayoutManager(context, LinearLayoutManager.HORIZONTAL, false)
            itemAnimator = null
            this.adapter = adapter
            layOut(1200, 900)
        }
        idleUntil("item 0 laid out") { image(rv, 0, 1) != null }
        adapter.reading(0)
        idleUntil("item 0 shown processed") { shownProcessed(rv, 0) }
        rv.scrollToPosition(1)
        rv.layOut(1200, 900)
        adapter.reading(1)
        idleUntil("item 1 shown processed", step = { rv.layOut(1200, 900) }) { shownProcessed(rv, 1) }
        idleUntil("page 4 under way") { 4 in enhancer.running }
        adapter.trimMemory()
        check(adapter, image(rv, 1, 0)!!)
        adapter.release()
    }

    private fun zoomUntilProcessed(image: ZoomImageView) {
        image.zoomTo(3f, 300f, 450f)
        idleUntil("the zoom's tile drawn processed", step = { pass(50) }) { middle(image.detailShown)?.let { near(it, processed) } == true }
    }

    @Test
    fun aDetailKeptOnDiskIsReadBackWhileThePageReadAheadGoesOn() {
        val worker = Executors.newSingleThreadExecutor()
        val release = CountDownLatch(1)
        try {
            val enhancer = Enhancer(worker.asCoroutineDispatcher(), release)
            enhancer.keptDetails += listOf(2, 3)
            spreadWithPage4UnderWay(enhancer) { _, image ->
                zoomUntilProcessed(image)
                assertEquals("read back once", 1, enhancer.readBacks.size)
                assertTrue(enhancer.readBacks.single() in 2..3)
                assertFalse("no model made it again", enhancer.asked.any { it.second })
                assertTrue("page 4 still under way", 4 in enhancer.running)
                assertTrue(enhancer.stopped.isEmpty())
            }
        } finally {
            release.countDown()
            worker.shutdownNow()
        }
    }

    /** The read back ends before the zoom that asked for it goes on. */
    @Test
    fun aDetailReadBackBeforeItsZoomGoesOnIsDrawn() {
        val worker = Executors.newSingleThreadExecutor()
        val release = CountDownLatch(1)
        try {
            val enhancer = Enhancer(worker.asCoroutineDispatcher(), release)
            enhancer.keptDetails += listOf(2, 3)
            spreadWithPage4UnderWay(enhancer) { adapter, image ->
                adapter.readBackIo = object : CoroutineDispatcher() {
                    override fun dispatch(context: CoroutineContext, block: Runnable) = block.run()
                }
                zoomUntilProcessed(image)
                assertEquals("read back once", 1, enhancer.readBacks.size)
            }
        } finally {
            release.countDown()
            worker.shutdownNow()
        }
    }

    @Test
    fun aDetailNotKeptIsMadeAgainBeforeThePageReadAheadWhichRunsAgainAfter() {
        val worker = Executors.newSingleThreadExecutor()
        val release = CountDownLatch(1)
        try {
            val enhancer = Enhancer(worker.asCoroutineDispatcher(), release)
            spreadWithPage4UnderWay(enhancer) { _, image ->
                zoomUntilProcessed(image)
                val remade = enhancer.asked.filter { it.second }.map { it.first }
                assertEquals(1, remade.size)
                assertTrue(remade.single() in 2..3)
                assertEquals("page 4 stopped for it", setOf(4), enhancer.stopped.toSet())
                release.countDown()
                idleUntil("page 4 worked on again") { enhancer.asked.count { it.first == 4 } == 2 && 4 !in enhancer.running }
                shadowOf(Looper.getMainLooper()).idle()
            }
        } finally {
            release.countDown()
            worker.shutdownNow()
        }
    }

    @Test
    fun aRemakeSkippedLetsThePageReadAheadRunOn() {
        val worker = Executors.newSingleThreadExecutor()
        val release = CountDownLatch(1)
        try {
            val enhancer = Enhancer(worker.asCoroutineDispatcher(), release)
            enhancer.failRemakes += listOf(2, 3)
            spreadWithPage4UnderWay(enhancer) { adapter, image ->
                image.zoomTo(3f, 300f, 450f)
                idleUntil("the remake skipped and page 4 running again", step = { pass(50) }) {
                    enhancer.asked.any { it.second } && enhancer.asked.count { it.first == 4 } == 2 && 4 in enhancer.running
                }
                assertFalse(enhancer.cancels.getValue(4)())
                // Any later ask for AI work leaves the page read ahead running.
                adapter.aiReplanned { _, _, _, _, _ -> false }
                shadowOf(Looper.getMainLooper()).idle()
                assertFalse("page 4 not stopped again", enhancer.cancels.getValue(4)())
                assertEquals(2, enhancer.asked.count { it.first == 4 })
                assertEquals("remade once", 1, enhancer.asked.count { it.second })
                release.countDown()
                idleUntil("page 4 done") { 4 !in enhancer.running }
                shadowOf(Looper.getMainLooper()).idle()
            }
        } finally {
            release.countDown()
            worker.shutdownNow()
        }
    }

    private companion object {
        /** How often a slow page looks whether it was stopped. */
        const val POLL_MS = 5L
    }
}
