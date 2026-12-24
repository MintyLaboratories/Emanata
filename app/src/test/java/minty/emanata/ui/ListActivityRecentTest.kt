package minty.emanata.ui

import minty.emanata.testing.bookId
import android.Manifest
import android.app.Application
import android.os.Environment
import android.view.View
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import minty.emanata.R
import minty.emanata.testing.idleUntil
import minty.emanata.data.HistoryItem
import minty.emanata.data.Library
import minty.emanata.data.MoreAction
import minty.emanata.data.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/** The "Recent" row of Browse: there with history except in its own folder, following the reader at once, redrawn only when it changes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class ListActivityRecentTest {

    private lateinit var context: Application
    private lateinit var library: Library
    private lateinit var root: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        shadowOf(context).grantPermissions(Manifest.permission.READ_EXTERNAL_STORAGE)
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        for (name in listOf("ui", "library")) context.getSharedPreferences(name, 0).edit().clear().commit()
        root = Environment.getExternalStorageDirectory()
        library = Library(context)
    }

    /** True once the screen waits on nothing but the test: listed, favorites classified, facts read, presence asked, its menu looked into. */
    private fun ListActivity.quiet() =
        listJob?.isCompleted == true && listOf(classifyJob, factsJob, presenceJob, moreLook).none { it?.isCompleted == false }

    /** Runs the main looper until the screen is quiet. */
    private fun ListActivity.settle() = idleUntil("the library screen quiet") { quiet() }

    /** A book with content of its own: no copy of another. */
    private fun book(folder: String, name: String): File =
        File(root, folder).apply { mkdirs() }.let { File(it, name).apply { writeText("$folder/$name") } }

    private fun read(book: File) = library.addHistory(HistoryItem(book.absolutePath, book.name, 1, 10, System.currentTimeMillis(), bookId(book)))

    private fun launch(): ListActivity {
        val activity = Robolectric.buildActivity(ListActivity::class.java).setup().get()
        activity.settle()
        return activity
    }

    private fun ListActivity.adapter() = findViewById<RecyclerView>(R.id.recycler).adapter as BookAdapter

    /** No work of this test's screens runs on into the next. */
    @After
    fun awaitLeftovers() = awaitLeftoverWork()

    @Test
    fun anEmptyFolderKeepsTheRow() {
        read(book("Series", "01.cbz"))
        val empty = File(root, "Empty").apply { mkdirs() }
        Prefs(context).lastPath = empty.absolutePath
        val activity = launch()
        assertEquals("Series", activity.adapter().header?.subtitle)
        assertEquals(1, activity.adapter().itemCount)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.empty_view).visibility)
    }

    /** A document another app handed over is kept in the app's cache, which is no folder to browse. */
    @Test
    fun aCopyInTheAppsCacheIsNoRecentFolder() {
        read(book("Series", "01.cbz"))
        val copy = File(context.cacheDir, "incoming").apply { mkdirs() }.let { File(it, "Mailed.cbz").apply { writeText("mailed") } }
        read(copy)
        Prefs(context).lastPath = File(root, "Elsewhere").apply { mkdirs() }.absolutePath
        assertEquals("Series", launch().adapter().header?.subtitle)
        // In History it names no folder of the app's, nor leads there.
        Prefs(context).startupTab = Prefs.TAB_HISTORY
        val history = launch()
        val recycler = history.findViewById<RecyclerView>(R.id.recycler)
        assertNull(history.adapter().entries().single { it.path == copy.absolutePath }.subtitle)
        recycler.measure(0, 0)
        recycler.layout(0, 0, 1000, 2000)
        fun offered(file: File): Boolean {
            recycler.findViewHolderForAdapterPosition(history.adapter().positionOf(file.absolutePath))!!.itemView.performLongClick()
            history.settle()
            history.findViewById<View>(R.id.selection_more).performClick()
            history.settle()
            val menu = history.moreMenu!!
            return (0 until menu.childCount).any { menu.getChildAt(it).tag == MoreAction.SHOW_IN_FOLDER }.also {
                @Suppress("DEPRECATION")
                history.onBackPressed()
                history.settle()
                recycler.layout(0, 0, 1000, 2000)
            }
        }
        assertEquals(listOf(false, true), listOf(copy, File(root, "Series/01.cbz")).map(::offered))
    }

    @Test
    fun theRecentFolderItselfHasNoRow() {
        read(book("Series", "01.cbz"))
        Prefs(context).lastPath = File(root, "Series").absolutePath
        val activity = launch()
        assertNull(activity.adapter().header)
        assertEquals(1, activity.adapter().itemCount)
        // A book read elsewhere brings it, in view above a list at its top.
        read(book("Other", "01.cbz"))
        activity.settle()
        assertEquals("Other", activity.adapter().header?.subtitle)
        assertEquals(0, activity.firstShown())
        // Up in the parent it shows again, and going there takes it away.
        read(book("Series", "01.cbz"))
        activity.settle()
        assertNull(activity.adapter().header)
        activity.findViewById<CrumbBar>(R.id.pathbar).let { bar -> bar.onCrumbClick!!(bar.crumbs[bar.crumbs.size - 2]) }
        activity.settle()
        assertEquals("Series", activity.adapter().header?.subtitle)
        activity.adapter().header!!.onClick()
        activity.settle()
        assertNull(activity.adapter().header)
    }

    /** The first row in view once the list is laid out. */
    private fun ListActivity.firstShown(): Int {
        val recycler = findViewById<RecyclerView>(R.id.recycler)
        recycler.measure(View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(300, View.MeasureSpec.EXACTLY))
        recycler.layout(0, 0, 1000, 300)
        return (recycler.layoutManager as LinearLayoutManager).findFirstVisibleItemPosition()
    }

    @Test
    fun followsABookOpenedMeanwhileWithoutRedrawingTheList() {
        read(book("Series", "01.cbz"))
        Prefs(context).lastPath = File(root, "Elsewhere").apply { mkdirs() }.absolutePath
        val activity = launch()
        val adapter = activity.adapter()
        val events = ArrayList<String>()
        adapter.registerAdapterDataObserver(object : RecyclerView.AdapterDataObserver() {
            override fun onChanged() {
                events += "all"
            }

            override fun onItemRangeChanged(positionStart: Int, itemCount: Int) {
                events += "changed $positionStart+$itemCount"
            }

            override fun onItemRangeChanged(positionStart: Int, itemCount: Int, payload: Any?) {
                events += "changed $positionStart+$itemCount"
            }

            override fun onItemRangeInserted(positionStart: Int, itemCount: Int) {
                events += "inserted $positionStart+$itemCount"
            }

            override fun onItemRangeRemoved(positionStart: Int, itemCount: Int) {
                events += "removed $positionStart+$itemCount"
            }
        })

        // Another book of the same folder: the row looks the same, nothing is redrawn.
        read(book("Series", "02.cbz"))
        activity.settle()
        assertEquals(emptyList<String>(), events)

        // A book elsewhere: only the row changes, and it takes there.
        read(book("Other", "01.cbz"))
        activity.settle()
        assertEquals(listOf("changed 0+1"), events)
        assertEquals("Other", adapter.header?.subtitle)
        val recycler = activity.findViewById<RecyclerView>(R.id.recycler)
        recycler.measure(0, 0)
        recycler.layout(0, 0, 1000, 2000)
        val row = recycler.findViewHolderForAdapterPosition(0)
        assertNotNull(row)
        row!!.itemView.performClick()
        activity.settle()
        assertEquals(File(root, "Other").absolutePath, activity.findViewById<CrumbBar>(R.id.pathbar).crumbs.last().path)
    }
}
