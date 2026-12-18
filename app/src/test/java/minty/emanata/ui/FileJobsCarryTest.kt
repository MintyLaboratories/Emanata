package minty.emanata.ui

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import minty.emanata.compact.PageWork
import minty.emanata.compact.Pixels
import minty.emanata.data.BookIds
import minty.emanata.data.BookRef
import minty.emanata.data.Library
import minty.emanata.data.Prefs
import minty.emanata.data.ReadingDirection
import minty.emanata.data.SpreadOverrides
import minty.emanata.files.FileWork
import minty.emanata.meta.BookMetadata
import minty.emanata.meta.EmanataData
import minty.emanata.meta.EmbeddedSeed
import minty.emanata.meta.PagesHash
import minty.emanata.reader.ArchiveEntry
import minty.emanata.reader.ComicInfo
import minty.emanata.testing.FakeImages
import minty.emanata.testing.FakeJxl
import minty.emanata.testing.bookId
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
import java.io.File
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Compact, Make compatible and Pack compacted with "Embed metadata" unchecked: an Emanata element
 * the book holds follows its pages to their new names and hash (#369 B); a book without one gets none.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class FileJobsCarryTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var library: Library
    private lateinit var jobs: FileJobs
    private val jxl = FakeJxl()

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
        jobs = FileJobs(context, library, Prefs(context)) { PageWork(jxl, FakeImages()) }
    }

    /** A JPEG as far as its first bytes tell, that the fake transcode shrinks. */
    private fun jpeg(n: Int) = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), n.toByte()) + ByteArray(3000) { (it % 40 + n).toByte() }

    /** A lossy JPEG XL that Make compatible re-encodes. */
    private fun lossy(n: Int) = jxl.lossy(Pixels(4, 3, 4, 8, ByteArray(4 * 3 * 4) { (it * 5 + n).toByte() }))

    private val rtl = BookMetadata.Direction(ReadingDirection.RTL, BookMetadata.From.BOOK, vetted = true)

    private fun crc(data: ByteArray) = CRC32().apply { update(data) }.value

    /** The element for pages [pages] (name and bytes): cover page 3, page 1 alone, page 3 paired with page 4; bound when [bound]. */
    private fun element(pages: List<Pair<String, ByteArray>>, bound: Boolean = true): EmanataData {
        val names = pages.map { it.first }
        val entries = pages.mapIndexed { i, (n, b) -> ArchiveEntry(n, b.size.toLong(), i, crc(b)) }
        return EmanataData(
            pages = if (bound) PagesHash.of(entries, BookIds.xxh3) else null, tool = "Emanata 0.9", written = "2026-01-02", direction = rtl,
            cover = names[2], alone = setOf(names[0]), pairs = listOf(names[2] to names[3]), sizes = pages.associate { (n, b) -> n to b.size.toLong() }
        )
    }

    private fun comicInfo(data: EmanataData?) =
        "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<ComicInfo>\n  <Series>Sample</Series>\n${data?.xml("  ", "  ", "\n")?.let { "  $it\n" }.orEmpty()}</ComicInfo>\n"

    private fun cbz(name: String, pages: List<Pair<String, ByteArray>>, info: String?): File {
        val file = File(tmp.root, name)
        ZipOutputStream(file.outputStream()).use { zip ->
            for ((path, data) in pages + listOfNotNull(info?.let { "ComicInfo.xml" to it.toByteArray() })) {
                // Stored, as a book of JPEGs nearly is: compacting makes it smaller.
                zip.putNextEntry(
                    ZipEntry(path).apply {
                        method = ZipEntry.STORED
                        size = data.size.toLong()
                        crc = crc(data)
                    }
                )
                zip.write(data)
                zip.closeEntry()
            }
        }
        return file
    }

    private fun jpegs() = (1..4).map { "$it.jpg" to jpeg(it) }

    private fun rebuild(book: File, compatible: Boolean = false) =
        (jobs.rebuild(listOf(book.absolutePath), compatible, inPlace = true, skipHidden = false, chosen = jobs.look(listOf(book.absolutePath)), p = Going) as FileWork.Outcome.Done)
            .also { assertEquals(1, it.count) }

    private fun packCompacted(dir: File) =
        jobs.pack(listOf(FileJobs.PackPlan(dir.absolutePath, "${dir.name}.cbz")), true, jobs.look(listOf(dir.absolutePath)), Going) as FileWork.Outcome.Done

    private fun infoText(book: File): String? = ZipFile(book).use { z -> z.getEntry("ComicInfo.xml")?.let { String(z.getInputStream(it).readBytes()) } }

    /** What the reader reads of [book]'s Emanata data on open ([EmbeddedSeed.of]); null without any. */
    private fun seedOf(book: File): EmbeddedSeed? = ZipFile(book).use { z ->
        val entries = z.entries().toList().filter { !it.isDirectory }.mapIndexed { i, e -> ArchiveEntry(e.name, e.size, i, e.crc) }
        val info = ComicInfo.parse(z.getInputStream(z.getEntry("ComicInfo.xml")).readBytes())
        EmbeddedSeed.of(info, PagesHash.pages(entries).map { it.path }, entries, BookIds.xxh3)
    }

    /** [book]'s data carried: bound to its pages, and the library of a first open gets cover page 3 and the spread choices. */
    private fun assertCarried(book: File, pages: List<String>) {
        val text = infoText(book)!!
        assertEquals(pages, PagesHash.pages(ZipFile(book).use { z -> z.entries().toList().mapIndexed { i, e -> ArchiveEntry(e.name, e.size, i, e.crc) } }).map { it.path })
        val data = ComicInfo.parse(text.toByteArray()).emanata!!
        assertEquals(pages[2], data.cover)
        assertEquals(setOf(pages[0]), data.alone)
        assertEquals(listOf(pages[2] to pages[3]), data.pairs)
        val seed = seedOf(book)!!
        assertTrue(seed.bound)
        assertEquals(rtl, seed.direction)
        // Opened for the first time (no data kept for it yet), as on another device.
        val ref = BookRef(bookId(book), book.absolutePath)
        seed.apply(library, ref, pages.size, null)
        assertEquals(2, library.coverPage(ref.id))
        assertEquals(SpreadOverrides(alone = setOf(0), paired = setOf(2)), library.spreadOverrides(ref.id))
        // The standard fields stay as they were: unchecked never writes `Manga`.
        assertTrue("<Series>Sample</Series>" in text)
        assertFalse("<Manga" in text)
        assertEquals(1, Regex("<em:Emanata ").findAll(text).count())
    }

    @Test
    fun compactRenamesThePagesAndTheEmbeddedChoicesFollowThem() {
        val pages = jpegs()
        val book = cbz("Book.cbz", pages, comicInfo(element(pages)))
        rebuild(book)
        assertCarried(book, listOf("1.jxl", "2.jxl", "3.jxl", "4.jxl"))
    }

    @Test
    fun makeCompatibleReencodesThePagesAndTheEmbeddedChoicesFollowThem() {
        val pages = (1..4).map { "$it.jxl" to lossy(it) }
        val book = cbz("Book.cbz", pages, comicInfo(element(pages)))
        val outcome = rebuild(book, compatible = true)
        assertEquals(listOf("1.webp", "2.webp", "3.webp", "4.webp"), outcome.summary!!.reencoded["Book.cbz"])
        assertCarried(book, listOf("1.webp", "2.webp", "3.webp", "4.webp"))
    }

    @Test
    fun packCompactedCarriesTheElementOfTheFoldersComicInfo() {
        val dir = File(tmp.root, "Loose").apply { mkdirs() }
        val pages = jpegs()
        for ((n, b) in pages) File(dir, n).writeBytes(b)
        // A folder's files list no CRC-32: the element holds no hash and its pages match by name and size.
        File(dir, "ComicInfo.xml").writeText(comicInfo(element(pages, bound = false)))
        packCompacted(dir)
        assertCarried(File(tmp.root, "Loose.cbz"), listOf("1.jxl", "2.jxl", "3.jxl", "4.jxl"))
    }

    @Test
    fun aBookWithoutTheElementStaysWithoutIt() {
        val compacted = cbz("A.cbz", jpegs(), comicInfo(null))
        rebuild(compacted)
        assertFalse("Emanata" in infoText(compacted)!!)

        val compatible = cbz("B.cbz", (1..4).map { "$it.jxl" to lossy(it) }, comicInfo(null))
        rebuild(compatible, compatible = true)
        assertFalse("Emanata" in infoText(compatible)!!)

        val dir = File(tmp.root, "Loose").apply { mkdirs() }
        for ((n, b) in jpegs()) File(dir, n).writeBytes(b)
        File(dir, "ComicInfo.xml").writeText(comicInfo(null))
        packCompacted(dir)
        assertFalse("Emanata" in infoText(File(tmp.root, "Loose.cbz"))!!)

        // No ComicInfo.xml at all: none is made.
        val bare = cbz("C.cbz", jpegs(), null)
        rebuild(bare)
        assertNull(infoText(bare))
    }
}
