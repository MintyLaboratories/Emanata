package minty.emanata.ui

import android.app.Application
import android.graphics.Bitmap
import android.view.ContextThemeWrapper
import android.view.View
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import minty.emanata.R
import minty.emanata.reader.Decoders
import minty.emanata.reader.Half
import minty.emanata.reader.PageSource
import minty.emanata.reader.Target
import minty.emanata.testing.idleUntil
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Only the reader's pages are decoded for the screen alone ([Decoders.forScreen]), so only
 * they may stay on the GPU as hardware bitmaps no code reads: thumbnails and seek previews,
 * drawn and also kept or scaled, are not.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ScreenDecodeTest {

    /** Records, for each page decode, whether it was for the screen alone. */
    private class RecordingSource(override val pageCount: Int = 3) : PageSource {
        val forScreen: MutableList<Boolean> = CopyOnWriteArrayList()
        override val cheapSizes: Boolean = false
        override fun loadPage(index: Int, target: Target): Bitmap {
            forScreen += Decoders.screenPending()
            return Bitmap.createBitmap(target.width.coerceAtLeast(1), target.height.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        }

        override fun close() {}
    }

    private val context get() = ContextThemeWrapper(ApplicationProvider.getApplicationContext<Application>(), R.style.Theme_Emanata)

    private fun RecyclerView.laidOut(w: Int, h: Int, horizontal: Boolean): RecyclerView = apply {
        layoutManager = LinearLayoutManager(context, if (horizontal) LinearLayoutManager.HORIZONTAL else LinearLayoutManager.VERTICAL, false)
        measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
        layout(0, 0, w, h)
    }

    @Test
    fun theReadersPagesAreDecodedForTheScreen() {
        val source = RecordingSource()
        val adapter = PageAdapter(source = source, mode = PageAdapter.Mode.PAGED, onTap = { _, _ -> }, doubleTapZoom = false, twoPage = false, preload = 0)
        RecyclerView(context).apply { this.adapter = adapter }.laidOut(1848, 2960, horizontal = true)
        idleUntil("the first page decoded") { source.forScreen.isNotEmpty() }
        assertTrue(source.forScreen.all { it })
        adapter.release()
    }

    @Test
    fun thumbnailsAreNot() {
        val source = RecordingSource(pageCount = 2)
        val adapter = ThumbAdapter(source, currentPage = 0) {}
        RecyclerView(context).apply { this.adapter = adapter }.laidOut(400, 2000, horizontal = false)
        idleUntil("both thumbnails decoded") { source.forScreen.size >= 2 }
        assertTrue(source.forScreen.none { it })
        adapter.release()
    }

    @Test
    fun seekPreviewsAreNot() {
        val source = RecordingSource()
        val adapter = SeekPreviewAdapter(source, thumbHeight = 90, linear = false, exact = true) {}
        adapter.show(List(3) { SeekStrip.Cell(listOf(PageLayout.Part(it, Half.WHOLE)), "${it + 1}", listOf(SeekStrip.DEFAULT_ASPECT), listOf(true)) }, current = 0)
        RecyclerView(context).apply { this.adapter = adapter }.laidOut(2000, 200, horizontal = true)
        idleUntil("a seek preview decoded") { source.forScreen.isNotEmpty() }
        assertTrue(source.forScreen.none { it })
        adapter.release()
    }
}
