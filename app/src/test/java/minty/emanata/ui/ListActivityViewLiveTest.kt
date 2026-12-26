package minty.emanata.ui

import android.Manifest
import android.app.Application
import android.os.Environment
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.google.android.material.slider.Slider
import com.google.android.material.tabs.TabLayout
import minty.emanata.R
import minty.emanata.testing.idleUntil
import minty.emanata.testing.muteSettingsFeed
import minty.emanata.testing.withIoBusy
import minty.emanata.data.BookId
import minty.emanata.data.Bookmark
import minty.emanata.data.CoverShape
import minty.emanata.data.DetailDisplay
import minty.emanata.data.HistoryItem
import minty.emanata.data.Library
import minty.emanata.data.LibraryFilter
import minty.emanata.data.ListDensity
import minty.emanata.data.Prefs
import minty.emanata.data.SortKey
import minty.emanata.data.SortLevel
import minty.emanata.data.TabSort
import minty.emanata.data.TitleDisplay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowLog
import java.io.File
import java.time.Duration
import kotlin.math.abs

/**
 * Every view setting shows on screen at once, in the tab it belongs to, as laid out
 * rows: the grid/list button and the ⋮ view items, the row look from Settings, order
 * and sections. No tab switch in between; the place in the list is kept.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "w800dp-h1280dp")
class ListActivityViewLiveTest {

    private lateinit var context: Application
    private lateinit var prefs: Prefs
    private lateinit var dir: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        shadowOf(context).grantPermissions(Manifest.permission.READ_EXTERNAL_STORAGE)
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        for (name in listOf("ui", "library", "favorite_kinds")) context.getSharedPreferences(name, 0).edit().clear().commit()
        prefs = Prefs(context)
        dir = File(Environment.getExternalStorageDirectory(), "shelf").apply { mkdirs() }
        (1..40).forEach { File(dir, "Book %02d.cbz".format(it)).createNewFile() }
        prefs.lastPath = dir.absolutePath
    }

    /** Runs what is due on the main thread, frames included. */
    private fun settle() = repeat(3) {
        shadowOf(Looper.getMainLooper()).idle()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20))
    }

    /** Runs the main thread, frames included, until [done], while listing goes on in the background. */
    private fun settleUntil(what: String, done: () -> Boolean) = idleUntil(what, step = { settle() }, done = done)

    /** Waits until [list] has [count] items or more. */
    private fun awaitRows(list: ListActivity, count: Int) =
        settleUntil("$count items") { (list.recycler().adapter?.itemCount ?: 0) >= count }

    private fun launch(tab: Int = 0): ListActivity {
        // Touched, as on a phone or tablet: no row takes focus and scrolls itself into view.
        InstrumentationRegistry.getInstrumentation().setInTouchMode(true)
        val activity = Robolectric.buildActivity(ListActivity::class.java).setup().get()
        activity.awaitListing()
        if (tab != 0) {
            activity.findViewById<TabLayout>(R.id.tabs).getTabAt(tab)!!.select()
            activity.awaitListing()
        }
        return activity
    }

    /** Waits until the tab is listed. */
    private fun ListActivity.awaitListing() = settleUntil("the listing") { listJob?.isCompleted == true }

    private fun ListActivity.recycler(): RecyclerView = findViewById(R.id.recycler)

    /** The book rows laid out on screen, headers and sections left out. */
    private fun ListActivity.rows(): List<View> {
        val r = recycler()
        return (0 until r.childCount).map { r.getChildAt(it) }.filter { it.findViewById<View>(R.id.title) is TitleView }
    }

    /** True when the screen shows grid cells: several rows side by side. */
    private fun ListActivity.showsGrid(): Boolean {
        val rows = rows()
        assertTrue("nothing laid out", rows.isNotEmpty())
        return rows.all { it.width < recycler().width / 2 }
    }

    private fun ListActivity.titles(): List<String> = rows().map { it.findViewById<TitleView>(R.id.title).text.toString() }

    private fun ListActivity.menuItem(id: Int) = findViewById<MaterialToolbar>(R.id.toolbar).menu.findItem(id)

    private fun ListActivity.tapFab() {
        findViewById<FloatingActionButton>(R.id.fab).performClick()
        settle()
    }

    private fun addToEveryList() {
        val library = Library(context)
        library.toggleFavoriteFolder(dir.absolutePath)
        for (i in 1..3) {
            val book = File(dir, "Book %02d.cbz".format(i))
            library.addHistory(HistoryItem(book.absolutePath, book.name, 1, 10, i.toLong(), BookId(0x1000L + i)))
            library.addBookmark(Bookmark(book.absolutePath, book.name, 1, "", i.toLong(), BookId(0x1000L + i)))
        }
    }

    // ------------------------------------------------------------------ grid or list

    /** No work of this test's screens runs on into the next. */
    @After
    fun awaitLeftovers() = awaitLeftoverWork()

    @Test
    fun theButtonSwitchesGridAndListOnScreenInEveryTab() {
        addToEveryList()
        for (tab in 0..3) {
            val list = launch(tab)
            val before = list.showsGrid()
            list.tapFab()
            assertEquals("tab $tab", !before, list.showsGrid())
            assertEquals("tab $tab", !before, list.menuItem(R.id.menu_grid_columns).isVisible)
            list.tapFab()
            assertEquals("tab $tab", before, list.showsGrid())
        }
    }

    @Test
    fun theMenuItemSwitchesGridAndListOnScreen() {
        val list = launch()
        assertTrue(list.showsGrid())
        list.onOptionsItemSelected(list.menuItem(R.id.menu_grid))
        settle()
        assertFalse(list.showsGrid())
        assertTrue(list.menuItem(R.id.menu_density).isVisible)
        assertFalse(list.menuItem(R.id.menu_grid_columns).isVisible)
    }

    @Test
    fun theButtonAppliesBeforeAnyFrame() {
        val list = launch()
        list.findViewById<FloatingActionButton>(R.id.fab).performClick()
        // Set up at once, not on a later turn of the settings feed.
        assertFalse((list.recycler().adapter as BookAdapter).grid)
        assertFalse(list.recycler().layoutManager is GridLayoutManager)
    }

    /** The row shown first: its first item, where it starts below the list's top and its height, margins included. */
    private fun ListActivity.firstRow(): Triple<Int, Int, Int> {
        val r = recycler()
        val lm = r.layoutManager as LinearLayoutManager
        val first = lm.findFirstVisibleItemPosition()
        val v = lm.findViewByPosition(first)!!
        return Triple(first, outerTop(v) - r.paddingTop, outerHeight(v))
    }

    /** Scrolls a grid of four columns so most of its second row is above the top. */
    private fun ListActivity.scrollMostOfARowOff(): Triple<Int, Int, Int> {
        prefs.setGridColumns(Prefs.TAB_BROWSE, 4)
        settle()
        val r = recycler()
        (r.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(5, 0)
        settle()
        r.scrollBy(0, firstRow().third * 4 / 5)
        settle()
        return firstRow()
    }

    @Test
    fun switchingKeepsTheShareOfTheFirstRowAboveTheTop() {
        val list = launch()
        // A cell is far taller than a list row.
        val (first, top, height) = list.scrollMostOfARowOff()
        assertTrue(first > 0)
        assertTrue(-top > height / 2)
        list.tapFab()
        val (listed, listTop, rowHeight) = list.firstRow()
        assertEquals(first, listed)
        assertTrue("$rowHeight vs $height", rowHeight < height)
        // Some of the row still shows, as much of it above the top as before.
        assertTrue(listTop > -rowHeight)
        assertEquals(top.toFloat() / height, listTop.toFloat() / rowHeight, 1.5f / rowHeight)
        list.tapFab()
        assertEquals(Triple(first, top, height), list.firstRow())
    }

    @Test
    fun aGridRowAtTheTopStaysThereWhileCoversComeIn() {
        prefs.setGridColumns(Prefs.TAB_BROWSE, 4)
        val list = launch()
        val r = list.recycler()
        (r.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(12, 0)
        settle()
        val before = list.firstRow()
        assertTrue("$before", before.first > 4)
        assertEquals(0, before.second)
        repeat(10) {
            r.requestLayout()
            settle()
        }
        assertEquals(before, list.firstRow())
    }

    /** A folder slow to list: the screen made anew is laid out, empty, before its rows come. */
    @Test
    fun aScreenMadeAnewBeforeItsRowsComeShowsThePlaceItWasAt() {
        for (grid in listOf(true, false)) {
            prefs.setGrid(Prefs.TAB_BROWSE, grid)
            prefs.setGridColumns(Prefs.TAB_BROWSE, 4)
            InstrumentationRegistry.getInstrumentation().setInTouchMode(true)
            val screen = Robolectric.buildActivity(ListActivity::class.java).setup()
            screen.get().awaitListing()
            (screen.get().recycler().layoutManager as LinearLayoutManager).scrollToPositionWithOffset(12, 0)
            settle()
            val before = screen.get().firstRow()
            assertTrue("$before", before.first > 4)
            withIoBusy {
                screen.recreate()
                settle()
                assertEquals("laid out without rows", 0, screen.get().recycler().adapter?.itemCount)
            }
            screen.get().awaitListing()
            settle()
            assertEquals("grid $grid", before, screen.get().firstRow())
            screen.pause().stop().destroy()
        }
    }

    /** Opens the library, its lists as grids or not, at a folder of 40 folders; "Series 30" holds 40 books. */
    private fun launchAtSeries(grid: Boolean): ActivityController<ListActivity> {
        InstrumentationRegistry.getInstrumentation().setInTouchMode(true)
        for (tab in Prefs.TABS) {
            prefs.setGrid(tab, grid)
            prefs.setGridColumns(tab, 4)
        }
        val top = File(dir, "Series")
        (1..40).forEach { File(top, "Series %02d".format(it)).mkdirs() }
        (1..40).forEach { File(top, "Series 30/Issue %02d.cbz".format(it)).createNewFile() }
        prefs.lastPath = top.absolutePath
        return Robolectric.buildActivity(ListActivity::class.java).setup().also { it.get().awaitListing() }
    }

    private fun ListActivity.scrollTo(position: Int, offset: Int = -20): Triple<Int, Int, Int> {
        (recycler().layoutManager as LinearLayoutManager).scrollToPositionWithOffset(position, offset)
        settle()
        return firstRow().also { assertTrue("$it", it.first > 4) }
    }

    private fun ListActivity.tap(name: String) {
        val adapter = recycler().adapter as BookAdapter
        val row = (0 until adapter.itemCount).first { adapter.entryAt(it)?.name == name }
        recycler().findViewHolderForAdapterPosition(row)!!.itemView.performClick()
    }

    private fun ListActivity.awaitShown() {
        awaitListing()
        settle()
    }

    private fun ListActivity.select(tab: Int) {
        findViewById<TabLayout>(R.id.tabs).getTabAt(tab)!!.select()
        awaitShown()
    }

    private fun ListActivity.back() {
        @Suppress("DEPRECATION")
        onBackPressed()
        awaitShown()
    }

    private fun atTop(what: String, list: ListActivity) = assertEquals(what, 0 to 0, list.firstRow().let { it.first to it.second })

    @Test
    fun aFolderOpensAtItsTopAndTheOneAboveWhereItWasLeft() {
        for (grid in listOf(true, false)) {
            val screen = launchAtSeries(grid)
            val list = screen.get()
            val before = list.scrollTo(28)
            list.tap("Series 30")
            list.awaitShown()
            assertEquals(40, list.recycler().adapter?.itemCount)
            atTop("grid $grid", list)
            // Listed again, it stays where it is.
            val inside = list.scrollTo(12)
            list.onOptionsItemSelected(list.menuItem(R.id.menu_refresh))
            list.awaitShown()
            assertEquals("grid $grid", inside, list.firstRow())
            list.back()
            assertEquals("grid $grid", before, list.firstRow())
            list.tap("Series 30")
            list.awaitShown()
            atTop("grid $grid, opened again", list)
            if (!grid) {
                // The folder left follows its item.
                File(dir, "Series/Series 00").mkdirs()
                list.back()
                assertEquals(before.copy(first = before.first + 1), list.firstRow())
            }
            screen.pause().stop().destroy()
        }
    }

    /** The user reads book [i] of forty at the time [at]. */
    private fun read(i: Int, at: Long) {
        val book = File(dir, "Book %02d.cbz".format(i))
        Library(context).addHistory(HistoryItem(book.absolutePath, book.name, 1, 10, at, BookId(0x2000L + i)))
    }

    private fun ListActivity.firstEntry() = (recycler().adapter as BookAdapter).entryAt(firstRow().first)!!

    @Test
    fun eachTabOpensAtItsTopFirstAndThenWhereItWasLeft() {
        for (i in 1..40) read(i, i.toLong())
        for (grid in listOf(true, false)) for (historyGrid in listOf(true, false)) {
            val screen = launchAtSeries(grid)
            prefs.setGrid(Prefs.TAB_HISTORY, historyGrid)
            val list = screen.get()
            var left: Triple<Int, Int, Int>? = null
            for (position in listOf(6, 16)) {
                val before = list.scrollTo(position)
                list.select(2)
                if (left == null) atTop("grid $grid to $historyGrid", list) else assertEquals("grid $grid to $historyGrid", left, list.firstRow())
                left = list.scrollTo(position + 6)
                // Left before it showed: its place stays.
                withIoBusy {
                    list.findViewById<TabLayout>(R.id.tabs).run {
                        getTabAt(3)!!.select()
                        getTabAt(2)!!.select()
                    }
                }
                list.awaitShown()
                assertEquals("grid $historyGrid", left, list.firstRow())
                list.select(0)
                assertEquals("grid $historyGrid to $grid", before, list.firstRow())
            }
            // A screen turned keeps those of all tabs.
            screen.recreate()
            screen.get().awaitShown()
            screen.get().select(2)
            assertEquals("grid $historyGrid", left, screen.get().firstRow())
            // Left at its top, it opens there, whatever came.
            screen.get().recycler().scrollBy(0, -100_000)
            settle()
            screen.get().select(0)
            read(5, 100)
            screen.get().select(2)
            atTop("grid $historyGrid", screen.get())
            read(5, 5)
            screen.pause().stop().destroy()
        }
    }

    /** Back from a book, now the first of History, or with another list to show; the screen made anew meanwhile or not. */
    @Test
    fun aListThatChangedKeepsItsFirstRow() {
        InstrumentationRegistry.getInstrumentation().setInTouchMode(true)
        val library = Library(context)
        for (grid in listOf(true, false)) for (anew in listOf(false, true)) {
            val case = "grid $grid, made anew $anew"
            for (tab in Prefs.TABS) {
                prefs.setGrid(tab, grid)
                prefs.setGridColumns(tab, 4)
            }
            library.clearHistory()
            for (i in 1..40) read(i, i.toLong())
            for (i in 1..40) library.addBookmark(Bookmark("$dir/One.cbz", "One.cbz", i, "", i.toLong(), BookId(0x3000L)))
            val screen = Robolectric.buildActivity(ListActivity::class.java).setup()
            screen.get().awaitListing()
            fun reopen(change: () -> Unit) {
                if (!anew) screen.pause()
                change()
                if (anew) screen.recreate() else screen.resume()
                screen.get().awaitShown()
            }
            screen.get().select(2)
            val before = screen.get().scrollTo(12)
            val first = screen.get().firstEntry()
            // Four read below it: a row of the grid.
            reopen { for (n in 1..4) read(n, 100L + n) }
            assertEquals(case, first.name to before.copy(first = 16), screen.get().run { firstEntry().name to firstRow() })
            // It alone is read: the rows after it stay.
            fun next() = (screen.get().recycler().adapter as BookAdapter).entryAt(17)!!.name
            val next = next()
            reopen { read(first.name.filter(Char::isDigit).toInt(), 200) }
            assertEquals(case, next to before.copy(first = 16), next() to screen.get().firstRow())
            // Of one book's bookmarks, the one shown first.
            screen.get().select(3)
            screen.get().scrollTo(12)
            val page = screen.get().firstEntry().bookmarkPage
            screen.get().select(2)
            for (n in 1..4) library.addBookmark(Bookmark("$dir/One.cbz", "One.cbz", 50 + n, "", 100L + n, BookId(0x3000L)))
            screen.get().select(3)
            assertEquals(case, page, screen.get().firstEntry().bookmarkPage)
            library.clearBookmarks()
            screen.pause().stop().destroy()
        }
    }

    /** The Recent row or a section's header partly scrolled off, the same rows shown again. */
    @Test
    fun aHeaderPartlyScrolledOffStaysAsTheRowsAreShownAgain() {
        read(1, 1)
        val library = Library(context)
        for (i in 1..12) library.toggleFavoriteFolder(File(dir, "Series/Series %02d".format(i)).path)
        for (i in 1..40) library.toggleFavoriteFolder(File(dir, "Book %02d.cbz".format(i)).path)
        for (grid in listOf(true, false)) {
            val screen = launchAtSeries(grid)
            fun quiet() = settleUntil("the screen quiet") {
                screen.get().run { listJob?.isCompleted == true && listOf(classifyJob, factsJob, presenceJob, moreLook).none { it?.isCompleted == false } }
            }
            for (tab in listOf(0, 1)) {
                screen.get().select(tab)
                quiet()
                val adapter = screen.get().recycler().adapter as BookAdapter
                val headers = (0 until adapter.itemCount).filter(adapter::isFullWidth)
                val header = if (tab == 0) headers.single() else headers.first { it > 0 }
                (screen.get().recycler().layoutManager as LinearLayoutManager).scrollToPositionWithOffset(header, -10)
                settle()
                fun shown() = quiet().let { screen.get().firstRow().run { first to second } }
                val case = "grid $grid, tab $tab"
                assertEquals(case, header to -10, shown())
                screen.pause().resume()
                assertEquals("$case, back from a book", header to -10, shown())
                screen.get().select(2)
                screen.get().select(tab)
                assertEquals("$case, back from another tab", header to -10, shown())
                screen.recreate()
                assertEquals("$case, turned", header to -10, shown())
            }
            screen.pause().stop().destroy()
        }
    }

    /** A tab's view changes on screen, in Settings while another tab shows, or as the screen is made anew: a tall row mostly scrolled off stays the first one. */
    @Test
    fun aRowMostlyScrolledOffStaysFirstAsRowsGetAnotherHeight() {
        for (i in 1..40) read(i, i.toLong())
        val changes = listOf("a list" to { prefs.setGrid(Prefs.TAB_HISTORY, false) }, "six columns" to { prefs.setGridColumns(Prefs.TAB_HISTORY, 6) })
        val wrong = ArrayList<String>()
        for ((what, change) in changes) for (from in listOf("on screen", "another tab", "made anew")) {
            // A grid made anew shows its first row whole ([SteadyGridLayoutManager]).
            if (from == "made anew" && what != "a list") continue
            val screen = launchAtSeries(true)
            prefs.setGridColumns(Prefs.TAB_HISTORY, 2)
            screen.get().select(2)
            screen.get().scrollTo(12, 0)
            screen.get().recycler().scrollBy(0, screen.get().firstRow().third * 4 / 5)
            settle()
            val (first, top, height) = screen.get().firstRow()
            assertEquals(12, first)
            when (from) {
                "on screen" -> change()
                "another tab" -> {
                    screen.get().select(0)
                    change()
                    screen.get().select(2)
                }
                else -> {
                    screen.pause().stop()
                    change()
                    screen.recreate()
                }
            }
            screen.get().awaitShown()
            val now = screen.get().firstRow()
            if (now.first != 12 || abs(now.second.toFloat() / now.third - top.toFloat() / height) > 1.5f / now.third) wrong += "$what, $from: $now of ${Triple(first, top, height)}"
            screen.pause().stop().destroy()
        }
        assertEquals(emptyList<String>(), wrong)
    }

    /** Browse was left partly into a row, and its rows have another height as a book of its folder is shown there. */
    @Test
    fun aBookShownInItsFolderIsWholeThoughRowsGotAnotherHeight() {
        for (i in 1..40) read(i, i.toLong())
        prefs.setGrid(Prefs.TAB_HISTORY, false)
        val wrong = ArrayList<String>()
        for (columns in listOf(3, 6)) for (item in 12..15) {
            prefs.setGridColumns(Prefs.TAB_BROWSE, 4)
            val list = launch()
            list.scrollTo(12, 0)
            list.recycler().scrollBy(0, list.firstRow().third * 4 / 5)
            settle()
            assertEquals(12, list.firstRow().first)
            list.select(2)
            prefs.setGridColumns(Prefs.TAB_BROWSE, columns)
            val name = "Book %02d.cbz".format(item + 1)
            val history = list.recycler().adapter as BookAdapter
            val row = (0 until history.itemCount).first { history.entryAt(it)?.name == name }
            (list.recycler().layoutManager as LinearLayoutManager).scrollToPositionWithOffset(row, 0)
            settle()
            list.recycler().findViewHolderForAdapterPosition(row)!!.itemView.performLongClick()
            settle()
            list.findViewById<View>(R.id.selection_more).performClick()
            settle()
            tapText(list.moreMenu!!, context.getString(R.string.menu_open_location))
            list.awaitShown()
            assertEquals(columns, (list.recycler().layoutManager as GridLayoutManager).spanCount)
            val r = list.recycler()
            val shown = r.findViewHolderForAdapterPosition((r.adapter as BookAdapter).positionOf(File(dir, name).absolutePath))?.itemView
            if (shown == null || shown.top < 0 || shown.bottom > r.height) wrong += "$name in $columns columns: ${shown?.top} to ${shown?.bottom} of ${r.height}"
        }
        assertEquals(emptyList<String>(), wrong)
    }

    @Test
    fun aListSortedFilteredOrSearchedStartsAtItsTop() {
        for (grid in listOf(true, false)) {
            val screen = launchAtSeries(grid)
            val list = screen.get()
            list.scrollTo(20)
            prefs.setSort(Prefs.TAB_BROWSE, TabSort(SortLevel(SortKey.NAME, flipped = true)))
            settle()
            atTop("grid $grid, sorted", list)
            list.scrollTo(20)
            prefs.setFilter(Prefs.TAB_BROWSE, LibraryFilter(hideDropped = true))
            settle()
            atTop("grid $grid, filtered", list)
            prefs.setFilter(Prefs.TAB_BROWSE, LibraryFilter.NONE)
            list.scrollTo(20)
            list.menuItem(R.id.menu_search).expandActionView()
            list.searchView!!.setQuery("Series", false)
            settle()
            atTop("grid $grid, searched", list)
            // Listed again while it is searched, it stays.
            val found = list.scrollTo(12)
            screen.pause().resume()
            list.awaitShown()
            assertEquals("grid $grid", found, list.firstRow())
            prefs.setSort(Prefs.TAB_BROWSE, TabSort(SortLevel(SortKey.NAME)))
            screen.pause().stop().destroy()
        }
    }

    /** A folder slow to list, tapped just before the screen is turned: the place given back is of the folder left. */
    @Test
    fun aFolderStillBeingListedAsTheScreenIsMadeAnewOpensAtItsTop() {
        for (grid in listOf(true, false)) {
            val screen = launchAtSeries(grid)
            val before = screen.get().scrollTo(28)
            withIoBusy {
                screen.get().tap("Series 30")
                screen.recreate()
                settle()
            }
            screen.get().awaitShown()
            assertEquals(40, screen.get().recycler().adapter?.itemCount)
            atTop("grid $grid", screen.get())
            screen.get().back()
            assertEquals("grid $grid", before, screen.get().firstRow())
            screen.pause().stop().destroy()
        }
    }

    @Test
    fun aRoundTripThroughTheGridComesBackToTheSameRow() {
        prefs.setGrid(Prefs.TAB_BROWSE, false)
        prefs.setGridColumns(Prefs.TAB_BROWSE, 4)
        val list = launch()
        val r = list.recycler()
        val lm = r.layoutManager as LinearLayoutManager
        // A row that is not first in its grid row.
        lm.scrollToPositionWithOffset(7, -30)
        settle()
        list.tapFab()
        assertTrue(r.layoutManager is GridLayoutManager)
        list.tapFab()
        val back = r.layoutManager as LinearLayoutManager
        assertEquals(7, back.findFirstVisibleItemPosition())
        assertEquals(-30, outerTop(back.findViewByPosition(7)!!) - r.paddingTop)
    }

    /** The grid switched back to has other columns, so rows of another height, than the one left. */
    @Test
    fun columnsChangedWhileAListKeepTheFirstRowInTheGrid() {
        for (columns in listOf(4, 6)) {
            prefs.setGridColumns(Prefs.TAB_BROWSE, 2)
            val list = launch()
            list.scrollTo(12, 0)
            list.recycler().scrollBy(0, list.firstRow().third * 4 / 5)
            settle()
            assertEquals(12, list.firstRow().first)
            list.tapFab()
            assertEquals(12, list.firstRow().first)
            prefs.setGridColumns(Prefs.TAB_BROWSE, columns)
            settle()
            list.tapFab()
            assertEquals(columns, (list.recycler().layoutManager as GridLayoutManager).spanCount)
            assertEquals("$columns columns", 12, list.firstRow().first)
        }
    }

    @Test
    fun scrollingForgetsThePlaceToSwitchBackTo() {
        prefs.setGrid(Prefs.TAB_HISTORY, false)
        prefs.setGridColumns(Prefs.TAB_HISTORY, 4)
        val library = Library(context)
        for (i in 1..40) {
            val book = File(dir, "Book %02d.cbz".format(i))
            library.addHistory(HistoryItem(book.absolutePath, book.name, 1, 10, i.toLong(), BookId(0x2000L + i)))
        }
        val list = launch(tab = 2)
        val r = list.recycler()
        awaitRows(list, 40)
        // Past the first grid row, so the grid is not at its top.
        (r.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(9, 0)
        settle()
        list.tapFab()
        r.scrollBy(0, -100_000)
        settle()
        list.tapFab()
        assertEquals(Triple(0, 0, list.firstRow().third), list.firstRow())
    }

    @Test
    fun reorderingForgetsThePlaceToSwitchBackTo() {
        prefs.setGrid(Prefs.TAB_BROWSE, false)
        prefs.setGridColumns(Prefs.TAB_BROWSE, 4)
        val list = launch()
        val r = list.recycler()
        (r.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(7, 0)
        settle()
        list.tapFab()
        prefs.setSort(Prefs.TAB_BROWSE, TabSort(SortLevel(SortKey.NAME, flipped = true)))
        settle()
        val gridFirst = list.firstRow().first
        assertNotEquals(7, gridFirst)
        list.tapFab()
        assertEquals(gridFirst, list.firstRow().first)
    }

    /** Where [v]'s row starts, its margin included. */
    private fun outerTop(v: View): Int = v.top - (v.layoutParams as ViewGroup.MarginLayoutParams).topMargin

    // ------------------------------------------------------------------ grid columns

    @Test
    fun gridColumnsApplyOnScreen() {
        prefs.setGridColumns(Prefs.TAB_BROWSE, 3)
        val list = launch()
        val inner = list.recycler().let { it.width - it.paddingLeft - it.paddingRight }
        val before = outerHeight(list.rows().first())
        list.onOptionsItemSelected(list.menuItem(R.id.menu_grid_columns))
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        dialog.findViewById<SegmentGroup>(R.id.grid_columns)!!.getChildAt(5).performClick()
        settle()
        val cells = list.rows()
        assertEquals(5, (list.recycler().layoutManager as GridLayoutManager).spanCount)
        assertTrue(cells.map { outerWidth(it) }.toString(), cells.all { abs(outerWidth(it) - inner / 5) <= 2 })
        // Narrower covers, lower cells.
        assertTrue(cells.map { outerHeight(it) }.toString() + " vs $before", cells.all { outerHeight(it) < before })
    }

    private fun outerWidth(v: View): Int = (v.layoutParams as ViewGroup.MarginLayoutParams).let { v.width + it.leftMargin + it.rightMargin }

    private fun outerHeight(v: View): Int = (v.layoutParams as ViewGroup.MarginLayoutParams).let { v.height + it.topMargin + it.bottomMargin }

    // ------------------------------------------------------------------ list density

    @Test
    fun densityAppliesOnScreen() {
        prefs.setGrid(Prefs.TAB_HISTORY, false)
        addToEveryList()
        val list = launch(tab = 2)
        val heightBefore = list.rows().first().findViewById<View>(R.id.box).height
        list.onOptionsItemSelected(list.menuItem(R.id.menu_density))
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        dialog.findViewById<Slider>(R.id.density_slider)!!.value = ListDensity.HUGE.step.toFloat()
        settle()
        val box = list.rows().first().findViewById<View>(R.id.box)
        assertNotEquals(heightBefore, box.height)
        assertTrue(box.height > heightBefore)
    }

    // ------------------------------------------------------------------ detail display

    @Test
    fun detailDisplayAppliesOnScreen() {
        prefs.setGrid(Prefs.TAB_BROWSE, false)
        val list = launch()
        assertEquals(View.VISIBLE, list.rows().first().findViewById<TextView>(R.id.subtitle).visibility)
        list.onOptionsItemSelected(list.menuItem(R.id.menu_detail))
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        dialog.listView.performItemClick(null, DetailDisplay.HIDDEN.ordinal, 0)
        settle()
        assertTrue(list.rows().all { it.findViewById<TextView>(R.id.subtitle).visibility == View.GONE })
    }

    // ------------------------------------------------------------------ row look from Settings

    @Test
    fun coverShapeTitlesAndSpacingApplyOnScreen() {
        prefs.setGridColumns(Prefs.TAB_BROWSE, 4)
        val list = launch()
        fun ratio() = list.rows().first().findViewById<View>(R.id.box).let { it.width.toFloat() / it.height }
        assertTrue(abs(ratio() - 2f / 3f) < 0.02f)
        prefs.coverShape = CoverShape.DIGITAL
        settle()
        assertTrue(abs(ratio() - 3f / 4f) < 0.02f)
        prefs.titleDisplay = TitleDisplay.HIDDEN
        settle()
        assertTrue(list.rows().all { it.findViewById<TitleView>(R.id.title).visibility == View.GONE || it.findViewById<TitleView>(R.id.title).mode == TitleDisplay.HIDDEN })
        val leftBefore = list.rows().first().left
        prefs.coverSpacing = 20
        settle()
        assertNotEquals(leftBefore, list.rows().first().left)
    }

    // ------------------------------------------------------------------ order and sections

    @Test
    fun sortAppliesOnScreen() {
        val list = launch()
        assertTrue(list.titles().first().endsWith("01.cbz"))
        prefs.setSort(Prefs.TAB_BROWSE, TabSort(SortLevel(SortKey.NAME, flipped = true)))
        settle()
        assertTrue(list.titles().first().endsWith("40.cbz"))
    }

    @Test
    fun sectionsApplyOnScreen() {
        val library = Library(context)
        for (name in listOf("Alpha", "Beta", "Gamma")) {
            val folder = File(dir.parentFile, name).apply { mkdirs() }
            File(folder, "one.cbz").createNewFile()
            library.toggleFavoriteFolder(folder.absolutePath)
        }
        library.toggleFavoriteFolder(File(dir, "Book 01.cbz").absolutePath)
        prefs.setGridColumns(Prefs.TAB_FAVORITES, 3)
        val list = launch(tab = 1)
        val r = list.recycler()
        fun sections() = (0 until r.childCount).count { r.getChildAt(it).findViewById<View>(R.id.title) !is TitleView }
        // Favorites are sorted into sections once their kinds are found.
        settleUntil("sections") { sections() > 0 }
        prefs.groupFavorites = false
        settleUntil("no sections") { sections() == 0 }
    }

    // ------------------------------------------------------------------ hidden files

    @Test
    fun hiddenFilesApplyOnScreen() {
        File(dir, ".Book 00.cbz").createNewFile()
        val list = launch()
        assertFalse(list.titles().any { it.startsWith(".") })
        list.onOptionsItemSelected(list.menuItem(R.id.menu_show_hidden))
        settleUntil("hidden files") { list.titles().any { it.startsWith(".") } }
    }

    // ------------------------------------------------------------------ without the settings feed

    /** Stops the settings feed from hearing changes, as if it fell behind the stored settings. */
    private fun muteFeed() = muteSettingsFeed(context)

    /** Taps the row or chip labeled [text] in [root]. */
    private fun tapText(root: View, text: String) {
        fun find(v: View): View? = when {
            v is TextView && v.text.toString() == text -> v
            v is ViewGroup -> (0 until v.childCount).firstNotNullOfOrNull { find(v.getChildAt(it)) }
            else -> null
        }
        var v: View? = find(root) ?: throw AssertionError("no \"$text\"")
        while (v != null && !v.isClickable) v = v.parent as? View
        v!!.performClick()
    }

    private fun latestDialogRoot(): View = ShadowDialog.getLatestDialog().window!!.decorView

    private fun feedWarnings() = ShadowLog.getLogsForTag("ListActivity").count { it.msg.startsWith("Settings feed behind") }

    @Test
    fun theFeedKeepsUpWithChangesMadeOnScreen() {
        val list = launch()
        list.tapFab()
        list.tapFab()
        list.onOptionsItemSelected(list.menuItem(R.id.menu_show_hidden))
        settle()
        assertEquals(0, feedWarnings())
    }

    @Test
    fun aFeedFallenBehindIsLogged() {
        val list = launch()
        muteFeed()
        list.tapFab()
        assertTrue(feedWarnings() > 0)
    }

    @Test
    fun theButtonSwitchesWithoutTheFeedInEveryTab() {
        addToEveryList()
        for (tab in 0..3) {
            val list = launch(tab)
            muteFeed()
            val before = list.showsGrid()
            list.tapFab()
            assertEquals("tab $tab", !before, list.showsGrid())
            list.tapFab()
            assertEquals("tab $tab", before, list.showsGrid())
        }
    }

    @Test
    fun viewItemsApplyWithoutTheFeed() {
        prefs.setGridColumns(Prefs.TAB_BROWSE, 3)
        val list = launch()
        muteFeed()
        list.onOptionsItemSelected(list.menuItem(R.id.menu_grid_columns))
        (ShadowDialog.getLatestDialog() as AlertDialog).findViewById<SegmentGroup>(R.id.grid_columns)!!.getChildAt(5).performClick()
        settle()
        assertEquals(5, (list.recycler().layoutManager as GridLayoutManager).spanCount)
        list.onOptionsItemSelected(list.menuItem(R.id.menu_grid))
        settle()
        assertFalse(list.showsGrid())
        val heightBefore = list.rows().first().findViewById<View>(R.id.box).height
        list.onOptionsItemSelected(list.menuItem(R.id.menu_density))
        (ShadowDialog.getLatestDialog() as AlertDialog).findViewById<Slider>(R.id.density_slider)!!.value = ListDensity.HUGE.step.toFloat()
        settle()
        assertTrue(list.rows().first().findViewById<View>(R.id.box).height > heightBefore)
        list.onOptionsItemSelected(list.menuItem(R.id.menu_detail))
        (ShadowDialog.getLatestDialog() as AlertDialog).listView.performItemClick(null, DetailDisplay.HIDDEN.ordinal, 0)
        settle()
        assertTrue(list.rows().all { it.findViewById<TextView>(R.id.subtitle).visibility == View.GONE })
    }

    @Test
    fun theSortPopupAppliesWithoutTheFeed() {
        val list = launch()
        muteFeed()
        assertTrue(list.titles().first().endsWith("01.cbz"))
        list.onOptionsItemSelected(list.menuItem(R.id.menu_sort))
        settle()
        // Name is picked: tapping it flips the order.
        tapText(latestDialogRoot(), context.getString(R.string.sort_name))
        settle()
        assertTrue(list.titles().first().endsWith("40.cbz"))
    }

    @Test
    fun theFilterPopupAppliesWithoutTheFeed() {
        File(dir, "Box").mkdirs()
        val list = launch()
        muteFeed()
        settleUntil("the folder") { list.titles().contains("Box") }
        list.onOptionsItemSelected(list.menuItem(R.id.menu_filter))
        settle()
        tapText(latestDialogRoot(), context.getString(R.string.filter_folders))
        settle()
        assertEquals(listOf("Box"), list.titles())
    }

    @Test
    fun hiddenFilesShowWithoutTheFeed() {
        File(dir, ".Book 00.cbz").createNewFile()
        val list = launch()
        muteFeed()
        settleUntil("the listing") { list.titles().isNotEmpty() }
        assertFalse(list.titles().any { it.startsWith(".") })
        list.onOptionsItemSelected(list.menuItem(R.id.menu_show_hidden))
        settleUntil("hidden files") { list.titles().any { it.startsWith(".") } }
    }

    @Test
    fun changesMadeElsewhereShowOnReturnWithoutTheFeed() {
        val library = Library(context)
        for (name in listOf("Alpha", "Beta")) {
            val folder = File(dir.parentFile, name).apply { mkdirs() }
            File(folder, "one.cbz").createNewFile()
            library.toggleFavoriteFolder(folder.absolutePath)
        }
        library.toggleFavoriteFolder(File(dir, "Book 01.cbz").absolutePath)
        val controller = Robolectric.buildActivity(ListActivity::class.java).setup()
        val list = controller.get()
        settle()
        list.findViewById<TabLayout>(R.id.tabs).getTabAt(1)!!.select()
        val r = list.recycler()
        fun sections() = (0 until r.childCount).count { r.getChildAt(it).findViewById<View>(R.id.title) !is TitleView }
        settleUntil("sections") { sections() > 0 }
        muteFeed()
        // As if changed in Settings: the screen is out of sight meanwhile.
        controller.pause().stop()
        prefs.groupFavorites = false
        prefs.coverShape = CoverShape.DIGITAL
        prefs.setGrid(Prefs.TAB_FAVORITES, !prefs.view(Prefs.TAB_FAVORITES).grid)
        val grid = prefs.view(Prefs.TAB_FAVORITES).grid
        controller.start().resume()
        settleUntil("no sections") { sections() == 0 && list.rows().isNotEmpty() }
        assertEquals(grid, list.showsGrid())
        assertEquals(CoverShape.DIGITAL, (r.adapter as BookAdapter).options.shape)
    }
}
