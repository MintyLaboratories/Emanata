package minty.emanata.ui

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import minty.emanata.ai.AiPicks
import minty.emanata.ai.AiStep
import minty.emanata.ai.ChainKind
import minty.emanata.compact.PageWork
import minty.emanata.data.BookFactsCache
import minty.emanata.data.Bookmark
import minty.emanata.data.FolderLayout
import minty.emanata.data.HistoryItem
import minty.emanata.data.Library
import minty.emanata.data.Prefs
import minty.emanata.data.ReaderLayout
import minty.emanata.data.SpreadOverrides
import minty.emanata.files.FileWork
import minty.emanata.reader.Adjustments
import minty.emanata.reader.ComicInfo
import minty.emanata.testing.FakeImages
import minty.emanata.testing.FakeJxl
import minty.emanata.testing.ref
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * What "Embed metadata" writes never depends on a book's personal data (F964): two books alike
 * but for every private field the library keeps get the same ComicInfo.xml and mark, unreviewed,
 * through a rebuild and in place.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class EmbedPrivacyTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var library: Library
    private lateinit var prefs: Prefs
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
        prefs = Prefs(context)
        prefs.perSeries = true
        jobs = FileJobs(context, library, prefs) { PageWork(FakeJxl(), FakeImages()) }
    }

    private val names = listOf("01.png", "02.png", "03.png", "04.png")

    private fun page(n: Int) = ByteArray(3000) { ((it * 7 + n) % 251).toByte() }

    private val info = "<ComicInfo>\n  <Title>Sample</Title>\n  <Tags>shared, tags</Tags>\n</ComicInfo>\n".toByteArray()

    /** A book of [names] and a ComicInfo.xml in folder [dir], its entries dated [time] (so books alike in content get Book IDs of their own). */
    private fun book(dir: File, name: String, time: Long): File {
        dir.mkdirs()
        val file = File(dir, name)
        ZipOutputStream(file.outputStream()).use { zip ->
            for ((path, data) in names.mapIndexed { i, n -> n to page(i) } + ("ComicInfo.xml" to info)) {
                zip.putNextEntry(
                    ZipEntry(path).apply {
                        method = ZipEntry.STORED
                        size = data.size.toLong()
                        crc = CRC32().apply { update(data) }.value
                        this.time = time
                    }
                )
                zip.write(data)
                zip.closeEntry()
            }
        }
        return file
    }

    private val secret = "private-note-4711"
    private val secretModel = "private-model-4711"

    /** The choices that are embedded: a direction set for the book, a chosen cover, spread choices. */
    private fun embeddedChoices(book: File) {
        val r = ref(book)
        library.setBookLayout(r, FolderLayout.Frozen(ReaderLayout(dir = ReaderLayout.DIR_RTL)))
        library.setCoverPage(r, 1)
        library.setSpreadOverrides(r, SpreadOverrides(alone = setOf(0), paired = setOf(2)))
    }

    /** Every personal value the library keeps for a book, none of which may be embedded. */
    private fun privateData(book: File) {
        val r = ref(book)
        library.setFavorite(r, true)
        library.setRead(r, true)
        library.addHistory(HistoryItem(book.absolutePath, book.name, 2, 4, 4711L, r.id))
        library.addBookmark(Bookmark(book.absolutePath, book.name, 1, secret, 4711L, r.id))
        library.setHiddenPages(r, setOf(1, 3), names.size)
        library.setAdjustments(r, Adjustments(11, 22, 33))
        library.setAiPicks(r, AiPicks(AiStep.entries.associateWith { secretModel }))
        library.setChainKind(r, ChainKind.MANGA)
        library.setTallStrip(r, true)
        library.setIgnoreSeams(r, true)
        library.setRepackDeclined(r)
        library.setNameCharset(r, "UTF-8")
        library.setFolderRead(book.parentFile!!.absolutePath, true)
        library.addReading(4711, 4)
    }

    private fun comicInfo(book: File): ByteArray = ZipFile(book).use { z -> z.getInputStream(z.getEntry("ComicInfo.xml")).readBytes() }

    private fun comment(book: File): String = ZipFile(book).use { it.comment.orEmpty() }

    /** The comment without the hash, which depends on the archive's directory (entry dates). */
    private fun unhashed(comment: String) = comment.replace(Regex("\\|\\s*[0-9a-fA-F]{16}\\s*]"), "| #]")

    /** What "Embed metadata" wrote for book [plain] and for [personal], its twin with private data. */
    private fun assertSameWritten(plain: File, personal: File) {
        val a = comicInfo(plain)
        val b = comicInfo(personal)
        assertArrayEquals(String(b), a, b)
        assertEquals(unhashed(comment(plain)), unhashed(comment(personal)))
        val text = String(b, Charsets.UTF_8)
        for (absent in listOf(secret, secretModel, "4711", "Bookmark", "Deleted", "Hidden", "hidden", "Adjust", "brightness", "History", "Favorite", "Read")) {
            assertFalse(absent, text.contains(absent))
        }
        // What is embedded is there: the direction, the thumbnail, the spread choices.
        val read = ComicInfo.parse(b)
        assertEquals(ComicInfo.Manga.YES_RTL, read.manga)
        val data = read.emanata!!
        assertEquals("02.png", data.cover)
        assertEquals(setOf("01.png"), data.alone)
        assertEquals(listOf("03.png" to "04.png"), data.pairs)
        assertEquals(emptyList<String>(), read.pages.mapNotNull { it.type })
        // Hidden pages are pages like any other: not marked, not left out.
        assertEquals(names, read.pages.map { it.key })
    }

    @Test
    fun aRebuildEmbedsNothingPersonal() {
        val plain = book(File(tmp.root, "S"), "A.cbz", 1_600_000_000_000)
        val personal = book(File(tmp.root, "S"), "B.cbz", 1_600_000_100_000)
        assertNotEquals(ref(plain).id, ref(personal).id)
        embeddedChoices(plain)
        embeddedChoices(personal)
        privateData(personal)
        val paths = listOf(plain.absolutePath, personal.absolutePath)
        val outcome = jobs.rebuild(paths, FileJobs.Rebuild.REPACK, false, false, jobs.look(paths), Going, embed = FileJobs.Embed())
        assertTrue(outcome.toString(), outcome is FileWork.Outcome.Done)
        assertSameWritten(File(plain.parentFile, "A (repacked).cbz"), File(personal.parentFile, "B (repacked).cbz"))
    }

    @Test
    fun embeddingInPlaceEmbedsNothingPersonal() {
        val plain = book(File(tmp.root, "S"), "A.cbz", 1_600_000_000_000)
        val personal = book(File(tmp.root, "S"), "B.cbz", 1_600_000_100_000)
        embeddedChoices(plain)
        embeddedChoices(personal)
        privateData(personal)
        val paths = listOf(plain.absolutePath, personal.absolutePath)
        val outcome = jobs.embedInPlace(paths, emptyMap(), jobs.look(paths), Going)
        assertTrue(outcome.toString(), outcome is FileWork.Outcome.Done)
        assertSameWritten(plain, personal)
    }
}
