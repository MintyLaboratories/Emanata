package minty.emanata.ui

import android.app.Activity
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.drawable.BitmapDrawable
import android.os.Looper
import android.widget.FrameLayout
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import minty.emanata.reader.Box
import minty.emanata.reader.Half
import minty.emanata.reader.PageSource
import minty.emanata.reader.Target
import minty.emanata.testing.Waits
import minty.emanata.testing.idleUntil
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowChoreographer
import java.time.Duration
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.roundToInt

/** A page not decoded yet shows its kept small preview, cut as the page shows, until the page itself takes over. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PageAdapterPreviewTest {

    private class Source(private val kept: Bitmap?) : PageSource {
        override val pageCount: Int get() = 3
        val gate = CountDownLatch(1)
        val page: Bitmap get() = Bitmap.createBitmap(40, 60, Bitmap.Config.ARGB_8888)

        override fun loadPage(index: Int, target: Target): Bitmap {
            gate.await(Waits.LIVENESS_MS, TimeUnit.MILLISECONDS)
            return page
        }

        override fun keptPreview(index: Int): Bitmap? = kept

        // Read in order only: no quick preview is read from the book.
        override val cheapSizes: Boolean get() = false

        override fun close() {}
    }

    private val context get() = ApplicationProvider.getApplicationContext<Application>()

    /**
     * Idles until [holder]'s preview lookups have ended. While its page is held, each image's
     * waiter keeps one child, waiting for a stand-in; a preview lookup is another, ended once
     * it showed what it found or found nothing.
     */
    private fun lookedForPreviews(holder: PageAdapter.PageHolder) =
        idleUntil("the preview lookups to end") { holder.waiters.all { it == null || it.children.count() <= 1 } }

    private fun shown(holder: PageAdapter.PageHolder): Bitmap? = (holder.images[0].drawable as? BitmapDrawable)?.bitmap

    @Test
    fun theKeptPreviewShowsWhileThePageDecodes() {
        val preview = Bitmap.createBitmap(4, 6, Bitmap.Config.ARGB_8888)
        val source = Source(preview)
        val adapter = PageAdapter(source = source, mode = PageAdapter.Mode.PAGED, onTap = { _, _ -> }, doubleTapZoom = false, preload = 0)
        val holder = adapter.onCreateViewHolder(FrameLayout(context), 0)
        adapter.onBindViewHolder(holder, 0)
        idleUntil("the kept preview shown") { shown(holder) != null }
        assertSame(preview, shown(holder))
        source.gate.countDown()
        idleUntil("the page shown") { shown(holder)?.width == 40 }
        assertEquals(40, shown(holder)?.width)
        adapter.release()
    }

    @Test
    fun withoutAPreviewNothingShowsUntilThePage() {
        val source = Source(null)
        val adapter = PageAdapter(source = source, mode = PageAdapter.Mode.PAGED, onTap = { _, _ -> }, doubleTapZoom = false, preload = 0)
        val holder = adapter.onCreateViewHolder(FrameLayout(context), 0)
        adapter.onBindViewHolder(holder, 0)
        lookedForPreviews(holder)
        assertNull(shown(holder))
        source.gate.countDown()
        idleUntil("the page shown") { shown(holder)?.width == 40 }
        assertEquals(40, shown(holder)?.width)
        adapter.release()
    }

    /** A whole page's preview, its left half red and its right half blue. */
    private fun halves(): Bitmap = Bitmap.createBitmap(8, 6, Bitmap.Config.ARGB_8888).apply {
        for (x in 0 until 8) for (y in 0 until 6) setPixel(x, y, if (x < 4) Color.RED else Color.BLUE)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun aHalfShowsItsHalfOfThePreview() {
        val source = Source(halves())
        // One file split in halves, each a screen, then a page alone.
        val layout = PageLayout(false, views = listOf(listOf(PageLayout.Part(0, Half.LEFT)), listOf(PageLayout.Part(0, Half.RIGHT)), listOf(PageLayout.Part(1))))
        val adapter = PageAdapter(source = source, mode = PageAdapter.Mode.PAGED, onTap = { _, _ -> }, doubleTapZoom = false, preload = 0, pageLayout = layout)
        val left = adapter.onCreateViewHolder(FrameLayout(context), 0)
        adapter.onBindViewHolder(left, 0)
        val right = adapter.onCreateViewHolder(FrameLayout(context), 0)
        adapter.onBindViewHolder(right, 1)
        idleUntil("both halves' previews shown") { shown(left) != null && shown(right) != null }
        assertEquals(4, shown(left)?.width)
        assertEquals(6, shown(left)?.height)
        assertEquals(Color.RED, shown(left)?.getPixel(0, 0))
        assertEquals(4, shown(right)?.width)
        assertEquals(Color.BLUE, shown(right)?.getPixel(0, 0))
        source.gate.countDown()
        adapter.release()
    }

    @Test
    fun aPageAutoCropStillMeasuresShowsNoPreview() {
        val source = Source(Bitmap.createBitmap(4, 6, Bitmap.Config.ARGB_8888))
        val adapter = PageAdapter(source = source, mode = PageAdapter.Mode.PAGED, onTap = { _, _ -> }, doubleTapZoom = false, autoCrop = true, preload = 0)
        val holder = adapter.onCreateViewHolder(FrameLayout(context), 0)
        adapter.onBindViewHolder(holder, 0)
        lookedForPreviews(holder)
        // Uncropped, it would jump once the page shows cropped.
        assertNull(shown(holder))
        source.gate.countDown()
        idleUntil("the page shown") { shown(holder)?.width == 40 }
        assertEquals(40, shown(holder)?.width)
        adapter.release()
    }

    @Test
    fun aBoxCutsThePreviewThenItsHalf() {
        val preview = Bitmap.createBitmap(100, 200, Bitmap.Config.ARGB_8888)
        assertSame(preview, PageAdapter.previewPart(preview, Target(10, 10)))
        val boxed = PageAdapter.previewPart(preview, Target(10, 10, box = Box(0.1, 0.0, 0.9, 0.5), half = Half.RIGHT))
        assertEquals(40, boxed.width)
        assertEquals(100, boxed.height)
        assertTrue(PageAdapter.previewShows(Target(10, 10, autoCrop = true, box = Box(0.1, 0.0, 0.9, 0.5))))
        assertFalse(PageAdapter.previewShows(Target(10, 10, autoCrop = true)))
    }

    /** Pages read in any order, each with a quick preview read from the book; pages [held] wait for their latches. */
    private class QuickSource : PageSource {
        override val pageCount: Int get() = 4
        val quick: MutableList<Int> = Collections.synchronizedList(ArrayList())
        val started: MutableList<Int> = Collections.synchronizedList(ArrayList())
        val held = (0 until 4).associateWith { CountDownLatch(if (it == 0) 0 else 1) }

        override fun loadPage(index: Int, target: Target): Bitmap {
            started += index
            held.getValue(index).await(Waits.LIVENESS_MS, TimeUnit.MILLISECONDS)
            return Bitmap.createBitmap(40, 60, Bitmap.Config.ARGB_8888)
        }

        override fun loadPreview(index: Int): Bitmap {
            quick += index
            return Bitmap.createBitmap(4, 6, Bitmap.Config.ARGB_8888)
        }

        override fun close() {}
    }

    @Test
    fun aQuickPreviewIsReadOnOpeningOrWhileThePageWaitsForADecoder() {
        val source = QuickSource()
        val adapter = PageAdapter(source = source, mode = PageAdapter.Mode.PAGED, onTap = { _, _ -> }, doubleTapZoom = false, preload = 0)
        val first = adapter.onCreateViewHolder(FrameLayout(context), 0)
        adapter.onBindViewHolder(first, 0)
        // A decode done before its bind awaits it shows at once; the adapter counts the page shown
        // only when it handles the decode's end, a later main-thread message ([PageAdapter.decoding] false).
        idleUntil("page 0 shown and put away") { shown(first)?.width == 40 && 0 in source.quick && !adapter.decoding }
        // Pages 1 and 2 decode at once, with both decoders: no quick preview races them.
        for (page in 1..2) {
            adapter.onBindViewHolder(adapter.onCreateViewHolder(FrameLayout(context), 0), page)
            idleUntil("page $page's decode to start") { page in source.started }
        }
        // Page 3 waits for a decoder: its quick preview shows meanwhile.
        val waiting = adapter.onCreateViewHolder(FrameLayout(context), 0)
        adapter.onBindViewHolder(waiting, 3)
        idleUntil("page 3's quick preview shown") { shown(waiting) != null }
        assertEquals(4, shown(waiting)?.width)
        assertEquals(listOf(0, 3), source.quick.toList())
        source.held.values.forEach { it.countDown() }
        idleUntil("page 3 shown") { shown(waiting)?.width == 40 }
        adapter.release()
    }

    /** A tall 100 x 1000 page alone, with a kept 26 x 256 preview, its decode waiting for [gate]. */
    private class TallSource : PageSource {
        override val pageCount: Int get() = 1
        val gate = CountDownLatch(1)

        override fun pageSize(index: Int) = intArrayOf(100, 1000)

        override fun loadPage(index: Int, target: Target): Bitmap {
            gate.await(Waits.LIVENESS_MS, TimeUnit.MILLISECONDS)
            val plan = target.plan(100.0, 1000.0)
            return Bitmap.createBitmap(plan.width, plan.height, Bitmap.Config.ARGB_8888)
        }

        override fun keptPreview(index: Int): Bitmap = Bitmap.createBitmap(26, 256, Bitmap.Config.ARGB_8888)

        override val cheapSizes: Boolean get() = false

        override fun close() {}
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun aTallPagesGlideStartedOnItsPreviewGoesOnWhenThePageArrives() {
        val source = TallSource()
        val adapter = PageAdapter(source = source, mode = PageAdapter.Mode.PAGED, onTap = { _, _ -> }, doubleTapZoom = false, preload = 0)
        adapter.tallPages = setOf(0)
        // Turned back to: it shows from its bottom.
        adapter.landTall(0, atBottom = true)
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val frame = FrameLayout(activity)
        activity.setContentView(frame)
        val list = RecyclerView(activity).apply {
            layoutManager = LinearLayoutManager(activity, LinearLayoutManager.HORIZONTAL, false)
            itemAnimator = null
            this.adapter = adapter
        }
        frame.addView(list, FrameLayout.LayoutParams(320, 470))
        val image = { (list.findViewHolderForAdapterPosition(0) as? PageAdapter.PageHolder)?.images?.get(0) }
        fun top() = FloatArray(9).also { image()!!.imageMatrix.getValues(it) }[Matrix.MTRANS_Y]
        // The preview stands in at fit width, at its bottom.
        idleUntil("the preview shown at its bottom", step = { pass(0) }) {
            image()?.let { v -> v.width > 0 && v.drawable?.intrinsicWidth == 26 && abs(top() - (v.height - 256f * v.width / 26)) <= 0.5f } == true
        }
        val from = top()
        val viewH = image()!!.height.toFloat()
        val previewH = 256f * image()!!.width / 26
        val to = (from + PageAdapter.TALL_STEP * viewH).roundToInt().toFloat()
        // Frames only as the clock moves, as on a device.
        ShadowChoreographer.setPaused(true)
        try {
            // Back glides it up most of a screen; the page arrives two frames in.
            assertTrue(adapter.scrollTall(0, forward = false))
            repeat(2) { pass(16) }
            assertTrue("gliding: ${top()}", image()!!.flinging && top() > from + 1f && top() < to - 1f)
            source.gate.countDown()
            idleUntil("the page shown") { image()!!.drawable.intrinsicWidth == image()!!.width }
            repeat(30) { pass(16) }
            assertTrue(!image()!!.flinging)
            // The step keeps about a tenth of the screen of the rows shown before it, in the page's own pixels.
            val pageH = image()!!.drawable.intrinsicHeight * FloatArray(9).also { image()!!.imageMatrix.getValues(it) }[Matrix.MSCALE_Y]
            val kept = -top() + viewH - -from / previewH * pageH
            assertTrue("$kept rows kept", kept in 0.05f * viewH..(1 - PageAdapter.TALL_STEP) * viewH + 1)
        } finally {
            ShadowChoreographer.setPaused(false)
        }
        adapter.release()
    }

    private fun pass(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
}
