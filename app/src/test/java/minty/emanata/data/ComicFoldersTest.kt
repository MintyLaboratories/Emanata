package minty.emanata.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ComicFoldersTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun namesLikeComicsByWord() {
        for (name in listOf("Comics", "comic", "My Manga", "manga_2024", "Webtoons", "BD", "Graphic Novels", "Fumetti Bonelli", "Komiksy")) {
            assertTrue(name, ComicFolders.namedLikeComics(name))
        }
        for (name in listOf("Comical", "Music", "BD rips", "Pictures", "Download", "")) {
            assertFalse(name, ComicFolders.namedLikeComics(name))
        }
    }

    @Test
    fun booksAreCbzAndCbrInAnyCase() {
        assertTrue(ComicFolders.isBook(File("a.cbz")))
        assertTrue(ComicFolders.isBook(File("a.CBR")))
        assertFalse(ComicFolders.isBook(File("a.pdf")))
        assertFalse(ComicFolders.isBook(File("cbz")))
    }

    @Test
    fun aLookSaysBooksElseListsFoldersWithinItsBudget() {
        val a = tmp.newFolder("a")
        File(a, "x").mkdirs()
        File(a, ".y").mkdirs()
        File(a, "z.cbz").mkdirs()
        File(a, "notes.txt").createNewFile()
        val b = tmp.newFolder("b")
        File(b, "book.cbr").createNewFile()
        File(b, "x").mkdirs()
        val budget = ComicFolders.Budget(2)
        val first = budget.look(a)!!
        assertFalse("a folder named like a book is no book", first.hasBooks)
        assertEquals(listOf("x", "z.cbz"), first.folders.map { it.name }.sorted())
        assertFalse(budget.spent)
        assertTrue(budget.look(b)!!.hasBooks)
        assertTrue(budget.spent)
        assertNull(budget.look(a))
    }
}
