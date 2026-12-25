package minty.emanata.compact

import minty.emanata.data.ReadingDirection
import minty.emanata.meta.BookMetadata
import minty.emanata.meta.PagesHash
import minty.emanata.net.ChangeRefused
import minty.emanata.reader.ArchiveReader
import minty.emanata.reader.ComicInfo
import minty.emanata.testing.FakeImages
import minty.emanata.testing.FakeJxl
import minty.emanata.testing.Jp2Streams
import minty.emanata.testing.Xxh3Port
import org.apache.commons.compress.archivers.sevenz.SevenZMethod
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * A book rebuilt: a flat `.cbz` of stored entries in natural order, pages made anew under
 * their own names, other files as they were, OS litter left out; checked before it takes
 * its place, beside the book or in its place.
 */
class CompactorTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /** "Pages" of [size] bytes of [fill]: a `.png` one is "compacted" to a tenth as `.jxl`. */
    private fun page(fill: Int, size: Int = 2000) = ByteArray(size) { fill.toByte() }

    private val halve: (ByteArray) -> PageWork.Made? = { bytes -> if (bytes[0] == PNG_FILL) PageWork.Made(bytes.copyOf(bytes.size / 10), "jxl") else null }

    private fun zip(name: String, entries: List<Pair<String, ByteArray>>, deflated: Boolean = false, comment: String? = null): File {
        val file = File(tmp.root, name)
        ZipOutputStream(file.outputStream()).use { zip ->
            for ((path, data) in entries) {
                val e = ZipEntry(path)
                if (!deflated) {
                    e.method = ZipEntry.STORED
                    e.size = data.size.toLong()
                    e.crc = CRC32().apply { update(data) }.value
                }
                zip.putNextEntry(e)
                zip.write(data)
                zip.closeEntry()
            }
            comment?.let { zip.setComment(it) }
        }
        return file
    }

    private fun sevenZip(name: String, entries: List<Pair<String, ByteArray>>): File {
        val file = File(tmp.root, name)
        SevenZOutputFile(file).use { out ->
            // Stored, as a book of JPEGs nearly is.
            out.setContentCompression(SevenZMethod.COPY)
            for ((path, data) in entries) {
                val e = out.createArchiveEntry(File(tmp.root, "x"), path)
                e.size = data.size.toLong()
                out.putArchiveEntry(e)
                out.write(data)
                out.closeArchiveEntry()
            }
        }
        return file
    }

    private val scratch get() = tmp.newFolder()

    private val alive = object : Compactor.Progress {
        override val alive = true

        override fun report(done: Long, total: Long) = Unit
    }

    private fun run(book: File, inPlace: Boolean = false, skip: Set<Int> = emptySet(), smallerOnly: Boolean = true, workers: Int = 2): Compactor.Result {
        val request = Compactor.Request(book, halve, inPlace, "compacted", skip, smallerOnly)
        return Compactor(scratch, workers).run(request, { ArchiveReader.open(book, "UTF-8")!! }, alive)
    }

    private fun entries(file: File): List<Pair<String, ByteArray>> = ZipFile(file).use { z ->
        z.entries().toList().map { it.name to z.getInputStream(it).readBytes() }
    }

    private val book = listOf(
        "Book/10.png" to page(PNG),
        "Book/9.png" to page(PNG),
        "Book/2.jpg" to page(JPG),
        "Book/ComicInfo.xml" to "<ComicInfo/>".toByteArray(),
        "__MACOSX/Book/._2.jpg" to page(1, 10),
        "Book/Thumbs.db" to page(2, 10)
    )

    @Test
    fun aBookBecomesAFlatStoredCbzBesideItInNaturalOrder() {
        val source = zip("Book.cbz", book)
        val sourceBytes = source.readBytes()
        val result = run(source) as Compactor.Result.Rebuilt
        assertEquals("Book (compacted).cbz", result.file.name)
        assertNull(result.removed)
        // The book itself is untouched.
        assertArrayEquals(sourceBytes, source.readBytes())
        val out = entries(result.file)
        assertEquals(listOf("2.jpg", "9.jxl", "10.jxl", "ComicInfo.xml"), out.map { it.first })
        assertArrayEquals(page(JPG), out[0].second)
        assertEquals(200, out[1].second.size)
        // Its ComicInfo.xml says what the book now holds.
        assertEquals(
            """
            <ComicInfo>
              <PageCount>3</PageCount>
              <Pages>
                <Page Image="0" ImageSize="2000" Key="2.jpg" />
                <Page Image="1" ImageSize="200" Key="9.jxl" />
                <Page Image="2" ImageSize="200" Key="10.jxl" />
              </Pages>
            </ComicInfo>
            """.trimIndent(),
            String(out[3].second)
        )
        ZipFile(result.file).use { z -> assertTrue(z.entries().toList().all { it.method == ZipEntry.STORED }) }
        assertEquals(source.length(), result.before)
        assertEquals(result.file.length(), result.after)
        // Pages 2, 9, 10 stay in place.
        assertArrayEquals(intArrayOf(0, 1, 2), result.moves)
        assertEquals(3, result.pageCount)
        assertEquals(source.lastModified() / 2000, result.file.lastModified() / 2000)
        // Nothing left behind.
        assertEquals(listOf("Book (compacted).cbz", "Book.cbz"), tmp.root.list()!!.filter { it.startsWith("Book") }.sorted())
    }

    @Test
    fun aRebuildListsOnlyThePagesItWroteAsRead() {
        val result = run(sevenZip("Book.cb7", book.take(3))) as Compactor.Result.Rebuilt
        // Book pages in reading order: 2.jpg written as read, 9 and 10 made anew.
        assertEquals(setOf(0), result.copied)
    }

    @Test
    fun foldersArePrefixedToKeepTheReadingOrderAndDotFoldersGo() {
        val source = zip(
            "Parts.cbz",
            listOf(
                "Part B/01.png" to page(PNG),
                "Part A/02.png" to page(PNG),
                "Part A/.thumbs/02.png" to page(PNG)
            )
        )
        val result = run(source) as Compactor.Result.Rebuilt
        assertEquals(listOf("Part A_02.jxl", "Part B_01.jxl"), entries(result.file).map { it.first })
        assertArrayEquals(intArrayOf(0, 1), result.moves)
        assertEquals(2, result.pageCount)
    }

    @Test
    fun synologyThumbnailsAreLeftOutPagesInFoldersNamedMuchLikeTheirsStay() {
        val source = zip(
            "Nas.cbz",
            listOf(
                "Book/@eaDir/1.png/SYNOFILE_THUMB_M.png" to page(PNG), "Book/@EADIR/Part 2.cbz" to page(3), "Book/1.png" to page(PNG),
                "eaDir/2.png" to page(PNG), "My @eaDir/3.png" to page(PNG)
            )
        )
        val result = run(source) as Compactor.Result.Rebuilt
        assertEquals(listOf("1.jxl", "2.jxl", "3.jxl"), entries(result.file).map { it.first })
        assertArrayEquals(intArrayOf(0, 1, 2), result.moves)
        assertEquals(3, result.pageCount)
    }

    @Test
    fun aBookWhoseImagesAreAllLeftOutIsNeverReplacedByOneWithoutPages() {
        val others = listOf("ComicInfo.xml" to "<ComicInfo />".toByteArray(), "notes.txt" to page(3))
        val images = listOf("@eaDir/1.png/SYNOFILE_THUMB_M.png", "__MACOSX/1.png", ".cache/1.png", "1.png")
        for ((i, path) in images.withIndex()) for (beside in listOf(emptyList(), others)) {
            val name = "Litter $i ${beside.size}"
            val source = sevenZip("$name.cb7", listOf(path to page(PNG)) + beside)
            val before = source.readBytes()
            for (convert in listOf(null, halve)) {
                // The last image is a page, skipped.
                val request = Compactor.Request(source, convert, inPlace = true, suffix = "repacked", skip = setOf(0), always = true)
                val result = Compactor(scratch, 2).run(request, { ArchiveReader.open(source, "UTF-8")!! }, alive)
                assertEquals("$path $name", Compactor.Why.PAGELESS, (result as Compactor.Result.Unchanged).why)
                assertArrayEquals("$path $name", before, source.readBytes())
                assertFalse("$path $name", File(tmp.root, "$name.cbz").exists())
            }
        }
    }

    @Test
    fun aBookThatNeverHeldAnImageIsRepackedWhole() {
        val source = sevenZip("Text.cb7", listOf("notes.txt" to page(3)))
        val request = Compactor.Request(source, null, inPlace = true, suffix = "repacked", always = true)
        val result = Compactor(scratch, 2).run(request, { ArchiveReader.open(source, "UTF-8")!! }, alive) as Compactor.Result.Rebuilt
        assertEquals(listOf("notes.txt"), entries(result.file).map { it.first })
    }

    @Test
    fun inPlaceANonZipBookBecomesACbzAndItsFileGoes() {
        val source = sevenZip("Book.cb7", book)
        source.setLastModified(1_600_000_000_000)
        val result = run(source, inPlace = true) as Compactor.Result.Rebuilt
        assertEquals("Book.cbz", result.file.name)
        // It keeps the book's time.
        assertEquals(1_600_000_000_000 / 2000, result.file.lastModified() / 2000)
        assertEquals(source, result.removed)
        assertFalse(source.exists())
        assertEquals(listOf("2.jpg", "9.jxl", "10.jxl", "ComicInfo.xml"), entries(result.file).map { it.first })
    }

    @Test
    fun inPlaceAZipBookIsReplacedUnderItsName() {
        val source = zip("Book.cbz", book)
        val result = run(source, inPlace = true) as Compactor.Result.Rebuilt
        assertEquals(source, result.file)
        assertNull(result.removed)
        assertEquals(listOf("2.jpg", "9.jxl", "10.jxl", "ComicInfo.xml"), entries(source).map { it.first })
        assertTrue(tmp.root.list()!!.none { it.endsWith(".part") })
    }

    @Test
    fun aBookWithNothingToMakeAnewIsLeftAlone() {
        val source = zip("Plain.cbz", listOf("1.jpg" to page(JPG), "2.jpg" to page(JPG)))
        val before = source.readBytes()
        assertEquals(Compactor.Why.NOTHING, (run(source, inPlace = true) as Compactor.Result.Unchanged).why)
        assertArrayEquals(before, source.readBytes())
        assertEquals(listOf("Plain.cbz"), tmp.root.list()!!.filter { it.contains("Plain") })
    }

    @Test
    fun aNewFileNoSmallerIsDroppedWhenItMustBeSmaller() {
        // A large text deflated in the book is stored in the new file.
        val source = zip("Wordy.cbz", listOf("1.png" to page(PNG, 100), "notes.txt" to ByteArray(200_000) { 'a'.code.toByte() }), deflated = true)
        assertEquals(Compactor.Why.NOT_SMALLER, (run(source, inPlace = true) as Compactor.Result.Unchanged).why)
        assertTrue(source.exists())
        assertTrue(run(source, smallerOnly = false) is Compactor.Result.Rebuilt)
    }

    @Test
    fun repeatedNamesTakeTheirFolderAndPagesFollowTheirNames() {
        val source = zip("Two.cbz", listOf("b/01.png" to page(PNG), "a/01.png" to page(PNG), "a/02.jpg" to page(JPG)))
        val result = run(source) as Compactor.Result.Rebuilt
        assertEquals(listOf("a_01.jxl", "a_02.jpg", "b_01.jxl"), entries(result.file).map { it.first })
        assertArrayEquals(intArrayOf(0, 1, 2), result.moves)
    }

    @Test
    fun skippedPagesAreLeftOutAndTheRestMoveUp() {
        val source = zip("Skip.cbz", listOf("1.jpg" to page(JPG), "2.jpg" to page(JPG), "3.png" to page(PNG)))
        val result = run(source, skip = setOf(1)) as Compactor.Result.Rebuilt
        assertEquals(listOf("1.jpg", "3.jxl"), entries(result.file).map { it.first })
        assertArrayEquals(intArrayOf(0, -1, 1), result.moves)
        assertEquals(2, result.pageCount)
        // Leaving a page out is a change of its own.
        val plain = zip("Skip2.cbz", listOf("1.jpg" to page(JPG), "2.jpg" to page(JPG)))
        assertTrue(run(plain, skip = setOf(0), smallerOnly = false) is Compactor.Result.Rebuilt)
    }

    private val info = """<?xml version="1.0" encoding="utf-8"?>
<ComicInfo>
  <Series>S</Series>
  <Number>1</Number>
  <PageCount>3</PageCount>
  <Pages>
    <Page Image="0" Type="FrontCover" ImageSize="2000" />
    <Page Image="1" ImageSize="2000" />
    <Page Image="2" ImageSize="2000" />
  </Pages>
</ComicInfo>
"""

    @Test
    fun skippingHiddenPagesBringsTheComicInfoInLineAndKeepsItFindable() {
        // Two pages named 01 prefix every name under a folder; the ComicInfo.xml keeps its own.
        val source = zip("Info.cbz", listOf("a/01.png" to page(PNG), "a/02.jpg" to page(JPG), "b/01.png" to page(PNG), "a/ComicInfo.xml" to info.toByteArray()))
        val request = Compactor.Request(source, halve, false, "compacted", skip = setOf(1), marks = listOf(OutputMarks.Operation.COMPACT))
        val result = Compactor(scratch, 2, hash = { Xxh3Port }).run(request, { ArchiveReader.open(source, "UTF-8")!! }, alive) as Compactor.Result.Rebuilt
        val out = entries(result.file)
        // Written last, after the pages.
        assertEquals(listOf("a_01.jxl", "b_01.jxl", "ComicInfo.xml"), out.map { it.first })
        assertEquals(
            """
            <?xml version="1.0" encoding="utf-8"?>
            <ComicInfo>
              <Series>S</Series>
              <Number>1</Number>
              <PageCount>2</PageCount>
              <Pages>
                <Page Image="0" Type="FrontCover" ImageSize="200" Key="a_01.jxl" />
                <Page Image="1" ImageSize="200" Key="b_01.jxl" />
              </Pages>
            </ComicInfo>

            """.trimIndent(),
            String(out[2].second)
        )
        val parsed = ArchiveReader.open(result.file, "UTF-8")!!.use { ComicInfo.read(it) }!!
        assertEquals(2, parsed.pageCount)
        assertEquals(listOf("FrontCover", null), parsed.pages.map { it.type })
        assertEquals(ComicInfo.parse(out[2].second), parsed)
        assertFalse(result.infoKept)
        assertEquals("Emanata", OutputMarks.verified(result.file, Xxh3Port).compactedBy)
    }

    @Test
    fun everyRebuildMakesTheComicInfoRightAndOneAlreadyRightStaysByteForByte() {
        // Its PageCount is wrong and its pages are three: packed as they are, it says two.
        val stale = info.replace("<PageCount>3<", "<PageCount>9<").toByteArray()
        val dir = folder("Plain", listOf("1.jpg" to page(JPG), "2.jpg" to page(JPG), "ComicInfo.xml" to stale))
        val files = listOf("1.jpg", "2.jpg", "ComicInfo.xml").map { File(dir, it) }
        val request = Compactor.Request(dir, null, inPlace = false, suffix = "", target = File(tmp.root, "Plain.cbz"), always = true)
        val result = Compactor(scratch, 2).run(request, { FolderReader(files) }, alive) as Compactor.Result.Rebuilt
        val right = entries(result.file)[2].second
        assertEquals(
            """
            <?xml version="1.0" encoding="utf-8"?>
            <ComicInfo>
              <Series>S</Series>
              <Number>1</Number>
              <PageCount>2</PageCount>
              <Pages>
                <Page Image="0" Type="FrontCover" ImageSize="2000" Key="1.jpg" />
                <Page Image="1" ImageSize="2000" Key="2.jpg" />
              </Pages>
            </ComicInfo>

            """.trimIndent(),
            String(right)
        )
        val again = Compactor.Request(result.file, null, inPlace = false, suffix = "repacked", always = true)
        val second = Compactor(scratch, 2).run(again, { ArchiveReader.open(result.file, "UTF-8")!! }, alive) as Compactor.Result.Rebuilt
        assertArrayEquals(right, entries(second.file)[2].second)
    }

    private val cbi = """{"appID": "Tagger/1.0", "ComicBookInfo/1.0": {"series": "From CBI", "issue": "4", "credits": [{"person": "Ann", "role": "Writer"}]}}"""

    @Test
    fun comicBookInfoInTheCommentMovesIntoTheComicInfo() {
        val own = "<ComicInfo>\n  <Series>Own</Series>\n</ComicInfo>"
        val source = zip("Tagged.cbz", listOf("1.png" to page(PNG), "ComicInfo.xml" to own.toByteArray()), comment = "Scanned by us\n$cbi")
        val request = Compactor.Request(source, halve, false, "compacted", marks = listOf(OutputMarks.Operation.COMPACT))
        val result = Compactor(scratch, 2, hash = { Xxh3Port }).run(request, { ArchiveReader.open(source, "UTF-8")!! }, alive) as Compactor.Result.Rebuilt
        val info = ComicInfo.parse(entries(result.file)[1].second)
        // Filling only what the file has no value for.
        assertEquals(listOf("Series" to "Own", "Number" to "4", "Writer" to "Ann", "PageCount" to "1"), info.fields)
        val comment = ZipFile(result.file).use { it.comment }
        assertTrue(comment, comment.startsWith("Scanned by us\n[i: Emanata:compact:v1 | "))
        assertEquals("Emanata", OutputMarks.verified(result.file, Xxh3Port).compactedBy)
    }

    /** The book stays readable once deleted, as it is open; its comment is read from its path. */
    @Test
    fun theCommentIsKeptThoughTheBookGoesAsRoomIsMade() {
        val source = zip("Tagged.cbz", listOf("1.png" to page(PNG)), comment = cbi)
        // Read from a copy: Windows deletes no open file.
        val open = source.copyTo(File(tmp.root, "open.cbz"))
        val request = Compactor.Request(source, halve, false, "compacted")
        var gone = false
        val made = Compactor(scratch, 2, claim = { _, _ -> source.delete().also { gone = it } }).run(request, { ArchiveReader.open(open, "UTF-8")!! }, alive) as Compactor.Result.Rebuilt
        assertTrue(gone)
        assertEquals("From CBI", ComicInfo.parse(entries(made.file).single { it.first == "ComicInfo.xml" }.second).fields.toMap()["Series"])
    }

    @Test
    fun aComicInfoIsMadeOnlyForComicBookInfoOrWhenEmbedding() {
        val plain = zip("Plain.cbz", listOf("1.png" to page(PNG)), comment = "Scanned by us")
        val marks = listOf(OutputMarks.Operation.COMPACT)
        fun rebuild(book: File, embed: Compactor.Embedding? = null) = Compactor(scratch, 2, hash = { Xxh3Port })
            .run(Compactor.Request(book, halve, false, "compacted", marks = marks, embed = embed), { ArchiveReader.open(book, "UTF-8")!! }, alive) as Compactor.Result.Rebuilt
        assertEquals(listOf("1.jxl"), entries(rebuild(plain).file).map { it.first })
        val tagged = zip("Tagged.cbz", listOf("1.png" to page(PNG)), comment = cbi)
        val made = rebuild(tagged)
        val out = entries(made.file)
        assertEquals(listOf("1.jxl", "ComicInfo.xml"), out.map { it.first })
        assertEquals(listOf("Series" to "From CBI", "Number" to "4", "Writer" to "Ann", "PageCount" to "1"), ComicInfo.parse(out[1].second).fields)
        assertTrue(ZipFile(made.file).use { it.comment }.startsWith("[i: Emanata:compact:v1 | "))
        // Embedding makes one with its direction and Emanata's element last.
        val embed = Compactor.Embedding("T", null) { BookMetadata(BookMetadata.Direction(ReadingDirection.RTL, BookMetadata.From.BOOK)) }
        val mine = rebuild(zip("Mine.cbz", listOf("1.png" to page(PNG))), embed).file
        val embedded = String(entries(mine)[1].second)
        val hash = PagesHash.hex(ArchiveReader.open(mine, "UTF-8")!!.use { PagesHash.of(it.entries, Xxh3Port)!! })
        assertEquals(
            """
            <?xml version="1.0" encoding="utf-8"?>
            <ComicInfo>
              <PageCount>1</PageCount>
              <Manga>YesAndRightToLeft</Manga>
              <Pages>
                <Page Image="0" ImageSize="200" Key="1.jxl" />
              </Pages>
              <em:Emanata xmlns:em="urn:emanata:meta" v="3" pages="$hash" tool="T">
                <em:Book dir="rtl" from="book" vetted="true" />
              </em:Emanata>
            </ComicInfo>

            """.trimIndent(),
            embedded
        )
    }

    @Test
    fun embeddedChoicesNameTheNewFilesPages() {
        val book = zip(
            "Chosen.cbz",
            listOf("a/1.png" to page(PNG), "b/1.png" to page(PNG), "c.jpg" to page(3), "d.jpg" to page(4), "e.jpg" to page(5))
        )
        var given: List<String>? = null
        val embed = Compactor.Embedding("T", "2026-12-01") { source ->
            given = source.pages
            BookMetadata(cover = "b/1.png", alone = setOf("c.jpg"), pairedWithNext = setOf("d.jpg", "e.jpg"))
        }
        val out = Compactor(scratch, 2, hash = { Xxh3Port })
            .run(Compactor.Request(book, halve, false, "compacted", skip = setOf(0), embed = embed), { ArchiveReader.open(book, "UTF-8")!! }, alive) as Compactor.Result.Rebuilt
        // Asked with the source's pages in book order, the one left out included.
        assertEquals(listOf("a/1.png", "b/1.png", "c.jpg", "d.jpg", "e.jpg"), given)
        val info = ComicInfo.parse(entries(out.file).last().second)
        val data = info.emanata!!
        // Pages named as the new file names them; the last page pairs with nothing.
        assertEquals("1.jxl", data.cover)
        assertEquals(setOf("c.jpg"), data.alone)
        assertEquals(listOf("d.jpg" to "e.jpg"), data.pairs)
        assertEquals(mapOf("1.jxl" to 200L, "c.jpg" to 2000L, "d.jpg" to 2000L, "e.jpg" to 2000L), data.sizes)
        assertEquals("2026-12-01", data.written)
        assertEquals(ArchiveReader.open(out.file, "UTF-8")!!.use { PagesHash.of(it.entries, Xxh3Port) }, data.pages)
        // The thumbnail travels in Emanata's element only.
        assertEquals(listOf<String?>(null, null, null, null), info.pages.map { it.type })
    }

    @Test
    fun aComicInfoThatCannotBeReadIsKeptAsItIsWithTheComment() {
        val broken = "<ComicInfo><Series>S</ComicInfo>".toByteArray()
        val source = zip("Broken.cbz", listOf("ComicInfo.xml" to broken, "z.png" to page(PNG)), comment = cbi)
        val request = Compactor.Request(source, halve, false, "compacted", marks = listOf(OutputMarks.Operation.COMPACT))
        val result = Compactor(scratch, 2, hash = { Xxh3Port }).run(request, { ArchiveReader.open(source, "UTF-8")!! }, alive) as Compactor.Result.Rebuilt
        assertTrue(result.infoKept)
        val out = entries(result.file)
        assertEquals(listOf("ComicInfo.xml", "z.jxl"), out.map { it.first })
        assertArrayEquals(broken, out[0].second)
        // Its ComicBookInfo stays where it is, as nothing took it in.
        assertTrue(ZipFile(result.file).use { it.comment }.startsWith("$cbi\n[i: Emanata:compact:v1 | "))
        // So does one longer than the reader reads.
        val long = ("<ComicInfo><Notes>" + "n".repeat(ComicInfo.MAX_BYTES) + "</Notes></ComicInfo>").toByteArray()
        val large = zip("Large.cbz", listOf("1.png" to page(PNG), "ComicInfo.xml" to long))
        val kept = run(large, smallerOnly = false) as Compactor.Result.Rebuilt
        assertTrue(kept.infoKept)
        assertArrayEquals(long, entries(kept.file)[1].second)
    }

    @Test
    fun theNearestComicInfoBecomesTheRootOneAndTheOthersStayAsTheyAre() {
        val extra = "<ComicInfo><Title>Extra</Title></ComicInfo>".toByteArray()
        val source = zip(
            "Nested.cbz",
            listOf("01.jpg" to page(JPG), "comicinfo.xml" to "<ComicInfo/>".toByteArray(), "Extra/02.jpg" to page(JPG), "Extra/ComicInfo.xml" to extra)
        )
        val request = Compactor.Request(source, null, false, "repacked", always = true)
        val result = Compactor(scratch, 2).run(request, { ArchiveReader.open(source, "UTF-8")!! }, alive) as Compactor.Result.Rebuilt
        val out = entries(result.file)
        assertEquals(listOf("01.jpg", "Extra_02.jpg", "Extra_ComicInfo.xml", "ComicInfo.xml"), out.map { it.first })
        assertArrayEquals(extra, out[2].second)
        assertEquals(listOf("01.jpg", "Extra_02.jpg"), ComicInfo.parse(out[3].second).pages.map { it.key })
    }

    @Test
    fun aComicBookInAFolderIsStillReadWhenFoldersArePrefixed() {
        val book = "<ComicBook><Series>Sample</Series></ComicBook>".toByteArray()
        val source = zip("Clash.cbz", listOf("Book/ch1/1.png" to page(PNG), "Book/ch2/1.png" to page(PNG), "Book/ComicBook.xml" to book))
        val result = run(source, inPlace = true) as Compactor.Result.Rebuilt
        assertEquals(listOf("Book_ch1_1.jxl", "Book_ch2_1.jxl", "ComicBook.xml"), entries(result.file).map { it.first }.sorted())
        assertEquals("Sample", ArchiveReader.open(result.file, "UTF-8")!!.use { ComicInfo.read(it) }!!.series)
    }

    @Test
    fun pagesOfOneNameKeepTheirOwnTypeAndBookmark() {
        val info = """<ComicInfo><Pages><Page Image="0" Type="FrontCover" Key="1.png" Bookmark="One" /><Page Image="1" Type="Story" Key="1.png" Bookmark="Two" /></Pages></ComicInfo>"""
        val files = listOf("ch1/1.png" to page(PNG), "ch2/1.png" to page(PNG), "ComicInfo.xml" to info.toByteArray())
        fun pages(skip: Set<Int>) = (run(zip("Keys.cbz", files), inPlace = true, skip = skip) as Compactor.Result.Rebuilt)
            .let { ComicInfo.parse(entries(it.file).last().second).pages.map { p -> p.type to p.attribute("Bookmark") } }
        assertEquals(listOf("FrontCover" to "One", "Story" to "Two"), pages(emptySet()))
        assertEquals(listOf("Story" to "Two"), pages(setOf(0)))
    }

    /** The first bytes of a PNG of [width] by [height]: enough for its size to be read. */
    private fun pngHead(width: Int, height: Int): ByteArray {
        val head = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 0x0D, 0x49, 0x48, 0x44, 0x52)
        val size = java.nio.ByteBuffer.allocate(8).putInt(width).putInt(height).array()
        return head + size + ByteArray(100)
    }

    @Test
    fun pixelSizesAndWidePagesComeFromThePagesRead() {
        val info = "<ComicInfo><Pages><Page Image=\"1\" DoublePage=\"true\" /></Pages></ComicInfo>".toByteArray()
        val source = zip("Sizes.cbz", listOf("1.png" to pngHead(2000, 1000), "2.png" to pngHead(1000, 1500), "ComicInfo.xml" to info))
        val request = Compactor.Request(source, { null }, false, "repacked", always = true)
        val result = Compactor(scratch, 2).run(request, { ArchiveReader.open(source, "UTF-8")!! }, alive) as Compactor.Result.Rebuilt
        assertEquals(
            "<ComicInfo><PageCount>2</PageCount><Pages>" +
                "<Page Image=\"0\" DoublePage=\"true\" ImageSize=\"124\" Key=\"1.png\" ImageWidth=\"2000\" ImageHeight=\"1000\" />" +
                "<Page Image=\"1\" ImageSize=\"124\" Key=\"2.png\" ImageWidth=\"1000\" ImageHeight=\"1500\" /></Pages></ComicInfo>",
            String(entries(result.file)[2].second)
        )
    }

    @Test
    fun pagesThatFailToConvertAreKeptAndNamed() {
        val source = zip("Mixed.cbz", listOf("1.png" to page(PNG), "2.png" to page(PNG, 3000), "3.png" to page(PNG, 4000)))
        val failing: (ByteArray) -> PageWork.Made? = { if (it.size == 3000) throw PageWork.Unconverted("no") else if (it.size == 4000) throw OutOfMemoryError() else halve(it) }
        val request = Compactor.Request(source, failing, inPlace = false, suffix = "compacted")
        val result = Compactor(scratch, 2).run(request, { ArchiveReader.open(source, "UTF-8")!! }, alive) as Compactor.Result.Rebuilt
        assertEquals(listOf("2.png", "3.png"), result.failed)
        val out = entries(result.file)
        assertEquals(listOf("1.jxl", "2.png", "3.png"), out.map { it.first })
        assertArrayEquals(page(PNG, 3000), out[1].second)
        // Nothing made anew: left alone, the pages named all the same.
        val none: (ByteArray) -> PageWork.Made? = { throw PageWork.Unconverted("no") }
        val unchanged = Compactor(scratch, 2).run(Compactor.Request(source, none, inPlace = false, suffix = "compacted"), { ArchiveReader.open(source, "UTF-8")!! }, alive)
        assertEquals(listOf("1.png", "2.png", "3.png"), (unchanged as Compactor.Result.Unchanged).failed)
    }

    @Test
    fun hiddenImagesAreNeverPagesAndStayAsTheyAre() {
        val source = zip("Hidden.cbz", listOf("1.png" to page(PNG), ".cover.png" to page(PNG, 1000)))
        val out = entries((run(source) as Compactor.Result.Rebuilt).file).toMap()
        assertEquals(setOf(".cover.png", "1.jxl"), out.keys)
        assertArrayEquals(page(PNG, 1000), out[".cover.png"])
    }

    @Test
    fun aPageTooLargeToConvertThatHadToBeIsListedAsFailed() {
        val tiff = byteArrayOf(0x49, 0x49, 42, 0) + page(1, 1996)
        val compactor = Compactor(scratch, 2, maxPage = 1000)
        fun compatible(book: File) = compactor.run(
            Compactor.Request(book, halve, inPlace = false, suffix = "compatible", smallerOnly = false, mustConvert = { PageWork.needsCompatible(it) }),
            { ArchiveReader.open(book, "UTF-8")!! }, alive
        )
        val source = zip("Large.cbz", listOf("1.png" to page(PNG, 500), "2.tif" to tiff, "3.jpg" to page(JPG)))
        val result = compatible(source) as Compactor.Result.Rebuilt
        // The large JPEG needed nothing.
        assertEquals(listOf("2.tif"), result.failed)
        assertArrayEquals(tiff, entries(result.file).toMap()["2.tif"])
        // Alone, the book is left as it is, the page named all the same.
        val alone = zip("Large2.cbz", listOf("1.tif" to tiff))
        assertEquals(listOf("1.tif"), (compatible(alone) as Compactor.Result.Unchanged).failed)
    }

    @Test
    fun makeCompatibleTurnsJpeg2000PagesIntoWebp() {
        val pages = PageWork(FakeJxl(), FakeImages())
        val source = zip("Scans.cbz", listOf("1.jp2" to Jp2Streams.codestream(30, 20), "2.j2k" to Jp2Streams.codestream(30, 20, reversible = false), "3.jpg" to page(JPG)))
        val result = Compactor(scratch, 2).run(
            Compactor.Request(source, pages::compatible, inPlace = false, suffix = "compatible", smallerOnly = false, cost = pages::memoryFor, mustConvert = { PageWork.needsCompatible(it) }),
            { ArchiveReader.open(source, "UTF-8")!! }, alive
        ) as Compactor.Result.Rebuilt
        val out = entries(result.file)
        assertEquals(listOf("1.webp", "2.webp", "3.jpg"), out.map { it.first })
        assertEquals("VP8L", String(out[0].second, 12, 4))
        assertEquals("VP8 ", String(out[1].second, 12, 4))
        assertArrayEquals(page(JPG), out[2].second)
    }

    @Test
    fun jpeg2000PagesTheLibraryCannotTakeWholeStayAndAreListed() {
        val pages = PageWork(FakeJxl(), FakeImages())
        val each = 1 to 1
        fun stream(vararg steps: Pair<Int, Int>) = Jp2Streams.codestream(30, 20, steps.map { 8 }, steps = steps.toList())
        // Transparency of half the resolution, and colors of a resolution the library does not make up for.
        val alpha = stream(each, each, each, 2 to 2)
        val colors = stream(each, each, 2 to 2)
        val source = zip("Scans3.cbz", listOf("1.jp2" to stream(each, 2 to 2, 2 to 2), "2.j2k" to alpha, "3.j2k" to colors))
        val result = Compactor(scratch, 2).run(
            Compactor.Request(source, pages::compatible, inPlace = false, suffix = "compatible", smallerOnly = false, cost = pages::memoryFor, mustConvert = { PageWork.needsCompatible(it) }),
            { ArchiveReader.open(source, "UTF-8")!! }, alive
        ) as Compactor.Result.Rebuilt
        assertEquals(listOf("2.j2k", "3.j2k"), result.failed)
        val out = entries(result.file)
        assertEquals(listOf("1.webp", "2.j2k", "3.j2k"), out.map { it.first })
        assertArrayEquals(alpha, out[1].second)
        assertArrayEquals(colors, out[2].second)
    }

    @Test
    fun aFileReadDamagedStopsTheRebuild() {
        // Noise: deflating stores it as it is, so it can be found in the archive.
        val random = java.util.Random(3)
        val damaged = ByteArray(3000).also { random.nextBytes(it) }
        val marker = String(damaged, 1000, 100, Charsets.ISO_8859_1)
        for (deflated in listOf(false, true)) {
            val source = zip(if (deflated) "Deflated.cbz" else "Stored.cbz", listOf("1.png" to page(PNG), "2.jpg" to damaged, "notes.txt" to "abc".repeat(500).toByteArray()), deflated)
            // A byte of the page's data changed where the archive holds it, its CRC left as it was.
            val bytes = source.readBytes()
            val at = String(bytes, Charsets.ISO_8859_1).indexOf(marker) + 50
            assertTrue(at > 50)
            bytes[at] = (bytes[at] + 1).toByte()
            source.writeBytes(bytes)
            assertThrows(java.io.IOException::class.java) { run(source, inPlace = true) }
            assertArrayEquals(bytes, source.readBytes())
        }
        // Text read whole and checked too.
        val text = zip("Text.cbz", listOf("1.png" to page(PNG), "notes.txt" to "x".repeat(500).toByteArray()))
        val bytes = text.readBytes()
        val at = String(bytes, Charsets.ISO_8859_1).indexOf("x".repeat(100)) + 50
        bytes[at] = 'y'.code.toByte()
        text.writeBytes(bytes)
        assertThrows(java.io.IOException::class.java) { run(text, inPlace = true) }
    }

    @Test
    fun withoutRoomForThePiecesAndTheNewFileNothingIsWritten() {
        val source = zip("Full.cbz", (1..4).map { "$it.png" to page(PNG) })
        val before = source.readBytes()
        val request = Compactor.Request(source, halve, inPlace = true, suffix = "compacted", smallerOnly = true)
        // The pieces and the new file need the files' size each, on one volume.
        val need = 2 * 4 * 2000L + Compactor.SPARE_BYTES
        assertThrows(ChangeRefused::class.java) {
            Compactor(scratch, 2, free = { need - 1 }).run(request, { ArchiveReader.open(source, "UTF-8")!! }, alive)
        }
        // Room at first, then none: the run stops as it fills up, leaving nothing behind.
        val dir = scratch
        var calls = 0
        val shrinking: (File) -> Long = { if (calls++ == 0) need else Compactor.SPARE_BYTES }
        assertThrows(ChangeRefused::class.java) {
            Compactor(dir, 2, free = shrinking).run(request, { ArchiveReader.open(source, "UTF-8")!! }, alive)
        }
        assertArrayEquals(before, source.readBytes())
        assertTrue(dir.list()!!.isEmpty())
        assertTrue(tmp.root.list()!!.none { it.endsWith(".part") })
        assertTrue(Compactor(scratch, 2, free = { need }).run(request, { ArchiveReader.open(source, "UTF-8")!! }, alive) is Compactor.Result.Rebuilt)
    }

    @Test
    fun aPageKeptElsewhereGoesInFromThereAndStays() {
        val source = zip("Kept.cbz", listOf("1.png" to page(PNG), "2.jpg" to page(JPG)))
        val made = page(9, 700)
        val kept = tmp.newFile().apply { writeBytes(made) }
        val dir = scratch
        var pieces = -1L
        val request = Compactor.Request(
            source, { if (it[0] == PNG_FILL) PageWork.Made(made, "jxl", file = kept) else null }, inPlace = false, suffix = "upscaled",
            placer = { _, _, swap ->
                pieces = dir.walk().filter { it.isFile }.sumOf { it.length() }
                swap()
            }
        )
        val out = Compactor(dir, 1).run(request, { ArchiveReader.open(source, "UTF-8")!! }, alive) as Compactor.Result.Rebuilt
        assertEquals(listOf("1.jxl", "2.jpg"), entries(out.file).map { it.first })
        assertArrayEquals(made, entries(out.file)[0].second)
        assertEquals("only the page kept as it was takes room of its own", 2000L, pieces)
        assertArrayEquals(made, kept.readBytes())
    }

    @Test
    fun aStopEndsTheBooksWorkAtThatPageAndLeavesTheBook() {
        val source = zip("Stop.cbz", (1..9).map { "$it.png" to page(PNG) })
        val before = source.readBytes()
        val dir = scratch
        val tried = java.util.concurrent.atomic.AtomicInteger()
        val why = IllegalStateException("no model")
        val request = Compactor.Request(source, { if (tried.incrementAndGet() == 3) throw Compactor.Stop(why) else PageWork.Made(page(9), "jxl") }, inPlace = true, suffix = "upscaled")
        val stop = assertThrows(Compactor.Stop::class.java) { Compactor(dir, 1).run(request, { ArchiveReader.open(source, "UTF-8")!! }, alive) }
        assertTrue(stop.why === why)
        assertEquals("no page after it", 3, tried.get())
        assertArrayEquals(before, source.readBytes())
        assertTrue(dir.list()!!.isEmpty())
        assertTrue(tmp.root.list()!!.none { it.endsWith(".part") })
    }

    @Test
    fun aDeviceFullMeanwhileEndsTheWorkAtOnce() {
        val source = zip("Full.cbz", (1..60).map { "%02d.png".format(it) to page(PNG) })
        val dir = scratch
        val tried = java.util.concurrent.atomic.AtomicInteger()
        val request = Compactor.Request(source, { tried.incrementAndGet(); PageWork.Made(page(9), "jxl") }, inPlace = true, suffix = "compacted")
        val compactor = Compactor(dir, 1, free = { if (tried.get() < 3) Long.MAX_VALUE else 0 }, claim = { _, _ -> true })
        val refused = assertThrows(ChangeRefused::class.java) { compactor.run(request, { ArchiveReader.open(source, "UTF-8")!! }, alive) }
        assertEquals(ChangeRefused.Why.DEVICE_FULL, refused.why)
        // Those read ahead at most.
        assertTrue("${tried.get()} pages made", tried.get() <= 3 + 2)
        assertTrue(dir.list()!!.isEmpty())
    }

    @Test
    fun theRoomAskedForGrowsWithThePagesAndCountsThoseReady() {
        val source = zip("Grow.cbz", (1..4).map { "$it.png" to page(PNG) })
        val asked = mutableListOf<Long>()
        fun ask(growth: Int, ready: Long) {
            val request = Compactor.Request(source, halve, inPlace = false, suffix = "upscaled", growth = growth, ready = ready)
            assertThrows(ChangeRefused::class.java) {
                Compactor(scratch, 1, claim = { _, bytes -> asked += bytes; false }).run(request, { ArchiveReader.open(source, "UTF-8")!! }, alive)
            }
        }
        ask(4, 0)
        ask(4, 5_000)
        ask(4, 1_000_000)
        assertEquals(listOf(64_000L, 59_000L, 32_000L), asked.map { it - Compactor.SPARE_BYTES })
    }

    @Test
    fun progressCountsFilesByWhatTheyAreSaidToWeigh() {
        val source = zip("Weigh.cbz", (1..4).map { "$it.png" to page(PNG) })
        fun told(weigh: ((minty.emanata.reader.ArchiveEntry) -> Double)?, share: Int = Compactor.CONVERT_SHARE): List<Long> {
            val told = ArrayList<Long>()
            val hears = object : Compactor.Progress {
                override val alive = true

                override fun report(done: Long, total: Long) {
                    assertEquals(8_000L, total)
                    told += done
                }
            }
            Compactor(scratch, 1).run(
                Compactor.Request(source, halve, inPlace = false, suffix = "upscaled", weigh = weigh, convertShare = share), { ArchiveReader.open(source, "UTF-8")!! }, hears
            )
            return told
        }
        assertEquals("by bytes, 85 % of it converting and 10 % packing", listOf(1700L, 3400L, 5100L, 6800L), told(null).take(4))
        assertEquals(7600L, told(null).last())
        // The first two made before, the last as long as the third.
        val weighed = told({ if (it.path in setOf("1.png", "2.png")) 0.0 else 7.5 }, share = 98)
        assertEquals(listOf(0L, 0L, 3920L, 7840L), weighed.take(4))
        assertTrue(weighed.last() in 7841L..8000L)
        assertEquals("nothing weighs: by bytes", 1700L, told({ 0.0 }).first())
    }

    @Test
    fun theBooksRoomIsClaimedOnceBeforeAnyWork() {
        val source = zip("Claim.cbz", (1..4).map { "$it.png" to page(PNG) })
        val before = source.readBytes()
        val request = Compactor.Request(source, halve, inPlace = true, suffix = "compacted", smallerOnly = true)
        val need = 2 * 4 * 2000L + Compactor.SPARE_BYTES
        val asked = mutableListOf<Pair<File, Long>>()
        // Refused although plenty is free now: the claim decides.
        val refused = assertThrows(ChangeRefused::class.java) {
            Compactor(scratch, 2, claim = { dir, bytes -> asked += dir to bytes; false }).run(request, { ArchiveReader.open(source, "UTF-8")!! }, alive)
        }
        assertEquals(ChangeRefused.Why.DEVICE_FULL, refused.why)
        assertEquals(listOf(source.parentFile!! to need), asked)
        assertArrayEquals(before, source.readBytes())
        asked.clear()
        val made = Compactor(scratch, 2, claim = { dir, bytes -> asked += dir to bytes; true }).run(request, { ArchiveReader.open(source, "UTF-8")!! }, alive)
        assertTrue(made is Compactor.Result.Rebuilt)
        assertEquals(listOf(source.parentFile!! to need), asked)
    }

    @Test
    fun newFilesLeftByRunsThatEndedEarlyAreSweptOnceStale() {
        val source = zip("Swept.cbz", listOf("1.png" to page(PNG)))
        val stale = File(tmp.root, ".Other.cbr.123456789.part").apply { writeBytes(ByteArray(10)) }
        stale.setLastModified(System.currentTimeMillis() - Compactor.STALE_PART_MS - 60_000)
        val fresh = File(tmp.root, ".Other.cbr.987654321.part").apply { writeBytes(ByteArray(10)) }
        val mine = File(tmp.root, ".notes.part").apply { writeBytes(ByteArray(10)) }
        mine.setLastModified(stale.lastModified())
        run(source)
        assertFalse(stale.exists())
        assertTrue(fresh.exists())
        assertTrue(mine.exists())
    }

    @Test
    fun aBookHoldingArchivesIsLeftAlone() {
        val inner = zip("inner.cbz", listOf("1.png" to page(PNG))).readBytes()
        val source = zip("Outer.cbz", listOf("Issue 1.cbz" to inner, "cover.png" to page(PNG)))
        assertEquals(Compactor.Why.NESTED, (run(source) as Compactor.Result.Unchanged).why)
    }

    /** The reader takes no pages from them. */
    @Test
    fun hiddenAndEmptyArchivesInABookDoNotHoldItBack() {
        val source = zip("Odd.cbz", listOf("1.png" to page(PNG), ".extra.zip" to page(9), "empty.zip" to ByteArray(0)))
        val made = run(source, smallerOnly = false) as Compactor.Result.Rebuilt
        assertEquals(listOf(".extra.zip", "1.jxl", "empty.zip"), entries(made.file).map { it.first }.sorted())
        assertEquals(1, made.pageCount)
    }

    @Test
    fun cancelingLeavesTheBookAndNothingElse() {
        val source = zip("Long.cbz", (1..20).map { "$it.png" to page(PNG) })
        val before = source.readBytes()
        val reports = AtomicInteger()
        val progress = object : Compactor.Progress {
            override val alive: Boolean get() = reports.get() < 3

            override fun report(done: Long, total: Long) {
                reports.incrementAndGet()
            }
        }
        val dir = scratch
        val request = Compactor.Request(source, halve, inPlace = true, suffix = "compacted")
        assertThrows(CancellationException::class.java) {
            Compactor(dir, 1).run(request, { ArchiveReader.open(source, "UTF-8")!! }, progress)
        }
        assertArrayEquals(before, source.readBytes())
        assertEquals(listOf("Long.cbz"), tmp.root.list()!!.filter { it.contains("Long") })
        assertTrue(dir.list()!!.isEmpty())
    }

    @Test
    fun cancelingWaitsForThePagesUnderWay() {
        val inside = AtomicInteger()
        val started = java.util.concurrent.CountDownLatch(1)
        val slow: (ByteArray) -> PageWork.Made? = {
            inside.incrementAndGet()
            started.countDown()
            // As libjxl does, it goes on whatever happens.
            val end = System.nanoTime() + 300_000_000
            while (System.nanoTime() < end) Unit
            inside.decrementAndGet()
            halve(it)
        }
        val source = zip("Slow.cbz", (1..6).map { "$it.png" to page(PNG) })
        val progress = object : Compactor.Progress {
            override val alive: Boolean get() = started.count > 0

            override fun report(done: Long, total: Long) = Unit
        }
        val request = Compactor.Request(source, slow, inPlace = true, suffix = "compacted")
        assertThrows(CancellationException::class.java) {
            Compactor(scratch, 2).run(request, { ArchiveReader.open(source, "UTF-8")!! }, progress)
        }
        assertEquals(0, inside.get())
    }

    @Test
    fun noMoreThanTheLimitConvertAtOnce() {
        val inside = AtomicInteger()
        var most = 0
        val slow: (ByteArray) -> PageWork.Made? = {
            val now = inside.incrementAndGet()
            synchronized(this) { most = maxOf(most, now) }
            Thread.sleep(20)
            inside.decrementAndGet()
            halve(it)
        }
        val source = zip("Many.cbz", (1..12).map { "$it.png" to page(PNG) })
        val request = Compactor.Request(source, slow, inPlace = false, suffix = "compacted")
        val result = Compactor(scratch, 4, limit = { 2 }).run(request, { ArchiveReader.open(source, "UTF-8")!! }, alive)
        assertTrue(result is Compactor.Result.Rebuilt)
        assertTrue("at most 2 at once, saw $most", most in 1..2)
    }

    @Test
    fun noMoreConvertAtOnceThanTheMemoryHolds() {
        val inside = AtomicInteger()
        var most = 0
        val slow: (ByteArray) -> PageWork.Made? = {
            val now = inside.incrementAndGet()
            synchronized(this) { most = maxOf(most, now) }
            Thread.sleep(20)
            inside.decrementAndGet()
            halve(it)
        }
        val source = zip("Big.cbz", (1..8).map { "$it.png" to page(PNG) })
        val request = Compactor.Request(source, slow, inPlace = false, suffix = "compacted", cost = { 6000L })
        val result = Compactor(scratch, 4, memory = 10_000).run(request, { ArchiveReader.open(source, "UTF-8")!! }, alive)
        assertTrue(result is Compactor.Result.Rebuilt)
        assertEquals(1, most)
        // A page whose need is unknown, or beyond the memory, converts alone.
        val alone = Compactor.Request(source, halve, inPlace = false, suffix = "compacted", cost = { Long.MAX_VALUE })
        assertTrue(Compactor(scratch, 4, memory = 10_000).run(alone, { ArchiveReader.open(source, "UTF-8")!! }, alive) is Compactor.Result.Rebuilt)
    }

    /** A folder of loose [images] in the temporary folder. */
    private fun folder(name: String, images: List<Pair<String, ByteArray>>): File {
        val dir = File(tmp.root, name).apply { mkdirs() }
        for ((n, data) in images) File(dir, n).writeBytes(data)
        return dir
    }

    private val loose = listOf("10.png" to page(PNG), "2.jpg" to page(JPG), "1.jpg" to page(JPG, 1500))

    private fun pack(
        dir: File,
        convert: ((ByteArray) -> PageWork.Made?)?,
        target: File,
        progress: Compactor.Progress = alive,
        work: File = scratch,
        replace: Boolean = false,
        free: (File) -> Long = { it.usableSpace }
    ): Compactor.Result {
        val images = PackFolders.of(dir).images
        val request = Compactor.Request(dir, convert, inPlace = false, suffix = "", target = target, replace = replace, always = true, smallerOnly = false)
        return Compactor(work, 2, free = free).run(request, { FolderReader(images) }, progress)
    }

    @Test
    fun aFolderPacksIntoAStoredCbzOfItsImagesAsTheyAre() {
        val dir = folder("Loose", loose)
        File(dir, "1.jpg").setLastModified(1_700_000_000_000)
        File(dir, "2.jpg").setLastModified(1_700_000_100_000)
        File(dir, "10.png").setLastModified(1_600_000_000_000)
        val work = scratch
        val result = pack(dir, null, File(tmp.root, "Loose.cbz"), work = work) as Compactor.Result.Rebuilt
        assertEquals(File(tmp.root, "Loose.cbz"), result.file)
        val out = entries(result.file)
        assertEquals(listOf("1.jpg", "2.jpg", "10.png"), out.map { it.first })
        for ((name, data) in out) assertArrayEquals(File(dir, name).readBytes(), data)
        ZipFile(result.file).use { z -> assertTrue(z.entries().toList().all { it.method == ZipEntry.STORED }) }
        assertEquals(loose.sumOf { it.second.size.toLong() }, result.before)
        assertEquals(result.file.length(), result.after)
        assertArrayEquals(intArrayOf(0, 1, 2), result.moves)
        assertEquals(3, result.pageCount)
        // Dated as its newest image; the folder itself is left for the caller.
        assertEquals(1_700_000_100_000 / 2000, result.file.lastModified() / 2000)
        assertEquals(setOf("1.jpg", "2.jpg", "10.png"), dir.list()!!.toSet())
        // Images kept as they are go in from where they are: nothing was written aside.
        assertTrue(work.list()!!.isEmpty())
    }

    @Test
    fun aFolderPacksCompactedWithItsPagesMadeAnew() {
        val dir = folder("Loose", loose)
        val result = pack(dir, halve, File(tmp.root, "Loose.cbz")) as Compactor.Result.Rebuilt
        val out = entries(result.file)
        assertEquals(listOf("1.jpg", "2.jpg", "10.jxl"), out.map { it.first })
        assertEquals(200, out[2].second.size)
        assertArrayEquals(page(JPG, 1500), out[0].second)
        assertTrue(result.before > result.after)
    }

    @Test
    fun aGivenTargetIsReplaced() {
        val dir = folder("Loose", loose)
        val target = File(tmp.root, "Loose.cbz").apply { writeText("old") }
        val result = pack(dir, null, target, replace = true) as Compactor.Result.Rebuilt
        assertEquals(target, result.file)
        assertEquals(3, entries(target).size)
        assertEquals(listOf("Loose", "Loose.cbz"), tmp.root.list()!!.filter { it.startsWith("Loose") }.sorted())
    }

    @Test
    fun aFolderGivenTakesTheNewFileAndItsName() {
        val book = zip("Book.cbz", listOf("1.png" to page(PNG_FILL.toInt())))
        val made = tmp.newFolder("made")
        val before = tmp.root.list()!!.toSet()
        val request = Compactor.Request(book, halve, inPlace = false, suffix = "compacted", folder = made)
        val result = Compactor(scratch, 1).run(request, { ArchiveReader.open(book, "UTF-8")!! }, alive) as Compactor.Result.Rebuilt
        // Not "(compacted)": the name is free there.
        assertEquals(File(made, "Book.cbz"), result.file)
        assertEquals(listOf("Book.cbz"), made.list()!!.toList())
        assertEquals(setOf("Book.cbz"), before.filter { it.startsWith("Book") }.toSet())
        assertEquals(listOf("1.png"), entries(book).map { it.first })
    }

    @Test
    fun aFileAtTheTargetSinceIsNeverReplaced() {
        val dir = folder("Loose", loose)
        val target = File(tmp.root, "Loose.cbz")
        // Another app writes the name while the folder is packed.
        val racing: (ByteArray) -> PageWork.Made? = { if (!target.exists()) target.writeText("theirs"); null }
        assertThrows(java.nio.file.FileAlreadyExistsException::class.java) { pack(dir, racing, target) }
        assertEquals("theirs", target.readText())
        assertEquals(listOf("Loose", "Loose.cbz"), tmp.root.list()!!.filter { it.startsWith("Loose") }.sorted())
        assertEquals(3, dir.list()!!.size)
    }

    @Test
    fun cancelingPackingLeavesTheFolderAndNoFile() {
        val dir = folder("Long", (1..20).map { "$it.png" to page(PNG) })
        val reports = AtomicInteger()
        val progress = object : Compactor.Progress {
            override val alive: Boolean get() = reports.get() < 3

            override fun report(done: Long, total: Long) {
                reports.incrementAndGet()
            }
        }
        assertThrows(CancellationException::class.java) { pack(dir, halve, File(tmp.root, "Long.cbz"), progress) }
        assertEquals(20, dir.list()!!.size)
        assertEquals(listOf("Long"), tmp.root.list()!!.filter { it.contains("Long") })
    }

    @Test
    fun anImageChangedWhilePackedFailsTheCheck() {
        val dir = folder("Loose", loose)
        val images = PackFolders.of(dir).images
        // The image changes after it was read, before it is packed.
        val changing: (ByteArray) -> PageWork.Made? = { bytes ->
            if (bytes[0] == JPG.toByte() && bytes.size == 1500) File(dir, "1.jpg").writeBytes(page(JPG + 1, 1500))
            null
        }
        val request = Compactor.Request(dir, changing, inPlace = false, suffix = "", target = File(tmp.root, "Loose.cbz"), always = true, smallerOnly = false)
        assertThrows(java.io.IOException::class.java) { Compactor(scratch, 1).run(request, { FolderReader(images) }, alive) }
        assertFalse(File(tmp.root, "Loose.cbz").exists())
    }

    @Test
    fun anImageChangedAfterItsCrcWasReadFailsTheCheck() {
        val dir = folder("Loose", loose)
        val reports = AtomicInteger()
        // Kept as it is, the image is read for its CRC, then again as it is packed.
        val changing = object : Compactor.Progress {
            override val alive get() = true

            override fun report(done: Long, total: Long) {
                if (reports.incrementAndGet() == 1) File(dir, "1.jpg").writeBytes(page(JPG + 1, 1500))
            }
        }
        assertThrows(java.io.IOException::class.java) { pack(dir, null, File(tmp.root, "Loose.cbz"), changing) }
        assertFalse(File(tmp.root, "Loose.cbz").exists())
    }

    @Test
    fun packingAsTheyAreNeedsRoomForTheNewFileAlone() {
        val dir = folder("Loose", loose)
        val need = loose.sumOf { it.second.size.toLong() } + Compactor.SPARE_BYTES
        val refused = assertThrows(ChangeRefused::class.java) { pack(dir, null, File(tmp.root, "Loose.cbz"), free = { need - 1 }) }
        assertEquals(ChangeRefused.Why.DEVICE_FULL, refused.why)
        assertTrue(pack(dir, null, File(tmp.root, "Loose.cbz"), free = { need + 64 * 1024 }) is Compactor.Result.Rebuilt)
        // Made anew, pages take pieces beside the new file.
        assertThrows(ChangeRefused::class.java) { pack(dir, halve, File(tmp.root, "Again.cbz"), free = { need }) }
    }

    @Test
    fun theMeterHearsEachPageConvertedWhatWasReadAndWhatWasWritten() {
        val source = zip("Book.cbz", book)
        val pages = ArrayList<Int>()
        var read = 0L
        var written = 0L
        val meter = object : Compactor.Meter {
            override fun page(bytes: ByteArray, seconds: Double) = synchronized(pages) { pages += bytes.size }

            override fun read(bytes: Long, seconds: Double) {
                read += bytes
            }

            override fun written(bytes: Long, seconds: Double) {
                written += bytes
            }
        }
        val slow: (ByteArray) -> PageWork.Made? = { bytes ->
            Thread.sleep(20)
            halve(bytes)
        }
        val request = Compactor.Request(source, slow, inPlace = false, suffix = "compacted", meter = meter)
        val result = Compactor(scratch, 2).run(request, { ArchiveReader.open(source, "UTF-8")!! }, alive) as Compactor.Result.Rebuilt
        // The three pages, each once; the litter is never read.
        assertEquals(listOf(2000, 2000, 2000), pages)
        assertEquals(book.take(4).sumOf { it.second.size.toLong() }, read)
        assertEquals(result.file.length(), written)
    }

    @Test
    fun pagesConvertingSideBySideShareTheirWallTime() {
        val source = zip("Book.cbz", List(8) { "Book/$it.png" to page(PNG) })
        val charged = ArrayList<Double>()
        val meter = object : Compactor.Meter {
            override fun page(bytes: ByteArray, seconds: Double) = synchronized(charged) { charged += seconds }
        }
        val slow: (ByteArray) -> PageWork.Made? = { bytes ->
            Thread.sleep(100)
            halve(bytes)
        }
        val request = Compactor.Request(source, slow, inPlace = false, suffix = "compacted", meter = meter)
        val began = System.nanoTime()
        Compactor(scratch, 4).run(request, { ArchiveReader.open(source, "UTF-8")!! }, alive)
        val wall = (System.nanoTime() - began) / 1e9
        assertEquals(8, charged.size)
        // Four at a time: about a quarter of each page's 0.1 s, never more than the run took.
        assertTrue("${charged.sum()} of $wall", charged.sum() < wall)
        assertTrue("${charged.sum()}", charged.sum() > 0.15)
    }

    private companion object {
        const val PNG = 0x50
        const val JPG = 0x4A
        val PNG_FILL = PNG.toByte()
    }
}
