package minty.emanata.catalog

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import minty.emanata.catalog.CatalogShare.Companion.path
import minty.emanata.data.BookFactsCache
import minty.emanata.data.BookIds
import minty.emanata.data.Presence
import minty.emanata.data.PresenceCheck
import minty.emanata.data.ReadingDirection
import minty.emanata.net.ChangeRefused
import minty.emanata.net.FakeWeb
import minty.emanata.net.NetPolicy
import minty.emanata.net.OpdsAddress
import minty.emanata.net.RemoteCache
import minty.emanata.net.RemoteException
import minty.emanata.net.RemoteFile
import minty.emanata.net.Remotes
import minty.emanata.net.Share
import minty.emanata.reader.BookDirection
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
        assertEquals(RemoteException.Reason.UNLISTED, reasonOf { Remotes.stat(path("h", "a.cbz")) }.reason)
        assertEquals(1, web.asked.size)
    }

    /** Lists folder `f` of [books] anew, as a list of books whose key does not tell where it is. */
    private fun relist(vararg books: CatalogBook, follows: Follows = Follows.NOTHING): List<String> {
        catalog.keysTell = false
        web.text("books.example", "/list/f", "")
        catalog.folders["f"] = CatalogFolder("f", "Folder", books.toList(), follows, ref = "f")
        return Remotes.catalog(CatalogShare.ID) { it.page("f") }.folder!!.books.map { it.name }
    }

    private fun reads(name: String, page: ByteArray) = open(name).use { assertArrayEquals(name, page, it.pageBytes(0)) }

    @Test
    fun aBookItsListNamesNoMoreIsStillThere() {
        for (i in 1..3) web.file("books.example", "/$i.cbz", zip(2, from = 10 * i))
        val books = (1..3).map { CatalogBook("B$it.cbz", "B$it", "urn:$it", url("/$it.cbz")) }
        relist(books[0], books[1])
        val seen = Remotes.stat(path("f", "B1.cbz"))!!
        assertEquals(listOf("B2.cbz", "B3.cbz"), relist(books[1], books[2]))
        assertEquals(seen, Remotes.stat(path("f", "B1.cbz")))
        val check = PresenceCheck(PresenceCheck.LiveWorld, PresenceCheck.Memo())
        // The list just read says nothing of it either.
        assertEquals(listOf("B2.cbz", "B3.cbz"), Remotes.list("/net/${CatalogShare.ID}/f").map { it.name })
        assertFalse(check.quick(path("f", "B1.cbz")).missing)
        assertEquals(Presence.PRESENT, check.stat(path("f", "B1.cbz")).presence)
        reads("B1.cbz", image(10))
        assertEquals(listOf("B1.cbz"), CatalogStore(File(tmp.root, "store")).get("f")!!.past.map { it.name })
        // Listed again, it is as the others.
        relist(books[0])
        assertEquals(listOf("B1.cbz") to setOf("B2.cbz", "B3.cbz"), share.store.get("f")!!.let { f -> f.books.map { it.name } to f.past.map { it.name }.toSet() })
        // A folder that is the place its books lie in tells what is gone.
        catalog.keysTell = true
        Remotes.catalog(CatalogShare.ID) { it.page("f") }
        assertNull(Remotes.stat(path("f", "B2.cbz")))
        assertTrue(check.stat(path("f", "B2.cbz")).missing)
    }

    @Test
    fun aBookOfAListNotKeptIsNotCalledMissing() {
        relist(CatalogBook("B1.cbz", "B1", "urn:1", url("/1.cbz")))
        val check = PresenceCheck(PresenceCheck.LiveWorld, PresenceCheck.Memo())
        for (gone in listOf(path("f", "B2.cbz"), path("g", "B1.cbz"))) {
            val found = check.stat(gone)
            assertEquals(Presence.UNREACHABLE to false, found.presence to found.missing)
            assertEquals(RemoteException.Reason.UNLISTED, reasonOf { open(gone.substringAfterLast('/').takeIf { "/f/" in gone } ?: "B2.cbz") }.reason)
        }
        assertFalse("the catalog itself is fine", Remotes.unreachable(CatalogShare.ID))
    }

    @Test
    fun aBooksNameIsNeverGivenToAnother() {
        repeat(4) { i -> web.file("books.example", "/one/$i", image(i)); web.file("books.example", "/two/$i", image(50 + i)) }
        fun volume(of: String) = CatalogBook("Volume 1.cbz", "Volume 1", "urn:$of", modified = 7, pages = BookPages.Each(url("/$of/") + "{pageNumber}", "jpg", 4))
        assertEquals(listOf("Volume 1.cbz"), relist(volume("one")))
        val id = BookIds.of(remote("Volume 1.cbz"))
        reads("Volume 1.cbz", image(0))
        relist(CatalogBook("Other.cbz", "Other", "urn:3"))
        val second = relist(volume("two")).single()
        assertNotEquals("Volume 1.cbz", second)
        assertNotEquals(id, BookIds.of(remote(second)))
        reads(second, image(50))
        reads("Volume 1.cbz", image(0))
        assertEquals(id, BookIds.of(remote("Volume 1.cbz")))
    }

    @Test
    fun namesOfForgottenBooksAreNotGivenOutAgain() {
        val many = Array(CatalogStore.MAX_PAST + 1) { CatalogBook("B$it.cbz", "B$it", "urn:$it") }
        relist(*many)
        relist(CatalogBook("Other.cbz", "Other", "urn:other"))
        assertEquals(CatalogStore.MAX_PAST, share.store.get("f")!!.past.size)
        val forgotten = many.last().name
        assertEquals(RemoteException.Reason.UNLISTED, reasonOf { Remotes.stat(path("f", forgotten)) }.reason)
        // Nor once some of those known are listed again.
        relist(*many.take(10).toTypedArray())
        assertNotEquals(forgotten, relist(CatalogBook(forgotten, "B", "urn:new")).single())
    }

    /** The app started anew: what was found out of the catalog's server is forgotten, what is kept of its books is not. */
    private fun startAnew() {
        share.close()
        share = CatalogShare(FakeCatalog(web).also { it.keysTell = catalog.keysTell }, File(tmp.root, "store"))
    }

    @Test
    fun aPassingRefusalGivesABookNoLastingId() {
        servePages(from = 30)
        val file = zip(4)
        BookIds.init(ApplicationProvider.getApplicationContext())
        try {
            keep(CatalogBook("a.cbz", "A", "a", url("/a.cbz"), pages = each))
            for (code in listOf(401, 403, 404)) {
                web.file("books.example", "/a.cbz", file)
                startAnew()
                val real = BookIds.of(remote("a.cbz"))
                BookIds.clear()
                startAnew()
                web.status("books.example", "/a.cbz", code)
                val meanwhile = BookIds.of(remote("a.cbz"))
                assertEquals(BookIds.standIn(remote("a.cbz")), meanwhile)
                assertEquals("known by it for now", meanwhile, BookIds.last(path("f", "a.cbz")))
                web.asked.clear()
                assertEquals(meanwhile, BookIds.of(remote("a.cbz")))
                assertEquals("refused a moment ago", 0, asked("/a.cbz"))
                // Answering again, it is found out at once when the user retries, else a little later or after a start.
                web.file("books.example", "/a.cbz", file)
                if (code == 404) startAnew() else Remotes.retry(CatalogShare.ID)
                assertEquals("after $code", real, BookIds.of(remote("a.cbz")))
                // Refused while its list tells another time, it stays the book it was.
                web.status("books.example", "/a.cbz", code)
                keep(CatalogBook("a.cbz", "A", "a", url("/a.cbz"), modified = code.toLong(), pages = each))
                startAnew()
                assertEquals(real, BookIds.of(remote("a.cbz")))
                BookIds.clear()
            }
        } finally {
            BookIds.close()
        }
    }

    @Test
    fun aRefusedSignInGivesNoId() {
        share.close()
        val signedIn = FakeCatalog(web, "ann", "pw")
        share = CatalogShare(signedIn, File(tmp.root, "store"))
        web.status("books.example", "/a.cbz", 401)
        keep(CatalogBook("a.cbz", "A", "a", url("/a.cbz"), pages = each))
        assertTrue(reasonOf { BookIds.of(remote("a.cbz")) }.lasting)
        signedIn.close()
    }

    @Test
    fun aRefusedBookHasAnIdWhateverOthersOfItsServerTold() {
        servePages()
        web.file("books.example", "/a.cbz", zip(4))
        web.status("books.example", "/b.cbz", 403)
        keep(CatalogBook("a.cbz", "A", "a", url("/a.cbz")), CatalogBook("b.cbz", "B", "b", url("/b.cbz"), pages = each))
        open("a.cbz").close()
        assertEquals(BookIds.standIn(remote("b.cbz")), BookIds.of(remote("b.cbz")))
        reads("b.cbz", image(0))
        assertEquals("asked for once", 1, asked("/b.cbz"))
    }

    @Test
    fun aBookReplacedOnItsServerShowsItsNewPages() {
        fun book(modified: Long) = CatalogBook("a.cbz", "A", "a", url("/a.cbz"), modified = modified, pages = each)
        web.file("books.example", "/a.cbz", zip(4), ranges = false)
        servePages()
        relist(book(1000))
        assertEquals(1000L, Remotes.stat(path("f", "a.cbz"))!!.modified)
        val id = BookIds.of(remote("a.cbz"))
        reads("a.cbz", image(0))
        servePages(from = 60)
        // Listed as before, what is kept is shown.
        relist(book(1000))
        reads("a.cbz", image(0))
        relist(book(2000))
        reads("a.cbz", image(60))
        assertEquals("its place stays", id, BookIds.of(remote("a.cbz")))
        val kept = RemoteCache.pagesIn(cacheDir).walkTopDown().filter { it.isFile }.toList()
        assertEquals("the old pages are gone: $kept", 1, kept.size)
    }

    @Test
    fun pagesOfABookKnownByItsFileStayWhateverItsListSays() {
        // As a server stamping each entry with the time it is asked.
        web.file("books.example", "/a.pdf", pdf)
        servePages()
        for (time in 1L..3L) {
            relist(CatalogBook("a.pdf", "A", "a", url("/a.pdf"), modified = time * 1000, pages = each))
            reads("a.pdf", image(0))
        }
        assertEquals(1, asked("/p/0"))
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
        assertEquals(200_000L, RemoteCache.fetch(remote("a.cbt"), cacheDir).length())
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
        assertEquals(24 to true, BookFactsReader.read(remote("a.pdf"), "UTF-8", cacheDir).let { it.pages to it.listed })
        assertThrows(IOException::class.java) { BookFactsReader.read(remote("b.pdf"), "UTF-8", cacheDir) }
        assertNull(PageSources.pageKeys(remote("a.pdf"), "UTF-8", cacheDir))
        assertEquals(emptyList<Any>(), web.asked)
    }

    @Test
    fun whatAListTellsOfABookNeverStandsForItsCopy() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        BookFactsCache.reset()
        val info = "<ComicInfo><Year>1999</Year><Manga>YesAndRightToLeft</Manga></ComicInfo>".toByteArray()
        val bytes = Fixtures.zipBytes(entry("ComicInfo.xml", info), entry("1.jpg", image(1)), entry("2.jpg", image(2)))
        web.file("books.example", "/a.cbz", bytes)
        keep(CatalogBook("a.cbz", "A", "a", url("/a.cbz"), pages = each))
        val copy = File(tmp.root, "a.cbz").apply { writeBytes(bytes) }
        val id = BookIds.of(remote("a.cbz"))
        assertEquals(id, BookIds.of(copy))
        val facts = BookFactsCache(context)
        facts.put(id, BookFactsReader.read(remote("a.cbz"), "UTF-8", cacheDir))
        assertEquals(4, facts.listed(id)!!.pages)
        assertNull("the copy is still to be read", facts.get(id))
        PageSources.open(copy, "UTF-8", cacheDir).use {
            assertEquals(ReadingDirection.RTL, BookDirection.fromContents(copy, it, facts = facts.get(id)).detected?.direction)
        }
        // Read, the copy tells of both.
        facts.put(id, BookFactsReader.read(copy, "UTF-8", cacheDir))
        facts.put(id, BookFactsReader.read(remote("a.cbz"), "UTF-8", cacheDir))
        for (known in listOf(facts.get(id)!!, facts.listed(id)!!)) assertEquals(1999 to 2, known.year to known.pages)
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

    @Test
    fun aFileReplacedSinceItWasListedIsFetchedWhole() {
        val books = mapOf("longer.cbt" to 300_000, "shorter.cbt" to 100_000)
        for ((name, size) in books) {
            web.file("books.example", "/$name", Fixtures.tarBytes(entry("1.jpg", image(1))), ranges = false)
            keep(CatalogBook(name, name, name, url("/$name")))
            RemoteCache.fetch(remote(name), cacheDir)
            RemoteCache.trim(RemoteCache.dirIn(cacheDir), maxBytes = 0)
            // Its list, kept from then, still tells the size it had.
            val now = Fixtures.tarBytes(entry("1.jpg", image(2, size)))
            web.file("books.example", "/$name", now, ranges = false)
            assertArrayEquals(name, now, RemoteCache.fetch(remote(name), cacheDir).readBytes())
            assertArrayEquals(name, now, RemoteCache.cached(remote(name), cacheDir)!!.readBytes())
        }
    }

    @Test
    fun aFileSentWithoutItsLengthIsFetchedWholeWhateverSizeItHadBefore() {
        for ((name, size) in listOf("longer.cbt" to 100_000L, "shorter.cbt" to 300_000L)) {
            val now = Fixtures.tarBytes(entry("1.jpg", image(1)))
            web.on("books.example", "/$name") { MockResponse().setChunkedBody(Buffer().write(now), 4096) }
            keep(CatalogBook(name, name, name, url("/$name"), size = size))
            assertArrayEquals(name, now, RemoteCache.fetch(remote(name), cacheDir).readBytes())
            assertArrayEquals(name, now, RemoteCache.cached(remote(name), cacheDir)!!.readBytes())
        }
    }
}
