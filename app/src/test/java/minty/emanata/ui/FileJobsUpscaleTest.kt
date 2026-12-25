package minty.emanata.ui

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import minty.emanata.ai.AiPicks
import minty.emanata.ai.AiStep
import minty.emanata.ai.Fallback
import minty.emanata.ai.ModelCatalog
import minty.emanata.ai.UpscaleChain
import minty.emanata.ai.Upscaled
import minty.emanata.compact.Compactor
import minty.emanata.compact.Handovers
import minty.emanata.compact.OutputMarks
import minty.emanata.compact.PageWork
import minty.emanata.compact.UpscaleStopped
import minty.emanata.compact.UpscaledPages
import minty.emanata.data.BookIds
import minty.emanata.data.FreeSpace
import minty.emanata.data.HistoryItem
import minty.emanata.data.Library
import minty.emanata.data.OpenBooks
import minty.emanata.data.PageCounts
import minty.emanata.data.Prefs
import minty.emanata.data.ReadingDirection
import minty.emanata.files.FileProblem
import minty.emanata.files.FileWork
import minty.emanata.meta.BookMetadata
import minty.emanata.net.ChangeRefused
import minty.emanata.net.Remotes
import minty.emanata.reader.ComicInfo
import minty.emanata.testing.FakeImages
import minty.emanata.testing.FakeJxl
import minty.emanata.testing.FakeUpscaler
import minty.emanata.testing.awaitUntil
import minty.emanata.testing.bookId
import minty.emanata.testing.ref
import org.apache.commons.compress.archivers.sevenz.SevenZMethod
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.Collections
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.concurrent.thread

