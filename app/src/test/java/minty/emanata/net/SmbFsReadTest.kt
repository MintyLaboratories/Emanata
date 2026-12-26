package minty.emanata.net

import minty.emanata.data.BookIds
import minty.emanata.net.FakeSmbServer.Answer
import minty.emanata.net.FakeSmbServer.Drop
import minty.emanata.testing.Waits
import minty.emanata.testing.Xxh3Port
import minty.emanata.testing.awaitUntil
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/** Files on SMB shares read by the real client against [FakeSmbServer] while they are replaced there. */
class SmbFsReadTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @get:Rule
    val limit: Timeout = Timeout(Waits.LIVENESS_MS, TimeUnit.MILLISECONDS)

    private lateinit var dir: File
    private lateinit var files: FakeSmbFiles
    private lateinit var server: FakeSmbServer
    private lateinit var fs: SmbFs

    @Before
    fun setUp() {
        dir = tmp.newFolder("share")
        files = FakeSmbFiles(dir)
        server = FakeSmbServer(listOf(FakeSmbServer.SMB_2_1), sessions = { Answer() }, files = files)
        fs = SmbFs(Share("s1", "Share A", SharePath("127.0.0.1", server.port, "books", ""), "user", "secret"))
    }

    @After
    fun tearDown() {
        fs.close()
        server.close()
    }

    private fun put(path: String, bytes: ByteArray) = File(dir, path).apply { writeBytes(bytes) }.setLastModified(TIME)

    /** Drops the connection at the next read. */
    private fun dropNextRead() {
        val once = AtomicBoolean(true)
        server.drop = { if (it.startsWith("read ") && once.getAndSet(false)) Drop.BEFORE else Drop.NONE }
    }

    private fun RemoteInput.at(position: Long, count: Int) = ByteArray(count).also { assertEquals(count, readFully(position, it, 0, count)) }

    /** A server keeps a folder deleted, moved away too, until whoever has it open closes it. */
    @Test
    fun aFolderListedIsNotKeptOpen() {
        File(dir, "Shelf").mkdirs()
        put("Shelf/a.cbz", ByteArray(3))
        FakeSmbServer(listOf(FakeSmbServer.SMB_3_0_2), sessions = { Answer() }, files = files, canLease = true).use { leasing ->
            val fs = SmbFs(Share("s2", "Share B", SharePath("127.0.0.1", leasing.port, "books", ""), "user", "secret"))
            try {
                repeat(2) { assertEquals(listOf("a.cbz"), fs.list("Shelf").map { it.name }) }
                assertEquals(0, files.handles)
            } finally {
                fs.close()
            }
        }
    }

    @Test
    fun aFileIsReadOnAfterTheConnectionDrops() {
        val bytes = Random(1).nextBytes(10_000)
        put("a.cbz", bytes)
        fs.open("a.cbz").use { input ->
            assertArrayEquals(bytes.copyOf(100), input.at(0, 100))
            dropNextRead()
            assertArrayEquals(bytes.copyOfRange(5_000, 5_100), input.at(5_000, 100))
        }
        assertEquals(2, server.connections.get())
    }

    @Test
    fun aFileReplacedWhileTheConnectionWasDownIsNotReadOnAsTheOneBefore() {
        val bytes = Random(1).nextBytes(10_000)
        for ((size, time) in listOf(10_000 to TIME + 60_000, 9_000 to TIME)) {
            put("a.cbz", bytes)
            fs.open("a.cbz").use { input ->
                assertArrayEquals(bytes.copyOf(100), input.at(0, 100))
                files.replace("a.cbz", Random(2).nextBytes(size), time)
                dropNextRead()
                assertThrows(IOException::class.java) { input.at(5_000, 100) }
                assertThrows(IOException::class.java) { input.at(5_000, 100) }
            }
            // Opened anew, it is the file there now.
            fs.open("a.cbz").use { assertEquals(size.toLong(), it.length) }
        }
    }

    @Test
    fun aFileReplacedWhileReadIsReadToItsEndThoughTheSecondConnectionFindsAnother() {
        val bytes = Random(1).nextBytes(SmbFs.STRIPE_FROM_BYTES + 500_000)
        put("a.cbz", bytes)
        fs.open("a.cbz").use { input ->
            files.replace("a.cbz", Random(2).nextBytes(bytes.size), TIME + 60_000)
            // The second connection is made while the first reads, and opens the file by its name.
            awaitUntil("the file opened over the second connection") {
                assertTrue("other bytes", bytes.contentEquals(input.at(0, bytes.size)))
                server.events.count { it == "open a.cbz" } >= 2
            }
            assertTrue("other bytes", bytes.contentEquals(input.at(0, bytes.size)))
            // Found to be another once, it is not looked at again.
            assertEquals(2, server.events.count { it == "open a.cbz" })
        }
    }

    /** Written over in place, the file keeps its size: only its time tells. */
    @Test
    fun aCopyOfAFileWrittenOverMeanwhileIsMadeAnew() {
        val before = Random(1).nextBytes(6_000_000)
        val after = Random(2).nextBytes(before.size)
        put("a.cbz", before)
        val share = Share("s1", "Share A", SharePath("127.0.0.1", server.port, "books", ""), "user", "secret")
        Remotes.serve(listOf(share)) { fs }
        BookIds.reset()
        BookIds.hasher = Xxh3Port
        try {
            val file = Remotes.file("/net/s1/a.cbz") as RemoteFile
            BookIds.of(file)
            val reads = AtomicInteger()
            server.drop = {
                if (it.startsWith("read ") && reads.incrementAndGet() == 3) File(dir, "a.cbz").run {
                    writeBytes(after)
                    setLastModified(TIME + 60_000)
                }
                Drop.NONE
            }
            assertTrue("bytes of both", after.contentEquals(RemoteCache.fetch(file, tmp.newFolder("cache")).readBytes()))
            // One written over all the time is never taken for whole.
            server.drop = {
                if (it.startsWith("read ")) File(dir, "a.cbz").setLastModified(TIME + 60_000L * reads.incrementAndGet())
                Drop.NONE
            }
            assertThrows(IOException::class.java) { RemoteCache.fetch(file, tmp.newFolder("other")) }
            assertEquals(emptyList<String>(), RemoteCache.dirIn(File(tmp.root, "other")).list()!!.toList())
        } finally {
            server.drop = { Drop.NONE }
            Remotes.serve(emptyList()) { throw AssertionError("no shares") }
            BookIds.reset()
        }
    }

    /** Open as it was, its ID read once another is in its place: its pages must not be kept as the other's. */
    @Test
    fun pagesOfAFileReplacedAsItOpensAreKeptApartFromTheNewOnes() {
        put("s.cbr", Random(1).nextBytes(100_000))
        Remotes.serve(listOf(Share("s1", "Share A", SharePath("127.0.0.1", server.port, "books", ""), "user", "secret"))) { fs }
        BookIds.reset()
        BookIds.hasher = Xxh3Port
        try {
            val cache = tmp.newFolder("cache")
            val file = Remotes.list("/net/s1").single()
            val replaced = AtomicBoolean()
            server.drop = {
                if (it == "open s.cbr" && replaced.compareAndSet(false, true)) files.replace("s.cbr", Random(2).nextBytes(100_000), TIME + 60_000)
                Drop.NONE
            }
            val pages = RemoteCache.pagesOf(file, cache)
            assertTrue(replaced.get())
            assertNotEquals(pages, RemoteCache.pagesOf(Remotes.list("/net/s1").single(), cache))
        } finally {
            server.drop = { Drop.NONE }
            Remotes.serve(emptyList()) { throw AssertionError("no shares") }
            BookIds.reset()
        }
    }

    @Test
    fun aConnectionDroppedOnceAFileIsCopiedCostsNoCopyUnlessTheFileChanged() {
        val before = Random(1).nextBytes(6_000_000)
        val after = Random(2).nextBytes(before.size)
        val share = Share("s1", "Share A", SharePath("127.0.0.1", server.port, "books", ""), "user", "secret")
        Remotes.serve(listOf(share)) { fs }
        BookIds.reset()
        BookIds.hasher = Xxh3Port
        try {
            for (changes in listOf(false, true)) {
                put("a.cbz", before)
                val file = Remotes.file("/net/s1/a.cbz") as RemoteFile
                val copied = AtomicBoolean()
                val dropped = AtomicBoolean()
                val readAfter = AtomicInteger()
                server.drop = {
                    if (it == "stat a.cbz" && copied.get() && dropped.compareAndSet(false, true)) {
                        if (changes) files.replace("a.cbz", after, TIME + 60_000)
                        Drop.BEFORE
                    } else {
                        if (it.startsWith("read ") && dropped.get()) readAfter.incrementAndGet()
                        Drop.NONE
                    }
                }
                val copy = RemoteCache.fetch(file, tmp.newFolder("cache $changes")) { done, total -> if (done == total) copied.set(true) }
                assertTrue("dropped", dropped.get())
                assertTrue("other bytes", (if (changes) after else before).contentEquals(copy.readBytes()))
                assertEquals("read again", changes, readAfter.get() > 0)
            }
        } finally {
            server.drop = { Drop.NONE }
            Remotes.serve(emptyList()) { throw AssertionError("no shares") }
            BookIds.reset()
        }
    }

    private companion object {
        const val TIME = 1_600_000_000_000L
    }
}
