package minty.emanata.ui

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.view.View
import android.widget.SeekBar
import androidx.appcompat.app.AlertDialog
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.button.MaterialButtonToggleGroup
import minty.emanata.R
import minty.emanata.data.FolderLayout
import minty.emanata.data.HistoryItem
import minty.emanata.data.Library
import minty.emanata.data.Prefs
import minty.emanata.data.ReaderLayout
import minty.emanata.data.ResumeMode
import minty.emanata.data.TwoPage
import minty.emanata.reader.Adjustments
import minty.emanata.reader.Fixtures
import minty.emanata.reader.TestImages
import minty.emanata.testing.idleUntil
import minty.emanata.testing.ref
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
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

/** Two reader windows: what one changes for a book or its folder, the other goes by once it is turned to. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ViewerActivityOtherWindowTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var context: Application
    private lateinit var prefs: Prefs
    private lateinit var library: Library
    private lateinit var book: File
    private val open = ArrayList<ActivityController<ViewerActivity>>()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit().clear().commit()
        prefs = Prefs(context)
        prefs.resumeMode = ResumeMode.NO
        library = Library(context)
        book = Fixtures.zip(File(tmp.newFolder("shelf"), "Book 01.cbz"), *(0 until 6).map { Fixtures.entry("p%02d.png".format(it), byteArrayOf(0)) }.toTypedArray())
    }

    @After
    fun tearDown() = open.forEach { it.pause().stop().destroy() }

    private fun window(page: Int = 0): ActivityController<ViewerActivity> {
        val intent = Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, book.absolutePath).putExtra(ViewerActivity.EXTRA_PAGE, page)
        return Robolectric.buildActivity(ViewerActivity::class.java, intent).setup().also {
            open += it
            it.settle()
        }
    }

    private fun ActivityController<ViewerActivity>.settle() = idleUntil("the book open") { get().pageAdapter != null && get().openSettled() }

    private fun ActivityController<ViewerActivity>.turnTo() {
        windowFocusChanged(false).windowFocusChanged(true)
        settle()
    }

    @Test
    fun aPageHiddenInOneWindowLeavesTheOtherSoItsBookmarksLandOnThePageShown() {
        val first = window(page = 4)
        val second = window(page = 1)
        shadowOf(second.get()).clickMenuItem(R.id.menu_hide_page)
        second.settle()
        first.turnTo()
        assertEquals(5, first.get().pageAdapter!!.itemCount)
        assertEquals("the same page", 3, first.get().findViewById<SeekBar>(R.id.viewer_seek).progress)
        shadowOf(first.get()).clickMenuItem(R.id.menu_bookmark)
        assertEquals(listOf(3), library.bookmarksFor(ref(book).id).map { it.page })
    }

    /** Closes the window without turning to it first. */
    private fun ActivityController<ViewerActivity>.leave() {
        open -= this
        get().finish()
        pause().stop().destroy()
    }

    @Test
    fun aWindowClosedAfterAPageWasHiddenInAnotherKeepsItsPlaceCountedWithoutIt() {
        val first = window(page = 4)
        val second = window(page = 1)
        shadowOf(second.get()).clickMenuItem(R.id.menu_hide_page)
        second.settle()
        second.leave()
        first.leave()
        assertEquals(3 to 5, library.historyFor(ref(book).id)!!.let { it.page to it.total })
    }

    @Test
    fun aWindowClosedAfterItsBookWasPutInAnotherOrderLeavesThePlaceAlone() {
        val first = window(page = 4)
        val second = window(page = 1)
        library.setNameCharset(ref(book), "Shift_JIS")
        second.turnTo()
        second.leave()
        first.leave()
        assertEquals(1, library.historyFor(ref(book).id)!!.page)
    }

    @Test
    fun aLayoutOneWindowKeptForTheFolderIsNotLostToTheOther() {
        val first = window()
        val second = window()
        ReaderSheet(second.get()).tap(R.id.btn_scope_folder).tap(R.id.btn_fit_width).dialog.dismiss()
        first.turnTo()
        ReaderSheet(first.get()).tap(R.id.btn_dir_rtl)
        assertEquals(FolderLayout.Frozen(ReaderLayout(fit = "width", dir = "rtl"), dirChosen = true), library.folderLayout(book.parent!!))
    }

    @Test
    fun aBookOpenedAgainInPlaceCountsThePageOnScreenOnce() {
        val first = window(page = 4)
        library.setHiddenPages(ref(book), setOf(1), 6)
        first.turnTo()
        // Hidden here, page 5 gives way to page 6, seen for the first time.
        shadowOf(first.get()).clickMenuItem(R.id.menu_hide_page)
        first.settle()
        assertEquals("page 5", 1, library.stats().pages)
        library.setNameCharset(ref(book), "Shift_JIS")
        first.turnTo()
        first.leave()
        assertEquals("pages 5 and 6", 2, library.stats().pages)
    }

    /** Crops the page on screen and returns the picture the crop screen was given. */
    private fun ActivityController<ViewerActivity>.crop(): File {
        shadowOf(get()).clickMenuItem(R.id.menu_crop)
        var started: Intent? = null
        idleUntil("the crop screen") { shadowOf(get()).nextStartedActivity?.also { started = it } != null }
        return File(started!!.getStringExtra(CropActivity.EXTRA_PATH)!!)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun eachWindowCropsAPictureOfItsOwn() {
        book = Fixtures.zip(File(tmp.newFolder("drawn"), "Book 02.cbz"), Fixtures.entry("p1.png", TestImages.png(26, 40)))
        val first = window()
        val second = window()
        val one = first.crop()
        val two = second.crop()
        assertNotEquals(one, two)
        // Made again below its crop screen, the first still leaves the picture there.
        first.recreate()
        first.settle()
        assertTrue(one.isFile)
        second.leave()
        assertTrue(one.isFile)
        first.leave()
        assertFalse(one.exists())
        assertFalse(two.exists())
    }

    @Test
    fun aBookmarkFromAMenuLeftOpenLandsOnThePagePressed() {
        val first = window(page = 4)
        first.get().showPageActions(4)
        val menu = latestDialogOf(first.get())
        library.setHiddenPages(ref(book), setOf(1), 6)
        menu.findViewById<View>(R.id.page_action_bookmark)!!.performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(3), library.bookmarksFor(ref(book).id).map { it.page })
    }

    @Test
    fun aPageMenuClosesWithTheBookOpenedAgainUnderIt() {
        val first = window(page = 4)
        first.get().showPageActions(4)
        val menu = latestDialogOf(first.get())
        library.setHiddenPages(ref(book), setOf(1), 6)
        first.topActivityResumed(false).topActivityResumed(true)
        first.settle()
        assertFalse(menu.isShowing)
        assertEquals(5, first.get().pageAdapter!!.itemCount)
    }

    @Test
    fun unhidingAPageLeavesOneHiddenElsewhereMeanwhile() {
        library.setHiddenPages(ref(book), setOf(2), 6)
        val first = window()
        shadowOf(first.get()).clickMenuItem(R.id.menu_unhide_pages)
        shadowOf(Looper.getMainLooper()).idle()
        val unhide = latestDialogOf(first.get()) as AlertDialog
        val grid = unhide.findViewById<RecyclerView>(R.id.hidden_pages_grid)!!
        grid.measure(View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.AT_MOST))
        grid.layout(0, 0, 800, grid.measuredHeight)
        grid.findViewHolderForAdapterPosition(0)!!.itemView.performClick()
        library.setHiddenPages(ref(book), setOf(2, 4), 6)
        unhide.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        first.settle()
        assertEquals(setOf(4), library.hiddenPages(ref(book).id))
    }

    @Test
    fun resumingABookOpenedAgainUnderTheQuestionStaysOnItsPage() {
        prefs.resumeMode = ResumeMode.ASK
        library.addHistory(HistoryItem(book.path, book.name, 3, 6, 1, ref(book).id))
        val first = window(page = -1)
        val ask = latestDialogOf(first.get()) as AlertDialog
        library.setHiddenPages(ref(book), setOf(1), 6)
        first.topActivityResumed(false).topActivityResumed(true)
        first.settle()
        ask.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2, first.get().findViewById<SeekBar>(R.id.viewer_seek).progress)
    }

    @Test
    fun aLayoutKeptElsewhereIsNotLostToAChoiceInASheetLeftOpen() {
        val first = window()
        val sheet = ReaderSheet(first.get())
        library.setFolderLayout(book.parent!!, FolderLayout.Frozen(ReaderLayout(fit = "width")))
        sheet.tap(R.id.btn_dir_rtl)
        assertEquals(FolderLayout.Frozen(ReaderLayout(fit = "width", dir = "rtl"), dirChosen = true), library.folderLayout(book.parent!!))
    }

    @Test
    fun aSheetLeftOpenShowsWhatAnotherWindowKeptOnceTurnedTo() {
        val first = window()
        val sheet = ReaderSheet(first.get())
        library.setFolderLayout(book.parent!!, FolderLayout.Frozen(ReaderLayout(fit = "width")))
        // The sheet's own window takes the focus, not the reader's.
        first.topActivityResumed(false).topActivityResumed(true)
        first.settle()
        assertEquals(R.id.btn_fit_width, sheet.view<MaterialButtonToggleGroup>(R.id.sheet_fit).checkedButtonId)
    }

    @Test
    fun aBooksSpreadsAndColorsChangedInOneWindowShowInTheOther() {
        prefs.twoPage = TwoPage.ON
        prefs.coverAlone = false
        val first = window()
        assertEquals("pairs", 3, first.get().pageAdapter!!.itemCount)
        library.setFirstPageAlone(ref(book), true)
        library.setAdjustments(ref(book), Adjustments(brightness = 20))
        first.turnTo()
        assertEquals("the first page alone", 4, first.get().pageAdapter!!.itemCount)
        assertEquals(20, first.get().pageAdapter!!.adjustments.brightness)
    }

    @Test
    fun turnedToWithNothingChangedTheReaderStaysAsItIs() {
        library.setFolderLayout(book.parent!!, FolderLayout.Frozen(ReaderLayout(fit = "width", spacing = 7)))
        library.setHiddenPages(ref(book), setOf(2), 6)
        library.setFirstPageAlone(ref(book), true)
        library.setAdjustments(ref(book), Adjustments(contrast = 12))
        val first = window(page = 2)
        val adapter = first.get().pageAdapter
        first.turnTo()
        assertSame(adapter, first.get().pageAdapter)
    }
}
