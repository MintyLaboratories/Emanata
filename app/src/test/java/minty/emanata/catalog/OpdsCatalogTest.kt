package minty.emanata.catalog

import android.app.Application
import minty.emanata.catalog.CatalogShare.Companion.path
import minty.emanata.catalog.FakeOpds.Companion.image
import minty.emanata.catalog.FakeOpds.Companion.zip
import minty.emanata.data.BookIds
import minty.emanata.net.FakeWeb
import minty.emanata.net.NetPolicy
import minty.emanata.net.OpdsAddress
import minty.emanata.net.RemoteException
import minty.emanata.net.RemoteFile
import minty.emanata.net.Remotes
import minty.emanata.net.WebClient
import minty.emanata.reader.Fixtures
import minty.emanata.reader.PageSource
import minty.emanata.reader.PageSources
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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

/** OPDS 1.2 catalogs: browsing, searching, and opening books by their pages or files, with what servers get and never get. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class OpdsCatalogTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val web = FakeWeb()
    private val server = FakeOpds(web)
    private var catalog = server.catalog()
    private var share: CatalogShare? = null
    private lateinit var cacheDir: File
    private lateinit var storeDir: File
    private val first = OpdsCatalog.FIRST

    @Before
    fun setUp() {
        cacheDir = tmp.newFolder("cache")
        storeDir = tmp.newFolder("store")
    }

    @After
    fun tearDown() {
        share?.close()
        catalog.close()
        web.close()
    }

    private fun serve(new: OpdsCatalog = catalog, secrets: List<String> = emptyList()): CatalogShare {
        catalog = new
        return CatalogShare(new, storeDir, secrets).also { share = it }
    }

    private fun page(ref: String, next: String? = null) = Remotes.catalog(CatalogShare.ID) { it.page(ref, next) }

    private fun find(text: String) = page(catalog.search(catalog.roots[0], text)!!)

    private fun places(page: FeedPage) = page.entries.filterIsInstance<CatalogEntry.Place>()

    private fun books(page: FeedPage) = page.entries.filterIsInstance<CatalogEntry.Book>()

    private fun refTo(page: FeedPage, title: String) = places(page).single { it.title == title }.ref

    /** The list two steps in, `Series` of `All`, holding [entries]. */
    private fun series(vararg entries: String, links: String = ""): FeedPage {
        server.feed("", "Books", server.place("All", "/all"))
        server.feed("/all", "All", server.place("Series", "/series/1"))
        server.feed("/series/1", "Series", *entries, links = links)
        if (share == null) serve()
        return page(refTo(page(refTo(page(first), "All")), "Series"))
    }

    private fun fileOf(page: FeedPage, name: String) = Remotes.file(path(page.folder!!.key, name)) as RemoteFile

    private fun open(page: FeedPage, name: String): PageSource = PageSources.open(fileOf(page, name), "UTF-8", cacheDir)

    private fun asked(path: String) = web.asked.count { it.path == path }

    @Test
    fun aCatalogIsBrowsedFromItsFirstFeedDownToABook() {
        val list = series(server.book("urn:1", "One &amp; only", server.file("/f/1.cbz", length = 77)), server.book("urn:2", "Two", server.file("/f/2.pdf", "application/pdf")))
        assertEquals("Series" to listOf("One & only", "Two"), list.title to list.entries.map { it.title })
        val folder = list.folder!!
        assertEquals(listOf("One & only.cbz", "Two.pdf"), folder.books.map { it.name })
        assertEquals(Follows.AS_LISTED to true, folder.follows to folder.whole)
        val one = folder.books[0]
        assertEquals(web.https("books.example", "/f/1.cbz").toString(), one.original)
        assertEquals("a length only listed is no size", -1L to 77L, one.size to one.about)
        assertEquals(web.https("books.example", "/opds/cover/urn:1").toString(), one.cover)
        assertNull("its addresses are not for others", catalog.linkOf(list.entries[0]))
        assertFalse(folder.alone)
        assertEquals(listOf("/opds", "/opds/all", "/opds/series/1"), web.paths("books.example"))
        assertTrue(web.asked.all { "opds-catalog" in it.request.getHeader("Accept")!! && it.request.getHeader("User-Agent")?.contains("Emanata") != true })
    }

    /** A list may go on naming a book as before though its file is another: only the file's own time tells. */
    @Test
    fun aSolidBookReplacedWithoutBeingListedAnewReadsAsTheNewOneThroughout() {
        fun pages(from: Int) = Array(3) { Fixtures.entry("p$it.jpg", image(from + it)) }
        fun serve(from: Int, day: Int) {
            web.file("books.example", "/f/1.cbr", Fixtures.rar5Bytes(*pages(from), solid = true)) { "\"v$day\"" }
            val answer = web.answerOf("books.example", "/f/1.cbr")
            web.on("books.example", "/f/1.cbr") { answer(it).setHeader("Last-Modified", "Mon, 0$day Jan 2024 10:00:00 GMT") }
        }
        serve(from = 0, day = 1)
        val list = series(server.book("urn:1", "One", server.file("/f/1.cbr", "application/x-cbr")))
        open(list, "One.cbr").use { assertArrayEquals(image(0), it.pageBytes(0)) }
        serve(from = 10, day = 8)
        open(list, "One.cbr").use { book -> for (i in 0..2) assertArrayEquals("page $i", image(10 + i), book.pageBytes(i)) }
    }

    @Test
    fun aBookOfArchivesReplacedWithoutBeingListedAnewReadsAsTheNewOneThroughout() {
        fun inner(from: Int) = Fixtures.tarBytes(*Array(2) { Fixtures.entry("p$it.jpg", image(from + it)) })
        fun serve(from: Int, day: Int) {
            web.file("books.example", "/f/1.cbz", Fixtures.zipBytes(Fixtures.entry("1.cbt", inner(from)))) { "\"v$day\"" }
            val answer = web.answerOf("books.example", "/f/1.cbz")
            web.on("books.example", "/f/1.cbz") { answer(it).setHeader("Last-Modified", "Mon, 0$day Jan 2024 10:00:00 GMT") }
        }
        assertEquals("as long, so nothing but the file's time tells", image(0).size, image(10).size)
        serve(from = 0, day = 1)
        val list = series(server.book("urn:1", "One", server.file("/f/1.cbz", "application/zip")))
        open(list, "One.cbz").use { assertArrayEquals(image(0), it.pageBytes(0)) }
        serve(from = 10, day = 8)
        open(list, "One.cbz").use { book -> for (i in 0..1) assertArrayEquals("page $i", image(10 + i), book.pageBytes(i)) }
    }

    @Test
    fun aListGoesOnAndItsBooksStayInOneFolder() {
        server.feed("", "Books", server.place("All", "/all"))
        web.on("books.example", "/opds/all") { r ->
            val p = r.requestUrl!!.queryParameter("page")?.toInt() ?: 1
            val entries = (p * 2 - 1..minOf(p * 2, 5)).map { server.book("urn:$it", if (it == 4) "Book 1" else "Book $it", server.file("/f/$it.cbz")) }
            MockResponse().setBody(server.document("All", entries.joinToString(""), if (p < 3) """<link rel="next" type="application/atom+xml" href="?page=${p + 1}"/>""" else "", 5))
        }
        val share = serve()
        val ref = refTo(page(first), "All")
        val pages = generateSequence(page(ref)) { p -> p.next?.let { page(ref, it) } }.toList()
        assertEquals(listOf(2, 2, 1), pages.map { it.entries.size })
        assertEquals(5L, pages[0].total)
        val key = pages[0].folder!!.key
        val kept = share.store.get(key)!!
        assertEquals(listOf("urn:1", "urn:2", "urn:3", "urn:4", "urn:5"), kept.books.map { it.identity })
        assertFalse(kept.whole)
        // The second "Book 1" has a name of its own, the one it is opened by.
        assertEquals(5, kept.books.map { it.name }.toSet().size)
        assertEquals(kept.books[3].name, books(pages[1])[1].book.name)
        assertTrue(kept.books[3].name, kept.books[3].name.matches(Regex("Book 1 \\([0-9a-f]{8}\\)\\.cbz")))
        // Listed again from its start, the rest is still known.
        page(ref)
        assertEquals(kept.books.map { it.name }, share.store.get(key)!!.books.map { it.name })
    }

    @Test
    fun theNextChapterIsFoundWhereTheListGoesOn() {
        server.feed("", "Books", server.place("All", "/all"))
        server.feed("/all", "All", server.place("Series", "/series"))
        web.on("books.example", "/opds/series") { r ->
            val p = r.requestUrl!!.queryParameter("page")?.toInt() ?: 1
            // The third page names no book the app can read.
            val entries = (p * 2 - 1..minOf(p * 2, 7)).joinToString("") { server.book("urn:$it", "Ch $it", server.file("/f/$it", if (p == 3) "application/epub+zip" else "application/zip")) }
            MockResponse().setBody(server.document("Series", entries, if (p < 4) """<link rel="next" type="application/atom+xml" href="?page=${p + 1}"/>""" else ""))
        }
        val share = serve()
        val ref = refTo(page(refTo(page(first), "All")), "Series")
        val key = page(ref).folder!!.key
        fun known(n: Int) = Remotes.siblings(path(key, "Ch $n.cbz"))!!.map { it.substringAfterLast('/').removeSuffix(".cbz") }
        fun after(n: Int): List<String> {
            val before = known(n)
            assertEquals("tells whether there is more", Remotes.listOn(path(key, "Ch $n.cbz")), before != known(n))
            return known(n)
        }
        web.asked.clear()
        assertEquals(listOf("Ch 1", "Ch 2"), known(2))
        assertEquals("one with a next is not asked about", listOf("Ch 1", "Ch 2"), after(1))
        assertEquals(emptyList<Any>(), web.asked)
        // Under None it has to do with what is known.
        NetPolicy.rules = NetPolicy.rules.copy(meteredNone = true)
        CatalogShare.metered(true)
        assertEquals(listOf("Ch 1", "Ch 2"), after(2))
        assertEquals(emptyList<Any>(), web.asked)
        CatalogShare.metered(false)
        assertEquals(listOf("Ch 1", "Ch 2", "Ch 3", "Ch 4"), after(2))
        assertEquals(listOf("/opds/series?page=2"), web.paths("books.example"))
        assertEquals("the book open is known on", "Ch 2.cbz", Remotes.cachedStat(path(key, "Ch 2.cbz"))?.name)
        // Listed again from its start, it goes on after the last one known.
        page(ref)
        web.asked.clear()
        assertEquals(listOf("Ch 1", "Ch 2", "Ch 3", "Ch 4", "Ch 7"), after(4))
        assertEquals(listOf("/opds/series?page=3", "/opds/series?page=4"), web.paths("books.example"))
        assertNull(share.store.get(key)!!.next)
        web.asked.clear()
        assertEquals("the last one", "Ch 7", after(7).last())
        assertEquals(emptyList<Any>(), web.asked)
    }

    /** Serves the list `Series` of `All` as [pages], each of the books of these numbers ("Ch n"), and tells where to ask for it. */
    private fun paged(vararg pages: List<Int>): String {
        web.on("books.example", "/opds/series") { r ->
            val p = r.requestUrl!!.queryParameter("page")?.toInt() ?: 1
            val entries = pages[p - 1].joinToString("") { server.book("urn:$it", "Ch $it", server.file("/f/$it.cbz")) }
            MockResponse().setBody(server.document("Series", entries, if (p < pages.size) """<link rel="next" type="application/atom+xml" href="?page=${p + 1}"/>""" else ""))
        }
        server.feed("", "Books", server.place("All", "/all"))
        server.feed("/all", "All", server.place("Series", "/series"))
        if (share == null) serve()
        return refTo(page(refTo(page(first), "All")), "Series")
    }

    /** Lists the first [count] pages at [ref], as scrolling down it does. */
    private fun scroll(ref: String, count: Int) = generateSequence(page(ref)) { p -> p.next?.let { page(ref, it) } }.take(count).toList()

    /** The numbers of the books read on in the list at [ref], in order. */
    private fun run(ref: String): List<Int> = share!!.store.get(catalog.keyOf(ref))!!.books.let { books ->
        val key = catalog.keyOf(ref)
        val all = Remotes.siblings(path(key, books[0].name))!!
        assertEquals(books.map { path(key, it.name) }, all)
        all.map { it.substringAfterLast("Ch ").removeSuffix(".cbz").toInt() }
    }

    @Test
    fun aBookAddedToALongListTakesItsPlace() {
        val ref = paged(listOf(1, 2, 3), listOf(4, 6))
        scroll(ref, 2)
        assertEquals(listOf(1, 2, 3, 4, 6), run(ref))
        paged(listOf(1, 2, 3), listOf(4, 5, 6))
        scroll(ref, 1)
        assertEquals("the rest as before until listed again", listOf(1, 2, 3, 4, 6), run(ref))
        scroll(ref, 2)
        assertEquals(listOf(1, 2, 3, 4, 5, 6), run(ref))
        // On the first page, pushing the others on.
        paged(listOf(0, 1, 2), listOf(3, 4, 5), listOf(6))
        scroll(ref, 1)
        assertEquals(listOf(0, 1, 2, 3, 4, 5, 6), run(ref))
        scroll(ref, 3)
        assertEquals(listOf(0, 1, 2, 3, 4, 5, 6), run(ref))
        // Between two pages.
        paged(listOf(0, 1, 2), listOf(20, 21, 3), listOf(4, 5, 6))
        scroll(ref, 2)
        assertEquals(listOf(0, 1, 2, 20, 21, 3, 4, 5, 6), run(ref))
    }

    @Test
    fun aBookGoneFromALongListLeavesIt() {
        val ref = paged(listOf(1, 2, 3), listOf(4, 5, 6))
        scroll(ref, 2)
        paged(listOf(1, 3, 4), listOf(5, 6))
        scroll(ref, 1)
        assertEquals(listOf(1, 3, 4, 5, 6), run(ref))
        scroll(ref, 2)
        assertEquals(listOf(1, 3, 4, 5, 6), run(ref))
        assertEquals("it is known on", listOf("Ch 2.cbz"), share!!.store.get(catalog.keyOf(ref))!!.past.map { it.name })
        // The first of a later page, the last of all, and all of the last page.
        paged(listOf(1, 3, 4), listOf(6))
        scroll(ref, 2)
        assertEquals(listOf(1, 3, 4, 6), run(ref))
        paged(listOf(1, 3), listOf(4))
        scroll(ref, 2)
        assertEquals(listOf(1, 3, 4), run(ref))
        paged(listOf(1, 3), emptyList())
        scroll(ref, 2)
        assertEquals(listOf(1, 3), run(ref))
        assertNull(share!!.store.get(catalog.keyOf(ref))!!.next)
    }

    @Test
    fun aLaterPageFindsItsPlaceAfterTheAppStartedAnew() {
        val ref = paged(listOf(1, 2), listOf(3, 4), listOf(5, 6))
        val second = page(ref).next!!
        page(ref, page(ref, second).next!!)
        share!!.close()
        serve(server.catalog())
        paged(listOf(1, 2), listOf(3, 30, 4), listOf(5, 6))
        page(ref, second)
        assertEquals(listOf(1, 2, 3, 30, 4, 5, 6), run(ref))
    }

    @Test
    fun aListNowLongerThanOnePageGoesOn() {
        val ref = paged(listOf(1, 2, 3))
        scroll(ref, 1)
        paged(listOf(1, 2), listOf(3, 4))
        scroll(ref, 1)
        assertTrue(Remotes.listOn(path(catalog.keyOf(ref), "Ch 3.cbz")))
        assertEquals(listOf(1, 2, 3, 4), run(ref))
    }

    @Test
    fun aListThatFailsToGoOnLeavesTheBookReadable() {
        server.pages("/p/1")
        val list = series(server.book("urn:1", "One", server.stream("/p/1/{pageNumber}")), links = """<link rel="next" type="application/atom+xml" href="/opds/more"/>""")
        for (code in listOf(502, 503, 504)) {
            web.status("books.example", "/opds/more", code)
            open(list, "One.cbz").use { source ->
                assertFalse(Remotes.listOn(fileOf(list, "One.cbz").path))
                assertEquals(1, asked("/opds/more"))
                assertArrayEquals(image(1), source.pageBytes(1))
            }
            assertFalse(Remotes.unreachable(CatalogShare.ID))
            web.asked.clear()
            cacheDir.deleteRecursively()
        }
        // Browsing it, the user asked for the list itself.
        assertThrows(RemoteException::class.java) { page(list.folder!!.ref!!, list.next) }
        assertTrue(Remotes.unreachable(CatalogShare.ID))
    }

    @Test
    fun aBookThatLeftTheFirstListIsReadOn() {
        fun list(vararg ids: Int) = server.feed("", "Books", *ids.map { server.book("urn:$it", "B$it", server.file("/f/$it.cbz")) }.toTypedArray())
        for (i in 1..3) web.file("books.example", "/f/$i.cbz", zip(4, from = 10 * i))
        serve()
        list(1, 2)
        val top = page(first)
        list(2, 3)
        assertEquals(listOf("B2.cbz", "B3.cbz"), page(first).folder!!.books.map { it.name })
        open(top, "B1.cbz").use { assertArrayEquals(image(10), it.pageBytes(0)) }
    }

    @Test
    fun aBookKeepsItsNameWhateverItsTitleBecomes() {
        val key = series(server.book("1", "One", server.file("/f/1.cbz")), server.book("2", "Two", server.file("/f/2.cbz"))).folder!!.key
        // As a server marking progress in titles does, and one listing the book to go on with first.
        val again = series(server.book("2", "Continue: Two", server.file("/f/2.cbz")), server.book("1", "\u25D4 One", server.file("/f/1.cbz")), server.book("2", "Two", server.file("/f/2.cbz")))
        assertEquals(listOf("\u25D4 One" to "One.cbz", "Two" to "Two.cbz"), books(again).map { it.title to it.book.name })
        assertEquals(listOf("One.cbz", "Two.cbz"), share!!.store.get(key)!!.books.map { it.name })
    }

    @Test
    fun pagesAreAskedForOneByOneFromZero() {
        server.pages("/p/1", 3)
        web.file("books.example", "/f/1.pdf", ByteArray(200_000))
        val list = series(server.book("urn:1", "One", server.file("/f/1.pdf", "application/pdf"), server.stream("/p/1/{pageNumber}?w={maxWidth}&z={other}", 3)))
        open(list, "One.pdf").use { source ->
            assertEquals(3, source.pageCount)
            for (i in 0..2) assertArrayEquals(image(i), source.pageBytes(i))
        }
        assertEquals(listOf("/p/1/0?w=8192&z=", "/p/1/1?w=8192&z=", "/p/1/2?w=8192&z="), web.paths("books.example").filter { it.startsWith("/p/") })
        // Of the file only its ends, for its Book ID.
        assertTrue(web.asked.filter { it.path == "/f/1.pdf" }.let { a -> a.size == 2 && a.all { it.range != null } })
    }

    @Test
    fun pagesWithoutAUsableCountAreNone() {
        val counts = listOf(null, 0, -3, "many")
        val list = series(
            *counts.mapIndexed { i, count -> server.book("urn:$i", "B$i", server.file("/f/$i.cbz"), server.stream("/p/{pageNumber}", count)) }.toTypedArray(),
            server.book("urn:7", "No number", server.stream("/p/1", 3)), server.book("urn:8", "No count", server.stream("/p/{pageNumber}", null)),
            server.book("urn:9", "Huge", server.stream("/p/{pageNumber}", Int.MAX_VALUE))
        )
        assertEquals(listOf("B0", "B1", "B2", "B3", "Huge"), list.entries.map { it.title })
        assertTrue(list.folder!!.books.take(4).all { it.pages == null })
        assertEquals(10_000, list.folder.books[4].pages!!.count)
    }

    @Test
    fun aZipThatCanBeReadInPlaceIs() {
        web.file("books.example", "/f/1.cbz", zip(4, from = 10))
        val list = series(server.book("urn:1", "One", server.file("/f/1.cbz"), server.stream("/p/1/{pageNumber}")))
        open(list, "One.cbz").use { assertArrayEquals(image(12), it.pageBytes(2)) }
        assertEquals(0, web.paths("books.example").count { it.startsWith("/p/") })
    }

    @Test
    fun aServerSendingFilesOnlyWholeIsFoundOutOnce() {
        for (i in 1..2) {
            web.file("books.example", "/f/$i.cbz", zip(4, from = 10 * i), ranges = false)
            server.pages("/p/$i", 4, from = 10 * i)
        }
        val list = series(*Array(2) { server.book("urn:${it + 1}", "B${it + 1}", server.file("/f/${it + 1}.cbz"), server.stream("/p/${it + 1}/{pageNumber}")) })
        for (i in 1..2) open(list, "B$i.cbz").use { assertArrayEquals(image(10 * i + 3), it.pageBytes(3)) }
        assertEquals("the first told", listOf(1, 0), (1..2).map { asked("/f/$it.cbz") })
        // Each goes by what the catalog calls it.
        val id = BookIds.of(fileOf(list, "B1.cbz"))
        assertNotEquals(id, BookIds.of(fileOf(list, "B2.cbz")))
        assertEquals(id, BookIds.standIn(fileOf(list, "B1.cbz")))
    }

    @Test
    fun aFileWhoseLengthIsNotToldIsStillReadAndFetched() {
        // As Komga sends files of version 2.0: in chunks, whatever part is asked for.
        for (i in 1..3) web.on("books.example", "/f/$i.cbz") { MockResponse().setChunkedBody(Buffer().write(zip(4, from = 10 * i)), 5000) }
        server.pages("/p/1", 4, from = 10)
        val list = series(server.book("urn:1", "B1", server.file("/f/1.cbz"), server.stream("/p/1/{pageNumber}")), server.book("urn:2", "B2", server.file("/f/2.cbz")), server.book("urn:3", "B3", server.file("/f/3.cbz")))
        open(list, "B1.cbz").use { assertArrayEquals(image(13), it.pageBytes(3)) }
        assertEquals(BookIds.standIn(fileOf(list, "B1.cbz")), BookIds.of(fileOf(list, "B1.cbz")))
        assertEquals("asked for once to find out", 1, asked("/f/1.cbz"))
        // Without pages of its own, it is fetched whole, and known by its contents then.
        open(list, "B2.cbz").use { assertArrayEquals(image(23), it.pageBytes(3)) }
        val copy = File(tmp.root, "copy.cbz").apply { writeBytes(zip(4, from = 20)) }
        assertEquals(BookIds.of(copy), BookIds.of(fileOf(list, "B2.cbz")))
        // Broken off, it is no book.
        web.on("books.example", "/f/3.cbz") { MockResponse().setChunkedBody(Buffer().write(zip(4)), 5000).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY) }
        assertThrows(RemoteException::class.java) { open(list, "B3.cbz") }
        assertTrue(cacheDir.walkTopDown().none { it.name.endsWith(".part") })
    }

    @Test
    fun aUserWhoMayNotDownloadStillReadsThePages() {
        server.pages("/p/1")
        web.status("books.example", "/f/1.cbz", 403)
        val list = series(server.book("urn:1", "One", server.file("/f/1.cbz"), server.stream("/p/1/{pageNumber}")))
        open(list, "One.cbz").use { assertArrayEquals(image(1), it.pageBytes(1)) }
    }

    @Test
    fun aPageThatIsNoImageFailsAlone() {
        server.pages("/p/1")
        web.text("books.example", "/p/1/1", "<html>Sorry</html>", "text/html")
        web.status("books.example", "/p/1/2", 500)
        val list = series(server.book("urn:1", "One", server.stream("/p/1/{pageNumber}")))
        open(list, "One.cbz").use { source ->
            for (bad in 1..2) assertThrows(IOException::class.java) { source.pageBytes(bad) }
            assertArrayEquals(image(0), source.pageBytes(0))
            assertArrayEquals(image(3), source.pageBytes(3))
        }
    }

    @Test
    fun onlyBooksTheAppCanReadAreListed() {
        val list = series(
            server.book("1", "Sold", server.file("/b", rel = "${Opds.ACQUISITION}/buy")), server.book("2", "Lent", server.file("/b", rel = "${Opds.ACQUISITION}/borrow")),
            server.book("3", "Text", server.file("/b.epub", "application/epub+zip")), server.book("4", "Free", server.file("/b.cbr", "application/x-cbr", rel = "${Opds.ACQUISITION}/open-access")),
            server.book("5", "Told by its name", server.file("/b.CB7", "application/octet-stream")), server.book("6", "Unknown", server.file("/download?id=6", "application/octet-stream")),
            server.book("7", "Pictures", server.file("/b.epub", "application/epub+zip"), server.stream("/p/{pageNumber}")),
            server.book("8", "Both", server.file("/8.pdf", "application/pdf"), server.file("/8.epub", "application/epub+zip"), server.file("/8.cbz", "application/vnd.comicbook+zip"))
        )
        assertEquals(listOf("Free.cbr", "Told by its name.cb7", "Pictures.cbz", "Both.cbz"), list.folder!!.books.map { it.name })
        assertEquals(listOf(true, true, false, true), list.folder.books.map { it.downloadable })
        assertTrue(list.folder.books[3].original!!.endsWith("/8.cbz"))
    }

    @Test
    fun anEntryListedInPartIsCompletedWhenOpened() {
        web.text("books.example", "/opds/entry/1", server.book("urn:1", "One", server.file("/f/1.cbz")).replaceFirst("<entry>", "<entry xmlns=\"http://www.w3.org/2005/Atom\">"))
        val list = series(
            """<entry><title>One</title><id>urn:1</id><link rel="alternate" type="text/html" href="/one.html"/>
            <link rel="alternate" type="application/atom+xml;type=entry;profile=opds-catalog" href="/opds/entry/1"/></entry>"""
        )
        val place = places(list).single()
        assertTrue(place.item)
        val entry = page(place.ref)
        assertEquals(listOf("One.cbz"), entry.folder!!.books.map { it.name })
        assertTrue(entry.folder.alone)
    }

    @Test
    fun whatFollowsABookIsNotGuessedInMixedLists() {
        val book = server.book("urn:1", "One", server.file("/f/1.cbz"))
        server.feed("", "Books", server.place("Latest", "/latest"), server.place("All", "/all"), book)
        server.feed("/latest", "Latest", book)
        server.feed("/all", "All", server.place("New", "/new", rel = "http://opds-spec.org/sort/new"), server.place("Series", "/series"))
        server.feed("/new", "New", book)
        server.feed("/series", "Series", book)
        server.feed("/find", "Found", book)
        server.search()
        serve()
        fun follows(page: FeedPage) = page.folder!!.follows
        val top = page(first)
        val all = page(refTo(top, "All"))
        assertEquals(Follows.NOTHING, follows(top))
        assertEquals(Follows.NOTHING, follows(page(refTo(top, "Latest"))))
        assertEquals(Follows.NOTHING, follows(page(refTo(all, "New"))))
        assertEquals(Follows.AS_LISTED, follows(page(refTo(all, "Series"))))
        assertEquals(Follows.NOTHING, follows(find("one")))
    }

    @Test
    fun searchingGoesByTheCatalogsDescription() {
        server.feed("", "Books")
        server.search("/opds/find?q={searchTerms}&page={startPage?}&l={language?}")
        server.feed("/find", "Found", server.book("urn:1", "One", server.file("/f/1.cbz")))
        serve()
        assertEquals(listOf("One"), find("  red & \"blue\" / \u00FCn\u00EF ").entries.map { it.title })
        assertEquals("/opds/find?q=red%20%26%20%22blue%22%20%2F%20%C3%BCn%C3%AF&page=1&l=", web.paths("books.example").last())
        find("x")
        assertEquals("the description is asked for once", 1, asked("/opds/search.xml"))
        assertNull(catalog.search(catalog.roots[0], " \n "))
    }

    @Test
    fun aTemplateInTheFeedItselfSearchesToo() {
        server.feed("", "Books", links = """<link rel="search" type="application/atom+xml" href="find/{searchTerms}"/>""", search = false)
        web.text("books.example", "/find/red%20moon", server.document("Found", server.book("urn:1", "One", server.file("/f/1.cbz"))))
        serve()
        assertEquals(listOf("One"), find("red moon").entries.map { it.title })
    }

    @Test
    fun anotherServersFeedDoesNotTakeTheSearchOver() {
        val other = FakeOpds(web, host = "other.example")
        server.feed("", "Books", server.place("Friends", "", href = web.https("other.example", "/opds").toString()))
        server.search()
        server.feed("/find", "Found")
        other.feed("", "Other")
        serve()
        page(refTo(page(first), "Friends"))
        find("private")
        assertTrue(web.paths("other.example").toString(), web.paths("other.example") == listOf("/opds"))
        assertEquals("/opds/find?q=private", web.paths("books.example").last())
    }

    @Test
    fun aCatalogWhoseAddressLeadsToAnotherNameIsSearchedThere() {
        val real = FakeOpds(web, host = "real.example")
        val third = FakeOpds(web, host = "third.example")
        web.moved("books.example", "/opds", web.https("real.example", "/opds"))
        real.feed("", "Books", real.place("Friends", "", href = web.https("third.example", "/opds").toString()))
        real.search()
        real.feed("/find", "Found", real.book("urn:1", "One", real.file("/f/1.cbz")))
        third.feed("", "Third")
        serve()
        page(refTo(page(first), "Friends"))
        assertEquals(listOf("One"), find("one").entries.map { it.title })
        assertEquals(listOf("/opds"), web.paths("third.example"))
        // Searched before its first feed was read, too.
        share!!.close()
        serve(server.catalog())
        assertEquals(listOf("One"), find("one").entries.map { it.title })
    }

    @Test
    fun aCatalogWithoutASearchSaysSo() {
        server.feed("", "Books", search = false)
        serve()
        assertThrows(NoSearch::class.java) { find("x") }
        server.feed("", "Books")
        web.text("books.example", "/opds/search.xml", "<OpenSearchDescription xmlns=\"http://a9.com/-/spec/opensearch/1.1/\"/>")
        assertThrows(NoSearch::class.java) { find("x") }
    }

    @Test
    fun otherOrdersOfAListAreOffered() {
        val facets = """<link rel="http://opds-spec.org/facet" href="?sort=name" title="By name" opds:facetGroup="Sort" opds:activeFacet="true"/>
            <link rel="http://opds-spec.org/facet" href="?sort=new" title="Newest" opds:facetGroup="Sort" thr:count="1200"/><link rel="http://opds-spec.org/facet" href="?x"/>"""
        val list = series(server.book("urn:1", "One", server.file("/f/1.cbz")), links = facets)
        assertEquals(listOf(Triple("Sort", "By name", true), Triple("Sort", "Newest", false)), list.facets.map { Triple(it.group, it.title, it.active) })
        assertEquals(1200L, list.facets[1].items)
        val newest = page(list.facets[1].ref)
        assertEquals(listOf("One") to Follows.AS_LISTED, newest.entries.map { it.title } to newest.folder!!.follows)
        assertEquals("/opds/series/1?sort=new", web.paths("books.example").last())
    }

    @Test
    fun theSignInGoesToTheCatalogsOwnServerAlone() {
        val elsewhere = { p: String -> web.https("cdn.example").toString().trimEnd('/') + p }
        web.file("cdn.example", "/f/1.cbz", zip())
        web.text("cdn.example", "/cover.jpg", "x")
        web.text("cdn.example", "/p/0", "no image")
        serve(server.catalog("ann", "secret"))
        val list = series(
            server.book("urn:1", "One", server.file(elsewhere("/f/1.cbz")), """<link rel="http://opds-spec.org/image/thumbnail" href="${elsewhere("/cover.jpg")}"/>"""),
            server.book("urn:2", "Two", server.stream(elsewhere("/p/{pageNumber}")))
        )
        open(list, "One.cbz").use { assertArrayEquals(image(0), it.pageBytes(0)) }
        catalog.cover(list.folder!!.books[0].cover!!)
        assertThrows(IOException::class.java) { open(list, "Two.cbz").use { it.pageBytes(0) } }
        val (own, others) = web.asked.partition { it.host == "books.example" }
        assertTrue(own.isNotEmpty() && own.all { it.auth == "Basic YW5uOnNlY3JldA==" })
        assertTrue("$others", others.map { it.path }.toSet() == setOf("/f/1.cbz", "/cover.jpg", "/p/0") && others.all { it.auth == null })
    }

    @Test
    fun aServerBehindAProxyIsAskedWhereTheUserEnteredIt() {
        // Its links say http and its own port, as one that does not know of the proxy writes them.
        serve(server.catalog("ann", "secret"))
        web.file("books.example", "/f/1.cbz", zip())
        val list = series(server.book("urn:1", "One", server.file("http://books.example:8080/f/1.cbz")))
        open(list, "One.cbz").use { assertArrayEquals(image(0), it.pageBytes(0)) }
        assertTrue(web.asked.all { it.secure && it.auth != null })
    }

    @Test
    fun linksIntoTheUsersNetworkOrToPlainHttpAreNotFollowed() {
        val list = series(
            server.place("Router", "", href = "https://169.254.1.1/"), server.place("Plain", "", href = "http://other.example/"), server.place("Local", "", href = "https://nas.lan/"),
            server.place("File", "", href = "file:///etc/hosts"), server.book("urn:1", "One", server.stream("https://127.0.0.1/{pageNumber}"))
        )
        assertEquals("no web address, no place", listOf("Router", "Plain", "Local", "One"), list.entries.map { it.title })
        val before = web.asked.size
        for (place in places(list)) assertThrows(place.title, WebClient.Refused::class.java) { page(place.ref) }
        assertThrows(IOException::class.java) { open(list, "One.cbz").use { it.pageBytes(0) } }
        assertEquals(before, web.asked.size)
    }

    @Test
    fun aKeyInTheAddressIsWrittenNowhere() {
        // As a Kavita server has it: the key in every path, and as a value in its covers' addresses.
        val key = "0f1e2d3c-4b5a-6978"
        val kavita = FakeOpds(web, root = "/api/opds/$key")
        serve(kavita.catalog(), kavita.address.secrets)
        val cover = """<link rel="http://opds-spec.org/image" href="/api/image/series-cover?seriesId=1&amp;apiKey=$key"/>"""
        val image = "${kavita.root}/image?libraryId=1&seriesId=1&volumeId=2&chapterId=3&pageNumber={pageNumber}"
        val file = "${kavita.root}/series/1/download/One.cbz"
        kavita.feed("", "Kavita", kavita.place("Libraries", "/libraries"))
        kavita.feed("/libraries", "Libraries", kavita.place("Series", "/series/1", more = cover))
        val links = """<link rel="next" href="${kavita.root}/series/1?pageNumber=2"/><link rel="http://opds-spec.org/facet" title="F" href="${kavita.root}/series/1?f=1"/>"""
        kavita.feed("/series/1", "Series", kavita.book("5", "One", kavita.file(file, "application/x-cbz"), kavita.stream(image, 9)), links = links)
        web.on("books.example", "${kavita.root}/image") { MockResponse().setBody(Buffer().write(image(it.requestUrl!!.queryParameter("pageNumber")!!.toInt()))) }
        web.file("books.example", file, zip(9), ranges = false)
        val libraries = page(refTo(page(first), "Libraries"))
        val list = page(refTo(libraries, "Series"))
        open(list, "One.cbz").use { assertArrayEquals(image(8), it.pageBytes(8)) }
        // Its pages are asked for without telling the server they were read.
        assertEquals("${image.replace("{pageNumber}", "8")}&saveProgress=false", web.paths("books.example").last { "/image?" in it })
        assertTrue(places(libraries).single().cover!!.endsWith("apiKey=$key"))
        // Refs go into the screen's saved state, folders into a file.
        val folder = list.folder!!
        val refs = places(libraries).map { it.ref } + listOf(list.next!!, list.facets.single().ref, folder.ref!!, folder.key)
        assertTrue("$refs", refs.none { key in it })
        val kept = storeDir.walkTopDown().filter { it.isFile }.joinToString { it.readText() }
        assertTrue(kept, "One.cbz" in kept && key !in kept)
        assertFalse(key in assertThrows(IOException::class.java) { page(list.next) }.toString())
        // The key changed, the books kept go on under the new one, in the folder their history names.
        val renewed = FakeOpds(web, root = "/api/opds/ffffffff-4b5a-6978")
        val now = CatalogStore(storeDir, renewed.address.secrets).get(folder.key)!!
        assertTrue(now.books.single().original!!.contains("/api/opds/ffffffff-4b5a-6978/"))
        assertEquals(folder.key, renewed.catalog().use { it.keyOf(folder.ref) })
    }

    @Test
    fun aRefusedSignInIsTriedOnce() {
        web.status("books.example", "/opds", 401, "WWW-Authenticate" to "Basic")
        serve()
        fun refusal() = assertThrows(RemoteException::class.java) { page(first) }.let { it.reason to it.lasting }
        repeat(3) { assertEquals(RemoteException.Reason.NO_GUEST to true, refusal()) }
        assertEquals(1, web.asked.size)
        share!!.close()
        serve(server.catalog("ann", "wrong"))
        repeat(3) { assertEquals(RemoteException.Reason.DENIED to true, refusal()) }
        assertEquals(2, web.asked.size)
        Remotes.retry(CatalogShare.ID)
        refusal()
        assertEquals(3, web.asked.size)
        // Another server turning a file down says nothing of the sign-in.
        server.feed("", "Books", server.book("urn:1", "One", server.file(web.https("cdn.example", "/1.cbz").toString())))
        web.status("cdn.example", "/1.cbz", 401)
        Remotes.retry(CatalogShare.ID)
        val list = page(first)
        assertFalse(assertThrows(RemoteException::class.java) { open(list, "One.cbz") }.lasting)
        page(first)
    }

    @Test
    fun anAnswerThatIsNoFeedOrTooLongFails() {
        serve()
        web.text("books.example", "/opds", "<!DOCTYPE html><html><body>Sign in</body></html>", "text/html")
        assertThrows(NotOpds::class.java) { page(first) }
        web.text("books.example", "/opds", "just text")
        assertThrows(NotOpds::class.java) { page(first) }
        val long = server.document("Books", "<entry><title>${"x".repeat(1 shl 20)}</title></entry>".repeat(9))
        web.on("books.example", "/opds") { MockResponse().setChunkedBody(long, 1 shl 16) }
        assertThrows(WebClient.TooLong::class.java) { page(first) }
        web.on("books.example", "/opds") { MockResponse().setHeader("Content-Encoding", "gzip").setBody(FakeWeb.gzip(long.toByteArray())) }
        assertThrows("counted unpacked", WebClient.TooLong::class.java) { page(first) }
    }

    @Test
    fun relativeAddressesGoByWhereTheFeedWasFound() {
        val feed = server.document("Books", server.book("urn:1", "One", server.file("f/1.cbz")))
        web.moved("books.example", "/opds", web.https("books.example", "/v2/catalog/"))
        web.text("books.example", "/v2/catalog/", "\uFEFF$feed")
        serve()
        assertEquals(web.https("books.example", "/v2/catalog/f/1.cbz").toString(), page(first).folder!!.books.single().original)
        web.text("books.example", "/v2/catalog/", feed.replace("<feed ", "<feed xml:base=\"/files/\" "))
        assertEquals(web.https("books.example", "/files/f/1.cbz").toString(), page(first).folder!!.books.single().original)
    }

    @Test
    fun onlyTheAddressEnteredMayLeadIntoTheUsersNetwork() {
        web.close()
        // Every name leads to this machine, now counted as the user's network: as a home server on a public name does.
        FakeWeb(realAddresses = true).use { home ->
            val books = FakeOpds(home)
            books.feed("", "Home", books.book("urn:1", "One", books.file(home.https("cdn.example", "/1.cbz").toString())))
            home.file("cdn.example", "/1.cbz", zip())
            serve(books.catalog())
            val list = page(first)
            assertEquals("Home", list.title)
            assertThrows(IOException::class.java) { open(list, "One.cbz") }
            assertTrue(home.asked.none { it.host == "cdn.example" })
            share!!.close()
            share = null
        }
    }

    @Test
    fun plainHttpReachesTheUsersOwnNetwork() {
        val address = (OpdsAddress.parse(web.http("nas.lan", "/opds").toString()) as OpdsAddress.Parsed.Valid).address
        val nas = FakeOpds(web, host = "nas.lan")
        nas.feed("", "Nas", nas.book("urn:1", "One", nas.file("/1.cbz")))
        serve(nas.catalog("ann", "secret", at = address))
        assertEquals("Nas", page(first).title)
        assertFalse(web.asked.single().secure)
    }
}
