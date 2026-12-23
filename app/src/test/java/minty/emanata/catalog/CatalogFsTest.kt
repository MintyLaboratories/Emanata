package minty.emanata.catalog

import android.app.Application
import minty.emanata.catalog.CatalogShare.Companion.path
import minty.emanata.data.BookIds
import minty.emanata.net.ChangeRefused
import minty.emanata.net.FakeWeb
import minty.emanata.net.NetPolicy
import minty.emanata.net.OpdsAddress
import minty.emanata.net.RemoteCache
import minty.emanata.net.RemoteException
import minty.emanata.net.RemoteFile
import minty.emanata.net.Remotes
import minty.emanata.net.Share
import minty.emanata.reader.BookFactsReader
import minty.emanata.reader.ExtractingReader
import minty.emanata.reader.Fixtures
import minty.emanata.reader.Fixtures.entry
import minty.emanata.reader.PageSource
import minty.emanata.reader.PageSources
import minty.emanata.reader.SevenZipReader
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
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
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import kotlin.random.Random

/** Books of an online catalog as files of a share: what is asked of the server, and what never is. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CatalogFsTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val web = FakeWeb()
    private val catalog = FakeCatalog(web)
    private lateinit var share: CatalogShare
    private lateinit var cacheDir: File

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

    /** Page [i] of a book: an image's first bytes and [bytes] more. */
    private fun image(i: Int, bytes: Int = 200_000) = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), i.toByte()) + Random(i).nextBytes(bytes)

    private fun zip(pages: Int, from: Int = 0) = Fixtures.zipBytes(*Array(pages) { entry("p%02d.jpg".format(it), image(from + it)) })

    private val pdf = "%PDF-1.4 ".toByteArray() + Random(99).nextBytes(500_000)

    private fun url(path: String, host: String = "books.example") = web.https(host, path).toString()

    /** Keeps folder `f` of [books] as if just listed. */
    private fun keep(vararg books: CatalogBook, follows: Follows = Follows.BY_NAME) = share.store.put(CatalogFolder("f", "Folder", books.toList(), follows))

    private fun remote(name: String) = Remotes.file(path("f", name)) as RemoteFile

    private fun open(name: String): PageSource = PageSources.open(remote(name), "UTF-8", cacheDir)

    private fun asked(path: String) = web.asked.count { it.path == path }

    private fun reasonOf(block: () -> Unit) = assertThrows(RemoteException::class.java) { block() }

    private val each get() = BookPages.Each(url("/p/") + "{pageNumber}", "jpg", 4)

    private fun servePages(count: Int = 4, from: Int = 0) = repeat(count) { i -> web.file("books.example", "/p/$i", image(from + i)) }

    @Test
    fun aPdfWithAZipOfItsPagesIsReadPageByPageAndNeverFetched() {
        val pages = zip(12)
        web.moved("books.example", "/a_pages.zip", web.https("node.example", "/1/a_pages.zip"))
        web.file("node.example", "/1/a_pages.zip", pages)
        web.file("books.example", "/a.pdf", pdf)
        keep(CatalogBook("a.pdf", "A", "a", url("/a.pdf"), size = pdf.size.toLong(), pages = BookPages.Zip(url("/a_pages.zip"), pages.size.toLong(), 12)))
        open("a.pdf").use { source ->
            assertEquals(12, source.pageCount)
            assertFalse("sizes are learned as pages load", source.cheapSizes)
            assertArrayEquals(image(3), source.pageBytes(3))
        }
        // Of the PDF only its two ends are read, for its Book ID.
        assertEquals(listOf("bytes=0-65535", "bytes=${pdf.size - 32768}-${pdf.size - 1}"), web.asked.filter { it.path == "/a.pdf" }.map { it.range })
        // Redirected once; then its first bytes, its directory and the page come from the node.
        assertEquals(1, asked("/a_pages.zip"))
        assertTrue(web.asked.toString(), web.paths("node.example").size <= 4)
        // Opened again, it is asked for at the node at once.
        open("a.pdf").close()
        assertEquals(1, asked("/a_pages.zip"))
    }

    @Test
    fun aZipIsReadInPlaceRatherThanFromItsPages() {
        web.file("books.example", "/a.cbz", zip(5))
        web.file("books.example", "/a_pages.zip", zip(5, from = 50))
        keep(CatalogBook("a.cbz", "A", "a", url("/a.cbz"), pages = BookPages.Zip(url("/a_pages.zip"), -1, 5)))
        open("a.cbz").use {
            assertArrayEquals(image(2), it.pageBytes(2))
            assertFalse(it.cheapSizes)
        }
        assertEquals(0, asked("/a_pages.zip"))
        // Its names are its own, so its pages can be told apart.
        assertEquals(5, PageSources.pageKeys(remote("a.cbz"), "UTF-8", cacheDir)!!.size)
    }

    @Test
    fun aCopyInTheCacheComesFirst() {
        web.file("books.example", "/a.cbz", zip(3))
        keep(CatalogBook("a.cbz", "A", "a", url("/a.cbz"), pages = each))
        RemoteCache.fetch(remote("a.cbz"), cacheDir)
        web.asked.clear()
        open("a.cbz").use { assertArrayEquals(image(1), it.pageBytes(1)) }
        assertEquals(emptyList<Any>(), web.asked)
    }

    @Test
    fun aFileTheUserMayNotDownloadIsReadFromItsPages() {
        servePages()
        val codes = listOf(401, 403, 404)
        for (code in codes) web.status("books.example", "/$code.cbz", code)
        keep(*codes.map { CatalogBook("$it.cbz", "A", "id-$it", url("/$it.cbz"), pages = each.copy(template = each.template + "?w={maxWidth}")) }.toTypedArray())
        for ((i, code) in codes.withIndex()) {
            val id = BookIds.of(remote("$code.cbz"))
            open("$code.cbz").use {
                assertEquals(4, it.pageCount)
                assertArrayEquals(image(i), it.pageBytes(i))
            }
            assertEquals("the same each time", id, BookIds.of(remote("$code.cbz")))
        }
        assertTrue(web.asked.toString(), web.asked.any { it.path == "/p/0?w=8192" })
        assertFalse("the catalog itself still answers", Remotes.unreachable(CatalogShare.ID))
    }

    @Test
    fun aServerSendingFilesOnlyWholeIsAskedForOneFileAndThenOnlyForPages() {
        for (name in listOf("a", "b")) web.file("books.example", "/$name.cbz", zip(4), ranges = false)
        servePages(from = 20)
        val books = listOf("a", "b").map { CatalogBook("$it.cbz", it, "id-$it", url("/$it.cbz"), pages = each) }
        keep(*books.toTypedArray())
        for (b in books) open(b.name).use { assertArrayEquals(image(21), it.pageBytes(1)) }
        assertEquals(1, asked("/a.cbz"))
        assertEquals(0, asked("/b.cbz"))
        assertNotEquals(BookIds.of(remote("a.cbz")), BookIds.of(remote("b.cbz")))
    }

    @Test
    fun aServerElsewhereWithoutRangeSaysNothingOfOtherBooks() {
        web.file("node.example", "/a.cbz", zip(4), ranges = false)
        web.file("node.example", "/b.cbz", zip(4))
        keep(*listOf("a", "b").map { CatalogBook("$it.cbz", it, it, url("/$it.cbz", "node.example")) }.toTypedArray())
        assertFalse(Remotes.seekable(path("f", "a.cbz")))
        assertTrue(Remotes.seekable(path("f", "b.cbz")))
    }

    @Test
    fun aPageFetchedOnceIsNotAskedForAgain() {
        servePages()
        keep(CatalogBook("a.cbr", "A", "a", pages = each))
        repeat(2) { open("a.cbr").use { source -> for (i in 0 until 3) source.pageBytes(i) } }
        assertEquals(listOf("/p/0", "/p/1", "/p/2"), web.asked.map { it.path })
    }

    @Test
    fun pagesServedAndPagesUnpackedOfOneBookAreKeptApart() {
        servePages(from = 40)
        keep(CatalogBook("a.cbr", "A", "a", pages = each))
        // A solid archive unpacked into the same book's folder, its files named by their entries' places.
        val solid = Fixtures.solidSevenZip(File(tmp.root, "s.7z"), entry("notes.txt"), entry("1.jpg", image(1)), entry("2.jpg", image(2)))
        val dir = RemoteCache.pagesOf(remote("a.cbr"), cacheDir)
        ExtractingReader(SevenZipReader(solid), dir).use { r -> r.read(r.entries[1]) { it.readBytes() } }
        open("a.cbr").use { source -> for (i in 0 until 4) assertArrayEquals("page $i", image(40 + i), source.pageBytes(i)) }
        ExtractingReader(SevenZipReader(solid), dir).use { r -> assertArrayEquals(image(2), r.read(r.entries[2]) { it.readBytes() }) }
        RemoteCache.release(dir, cacheDir)
    }

    @Test
    fun booksKeptAreKnownWithoutARequest() {
        keep(*Array(50) { CatalogBook("%02d.cbz".format(it), "Book $it", "$it", url("/$it.cbz"), size = 1000L + it) })
        for (i in 0 until 50) assertEquals(1000L + i, Remotes.stat(path("f", "%02d.cbz".format(i)))!!.size)
        assertEquals(50, Remotes.list("/net/${CatalogShare.ID}/f").size)
        assertNull(Remotes.stat(path("f", "50.cbz")))
        assertEquals(emptyList<Any>(), web.asked)
    }

    @Test
    fun aFolderNotKeptIsAskedForOnceWhenItsKeyTellsWhere() {
        web.text("books.example", "/list/g", "")
        catalog.folders["g"] = CatalogFolder("g", "G", listOf(CatalogBook("a.cbz", "A", "a", size = 10)), Follows.BY_NAME)
        repeat(2) { assertEquals(10L, Remotes.stat(path("g", "a.cbz"))!!.size) }
        assertEquals(1, web.asked.size)
        catalog.keysTell = false
        assertNull(Remotes.stat(path("h", "a.cbz")))
        assertEquals(1, web.asked.size)
    }

    @Test
    fun aStreamedBookAndItsDownloadedCopyAreOneBook() {
        web.file("books.example", "/a.pdf", pdf)
        web.file("books.example", "/a_pages.zip", zip(2))
        keep(CatalogBook("a.pdf", "A", "a", url("/a.pdf"), pages = BookPages.Zip(url("/a_pages.zip"), -1, 2)))
        val copy = File(tmp.root, "copy.pdf").apply { writeBytes(pdf) }
        assertEquals(BookIds.of(copy), BookIds.of(remote("a.pdf")))
    }

    @Test
    fun aListedSizeIsNotReliedOnUntilTheServerTellsIt() {
        val bytes = Fixtures.tarBytes(entry("1.jpg", image(1)))
        web.file("books.example", "/a.cbt", bytes, ranges = false)
        val book = CatalogBook("a.cbt", "A", "a", url("/a.cbt"), about = 5)
        keep(book)
        val before = Remotes.stat(path("f", "a.cbt"))!!
        assertEquals(-1L to 5L, before.size to before.about)
        assertEquals(bytes.size.toLong(), RemoteCache.fetch(remote("a.cbt"), cacheDir).length())
        assertEquals(bytes.size.toLong(), Remotes.stat(path("f", "a.cbt"))!!.size)
        // The copy counts as whole: nothing is fetched again.
        web.asked.clear()
        assertNotNull(RemoteCache.cached(remote("a.cbt"), cacheDir))
        RemoteCache.fetch(remote("a.cbt"), cacheDir)
        assertEquals(emptyList<Any>(), web.asked)
        // Listed again the same, it is still known.
        keep(book)
        assertEquals(bytes.size.toLong(), Remotes.stat(path("f", "a.cbt"))!!.size)
    }

    @Test
    fun aFileOfUnknownLengthIsNotCutAtItsListedSize() {
        web.on("books.example", "/a.cbt") { MockResponse().setChunkedBody(Buffer().write(ByteArray(200_000)), 4096) }
        keep(CatalogBook("a.cbt", "A", "a", url("/a.cbt"), about = 100_000))
        assertThrows(IOException::class.java) { RemoteCache.fetch(remote("a.cbt"), cacheDir) }
        assertEquals(0, RemoteCache.dirIn(cacheDir).list().orEmpty().size)
    }

    @Test
    fun aBookWithoutAListedSizeIsReadForItsIdOnce() {
        web.file("books.example", "/a.cbz", zip(3))
        keep(CatalogBook("a.cbz", "A", "a", url("/a.cbz")))
        val id = BookIds.of(remote("a.cbz"))
        web.asked.clear()
        assertEquals(id, BookIds.of(remote("a.cbz")))
        assertEquals(emptyList<Any>(), web.asked)
    }

    @Test
    fun nothingInACatalogCanBeChanged() {
        keep(CatalogBook("a.cbz", "A", "a", url("/a.cbz")))
        val a = path("f", "a.cbz")
        val b = path("f", "b.cbz")
        val changes = listOf<() -> Unit>(
            { Remotes.mkdir("/net/${CatalogShare.ID}/g") }, { Remotes.delete(a) }, { Remotes.remove(a) }, { Remotes.rename(a, b) },
            { Remotes.create(b, ByteArrayInputStream(ByteArray(1)), 1) }
        )
        for (change in changes) assertEquals(ChangeRefused.Why.READ_ONLY, assertThrows(ChangeRefused::class.java) { change() }.why)
    }

    @Test
    fun booksFollowAsTheirListSays() {
        val books = arrayOf("b", "a", "c").map { CatalogBook("$it.cbz", it, it, closed = if (it == "c") Closed.LENDING else null) }.toTypedArray()
        val a = path("f", "a.cbz")
        keep(*books, follows = Follows.AS_LISTED)
        assertEquals(listOf(path("f", "b.cbz"), a), Remotes.siblings(a))
        keep(*books, follows = Follows.NOTHING)
        assertEquals(listOf(a), Remotes.siblings(a))
        keep(*books, follows = Follows.BY_NAME)
        assertNull(Remotes.siblings(a))
    }

    @Test
    fun aClosedBookFailsAloneAndUnasked() {
        keep(CatalogBook("a.cbz", "A", "a", url("/a.cbz"), closed = Closed.LENDING), CatalogBook("b.cbz", "B", "b", url("/b.cbz"), size = 1))
        val e = reasonOf { Remotes.open(path("f", "a.cbz")) }
        assertEquals(RemoteException.Reason.DENIED to false, e.reason to e.lasting)
        assertEquals(emptyList<Any>(), web.asked)
        assertNotNull(Remotes.stat(path("f", "b.cbz")))
    }

    @Test
    fun aFailingNodeFailsItsBookOnly() {
        web.status("node.example", "/a.cbz", 503)
        web.file("books.example", "/b.cbz", zip(1))
        keep(CatalogBook("a.cbz", "A", "a", url("/a.cbz", "node.example")), CatalogBook("b.cbz", "B", "b", url("/b.cbz")))
        assertEquals(RemoteException.Reason.UNREACHABLE, reasonOf { Remotes.open(path("f", "a.cbz")) }.reason)
        Remotes.open(path("f", "b.cbz")).close()
        web.status("books.example", "/b.cbz", 503)
        reasonOf { Remotes.open(path("f", "b.cbz")) }
        assertTrue("its own server failing is the catalog's trouble", Remotes.unreachable(CatalogShare.ID))
    }

    @Test
    fun underNoneNothingIsAskedOnAMeteredConnection() {
        servePages()
        web.file("books.example", "/a.cbz", zip(2))
        keep(CatalogBook("e.cbr", "E", "e", pages = each), CatalogBook("a.cbz", "A", "a", url("/a.cbz")))
        val pages = open("e.cbr")
        val file = Remotes.open(path("f", "a.cbz"))
        web.asked.clear()
        NetPolicy.rules = NetPolicy.rules.copy(meteredNone = true)
        CatalogShare.metered(true)
        val requests = mapOf<String, () -> Unit>(
            "list" to { Remotes.catalog(CatalogShare.ID) { it.page("g") } },
            "open" to { Remotes.open(path("f", "a.cbz")) },
            "read" to { file.read(150_000, ByteArray(10), 0, 10) },
            "pages" to { Remotes.pages(path("f", "e.cbr")) },
            "page" to { pages.pageBytes(1) }
        )
        for ((what, request) in requests) assertEquals(what, RemoteException.Reason.METERED, reasonOf(request).reason)
        assertEquals(emptyList<Any>(), web.asked)
        pages.close()
        file.close()
    }

    @Test
    fun aCatalogWhoseAddressIsLostIsNotAskedUntilItIsEntered() {
        val lost = Share("o1", "Books", OpdsAddress(true, "books.example", 443, null), "", "")
        Remotes.serve(listOf(lost)) { throw AssertionError("connected") }
        for (call in listOf<() -> Unit>({ Remotes.stat("/net/o1/f/a.cbz") }, { Remotes.catalog("o1") { it.page("top") } })) {
            val e = reasonOf(call)
            assertEquals(RemoteException.Reason.DENIED to true, e.reason to e.lasting)
        }
    }

    @Test
    fun factsComeFromTheListAlone() {
        keep(CatalogBook("a.pdf", "A", "a", url("/a.pdf"), pages = BookPages.Zip(url("/z"), -1, 24)), CatalogBook("b.pdf", "B", "b", url("/b.pdf")))
        assertEquals(24, BookFactsReader.read(remote("a.pdf"), "UTF-8", cacheDir).pages)
        assertThrows(IOException::class.java) { BookFactsReader.read(remote("b.pdf"), "UTF-8", cacheDir) }
        assertNull(PageSources.pageKeys(remote("a.pdf"), "UTF-8", cacheDir))
        assertEquals(emptyList<Any>(), web.asked)
    }

    @Test
    fun aCoverIsMadeFromThePagesWithoutFetchingThePdf() {
        web.file("books.example", "/z", zip(5))
        keep(CatalogBook("a.pdf", "A", "a", url("/a.pdf"), pages = BookPages.Zip(url("/z"), -1, 5)))
        PageSources.openCover(remote("a.pdf"), "UTF-8", cacheDir).use {
            assertEquals(1, it.pageCount)
            assertArrayEquals(image(0), it.pageBytes(0))
        }
        val before = asked("/a.pdf")
        // Without pages of its own it has none.
        keep(CatalogBook("b.pdf", "B", "b", url("/a.pdf"), about = 1))
        assertThrows(IOException::class.java) { PageSources.openCover(remote("b.pdf"), "UTF-8", cacheDir) }
        assertEquals(before, asked("/a.pdf"))
    }
}
