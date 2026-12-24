package minty.emanata.data

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Books whose file leaves out pages they are read from online: what is kept for one leads to the same pages in both. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PageCountsTest {
    private lateinit var library: Library
    private val book = BookRef(BookId(0xa), "/books/a.pdf")
    private val counts = PageCounts(10, 7, setOf(0, 4, 9))
    private val unknown = PageCounts(10, 7, null)

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit().clear().commit()
        library = Library(context)
    }

    private fun read(page: Int, total: Int) = library.addHistory(HistoryItem(book.path, "a.pdf", page, total, 1000, book.id))

    private fun mark(page: Int) = library.addBookmark(Bookmark(book.path, "a.pdf", page, "", 1000, book.id))

    private fun place() = library.historyFor(book.id)!!.let { it.page to it.total }

    private fun marks() = library.bookmarksFor(book.id).map { it.page }.sorted()

    @Test
    fun pagesLeadToTheSameOnesInBothCounts() {
        assertEquals(listOf(0, 0, 1, 2, 3, 3, 4, 5, 6, 6), (0..9).map(counts::toFile))
        assertEquals(listOf(1, 2, 3, 5, 6, 7, 8), (0..6).map(counts::toOnline))
        // Not known which are left out: never past the page, at most three before it.
        assertEquals(listOf(0, 0, 0, 0, 1, 2, 3, 4, 5, 6), (0..9).map(unknown::toFile))
        assertEquals((0..6).toList(), (0..6).map(unknown::toOnline))
    }

    @Test
    fun onlyCountsThatAddUpAreTaken() {
        assertEquals(counts.out, PageCounts.of(JSONObject(counts.toJson().toString()))!!.out)
        assertNull(PageCounts.of(unknown.toJson())!!.out)
        for (bad in listOf(PageCounts(7, 7, emptySet()), PageCounts(7, 0, null), PageCounts(10, 7, setOf(1)), PageCounts(10, 9, setOf(10)))) assertNull(PageCounts.of(bad.toJson()))
    }

    @Test
    fun whatIsKeptFollowsTheVersionRead() {
        read(5, 10)
        listOf(2, 4, 8).forEach(::mark)
        library.setPageCounts(book.id, counts)
        library.countPages(book.id, 10)
        assertEquals("it goes by the version read", 5 to 10, place())
        library.countPages(book.id, 7)
        assertEquals(3 to 7, place())
        assertEquals("one on a page left out goes to the next", listOf(1, 3, 6), marks())
        library.countPages(book.id, 7)
        assertEquals(3 to 7, place())
        library.countPages(book.id, 10)
        assertEquals(5 to 10, place())
        assertEquals(listOf(2, 5, 8), marks())
        // Another count, or another book, changes nothing.
        library.countPages(book.id, 9)
        library.countPages(BookId(0xb), 7)
        assertEquals(5 to 10, place())
    }

    @Test
    fun pagesHiddenOnlineStayHiddenThere() {
        read(5, 10)
        library.setHiddenPages(book, setOf(0, 2), 10)
        library.setPageCounts(book.id, counts)
        assertEquals(3 to 8, place())
        assertEquals(setOf(1), library.hiddenIn(book.id, online = false))
        library.countPages(book.id, 7)
        assertEquals("page 3 of the file, one hidden before it", 2 to 6, place())
        assertEquals(setOf(1), library.hiddenPages(book.id))
        assertEquals(setOf(0, 2), library.hiddenIn(book.id, online = true))
        library.countPages(book.id, 10)
        assertEquals(setOf(0, 2), library.hiddenPages(book.id))
        assertEquals(3 to 8, place())
    }

    @Test
    fun aBookReadToItsEndStaysSo() {
        library.setPageCounts(book.id, counts)
        read(9, 10)
        library.countPages(book.id, 7)
        assertEquals(6 to 7, place())
        library.countPages(book.id, 10)
        assertEquals(9 to 10, place())
    }

    @Test
    fun notKnownWhichPagesOnlyThePlaceMovesAndNeverTooFar() {
        read(6, 10)
        mark(4)
        library.setPageCounts(book.id, unknown)
        library.countPages(book.id, 7)
        assertEquals(3 to 7, place())
        assertEquals(listOf(4), marks())
    }

    @Test
    fun aFileReadBeforeKeepsItsPlace() {
        read(3, 7)
        library.setPageCounts(book.id, counts)
        library.countPages(book.id, 7)
        assertEquals(3 to 7, place())
        library.countPages(book.id, 10)
        assertEquals(5 to 10, place())
    }

    @Test
    fun aPageAskedForIsCountedAsTheVersionOpened() {
        read(5, 10)
        library.setPageCounts(book.id, counts)
        assertEquals(3 to 5, library.pageIn(book.id, 5, online = false) to library.pageIn(book.id, 5, online = true))
        library.countPages(book.id, 7)
        assertEquals(3 to 5, library.pageIn(book.id, 3, online = false) to library.pageIn(book.id, 3, online = true))
        assertEquals(4, library.pageIn(BookId(0xb), 4, online = false))
    }

    @Test
    fun aRebuiltFileTakesItsPagesWithoutTheOnlineCount() {
        read(5, 10)
        library.setPageCounts(book.id, counts)
        val new = BookRef(BookId(0xc), "/books/c.cbz")
        library.carryOver(book.id, new, IntArray(7) { it }, 7)
        assertEquals(3 to 7, library.historyFor(new.id)!!.let { it.page to it.total })
        assertNull(library.pageCounts(new.id))
    }
}
