package minty.emanata.ui

import minty.emanata.testing.idleUntil
import minty.emanata.testing.ref
import minty.emanata.testing.bookId
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import androidx.viewpager2.widget.ViewPager2
import minty.emanata.R
import minty.emanata.data.Bookmark
import minty.emanata.data.Library
import minty.emanata.data.Prefs
import minty.emanata.data.ResumeMode
import minty.emanata.data.SpreadDisplay
import minty.emanata.data.TwoPage
import minty.emanata.reader.Fixtures
import minty.emanata.reader.TestImages
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
import org.robolectric.shadows.ShadowToast
import java.io.File

/** "Hide this page": hidden pages leave the reader, and "Unhide pages…" shows them again. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ViewerActivityHiddenPagesTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var context: Application
    private lateinit var library: Library

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit().clear().commit()
        Prefs(context).resumeMode = ResumeMode.NO
        Prefs(context).twoPage = TwoPage.OFF
        library = Library(context)
    }

    private fun book(pages: Int): File =
        Fixtures.zip(File(tmp.newFolder("shelf"), "Book 01.cbz"), *(0 until pages).map { Fixtures.entry("p%02d.png".format(it), byteArrayOf(0)) }.toTypedArray())

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /** Waits for the book to open, or open again. */
    private fun ViewerActivity.settle(): ViewerActivity {
        val progress = findViewById<View>(R.id.viewer_progress)
        idleUntil("the book open") { progress.visibility != View.VISIBLE }
        return this
    }

    private fun intentOf(book: File, page: Int) = Intent(context, ViewerActivity::class.java)
        .putExtra(ViewerActivity.EXTRA_PATH, book.absolutePath)
        .putExtra(ViewerActivity.EXTRA_PAGE, page)

    private fun controllerOf(book: File, page: Int): ActivityController<ViewerActivity> =
        Robolectric.buildActivity(ViewerActivity::class.java, intentOf(book, page)).setup().also { it.get().settle() }

    private fun launch(book: File, page: Int): ViewerActivity = controllerOf(book, page).get()

    private fun ViewerActivity.pager() = findViewById<ViewPager2>(R.id.viewer_pager)

    private fun ViewerActivity.indicator() = findViewById<TextView>(R.id.viewer_page_text).text.toString()

    /** Opens Book info once the book's details are read. */
    private fun ViewerActivity.bookInfo(): AlertDialog {
        val before = latestDialogOrNullOf(this)
        shadowOf(this).clickMenuItem(R.id.menu_book_info)
        idleUntil("Book info shown") { latestDialogOrNullOf(this) !== before }
        return latestDialogOf(this) as AlertDialog
    }

    /** The text field in [v], or null. */
    private fun fieldIn(v: View): EditText? =
        v as? EditText ?: (v as? ViewGroup)?.let { group -> (0 until group.childCount).firstNotNullOfOrNull { fieldIn(group.getChildAt(it)) } }

    private fun AlertDialog.message() = findViewById<TextView>(android.R.id.message)!!.text.toString()

    /** The overflow's "Unhide pages…", as the menu shows it now. */
    private fun ViewerActivity.unhideItem(): MenuItem {
        invalidateOptionsMenu()
        idle()
        return findViewById<androidx.appcompat.widget.Toolbar>(R.id.viewer_toolbar).menu.findItem(R.id.menu_unhide_pages)
    }

    @Test
    fun aHiddenPageLeavesTheReaderAndComesBack() {
        val book = book(5)
        val id = bookId(book)
        library.addBookmark(Bookmark(book.absolutePath, book.name, 4, "", 1, id))
        val viewer = launch(book, 2)
        assertEquals(2, viewer.pager().currentItem)
        // Shown but disabled while nothing is hidden.
        assertTrue(viewer.unhideItem().isVisible)
        assertFalse(viewer.unhideItem().isEnabled)

        shadowOf(viewer).clickMenuItem(R.id.menu_hide_page)
        viewer.settle()
        // The toast names the overflow menu's entry that unhides, not Book info.
        assertTrue(ShadowToast.getTextOfLatestToast().contains("“${context.getString(R.string.menu_unhide_pages)}” in the ⋮ menu"))
        assertFalse(ShadowToast.getTextOfLatestToast().contains(context.getString(R.string.menu_book_info)))
        assertEquals(setOf(2), library.hiddenPages(id))
        assertEquals(4, viewer.pager().adapter!!.itemCount)
        // The next page shows where the hidden one was; the bookmark keeps its page.
        assertEquals(2, viewer.pager().currentItem)
        assertEquals(listOf(3), library.bookmarksFor(id).map { it.page })

        val info = viewer.bookInfo()
        assertTrue(info.message(), info.message().contains(context.resources.getQuantityString(R.plurals.info_pages_hidden, 1, 4, 1)))
        // Unhiding is the menu's own entry, no longer Book info's.
        assertEquals(View.GONE, info.getButton(AlertDialog.BUTTON_NEUTRAL).visibility)
        info.dismiss()
        assertTrue(viewer.unhideItem().isEnabled)
        shadowOf(viewer).clickMenuItem(R.id.menu_unhide_pages)
        idle()
        val unhide = latestDialogOf(viewer) as AlertDialog
        val grid = unhide.findViewById<RecyclerView>(R.id.hidden_pages_grid)!!
        grid.measure(View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.AT_MOST))
        grid.layout(0, 0, 800, grid.measuredHeight)
        idle()
        assertEquals(1, grid.adapter!!.itemCount)
        val cell = grid.findViewHolderForAdapterPosition(0)!!.itemView
        // Numbered as in the book.
        assertEquals("3", cell.findViewById<TextView>(R.id.thumb_label).text.toString())
        assertFalse(unhide.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled)
        assertEquals(View.GONE, cell.findViewById<View>(R.id.thumb_check).visibility)
        cell.performClick()
        idle()
        grid.layout(0, 0, 800, grid.measuredHeight)
        idle()
        val marked = grid.findViewHolderForAdapterPosition(0)!!.itemView
        assertEquals(View.VISIBLE, marked.findViewById<View>(R.id.thumb_check).visibility)
        assertTrue(unhide.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled)
        unhide.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        viewer.settle()
        assertTrue(library.hiddenPages(id).isEmpty())
        assertEquals(5, viewer.pager().adapter!!.itemCount)
        assertEquals(3, viewer.pager().currentItem)
        assertEquals(listOf(4), library.bookmarksFor(id).map { it.page })
    }

    @Test
    fun theMenuAsksWhichOfTwoPagesToHide() {
        Prefs(context).twoPage = TwoPage.ON
        val portrait = TestImages.png(26, 40)
        val book = Fixtures.zip(
            File(tmp.newFolder("pairs"), "Book 02.cbz"),
            *(1..8).map { Fixtures.entry("Page %02d.png".format(it), portrait) }.toTypedArray()
        )
        val viewer = launch(book, 1)
        // [1] [2|3] [4|5] [6|7] [8]: the second screen shows two pages.
        assertEquals(1, viewer.pager().currentItem)
        shadowOf(viewer).clickMenuItem(R.id.menu_hide_page)
        idle()
        val ask = latestDialogOf(viewer) as AlertDialog
        val list = ask.listView
        assertEquals(listOf("Page 2", "Page 3"), (0 until list.adapter.count).map { list.adapter.getItem(it).toString() })
        assertTrue(library.hiddenPages(bookId(book)).isEmpty())
        list.performItemClick(list.adapter.getView(1, null, list), 1, 1)
        viewer.settle()
        assertEquals(setOf(2), library.hiddenPages(bookId(book)))
    }

    @Test
    fun theLastPageShownStays() {
        val book = book(2)
        library.setHiddenPages(ref(book), setOf(0), 2)
        val viewer = launch(book, 0)
        assertEquals(1, viewer.pager().adapter!!.itemCount)
        shadowOf(viewer).clickMenuItem(R.id.menu_hide_page)
        idle()
        assertEquals(context.getString(R.string.hide_last_page), ShadowToast.getTextOfLatestToast())
        assertEquals(setOf(0), library.hiddenPages(bookId(book)))
    }

    @Test
    fun scannerTagPagesLeaveWhileTheSettingIsOn() {
        val book = Fixtures.zip(
            File(tmp.newFolder("tags"), "Book 03.cbz"),
            *((1..5).map { "Book 03-%03d.png".format(it) } + "zzzz.png").map { Fixtures.entry(it, byteArrayOf(0)) }.toTypedArray()
        )
        // Off by default: every page shows.
        assertFalse(Prefs(context).hideScannerTags)
        val viewer = launch(book, 4)
        assertEquals(6, viewer.pager().adapter!!.itemCount)

        Prefs(context).hideScannerTags = true
        idleUntil("the tag page gone") { viewer.pager().adapter?.itemCount == 5 }
        viewer.settle()
        // The page on screen stays; nothing hidden by hand, so nothing to unhide.
        assertEquals(4, viewer.pager().currentItem)
        assertFalse(viewer.unhideItem().isEnabled)
        assertTrue(library.hiddenPages(bookId(book)).isEmpty())

        Prefs(context).hideScannerTags = false
        idleUntil("the tag page back") { viewer.pager().adapter?.itemCount == 6 }
        viewer.settle()
        assertEquals(4, viewer.pager().currentItem)
    }

    @Test
    fun pagesHiddenOrShownAgainLeaveTheHalfReadOnScreen() {
        Prefs(context).spreads = SpreadDisplay.SPLIT
        val pages = (1..6).map { Fixtures.entry("Book 06-%03d.png".format(it), TestImages.png(if (it == 4) 52 else 26, 40)) }
        val book = Fixtures.zip(File(tmp.newFolder("halves"), "Book 06.cbz"), *pages.toTypedArray())
        library.setHiddenPages(ref(book), setOf(1), 6)
        val viewer = launch(book, 2)
        idleUntil("the wide page split") { viewer.pager().adapter?.itemCount == 6 }
        viewer.findViewById<View>(R.id.btn_next_page).performClick()
        idle()
        assertEquals(3, viewer.pager().currentItem)
        shadowOf(viewer).clickMenuItem(R.id.menu_unhide_pages)
        idle()
        (latestDialogOf(viewer) as AlertDialog).getButton(AlertDialog.BUTTON_NEUTRAL).performClick()
        idleUntil("every page back") { viewer.pager().adapter?.itemCount == 7 }
        assertEquals(4, viewer.pager().currentItem)
    }

    @Test
    fun ofTwoPagesOnTheScreenTheOneNotHiddenStays() {
        val viewer = launch(book(7), 4)
        // Read alone, page 5 then shares its screen: [1] [2 3] [4 5] [6 7].
        ReaderSheet(viewer).tap(R.id.btn_two_on).dialog.dismiss()
        assertEquals(2, viewer.pager().currentItem)
        shadowOf(viewer).clickMenuItem(R.id.menu_hide_page)
        idle()
        shadowOf((latestDialogOf(viewer) as AlertDialog).listView).performItemClick(1)
        idle()
        viewer.settle()
        assertEquals("4 / 6", viewer.indicator())
    }

    @Test
    fun aPageGoneToOnTheScreenShownThenHiddenLeavesTheOneBesideIt() {
        val viewer = launch(book(9), 3)
        // [1] [2 3] [4 5] [6 7] [8 9]
        ReaderSheet(viewer).tap(R.id.btn_two_on).dialog.dismiss()
        shadowOf(viewer).clickMenuItem(R.id.menu_jump)
        idle()
        val jump = latestDialogOf(viewer) as AlertDialog
        fieldIn(jump.window!!.decorView)!!.setText("5")
        jump.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        assertEquals("5 / 9", viewer.indicator())
        shadowOf(viewer).clickMenuItem(R.id.menu_hide_page)
        idle()
        shadowOf((latestDialogOf(viewer) as AlertDialog).listView).performItemClick(1)
        idle()
        viewer.settle()
        assertEquals("4 / 8", viewer.indicator())
    }

    @Test
    fun ofTwoPagesOnTheScreenTheOneNotHiddenElsewhereStays() {
        val book = book(7)
        val controller = controllerOf(book, 4)
        val viewer = controller.get()
        ReaderSheet(viewer).tap(R.id.btn_two_on).dialog.dismiss()
        assertEquals(2, viewer.pager().currentItem)
        controller.pause().stop()
        library.setHiddenPages(ref(book), setOf(4), 7)
        controller.restart().start().resume()
        idleUntil("the page left out") { viewer.indicator().endsWith("/ 6") }
        viewer.settle()
        assertEquals("4 / 6", viewer.indicator())
    }

    @Test
    fun ofTwoPagesOnTheScreenTheOneNotHiddenSinceShowsInARestoredReader() {
        val book = book(7)
        val controller = controllerOf(book, 4)
        ReaderSheet(controller.get()).tap(R.id.btn_two_on).dialog.dismiss()
        val state = Bundle()
        controller.pause().stop().saveInstanceState(state).destroy()
        library.setHiddenPages(ref(book), setOf(4), 7)
        val viewer = Robolectric.buildActivity(ViewerActivity::class.java, intentOf(book, 4)).setup(state).get().settle()
        assertEquals("4 / 6", viewer.indicator())
    }

    @Test
    fun aWidePageShownForOneHiddenElsewhereStartsAtItsFirstHalf() {
        Prefs(context).spreads = SpreadDisplay.SPLIT
        val pages = (1..7).map { Fixtures.entry("Book 07-%03d.png".format(it), TestImages.png(if (it in 3..4) 52 else 26, 40)) }
        val book = Fixtures.zip(File(tmp.newFolder("wide"), "Book 07.cbz"), *pages.toTypedArray())
        val controller = controllerOf(book, 2)
        val viewer = controller.get()
        idleUntil("the wide pages split") { viewer.pager().adapter?.itemCount == 9 }
        viewer.findViewById<View>(R.id.btn_next_page).performClick()
        idle()
        assertEquals("4 / 9", viewer.indicator())
        controller.pause().stop()
        library.setHiddenPages(ref(book), setOf(2), 7)
        controller.restart().start().resume()
        idleUntil("the page left out") { viewer.indicator().endsWith("/ 7") }
        viewer.settle()
        assertEquals("3 / 7", viewer.indicator())
    }

    @Test
    fun hiddenPagesStayOutOfHistoryCounts() {
        val book = book(6)
        library.setHiddenPages(ref(book), setOf(1, 5), 6)
        val intent = Intent(context, ViewerActivity::class.java)
            .putExtra(ViewerActivity.EXTRA_PATH, book.absolutePath)
            .putExtra(ViewerActivity.EXTRA_PAGE, 3)
        val controller = Robolectric.buildActivity(ViewerActivity::class.java, intent).setup()
        controller.get().settle()
        controller.pause().stop()
        val item = library.historyFor(bookId(book))!!
        assertEquals(4, item.total)
        assertEquals(3, item.page)
    }

    @Test
    fun aBookmarkOnAHiddenScannerTagPageGoesToTheLastPageNotTheNextBook() {
        val dir = tmp.newFolder("marked")
        val names = (1..5).map { "Book 04-%03d.png".format(it) } + "zzzz.png"
        val book = Fixtures.zip(File(dir, "Book 04.cbz"), *names.map { Fixtures.entry(it, byteArrayOf(0)) }.toTypedArray())
        Fixtures.zip(File(dir, "Book 05.cbz"), Fixtures.entry("p01.png", byteArrayOf(0)), Fixtures.entry("p02.png", byteArrayOf(1)))
        library.addBookmark(Bookmark(book.absolutePath, book.name, 5, "", 1, bookId(book)))
        Prefs(context).autoNext = true
        Prefs(context).hideScannerTags = true
        val viewer = launch(book, 1)
        assertEquals(5, viewer.pager().adapter!!.itemCount)
        shadowOf(viewer).clickMenuItem(R.id.menu_bookmark_list)
        idle()
        val list = (latestDialogOf(viewer) as AlertDialog).listView
        assertEquals("5 / 5", list.adapter.getItem(0).toString())
        list.performItemClick(null, 0, 0)
        idle()
        assertNull(shadowOf(viewer).nextStartedActivity)
        assertEquals(4, viewer.pager().currentItem)
    }
}
