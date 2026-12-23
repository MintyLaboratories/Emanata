package minty.emanata.ui

import android.app.Application
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Looper
import android.view.View
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import minty.emanata.R
import minty.emanata.data.Prefs
import minty.emanata.data.ResumeMode
import minty.emanata.reader.Fixtures
import minty.emanata.reader.TestImages
import minty.emanata.testing.awaitUntil
import minty.emanata.testing.idleUntil
import minty.emanata.util.Collect
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.lang.ref.WeakReference
import java.util.Collections

/** Leaving the reader frees its pages' memory: nothing keeps it, and a garbage collection runs soon after. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ViewerActivityCollectTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val gc = Collect.gc
    private val later = Collect.later

    /** Delays of the collections asked for, their tasks run by the test. */
    private val asked = Collections.synchronizedList(ArrayList<Pair<Long, Runnable>>())

    @Volatile
    private var collections = 0

    @Before
    fun setUp() {
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit().clear().commit()
        Prefs(context).resumeMode = ResumeMode.NO
        Collect.gc = { collections++ }
        Collect.later = { ms, task -> asked += ms to task }
    }

    @After
    fun tearDown() {
        Collect.gc = gc
        Collect.later = later
    }

    private fun open(): ActivityController<ViewerActivity> {
        val pages = (0 until 3).map { Fixtures.entry("p%02d.png".format(it), TestImages.png(60, 90)) }
        val book = Fixtures.zip(File(tmp.newFolder(), "Sample v01.cbz"), *pages.toTypedArray())
        val intent = Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, book.absolutePath)
        val c = Robolectric.buildActivity(ViewerActivity::class.java, intent).setup()
        idleUntil("the book open") { c.get().findViewById<View>(R.id.viewer_progress).visibility != View.VISIBLE && c.get().openSettled() }
        idleUntil("the page shown") { !c.get().pageAdapter!!.blankAt(0) }
        return c
    }

    @Test
    fun leavingTheReaderCollectsGarbageSoonAfter() {
        val c = open()
        c.get().finish()
        c.pause().stop().destroy()
        // Asked once the AI work queued ends: on the AI thread when a test before started it.
        awaitUntil("a collection asked for") { asked.isNotEmpty() }
        assertEquals(Collect.DELAY_MS, asked.single().first)
        assertEquals("not before its delay", 0, collections)
        asked.single().second.run()
        assertEquals(1, collections)
    }

    @Test
    fun aReaderOnlyHiddenCollectsNothing() {
        val c = open()
        c.pause().stop()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(asked.isEmpty())
        // Left open, the reader would ask as the test ends, into the next one's count.
        c.destroy()
        awaitUntil("a collection asked for") { asked.isNotEmpty() }
    }

    @Test
    fun nothingKeepsALeftReaderOrItsPages() {
        val (viewer, page) = openAndLeave()
        awaitUntil("the reader collected") {
            System.gc()
            viewer.get() == null
        }
        awaitUntil("its page collected") {
            System.gc()
            page.get() == null
        }
    }

    /** A reader opened and left, and the page it showed, held weakly: the test's frame keeps neither. */
    private fun openAndLeave(): Pair<WeakReference<ViewerActivity>, WeakReference<Bitmap>> {
        val c = open()
        val refs = WeakReference(c.get()) to WeakReference(shownPage(c.get()))
        c.get().finish()
        c.pause().stop().destroy()
        shadowOf(Looper.getMainLooper()).idle()
        return refs
    }

    /** The bitmap the first page shows. */
    private fun shownPage(viewer: ViewerActivity): Bitmap {
        val found = ArrayList<Bitmap>()
        fun walk(v: View) {
            ((v as? ZoomImageView)?.drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap?.let { found += it }
            if (v is android.view.ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(viewer.window.decorView)
        return found.first()
    }
}
