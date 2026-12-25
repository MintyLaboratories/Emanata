package minty.emanata.data

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
        assertEquals(counts.out, PageCounts.of(JSONObject(counts.writeTo(JSONObject()).toString()))!!.out)
        assertNull(PageCounts.of(unknown.writeTo(counts.writeTo(JSONObject())))!!.out)
        for (bad in listOf(PageCounts(7, 7, emptySet()), PageCounts(7, 0, null), PageCounts(10, 7, setOf(1)), PageCounts(10, 9, setOf(10)))) assertNull(PageCounts.of(bad.writeTo(JSONObject())))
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
    fun clearingTheLibraryForgetsBothCounts() {
        read(5, 10)
        library.setHiddenPages(book, setOf(0, 2), 10)
        library.setPageCounts(book.id, counts)
        library.countPages(book.id, 7)
        library.clearLibraryData()
        assertNull(library.pageCounts(book.id))
        assertEquals("{}", library.exportAll().getJSONObject("page_counts").toString())
        // A place made later stays as it was left, whichever version opens.
        read(6, 10)
        mark(9)
        for (count in listOf(7, 10)) {
            library.countPages(book.id, count)
            assertEquals(6 to 10, place())
            assertEquals(listOf(9), marks())
        }
        assertEquals("nothing hidden comes back", emptySet<Int>(), library.hiddenIn(book.id, online = true))
        // Downloaded again.
        library.setPageCounts(book.id, counts)
        library.countPages(book.id, 7)
        assertEquals(4 to 7, place())
        library.countPages(book.id, 10)
        assertEquals(6 to 10, place())
    }

    @Test
    fun aPlaceIsNeverTheEndOfAShorterVersion() {
        fun item(page: Int, total: Int, half: Boolean = false) = HistoryItem("a", "a", page, total, 1, book.id, half = half)
        assertEquals((0..5).toList() + listOf(4, 5, 5, 0), (0..9).map { item(it, 10).placeOf(8) })
        assertEquals("the same version", (0..8) + 0, (0..9).map { item(it, 10).placeOf(10) })
        assertEquals("a longer one", (0..6) + 0, (0..7).map { item(it, 8).placeOf(10) })
        assertEquals("its last page's first half", 9 to 5, item(9, 10, half = true).run { placeOf(10) to placeOf(8) })
        for (total in 2..6) for (page in 0 until total) for (count in 1 until total) assertTrue(item(page, total).placeOf(count) in 0..maxOf(0, count - 3))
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
    fun notKnownWhichPagesABookmarkKeepsItsNumber() {
        read(6, 10)
        mark(4)
        library.setPageCounts(book.id, unknown)
        fun both() = library.pageIn(book.id, 4, online = false) to library.pageIn(book.id, 4, online = true)
        assertEquals(4 to 4, both())
        library.countPages(book.id, 7)
        assertEquals("the same once the copy was opened", 4 to 4, both())
    }

    @Test
    fun notKnownWhichPagesThePlaceComesBackUnlessReadOn() {
        read(25, 34)
        library.setPageCounts(book.id, PageCounts(34, 28, null))
        fun switch(count: Int): Int {
            val asked = library.placeIn(library.historyFor(book.id)!!, online = count == 34)
            library.countPages(book.id, count)
            assertEquals(count, place().second)
            assertEquals("told before it is opened", place(), asked.page to asked.total)
            return place().first
        }
        assertEquals(listOf(19, 25, 19, 25), listOf(28, 34, 28, 34).map(::switch))
        // Downloaded again, still not known.
        library.setPageCounts(book.id, PageCounts(34, 28, null))
        assertEquals(19, switch(28))
        // Left at the first of two pages shown together.
        read(18, 28)
        assertEquals(25, switch(34))
        // Read on in one, it is the place both go by.
        read(27, 34)
        assertEquals(21, switch(28))
        read(23, 28)
        assertEquals(listOf(23, 23), listOf(34, 28).map(::switch))
        // Pages hidden meanwhile move the numbers, not the place.
        library.setHiddenPages(book, setOf(0, 1), 28)
        assertEquals(21 to 26, place())
        library.countPages(book.id, 34)
        assertEquals(21 to 32, place())
    }

    @Test
    fun thumbnailAndSpreadsFollowTheVersionTheyAreShownIn() {
        library.setPageCounts(book.id, counts)
        library.setCoverPage(book, 5)
        library.setSpreadOverrides(book, SpreadOverrides(alone = setOf(4, 5), paired = setOf(7)))
        fun covers() = library.coverIn(book.id, online = false) to library.coverIn(book.id, online = true)
        fun spreads() = library.spreadsIn(book.id, online = false)
        val inFile = SpreadOverrides(alone = setOf(3), paired = setOf(5))
        assertEquals(3 to 5, covers())
        assertEquals(inFile, spreads())
        // By path, as the one at that path: the copy.
        assertEquals(mapOf(book.path to 3), library.hiddenAll().coversByPath)
        library.countPages(book.id, 7)
        assertEquals(3, library.coverPage(book.id))
        assertEquals(3 to 5, covers())
        assertEquals(inFile, spreads())
        assertEquals(mapOf(book.path to 3), library.hiddenAll().coversByPath)
    }

    @Test
    fun aThumbnailTheFileHasNotIsBackOnline() {
        library.setPageCounts(book.id, counts)
        // The file's first page, and one it leaves out: both show its first page.
        for (page in listOf(1, 4)) {
            library.setCoverPage(book, page)
            assertNull(library.coverIn(book.id, online = false))
            library.countPages(book.id, 7)
            assertNull(library.coverPage(book.id))
            assertEquals(page, library.coverIn(book.id, online = true))
            library.countPages(book.id, 10)
            assertEquals(page, library.coverPage(book.id))
        }
        // Chosen anew in the copy, then given back its first page there: no other comes back.
        library.countPages(book.id, 7)
        library.setCoverPage(book, 6)
        assertEquals(8, library.coverIn(book.id, online = true))
        library.setCoverPage(book, null)
        library.countPages(book.id, 10)
        assertNull(library.coverPage(book.id))
    }

    @Test
    fun spreadChoicesForPagesTheFileHasNotAreBackOnline() {
        library.setPageCounts(book.id, counts)
        library.setSpreadOverrides(book, SpreadOverrides(alone = setOf(4, 5), paired = setOf(0)))
        library.countPages(book.id, 7)
        assertEquals(SpreadOverrides(alone = setOf(3)), library.spreadOverrides(book.id))
        assertEquals(SpreadOverrides(alone = setOf(4, 5), paired = setOf(0)), library.spreadsIn(book.id, online = true))
        // Page 3 online is paired in the copy: page 4 there is not alone any more.
        library.setSpreadOverrides(book, SpreadOverrides(paired = setOf(2)))
        library.countPages(book.id, 10)
        assertEquals(SpreadOverrides(paired = setOf(0, 3)), library.spreadOverrides(book.id))
    }

    @Test
    fun hiddenPagesByPathAreThoseOfTheVersionThere() {
        library.setHiddenPages(book, setOf(0, 2), 10)
        library.setPageCounts(book.id, counts)
        assertEquals(mapOf(book.path to setOf(1)), library.hiddenAll().byPath)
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

    @Test
    fun aRestoreReplacesBothCounts() {
        read(5, 10)
        val older = library.exportAll()
        library.setPageCounts(book.id, counts)
        library.countPages(book.id, 7)
        val newer = library.exportAll()
        library.importAll(older)
        assertNull("the backup knew of one version", library.pageCounts(book.id))
        library.countPages(book.id, 7)
        assertEquals(5 to 10, place())
        library.importAll(newer)
        library.countPages(book.id, 7)
        assertEquals("the backup's own, going by the file", 3 to 7, place())
        library.countPages(book.id, 10)
        assertEquals(5 to 10, place())
    }
}
