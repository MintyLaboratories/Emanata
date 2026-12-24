package minty.emanata.data

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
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

/** Books' own pairing settings in the library: "First page alone (this book)" and "Don't join spreads in this book". */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LibraryPairingTest {

    private lateinit var library: Library

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit().clear().commit()
        library = Library(context)
    }

    private val a = BookRef(BookId(0xa), "/books/old/a.cbz")
    private val b = BookRef(BookId(0xb), "/books/old/b.cbz")
    private val c = BookRef(BookId(0xc), "/books/old/c.cbz")

    @Test
    fun aBookFollowsTheSettingUntilItsFirstPageAloneIsSet() {
        assertNull(library.firstPageAlone(a.id))
        library.setFirstPageAlone(a, false)
        library.setFirstPageAlone(b, true)
        assertEquals(false, library.firstPageAlone(a.id))
        assertEquals(true, library.firstPageAlone(b.id))
        assertNull(library.firstPageAlone(c.id))
        assertTrue(library.kept().getValue(a.id).settings)
        assertTrue(library.mayHaveData(b.id))
        library.setFirstPageAlone(a, null)
        assertNull(library.firstPageAlone(a.id))
        assertFalse(library.kept()[a.id]?.settings == true)
    }

    @Test
    fun firstPageAloneFollowsTheBookThroughMovesAndBackups() {
        library.setFirstPageAlone(b, false)
        library.replacePath("/books/old", "/books/new")
        assertEquals(false, library.firstPageAlone(b.id))
        assertEquals("/books/new/b.cbz", library.pathOf(b.id))
        val backup = library.exportAll()
        library.setFirstPageAlone(b, true)
        // A row that is not a book ID is dropped.
        backup.getJSONObject("first_alone").put("/books/old/a.cbz", true)
        library.importAll(backup)
        assertEquals(false, library.firstPageAlone(b.id))
        assertEquals(JSONObject().put(b.id.hex, false).toString(), library.exportAll().getJSONObject("first_alone").toString())
    }

    @Test
    fun aValueThatIsNeitherOnNorOffFollowsTheSetting() {
        library.setFirstPageAlone(a, false)
        val backup = library.exportAll()
        backup.getJSONObject("first_alone").put(a.id.hex, "maybe").put(b.id.hex, 1).put(c.id.hex, false)
        library.importAll(backup)
        assertNull(library.firstPageAlone(a.id))
        assertNull(library.firstPageAlone(b.id))
        assertEquals(false, library.firstPageAlone(c.id))
    }

    @Test
    fun firstPageAloneGoesToARebuiltCopyAndIsForgottenWithTheBook() {
        library.setFirstPageAlone(a, false)
        library.carryOver(a.id, c, intArrayOf(0, 1, 2), 3)
        assertNull(library.firstPageAlone(a.id))
        assertEquals(false, library.firstPageAlone(c.id))
        library.forgetBooks(setOf(c.id))
        assertNull(library.firstPageAlone(c.id))
        library.setFirstPageAlone(b, true)
        library.clearLibraryData()
        assertNull(library.firstPageAlone(b.id))
    }

    @Test
    fun ignoreSeamsFollowsTheBookAndBackups() {
        library.setIgnoreSeams(a, true)
        assertTrue(library.ignoresSeams(a.id))
        assertFalse(library.ignoresSeams(b.id))
        val backup = library.exportAll()
        library.setIgnoreSeams(a, false)
        assertFalse(library.ignoresSeams(a.id))
        library.importAll(backup)
        assertTrue(library.ignoresSeams(a.id))
    }
}
