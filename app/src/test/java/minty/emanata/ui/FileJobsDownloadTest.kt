package minty.emanata.ui

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import minty.emanata.catalog.BookPages
import minty.emanata.catalog.Catalog
import minty.emanata.catalog.CatalogBook
import minty.emanata.catalog.CatalogFolder
import minty.emanata.catalog.CatalogShare
import minty.emanata.catalog.CatalogStore
import minty.emanata.catalog.FakeArchive
import minty.emanata.catalog.FakeCatalog
import minty.emanata.catalog.Follows
import minty.emanata.data.BookIds
import minty.emanata.data.BookRef
import minty.emanata.data.Bookmark
import minty.emanata.data.HistoryItem
import minty.emanata.data.Library
import minty.emanata.data.Prefs
import minty.emanata.files.FileClipboard
import minty.emanata.files.FileProblem
import minty.emanata.files.FileWork
import minty.emanata.files.Node
import minty.emanata.net.ChangeRefused
import minty.emanata.net.FakeWeb
import minty.emanata.net.RemoteException
import minty.emanata.net.RemoteFile
import minty.emanata.net.Remotes
import minty.emanata.reader.Fixtures
import minty.emanata.reader.Fixtures.entry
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
import kotlin.random.Random

/** Books of online catalogs downloaded: the server's own file, whole or not at all, one book with what was read online. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class FileJobsDownloadTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var library: Library
    private lateinit var jobs: FileJobs
    private lateinit var dir: File
    private val web = FakeWeb()
    private var share: CatalogShare? = null

    private class Heard : FileWork.Progress {
        var on = true
        override val alive get() = on
        val reports = ArrayList<Pair<Long, Long>>()

        override fun report(done: Long, total: Long) {
            reports += done to total
        }

        override fun stoppable(can: Boolean) = Unit
        override fun item(name: String, index: Int, count: Int) = Unit
    }

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        context.getSharedPreferences("library", 0).edit().clear().commit()
        library = Library(context)
        jobs = FileJobs(context, library, Prefs(context))
        dir = File(tmp.root, "!Downloaded/Series")
    }

    @After
    fun tearDown() {
        share?.close()
        web.close()
    }

    private fun serve(catalog: Catalog): CatalogShare {
        web.text("books.example", "/list/f", "")
        return CatalogShare(catalog, tmp.newFolder()).also { share = it }
    }

    private fun download(path: String, name: String = File(path).name, replace: Boolean = false, over: Node? = null, heard: Heard = Heard()): FileWork.Outcome =
        jobs.download(FileJobs.Plan(FileClipboard.Item(path, false), name, replace, over), dir.path, heard)

    private fun failure(outcome: FileWork.Outcome) = (outcome as FileWork.Outcome.Failed).error

    private fun image(i: Int) = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), i.toByte()) + Random(i).nextBytes(20_000)

    private fun url(path: String) = web.https("books.example", path).toString()

    /** Folder `f` of one book, `a.cbz` at [bytes], sent whole only, its pages served one by one. */
    private fun streamed(bytes: ByteArray, pages: Int, modified: Long = 0): FakeCatalog {
        web.file("books.example", "/a.cbz", bytes, ranges = false)
        repeat(pages) { i -> web.file("books.example", "/p/$i", image(i)) }
        return FakeCatalog(web).also { catalog ->
            catalog.folders["f"] = CatalogFolder(
                "f", "Folder", listOf(CatalogBook("a.cbz", "A", "urn:a", url("/a.cbz"), modified = modified, pages = BookPages.Each(url("/p/") + "{pageNumber}", "jpg", pages))), Follows.BY_NAME
            )
        }
    }

    @Test
    fun theFileIsTheServersOwnNotItsPages() {
        val archive = FakeArchive(web)
        val pdf = archive.pdf("One.pdf")
        val cbz = archive.cbz("Two.cbz")
        archive.item("item-a", "Item A", pdf, cbz)
        serve(archive.catalog)
        val heard = Heard()
        val done = download(CatalogShare.path("item-a", "One.pdf"), heard = heard) as FileWork.Outcome.Done
        val copy = File(dir, "One.pdf")
        assertArrayEquals(pdf.bytes, copy.readBytes())
        assertEquals(copy.path, done.path)
        assertEquals(FileWork.OnDevice(dir.path, listOf(copy.path)), done.summary!!.onDevice)
        assertEquals(pdf.bytes.size.toLong().let { it to it }, heard.reports.last())
        download(CatalogShare.path("item-a", "Two.cbz"))
        assertArrayEquals(cbz.bytes, File(dir, "Two.cbz").readBytes())
        assertEquals("nothing left beside them", setOf("One.pdf", "Two.cbz"), dir.list()!!.toSet())
        assertTrue(web.asked.none { it.path.endsWith("_jp2.zip") })
    }

    /** Item `item-s`, a scan of 10 leaves whose file, a ZIP here, has 7 of them. */
    private fun scan(archive: FakeArchive) = archive.scan(
        "item-s", Fixtures.zipBytes(*Array(10) { entry("p%02d.jpg".format(it), image(it)) }), 10,
        Fixtures.zipBytes(*listOf(1, 2, 3, 5, 6, 7, 8).map { entry("p%02d.jpg".format(it), image(it)) }.toTypedArray())
    )

    private fun leavesAsked() = web.paths("archive.org").count { it.endsWith("_scandata.xml") }

    @Test
    fun aScansCopyIsReadOnAtTheSamePage() {
        val archive = FakeArchive(web)
        scan(archive)
        archive.scandata("item-s", "scan", List(10) { it to (it !in setOf(0, 4, 9)) })
        serve(archive.catalog)
        val path = CatalogShare.path("item-s", "scan.pdf")
        val id = BookIds.of(Remotes.file(path))
        library.addHistory(HistoryItem(path, "scan.pdf", 6, 10, 1000L, id))
        library.addBookmark(Bookmark(path, "scan.pdf", 2, "", 1000L, id))
        assertTrue(download(path) is FileWork.Outcome.Done)
        assertEquals(setOf(0, 4, 9), library.pageCounts(id)!!.out)
        assertEquals("asked for once", 1, leavesAsked())
        library.countPages(id, 7)
        assertEquals(4, library.pageFor(id))
        assertEquals(listOf(1), library.bookmarksFor(id).map { it.page })
        library.countPages(id, 10)
        assertEquals(6, library.pageFor(id))
        // Known by now.
        assertTrue(download(path, name = "again.pdf") is FileWork.Outcome.Done)
        assertEquals(1, leavesAsked())
    }

    @Test
    fun withoutScanDataTheCopyIsNeverOpenedTooFarOn() {
        val archive = FakeArchive(web)
        scan(archive)
        web.status("archive.org", "/download/item-s/scan_scandata.xml", 404)
        serve(archive.catalog)
        val path = CatalogShare.path("item-s", "scan.pdf")
        val id = BookIds.of(Remotes.file(path))
        library.addHistory(HistoryItem(path, "scan.pdf", 6, 10, 1000L, id))
        assertTrue("downloaded all the same", download(path) is FileWork.Outcome.Done)
        assertNull(library.pageCounts(id)!!.out)
        library.countPages(id, 7)
        assertEquals(3, library.pageFor(id))
    }

    @Test
    fun aConnectionLostMidwayLeavesNothing() {
        val archive = FakeArchive(web)
        val pdf = archive.pdf("One.pdf")
        archive.item("item-a", "Item A", pdf)
        serve(archive.catalog)
        val whole = web.answerOf("node1.archive.org", "/9/items/item-a/One.pdf")
        web.on("node1.archive.org", "/9/items/item-a/One.pdf") { request ->
            if (request.getHeader("Range")!!.startsWith("bytes=0-")) whole(request) else whole(request).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
        }
        assertTrue("${failure(download(CatalogShare.path("item-a", "One.pdf")))}", failure(download(CatalogShare.path("item-a", "One.pdf"))) is RemoteException)
        assertFalse("nor the folders made for it", File(tmp.root, "!Downloaded").exists())
        // In a folder that holds others, they stay.
        dir.mkdirs()
        File(dir, "Other.cbz").writeText("other")
        Remotes.retry(CatalogShare.ID)
        assertTrue(download(CatalogShare.path("item-a", "One.pdf")) is FileWork.Outcome.Failed)
        assertEquals(listOf("Other.cbz"), dir.list()!!.toList())
    }

    @Test
    fun aSizeOtherThanTheArchivesGoesByTheFiles() {
        val archive = FakeArchive(web)
        archive.item("item-a", "Item A", archive.cbz("Two.cbz"))
        val now = archive.cbz("Two.cbz", count = 4).bytes
        archive.serve("item-a", "Two.cbz", now)
        serve(archive.catalog)
        assertTrue(download(CatalogShare.path("item-a", "Two.cbz")) is FileWork.Outcome.Done)
        assertArrayEquals(now, File(dir, "Two.cbz").readBytes())
    }

    @Test
    fun aSizeOnlyListedIsNotReliedOn() {
        val zip = Fixtures.zipBytes(entry("1.jpg", image(1)), entry("2.jpg", image(2)))
        web.file("books.example", "/a.cbz", zip)
        val catalog = FakeCatalog(web)
        catalog.folders["f"] = CatalogFolder("f", "Folder", listOf(CatalogBook("a.cbz", "A", "a", url("/a.cbz"), about = 12)), Follows.BY_NAME)
        serve(catalog)
        assertTrue(download(CatalogShare.path("f", "a.cbz")) is FileWork.Outcome.Done)
        assertArrayEquals(zip, File(dir, "a.cbz").readBytes())
    }

    @Test
    fun aFileReplacedSinceItWasListedIsDownloadedAtOnce() {
        val zip = Fixtures.zipBytes(entry("1.jpg", image(1)), entry("2.jpg", image(2)))
        val sent = mapOf<String, (String) -> Unit>(
            "ranges" to { web.file("books.example", it, zip) },
            "whole" to { web.file("books.example", it, zip, ranges = false) },
            "chunks" to { path -> web.on("books.example", path) { MockResponse().setChunkedBody(Buffer().write(zip), 9000) } }
        )
        val names = sent.keys.flatMap { listOf("$it-longer.cbz", "$it-shorter.cbz") }
        val catalog = FakeCatalog(web)
        catalog.folders["f"] = CatalogFolder("f", "Folder", names.map { CatalogBook(it, it, it, url("/$it"), size = if ("longer" in it) 1_000L else 9_000_000L) }, Follows.BY_NAME)
        serve(catalog)
        for (name in names) {
            sent.getValue(name.substringBefore('-'))("/$name")
            val heard = Heard()
            val outcome = download(CatalogShare.path("f", name), heard = heard)
            assertTrue("$name: $outcome", outcome is FileWork.Outcome.Done)
            assertArrayEquals(name, zip, File(dir, name).readBytes())
            if ("chunks" !in name) assertEquals(name, zip.size.toLong().let { it to it }, heard.reports.last())
        }
    }

    @Test
    fun aFileWhoseLengthIsNotToldIsDownloadedToItsEnd() {
        val zip = Fixtures.zipBytes(entry("1.jpg", image(1)), entry("2.jpg", ByteArray(3_000_000) { it.toByte() }))
        val catalog = FakeCatalog(web)
        catalog.folders["f"] = CatalogFolder("f", "Folder", listOf(CatalogBook("a.cbz", "A", "a", url("/a.cbz"), about = 12)), Follows.BY_NAME)
        serve(catalog)
        web.on("books.example", "/a.cbz") { MockResponse().setChunkedBody(Buffer().write(zip), 9000).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY) }
        assertTrue(download(CatalogShare.path("f", "a.cbz")) is FileWork.Outcome.Failed)
        assertFalse(dir.exists())
        web.on("books.example", "/a.cbz") { MockResponse().setChunkedBody(Buffer().write(zip), 9000) }
        Remotes.retry(CatalogShare.ID)
        assertTrue(download(CatalogShare.path("f", "a.cbz")) is FileWork.Outcome.Done)
        assertArrayEquals(zip, File(dir, "a.cbz").readBytes())
    }

    @Test
    fun replaceKeepsWhatIsThereUntilTheNewOneIsWhole() {
        web.file("books.example", "/a.cbz", image(1), ranges = false)
        val catalog = FakeCatalog(web)
        catalog.folders["f"] = CatalogFolder("f", "Folder", listOf(CatalogBook("a.cbz", "A", "a", url("/a.cbz"))), Follows.BY_NAME)
        serve(catalog)
        dir.mkdirs()
        val there = File(dir, "a.cbz").apply { writeText("old") }
        fun node() = Node("a.cbz", false, there.length(), there.lastModified())
        // Planned as free, but taken by its turn: both stay.
        assertEquals(File(dir, "a (2).cbz").path, (download(CatalogShare.path("f", "a.cbz")) as FileWork.Outcome.Done).path)
        assertEquals("old", there.readText())
        web.on("books.example", "/a.cbz") { MockResponse().setBody(Buffer().write(image(2))).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY) }
        assertTrue(download(CatalogShare.path("f", "a.cbz"), replace = true, over = node()) is FileWork.Outcome.Failed)
        assertEquals("old", there.readText())
        web.file("books.example", "/a.cbz", image(2), ranges = false)
        Remotes.retry(CatalogShare.ID)
        assertTrue(download(CatalogShare.path("f", "a.cbz"), replace = true, over = node()) is FileWork.Outcome.Done)
        assertArrayEquals(image(2), there.readBytes())
    }

    /** As a server sends once a sign-in ran out, or a network that wants one first. */
    @Test
    fun aMessageSentInsteadOfTheBookIsNoBook() {
        val catalog = FakeCatalog(web)
        catalog.folders["f"] = CatalogFolder("f", "Folder", listOf(CatalogBook("a.cbz", "A", "a", url("/a.cbz"))), Follows.BY_NAME)
        serve(catalog)
        dir.mkdirs()
        val there = File(dir, "a.cbz").apply { writeText("old") }
        val pages = listOf(
            "<!DOCTYPE html>\n<html><body>Sign in</body></html>",
            "\uFEFF \r\n<HTML lang=\"en\">" + "x".repeat(200_000),
            "<?xml version=\"1.0\"?>\n<!DOCTYPE html PUBLIC \"-//W3C//DTD XHTML 1.0 Strict//EN\" \"xhtml1-strict.dtd\">\n<html/>",
            "<!-- Portal -->\n<html></html>",
            "<script>location = \"/login\"</script>",
            "{\"error\": \"signed out\"}",
            "Accès refusé",
            ""
        )
        for (page in pages) {
            web.text("books.example", "/a.cbz", page, "text/html")
            Remotes.retry(CatalogShare.ID)
            val failed = download(CatalogShare.path("f", "a.cbz"), replace = true, over = Node("a.cbz", false, there.length(), there.lastModified()))
            assertEquals(page.take(40), FileProblem.Kind.NOT_READ to "a.cbz", (failure(failed) as FileProblem).let { it.kind to it.name })
            assertEquals("old", there.readText())
            assertEquals(listOf("a.cbz"), dir.list()!!.toList())
        }
    }

    /** Books whose first bytes read as a message's would. */
    @Test
    fun aBookThatStartsLikeAMessageIsKept() {
        val catalog = FakeCatalog(web)
        catalog.folders["f"] = CatalogFolder("f", "Folder", listOf(CatalogBook("a.cbt", "A", "a", url("/a.cbt")), CatalogBook("b.pdf", "B", "b", url("/b.pdf"))), Follows.BY_NAME)
        serve(catalog)
        val tar = "{Title} 01.jpg".toByteArray().copyOf(100) + "0000644".toByteArray().copyOf(412) + image(1).copyOf(20_480) + ByteArray(1024)
        val pdf = ("%PDF-1.4\n" + "% <html>\n".repeat(300)).toByteArray()
        for ((name, bytes) in listOf("a.cbt" to tar, "b.pdf" to pdf)) {
            web.file("books.example", "/$name", bytes, ranges = false)
            assertTrue(name, download(CatalogShare.path("f", name)) is FileWork.Outcome.Done)
            assertArrayEquals(name, bytes, File(dir, name).readBytes())
        }
    }

    @Test
    fun aDownloadKeepingBothGoesByTheNameItIsToHave() {
        web.file("books.example", "/a.cbz", image(1), ranges = false)
        val catalog = FakeCatalog(web)
        catalog.folders["f"] = CatalogFolder("f", "Folder", listOf(CatalogBook(".What.cbz", "A", "a", url("/a.cbz"))), Follows.BY_NAME)
        serve(catalog)
        dir.mkdirs()
        File(dir, "What.cbz").writeText("old")
        // Its own name would hide it, and may hold what storage refuses.
        assertEquals(File(dir, "What (2).cbz").path, (download(CatalogShare.path("f", ".What.cbz"), name = "What.cbz") as FileWork.Outcome.Done).path)
    }

    @Test
    fun replacingAsksForTheBookNoMoreOnceItIsWhole() {
        val zip = Fixtures.zipBytes(entry("1.jpg", image(1)))
        val catalog = FakeCatalog(web)
        catalog.folders["f"] = CatalogFolder("f", "Folder", listOf(CatalogBook("a.cbz", "A", "a", url("/a.cbz"))), Follows.BY_NAME)
        serve(catalog)
        dir.mkdirs()
        val there = File(dir, "a.cbz")
        fun asked(replace: Boolean): Int {
            val before = web.asked.count { it.path == "/a.cbz" }
            val over = if (replace) Node("a.cbz", false, there.length(), there.lastModified()) else null
            assertTrue(download(CatalogShare.path("f", "a.cbz"), replace = replace, over = over) is FileWork.Outcome.Done)
            return web.asked.count { it.path == "/a.cbz" } - before
        }
        web.on("books.example", "/a.cbz") { MockResponse().setChunkedBody(Buffer().write(zip), 9000) }
        asked(replace = false)
        // What is known of the book by now, both ask for alike.
        val beside = asked(replace = false)
        there.writeText("old")
        assertEquals(beside, asked(replace = true))
        assertArrayEquals(zip, there.readBytes())
        assertEquals(setOf("a.cbz", "a (2).cbz"), dir.list()!!.toSet())
    }

    @Test
    fun canceledItLeavesNothing() {
        val archive = FakeArchive(web)
        archive.item("item-a", "Item A", archive.pdf("One.pdf"))
        serve(archive.catalog)
        val outcome = download(CatalogShare.path("item-a", "One.pdf"), heard = Heard().apply { on = false })
        assertTrue("$outcome", outcome is FileWork.Outcome.Canceled)
        assertFalse(dir.exists())
    }

    @Test
    fun aBookThatDoesNotFitIsNotStarted() {
        web.file("books.example", "/a.cbz", image(1))
        val catalog = FakeCatalog(web)
        catalog.folders["f"] = CatalogFolder("f", "Folder", listOf(CatalogBook("a.cbz", "A", "a", url("/a.cbz"), about = Long.MAX_VALUE / 2)), Follows.BY_NAME)
        serve(catalog)
        assertEquals(ChangeRefused.Why.DEVICE_FULL, assertThrows(ChangeRefused::class.java) { download(CatalogShare.path("f", "a.cbz")) }.why)
        assertFalse(dir.exists())
        assertEquals(0, web.paths("books.example").count { it == "/a.cbz" })
    }

    @Test
    fun whatWasReadOnlineGoesOnInTheCopyAndOnline() {
        val zip = Fixtures.zipBytes(*Array(8) { entry("p%02d.jpg".format(it), image(it)) })
        val catalog = streamed(zip, pages = 8)
        val store = serve(catalog).store
        val path = CatalogShare.path("f", "a.cbz")
        val online = BookIds.of(Remotes.file(path))
        // Read to page 5, a bookmark on page 2.
        library.addHistory(HistoryItem(path, "a.cbz", 5, 8, 1000L, online))
        library.addBookmark(Bookmark(path, "a.cbz", 2, "", 1000L, online))
        assertTrue(download(path) is FileWork.Outcome.Done)
        val copy = File(dir, "a.cbz")
        val id = BookIds.of(copy)
        assertNotEquals(online, id)
        assertEquals(5, library.pageFor(id))
        assertEquals(copy.path, library.pathOf(id))
        assertEquals(listOf(2), library.bookmarksFor(id).map { it.page })
        assertFalse(library.hasData(online))
        assertEquals(copy.path, BookIds.onDevice(setOf(id))[id])
        // Online it is the same book from now on: listed again, changed at the server, and after the cache was cleared.
        assertEquals(id, BookIds.of(Remotes.file(path)))
        store.put(catalog.folders.getValue("f").let { f -> f.copy(books = f.books.map { it.copy(modified = 99) }) })
        BookIds.clear()
        Remotes.forgetStat(path)
        assertEquals(id, BookIds.of(Remotes.file(path)))
        assertNull(BookIds.standIn(Remotes.file(path) as RemoteFile))
    }

    @Test
    fun aCopyReadBeforeKeepsWhatItHadToo() {
        val zip = Fixtures.zipBytes(*Array(4) { entry("p%02d.jpg".format(it), image(it)) })
        serve(streamed(zip, pages = 6))
        val path = CatalogShare.path("f", "a.cbz")
        val online = BookIds.of(Remotes.file(path))
        library.addHistory(HistoryItem(path, "a.cbz", 1, 6, 1000L, online))
        library.addBookmark(Bookmark(path, "a.cbz", 5, "", 1000L, online))
        library.addBookmark(Bookmark(path, "a.cbz", 3, "", 1000L, online))
        val before = File(tmp.root, "before.cbz").apply { writeBytes(zip) }
        val id = BookIds.of(before)
        library.addHistory(HistoryItem(before.path, "before.cbz", 2, 4, 900L, id))
        library.setRead(BookRef(id, before.path), true)
        download(path)
        assertEquals("the page further on", 2, library.pageFor(id))
        assertTrue(library.isRead(id))
        assertEquals("a page the file does not have goes", listOf(3), library.bookmarksFor(id).map { it.page })
    }

    @Test
    fun aBookReadInPlaceIsTheSameBookAnyway() {
        val zip = Fixtures.zipBytes(entry("1.jpg", image(1)), entry("2.jpg", image(2)))
        web.file("books.example", "/a.cbz", zip)
        val catalog = FakeCatalog(web)
        catalog.folders["f"] = CatalogFolder("f", "Folder", listOf(CatalogBook("a.cbz", "A", "a", url("/a.cbz"))), Follows.BY_NAME)
        serve(catalog)
        val path = CatalogShare.path("f", "a.cbz")
        val online = BookIds.of(Remotes.file(path))
        library.addHistory(HistoryItem(path, "a.cbz", 1, 2, 1000L, online))
        download(path)
        assertEquals(online, BookIds.of(File(dir, "a.cbz")))
        assertEquals("History leads to the copy", File(dir, "a.cbz").path, library.pathOf(online))
    }

    @Test
    fun theFilesOwnIdIsKeptOnlyForTheSameBook() {
        val store = CatalogStore(tmp.newFolder())
        val book = CatalogBook("a.cbz", "A", "urn:a", url("/a.cbz"), pages = BookPages.Each(url("/p/{pageNumber}"), "jpg", 3))
        store.put(CatalogFolder("f", "F", listOf(book), Follows.BY_NAME))
        store.copied("f", "a.cbz", minty.emanata.data.BookId(77))
        assertEquals(minty.emanata.data.BookId(77).hex, store.get("f")!!.books.single().fileId)
        store.put(CatalogFolder("f", "F", listOf(book.copy(identity = "urn:b")), Follows.BY_NAME))
        assertNull(store.get("f")!!.books.single().fileId)
    }
}
