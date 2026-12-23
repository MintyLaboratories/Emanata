package minty.emanata.catalog

import android.app.Application
import minty.emanata.data.BookId
import minty.emanata.net.OpdsAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** What is kept of a catalog's books, and what never is: anything of its address that may be a key. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CatalogStoreTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val folder = CatalogFolder(
        "f", "Folder",
        listOf(
            CatalogBook("a.pdf", "A", "id-a", "https://b.example/a.pdf", 5, -1, 7, BookPages.Zip("https://b.example/a.zip", 9, 3), "https://b.example/a.jpg"),
            CatalogBook("b.cbz", "B", "id-b", null, -1, 8, 0, BookPages.Each("https://b.example/p/{pageNumber}", "jpg", 4), null, Closed.PRIVATE),
            CatalogBook("c.cbz", "C", "id-c")
        ),
        Follows.AS_LISTED, whole = false, ref = "run:https://b.example/f", next = "https://b.example/f?page=2",
        past = listOf(CatalogBook("d.cbz", "D", "id-d", "https://b.example/d.cbz", fileId = "00000000000000ab"))
    )

    private fun text() = tmp.root.walkTopDown().filter { it.isFile }.joinToString("\n") { it.readText() }

    @Test
    fun aFolderComesBackAsItWas() {
        CatalogStore(tmp.root).put(folder)
        assertEquals(folder, CatalogStore(tmp.root).get("f"))
        assertNull(CatalogStore(tmp.root).get("F"))
        assertNull(CatalogStore(tmp.root).get("../f"))
    }

    @Test
    fun noKeyOfTheAddressIsWrittenWhereverALinkHoldsIt() {
        val key = "0f1e2d3c-key-9876"
        val address = (OpdsAddress.parse("https://books.example/api/opds/$key?token=t%2Bk9") as OpdsAddress.Parsed.Valid).address
        val links = listOf(
            "https://books.example/api/opds/$key/series/1", "https://books.example/api/image/series-cover?seriesId=1&apiKey=$key",
            "https://books.example/x?token=t%2Bk9", "https://books.example/x/t+k9/y"
        )
        val books = links.mapIndexed { i, link ->
            val pages = if (i % 2 == 0) BookPages.Each("$link/{pageNumber}", "jpg", 2) else BookPages.Zip(link, 1, 1)
            CatalogBook("$i.pdf", "T $key", "urn:$key:$i", link, cover = link, pages = pages)
        }
        val kept = CatalogFolder("f", "Of $key", books.dropLast(1), Follows.NOTHING, past = books.takeLast(1))
        CatalogStore(tmp.root, address.secrets).put(kept)
        for (secret in listOf(key, "t%2Bk9", "t+k9")) assertFalse(secret, text().contains(secret))
        assertEquals(kept, CatalogStore(tmp.root, address.secrets).get("f"))
        // A key changed since is put where the old one stood.
        val renewed = CatalogStore(tmp.root, address.secrets.map { if (it == key) "new-key-111" else it }).get("f")!!
        assertEquals("https://books.example/api/opds/new-key-111/series/1", renewed.books[0].original)
    }

    @Test
    fun aServersTextNeverStandsForAKey() {
        val book = CatalogBook("a.pdf", "A", "a", "https://evil.example/\u00010\u0001")
        CatalogStore(tmp.root, listOf("secret-key")).put(CatalogFolder("f", "F", listOf(book), Follows.NOTHING))
        assertEquals("https://evil.example/0", CatalogStore(tmp.root, listOf("secret-key")).get("f")!!.books.single().original)
    }

    @Test
    fun aSizeFoundOutStaysWhileTheBookIsListedTheSame() {
        val store = CatalogStore(tmp.root)
        store.put(folder)
        store.sized("f", "b.cbz", 1234)
        assertEquals(1234L, CatalogStore(tmp.root).get("f")!!.books[1].size)
        store.put(folder)
        assertEquals(1234L, store.get("f")!!.books[1].size)
        store.put(folder.copy(books = folder.books.map { it.copy(modified = 99) }))
        assertEquals(-1L, store.get("f")!!.books[1].size)
    }

    @Test
    fun whatWasFoundOutOfABookStaysWhenItsListNamesItNoMore() {
        val store = CatalogStore(tmp.root)
        store.put(folder)
        store.sized("f", "b.cbz", 1234)
        store.copied("f", "b.cbz", BookId(7))
        val (gone, left) = folder.books.partition { it.name == "b.cbz" }
        store.put(folder.copy(books = left, past = gone + folder.past))
        store.sized("f", "d.cbz", 99)
        val past = CatalogStore(tmp.root).get("f")!!.past
        assertEquals(listOf("b.cbz" to 1234L, "d.cbz" to 99L), past.map { it.name to it.size })
        assertEquals(BookId(7).hex, past[0].fileId)
        // Back in the list, it is as it was.
        store.put(folder)
        assertEquals(1234L to BookId(7).hex, store.get("f")!!.books[1].let { it.size to it.fileId })
    }

    @Test
    fun theFoldersUsedLongestAgoGo() {
        val store = CatalogStore(tmp.root, maxFolders = 3)
        for (i in 1..3) store.put(folder.copy(key = "$i"))
        tmp.root.listFiles()!!.forEach { it.setLastModified(1_000_000) }
        // Reading one uses it.
        CatalogStore(tmp.root, maxFolders = 3).get("1")
        store.put(folder.copy(key = "4"))
        store.put(folder.copy(key = "5"))
        val left = CatalogStore(tmp.root)
        assertEquals(listOf("1", "4", "5"), (1..5).map { "$it" }.filter { left.get(it) != null })
    }

    @Test
    fun aListIsKeptUpToItsBound() {
        val store = CatalogStore(tmp.root)
        store.put(CatalogFolder("f", "F", List(CatalogStore.MAX_BOOKS + 5) { CatalogBook("$it.cbz", "$it", "$it") }, Follows.BY_NAME))
        assertEquals(CatalogStore.MAX_BOOKS, CatalogStore(tmp.root).get("f")!!.books.size)
    }

    @Test
    fun aDamagedFileReadsAsNotKept() {
        CatalogStore(tmp.root).put(folder)
        tmp.root.listFiles()!!.single().writeText("{\"key\":\"f\"")
        assertNull(CatalogStore(tmp.root).get("f"))
        assertEquals(File(File(tmp.root, "catalogs"), "x1"), CatalogStore.dirIn(tmp.root, "x1"))
    }
}
