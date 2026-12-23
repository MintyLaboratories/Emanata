package minty.emanata.reader

import minty.emanata.reader.Fixtures.entry
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import kotlin.random.Random
import org.junit.Assert.assertThrows

class ArchiveSourceTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun open(file: File): ArchiveSource =
        ArchiveSource(ArchiveReader.open(file, "UTF-8") ?: error("not an archive: $file"))

    private fun ArchiveSource.text(index: Int) = readPage(index) { String(it.readBytes()) }

    @Test
    fun aProgressiveJpegReadForItsSidesMakesThemDear() {
        val f = Fixtures.zip(
            File(tmp.root, "book.cbz"),
            entry("p1.jpg", TestImages.jpegHead(600, 900)), entry("p2.jpg", TestImages.jpegHead(600, 900, sof = 0xC2))
        )
        open(f).use { src ->
            assertFalse(src.dearSides)
            src.sides(0)
            assertFalse(src.dearSides)
            src.sides(1)
            assertTrue(src.dearSides)
            assertTrue(GuardedSource(src).dearSides)
        }
    }

    @Test
    fun imagesOnlyInNaturalOrder() {
        val f = Fixtures.zip(
            File(tmp.root, "book.cbz"),
            entry("p10.jpg"), entry("p2.png"), entry("notes.txt"), entry("p1.webp"), entry("ComicInfo.xml")
        )
        open(f).use { src ->
            assertEquals(listOf("p1.webp", "p2.png", "p10.jpg"), src.pagePaths)
            assertEquals("p2.png", src.text(1))
        }
    }

    @Test
    fun subfoldersKeepFolderThenFileOrder() {
        val f = Fixtures.zip(
            File(tmp.root, "book.cbz"),
            entry("Book/ch2/01.jpg"), entry("Book/ch1 extra/01.jpg"), entry("Book/ch10/01.jpg"),
            entry("Book/ch1/10.jpg"), entry("Book/ch1/02.jpg"), entry("Book/cover.jpg")
        )
        open(f).use { src ->
            assertEquals(
                listOf(
                    "Book/ch1/02.jpg", "Book/ch1/10.jpg", "Book/ch1 extra/01.jpg",
                    "Book/ch2/01.jpg", "Book/ch10/01.jpg", "Book/cover.jpg"
                ),
                src.pagePaths
            )
        }
    }

    @Test
    fun cheapComicInfoOnlyAheadOfTheFirstPageInSolidArchives() {
        val info = entry("ComicInfo.xml", "<ComicInfo><Year>2004</Year></ComicInfo>".toByteArray())
        // Solid rar: stored after the pages, so reading it would unpack them first.
        val after = File(tmp.root, "after.cbr").apply { writeBytes(Fixtures.rar5Bytes(entry("01.jpg"), entry("02.jpg"), info, solid = true)) }
        open(after).use { src ->
            assertNull(src.comicInfo(cheapOnly = true))
            assertTrue(src.comicInfoCostly())
            assertEquals(2004, src.comicInfo()?.year)
        }
        val before = File(tmp.root, "before.cbr").apply { writeBytes(Fixtures.rar5Bytes(info, entry("01.jpg"), entry("02.jpg"), solid = true)) }
        open(before).use {
            assertEquals(2004, it.comicInfo(cheapOnly = true)?.year)
            assertFalse(it.comicInfoCostly())
        }
        // The ComicBook.xml, read for the fields the ComicInfo.xml lacks, counts too.
        val series = entry("ComicBook.xml", "<ComicBook><Series>Sample</Series></ComicBook>".toByteArray())
        val split = File(tmp.root, "split.cbr").apply { writeBytes(Fixtures.rar5Bytes(info, entry("01.jpg"), entry("02.jpg"), series, solid = true)) }
        open(split).use {
            assertEquals(2004, it.comicInfo(cheapOnly = true)?.year)
            assertNull(it.comicInfo(cheapOnly = true)?.series)
            assertTrue(it.comicInfoCostly())
            assertFalse(it.comicInfoCostly(ownOnly = true))
            assertEquals("Sample", it.comicInfo()?.series)
        }
        val both = File(tmp.root, "both.cbr").apply { writeBytes(Fixtures.rar5Bytes(info, series, entry("01.jpg"), entry("02.jpg"), solid = true)) }
        open(both).use {
            assertEquals("Sample", it.comicInfo(cheapOnly = true)?.series)
            assertFalse(it.comicInfoCostly())
        }
        // Zip, and 7z made of a block per entry, read any entry directly.
        val separate = Fixtures.sevenZip(File(tmp.root, "after.cb7"), entry("01.jpg"), entry("02.jpg"), info)
        open(separate).use {
            assertEquals(2004, it.comicInfo(cheapOnly = true)?.year)
            assertFalse(it.comicInfoCostly())
        }
        val zip = Fixtures.zip(File(tmp.root, "book.cbz"), entry("01.jpg"), info)
        open(zip).use {
            assertEquals(2004, it.comicInfo(cheapOnly = true)?.year)
            assertFalse(it.comicInfoCostly())
        }
    }

    @Test
    fun zipNamedCbrOpensAsZip() {
        val f = Fixtures.zip(File(tmp.root, "book.cbr"), entry("001.jpg"), entry("002.jpg"))
        assertTrue(ArchiveReader.open(f, "UTF-8") is ZipReader)
        open(f).use { assertEquals(2, it.pageCount) }
    }

    @Test
    fun sevenZipPages() {
        val f = Fixtures.sevenZip(File(tmp.root, "book.cb7"), entry("b/2.jpg"), entry("a/1.jpg"), entry("a/x.txt"))
        open(f).use { src ->
            assertEquals(listOf("a/1.jpg", "b/2.jpg"), src.pagePaths)
            assertEquals("b/2.jpg", src.text(1))
        }
    }

    @Test
    fun tarPages() {
        val f = Fixtures.tar(
            File(tmp.root, "book.cbt"),
            entry("b/2.jpg"), entry("a/10.jpg"), entry("a/9.jpg"), entry("._a.jpg"), entry("a/x.txt")
        )
        assertTrue(ArchiveReader.open(f, "UTF-8") is TarReader)
        open(f).use { src ->
            assertEquals(listOf("a/9.jpg", "a/10.jpg", "b/2.jpg"), src.pagePaths)
            // Random access: a later page, then an earlier one.
            assertEquals("b/2.jpg", src.text(2))
            assertEquals("a/9.jpg", src.text(0))
        }
    }

    @Test
    fun preposixTarOpensByExtension() {
        val f = File(tmp.root, "old.cbt").apply { writeBytes(Fixtures.tarBytes(entry("1.jpg"), entry("2.jpg"), posix = false)) }
        open(f).use { src ->
            assertEquals(listOf("1.jpg", "2.jpg"), src.pagePaths)
            assertEquals("2.jpg", src.text(1))
        }
    }

    @Test
    fun nonArchiveHasNoReader() {
        val f = File(tmp.root, "book.cbz").apply { writeText("plain text") }
        assertNull(ArchiveReader.open(f, "UTF-8", ArchiveKind.sniff(f)))
    }

    @Test
    fun pageSizeReadsOnlyTheHeader() {
        // A frame header for 1300 x 2000, then bytes no decoder would take.
        val header = byteArrayOf(-1, -40, -1, -64, 0, 17, 8, 0x07, -48, 0x05, 0x14, 3) + ByteArray(9)
        val f = Fixtures.zip(File(tmp.root, "book.cbz"), entry("01.jpg", header + ByteArray(200_000) { 7 }))
        open(f).use { src -> assertEquals(listOf(1300, 2000), src.pageSize(0)?.toList()) }
    }

    @Test
    fun pageHeadIsTheStartOfThePageInEveryArchive() {
        val random = Random(5)
        // Longer than a head, as long as one, shorter, compressible.
        val head = ImageHeaders.PREFIX_BYTES
        val pages = arrayOf(
            entry("01.jpg", random.nextBytes(200_000)), entry("02.jpg", random.nextBytes(head)), entry("03.jpg", random.nextBytes(100)),
            entry("04.jpg", ByteArray(300_000) { (it / 1000).toByte() })
        )
        val files = listOf(
            Fixtures.zip(File(tmp.root, "a.cbz"), *pages),
            File(tmp.root, "b.cbr").apply { writeBytes(Fixtures.rar4Bytes(*pages)) },
            File(tmp.root, "c.cbr").apply { writeBytes(Fixtures.rar5Bytes(*pages)) },
            Fixtures.sevenZip(File(tmp.root, "d.cb7"), *pages),
            Fixtures.tar(File(tmp.root, "e.cbt"), *pages)
        )
        for (f in files) open(f).use { src ->
            for (i in pages.indices) {
                assertArrayEquals("${f.name} page $i", pages[i].second.copyOf(minOf(head, pages[i].second.size)), src.pageHead(i))
                // Read whole after its head alone was.
                assertArrayEquals("${f.name} page $i whole", pages[i].second, src.pageBytes(i))
            }
            assertNull(src.pageHead(pages.size))
        }
    }

    @Test
    fun aPageThatDoesNotReadHasNoHead() {
        val f = Fixtures.zip(File(tmp.root, "book.cbz"), entry("01.jpg"))
        val src = open(f)
        src.close()
        assertNull(src.pageHead(0))
    }

    @Test
    fun pageSizeReadsOnPastALargeHeaderSegment() {
        // A 20 KiB application segment before the frame header: past the first read.
        val app = byteArrayOf(-1, -30, 0x50, 0x00) + ByteArray(0x5000 - 2)
        val frame = byteArrayOf(-1, -64, 0, 17, 8, 0x07, -48, 0x05, 0x14, 3) + ByteArray(9)
        val jpeg = byteArrayOf(-1, -40) + app + frame + ByteArray(1000)
        val f = Fixtures.zip(File(tmp.root, "book.cbz"), entry("01.jpg", jpeg))
        open(f).use { src -> assertEquals(listOf(1300, 2000), src.pageSize(0)?.toList()) }
    }

    @Test
    fun aSolidInnerArchiveClosedForRoomStillMakesSizesCostly() {
        val solid = Fixtures.rar5Bytes(entry("01.jpg"), entry("02.jpg"), solid = true)
        val plain = { name: String -> Fixtures.zip(File(tmp.root, name), entry("01.jpg"), entry("02.jpg")).readBytes() }
        val outer = Fixtures.zip(
            File(tmp.root, "set.cbz"),
            "a.cbr" to solid, "b.cbz" to plain("b.cbz"), "c.cbz" to plain("c.cbz")
        )
        val cache = tmp.newFolder("nested")
        ArchiveSource(ZipReader(outer, "UTF-8"), NestedArchives.keyOf(outer), NestedArchives(cache, "UTF-8"), maxOpenInner = 1).use { src ->
            assertEquals(6, src.pageCount)
            assertFalse(src.cheapSizes)
        }
        val zips = Fixtures.zip(File(tmp.root, "zips.cbz"), "b.cbz" to plain("b.cbz"), "c.cbz" to plain("c.cbz"))
        ArchiveSource(ZipReader(zips, "UTF-8"), NestedArchives.keyOf(zips), NestedArchives(tmp.newFolder("nested2"), "UTF-8"), maxOpenInner = 1).use {
            assertTrue(it.cheapSizes)
        }
    }

    @Test
    fun sevenZipWithABlockPerEntryReadsAnyEntryDirectly() {
        val f = Fixtures.sevenZip(File(tmp.root, "book.cb7"), entry("01.jpg"), entry("02.jpg"), entry("empty.txt", ByteArray(0)))
        SevenZipReader(f).use { assertTrue(it.randomAccess) }
        assertTrue(SevenZipReader.separateBlocks("Archive with packed streams starting at offset 32, 2 pack sizes, 2 CRCs, 2 folders, 3 files and ...", 2))
        assertFalse(SevenZipReader.separateBlocks("Archive with packed streams starting at offset 32, 1 pack sizes, 1 CRCs, 1 folders, 3 files and ...", 2))
        assertFalse("unreadable means solid", SevenZipReader.separateBlocks("something else", 2))
    }

    @Test
    fun aCheapComicInfoIsReadOnce() {
        val book = Fixtures.zip(File(tmp.root, "info.cbz"), Fixtures.entry("1.png"), Fixtures.entry("ComicInfo.xml", "<ComicInfo><Year>2004</Year></ComicInfo>".toByteArray()))
        val inner = ArchiveReader.open(book, "UTF-8")!!
        var reads = 0
        val counting = object : ArchiveReader by inner {
            override fun <T> read(entry: ArchiveEntry, block: (java.io.InputStream) -> T): T {
                reads++
                return inner.read(entry, block)
            }

            override fun atHand(entry: ArchiveEntry): Boolean = false
        }
        ArchiveSource(counting).use { src ->
            assertFalse(src.comicInfoAtHand())
            repeat(3) { assertEquals(2004, src.comicInfo(cheapOnly = true)?.year) }
            assertTrue("once read", src.comicInfoAtHand())
        }
        assertEquals(1, reads)
    }

    @Test
    fun aComicInfoIsAtHandInALocalBookAndWhereThereIsNone() {
        val page = entry("1.png")
        val info = entry("ComicInfo.xml", "<ComicInfo><Year>2004</Year></ComicInfo>".toByteArray())
        val books = listOf(
            Fixtures.zip(File(tmp.root, "a.cbz"), page, info),
            Fixtures.sevenZip(File(tmp.root, "a.cb7"), page, info),
            Fixtures.tar(File(tmp.root, "a.cbt"), page, info),
            File(tmp.root, "a.cbr").apply { writeBytes(Fixtures.rar5Bytes(page, info)) }
        )
        for (book in books) open(book).use { assertTrue(book.name, it.comicInfoAtHand()) }
        val bare = ArchiveReader.open(Fixtures.zip(File(tmp.root, "bare.cbz"), page), "UTF-8")!!
        val far = object : ArchiveReader by bare {
            override fun atHand(entry: ArchiveEntry): Boolean = false
        }
        ArchiveSource(far).use { assertTrue(it.comicInfoAtHand()) }
    }

    @Test
    fun sidesOfAPageWhoseBytesDoNotReadFailRatherThanTellNothing() {
        val book = Fixtures.zip(File(tmp.root, "gone.cbz"), Fixtures.entry("1.jpg", ByteArray(20)))
        var gone = false
        val inner = ArchiveReader.open(book, "UTF-8")!!
        val dropping = object : ArchiveReader by inner {
            override fun <T> read(entry: ArchiveEntry, block: (java.io.InputStream) -> T): T =
                if (gone) throw IOException("synthetic: the share is gone") else inner.read(entry, block)

            override fun readWhole(entry: ArchiveEntry): ByteArray? = null
        }
        ArchiveSource(dropping).use { src ->
            assertNull("no image", src.sides(0))
            gone = true
            assertThrows(IOException::class.java) { src.sides(0) }
        }
    }

    /** A zip of [entries], those with a method but the usual ones stored by it, as BZIP2 (12). */
    private fun zipOf(name: String, vararg entries: Pair<String, Int>): File {
        val f = File(tmp.root, name)
        ZipArchiveOutputStream(f).use { zip ->
            for ((i, entry) in entries.withIndex()) {
                val (path, method) = entry
                val content = "$path $i".toByteArray()
                val e = ZipArchiveEntry(path).apply { this.method = method }
                if (method == BZIP2) {
                    val packed = ByteArrayOutputStream().also { out -> BZip2CompressorOutputStream(out).use { it.write(content) } }.toByteArray()
                    e.size = content.size.toLong()
                    e.compressedSize = packed.size.toLong()
                    e.crc = CRC32().apply { update(content) }.value
                    zip.addRawArchiveEntry(e, packed.inputStream())
                } else {
                    zip.putArchiveEntry(e)
                    zip.write(content)
                    zip.closeArchiveEntry()
                }
            }
        }
        return f
    }

    @Test
    fun zipsThePlatformRefusesForOneEntryOpen() {
        val deflated = ZipEntry.DEFLATED
        val zips = listOf(
            zipOf("bzip2.cbz", "1.jpg" to deflated, "2.jpg" to BZIP2, "3.jpg" to deflated),
            zipOf("twice.cbz", "1.jpg" to deflated, "2.jpg" to deflated, "2.jpg" to deflated),
            zipOf("paths.cbz", "../1.jpg" to deflated, "/2.jpg" to deflated, "3.jpg" to deflated)
        )
        for (f in zips) open(f).use { src ->
            assertEquals(f.name, 3, src.pageCount)
            assertEquals(f.name, setOf("0", "1", "2"), (0 until 3).map { src.text(it).substringAfterLast(' ') }.toSet())
        }
    }

    @Test
    fun aZipWithAnEncryptedEntryDoesNotOpen() {
        val f = zipOf("locked.cbz", "1.jpg" to ZipEntry.DEFLATED, "2.jpg" to ZipEntry.DEFLATED)
        val bytes = f.readBytes()
        val name = String(bytes, Charsets.ISO_8859_1)
        // The flags of the last entry, in its local header and in the directory.
        bytes[name.lastIndexOf("PK\u0003\u0004") + 6] = 1
        bytes[name.lastIndexOf("PK\u0001\u0002") + 8] = 1
        f.writeBytes(bytes)
        assertThrows(IOException::class.java) { ArchiveReader.open(f, "UTF-8") }
    }

    @Test
    fun aHardLinkInATarReadsAsTheFileItNames() {
        val f = File(tmp.root, "linked.cbt")
        TarArchiveOutputStream(f.outputStream()).use { tar ->
            for (n in 1..4) {
                val link = n == 3
                val content = "page $n".toByteArray()
                val e = if (link) TarArchiveEntry("./00$n.jpg", TarConstants.LF_LINK).apply { linkName = "./002.jpg" }
                else TarArchiveEntry("./00$n.jpg").apply { size = content.size.toLong() }
                tar.putArchiveEntry(e)
                if (!link) tar.write(content)
                tar.closeArchiveEntry()
            }
        }
        for (charset in listOf("UTF-8", NameCharset.AUTO)) {
            ArchiveSource(ArchiveReader.open(f, charset)!!).use { src ->
                assertEquals(listOf("page 1", "page 2", "page 2", "page 4"), (0 until src.pageCount).map { src.text(it) })
                assertEquals(listOf(6L, 6L, 6L, 6L), src.archiveEntries().map { it.size })
            }
        }
    }

    @Test
    fun aSymbolicLinkInATarReadsAsTheFileItLeadsTo() {
        val f = File(tmp.root, "symbolic.cbt")
        TarArchiveOutputStream(f.outputStream()).use { tar ->
            fun link(name: String, to: String) {
                tar.putArchiveEntry(TarArchiveEntry(name, TarConstants.LF_SYMLINK).apply { linkName = to })
                tar.closeArchiveEntry()
            }
            // To a file stored later, through another link, and nowhere: out of the archive and in a circle.
            link("./b/001.jpg", "../a/002.jpg")
            link("./b/002.jpg", "001.jpg")
            link("./b/003.jpg", "../../a/002.jpg")
            link("./b/004.jpg", "004.jpg")
            tar.putArchiveEntry(TarArchiveEntry("./a/002.jpg").apply { size = 6 })
            tar.write("page 2".toByteArray())
            tar.closeArchiveEntry()
        }
        for (charset in listOf("UTF-8", NameCharset.AUTO)) {
            ArchiveReader.open(f, charset)!!.use { reader ->
                val texts = reader.entries.associate { e -> e.path.takeLast(9) to reader.read(e) { String(it.readBytes()) } }
                assertEquals(mapOf("b/001.jpg" to "page 2", "b/002.jpg" to "page 2", "b/003.jpg" to "", "b/004.jpg" to "", "a/002.jpg" to "page 2"), texts)
            }
        }
    }

    private companion object {
        const val BZIP2 = 12
    }
}
