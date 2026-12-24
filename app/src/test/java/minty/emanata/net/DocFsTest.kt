package minty.emanata.net

import android.app.Application
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import minty.emanata.files.Transfer
import minty.emanata.testing.awaitUntil
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import kotlin.concurrent.thread

/** A folder another app serves, read through the document layer as a share ([DocFs] behind [Remotes]). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DocFsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var context: Application
    private lateinit var dir: File
    private lateinit var provider: FolderDocsProvider
    private val book = ByteArray(200_000) { (it * 31 + 7).toByte() }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        dir = tmp.newFolder("Comics")
        File(dir, "Series").mkdirs()
        File(dir, "Series/001.cbz").writeBytes(book)
        File(dir, "Series/002.cbz").writeBytes(ByteArray(20))
        File(dir, "notes.txt").writeText("x")
        provider = FolderDocsProvider.serve(dir)
        Remotes.resolver = context.contentResolver
        Remotes.serve(listOf(docs())) { Remotes.connect(it) }
    }

    @After
    fun tearDown() {
        Remotes.serve(emptyList()) { throw AssertionError("no shares") }
        Remotes.resolver = null
    }

    private fun docs(below: String = "") = Share("d1", "Comics", DocTree(provider.treeUri(below).toString()), "", "")

    private fun names(path: String) = Remotes.list(path).map { it.name }

    @Test
    fun listsStatsAndReadsAtAnyPosition() {
        assertEquals(listOf("Series", "notes.txt"), names("/net/d1"))
        assertEquals(listOf("001.cbz", "002.cbz"), names("/net/d1/Series"))
        val stat = Remotes.stat("/net/d1/Series/001.cbz")!!
        assertFalse(stat.isDirectory)
        assertEquals(book.size.toLong(), stat.size)
        assertTrue(Remotes.stat("/net/d1/Series")!!.isDirectory)
        assertNull(Remotes.stat("/net/d1/Series/none.cbz"))
        assertTrue(Remotes.seekable("/net/d1/Series/001.cbz"))
        assertArrayEquals(book, Remotes.readBytes("/net/d1/Series/001.cbz"))
        Remotes.open("/net/d1/Series/001.cbz").use { input ->
            assertEquals(book.size.toLong(), input.length)
            val buffer = ByteArray(100)
            // Behind, then far ahead, then at the end: each read lands where asked.
            for (at in listOf(150_000L, 10L, 199_950L)) {
                val n = input.read(at, buffer, 0, 100)
                assertEquals(minOf(100L, book.size - at).toInt(), n)
                assertArrayEquals(book.copyOfRange(at.toInt(), at.toInt() + n), buffer.copyOf(n))
            }
            assertEquals(-1, input.read(book.size.toLong(), buffer, 0, 100))
        }
    }

    @Test
    fun aTreePickedBelowTheTopReadsFromThere() {
        Remotes.serve(listOf(docs("Series"))) { Remotes.connect(it) }
        assertEquals(listOf("001.cbz", "002.cbz"), names("/net/d1"))
        assertArrayEquals(ByteArray(20), Remotes.readBytes("/net/d1/002.cbz"))
    }

    @Test
    fun aFolderRenamedOutsideIsNotListedUnderItsOldName() {
        assertEquals(listOf("001.cbz", "002.cbz"), names("/net/d1/Series"))
        assertTrue(File(dir, "Series").renameTo(File(dir, "Renamed")))
        try {
            Remotes.list("/net/d1/Series")
            fail("listed a folder that is gone")
        } catch (e: RemoteException) {
            assertEquals(RemoteException.Reason.MISSING, e.reason)
        }
        assertEquals(listOf("001.cbz", "002.cbz"), names("/net/d1/Renamed"))
        assertArrayEquals(book, Remotes.readBytes("/net/d1/Renamed/001.cbz"))
    }

    @Test
    fun aFileGoneFailsAsMissing() {
        names("/net/d1/Series")
        assertTrue(File(dir, "Series/002.cbz").delete())
        try {
            Remotes.open("/net/d1/Series/002.cbz")
            fail("opened a file that is gone")
        } catch (e: RemoteException) {
            assertEquals(RemoteException.Reason.MISSING, e.reason)
        }
    }

    @Test
    fun accessTakenBackHoldsUntilRetried() {
        provider.deny = true
        try {
            Remotes.list("/net/d1")
            fail("listed without access")
        } catch (e: RemoteException) {
            assertEquals(RemoteException.Reason.DENIED, e.reason)
            assertTrue(e.lasting)
        }
        provider.deny = false
        val before = provider.listings
        try {
            Remotes.list("/net/d1")
            fail("asked again unasked")
        } catch (e: RemoteException) {
            assertEquals(RemoteException.Reason.DENIED, e.reason)
        }
        assertEquals(before, provider.listings)
        Remotes.retry("d1")
        assertEquals(listOf("Series", "notes.txt"), names("/net/d1"))
    }

    @Test
    fun theFolderGoneFailsAsNotFound() {
        assertTrue(dir.deleteRecursively())
        try {
            Remotes.list("/net/d1")
            fail("listed a folder that is gone")
        } catch (e: RemoteException) {
            assertEquals(RemoteException.Reason.NO_SHARE, e.reason)
        }
    }

    @Test
    fun offlineStopsNetworkSharesButNotFoldersOfOtherApps() {
        val smb = FakeRemoteFs(tmp.newFolder("smb"))
        Remotes.serve(listOf(docs(), FakeRemoteFs.share())) { if (it.kind == ShareKind.DOCUMENTS) Remotes.connect(it) else smb }
        Remotes.online = { false }
        assertTrue(Remotes.unreachable("s1"))
        assertFalse(Remotes.unreachable("d1"))
        assertEquals(listOf("Series", "notes.txt"), names("/net/d1"))
        try {
            Remotes.list("/net/s1")
            fail("listed a network share offline")
        } catch (e: RemoteException) {
            assertEquals(RemoteException.Reason.UNREACHABLE, e.reason)
        }
    }

    @Test
    fun aFolderStillLoadingIsWaitedFor() {
        provider.loading = 1
        var found: List<String>? = null
        val listing = thread { found = names("/net/d1/Series") }
        awaitUntil("the first, partial listing") { provider.listings == 1 }
        provider.finishLoading("Series")
        listing.join()
        assertEquals(listOf("001.cbz", "002.cbz"), found)
        assertEquals(2, provider.listings)
    }

    @Test
    fun namesHoldingASlashAreReadToo() {
        provider.shown = { it.name.replace("Series", "One/Two").replace("001", "No. 1/2") }
        assertEquals(listOf("One_Two", "notes.txt"), names("/net/d1"))
        assertEquals(listOf("No. 1_2.cbz", "002.cbz"), names("/net/d1/One_Two"))
        val path = "/net/d1/One_Two/No. 1_2.cbz"
        // As after a restart, when no id is known yet.
        Remotes.serve(listOf(docs())) { Remotes.connect(it) }
        assertEquals(book.size.toLong(), Remotes.stat(path)?.size)
        assertArrayEquals(book, Remotes.readBytes(path))
        val copies = tmp.newFolder("Copies")
        Transfer().run(path, copies.path, "No. 1_2.cbz", move = false, replace = false)
        assertArrayEquals(book, File(copies, "No. 1_2.cbz").readBytes())
    }

    @Test
    fun aFolderStillLoadingAfterTheTimeoutShowsWhatCame() {
        Remotes.answerMs = 50
        provider.loading = 5
        assertEquals(listOf("001.cbz"), names("/net/d1/Series"))
    }

    @Test
    fun aFileReadOnlyFrontToBackSkipsAheadAndReopensForReadsBehind() {
        val bytes = ByteArray(1000) { it.toByte() }
        var opened = 0
        val input = DocFs.StreamInput(bytes.size.toLong()) {
            opened++
            ByteArrayInputStream(bytes)
        }
        val buffer = ByteArray(10)
        assertEquals(10, input.read(500, buffer, 0, 10))
        assertArrayEquals(bytes.copyOfRange(500, 510), buffer)
        assertEquals(10, input.read(510, buffer, 0, 10))
        assertArrayEquals(bytes.copyOfRange(510, 520), buffer)
        assertEquals(1, opened)
        assertEquals(10, input.read(20, buffer, 0, 10))
        assertArrayEquals(bytes.copyOfRange(20, 30), buffer)
        assertEquals(2, opened)
        assertEquals(-1, input.read(1000, buffer, 0, 10))
        input.close()
    }

    @Test
    fun aFileComingThroughAPipeWithoutASizeIsFetchedAsItComes() {
        provider.sizes = false
        Remotes.serve(listOf(docs())) { DocFs(context.contentResolver, Uri.parse(provider.treeUri().toString()), anyPosition = { false }) }
        val file = Remotes.file("/net/d1/Series/001.cbz") as RemoteFile
        assertFalse(Remotes.seekable(file.path))
        assertArrayEquals(book, RemoteCache.fetch(file, tmp.newFolder("cache")).readBytes())
        assertFalse(Remotes.unreachable("d1"))
    }
}
