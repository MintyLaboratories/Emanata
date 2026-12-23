package minty.emanata.ui

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import minty.emanata.compact.PageWork
import minty.emanata.compact.Pixels
import minty.emanata.compact.Png
import minty.emanata.data.BookFactsCache
import minty.emanata.data.Library
import minty.emanata.data.Prefs
import minty.emanata.files.FileWork
import minty.emanata.reader.ComicInfo
import minty.emanata.reader.PageSeams
import minty.emanata.reader.PageSizes
import minty.emanata.reader.SpreadSeams
import minty.emanata.reader.SpreadSeams.Seam
import minty.emanata.reader.SyntheticArt
import minty.emanata.testing.FakeImages
import minty.emanata.testing.FakeJxl
import minty.emanata.testing.Iso
import minty.emanata.testing.bookId
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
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

/** The seams a compacted book, or one made compatible, opens with: those between pages whose pixels were decoded to make it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class FileJobsCompactSeamsTest {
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
        context.cacheDir.listFiles()?.forEach { it.deleteRecursively() }
        BookFactsCache.reset()
        library = Library(context)
        jobs = FileJobs(context, library, Prefs(context)) { PageWork(jxl, FakeImages()) }
    }

    private val w = 300
    private val h = 900

    /** The [half] (0 left, 1 right) of picture [seed], one page. */
    private fun half(seed: Long, half: Int): IntArray =
        SyntheticArt.columns(SyntheticArt.art(2 * w, h, seed), 2 * w, half * w, (half + 1) * w)

    private fun sides(page: IntArray) = SpreadSeams.sidesOf(w, h) { x, columns, out -> for (i in 0 until columns * h) out[i] = page[(i / columns) * w + x + i % columns] }!!

    private fun seam(a: IntArray, b: IntArray) =
        SpreadSeams.verdict(sides(a), sides(b), rtl = false).seam to SpreadSeams.verdict(sides(a), sides(b), rtl = true).seam

    /** [argb] with its samples [channels] to a pixel, alpha [alpha]. */
    private fun pixels(argb: IntArray, channels: Int, alpha: Int = 0xFF) = Pixels(
        w, h, channels, 8, ByteArray(argb.size * channels) { i -> if (i % channels == 3) alpha.toByte() else (argb[i / channels] shr (16 - 8 * (i % channels))).toByte() }
    )

    /** A picture whose halves are found to run on. */
    private val spread = (1L..60L).first { seam(half(it, 0), half(it, 1)).first == Seam.MATCH }

    /** A page, the two halves of one picture, and a page of another. */
    private val art = listOf(half(101, 1), half(spread, 0), half(spread, 1), half(103, 1))

    /** A JPEG as far as its first bytes tell, that the fake transcode shrinks: made anew without its pixels. */
    private val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 1) + ByteArray(60_000) { (it % 40).toByte() }

    private fun book(vararg entries: Pair<String, ByteArray>): File = File(tmp.root, "Book.cbz").also { file ->
        ZipOutputStream(file.outputStream()).use { zip ->
            for ((name, data) in entries) {
                zip.putNextEntry(
                    ZipEntry(name).apply {
                        method = ZipEntry.STORED
                        size = data.size.toLong()
                        crc = CRC32().apply { update(data) }.value
                    }
                )
                zip.write(data)
                zip.closeEntry()
            }
        }
    }

    private fun made(book: File, how: FileJobs.Rebuild, embed: Boolean = false): File {
        val paths = listOf(book.absolutePath)
        val outcome = jobs.rebuild(paths, how, false, false, jobs.look(paths), Going, embed = FileJobs.Embed().takeIf { embed })
        return File((outcome as FileWork.Outcome.Done).path!!)
    }

    private fun names(book: File) = ZipFile(book).use { z -> z.entries().toList().map { it.name }.filter { it != "ComicInfo.xml" } }

    /** The seams kept for [book], both ways; null where not checked. */
    private fun kept(book: File): List<Pair<Seam, Seam>?> {
        val found = PageSeams(PageSeams.dirIn(context.cacheDir)).read("id:${bookId(book).hex}", names(book)) ?: return emptyList()
        return found.of(rightToLeft = false).zip(found.of(rightToLeft = true)) { l, r -> if (l == null || r == null) null else l.seam to r.seam }
    }

    private val expected = listOf(seam(art[0], art[1]), seam(art[1], art[2]), seam(art[2], art[3]))

    @Test
    fun aBookMadeCompatibleOpensWithItsSeamsKnown() {
        val out = made(book(*art.mapIndexed { i, a -> "${i + 1}.jxl" to jxl.lossy(pixels(a, 4)) }.toTypedArray()), FileJobs.Rebuild.COMPATIBLE, embed = true)
        assertEquals(listOf("1.webp", "2.webp", "3.webp", "4.webp"), names(out))
        assertEquals(expected, kept(out))
        assertEquals("the halves run on", Seam.MATCH, expected[1].first)
        assertTrue("the others do not", expected[0].first != Seam.MATCH && expected[2].first != Seam.MATCH)
        val sizes = PageSizes(PageSizes.dirIn(context.cacheDir)).read("id:${bookId(out).hex}", names(out))!!
        for (size in sizes) assertArrayEquals(intArrayOf(w, h), size)
        // In the file too, for a device that never saw it.
        val info = ZipFile(out).use { z -> ComicInfo.parse(z.getInputStream(z.getEntry("ComicInfo.xml")).readBytes()) }
        assertEquals(listOf("1.webp" to "2.webp", "2.webp" to "3.webp", "3.webp" to "4.webp"), info.emanata!!.seams.map { it.a to it.b })
        assertEquals(expected, info.emanata!!.seams.map { it.ltr.seam to it.rtl.seam })
    }

    @Test
    fun aCompactedBookKnowsTheSeamsOfItsLosslessPagesAlone() {
        val pngs = art.mapIndexed { i, a -> "${i + 2}.png" to Png.encode(pixels(a, 3)) }
        val out = made(book("1.jpg" to jpeg, *pngs.toTypedArray()), FileJobs.Rebuild.COMPACT)
        assertEquals("1.jxl", names(out)[0])
        // A JPEG is made anew from its bytes: its seam waits for a reader.
        assertEquals(listOf(null) + expected, kept(out))
    }

    @Test
    fun aPageSeenThroughGivesNoSeam() {
        val pages = art.mapIndexed { i, a -> "${i + 1}.jxl" to jxl.lossy(pixels(a, 4, alpha = if (i == 1) 0x80 else 0xFF)) }
        val out = made(book(*pages.toTypedArray()), FileJobs.Rebuild.COMPATIBLE)
        assertEquals(listOf(null, null, expected[2]), kept(out))
    }

    @Test
    fun aPageCopiedTurnedKeepsTheSizeItShows() {
        val turned = Iso.page(4032, 3024, turns = 1)
        val cropped = Iso.page(4032, 3024, clap = true)
        val out = made(book("1.jpg" to jpeg, "2.heic" to turned, "3.heic" to cropped), FileJobs.Rebuild.COMPACT)
        val sizes = PageSizes(PageSizes.dirIn(context.cacheDir)).read("id:${bookId(out).hex}", names(out))!!
        assertArrayEquals(intArrayOf(3024, 4032), sizes[1])
        assertNull("left to the reader", sizes[2])
    }

    @Test
    fun aRepackedBookReadsNoPixels() {
        val out = made(book(*art.mapIndexed { i, a -> "${i + 1}.png" to Png.encode(pixels(a, 3)) }.toTypedArray()), FileJobs.Rebuild.REPACK)
        assertTrue(kept(out).all { it == null })
    }
}
