package minty.emanata.net

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import minty.emanata.data.BookId
import minty.emanata.data.BookIds
import minty.emanata.data.BookLocation
import minty.emanata.data.BookRef
import minty.emanata.data.Library
import minty.emanata.data.MissingBooks
import minty.emanata.data.Presence
import minty.emanata.data.PresenceCheck
import minty.emanata.files.FileProblem
import minty.emanata.files.Transfer
import minty.emanata.reader.Fixtures
import minty.emanata.reader.PageSources
import minty.emanata.testing.awaitUntil
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileNotFoundException
import kotlin.concurrent.thread
import kotlin.random.Random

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

    /** Some of its pages kept, and another as long in its place before it is opened again as listed before. */
    @Test
    fun aSolidBookReplacedSinceItWasListedReadsAsTheNewOneThroughout() {
        val cacheDir = tmp.newFolder("cache")
        val file = File(dir, "Series/003.cbr")
        fun pages(seed: Int) = Array(4) { Fixtures.entry("%02d.jpg".format(it), Random(seed * 10 + it).nextBytes(60_000)) }
        fun put(seed: Int) {
            file.writeBytes(Fixtures.rar5Bytes(*pages(seed), solid = true))
            assertTrue(file.setLastModified(1_600_000_000_000 + seed * 60_000))
        }
        put(1)
        val listed = Remotes.list("/net/d1/Series").single { it.name == "003.cbr" }
        PageSources.open(listed, "UTF-8", cacheDir).use { assertArrayEquals(pages(1)[1].second, it.pageBytes(1)) }
        put(2)
        val listings = provider.listings
        PageSources.open(listed, "UTF-8", cacheDir).use { src ->
            pages(2).forEachIndexed { i, page -> assertArrayEquals("page $i", page.second, src.pageBytes(i)) }
        }
        assertEquals("listed anew once", 1, provider.listings - listings)
        PageSources.open(listed, "UTF-8", cacheDir).close()
        assertEquals("not again", 1, provider.listings - listings)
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
        // Else the folder above would be the one loading.
        names("/net/d1")
        provider.loading = 1
        var found: List<String>? = null
        val listing = thread { found = names("/net/d1/Series") }
        awaitUntil("the first, partial listing to be watched") { provider.watched == 1 }
        provider.finishLoading("Series")
        listing.join()
        assertEquals(listOf("001.cbz", "002.cbz"), found)
        assertEquals(3, provider.listings)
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
        fetchThroughAPipe()
    }

    @Test
    fun aSizeOfNothingIsTakenAsNotTold() {
        provider.sizeOf = { 0 }
        fetchThroughAPipe()
    }

    private fun fetchThroughAPipe() {
        Remotes.serve(listOf(docs())) { DocFs(context.contentResolver, Uri.parse(provider.treeUri().toString()), anyPosition = { false }) }
        val file = Remotes.file("/net/d1/Series/001.cbz") as RemoteFile
        assertFalse(Remotes.seekable(file.path))
        assertArrayEquals(book, RemoteCache.fetch(file, tmp.newFolder("cache")).readBytes())
        // As loose images are read for their thumbnails and sizes.
        assertArrayEquals(book, Remotes.readBytes(file.path))
        assertArrayEquals(book.copyOf(10), Remotes.inputStream(file.path).use { it.readNBytes(10) })
        assertFalse(Remotes.unreachable("d1"))
    }

    /** Its folder offline or still loading tells nothing of it, or not that it is there. */
    @Test
    fun aFileComingThroughAPipeIsReadWhileItsFolderDoesNotComeWhole() {
        Remotes.serve(listOf(docs())) { DocFs(context.contentResolver, Uri.parse(provider.treeUri().toString()), anyPosition = { false }) }
        names("/net/d1/Series")
        provider.error = "Offline"
        for (shows in 0..1) {
            provider.errorShows = shows
            assertArrayEquals(ByteArray(20), Remotes.wholeStream("/net/d1/Series/002.cbz").use { it.readBytes() })
            assertArrayEquals(ByteArray(20), Remotes.readBytes("/net/d1/Series/002.cbz"))
        }
        // Not while anything still holds it open.
        assertTrue(File(dir, "Series/002.cbz").delete())
    }

    /** Also after a restart: what is kept shows while the app is away. */
    @Test
    fun whatIsKeptOfAFolderOutlivesOneListedInPart() {
        val kept = tmp.newFolder("listings")
        fun start() = Remotes.serve(listOf(docs()), listingsDir = kept) { Remotes.connect(it) }.also { Remotes.answerMs = 50 }
        val both = setOf("001.cbz", "002.cbz")
        start()
        names("/net/d1/Series")
        provider.loading = Int.MAX_VALUE
        provider.loadingShows = 0
        val nothing = failureOf { Remotes.list("/net/d1/Series") }
        assertEquals(RemoteException.Reason.UNREACHABLE to true, nothing.reason to nothing.oneFile)
        assertEquals(both, Remotes.cachedNames("/net/d1/Series"))
        provider.loadingShows = 1
        assertEquals(listOf("001.cbz"), names("/net/d1/Series"))
        assertEquals(both, Remotes.cachedNames("/net/d1/Series"))
        start()
        assertEquals(both, Remotes.cachedNames("/net/d1/Series"))
        provider.loading = 0
        assertTrue(File(dir, "Series/002.cbz").delete())
        assertEquals(listOf("001.cbz"), names("/net/d1/Series"))
        assertEquals(setOf("001.cbz"), Remotes.cachedNames("/net/d1/Series"))
    }

    private fun failureOf(block: () -> Unit): RemoteException = assertThrows(RemoteException::class.java) { block() }

    /** Its id is asked for first, and the system's own storage fails on that as on a wrong one. */
    @Test
    fun whatGoesOutsideLeavesTheRestReadable() {
        names("/net/d1/Series")
        assertTrue(File(dir, "Series/002.cbz").delete())
        assertTrue("its folder's listing tells", Remotes.listingTells("/net/d1/Series"))
        assertEquals(RemoteException.Reason.MISSING, failureOf { Remotes.open("/net/d1/Series/002.cbz") }.reason)
        assertFalse(Remotes.unreachable("d1"))
        assertTrue(File(dir, "Series").renameTo(File(dir, "Renamed")))
        assertEquals(RemoteException.Reason.MISSING, failureOf { Remotes.list("/net/d1/Series") }.reason)
        assertNull(Remotes.stat("/net/d1/Series/001.cbz"))
        assertFalse(Remotes.unreachable("d1"))
        assertEquals(listOf("001.cbz"), names("/net/d1/Renamed"))
    }

    /** "Clear missing" and "Forget missing books" take what is missing for sure. */
    @Test
    fun aBookNotAmongWhatCameOfAFolderIsNotMissing() {
        val presence = PresenceCheck.live { true }
        val path = "/net/d1/Series/002.cbz"
        Remotes.answerMs = 50
        provider.loading = Int.MAX_VALUE
        assertEquals(listOf("001.cbz"), names("/net/d1/Series"))
        assertFalse(presence.quick(path).missing)
        assertEquals(Presence.UNREACHABLE, presence.stat(path).presence)
        assertEquals(Presence.PRESENT, presence.stat("/net/d1/Series/001.cbz").presence)
        provider.loading = 0
        provider.error = "Offline"
        provider.errorShows = 1
        assertEquals(listOf("001.cbz"), names("/net/d1/Series"))
        assertFalse(presence.quick(path).missing)
        assertEquals(Presence.UNREACHABLE, presence.stat(path).presence)
        assertFalse(Remotes.unreachable("d1"))
        provider.error = null
        names("/net/d1/Series")
        assertEquals(Presence.PRESENT, presence.quick(path).presence)
        assertTrue(presence.quick("/net/d1/Series/none.cbz").missing)
    }

    @Test
    fun forgettingMissingBooksLeavesWhatAFolderNotListedWholeMayHold() {
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit().clear().commit()
        val library = Library(context)
        val path = "/net/d1/Series/002.cbz"
        val id = BookIds.of(Remotes.file(path))
        library.setRead(BookRef(id, path), true)
        fun scan() = MissingBooks(library, listOf(MissingBooks.Location(BookLocation.of("/net/d1"), "Comics", "/net/d1"))).run()!!
        provider.error = "Offline"
        provider.errorShows = 1
        val partly = scan()
        assertEquals(emptyList<BookId>() to listOf("Comics"), partly.missing.map { it.id } to partly.skipped)
        provider.error = null
        assertTrue(File(dir, "Series/002.cbz").delete())
        val whole = scan()
        assertEquals(listOf(id) to emptyList<String>(), whole.missing.map { it.id } to whole.skipped)
        assertTrue(whole.ticked(whole.missing.single()))

        // Asking for one lists its folder: many are asked for together.
        for (i in 1..20) library.setRead(BookRef(BookId(0x900L + i), "/net/d1/Series/gone $i.cbz"), true)
        var listings = provider.listings
        val many = scan()
        assertEquals(21, many.missing.size)
        assertEquals("the top and one folder", 2, provider.listings - listings)
        listings = provider.listings
        val scan = MissingBooks(library, listOf(MissingBooks.Location(BookLocation.of("/net/d1"), "Comics", "/net/d1")))
        assertEquals(21, scan.again(many.missing).missing.size)
        assertEquals("one folder", 1, provider.listings - listings)
    }

    @Test
    fun aFolderTheAppCouldNotListFailsInsteadOfShowingEmpty() {
        names("/net/d1/Series")
        provider.error = "Offline"
        assertEquals(RemoteException.Reason.UNREACHABLE, failureOf { Remotes.list("/net/d1/Series") }.reason)
        assertEquals(setOf("001.cbz", "002.cbz"), Remotes.cachedNames("/net/d1/Series"))
        provider.error = null
        assertEquals(listOf("001.cbz", "002.cbz"), names("/net/d1/Series"))
    }

    @Test
    fun whatIsListedButNotGivenFailsAloneAndIsNotMissing() {
        names("/net/d1")
        val ways = mapOf<() -> Exception, RemoteException.Reason>(
            { FileNotFoundException("No network") } to RemoteException.Reason.UNREACHABLE,
            { IllegalStateException("Broken") } to RemoteException.Reason.UNREACHABLE,
            { SecurityException("Not this one") } to RemoteException.Reason.DENIED
        )
        for ((fails, reason) in ways) {
            provider.refused["Series"] = fails
            assertEquals(reason, failureOf { Remotes.list("/net/d1/Series") }.reason)
            assertEquals(reason, failureOf { Remotes.stat("/net/d1/Series/001.cbz") }.reason)
            provider.refused.clear()
            provider.refused["001.cbz"] = fails
            assertEquals(reason, failureOf { Remotes.open("/net/d1/Series/001.cbz") }.reason)
            provider.refused.clear()
            assertFalse(Remotes.unreachable("d1"))
            assertArrayEquals(ByteArray(20), Remotes.readBytes("/net/d1/Series/002.cbz"))
        }
    }

    @Test
    fun aFolderPutInAnothersPlaceIsReadAsItIsNow() {
        provider.lastingIds()
        File(dir, "Other").mkdirs()
        File(dir, "Other/001.cbz").writeBytes(ByteArray(30) { 1 })
        names("/net/d1")
        names("/net/d1/Series")
        names("/net/d1/Other")
        provider.rename("Series", "Old")
        provider.rename("Other", "Series")
        assertEquals(listOf("Old", "Series", "notes.txt"), names("/net/d1"))
        assertArrayEquals(ByteArray(30) { 1 }, Remotes.readBytes("/net/d1/Series/001.cbz"))
        assertEquals(listOf("001.cbz"), names("/net/d1/Series"))
        assertArrayEquals(book, Remotes.readBytes("/net/d1/Old/001.cbz"))
    }

    @Test
    fun namesHoldingABackslashAreReadToo() {
        provider.shown = { it.name.replace("001", "No. 1\\2") }
        assertEquals(listOf("No. 1_2.cbz", "002.cbz"), names("/net/d1/Series"))
        assertArrayEquals(book, Remotes.readBytes("/net/d1/Series/No. 1_2.cbz"))
    }

    /** Only one of two files of one name can be read: a copy names the other; what has no name, or is still loading, it could not. */
    @Test
    fun aFolderNotReadWholeIsCopiedOnlyWhereWhatItLacksCanBeNamed() {
        val copies = tmp.newFolder("Copies")
        fun lacking(): Pair<List<String>, List<String>> {
            val result = Transfer().run("/net/d1/Series", copies.path, "Series", move = false, replace = false)
            return (File(copies, "Series").list()!!.sorted() to result.missing).also { File(copies, "Series").deleteRecursively() }
        }
        fun refused(): String {
            val e = assertThrows(FileProblem::class.java) { Transfer().run("/net/d1/Series", copies.path, "Series", move = false, replace = false) }
            assertEquals(FileProblem.Kind.NOT_READ, e.kind)
            assertEquals(emptyList<String>(), copies.list()!!.toList())
            return e.name
        }
        provider.shown = { if (it.isFile) "Same.cbz" else it.name }
        assertEquals(listOf("Same.cbz") to listOf("Same.cbz"), lacking())
        // One without a name is told of by its folder's.
        for (none in listOf(null, "")) {
            provider.shown = { if (it.name == "002.cbz") none else it.name }
            assertEquals("Series", refused())
            assertNull(Remotes.listedAt("/net/d1/Series"))
            assertEquals(listOf("001.cbz"), names("/net/d1/Series"))
        }
        provider.shown = { it.name }
        provider.withoutId += "002.cbz"
        assertEquals(listOf("001.cbz") to listOf("002.cbz"), lacking())
        assertEquals(Presence.UNREACHABLE, PresenceCheck.live { true }.stat("/net/d1/Series/002.cbz").presence)
        provider.withoutId.clear()
        provider.error = "Offline"
        provider.errorShows = 1
        // Its folder comes in part too, itself with it.
        assertEquals("Series", refused())
        provider.error = null
        Transfer().run("/net/d1/Series", copies.path, "Series", move = false, replace = false)
        assertEquals(setOf("001.cbz", "002.cbz"), File(copies, "Series").list()!!.toSet())
    }
}
