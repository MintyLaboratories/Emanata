package minty.emanata.ui

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.os.Environment
import androidx.test.core.app.ApplicationProvider
import minty.emanata.compact.Handovers
import minty.emanata.compact.OutputMarks
import minty.emanata.compact.PageWork
import minty.emanata.data.BookId
import minty.emanata.data.BookIds
import minty.emanata.data.BookRef
import minty.emanata.data.Bookmark
import minty.emanata.data.HistoryItem
import minty.emanata.data.Library
import minty.emanata.data.OpenBooks
import minty.emanata.data.OutputLocation
import minty.emanata.data.Prefs
import minty.emanata.files.ConvertRates
import minty.emanata.files.FileClipboard
import minty.emanata.files.FileProblem
import minty.emanata.files.FileWork
import minty.emanata.files.ShareSpace
import minty.emanata.files.ShareUpload
import minty.emanata.files.WorkRates
import minty.emanata.net.ChangeRefused
import minty.emanata.net.DavFs
import minty.emanata.net.FakeDavServer
import minty.emanata.net.FakeRemoteFs
import minty.emanata.net.FakeRemoteFs.Change
import minty.emanata.net.FakeSmbFiles
import minty.emanata.net.FakeSmbServer
import minty.emanata.net.RemoteCache
import minty.emanata.net.RemoteException
import minty.emanata.net.RemoteFile
import minty.emanata.net.RemoteFs
import minty.emanata.net.Remotes
import minty.emanata.net.Share
import minty.emanata.net.SharePath
import minty.emanata.net.SmbFs
import minty.emanata.testing.FakeImages
import minty.emanata.testing.FakeJxl
import org.apache.commons.compress.archivers.sevenz.SevenZMethod
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** Books on a share converted: fetched, rebuilt here, and written back or kept on the device, the book there whole whatever happens. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class FileJobsShareTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var library: Library
    private lateinit var prefs: Prefs
    private lateinit var jobs: FileJobs
    private lateinit var share: File
    private lateinit var fake: FakeRemoteFs
    private lateinit var output: File

    /** Milliseconds, moved on by waits. */
    private var clock = 1_800_000_000_000L

    private fun jpeg(n: Int) = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), n.toByte()) + ByteArray(3000) { (it % 40 + n).toByte() }

    private open class Heard : FileWork.Progress {
        @Volatile
        var on = true
        val reports = ArrayList<Pair<Long, Long>>()
        override val alive get() = on

        override fun report(done: Long, total: Long) {
            synchronized(reports) { reports += done to total }
        }

        override fun stoppable(can: Boolean) = Unit

        override fun item(name: String, index: Int, count: Int) = Unit
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        BookIds.init(context)
        ConvertRates.reset(context)
        ShareUpload.waiting = { clock += it }
        output = tmp.newFolder("Out")
        fresh()
    }

    @After
    fun tearDown() {
        ShareUpload.stopped()
        ShareUpload.waiting = { Thread.sleep(it) }
        ConvertRates.reset(context)
        Remotes.serve(emptyList()) { throw AssertionError("no shares") }
    }

    /** An empty share and library, nothing journaled or handed over. */
    private fun fresh() {
        ShareUpload.stopped()
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit().clear().commit()
        for (dir in journals()) dir.deleteRecursively()
        library = Library(context)
        prefs = Prefs(context)
        if (prefs.outputLocation != output.path) prefs.outputLocation = output.path
        File(output, OutputLocation.FOLDER).deleteRecursively()
        share = tmp.newFolder()
        File(share, "Shelf").mkdirs()
        fake = FakeRemoteFs(share)
        serve()
        jobs = newJobs()
    }

    private fun serve() {
        Remotes.serve(listOf(FakeRemoteFs.share())) { fake }
        Remotes.clock = { clock }
    }

    private fun newJobs() = FileJobs(context, library, prefs) { PageWork(FakeJxl(), FakeImages()) }

    private fun journals() = listOf(File(context.noBackupFilesDir, "share-uploads"), File(context.filesDir, "handovers"))

    private fun zipBytes(entries: List<Pair<String, ByteArray>>): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for ((path, data) in entries) {
                zip.putNextEntry(
                    ZipEntry(path).apply {
                        method = ZipEntry.STORED
                        size = data.size.toLong()
                        crc = CRC32().apply { update(data) }.value
                    }
                )
                zip.write(data)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun sevenZip(file: File, pages: Int) = SevenZOutputFile(file).use { out ->
        out.setContentCompression(SevenZMethod.COPY)
        for (i in 1..pages) {
            val data = jpeg(i)
            out.putArchiveEntry(out.createArchiveEntry(File(tmp.root, "x"), "$i.jpg").apply { size = data.size.toLong() })
            out.write(data)
            out.closeArchiveEntry()
        }
    }

    private fun on(name: String) = File(share, "Shelf/$name")

    /** A book of three JPEGs on the share, a CBZ or CB7 by its [name], of a time of its own. */
    private fun book(name: String): String {
        val file = on(name)
        if (name.endsWith(".cb7")) sevenZip(file, 3) else file.writeBytes(zipBytes((1..3).map { "$it.jpg" to jpeg(it) }))
        file.setLastModified(BOOK_TIME)
        return "$SHELF/$name"
    }

    private fun idOf(path: String): BookId = BookIds.of(Remotes.file(path))

    private fun refOf(path: String) = BookRef(idOf(path), path)

    private fun names() = File(share, "Shelf").list()!!.sorted()

    private fun converted() = File(output, OutputLocation.FOLDER).list().orEmpty().sorted()

    private fun run(vararg paths: String, how: FileJobs.Rebuild = FileJobs.Rebuild.COMPACT, inPlace: Boolean = false, back: Boolean = true, p: FileWork.Progress = Heard(), skipHidden: Boolean = false, with: FileJobs = jobs) =
        with.rebuild(paths.toList(), how, inPlace, skipHidden, with.look(paths.toList()), p, writeBack = if (back) setOf("s1") else emptySet())

    private fun pagesOf(file: File) = ZipFile(file).use { z -> z.entries().toList().map { it.name } }

    /** Keeps a favorite, a hidden page, a place and a bookmark for the book at [path]. */
    private fun keep(path: String): BookId {
        val ref = refOf(path)
        library.setFavorite(ref, true)
        library.setHiddenPages(ref, setOf(2), 3)
        library.addHistory(HistoryItem(path, "Book", 1, 3, 5, ref.id))
        library.addBookmark(Bookmark(path, "Book", 1, "note", 5, ref.id))
        return ref.id
    }

    /** What [keep] left in the library for each book, by its ID. */
    private val alike = HashMap<BookId, Map<String, *>>()

    /** As [keep] in a library just emptied, written at once for a book it was called with before. */
    private fun keepAlike(path: String): BookId {
        val id = idOf(path)
        val kept = alike[id] ?: return keep(path).also { alike[id] = HashMap(prefsOfLibrary().all) }
        put(kept)
        library = Library(context)
        jobs = newJobs()
        return id
    }

    /** Leaves the library holding [kept] alone. */
    private fun put(kept: Map<String, *>) {
        val edit = prefsOfLibrary().edit().clear()
        for ((k, v) in kept) when (v) {
            is String -> edit.putString(k, v)
            is Int -> edit.putInt(k, v)
            is Long -> edit.putLong(k, v)
            is Boolean -> edit.putBoolean(k, v)
            is Float -> edit.putFloat(k, v)
            is Set<*> -> edit.putStringSet(k, v.filterIsInstance<String>().toSet())
        }
        edit.commit()
    }

    private fun assertKeptFor(id: BookId, path: String) {
        assertTrue(library.isFavorite(id))
        assertEquals(setOf(2), library.hiddenPages(id))
        assertEquals(1, library.historyFor(id)!!.page)
        assertEquals(path, library.historyFor(id)!!.path)
        assertEquals(listOf(1), library.bookmarksFor(id).map { it.page })
    }

    /** True for the call that uploaded the new file of "Book", once made: not the empty file that tries the share. */
    private fun uploaded(what: String, done: Boolean) = done && what == "create Shelf/~Book.cbz" && on("~Book.cbz").length() > 0

    /** Nothing of the work is left: no scratch, no journal, no handover. */
    private fun assertTidy() {
        assertFalse(File(context.cacheDir, "compact").exists())
        for (dir in journals()) assertEquals(dir.name, emptyList<String>(), dir.list().orEmpty().toList())
    }

    @Test
    fun writtenBackBesideTheBookTheNewFileTakesItsData() {
        // Upscale works on the device alone.
        for (how in FileJobs.Rebuild.entries - FileJobs.Rebuild.UPSCALE) {
            fresh()
            val path = book("Book.cb7")
            // Made of JPEG XL, so Make compatible has something to do.
            if (how == FileJobs.Rebuild.COMPATIBLE) on("Book.cb7").writeBytes(compacted())
            val before = on("Book.cb7").readBytes()
            val old = keep(path)
            val outcome = run(path, how = how) as FileWork.Outcome.Done
            assertEquals("$how", "$SHELF/Book.cbz", outcome.path)
            assertEquals(1, outcome.count)
            assertTrue(outcome.gone.isEmpty())
            assertNull(outcome.summary!!.onDevice)
            assertEquals(listOf("Book.cb7", "Book.cbz"), names())
            assertArrayEquals(before, on("Book.cb7").readBytes())
            assertEquals(if (how == FileJobs.Rebuild.COMPACT) listOf("1.jxl", "2.jxl", "3.jxl") else listOf("1.jpg", "2.jpg", "3.jpg"), pagesOf(on("Book.cbz")))
            assertTrue(how.doneIn(OutputMarks.verified(on("Book.cbz"), BookIds.xxh3)))
            assertKeptFor(idOf("$SHELF/Book.cbz"), "$SHELF/Book.cbz")
            assertFalse(library.hasData(old))
            assertEquals(emptyList<String>(), converted())
            assertTidy()
        }
    }

    /** The bytes of a book compacted on the device. */
    private fun compacted(): ByteArray {
        val file = tmp.newFile().let { File(it.path + ".cbz") }.apply { writeBytes(zipBytes((1..3).map { "$it.jpg" to jpeg(it) })) }
        assertEquals(1, (jobs.rebuild(listOf(file.path), FileJobs.Rebuild.COMPACT, true, false, jobs.look(listOf(file.path)), Heard()) as FileWork.Outcome.Done).count)
        return file.readBytes()
    }

    @Test
    fun inPlaceAZipBookIsReplacedUnderItsName() {
        val path = book("Book.cbz")
        val size = on("Book.cbz").length()
        val old = keep(path)
        val outcome = run(path, inPlace = true) as FileWork.Outcome.Done
        assertEquals(path, outcome.path)
        assertTrue(outcome.gone.isEmpty())
        assertEquals(size - on("Book.cbz").length(), outcome.summary!!.saved)
        assertEquals(listOf("Book.cbz"), names())
        assertEquals(listOf("1.jxl", "2.jxl", "3.jxl"), pagesOf(on("Book.cbz")))
        val now = idOf(path)
        assertEquals(BookIds.peek(on("Book.cbz")), now)
        assertKeptFor(now, path)
        assertFalse(library.hasData(old))
        assertTidy()
    }

    @Test
    fun inPlaceAnotherArchiveBecomesACbzAndGoesLast() {
        val path = book("Book.cb7")
        keep(path)
        val steps = ArrayList<String>()
        fake.step = { what, done -> if (!done && (what.startsWith("rename") || what.startsWith("remove"))) steps += what }
        val outcome = run(path, inPlace = true) as FileWork.Outcome.Done
        assertEquals("$SHELF/Book.cbz", outcome.path)
        assertEquals(listOf(path), outcome.gone)
        assertEquals(listOf("Book.cbz"), names())
        assertEquals(listOf("rename Shelf/~Book.cbz Shelf/Book.cbz", "remove Shelf/Book.cb7"), steps.takeLast(2))
        assertKeptFor(idOf("$SHELF/Book.cbz"), "$SHELF/Book.cbz")
        assertTidy()
    }

    @Test
    fun notWrittenBackTheNewFileGoesToTheDeviceAndTheShareIsNotTouched() {
        val path = book("Book.cbz")
        val before = on("Book.cbz").readBytes()
        val old = keep(path)
        val writes = ArrayList<String>()
        fake.step = { what, _ -> if (WRITES.any(what::startsWith)) writes += what }
        // In place means nothing for a book not written back.
        val outcome = run(path, inPlace = true, back = false) as FileWork.Outcome.Done
        assertEquals(emptyList<String>(), writes)
        val made = File(output, "${OutputLocation.FOLDER}/Book.cbz")
        assertEquals(made.path, outcome.path)
        assertEquals(FileWork.OnDevice(made.parent!!, listOf(made.path)), outcome.summary!!.onDevice)
        assertArrayEquals(before, on("Book.cbz").readBytes())
        assertEquals(listOf("1.jxl", "2.jxl", "3.jxl"), pagesOf(made))
        assertEquals(1_600_000_000_000L, made.lastModified())
        assertKeptFor(BookIds.of(made), made.path)
        assertFalse(library.hasData(old))
        assertTidy()
    }

    /** Converted once more, the same file comes out: what is kept for the first is not lost. */
    @Test
    fun convertingABookAgainKeepsWhatItsFirstNewFileHas() {
        val path = book("Book.cbz")
        keep(path)
        run(path, back = false)
        run(path, back = false)
        assertEquals(listOf("Book (compacted).cbz", "Book.cbz"), converted())
        val id = BookIds.of(File(output, "${OutputLocation.FOLDER}/Book.cbz"))
        assertTrue(library.isFavorite(id))
        assertEquals(1, library.historyFor(id)!!.page)
    }

    @Test
    fun aBookLeftAsItIsMakesNoFolderOnTheDevice() {
        on("Plain.cbz").writeBytes(zipBytes(listOf("1.gif" to ByteArray(50) { 3 })))
        val outcome = run("$SHELF/Plain.cbz", back = false) as FileWork.Outcome.Done
        assertEquals(1, outcome.summary!!.unchanged)
        assertFalse(File(output, OutputLocation.FOLDER).exists())
        assertTidy()
    }

    @Test
    fun aBookItsMarkSaysIsDoneIsNotFetched() {
        on("Done.cbz").writeBytes(compacted())
        // Its middle, long enough to tell a fetch from a look at its end.
        val outcome = run("$SHELF/Done.cbz") as FileWork.Outcome.Done
        assertEquals(1, outcome.summary!!.already)
        assertEquals(listOf("Done.cbz"), names())
        val creates = ArrayList<String>()
        fake.step = { what, _ -> if (what.startsWith("create")) creates += what }
        run("$SHELF/Done.cbz")
        assertEquals("not even tried for writing", emptyList<String>(), creates)
    }

    @Test
    fun hiddenPagesAreLeftOut() {
        val path = book("Book.cbz")
        library.setHiddenPages(refOf(path), setOf(1), 3)
        run(path, skipHidden = true) as FileWork.Outcome.Done
        assertEquals(listOf("1.jxl", "3.jxl"), pagesOf(on("Book (compacted).cbz")))
    }

    @Test
    fun aTakenNameGetsTheActionsWordWhateverItsCase() {
        val path = book("Book.cb7")
        on("BOOK.CBZ").writeBytes(ByteArray(5))
        assertEquals("$SHELF/Book (compacted).cbz", (run(path) as FileWork.Outcome.Done).path)
        assertEquals(5L, on("BOOK.CBZ").length())
    }

    /** Another device takes the name just as the upload is to get it. */
    @Test
    fun aNameTakenAtTheLastMomentGivesTheNextOne() {
        val path = book("Book.cb7")
        keep(path)
        var once = false
        fake.step = { what, done ->
            if (what.startsWith("rename Shelf/~Book.cbz Shelf/Book") && !done && !once) {
                once = true
                on("Book.cbz").writeBytes(ByteArray(5))
            }
        }
        val outcome = run(path) as FileWork.Outcome.Done
        assertTrue(once)
        assertEquals("$SHELF/Book (compacted).cbz", outcome.path)
        assertEquals(listOf("Book (compacted).cbz", "Book.cb7", "Book.cbz"), names())
        assertEquals(5L, on("Book.cbz").length())
        assertKeptFor(idOf(outcome.path!!), outcome.path!!)
        assertTidy()
    }

    @Test
    fun aShareThatTakesNothingIsKnownBeforeAnythingIsFetched() {
        val paths = arrayOf(book("A.cbz"), book("B.cbz"))
        paths.forEach { idOf(it) }
        fake.readOnly = true
        val read = fake.bytesRead
        val outcome = run(*paths) as FileWork.Outcome.Failed
        assertEquals(RemoteException.Reason.DENIED, (outcome.error as RemoteException).reason)
        assertTrue("only their ends read", fake.bytesRead - read < 2 * on("A.cbz").length() + 100)
        assertEquals(listOf("A.cbz", "B.cbz"), names())
        assertEquals(emptyList<String>(), converted())
        assertTidy()
        // Without writing back it converts all the same.
        assertEquals(2, (run(*paths, back = false) as FileWork.Outcome.Done).count)
    }

    @Test
    fun aFullShareIsKnownBeforeAnythingIsFetched() {
        val path = book("Book.cbz")
        fake.space = 100L to 1000L
        val outcome = run(path) as FileWork.Outcome.Failed
        assertEquals(ChangeRefused.Why.FULL, (outcome.error as ChangeRefused).why)
        assertEquals(listOf("Book.cbz"), names())
        assertEquals(emptyList<String>(), converted())
        assertTidy()
    }

    @Test
    fun aShareThatDeletesNothingTakesNewFilesButReplacesNone() {
        val path = book("Book.cbz")
        fake.refuses[Change.DELETE] = ChangeRefused.Why.READ_ONLY
        val refused = run(path, inPlace = true) as FileWork.Outcome.Failed
        assertEquals(ChangeRefused.Why.NO_DELETE, (refused.error as ChangeRefused).why)
        assertEquals(1, (run(path) as FileWork.Outcome.Done).count)
        assertTrue(on("Book (compacted).cbz").isFile)
    }

    /** The old file of a book in place of another kind cannot go after all: both stay, and it is said. */
    @Test
    fun anOldFileThatCannotBeDeletedStaysAndIsNamed() {
        val path = book("Book.cb7")
        keep(path)
        fake.step = { what, done -> if (what == "remove Shelf/Book.cb7" && !done) throw ChangeRefused(ChangeRefused.Why.IN_USE) }
        val outcome = run(path, inPlace = true) as FileWork.Outcome.Done
        assertEquals(listOf("Book.cb7"), outcome.summary!!.originalsKept)
        assertTrue(outcome.gone.isEmpty())
        assertEquals(listOf("Book.cb7", "Book.cbz"), names())
        assertKeptFor(idOf("$SHELF/Book.cbz"), "$SHELF/Book.cbz")
        assertTidy()
    }

    /** Another device writes the old file anew while the new one is uploaded. */
    @Test
    fun anOldFileChangedMeanwhileIsNeverDeleted() {
        val path = book("Book.cb7")
        val other = ByteArray(77) { 9 }
        fake.step = { what, done -> if (what.startsWith("rename Shelf/~Book.cbz Shelf/Book") && done) on("Book.cb7").writeBytes(other) }
        val outcome = run(path, inPlace = true) as FileWork.Outcome.Done
        assertEquals(listOf("Book.cb7"), outcome.summary!!.originalsKept)
        assertArrayEquals(other, on("Book.cb7").readBytes())
    }

    @Test
    fun aBookChangedMeanwhileIsKeptAndTheNewFileGoesToTheDevice() {
        val path = book("Book.cbz")
        val other = zipBytes(listOf("1.jpg" to jpeg(9)))
        fake.step = { what, done -> if (uploaded(what, done)) on("Book.cbz").writeBytes(other) }
        val outcome = run(path, inPlace = true) as FileWork.Outcome.Failed
        assertEquals(FileProblem.Kind.ALTERED, (outcome.error as FileProblem).kind)
        assertArrayEquals(other, on("Book.cbz").readBytes())
        assertEquals(listOf("Book.cbz"), names())
        assertEquals(listOf("Book.cbz"), converted())
        assertEquals(1, outcome.summary!!.onDevice!!.instead)
        assertTidy()
    }

    @Test
    fun aBookChangedWhileItIsFetchedIsLeftAlone() {
        val path = book("Book.cbz")
        idOf(path)
        val heard = object : Heard() {
            override fun report(done: Long, total: Long) {
                if (done > 0) on("Book.cbz").setLastModified(1_700_000_000_000L)
            }
        }
        val outcome = run(path, inPlace = true, p = heard) as FileWork.Outcome.Failed
        assertEquals(FileProblem.Kind.CHANGED, (outcome.error as FileProblem).kind)
        assertEquals(listOf("Book.cbz"), names())
        assertTidy()
    }

    @Test
    fun anUploadCutOffKeepsTheNewFileOnTheDeviceAndEndsTheSharesTurn() {
        val first = book("A.cbz")
        val second = book("B.cbz")
        val before = on("A.cbz").readBytes()
        val local = tmp.newFile("Local.cbz").apply { writeBytes(zipBytes(listOf("1.jpg" to jpeg(4)))) }
        val old = keep(first)
        val asked = ArrayList<String>()
        fake.step = { what, done ->
            if (fake.offline && "B.cbz" in what) asked += what
            if (what.startsWith("write Shelf/~A.cbz") && !done) {
                fake.offline = true
                throw RemoteException(RemoteException.Reason.UNREACHABLE)
            }
        }
        // Its silence is not remembered here: only this job knows the share is gone.
        Remotes.clock = { clock.also { clock += Remotes.QUIET_MS } }
        val outcome = run(first, second, local.path, inPlace = true) as FileWork.Outcome.Failed
        assertEquals(RemoteException.Reason.UNREACHABLE, (outcome.error as RemoteException).reason)
        assertEquals("the device's own book still done", 1, outcome.done)
        assertEquals(1, outcome.summary!!.onDevice!!.instead)
        assertEquals("nothing more is asked of the share", emptyList<String>(), asked)
        assertEquals(listOf("A.cbz"), converted())
        assertEquals(listOf("1.jxl", "2.jxl", "3.jxl"), pagesOf(File(output, "${OutputLocation.FOLDER}/A.cbz")))
        assertArrayEquals(before, on("A.cbz").readBytes())
        // The book on the share keeps its data: nothing there changed.
        assertKeptFor(old, first)
        // Back again, its leftover goes at the next listing.
        fake.offline = false
        fake.step = { _, _ -> }
        clock += Remotes.QUIET_MS
        ShareUpload.recover(ShareUpload.journalIn(context), ShareSpace("s1"), SHELF, names(), clock)
        assertEquals(listOf("A.cbz", "B.cbz"), names())
        assertTidy()
    }

    @Test
    fun aShareLostWhileFetchingLeavesEverythingAsItWas() {
        val path = book("Book.cbz")
        idOf(path)
        val heard = object : Heard() {
            override fun report(done: Long, total: Long) {
                fake.offline = true
            }
        }
        // More than one read long.
        on("Book.cbz").writeBytes(zipBytes((1..3).map { "$it.png" to ByteArray(1_500_000) { b -> (b * it).toByte() } }))
        val before = on("Book.cbz").readBytes()
        val outcome = run(path, p = heard) as FileWork.Outcome.Failed
        assertNull(outcome.summary!!.onDevice)
        assertArrayEquals(before, on("Book.cbz").readBytes())
        assertEquals(listOf("Book.cbz"), names())
        assertTidy()
    }

    @Test
    fun canceledInEachPhaseNothingIsLeft() {
        val phases = listOf("open Shelf/Book.cb7", "write Shelf/~Book.cbz", "open Shelf/~Book.cbz")
        for (phase in phases) for (inPlace in listOf(false, true)) {
            fresh()
            val path = book("Book.cb7")
            idOf(path)
            val before = on("Book.cb7").readBytes()
            val heard = Heard()
            fake.step = { what, _ -> if (what == phase) heard.on = false }
            val outcome = run(path, inPlace = inPlace, p = heard)
            assertTrue("$phase: $outcome", outcome is FileWork.Outcome.Canceled)
            assertEquals(phase, listOf("Book.cb7"), names())
            assertArrayEquals(before, on("Book.cb7").readBytes())
            assertEquals(emptyList<String>(), converted())
            assertTidy()
        }
    }

    @Test
    fun aBookOpenInTheReaderIsLeftAlone() {
        val path = book("Book.cbz")
        val asked = ArrayList<String>()
        fake.step = { what, _ -> if (WRITES.any(what::startsWith)) asked += what }
        OpenBooks.opened(path)
        try {
            assertEquals(ChangeRefused.Why.IN_READER, ((run(path) as FileWork.Outcome.Failed).error as ChangeRefused).why)
        } finally {
            OpenBooks.closed(path)
        }
        assertEquals("the share not even tried, so nothing fetched", emptyList<String>(), asked)
        assertEquals(emptyList<String>(), converted())
        assertEquals(listOf("Book.cbz"), names())
        assertTidy()
    }

    /** Opened while its new file travels: the book and its data stay, the new file is on the device. */
    @Test
    fun aBookOpenedDuringTheUploadIsNotReplaced() {
        val path = book("Book.cbz")
        val before = on("Book.cbz").readBytes()
        val old = keep(path)
        var opened = false
        fake.step = { what, done ->
            if (uploaded(what, done) && !opened) {
                opened = true
                OpenBooks.opened(path)
            }
        }
        try {
            val outcome = run(path, inPlace = true) as FileWork.Outcome.Failed
            assertEquals(ChangeRefused.Why.IN_READER, (outcome.error as ChangeRefused).why)
            assertEquals(1, outcome.summary!!.onDevice!!.instead)
        } finally {
            OpenBooks.closed(path)
        }
        assertArrayEquals(before, on("Book.cbz").readBytes())
        assertEquals(listOf("Book.cbz"), names())
        assertKeptFor(old, path)
        assertTidy()
    }

    /** The reader opening a book while its share is slow to rename the new file: telling so returns at once. */
    @Test
    fun aSlowShareNeverHoldsUpTheReader() {
        val path = book("Book.cbz")
        var asked = 0L
        fake.step = { what, done ->
            if (what.startsWith("rename Shelf/~Book.cbz Shelf/Book") && !done) {
                val opening = Thread {
                    val start = System.nanoTime()
                    OpenBooks.opened(path)
                    asked = System.nanoTime() - start
                }
                opening.start()
                opening.join(10_000)
                assertFalse("still waiting", opening.isAlive)
                assertTrue(OpenBooks.isOpen(path))
            }
        }
        try {
            assertEquals(1, (run(path, inPlace = true) as FileWork.Outcome.Done).count)
            assertTrue(asked > 0)
        } finally {
            OpenBooks.closed(path)
        }
    }

    @Test
    fun aServerSendingFilesOnlyWholeIsServedToo() {
        fake.seekable = false
        val path = book("Book.cbz")
        val old = BookIds.peek(on("Book.cbz"))
        library.setFavorite(BookRef(old, path), true)
        library.setHiddenPages(BookRef(old, path), setOf(0), 3)
        val outcome = run(path, inPlace = true, skipHidden = true) as FileWork.Outcome.Done
        assertEquals(1, outcome.count)
        assertEquals(listOf("2.jxl", "3.jxl"), pagesOf(on("Book.cbz")))
        val now = BookIds.peek(on("Book.cbz"))
        assertTrue(library.isFavorite(now))
        // Known without reading it from the share.
        assertEquals(now, BookIds.known(Remotes.file(path)))
        assertTidy()
    }

    @Test
    fun aCopyInTheNetworkCacheIsUsedUnlessTheBookIsReplaced() {
        val path = book("Book.cbz")
        RemoteCache.fetch(Remotes.file(path) as RemoteFile, context.cacheDir)
        val size = on("Book.cbz").length()
        var read = fake.bytesRead
        run(path, back = false)
        assertTrue("not fetched again", fake.bytesRead - read < size)
        read = fake.bytesRead
        run(path, inPlace = true)
        assertTrue("fetched anew", fake.bytesRead - read >= size)
    }

    @Test
    fun aGoneOutputFolderFallsBackAndSaysSo() {
        val path = book("Book.cbz")
        val device = Environment.getExternalStorageDirectory()
        val start = File(device, "Start").apply { mkdirs() }
        prefs.setLocationStart(device.path, start.path)
        prefs.outputLocation = File(tmp.root, "Gone").path
        val outcome = run(path, back = false) as FileWork.Outcome.Done
        val made = File(start, "${OutputLocation.FOLDER}/Book.cbz")
        assertEquals(made.path, outcome.path)
        assertTrue(outcome.summary!!.onDevice!!.fellBack)
    }

    @Test
    fun aNameTooLongForTheDeviceIsConvertedOnItsShare() {
        // 255 bytes at most here, where a share counts letters.
        val name = "あ".repeat(70) + ".cbz"
        val path = book(name)
        val heard = Heard()
        run(path, inPlace = true, p = heard) as FileWork.Outcome.Done
        assertEquals(listOf(name), names())
    }

    /** Too long to be set aside under: known before anything is fetched, though a book before it fits. */
    @Test
    fun aNameTooLongToReplaceIsKnownBeforeAnythingIsFetched() {
        fake.nameBytes = 255
        val first = book("Book.cbz")
        val long = book("あ".repeat(77) + ".cbz")
        val before = on("あ".repeat(77) + ".cbz").readBytes()
        idOf(long)
        val opened = ArrayList<String>()
        fake.step = { what, done -> if (done && what.startsWith("create") && "あ" in what) opened += what }
        val outcome = run(first, long, inPlace = true) as FileWork.Outcome.Failed
        assertEquals(1, outcome.done)
        assertEquals("only the empty file", 1, opened.size)
        assertArrayEquals(before, on("あ".repeat(77) + ".cbz").readBytes())
        assertEquals(2, names().size)
        assertEquals(emptyList<String>(), converted())
        assertTidy()
        assertEquals(1, (run(long) as FileWork.Outcome.Done).count)
    }

    @Test
    fun progressGrowsFromFetchToUpload() {
        val path = book("Book.cbz")
        val size = on("Book.cbz").length()
        val heard = Heard()
        run(path, p = heard)
        val done = heard.reports.map { it.first }
        assertEquals(done.sorted(), done)
        assertEquals(size, done.last())
        assertTrue("parts told on the way", done.distinct().size > 3)
        assertTrue(heard.reports.all { it.second == size })
    }

    @Test
    fun aSharesSpeedsAreLearnedApartFromTheDevices() {
        val path = book("Book.cbz")
        run(path)
        val rates = ConvertRates.get(context).encode().lines().map { it.substringBefore('=') }
        val at = WorkRates.share("s1")
        // One each for what crosses the connection; the work on the copy here is the device's.
        assertEquals(listOf("read/$at/other", "write/$at/upload"), rates.filter { at in it }.sorted())
    }

    /** The app's own clients, each against a server of its kind in this process. */
    @Test
    fun overWebDavAndSmbAlike() {
        val dav = { FakeDavServer(share).let { it to it.share("s1") } }
        val smb = {
            FakeSmbServer(listOf(FakeSmbServer.SMB_2_1), sessions = { FakeSmbServer.Answer() }, files = FakeSmbFiles(share))
                .let { it to Share("s1", "Share A", SharePath("127.0.0.1", it.port, "books", ""), "user", "secret") }
        }
        for ((serve, connect) in listOf<Pair<() -> Pair<AutoCloseable, Share>, (Share) -> RemoteFs>>(dav to { s -> DavFs(s) }, smb to { s -> SmbFs(s) })) {
            for ((name, inPlace) in listOf("Book.cb7" to false, "Book.cbz" to true, "Book.cb7" to true)) {
                fresh()
                val path = book(name)
                val before = on(name).readBytes()
                val (server, at) = serve()
                server.use {
                    Remotes.serve(listOf(at)) { connect(it) }
                    val where = "${at.kind}, $name, in place $inPlace"
                    keep(path)
                    val outcome = run(path, inPlace = inPlace)
                    assertTrue("$where: $outcome", outcome is FileWork.Outcome.Done)
                    assertEquals(where, if (inPlace) listOf("Book.cbz") else listOf(name, "Book.cbz"), names())
                    if (!inPlace) assertArrayEquals(where, before, on(name).readBytes())
                    assertEquals(where, listOf("1.jxl", "2.jxl", "3.jxl"), pagesOf(on("Book.cbz")))
                    assertKeptFor(BookIds.peek(on("Book.cbz")), "$SHELF/Book.cbz")
                    assertTidy()
                }
            }
        }
    }

    // ------------------------------------------------------------------ the app stopping

    /** As the app stopping: nothing after it runs. */
    private class Stopped : Error()

    /** What the app keeps for the user at one moment. */
    private inner class Saved {
        private val dirs = journals().map { dir -> dir to tmp.newFolder().also { if (dir.isDirectory) dir.copyRecursively(it, overwrite = true) } }
        private val kept = HashMap(prefsOfLibrary().all)

        fun restore() {
            for ((dir, copy) in dirs) {
                dir.deleteRecursively()
                copy.copyRecursively(dir, overwrite = true)
            }
            put(kept)
        }
    }

    private fun prefsOfLibrary(): SharedPreferences = context.getSharedPreferences("library", Context.MODE_PRIVATE)

    /** Runs [block], the app stopping at step [at] of the share, before it or, for those that change it, once it was made ([done]); false when [block] ended first. */
    private fun stoppedAt(at: Int, done: Boolean, block: () -> Unit): Boolean {
        var n = 0
        var saved: Saved? = null
        fake.step = { what, after ->
            if (saved != null) throw Stopped()
            if (after == done && (!done || FakeRemoteFs.changes(what)) && n++ == at) {
                saved = Saved()
                throw Stopped()
            }
        }
        try {
            block()
        } catch (e: Stopped) {
            // The app is gone.
        }
        fake.step = { _, _ -> }
        saved?.restore()
        restarted()
        return saved != null
    }

    private fun restarted() {
        ShareUpload.stopped()
        Handovers.stopped()
        library = Library(context)
        jobs = newJobs()
    }

    /** A folder listed, as the library does it. */
    private fun listed() {
        ShareUpload.recover(ShareUpload.journalIn(context), ShareSpace("s1"), SHELF, names(), clock)
        jobs.recoverOn("s1")
    }

    /**
     * Fails unless what is on the shelf is [old] whole, its new file whole, or both, and nothing
     * else; and what is kept is kept for a file there, the new one when it is.
     */
    private fun assertWhole(where: String, name: String, old: ByteArray, id: BookId, inPlace: Boolean) {
        val new = "Book.cbz"
        val left = names()
        val made = on(new).takeIf { it.isFile && !it.readBytes().contentEquals(old) }
        if (made != null) assertEquals(where, listOf("1.jxl", "2.jxl", "3.jxl"), pagesOf(made))
        val original = on(name).takeIf { it.isFile && it.readBytes().contentEquals(old) }
        assertTrue("$where: $left", made != null || original != null)
        if (!inPlace) assertNotNull("$where: $left", original)
        assertEquals(where, listOfNotNull(original?.name, made?.name).sorted(), left)
        val holder = if (made != null) BookIds.peek(made) else id
        assertTrue("$where: favorite on the file there", library.isFavorite(holder))
        assertEquals("$where: history", 1, library.historyFor(holder)?.page)
    }

    /** All a stop leaves for [listed]: the shelf's files, the journals and the library, less what differs by the clock or at random alone. */
    private fun left(): List<String> {
        val shelf = File(share, "Shelf").listFiles()!!.map { f -> "${f.name} ${CRC32().apply { update(f.readBytes()) }.value} ${f.lastModified() == BOOK_TIME}" }
        val journaled = journals().flatMap { dir -> dir.listFiles().orEmpty().map { "${dir.name} ${it.readText()}" } }
        val kept = prefsOfLibrary().all.map { (k, v) -> "$k $v" }
        return (shelf.sorted() + journaled.sorted() + kept.sorted()).map { it.replace(MADE_AT, "").replace(ASIDE_STAMP, ".") }
    }

    /**
     * Each stop is put right; what losing the share while putting it right does is tried once for
     * each different state left, as it depends on nothing else: steps that only read leave the
     * state of the one before.
     */
    @Test
    fun theAppStoppingAtAnyStepLosesNeitherBookNorData() {
        var stops = 0
        var recoveries = 0
        var states = 0
        for ((name, inPlace) in listOf("Book.cb7" to false, "Book.cbz" to true, "Book.cb7" to true)) {
            val seen = HashSet<List<String>>()
            for (done in listOf(false, true)) {
                var at = 0
                while (true) {
                    fresh()
                    val path = book(name)
                    val old = on(name).readBytes()
                    val id = keepAlike(path)
                    val where = "$name, in place $inPlace, step $at, done $done"
                    if (!stoppedAt(at, done) { run(path, inPlace = inPlace) }) break
                    stops++
                    // Whole before anything is put right, under some name.
                    assertTrue(where, File(share, "Shelf").listFiles()!!.any { f -> f.readBytes().contentEquals(old) || runCatching { pagesOf(f).size == 3 }.getOrDefault(false) })
                    // At app start nothing is asked of the share, and nothing given up.
                    val asked = fake.tries
                    jobs.recover()
                    assertEquals(where, asked, fake.tries)
                    if (!seen.add(left())) {
                        listed()
                        assertWhole(where, name, old, id, inPlace)
                        assertTrue(jobs.handovers.entries().isEmpty())
                        at++
                        continue
                    }
                    // Put right with the share lost at each step of that in turn, before the call or once it was made, then once more.
                    val shelf = tmp.newFolder().also { File(share, "Shelf").copyRecursively(it, overwrite = true) }
                    val saved = Saved()
                    for (after in listOf(false, true)) {
                        var step = 0
                        while (true) {
                            File(share, "Shelf").apply { listFiles()!!.forEach { it.delete() } }.also { shelf.copyRecursively(it, overwrite = true) }
                            for (f in shelf.listFiles()!!) on(f.name).setLastModified(f.lastModified())
                            saved.restore()
                            restarted()
                            val lost = losing(step, after) { listed() }
                            clock += Remotes.QUIET_MS
                            listed()
                            assertWhole("$where, then lost at $step, after $after", name, old, id, inPlace)
                            assertTrue(jobs.handovers.entries().isEmpty())
                            recoveries++
                            if (!lost) break
                            step++
                        }
                    }
                    at++
                }
            }
            states += seen.size
        }
        assertTrue("$stops stops, $states states, $recoveries recoveries", stops > 70 && states >= 30 && recoveries > 5 * states)
    }

    /** Runs [block] with the share lost at its call [at], before it or, for those that change it, once it was made ([after]); false when [block] made fewer. */
    private fun losing(at: Int, after: Boolean, block: () -> Unit): Boolean {
        var n = 0
        var lost = false
        fake.step = { what, done ->
            if (done == after && (!after || FakeRemoteFs.changes(what)) && n++ == at) {
                lost = true
                throw RemoteException(RemoteException.Reason.UNREACHABLE, "lost")
            }
        }
        block()
        fake.step = { _, _ -> }
        return lost
    }

    /** Stopped once the CBZ in place of a CB7 has its name, the CB7 not deleted yet: that stays, with what points to it. */
    @Test
    fun anOldFileLeftByAStopKeepsThePicksOfIt() {
        val path = book("Book.cb7")
        keep(path)
        var n = 0
        while (true) {
            fresh()
            book("Book.cb7")
            keep(path)
            assertTrue(stoppedAt(n++, done = true) { run(path, inPlace = true) })
            if (on("Book.cbz").isFile) break
        }
        FileClipboard.clear()
        FileClipboard.add(FileClipboard.Clip(listOf(FileClipboard.Item(path, false)), move = true))
        try {
            listed()
            assertEquals(listOf("Book.cb7", "Book.cbz"), names())
            assertKeptFor(idOf("$SHELF/Book.cbz"), "$SHELF/Book.cbz")
            assertEquals(listOf(path), FileClipboard.clips.value.single().items.map { it.path })
        } finally {
            FileClipboard.clear()
        }
    }

    /** The share is away when the app starts again and at the next Convert: the data waits for it. */
    @Test
    fun dataWaitsForAShareThatIsAwayAfterTheAppStopped() {
        var n = 0
        var old: BookId
        // Stopped once the new file has its name.
        while (true) {
            fresh()
            val path = book("Book.cb7")
            old = keep(path)
            assertTrue(stoppedAt(n++, done = true) { run(path) })
            if (on("Book.cbz").isFile) break
        }
        assertEquals(1, jobs.handovers.entries().size)
        fake.offline = true
        jobs.recover()
        jobs.recover(setOf("s1"))
        listed()
        assertEquals(1, jobs.handovers.entries().size)
        assertTrue(library.isFavorite(old))
        fake.offline = false
        clock += Remotes.QUIET_MS
        // A book converted next brings it over too.
        on("Other.cbz").writeBytes(zipBytes(listOf("1.jpg" to jpeg(8))))
        run("$SHELF/Other.cbz", back = false)
        assertKeptFor(idOf("$SHELF/Book.cbz"), "$SHELF/Book.cbz")
        assertFalse(library.hasData(old))
        assertTrue(jobs.handovers.entries().isEmpty())
    }

    /** A book kept in place on the share, the app stopping once the new file has its name; the book's own ID. */
    private fun replacedThenStopped(): BookId {
        var n = 0
        while (true) {
            fresh()
            val path = book("Book.cbz")
            val old = on("Book.cbz").readBytes()
            val id = keep(path)
            assertTrue(stoppedAt(n++, done = true) { run(path, inPlace = true) })
            if (on("Book.cbz").isFile && !on("Book.cbz").readBytes().contentEquals(old)) return id
        }
    }

    /** Opened from History: no folder of its share was listed. */
    @Test
    fun dataFollowsBeforeTheReaderOpensTheNewFile() {
        val old = replacedThenStopped()
        val path = "$SHELF/Book.cbz"
        val tries = fake.tries
        jobs.recoverAt("$SHELF/Other.cbz")
        assertEquals("nothing asked for another book", tries, fake.tries)
        jobs.recoverAt(path)
        assertKeptFor(idOf(path), path)
        assertFalse(library.hasData(old))
        assertTidy()
    }

    /** Read before its data could follow: what was kept joins what the new file has by then. */
    @Test
    fun dataFollowsToANewFileReadMeanwhile() {
        val old = replacedThenStopped()
        val path = "$SHELF/Book.cbz"
        val new = BookIds.peek(on("Book.cbz"))
        library.addHistory(HistoryItem(path, "Book", 0, 3, 9, new))
        listed()
        assertKeptFor(new, path)
        assertEquals(9L, library.historyFor(new)!!.time)
        assertEquals(1, library.history().size)
        assertFalse(library.hasData(old))
        assertTidy()
    }

    /** The share drops as the new file gets its name; its copy put on the device is read before the share is back. */
    @Test
    fun dataFollowsThoughTheCopyOnTheDeviceWasRead() {
        val path = book("Book.cbz")
        val old = keep(path)
        fake.step = { what, done ->
            if (done && what == "rename Shelf/~Book.cbz Shelf/Book.cbz") {
                fake.offline = true
                throw RemoteException(RemoteException.Reason.UNREACHABLE, "lost")
            }
        }
        assertEquals(1, (run(path, inPlace = true) as FileWork.Outcome.Failed).summary!!.onDevice!!.instead)
        val copy = File(output, "${OutputLocation.FOLDER}/Book.cbz")
        val new = BookIds.of(copy)
        library.addHistory(HistoryItem(copy.path, "Book", 0, 3, 9, new))
        fake.step = { _, _ -> }
        fake.offline = false
        clock += Remotes.QUIET_MS
        jobs.recoverAt(path)
        assertEquals(new, idOf(path))
        assertKeptFor(new, path)
        assertFalse(library.hasData(old))
        assertTrue(jobs.handovers.entries().isEmpty())
    }

    /** The share lost at every step in turn, for that one call or for good: the app goes on. */
    @Test
    fun theShareLostAtAnyStepLosesNeitherBookNorData() {
        var losses = 0
        for ((name, inPlace) in listOf("Book.cb7" to false, "Book.cbz" to true, "Book.cb7" to true)) for (forGood in listOf(false, true)) for (done in listOf(false, true)) {
            var at = 0
            while (true) {
                fresh()
                val path = book(name)
                val old = on(name).readBytes()
                val id = keepAlike(path)
                val where = "$name, in place $inPlace, step $at, for good $forGood, done $done"
                var n = 0
                var lost = false
                fake.step = { what, after ->
                    if (after == done && (!done || FakeRemoteFs.changes(what)) && n++ == at) {
                        lost = true
                        fake.offline = forGood
                        throw RemoteException(RemoteException.Reason.UNREACHABLE, "lost")
                    }
                }
                run(path, inPlace = inPlace)
                if (!lost) break
                losses++
                fake.step = { _, _ -> }
                fake.offline = false
                clock += Remotes.QUIET_MS
                listed()
                assertWhole(where, name, old, id, inPlace)
                assertTrue(where, jobs.handovers.entries().isEmpty())
                at++
            }
        }
        assertTrue("$losses losses", losses > 140)
    }

    private companion object {
        const val SHELF = "/net/s1/Shelf"
        const val BOOK_TIME = 1_600_000_000_000L

        /** When an upload was journaled, and the stamp in the name a book is set aside under. */
        val MADE_AT = Regex("\"made\":\\d+,?")
        val ASIDE_STAMP = Regex("\\.[0-9a-z]{6,13}(?:-\\d+)?\\.(?=emanata-kept)")
        val WRITES = listOf("mkdir", "create", "write", "rename", "delete", "remove")
    }
}
