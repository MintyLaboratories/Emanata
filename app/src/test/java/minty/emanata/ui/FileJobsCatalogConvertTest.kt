package minty.emanata.ui

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import minty.emanata.catalog.CatalogBook
import minty.emanata.catalog.CatalogFolder
import minty.emanata.catalog.CatalogShare
import minty.emanata.catalog.FakeCatalog
import minty.emanata.catalog.Follows
import minty.emanata.compact.PageWork
import minty.emanata.data.BookIds
import minty.emanata.data.Library
import minty.emanata.data.OutputLocation
import minty.emanata.data.Prefs
import minty.emanata.files.FileProblem
import minty.emanata.files.FileWork
import minty.emanata.net.FakeWeb
import minty.emanata.net.Remotes
import minty.emanata.reader.Fixtures
import minty.emanata.reader.Fixtures.entry
import minty.emanata.testing.FakeImages
import minty.emanata.testing.FakeJxl
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.zip.ZipFile
import kotlin.random.Random

/** Books of online catalogs converted to files on the device, whatever their server tells of their size beforehand. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class FileJobsCatalogConvertTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var jobs: FileJobs
    private lateinit var share: CatalogShare
    private lateinit var output: File
    private val web = FakeWeb()
    private val names = listOf("a.cbt", "b.cbt", "c.cbt")

    private class Heard(private val onReport: () -> Unit = {}) : FileWork.Progress {
        val reports = ArrayList<Pair<Long, Long>>()
        override val alive get() = true

        override fun report(done: Long, total: Long) {
            reports += done to total
            onReport()
        }

        override fun stoppable(can: Boolean) = Unit
        override fun item(name: String, index: Int, count: Int) = Unit
    }

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        context.getSharedPreferences("library", 0).edit().clear().commit()
        output = tmp.newFolder("Out")
        val prefs = Prefs(context).also { it.outputLocation = output.path }
        jobs = FileJobs(context, Library(context), prefs) { PageWork(FakeJxl(), FakeImages()) }
        share = CatalogShare(FakeCatalog(web), tmp.newFolder("store"))
        share.store.put(CatalogFolder("f", "Folder", names.map { CatalogBook(it, it, "urn:$it", web.https("books.example", "/$it").toString(), about = 5) }, Follows.BY_NAME))
    }

    @After
    fun tearDown() {
        share.close()
        web.close()
    }

    private fun image(i: Int) = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), i.toByte()) + Random(i).nextBytes(100_000)

    private fun tar(seed: Int, pages: Int = 2) = Fixtures.tarBytes(*Array(pages) { entry("$it.jpg", image(seed + it)) })

    private fun paths() = names.map { CatalogShare.path("f", it) }

    private fun repack(paths: List<String> = paths(), p: FileWork.Progress = Heard()) = jobs.rebuild(paths, FileJobs.Rebuild.REPACK, false, false, jobs.look(paths), p)

    /** Every book of [seeds] is on the device, its pages as its server has them. */
    private fun assertRepacked(outcome: FileWork.Outcome, seeds: List<Int>) {
        assertEquals("$outcome", seeds.size, (outcome as FileWork.Outcome.Done).count)
        val made = File(output, OutputLocation.FOLDER).listFiles()!!.sortedBy { it.name }
        assertEquals(seeds.size, made.size)
        for ((file, seed) in made.zip(seeds)) ZipFile(file).use { z -> assertArrayEquals(image(seed + 1), z.getInputStream(z.getEntry("1.jpg")).readBytes()) }
    }

    @Test
    fun aServerWithoutRangeGivesEveryBookOnce() {
        for ((i, name) in names.withIndex()) web.file("books.example", "/$name", tar(10 * i), ranges = false)
        // As the job finds each book's ID: the first one finds out about the server.
        for (path in paths()) BookIds.find(Remotes.file(path))
        web.asked.clear()
        assertRepacked(repack(), listOf(0, 10, 20))
        assertEquals(names.map { "/$it" }, web.paths("books.example"))
    }

    @Test
    fun aServerThatTellsNoLengthIsReadToTheEnd() {
        for ((i, name) in names.withIndex()) web.on("books.example", "/$name") { MockResponse().setChunkedBody(Buffer().write(tar(10 * i)), 5000) }
        val heard = Heard()
        assertRepacked(repack(p = heard), listOf(0, 10, 20))
        assertTrue(heard.reports.all { (done, total) -> done <= total })
    }

    @Test
    fun booksReplacedSinceTheyWereListedAreConvertedAtOnce() {
        share.store.put(share.store.get("f")!!.let { f -> f.copy(books = f.books.map { it.copy(size = 1_000) }) })
        web.file("books.example", "/a.cbt", tar(0))
        web.file("books.example", "/b.cbt", tar(10), ranges = false)
        web.on("books.example", "/c.cbt") { MockResponse().setChunkedBody(Buffer().write(tar(20)), 5000) }
        assertRepacked(repack(), listOf(0, 10, 20))
    }

    @Test
    fun aBookWhoseSizeIsLearnedWhileItWaitsIsTheSameBook() {
        web.file("books.example", "/a.cbt", tar(0))
        val path = paths().take(1)
        val chosen = jobs.look(path).also { it.get() }
        Remotes.open(path[0]).close()
        assertRepacked(jobs.rebuild(path, FileJobs.Rebuild.REPACK, false, false, chosen, Heard()), listOf(0))
    }

    @Test
    fun aBookReplacedWhileItIsFetchedIsRefused() {
        web.file("books.example", "/a.cbt", tar(0), ranges = false)
        val path = paths().take(1)
        var changed = false
        val outcome = repack(path, Heard {
            if (!changed) share.store.put(share.store.get("f")!!.let { f -> f.copy(books = f.books.map { it.copy(modified = 99) }) })
            if (!changed) Remotes.forgetStat(path[0])
            changed = true
        })
        assertEquals(FileProblem.Kind.CHANGED, ((outcome as FileWork.Outcome.Failed).error as FileProblem).kind)
    }
}
