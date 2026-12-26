package minty.emanata.data

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import minty.emanata.ai.AiPicks
import minty.emanata.ai.ChainKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Items come out of Favorites, History and Bookmarks one by one or all at once; what else is kept stays. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LibraryRemoveTest {

    private lateinit var library: Library

    private val a = BookRef(BookId(0xa), "/storage/emulated/0/Comics/a.cbz")
    private val b = BookRef(BookId(0xb), "/net/s1/Comics/b.cbz")
    private val folder = "/storage/emulated/0/Comics/Series"

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit().clear().commit()
        library = Library(context)
        library.toggleFavoriteFolder(folder)
        library.setFavorite(a, true)
        library.setFavorite(b, true)
        library.setRead(a, true)
        library.addHistory(HistoryItem(a.path, "a.cbz", 1, 9, 1, a.id))
        library.addHistory(HistoryItem(b.path, "b.cbz", 2, 9, 2, b.id))
        library.addBookmark(Bookmark(a.path, "a.cbz", 3, "", 1, a.id))
        library.addBookmark(Bookmark(b.path, "b.cbz", 4, "", 2, b.id))
        library.addBookmark(Bookmark(b.path, "b.cbz", 6, "", 3, b.id))
    }

    @Test
    fun removeHistoryTakesOnlyThoseBooks() {
        library.removeHistory(listOf(a.id))
        assertEquals(listOf(b.id), library.history().map { it.id })
        // Read marks, favorites and bookmarks stay.
        assertTrue(library.isRead(a.id))
        assertTrue(library.isFavorite(a.id))
        assertEquals(1, library.bookmarksFor(a.id).size)
    }

    @Test
    fun removeBookmarksTakesEachPageGiven() {
        library.removeBookmarks(listOf(b.id to 4, a.id to 3))
        assertEquals(listOf(b.id to 6), library.bookmarks().map { it.id to it.page })
        assertEquals(2, library.history().size)
    }

    @Test
    fun removeFavoritesTakesFoldersAndBooks() {
        library.removeFavorites(folders = listOf(folder), books = listOf(b.id))
        assertEquals(listOf(Library.Favorite(a.path, a.id)), library.favoriteItems())
        // The history of a book no longer a favorite stays.
        assertEquals(2, library.history().size)
    }

    @Test
    fun clearFavoritesEmptiesThemAndNothingElse() {
        library.clearFavorites()
        assertTrue(library.favoriteItems().isEmpty())
        assertEquals(2, library.history().size)
        assertEquals(3, library.bookmarks().size)
        assertTrue(library.isRead(a.id))
    }

    @Test
    fun clearHistoryAndBookmarksLeaveFavorites() {
        library.clearHistory()
        library.clearBookmarks()
        assertTrue(library.history().isEmpty())
        assertTrue(library.bookmarks().isEmpty())
        assertEquals(3, library.favoriteItems().size)
    }

    @Test
    fun aMovedFolderKeepsItsOwnDataOverWhatIsLeftOfOneGone() {
        val new = "/storage/emulated/0/Comics/Another"
        // In either order: which was kept first tells nothing.
        for (first in listOf(folder, new)) {
            library.clearFavorites()
            for (f in listOf(folder, new)) library.setFolderLayout(f, null)
            for (f in listOf(first, if (first == folder) new else folder)) {
                library.toggleFavoriteFolder(f)
                library.setFolderLayout(f, FolderLayout.Direction(if (f == folder) "rtl" else "ttb"))
            }
            library.replacePath(folder, new)
            assertEquals(listOf(new), library.favorites())
            assertEquals("rtl", library.folderLayout(new)?.dir)
            assertEquals(null, library.folderLayout(folder))
        }
    }

    /** As once the app was stopped before it was told that this was done. */
    @Test
    fun aFolderRePointedAgainKeepsWhatItHas() {
        val new = "/storage/emulated/0/Comics/Another"
        library.clearFavorites()
        library.toggleFavoriteFolder(folder)
        library.setFolderLayout(folder, FolderLayout.Direction("rtl"))
        library.replacePath(folder, new, again = true)
        // Kept for one kind only, the other re-pointed before.
        library.setFolderRead(folder, true)
        for (n in 1..2) library.replacePath(folder, new, again = true)
        assertEquals(listOf(new), library.favorites())
        assertEquals("rtl", library.folderLayout(new)?.dir)
        assertEquals(listOf(true, false), listOf(new, folder).map(library::isFolderRead))
    }

    /** Another program had changed the case of its name. */
    @Test
    fun aFolderThatGetsItsNameBackKeepsItsData() {
        library.toggleFavoriteFolder(folder)
        library.toggleFavoriteFolder("$folder/Extras")
        for (f in listOf(folder, "$folder/Extras")) library.setFolderLayout(f, FolderLayout.Direction("rtl"))
        val upper = "/storage/emulated/0/Comics/SERIES"
        library.toggleFavoriteFolder(upper)
        library.setFolderLayout(upper, FolderLayout.Direction("ttb"))
        library.replacePath(upper, folder)
        assertEquals(listOf(folder, "$folder/Extras"), library.favorites().filter { "/Series" in it }.sorted())
        assertFalse(library.isFavoriteFolder(upper))
        // Of both, what was set by its name last.
        assertEquals(listOf("ttb", "rtl"), listOf(folder, "$folder/Extras").map { library.folderLayout(it)?.dir })
    }

    @Test
    fun aMovedFolderTakesNothingOfOneGoneThatHadItsNewName() {
        val new = "/storage/emulated/0/Comics/Another"
        val beside = "$new Two"
        library.clearFavorites()
        val all = listOf(new, "$new/Inside", beside)
        for (f in all) {
            library.toggleFavoriteFolder(f)
            library.setFolderLayout(f, FolderLayout.Direction("rtl"))
            library.setFolderTallStrip(f, true)
            library.setFolderRead(f, true)
            library.setFolderChainKind(f, ChainKind.MANGA)
            library.setFolderDrop(f, DropChoice(DropDoes.DELETE))
            library.setFolderAiPicks(f, AiPicks())
            library.setAiSuggestDeclined(f, true)
        }
        fun kept(f: String) = listOf(
            library.isFavoriteFolder(f), library.folderLayout(f) != null, library.folderTallStrip(f) != null, library.isFolderRead(f), library.folderChainKind(f) != null,
            library.folderDrop(f) != null, library.folderAiPicks(f) != null, library.aiSuggestDeclined(f)
        )
        for (f in all) assertEquals(f, List(8) { true }, kept(f))
        library.replacePath(folder, new)
        assertEquals(listOf(List(8) { false }, List(8) { false }, List(8) { true }), all.map(::kept))
    }
}
