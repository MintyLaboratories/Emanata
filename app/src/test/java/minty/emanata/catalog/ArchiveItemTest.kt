package minty.emanata.catalog

import android.app.Application
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

/** An item's metadata turned into books: what counts as one, and what its pages come from. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ArchiveItemTest {
    private val download = "https://archive.org/download/item-a".toHttpUrl()

    private fun item(json: String) = ArchiveItem.read("item-a", json.byteInputStream())

    private fun books(files: String, meta: String = "\"mediatype\":\"texts\",\"title\":\"Item A\"") = item("""{"files":[$files],"metadata":{$meta}}""")!!.books(download)

    private fun file(name: String, source: String, original: String? = null, more: String = "\"size\":\"1000\",\"mtime\":\"1600000000\"") =
        """{"name":"$name","source":"$source"${original?.let { ",\"original\":\"$it\"" }.orEmpty()},$more}"""

    @Test
    fun anUploadIsReadFromThePagesTheArchiveMadeOfIt() {
        val book = books(
            listOf(
                file("Book One.cbr", "original"), file("Book One_jp2.zip", "derivative", "Book One.cbr", "\"size\":\"900\",\"filecount\":\"17\""),
                file("Book One.pdf", "derivative", "Book One_page_numbers.json"), file("Book One.epub", "derivative", "Book One_hocr.html"), file("Book One_djvu.txt", "derivative", "x")
            ).joinToString(",")
        ).single()
        assertEquals("Book One.cbr" to "Book One", book.name to book.title)
        assertEquals("https://archive.org/download/item-a/Book%20One.cbr", book.original)
        assertEquals(BookPages.Zip("https://archive.org/download/item-a/Book%20One_jp2.zip", 900, 17), book.pages)
        assertEquals("https://archive.org/download/item-a/Book%20One/page/cover_w200.jpg", book.cover)
        assertEquals(1000L to 1_600_000_000_000L, book.size to book.modified)
        assertEquals("item-a/Book One.cbr", book.identity)
        assertNull(book.closed)
    }

    @Test
    fun aScanIsReadFromItsPagesAndHasThePdfMadeWithIt() {
        val scan = books(listOf(file("scan_orig_jp2.tar", "original"), file("scan_jp2.zip", "derivative", "scan_orig_jp2.tar"), file("scan.pdf", "derivative", "scan_page_numbers.json")).joinToString(",")).single()
        assertEquals("scan.pdf", scan.name)
        assertEquals("https://archive.org/download/item-a/scan.pdf", scan.original)
        assertTrue(scan.pages is BookPages.Zip)
        assertEquals("item-a/scan_jp2.zip", scan.identity)
        // Without a PDF the pages are the book.
        val bare = books(file("scan_jp2.zip", "derivative", "scan_images.zip")).single()
        assertEquals("scan.cbz" to "https://archive.org/download/item-a/scan_jp2.zip", bare.name to bare.original)
        assertNull(bare.pages)
    }

    /** As the Archive's own scanners upload them: raw images, and pages cropped from them. */
    @Test
    fun theRawImagesOfAScanAreNoBook() {
        val pdf = file("scan.pdf", "derivative", "scan_page_numbers.json")
        for (pages in listOf(file("scan_jp2.zip", "original"), file("scan_jp2.zip", "derivative", "scan_raw_jp2.zip"))) {
            val scan = books(listOf(file("scan_raw_jp2.zip", "original"), pages, pdf).joinToString(",")).single()
            assertEquals("scan.pdf" to "item-a/scan_jp2.zip", scan.name to scan.identity)
        }
        assertEquals("scan_raw.cbz", books(file("scan_raw_jp2.zip", "original")).single().name)
    }

    @Test
    fun aScanWithoutPagesToReadOneByOneIsReadFromItsPdf() {
        val pdf = file("scan.pdf", "derivative", "scan_page_numbers.json")
        for (images in listOf("scan_tif.zip", "scan_TIF.zip", "scan_jp2.tar")) {
            val scan = books(file(images, "original") + "," + pdf).single()
            assertEquals("scan.pdf" to "https://archive.org/download/item-a/scan.pdf", scan.name to scan.original)
            assertEquals("item-a/$images", scan.identity)
            assertNull(scan.pages)
        }
        assertEquals(listOf("a.cbz", "b.cbt"), books(file("a_TIF.zip", "original") + "," + file("b_jp2.tar", "original")).map { it.name })
        // Both kinds: the one read page by page.
        assertTrue(books(listOf(file("scan_tif.zip", "original"), file("scan_jp2.zip", "derivative", "scan_tif.zip"), pdf).joinToString(",")).single().pages is BookPages.Zip)
        // Made of an uploaded PDF, or uploaded beside it, they are no second book.
        for (of in listOf("a.pdf", null)) for (images in listOf("a_tif.zip", "a_jp2.tar", "a_jp2.zip")) {
            assertEquals(listOf("a.pdf"), books(file("a.pdf", "original") + "," + file(images, if (of == null) "original" else "derivative", of)).map { it.name })
        }
    }

    @Test
    fun anUploadWithoutPagesMadeOfItIsReadAsItIs() {
        val books = books(file("b.cbz", "original") + "," + file("a.pdf", "original") + "," + file("notes.txt", "original"))
        assertEquals(listOf("a.pdf", "b.cbz"), books.map { it.name })
        assertTrue(books.all { it.pages == null })
    }

    @Test
    fun booksInFoldersOfTheItemHaveNamesOfTheirOwn() {
        val names = listOf("One/a.cbz", "Two/a.cbz", "One - a.cbz", ".hidden/b.cbz", "~c.cbz", "d\\\\e.cbz", "x/ /f.cbz", "#1 50%.cbz")
        val books = books(names.joinToString(",") { file(it, "original") })
        assertEquals(setOf("One - a.cbz", "One - a (2).cbz", "Two - a.cbz", "hidden - b.cbz", "c.cbz", "d_e.cbz", "x - f.cbz", "#1 50%.cbz"), books.map { it.name }.toSet())
        assertTrue(books.none { b -> b.name.any { it == '/' || it == '\\' } })
        assertEquals("https://archive.org/download/item-a/Two/a.cbz", books.single { it.name == "Two - a.cbz" }.original)
        assertEquals("https://archive.org/download/item-a/%231%2050%25.cbz", books.single { it.name.startsWith("#") }.original)
    }

    @Test
    fun booksOnlyLentOrPrivateSayWhy() {
        val lent = books(file("a.pdf", "original"), "\"mediatype\":\"texts\",\"title\":\"A\",\"access-restricted-item\":\"true\"").single()
        assertEquals(Closed.LENDING, lent.closed)
        val private = books(file("a.pdf", "original", more = "\"private\":\"true\"") + "," + file("b.pdf", "original") + "," + file("b_jp2.zip", "derivative", "b.pdf", "\"private\":\"true\""))
        assertEquals(listOf(Closed.PRIVATE, null), private.map { it.closed })
        assertNull("pages that are private are none", private[1].pages)
    }

    @Test
    fun oddValuesAreTakenAsTheyCanBe() {
        val json = """{"created":1,"files":[{"name":["a.cbz"],"source":"original","size":12,"mtime":null,"filecount":{"x":1}},{"name":"b.cbz","source":"original","size":"-5","mtime":"soon"},
            {"source":"original"},{"name":"c.cbz"},7,null,"x"],"metadata":{"title":["First","Second"],"mediatype":"texts","collection":{"a":[1,[2]]}},"unknown":[{"deep":[[]]}]}"""
        val item = item(json)!!
        assertEquals("First", item.title)
        val books = item.books(download)
        assertEquals(listOf("a.cbz", "b.cbz"), books.map { it.name })
        assertEquals(listOf(12L, -1L), books.map { it.size })
        assertEquals(listOf(0L, 0L), books.map { it.modified })
        assertEquals("item-a", item("""{"metadata":{"mediatype":"texts"},"files":{}}""")!!.title)
        assertTrue(item("""{"metadata":{"mediatype":"collection","title":"C"}}""")!!.collection)
    }

    @Test
    fun anItemThatIsNotThereIsNone() {
        assertNull(item("{}"))
        assertNull(item("""{"error":"no"}"""))
    }

    @Test
    fun whatIsNoAnswerFails() {
        for (text in listOf("", "<html>", "[]", "{\"files\":[{\"name\":\"a", "{\"metadata\":{\"title\":\"x\"}")) assertThrows(text, IOException::class.java) { item(text) }
    }

    @Test
    fun anItemOfManyBooksIsBounded() {
        val files = (1..ArchiveItem.MAX_BOOKS + 10).joinToString(",") { """{"name":"$it.cbz","source":"original"}""" }
        assertEquals(ArchiveItem.MAX_BOOKS, books(files).size)
        assertFalse(books(file("x".repeat(3000) + ".cbz", "original") + "," + file("a.cbz", "original")).size > 1)
        assertTrue(books(file("y".repeat(1000) + ".cbz", "original")).single().name.length < 220)
    }
}
