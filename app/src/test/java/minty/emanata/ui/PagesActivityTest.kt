package minty.emanata.ui

import android.app.Application
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import android.view.WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
import androidx.core.view.marginBottom
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import minty.emanata.R
import minty.emanata.data.BookRef
import minty.emanata.data.Library
import minty.emanata.data.PageCounts
import minty.emanata.data.Prefs
import minty.emanata.data.ScreenBrightness
import minty.emanata.testing.bookId
import minty.emanata.testing.idleUntil
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** The Pages grid opens at the page being read and keeps its place when made anew. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PagesActivityTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /** Touched, as on a phone or tablet: no cell takes focus, which would hold the grid's place. */
    @Before
    fun touch() = InstrumentationRegistry.getInstrumentation().setInTouchMode(true)

    private fun PagesActivity.grid(): RecyclerView = findViewById(R.id.pages_recycler)

    private fun PagesActivity.first(): Int = (grid().layoutManager as GridLayoutManager).findFirstVisibleItemPosition()

    private fun PagesActivity.awaitPages() = idleUntil("the pages laid out") { grid().adapter != null && first() >= 0 }

    private fun build(): ActivityController<PagesActivity> {
        val book = File(tmp.root, "long.cbz")
        ZipOutputStream(book.outputStream()).use { zip ->
            repeat(200) {
                zip.putNextEntry(ZipEntry("p%03d.png".format(it)))
                zip.write(byteArrayOf(0))
                zip.closeEntry()
            }
        }
        val intent = Intent(ApplicationProvider.getApplicationContext<Application>(), PagesActivity::class.java)
            .putExtra(PagesActivity.EXTRA_PATH, book.absolutePath)
            .putExtra(PagesActivity.EXTRA_PAGE, 60)
        return Robolectric.buildActivity(PagesActivity::class.java, intent)
    }

    @Test
    fun thePageReadStaysAtTheTopWhileThumbnailsComeIn() {
        val controller = build().setup()
        val pages = controller.get()
        pages.awaitPages()
        // A thumbnail coming in lays the grid out again.
        repeat(25) {
            pages.grid().requestLayout()
            shadowOf(Looper.getMainLooper()).idle()
        }
        assertEquals(60, pages.first())
        controller.pause().stop().destroy()
    }

    @Test
    fun theGridIsAsBrightAsTheReader() {
        val prefs = Prefs(ApplicationProvider.getApplicationContext<Application>())
        for (brightness in listOf(ScreenBrightness(auto = false, percent = 20), ScreenBrightness(auto = true, percent = 20))) {
            prefs.screenBrightness = brightness
            val controller = build().create()
            assertEquals(brightness.level ?: BRIGHTNESS_OVERRIDE_NONE, controller.get().window.attributes.screenBrightness, 0f)
            controller.destroy()
        }
    }

    @Test
    fun aCopyShowsThePagesHiddenInItNotThoseOnline() {
        val controller = build()
        val book = File(tmp.root, "long.cbz")
        val library = Library(ApplicationProvider.getApplicationContext<Application>())
        library.setPageCounts(bookId(book), PageCounts(201, 200, setOf(0)))
        library.setHiddenPages(BookRef(bookId(book), book.path), setOf(0), 201)
        controller.setup().get().awaitPages()
        assertEquals(200, controller.get().grid().adapter!!.itemCount)
        controller.pause().stop().destroy()
    }

    @Test
    fun turningTheDeviceWhileThePagesLoadStillOpensAtThePageRead() {
        val state = Bundle()
        val loading = build().create().start().resume()
        assertNull(loading.get().grid().adapter)
        loading.pause().saveInstanceState(state).stop().destroy()
        val controller = build().setup(state)
        controller.get().awaitPages()
        assertTrue("${controller.get().first()}, $state", controller.get().first() in 30..60)
        controller.pause().stop().destroy()
    }

    @Test
    @Config(qualifiers = "w400dp-h800dp")
    fun turningToOtherColumnsAndBackKeepsTheFirstPageInView() {
        val controller = build().setup()
        val upright = controller.get()
        upright.awaitPages()
        val layout = upright.grid().layoutManager as GridLayoutManager
        // One row on: the row scrolled past stays laid out, hidden above the first one in view.
        upright.grid().scrollBy(0, layout.findViewByPosition(60)!!.let { layout.getDecoratedBottom(it) + it.marginBottom } - upright.grid().paddingTop)
        val page = upright.first()
        assertEquals(60 + layout.spanCount, page)
        assertTrue(layout.getPosition(layout.getChildAt(0)!!) < page)
        RuntimeEnvironment.setQualifiers("w800dp-h400dp")
        controller.recreate()
        val turned = controller.get()
        turned.awaitPages()
        val columns = (turned.grid().layoutManager as GridLayoutManager).spanCount
        assertTrue("$columns columns", columns > layout.spanCount)
        assertTrue("$page, then ${turned.first()} of $columns columns", page in turned.first() until turned.first() + columns)
        RuntimeEnvironment.setQualifiers("w400dp-h800dp")
        controller.recreate()
        val back = controller.get()
        back.awaitPages()
        assertEquals(page, back.first())
        controller.pause().stop().destroy()
    }

    @Test
    fun turningTheDeviceKeepsTheGridWhereItWasScrolled() {
        val controller = build().setup()
        controller.get().awaitPages()
        assertTrue("${controller.get().first()}", controller.get().first() in 30..60)
        controller.get().grid().scrollToPosition(140)
        idleUntil("scrolled") { controller.get().first() > 100 }
        val before = controller.get().first()
        controller.recreate()
        controller.get().awaitPages()
        assertTrue("$before, then ${controller.get().first()}", controller.get().first() in before - 5..before + 5)
        controller.pause().stop().destroy()
    }
}
