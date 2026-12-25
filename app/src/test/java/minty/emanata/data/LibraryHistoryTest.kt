package minty.emanata.data

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The history holds every book read, and what it remembers of it is what is stored. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LibraryHistoryTest {

    private lateinit var sp: SharedPreferences
    private lateinit var library: Library

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        sp = context.getSharedPreferences("library", Context.MODE_PRIVATE)
        sp.edit().clear().commit()
        library = Library(context)
    }

    private fun book(i: Int) = BookRef(BookId(0x100L + i), "/storage/emulated/0/Comics/$i.cbz")

    private fun read(i: Int, page: Int = i % 9 + 1) = book(i).let { library.addHistory(HistoryItem(it.path, "$i.cbz", page, 20, 1000L + i, it.id)) }

    /** The history parsed anew from what is stored: the same rows in another text. */
    private fun stored(): List<HistoryItem> {
        sp.edit().putString("history", sp.getString("history", "[]") + " ").commit()
        return library.history()
    }

    @Test
    fun noBookIsDroppedHoweverManyWereReadSince() {
        for (i in 0 until BOOKS) read(i)
        assertEquals((BOOKS - 1 downTo 0).map { book(it).id }, library.history().map { it.id })
        assertEquals((0 until BOOKS).map { it % 9 + 1 }, (0 until BOOKS).map { library.pageFor(book(it).id) })
        // Read again, the first is the latest, once.
        read(0, page = 15)
        assertEquals(BOOKS, library.history().size)
        assertEquals(15, library.history().first { it.id == book(0).id }.page)
        assertEquals(book(0).id, library.history().first().id)
    }

    @Test
    fun theBookReadLastIsFoundWithoutTheRowsAfterIt() {
        assertNull(library.lastRead())
        for (i in 0 until 3) read(i)
        assertEquals(library.history().first(), library.lastRead())
        val rows = sp.getString("history", null)!!
        // Books not known to be anywhere are passed over; what comes after the one found is not looked at.
        val unseen = """{"id":"00000000000000ff","name":"x","page":1,"total":2,"time":3}"""
        sp.edit().putString("history", "[$unseen,$unseen," + rows.substring(1, rows.indexOf('}') + 1) + ",{cut off").commit()
        assertEquals(book(2).id, library.lastRead()?.id)
        assertTrue(library.history().isEmpty())
        for (none in listOf("[]", "[$unseen]", "", "{}", "[$unseen,")) {
            sp.edit().putString("history", none).commit()
            assertNull(none, library.lastRead())
        }
    }

    @Test
    fun aBackupCarriesEveryBookRead() {
        for (i in 0 until BOOKS) read(i)
        val before = library.history()
        val backup = library.exportAll()
        library.clearLibraryData()
        assertTrue(library.history().isEmpty())
        library.importAll(backup)
        assertEquals(before, library.history())
        assertEquals(BOOKS, library.kept().count { it.value.history })
    }

    @Test
    fun theHistoryRememberedIsTheOneStored() {
        for (i in 0 until 5) read(i)
        library.addHistory(HistoryItem(book(5).path, "another name", 3, 20, 2000, book(5).id, again = true))
        fun check(what: String) {
            val now = library.history()
            assertEquals(what, now, stored())
        }
        check("read")
        assertEquals("5.cbz", library.history().first().name)
        library.setHiddenPages(book(3), setOf(0, 1), 20)
        check("pages hidden")
        assertEquals(18, library.historyFor(book(3).id)!!.total)
        library.replacePath("/storage/emulated/0/Comics", "/storage/emulated/0/Moved")
        check("moved")
        assertEquals("/storage/emulated/0/Moved/4.cbz", library.historyFor(book(4).id)!!.path)
        library.seen(BookRef(book(2).id, "/net/s1/two.cbz"))
        check("seen elsewhere")
        assertEquals("two.cbz", library.historyFor(book(2).id)!!.name)
        library.removeListsUnder("/net/s1")
        check("its folder removed")
        library.removeHistory(listOf(book(1).id))
        check("removed")
        assertEquals(listOf(5, 4, 3, 0).map { book(it).id }, library.history().map { it.id })
    }

    @Test
    fun aBookAtTheFirstHalfOfItsLastPageIsNotAtItsEnd() {
        library.addHistory(HistoryItem(book(1).path, "1.cbz", 19, 20, 1000, book(1).id, half = true))
        assertEquals(library.history(), stored())
        val item = library.historyFor(book(1).id)!!
        assertFalse(item.atEnd)
        assertEquals(19, item.place)
        assertEquals(0, item.copy(half = false).place)
    }

    /** Every way a row is stored again keeps the half it was left at. */
    @Test
    fun theHalfLeftAtStaysWithItsBook() {
        fun check(what: String, i: Int, page: Int) {
            val rows = library.history()
            assertEquals(what, page to true, rows.single { it.id == book(i).id }.let { it.page to it.half })
            assertEquals(what, rows, stored())
        }
        library.addHistory(HistoryItem(book(1).path, "1.cbz", 19, 20, 1000, book(1).id, half = true))
        assertTrue(library.lastRead()!!.half)
        read(2)
        read(3)
        check("others read", 1, 19)
        library.setHiddenPages(book(1), setOf(0), 20)
        check("a page before it hidden", 1, 18)
        val backup = library.exportAll()
        library.clearLibraryData()
        assertTrue(library.history().isEmpty())
        library.importAll(backup)
        check("restored", 1, 18)
        library.carryOver(book(1).id, book(4), IntArray(20) { it - 1 }, 19)
        check("rebuilt without it", 4, 18)
        library.addHistory(HistoryItem(book(5).path, "5.cbz", 3, 19, 1000, book(5).id))
        library.carryOver(book(4).id, book(5), IntArray(19) { it }, 19, merge = true)
        check("joined with one read less", 5, 18)
        library.addHistory(HistoryItem(book(6).path, "6.cbz", 18, 19, 1000, book(6).id))
        library.carryOver(book(5).id, book(6), IntArray(19) { it }, 19, merge = true)
        assertFalse("joined with one read to its end", library.historyFor(book(6).id)!!.half)
        library.addHistory(HistoryItem(book(7).path, "7.cbz", 9, 10, 1000, book(7).id, half = true))
        library.setPageCounts(book(7).id, PageCounts(file = 8, online = 10, out = setOf(0, 1)))
        library.countPages(book(7).id, 8)
        check("in its file", 7, 7)
    }

    @Test
    fun theListGivenIsTheCallersOwn() {
        read(1)
        library.history().clear()
        assertEquals(1, library.history().size)
    }

    /** A screen told of a change reads the history as changed. */
    @Test
    fun aWatcherReadsTheHistoryJustStored() {
        val told = ArrayList<BookId>()
        library.watchLists { if (it == LibraryList.HISTORY) told += library.history().first().id }.use {
            read(1)
            read(2)
        }
        assertEquals(listOf(book(1).id, book(2).id), told)
    }

    /** A book saved by another thread while the history is read. */
    @Test
    fun aHistoryClearedStaysClearedAfterASaveDuringARead() {
        var save: (() -> Unit)? = { read(1) }
        val prefs = object : SharedPreferences by sp {
            override fun getString(key: String?, defValue: String?): String? = sp.getString(key, defValue).also {
                if (key == "history") save?.let { now ->
                    save = null
                    now()
                }
            }
        }
        val reading = object : ContextWrapper(ApplicationProvider.getApplicationContext<Context>()) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
        }
        Library(reading).history()
        // Not by [Library.history]: reading it again would replace what is remembered.
        assertEquals(setOf(book(1).id), library.kept().keys)
        library.clearHistory()
        assertEquals(emptyList<HistoryItem>(), library.history())
    }

    private companion object {
        const val BOOKS = 260
    }
}
