package minty.emanata.ui

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import minty.emanata.ai.AiPicks
import minty.emanata.ai.AiStep
import minty.emanata.ai.Fallback
import minty.emanata.ai.ModelCatalog
import minty.emanata.ai.UpscaleChain
import minty.emanata.ai.Upscaled
import minty.emanata.compact.Compactor
import minty.emanata.compact.FlatNames
import minty.emanata.compact.LossyJxl
import minty.emanata.compact.OutputMarks
import minty.emanata.compact.PageWork
import minty.emanata.compact.UpscaleStopped
import minty.emanata.compact.UpscaledPages
import minty.emanata.data.BookIds
import minty.emanata.data.FolderLayout
import minty.emanata.data.FreeSpace
import minty.emanata.data.Library
import minty.emanata.data.OpenBooks
import minty.emanata.data.Prefs
import minty.emanata.data.ReaderLayout
import minty.emanata.files.ConvertRates
import minty.emanata.files.FileProblem
import minty.emanata.files.FileWork
import minty.emanata.files.UpscaleJournal
import minty.emanata.net.ChangeRefused
import minty.emanata.net.FakeRemoteFs
import minty.emanata.net.Remotes
import minty.emanata.testing.FakeImages
import minty.emanata.testing.FakeJxl
import minty.emanata.testing.FakeUpscaler
import minty.emanata.testing.awaitUntil
import minty.emanata.testing.bookId
import minty.emanata.testing.ref
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
import java.nio.file.Files
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.util.Collections
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.concurrent.thread

