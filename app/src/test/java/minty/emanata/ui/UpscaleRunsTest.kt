package minty.emanata.ui

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import minty.emanata.ai.AiPicks
import minty.emanata.ai.AiStep
import minty.emanata.ai.Fallback
import minty.emanata.ai.ModelCatalog
import minty.emanata.ai.ModelDownloads
import minty.emanata.ai.Oversize
import minty.emanata.ai.UpscaleChain
import minty.emanata.ai.Upscaled
import minty.emanata.compact.Compactor
import minty.emanata.compact.PageWork
import minty.emanata.compact.UpscaleStopped
import minty.emanata.data.BookIds
import minty.emanata.data.Library
import minty.emanata.data.OpenBooks
import minty.emanata.data.Prefs
import minty.emanata.data.ReadingDirection
import minty.emanata.files.FileProblem
import minty.emanata.files.FileWork
import minty.emanata.files.UpscaleJournal
import minty.emanata.meta.BookMetadata
import minty.emanata.net.ChangeRefused
import minty.emanata.testing.FakeImages
import minty.emanata.testing.FakeJxl
import minty.emanata.testing.FakeUpscaler
import minty.emanata.testing.awaitUntil
import minty.emanata.testing.bookId
import minty.emanata.testing.ref
import minty.emanata.testing.whileNotStored
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** Upscale runs the app is stopped in the middle of: back in the queue when it opens again, for what they had not done. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class UpscaleRunsTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var library: Library
    private lateinit var jobs: FileJobs
    private val ai = FakeUpscaler()
    private val two = ModelCatalog.byId(ModelCatalog.DEFAULT_UPSCALE)!!
    private val four = ModelCatalog.byId("opencomic-ai-upscale-4x-compact-v2")!!
    private val clean = ModelCatalog.forStep(AiStep.ARTIFACTS).first { it.scale == 1 }
    private val runs get() = File(context.filesDir, "upscale-runs")

    @Before
    fun setUp() {
        FileWork.reset()
        UpscaleJournal.stopped()
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit().clear().commit()
        library = Library(context)
        jobs = opened()
    }

    @After
    fun tearDown() = FileWork.reset()

    /** The app's jobs, as when it opens. */
    private fun opened(): FileJobs {
        val jxl = FakeJxl()
        return FileJobs(context, library, Prefs(context), { ai }, { jxl }) { PageWork(jxl, FakeImages()) }
    }

    private fun zip(name: String, pages: Int, from: Int = 1): File = File(tmp.root, name).also { file ->
        ZipOutputStream(file.outputStream()).use { zip ->
            for (i in from until from + pages) {
                zip.putNextEntry(ZipEntry("$i.png"))
                zip.write(FakeUpscaler.png(i))
                zip.closeEntry()
            }
        }
    }

    private fun start(vararg books: File, chain: UpscaleChain = UpscaleChain(listOf(two)), inPlace: Boolean = false, quality: Int = 90, embed: FileJobs.Embed? = null, folders: List<FileJobs.PackPlan> = emptyList()) {
        val paths = books.map { it.absolutePath }
        FileActions.startUpscale(jobs, paths, FileJobs.Upscale((paths + folders.map { it.folder }).associateWith { chain }, quality), inPlace, embed = embed, folders = folders)
    }

    /**
     * Runs [start], and leaves the device as if the app was stopped when [at] has been asked for that
     * many pages: what it kept is as it was then, and nothing runs. What it did to books stays.
     */
    private fun stoppedAt(at: Int, start: () -> Unit) {
        val reached = Semaphore(0)
        val go = Semaphore(0)
        ai.answer = {
            if (it == at) {
                reached.release()
                go.acquire()
            }
            null
        }
        start()
        assertTrue("page asked for", reached.tryAcquire(20, TimeUnit.SECONDS))
        val saved = File(tmp.root, "saved").apply { deleteRecursively() }
        runs.copyRecursively(saved)
        FileWork.reset()
        go.release()
        awaitUntil("the run to clean up") { !Compactor.scratchIn(context).exists() && runs.list()!!.isEmpty() }
        ai.answer = { null }
        saved.copyRecursively(runs)
        saved.deleteRecursively()
        UpscaleJournal.stopped()
        jobs = opened()
    }

    private fun resume() = UpscaleRuns.resume(context, jobs)

    private fun outcome(): FileWork.Outcome {
        awaitUntil("the queue to end") { FileWork.operations.value.isNotEmpty() && !FileWork.busy }
        return FileWork.operations.value.last().outcome!!
    }

    private fun names(book: File) = ZipFile(book).use { z -> z.entries().toList().map { it.name } }

    @Test
    fun aRunStoppedIsBackInTheQueueAndGoesOnAtTheNextPage() {
        val books = listOf(zip("A.cbz", 2), zip("B.cbz", 4, from = 10))
        val embed = FileJobs.Embed(mapOf(books[1].absolutePath to BookMetadata(BookMetadata.Direction(ReadingDirection.RTL, BookMetadata.From.BOOK))))
        // A is done, and two pages of B.
        stoppedAt(4) { start(*books.toTypedArray(), quality = 77, embed = embed) }
        // The user moved it already.
        assertTrue(File(tmp.root, "A (upscaled).cbz").renameTo(File(tmp.root, "Moved.cbz")))
        val made = ai.made
        assertEquals("nothing queued by itself", emptyList<FileWork.Status>(), FileWork.operations.value)
        resume()
        val queued = FileWork.operations.value.single()
        assertEquals(FileWork.Kind.UPSCALE to 1, queued.kind to queued.count)
        val done = outcome() as FileWork.Outcome.Done
        assertEquals("B (upscaled).cbz", File(done.path!!).name)
        assertTrue("only the pages left", ai.made - made <= 2)
        assertFalse("A is not done twice", File(tmp.root, "A (upscaled).cbz").exists())
        assertTrue("embedded as reviewed", ZipFile(File(done.path)).use { z -> String(z.getInputStream(z.getEntry("ComicInfo.xml")).readBytes()) }.contains("YesAndRightToLeft"))
        assertTrue("over with", runs.list()!!.isEmpty())
        // Another start finds nothing.
        UpscaleJournal.stopped()
        resume()
        assertEquals(1, FileWork.operations.value.size)
    }

    @Test
    fun askedForTwiceARunIsQueuedOnce() {
        stoppedAt(1) { start(zip("A.cbz", 3)) }
        resume()
        resume()
        outcome()
        assertEquals(1, FileWork.operations.value.size)
        assertEquals(listOf("A (upscaled).cbz", "A.cbz"), tmp.root.list()!!.sorted())
    }

    @Test
    fun aFolderAndInPlaceGoOnAsTheyWereAsked() {
        val book = zip("Book.cbz", 1)
        val dir = File(tmp.root, "Loose").apply { mkdirs() }
        for (i in 20..22) File(dir, "$i.png").writeBytes(FakeUpscaler.png(i))
        File(dir, ".cover.jpg").writeText("x")
        val plan = FileJobs.PackPlan(dir.absolutePath, "Loose.cbz", unusual = listOf(".cover.jpg"), unusualToo = true)
        // Before the book, and so the folder, is begun.
        stoppedAt(0) { start(book, inPlace = true, chain = UpscaleChain(listOf(clean, two), Oversize.TwoX(two)), folders = listOf(plan)) }
        resume()
        val done = outcome() as FileWork.Outcome.Done
        assertEquals(2, done.count)
        assertEquals(listOf("1.jxl"), names(book))
        assertEquals(listOf(dir.absolutePath), done.gone)
        assertTrue(".cover.jpg" in names(File(tmp.root, "Loose.cbz")))
    }

    @Test
    fun aBookChangedOrGoneSinceIsLeftOutAndSaid() {
        val books = listOf(zip("Changed.cbz", 2), zip("Gone.cbz", 1, from = 5), zip("Same.cbz", 1, from = 7))
        stoppedAt(1) { start(*books.toTypedArray(), inPlace = true) }
        zip("Changed.cbz", 3, from = 30)
        val now = books[0].readBytes()
        books[1].delete()
        resume()
        val failed = outcome() as FileWork.Outcome.Failed
        assertEquals(FileProblem.Kind.ALTERED to "Changed.cbz", (failed.error as FileProblem).let { it.kind to it.name })
        assertEquals(1, failed.done)
        assertArrayEquals(now, books[0].readBytes())
        assertFalse(books[1].exists())
        assertEquals(listOf("7.jxl"), names(books[2]))
        assertTrue(runs.list()!!.isEmpty())
    }

    @Test
    fun aRunCanceledDoesNotComeBack() {
        val reached = Semaphore(0)
        val go = Semaphore(0)
        ai.answer = {
            reached.release()
            go.acquire()
            null
        }
        start(zip("A.cbz", 2))
        start(zip("B.cbz", 2))
        assertTrue("page asked for", reached.tryAcquire(20, TimeUnit.SECONDS))
        awaitUntil("both kept") { runs.listFiles()!!.count { it.name.endsWith(".json") } == 2 }
        val (first, second) = FileWork.operations.value.map { it.id }
        FileWork.cancel(second)
        assertEquals("waiting: gone at once", 1, runs.listFiles()!!.count { it.name.endsWith(".json") })
        FileWork.cancel(first)
        assertTrue("under way: gone as it is told, not once its page ends", runs.list()!!.isEmpty())
        go.release(10)
        assertTrue(outcome() is FileWork.Outcome.Canceled)
        UpscaleJournal.stopped()
        resume()
        assertEquals(2, FileWork.operations.value.size)
        assertTrue("nothing written after", runs.list()!!.isEmpty())
    }

    @Test
    fun aRunThatFailedIsOver() {
        start(File(tmp.root, "Broken.cbz").apply { writeBytes(ByteArray(100) { 7 }) })
        assertTrue(outcome() is FileWork.Outcome.Failed)
        assertTrue(runs.list()!!.isEmpty())
    }

    @Test
    fun aBookPlacedJustBeforeTheAppStoppedIsNotMadeAgain() {
        val book = zip("Placed.cbz", 1)
        val old = ref(book)
        library.setAiPicks(old, AiPicks.NONE.with(AiStep.ARTIFACTS, clean.id))
        val placed = zip("Placed (upscaled).cbz", 1, from = 3)
        val item = UpscaleJournal.Item(book.absolutePath, null, listOf(two.id), Prefs.AI_NONE, placed = UpscaleJournal.Placed(placed.absolutePath, BookIds.peek(placed)))
        val run = UpscaleJournal.Run(listOf(item), 90, 7, inPlace = false, skipHidden = false)
        jobs.upscales.journal.begin().keep(run)
        UpscaleJournal.stopped()
        resume()
        assertEquals("nothing left to queue", emptyList<FileWork.Status>(), FileWork.operations.value)
        assertEquals(AiPicks.NONE, library.aiPicks(bookId(placed)))
        assertTrue(runs.list()!!.isEmpty())
        // Another file at that place is not the one made.
        zip("Placed (upscaled).cbz", 2, from = 40)
        jobs.upscales.journal.begin().keep(run)
        UpscaleJournal.stopped()
        resume()
        assertEquals("Placed (upscaled 2).cbz", File((outcome() as FileWork.Outcome.Done).path!!).name)
    }

    /** Ends a run where it is, as the app stopping does. */
    private class Stopped : Error()

    /** What the user kept for folder [dir]: it a favorite, its first image too. */
    private fun keptFor(dir: File) {
        library.toggleFavoriteFolder(dir.absolutePath)
        library.setFavorite(ref(File(dir, "1.png")), true)
        library.setFolderAiPicks(dir.absolutePath, AiPicks(mapOf(AiStep.UPSCALE to two.id)))
    }

    /**
     * Upscales a new folder [name] of three images and a dot-file, the app stopping once its book is in place
     * and before what is kept for it followed: the folder. The book is `[name].cbz`, or with [keep] `[name] (upscaled).cbz`.
     */
    private fun stoppedAsPlaced(name: String, keep: Boolean = false): File {
        val dir = File(tmp.root, name).apply { mkdirs() }
        for (i in 1..3) File(dir, "$i.png").writeBytes(FakeUpscaler.png(i))
        File(dir, ".cover").writeText("x")
        keptFor(dir)
        val path = dir.absolutePath
        val chain = UpscaleChain(listOf(two))
        val plan = FileJobs.PackPlan(path, "$name.cbz", unusual = listOf(".cover"), keepFolder = keep)
        val kept = jobs.upscales.journal.begin()
        val item = UpscaleJournal.Item(path, jobs.look(listOf(path)).get().single().getOrThrow(), chain.ids, chain.overId, UpscaleJournal.Folder(plan.name, plan.unusual, false, keep))
        kept.keep(UpscaleJournal.Run(listOf(item), 90, 7, inPlace = !keep, skipHidden = false))
        val data = context.getSharedPreferences("library", Context.MODE_PRIVATE)
        // The library's first write once the book is there: it takes over what was kept.
        val stop = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> if (book(name, keep).exists()) throw Stopped() }
        data.registerOnSharedPreferenceChangeListener(stop)
        try {
            assertThrows(Stopped::class.java) {
                jobs.upscale(emptyList(), FileJobs.Upscale(mapOf(path to chain), 90), !keep, false, jobs.look(emptyList()), Going, folders = listOf(plan), kept = kept)
            }
        } finally {
            data.unregisterOnSharedPreferenceChangeListener(stop)
        }
        assertEquals(4, dir.list()!!.size)
        // That write undone.
        data.edit().clear().commit()
        keptFor(dir)
        UpscaleJournal.stopped()
        jobs = opened()
        return dir
    }

    private fun book(folder: String, keep: Boolean = false) = File(tmp.root, if (keep) "$folder (upscaled).cbz" else "$folder.cbz")

    private object Going : FileWork.Progress {
        override val alive = true
        override fun report(done: Long, total: Long) = Unit
        override fun stoppable(can: Boolean) = Unit
        override fun item(name: String, index: Int, count: Int) = Unit
    }

    /** The book of folder [dir] is the one made, and has what was kept for the folder. */
    private fun assertTookOver(dir: File, keep: Boolean = false) {
        val id = bookId(book(dir.name, keep))
        assertTrue(library.isFavorite(id))
        assertEquals("its pages have been through it", AiPicks.NONE, library.aiPicks(id))
        assertEquals("not made again", 3, ai.asked)
        assertTrue(runs.list()!!.isEmpty())
    }

    @Test
    fun aFolderWhoseBookWasJustPlacedHandsOverWhatIsKeptAndGoes() {
        val dir = stoppedAsPlaced("Loose")
        resume()
        assertEquals("nothing left to queue or tell", emptyList<FileWork.Status>(), FileWork.operations.value)
        assertFalse(dir.exists())
        assertFalse(library.isFavoriteFolder(dir.absolutePath))
        assertTookOver(dir)
    }

    @Test
    fun aFolderHalfGoneAsTheAppStoppedGoesWhole() {
        val dir = stoppedAsPlaced("Half")
        assertTrue(File(dir, "1.png").delete())
        resume()
        assertEquals(emptyList<FileWork.Status>(), FileWork.operations.value)
        assertFalse(dir.exists())
        assertTookOver(dir)
    }

    @Test
    fun aFolderKeptStaysWithAllItHadAndItsBookTakesACopy() {
        val dir = stoppedAsPlaced("Kept", keep = true)
        resume()
        assertEquals(emptyList<FileWork.Status>(), FileWork.operations.value)
        assertEquals(4, dir.list()!!.size)
        assertTrue(library.isFavoriteFolder(dir.absolutePath) && library.isFavorite(bookId(File(dir, "1.png"))))
        assertTookOver(dir, keep = true)
    }

    @Test
    fun aFolderThatHoldsMoreByThenStaysAndIsSaid() {
        val dir = stoppedAsPlaced("More")
        File(dir, "4.png").writeBytes(FakeUpscaler.png(4))
        resume()
        val told = outcome() as FileWork.Outcome.Failed
        assertEquals(FileProblem.Kind.NOT_DELETED to "More", (told.error as FileProblem).let { it.kind to it.name })
        assertEquals(1 to 1, told.done to told.count)
        assertEquals(5, dir.list()!!.size)
        assertTookOver(dir)
    }

    @Test
    fun aFolderWhoseDataCannotBeStoredStaysAndIsSaid() {
        val dir = stoppedAsPlaced("Full")
        val told = whileNotStored(context, "library") {
            resume()
            outcome() as FileWork.Outcome.Done
        }
        assertEquals(1 to listOf("Full"), told.count to told.summary!!.unstored)
        assertEquals(4, dir.list()!!.size)
        assertTookOver(dir)
    }

    @Test
    fun aFolderOpenInTheReaderStaysWithAllItHadAndIsSaid() {
        val dir = stoppedAsPlaced("Read")
        val image = File(dir, "1.png")
        OpenBooks.opened(image.absolutePath)
        try {
            resume()
            assertEquals(ChangeRefused.Why.IN_READER, ((outcome() as FileWork.Outcome.Failed).error as ChangeRefused).why)
        } finally {
            OpenBooks.closed(image.absolutePath)
        }
        assertEquals(4, dir.list()!!.size)
        assertTrue(library.isFavoriteFolder(dir.absolutePath) && library.isFavorite(bookId(image)))
        assertTookOver(dir)
    }

    @Test
    fun aPageThatStopsTheAppEachTimeIsGivenUp() {
        val book = zip("Crash.cbz", 4)
        // Two pages, then the app stops in the third, again and again.
        stoppedAt(2) { start(book) }
        for (n in 1..UpscaleRuns.MAX_TRIES) {
            val asked = ai.asked
            stoppedAt(asked) { resume() }
            assertEquals("try $n", asked + 1, ai.asked)
        }
        resume()
        val told = outcome() as FileWork.Outcome.Failed
        assertEquals(UpscaleStopped.Why.APP_STOPPED, (told.error as UpscaleStopped).why)
        assertTrue(runs.list()!!.isEmpty())
        // The user may: at the page it was at.
        val made = ai.made
        start(book)
        awaitUntil("a second operation") { FileWork.operations.value.size == 2 }
        assertTrue(outcome() is FileWork.Outcome.Done)
        assertTrue(ai.made - made <= 2)
    }

    /** Whoever deletes an original behind its Upscale counts on the new file. */
    @Test
    fun aDeleteWaitingBehindARunLeavesAloneOnlyWhatGotNoNewFile() {
        val book = zip("A.cbz", 1)
        val broken = File(tmp.root, "Broken.cbz").apply { writeBytes(ByteArray(100) { 7 }) }
        val dirs = listOf(5, 6).map { n -> File(tmp.root, "Loose $n").apply { mkdirs() }.also { File(it, "$n.png").writeBytes(FakeUpscaler.png(n)) } }
        val plans = dirs.map { FileJobs.PackPlan(it.absolutePath, "${it.name}.cbz", keepFolder = true) }
        val asked = FileJobs.WaitingDeletes.ask()
        fun kept() = (listOf(book, broken) + dirs).map { FileJobs.WaitingDeletes.keeps(asked, it.absolutePath) }
        val go = Semaphore(0)
        FileWork.start(FileWork.Kind.COPY, "held.cbz") { go.acquire(); FileWork.Outcome.Done(null) }
        start(book, broken, folders = plans)
        awaitUntil("what is there looked up") { runs.listFiles().orEmpty().any { it.name.endsWith(".json") } }
        // Not packed: it holds more than images by now.
        File(dirs[1], "notes.txt").writeText("x")
        go.release()
        assertEquals(2, (outcome() as FileWork.Outcome.Failed).done)
        assertEquals(listOf(null, FileProblem.Kind.KEPT, null, FileProblem.Kind.KEPT), kept())
        FileJobs.WaitingDeletes.done(asked)
    }

    @Test
    fun aDeleteWaitingBehindARunGivenUpLeavesItsBook() {
        val book = zip("A.cbz", 1)
        val item = UpscaleJournal.Item(book.absolutePath, null, listOf(two.id), Prefs.AI_NONE)
        jobs.upscales.journal.begin().apply {
            keep(UpscaleJournal.Run(listOf(item), 90, 7, inPlace = false, skipHidden = false))
            repeat(UpscaleRuns.MAX_TRIES) { starts() }
        }
        UpscaleJournal.stopped()
        val go = Semaphore(0)
        FileWork.start(FileWork.Kind.COPY, "held.cbz") { go.acquire(); FileWork.Outcome.Done(null) }
        resume()
        val asked = FileJobs.WaitingDeletes.ask()
        go.release()
        assertEquals(UpscaleStopped.Why.APP_STOPPED, ((outcome() as FileWork.Outcome.Failed).error as UpscaleStopped).why)
        assertEquals(FileProblem.Kind.KEPT, FileJobs.WaitingDeletes.keeps(asked, book.absolutePath))
        FileJobs.WaitingDeletes.done(asked)
    }

    /** A book upscaled before is finished; one left as it is because none of its pages could be enlarged is not. */
    @Test
    fun aDeleteWaitingBehindARunTellsWhatNeedsNothingFromWhatFailedAtItsPages() {
        start(zip("A.cbz", 1))
        val before = File((outcome() as FileWork.Outcome.Done).path!!)
        val large = zip("Large.cbz", 2, from = 3)
        val dir = File(tmp.root, "Loose").apply { mkdirs() }.also { File(it, "7.png").writeBytes(FakeUpscaler.png(7)) }
        ai.answer = { Upscaled.Kept(Fallback.TOO_LARGE) }
        val asked = FileJobs.WaitingDeletes.ask()
        start(before, large, folders = listOf(FileJobs.PackPlan(dir.absolutePath, "Loose.cbz", keepFolder = true)))
        awaitUntil("a second operation") { FileWork.operations.value.size == 2 }
        val summary = (outcome() as FileWork.Outcome.Done).summary!!
        assertEquals(3 to 1, summary.unchanged to summary.already)
        assertEquals(listOf(FileProblem.Kind.NEEDLESS, FileProblem.Kind.KEPT, FileProblem.Kind.KEPT), listOf(before, large, dir).map { FileJobs.WaitingDeletes.keeps(asked, it.absolutePath) })
        FileJobs.WaitingDeletes.done(asked)
    }

    @Test
    fun aDeleteOfAFolderWaitingBehindARunIsNotToldItNeededNothingWhenABookInItGotANewFile() {
        start(zip("A.cbz", 1))
        val before = File((outcome() as FileWork.Outcome.Done).path!!)
        val book = zip("B.cbz", 2)
        val asked = FileJobs.WaitingDeletes.ask()
        start(before, book)
        awaitUntil("a second operation") { FileWork.operations.value.size == 2 }
        val done = outcome() as FileWork.Outcome.Done
        assertEquals(1 to 1, done.count to done.summary!!.already)
        assertEquals(listOf(FileProblem.Kind.NEEDLESS, null, FileProblem.Kind.ALTERED), listOf(before, book, tmp.root).map { FileJobs.WaitingDeletes.keeps(asked, it.absolutePath) })
        FileJobs.WaitingDeletes.done(asked)
    }

    @Test
    fun aRunStoppedInAWaitIsNotCountedAgainstItsPages() {
        fun tries() = runs.listFiles().orEmpty().filter { it.name.endsWith(".tries") }.map { it.readText() }
        val go = Semaphore(0)
        ai.answer = { null.also { go.acquire() } }
        ai.waits = { FileWork.Pause.READER }
        start(zip("A.cbz", 1))
        awaitUntil("the wait") { FileWork.current?.paused == FileWork.Pause.READER }
        assertEquals(emptyList<String>(), tries())
        ai.waits = { null }
        awaitUntil("the page to begin") { ai.asked == 1 }
        assertEquals(listOf("1"), tries())
        go.release()
        assertTrue(outcome() is FileWork.Outcome.Done)
        assertEquals(emptyList<String>(), tries())
    }

    @Test
    fun aModelNoLongerKnownIsSaidNotLeftOut() {
        val item = UpscaleJournal.Item(zip("A.cbz", 1).absolutePath, null, listOf("imported-and-deleted", two.id), Prefs.AI_NONE)
        jobs.upscales.journal.begin().keep(UpscaleJournal.Run(listOf(item), 90, 7, inPlace = false, skipHidden = false))
        UpscaleJournal.stopped()
        resume()
        assertEquals(UpscaleStopped.Why.MODEL_MISSING, ((outcome() as FileWork.Outcome.Failed).error as UpscaleStopped).why)
        assertEquals(0, ai.asked)
    }

    @Test
    fun aModelThatWasOnItsWayIsDownloadedOn() {
        val item = UpscaleJournal.Item(zip("A.cbz", 1).absolutePath, null, listOf(four.id), Prefs.AI_NONE)
        jobs.upscales.journal.begin().keep(UpscaleJournal.Run(listOf(item), 90, 7, inPlace = false, skipHidden = false, downloads = listOf(four.id)))
        UpscaleJournal.stopped()
        assertNull(ModelDownloads.state.value.states[four.id])
        resume()
        assertNotNull("asked for again, though it may fail here", ModelDownloads.state.value.states[four.id])
        assertNull("no other", ModelDownloads.state.value.states[two.id])
        outcome()
    }

    @Test
    fun aChainIsFoundAgainByItsModelsAndFallback() {
        for (chain in listOf(UpscaleChain(listOf(clean, four), Oversize.TwoX(two)), UpscaleChain(listOf(two), Oversize.Main), UpscaleChain(listOf(two)))) {
            assertEquals(chain, UpscaleChain.of(chain.ids, chain.overId))
        }
        assertNull(UpscaleChain.of(listOf(two.id), "deleted"))
    }

    @Test
    fun itGoesOnAtTheFirstScreenAlone() {
        var times = 0
        UpscaleRuns.atFirstScreen(context as Application) { times++ }
        assertEquals(0, times)
        Robolectric.buildActivity(Activity::class.java).setup()
        Robolectric.buildActivity(Activity::class.java).setup()
        assertEquals(1, times)
    }
}
