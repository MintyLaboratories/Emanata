package minty.emanata.ui

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import minty.emanata.compact.Handovers
import minty.emanata.compact.JxlCodec
import minty.emanata.compact.PageWork
import minty.emanata.compact.Pixels
import minty.emanata.data.BookId
import minty.emanata.data.BookIds
import minty.emanata.data.BookRef
import minty.emanata.data.Bookmark
import minty.emanata.data.HistoryItem
import minty.emanata.data.Library
import minty.emanata.data.PageCounts
import minty.emanata.data.OpenBooks
import minty.emanata.data.Prefs
import minty.emanata.data.Thumbs
import minty.emanata.files.FileProblem
import minty.emanata.files.FileWork
import minty.emanata.net.ChangeRefused
import minty.emanata.testing.FakeImages
import minty.emanata.testing.FakeJxl
import minty.emanata.testing.bookId
import minty.emanata.testing.ref
import minty.emanata.testing.whileNotStored
import minty.emanata.util.CacheFiles
import org.apache.commons.compress.archivers.sevenz.SevenZMethod
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import minty.emanata.testing.PrefsDisk
import org.junit.Assert.assertNull

/** Compact and Make compatible as queued: each book rebuilt, and what the library keeps for it follows its new file. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class FileJobsRebuildTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var library: Library
    private lateinit var prefs: Prefs
    private lateinit var jobs: FileJobs
    private val jxl = FakeJxl()

    /** A JPEG as far as its first bytes tell, that the fake transcode shrinks. */
    private fun jpeg(n: Int) = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), n.toByte()) + ByteArray(3000) { (it % 40 + n).toByte() }

    private object Going : FileWork.Progress {
        override val alive = true

        override fun report(done: Long, total: Long) = Unit

        override fun stoppable(can: Boolean) = Unit

        override fun item(name: String, index: Int, count: Int) = Unit
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit().clear().commit()
        library = Library(context)
        prefs = Prefs(context)
        jobs = FileJobs(context, library, prefs) { PageWork(jxl, FakeImages()) }
    }

    private fun sevenZip(name: String, pages: Int): File {
        val file = File(tmp.root, name)
        SevenZOutputFile(file).use { out ->
            // Stored, as a book of JPEGs nearly is.
            out.setContentCompression(SevenZMethod.COPY)
            for (i in 1..pages) {
                val data = jpeg(i)
                val e = out.createArchiveEntry(File(tmp.root, "x"), "$i.jpg")
                e.size = data.size.toLong()
                out.putArchiveEntry(e)
                out.write(data)
                out.closeArchiveEntry()
            }
        }
        return file
    }

    private fun rebuild(book: File, compatible: Boolean = false, inPlace: Boolean = true, skipHidden: Boolean = false): FileWork.Outcome =
        jobs.rebuild(listOf(book.absolutePath), compatible, inPlace, skipHidden, jobs.look(listOf(book.absolutePath)), Going)

    @Test
    fun aBookCompactedInPlaceTakesItsDataAlong() {
        val book = sevenZip("Book.cb7", 3)
        val old = ref(book)
        library.setFavorite(old, true)
        library.setHiddenPages(old, setOf(1), 3)
        library.addHistory(HistoryItem(book.absolutePath, book.name, 1, 2, 5, old.id))
        library.addBookmark(Bookmark(book.absolutePath, book.name, 1, "note", 5, old.id))
        val outcome = rebuild(book) as FileWork.Outcome.Done
        val cbz = File(tmp.root, "Book.cbz")
        assertEquals(cbz.absolutePath, outcome.path)
        assertEquals(listOf(book.absolutePath), outcome.gone)
        assertEquals(1, outcome.count)
        assertTrue(outcome.summary!!.saved > 0)
        assertFalse(book.exists())
        val now = bookId(cbz)
        assertTrue(library.isFavorite(now))
        assertFalse(library.isFavorite(old.id))
        assertEquals(setOf(1), library.hiddenPages(now))
        assertEquals(1, library.historyFor(now)!!.page)
        assertEquals(cbz.absolutePath, library.historyFor(now)!!.path)
        assertEquals(listOf(1), library.bookmarksFor(now).map { it.page })
        assertFalse(library.hasData(old.id))
        assertTrue(jobs.handovers.entries().isEmpty())
    }

    @Test
    fun skippingHiddenPagesLeavesThemOutAndKeepsWhatWasShown() {
        val book = sevenZip("Book.cb7", 3)
        val old = ref(book)
        library.setHiddenPages(old, setOf(1), 3)
        // Shown page 1 is book page 2.
        library.addHistory(HistoryItem(book.absolutePath, book.name, 1, 2, 5, old.id))
        rebuild(book, skipHidden = true) as FileWork.Outcome.Done
        val cbz = File(tmp.root, "Book.cbz")
        assertEquals(listOf("1.jxl", "3.jxl"), ZipFile(cbz).use { z -> z.entries().toList().map { it.name } })
        val now = bookId(cbz)
        assertTrue(library.hiddenPages(now).isEmpty())
        assertEquals(1, library.historyFor(now)!!.page)
    }

    @Test
    fun pagesHiddenOnlineAreLeftOutByTheirPlaceInTheFile() {
        val book = sevenZip("Book.cb7", 3)
        val old = ref(book)
        // Online, pages 0 and 2 are not in the file; page 3 is the file's second.
        library.setPageCounts(old.id, PageCounts(5, 3, setOf(0, 2)))
        library.setHiddenPages(old, setOf(0, 3), 5)
        rebuild(book, skipHidden = true) as FileWork.Outcome.Done
        assertEquals(listOf("1.jxl", "3.jxl"), ZipFile(File(tmp.root, "Book.cbz")).use { z -> z.entries().toList().map { it.name } })
    }

    @Test
    fun besideTheBookTheNewFileTakesTheDataAndTheBookStays() {
        val book = sevenZip("Book.cb7", 2)
        val old = ref(book)
        library.setRead(old, true)
        val outcome = rebuild(book, inPlace = false) as FileWork.Outcome.Done
        assertTrue(book.exists())
        assertTrue(outcome.gone.isEmpty())
        val now = bookId(File(outcome.path!!))
        assertTrue(library.isRead(now))
        assertFalse(library.isRead(old.id))
    }

    /** Converted again beside itself, a book makes the same new book: one that was read since. */
    @Test
    fun aBookConvertedAgainJoinsItsDataToThatOfTheSameNewBook() {
        val book = sevenZip("Book.cb7", 3)
        val old = ref(book)
        library.addHistory(HistoryItem(book.absolutePath, book.name, 0, 3, 5, old.id))
        val first = File((rebuild(book, inPlace = false) as FileWork.Outcome.Done).path!!)
        val made = ref(first)
        library.addHistory(HistoryItem(first.absolutePath, first.name, 2, 3, 6, made.id))
        library.addBookmark(Bookmark(first.absolutePath, first.name, 1, "note", 6, made.id))
        library.setRead(made, true)
        // The original, looked at once more.
        library.addHistory(HistoryItem(book.absolutePath, book.name, 0, 3, 7, old.id))
        library.addBookmark(Bookmark(book.absolutePath, book.name, 0, "start", 7, old.id))
        val second = File((rebuild(book, inPlace = false) as FileWork.Outcome.Done).path!!)
        assertEquals(made.id, bookId(second))
        assertTrue(first.exists())
        assertEquals(listOf("start", "note"), library.bookmarksFor(made.id).map { it.note })
        assertEquals(2, library.historyFor(made.id)!!.page)
        assertTrue(library.isRead(made.id))
        assertFalse(library.hasData(old.id))
    }

    @Test
    fun makeCompatibleGivesTheJpegsBackAndTheBookItsIdAgain() {
        val book = sevenZip("Book.cb7", 2)
        val original = ref(book)
        library.setRead(original, true)
        rebuild(book)
        val cbz = File(tmp.root, "Book.cbz")
        val outcome = rebuild(cbz, compatible = true) as FileWork.Outcome.Done
        assertEquals(1, outcome.count)
        ZipFile(cbz).use { z ->
            assertEquals(listOf("1.jpg", "2.jpg"), z.entries().toList().map { it.name })
            assertTrue(z.getInputStream(z.getEntry("2.jpg")).readBytes().contentEquals(jpeg(2)))
        }
        assertTrue(library.isRead(bookId(cbz)))
        // Nothing left to change.
        val again = rebuild(cbz, compatible = true) as FileWork.Outcome.Done
        assertEquals(0, again.count)
        assertEquals(1, again.summary!!.unchanged)
    }

    @Test
    fun whenALaterBookFailsTheSummaryStillNamesThePagesReencoded() {
        val pixels = Pixels(4, 3, 4, 8, ByteArray(4 * 3 * 4) { (it * 5).toByte() })
        val book = File(tmp.root, "Lossy.cbz")
        ZipOutputStream(book.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("1.jxl"))
            zip.write(jxl.lossy(pixels))
            zip.closeEntry()
        }
        val broken = File(tmp.root, "Broken.cbz").apply { writeBytes(ByteArray(100) { 7 }) }
        val paths = listOf(book.absolutePath, broken.absolutePath)
        val outcome = jobs.rebuild(paths, true, true, false, jobs.look(paths), Going) as FileWork.Outcome.Failed
        assertEquals(1, outcome.done)
        assertEquals(mapOf("Lossy.cbz" to listOf("1.webp")), outcome.summary!!.reencoded)
    }

    @Test
    fun pagesStillJpegXlAreNamedInTheSummary() {
        val pixels = Pixels(4, 3, 4, 8, ByteArray(4 * 3 * 4) { (it * 5).toByte() })
        val book = File(tmp.root, "Mixed.cbz")
        ZipOutputStream(book.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("1.jxl"))
            zip.write(jxl.lossy(pixels))
            zip.closeEntry()
            // A JPEG XL the codec cannot read.
            zip.putNextEntry(ZipEntry("2.jxl"))
            zip.write(FakeJxl.CONTAINER + ByteArray(20))
            zip.closeEntry()
        }
        val outcome = rebuild(book, compatible = true) as FileWork.Outcome.Done
        assertEquals(1, outcome.count)
        assertEquals(mapOf("Mixed.cbz" to listOf("2.jxl")), outcome.summary!!.failed)
    }

    @Test
    fun aBookOpenInTheReaderIsLeftAlone() {
        val book = sevenZip("Open.cb7", 2)
        val bytes = book.readBytes()
        OpenBooks.opened(book.absolutePath)
        try {
            val outcome = rebuild(book) as FileWork.Outcome.Failed
            assertEquals(ChangeRefused.Why.IN_READER, (outcome.error as ChangeRefused).why)
            assertTrue(book.readBytes().contentEquals(bytes))
        } finally {
            OpenBooks.closed(book.absolutePath)
        }
        assertTrue(rebuild(book) is FileWork.Outcome.Done)
    }

    @Test
    fun aBookOpenedWhileItsPagesConvertKeepsItsFile() {
        val book = sevenZip("Late.cb7", 2)
        val old = ref(book)
        library.setRead(old, true)
        // The reader opens the book while its pages convert.
        var opened = false
        val opens = object : JxlCodec by jxl {
            override fun transcode(jpeg: ByteArray, effort: Int): ByteArray? {
                synchronized(this) {
                    if (!opened) OpenBooks.opened(book.absolutePath)
                    opened = true
                }
                return jxl.transcode(jpeg, effort)
            }
        }
        val opening = FileJobs(context, library, prefs) { PageWork(opens, FakeImages()) }
        try {
            val outcome = opening.rebuild(listOf(book.absolutePath), false, true, false, opening.look(listOf(book.absolutePath)), Going)
            assertEquals(ChangeRefused.Why.IN_READER, ((outcome as FileWork.Outcome.Failed).error as ChangeRefused).why)
        } finally {
            OpenBooks.closed(book.absolutePath)
        }
        assertTrue(book.exists())
        assertFalse(File(tmp.root, "Late.cbz").exists())
        assertTrue(library.isRead(old.id))
    }

    @Test
    fun dataLeftBehindWhenTheAppStoppedFollowsOnRecovery() {
        val book = sevenZip("Stopped.cb7", 2)
        val old = ref(book)
        library.setFavorite(old, true)
        // The new file took the book's place; the app stopped before the data followed.
        val cbz = File(tmp.root, "Stopped.cbz")
        ZipOutputStream(cbz.outputStream()).use { zip ->
            for ((name, data) in listOf("1.jxl" to byteArrayOf(1, 2, 3), "2.jxl" to byteArrayOf(4, 5))) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(data)
                zip.closeEntry()
            }
        }
        val new = BookIds.peek(cbz)
        jobs.handovers.add(Handovers.Entry(old.id, new, book.absolutePath, cbz.absolutePath, true, intArrayOf(0, 1), 2))
        book.delete()
        // One whose new file never took its place is let go.
        jobs.handovers.add(Handovers.Entry(old.id, BookId(42), book.absolutePath, File(tmp.root, "Never.cbz").absolutePath, true, intArrayOf(0, 1), 2))
        val folderCover = File(Thumbs.dirIn(context.cacheDir), CacheFiles.nameOf(tmp.root.parent!!, "cover")).apply { parentFile!!.mkdirs() }
        folderCover.writeText("of the old file")
        jobs.recover()
        assertFalse("a folder above may show another cover", folderCover.exists())
        assertTrue(library.isFavorite(new))
        assertFalse(library.isFavorite(old.id))
        assertTrue(jobs.handovers.entries().isEmpty())
    }

    /** Its new file names its pages in UTF-8: the charset the book was read in must not come with its data. */
    @Test
    fun aRebuiltBookIsLeftNoCharsetWhereverTheAppStopped() {
        class Stopped : Error()
        val disk = PrefsDisk(context)
        val book = sevenZip("Named.cb7", 2)
        val old = ref(book)
        val cbz = File(tmp.root, "Named.cbz").apply { writeBytes(ByteArray(300) { it.toByte() }) }
        val new = BookIds.peek(cbz)
        book.delete()
        var at = 0
        do {
            val before = Library(disk)
            before.forgetBooks(setOf(new))
            before.setFavorite(old, true)
            before.setNameCharset(old, "Shift_JIS")
            val stopping = FileJobs(disk, before, prefs)
            stopping.handovers.add(Handovers.Entry(old.id, new, book.absolutePath, cbz.absolutePath, true, intArrayOf(0, 1), 2))
            Handovers.stopped()
            var left = at++
            disk.heard = { if (left-- == 0) throw Stopped() }
            val stopped = runCatching { stopping.recover() }.exceptionOrNull()
            disk.heard = {}
            if (stopped != null && stopped !is Stopped) throw stopped
            Handovers.stopped()
            disk.restart()
            val after = Library(disk)
            FileJobs(disk, after, prefs).recover()
            assertTrue("stopped at $at", after.isFavorite(new))
            assertNull("stopped at $at", after.nameCharset(new))
        } while (stopped != null)
    }

    /** What the library has on storage, as the app would find it had it stopped now. */
    private fun onStorage() = File(context.dataDir, "shared_prefs/library.xml").takeIf { it.isFile }?.readText().orEmpty()

    /** The app may stop right after: its new file is in place, and nothing else tells of the data. */
    @Test
    fun dataThatCannotBeStoredIsHandedOverAgain() {
        val book = sevenZip("Book.cb7", 2)
        library.setFavorite(ref(book), true)
        whileNotStored(context, "library") { rebuild(book) }
        val now = bookId(File(tmp.root, "Book.cbz"))
        assertEquals(now, jobs.handovers.entries().single().new)
        assertFalse(now.hex in onStorage())
        jobs.recover()
        assertTrue(library.isFavorite(now))
        assertTrue(jobs.handovers.entries().isEmpty())
        assertTrue(now.hex in onStorage())
    }

    /** The new file is in place by then, so its data follows as it is opened. */
    @Test
    fun dataFollowsTheNewFileOfABookThatCouldNotBeDeleted() {
        val book = sevenZip("Held.cb7", 2)
        val old = ref(book)
        library.setFavorite(old, true)
        val outcome = FileInputStream(book).use { rebuild(book) }
        // Some systems delete an open file.
        assumeTrue(book.exists())
        assertEquals(FileProblem.Kind.NOT_DELETED, ((outcome as FileWork.Outcome.Failed).error as FileProblem).kind)
        val cbz = File(tmp.root, "Held.cbz")
        val now = bookId(cbz)
        assertFalse(library.isFavorite(now))
        jobs.recoverAt(cbz.absolutePath)
        assertTrue(library.isFavorite(now))
        assertFalse(library.hasData(old.id))
        assertTrue(jobs.handovers.entries().isEmpty())
        // The index still knows the book left there.
        assertEquals(old.id, BookIds.known(book))
    }

    @Test
    fun dataWaitsWhileTheNewFilesDriveIsAway() {
        val drive = tmp.newFolder("Drive")
        val book = sevenZip("Drive/Away.cb7", 2)
        val old = ref(book)
        library.setFavorite(old, true)
        val cbz = File(drive, "Away.cbz").apply { writeBytes(ByteArray(300) { it.toByte() }) }
        val new = BookIds.peek(cbz)
        book.delete()
        val away = File(tmp.root, "Unplugged")
        // Back at the next start, then only as the book is opened.
        for (back in listOf<(FileJobs) -> Unit>({ it.recover() }, { it.recoverAt(cbz.absolutePath) })) {
            library.setFavorite(old, true)
            library.setFavorite(BookRef(new, cbz.absolutePath), false)
            jobs.handovers.add(Handovers.Entry(old.id, new, book.absolutePath, cbz.absolutePath, true, intArrayOf(0, 1), 2))
            Handovers.stopped()
            assertTrue(drive.renameTo(away))
            jobs.recover()
            assertEquals(1, jobs.handovers.entries().size)
            assertFalse(library.isFavorite(new))
            assertTrue(away.renameTo(drive))
            back(jobs)
            assertTrue(library.isFavorite(new))
            assertTrue(jobs.handovers.entries().isEmpty())
        }
    }

    @Test
    fun aBookOfALongNameIsCompactedInPlaceAndBeside() {
        val name = "n".repeat(240)
        val book = sevenZip("$name.cb7", 2)
        val beside = File((rebuild(book, inPlace = false) as FileWork.Outcome.Done).path!!)
        assertEquals("$name.cbz", beside.name)
        // That name taken: cut short for what tells them apart.
        val another = File((rebuild(book, inPlace = false) as FileWork.Outcome.Done).path!!)
        assertEquals(255, another.name.length)
        assertTrue(another.name.endsWith("n (compacted).cbz"))
        assertTrue(beside.delete())
        assertEquals("$name.cbz", File((rebuild(book) as FileWork.Outcome.Done).path!!).name)
        assertFalse(book.exists())
    }

    @Test
    fun withoutLibjxlNothingIsTouched() {
        val book = sevenZip("Book.cb7", 1)
        val none = FileJobs(context, library, prefs) { null }
        val outcome = none.rebuild(listOf(book.absolutePath), false, true, false, none.look(listOf(book.absolutePath)), Going)
        assertTrue(outcome is FileWork.Outcome.Failed)
        assertTrue(book.exists())
    }
}