/** Upscale of folders of loose images, alone and with books, and the times an Upscale run foretells and learns. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FileJobsUpscaleFoldersTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var library: Library
    private lateinit var jobs: FileJobs
    private val ai = FakeUpscaler()
    private val two = ModelCatalog.byId(ModelCatalog.DEFAULT_UPSCALE)!!
    private val chain = UpscaleChain(listOf(two))

    /** The bytes free where a file goes. */
    private var free: (File) -> Long = { Long.MAX_VALUE / 2 }

    /** A run's end of the work, and what it told: items, plans, progress. */
    private class Running : FileWork.Progress {
        @Volatile
        override var alive = true
        val pauses: MutableList<FileWork.Pause?> = Collections.synchronizedList(ArrayList())
        val items = ArrayList<Triple<String, Int, Int>>()
        val plans = ArrayList<List<Double>>()
        val parts = ArrayList<Double>()

        override fun report(done: Long, total: Long) {
            parts += done.toDouble() / total
        }

        override fun stoppable(can: Boolean) = Unit
        override fun item(name: String, index: Int, count: Int) {
            items += Triple(name, index, count)
        }

        override fun plan(seconds: List<Double>) {
            plans += seconds
        }

        override fun paused(why: FileWork.Pause?) {
            pauses += why
        }
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit().clear().commit()
        ConvertRates.reset(context)
        library = Library(context)
        val jxl = FakeJxl()
        jobs = FileJobs(context, library, Prefs(context), { ai }, { jxl }, { FreeSpace(null) { free(it) } }) { PageWork(jxl, FakeImages()) }
    }

    @After
    fun tearDown() = ConvertRates.reset(context)

    private fun folder(name: String, pages: Int): File = File(tmp.root, name).apply {
        mkdirs()
        for (i in 1..pages) File(this, "$i.png").writeBytes(FakeUpscaler.png(i))
    }

    private fun zip(name: String, pages: Int, w: Int = 12, h: Int = 18): File = File(tmp.root, name).also { file ->
        ZipOutputStream(file.outputStream()).use { zip ->
            for (i in 1..pages) {
                zip.putNextEntry(ZipEntry("$i.png"))
                zip.write(FakeUpscaler.png(i, w, h))
                zip.closeEntry()
            }
        }
    }

    private fun plan(dir: File, inPlace: Boolean) = FileJobs.PackPlan(dir.absolutePath, FlatNames.packed(dir.name), keepFolder = !inPlace)

    private fun upscale(books: List<File> = emptyList(), folders: List<File> = emptyList(), inPlace: Boolean = false, p: Running = Running(), effort: Int = LossyJxl.EFFORT): FileWork.Outcome {
        val paths = books.map { it.absolutePath }
        val chains = (books + folders).associate { it.absolutePath to chain }
        return jobs.upscale(paths, FileJobs.Upscale(chains, effort = effort), inPlace, false, jobs.look(paths), p, folders = folders.map { plan(it, inPlace) })
    }

    private fun names(book: File) = ZipFile(book).use { z -> z.entries().toList().map { it.name } }

    private fun contents(dir: File) = dir.listFiles()!!.associate { it.name to it.readBytes().toList() }

    private fun noneLeftBehind() {
        assertTrue(tmp.root.list()!!.none { it.endsWith(".part") })
        assertFalse(Compactor.scratchIn(context).exists())
    }

    // ------------------------------------------------------------------ folders

    @Test
    fun aFolderBecomesAnUpscaledBookBesideItAndStaysWithAllItHad() {
        // A dot in its name is no extension.
        val dir = folder("Vol. 1", 3)
        File(dir, ".hidden").writeBytes(byteArrayOf(1))
        val before = contents(dir)
        val images = (1..3).map { ref(File(dir, "$it.png")) }
        library.toggleFavoriteFolder(dir.absolutePath)
        library.setFolderLayout(dir.absolutePath, FolderLayout.Direction(ReaderLayout.DIR_RTL))
        library.setFolderAiPicks(dir.absolutePath, AiPicks(mapOf(AiStep.UPSCALE to two.id)))
        library.setReadMany(images, true)
        val run = Running()
        val outcome = upscale(folders = listOf(dir), p = run) as FileWork.Outcome.Done
        val out = File(tmp.root, "Vol. 1 (upscaled).cbz")
        assertEquals(out.absolutePath, outcome.path)
        assertEquals(1, outcome.count)
        assertTrue(outcome.gone.isEmpty())
        assertEquals("the unusual file left out, unasked", listOf("1.jxl", "2.jxl", "3.jxl"), names(out))
        assertEquals("untouched", before, contents(dir))
        assertTrue(ZipFile(out).use { it.comment }.startsWith("[i: Emanata:pack:v1, Emanata:upscale:v1 | "))
        val book = bookId(out)
        assertTrue(library.isFavorite(book))
        assertTrue(library.isRead(book))
        assertEquals(FolderLayout.Direction(ReaderLayout.DIR_RTL), library.bookLayout(book))
        assertEquals("its pages have been through it", AiPicks.NONE, library.aiPicks(book))
        assertTrue(library.isFavoriteFolder(dir.absolutePath))
        assertEquals(two.id, library.folderAiPicks(dir.absolutePath)!!.id(AiStep.UPSCALE))
        assertTrue(images.all { library.isRead(it.id) })
        assertEquals("one page at a time through one set of models", 1, ai.closed)
        assertTrue(UpscaledPages.dirIn(context).listFiles().orEmpty().isEmpty())
        noneLeftBehind()
        // Again: under the next free name.
        assertEquals("Vol. 1 (upscaled 2).cbz", File((upscale(folders = listOf(dir)) as FileWork.Outcome.Done).path!!).name)
    }

    @Test
    fun inPlaceTheFolderGoesOnceItsBookIsWhole() {
        val dir = folder("Loose", 2)
        File(tmp.root, "Loose.cbz").writeText("mine")
        val outcome = upscale(folders = listOf(dir), inPlace = true) as FileWork.Outcome.Done
        assertEquals("a taken name keeps both", "mine", File(tmp.root, "Loose.cbz").readText())
        val out = File(outcome.path!!)
        assertTrue(out.name, out.name.startsWith("Loose") && out != File(tmp.root, "Loose.cbz"))
        assertEquals(listOf("1.jxl", "2.jxl"), names(out))
        assertEquals(listOf(dir.absolutePath), outcome.gone)
        assertFalse(dir.exists())
        val plain = folder("Plain", 1)
        assertEquals("Plain.cbz", File((upscale(folders = listOf(plain), inPlace = true) as FileWork.Outcome.Done).path!!).name)
    }

    @Test
    fun aNameTakenMeanwhileKeepsBothAndTheRunIsToldTheRightOne() {
        val dir = folder("Taken", 2)
        val path = dir.absolutePath
        val journal = jobs.upscales.journal
        val kept = journal.begin()
        val item = UpscaleJournal.Item(path, null, chain.ids, chain.overId, UpscaleJournal.Folder("Taken.cbz", emptyList(), unusualToo = false, keep = false))
        kept.keep(UpscaleJournal.Run(listOf(item), 90, 7, inPlace = true, skipHidden = false))
        ai.answer = { null.also { File(tmp.root, "Taken.cbz").writeText("mine") } }
        val told = ArrayList<String>()
        val data = context.getSharedPreferences("library", Context.MODE_PRIVATE)
        val runs = File(context.filesDir, "upscale-runs")
        // Read as what is kept for the folder follows, before the run forgets it.
        val look = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> runs.listFiles()!!.filter { it.name.endsWith(".json") }.forEach { told += it.readText() } }
        data.registerOnSharedPreferenceChangeListener(look)
        val outcome = try {
            jobs.upscale(emptyList(), FileJobs.Upscale(mapOf(path to chain)), true, false, jobs.look(emptyList()), Running(), folders = listOf(plan(dir, true)), kept = kept) as FileWork.Outcome.Done
        } finally {
            data.unregisterOnSharedPreferenceChangeListener(look)
            kept.end()
        }
        assertEquals("mine", File(tmp.root, "Taken.cbz").readText())
        val out = File(outcome.path!!)
        assertTrue(out.isFile && out.name != "Taken.cbz")
        val placed = JSONObject(told.first { "\"placed\"" in it }).getJSONArray("items").getJSONObject(0).getJSONObject("placed")
        assertEquals(out.absolutePath, placed.getString("target"))
        assertFalse(dir.exists())
    }

    @Test
    fun aFolderChangedMeanwhileStaysAndTakesNoBookInItsPlace() {
        for (change in listOf<(File) -> Unit>({ File(it, "3.png").writeBytes(FakeUpscaler.png(3)) }, { File(it, "1.png").writeBytes(FakeUpscaler.png(9)) })) {
            val dir = folder("Changing", 2)
            File(dir, "3.png").delete()
            UpscaledPages.clear(UpscaledPages.dirIn(context))
            val at = ai.asked
            ai.answer = { if (it == at + 1) null.also { change(dir) } else null }
            val failed = upscale(folders = listOf(dir), inPlace = true) as FileWork.Outcome.Failed
            assertEquals(FileProblem.Kind.ALTERED, (failed.error as FileProblem).kind)
            assertTrue(dir.listFiles()!!.size >= 2)
            assertFalse(File(tmp.root, "Changing.cbz").exists())
            noneLeftBehind()
        }
    }

    @Test
    fun aFolderStoppedGoesOnAtItsFirstUnfinishedImage() {
        val dir = folder("Long", 5)
        val before = contents(dir)
        val run = Running()
        ai.answer = { if (it == 2) null.also { run.alive = false } else null }
        assertTrue(upscale(folders = listOf(dir), inPlace = true, p = run) is FileWork.Outcome.Canceled)
        assertEquals(before, contents(dir))
        assertEquals(2, ai.made)
        ai.answer = { null }
        assertTrue(upscale(folders = listOf(dir), inPlace = true) is FileWork.Outcome.Done)
        assertEquals("only the three left", 5, ai.made)
        assertFalse(dir.exists())
    }

    @Test
    fun aFolderElsewhereStaysWhenTheFinishedPagesFillTheDevice() {
        val dir = folder("Card", 5)
        val before = contents(dir)
        // The folder's own volume has room all along.
        free = { if (it.startsWith(context.noBackupFilesDir) && ai.made > 2) 0 else Long.MAX_VALUE / 2 }
        val failed = upscale(folders = listOf(dir), inPlace = true) as FileWork.Outcome.Failed
        assertEquals(ChangeRefused.Why.DEVICE_FULL, (failed.error as ChangeRefused).why)
        assertEquals("no image after it", 3, ai.asked)
        assertEquals(before, contents(dir))
        assertEquals("no book of it", listOf("Card"), tmp.root.list()!!.toList())
        noneLeftBehind()
    }

    @Test
    fun aFolderNoneOfWhoseImagesIsEnlargedIsLeftAlone() {
        val dir = folder("Large", 2)
        ai.answer = { Upscaled.Kept(Fallback.TOO_LARGE) }
        val none = upscale(folders = listOf(dir), inPlace = true) as FileWork.Outcome.Done
        assertEquals(0, none.count)
        assertEquals(1, none.summary!!.unchanged)
        assertEquals(mapOf("Large" to listOf("1.png", "2.png")), none.summary.failed)
        assertEquals(2, dir.listFiles()!!.size)
        assertEquals(listOf("Large"), tmp.root.list()!!.toList())
        // A model that fails ends its turn, saying so.
        ai.answer = { Upscaled.Failed(Fallback.FAILED) }
        val failed = upscale(folders = listOf(dir), inPlace = true) as FileWork.Outcome.Failed
        assertEquals(UpscaleStopped.Why.MODEL_FAILED, (failed.error as UpscaleStopped).why)
        assertEquals(2, dir.listFiles()!!.size)
    }

    /** Pack takes it, Upscale never. */
    @Test
    fun aFolderOnAShareIsLeftAlone() {
        val share = tmp.newFolder("share")
        val dir = folder("share/Loose", 2)
        val had = contents(dir)
        Remotes.serve(listOf(FakeRemoteFs.share())) { FakeRemoteFs(share) }
        try {
            for (inPlace in listOf(false, true)) {
                val here = folder("Here $inPlace", 1)
                val p = Running()
                val outcome = upscale(folders = listOf(Remotes.file("/net/s1/Loose"), here), inPlace = inPlace, p = p) as FileWork.Outcome.Failed
                assertEquals(ChangeRefused.Why.READ_ONLY, (outcome.error as ChangeRefused).why)
                assertEquals("the one here is made all the same", 1, outcome.done)
                assertEquals(0.0, p.plans.single()[0], 0.0)
                assertEquals(had, contents(dir))
                assertEquals(listOf("Loose"), share.list()!!.toList())
            }
            assertEquals(2, ai.made)
        } finally {
            Remotes.serve(emptyList()) { throw AssertionError("no shares") }
        }
    }

    @Test
    fun inPlaceAFolderWithAnImageThatFailsStaysBesideItsBook() {
        val dir = folder("Short", 3)
        val before = contents(dir)
        val image = ref(File(dir, "1.png"))
        library.setFavorite(image, true)
        ai.becomes = { if (it.contentEquals(FakeUpscaler.png(2))) Upscaled.Failed(Fallback.FAILED) else null }
        val outcome = upscale(folders = listOf(dir), inPlace = true) as FileWork.Outcome.Done
        val out = File(tmp.root, "Short.cbz")
        assertEquals(listOf("1.jxl", "2.png", "3.jxl"), names(out))
        assertEquals(mapOf(out.name to listOf("2.png")), outcome.summary!!.broken)
        assertEquals(before, contents(dir))
        assertTrue(outcome.gone.isEmpty())
        assertTrue("its images keep what they had", library.isFavorite(image.id) && library.isFavorite(bookId(out)))
    }

    @Test
    fun aFolderReadMeanwhileIsWaitedFor() {
        val dir = folder("Read", 2)
        val image = File(dir, "1.png").absolutePath
        OpenBooks.opened(image)
        val run = Running()
        var outcome: FileWork.Outcome? = null
        val working = thread { outcome = upscale(folders = listOf(dir), inPlace = true, p = run) }
        try {
            awaitUntil("the wait for the reader") { FileWork.Pause.BOOK_OPEN in run.pauses }
            assertEquals(2, ai.made)
            assertTrue(File(image).exists())
        } finally {
            OpenBooks.closed(image)
        }
        working.join(20_000)
        assertTrue("$outcome", outcome is FileWork.Outcome.Done)
        assertFalse(dir.exists())
        assertNull(run.pauses.last())
    }

    @Test
    fun booksAndFoldersAreOneOperation() {
        val books = listOf(zip("A.cbz", 1), zip("B.cbz", 2))
        val dir = folder("C", 1)
        val run = Running()
        val outcome = upscale(books, listOf(dir), p = run) as FileWork.Outcome.Done
        assertEquals(3, outcome.count)
        assertEquals(listOf(Triple("A.cbz", 0, 3), Triple("B.cbz", 1, 3), Triple("C", 2, 3)), run.items)
        assertEquals(3, run.plans.single().size)
        assertTrue(File(tmp.root, "C (upscaled).cbz").exists() && File(tmp.root, "B (upscaled).cbz").exists())
        assertEquals("one set of models for all", 1, ai.closed)

        // One that fails and one done before count, and the rest go on.
        File(tmp.root, "A.cbz").writeBytes(ByteArray(90) { 7 })
        val failed = upscale(listOf(File(tmp.root, "A.cbz"), File(tmp.root, "B (upscaled).cbz")), listOf(dir)) as FileWork.Outcome.Failed
        assertEquals(2, failed.done)
        assertEquals(3, failed.count)
        assertEquals(1, failed.summary!!.already)

        // Canceled among the folders: of all of them.
        UpscaledPages.clear(UpscaledPages.dirIn(context))
        val stop = Running()
        val at = ai.asked
        ai.answer = { if (it == at + 2) null.also { stop.alive = false } else null }
        val canceled = upscale(listOf(books[1]), listOf(dir), p = stop) as FileWork.Outcome.Canceled
        assertEquals(1, canceled.done)
        assertEquals(2, canceled.count)
        // And among the books.
        ai.answer = { null }
        val early = upscale(books, listOf(dir), p = Running().apply { alive = false }) as FileWork.Outcome.Canceled
        assertEquals(0, early.done)
        assertEquals(3, early.count)
    }

    // ------------------------------------------------------------------ times

    @Test
    fun aRunForetellsEachBookByItsModelsAndPixelsAndLearnsWhatItTook() {
        val one = zip("One.cbz", 1, 1000, 1500)
        val four = zip("Four.cbz", 4, 1000, 1500)
        val run = Running()
        ai.takes = 90_000
        assertTrue(upscale(listOf(one, four), p = run) is FileWork.Outcome.Done)
        val told = run.plans.single()
        val model = two.pageMs / 1000.0
        assertTrue("a page's models and encoder: $told", told[0] > model && told[0] < model + 20)
        assertEquals("four times that", 4 * told[0], told[1], 1.0)

        // Five pages of 90 s each made here: the next is told by them.
        val next = Running()
        assertTrue(upscale(listOf(zip("Next.cbz", 1, 1000, 1501)), p = next) is FileWork.Outcome.Done)
        assertTrue("${next.plans} after $told", next.plans.single()[0] > (3 * told[0] + 5 * 85) / 8)
        // Kept for the next start.
        assertTrue(File(context.noBackupFilesDir, "convert_rates.txt").readText().contains("pixels/upscale:"))
        assertFalse("a book's whole time, waits and all, teaches nothing", File(context.noBackupFilesDir, "convert_rates.txt").readText().contains("book/upscale"))
    }

    @Test
    fun pagesFinishedBeforeAreForetoldAsNearlyFreeAndPassQuickly() {
        val book = zip("Half.cbz", 4, 1000, 1500)
        val run = Running()
        ai.answer = { if (it == 2) null.also { run.alive = false } else null }
        assertTrue(upscale(listOf(book), p = run) is FileWork.Outcome.Canceled)
        ai.answer = { null }
        // The stand-in's pages take no time: not learned from here.
        ConvertRates.reset(context)
        val again = Running()
        assertTrue(upscale(listOf(book), p = again) is FileWork.Outcome.Done)
        assertEquals("half the pages, half the time", run.plans.single()[0] / 2, again.plans.single()[0], 1.0)
        // The two found: hardly any of the progress; the two made: all but the packing.
        assertTrue("${again.parts}", again.parts[1] < 0.02)
        assertEquals(0.49, again.parts[2], 0.01)
        assertEquals(0.98, again.parts[3], 0.001)
        noneLeftBehind()
    }

    /** Runs [block] while folder [dir] takes no new files. */
    private fun closed(dir: File, block: () -> Unit) {
        val view = Files.getFileAttributeView(dir.toPath(), AclFileAttributeView::class.java)
        if (view == null) {
            dir.setWritable(false)
            try {
                block()
            } finally {
                dir.setWritable(true)
            }
            return
        }
        // Windows: a folder's read-only mark keeps nothing out.
        val before = view.acl
        val me = dir.toPath().fileSystem.userPrincipalLookupService.lookupPrincipalByName(System.getProperty("user.name"))
        view.acl = listOf(AclEntry.newBuilder().setType(AclEntryType.DENY).setPrincipal(me).setPermissions(AclEntryPermission.ADD_FILE).build()) + before
        try {
            block()
        } finally {
            view.acl = before
        }
    }

    @Test
    fun aBookWhoseNewFileCannotBeMadeIsRefusedBeforeAnyPage() {
        val book = zip("Book.cbz", 1)
        closed(tmp.root) { assertTrue(upscale(listOf(book)) is FileWork.Outcome.Failed) }
        assertEquals(0, ai.asked)
        noneLeftBehind()
    }

    @Test
    fun aBookOfALongNameIsUpscaledBesideItsNameCutShort() {
        val name = "L".repeat(250)
        val made = File((upscale(listOf(zip("$name.cbz", 1))) as FileWork.Outcome.Done).path!!).name
        assertEquals(255, made.length)
        assertTrue(made.endsWith("L (upscaled).cbz"))
        noneLeftBehind()
    }

    @Test
    fun aFolderOfTheLongestNameIsUpscaledBesideAndInPlaceItsNameCutShort() {
        val dir = folder("L".repeat(255), 1)
        val beside = File((upscale(folders = listOf(dir)) as FileWork.Outcome.Done).path!!)
        assertEquals("L".repeat(240) + " (upscaled).cbz", beside.name)
        assertTrue(dir.isDirectory)
        val made = File((upscale(folders = listOf(dir), inPlace = true) as FileWork.Outcome.Done).path!!)
        assertEquals("L".repeat(251) + ".cbz", made.name)
        assertEquals(listOf("1.jxl"), names(made))
        assertFalse(dir.exists())
        noneLeftBehind()
    }

    @Test
    fun aMarkedBookIsTakenToBeDoneAlready() {
        val done = zip("Done.cbz", 3)
        assertTrue(OutputMarks.write(done, ByteArray(0), listOf(OutputMarks.Operation.UPSCALE), BookIds.xxh3))
        val run = Running()
        upscale(listOf(done, zip("New.cbz", 1, 1000, 1500)), p = run)
        val (first, second) = run.plans.single()
        assertTrue("$first $second", first < 1 && second > 1)
        assertEquals(1, ai.made)
    }
}
