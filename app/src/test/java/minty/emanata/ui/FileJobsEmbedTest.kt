package minty.emanata.ui

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import minty.emanata.compact.Compactor
import minty.emanata.compact.InPlaceEmbed
import minty.emanata.compact.OutputMarks
import minty.emanata.compact.PageWork
import minty.emanata.data.BookFacts
import minty.emanata.data.BookFactsCache
import minty.emanata.data.BookIds
import minty.emanata.data.Bookmark
import minty.emanata.data.HistoryItem
import minty.emanata.data.Library
import minty.emanata.data.Prefs
import minty.emanata.data.ReadingDirection
import minty.emanata.files.FileProblem
import minty.emanata.files.FileWork
import minty.emanata.meta.BookMetadata
import minty.emanata.meta.EmanataData
import minty.emanata.meta.PagesHash
import minty.emanata.reader.ArchiveEntry
import minty.emanata.reader.ArchiveReader
import minty.emanata.reader.ComicInfo
import minty.emanata.reader.DirectionDetection
import minty.emanata.reader.NameCharset
import minty.emanata.reader.PageSeams
import minty.emanata.reader.PageSizes
import minty.emanata.reader.SpreadSeams.Seam
import minty.emanata.reader.SpreadSeams.Verdict
import minty.emanata.testing.FakeImages
import minty.emanata.testing.FakeJxl
import minty.emanata.testing.bookId
import minty.emanata.testing.ref
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** "Convert › Embed metadata" as queued: ZIP books written in place, their data following, a stopped write undone at the next start. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class FileJobsEmbedTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var library: Library
    private lateinit var jobs: FileJobs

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
        File(context.filesDir, "embed-journals").deleteRecursively()
        BookFactsCache.reset()
        library = Library(context)
        jobs = FileJobs(context, library, Prefs(context)) { PageWork(FakeJxl(), FakeImages()) }
    }

    private fun page(n: Int) = ByteArray(4000) { ((it * 5 + n) % 241).toByte() }

    private val pages = listOf("01.png" to page(1), "02.png" to page(2), "10.png" to page(3))

    private val info = "<ComicInfo><Title>Sample</Title></ComicInfo>".toByteArray()

    private fun zip(name: String, entries: List<Pair<String, ByteArray>>): File {
        val file = File(tmp.root, name)
        ZipOutputStream(file.outputStream()).use { zip ->
            for ((path, data) in entries) {
                zip.putNextEntry(
                    ZipEntry(path).apply {
                        method = ZipEntry.STORED
                        size = data.size.toLong()
                        crc = CRC32().apply { update(data) }.value
                    }
                )
                zip.write(data)
                zip.closeEntry()
            }
        }
        return file
    }

    private val rtl = BookMetadata(BookMetadata.Direction(ReadingDirection.RTL, BookMetadata.From.BOOK))

    private fun embed(vararg books: File, reviewed: (File) -> BookMetadata = { rtl }): FileWork.Outcome {
        val paths = books.map { it.absolutePath }
        return jobs.embedInPlace(paths, books.associate { it.absolutePath to reviewed(it) }, jobs.look(paths), Going)
    }

    private fun comicInfo(book: File): String = ZipFile(book).use { z -> String(z.getInputStream(z.getEntry("ComicInfo.xml")).readBytes()) }

    @Test
    fun aZipBookIsWrittenInPlaceAndItsDataFollows() {
        val book = zip("Book.cbz", listOf("ComicInfo.xml" to info) + pages)
        val old = ref(book)
        library.setFavorite(old, true)
        library.setHiddenPages(old, setOf(1), 3)
        library.addHistory(HistoryItem(book.absolutePath, book.name, 2, 3, 5, old.id))
        library.addBookmark(Bookmark(book.absolutePath, book.name, 1, "note", 5, old.id))
        val names = pages.map { it.first }
        PageSizes(PageSizes.dirIn(context.cacheDir)).write("id:${old.id.hex}", names, Array(3) { intArrayOf(100 + it, 150) })
        val facts = BookFacts(3, 2014, DirectionDetection.Detected(ReadingDirection.RTL, DirectionDetection.Source.PUBLISHER))
        BookFactsCache(context).put(old.id, facts)
        val time = book.lastModified()
        val outcome = embed(book) as FileWork.Outcome.Done
        assertEquals(1, outcome.count)
        assertEquals(book.absolutePath, outcome.path)
        assertTrue(outcome.gone.isEmpty())
        val now = bookId(book)
        assertNotEquals(old.id, now)
        assertTrue(comicInfo(book).contains("<Manga>YesAndRightToLeft</Manga>"))
        assertTrue(comicInfo(book).contains("<Title>Sample</Title>"))
        ZipFile(book).use { z -> for ((name, bytes) in pages) assertArrayEquals(bytes, z.getInputStream(z.getEntry(name)).readBytes()) }
        assertEquals(1, ZipInputStream(book.inputStream()).use { z -> generateSequence { z.nextEntry }.count { it.name == "ComicInfo.xml" } })
        assertEquals(time + 2_000, book.lastModified())
        assertTrue(library.isFavorite(now))
        assertEquals(setOf(1), library.hiddenPages(now))
        assertEquals(2, library.historyFor(now)!!.page)
        assertEquals(listOf(1), library.bookmarksFor(now).map { it.page })
        assertFalse(library.hasData(old.id))
        // Every page is byte for byte as it was: their caches and the book's facts follow.
        assertArrayEquals(intArrayOf(101, 150), PageSizes(PageSizes.dirIn(context.cacheDir)).read("id:${now.hex}", names)!![1])
        assertEquals(facts, BookFactsCache(context).get(now))
        assertTrue(jobs.handovers.entries().isEmpty())
        assertEquals(now, BookIds.find(book))
    }

    @Test
    fun anUnreadableComicInfoIsNamedAndTheBookLeftAsItWas() {
        val good = zip("Good.cbz", pages)
        val bad = zip("Bad.cbz", pages + ("ComicInfo.xml" to "<ComicInfo><Title>".toByteArray()))
        val typed = zip("Typed.cbz", pages + ("ComicInfo.xml" to "<!DOCTYPE ComicInfo><ComicInfo><Title>T</Title></ComicInfo>".toByteArray()))
        val before = listOf(bad, typed).map { it.readBytes() }
        val outcome = embed(good, bad, typed) as FileWork.Outcome.Done
        assertEquals(1, outcome.count)
        assertEquals(listOf("Bad.cbz", "Typed.cbz"), outcome.summary!!.infoKept)
        assertEquals(2, outcome.summary!!.unchanged)
        assertArrayEquals(before[0], bad.readBytes())
        assertArrayEquals(before[1], typed.readBytes())
        assertTrue(comicInfo(good).contains("YesAndRightToLeft"))
    }

    @Test
    fun anotherFormatFailsAndTheRestGoOn() {
        val rar = File(tmp.root, "Book.cbr").apply { writeBytes(minty.emanata.reader.Fixtures.rar5Bytes(*pages.toTypedArray())) }
        val good = zip("Good.cbz", pages)
        val outcome = embed(rar, good) as FileWork.Outcome.Failed
        assertEquals(1, outcome.done)
        assertTrue(outcome.error is InPlaceEmbed.Refused)
        assertTrue(comicInfo(good).contains("YesAndRightToLeft"))
    }

    @Test
    fun aBookWithEncryptedFilesIsNamedAsSuch() {
        val book = zip("Book.cbz", pages)
        val bytes = book.readBytes()
        // Its first entry marked as encrypted, before its bytes and in the directory.
        val at = bytes.indices.first { bytes[it] == 0x50.toByte() && bytes[it + 1] == 0x4B.toByte() && bytes[it + 2] == 1.toByte() && bytes[it + 3] == 2.toByte() }
        bytes[6] = 1
        bytes[at + 8] = 1
        book.writeBytes(bytes)
        val refused = (embed(book) as FileWork.Outcome.Failed).error as InPlaceEmbed.Refused
        assertEquals(InPlaceEmbed.Why.ENCRYPTED to "Book.cbz", refused.why to refused.book)
        assertArrayEquals(bytes, book.readBytes())
    }

    @Test
    fun aBookThatCannotBeWrittenIsRefusedUntouched() {
        val book = zip("Book.cbz", pages)
        val before = book.readBytes()
        assertTrue(book.setWritable(false))
        try {
            val outcome = embed(book) as FileWork.Outcome.Failed
            assertEquals(FileProblem.Kind.READ_ONLY, (outcome.error as FileProblem).kind)
            assertArrayEquals(before, book.readBytes())
        } finally {
            book.setWritable(true)
        }
    }

    @Test
    fun theMarkSaysEmbedAndKeepsAVerifiedChain() {
        val book = zip("Book.cbz", pages)
        assertTrue(OutputMarks.write(book, ByteArray(0), listOf(OutputMarks.Operation.COMPACT), BookIds.xxh3))
        embed(book) as FileWork.Outcome.Done
        assertEquals("Emanata", OutputMarks.verified(book, BookIds.xxh3).compactedBy)
    }

    @Test
    fun aWriteTheAppStoppedMidwayIsUndoneAtTheNextStartAndTheDataStays() {
        val book = zip("Book.cbz", pages + ("ComicInfo.xml" to info))
        val old = ref(book)
        library.setFavorite(old, true)
        val original = book.readBytes()
        // As the queued job would, but stopped once the tail is half written.
        val stopping = InPlaceEmbed(File(context.filesDir, "embed-journals")) { if (it == InPlaceEmbed.Step.PART_WRITTEN) throw StoppedHere() }
        val plan = ArchiveReader.open(book, "UTF-8")!!.use { stopping.plan(book, it, Compactor.Embedding("T", null) { rtl }) }
        try {
            stopping.write(plan)
        } catch (e: StoppedHere) {
            // The app is gone.
        }
        assertFalse(original.contentEquals(book.readBytes()))
        // The next start.
        FileJobs(context, library, Prefs(context)).recover()
        assertArrayEquals(original, book.readBytes())
        assertEquals(old.id, bookId(book))
        assertTrue(library.isFavorite(old.id))
        assertTrue(File(context.filesDir, "embed-journals").listFiles().isNullOrEmpty())
    }

    @Test
    fun aBookWaitingToBePutBackKeepsItsDataUntilItIs() {
        val book = zip("Book.cbz", pages + ("ComicInfo.xml" to info))
        val old = ref(book)
        library.setFavorite(old, true)
        val original = book.readBytes()
        // Stopped once written and checked, before the journal went.
        jobs.embedSteps = { if (it == InPlaceEmbed.Step.CHECKED) throw StoppedHere() }
        assertThrows(StoppedHere::class.java) { embed(book) }
        assertFalse(original.contentEquals(book.readBytes()))
        // The next start, the book not writable for now.
        assertTrue(book.setWritable(false))
        try {
            FileJobs(context, library, Prefs(context)).recover()
        } finally {
            book.setWritable(true)
        }
        assertTrue(library.isFavorite(old.id))
        assertEquals(1, jobs.handovers.entries().size)
        // A later start.
        FileJobs(context, library, Prefs(context)).recover()
        assertArrayEquals(original, book.readBytes())
        assertTrue(library.isFavorite(old.id))
        assertTrue(jobs.handovers.entries().isEmpty())
        assertTrue(File(context.filesDir, "embed-journals").listFiles().isNullOrEmpty())
    }

    @Test
    fun aFailedWriteLeavesNoDataWaitingOnceTheBookIsOpened() {
        val book = zip("Book.cbz", pages + ("ComicInfo.xml" to info))
        val old = ref(book)
        library.setFavorite(old, true)
        val original = book.readBytes()
        jobs.embedSteps = { if (it == InPlaceEmbed.Step.WRITTEN) throw IOException("Failed") }
        assertTrue(embed(book) is FileWork.Outcome.Failed)
        assertArrayEquals(original, book.readBytes())
        jobs.recoverAt(book.absolutePath)
        assertTrue(jobs.handovers.entries().isEmpty())
        assertTrue(library.isFavorite(old.id))
    }

    /** A book whose pages are named in Shift_JIS, without the UTF-8 flag. */
    private fun shiftJis(): Pair<File, List<String>> {
        val names = listOf("ページ01.png", "ページ02.png", "ページ10.png")
        val book = File(tmp.root, "Book.cbz")
        ZipOutputStream(book.outputStream(), charset("Shift_JIS")).use { zip ->
            for ((name, data) in names.zip(pages.map { it.second })) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(data)
                zip.closeEntry()
            }
        }
        return book to names
    }

    @Test
    fun theBooksOwnCharsetStaysWithItsNames() {
        val (book, names) = shiftJis()
        val old = ref(book)
        library.setNameCharset(old, "Shift_JIS")
        embed(book) as FileWork.Outcome.Done
        val now = bookId(book)
        assertNotEquals(old.id, now)
        assertEquals("Shift_JIS", library.nameCharset(now))
        // Read as the app reads it: the names as they were, in their order.
        val read = ArchiveReader.open(book, NameCharset.forBook(now, "UTF-8"))!!.use { r -> r.entries.map { it.path }.filter { it.endsWith(".png") } }
        assertEquals(names, read)
    }

    @Test
    fun aBookStoppedBeforeItsDataFollowedKeepsItsCharsetAtTheNextStart() {
        val (book, _) = shiftJis()
        val old = ref(book)
        library.setFavorite(old, true)
        library.setNameCharset(old, "Shift_JIS")
        jobs.embedSteps = { if (it == InPlaceEmbed.Step.DONE) throw StoppedHere() }
        assertThrows(StoppedHere::class.java) { embed(book) }
        val now = bookId(book)
        assertNotEquals(old.id, now)
        assertTrue(library.isFavorite(old.id))
        // The next start.
        FileJobs(context, library, Prefs(context)).recover()
        assertTrue(library.isFavorite(now))
        assertEquals("Shift_JIS", library.nameCharset(now))
        assertTrue(jobs.handovers.entries().isEmpty())
    }

    @Test
    fun firstPageAloneIsNotEmbeddedInAFileKeepingAHiddenFirstPage() {
        val book = zip("Book.cbz", pages)
        val paths = listOf(book.absolutePath)
        fun first(file: File) = ComicInfo.parse(comicInfo(file).toByteArray()).emanata!!.firstAlone
        library.setFirstPageAlone(ref(book), false)
        library.setHiddenPages(ref(book), setOf(0), 3)
        assertTrue(jobs.embedInPlace(paths, emptyMap(), jobs.look(paths), Going) is FileWork.Outcome.Done)
        assertNull(first(book))
        library.setHiddenPages(ref(book), emptySet(), 3)
        assertTrue(jobs.embedInPlace(paths, emptyMap(), jobs.look(paths), Going) is FileWork.Outcome.Done)
        assertEquals(false, first(book))
        // Left out of a rebuild, the hidden page is not the new file's first.
        library.setHiddenPages(ref(book), setOf(0), 3)
        val skipped = jobs.rebuild(paths, FileJobs.Rebuild.REPACK, false, true, jobs.look(paths), Going, embed = FileJobs.Embed(emptyMap()))
        assertTrue(skipped is FileWork.Outcome.Done)
        assertEquals(false, first(File(tmp.root, "Book (repacked).cbz")))
    }

    /** What a book made on another device holds: choices this library knows nothing of. */
    private fun made(folder: String = "", fields: String = ""): Pair<EmanataData, List<Pair<String, ByteArray>>> {
        val all = (pages + ("11.png" to page(4))).map { folder + it.first to it.second }
        val verdict = Verdict(Seam.MATCH, 0.8)
        val entries = all.mapIndexed { i, (name, data) -> ArchiveEntry(name, data.size.toLong(), i, CRC32().apply { update(data) }.value) }
        val data = EmanataData(
            pages = PagesHash.of(entries, BookIds.xxh3), direction = rtl.direction, cover = all[1].first, firstAlone = false, alone = setOf(all[0].first), pairs = listOf(all[2].first to all[3].first),
            seams = listOf(EmanataData.Seam(all[0].first, all[1].first, verdict, verdict)), sizes = all.associate { it.first to it.second.size.toLong() }
        )
        return data to all + ("${folder}ComicInfo.xml" to "<ComicInfo>$fields${data.xml()}</ComicInfo>".toByteArray())
    }

    private fun assertHolds(data: EmanataData, file: File) {
        val now = ComicInfo.parse(comicInfo(file).toByteArray()).emanata!!
        assertEquals(file.name, data.copy(tool = now.tool, written = now.written), now)
    }

    @Test
    fun embeddingIntoABookNeverOpenedKeepsWhatItsFileSays() {
        val (data, files) = made()
        val book = zip("Book.cbz", files)
        val paths = listOf(book.absolutePath)
        assertTrue(jobs.rebuild(paths, FileJobs.Rebuild.REPACK, false, false, jobs.look(paths), Going, embed = FileJobs.Embed()) is FileWork.Outcome.Done)
        assertHolds(data, File(tmp.root, "Book (repacked).cbz"))
        assertTrue(jobs.embedInPlace(paths, emptyMap(), jobs.look(paths), Going) is FileWork.Outcome.Done)
        assertHolds(data, book)
        // Confirmed in the dialog as it offers it.
        val offered = EmbedSources(context, library, Prefs(context)).proposal(book.absolutePath, folder = false)
        assertTrue(offered.embedded)
        assertTrue(embed(book) { offered.best } is FileWork.Outcome.Done)
        assertHolds(data, book)
    }

    @Test
    fun embeddingIntoABookZippedWithItsFolderKeepsWhatItsFileSays() {
        val (data, files) = made("Book/", "<Series>Sample</Series><Number>3</Number>")
        val sources = EmbedSources(context, library, Prefs(context))
        for (reviewed in listOf(false, true)) {
            val book = zip("Book $reviewed.cbz", files)
            val paths = listOf(book.absolutePath)
            val answers = if (reviewed) mapOf(book.absolutePath to sources.proposal(book.absolutePath, folder = false).best) else emptyMap()
            val outcome = jobs.embedInPlace(paths, answers, jobs.look(paths), Going) as FileWork.Outcome.Done
            assertEquals(emptyList<String>(), outcome.summary!!.infoKept)
            assertHolds(data, book)
            val now = ArchiveReader.open(book, "UTF-8")!!.use { ComicInfo.read(it) }!!
            assertEquals("Sample" to "3", now.series to now.number)
        }
    }

    @Test
    fun packingAFolderKeepsWhatItsComicInfoSays() {
        val (data, files) = made()
        val sources = EmbedSources(context, library, Prefs(context))
        for (reviewed in listOf(false, true)) {
            val dir = tmp.newFolder("Loose $reviewed")
            for ((name, bytes) in files) File(dir, name).writeBytes(bytes)
            val best = if (reviewed) mapOf(dir.absolutePath to sources.proposal(dir.absolutePath, folder = true).best) else emptyMap()
            val plan = FileJobs.PackPlan(dir.absolutePath, "${dir.name}.cbz")
            assertTrue(jobs.pack(listOf(plan), false, jobs.look(listOf(dir.absolutePath)), Going, FileJobs.Embed(best)) is FileWork.Outcome.Done)
            // Files have no CRC-32 to bind them by: First page alone is not taken.
            assertHolds(data.copy(firstAlone = null), File(tmp.root, "${dir.name}.cbz"))
        }
    }

    @Test
    fun whatIsEmbeddedInALongBookIsReadAgain() {
        val names = (1..1_500).map { "Sample Omnibus - page %04d.png".format(it) }
        val book = zip("Long.cbz", names.map { it to page(it.hashCode()).copyOf(50) })
        library.setCoverPage(ref(book), 5)
        storeSeams(book, names)
        val paths = listOf(book.absolutePath)
        repeat(2) {
            val outcome = jobs.embedInPlace(paths, emptyMap(), jobs.look(paths), Going) as FileWork.Outcome.Done
            assertEquals(emptyList<String>(), outcome.summary!!.infoKept)
            val data = ArchiveReader.open(book, "UTF-8")!!.use { ComicInfo.read(it) }!!.emanata!!
            assertEquals(names[5], data.cover)
            assertEquals(names.size - 2, data.seams.size)
        }
    }

    /** Stores a verdict for every seam between [names] in [book] but the last, which stays unchecked. */
    private fun storeSeams(book: File, names: List<String>) {
        val found = PageSeams.Found(names.size)
        for (i in 0 until names.size - 2) found.set(i, Verdict(Seam.MATCH, 0.8), Verdict(Seam.NO_MATCH, 0.4))
        PageSeams(PageSeams.dirIn(context.cacheDir)).write("id:${bookId(book).hex}", names, found)
    }

    @Test
    fun seamVerdictsKnownForTheBookAreEmbedded() {
        val book = zip("Book.cbz", pages + ("ComicInfo.xml" to info))
        val names = pages.map { it.first }
        storeSeams(book, names)
        embed(book) as FileWork.Outcome.Done
        val data = ComicInfo.parse(comicInfo(book).toByteArray()).emanata!!
        assertEquals(listOf(EmanataData.Seam("01.png", "02.png", Verdict(Seam.MATCH, 0.8), Verdict(Seam.NO_MATCH, 0.4))), data.seams)
        assertEquals(setOf("01.png", "02.png"), data.sizes.keys)
    }

    @Test
    fun aRebuildEmbedsTheSeamsOfPagesItCopiedAsTheyWere() {
        val book = zip("Book.cbz", pages)
        val names = pages.map { it.first }
        storeSeams(book, names)
        val paths = listOf(book.absolutePath)
        val outcome = jobs.rebuild(paths, FileJobs.Rebuild.REPACK, false, false, jobs.look(paths), Going, embed = FileJobs.Embed(mapOf(book.absolutePath to rtl)))
        assertTrue(outcome is FileWork.Outcome.Done)
        val data = ComicInfo.parse(comicInfo(File(tmp.root, "Book (repacked).cbz")).toByteArray()).emanata!!
        assertEquals(listOf("01.png" to "02.png"), data.seams.map { it.a to it.b })
    }

    @Test
    fun seamsStoredForAnotherPageListAreNotEmbedded() {
        val book = zip("Book.cbz", pages)
        storeSeams(book, listOf("01.png", "02.png"))
        embed(book) as FileWork.Outcome.Done
        assertTrue(ComicInfo.parse(comicInfo(book).toByteArray()).emanata!!.seams.isEmpty())
    }

    /** The direction noted as embedded in [file]. */
    private fun noted(file: File) = library.embeddedDirection(bookId(file))

    @Test
    fun theDirectionWrittenIsNotedAsTheFilesOwn() {
        val book = zip("Book.cbz", pages)
        library.setEmbedSeeded(ref(book), ReadingDirection.LTR)
        assertTrue(embed(book) is FileWork.Outcome.Done)
        assertEquals(ReadingDirection.RTL, noted(book))
        // One not confirmed is none the file vouches for.
        assertTrue(embed(book) { BookMetadata(rtl.direction!!.copy(vetted = false)) } is FileWork.Outcome.Done)
        assertNull(noted(book))
        assertTrue(library.embedSeeded(bookId(book)))
        // A book never opened has its data read in on the first open.
        val unseen = zip("Unseen.cbz", listOf("01.png" to page(7)))
        assertTrue(embed(unseen) is FileWork.Outcome.Done)
        assertFalse(library.embedSeeded(bookId(unseen)))
    }

    @Test
    fun theDirectionWrittenIsNotedThoughTheAppStoppedFirst() {
        val book = zip("Book.cbz", pages)
        library.setEmbedSeeded(ref(book), ReadingDirection.LTR)
        library.setFavorite(ref(book), true)
        jobs.embedSteps = { if (it == InPlaceEmbed.Step.DONE) throw StoppedHere() }
        assertThrows(StoppedHere::class.java) { embed(book) }
        assertNull(noted(book))
        FileJobs(context, library, Prefs(context)).recover()
        assertEquals(ReadingDirection.RTL, noted(book))
    }

    @Test
    fun aRebuildNotesTheDirectionItEmbedded() {
        fun repack(book: File, embed: FileJobs.Embed?): File {
            library.setEmbedSeeded(ref(book), ReadingDirection.LTR)
            val paths = listOf(book.absolutePath)
            assertTrue(jobs.rebuild(paths, FileJobs.Rebuild.REPACK, false, false, jobs.look(paths), Going, embed = embed) is FileWork.Outcome.Done)
            return File(tmp.root, "${book.nameWithoutExtension} (repacked).cbz")
        }
        fun rtlFor(book: File) = FileJobs.Embed(mapOf(book.absolutePath to rtl))
        val a = zip("A.cbz", pages)
        assertEquals(ReadingDirection.RTL, noted(repack(a, rtlFor(a))))
        // Without Embed metadata the file says what it said.
        assertEquals(ReadingDirection.LTR, noted(repack(zip("B.cbz", listOf("01.png" to page(8))), null)))
        // A ComicInfo.xml that cannot be read is kept, and nothing embedded.
        val c = zip("C.cbz", listOf("01.png" to page(9), "ComicInfo.xml" to "<ComicInfo><Title>".toByteArray()))
        assertEquals(ReadingDirection.LTR, noted(repack(c, rtlFor(c))))
    }

    private class StoppedHere : Error("Stopped")
}
