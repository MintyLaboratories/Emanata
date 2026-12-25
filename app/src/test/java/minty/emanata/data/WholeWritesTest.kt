package minty.emanata.data

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import minty.emanata.testing.PrefsDisk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.FutureTask

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WholeWritesTest {

    private lateinit var disk: PrefsDisk
    private lateinit var library: Library
    private val a = BookRef(BookId(0xa1), "/books/a.cbz")
    private val b = BookRef(BookId(0xb2), "/books/b.cbz")

    /** As the app stopping. */
    private class Stopped : Error()

    @Before
    fun setUp() {
        disk = PrefsDisk(ApplicationProvider.getApplicationContext())
        library = Library(disk)
    }

    /** What is stored once the app was stopped at each point of [change] in turn, all of it made at last. */
    private fun stoppedAnywhere(change: () -> Unit): Set<String> {
        val before = library.exportAll()
        val found = LinkedHashSet<String>()
        var at = 0
        while (true) {
            library.importAll(before)
            var left = at++
            disk.heard = { if (left-- == 0) throw Stopped() }
            val stopped = runCatching(change).exceptionOrNull()
            disk.heard = {}
            if (stopped != null && stopped !is Stopped) throw stopped
            disk.restart()
            found += library.exportAll().toString()
            if (stopped == null) return found
        }
    }

    @Test
    fun aMarkIsStoredWithWhereItsBookIsAndTheStatistics() {
        assertEquals(2, stoppedAnywhere { library.setRead(a, true) }.size)
        assertTrue(library.isRead(a.id))
        assertEquals(1, library.stats().books)
        assertEquals(a.path, library.pathOf(a.id))
    }

    @Test
    fun aBooksDataIsHandedOverWhole() {
        for (book in listOf(a, b)) {
            library.addHistory(HistoryItem(book.path, "x.cbz", 2, 5, 1, book.id))
            library.addBookmark(Bookmark(book.path, "x.cbz", 1, book.path, 1, book.id))
        }
        library.setHiddenPages(a, setOf(0), 5)
        library.setHiddenPages(b, setOf(4), 5)
        assertEquals(2, stoppedAnywhere { library.carryOver(a.id, b, IntArray(5) { it }, 5, merge = true) }.size)
        assertEquals(setOf(b.id), library.kept().keys)
        assertEquals(1, library.history().size)
    }

    @Test
    fun aRestoreReplacesTheWholeLibraryAtOnce() {
        library.setRead(a, true)
        val backup = library.exportAll()
        library.clearLibraryData()
        library.setFavorite(b, true)
        assertEquals(2, stoppedAnywhere { library.importAll(backup) }.size)
    }

    @Test
    fun aChangeThatFailsStoresNothing() {
        val sp = disk.getSharedPreferences("texts", 0)
        val writes = WholeWrites(sp)
        assertThrows(IllegalStateException::class.java) {
            writes.atOnce {
                writes.edit().putString("a", "1").apply()
                assertEquals("1", writes.getString("a", null))
                error("no")
            }
        }
        assertEquals(emptyMap<String, Any>(), sp.all)
        writes.atOnce {
            writes.atOnce { writes.edit().putString("a", "1").apply() }
            assertEquals("not before the whole of it ends", null, sp.getString("a", null))
        }
        assertEquals("1", sp.getString("a", null))
    }

    @Test
    fun anotherThreadSeesNothingOfAChangeUnderWayAndStoresItsOwn() {
        val sp = disk.getSharedPreferences("texts", 0)
        val writes = WholeWrites(sp)
        fun <T> elsewhere(run: () -> T): T = FutureTask(run).also { Thread(it).start() }.get()
        writes.atOnce {
            writes.edit().putString("a", "1").apply()
            assertEquals(null, elsewhere { writes.getString("a", null) })
            elsewhere { writes.edit().putString("b", "2").apply() }
            assertEquals("stored at once, apart from this change", mapOf("b" to "2"), sp.all)
        }
        assertEquals(mapOf("a" to "1", "b" to "2"), sp.all)
    }

    @Test
    fun aFailureInsideAChangeInsideAnotherStoresNothingOfEither() {
        val sp = disk.getSharedPreferences("texts", 0)
        val writes = WholeWrites(sp)
        assertThrows(IllegalStateException::class.java) {
            writes.atOnce {
                writes.edit().putString("a", "1").apply()
                writes.atOnce {
                    writes.edit().putString("b", "2").apply()
                    error("no")
                }
            }
        }
        assertEquals(emptyMap<String, Any>(), sp.all)
        assertEquals("nothing of it is left", null, writes.getString("a", null))
        writes.edit().putString("c", "3").apply()
        assertEquals(mapOf("c" to "3"), sp.all)
    }
}
