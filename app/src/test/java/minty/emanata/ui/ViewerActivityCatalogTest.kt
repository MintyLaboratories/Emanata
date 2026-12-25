package minty.emanata.ui

import android.app.Application
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Looper
import android.view.View
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import minty.emanata.R
import minty.emanata.catalog.BookPages
import minty.emanata.catalog.CatalogBook
import minty.emanata.catalog.CatalogEntry
import minty.emanata.catalog.CatalogFolder
import minty.emanata.catalog.CatalogShare
import minty.emanata.catalog.Closed
import minty.emanata.catalog.FakeArchive
import minty.emanata.catalog.FakeCatalog
import minty.emanata.catalog.FakeOpds
import minty.emanata.catalog.FeedPage
import minty.emanata.catalog.Follows
import minty.emanata.catalog.OpdsCatalog
import minty.emanata.data.BookId
import minty.emanata.data.BookIds
import minty.emanata.data.BookRef
import minty.emanata.data.Library
import minty.emanata.data.Prefs
import minty.emanata.data.ResumeMode
import minty.emanata.files.FileClipboard
import minty.emanata.files.FileWork
import minty.emanata.net.FakeWeb
import minty.emanata.net.RemoteFile
import minty.emanata.net.Remotes
import minty.emanata.reader.Fixtures
import minty.emanata.testing.Waits
import minty.emanata.testing.idleUntil
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowToast
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/** Books of an online catalog in the reader: what opening one asks the server for, and what follows it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ViewerActivityCatalogTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var context: Application
    private val web = FakeWeb()
    private val archive = FakeArchive(web)
    private lateinit var share: CatalogShare
    private val pdf = "%PDF-1.4 made up".toByteArray() + Random(5).nextBytes(300_000)

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit().clear().commit()
        Prefs(context).resumeMode = ResumeMode.YES
        CatalogShare.metered(false)
        share = CatalogShare(archive.catalog, tmp.newFolder("store"))
        Remotes.onMainThread = { Looper.getMainLooper().thread === Thread.currentThread() }
    }

    @After
    fun tearDown() {
        share.close()
        web.close()
    }

    private fun noise(seed: Int): ByteArray {
        val random = Random(seed)
        val bitmap = Bitmap.createBitmap(IntArray(200 * 300) { (0xFF shl 24) or random.nextInt(0x1000000) }, 200, 300, Bitmap.Config.ARGB_8888)
        return ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
    }

    private fun book(name: String, pages: Int) =
        FakeArchive.Book(name, pdf, Fixtures.zipBytes(*Array(pages) { "p_%04d.png".format(it) to noise(it) }), pages)

    private fun launch(path: String, page: Int = -1) =
        Robolectric.buildActivity(ViewerActivity::class.java, Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, path).putExtra(ViewerActivity.EXTRA_PAGE, page)).setup()

    private fun ViewerActivity.chapterNames(): List<String> =
        (ViewerActivity::class.java.getDeclaredField("chapters").apply { isAccessible = true }.get(this) as List<*>).map { (it as File).name }

    private fun history() = Library(context).history().firstOrNull()

    @Test
    fun openingABookReadsThePagesShownAndAFewAhead() {
        archive.item("item-a", "Item A", book("One.pdf", 60))
        val screen = launch(CatalogShare.path("item-a", "One.pdf"), page = 3)
        idleUntil("the book open") { history() != null }
        assertEquals(60 to 3, history()!!.let { it.total to it.page })
        idleUntil("the reads settled") {
            val before = web.asked.size
            Thread.sleep(300)
            web.asked.size == before
        }
        // One page is about 180 KB of the ZIP; its headers are never asked for one after another.
        val zip = web.asked.filter { it.path.endsWith("One_jp2.zip") }
        assertTrue("${zip.size}: $zip", zip.size <= 16)
        // Of the PDF only its ends, for its Book ID; its metadata once.
        val whole = web.asked.filter { it.path.endsWith("One.pdf") && it.host != "archive.org" }
        assertTrue("$whole", whole.size <= 2 && whole.all { it.range != null })
        assertEquals(1, web.paths("archive.org").count { it.startsWith("/metadata/") })
        // Read as a downloaded copy would be.
        val copy = File(tmp.root, "One.pdf").apply { writeBytes(pdf) }
        assertEquals(BookIds.of(copy), history()!!.id)
        screen.pause().stop().destroy()
    }

    /** Serves a scan of 10 leaves, the file leaving out leaves 0 and 4, and downloads it: the paths of the book online and its copy. */
    private fun scanAndCopy(before: (String) -> Unit = {}): Pair<String, String> {
        val out = setOf(0, 4)
        fun pages(of: List<Int>) = Fixtures.zipBytes(*of.map { "p_%04d.png".format(it) to noise(it) }.toTypedArray())
        archive.scan("item-s", pages((0 until 10).toList()), 10, pages((0 until 10) - out))
        archive.scandata("item-s", "scan", List(10) { it to (it !in out) })
        val online = CatalogShare.path("item-s", "scan.pdf")
        before(online)
        val dir = File(tmp.root, "books")
        val jobs = FileJobs(context, Library(context), Prefs(context))
        runBlocking(Dispatchers.IO) { jobs.download(FileJobs.Plan(FileClipboard.Item(online, false), "scan.pdf", false, null), dir.path, Quiet) }
        return online to File(dir, "scan.pdf").path
    }

    private fun opened(path: String, page: Int = -1): ActivityController<ViewerActivity> {
        val since = history()?.time ?: 0
        // History tells the time in milliseconds.
        Thread.sleep(5)
        return launch(path, page).also { idleUntil("the book open") { history()?.let { it.time > since } == true } }
    }

    /** Opens the book at [path] and closes it: where it was left, of how many pages. */
    private fun read(path: String, page: Int = -1): Pair<Int, Int> {
        opened(path, page).pause().stop().destroy()
        return history()!!.let { it.page to it.total }
    }

    @Test
    fun aScanAndItsCopyOpenAtTheSamePage() {
        val (online, copy) = scanAndCopy { assertEquals(6 to 10, read(it, page = 6)) }
        assertEquals("the same page of eight", 4 to 8, read(copy))
        Prefs(context).resumeMode = ResumeMode.NO
        assertEquals("read on, as Continue reading does", 4 to 8, read(copy, page = ViewerActivity.LEFT_PAGE))
        Prefs(context).resumeMode = ResumeMode.YES
        assertEquals("a page asked for is the copy's own", 5 to 8, read(copy, page = 5))
        assertEquals(7 to 10, read(online))
        assertEquals(BookIds.of(File(copy)), history()!!.id)
        assertEquals(1, Library(context).history().size)
    }

    @Test
    fun aScanAndItsCopyOpenNearbyOnceTheLibraryIsCleared() {
        val (online, copy) = scanAndCopy()
        read(copy, page = 3)
        Library(context).clearLibraryData()
        assertEquals("nothing kept", 0 to 8, read(copy))
        assertEquals(8 to 10, read(online, page = 8))
        assertEquals("a place past its last page", 5 to 8, read(copy))
        assertEquals(5 to 10, read(online))
        assertEquals(1, Library(context).history().size)
    }

    /** Wherever it was left online, and however it is opened; in two pages side by side, its last two are its end. */
    @Test
    fun aCopyOpenedOnceTheLibraryIsClearedIsNotReadToItsEnd() {
        val (online, copy) = scanAndCopy()
        for ((page, there) in mapOf(5 to 5, 6 to 4, 7 to 5, 8 to 5)) for (how in listOf(-1, ViewerActivity.LEFT_PAGE)) {
            Library(context).clearLibraryData()
            assertEquals(page to 10, read(online, page = page))
            assertEquals("page $page, $how", there to 8, read(copy, page = how))
            assertEquals("nothing is marked read", emptySet<BookId>(), Library(context).readSet())
            assertEquals(there to 10, read(online, page = how))
        }
    }

    @Test
    fun aScanLeftOpenBehindItsCopyKeepsItsOwnPages() {
        lateinit var behind: ActivityController<ViewerActivity>
        val (_, copy) = scanAndCopy { behind = opened(it, page = 6) }
        behind.pause().stop()
        assertEquals(2 to 8, read(copy, page = 2))
        // Back in the one behind it, and out.
        behind.restart().resume().pause().stop().destroy()
        assertEquals(6 to 10, history()!!.let { it.page to it.total })
        assertEquals(4 to 8, read(copy))
    }

    private object Quiet : FileWork.Progress {
        override val alive get() = true
        override fun report(done: Long, total: Long) = Unit
        override fun stoppable(can: Boolean) = Unit
        override fun item(name: String, index: Int, count: Int) = Unit
    }

    @Test
    fun whatFollowsABookIsWhatItsListSays() {
        archive.item("item-a", "Item A", book("B.pdf", 2), book("A.pdf", 2), book("C.pdf", 2))
        val kept = archive.catalog.folder("item-a")!!
        fun chaptersOf(order: Follows): List<String> {
            // As a feed lists them, not by name; one of them closed.
            val books = listOf("B.pdf", "A.pdf", "C.pdf").map { n -> kept.books.single { it.name == n } }
            share.store.put(CatalogFolder("item-a", "Item A", books + CatalogBook("D.pdf", "D", "d", closed = Closed.PRIVATE), order))
            Library(context).clearHistory()
            val screen = launch(CatalogShare.path("item-a", "A.pdf"))
            idleUntil("the book open") { history() != null }
            return screen.get().chapterNames().also { screen.pause().stop().destroy() }
        }
        assertEquals(listOf("B.pdf", "A.pdf", "C.pdf"), chaptersOf(Follows.AS_LISTED))
        assertEquals(listOf("A.pdf"), chaptersOf(Follows.NOTHING))
    }

    /** Serves in place of the Archive a server whose list `f` holds `One.cbz`, read page by page, and goes on at `/opds/more`; the path of the book. */
    private fun oneOfMany(server: FakeOpds): String {
        share.close()
        val catalog = server.catalog()
        share = CatalogShare(catalog, tmp.newFolder())
        Remotes.onMainThread = { Looper.getMainLooper().thread === Thread.currentThread() }
        for (i in 0 until 6) web.on("books.example", "/p/$i") { MockResponse().setBody(Buffer().write(noise(i))) }
        server.feed("", "Books", server.place("All", "/all"))
        server.feed("/all", "All", server.place("Series", "/series"))
        server.feed("/series", "Series", server.book("urn:1", "One", server.stream("/p/{pageNumber}", 6, "image/png")), links = """<link rel="next" type="application/atom+xml" href="/opds/more"/>""")
        val folder = runBlocking(Dispatchers.IO) {
            Remotes.catalog(CatalogShare.ID) { fs ->
                fun inside(page: FeedPage) = fs.page((page.entries.single() as CatalogEntry.Place).ref)
                inside(inside(fs.page(OpdsCatalog.FIRST)))
            }
        }.folder!!
        return CatalogShare.path(folder.key, "One.cbz")
    }

    @Test
    fun aListSlowToGoOnHoldsNothingUp() {
        val server = FakeOpds(web)
        val path = oneOfMany(server)
        val answer = CountDownLatch(1)
        web.on("books.example", "/opds/more") {
            answer.await(Waits.LIVENESS_MS, TimeUnit.MILLISECONDS)
            MockResponse().setBody(server.document("Series", server.book("urn:2", "Two", server.stream("/p/{pageNumber}", 6, "image/png"))))
        }
        val screen = launch(path)
        idleUntil("the book open and its list asked for") { history() != null && web.asked.any { it.path == "/opds/more" } }
        assertEquals(listOf("One.cbz"), screen.get().chapterNames())
        val next = screen.get().findViewById<View>(R.id.btn_next_chapter)
        assertFalse(next.isEnabled)
        answer.countDown()
        idleUntil("the next chapter known") { screen.get().chapterNames().size == 2 }
        assertEquals(listOf("One.cbz", "Two.cbz"), screen.get().chapterNames())
        assertTrue(next.isEnabled)
        screen.pause().stop().destroy()
    }

    @Test
    fun whatWasKeptWhileTheFileWasRefusedFollowsToItsOwnId() {
        val pages = Array(3) { "p_%04d.png".format(it) to noise(it) }
        for (i in 0 until 3) web.on("books.example", "/p/$i") { MockResponse().setBody(Buffer().write(noise(i))) }
        web.status("books.example", "/a.cbz", 403)
        fun url(path: String) = web.https("books.example", path).toString()
        val path = CatalogShare.path("f", "a.cbz")
        share.close()
        share = CatalogShare(FakeCatalog(web), tmp.newFolder())
        Remotes.onMainThread = { Looper.getMainLooper().thread === Thread.currentThread() }
        share.store.put(CatalogFolder("f", "F", listOf(CatalogBook("a.cbz", "A", "a", url("/a.cbz"), pages = BookPages.Each(url("/p/") + "{pageNumber}", "png", 3))), Follows.NOTHING))
        fun read(page: Int = -1, shown: () -> Boolean) {
            val screen = launch(path, page)
            idleUntil("the book open", done = shown)
            screen.pause().stop().destroy()
        }
        read(page = 1) { history() != null }
        val standIn = history()!!.id
        assertEquals(BookIds.standIn(Remotes.file(path) as RemoteFile), standIn)
        Library(context).setFavorite(BookRef(standIn, path), true)
        val before = history()!!.time
        // The right to download was given since.
        web.file("books.example", "/a.cbz", Fixtures.zipBytes(*pages))
        Remotes.retry(CatalogShare.ID)
        read { history()?.let { it.id != standIn || it.time > before } == true }
        val now = history()!!
        assertNotEquals(standIn, now.id)
        assertEquals("it opens where it was left", 1, now.page)
        assertEquals(1, Library(context).history().size)
        assertTrue(Library(context).isFavorite(now.id))
        assertFalse(Library(context).hasData(standIn))
    }

    @Test
    fun aBookThatCannotBeReadSaysWhy() {
        share.store.put(CatalogFolder("item-a", "Item A", listOf(CatalogBook("A.pdf", "A", "a", closed = Closed.LENDING)), Follows.BY_NAME))
        val screen = launch(CatalogShare.path("item-a", "A.pdf"))
        idleUntil("the reader closed") { screen.get().isFinishing }
        assertEquals("Catalog doesn't let this book be read here: it's lent to members or private", ShadowToast.getTextOfLatestToast())
    }
}
