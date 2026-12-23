package minty.emanata.ui

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import androidx.test.core.app.ApplicationProvider
import minty.emanata.ai.Fallback
import minty.emanata.ai.ModelCatalog
import minty.emanata.ai.UpscaleChain
import minty.emanata.ai.Upscaled
import minty.emanata.compact.NewPages
import minty.emanata.compact.PageWork
import minty.emanata.compact.UpscaledPages
import minty.emanata.data.BookFacts
import minty.emanata.data.BookFactsCache
import minty.emanata.data.BookId
import minty.emanata.data.BookIds
import minty.emanata.data.Library
import minty.emanata.data.Prefs
import minty.emanata.data.ReadingDirection
import minty.emanata.files.FileWork
import minty.emanata.meta.EmanataData
import minty.emanata.meta.EmbeddedSeed
import minty.emanata.reader.ArchiveReader
import minty.emanata.reader.ComicInfo
import minty.emanata.reader.Decoders
import minty.emanata.reader.DirectionDetection
import minty.emanata.reader.HiddenPages
import minty.emanata.reader.PageSeams
import minty.emanata.reader.PageSizes
import minty.emanata.reader.SpreadSeams
import minty.emanata.reader.SpreadSeams.Seam
import minty.emanata.reader.SpreadSeams.Verdict
import minty.emanata.reader.StoredPages
import minty.emanata.reader.SyntheticArt
import minty.emanata.testing.FakeImages
import minty.emanata.testing.FakeJxl
import minty.emanata.testing.FakeUpscaler
import minty.emanata.testing.bookId
import minty.emanata.testing.ref
import org.junit.Assert.assertArrayEquals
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
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.BitSet
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** What an upscaled book is known to hold before it is opened: its pages' sizes, their seams and joined pages, its direction. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FileJobsUpscaleSeamsTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var library: Library
    private lateinit var jobs: FileJobs
    private val ai = FakeUpscaler()
    private val chain = UpscaleChain(listOf(ModelCatalog.byId(ModelCatalog.DEFAULT_UPSCALE)!!))

    private class Running(@Volatile override var alive: Boolean = true) : FileWork.Progress {
        override fun report(done: Long, total: Long) = Unit
        override fun stoppable(can: Boolean) = Unit
        override fun item(name: String, index: Int, count: Int) = Unit
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit().clear().commit()
        context.cacheDir.listFiles()?.forEach { it.deleteRecursively() }
        BookFactsCache.reset()
        library = Library(context)
        val jxl = FakeJxl()
        jobs = FileJobs(context, library, Prefs(context), { ai }, { jxl }) { PageWork(jxl, FakeImages()) }
    }

    private val w = 600
    private val h = 900

    private fun png(pixels: IntArray, w: Int): ByteArray =
        ByteArrayOutputStream().also { Bitmap.createBitmap(pixels, w, pixels.size / w, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()

    /** The [half] (0 left, 1 right) of picture [seed], one page. */
    private fun half(seed: Long, half: Int): ByteArray {
        val art = SyntheticArt.art(w, h, seed)
        return png(SyntheticArt.columns(art, w, half * w / 2, (half + 1) * w / 2), w / 2)
    }

    private fun wide(seed: Long) = png(SyntheticArt.art(w, h / 2, seed), w)

    /** A picture whose halves are found to run on. */
    private val spread = (2L..60L).first { seam(listOf(half(it, 0), half(it, 1)), 0).first == Seam.MATCH }

    /** A cover, the two halves of one picture, and two pages of others. */
    private val pages = listOf(half(101, 0), half(spread, 0), half(spread, 1), half(103, 1), half(104, 0))

    private fun zip(name: String, pages: List<ByteArray>, info: String? = null): File = File(tmp.root, name).also { file ->
        ZipOutputStream(file.outputStream()).use { zip ->
            pages.forEachIndexed { i, page ->
                zip.putNextEntry(ZipEntry("${i + 1}.png"))
                zip.write(page)
                zip.closeEntry()
            }
            info?.let {
                zip.putNextEntry(ZipEntry("ComicInfo.xml"))
                zip.write(it.toByteArray())
                zip.closeEntry()
            }
        }
    }

    private fun upscale(book: File, embed: Boolean = false, skipHidden: Boolean = false, p: Running = Running()): FileWork.Outcome {
        val paths = listOf(book.absolutePath)
        return jobs.upscale(paths, FileJobs.Upscale(mapOf(paths[0] to chain)), false, skipHidden, jobs.look(paths), p, FileJobs.Embed().takeIf { embed })
    }

    private fun made(book: File, embed: Boolean = false, skipHidden: Boolean = false) = File((upscale(book, embed, skipHidden) as FileWork.Outcome.Done).path!!)

    private fun names(book: File) = ZipFile(book).use { z -> z.entries().toList().map { it.name }.filter { it != "ComicInfo.xml" } }

    private fun info(book: File) = ZipFile(book).use { z -> ComicInfo.parse(z.getInputStream(z.getEntry("ComicInfo.xml")).readBytes()) }

    private fun key(id: BookId) = "id:${id.hex}"

    private val sizes get() = PageSizes(PageSizes.dirIn(context.cacheDir))
    private val seams get() = PageSeams(PageSeams.dirIn(context.cacheDir))

    /** The seams kept for [book], both ways. */
    private fun kept(book: File): Pair<List<Verdict?>, List<Verdict?>>? =
        seams.read(key(bookId(book)), names(book))?.let { it.of(rightToLeft = false) to it.of(rightToLeft = true) }

    /** What a reader of [pages] finds after page [i], both ways, as kept. */
    private fun seam(pages: List<ByteArray>, i: Int, next: Int = i + 1): Pair<Seam, Seam> {
        val a = Decoders.sides(pages[i])!!
        val b = Decoders.sides(pages[next])!!
        return SpreadSeams.verdict(a, b, rtl = false).seam to SpreadSeams.verdict(a, b, rtl = true).seam
    }

    private fun both(found: Pair<List<Verdict?>, List<Verdict?>>) = found.first.zip(found.second) { l, r -> l?.seam to r?.seam }

    @Test
    fun aSpreadCutInTwoIsKnownInTheNewBookAsItsReaderWouldFindIt() {
        val book = zip("Book.cbz", pages, "<ComicInfo><Title>T</Title></ComicInfo>")
        val out = made(book, embed = true)
        val expected = (0..3).map { seam(pages, it) }
        assertEquals("the halves run on", Seam.MATCH, expected[1].first)
        assertTrue("the others do not", listOf(0, 2, 3).all { expected[it].first != Seam.MATCH })
        assertEquals(expected, both(kept(out)!!))
        assertTrue("no size left to read", sizes.read(key(bookId(out)), names(out))!!.all { it!!.toList() == listOf(w, 2 * h) })
        // In the file too, for a device that never saw it.
        val info = info(out)
        assertTrue(info.pages.all { it.width == w && it.height == 2 * h })
        val written = info.emanata!!.seams
        assertEquals((1..4).map { "$it.jxl" to "${it + 1}.jxl" }, written.map { it.a to it.b })
        assertEquals(expected, written.map { it.ltr.seam to it.rtl.seam })
        val entries = ArchiveReader.open(out, "UTF-8")!!.use { it.entries }
        val seed = EmbeddedSeed.of(info, names(out), entries, BookIds.xxh3)!!
        assertTrue(seed.bound)
        assertEquals(Seam.MATCH, seed.seams.getValue(1).first.seam)
        assertTrue("no side left behind", UpscaledPages.dirIn(context.cacheDir).listFiles().orEmpty().isEmpty())
    }

    @Test
    fun aPageKeptAsItIsHasItsSeamsAndAWidePageNone() {
        val all = listOf(half(101, 0), half(spread, 0), half(spread, 1), wide(105), half(104, 0), half(106, 1))
        ai.answer = { if (it == 1) Upscaled.Kept(Fallback.TOO_LARGE) else null }
        val out = made(zip("Mixed.cbz", all))
        assertEquals("2.png", names(out)[1])
        val found = both(kept(out)!!)
        assertEquals(listOf(seam(all, 0), seam(all, 1), null to null, null to null, seam(all, 4)), found)
        assertEquals(Seam.MATCH, found[1].first)
        assertArrayEquals(intArrayOf(w / 2, h), sizes.read(key(bookId(out)), names(out))!![1])
    }

    @Test
    fun aHiddenPageBetweenTheHalvesHidesNoSeam() {
        val all = listOf(half(101, 0), half(spread, 0), half(107, 0), half(spread, 1), half(103, 0))
        val book = zip("Hidden.cbz", all)
        library.setHiddenPages(ref(book), setOf(2), 5)
        val out = made(book)
        assertEquals(setOf(2), library.hiddenPages(bookId(out)))
        val shown = HiddenPages.wrap(NewPages(names(out), List(5) { null }, List(5) { null }), setOf(2))
        val found = StoredPages(sizes, seams, key(bookId(out)), shown).readSeams().of(rightToLeft = false)
        assertEquals(listOf(seam(all, 0).first, Seam.MATCH, seam(all, 3).first), found.map { it?.seam })
        // Left out, its neighbors meet in the new book.
        library.setHiddenPages(ref(book), setOf(2), 5)
        val without = made(book, embed = true, skipHidden = true)
        assertEquals(4, names(without).size)
        assertEquals(Seam.MATCH, kept(without)!!.first[1]!!.seam)
        assertEquals(Seam.MATCH, info(without).emanata!!.seams[1].ltr.seam)
    }

    @Test
    fun aRunGoingOnKnowsTheSeamsOfPagesFinishedBefore() {
        val book = zip("Stopped.cbz", pages)
        val run = Running()
        ai.answer = { if (it == 2) null.also { run.alive = false } else null }
        assertTrue(upscale(book, p = run) is FileWork.Outcome.Canceled)
        ai.answer = { null }
        val out = made(book)
        assertEquals(5, ai.made)
        assertEquals((0..3).map { seam(pages, it) }, both(kept(out)!!))
    }

    @Test
    fun theDirectionFoundAndThePagesSeenFollowUnlessThePagesChanged() {
        val book = zip("Facts.cbz", pages)
        val old = ref(book).id
        val facts = BookFacts(5, 2014, DirectionDetection.Detected(ReadingDirection.RTL, DirectionDetection.Source.PUBLISHER))
        BookFactsCache(context).put(old, facts)
        seams.writeSeen(key(old), names(book), BitSet().apply { set(3) })
        val out = made(book)
        assertEquals(facts, BookFactsCache(context).get(bookId(out)))
        assertEquals("the book keeps its own", facts, BookFactsCache(context).get(old))
        assertEquals(BitSet().apply { set(3) }, seams.readSeen(key(bookId(out)), names(out)))
        // The file tells its direction itself; a page less is another book.
        assertNull(BookFactsCache(context).get(bookId(made(book, embed = true))))
        library.setHiddenPages(ref(book), setOf(0), 5)
        val without = made(book, skipHidden = true)
        assertNull(BookFactsCache(context).get(bookId(without)))
        assertEquals(BitSet().apply { set(2) }, seams.readSeen(key(bookId(without)), names(without)))
    }

    @Test
    fun seamsAlreadyInTheBookStayWithoutEmbedding() {
        val match = Verdict(Seam.MATCH, 0.9)
        val element = EmanataData(seams = listOf(EmanataData.Seam("2.png", "3.png", match, match)), sizes = mapOf("2.png" to pages[1].size.toLong(), "3.png" to pages[2].size.toLong()))
        val out = made(zip("Element.cbz", pages, "<ComicInfo><Title>T</Title>${element.xml()}</ComicInfo>"))
        assertEquals(listOf("2.jxl" to "3.jxl"), info(out).emanata!!.seams.map { it.a to it.b })
    }

    @Test
    fun aFolderOfImagesBecomesABookWhoseSeamsAreKnown() {
        val dir = File(tmp.root, "Loose").apply { mkdirs() }
        pages.forEachIndexed { i, page -> File(dir, "${i + 1}.png").writeBytes(page) }
        val plan = FileJobs.PackPlan(dir.absolutePath, "Loose.cbz", keepFolder = true)
        val done = jobs.upscale(emptyList(), FileJobs.Upscale(mapOf(dir.absolutePath to chain)), false, false, jobs.look(emptyList()), Running(), folders = listOf(plan))
        val out = File((done as FileWork.Outcome.Done).path!!)
        assertEquals((0..3).map { seam(pages, it) }, both(kept(out)!!))
        assertFalse(sizes.read(key(bookId(out)), names(out))!!.any { it == null })
    }
}
