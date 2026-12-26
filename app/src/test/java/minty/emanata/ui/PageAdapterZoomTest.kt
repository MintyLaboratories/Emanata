package minty.emanata.ui

import android.app.Activity
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.drawable.BitmapDrawable
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.FrameLayout
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import minty.emanata.ai.AiOutcome
import minty.emanata.ai.PageEnhancer
import minty.emanata.reader.Avif
import minty.emanata.reader.AvifCodec
import minty.emanata.reader.BitmapDetail
import minty.emanata.reader.Decoders
import minty.emanata.reader.FakeAvifCodec
import minty.emanata.reader.PageDetail
import minty.emanata.reader.PageSource
import minty.emanata.reader.Target
import minty.emanata.testing.Waits
import minty.emanata.testing.idleUntil
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** A zoomed page keeps its zoom and place whatever arrives for it: its bitmap, a sharper or processed one, its shape, a new decode size. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PageAdapterZoomTest {

    private val paged = PageAdapter.Mode.PAGED
    private val column = PageAdapter.Mode.CONTINUOUS

    private fun filled(w: Int, h: Int, color: Int): Bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }

    /** 100 x 150 pages with a kept [preview]; decodes wait for [gate], the first page's size for [sizeGate]. */
    private inner class Source(private val preview: Bitmap? = null, open: Boolean = true) : PageSource {
        val gate = CountDownLatch(if (open) 0 else 1)
        val sizeGate = CountDownLatch(if (open) 0 else 1)
        override val pageCount: Int get() = 4

        override fun pageSize(index: Int): IntArray {
            sizeGate.await(Waits.LIVENESS_MS, TimeUnit.MILLISECONDS)
            return intArrayOf(100, 150)
        }

        override fun loadPage(index: Int, target: Target): Bitmap {
            gate.await(Waits.LIVENESS_MS, TimeUnit.MILLISECONDS)
            val plan = target.plan(100.0, 150.0)
            return filled(plan.width, plan.height, Color.LTGRAY)
        }

        override fun loadDetail(index: Int, target: Target, maxBytes: Long): PageDetail = BitmapDetail(filled(200, 300, Color.LTGRAY))

        override fun keptPreview(index: Int): Bitmap? = preview

        override val cheapSizes: Boolean get() = false

        override fun close() {}
    }

    /** Makes every page [color], put off while [later]. */
    private inner class Enhancer : PageEnhancer {
        val color = Color.rgb(10, 120, 30)
        val made = AtomicInteger()

        @Volatile
        var later = true
        override val worker: CoroutineDispatcher get() = Dispatchers.Main

        override fun enhances(source: PageSource): Boolean = true

        override fun enhance(
            source: PageSource, index: Int, target: Target, width: Int, height: Int, held: () -> Boolean, models: () -> Unit,
            making: (Long) -> Unit, detailBytes: Long, remake: Boolean, canceled: () -> Boolean
        ): AiOutcome {
            if (later) return AiOutcome.Later
            made.incrementAndGet()
            return AiOutcome.Done(filled(width, height, color), stored = false, detail = null)
        }
    }

    @After
    fun reset() {
        Avif.codec = null
    }

    private fun adapter(source: PageSource, mode: PageAdapter.Mode, enhancer: PageEnhancer? = null) =
        PageAdapter(source = source, mode = mode, onTap = { _, _ -> }, doubleTapZoom = true, preload = 0, enhancer = enhancer)
            .also { if (mode == column) it.fitMode = ZoomImageView.FitMode.WIDTH }

    /** [adapter]'s pages in a 320 x 470 list of a shown activity. */
    private fun show(adapter: PageAdapter): RecyclerView {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val frame = FrameLayout(activity)
        activity.setContentView(frame)
        val across = if (adapter.mode == column) LinearLayoutManager.VERTICAL else LinearLayoutManager.HORIZONTAL
        return RecyclerView(activity).also {
            it.layoutManager = LinearLayoutManager(activity, across, false)
            it.adapter = adapter
            frame.addView(it, FrameLayout.LayoutParams(320, 470))
        }
    }

    private fun RecyclerView.resize(w: Int, h: Int) {
        layoutParams = FrameLayout.LayoutParams(w, h)
        idleUntil("the list $w x $h") { width == w && height == h }
    }

    private fun RecyclerView.image(item: Int = 0): ZoomImageView? = (findViewHolderForAdapterPosition(item) as? PageAdapter.PageHolder)?.images?.get(0)

    private fun RecyclerView.bitmap(item: Int = 0): Bitmap? = (image(item)?.drawable as? BitmapDrawable)?.bitmap

    private fun pass(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    /** Waits for item [item]'s bitmap to be one [wide] px wide and laid out. */
    private fun RecyclerView.awaitWidth(wide: Int, item: Int = 0) = idleUntil("page $item at $wide px") { bitmap(item)?.width == wide && image(item)!!.width > 0 }

    /** Zooms item [item] in off its center, and tells where it shows then. */
    private fun RecyclerView.zoomIn(item: Int = 0): ZoomImageView.Place {
        val image = image(item)!!
        val fitted = FloatArray(9).also { image.imageMatrix.getValues(it) }[Matrix.MSCALE_X]
        image.zoomTo(fitted * 3f, 80f, 120f)
        assertTrue(image.isZoomed)
        return image.place()!!
    }

    private fun RecyclerView.assertKept(what: String, before: ZoomImageView.Place, item: Int = 0) {
        val image = image(item)!!
        assertTrue("$what: zoomed", image.isZoomed)
        val now = image.place()!!
        assertEquals("$what: zoom", before.zoom, now.zoom, 0.02f)
        assertEquals("$what: across", before.x, now.x, 0.02f)
        assertEquals("$what: down", before.y, now.y, 0.02f)
    }

    @Test
    fun aPageTakingOverFromItsPreviewKeepsTheZoom() {
        for (mode in listOf(paged, column)) {
            // A little taller than the page: a column's item changes its height with it.
            val source = Source(filled(20, 31, Color.RED), open = false)
            val adapter = adapter(source, mode)
            val list = show(adapter)
            list.awaitWidth(20)
            source.sizeGate.countDown()
            pass(100)
            val before = list.zoomIn()
            source.gate.countDown()
            idleUntil("the page shown") { list.bitmap()!!.width > 20 }
            pass(500)
            list.assertKept("$mode", before)
            adapter.release()
        }
    }

    @Test
    fun aColumnsPageKeepsTheZoomAsTheFirstPagesShapeIsLearned() {
        val source = Source(open = false).also { it.gate.countDown() }
        val adapter = adapter(source, column)
        val list = show(adapter)
        list.awaitWidth(320)
        val before = list.zoomIn()
        var told = false
        adapter.registerAdapterDataObserver(object : RecyclerView.AdapterDataObserver() {
            override fun onItemRangeChanged(positionStart: Int, itemCount: Int) {
                told = true
            }
        })
        source.sizeGate.countDown()
        idleUntil("the first page's shape learned") { told }
        pass(500)
        list.assertKept("the first page's shape learned", before)
        adapter.release()
    }

    /** A 1200 x 1800 AVIF page whose first layer is red and whose full image is blue, once [layerTurns] is set up. */
    private val layered = byteArrayOf(0, 0, 0, 16) + "ftypavif".toByteArray() + ByteArray(4) + ByteArray(64)

    /** Decodes [layered]: its first layer, then its full image, each once its turn is released. */
    private fun layerTurns(): List<CountDownLatch> {
        val file = FakeAvifCodec.info(1200, 1800)
        val inner = FakeAvifCodec(file, listOf(FakeAvifCodec.info(300, 450), file), listOf(Color.RED, Color.BLUE))
        val turns = List(2) { CountDownLatch(1) }
        val renders = AtomicInteger()
        Avif.codec = object : AvifCodec by inner {
            override fun render(handle: Long, bitmap: Bitmap, sample: Int, threads: Int) {
                turns.getOrNull(renders.getAndIncrement())?.await(Waits.LIVENESS_MS, TimeUnit.MILLISECONDS)
                inner.render(handle, bitmap, sample, threads)
            }
        }
        return turns
    }

    @Test
    fun aPagesFirstLayerTakingOverFromItsPreviewKeepsTheZoom() {
        for (mode in listOf(paged, column)) {
            val turns = layerTurns()
            val source = object : PageSource {
                override val pageCount: Int get() = 1

                override fun loadPage(index: Int, target: Target): Bitmap = Decoders.decode(layered, target)

                override fun keptPreview(index: Int): Bitmap = filled(20, 30, Color.GREEN)

                override fun pageSize(index: Int): IntArray = intArrayOf(1200, 1800)

                override val cheapSizes: Boolean get() = false

                override fun close() {}
            }
            val adapter = adapter(source, mode)
            val list = show(adapter)
            fun color() = list.bitmap()?.let { it.getPixel(it.width / 2, it.height / 2) }
            idleUntil("the preview shown") { color() == Color.GREEN && list.image()!!.width > 0 }
            pass(100)
            val before = list.zoomIn()
            turns[0].countDown()
            idleUntil("the first layer shown") { color() == Color.RED }
            pass(100)
            list.assertKept("$mode, first layer", before)
            turns[1].countDown()
            idleUntil("the page shown") { color() == Color.BLUE }
            pass(100)
            list.assertKept("$mode, page", before)
            adapter.release()
        }
    }

    @Test
    fun aFirstLayerInAViewAnotherPageLeftZoomedIsFitted() {
        val turns = layerTurns()
        val source = object : PageSource {
            override val pageCount: Int get() = 3

            override fun loadPage(index: Int, target: Target): Bitmap = if (index == 2) Decoders.decode(layered, target) else filled(100, 150, Color.LTGRAY)

            override fun pageSize(index: Int): IntArray = if (index == 2) intArrayOf(1200, 1800) else intArrayOf(100, 150)

            override fun close() {}
        }
        val adapter = adapter(source, paged)
        adapter.tallPages = setOf(0)
        val list = show(adapter)
        // Views off screen are used again at once.
        list.setItemViewCacheSize(0)
        idleUntil("the first page shown") { list.bitmap() != null && list.image()!!.width > 0 }
        val image = list.image()!!
        assertEquals(ZoomImageView.FitMode.WIDTH, image.fitMode)
        list.zoomIn()
        list.scrollToPosition(1)
        idleUntil("the second page shown") { list.bitmap(1) != null }
        list.scrollToPosition(2)
        idleUntil("the third page bound") { list.image(2) != null }
        assertSame("the first page's view used again", image, list.image(2))
        turns[0].countDown()
        idleUntil("the first layer shown") { list.bitmap(2)?.let { it.getPixel(it.width / 2, it.height / 2) } == Color.RED }
        assertEquals(ZoomImageView.FitMode.SCREEN, image.fitMode)
        assertFalse(image.isZoomed)
        turns[1].countDown()
        adapter.release()
    }

    @Test
    fun aPageDecodedAnewForTheScreenThatStayedTurnedKeepsTheZoom() {
        val adapter = adapter(Source(), paged)
        // The first page turns the screen.
        adapter.turnsFor = { it == 0 }
        val list = show(adapter)
        idleUntil("the first page shown") { list.bitmap() != null }
        adapter.turned = true
        list.resize(470, 320)
        list.scrollToPosition(1)
        adapter.turned = false
        // Decoded for the portrait screen it may turn back to.
        list.awaitWidth(313, item = 1)
        val before = list.zoomIn(1)
        pass(1_600)
        list.awaitWidth(213, item = 1)
        list.assertKept("decoded for landscape", before, item = 1)
        adapter.release()
    }

    @Test
    fun aPageProcessedOrShownPlainAgainKeepsTheZoom() {
        for (mode in listOf(paged, column)) {
            val enhancer = Enhancer()
            val adapter = adapter(Source(), mode, enhancer)
            val list = show(adapter)
            idleUntil("the page shown") { list.bitmap() != null && list.image()!!.width > 0 }
            adapter.reading(0)
            pass(100)
            val before = list.zoomIn()
            fun awaitProcessed(times: Int) = idleUntil("the page processed", step = { pass(20) }) {
                enhancer.made.get() >= times && list.bitmap()!!.getPixel(5, 5) == enhancer.color
            }
            enhancer.later = false
            adapter.aiWake()
            awaitProcessed(1)
            list.assertKept("$mode, processed", before)
            enhancer.later = true
            adapter.aiChanged()
            idleUntil("the page plain again", step = { pass(20) }) { list.bitmap()!!.getPixel(5, 5) == Color.LTGRAY }
            list.assertKept("$mode, plain again", before)
            enhancer.later = false
            adapter.aiWake()
            awaitProcessed(2)
            list.assertKept("$mode, processed anew", before)
            adapter.release()
        }
    }

    /** Sends [image] a touch event at [at] with fingers at the [x] of its width. */
    private fun send(image: ZoomImageView, down: Long, at: Long, action: Int, vararg x: Float) {
        val props = Array(x.size) { MotionEvent.PointerProperties().apply { id = it; toolType = MotionEvent.TOOL_TYPE_FINGER } }
        val coords = Array(x.size) { MotionEvent.PointerCoords().apply { this.x = x[it] * image.width; y = 200f; pressure = 1f; size = 1f } }
        MotionEvent.obtain(down, down + at, action, x.size, props, coords, 0, 0, 1f, 1f, 0, 0, 0, 0).let {
            image.dispatchTouchEvent(it)
            it.recycle()
        }
    }

    @Test
    fun aPageArrivingDuringAPinchKeepsThePinchGoing() {
        for (mode in listOf(paged, column)) {
            val source = Source(filled(20, 30, Color.RED), open = false)
            source.sizeGate.countDown()
            val adapter = adapter(source, mode)
            val list = show(adapter)
            list.awaitWidth(20)
            pass(100)
            val image = list.image()!!
            val second = 1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT
            val t = SystemClock.uptimeMillis()
            send(image, t, 0, MotionEvent.ACTION_DOWN, 0.22f)
            send(image, t, 16, MotionEvent.ACTION_POINTER_DOWN or second, 0.22f, 0.78f)
            for (i in 1..5) send(image, t, 16L + 16 * i, MotionEvent.ACTION_MOVE, 0.22f - 0.02f * i, 0.78f + 0.02f * i)
            assertTrue("pinched", image.isPinched && image.isZoomed)
            val before = image.place()!!
            source.gate.countDown()
            idleUntil("the page shown") { list.bitmap()!!.width > 20 }
            assertTrue(image.isPinched)
            list.assertKept("$mode, during the pinch", before)
            for (i in 6..10) send(image, t, 16L + 16 * i, MotionEvent.ACTION_MOVE, 0.22f - 0.02f * i, 0.78f + 0.02f * i)
            assertTrue("$mode: the pinch goes on", image.place()!!.zoom > before.zoom * 1.05f)
            send(image, t, 200, MotionEvent.ACTION_POINTER_UP or second, 0.02f, 0.98f)
            send(image, t, 216, MotionEvent.ACTION_UP, 0.02f)
            adapter.release()
        }
    }

    @Test
    fun aPageArrivingRightAfterADoubleTapKeepsTheZoomAndGetsItsDetail() {
        for (mode in listOf(paged, column)) {
            val source = Source(filled(20, 30, Color.RED), open = false)
            source.sizeGate.countDown()
            val adapter = adapter(source, mode)
            val list = show(adapter)
            list.awaitWidth(20)
            pass(100)
            val image = list.image()!!
            val t = SystemClock.uptimeMillis()
            send(image, t, 0, MotionEvent.ACTION_DOWN, 0.5f)
            send(image, t, 20, MotionEvent.ACTION_UP, 0.5f)
            pass(100)
            send(image, t + 100, 0, MotionEvent.ACTION_DOWN, 0.5f)
            assertTrue("zoomed at the second tap", image.isZoomed)
            val before = image.place()!!
            source.gate.countDown()
            idleUntil("the page shown") { list.bitmap()!!.width > 20 }
            list.assertKept("$mode, before the finger lifts", before)
            send(image, t + 100, 20, MotionEvent.ACTION_UP, 0.5f)
            pass(ViewConfiguration.getDoubleTapTimeout() + 100L)
            idleUntil("the zoom's detail", step = { pass(50) }) { image.detailShown != null }
            list.assertKept("$mode, once settled", before)
            adapter.release()
        }
    }

    @Test
    fun turningTheScreenFitsTheZoomedPageAnew() {
        for (mode in listOf(paged, column)) {
            val adapter = adapter(Source(), mode)
            val list = show(adapter)
            idleUntil("the page shown") { list.bitmap() != null && list.image()!!.width > 0 }
            pass(100)
            list.zoomIn()
            list.resize(470, 320)
            pass(500)
            assertFalse("$mode", list.image()!!.isZoomed)
            adapter.release()
        }
    }
}
