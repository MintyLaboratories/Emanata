package minty.emanata.catalog

import minty.emanata.catalog.ArchiveLink.Page
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Addresses of the Internet Archive as people share them: the item, the book and the page. */
class ArchiveLinkTest {
    private val books = listOf(setOf("Book One.cbr", "Book One"), setOf("Vol/Book.pdf", "Vol/Book"), setOf("a/page/7.pdf", "a/page/7"), setOf("Book One Extra.cbz", "Book One Extra"))

    private fun target(address: String) = ArchiveLink.of(address)!!.bookIn(books)

    @Test
    fun theItemIsReadFromEachKindOfAddress() {
        for (address in listOf(
            "https://archive.org/details/item-a", "http://www.archive.org/details/item-a/", "archive.org/details/item-a?q=x&view=theater", "https://archive.org/download/item-a",
            "https://archive.org/embed/item-a", "https://archive.org/stream/item-a", "HTTPS://Archive.org/details/item-a#top"
        )) {
            assertEquals(address, "item-a", ArchiveLink.of(address)?.item)
            assertEquals(address, null to null, target(address))
        }
    }

    @Test
    fun theBookAndPageAreFoundAgainstTheItemsBooks() {
        val base = "https://archive.org/details/item-a"
        assertEquals(0 to Page.Index(3), target("$base/Book%20One/page/n3/mode/2up"))
        assertEquals(0 to Page.Index(3), target("$base/Book%20One/page/n3/mode/2up?view=theater"))
        assertEquals(0 to Page.Index(3), target("$base/Book+One/page/n3"))
        assertEquals(0 to null, target("$base/Book%20One.cbr"))
        assertEquals("the longest name", 3 to Page.Leaf(12), target("$base/Book%20One%20Extra/page/leaf12"))
        assertEquals(1 to Page.Label("iv"), target("$base/Vol%2FBook/page/iv/mode/1up"))
        assertEquals(1 to Page.Label("12"), target("$base/Vol/Book/page/12"))
        assertEquals("a name holding page/7", 2 to Page.Index(4), target("$base/a%2Fpage%2F7/page/n4"))
        assertEquals("the only book, or none", null to Page.Index(5), target("$base/page/n5/mode/2up"))
        assertEquals(null to null, target("$base/Another%20Book"))
    }

    @Test
    fun filesAndStreamsNameTheirBook() {
        assertEquals(0 to null, target("https://archive.org/download/item-a/Book%20One_jp2.zip"))
        assertEquals(0 to null, target("https://archive.org/download/item-a/Book%20One.pdf"))
        assertEquals(0 to Page.Index(7), target("https://archive.org/stream/item-a/Book%20One#page/n7/mode/2up"))
        assertEquals(1 to null, target("https://archive.org/download/item-a/Vol/Book.pdf"))
    }

    @Test
    fun anAddressIsFoundInSharedText() {
        assertEquals("item-a", ArchiveLink.of("Read this: \"https://archive.org/details/item-a\", it is good")?.item)
        assertEquals("item-a", ArchiveLink.of("Title\n(https://archive.org/details/item-a).")?.item)
        assertEquals("the first that names an item", "item-b", ArchiveLink.of("https://archive.org/about/ https://archive.org/details/item-b https://archive.org/details/c")?.item)
    }

    @Test
    fun lookalikesAreRefused() {
        for (text in listOf(
            "https://archive.org.example.com/details/item-a", "https://archive.org@evil.example/details/item-a", "https://evil.example/archive.org/details/item-a",
            "https://ann@archive.org/details/item-a", "https://notarchive.org/details/item-a", "https://web.archive.org/details/item-a", "ftp://archive.org/details/item-a",
            "https://archive.org/details/..%2F..%2Fx", "https://archive.org/details/a%00b", "https://archive.org/details/", "https://archive.org/", "https://archive.org/search?query=x", "nothing"
        )) assertNull(text, ArchiveLink.of(text))
    }

    @Test
    fun aPageOutOfReasonIsNoPage() {
        assertEquals(0 to Page.Label("n12345678"), target("https://archive.org/details/item-a/Book%20One/page/n12345678"))
        assertEquals(0 to null, target("https://archive.org/details/item-a/Book%20One/page/" + "9".repeat(50)))
    }
}
