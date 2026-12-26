package minty.emanata.ui

import android.app.Application
import android.graphics.Bitmap
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import minty.emanata.ai.AiOutcome
import minty.emanata.ai.PageEnhancer
import minty.emanata.reader.PageSource
import minty.emanata.reader.Target
import minty.emanata.testing.idleUntil
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

/** At rest, a turn is readied: the GPU has the pages beside the one read before they are drawn. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PageAdapterReadyTurnTest {

    /** Pages as wide as their number and 10 more, so a bitmap tells its page. */
    private class Numbered(override val pageCount: Int) : PageSource {
        val loads = AtomicInteger()

        override fun loadPage(index: Int, target: Target): Bitmap {
            loads.incrementAndGet()
            return Bitmap.createBitmap(10 + index, 60, Bitmap.Config.ARGB_8888)
        }

        override fun close() {}
    }

    /** Makes each page [PROCESSED_HEIGHT] high, at the width that tells it. */
    private object Heightening : PageEnhancer {
        override val worker: CoroutineDispatcher = Dispatchers.Main

        override fun enhances(source: PageSource): Boolean = true

        override fun enhance(
            source: PageSource, index: Int, target: Target, width: Int, height: Int, held: () -> Boolean, models: () -> Unit,
            making: (Long) -> Unit, detailBytes: Long, remake: Boolean, canceled: () -> Boolean
        ): AiOutcome = AiOutcome.Done(Bitmap.createBitmap(width, PROCESSED_HEIGHT, Bitmap.Config.ARGB_8888))
    }

    private companion object {
        const val PROCESSED_HEIGHT = 61
    }

    private val context get() = ApplicationProvider.getApplicationContext<Application>()

    private val uploads = ArrayList<Int>()

    /** The page of each bitmap uploaded since last asked, in order. */
    private fun uploaded(): List<Int> = uploads.toList().also { uploads.clear() }

    private fun adapter(mode: PageAdapter.Mode = PageAdapter.Mode.PAGED, source: Numbered = Numbered(8), enhancer: PageEnhancer? = null) =
        PageAdapter(source = source, mode = mode, onTap = { _, _ -> }, doubleTapZoom = false, preload = 2, behind = true, enhancer = enhancer).also { a ->
            a.heapBytes = 1L shl 30
            a.upload = { uploads += it.width - 10 }
        }

    private fun list(adapter: PageAdapter) = RecyclerView(context).apply {
        layoutManager = LinearLayoutManager(context, LinearLayoutManager.HORIZONTAL, false)
        itemAnimator = null
        this.adapter = adapter
    }

    private fun layOut(rv: RecyclerView) {
        rv.measure(View.MeasureSpec.makeMeasureSpec(300, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY))
        rv.layout(0, 0, 300, 400)
    }

    private fun settle(rv: RecyclerView) = idleUntil("decodes and layouts to settle", step = { layOut(rv) }) {
        !(rv.adapter as PageAdapter).decoding && shadowOf(Looper.getMainLooper()).isIdle && !rv.isLayoutRequested
    }

    private fun turn(rv: RecyclerView, item: Int) {
        rv.scrollToPosition(item)
        (rv.adapter as PageAdapter).reading(item)
    }

    @Test
    fun thePageTurnedToWasUploadedBeforeItsFrame() {
        val adapter = adapter()
        val rv = list(adapter)
        turn(rv, 0)
        settle(rv)
        for (page in 1..5) {
            assertTrue("page $page before its turn", page in uploaded())
            turn(rv, page)
            layOut(rv)
            // None within the turn itself: its frame comes first.
            assertEquals(emptyList<Int>(), uploaded())
            settle(rv)
        }
        adapter.release()
    }

    @Test
    fun aTurnReadiesOnlyThePagesBesideIt() {
        val adapter = adapter()
        val rv = list(adapter)
        turn(rv, 3)
        settle(rv)
        assertEquals(setOf(2, 4), uploaded().toSet())
        // The page after goes first.
        turn(rv, 4)
        settle(rv)
        assertEquals(listOf(5, 3), uploaded().take(2))
        adapter.release()
    }

    @Test
    fun aTurnAmongPagesDecodedAlreadyReadiesTheNextToo() {
        val source = Numbered(3)
        val adapter = adapter(source = source)
        val rv = list(adapter)
        turn(rv, 0)
        settle(rv)
        assertEquals(listOf(1), uploaded().distinct())
        val loads = source.loads.get()
        turn(rv, 1)
        settle(rv)
        assertEquals("nothing decoded", loads, source.loads.get())
        assertEquals(listOf(2, 0), uploaded())
        adapter.release()
    }

    @Test
    fun aSwipeReadiesTheNextTurnOnceTheListRests() {
        val adapter = adapter()
        val rv = list(adapter)
        // A drag tells the list's parent.
        FrameLayout(context).addView(rv)
        turn(rv, 0)
        settle(rv)
        uploads.clear()
        fun send(action: Int, x: Float) = MotionEvent.obtain(0, 0, action, x, 200f, 0).let {
            rv.onTouchEvent(it)
            it.recycle()
        }
        send(MotionEvent.ACTION_DOWN, 280f)
        send(MotionEvent.ACTION_MOVE, 80f)
        assertEquals(RecyclerView.SCROLL_STATE_DRAGGING, rv.scrollState)
        // Told of the page swiped to, and page 3 decoded, with the finger still down.
        adapter.reading(1)
        settle(rv)
        assertEquals(emptyList<Int>(), uploaded())
        send(MotionEvent.ACTION_CANCEL, 80f)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(2, 0), uploaded())
        adapter.release()
    }

    @Test
    fun aPageProcessedAheadIsUploadedInPlaceOfThePlainOne() {
        val adapter = adapter(enhancer = Heightening)
        val processed = ArrayList<Int>()
        adapter.upload = { if (it.height == PROCESSED_HEIGHT) processed += it.width - 10 }
        val rv = list(adapter)
        turn(rv, 0)
        settle(rv)
        assertEquals(listOf(1), processed)
        adapter.release()
    }

    /** Counts the views it was asked for and had none of: the list then makes one. */
    private class CountingPool : RecyclerView.RecycledViewPool() {
        var missed = 0

        override fun getRecycledView(viewType: Int): RecyclerView.ViewHolder? = super.getRecycledView(viewType).also { if (it == null) missed++ }
    }

    @Test
    fun turnsAfterTheFirstPageMakeNoViews() {
        val adapter = adapter()
        val pool = CountingPool()
        val rv = list(adapter).apply { setRecycledViewPool(pool) }
        turn(rv, 0)
        layOut(rv)
        settle(rv)
        assertEquals("the first page's own", 1, pool.missed)
        for (page in 1..6) {
            turn(rv, page)
            settle(rv)
        }
        assertEquals(1, pool.missed)
        adapter.release()
    }

    @Test
    fun aPausedReaderReadiesItsTurnsAsItReturns() {
        val adapter = adapter()
        val rv = list(adapter)
        adapter.pauseAi()
        turn(rv, 0)
        settle(rv)
        assertEquals(emptyList<Int>(), uploaded())
        adapter.resumeAi()
        settle(rv)
        assertEquals(listOf(1), uploaded())
        adapter.release()
    }

    @Test
    fun aColumnUploadsNothingAhead() {
        val adapter = adapter(PageAdapter.Mode.CONTINUOUS)
        val rv = list(adapter).apply { layoutManager = LinearLayoutManager(context) }
        turn(rv, 0)
        settle(rv)
        assertEquals(emptyList<Int>(), uploaded())
        adapter.release()
    }
}
