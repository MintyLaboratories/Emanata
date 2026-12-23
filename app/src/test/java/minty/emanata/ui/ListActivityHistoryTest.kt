package minty.emanata.ui

import minty.emanata.testing.bookId
import android.Manifest
import android.app.Application
import android.os.Environment
import android.view.View
import android.widget.TextView
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.appbar.MaterialToolbar
import minty.emanata.R
import minty.emanata.testing.idleUntil
import minty.emanata.data.BookId
import minty.emanata.data.BookRef
import minty.emanata.data.Bookmark
import minty.emanata.data.HistoryItem
import minty.emanata.data.Library
import minty.emanata.data.MoreAction
import minty.emanata.data.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.io.File

/** History rows open their book; selected, the button continues it and the menu shows its folder. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class ListActivityHistoryTest {

    private lateinit var context: Application
    private lateinit var book: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        shadowOf(context).grantPermissions(Manifest.permission.READ_EXTERNAL_STORAGE)
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        for (name in listOf("ui", "library")) context.getSharedPreferences(name, 0).edit().clear().commit()
        val dir = File(Environment.getExternalStorageDirectory(), "shelf").apply { mkdirs() }
        book = File(dir, "one.cbz").apply { createNewFile() }
        Library(context).addHistory(HistoryItem(book.absolutePath, book.name, 4, 10, 1L, bookId(book)))
        Prefs(context).startupTab = Prefs.TAB_HISTORY
    }

    /** True once the screen waits on nothing but the test: listed, favorites classified, facts read, presence asked, its menu looked into. */
    private fun ListActivity.quiet() =
        listJob?.isCompleted == true && listOf(classifyJob, factsJob, presenceJob, moreLook).none { it?.isCompleted == false }

    /** Runs the main looper until the screen is quiet. */
    private fun ListActivity.settle() = idleUntil("the library screen quiet") { quiet() }

    private fun launch(): Pair<ListActivity, RecyclerView> {
        val activity = Robolectric.buildActivity(ListActivity::class.java).setup().get()
        activity.settle()
        val recycler = activity.findViewById<RecyclerView>(R.id.recycler)
        recycler.measure(0, 0)
        recycler.layout(0, 0, 1000, 2000)
        return activity to recycler
    }

    /** No work of this test's screens runs on into the next. */
    @After
    fun awaitLeftovers() = awaitLeftoverWork()

    @Test
    fun tapOpensTheBookWhereTheResumeSettingSays() {
        val (activity, recycler) = launch()
        recycler.findViewHolderForAdapterPosition(0)!!.itemView.performClick()
        activity.settle()
        val started = shadowOf(activity).nextStartedActivity
        assertEquals(ViewerActivity::class.java.name, started.component?.className)
        assertEquals(book.absolutePath, started.getStringExtra(ViewerActivity.EXTRA_PATH))
        assertEquals(-1, started.getIntExtra(ViewerActivity.EXTRA_PAGE, 0))
    }

    @Test
    fun selectedTheButtonContinuesAndTheMenuShowsTheFolder() {
        val (activity, recycler) = launch()
        recycler.findViewHolderForAdapterPosition(0)!!.itemView.performLongClick()
        activity.settle()
        activity.findViewById<View>(R.id.selection_more).performClick()
        activity.settle()
        val menu = activity.moreMenu!!
        assertTrue((0 until menu.childCount).any { menu.getChildAt(it).tag == MoreAction.SHOW_IN_FOLDER })
        // The floating button opens it where reading goes on.
        val fab = activity.findViewById<View>(R.id.fab)
        assertEquals(context.getString(R.string.fab_open), fab.contentDescription)
        fab.performClick()
        activity.settle()
        val started = shadowOf(activity).nextStartedActivity
        assertEquals(book.absolutePath, started.getStringExtra(ViewerActivity.EXTRA_PATH))
        assertEquals(-1, started.getIntExtra(ViewerActivity.EXTRA_PAGE, 0))
        assertFalse(activity.selection.active)
    }

    /** The file changed under its name and was read again, its old version's data kept: each version has its row. */
    @Test
    fun versionsOfABookAtOnePathAreSelectedOnTheirOwn() {
        val library = Library(context)
        val old = BookId(7)
        library.addHistory(HistoryItem(book.absolutePath, book.name, 2, 10, 2L, old))
        for (id in listOf(old, bookId(book))) {
            library.setFavorite(BookRef(id, book.absolutePath), true)
            library.addBookmark(Bookmark(book.absolutePath, book.name, 3, "", 5L, id))
        }
        for (tab in listOf(Prefs.TAB_HISTORY, Prefs.TAB_FAVORITES, Prefs.TAB_BOOKMARKS)) {
            Prefs(context).startupTab = tab
            val (activity, recycler) = launch()
            val rows = { (0 until recycler.adapter!!.itemCount).filter { (recycler.adapter as BookAdapter).entryAt(it) != null } }
            assertEquals(tab, 2, rows().size)
            recycler.findViewHolderForAdapterPosition(rows()[0])!!.itemView.performLongClick()
            activity.settle()
            recycler.layout(0, 0, 1000, 2000)
            assertEquals(tab, 1, activity.selection.size)
            val adapter = recycler.adapter as BookAdapter
            assertFalse(tab, adapter.entryAt(rows()[1])!! in activity.selection)
            assertEquals(tab, 2, rows().map { adapter.getItemId(it) }.toSet().size)
        }
    }

    /** Both versions' rows selected are one file: it is converted once. */
    @Test
    fun versionsOfABookSelectedTogetherAreConvertedOnce() {
        Library(context).addHistory(HistoryItem(book.absolutePath, book.name, 2, 10, 2L, BookId(7)))
        val (activity, recycler) = launch()
        recycler.findViewHolderForAdapterPosition(0)!!.itemView.performLongClick()
        activity.settle()
        activity.findViewById<MaterialToolbar>(R.id.selection_bar).menu.performIdentifierAction(R.id.menu_select_all, 0)
        activity.settle()
        assertEquals(2, activity.selection.size)
        activity.findViewById<View>(R.id.selection_more).performClick()
        activity.settle()
        fun row(tag: Any) = activity.moreMenu!!.let { menu -> (0 until menu.childCount).map { menu.getChildAt(it) }.first { it.tag == tag } }
        row(ListActivity.MORE_CONVERT_TAG).performClick()
        row(MoreAction.COMPACT).performClick()
        idleUntil("Compact asked") { ShadowDialog.getLatestDialog()?.isShowing == true }
        val dialog = ShadowDialog.getLatestDialog()
        assertEquals(context.getString(R.string.compact_title_one, book.name), dialog.findViewById<TextView>(androidx.appcompat.R.id.alertTitle)!!.text.toString())
        dialog.dismiss()
        activity.settle()
    }
}
