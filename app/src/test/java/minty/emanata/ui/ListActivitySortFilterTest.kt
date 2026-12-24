package minty.emanata.ui

import minty.emanata.testing.bookId
import android.Manifest
import android.app.Application
import android.os.Environment
import android.view.View
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.chip.Chip
import minty.emanata.R
import minty.emanata.testing.idleUntil
import minty.emanata.data.BookFactsCache
import minty.emanata.data.Bookmark
import minty.emanata.data.EntryType
import minty.emanata.data.Library
import minty.emanata.data.LibraryFilter
import minty.emanata.data.Prefs
import minty.emanata.data.ReadingDirection
import minty.emanata.data.SortKey
import minty.emanata.data.SortLevel
import minty.emanata.data.TabSort
import minty.emanata.data.FolderLayout
import minty.emanata.data.HistoryItem
import minty.emanata.testing.ref
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.fakes.RoboMenuItem
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class ListActivitySortFilterTest {

    private lateinit var prefs: Prefs
    private lateinit var dir: File

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(context).grantPermissions(Manifest.permission.READ_EXTERNAL_STORAGE)
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        context.getSharedPreferences("ui", 0).edit().clear().commit()
        prefs = Prefs(context)
        dir = File(Environment.getExternalStorageDirectory(), "attic/Series A").apply { mkdirs() }
        for (name in listOf("b (2010).cbz", "a (2001).cbz", "c.pdf")) File(dir, name).createNewFile()
        File(dir, "z extras").mkdirs()
        prefs.lastPath = dir.absolutePath
    }

    /** True once the screen waits on nothing but the test: listed, favorites classified, facts read, presence asked, its menu looked into. */
    private fun ListActivity.quiet() =
        listJob?.isCompleted == true && listOf(classifyJob, factsJob, presenceJob, moreLook).none { it?.isCompleted == false }

    /** Runs the main looper until the screen is quiet. */
    private fun ListActivity.settle() = idleUntil("the library screen quiet") { quiet() }

    /** Names shown, in order, read through the adapter's positions. */
    private fun ListActivity.shown(): List<String> {
        val adapter = findViewById<RecyclerView>(R.id.recycler).adapter as BookAdapter
        val names = listOf("a (2001).cbz", "b (2010).cbz", "c.pdf", "z extras")
        return names.map { it to adapter.positionOf(File(dir, it).absolutePath) }
            .filter { it.second >= 0 }.sortedBy { it.second }.map { it.first }
    }

    /** No work of this test's screens runs on into the next. */
    @After
    fun awaitLeftovers() = awaitLeftoverWork()

    @Test
    fun sortAppliesLiveWithMissingValuesLast() {
        val activity = Robolectric.buildActivity(ListActivity::class.java).setup().get()
        activity.settle()
        assertEquals(listOf("z extras", "a (2001).cbz", "b (2010).cbz", "c.pdf"), activity.shown())

        prefs.setSort(Prefs.TAB_BROWSE, TabSort(SortLevel(SortKey.YEAR)))
        activity.settle()
        assertEquals(listOf("z extras", "b (2010).cbz", "a (2001).cbz", "c.pdf"), activity.shown())

        prefs.setSort(Prefs.TAB_BROWSE, TabSort(SortLevel(SortKey.YEAR, flipped = true), foldersFirst = false))
        activity.settle()
        assertEquals(listOf("a (2001).cbz", "b (2010).cbz", "c.pdf", "z extras"), activity.shown())
    }

    @Test
    fun filterShowsAChipThatClearsIt() {
        val activity = Robolectric.buildActivity(ListActivity::class.java).setup().get()
        activity.settle()
        val chip = activity.findViewById<Chip>(R.id.filter_chip)
        assertEquals(View.GONE, chip.visibility)

        prefs.setFilter(Prefs.TAB_BROWSE, LibraryFilter(types = setOf(EntryType.PDF)))
        activity.settle()
        assertEquals(listOf("c.pdf"), activity.shown())
        assertEquals(View.VISIBLE, chip.visibility)

        chip.performCloseIconClick()
        activity.settle()
        assertEquals(LibraryFilter.NONE, prefs.filter(Prefs.TAB_BROWSE))
        assertEquals(View.GONE, chip.visibility)
        assertEquals(4, activity.shown().size)
    }

    @Test
    fun browsingKeepsFoldersReachable() {
        prefs.setFilter(Prefs.TAB_BROWSE, LibraryFilter(minLength = 1, direction = ReadingDirection.RTL))
        val activity = Robolectric.buildActivity(ListActivity::class.java).setup().get()
        activity.settle()
        assertEquals(listOf("z extras"), activity.shown())
    }

    @Test
    fun unreadableBooksAreNotRemembered() {
        BookFactsCache.reset()
        val junk = File(dir, "b (2010).cbz").apply { writeText("not an archive") }
        prefs.setSort(Prefs.TAB_BROWSE, TabSort(SortLevel(SortKey.LENGTH)))
        Robolectric.buildActivity(ListActivity::class.java).setup().get().settle()
        val cache = BookFactsCache(ApplicationProvider.getApplicationContext()).apply { load() }
        assertNull(cache.get(bookId(junk)))
    }

    @Test
    fun pageCountsWaitWhileTheLibraryIsOutOfSight() {
        BookFactsCache.reset()
        val page = minty.emanata.reader.TestImages.png(4, 6)
        val books = (1..5).map { minty.emanata.reader.Fixtures.zip(File(dir, "d$it.cbz"), "01.png" to page, "02.png" to page) }
        prefs.setSort(Prefs.TAB_BROWSE, TabSort(SortLevel(SortKey.LENGTH)))
        // Created but not yet in sight, as under a book opened over it.
        val controller = Robolectric.buildActivity(ListActivity::class.java).create()
        // Facts are read only once the library is started. The facts job reads no book
        // before its first started gate, and waits there, suspended, until started.
        val a = controller.get()
        idleUntil("facts held until started") { a.factsAwaitingStart }
        fun counted(): Int {
            val cache = BookFactsCache(ApplicationProvider.getApplicationContext()).apply { load() }
            return books.count { cache.get(bookId(it))?.pages == 2 }
        }
        assertEquals("read while out of sight", 0, counted())
        controller.start().resume()
        controller.get().settle()
        assertEquals(books.size, counted())
    }

    @Test
    fun bookmarksSortBySize() {
        File(dir, "a (2001).cbz").writeBytes(ByteArray(10))
        File(dir, "b (2010).cbz").writeBytes(ByteArray(30))
        File(dir, "c.pdf").writeBytes(ByteArray(20))
        val library = Library(ApplicationProvider.getApplicationContext())
        for ((i, name) in listOf("a (2001).cbz", "b (2010).cbz", "c.pdf").withIndex()) {
            library.addBookmark(Bookmark(File(dir, name).absolutePath, name, 0, "", 1000L + i, bookId(File(dir, name))))
        }
        prefs.startupTab = Prefs.TAB_BOOKMARKS
        prefs.setSort(Prefs.TAB_BOOKMARKS, TabSort(SortLevel(SortKey.SIZE)))
        val activity = Robolectric.buildActivity(ListActivity::class.java).setup().get()
        activity.settle()
        assertEquals(listOf("b (2010).cbz", "c.pdf", "a (2001).cbz"), activity.shown())
    }

    @Test
    fun sortAndFilterPopupsSurviveRotation() {
        val controller = Robolectric.buildActivity(ListActivity::class.java).setup()
        controller.get().settle()
        for ((item, kind) in listOf(R.id.menu_sort to TabDialogFragment.Kind.SORT, R.id.menu_filter to TabDialogFragment.Kind.FILTER)) {
            controller.get().onOptionsItemSelected(RoboMenuItem(item))
            controller.get().settle()
            controller.recreate()
            controller.get().settle()
            val fragment = controller.get().supportFragmentManager.fragments.filterIsInstance<TabDialogFragment>().single()
            assertEquals(kind.name, fragment.requireArguments().getString("kind"))
            assertTrue(fragment.dialog!!.isShowing)
            fragment.dismiss()
            controller.get().settle()
        }
    }

    @Test
    fun filtersBelongToTheirTab() {
        prefs.setFilter(Prefs.TAB_HISTORY, LibraryFilter(types = setOf(EntryType.PDF)))
        val activity = Robolectric.buildActivity(ListActivity::class.java).setup().get()
        activity.settle()
        assertEquals(View.GONE, activity.findViewById<Chip>(R.id.filter_chip).visibility)
        assertEquals(4, activity.shown().size)
    }

    /** Gives the book named [name] in the folder shown a direction of its own. */
    private fun own(name: String, dir: String) {
        val file = File(this.dir, name).apply { writeText(name) }
        Library(ApplicationProvider.getApplicationContext()).setBookLayout(ref(file), FolderLayout.Direction(dir))
    }

    @Test
    fun booksSortAndFilterByTheirOwnDirection() {
        BookFactsCache.reset()
        own("a (2001).cbz", "rtl")
        own("b (2010).cbz", "ttb")
        Library(ApplicationProvider.getApplicationContext()).setFolderLayout(dir.absolutePath, FolderLayout.Direction("ltr"))
        prefs.setSort(Prefs.TAB_BROWSE, TabSort(SortLevel(SortKey.DIRECTION)))
        val activity = Robolectric.buildActivity(ListActivity::class.java).setup().get()
        activity.settle()
        val order = activity.shown().filter { it != "z extras" }
        assertEquals("top to bottom between left and right", "b (2010).cbz", order[1])
        assertEquals(setOf("a (2001).cbz", "c.pdf"), setOf(order[0], order[2]))
        prefs.setFilter(Prefs.TAB_BROWSE, LibraryFilter(direction = ReadingDirection.RTL))
        activity.settle()
        assertEquals(listOf("a (2001).cbz"), activity.shown().filter { it != "z extras" })
        // The reader applies none of them with Per-folder layout off.
        prefs.perSeries = false
        prefs.setFilter(Prefs.TAB_BROWSE, LibraryFilter(direction = ReadingDirection.TTB))
        val without = Robolectric.buildActivity(ListActivity::class.java).setup().get()
        without.settle()
        assertEquals(emptyList<String>(), without.shown().filter { it != "z extras" })
    }

    @Test
    fun historyAndBookmarksFilterByABooksOwnDirection() {
        own("a (2001).cbz", "rtl")
        val library = Library(ApplicationProvider.getApplicationContext())
        for (name in listOf("a (2001).cbz", "b (2010).cbz")) {
            val file = File(dir, name).apply { writeText(name) }
            library.addBookmark(Bookmark(file.absolutePath, name, 0, "", 1000L, bookId(file)))
            library.addHistory(HistoryItem(file.absolutePath, name, 1, 3, 1000L, bookId(file)))
        }
        for (tab in listOf(Prefs.TAB_BOOKMARKS, Prefs.TAB_HISTORY)) {
            prefs.startupTab = tab
            prefs.setFilter(tab, LibraryFilter(direction = ReadingDirection.RTL))
            val activity = Robolectric.buildActivity(ListActivity::class.java).setup().get()
            activity.settle()
            assertEquals("tab $tab", listOf("a (2001).cbz"), activity.shown())
        }
    }

    /** The default direction changed in Settings over the library. */
    @Test
    fun theOtherTabsFollowTheDefaultDirectionChangedWhileAway() {
        val library = Library(ApplicationProvider.getApplicationContext())
        val file = File(dir, "b (2010).cbz").apply { writeText(name) }
        library.addBookmark(Bookmark(file.absolutePath, file.name, 0, "", 1000L, bookId(file)))
        library.addHistory(HistoryItem(file.absolutePath, file.name, 1, 3, 1000L, bookId(file)))
        for (tab in listOf(Prefs.TAB_BOOKMARKS, Prefs.TAB_HISTORY)) {
            prefs.readingDir = "ltr"
            prefs.startupTab = tab
            prefs.setFilter(tab, LibraryFilter(direction = ReadingDirection.RTL))
            val controller = Robolectric.buildActivity(ListActivity::class.java).setup()
            controller.get().settle()
            assertEquals("tab $tab", emptyList<String>(), controller.get().shown())
            controller.pause().stop()
            prefs.readingDir = "rtl"
            controller.start().resume()
            controller.get().settle()
            assertEquals("tab $tab", listOf(file.name), controller.get().shown())
        }
    }
}
