package minty.emanata.ui

import android.app.Activity
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.os.Looper
import android.view.ContextThemeWrapper
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import minty.emanata.R
import minty.emanata.reader.DecodeException
import minty.emanata.reader.PageSource
import minty.emanata.reader.Target
import minty.emanata.testing.Waits
import minty.emanata.testing.awaitUntil
import minty.emanata.testing.idleUntil
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicIntegerArray

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PageAdapterFailureTest {

    /** Page 1 never decodes; the others are 1x1 bitmaps. */
    private class BrokenPageSource : PageSource {
        val loads = AtomicInteger()
        val perPage = AtomicIntegerArray(3)
        val done = AtomicIntegerArray(3)
        override val pageCount: Int = 3
        override fun loadPage(index: Int, target: Target): Bitmap {
            loads.incrementAndGet()
            perPage.incrementAndGet(index)
            try {
                if (index == 1) throw DecodeException("Could not decode this JXL image")
                return Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
            } finally {
                done.incrementAndGet(index)
            }
        }

        override fun pageName(index: Int): String = "chapter/page-$index.jxl"
        override fun close() {}
    }

    private val context get() = ContextThemeWrapper(ApplicationProvider.getApplicationContext<Application>(), R.style.Theme_Emanata_Viewer)

    private fun bindAndWait(adapter: PageAdapter, position: Int): PageAdapter.PageHolder {
        val parent = FrameLayout(context)
        val holder = adapter.onCreateViewHolder(parent, 0)
        adapter.onBindViewHolder(holder, position)
        idleUntil("page $position shown") { holder.images[0].drawable != null }
        return holder
    }

    @Test
    fun failedPageShowsPlaceholderAndIsNotRetried() {
        val source = BrokenPageSource()
        val adapter = PageAdapter(source = source, mode = PageAdapter.Mode.PAGED, onTap = { _, _ -> }, doubleTapZoom = false, preload = 0)

        val holder = bindAndWait(adapter, 1)
        assertTrue(holder.images[0].drawable is ErrorPageDrawable)
        val loads = source.loads.get()

        // Binding again shows the placeholder straight away, without a second decode.
        val again = adapter.onCreateViewHolder(FrameLayout(context), 0)
        adapter.onBindViewHolder(again, 1)
        assertTrue(again.images[0].drawable is ErrorPageDrawable)
        assertEquals(loads, source.loads.get())
        adapter.release()
    }

    @Test
    fun screenReadersHearWhyAPageIsNotShown() {
        val adapter = PageAdapter(source = BrokenPageSource(), mode = PageAdapter.Mode.PAGED, onTap = { _, _ -> }, doubleTapZoom = false, preload = 0)
        fun said(page: Int) = bindAndWait(adapter, page).images[0].createAccessibilityNodeInfo().contentDescription.toString()
        val why = PageFailureText.of(context, DecodeException("Could not decode this JXL image"))
        assertEquals("Page 2, ${context.getString(R.string.error_load)}, $why", said(1))
        assertEquals("Page 1", said(0))
        adapter.release()
    }

    /** Whoever is on a page as it fails hears why; a page beside it says so only once asked. */
    @Test
    fun aScreenReaderIsToldAsThePageItIsOnFails() {
        shadowOf(context.getSystemService(AccessibilityManager::class.java)).apply {
            setEnabled(true)
            setTouchExplorationEnabled(true)
        }
        val adapter = PageAdapter(source = BrokenPageSource(), mode = PageAdapter.Mode.PAGED, onTap = { _, _ -> }, doubleTapZoom = false, preload = 0)
        val why = "Page 2, ${context.getString(R.string.error_load)}, ${PageFailureText.of(context, DecodeException("Could not decode this JXL image"))}"
        // Views tell only while they are on screen.
        val screen = Robolectric.buildActivity(Activity::class.java).setup().get()
        for (on in listOf(true, false)) {
            val holder = adapter.onCreateViewHolder(FrameLayout(context), 0)
            val image = holder.images[0]
            screen.setContentView(holder.itemView)
            shadowOf(Looper.getMainLooper()).idle()
            if (on) assertTrue(image.performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null))
            // What a service finds as it hears that the page is described anew.
            val told = ArrayList<Pair<String, Int>>()
            (image.parent as View).accessibilityDelegate = object : View.AccessibilityDelegate() {
                override fun onRequestSendAccessibilityEvent(host: ViewGroup, child: View, event: AccessibilityEvent): Boolean {
                    if (event.contentChangeTypes and AccessibilityEvent.CONTENT_CHANGE_TYPE_CONTENT_DESCRIPTION != 0) {
                        told += child.createAccessibilityNodeInfo().let { it.contentDescription.toString() to it.liveRegion }
                    }
                    return true
                }
            }
            adapter.onBindViewHolder(holder, 1)
            idleUntil("page 1 failed") { image.drawable is ErrorPageDrawable }
            assertEquals(listOf(why to if (on) View.ACCESSIBILITY_LIVE_REGION_POLITE else View.ACCESSIBILITY_LIVE_REGION_NONE), told)
        }
        adapter.release()
    }

    /** Idles until no decode of [adapter] is under way: each one's end handled on the main thread, where decodes are asked for. */
    private fun settled(adapter: PageAdapter) = idleUntil("the decodes under way to end") { !adapter.decoding }

    @Test
    fun prefetchSkipsFailedPage() {
        val source = BrokenPageSource()
        val adapter = PageAdapter(source = source, mode = PageAdapter.Mode.PAGED, onTap = { _, _ -> }, doubleTapZoom = false, preload = 1)

        // Showing page 0 prefetches page 1, which fails.
        bindAndWait(adapter, 0)
        idleUntil("page 1's decode to fail") { source.done.get(1) == 1 }
        settled(adapter)
        assertEquals(1, source.perPage.get(1))

        // Showing page 0 again must not decode page 1 a second time.
        bindAndWait(adapter, 0)
        settled(adapter)
        assertEquals(1, source.perPage.get(1))
        adapter.release()
    }

    /** Fails its only page once with [error], then decodes it. */
    private class FlakySource(private val error: Throwable) : PageSource {
        val loads = AtomicInteger()
        val failed = AtomicInteger()
        override val pageCount: Int = 1
        override fun loadPage(index: Int, target: Target): Bitmap {
            if (loads.incrementAndGet() == 1) {
                failed.incrementAndGet()
                throw error
            }
            return Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        }

        override fun close() {}
    }

    private fun assertRetriedAfter(error: Throwable) {
        val source = FlakySource(error)
        val adapter = PageAdapter(source = source, mode = PageAdapter.Mode.PAGED, onTap = { _, _ -> }, doubleTapZoom = false, preload = 0)
        val card = bindAndWait(adapter, 0).images[0].drawable as ErrorPageDrawable
        assertEquals(PageFailureText.of(context, error), card.reason)
        assertTrue(bindAndWait(adapter, 0).images[0].drawable is BitmapDrawable)
        assertEquals(2, source.loads.get())
        adapter.release()
    }

    @Test
    fun readErrorIsRetriedOnNextBind() = assertRetriedAfter(IOException("Read timed out"))

    @Test
    fun lowMemoryIsRetriedOnNextBind() =
        assertRetriedAfter(DecodeException("Not enough memory for this JPEG image", transient = true))

    @Test
    fun transientFailureIsRetriedBeforeItsDecodeIsForgotten() {
        val source = FlakySource(IOException("Read timed out"))
        val adapter = PageAdapter(source = source, mode = PageAdapter.Mode.PAGED, onTap = { _, _ -> }, doubleTapZoom = false, preload = 0)
        adapter.onBindViewHolder(adapter.onCreateViewHolder(FrameLayout(context), 0), 0)
        // The decode fails; the main thread has not yet run its completion when the page binds again.
        awaitUntil("the failed decode to end") { source.failed.get() == 1 && adapter.running == 0 }
        val holder = bindAndWait(adapter, 0)
        assertTrue(holder.images[0].drawable is BitmapDrawable)
        assertEquals(2, source.loads.get())
        adapter.release()
    }

    /** The first decode waits for [release], then fails; later ones succeed. */
    private class StalledSource : PageSource {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val loads = AtomicInteger()
        val done = AtomicInteger()
        override val pageCount: Int = 1
        override fun loadPage(index: Int, target: Target): Bitmap {
            try {
                if (loads.incrementAndGet() == 1) {
                    entered.countDown()
                    release.await(Waits.LIVENESS_MS, TimeUnit.MILLISECONDS)
                    throw DecodeException("Could not decode this JPEG image")
                }
                return Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
            } finally {
                done.incrementAndGet()
            }
        }

        override fun close() {}
    }

    @Test
    fun failureFromOldDecodeSizeIsDropped() {
        val source = StalledSource()
        val adapter = PageAdapter(source = source, mode = PageAdapter.Mode.PAGED, onTap = { _, _ -> }, doubleTapZoom = false, preload = 0)
        adapter.onBindViewHolder(adapter.onCreateViewHolder(FrameLayout(context), 0), 0)
        assertTrue(source.entered.await(Waits.LIVENESS_MS, TimeUnit.MILLISECONDS))

        // The decode size changes while the old decode is still running, then it fails.
        adapter.fitMode = ZoomImageView.FitMode.WIDTH
        source.release.countDown()
        idleUntil("the stalled decode to fail") { source.done.get() == 1 }
        settled(adapter)

        val holder = bindAndWait(adapter, 0)
        assertTrue(holder.images[0].drawable is BitmapDrawable)
        assertEquals(2, source.loads.get())
        adapter.release()
    }

    /** The first decode fails at once; the second waits for [release], then decodes. */
    private class FailThenStallSource : PageSource {
        val release = CountDownLatch(1)
        val loads = AtomicInteger()
        val done = AtomicInteger()
        override val pageCount: Int = 1
        override fun loadPage(index: Int, target: Target): Bitmap {
            try {
                val n = loads.incrementAndGet()
                if (n == 1) throw IOException("Read timed out")
                release.await(Waits.LIVENESS_MS, TimeUnit.MILLISECONDS)
                return Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
            } finally {
                done.incrementAndGet()
            }
        }

        override fun close() {}
    }

    @Test
    fun oldWaiterLeavingDoesNotCancelANewerDecode() {
        val source = FailThenStallSource()
        val adapter = PageAdapter(source = source, mode = PageAdapter.Mode.PAGED, onTap = { _, _ -> }, doubleTapZoom = false, preload = 0)
        val first = adapter.onCreateViewHolder(FrameLayout(context), 0)
        adapter.onBindViewHolder(first, 0)
        // The first decode fails; before its holder hears of it, another holder starts a new one.
        awaitUntil("the first decode to end") { source.done.get() == 1 && adapter.running == 0 }
        val second = adapter.onCreateViewHolder(FrameLayout(context), 0)
        adapter.onBindViewHolder(second, 0)
        idleUntil("the second decode to start") { source.loads.get() == 2 }

        // The first holder leaving must not abandon the decode the second waits for.
        adapter.onViewRecycled(first)
        source.release.countDown()
        idleUntil("the second holder's page shown") { second.images[0].drawable != null }
        assertTrue(second.images[0].drawable is BitmapDrawable)
        adapter.release()
    }

    @Test
    fun goodPageShowsItsBitmap() {
        val adapter = PageAdapter(source = BrokenPageSource(), mode = PageAdapter.Mode.PAGED, onTap = { _, _ -> }, doubleTapZoom = false, preload = 0)
        val holder = bindAndWait(adapter, 0)
        assertTrue(holder.images[0].drawable is BitmapDrawable)
        adapter.release()
    }

    @Test
    fun placeholderHasPageShapeAndDraws() {
        val d = ErrorPageDrawable(context, "Couldn't load the page", "a/very/long/path/to/page.jxl", "Couldn't decode this JXL image")
        assertTrue(d.intrinsicHeight > d.intrinsicWidth)
        val bitmap = Bitmap.createBitmap(200, 283, Bitmap.Config.ARGB_8888)
        d.setBounds(0, 0, 200, 283)
        d.draw(Canvas(bitmap))
    }
}
