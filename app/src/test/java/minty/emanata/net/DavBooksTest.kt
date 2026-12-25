package minty.emanata.net

import android.app.Application
import minty.emanata.reader.ArchiveReader
import minty.emanata.reader.BookFactsReader
import minty.emanata.reader.Fixtures
import minty.emanata.reader.Fixtures.entry
import minty.emanata.reader.PageSources
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import kotlin.random.Random

/** Books on a WebDAV share: zips read in place over ranges; everything fetched whole from a server without them. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DavBooksTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var share: File
    private lateinit var cacheDir: File
    private lateinit var server: FakeDavServer

    private val big = Random(9).nextBytes(2 shl 20)
    private val pages = arrayOf(entry("01.jpg"), entry("02.jpg", big), entry("03.jpg"))

    @Before
    fun setUp() {
        share = tmp.newFolder("share")
        cacheDir = tmp.newFolder("cache")
        server = FakeDavServer(share)
        Remotes.serve(listOf(server.share(id = "d1"))) { DavFs(it) }
        Fixtures.zip(File(share, "a.cbz"), *pages)
    }

    @After
    fun tearDown() {
        Remotes.serve(emptyList()) { throw AssertionError("no shares") }
        server.close()
    }

    private fun remote(name: String) = Remotes.file("/net/d1/$name") as RemoteFile

    private fun copies() = RemoteCache.dirIn(cacheDir).listFiles()?.size ?: 0

    @Test
    fun aFolderListsAndAZipOpensInPlace() {
        assertEquals(listOf("a.cbz"), Remotes.list("/net/d1").map { it.name })
        PageSources.open(remote("a.cbz"), "UTF-8", cacheDir, fetch = PageSources.Fetch()).use { src ->
            assertEquals(3, src.pageCount)
        }
        PageSources.openCover(remote("a.cbz"), "UTF-8", cacheDir).use { assertEquals(1, it.pageCount) }
        assertEquals(0, copies())
        assertTrue("sent ${server.bytesSent} bytes", server.bytesSent < big.size / 2)
    }

    @Test
    fun withoutRangesCoversAndFactsDownloadNothing() {
        server.ranges = false
        assertFalse(Remotes.seekable("/net/d1/a.cbz"))
        val gets = server.paths("GET").size
        repeat(2) {
            try {
                PageSources.openCover(remote("a.cbz"), "UTF-8", cacheDir)
                fail("a cover read from a server without ranges")
            } catch (e: IOException) {
                // Expected: not fetched.
            }
            try {
                BookFactsReader.read(remote("a.cbz"), "UTF-8", cacheDir)
                fail("facts read from a server without ranges")
            } catch (e: IOException) {
                // Expected: not fetched.
            }
        }
        assertEquals(gets, server.paths("GET").size)
    }

    @Test
    fun sizesListingsLeaveOutComeWithTheFile() {
        server.sizes = false
        for (ranges in listOf(true, false)) {
            server.ranges = ranges
            Remotes.changed(null)
            RemoteCache.dirIn(cacheDir).deleteRecursively()
            assertEquals(-1L, Remotes.stat("/net/d1/a.cbz")!!.size)
            assertEquals(0L, remote("a.cbz").length())
            val copy = RemoteCache.fetch(remote("a.cbz"), cacheDir)
            assertArrayEquals(File(share, "a.cbz").readBytes(), copy.readBytes())
            assertEquals(copy, RemoteCache.cached(remote("a.cbz"), cacheDir))
            // Listed again, still without its size, the copy is still the book's.
            Remotes.list("/net/d1")
            assertEquals(copy, RemoteCache.cached(remote("a.cbz"), cacheDir))
        }
    }

    /** Its inner archives are copied as it opens: one failing so must not count as unreadable, and leave its pages out. */
    @Test
    fun aBookOfArchivesReplacedAsItOpensFailsRatherThanOpenWithoutPages() {
        fun inner(seed: Int) = Fixtures.zipBytes(entry("01.jpg", Random(seed).nextBytes(300_000)))
        val book = Fixtures.zip(File(share, "n.cbz"), entry("1.cbz", inner(1)), entry("2.cbz", inner(2)))
        val file = Remotes.list("/net/d1").single { it.name == "n.cbz" }
        var replaced = false
        server.around = { request, answer ->
            val from = request.getHeader("Range")?.substringAfter('=')?.substringBefore('-')?.toInt() ?: 0
            if (!replaced && from in 65_536 until 500_000) {
                replaced = true
                Fixtures.zip(book, entry("1.cbz", inner(3)), entry("2.cbz", inner(4)))
                book.setLastModified(1_600_000_000_000)
            }
            answer()
        }
        assertThrows(IOException::class.java) { PageSources.open(file, "UTF-8", cacheDir).close() }
        assertTrue(replaced)
        PageSources.open(file, "UTF-8", cacheDir).use { assertEquals(2, it.pageCount) }
    }

    private fun solid(seed: Int) = Array(4) { entry("%02d.jpg".format(it), Random(seed * 10 + it).nextBytes(60_000)) }

    /** Some of its pages kept, and another as long in its place before it is opened again as listed before. */
    @Test
    fun aSolidBookReplacedReadsAsTheNewOneThoughFilesComeWithoutATime() {
        server.sentTime = { null }
        val book = File(share, "s.cbr")
        fun put(seed: Int) {
            book.writeBytes(Fixtures.rar5Bytes(*solid(seed), solid = true))
            assertTrue(book.setLastModified(1_600_000_000_000 + seed * 60_000))
        }
        put(1)
        val listed = Remotes.list("/net/d1").single { it.name == "s.cbr" }
        PageSources.open(listed, "UTF-8", cacheDir).use { assertArrayEquals(solid(1)[1].second, it.pageBytes(1)) }
        put(2)
        PageSources.open(listed, "UTF-8", cacheDir).use { src ->
            solid(2).forEachIndexed { i, page -> assertArrayEquals("page $i", page.second, src.pageBytes(i)) }
        }
    }

    @Test
    fun filesSentWithAnotherTimeThanListedAreAskedAboutOnce() {
        server.sentTime = { it.lastModified() + 3_600_000 }
        val listed = Remotes.list("/net/d1").single()
        val before = server.paths("PROPFIND").size
        repeat(3) { PageSources.open(if (it == 0) listed else Remotes.list("/net/d1").single(), "UTF-8", cacheDir).close() }
        assertEquals("beside the two listings", 2 + 1, server.paths("PROPFIND").size - before)
    }

    @Test
    fun aRefusedSignInIsNotTriedAgainUntilRetried() {
        server.user = "user"
        server.password = "pw"
        Remotes.serve(listOf(server.share(id = "d1", password = "wrong"))) { DavFs(it) }
        repeat(2) {
            try {
                Remotes.list("/net/d1")
                fail("listed with a wrong password")
            } catch (e: RemoteException) {
                assertEquals(RemoteException.Reason.DENIED, e.reason)
                assertTrue(e.lasting)
            }
        }
        assertEquals(1, server.requests.size)
        Remotes.retry("d1")
        try {
            Remotes.list("/net/d1")
            fail("listed with a wrong password")
        } catch (e: RemoteException) {
            assertEquals(RemoteException.Reason.DENIED, e.reason)
        }
        assertEquals(2, server.requests.size)
    }

    @Test
    fun oneFilesServerErrorLeavesTheShareReachable() {
        Fixtures.zip(File(share, "b.cbz"), entry("01.jpg"))
        server.errors["b.cbz"] = 500
        try {
            Remotes.open("/net/d1/b.cbz")
            fail("opened a file the server failed")
        } catch (e: IOException) {
            assertFalse("$e", e is RemoteException)
        }
        assertFalse(Remotes.unreachable("d1"))
        Remotes.open("/net/d1/a.cbz").close()
        // A gateway's trouble is the whole share's.
        server.errors["b.cbz"] = 503
        try {
            Remotes.open("/net/d1/b.cbz")
            fail("opened a file the server failed")
        } catch (e: RemoteException) {
            assertEquals(RemoteException.Reason.UNREACHABLE, e.reason)
        }
        assertTrue(Remotes.unreachable("d1"))
        // So is a server error at the share's top.
        Remotes.retry("d1")
        server.errors[""] = 500
        try {
            Remotes.list("/net/d1")
            fail("listed a failing top")
        } catch (e: RemoteException) {
            assertEquals(RemoteException.Reason.UNREACHABLE, e.reason)
        }
    }

    @Test
    fun withoutRangesBooksAreFetchedWholeAndCoversWaitForThat() {
        server.ranges = false
        try {
            PageSources.openCover(remote("a.cbz"), "UTF-8", cacheDir)
            fail("a cover read from a server without ranges")
        } catch (e: IOException) {
            // Expected: covers never fetch a whole book.
        }
        try {
            ArchiveReader.open(remote("a.cbz"), "UTF-8")
            fail("read in place without ranges")
        } catch (e: IOException) {
            // Expected.
        }
        assertEquals(0, copies())
        PageSources.open(remote("a.cbz"), "UTF-8", cacheDir).use { assertEquals(3, it.pageCount) }
        assertEquals(1, copies())
        val sent = server.bytesSent
        // From then on the copy serves covers and facts alike.
        PageSources.openCover(remote("a.cbz"), "UTF-8", cacheDir).use { assertEquals(1, it.pageCount) }
        assertEquals(3, BookFactsReader.read(remote("a.cbz"), "UTF-8", cacheDir).pages)
        assertEquals(sent, server.bytesSent)
    }
}
