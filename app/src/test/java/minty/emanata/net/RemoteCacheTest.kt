package minty.emanata.net

import minty.emanata.testing.Xxh3Port
import minty.emanata.data.BookIds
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
import java.io.Closeable
import java.io.File
import java.io.InterruptedIOException

class RemoteCacheTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var share: File
    private lateinit var cacheDir: File
    private lateinit var fake: FakeRemoteFs

    @Before
    fun setUp() {
        share = tmp.newFolder("share")
        cacheDir = tmp.newFolder("cache")
        for (i in 1..3) File(share, "$i.cbr").writeBytes(ByteArray(1000 * i) { (it + i).toByte() })
        fake = FakeRemoteFs(share)
        Remotes.serve(listOf(FakeRemoteFs.share())) { fake }
        RemoteCache.limitBytes = RemoteCache.DEFAULT_LIMIT_BYTES
        BookIds.reset()
        BookIds.hasher = Xxh3Port
    }

    @After
    fun tearDown() {
        Remotes.serve(emptyList()) { throw AssertionError("no shares") }
        RemoteCache.limitBytes = RemoteCache.DEFAULT_LIMIT_BYTES
        BookIds.reset()
    }

    private fun remote(name: String) = Remotes.file("/net/s1/$name") as RemoteFile

    @Test
    fun aFetchedCopyIsReusedUntilTheFileChanges() {
        val copy = RemoteCache.fetch(remote("2.cbr"), cacheDir)
        assertArrayEquals(File(share, "2.cbr").readBytes(), copy.readBytes())
        assertEquals("cbr", copy.extension)
        val read = fake.bytesRead
        assertEquals(copy, RemoteCache.fetch(remote("2.cbr"), cacheDir))
        assertEquals(copy, RemoteCache.cached(remote("2.cbr"), cacheDir))
        assertEquals(read, fake.bytesRead)
        File(share, "2.cbr").writeBytes(ByteArray(5))
        val again = RemoteCache.fetch(remote("2.cbr"), cacheDir)
        assertEquals(5L, again.length())
    }

    @Test
    fun aBookFetchedMeanwhileIsKeptOnceAndReadOn() {
        var other: File? = null
        var reading: java.io.InputStream? = null
        val copy = RemoteCache.fetch(remote("2.cbr"), cacheDir) { _, _ ->
            other = RemoteCache.fetch(remote("2.cbr"), cacheDir).also { reading = it.inputStream() }
        }
        assertEquals(other, copy)
        reading!!.use { assertArrayEquals(File(share, "2.cbr").readBytes(), it.readBytes()) }
        assertEquals(listOf(copy.name), RemoteCache.dirIn(cacheDir).list()!!.toList())
    }

    @Test
    fun aFileReplacedSinceItWasListedIsNotFoundInTheCacheOnceAskedForAnew() {
        Remotes.list("/net/s1")
        val copy = RemoteCache.fetch(remote("2.cbr"), cacheDir)
        File(share, "2.cbr").writeBytes(ByteArray(5))
        assertEquals("as last listed", copy, RemoteCache.cached(remote("2.cbr"), cacheDir))
        // Unanswered, what is known stays.
        fake.offline = true
        assertEquals(copy, RemoteCache.cached(remote("2.cbr").apply { refresh() }, cacheDir))
        fake.offline = false
        Remotes.retry("s1")
        assertNull(RemoteCache.cached(remote("2.cbr").apply { refresh() }, cacheDir))
    }

    @Test
    fun aCopyIsKeptByBookIdAndGoesWithIt() {
        val copy = RemoteCache.fetch(remote("2.cbr"), cacheDir)
        // The same book at another path finds the copy without fetching it again.
        File(share, "2.cbr").copyTo(File(share, "moved.cbr"))
        File(share, "moved.cbr").setLastModified(File(share, "2.cbr").lastModified())
        val read = fake.bytesRead
        assertEquals(copy, RemoteCache.fetch(remote("moved.cbr"), cacheDir))
        assertEquals("only its ends are read for its ID", read + 2000, fake.bytesRead)
        RemoteCache.forget(setOf(BookIds.of(remote("2.cbr"))), cacheDir)
        assertFalse(copy.exists())
        assertNull(RemoteCache.cached(remote("2.cbr"), cacheDir))
    }

    @Test
    fun whatIsNamedByItsPathGoesWithItsShare() {
        Remotes.list("/net/s1")
        // Its ID cannot be read, so its pages are kept by its path.
        fake.offline = true
        val pages = RemoteCache.pagesOf(remote("1.cbr"), cacheDir).apply { mkdirs(); File(this, "0").writeBytes(ByteArray(1)) }
        RemoteCache.forget(emptySet(), cacheDir, "s1")
        assertTrue("in use", pages.exists())
        RemoteCache.release(pages, cacheDir)
        RemoteCache.forget(emptySet(), cacheDir, "s2")
        assertTrue("another share's", pages.exists())
        RemoteCache.forget(emptySet(), cacheDir, "s1")
        assertFalse(pages.exists())
    }

    @Test
    fun onAShareSendingFilesOnlyWholeTheIdComesFromTheCopy() {
        fake.seekable = false
        assertNull(BookIds.find(remote("2.cbr")))
        assertEquals(0L, fake.bytesRead)
        val copy = RemoteCache.fetch(remote("2.cbr"), cacheDir)
        assertEquals(2000L, fake.bytesRead)
        val id = BookIds.known(remote("2.cbr"))
        assertEquals(BookIds.of(copy), id)
        assertEquals(copy, RemoteCache.cached(remote("2.cbr"), cacheDir))
        // The same book elsewhere is fetched for its ID, then shares the one copy.
        File(share, "2.cbr").copyTo(File(share, "again.cbr"))
        assertEquals(copy, RemoteCache.fetch(remote("again.cbr"), cacheDir))
        assertEquals(id, BookIds.known(remote("again.cbr")))
        assertEquals(1, RemoteCache.dirIn(cacheDir).listFiles()!!.size)
    }

    @Test
    fun theLeastRecentlyUsedCopiesGoPastTheLimit() {
        RemoteCache.limitBytes = 5000
        val one = RemoteCache.fetch(remote("1.cbr"), cacheDir)
        one.setLastModified(1_000)
        val two = RemoteCache.fetch(remote("2.cbr"), cacheDir)
        two.setLastModified(2_000)
        RemoteCache.fetch(remote("3.cbr"), cacheDir)
        assertFalse(one.exists())
        assertTrue(two.exists())
        assertEquals(5000L, RemoteCache.dirIn(cacheDir).listFiles()!!.sumOf { it.length() })
    }

    @Test
    fun aCopyInUseIsNotTrimmedAndOneNotThereAsksNothing() {
        assertNull(RemoteCache.withCopy(remote("1.cbr"), cacheDir) { throw AssertionError("no copy") })
        assertEquals(0L, fake.bytesRead)
        val copy = RemoteCache.fetch(remote("1.cbr"), cacheDir)
        val length = RemoteCache.withCopy(remote("1.cbr"), cacheDir) {
            RemoteCache.trim(RemoteCache.dirIn(cacheDir), maxBytes = 0)
            it.length()
        }
        assertEquals(1000L, length)
        assertTrue(copy.exists())
        RemoteCache.trim(RemoteCache.dirIn(cacheDir), maxBytes = 0)
        assertFalse(copy.exists())
    }

    /** A reader may take a copy into use while trimming still looks at others. */
    @Test
    fun aCopyTakenIntoUseWhileTrimmingStays() {
        val one = RemoteCache.fetch(remote("1.cbr"), cacheDir)
        val two = RemoteCache.fetch(remote("2.cbr"), cacheDir)
        var held: Closeable? = null
        val dir = object : File(RemoteCache.dirIn(cacheDir).path) {
            override fun listFiles(): Array<File> = arrayOf(
                object : File(one.path) {
                    override fun lastModified(): Long = super.lastModified().also { if (held == null) held = RemoteCache.held(two) }
                },
                two
            )
        }
        RemoteCache.trim(dir, maxBytes = 0)
        assertFalse(one.exists())
        assertTrue(two.exists())
        held!!.close()
        RemoteCache.trim(dir, maxBytes = 0)
        assertFalse(two.exists())
    }

    /** Written over at the same size once its ID was found, before it is opened for copying. */
    @Test
    fun aCopyOfAFileReplacedAfterItsIdWasFoundIsKeptByItsOwn() {
        val file = File(share, "2.cbr")
        val old = file.copyTo(File(tmp.newFolder("aside"), "old.cbr"))
        val new = ByteArray(2000) { (it * 7).toByte() }
        BookIds.of(remote("2.cbr"))
        fake.step = { what, done ->
            if (what == "open 2.cbr" && !done) {
                file.writeBytes(new)
                file.setLastModified(file.lastModified() + 60_000)
            }
        }
        val copy = RemoteCache.fetch(remote("2.cbr"), cacheDir)
        fake.step = { _, _ -> }
        assertArrayEquals(new, copy.readBytes())
        assertEquals(copy, RemoteCache.cached(remote("2.cbr"), cacheDir))
        old.copyTo(File(share, "old.cbr"))
        assertArrayEquals("the old version elsewhere", old.readBytes(), RemoteCache.fetch(remote("old.cbr"), cacheDir).readBytes())
        assertEquals("found anew", copy, RemoteCache.fetch(remote("2.cbr"), cacheDir))
    }

    @Test
    fun aFileLargerThanTheCacheIsRefused() {
        RemoteCache.limitBytes = 2500
        try {
            RemoteCache.fetch(remote("3.cbr"), cacheDir)
            fail("fetched past the limit")
        } catch (e: RemoteCache.TooLargeException) {
            assertEquals(3000L, e.size)
        }
    }

    @Test
    fun aCanceledFetchLeavesNothing() {
        try {
            RemoteCache.fetch(remote("3.cbr"), cacheDir, canceled = { true })
            fail("not canceled")
        } catch (e: InterruptedIOException) {
            // Expected.
        }
        assertEquals(0, RemoteCache.dirIn(cacheDir).listFiles()!!.size)
        assertNull(RemoteCache.cached(remote("3.cbr"), cacheDir))
    }

    @Test
    fun progressCountsUpToTheSize() {
        var last = 0L to 0L
        RemoteCache.fetch(remote("3.cbr"), cacheDir) { done, total -> last = done to total }
        assertEquals(3000L to 3000L, last)
    }

    @Test
    fun keptPagesInUseTwiceStayUntilBothLetGo() {
        val pages = RemoteCache.pagesOf(remote("1.cbr"), cacheDir).apply { mkdirs() }
        File(pages, "001.png").writeBytes(ByteArray(4000))
        assertEquals(pages, RemoteCache.pagesOf(remote("1.cbr"), cacheDir))
        RemoteCache.limitBytes = 0
        RemoteCache.release(pages, cacheDir)
        assertTrue("still in use", File(pages, "001.png").isFile)
        RemoteCache.release(pages, cacheDir)
        assertFalse("trimmed once let go", pages.exists())
    }
}
