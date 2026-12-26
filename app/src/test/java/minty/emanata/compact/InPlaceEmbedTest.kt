package minty.emanata.compact

import minty.emanata.data.BookIdBytes
import minty.emanata.data.ReadingDirection
import minty.emanata.files.FileProblem
import minty.emanata.meta.BookMetadata
import minty.emanata.meta.PagesHash
import minty.emanata.reader.ArchiveReader
import minty.emanata.reader.ComicInfo
import minty.emanata.reader.Fixtures
import minty.emanata.testing.Xxh3Port
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** "Embed metadata" in place: only the tail written anew, the pages untouched, every failed or stopped write undone. */
class InPlaceEmbedTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val journals get() = File(tmp.root, "journals")

    private val info = "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<ComicInfo>\n  <Title>Sample</Title>\n</ComicInfo>\n".toByteArray()

    private fun page(n: Int) = ByteArray(5000) { ((it * 7 + n) % 251).toByte() }

    private val embedding = Compactor.Embedding("Emanata test", "2026-12-02") { BookMetadata(BookMetadata.Direction(ReadingDirection.RTL, BookMetadata.From.BOOK)) }

    /** The book [name] of [entries], deflated unless [stored], after [prefix] bytes, with [comment]. */
    private fun zip(name: String, entries: List<Pair<String, ByteArray>>, stored: Boolean = false, prefix: ByteArray = ByteArray(0), comment: String? = null): File {
        val file = File(tmp.root, name)
        file.outputStream().use { out ->
            out.write(prefix)
            val zip = ZipOutputStream(out)
            for ((path, data) in entries) {
                val e = ZipEntry(path)
                if (stored) {
                    e.method = ZipEntry.STORED
                    e.size = data.size.toLong()
                    e.crc = CRC32().apply { update(data) }.value
                }
                zip.putNextEntry(e)
                zip.write(data)
                zip.closeEntry()
            }
            comment?.let { zip.setComment(it) }
            zip.finish()
        }
        return file
    }

    private val pages = listOf("01.png" to page(1), "02.png" to page(2), "10.png" to page(3))

    private fun embedder(step: (InPlaceEmbed.Step) -> Unit = {}) = InPlaceEmbed(journals, { Xxh3Port }, step)

    private fun plan(book: File, e: InPlaceEmbed = embedder()): InPlaceEmbed.Plan =
        ArchiveReader.open(book, "UTF-8")!!.use { e.plan(book, it, embedding) }

    private fun embed(book: File, e: InPlaceEmbed = embedder()) = e.write(plan(book, e))

    /** Names a streaming reader finds, front to back. */
    private fun streamed(book: File): List<String> = ZipInputStream(book.inputStream()).use { z ->
        generateSequence { z.nextEntry }.map { it.name }.toList()
    }

    private fun listed(book: File): List<String> = ZipFile(book).use { z -> z.entries().toList().map { it.name } }

    private fun read(book: File, name: String): ByteArray = ZipFile(book).use { z -> z.getInputStream(z.getEntry(name)).readBytes() }

    @Test
    fun aComicInfoLastIsWrittenOverAndThePagesStayByteForByte() {
        val book = zip("Book.cbz", pages + ("ComicInfo.xml" to info))
        val before = book.readBytes()
        val infoAt = localHeaderOf(before, "ComicInfo.xml")
        embed(book)
        val after = book.readBytes()
        assertArrayEquals(before.copyOf(infoAt), after.copyOf(infoAt))
        assertEquals(listOf("01.png", "02.png", "10.png", "ComicInfo.xml"), listed(book))
        assertEquals(listOf("01.png", "02.png", "10.png", "ComicInfo.xml"), streamed(book))
        for ((name, bytes) in pages) assertArrayEquals(bytes, read(book, name))
        val xml = String(read(book, "ComicInfo.xml"))
        assertTrue(xml, xml.contains("<Title>Sample</Title>"))
        assertTrue(xml, xml.contains("<Manga>YesAndRightToLeft</Manga>"))
        assertTrue(xml, xml.contains("<PageCount>3</PageCount>"))
        assertTrue(xml, xml.contains("em:Emanata"))
        assertTrue(journals.listFiles().isNullOrEmpty())
    }

    @Test
    fun synologyThumbnailsStayInTheBookAndAreNoPages() {
        val thumbnails = pages.flatMap { Fixtures.synology(it.first) }
        val book = zip("Book.cbz", thumbnails + pages + ("ComicInfo.xml" to info))
        assertEquals(pages.map { it.first }, plan(book).pages)
        embed(book)
        assertEquals((thumbnails + pages).map { it.first } + "ComicInfo.xml", listed(book))
        for ((name, bytes) in thumbnails) assertArrayEquals(name, bytes, read(book, name))
        val written = ComicInfo.parse(read(book, "ComicInfo.xml"))
        assertEquals(3, written.pageCount)
        // Bound to the pages alone: as in a book that never held any.
        val plain = zip("Plain.cbz", pages)
        assertEquals(ArchiveReader.open(plain, "UTF-8")!!.use { PagesHash.of(it.entries, Xxh3Port) }, written.emanata!!.pages)
    }

    @Test
    fun aComicInfoEarlierIsRenamedSoStreamingReadersSeeOne() {
        val book = zip("Book.cbz", listOf("ComicInfo.xml" to info) + pages, stored = true)
        val before = book.readBytes()
        val directoryAt = directoryOf(before)
        val nameAt = localHeaderOf(before, "ComicInfo.xml") + 30
        embed(book)
        val after = book.readBytes()
        // Only the old name changed before the old directory.
        for (i in 0 until directoryAt) if (i !in nameAt until nameAt + 13) assertEquals("byte $i", before[i], after[i])
        assertEquals("ComicInfo.old", String(after, nameAt, 13))
        assertEquals(listOf("01.png", "02.png", "10.png", "ComicInfo.xml"), listed(book))
        val names = streamed(book)
        assertEquals(1, names.count { ComicInfo.isComicInfo(it) })
        assertEquals(listOf("ComicInfo.old", "01.png", "02.png", "10.png", "ComicInfo.xml"), names)
        assertTrue(String(read(book, "ComicInfo.xml")).contains("<Title>Sample</Title>"))
    }

    @Test
    fun aBookWithoutOneGetsOneAndItsComicBookInfoMovesIn() {
        val cbi = """{"ComicBookInfo/1.0": {"series": "Sample Series", "issue": "3"}}"""
        val book = zip("Book.cbz", pages, comment = "Scanned by hand\n$cbi")
        embed(book)
        assertEquals(listOf("01.png", "02.png", "10.png", "ComicInfo.xml"), listed(book))
        val xml = String(read(book, "ComicInfo.xml"))
        assertTrue(xml, xml.contains("<Series>Sample Series</Series>"))
        val comment = ZipFile(book).use { it.comment }
        assertTrue(comment, comment.startsWith("Scanned by hand\n[i: Emanata:embed:v1 | "))
        assertFalse(comment, comment.contains("ComicBookInfo"))
    }

    @Test
    fun aComicInfoInAFolderStaysAndTheNewOneHasAllItSays() {
        val deep = "<ComicInfo><Title>Deeper</Title></ComicInfo>".toByteArray()
        val said = "<ComicInfo><Title>Sample</Title><Number>3</Number><Pages><Page Image=\"1\" Type=\"Story\" Bookmark=\"One\" /></Pages></ComicInfo>".toByteArray()
        val inner = listOf("Book/Extra/ComicInfo.xml" to deep, "Book/ComicInfo.xml" to said) + pages.map { "Book/${it.first}" to it.second }
        val book = zip("Book.cbz", inner)
        repeat(2) {
            embed(book)
            assertEquals(inner.map { it.first } + "ComicInfo.xml", listed(book))
            for ((name, bytes) in inner) assertArrayEquals(name, bytes, read(book, name))
            val now = ArchiveReader.open(book, "UTF-8")!!.use { ComicInfo.read(it) }!!
            assertEquals(listOf("Title" to "Sample", "Number" to "3"), now.fields.filter { it.first in setOf("Title", "Number") })
            assertEquals(ComicInfo.Manga.YES_RTL, now.manga)
            assertEquals(listOf(null, "Story", null), now.pages.map { it.type })
            assertEquals("One", now.pages[1].attribute("Bookmark"))
        }
    }

    @Test
    fun anUnreadableComicInfoInAFolderIsNotHiddenByANewOne() {
        for (bad in listOf("<ComicInfo><Title>".toByteArray(), ByteArray(ComicInfo.MAX_BYTES + 1) { 'a'.code.toByte() })) {
            val book = zip("Book.cbz", listOf("Book/01.png" to page(1), "Book/ComicInfo.xml" to bad))
            val before = book.readBytes()
            assertEquals(InPlaceEmbed.Why.INFO_KEPT, assertThrows(InPlaceEmbed.Refused::class.java) { plan(book) }.why)
            assertArrayEquals(before, book.readBytes())
        }
    }

    @Test
    fun aVerifiedChainMovesToTheNewDirectoryWithEmbedAppended() {
        val book = zip("Book.cbz", pages)
        assertTrue(OutputMarks.write(book, ByteArray(0), listOf(OutputMarks.Operation.REPACK), Xxh3Port))
        embed(book)
        val tail = java.nio.channels.FileChannel.open(book.toPath()).use { OutputMarks.tail(it, Xxh3Port)!! }
        val chain = OutputMarks.chain(String(tail.comment, Charsets.ISO_8859_1), tail.directory)
        assertEquals(listOf("Emanata:repack:v1", "Emanata:embed:v1"), chain.map { it.toString() })
        assertTrue(OutputMarks.verified(book, Xxh3Port).repacked)
    }

    @Test
    fun aStaleChainStaysStale() {
        val book = zip("Book.cbz", pages, comment = "[i: Other:compact:v1 | 0123456789abcdef]")
        embed(book)
        val tail = java.nio.channels.FileChannel.open(book.toPath()).use { OutputMarks.tail(it, Xxh3Port)!! }
        val comment = String(tail.comment, Charsets.ISO_8859_1)
        assertEquals("[i: Other:compact:v1, Emanata:embed:v1 | 0123456789abcdef]", comment)
        assertTrue(OutputMarks.chain(comment, tail.directory).isEmpty())
    }

    @Test
    fun dataBeforeTheArchiveKeepsEveryOffset() {
        val prefix = ByteArray(3000) { 0x4D }
        val book = zip("Book.cbz", pages + ("ComicInfo.xml" to info), prefix = prefix)
        embed(book)
        assertArrayEquals(prefix, book.readBytes().copyOf(prefix.size))
        assertEquals(listOf("01.png", "02.png", "10.png", "ComicInfo.xml"), listed(book))
        for ((name, bytes) in pages) assertArrayEquals(bytes, read(book, name))
        assertTrue(String(read(book, "ComicInfo.xml")).contains("YesAndRightToLeft"))
    }

    @Test
    fun zip64EndRecordsAreKept() {
        val book = zip("Book.cbz", pages + ("ComicInfo.xml" to info))
        book.writeBytes(withZip64(book.readBytes()))
        assertEquals(4, listed(book).size)
        embed(book)
        val bytes = book.readBytes()
        assertTrue(indexOf(bytes, ZIP64_SIG) > 0)
        assertEquals(listOf("01.png", "02.png", "10.png", "ComicInfo.xml"), listed(book))
        assertTrue(String(read(book, "ComicInfo.xml")).contains("YesAndRightToLeft"))
        val tail = java.nio.channels.FileChannel.open(book.toPath()).use { OutputMarks.tail(it, Xxh3Port)!! }
        assertEquals("embed", OutputMarks.chain(String(tail.comment, Charsets.ISO_8859_1), tail.directory).last().action)
    }

    @Test
    fun encryptedEntriesAreRefusedAndTheBookLeftAsItWas() {
        val book = zip("Book.cbz", pages)
        val bytes = book.readBytes()
        val central = indexOf(bytes, CENTRAL_SIG)
        bytes[central + 8] = (bytes[central + 8].toInt() or 1).toByte()
        book.writeBytes(bytes)
        val e = assertThrows(InPlaceEmbed.Refused::class.java) {
            embedder().plan(book, FakeReader(pages), embedding)
        }
        assertEquals(InPlaceEmbed.Why.ENCRYPTED, e.why)
        assertArrayEquals(bytes, book.readBytes())
    }

    @Test
    fun anotherFormatIsRefused() {
        val book = File(tmp.root, "Book.cbr").apply { writeBytes(Fixtures.rar5Bytes(*pages.toTypedArray())) }
        val e = assertThrows(InPlaceEmbed.Refused::class.java) { embedder().plan(book, FakeReader(pages), embedding) }
        assertEquals(InPlaceEmbed.Why.NOT_ZIP, e.why)
    }

    @Test
    fun anUnreadableComicInfoIsKept() {
        val book = zip("Book.cbz", pages + ("ComicInfo.xml" to "<ComicInfo><Title>".toByteArray()))
        val before = book.readBytes()
        val e = assertThrows(InPlaceEmbed.Refused::class.java) { plan(book) }
        assertEquals(InPlaceEmbed.Why.INFO_KEPT, e.why)
        assertArrayEquals(before, book.readBytes())
    }

    @Test
    fun theNewIdIsTheWrittenFilesId() {
        val book = zip("Book.cbz", listOf("ComicInfo.xml" to info) + (1..30).map { "%02d.png".format(it) to page(it) }, stored = true)
        assertTrue(book.length() > BookIdBytes.WHOLE_BELOW)
        val e = embedder()
        val plan = plan(book, e)
        val id = e.newId(plan)
        e.write(plan)
        val layout = RandomAccessFile(book, "r").use { raf ->
            BookIdBytes.of(raf.length()) { position, into, offset, length ->
                raf.seek(position)
                raf.readFully(into, offset, length)
            }
        }
        assertEquals(BookIdBytes.idOf(layout, Xxh3Port), id)
    }

    @Test
    fun aBookChangedSincePlannedIsNotWritten() {
        val book = zip("Book.cbz", pages)
        val e = embedder()
        val plan = plan(book, e)
        book.appendBytes(ByteArray(10))
        val changed = book.readBytes()
        assertThrows(IOException::class.java) { e.write(plan) }
        assertArrayEquals(changed, book.readBytes())
    }

    /** A crash: never caught as an [Exception] is, so nothing is undone in the process. */
    private class Crash : Error("Stopped")

    private class Failure : IOException("Failed")

    /** By another program, while what the write overwrites is kept. */
    @Test
    fun aBookWrittenOverJustBeforeItsWriteIsNotWritten() {
        val book = zip("Late.cbz", pages)
        val other = zip("Other.cbz", pages.take(1)).readBytes()
        val embedder = embedder { step -> if (step == InPlaceEmbed.Step.SAVED) book.writeBytes(other) }
        val e = assertThrows(FileProblem::class.java) { embed(book, embedder) }
        assertEquals(FileProblem.Kind.ALTERED, e.kind)
        assertArrayEquals(other, book.readBytes())
        assertEquals(emptyList<String>(), journals.list().orEmpty().toList())
    }

    private fun layouts(): List<File> = listOf(
        zip("Last.cbz", pages + ("ComicInfo.xml" to info)),
        zip("First.cbz", listOf("ComicInfo.xml" to info) + pages, stored = true),
        zip("None.cbz", pages, comment = "Kept text")
    )

    /** The steps writing [book] goes through with something to undo: a rename only where a ComicInfo.xml is earlier. */
    private fun stepsOf(book: File) = InPlaceEmbed.Step.entries.filter { it != InPlaceEmbed.Step.DONE && (it != InPlaceEmbed.Step.RENAMED || book.name == "First.cbz") }

    @Test
    fun aStopAtEveryStepIsUndoneAtTheNextStart() {
        for (book in layouts()) for (at in stepsOf(book)) {
            val original = book.readBytes()
            val time = book.lastModified()
            val e = embedder { if (it == at) throw Crash() }
            val plan = plan(book, e)
            assertThrows(Crash::class.java) { e.write(plan) }
            assertEquals("${book.name} at $at", 1, journals.listFiles()!!.size)
            InPlaceEmbed.recover(journals)
            assertArrayEquals("${book.name} at $at", original, book.readBytes())
            assertEquals(time, book.lastModified())
            assertEquals(0, journals.listFiles()!!.size)
            assertEquals(listOf("01.png", "02.png", "10.png"), listed(book).filter { it.endsWith(".png") })
        }
    }

    @Test
    fun aFailureAtEveryStepIsUndoneAtOnce() {
        for (book in layouts()) for (at in stepsOf(book)) {
            val original = book.readBytes()
            val e = embedder { if (it == at) throw Failure() }
            assertThrows(Failure::class.java) { embed(book, e) }
            assertArrayEquals("${book.name} at $at", original, book.readBytes())
            assertEquals(0, journals.listFiles()!!.size)
        }
    }

    /** By another program, once all of the write was made. */
    @Test
    fun aFilePutThereAsTheWriteEndsIsLeftAlone() {
        for (at in listOf(InPlaceEmbed.Step.CUT, InPlaceEmbed.Step.SYNCED)) {
            val book = zip("Book.cbz", pages + ("ComicInfo.xml" to info))
            val other = zip("Other.cbz", pages.reversed() + ("ComicInfo.xml" to info)).readBytes()
            var put = 0L
            val e = embedder {
                if (it == at) {
                    book.writeBytes(other)
                    put = book.lastModified()
                }
            }
            assertThrows(IOException::class.java) { embed(book, e) }
            assertArrayEquals("at $at", other, book.readBytes())
            assertEquals("at $at", put, book.lastModified())
            assertEquals(0, journals.listFiles()!!.size)
        }
    }

    /** As when a card is pulled out: the write fails, and the book is not there to be put back. */
    @Test
    fun aBookWhoseStorageGoesMidwayIsPutBackOnceItReturns() {
        val book = zip("Book.cbz", pages + ("ComicInfo.xml" to info))
        val card = tmp.newFolder("card")
        val away = File(tmp.root, "away")
        val onCard = File(card, "Book.cbz")
        assertTrue(book.renameTo(onCard))
        val before = onCard.readBytes()
        val e = embedder {
            if (it == InPlaceEmbed.Step.CHECKED) {
                assertTrue(card.renameTo(away))
                throw IOException("gone")
            }
        }
        assertThrows(IOException::class.java) { embed(onCard, e) }
        assertEquals(setOf(onCard.absolutePath), InPlaceEmbed.recover(journals))
        assertTrue(away.renameTo(card))
        assertFalse(before.contentEquals(onCard.readBytes()))
        assertEquals(emptySet<String>(), InPlaceEmbed.recover(journals))
        assertArrayEquals(before, onCard.readBytes())
        assertEquals(0, journals.listFiles()!!.size)
    }

    @Test
    fun aJournalNotFullyWrittenGoesAndTheBookStays() {
        val book = zip("Book.cbz", pages)
        val e = embedder { if (it == InPlaceEmbed.Step.SAVED) throw Crash() }
        assertThrows(Crash::class.java) { embed(book, e) }
        val journal = journals.listFiles()!!.single()
        journal.writeBytes(journal.readBytes().copyOf(journal.length().toInt() - 3))
        val now = book.readBytes()
        InPlaceEmbed.recover(journals)
        assertArrayEquals(now, book.readBytes())
        assertEquals(0, journals.listFiles()!!.size)
    }

    @Test
    fun anotherFileThereSinceIsLeftAlone() {
        val book = zip("Book.cbz", pages + ("ComicInfo.xml" to info))
        val e = embedder { if (it == InPlaceEmbed.Step.WRITTEN) throw Crash() }
        assertThrows(Crash::class.java) { embed(book, e) }
        val other = zip("Other.cbz", pages.reversed() + ("ComicInfo.xml" to info)).readBytes()
        book.writeBytes(other)
        InPlaceEmbed.recover(journals)
        assertArrayEquals(other, book.readBytes())
        assertEquals(0, journals.listFiles()!!.size)
    }

    @Test
    fun aBookThatCannotBePutBackYetWaitsForTheNextStart() {
        val book = zip("Book.cbz", pages + ("ComicInfo.xml" to info))
        val original = book.readBytes()
        val e = embedder { if (it == InPlaceEmbed.Step.WRITTEN) throw Crash() }
        assertThrows(Crash::class.java) { embed(book, e) }
        val half = book.readBytes()
        assertTrue(book.setWritable(false))
        try {
            assertEquals(setOf(book.absolutePath), InPlaceEmbed.recover(journals))
            assertArrayEquals(half, book.readBytes())
            assertEquals(1, journals.listFiles()!!.size)
        } finally {
            book.setWritable(true)
        }
        assertEquals(emptySet<String>(), InPlaceEmbed.recover(journals))
        assertArrayEquals(original, book.readBytes())
        assertEquals(0, journals.listFiles()!!.size)
    }

    @Test
    fun aBookNotThereNowIsPutBackOnceItIsBack() {
        val book = zip("Book.cbz", pages + ("ComicInfo.xml" to info))
        val original = book.readBytes()
        val e = embedder { if (it == InPlaceEmbed.Step.WRITTEN) throw Crash() }
        assertThrows(Crash::class.java) { embed(book, e) }
        // Its storage not mounted, say.
        val away = File(tmp.newFolder("away"), book.name)
        assertTrue(book.renameTo(away))
        assertEquals(setOf(book.absolutePath), InPlaceEmbed.recover(journals))
        assertEquals(1, journals.listFiles()!!.size)
        assertTrue(away.renameTo(book))
        InPlaceEmbed.recover(journals)
        assertArrayEquals(original, book.readBytes())
        assertEquals(0, journals.listFiles()!!.size)
    }

    /** By another app, say, before this one starts again. */
    @Test
    fun aBookRenamedWhileHalfWrittenIsPutBackAndItsCopiesStay() {
        for (book in layouts()) for (at in stepsOf(book) - InPlaceEmbed.Step.SAVED) {
            val original = book.readBytes()
            val time = book.lastModified()
            // Of the same pages: one as the book was, one embedded whole, and one with a tail of its own.
            val copy = File(tmp.root, "A copy.cbz").apply { writeBytes(original) }
            // Of the book's time, which embedding writes into it.
            val done = File(tmp.root, "Another.cbz").apply { writeBytes(original) }
            assertTrue(done.setLastModified(time))
            embed(done)
            val embedded = done.readBytes()
            val e = embedder { if (it == at) throw Crash() }
            assertThrows(Crash::class.java) { embed(book, e) }
            val renamed = File(tmp.root, "Renamed.cbz")
            assertTrue(book.renameTo(renamed))
            val half = renamed.readBytes()
            val where = "${book.name} at $at"
            val waits = InPlaceEmbed.recover(journals)
            assertArrayEquals(where, original, copy.readBytes())
            assertArrayEquals(where, embedded, done.readBytes())
            if (half.contentEquals(embedded)) {
                // Whole by then: it is the new book, as any copy embedded is.
                assertEquals(where, setOf(book.absolutePath), waits)
                assertArrayEquals(where, half, renamed.readBytes())
                journals.listFiles()!!.forEach { assertTrue(it.delete()) }
            } else {
                assertEquals(where, emptySet<String>(), waits)
                assertArrayEquals(where, original, renamed.readBytes())
                assertEquals(where, time, renamed.lastModified())
                assertEquals(where, 0, journals.listFiles()!!.size)
            }
            for (f in listOf(copy, done)) assertTrue(f.delete())
            assertTrue(renamed.delete())
            book.writeBytes(original)
            book.setLastModified(time)
        }
    }

    @Test
    fun aBookWaitingToBePutBackIsNotWrittenAgain() {
        val book = zip("Book.cbz", pages + ("ComicInfo.xml" to info))
        val original = book.readBytes()
        val e = embedder { if (it == InPlaceEmbed.Step.SAVED) throw Crash() }
        assertThrows(Crash::class.java) { embed(book, e) }
        val problem = assertThrows(FileProblem::class.java) { embed(book) }
        assertEquals(FileProblem.Kind.UNRESTORED to "Book.cbz", problem.kind to problem.name)
        assertArrayEquals(original, book.readBytes())
        assertEquals(1, journals.listFiles()!!.size)
        InPlaceEmbed.recover(journals)
        embed(book)
        assertTrue(String(read(book, "ComicInfo.xml")).contains("YesAndRightToLeft"))
    }

    @Test
    fun aWriteUnderWayIsNotUndone() {
        val book = zip("Book.cbz", pages + ("ComicInfo.xml" to info))
        lateinit var during: ByteArray
        val e = embedder {
            if (it == InPlaceEmbed.Step.WRITTEN) {
                InPlaceEmbed.recover(journals)
                during = book.readBytes()
            }
        }
        embed(book, e)
        assertNotEquals(0, during.size)
        assertArrayEquals(during, book.readBytes())
        assertTrue(String(read(book, "ComicInfo.xml")).contains("YesAndRightToLeft"))
    }

    /** Lists [files] as a reader would; never read. */
    private class FakeReader(files: List<Pair<String, ByteArray>>) : ArchiveReader {
        override val entries = files.mapIndexed { i, (p, b) -> minty.emanata.reader.ArchiveEntry(p, b.size.toLong(), i, CRC32().apply { update(b) }.value) }

        override fun <T> read(entry: minty.emanata.reader.ArchiveEntry, block: (java.io.InputStream) -> T): T = throw IOException("Not read")

        override fun close() = Unit
    }

    private companion object {
        val CENTRAL_SIG = byteArrayOf(0x50, 0x4b, 0x01, 0x02)
        val LOCAL_SIG = byteArrayOf(0x50, 0x4b, 0x03, 0x04)
        val ZIP64_SIG = byteArrayOf(0x50, 0x4b, 0x06, 0x06)

        fun indexOf(bytes: ByteArray, sig: ByteArray, from: Int = 0): Int =
            (from..bytes.size - sig.size).firstOrNull { i -> sig.indices.all { bytes[i + it] == sig[it] } } ?: -1

        /** Where the local header of [name] starts. */
        fun localHeaderOf(bytes: ByteArray, name: String): Int {
            var at = indexOf(bytes, LOCAL_SIG)
            while (at >= 0) {
                val length = ByteBuffer.wrap(bytes, at + 26, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt()
                if (String(bytes, at + 30, length) == name) return at
                at = indexOf(bytes, LOCAL_SIG, at + 4)
            }
            error("No $name")
        }

        /** Where the central directory of a ZIP with no comment starts. */
        fun directoryOf(bytes: ByteArray): Int = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).getInt(bytes.size - 22 + 16)

        /** [bytes], a ZIP with no comment, ending in ZIP64 records, its end record all placeholders. */
        fun withZip64(bytes: ByteArray): ByteArray {
            val end = bytes.size - 22
            val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val count = b.getShort(end + 10).toLong() and 0xFFFF
            val size = b.getInt(end + 12).toLong() and 0xFFFFFFFFL
            val offset = b.getInt(end + 16).toLong() and 0xFFFFFFFFL
            val out = ByteBuffer.allocate(end + 56 + 20 + 22).order(ByteOrder.LITTLE_ENDIAN)
            out.put(bytes, 0, end)
            out.putInt(0x06064b50).putLong(44).putShort(45).putShort(45).putInt(0).putInt(0).putLong(count).putLong(count).putLong(size).putLong(offset)
            out.putInt(0x07064b50).putInt(0).putLong(end.toLong()).putInt(1)
            out.putInt(0x06054b50).putShort(0).putShort(0).putShort(-1).putShort(-1).putInt(-1).putInt(-1).putShort(0)
            return out.array()
        }
    }
}
