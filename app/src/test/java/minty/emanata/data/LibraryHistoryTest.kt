package minty.emanata.data

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The history holds every book read. */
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

    private companion object {
        const val BOOKS = 260
    }
}