/** Upscale as queued: the new book, what follows it, going on after a stop, and the original never harmed. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FileJobsUpscaleTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var library: Library
    private lateinit var jobs: FileJobs
    private val ai = FakeUpscaler()
    private val two = ModelCatalog.byId(ModelCatalog.DEFAULT_UPSCALE)!!
    private val clean = ModelCatalog.forStep(AiStep.ARTIFACTS).first { it.scale == 1 }

    /** The bytes free where a file goes. */
    private var free: (File) -> Long = { Long.MAX_VALUE / 2 }

    /** A run's end of the work: canceled once not [alive]; what it was told of waits. */
    private class Running : FileWork.Progress {
        @Volatile
        override var alive = true
        val pauses: MutableList<FileWork.Pause?> = Collections.synchronizedList(ArrayList())

        override fun report(done: Long, total: Long) = Unit
        override fun stoppable(can: Boolean) = Unit
        override fun item(name: String, index: Int, count: Int) = Unit
        override fun paused(why: FileWork.Pause?) {
            pauses += why
        }
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit().clear().commit()
        library = Library(context)
        val jxl = FakeJxl()
        jobs = FileJobs(context, library, Prefs(context), { ai }, { jxl }, { FreeSpace(null) { free(it) } }) { PageWork(jxl, FakeImages()) }
    }

    private fun zip(name: String, pages: Int, info: String? = null): File = File(tmp.root, name).also { file ->
        ZipOutputStream(file.outputStream()).use { zip ->
            for (i in 1..pages) {
                zip.putNextEntry(ZipEntry("$i.png"))
                zip.write(FakeUpscaler.png(i))
                zip.closeEntry()
            }
            info?.let {
                zip.putNextEntry(ZipEntry("ComicInfo.xml"))
                zip.write(it.toByteArray())
                zip.closeEntry()
            }
        }
    }

    private fun sevenZip(name: String, pages: Int): File = File(tmp.root, name).also { file ->
        SevenZOutputFile(file).use { out ->
            out.setContentCompression(SevenZMethod.COPY)
            for (i in 1..pages) {
                val data = FakeUpscaler.png(i)
                val e = out.createArchiveEntry(File(tmp.root, "x"), "$i.png")
                e.size = data.size.toLong()
                out.putArchiveEntry(e)
                out.write(data)
                out.closeArchiveEntry()
            }
        }
    }

    private fun upscale(book: File, inPlace: Boolean = false, skipHidden: Boolean = false, p: Running = Running(), chain: UpscaleChain = UpscaleChain(listOf(two)), embed: FileJobs.Embed? = null): FileWork.Outcome {
        val paths = listOf(book.absolutePath)
        return jobs.upscale(paths, FileJobs.Upscale(mapOf(book.absolutePath to chain)), inPlace, skipHidden, jobs.look(paths), p, embed = embed)
    }

    private fun names(book: File) = ZipFile(book).use { z -> z.entries().toList().map { it.name } }

    /** The size of each page of [book], a stand-in's JPEG XL. */
    private fun sizes(book: File) = ZipFile(book).use { z ->
        z.entries().toList().filter { it.name.endsWith(".jxl") }.map { e -> FakeJxl().info(z.getInputStream(e).readBytes())!!.let { listOf(it.width, it.height) } }
    }

    /** The pages kept, and all that is. */
    private val kept get() = everything.filter { it.extension == "jxl" }
    private val everything get() = UpscaledPages.dirIn(context).listFiles().orEmpty().toList()

    private fun noneLeftBehind() {
        assertTrue(tmp.root.list()!!.none { it.endsWith(".part") })
        assertFalse(Compactor.scratchIn(context).exists())
    }

    @Test
    fun aBookBecomesAnUpscaledOneBesideItAndItsDataFollows() {
        val book = zip("Book.cbz", 3, "<ComicInfo><Title>T</Title><PageCount>3</PageCount></ComicInfo>")
        val bytes = book.readBytes()
        val old = ref(book)
        library.setFavorite(old, true)
        library.setHiddenPages(old, setOf(1), 3)
        library.addHistory(HistoryItem(book.absolutePath, book.name, 1, 2, 5, old.id))
        library.setAiPicks(old, AiPicks.NONE.with(AiStep.ARTIFACTS, clean.id))
        val outcome = upscale(book) as FileWork.Outcome.Done
        val out = File(tmp.root, "Book (upscaled).cbz")
        assertEquals(out.absolutePath, outcome.path)
        assertEquals(listOf("1.jxl", "2.jxl", "3.jxl", "ComicInfo.xml"), names(out))
        assertEquals(List(3) { listOf(24, 36) }, sizes(out))
        assertTrue(outcome.summary!!.reencoded.isEmpty())
        val xml = ZipFile(out).use { z -> String(z.getInputStream(z.getEntry("ComicInfo.xml")).readBytes()) }
        assertTrue(xml.contains("<Title>T</Title>"))
        assertTrue("its pages are the new ones", listOf("1.jxl", "2.jxl", "3.jxl").all { xml.contains("Key=\"$it\"") })
        assertArrayEquals("the book as it was", bytes, book.readBytes())
        assertTrue(OutputMarks.verified(out, BookIds.xxh3).upscaled)
        val now = bookId(out)
        assertTrue(library.isFavorite(now))
        assertEquals(setOf(1), library.hiddenPages(now))
        assertEquals(1, library.historyFor(now)!!.page)
        assertEquals("no AI on pages that have been through it", AiPicks.NONE, library.aiPicks(now))
        assertEquals("its models closed", 1, ai.closed)
        assertTrue("no page kept once in place", everything.isEmpty())
        assertTrue(jobs.handovers.entries().isEmpty())
        noneLeftBehind()

        // Not twice, hidden pages or not.
        val again = upscale(out, skipHidden = true) as FileWork.Outcome.Done
        assertEquals(0, again.count)
        assertEquals(1, again.summary!!.already)
        assertEquals(3, ai.made)
        // The book again: a new file, under the next free name.
        assertEquals("Book (upscaled 2).cbz", File((upscale(book) as FileWork.Outcome.Done).path!!).name)
    }

    /** Android empties the cache by itself, also of an app at work. */
    @Test
    fun theCacheEmptiedMeanwhileTakesNoFinishedPage() {
        val book = zip("Long.cbz", 6)
        ai.answer = { null.also { _ -> if (it == 4) context.cacheDir.deleteRecursively() } }
        val done = upscale(book) as FileWork.Outcome.Done
        assertEquals(6, sizes(File(done.path!!)).size)
        assertEquals("none made twice", 6, ai.made)
        noneLeftBehind()
    }

    @Test
    fun aRunStoppedGoesOnAtItsFirstUnfinishedPage() {
        val book = zip("Long.cbz", 6)
        val bytes = book.readBytes()
        val run = Running()
        // Canceled as the fourth page starts.
        ai.answer = { if (it == 3) null.also { run.alive = false } else null }
        val stopped = upscale(book, inPlace = true, p = run)
        assertTrue("$stopped", stopped is FileWork.Outcome.Canceled)
        assertArrayEquals(bytes, book.readBytes())
        assertEquals(3, kept.size)
        noneLeftBehind()
        assertEquals(3, ai.made)
        ai.answer = { null }
        val done = upscale(book, inPlace = true) as FileWork.Outcome.Done
        assertEquals("only the three pages left", 6, ai.made)
        assertEquals(book.absolutePath, done.path)
        assertEquals(List(6) { listOf(24, 36) }, sizes(book))
        assertTrue(everything.isEmpty())
        assertEquals("closed after each run", 2, ai.closed)
    }

    @Test
    fun inPlaceANonZipBookBecomesACbzOnceItIsWhole() {
        val book = sevenZip("Old.cb7", 2)
        val old = ref(book)
        library.setRead(old, true)
        val outcome = upscale(book, inPlace = true) as FileWork.Outcome.Done
        val out = File(tmp.root, "Old.cbz")
        assertEquals(out.absolutePath, outcome.path)
        assertEquals(listOf(book.absolutePath), outcome.gone)
        assertFalse(book.exists())
        assertTrue(library.isRead(bookId(out)))
        assertEquals(AiPicks.NONE, library.aiPicks(bookId(out)))
    }

    @Test
    fun pagesNotEnlargedStayByteForByteAndAreNamed() {
        val book = zip("Mixed.cbz", 3)
        ai.answer = { if (it == 1) Upscaled.Kept(Fallback.TOO_LARGE) else null }
        val outcome = upscale(book) as FileWork.Outcome.Done
        val out = File(outcome.path!!)
        assertEquals(listOf("1.jxl", "2.png", "3.jxl"), names(out))
        assertArrayEquals(FakeUpscaler.png(2), ZipFile(out).use { z -> z.getInputStream(z.getEntry("2.png")).readBytes() })
        assertEquals(mapOf(out.name to listOf("2.png")), outcome.summary!!.failed)
        // None enlarged: no new book.
        val large = zip("Large.cbz", 2)
        ai.answer = { Upscaled.Kept(Fallback.TOO_LARGE) }
        val none = upscale(large) as FileWork.Outcome.Done
        assertEquals(0, none.count)
        assertEquals(mapOf("Large.cbz" to listOf("1.png", "2.png")), none.summary!!.failed)
        assertFalse(File(tmp.root, "Large (upscaled).cbz").exists())
    }

    @Test
    fun aBookNoneOfWhosePagesIsEnlargedStaysWithItsHiddenPagesToo() {
        val book = zip("Large.cbz", 3)
        val bytes = book.readBytes()
        library.setHiddenPages(ref(book), setOf(1), 3)
        ai.answer = { Upscaled.Kept(Fallback.TOO_LARGE) }
        val none = upscale(book, inPlace = true, skipHidden = true) as FileWork.Outcome.Done
        assertEquals(0, none.count)
        assertEquals(1, none.summary!!.unchanged)
        assertEquals(mapOf("Large.cbz" to listOf("1.png", "3.png")), none.summary.failed)
        assertArrayEquals(bytes, book.readBytes())
        // Not taken to be upscaled: it can be once a fallback is set.
        ai.answer = { null }
        assertEquals(1, (upscale(book, inPlace = true, skipHidden = true) as FileWork.Outcome.Done).count)
        assertEquals(listOf("1.jxl", "3.jxl"), names(book))
    }

    @Test
    fun aModelThatFailsLeavesTheBookAndKeepsThePagesDone() {
        val book = zip("Broken.cbz", 4)
        val bytes = book.readBytes()
        ai.answer = { if (it >= 2) Upscaled.Failed(Fallback.FAILED) else null }
        val failed = upscale(book, inPlace = true) as FileWork.Outcome.Failed
        assertEquals(UpscaleStopped.Why.MODEL_FAILED to "Broken.cbz", (failed.error as UpscaleStopped).let { it.why to it.book })
        assertArrayEquals("not half upscaled", bytes, book.readBytes())
        assertEquals(2, kept.size)
        noneLeftBehind()
        ai.answer = { null }
        assertTrue(upscale(book, inPlace = true) is FileWork.Outcome.Done)
        assertEquals(4, ai.made)
    }

    @Test
    fun aPageThatAlwaysFailsIsKeptAndTheBookIsMadeBesideTheOriginal() {
        val bad = FakeUpscaler.png(3)
        for (name in listOf("Bad.cbz", "Bad.cb7")) {
            val book = if (name.endsWith("7")) sevenZip(name, 6) else zip(name, 6)
            val bytes = book.readBytes()
            library.setRead(ref(book), true)
            ai.becomes = { if (it.contentEquals(bad)) throw IllegalArgumentException("odd page") else null }
            val outcome = upscale(book, inPlace = true) as FileWork.Outcome.Done
            val out = File(tmp.root, "Bad (upscaled).cbz")
            assertEquals(out.absolutePath, outcome.path)
            assertEquals(listOf("1.jxl", "2.jxl", "3.png", "4.jxl", "5.jxl", "6.jxl"), names(out))
            assertEquals(mapOf(out.name to listOf("3.png")), outcome.summary!!.failed)
            assertEquals(outcome.summary.failed, outcome.summary.broken)
            assertArrayEquals("the original stays, though in place", bytes, book.readBytes())
            assertTrue(outcome.gone.isEmpty())
            assertTrue("what was kept for it follows, as for any new file", library.isRead(bookId(out)))
            assertTrue(jobs.handovers.entries().isEmpty())
            noneLeftBehind()
            // Asked again, the page does well this time: made alone, and the book replaced.
            assertEquals(5, kept.size)
            val made = ai.made
            ai.becomes = { null }
            val done = upscale(book, inPlace = true) as FileWork.Outcome.Done
            assertEquals(made + 1, ai.made)
            assertEquals(File(tmp.root, "Bad.cbz").absolutePath, done.path)
            assertEquals(List(6) { listOf(24, 36) }, sizes(File(done.path!!)))
            assertTrue(everything.isEmpty())
            for (f in tmp.root.listFiles()!!) f.delete()
        }
    }

    @Test
    fun eachBookGivenUpIsNamedAndTheOthersAreDone() {
        val books = listOf(zip("A.cbz", 1), zip("B.cbz", 2), zip("C.cbz", 1))
        val paths = books.map { it.absolutePath }
        val chain = UpscaleChain(listOf(two))
        // A's chain makes nothing larger, B has none.
        val outcome = jobs.upscale(
            paths, FileJobs.Upscale(mapOf(paths[0] to UpscaleChain(listOf(clean)), paths[2] to chain)), false, false, jobs.look(paths), Running()
        ) as FileWork.Outcome.Failed
        assertEquals(1, outcome.done)
        val stopped = outcome.summary!!.stopped.map { it as UpscaleStopped }
        assertEquals(listOf("A.cbz" to UpscaleStopped.Why.NO_UPSCALER, "B.cbz" to UpscaleStopped.Why.MODEL_MISSING), stopped.map { it.book to it.why })
        assertSame(stopped[0], outcome.error)
    }

    @Test
    fun aDeviceFullMidwayEndsTheBookAtThatPageAndKeepsThePagesDone() {
        val book = zip("Full.cbz", 6)
        val bytes = book.readBytes()
        // The third page made no longer fits; the smaller originals would.
        free = { if (it == UpscaledPages.dirIn(context) && ai.made > 2) 0 else Long.MAX_VALUE / 2 }
        val failed = upscale(book, inPlace = true) as FileWork.Outcome.Failed
        assertEquals(ChangeRefused.Why.DEVICE_FULL, (failed.error as ChangeRefused).why)
        assertEquals("no page after it", 3, ai.asked)
        assertArrayEquals("not half upscaled", bytes, book.readBytes())
        assertEquals(2, kept.size)
        noneLeftBehind()
        free = { Long.MAX_VALUE / 2 }
        assertTrue(upscale(book, inPlace = true) is FileWork.Outcome.Done)
        assertEquals("the third again, and those after it", 7, ai.made)
        assertEquals(List(6) { listOf(24, 36) }, sizes(book))
    }

    @Test
    fun onlyTheBooksOwnFinishedPagesCountAsRoomItNeedsNoMore() {
        val book = zip("Room.cbz", 4)
        val run = Running()
        ai.answer = { if (it == 2) null.also { run.alive = false } else null }
        assertTrue(upscale(book, p = run) is FileWork.Outcome.Canceled)
        val own = kept.sumOf { it.length() }
        assertEquals(2, kept.size)
        // Another book's, more than this one needs in all.
        UpscaledPages(UpscaledPages.dirIn(context)).put(UpscaledPages.keyOf("other", "x"), ByteArray(100_000))
        // Twice its files (2x), for the pages and again for the new file, its own finished ones aside.
        val need = 4 * (1..4).sumOf { FakeUpscaler.png(it).size } - own + Compactor.SPARE_BYTES
        ai.answer = { null }
        free = { need - 1 }
        val failed = upscale(book) as FileWork.Outcome.Failed
        assertEquals(ChangeRefused.Why.DEVICE_FULL, (failed.error as ChangeRefused).why)
        assertEquals("told before any page", 3, ai.asked)
        free = { need }
        assertTrue(upscale(book) is FileWork.Outcome.Done)
        assertEquals("only the two pages left", 4, ai.made)
    }

    @Test
    fun aBookReadMeanwhileIsWaitedForThenPlaced() {
        val book = zip("Read.cbz", 2)
        val bytes = book.readBytes()
        OpenBooks.opened(book.absolutePath)
        val run = Running()
        var outcome: FileWork.Outcome? = null
        val working = thread { outcome = upscale(book, inPlace = true, p = run) }
        try {
            awaitUntil("the wait for the reader") { FileWork.Pause.BOOK_OPEN in run.pauses }
            assertEquals("made while it was read", 2, ai.made)
            assertTrue("its models closed for the wait", ai.letGos > 0)
            assertArrayEquals(bytes, book.readBytes())
        } finally {
            OpenBooks.closed(book.absolutePath)
        }
        working.join(20_000)
        assertEquals(book.absolutePath, (outcome as FileWork.Outcome.Done).path)
        assertEquals(List(2) { listOf(24, 36) }, sizes(book))
        assertNull("no wait left told", run.pauses.last())
    }

    @Test
    fun aCancelWhileTheBookIsReadKeepsBothItAndThePages() {
        val book = zip("Read.cbz", 2)
        val bytes = book.readBytes()
        OpenBooks.opened(book.absolutePath)
        val run = Running()
        var outcome: FileWork.Outcome? = null
        val working = thread { outcome = upscale(book, inPlace = true, p = run) }
        try {
            awaitUntil("the wait for the reader") { FileWork.Pause.BOOK_OPEN in run.pauses }
            run.alive = false
            working.join(20_000)
        } finally {
            OpenBooks.closed(book.absolutePath)
        }
        assertTrue(outcome is FileWork.Outcome.Canceled)
        assertArrayEquals(bytes, book.readBytes())
        assertEquals(2, kept.size)
        noneLeftBehind()
    }

    @Test
    fun aBookChangedMeanwhileIsNeverWrittenOver() {
        val book = zip("Changed.cbz", 2)
        val other = zip("Other.cbz", 5).readBytes()
        ai.answer = { if (it == 1) null.also { book.writeBytes(other) } else null }
        val failed = upscale(book, inPlace = true) as FileWork.Outcome.Failed
        assertEquals(FileProblem.Kind.ALTERED, (failed.error as FileProblem).kind)
        assertArrayEquals(other, book.readBytes())
        noneLeftBehind()
    }

    /** The new book beside it could be part old, part new; one deleted meanwhile lives on in its new book. */
    @Test
    fun aBookWrittenOverWhileItIsUpscaledBesideItselfMakesNoOther() {
        val other = zip("Other.cbz", 5).readBytes()
        for (deleted in listOf(false, true)) {
            val book = zip("Beside.cbz", 2)
            val old = ref(book)
            library.setFavorite(old, true)
            UpscaledPages.clear(UpscaledPages.dirIn(context))
            OpenBooks.opened(book.absolutePath)
            val run = Running()
            var outcome: FileWork.Outcome? = null
            val working = thread { outcome = upscale(book, p = run) }
            try {
                // Its pages are read by then, and its file closed.
                awaitUntil("the wait for the reader") { FileWork.Pause.BOOK_OPEN in run.pauses }
                if (deleted) assertTrue(book.delete()) else book.writeBytes(other)
            } finally {
                OpenBooks.closed(book.absolutePath)
            }
            working.join(20_000)
            val new = File(tmp.root, "Beside (upscaled).cbz")
            assertEquals(deleted, new.exists())
            if (deleted) {
                assertTrue("$outcome", outcome is FileWork.Outcome.Done)
            } else {
                assertEquals(FileProblem.Kind.ALTERED, ((outcome as FileWork.Outcome.Failed).error as FileProblem).kind)
                assertArrayEquals(other, book.readBytes())
                assertTrue(library.isFavorite(old.id))
            }
            assertTrue(jobs.handovers.entries().isEmpty())
            noneLeftBehind()
        }
    }

    @Test
    fun aBookMovedOrDeletedMeanwhileIsNotBroughtBack() {
        for (name in listOf("Gone.cbz", "Gone.cb7")) for (moved in listOf(true, false)) {
            val book = if (name.endsWith("7")) sevenZip(name, 2) else zip(name, 2)
            val old = ref(book)
            library.setFavorite(old, true)
            val away = File(tmp.newFolder(), name)
            OpenBooks.opened(book.absolutePath)
            val run = Running()
            var outcome: FileWork.Outcome? = null
            val working = thread { outcome = upscale(book, inPlace = true, p = run) }
            try {
                awaitUntil("the wait for the reader") { FileWork.Pause.BOOK_OPEN in run.pauses }
                if (moved) book.copyTo(away)
                assertTrue(book.delete())
            } finally {
                OpenBooks.closed(book.absolutePath)
            }
            working.join(20_000)
            assertEquals(FileProblem.Kind.GONE, ((outcome as FileWork.Outcome.Failed).error as FileProblem).kind)
            assertTrue("no new file", tmp.root.listFiles()!!.none { it.isFile })
            assertTrue("its data stays its own", library.isFavorite(old.id))
            assertTrue(jobs.handovers.entries().isEmpty())
            noneLeftBehind()
            UpscaledPages.clear(UpscaledPages.dirIn(context))
        }
    }

    @Test
    fun aNameTakenMeanwhileIsNeverWrittenOver() {
        val book = zip("Name.cbz", 2)
        val there = File(tmp.root, "Name (upscaled).cbz")
        ai.answer = { if (it == 1) null.also { there.writeText("mine") } else null }
        val outcome = upscale(book) as FileWork.Outcome.Done
        assertEquals("Name (upscaled 2).cbz", File(outcome.path!!).name)
        assertEquals("mine", there.readText())
        assertEquals(AiPicks.NONE, library.aiPicks(bookId(File(outcome.path!!))))
    }

    @Test
    fun aBookOnAShareIsLeftAlone() {
        val paths = listOf("${Remotes.TOP}/none/Far.cbz")
        val failed = jobs.upscale(paths, FileJobs.Upscale(mapOf(paths[0] to UpscaleChain(listOf(two)))), false, false, jobs.look(paths), Running()) as FileWork.Outcome.Failed
        assertEquals(ChangeRefused.Why.READ_ONLY, (failed.error as ChangeRefused).why)
        assertEquals(0, ai.asked)
    }

    @Test
    fun aBookWhoseChainEnlargesNothingIsRefused() {
        val book = zip("Plain.cbz", 1)
        val failed = upscale(book, chain = UpscaleChain(listOf(clean))) as FileWork.Outcome.Failed
        assertEquals(UpscaleStopped.Why.NO_UPSCALER, (failed.error as UpscaleStopped).why)
        assertEquals(0, ai.asked)
    }

    @Test
    fun aBookWhoseDataFollowsOnlyAtTheNextStartIsReadWithoutAiToo() {
        val book = zip("Stopped.cbz", 1)
        val old = ref(book)
        library.setFavorite(old, true)
        library.setAiPicks(old, AiPicks.NONE.with(AiStep.ARTIFACTS, clean.id))
        // The new file is in place; the app stopped before the data followed.
        val placed = zip("Stopped (upscaled).cbz", 2)
        val new = BookIds.peek(placed)
        jobs.handovers.add(Handovers.Entry(old.id, new, book.absolutePath, placed.absolutePath, false, intArrayOf(0), 1, noAi = true))
        jobs.recover()
        assertTrue(library.isFavorite(new))
        assertEquals(AiPicks.NONE, library.aiPicks(new))
    }

    /** What "Embed metadata" puts into [book]: right to left, confirmed. */
    private fun rtlFor(book: File) = FileJobs.Embed(mapOf(book.absolutePath to BookMetadata(BookMetadata.Direction(ReadingDirection.RTL, BookMetadata.From.BOOK))))

    /** The direction in the file of [book], and the one noted as in it. */
    private fun directions(book: File) = listOf(
        ZipFile(book).use { z -> ComicInfo.parse(z.getInputStream(z.getEntry("ComicInfo.xml")).readBytes()).emanata?.direction?.dir },
        library.embeddedDirection(bookId(book))
    )

    @Test
    fun theDirectionEmbeddedIsNotedAsTheNewFilesOwn() {
        val rtl = ReadingDirection.RTL
        val book = zip("Book.cbz", 1)
        library.setEmbedSeeded(ref(book), ReadingDirection.LTR)
        assertTrue(upscale(book, embed = rtlFor(book)) is FileWork.Outcome.Done)
        assertEquals(listOf(rtl, rtl), directions(File(tmp.root, "Book (upscaled).cbz")))
        val replaced = zip("Replaced.cbz", 3)
        library.setEmbedSeeded(ref(replaced), ReadingDirection.LTR)
        assertTrue(upscale(replaced, inPlace = true, embed = rtlFor(replaced)) is FileWork.Outcome.Done)
        assertEquals(listOf(rtl, rtl), directions(replaced))
        // Without Embed metadata what is noted stays.
        val plain = zip("Plain.cbz", 2)
        library.setEmbedSeeded(ref(plain), ReadingDirection.LTR)
        assertTrue(upscale(plain, inPlace = true) is FileWork.Outcome.Done)
        assertEquals(ReadingDirection.LTR, library.embeddedDirection(bookId(plain)))
    }

    @Test
    fun theDirectionEmbeddedIsNotedThoughTheAppStoppedOnceTheFileWasInPlace() {
        val book = zip("Book.cbz", 1)
        val out = File(tmp.root, "Book (upscaled).cbz")
        library.setEmbedSeeded(ref(book), ReadingDirection.LTR)
        library.setFavorite(ref(book), true)
        val stopping = Library(object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = super.getSharedPreferences(name, mode).let { real ->
                object : SharedPreferences by real {
                    override fun edit(): SharedPreferences.Editor = if (out.exists()) throw StoppedHere() else real.edit()
                }
            }
        })
        val jxl = FakeJxl()
        jobs = FileJobs(context, stopping, Prefs(context), { ai }, { jxl }, { FreeSpace(null) { free(it) } }) { PageWork(jxl, FakeImages()) }
        assertThrows(StoppedHere::class.java) { upscale(book, embed = rtlFor(book)) }
        assertNull(library.embeddedDirection(bookId(out)))
        FileJobs(context, library, Prefs(context)).recover()
        assertEquals(listOf(ReadingDirection.RTL, ReadingDirection.RTL), directions(out))
        assertEquals(AiPicks.NONE, library.aiPicks(bookId(out)))
    }

    @Test
    fun pagesHiddenOnlineAreKnownByTheirPlaceInTheFile() {
        val book = zip("Book.cbz", 4)
        // Online, pages 0 and 3 are not in the file.
        library.setPageCounts(ref(book).id, PageCounts(6, 4, setOf(0, 3)))
        library.setHiddenPages(ref(book), setOf(1), 6)
        assertEquals(setOf(0), jobs.upscales.look(listOf(book.absolutePath), emptyList()).single().hidden)
    }

    private class StoppedHere : Error("Stopped")

    @Test
    fun severalBooksGoOnPastOneThatFailsEachThroughItsOwnModels() {
        val four = ModelCatalog.byId("opencomic-ai-upscale-4x-compact-v2")!!
        val a = zip("A.cbz", 1)
        val broken = File(tmp.root, "B.cbz").apply { writeBytes(ByteArray(100) { 7 }) }
        val c = zip("C.cbz", 1)
        val paths = listOf(a, broken, c).map { it.absolutePath }
        val chains = mapOf(paths[0] to UpscaleChain(listOf(two)), paths[1] to UpscaleChain(listOf(two)), paths[2] to UpscaleChain(listOf(four)))
        val outcome = jobs.upscale(paths, FileJobs.Upscale(chains), false, false, jobs.look(paths), Running()) as FileWork.Outcome.Failed
        assertEquals(2, outcome.done)
        assertEquals(listOf(listOf(24, 36)), sizes(File(tmp.root, "A (upscaled).cbz")))
        assertEquals(listOf(listOf(48, 72)), sizes(File(tmp.root, "C (upscaled).cbz")))
        assertEquals("one set of models for the run", 1, ai.closed)
    }
}
