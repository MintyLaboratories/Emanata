package minty.emanata.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.view.View
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineDispatcher
import minty.emanata.reader.PageSource
import minty.emanata.reader.Target
import minty.emanata.testing.Waits
import minty.emanata.testing.idleUntil
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext

/** An auto-crop measure asked for by a bind ends outside the layout pass that asked. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PageAdapterMeasureTest {

    /** Blank pages; records every request. */
    private class BlankSource(override val pageCount: Int) : PageSource {
        val requests: MutableList<Pair<Int, Target>> = CopyOnWriteArrayList()

        override fun loadPage(index: Int, target: Target): Bitmap {
            requests += index to target
            return Bitmap.createBitmap(40, 60, Bitmap.Config.ARGB_8888)
        }

        override fun close() {}
    }

    /** Runs each task on a pool thread while its caller waits: work handed to it ends before its caller can suspend. */
    private class EndsFirst : CoroutineDispatcher() {
        private val pool = Executors.newCachedThreadPool()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            pool.submit(block).get(Waits.LIVENESS_MS, TimeUnit.MILLISECONDS)
        }

        fun close() = pool.shutdown()
    }

    private val context get() = ApplicationProvider.getApplicationContext<Application>()

    private fun layOut(rv: RecyclerView) {
        rv.measure(View.MeasureSpec.makeMeasureSpec(1200, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY))
        rv.layout(0, 0, 1200, 800)
    }

    @Test
    fun aMeasureEndingBeforeItsBindReturnsRebindsAfterTheLayoutPass() {
        val source = BlankSource(2)
        val adapter = PageAdapter(
            source = source, mode = PageAdapter.Mode.PAGED, onTap = { _, _ -> }, doubleTapZoom = false,
            twoPage = true, autoCrop = true, preload = 0
        )
        val endsFirst = EndsFirst()
        adapter.measureQueue = endsFirst
        adapter.measureIo = endsFirst
        val main = Thread.currentThread()
        val handler = main.uncaughtExceptionHandler
        val uncaught = CopyOnWriteArrayList<Throwable>()
        main.uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, e -> uncaught += e }
        try {
            val rv = RecyclerView(context).apply {
                layoutManager = LinearLayoutManager(context, LinearLayoutManager.HORIZONTAL, false)
                itemAnimator = null
                this.adapter = adapter
            }
            // The bind in this layout pass measures both pages, each ending before the bind returns.
            layOut(rv)
            assertEquals("both measures ended in the bind", 2, source.requests.count { it.second.box == null })
            assertEquals(uncaught.joinToString { it.toString() }, emptyList<Throwable>(), uncaught.toList())
            idleUntil("both pages shown cropped", step = { layOut(rv) }) {
                val holder = rv.findViewHolderForAdapterPosition(0) as? PageAdapter.PageHolder
                holder != null && holder.images.all { (it.drawable as? BitmapDrawable)?.bitmap != null }
            }
            assertEquals(uncaught.joinToString { it.toString() }, emptyList<Throwable>(), uncaught.toList())
            assertTrue(source.requests.any { it.first == 0 && it.second.box != null })
            assertTrue(source.requests.any { it.first == 1 && it.second.box != null })
        } finally {
            main.uncaughtExceptionHandler = handler
            adapter.release()
            endsFirst.close()
        }
    }
}
