package minty.emanata.catalog

import android.app.Application
import minty.emanata.catalog.CatalogShare.Companion.path
import minty.emanata.catalog.FakeOpds.Companion.image
import minty.emanata.catalog.FakeOpds.Companion.zip
import minty.emanata.net.FakeWeb
import minty.emanata.net.Remotes
import minty.emanata.reader.PageSource
import minty.emanata.reader.PageSources
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException

/** OPDS 2.0 catalogs: the same browsing and reading as version 1.2, from JSON, with pages by a Readium manifest. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class Opds2CatalogTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val web = FakeWeb()
    private val server = FakeOpds(web, root = "/v2")
    private val catalog = server.catalog("ann", "secret")
    private lateinit var share: CatalogShare
    private lateinit var cacheDir: File
    private val first = OpdsCatalog.FIRST

    @Before
    fun setUp() {
        cacheDir = tmp.newFolder("cache")
        share = CatalogShare(catalog, tmp.newFolder("store"))
    }

    @After
    fun tearDown() {
        share.close()
        web.close()
    }

    private fun json(path: String, body: String, host: String = "books.example") = web.text(host, path, body, "application/opds+json")

    private fun page(ref: String, next: String? = null) = Remotes.catalog(CatalogShare.ID) { it.page(ref, next) }

    private fun nav(title: String, href: String) = """{"title":"$title","href":"$href","type":"application/opds+json"}"""

    private fun book(id: String, title: String, links: String, more: String = "") =
        """{"metadata":{"title":"$title","identifier":"$id"$more},"links":[$links],"images":[{"href":"/c/$id.jpg","type":"image/jpeg"}]}"""

    private fun file(href: String, type: String = "application/zip") = """{"rel":"http://opds-spec.org/acquisition","href":"$href","type":"$type"}"""

    private fun manifest(href: String) = """{"rel":"self","href":"$href","type":"application/divina+json"}"""

    private fun open(page: FeedPage, name: String): PageSource = PageSources.open(Remotes.file(path(page.folder!!.key, name)), "UTF-8", cacheDir)

    private fun serveManifest(path: String, count: Int, at: (Int) -> String = { "pages/$it?raw" }) =
        json(path, """{"metadata":{"title":"x"},"readingOrder":[${List(count) { """{"href":"${at(it)}","type":"image/jpeg"}""" }.joinToString(",")}]}""")

    @Test
    fun aFeedInGroupsIsShownUnderItsHeadings() {
        json(
            "/v2", """{"metadata":{"title":"Books"},"navigation":[${nav("Browse", "/v2/browse")}],"groups":[
            {"metadata":{"title":"Reading"},"links":[{"rel":"self","href":"/v2/reading"}],"publications":[${book("1", "One", file("/f/1.cbz"))},${book("2", "Two", file("/f/2.cbz"))}]},
            {"metadata":{"title":"Empty"},"publications":[]},{"metadata":{"title":"Series"},"navigation":[${nav("Red", "/v2/red")}]}]}"""
        )
        json("/v2/reading", """{"metadata":{"title":"Reading"},"publications":[${book("1", "One", file("/f/1.cbz"))}]}""")
        val top = page(first)
        assertEquals(listOf("Browse", "Reading", "One", "Two", "Series", "Red"), top.entries.map { it.title })
        val headings = top.entries.filterIsInstance<CatalogEntry.Heading>()
        assertNull("not all of them elsewhere", headings[1].ref)
        // Books listed together by chance are read one at a time.
        assertEquals(Follows.NOTHING, top.folder!!.follows)
        assertEquals(Follows.NOTHING, page(headings[0].ref!!).folder!!.follows)
        assertEquals(web.https("books.example", "/c/1.jpg").toString(), top.folder.books[0].cover)
    }

    @Test
    fun booksOfOneSeriesFollowEachOtherWhereverTheyAreListed() {
        fun books(vararg series: String?) = series.mapIndexed { i, s -> book("$i", "B$i", file("/f/$i.cbz"), s?.let { ""","belongsTo":{"series":{"name":"$it"}}""" }.orEmpty()) }.joinToString(",")
        for ((series, follows) in listOf(arrayOf<String?>("Red", "Red") to Follows.AS_LISTED, arrayOf<String?>("Red", "Blue") to Follows.NOTHING, arrayOf<String?>("Red", null) to Follows.NOTHING, arrayOf<String?>("Red") to Follows.NOTHING)) {
            json("/v2", """{"metadata":{"title":"Books"},"publications":[${books(*series)}]}""")
            assertEquals(series.toList().toString(), follows, page(first).folder!!.follows)
        }
    }

    @Test
    fun pagesComeAsTheManifestListsThem() {
        json("/v2", """{"metadata":{"title":"Books"},"publications":[${book("1", "One", manifest("/m/1/manifest.json") + "," + file("/f/1.pdf", "application/pdf"), ""","numberOfPages":3""")}]}""")
        web.moved("books.example", "/m/1/manifest.json", web.https("books.example", "/n/1/manifest.json"))
        serveManifest("/n/1/manifest.json", 3)
        repeat(3) { i -> web.on("books.example", "/n/1/pages/$i") { MockResponse().setBody(Buffer().write(image(i))) } }
        val list = page(first)
        assertEquals(BookPages.Manifest(web.https("books.example", "/m/1/manifest.json").toString(), 3), list.folder!!.books.single().pages)
        assertEquals("nothing of a book is asked for by its list", 1, web.asked.size)
        open(list, "One.pdf").use { source ->
            assertEquals(3, source.pageCount)
            assertArrayEquals(image(2), source.pageBytes(2))
        }
        assertEquals("/n/1/pages/2?raw", web.paths("books.example").last())
        assertTrue(web.asked.all { it.auth != null })
        // Some servers send a manifest only as a type of their own, and refuse whoever does not take it.
        assertTrue(web.asked.filter { "manifest" in it.path }.all { "*/*" in it.request.getHeader("Accept")!! })
        // What is kept opens it again as it is.
        assertEquals(list.folder.books, CatalogStore(File(tmp.root, "store")).get(list.folder.key)!!.books.map { it.copy(size = -1) })
    }

    @Test
    fun pagesTheFeedListsItselfAreReadToo() {
        val order = """"readingOrder":[{"href":"p/0.png","type":"image/png"},{"href":"https://cdn.example:PORT/p/1.png","type":"image/png"}]""".replace("PORT", "${web.https("cdn.example").port}")
        json("/v2/", """{"metadata":{"title":"Books"},"publications":[{"metadata":{"title":"One"},"links":[],$order}]}""")
        web.moved("books.example", "/v2", web.https("books.example", "/v2/"))
        web.on("books.example", "/v2/p/0.png") { MockResponse().setBody(Buffer().write(image(0))) }
        web.on("cdn.example", "/p/1.png") { MockResponse().setBody(Buffer().write(image(1))) }
        val list = page(first)
        val book = list.folder!!.books.single()
        assertEquals(2 to "png", (book.pages as BookPages.Listed).let { it.count to it.ext })
        assertFalse(book.downloadable)
        open(list, "One.cbz").use { source -> for (i in 0..1) assertArrayEquals(image(i), source.pageBytes(i)) }
        assertNull("the sign-in stays home", web.asked.single { it.host == "cdn.example" }.auth)
        assertEquals(list.folder.books, CatalogStore(File(tmp.root, "store")).get(list.folder.key)!!.books)
    }

    @Test
    fun aManifestOfNoPagesLeavesTheFile() {
        web.file("books.example", "/f/1.cbz", zip(4), ranges = false)
        json("/v2", """{"metadata":{"title":"Books"},"publications":[${book("1", "One", manifest("/m/1") + "," + file("/f/1.cbz"))}]}""")
        json("/m/1", """{"readingOrder":[{"href":"1.html","type":"text/html"}]}""")
        val list = page(first)
        open(list, "One.cbz").use { assertArrayEquals(image(3), it.pageBytes(3)) }
    }

    @Test
    fun aPagesAddressIntoTheUsersNetworkIsNotFollowed() {
        json("/v2", """{"metadata":{"title":"Books"},"publications":[${book("1", "One", manifest("/m/1"))}]}""")
        serveManifest("/m/1", 2) { if (it == 0) "https://169.254.1.1/0.jpg" else "http://other.example/1.jpg" }
        open(page(first), "One.cbz").use { source ->
            val before = web.asked.size
            for (i in 0..1) assertThrows(IOException::class.java) { source.pageBytes(i) }
            assertEquals(before, web.asked.size)
        }
    }

    @Test
    fun aSearchFillsTheTemplateOfItsLink() {
        json("/v2", """{"metadata":{"title":"Books"},"links":[{"rel":"search","href":"/v2/search{?query,author}","type":"application/opds+json","templated":true}],"navigation":[]}""")
        json("/v2/search", """{"metadata":{"title":"Found"},"groups":[{"metadata":{"title":"Books"},"publications":[${book("1", "One", file("/f/1.cbz"))}]}]}""")
        assertEquals(listOf("Books", "One"), page(catalog.search(catalog.roots[0], "red & blue")!!).entries.map { it.title })
        assertEquals("/v2/search?query=red%20%26%20blue", web.paths("books.example").last())
    }

    @Test
    fun aBookNamedByItsAddressGoesByItsPathAlone() {
        val own = web.https("books.example", "/v2/books/7/manifest").toString()
        json("/v2", """{"metadata":{"title":"Books"},"publications":[{"metadata":{"title":"One"},"links":[${manifest(own)}]},{"metadata":{"title":"Two"},"links":[${manifest("https://other.example/8")}]}]}""")
        assertEquals(listOf("/v2/books/7/manifest", "https://other.example/8"), page(first).folder!!.books.map { it.identity })
    }

    @Test
    fun aPublicationListedInPartIsCompletedWhenOpened() {
        json("/v2", """{"metadata":{"title":"Books"},"publications":[{"metadata":{"title":"One"},"links":[{"rel":"self","href":"/v2/p/1","type":"application/opds-publication+json"}]}]}""")
        json("/v2/p/1", book("1", "One", file("/f/1.cbz")))
        val place = page(first).entries.single() as CatalogEntry.Place
        assertTrue(place.item)
        val whole = page(place.ref)
        assertEquals("One.cbz" to true, whole.folder!!.books.single().name to whole.folder.alone)
        // One with nothing to read leads nowhere, least of all to itself.
        json("/v2/p/1", """{"metadata":{"title":"One"},"links":[{"rel":"self","href":"/v2/p/1","type":"application/opds-publication+json"}],"images":[{"href":"/c.jpg"}]}""")
        assertEquals(emptyList<CatalogEntry>(), page(place.ref).entries)
    }

    @Test
    fun theVersionIsToldByTheContent() {
        // A JSON feed leading to an Atom one, types and marks before the text notwithstanding.
        web.text("books.example", "/v2", "\uFEFF\n {\"metadata\":{\"title\":\"Books\"},\"navigation\":[${nav("Old", "/v2/old")}]}", "text/plain")
        server.feed("/old", "Old", server.book("1", "One", server.file("/f/1.cbz")))
        val top = page(first)
        assertEquals("Books", top.title)
        assertEquals("Old" to listOf("One"), page((top.entries.single() as CatalogEntry.Place).ref).let { it.title to it.entries.map { e -> e.title } })
    }
}
