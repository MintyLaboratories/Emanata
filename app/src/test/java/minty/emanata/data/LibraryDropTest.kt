package minty.emanata.data

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import minty.emanata.testing.toggleFavorite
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

/** Dropped marks, kept by Book ID, and folders' own Drop choices: Undrop leaves what is stored as it was. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LibraryDropTest {

    private lateinit var context: Context
    private lateinit var library: Library

    private val a = BookRef(BookId(0xa), "/storage/emulated/0/Comics/a.cbz")
    private val b = BookRef(BookId(0xb), "/net/s1/Comics/b.cbz")
    private val c = BookRef(BookId(0xc), "/storage/emulated/0/Comics/c.cbz")
    private val renamedA = BookRef(a.id, "/storage/emulated/0/Other/a renamed.cbz")

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit().clear().commit()
        library = Library(context)
    }

    /** What is stored, as a backup would hold it, for comparing before and after. */
    private fun stored(): String = library.exportAll().toString()

    private fun fill() {
        library.toggleFavorite(a)
        library.setRead(a, true)
        library.addHistory(HistoryItem(b.path, "b.cbz", 2, 9, 1, b.id))
        library.addBookmark(Bookmark(b.path, "b.cbz", 4, "note", 1, b.id))
        library.setHiddenPages(b, setOf(0), 9)
    }

    @Test
    fun dropKeepsProgressBookmarksAndAllElse() {
        fill()
        val history = library.history()
        val marks = library.bookmarks()
        library.setDropped(listOf(a, b), true)
        assertTrue(library.isDropped(a.id))
        assertTrue(library.isDropped(b.id))
        assertEquals(setOf(a.id, b.id), library.droppedSet())
        assertEquals(history, library.history())
        assertEquals(marks, library.bookmarks())
        assertTrue(library.isRead(a.id))
        assertTrue(library.isFavorite(a.id))
        assertEquals(setOf(0), library.hiddenPages(b.id))
    }

    @Test
    fun undropRestoresExactlyWhatWasStored() {
        fill()
        val before = stored()
        library.setDropped(listOf(a, b, c), true)
        library.setDropped(listOf(a, b, c), false)
        assertEquals(before, stored())
    }

    @Test
    fun undropOfABookSeenOnlyByDroppingForgetsWhereItWasSeen() {
        val before = stored()
        library.setDropped(listOf(c), true)
        assertEquals(c.path, library.pathOf(c.id))
        assertTrue(library.hasData(c.id))
        assertTrue(library.mayHaveData(c.id))
        library.setDropped(listOf(c), false)
        assertNull(library.pathOf(c.id))
        assertEquals(before, stored())
    }

    @Test
    fun undropKeepsWhereABookWasSeenWhenItKeepsMoreSinceDropping() {
        library.setDropped(listOf(c), true)
        library.setRead(c, true)
        library.setDropped(listOf(c), false)
        assertEquals(c.path, library.pathOf(c.id))
        assertTrue(library.isRead(c.id))
    }

    @Test
    fun droppingOneOfSeveralAlreadyDroppedKeepsItsOwnMark() {
        library.setDropped(listOf(a), true)
        val first = library.exportAll().getJSONObject("dropped").getJSONObject(a.id.hex).toString()
        library.setDropped(listOf(a, b), true)
        assertEquals(first, library.exportAll().getJSONObject("dropped").getJSONObject(a.id.hex).toString())
        library.setDropped(listOf(b), false)
        assertTrue(library.isDropped(a.id))
        assertFalse(library.isDropped(b.id))
    }

    @Test
    fun theMarkFollowsTheBookRenamedOrMoved() {
        fill()
        library.setDropped(listOf(a), true)
        library.seen(renamedA)
        assertEquals(renamedA.path, library.pathOf(a.id))
        assertTrue(library.isDropped(renamedA.id))
        library.replacePath("/storage/emulated/0/Other", "/storage/emulated/0/Moved")
        assertTrue(library.isDropped(a.id))
        library.setDropped(listOf(BookRef(a.id, library.pathOf(a.id)!!)), false)
        assertFalse(library.isDropped(a.id))
        assertTrue(library.isRead(a.id))
    }

    @Test
    fun aBookMissingOrDeletedByTheAppKeepsItsMarkUntilForgotten() {
        library.setDropped(listOf(a), true)
        // Deleted in the app: lists forget it, marks kept by ID stay for copies elsewhere.
        library.removePathsUnder(a.path)
        assertTrue(library.isDropped(a.id))
        assertEquals(Library.Kept(dropped = true), library.kept()[a.id])
        library.forgetBooks(setOf(a.id))
        assertFalse(library.isDropped(a.id))
    }

    @Test
    fun itSurvivesABackupAndFollowsACarryOver() {
        fill()
        library.setDropped(listOf(a), true)
        library.setFolderDrop("/storage/emulated/0/Comics", DropChoice(DropDoes.DELETE, search = true, site = "Alpha"))
        val saved = library.exportAll()
        library.clearLibraryData()
        assertFalse(library.isDropped(a.id))
        assertNull(library.folderDrop("/storage/emulated/0/Comics"))
        library.importAll(JSONObject(saved.toString()))
        assertTrue(library.isDropped(a.id))
        assertEquals(DropChoice(DropDoes.DELETE, search = true, site = "Alpha"), library.folderDrop("/storage/emulated/0/Comics"))
        library.carryOver(a.id, c, intArrayOf(0), 1)
        assertTrue(library.isDropped(c.id))
        assertFalse(library.isDropped(a.id))
    }

    @Test
    fun anImportDropsRowsOfNoBook() {
        library.importAll(JSONObject().put("dropped", JSONObject().put("not an id", JSONObject()).put(a.id.hex, JSONObject().put("time", 5))))
        assertEquals(setOf(a.id), library.droppedSet())
        library.setDropped(listOf(a), false)
        assertTrue(library.droppedSet().isEmpty())
    }

    @Test
    fun aLibraryOfTodaysShapeHasNothingDropped() {
        // As stored before Drop existed: no "dropped" nor "drop_folders" document.
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit()
            .putString("favorites", "[\"id:${a.id.hex}\"]")
            .putString("read", "[\"${a.id.hex}\"]")
            .putString("books", JSONObject().put(a.id.hex, JSONObject().put("path", a.path).put("loc", "device")).toString())
            .commit()
        val old = Library(context)
        assertTrue(old.droppedSet().isEmpty())
        assertFalse(old.isDropped(a.id))
        assertEquals(Library.Kept(favorite = true, read = true), old.kept()[a.id])
        assertNull(old.folderDrop("/storage/emulated/0/Comics"))
        // A backup made before Drop existed restores everything else and leaves marks made since.
        old.setDropped(listOf(b), true)
        val backup = old.exportAll().apply {
            remove("dropped")
            remove("drop_folders")
        }
        old.importAll(backup)
        assertTrue(old.isDropped(b.id))
        assertTrue(old.isRead(a.id))
        old.setDropped(listOf(a), true)
        assertEquals(setOf(a.id, b.id), old.droppedSet())
    }

    @Test
    fun aFolderKeepsItsOwnChoiceAndItFollowsTheFolder() {
        val folder = "/storage/emulated/0/Comics"
        val choice = DropChoice(DropDoes.MARK, search = true, site = "Alpha")
        library.setFolderDrop(folder, choice)
        assertEquals(choice, library.folderDrop(folder))
        assertNull(library.folderDrop("/storage/emulated/0/Other"))
        library.replacePath(folder, "/storage/emulated/0/Shelf")
        assertNull(library.folderDrop(folder))
        assertEquals(choice, library.folderDrop("/storage/emulated/0/Shelf"))
        library.removePathsUnder("/storage/emulated/0/Shelf")
        assertNull(library.folderDrop("/storage/emulated/0/Shelf"))
        library.setFolderDrop(folder, choice)
        library.setFolderDrop(folder, null)
        assertNull(library.folderDrop(folder))
    }

    @Test
    fun theMarkHoldsAcrossInstancesAsAfterARestart() {
        library.setDropped(listOf(a), true)
        assertTrue(Library(context).isDropped(a.id))
        assertEquals(setOf(a.id), LibrarySnapshot.load(Library(context), Prefs(context)).dropped)
    }
}
