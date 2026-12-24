package minty.emanata.data

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import minty.emanata.ai.ProcessedStore
import minty.emanata.catalog.CatalogThumbs
import minty.emanata.compact.Compactor
import minty.emanata.compact.UpscaledPages
import minty.emanata.files.FileWork
import minty.emanata.net.FakeRemoteFs
import minty.emanata.net.Listings
import minty.emanata.net.RemoteCache
import minty.emanata.net.Remotes
import minty.emanata.reader.NestedArchives
import minty.emanata.reader.PageSeams
import minty.emanata.reader.PageSizes
import minty.emanata.reader.PreviewStore
import minty.emanata.testing.awaitUntil
import minty.emanata.testing.bookId
import minty.emanata.util.CacheFiles
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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
import java.util.concurrent.Semaphore

/** What the app can make again is cleared whole, or for one book by its ID; library data never. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BookCachesTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var cache: File

    private val a = BookId(0xaa)
    private val b = BookId(0xbb)

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        cache = context.cacheDir
        cache.listFiles()?.forEach { it.deleteRecursively() }
        BookFactsCache.reset()
    }

    @After
    fun tearDown() = Remotes.serve(emptyList()) { throw AssertionError("no shares") }

    /** A cache file of [id] in [dir], named as the stores name theirs. */
    private fun fileOf(dir: File, id: BookId, name: String = "0") = File(dir, "${id.hex}-$name.bin").apply {
        parentFile!!.mkdirs()
        writeBytes(ByteArray(100))
    }

    private val perBook get() = listOf(
        PageSizes.dirIn(cache), PageSeams.dirIn(cache), PreviewStore.dirIn(cache), ProcessedStore.dirIn(cache), NestedArchives.dirIn(cache)
    )

    @Test
    fun forgettingABookDropsOnlyItsCachedFiles() {
        val facts = BookFactsCache(context)
        facts.put(a, BookFacts(10, 0))
        facts.put(b, BookFacts(12, 0))
        for (dir in perBook) {
            fileOf(dir, a)
            fileOf(dir, a, "1")
            fileOf(dir, b)
        }
        BookCaches.forget(context, a)
        for (dir in perBook) assertEquals(listOf("${b.hex}-0.bin"), dir.list()!!.toList())
        assertNull(facts.get(a))
        assertNotNull(facts.get(b))
    }

    @Test
    fun aDeletedBookLosesItsCacheUnlessACopyElsewhereKeepsIt() {
        val library = Library(context)
        val shelf = tmp.newFolder("Shelf")
        val one = File(shelf, "one.cbz").apply { writeBytes(ByteArray(300) { it.toByte() }) }
        val two = File(shelf, "two.cbz").apply { writeBytes(ByteArray(400) { it.toByte() }) }
        val copy = File(tmp.newFolder("Other"), "two.cbz").apply { writeBytes(two.readBytes()) }
        val idOne = bookId(one)
        val idTwo = bookId(two)
        bookId(copy)
        library.setRead(BookRef(idOne, one.path), true)
        fileOf(PageSizes.dirIn(cache), idOne)
        fileOf(PageSizes.dirIn(cache), idTwo)
        shelf.deleteRecursively()
        BookCaches.deleted(context, library, shelf.path)
        assertEquals(listOf("${idTwo.hex}-0.bin"), PageSizes.dirIn(cache).list()!!.toList())
        // What the library keeps by ID stays for copies elsewhere.
        assertTrue(library.isRead(idOne))
    }

    @Test
    fun aRemovedShareLosesItsCacheButNotThatOfBooksElsewhere() {
        val gone = tmp.newFolder("Share A")
        val other = tmp.newFolder("Share B")
        val device = tmp.newFolder("Device")
        fun book(dir: File, name: String, size: Int) = File(dir, name).writeBytes(ByteArray(size) { it.toByte() })
        for ((i, name) in listOf("one.cbz", "two.cbz", "three.cbz", "lost.cbz").withIndex()) book(gone, name, 300 + i)
        book(device, "two.cbz", 301)
        book(other, "three.cbz", 302)
        var shares = listOf(FakeRemoteFs.share(), FakeRemoteFs.share("s2", "Share B"))
        Remotes.serve({ shares }, listingsDir = Listings.dirIn(cache)) { FakeRemoteFs(if (it.id == "s1") gone else other) }
        for (root in listOf("/net/s1", "/net/s2")) Remotes.list(root)
        val (one, two, three, four) = listOf("one", "two", "three", "lost").map { bookId(Remotes.file("/net/s1/$it.cbz")) }
        bookId(File(device, "two.cbz"))
        bookId(Remotes.file("/net/s2/three.cbz"))
        // Its copy elsewhere is no longer there.
        book(device, "lost.cbz", 303)
        File(device, "lost.cbz").let {
            assertEquals(four, bookId(it))
            it.delete()
        }
        val library = Library(context)
        library.addHistory(HistoryItem("/net/s1/one.cbz", "one.cbz", 2, 10, 1000, one))
        val stores = perBook + Thumbs.dirIn(cache)
        fun byPath(dir: File, path: String) = File(dir, CacheFiles.nameOf("$path|1|2", "k", ends = '|'))
        for (dir in stores) {
            for (id in listOf(one, two, three, four)) fileOf(dir, id)
            for (id in listOf("s1", "s2")) byPath(dir, "/net/$id/Unread.cbz").writeBytes(ByteArray(10))
        }
        val covers = CatalogThumbs.dirIn(cache).apply { mkdirs() }
        for (id in listOf("s1", "s2")) File(covers, CacheFiles.shareTag("/net/$id") + "aa").writeBytes(ByteArray(10))
        val facts = BookFactsCache(context)
        for (id in listOf(one, two)) facts.put(id, BookFacts(10, 0))
        assertTrue(File(Listings.dirIn(cache), "s1").exists())

        shares = shares.drop(1)
        Remotes.changed("s1")
        BookCaches.shareRemoved(context, library, "s1")

        for (dir in stores) {
            val left = listOf("${two.hex}-0.bin", "${three.hex}-0.bin", byPath(dir, "/net/s2/Unread.cbz").name)
            assertEquals(dir.name, left.sorted(), dir.list()!!.sorted())
        }
        assertEquals(listOf("net_s2_aa"), covers.list()!!.toList())
        assertNull(facts.get(one))
        assertNotNull(facts.get(two))
        assertEquals(emptySet<BookId>(), BookIds.knownUnder("/net/s1"))
        assertEquals(setOf(three), BookIds.knownUnder("/net/s2"))
        assertEquals(listOf("s2"), Listings.dirIn(cache).list()!!.toList())
        assertEquals("its history stays", 1, library.history().size)
    }

    @Test
    fun carriedPagesTakeTheirSizesAlongAndTheFactsOnlyWhenEveryPageIsTheSame() {
        val names = listOf("1.jpg", "2.jpg")
        val sizes = PageSizes(PageSizes.dirIn(cache))
        sizes.write("id:${a.hex}", names, arrayOf(intArrayOf(1, 2), intArrayOf(3, 4)))
        BookFactsCache(context).put(a, BookFacts(2, 2014))
        // One page made anew: the facts are left to be read again.
        BookCaches.carry(context, a, b, intArrayOf(0, 1), BookCaches.SamePages(intArrayOf(1), names, listOf("1.jxl", "2.jpg")), move = false)
        val read = sizes.read("id:${b.hex}", listOf("1.jxl", "2.jpg"))!!
        assertNull(read[0])
        assertEquals(listOf(3, 4), read[1]!!.toList())
        assertNull(BookFactsCache(context).get(b))
        // Every page the same, but in another order: the facts are left too.
        val c = BookId(0xcc)
        BookCaches.carry(context, a, c, intArrayOf(1, 0), BookCaches.SamePages(intArrayOf(0, 1), names, listOf("2.jpg", "1.jpg")), move = false)
        assertEquals(listOf(1, 2), sizes.read("id:${c.hex}", listOf("2.jpg", "1.jpg"))!![1]!!.toList())
        assertNull(BookFactsCache(context).get(c))
        // Every page the same, in order: the facts come along, and moved, the old book keeps none.
        val d = BookId(0xdd)
        BookCaches.carry(context, a, d, intArrayOf(0, 1), BookCaches.SamePages(intArrayOf(0, 1), names, names), move = true)
        assertEquals(BookFacts(2, 2014), BookFactsCache(context).get(d))
        assertNull(BookFactsCache(context).get(a))
        assertNull(sizes.read("id:${a.hex}", names))
    }

    @Test
    fun workFilesOfAConversionCutOffAreClearedButNotOfOneRunning() {
        FileWork.reset()
        val scratch = Compactor.scratchIn(context)
        val piece = File(scratch, "book-1/0")
        val go = Semaphore(0)
        try {
            val none = BookCaches.bytes(context)
            piece.parentFile!!.mkdirs()
            piece.writeBytes(ByteArray(100))
            FileWork.start(FileWork.Kind.COMPACT, "a.cbz") {
                go.acquire()
                FileWork.Outcome.Done(null)
            }
            assertEquals(none, BookCaches.bytes(context))
            BookCaches.clear(context)
            assertTrue(piece.exists())
            go.release()
            awaitUntil("it to end") { !FileWork.busy }
            val left = BookCaches.bytes(context)
            BookCaches.clear(context)
            assertEquals(4096, left - BookCaches.bytes(context))
            assertTrue(scratch.list().isNullOrEmpty())
            assertEquals(emptyList<String>(), context.noBackupFilesDir.list().orEmpty().filter { it.startsWith("compact-") })
        } finally {
            go.release()
            FileWork.reset()
        }
    }

    @Test
    fun clearingTheCacheEmptiesEveryStoreAndKeepsLibraryData() {
        val library = Library(context)
        library.setRead(BookRef(a, "/storage/emulated/0/Comics/a.cbz"), true)
        BookFactsCache(context).put(a, BookFacts(10, 0))
        val book = File(tmp.newFolder("Shelf"), "one.cbz").apply { writeBytes(ByteArray(300)) }
        bookId(book)
        val kept = File(book.parentFile, "kept.cbz").apply { writeBytes(ByteArray(400)) }
        val keptId = bookId(kept)
        library.setRead(BookRef(keptId, kept.path), true)
        for (dir in perBook + listOf(Thumbs.dirIn(cache), RemoteCache.dirIn(cache), Listings.dirIn(cache))) fileOf(dir, a)
        val before = BookCaches.bytes(context)
        assertTrue(before >= 7 * 4096)
        fileOf(UpscaledPages.dirIn(context), a)
        assertEquals(before + 4096, BookCaches.bytes(context))
        BookCaches.clear(context)
        for (dir in perBook + listOf(Thumbs.dirIn(cache), RemoteCache.dirIn(cache), Listings.dirIn(cache), UpscaledPages.dirIn(context))) {
            assertTrue(dir.list().isNullOrEmpty())
        }
        assertNull(BookFactsCache(context).get(a))
        assertNull(BookIds.known(book.path, book.length(), book.lastModified()))
        // Where a book the library keeps data for is stays known: another copy of it may be deleted.
        assertEquals(keptId, BookIds.known(kept.path, kept.length(), kept.lastModified()))
        assertTrue(library.isRead(a))
    }
}
