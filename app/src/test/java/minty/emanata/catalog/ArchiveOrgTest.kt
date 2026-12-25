package minty.emanata.catalog

import android.app.Application
import minty.emanata.catalog.CatalogShare.Companion.path
import minty.emanata.net.FakeWeb
import minty.emanata.net.RemoteException
import minty.emanata.net.Remotes
import minty.emanata.net.WebClient
import minty.emanata.reader.PageSources
import okhttp3.mockwebserver.MockResponse
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

/** The Internet Archive as a catalog: its lists, its search, its items, and the books links lead to. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ArchiveOrgTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val web = FakeWeb()
    private val archive = FakeArchive(web)
    private val catalog = archive.catalog
    private val comics = catalog.roots[0]
    private val texts = catalog.roots[1]

    @After
    fun tearDown() {
        catalog.close()
        web.close()
    }

    private fun places(page: FeedPage) = page.entries.filterIsInstance<CatalogEntry.Place>()

    @Test
    fun theTopListsCollectionsThenItemsPageByPage() {
        archive.collection("shelf-a", "Shelf A", items = 12)
        for (i in 1..70) archive.listed("item-$i", "Item $i", more = if (i == 1) mapOf("creator" to listOf("Ann", "Bob"), "year" to 1950) else emptyMap())
        val first = catalog.page(comics.ref)
        assertEquals(listOf("Shelf A") + (1..50).map { "Item $it" }, first.entries.map { it.title })
        assertEquals(12L to "in:shelf-a", places(first)[0].let { it.items to it.ref })
        assertEquals("Ann · 1950", places(first)[1].detail)
        assertEquals(web.https("archive.org", "/services/img/item-1").toString(), places(first)[1].cover)
        assertEquals(70L, first.total)
        val second = catalog.page(comics.ref, first.next)
        assertEquals((51..70).map { "Item $it" }, second.entries.map { it.title })
        assertNull(second.next)
        assertFalse(second.cut)
        assertEquals("collections are asked for once", 1, archive.queries.count { "mediatype:collection" in it.first })
    }

    @Test
    fun aCollectionInsideIsListedAsTheTopIs() {
        archive.collection("shelf-a", "Shelf A")
        archive.listed("item-1", "Item 1", inside = listOf("shelf-a"))
        archive.listed("item-2", "Item 2")
        assertEquals(listOf("Item 1"), catalog.page("in:shelf-a").entries.map { it.title })
        // A link to a collection is one to its list.
        val linked = catalog.page("item:shelf-a")
        assertEquals("in:shelf-a" to "Shelf A", linked.ref to linked.title)
        assertNull(linked.folder)
        assertEquals(listOf("Item 1"), linked.entries.map { it.title })
    }

    @Test
    fun itemsOnlyLentAreLeftOutOfLists() {
        archive.listed("item-1", "Item 1", more = mapOf("access-restricted-item" to "true"))
        archive.listed("item-2", "Item 2")
        assertEquals(listOf("Item 2"), catalog.page(comics.ref).entries.map { it.title })
    }

    @Test
    fun aListStopsWhereTheSearchDoes() {
        for (i in 1..3) archive.listed("item-$i", "Item $i")
        archive.unlisted = 20_000
        val last = catalog.page(texts.ref, "200")
        assertNull(last.next)
        assertTrue(last.cut)
        catalog.page(texts.ref, "5000")
        assertEquals("never past it", listOf("200", "200"), archive.queries.map { it.second })
    }

    @Test
    fun aSearchFindsItsWordsBelowItsTop() {
        archive.listed("item-1", "Red Moon")
        archive.listed("item-2", "Red Sun")
        archive.listed("item-3", "Red Moon Essay", inside = listOf("essays"))
        assertEquals(listOf("Red Moon"), catalog.page(catalog.search(comics, "red  moon")!!).entries.map { it.title })
        assertEquals(listOf("Red Moon", "Red Moon Essay"), catalog.page(catalog.search(texts, "red moon")!!).entries.map { it.title })
    }

    @Test
    fun whatASearchWouldReadAsSyntaxIsGone() {
        assertEquals("what if x", ArchiveOrg.words(" \"What if?\": [X] ").lowercase())
        assertEquals("red and blue or not to", ArchiveOrg.words("red AND blue OR NOT TO"))
        assertEquals("night owl", ArchiveOrg.words("night-owl"))
        assertEquals("title secret", ArchiveOrg.words("title:secret)"))
        assertEquals("d'art été ページ", ArchiveOrg.words("d'art (été) ページ~*"))
        assertEquals("a\u0301b", ArchiveOrg.words("a\u0301b"))
        for (nothing in listOf("", "  ", "\"()\"", "'", "+-&&||!{}^~*?:\\/")) assertNull(nothing, catalog.search(comics, nothing))
        catalog.page(catalog.search(comics, "a) OR (b \\ \"c")!!)
        assertEquals("(a or b c) AND collection:comics AND mediatype:texts AND NOT access-restricted-item:true", archive.queries.single().first)
        assertTrue(ArchiveOrg.words("w ".repeat(5000)).length <= 200)
    }

    @Test
    fun anAnswerWithoutResultsFails() {
        for (body in listOf("""{"error":"[BACKEND_ERROR]"}""", "<html>", "{\"response\":{\"numFound\":\"many\"}}", "")) {
            web.text("archive.org", "/advancedsearch.php", body)
            assertThrows(body, IOException::class.java) { catalog.page(comics.ref) }
        }
    }

    @Test
    fun anItemIsAFolderOfItsBooks() {
        archive.item("item-a", "Item A", archive.pdf("One.pdf"), archive.cbz("sub/Two.cbz"))
        val page = catalog.page("item:item-a")
        assertTrue(page.folder!!.alone)
        assertEquals("Item A", page.title)
        assertEquals(listOf("One.pdf", "sub - Two.cbz"), page.folder.books.map { it.name })
        assertEquals(Follows.BY_NAME, page.folder.follows)
        assertEquals("item-a", catalog.keyOf("item:item-a"))
        assertEquals(page.folder, catalog.folder("item-a"))
    }

    @Test
    fun anItemThatIsGoneIsMissing() {
        web.text("archive.org", "/metadata/gone", "{}")
        assertEquals(RemoteException.Reason.MISSING, assertThrows(RemoteException::class.java) { catalog.page("item:gone") }.reason)
        assertNull(catalog.folder("gone"))
        // A folder name that names no item is not asked for.
        web.asked.clear()
        assertNull(catalog.folder("../x"))
        assertEquals(emptyList<Any>(), web.asked)
    }

    @Test
    fun metadataPastItsBoundIsRefused() {
        val filler = "x".repeat(1 shl 20)
        web.on("archive.org", "/metadata/huge") {
            MockResponse().setChunkedBody("{\"files\":[" + List(33) { "{\"name\":\"$filler\"}" }.joinToString(",") + "],\"metadata\":{}}", 1 shl 16)
        }
        assertThrows(WebClient.TooLong::class.java) { catalog.page("item:huge") }
    }

    @Test
    fun onlyTheArchiveIsAskedUnderTheAppsName() {
        archive.item("item-a", "Item A", archive.cbz("a.cbz"))
        catalog.page("item:item-a")
        assertTrue(web.asked.all { it.request.getHeader("User-Agent")!!.matches(Regex("Emanata/[0-9.]+.*")) })
        web.moved("archive.org", "/metadata/item-a", web.https("elsewhere.example", "/metadata/item-a"))
        web.text("elsewhere.example", "/metadata/item-a", "{}")
        assertThrows(WebClient.Refused::class.java) { catalog.page("item:item-a") }
        web.moved("archive.org", "/metadata/item-a", web.https("archive.org.example", "/metadata/item-a"))
        assertThrows(WebClient.Refused::class.java) { catalog.page("item:item-a") }
        assertEquals(setOf("archive.org"), web.asked.map { it.host }.toSet())
    }

    @Test
    fun aBookOpensAtAPageWithFewRequests() {
        val book = archive.pdf("One.pdf", count = 12)
        archive.item("item-a", "Item A", book)
        CatalogShare(catalog, tmp.newFolder("store")).use {
            val file = Remotes.file(path("item-a", "One.pdf"))
            PageSources.open(file, "UTF-8", tmp.newFolder("cache")).use { source ->
                assertEquals(12, source.pageCount)
                assertArrayEquals(archive.page(3), source.pageBytes(3))
                assertArrayEquals(archive.page(11), source.pageBytes(11))
            }
            // The metadata; the PDF's redirect and two ends; the ZIP's redirect, start, directory and two pages.
            assertTrue(web.asked.toString(), web.asked.size <= 9)
            assertEquals(1, web.paths("archive.org").count { it == "/metadata/item-a" })
        }
    }

    private fun folder(id: String) = catalog.folder(id)!!

    private fun found(address: String, id: String = "item-a") = catalog.find(ArchiveLink.of(address)!!, folder(id))

    @Test
    fun aLinkLeadsToItsBookAndPage() {
        archive.item("item-a", "Item A", archive.pdf("One.pdf"), archive.pdf("Two.pdf"))
        archive.item("item-b", "Item B", archive.pdf("Only.pdf"))
        val base = "https://archive.org/details"
        assertEquals("Two.pdf" to 3, found("$base/item-a/Two/page/n3/mode/2up").let { it.book!!.name to it.page })
        assertEquals(ArchiveOrg.Found(null, null), found("$base/item-a/page/n3"))
        assertEquals("Only.pdf" to 2, found("$base/item-b/page/n2", "item-b").let { it.book!!.name to it.page })
        assertEquals("Only.pdf" to null, found("$base/item-b", "item-b").let { it.book!!.name to it.page })
        assertTrue("told without asking more", web.paths("archive.org").all { it.startsWith("/metadata/") })
    }

    @Test
    fun leavesAndPrintedPagesAreLookedUp() {
        archive.item("item-a", "Item A", archive.pdf("One.pdf"))
        archive.scandata("item-a", "One", List(5) { it to true })
        archive.pageNumbers("item-a", "One", mapOf(0 to "", 1 to "i", 2 to "1", 3 to "2"))
        val base = "https://archive.org/details/item-a/One/page"
        assertEquals(4, found("$base/leaf4").page)
        assertEquals(1, found("$base/i").page)
        assertEquals(3, found("$base/2").page)
        val unknown = found("$base/99")
        assertNotNull(unknown.book)
        assertNull(unknown.page)
        assertNull(found("$base/leaf77").page)
    }

    @Test
    fun aScansHiddenLeavesAreCounted() {
        archive.scan("item-s", archive.pdf("scan.pdf", count = 6).pages!!, 6, ByteArray(1000))
        // A color card first, and a leaf left out in the middle; leaves are numbered from 1.
        archive.scandata("item-s", "scan", listOf(1 to false, 2 to true, 3 to true, 4 to false, 5 to true, 6 to true))
        val base = "https://archive.org/details/item-s/scan/page"
        assertEquals("scan.pdf", found("$base/n0", "item-s").book!!.name)
        assertEquals(listOf(1, 2, 4), (0..2).map { found("$base/n$it", "item-s").page })
        assertEquals(4, found("$base/leaf5", "item-s").page)
        // A downloaded copy has only the leaves shown: the web reader's own count, told without asking.
        fun inCopy(page: String) = catalog.find(ArchiveLink.of("$base/$page")!!, folder("item-s")) { it.name == "scan.pdf" }.page
        val before = scanDataAsked()
        assertEquals(listOf(0, 1, 2), (0..2).map { inCopy("n$it") })
        assertEquals(before, scanDataAsked())
        assertEquals("a leaf left out leads to the next", listOf(0, 0, 1, 2, 2, 3), (1..6).map { inCopy("leaf$it") })
        archive.pageNumbers("item-s", "scan", mapOf(5 to "iv"))
        assertEquals(4 to 2, found("$base/iv", "item-s").page to inCopy("iv"))
        // Scan data that declares entities, or is not there, tells no page; the book still opens.
        for (bad in listOf("<!DOCTYPE b [<!ENTITY a \"aa\">]><book><page leafNum=\"1\"/></book>", "<book><page", "no")) {
            archive.serve("item-s", "scan_scandata.xml", bad.toByteArray())
            assertEquals(bad, "scan.pdf" to null, found("$base/n0", "item-s").let { it.book!!.name to it.page })
        }
    }

    @Test
    fun aCopyOfAScanWithoutAPdfHasEveryLeaf() {
        archive.metadata("item-z", JSONObject().put("mediatype", "texts").put("title", "Scan"), listOf(archive.file("scan_jp2.zip", "derivative", "Single Page Processed JP2 ZIP", "scan_orig_jp2.tar", count = 6)))
        archive.scandata("item-z", "scan", listOf(1 to false, 2 to true, 3 to true, 4 to false, 5 to true, 6 to true))
        for (copied in listOf(false, true)) {
            fun page(of: String) = catalog.find(ArchiveLink.of("https://archive.org/details/item-z/scan/page/$of")!!, folder("item-z")) { copied }.page
            assertEquals("copied: $copied", listOf(1, 2, 4), (0..2).map { page("n$it") })
            assertEquals("copied: $copied", 4, page("leaf5"))
        }
    }

    @Test
    fun linksCountTheLeavesOfAScanReadFromItsPdf() {
        archive.metadata(
            "item-t", JSONObject().put("mediatype", "texts").put("title", "Scan"),
            listOf(archive.file("scan_tif.zip", "original", "Single Page Processed TIFF ZIP"), archive.file("scan.pdf", "derivative", "Text PDF"))
        )
        archive.scandata("item-t", "scan", listOf(1 to false, 2 to true, 3 to true, 4 to false, 5 to true))
        fun page(of: String) = catalog.find(ArchiveLink.of("https://archive.org/details/item-t/scan/page/$of")!!, folder("item-t"))
        assertEquals("scan.pdf" to 1, page("n1").let { it.book!!.name to it.page })
        assertEquals(2, page("leaf5").page)
    }

    private fun scanDataAsked() = web.paths("archive.org").count { it.endsWith("_scandata.xml") }

    @Test
    fun whatAScansFileLeavesOutIsAskedOnlyWhereItMust() {
        archive.scan("item-s", archive.pdf("scan.pdf", count = 6).pages!!, 6, ByteArray(1000))
        archive.item("item-a", "Item A", archive.pdf("One.pdf"))
        archive.scandata("item-s", "scan", listOf(1 to false, 2 to true, 3 to true, 4 to false, 5 to true, 6 to true))
        val scan = folder("item-s").books.single()
        assertEquals("as many pages", emptySet<Int>(), catalog.leftOut("item-s", scan) { 6 })
        assertEquals("an upload is its own pages", emptySet<Int>(), catalog.leftOut("item-a", folder("item-a").books.single()) { throw AssertionError("not counted") })
        assertEquals(0, scanDataAsked())
        assertEquals(setOf(0, 3), catalog.leftOut("item-s", scan) { 4 })
        assertEquals(1, scanDataAsked())
        assertNull("not what the file has", catalog.leftOut("item-s", scan) { 5 })
        // A leaf more, or fewer, than there are page images: their places are not the images'.
        archive.scandata("item-s", "scan", listOf(1 to false, 2 to true, 3 to true, 4 to false, 5 to true, 6 to true, 7 to true))
        assertNull("a leaf more", catalog.leftOut("item-s", scan) { 5 })
        archive.scandata("item-s", "scan", listOf(1 to false, 2 to true, 3 to true, 4 to true, 5 to true))
        assertNull("a leaf fewer", catalog.leftOut("item-s", scan) { 4 })
    }
}
