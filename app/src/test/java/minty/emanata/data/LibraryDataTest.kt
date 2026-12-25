package minty.emanata.data

import android.app.Application
import android.content.Context
import android.database.sqlite.SQLiteException
import androidx.test.core.app.ApplicationProvider
import minty.emanata.files.BookUris
import minty.emanata.files.SharedKeys
import minty.emanata.testing.refuseDatabase
import minty.emanata.testing.refuseRows
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** Library data is cleared and forgotten whole, also when the likenesses' database cannot be written. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LibraryDataTest {

    private lateinit var context: Context
    private lateinit var library: Library

    private val book = BookRef(BookId(0x01), "/storage/emulated/0/Comics/a.cbz")
    private val like = Likeness.of(null, listOf("p01.jpg", "p02.jpg"), "a.cbz")

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit().clear().commit()
        library = Library(context)
        LikenessStore.reset()
        library.setRead(book, true)
        BookFactsCache(context).put(book.id, BookFacts(24, 2014))
    }

    @Test
    fun clearingForgetsLikenessesAndLinksToo() {
        LikenessStore(context).put(book.id, like, "a.cbz")
        val link = BookUris.of(context, book.path)
        assertNotNull(BookUris.pathOf(context, link))
        LibraryData.clear(context, library)
        assertFalse(library.hasData(book.id))
        assertNull(LikenessStore(context).get(book.id))
        assertNull(BookUris.pathOf(context, link))
    }

    @Test
    fun clearingForgetsTheLastFolderAndTheFavoritesKinds() {
        val prefs = Prefs(context)
        prefs.lastPath = "/storage/emulated/0/Comics"
        prefs.volumeKeys = !prefs.volumeKeys
        val settings = prefs.exportAll()
        FavoriteKindCache(context).put("/storage/emulated/0/Comics", 5, FavoriteKind.SET)
        LibraryData.clear(context, library)
        assertNull(prefs.lastPath)
        assertEquals(emptyMap<String, Any?>(), context.getSharedPreferences("favorite_kinds", Context.MODE_PRIVATE).all)
        assertEquals("settings stay", settings, prefs.exportAll())
    }

    @Test
    fun clearingGoesOnThoughNoLikenessCanBeDeleted() {
        LikenessStore(context).put(book.id, like, "a.cbz")
        refuseRows(context, "likeness.db", "likeness")
        val link = BookUris.of(context, book.path)
        LibraryData.clear(context, library)
        assertFalse(library.hasData(book.id))
        assertNull(BookUris.pathOf(context, link))
    }

    @Test
    fun clearingForgetsLinksThoughNothingCanBeWritten() {
        val link = BookUris.of(context, book.path)
        val part = File(context.filesDir, SharedKeys.FILE + ".part")
        assertTrue(File(part, "in-the-way").mkdirs())
        LibraryData.clear(context, library)
        assertFalse(library.hasData(book.id))
        assertNull(BookUris.pathOf(context, link))
        assertTrue(part.deleteRecursively())
    }

    @Test
    fun forgettingGoesOnThoughTheLikenessesCannotBeOpened() {
        refuseDatabase(context, "likeness.db")
        LibraryData.forget(context, library, setOf(book.id))
        assertFalse(library.hasData(book.id))
        assertNull(BookFactsCache(context).get(book.id))
    }

    @Test
    fun likenessesThatCannotBeReadMatchNothingButFailABackup() {
        refuseDatabase(context, "likeness.db")
        val store = LikenessStore(context)
        assertTrue(CopyMatch.needed(store, book.id, "a.cbz", fresh = false))
        assertEquals(emptyList<LikenessStore.Row>(), store.alike(like, BookId(0x02)))
        assertThrows(SQLiteException::class.java) { store.rows(setOf(book.id)) }
    }
}
