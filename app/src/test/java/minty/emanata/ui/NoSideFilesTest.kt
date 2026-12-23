package minty.emanata.ui

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import minty.emanata.compact.PageWork
import minty.emanata.data.Library
import minty.emanata.data.Prefs
import minty.emanata.data.ReadingDirection
import minty.emanata.files.FileWork
import minty.emanata.meta.BookMetadata
import minty.emanata.net.FakeRemoteFs
import minty.emanata.net.Remotes
import minty.emanata.testing.FakeImages
import minty.emanata.testing.FakeJxl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Every operation that writes metadata changes only the archive it was asked to write: no
 * sidecar file, hidden file or leftover beside it or anywhere under the books' folder, and
 * every other file there byte for byte as it was. Metadata lives inside the archive only
 * (its ComicInfo.xml and comment); what the app keeps to undo or follow a write stays in its
 * own folders.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class NoSideFilesTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var jobs: FileJobs
    private lateinit var books: File

    private object Going : FileWork.Progress {
        override val alive = true

        override fun report(done: Long, total: Long) = Unit

        override fun stoppable(can: Boolean) = Unit

        override fun item(name: String, index: Int, count: Int) = Unit
    }

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit().clear().commit()
        jobs = FileJobs(context, Library(context), Prefs(context)) { PageWork(FakeJxl(), FakeImages()) }
        books = tmp.newFolder("books")
        // Neighbors that must stay as they are.
        File(books, "Other.cbz").writeBytes(zipBytes(listOf("1.png" to page(9))))
        File(books, "notes.txt").writeText("neighbor")
        File(books, "Series").mkdirs()
        File(books, "Series/Issue 1.cbz").writeBytes(zipBytes(listOf("1.png" to page(8))))
    }

    private fun page(n: Int) = ByteArray(4000) { ((it * 5 + n) % 241).toByte() }

    private val pages = listOf("01.png" to page(1), "02.png" to page(2), "10.png" to page(3))

    /** A JPEG as far as its first bytes tell, that the fake transcode shrinks. */
    private val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()) + ByteArray(3000) { (it % 40).toByte() }

    private val info = "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<ComicInfo>\n  <Title>Sample</Title>\n</ComicInfo>\n".toByteArray()

    private val rtl = BookMetadata(BookMetadata.Direction(ReadingDirection.RTL, BookMetadata.From.BOOK))

    private fun zipBytes(entries: List<Pair<String, ByteArray>>): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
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
        return out.toByteArray()
    }

    private fun book(name: String = "Book.cbz", withInfo: Boolean = true): File =
        File(books, name).apply { writeBytes(zipBytes((if (withInfo) listOf("ComicInfo.xml" to info) else emptyList()) + pages)) }

    /** Every file and folder under [books], hidden ones included, by its relative path: the MD5 of a file's bytes, "dir" for a folder. */
    private fun listing(): Map<String, String> = books.walkTopDown().filter { it != books }.associate { f ->
        f.relativeTo(books).invariantSeparatorsPath to if (f.isDirectory) "dir" else MessageDigest.getInstance("MD5").digest(f.readBytes()).joinToString("") { "%02x".format(it) }
    }

    /** Asserts that between [before] and now only [changed] changed, [added] appeared and [removed] went. */
    private fun assertOnly(before: Map<String, String>, changed: Set<String> = emptySet(), added: Set<String> = emptySet(), removed: Set<String> = emptySet()) {
        val after = listing()
        assertEquals("added", added, after.keys - before.keys)
        assertEquals("removed", removed, before.keys - after.keys)
        for (path in before.keys.intersect(after.keys)) {
            if (path in changed) assertNotEquals(path, before[path], after[path]) else assertEquals(path, before[path], after[path])
        }
    }

    private fun comicInfo(file: File): String = ZipFile(file).use { z -> String(z.getInputStream(z.getEntry("ComicInfo.xml")).readBytes()) }

    @Test
    fun embeddingInPlaceWritesOnlyTheBook() {
        val withInfo = book("Book.cbz")
        val without = book("Bare.cbz", withInfo = false)
        val before = listing()
        val paths = listOf(withInfo.absolutePath, without.absolutePath)
        val outcome = jobs.embedInPlace(paths, paths.associateWith { rtl }, jobs.look(paths), Going)
        assertTrue(outcome is FileWork.Outcome.Done)
        assertOnly(before, changed = setOf("Book.cbz", "Bare.cbz"))
        for (b in listOf(withInfo, without)) assertTrue(comicInfo(b).contains("YesAndRightToLeft"))
    }

    @Test
    fun aRebuildInPlaceWithEmbedWritesOnlyTheBook() {
        val b = book()
        val before = listing()
        val paths = listOf(b.absolutePath)
        val outcome = jobs.rebuild(paths, FileJobs.Rebuild.REPACK, true, false, jobs.look(paths), Going, embed = FileJobs.Embed(mapOf(b.absolutePath to rtl)))
        assertTrue(outcome.toString(), outcome is FileWork.Outcome.Done)
        assertOnly(before, changed = setOf("Book.cbz"))
        assertTrue(comicInfo(b).contains("YesAndRightToLeft"))
    }

    @Test
    fun aRebuildBesideWithEmbedAddsOnlyTheNewBook() {
        val b = book()
        val before = listing()
        val paths = listOf(b.absolutePath)
        val outcome = jobs.rebuild(paths, FileJobs.Rebuild.REPACK, false, false, jobs.look(paths), Going, embed = FileJobs.Embed(mapOf(b.absolutePath to rtl)))
        assertTrue(outcome.toString(), outcome is FileWork.Outcome.Done)
        assertOnly(before, added = setOf("Book (repacked).cbz"))
        assertTrue(comicInfo(File(books, "Book (repacked).cbz")).contains("YesAndRightToLeft"))
    }

    @Test
    fun compactingInPlaceWritesOnlyTheBook() {
        val b = book().apply { writeBytes(zipBytes(listOf("ComicInfo.xml" to info, "1.jpg" to jpeg))) }
        val before = listing()
        val outcome = jobs.rebuild(listOf(b.absolutePath), FileJobs.Rebuild.COMPACT, true, false, jobs.look(listOf(b.absolutePath)), Going)
        assertEquals(1, (outcome as FileWork.Outcome.Done).count)
        assertOnly(before, changed = setOf("Book.cbz"))
    }

    /** The same folder served as a share: written back beside the book, in its place, and not at all. */
    @Test
    fun aBookOnAShareChangesOnlyItsOwnFiles() {
        Remotes.serve(listOf(FakeRemoteFs.share())) { FakeRemoteFs(books) }
        val output = tmp.newFolder("out")
        Prefs(ApplicationProvider.getApplicationContext()).outputLocation = output.path
        try {
            book()
            val path = "/net/s1/Book.cbz"
            val embed = FileJobs.Embed(mapOf(path to rtl))
            fun repack(inPlace: Boolean, writeBack: Set<String>) {
                val outcome = jobs.rebuild(listOf(path), FileJobs.Rebuild.REPACK, inPlace, false, jobs.look(listOf(path)), Going, embed = embed, writeBack = writeBack)
                assertEquals(outcome.toString(), 1, (outcome as FileWork.Outcome.Done).count)
            }
            val before = listing()
            repack(inPlace = false, writeBack = emptySet())
            assertOnly(before)
            assertEquals(listOf("!Converted", "Book.cbz"), output.walkTopDown().drop(1).map { it.name }.toList())
            assertTrue(comicInfo(File(output, "!Converted/Book.cbz")).contains("YesAndRightToLeft"))
            repack(inPlace = false, writeBack = setOf("s1"))
            assertOnly(before, added = setOf("Book (repacked).cbz"))
            val beside = listing()
            repack(inPlace = true, writeBack = setOf("s1"))
            assertOnly(beside, changed = setOf("Book.cbz"))
            assertTrue(comicInfo(File(books, "Book.cbz")).contains("YesAndRightToLeft"))
        } finally {
            Remotes.serve(emptyList()) { throw AssertionError("no shares") }
        }
    }

    @Test
    fun packingAFolderWithEmbedAddsOnlyItsBook() {
        val dir = File(books, "Loose").apply { mkdirs() }
        for ((name, bytes) in pages) File(dir, name).writeBytes(bytes)
        val before = listing()
        val plans = listOf(FileJobs.PackPlan(dir.absolutePath, "Loose.cbz"))
        val outcome = jobs.pack(plans, false, jobs.look(plans.map { it.folder }), Going, embed = FileJobs.Embed(mapOf(dir.absolutePath to rtl)))
        assertTrue(outcome.toString(), outcome is FileWork.Outcome.Done)
        // The folder goes once packed: its files are in the new book.
        assertOnly(before, added = setOf("Loose.cbz"), removed = before.keys.filter { it == "Loose" || it.startsWith("Loose/") }.toSet())
        assertTrue(comicInfo(File(books, "Loose.cbz")).contains("YesAndRightToLeft"))
    }
}
