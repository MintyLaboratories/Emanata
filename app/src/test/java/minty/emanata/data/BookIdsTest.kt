package minty.emanata.data

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import minty.emanata.net.FakeRemoteFs
import minty.emanata.net.FileEnds
import minty.emanata.net.RemoteChannel
import minty.emanata.net.RemoteFile
import minty.emanata.net.Remotes
import minty.emanata.testing.Xxh3Port
import minty.emanata.testing.awaitUntil
import minty.emanata.testing.refuseDatabase
import minty.emanata.testing.refuseRows
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.locks.LockSupport
import kotlin.random.Random

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BookIdsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val context: Application get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        BookIndex.reset()
        BookIds.init(context)
        FileEnds.clear()
    }

    @After
    fun tearDown() {
        Remotes.serve(emptyList()) { throw AssertionError("no shares") }
        BookIndex.reset()
    }

    private fun book(name: String, size: Int, seed: Int = 1): File =
        tmp.root.resolve(name).also { it.parentFile?.mkdirs(); it.writeBytes(Random(seed).nextBytes(size)) }

    /** The ID [bytes] have, made the way the layout says, independently of [BookIds]. */
    private fun expected(bytes: ByteArray): BookId {
        val n = bytes.size
        val layout = ByteBuffer.allocate(BookIdBytes.length(n.toLong())).order(java.nio.ByteOrder.LITTLE_ENDIAN).putLong(n.toLong())
        if (n < 65_536) layout.put(bytes) else layout.put(bytes, 0, 32_768).put(bytes, n - 32_768, 32_768)
        return BookId(Xxh3Port.hash(layout.array(), layout.capacity()))
    }

    @Test
    fun hashesUnseenFilesAsTheLayoutSays() {
        for (size in listOf(0, 1, 65_535, 65_536, 65_537, 100_000, 300_000)) {
            val f = book("b$size.cbz", size, seed = size)
            assertEquals("size $size", expected(f.readBytes()), BookIds.of(f))
        }
    }

    @Test
    fun aFileSeenBeforeIsKnownWithoutReading() {
        val f = book("a.cbz", 200_000)
        assertNull(BookIds.known(f))
        val id = BookIds.of(f)
        assertEquals(id, BookIds.known(f))
        // The index answers by path, size and time alone: the contents are not read again.
        val time = f.lastModified()
        f.writeBytes(ByteArray(200_000))
        f.setLastModified(time)
        assertEquals(id, BookIds.of(f))
    }

    @Test
    fun aChangedFileIsHashedAgain() {
        val f = book("a.cbz", 200_000)
        val id = BookIds.of(f)
        f.writeBytes(Random(9).nextBytes(200_000))
        f.setLastModified(f.lastModified() + 5_000)
        assertNull(BookIds.known(f))
        val now = BookIds.of(f)
        assertNotEquals(id, now)
        assertEquals(expected(f.readBytes()), now)
    }

    @Test
    fun copiesMovesAndRenamesKeepTheId() {
        val f = book("Series/one.cbz", 150_000)
        val id = BookIds.of(f)
        val copy = tmp.root.resolve("elsewhere/copy of one.cbz").also { it.parentFile!!.mkdirs(); f.copyTo(it) }
        assertEquals(id, BookIds.of(copy))
        val moved = tmp.root.resolve("moved.cbz")
        assertTrue(f.renameTo(moved))
        assertEquals(id, BookIds.of(moved))
    }

    @Test
    fun theAppsMovesCarryKnownIds() {
        val f = book("Series/one.cbz", 150_000)
        val id = BookIds.of(f)
        val dir = tmp.root.resolve("Series")
        val to = tmp.root.resolve("Renamed")
        assertTrue(dir.renameTo(to))
        BookIds.moved(dir.absolutePath, to.absolutePath)
        assertEquals(id, BookIds.known(File(to, "one.cbz")))
        BookIds.removed(to.absolutePath)
        assertNull(BookIds.known(File(to, "one.cbz")))
    }

    @Test
    fun theIndexLastsAcrossInstances() {
        val f = book("a.cbz", 70_000)
        val id = BookIds.of(f)
        BookIndex.reset()
        val index = BookIndex(context)
        // Lookups never wait on the database: unknown until loaded.
        assertNull(index.get(f.absolutePath, f.length(), f.lastModified()))
        index.load()
        assertEquals(id, index.get(f.absolutePath, f.length(), f.lastModified()))
        assertEquals(id, index.last(f.absolutePath))
    }

    @Test
    fun idsFoundTogetherAreKnownAtOnceAndWrittenOnceAllAreFound() {
        val (a, b, c) = listOf("a.cbz", "b.cbz", "c.cbz").mapIndexed { i, name -> book(name, 70_000, seed = i) }
        fun stored() = SQLiteDatabase.openDatabase(context.getDatabasePath("book_ids.db").path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT path FROM ids", null).use { rows -> List(rows.count) { rows.moveToNext(); rows.getString(0) }.toSet() }
        }
        BookIds.together {
            for (f in listOf(a, b, c)) assertEquals(BookIds.of(f), BookIds.known(f))
            assertEquals(emptySet<String>(), stored())
            BookIds.moved(a.path, a.path + ".new")
            BookIds.removed(b.path)
        }
        assertEquals("as they are by then", setOf(a.path + ".new", c.path), stored())
    }

    @Test
    fun aFolderOrMissingFileHasNone() {
        assertNull(BookIds.find(tmp.newFolder("dir")))
        assertNull(BookIds.find(File(tmp.root, "missing.cbz")))
    }

    @Test
    fun bothEndsOfAShareFileAreAskedForAtOnceAndKept() {
        val shareDir = tmp.newFolder("share")
        val bytes = Random(3).nextBytes(500_000)
        File(shareDir, "a.cbz").writeBytes(bytes)
        val fake = FakeRemoteFs(shareDir)
        // Every read waits until two are under way: one read after the other would never finish.
        val gate = CountDownLatch(1)
        Remotes.serve(listOf(FakeRemoteFs.share())) { fake }
        val file = Remotes.file("/net/s1/a.cbz") as RemoteFile
        file.fresh()
        fake.slowReads = 0L..Long.MAX_VALUE
        fake.slow = gate
        val hashing = FutureTask { BookIds.of(file) }.also { Thread(it).start() }
        try {
            awaitUntil("both ends of the file asked for at once") { fake.held.get() >= 2 }
        } finally {
            gate.countDown()
        }
        awaitUntil("the file's ID") { hashing.isDone }
        val id = hashing.get()
        assertEquals(expected(bytes), id)
        assertEquals(65_536L, fake.bytesRead)
        fake.slow = null
        // Opening the book next starts from both ends, read once.
        val ends = FileEnds.of(file.path, bytes.size.toLong(), file.stat()!!.modified)
        // Another time: the same size need not be the same file.
        assertTrue(FileEnds.of(file.path, bytes.size.toLong(), file.stat()!!.modified + 1000).isEmpty())
        assertEquals(listOf(0L, 500_000L - 32_768), ends.map { it.first })
        assertArrayEquals(bytes.copyOfRange(500_000 - 32_768, 500_000), ends[1].second)
        RemoteChannel.open(file.path).use { channel ->
            channel.position(500_000L - 100)
            channel.read(ByteBuffer.allocate(100))
            assertEquals(0, channel.fetches)
        }
        assertEquals(id, BookIds.known(file))
    }

    /** Listed as it was, its ID read, then replaced by one as long: opened, it is the new file throughout. */
    @Test
    fun theEndsReadOfAFileReplacedSinceAreNotTakenForTheNewOnes() {
        val shareDir = tmp.newFolder("share")
        val old = File(shareDir, "a.cbz").apply { writeBytes(Random(5).nextBytes(200_000)); setLastModified(1_600_000_000_000) }
        Remotes.serve(listOf(FakeRemoteFs.share())) { FakeRemoteFs(shareDir) }
        val file = Remotes.list("/net/s1").single()
        BookIds.of(file)
        val new = Random(6).nextBytes(200_000)
        old.writeBytes(new)
        assertTrue(old.setLastModified(1_600_000_060_000))
        RemoteChannel.open(file.path).use { channel ->
            val read = ByteBuffer.allocate(new.size)
            while (read.hasRemaining() && channel.read(read) >= 0) Unit
            assertArrayEquals(new, read.array())
        }
    }

    /** As folders swapped and swapped back: the ID read meanwhile is the other file's. */
    @Test
    fun theIdOfAFilePutInItsPlaceIsNotKeptForTheFileListed() {
        val shareDir = tmp.newFolder("share")
        val at = File(shareDir, "a.cbz")
        fun put(seed: Int) {
            at.writeBytes(Random(seed).nextBytes(100_000))
            assertTrue(at.setLastModified(1_600_000_000_000 + seed * 60_000))
        }
        Remotes.serve(listOf(FakeRemoteFs.share())) { FakeRemoteFs(shareDir) }
        put(1)
        val file = Remotes.list("/net/s1").single()
        put(2)
        val other = BookIds.of(file)
        assertEquals(expected(Random(2).nextBytes(100_000)), other)
        assertEquals("listed anew", other, BookIds.of(file))
        put(1)
        assertEquals(expected(Random(1).nextBytes(100_000)), BookIds.of(Remotes.list("/net/s1").single()))
    }

    @Test
    fun oneFileIsHashedOnceHoweverManyAsk() {
        val shareDir = tmp.newFolder("share")
        File(shareDir, "a.cbz").writeBytes(Random(4).nextBytes(400_000))
        val fake = FakeRemoteFs(shareDir)
        Remotes.serve(listOf(FakeRemoteFs.share())) { fake }
        val file = Remotes.file("/net/s1/a.cbz") as RemoteFile
        file.fresh()
        val gate = CountDownLatch(1)
        fake.slowReads = 0L..Long.MAX_VALUE
        fake.slow = gate
        val ids = arrayOfNulls<BookId>(4)
        val threads = (0 until 4).map { i -> Thread { ids[i] = BookIds.of(file) }.apply { start() } }
        // One reads, held; the other three wait on its hash (parked on its task) instead of reading again.
        try {
            awaitUntil("three askers to wait on the first one's hash") { threads.count { LockSupport.getBlocker(it) is FutureTask<*> } == 3 }
        } finally {
            gate.countDown()
        }
        awaitUntil("all four askers to get the ID") { threads.none { it.isAlive } }
        assertEquals(1, ids.toSet().size)
        assertEquals(65_536L, fake.bytesRead)
    }

    @Test
    fun locationsTellDeviceVolumesAndShares() {
        assertEquals(BookLocation.DEVICE, BookLocation.of("/storage/emulated/0/Comics/a.cbz"))
        assertEquals(BookLocation.DEVICE, BookLocation.of("/data/user/0/app/cache/incoming/a.cbz"))
        assertEquals("volume:1234-ABCD", BookLocation.of("/storage/1234-ABCD/Comics/a.cbz"))
        assertEquals("volume:1234-ABCD", BookLocation.of("/mnt/media_rw/1234-ABCD/a.cbz"))
        assertEquals("share:s1", BookLocation.of("/net/s1/Comics/a.cbz"))
    }

    @Test
    fun anIdIsFoundThoughTheIndexCannotStoreIt() {
        val first = book("first.cbz", 100, seed = 1)
        BookIds.of(first)
        refuseRows(context, "book_ids.db", "ids")
        val book = book("book.cbz", 200, seed = 2)
        assertEquals(expected(book.readBytes()), BookIds.find(book))
        assertEquals(expected(book.readBytes()), BookIds.known(book))
        // Several at once, and moved.
        val other = book("other.cbz", 300, seed = 3)
        assertEquals(expected(other.readBytes()), BookIds.together { BookIds.of(other) })
        BookIds.moved(first.path, first.path + ".old")
        assertEquals(expected(first.readBytes()), BookIds.last(first.path + ".old"))
        assertNull(BookIds.last(first.path))
        BookIds.removed(first.path + ".old")
        assertNull(BookIds.last(first.path + ".old"))
    }

    @Test
    fun idsAreFoundThoughTheIndexCannotBeOpened() {
        refuseDatabase(context, "book_ids.db")
        BookIds.load()
        val book = book("book.cbz", 200, seed = 2)
        assertEquals(expected(book.readBytes()), BookIds.find(book))
        assertEquals(expected(book.readBytes()), BookIds.known(book))
    }
}
