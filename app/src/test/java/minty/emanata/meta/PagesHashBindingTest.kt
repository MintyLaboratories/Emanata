package minty.emanata.meta

import minty.emanata.data.ReadingDirection
import minty.emanata.meta.BookMetadata.Direction
import minty.emanata.meta.BookMetadata.From
import minty.emanata.meta.ComicInfoWriter.OutputPage
import minty.emanata.reader.ArchiveEntry
import minty.emanata.reader.ArchiveJunk
import minty.emanata.reader.ComicInfo
import minty.emanata.reader.SpreadSeams.Seam
import minty.emanata.reader.SpreadSeams.Verdict
import minty.emanata.reader.ZipReader
import minty.emanata.testing.Xxh3Port
import minty.emanata.util.Formats
import minty.emanata.util.NaturalOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Emanata data in a real archive, read back as the reader reads it, after what other tools do to
 * a book: only the pages' names, uncompressed sizes and CRC-32s bind it, so recompressing the
 * archive, storing its entries in another order or editing the rest leave it whole; changing,
 * renaming or reordering pages unbinds it, and then only pages of the same name and size keep
 * their data.
 */
class PagesHashBindingTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /** Four pages of 1000, 2000, 3000 and 4000 bytes. */
    private val pages = (1..4).map { n -> "00$n.jpg" to bytes(n * 1000, n) }

    private fun bytes(size: Int, seed: Int) = ByteArray(size) { ((it * 31 + seed * 7) % 253).toByte() }

    private val match = Verdict(Seam.MATCH, 0.9)
    private val none = Verdict(Seam.NO_MATCH, 0.4)

    /** The ComicInfo.xml Embed writes for a book of [files]: cover 003, 004 alone, 001 paired with 002, a seam between 003 and 004. */
    private fun comicInfo(files: List<Pair<String, ByteArray>>): ByteArray {
        val entries = files.mapIndexed { i, (n, b) -> ArchiveEntry(n, b.size.toLong(), i, crc(b)) }
        val out = files.map { (n, b) -> OutputPage(n, b.size.toLong(), source = n) }
        val metadata = BookMetadata(Direction(ReadingDirection.RTL, From.BOOK), cover = "003.jpg", alone = setOf("004.jpg"), pairedWithNext = setOf("001.jpg"))
        val embed = EmbedBuilder.of(metadata, out, entries, Xxh3Port, "Emanata test", "2026-12-10")
        val data = embed.emanata!!.copy(seams = listOf(EmanataData.Seam("003.jpg", "004.jpg", match, none)))
        return ComicInfoSplice.splice(ComicInfoSplice.EMPTY, out, embed = ComicInfoSplice.Embed(embed.metadata, data))!!
    }

    private fun crc(b: ByteArray) = CRC32().apply { update(b) }.value

    /** A ZIP of [entries] in that order, stored or deflated. */
    private fun zip(entries: List<Pair<String, ByteArray>>, deflate: Boolean = false): File {
        val file = File(tmp.root, "b${tmp.root.list()!!.size}.cbz")
        ZipOutputStream(file.outputStream()).use { zip ->
            for ((path, data) in entries) {
                val e = ZipEntry(path)
                if (deflate) {
                    e.method = ZipEntry.DEFLATED
                } else {
                    e.method = ZipEntry.STORED
                    e.size = data.size.toLong()
                    e.crc = crc(data)
                }
                zip.putNextEntry(e)
                zip.write(data)
                zip.closeEntry()
            }
        }
        return file
    }

    /** What the reader takes of [file]'s embedded data: its ComicInfo, then [EmbeddedSeed] over its pages in book order. */
    private fun seed(file: File): EmbeddedSeed = ZipReader(file, "UTF-8").use { r ->
        val info = ComicInfo.read(r)!!
        val names = r.entries.filter { !ArchiveJunk.isJunk(it.path, it.size) && Formats.isImageName(it.path) }.map { it.path }.sortedWith(NaturalOrder)
        EmbeddedSeed.of(info, names, r.entries, Xxh3Port)!!
    }

    private val written = pages + ("ComicInfo.xml" to comicInfo(pages))

    private fun assertWhole(s: EmbeddedSeed) {
        assertTrue(s.bound)
        assertEquals(Direction(ReadingDirection.RTL, From.BOOK), s.direction)
        assertEquals(2, s.cover)
        assertEquals(setOf(3), s.alone)
        assertEquals(setOf(0), s.paired)
        assertEquals(mapOf(2 to (match to none)), s.seams)
    }

    @Test
    fun asWrittenEverythingHolds() {
        assertWhole(seed(zip(written)))
    }

    @Test
    fun recompressingTheArchiveKeepsItBound() {
        // Deflated entries: other compressed sizes and offsets, the same uncompressed bytes.
        assertWhole(seed(zip(written, deflate = true)))
    }

    @Test
    fun storingEntriesInAnotherOrderKeepsItBound() {
        assertWhole(seed(zip(written.reversed())))
    }

    @Test
    fun editingTheRestOfTheBookKeepsItBound() {
        // Another tool adds a field and a file, re-indents ComicInfo.xml and leaves litter.
        val edited = String(written.last().second).replace("<ComicInfo>", "<ComicInfo>\n\t<Title>Added</Title>").replace("\n  ", "\n\t").toByteArray()
        val book = pages + listOf("notes.txt" to "n".toByteArray(), "__MACOSX/._001.jpg" to "x".toByteArray(), "@eaDir/001.jpg/SYNOFILE_THUMB_M.jpg" to bytes(20, 8), ".cover.jpg" to bytes(10, 9), "ComicInfo.xml" to edited)
        assertWhole(seed(zip(book)))
    }

    @Test
    fun replacingAPageUnbindsItAndDropsOnlyWhatThatPageHolds() {
        val book = pages.map { if (it.first == "002.jpg") it.first to bytes(2500, 42) else it } + written.last()
        val s = seed(zip(book))
        assertFalse(s.bound)
        assertEquals(Direction(ReadingDirection.RTL, From.BOOK), s.direction)
        // The pair of 001 and 002 goes; the cover, the page alone and the seam of pages unchanged stay.
        assertTrue(s.paired.isEmpty())
        assertEquals(2, s.cover)
        assertEquals(setOf(3), s.alone)
        assertEquals(mapOf(2 to (match to none)), s.seams)
    }

    @Test
    fun aPageReEncodedToTheSameSizeUnbindsItButKeepsItsData() {
        // Other bytes, same name and size: the CRC-32 tells, and the name-and-size rule keeps the page's data.
        val book = pages.map { if (it.first == "003.jpg") it.first to bytes(3000, 77) else it } + written.last()
        val s = seed(zip(book))
        assertFalse(s.bound)
        assertEquals(2, s.cover)
        assertEquals(mapOf(2 to (match to none)), s.seams)
    }

    @Test
    fun reorderingPagesByRenamingUnbindsItAndDropsPagesThatMoved() {
        // 001 and 004 swap places: each name now holds the other's bytes and size.
        val swapped = listOf("001.jpg" to pages[3].second, "002.jpg" to pages[1].second, "003.jpg" to pages[2].second, "004.jpg" to pages[0].second)
        val s = seed(zip(swapped + written.last()))
        assertFalse(s.bound)
        assertEquals(Direction(ReadingDirection.RTL, From.BOOK), s.direction)
        assertEquals(2, s.cover)
        assertTrue(s.alone.isEmpty())
        assertTrue(s.paired.isEmpty())
        assertTrue(s.seams.isEmpty())
    }

    @Test
    fun pagesOfTheSameSizeSwappedKeepTheirDataByNameAndSize() {
        // Known limit of the name-and-size rule: two pages of one size swapped look unchanged to it.
        val same = listOf("001.jpg" to bytes(1000, 1), "002.jpg" to bytes(1000, 2))
        val book = same + ("ComicInfo.xml" to comicInfo(same))
        val swapped = listOf("001.jpg" to same[1].second, "002.jpg" to same[0].second, book.last())
        val s = seed(zip(swapped))
        assertFalse(s.bound)
        assertEquals(setOf(0), s.paired)
    }

    @Test
    fun renamingAPageUnbindsItAndDropsItsData() {
        val book = pages.map { if (it.first == "004.jpg") "004a.jpg" to it.second else it } + written.last()
        val s = seed(zip(book))
        assertFalse(s.bound)
        assertTrue(s.alone.isEmpty())
        assertTrue(s.seams.isEmpty())
        assertEquals(setOf(0), s.paired)
        assertEquals(2, s.cover)
    }

    @Test
    fun theHashIsOfTheEntriesAsTheReaderListsThem() {
        val file = zip(written, deflate = true)
        val data = ZipReader(file, "UTF-8").use { ComicInfo.read(it)!!.emanata!! }
        val text = pages.joinToString("") { (n, b) -> "$n\u0000${b.size}\u0000${crc(b)}\u0000" }.toByteArray(Charsets.UTF_8)
        assertEquals(Xxh3Port.hash(text, text.size), data.pages)
        assertEquals(PagesHash.VERSION, data.version)
        assertNull(EmbeddedSeed.of(ComicInfo.parse("<ComicInfo/>"), emptyList(), emptyList(), Xxh3Port))
    }
}
