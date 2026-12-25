package minty.emanata.ui

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import minty.emanata.compact.Compactor
import minty.emanata.compact.OutputMarks
import minty.emanata.compact.PageWork
import minty.emanata.data.BookIds
import minty.emanata.data.Bookmark
import minty.emanata.data.HistoryItem
import minty.emanata.data.Library
import minty.emanata.data.Prefs
import minty.emanata.files.ConvertRates
import minty.emanata.files.FileProblem
import minty.emanata.files.FileWork
import minty.emanata.reader.ArchiveReader
import minty.emanata.reader.ComicInfo
import minty.emanata.reader.Fixtures
import minty.emanata.reader.Fixtures.entry
import minty.emanata.reader.Rar5Headers
import minty.emanata.testing.FakeImages
import minty.emanata.testing.FakeJxl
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
import java.io.File
import java.nio.channels.FileChannel
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** Repack as CBZ as queued, and the marks every rebuild leaves on its new file. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class FileJobsRepackTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var library: Library
    private lateinit var prefs: Prefs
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
        prefs = Prefs(context)
        jobs = FileJobs(context, library, prefs) { PageWork(jxl, FakeImages()) }
    }

    /** A JPEG as far as its first bytes tell, that the fake transcode shrinks. */
    private fun jpeg(n: Int) = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), n.toByte()) + ByteArray(3000) { (it % 40 + n).toByte() }

    private val info = entry("ComicInfo.xml", "<ComicInfo><Title>Sample</Title></ComicInfo>".toByteArray())
    private val files = arrayOf(entry("01.jpg", jpeg(1)), entry("02.jpg", jpeg(2)), entry("10.jpg", jpeg(3)), info, entry("Thumbs.db", ByteArray(40) { 9 }))

    private fun run(book: File, how: FileJobs.Rebuild, inPlace: Boolean, skipHidden: Boolean = false, p: FileWork.Progress = Going): FileWork.Outcome =
        jobs.rebuild(listOf(book.absolutePath), how, inPlace, skipHidden, jobs.look(listOf(book.absolutePath)), p)

    /** Runs [then] once, as the new file is written: the book's pages were read and its file closed. */
    private fun onWriting(then: () -> Unit) = object : FileWork.Progress by Going {
        private var ran = false

        override fun report(done: Long, total: Long) {
            if (ran || done <= total * Compactor.CONVERT_SHARE / 100) return
            ran = true
            then()
        }
    }

    /** Another app writes the book anew, or deletes it, after its pages were read. */
    @Test
    fun aBookReplacedOrDeletedWhileItIsRebuiltInPlaceStaysSo() {
        val newer = Fixtures.rar5Bytes(*(1..6).map { entry("$it.jpg", jpeg(it)) }.toTypedArray())
        fun stored(file: File) = ZipOutputStream(file.outputStream()).use { zip ->
            for (i in 1..3) {
                val data = jpeg(i)
                zip.putNextEntry(
                    ZipEntry("$i.jpg").apply {
                        method = ZipEntry.STORED
                        size = data.size.toLong()
                        crc = CRC32().apply { update(data) }.value
                    }
                )
                zip.write(data)
                zip.closeEntry()
            }
        }
        for ((name, how) in listOf("Book.cbz" to FileJobs.Rebuild.COMPACT, "Book.cbr" to FileJobs.Rebuild.COMPACT, "Book.cbr" to FileJobs.Rebuild.REPACK)) {
            for (deleted in listOf(false, true)) {
                val case = "$name $how deleted=$deleted"
                val dir = tmp.newFolder()
                val book = File(dir, name).apply { if (name.endsWith("z")) stored(this) else writeBytes(Fixtures.rar5Bytes(*files, solid = true)) }
                val old = ref(book)
                library.setFavorite(old, true)
                val outcome = run(book, how, inPlace = true, p = onWriting { if (deleted) assertTrue(book.delete()) else book.writeBytes(newer) })
                assertTrue("$case: $outcome", outcome is FileWork.Outcome.Failed)
                val error = (outcome as FileWork.Outcome.Failed).error as FileProblem
                assertEquals(case, if (deleted) FileProblem.Kind.GONE else FileProblem.Kind.ALTERED, error.kind)
                assertTrue(case, outcome.gone.isEmpty())
                assertEquals(case, if (deleted) emptyList() else listOf(name), dir.list()!!.toList())
                if (!deleted) assertArrayEquals(case, newer, book.readBytes())
                assertTrue(case, library.isFavorite(old.id))
                assertTrue(case, jobs.handovers.entries().isEmpty())
            }
        }
    }

    /** The new book beside it could be part old, part new; one deleted meanwhile lives on in its new book. */
    @Test
    fun aBookWrittenOverWhileItIsRebuiltBesideItselfMakesNoOther() {
        for (deleted in listOf(false, true)) {
            val dir = tmp.newFolder()
            val book = File(dir, "Book.cbr").apply { writeBytes(Fixtures.rar5Bytes(*files, solid = true)) }
            val old = ref(book)
            library.setFavorite(old, true)
            val outcome = run(book, FileJobs.Rebuild.REPACK, inPlace = false, p = onWriting { if (deleted) assertTrue(book.delete()) else book.writeBytes(Fixtures.rar5Bytes(*files.copyOf(2).requireNoNulls())) })
            assertEquals(listOf(if (deleted) "Book.cbz" else "Book.cbr"), dir.list()!!.toList())
            if (deleted) {
                assertTrue("$outcome", outcome is FileWork.Outcome.Done)
            } else {
                assertEquals(FileProblem.Kind.ALTERED, ((outcome as FileWork.Outcome.Failed).error as FileProblem).kind)
                assertTrue(library.isFavorite(old.id))
            }
        }
    }

    private fun entries(zip: File): List<Pair<String, ByteArray>> = ZipFile(zip).use { z ->
        z.entries().toList().map { e ->
            assertEquals(ZipEntry.STORED, e.method)
            e.name to z.getInputStream(e).readBytes()
        }
    }

    private fun assertRepackedVerbatim(cbz: File) {
        val got = entries(cbz)
        // Every page as it was, in natural order, OS junk left out; the ComicInfo.xml last, saying what the book holds.
        assertEquals(listOf("01.jpg", "02.jpg", "10.jpg", "ComicInfo.xml"), got.map { it.first })
        for ((name, bytes) in got.dropLast(1)) assertArrayEquals(name, files.first { it.first == name }.second, bytes)
        assertEquals(
            "<ComicInfo><Title>Sample</Title><PageCount>3</PageCount><Pages>" +
                (0..2).joinToString("") { "<Page Image=\"$it\" ImageSize=\"3004\" Key=\"${listOf("01", "02", "10")[it]}.jpg\" />" } + "</Pages></ComicInfo>",
            String(got.last().second)
        )
        assertTrue(OutputMarks.verified(cbz, BookIds.xxh3).repacked)
    }

    @Test
    fun aSolidRarRepacksBesideItsBookByteForByte() {
        val book = File(tmp.root, "Book.cbr").apply { writeBytes(Fixtures.rar5Bytes(*files, solid = true)) }
        val outcome = run(book, FileJobs.Rebuild.REPACK, inPlace = false) as FileWork.Outcome.Done
        val cbz = File(tmp.root, "Book.cbz")
        assertEquals(cbz.absolutePath, outcome.path)
        assertTrue(book.exists())
        assertTrue(outcome.gone.isEmpty())
        assertRepackedVerbatim(cbz)
    }

    @Test
    fun aSolidRar5RepacksInPlaceAndItsDataFollows() {
        val book = File(tmp.root, "Book.cbr").apply { writeBytes(Fixtures.rar5Bytes(*files, solid = true)) }
        val old = ref(book)
        library.setFavorite(old, true)
        library.setHiddenPages(old, setOf(1), 3)
        library.setIgnoreSeams(old, true)
        library.addHistory(HistoryItem(book.absolutePath, book.name, 2, 3, 5, old.id))
        library.addBookmark(Bookmark(book.absolutePath, book.name, 1, "note", 5, old.id))
        val outcome = run(book, FileJobs.Rebuild.REPACK, inPlace = true) as FileWork.Outcome.Done
        val cbz = File(tmp.root, "Book.cbz")
        assertEquals(listOf(book.absolutePath), outcome.gone)
        assertFalse(book.exists())
        assertRepackedVerbatim(cbz)
        val now = bookId(cbz)
        assertTrue(library.isFavorite(now))
        assertEquals(setOf(1), library.hiddenPages(now))
        assertTrue(library.ignoresSeams(now))
        assertEquals(2, library.historyFor(now)!!.page)
        assertEquals(cbz.absolutePath, library.historyFor(now)!!.path)
        assertEquals(listOf(1), library.bookmarksFor(now).map { it.page })
        assertFalse(library.hasData(old.id))
    }

    /** Named by letters, the pages would come after the thumbnails if those counted. */
    @Test
    fun synologyThumbnailsAreLeftOutAndTheBooksDataStaysOnItsPages() {
        val pages = (1..3).map { entry("p$it.jpg", jpeg(it)) }
        for (how in listOf(FileJobs.Rebuild.REPACK, FileJobs.Rebuild.COMPACT)) {
            val book = File(tmp.root, "$how.cbr").apply { writeBytes(Fixtures.rar5Bytes(*(pages.flatMap { Fixtures.synology(it.first, jpeg(9)) } + pages).toTypedArray())) }
            val old = ref(book)
            library.setHiddenPages(old, setOf(1), 3)
            library.addBookmark(Bookmark(book.absolutePath, book.name, 2, "note", 5, old.id))
            run(book, how, inPlace = true) as FileWork.Outcome.Done
            val cbz = File(tmp.root, "$how.cbz")
            val ext = if (how == FileJobs.Rebuild.REPACK) "jpg" else "jxl"
            assertEquals((1..3).map { "p$it.$ext" }, entries(cbz).map { it.first })
            assertFalse(book.exists())
            assertEquals(setOf(1), library.hiddenPages(bookId(cbz)))
            assertEquals(listOf(2), library.bookmarksFor(bookId(cbz)).map { it.page })
        }
    }

    @Test
    fun aBookOfSynologyThumbnailsAloneIsLeftAsItIs() {
        val book = File(tmp.root, "Book.cbr")
        for (beside in listOf(emptyList(), listOf(info))) {
            val bytes = Fixtures.rar5Bytes(*(Fixtures.synology("1.jpg", jpeg(1)) + beside).toTypedArray())
            book.writeBytes(bytes)
            for (how in listOf(FileJobs.Rebuild.REPACK, FileJobs.Rebuild.COMPACT, FileJobs.Rebuild.COMPATIBLE)) {
                for (inPlace in listOf(true, false)) {
                    val case = "$how inPlace=$inPlace beside=${beside.size}"
                    val learned = ConvertRates.get(context).encode()
                    val outcome = run(book, how, inPlace) as FileWork.Outcome.Done
                    assertEquals(case, 0, outcome.count)
                    assertEquals(case, 1, outcome.summary!!.unchanged)
                    assertTrue(case, outcome.gone.isEmpty())
                    assertEquals(case, listOf("Book.cbr"), tmp.root.list()!!.toList())
                    assertArrayEquals(case, bytes, book.readBytes())
                    // Only listed, it says nothing of what such work takes.
                    assertEquals(case, learned, ConvertRates.get(context).encode())
                }
            }
        }
    }

    @Test
    fun aSolidSevenZipRepacksInPlace() {
        val book = Fixtures.solidSevenZip(File(tmp.root, "Book.cb7"), *files)
        val old = ref(book)
        library.setRead(old, true)
        run(book, FileJobs.Rebuild.REPACK, inPlace = true) as FileWork.Outcome.Done
        val cbz = File(tmp.root, "Book.cbz")
        assertFalse(book.exists())
        assertRepackedVerbatim(cbz)
        assertTrue(library.isRead(bookId(cbz)))
    }

    @Test
    fun aRarWithADamagedHeaderIsLeftAlone() {
        val bytes = Fixtures.rar5Bytes(*files)
        // The third entry's header, past the main one's 16 bytes and two entries: found by its name.
        val name = String(bytes, Charsets.ISO_8859_1).indexOf("10.jpg")
        bytes[name] = 'X'.code.toByte()
        assertLeftAlone(bytes)
    }

    /** Its size says it reaches past the file's end, which libarchive takes for the archive's. */
    @Test
    fun aRarWithADamagedHeaderSizeIsLeftAlone() {
        val whole = File(tmp.root, "whole").apply { writeBytes(Fixtures.rar5Bytes(*files)) }
        val third = FileChannel.open(whole.toPath()).use { Rar5Headers.list(it)[2].start.toInt() }
        // 1,500,000 as a variable-length integer.
        val bytes = whole.readBytes().also { byteArrayOf(0xE0.toByte(), 0xC6.toByte(), 0x5B).copyInto(it, third + 4) }
        assertTrue(whole.delete())
        assertLeftAlone(bytes)
    }

    /** The last volume of a set, which begins with the rest of a page: that page would be lost. */
    @Test
    fun oneVolumeOfASplitRarIsLeftAlone() {
        val pages = arrayOf(entry("01.jpg", jpeg(1)), entry("02.jpg", jpeg(2)), entry("03.jpg", jpeg(3)))
        assertLeftAlone(Fixtures.rar5Bytes(*pages, volume = true, restOf = { if (it == 0) 40_000 else null }))
    }

    /** A page whose data is damaged, or that ends before its size: the message names it. */
    @Test
    fun aRarWithADamagedPageIsLeftAloneAndThePageNamed() {
        val pages = arrayOf(entry("01.jpg", jpeg(1)), entry("a/02.jpg", jpeg(2)), entry("a/03.jpg", jpeg(3)))
        fun damaged(bytes: ByteArray) = bytes.also {
            val at = String(it, Charsets.ISO_8859_1).indexOf(String(jpeg(2), Charsets.ISO_8859_1))
            it[at + 1000] = (it[at + 1000] + 1).toByte()
        }
        val books = listOf(false, true).flatMap { solid ->
            listOf(
                damaged(Fixtures.rar4Bytes(*pages, solid = solid)),
                damaged(Fixtures.rar5Bytes(*pages, solid = solid)),
                Fixtures.rar5Bytes(*pages, solid = solid, declared = { if (it == 1) jpeg(2).size + 1 else null })
            )
        }
        for (bytes in books) assertLeftAlone(bytes, listed = 3, FileProblem.Kind.BROKEN, "02.jpg")
    }

    /** [bytes], a book of which [listed] entries are listed, is refused as [kind] naming [name], and stays. */
    private fun assertLeftAlone(bytes: ByteArray, listed: Int = 2, kind: FileProblem.Kind = FileProblem.Kind.DAMAGED, name: String = "Book.cbr") {
        val book = File(tmp.root, "Book.cbr").apply { writeBytes(bytes) }
        assertEquals(listed, ArchiveReader.open(book, "UTF-8")!!.use { it.entries.size })
        for (how in listOf(FileJobs.Rebuild.REPACK, FileJobs.Rebuild.COMPACT, FileJobs.Rebuild.COMPATIBLE)) {
            for (inPlace in listOf(true, false)) {
                val error = (run(book, how, inPlace) as FileWork.Outcome.Failed).error as FileProblem
                assertEquals(kind, error.kind)
                assertEquals(name, error.name)
            }
        }
        assertEquals(listOf("Book.cbr"), tmp.root.list()!!.toList())
        assertArrayEquals(bytes, book.readBytes())
    }

    @Test
    fun pagesStoredAsReferencesAreRepackedWithTheirBytes() {
        for (solid in listOf(true, false)) {
            val book = File(tmp.root, "Copies $solid.cbr").apply {
                writeBytes(Fixtures.rar5Bytes(entry("1.jpg", jpeg(1)), entry("2.jpg", jpeg(1)), entry("3.jpg", jpeg(3)), solid = solid, redirect = { if (it == 1) 5 to "1.jpg" else null }))
            }
            run(book, FileJobs.Rebuild.REPACK, inPlace = true) as FileWork.Outcome.Done
            val got = entries(File(tmp.root, "Copies $solid.cbz"))
            assertEquals(listOf("1.jpg", "2.jpg", "3.jpg"), got.map { it.first })
            for ((i, n) in listOf(1, 1, 3).withIndex()) assertArrayEquals(jpeg(n), got[i].second)
        }
    }

    @Test
    fun aRepeatedNameKeepsBothFilesWithTheirBytes() {
        val book = File(tmp.root, "Two.cbr").apply {
            writeBytes(Fixtures.rar5Bytes(entry("a/01.jpg", jpeg(1)), entry("b/01.jpg", jpeg(2)), solid = true))
        }
        run(book, FileJobs.Rebuild.REPACK, inPlace = false) as FileWork.Outcome.Done
        val got = entries(File(tmp.root, "Two.cbz"))
        assertEquals(2, got.map { it.first }.distinct().size)
        assertArrayEquals(jpeg(1), got[0].second)
        assertArrayEquals(jpeg(2), got[1].second)
    }

    @Test
    fun anotherNameBesideWhenTheCbzNameIsTaken() {
        val book = File(tmp.root, "Book.cbr").apply { writeBytes(Fixtures.rar5Bytes(*files, solid = true)) }
        val taken = File(tmp.root, "Book.cbz").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val outcome = run(book, FileJobs.Rebuild.REPACK, inPlace = false) as FileWork.Outcome.Done
        assertEquals(File(tmp.root, "Book (repacked).cbz").absolutePath, outcome.path)
        assertArrayEquals(byteArrayOf(1, 2, 3), taken.readBytes())
    }

    private fun cbz(name: String, comment: String? = null, info: ByteArray? = null): File {
        val f = File(tmp.root, name)
        ZipOutputStream(f.outputStream()).use { zip ->
            // Stored, as a book of JPEGs nearly is: compacting makes it smaller.
            for (i in 1..2) {
                val data = jpeg(i)
                zip.putNextEntry(
                    ZipEntry("$i.jpg").apply {
                        method = ZipEntry.STORED
                        size = data.size.toLong()
                        crc = java.util.zip.CRC32().apply { update(data) }.value
                    }
                )
                zip.write(data)
                zip.closeEntry()
            }
            info?.let {
                zip.putNextEntry(ZipEntry("ComicInfo.xml"))
                zip.write(it)
                zip.closeEntry()
            }
            comment?.let { zip.setComment(it) }
        }
        return f
    }

    @Test
    fun comicBookInfoInTheCommentBecomesTheComicInfo() {
        val cbi = """{"appID": "Tagger/1.0", "ComicBookInfo/1.0": {"title": "Sample", "credits": [{"person": "Ann", "role": "Writer"}]}}"""
        val book = cbz("Book.cbz", "From the scanner\n$cbi")
        run(book, FileJobs.Rebuild.COMPACT, inPlace = true) as FileWork.Outcome.Done
        val got = entries(book)
        assertEquals("ComicInfo.xml", got.last().first)
        assertEquals(listOf("Title" to "Sample", "Writer" to "Ann", "PageCount" to "2"), ComicInfo.parse(got.last().second).fields)
        val comment = ZipFile(book).use { it.comment }
        assertTrue(comment, comment.startsWith("From the scanner\n[i: Emanata:compact:v1 | "))
    }

    @Test
    fun aComicInfoThatCannotBeReadIsKeptAndSaidSo() {
        val broken = "<ComicInfo><Title>Sample</ComicInfo>".toByteArray()
        val book = cbz("Book.cbz", info = broken)
        val outcome = run(book, FileJobs.Rebuild.COMPACT, inPlace = true) as FileWork.Outcome.Done
        assertEquals(listOf("Book.cbz"), outcome.summary!!.infoKept)
        assertArrayEquals(broken, entries(book).first { it.first == "ComicInfo.xml" }.second)
    }

    @Test
    fun compactMarksItsOutputKeepingTheBooksComment() {
        val book = cbz("Book.cbz", "From the scanner")
        run(book, FileJobs.Rebuild.COMPACT, inPlace = true) as FileWork.Outcome.Done
        val comment = ZipFile(book).use { it.comment }
        assertTrue(comment, comment.startsWith("From the scanner\n[i: Emanata:compact:v1 | "))
        assertEquals("Emanata", OutputMarks.verified(book, BookIds.xxh3).compactedBy)
    }

    @Test
    fun aBookAlreadyCompactedIsLeftAloneButMadeCompatible() {
        val book = cbz("Book.cbz")
        run(book, FileJobs.Rebuild.COMPACT, inPlace = true) as FileWork.Outcome.Done
        val compacted = book.readBytes()
        val again = run(book, FileJobs.Rebuild.COMPACT, inPlace = true) as FileWork.Outcome.Done
        assertEquals(0, again.count)
        assertEquals(1, again.summary!!.already)
        assertArrayEquals(compacted, book.readBytes())
        run(book, FileJobs.Rebuild.COMPATIBLE, inPlace = true) as FileWork.Outcome.Done
        val done = OutputMarks.verified(book, BookIds.xxh3)
        assertTrue(done.compatible)
        assertNull("making compatible after it changed the pages", done.compactedBy)
        val blocks = OutputMarks.blocks(ZipFile(book).use { it.comment })
        assertEquals(1, blocks.size)
        assertEquals("Emanata:compact:v1, Emanata:compatible:v1", blocks[0].entries.joinToString(", "))
    }

    @Test
    fun skippingHiddenPagesMarksTheOutputPartial() {
        val book = cbz("Book.cbz")
        library.setHiddenPages(ref(book), setOf(1), 2)
        run(book, FileJobs.Rebuild.COMPACT, inPlace = true, skipHidden = true) as FileWork.Outcome.Done
        assertTrue(ZipFile(book).use { it.comment }.startsWith("[i: Emanata:compact-partial:v1 | "))
        assertEquals("Emanata", OutputMarks.verified(book, BookIds.xxh3).compactedBy)
    }

    @Test
    fun skippingHiddenPagesLeavesAFindableComicInfoInLineWithThePages() {
        // Two pages named 01 prefix every name under a folder; the ComicInfo.xml is in one of them.
        val stale = "<ComicInfo><Series>S</Series><PageCount>3</PageCount><Pages>" +
            (0..2).joinToString("") { "<Page Image=\"$it\" ImageSize=\"3004\" ImageWidth=\"1000\" ImageHeight=\"1500\" />" } + "</Pages></ComicInfo>"
        val book = Fixtures.zip(
            File(tmp.root, "Book.cbz"),
            entry("a/01.jpg", jpeg(1)), entry("a/02.jpg", jpeg(2)), entry("b/01.jpg", jpeg(3)), entry("a/ComicInfo.xml", stale.toByteArray())
        )
        library.setHiddenPages(ref(book), setOf(1), 3)
        run(book, FileJobs.Rebuild.COMPACT, inPlace = true, skipHidden = true) as FileWork.Outcome.Done
        val got = entries(book)
        assertEquals(listOf("a_01.jxl", "b_01.jxl", "ComicInfo.xml"), got.map { it.first })
        val info = ArchiveReader.open(book, "UTF-8")!!.use { ComicInfo.read(it) }!!
        assertEquals("S", info.fields.toMap()["Series"])
        assertEquals(2, info.pageCount)
        assertEquals(listOf("a_01.jxl", "b_01.jxl"), info.pages.map { it.key })
        assertEquals(listOf(0, 1), info.pages.map { it.image })
        // Sizes of the re-encoded pages: their new bytes; pixel sizes not known now are dropped.
        assertEquals(got.take(2).map { it.second.size.toString() }, info.pages.map { it.attribute("ImageSize") })
        assertEquals(listOf(null, null), info.pages.map { it.attribute("ImageWidth") })
    }

    @Test
    fun repackingNeedsNoLibjxl() {
        val none = FileJobs(context, library, prefs) { null }
        val book = File(tmp.root, "Book.cbr").apply { writeBytes(Fixtures.rar5Bytes(*files, solid = true)) }
        val outcome = none.rebuild(listOf(book.absolutePath), FileJobs.Rebuild.REPACK, false, false, none.look(listOf(book.absolutePath)), Going)
        assertTrue(outcome is FileWork.Outcome.Done)
    }
}
