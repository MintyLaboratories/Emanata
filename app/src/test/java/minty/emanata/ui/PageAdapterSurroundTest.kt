package minty.emanata.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.view.ContextThemeWrapper
import android.view.View
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import minty.emanata.R
import minty.emanata.reader.BitmapUtils
import minty.emanata.reader.DecodeException
import minty.emanata.reader.Filters
import minty.emanata.reader.PageSource
import minty.emanata.reader.Target
import minty.emanata.testing.idleUntil
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/** Pages filling the room around them with their own colors ([PageAdapter.pageColors]). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PageAdapterSurroundTest {

    private val context get() = ContextThemeWrapper(ApplicationProvider.getApplicationContext<Application>(), R.style.Theme_Emanata_Viewer)

    private val colors = listOf(Color.rgb(200, 40, 30), Color.rgb(20, 60, 190), Color.rgb(30, 150, 60))

    /** Plain 100 x 300 pages, each of its color; page [stalled] decodes only after [release], page [broken] never. */
    private inner class Source(private val stalled: Int = -1, private val broken: Int = -1, private val preview: Int? = null) : PageSource {
        val release = CountDownLatch(1)
        val previews = AtomicInteger()
        override val pageCount: Int get() = colors.size

        override fun loadPage(index: Int, target: Target): Bitmap {
            if (index == stalled) release.await(60, TimeUnit.SECONDS)
            if (index == broken) throw DecodeException("broken")
            return plain(colors[index])
        }

        /** Stored only by the second look, as a preview still being written. */
        override fun keptPreview(index: Int): Bitmap? = if (previews.incrementAndGet() < 2) null else preview?.let(::plain)

        override fun close() {}
    }

    private fun plain(color: Int) = Bitmap.createBitmap(100, 300, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }

    @After
    fun tearDown() {
        BitmapUtils.gpuBitmaps = platform
    }

    private val platform = BitmapUtils.gpuBitmaps

    private fun adapter(source: PageSource, mode: PageAdapter.Mode = PageAdapter.Mode.PAGED, preload: Int = 0) =
        PageAdapter(source = source, mode = mode, onTap = { _, _ -> }, doubleTapZoom = false, preload = preload)

    private fun holder(adapter: PageAdapter) = adapter.onCreateViewHolder(FrameLayout(context), 0).also { it.lay() }

    private fun PageAdapter.PageHolder.lay() {
        itemView.measure(View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(300, View.MeasureSpec.EXACTLY))
        itemView.layout(0, 0, 600, 300)
    }

    private fun PageAdapter.PageHolder.color(): Int? = surround!!.drawn()?.first

    private fun near(a: Int?, b: Int) = a != null && listOf(16, 8, 0).all { abs((a shr it and 0xFF) - (b shr it and 0xFF)) <= 2 }

    @Test
    fun aPageBringsItsColorsAndASwitchTakesThemAwayInPlace() {
        val adapter = adapter(Source())
        val holder = holder(adapter)
        adapter.onBindViewHolder(holder, 0)
        idleUntil("the page shown") { holder.images[0].drawable != null && !adapter.decoding }
        assertNull("off by default", holder.color())
        val shown = holder.images[0].drawable
        adapter.pageColors = true
        idleUntil("its colors") { near(holder.color(), colors[0]) }
        adapter.filter = Filters.INVERT
        assertNotEquals("filtered as the page", true, near(holder.color(), colors[0]))
        adapter.filter = Filters.NONE
        assertTrue(near(holder.color(), colors[0]))
        adapter.pageColors = false
        assertNull(holder.color())
        assertEquals("the page stayed", shown, holder.images[0].drawable)
        adapter.release()
    }

    @Test
    fun aHolderUsedAgainNeverKeepsAnotherPagesColors() {
        val source = Source(stalled = 1, broken = 2)
        val adapter = adapter(source).apply { pageColors = true }
        val holder = holder(adapter)
        adapter.onBindViewHolder(holder, 0)
        idleUntil("the first page's colors") { near(holder.color(), colors[0]) }
        adapter.onBindViewHolder(holder, 1)
        assertNull("the next page still decodes", holder.color())
        source.release.countDown()
        idleUntil("the next page's colors") { near(holder.color(), colors[1]) }
        adapter.onBindViewHolder(holder, 2)
        idleUntil("the broken page's card") { holder.images[0].drawable is ErrorPageDrawable }
        assertNull("a page that failed", holder.color())
        adapter.onBindViewHolder(holder, 0)
        assertTrue("known at once", near(holder.color(), colors[0]))
        adapter.onViewRecycled(holder)
        assertNull(holder.color())
        adapter.release()
    }

    @Test
    fun aPageReadAheadHasItsColorsAsItBinds() {
        val adapter = adapter(Source(), preload = 1).apply { pageColors = true }
        val first = holder(adapter)
        adapter.onBindViewHolder(first, 0)
        idleUntil("the first page's colors, and the next page decoded") { near(first.color(), colors[0]) && !adapter.decoding && !adapter.findingEdges }
        val next = holder(adapter)
        adapter.onBindViewHolder(next, 1)
        assertTrue("at once", near(next.color(), colors[1]))
        adapter.release()
    }

    /** Takes every page for one on the GPU, counting how often it is read back. */
    private inner class OnGpu : BitmapUtils.GpuBitmaps {
        val reads = AtomicInteger()
        override fun isHardware(b: Bitmap) = true
        override fun readBack(hardware: Bitmap): Bitmap {
            reads.incrementAndGet()
            return hardware.copy(Bitmap.Config.ARGB_8888, false)
        }
    }

    @Test
    fun aPageOnTheGpuIsReadFromItsStoredPreview() {
        val gpu = OnGpu()
        BitmapUtils.gpuBitmaps = gpu
        // The preview's own color shows where the colors came from.
        val adapter = adapter(Source(preview = colors[2])).apply { pageColors = true }
        val holder = holder(adapter)
        adapter.onBindViewHolder(holder, 0)
        idleUntil("the preview's colors") { near(holder.color(), colors[2]) }
        assertEquals(0, gpu.reads.get())
        adapter.release()
    }

    @Test
    fun aPageOnTheGpuWithoutAPreviewIsReadBackOnce() {
        val gpu = OnGpu()
        BitmapUtils.gpuBitmaps = gpu
        val adapter = adapter(Source()).apply { pageColors = true }
        val holder = holder(adapter)
        adapter.onBindViewHolder(holder, 0)
        idleUntil("the page's colors") { near(holder.color(), colors[0]) }
        assertEquals(1, gpu.reads.get())
        adapter.release()
    }

    @Test
    fun aContinuousColumnStaysBlack() {
        val adapter = adapter(Source(), mode = PageAdapter.Mode.CONTINUOUS).apply { pageColors = true }
        val holder = adapter.onCreateViewHolder(FrameLayout(context), 0)
        assertNull(holder.surround)
        assertNull(holder.container.background)
        adapter.release()
    }
}
