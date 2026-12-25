package minty.emanata.data

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import minty.emanata.util.Backup
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The mark that a book's embedded data was read in, with the direction it gave: kept by Book ID like the book's other data. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LibraryEmbeddedMarkTest {

    private lateinit var context: Context
    private lateinit var library: Library

    private val a = BookRef(BookId(0xa1), "/books/a.cbz")
    private val b = BookRef(BookId(0xb2), "/books/b.cbz")
    private val c = BookRef(BookId(0xc3), "/books/c.cbz")

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit().clear().commit()
        library = Library(context)
    }

    @Test
    fun theMarkAloneIsNoDataKept() {
        library.setEmbedSeeded(a, ReadingDirection.RTL)
        assertTrue(library.embedSeeded(a.id))
        assertFalse(library.hasData(a.id))
        assertFalse(library.mayHaveData(a.id))
    }

    @Test
    fun aCopyTakesTheMarkAndItsDirectionOver() {
        library.setEmbedSeeded(a, ReadingDirection.RTL)
        library.carryOver(a.id, b, IntArray(0), 0)
        assertFalse(library.embedSeeded(a.id))
        assertTrue(library.embedSeeded(b.id))
        assertEquals(ReadingDirection.RTL, library.embeddedDirection(b.id))
    }

    @Test
    fun aCopyReadInItselfKeepsWhatItsOwnFileSaid() {
        for (merge in listOf(false, true)) {
            library.setEmbedSeeded(a, ReadingDirection.RTL)
            library.setEmbedSeeded(b, null)
            library.carryOver(a.id, b, IntArray(0), 0, merge)
            assertFalse(library.embedSeeded(a.id))
            assertTrue(library.embedSeeded(b.id))
            assertNull(library.embeddedDirection(b.id))
            // Nor is it read in again for a book never opened.
            library.carryOver(c.id, b, IntArray(0), 0, merge)
            assertTrue(library.embedSeeded(b.id))
        }
    }

    @Test
    fun forgettingABookDropsItsMarkOnly() {
        library.setEmbedSeeded(a, ReadingDirection.RTL)
        library.setEmbedSeeded(c, ReadingDirection.LTR)
        LibraryData.forget(context, library, setOf(a.id))
        assertFalse(library.embedSeeded(a.id))
        assertNull(library.embeddedDirection(a.id))
        assertEquals(ReadingDirection.LTR, library.embeddedDirection(c.id))
    }

    @Test
    fun clearingLibraryDataDropsEveryMark() {
        library.setEmbedSeeded(a, ReadingDirection.RTL)
        library.setEmbedSeeded(c, null)
        LibraryData.clear(context, library)
        assertFalse(library.embedSeeded(a.id))
        assertFalse(library.embedSeeded(c.id))
    }

    @Test
    fun marksRoundTripThroughABackup() {
        library.setEmbedSeeded(a, ReadingDirection.RTL)
        library.setEmbedSeeded(c, null)
        val json = JSONObject(Backup.export(context))
        // A row not kept by Book ID is dropped on restore.
        json.getJSONObject("library").getJSONObject("embedded").put("/books/c.cbz", JSONObject())
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit().clear().commit()
        assertFalse(library.embedSeeded(a.id))
        assertTrue(Backup.import(context, json.toString()))
        assertEquals(ReadingDirection.RTL, library.embeddedDirection(a.id))
        assertTrue(library.embedSeeded(c.id))
        assertNull(library.embeddedDirection(c.id))
        assertEquals(setOf(a.id.hex, c.id.hex), library.exportAll().getJSONObject("embedded").keys().asSequence().toSet())
    }

    @Test
    fun aDirectionWrittenIsNotedOnlyOnceTheDataWasReadIn() {
        library.setEmbeddedDirection(a.id, ReadingDirection.RTL)
        assertFalse("still to be read in", library.embedSeeded(a.id))
        library.setEmbedSeeded(a, ReadingDirection.LTR)
        library.setEmbeddedDirection(a.id, ReadingDirection.RTL)
        assertEquals(ReadingDirection.RTL, library.embeddedDirection(a.id))
        library.setEmbeddedDirection(a.id, null)
        assertNull(library.embeddedDirection(a.id))
        assertTrue(library.embedSeeded(a.id))
    }
}
