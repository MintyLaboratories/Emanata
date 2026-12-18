package minty.emanata.ui

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import minty.emanata.compact.PageWork
import minty.emanata.data.BookFactsCache
import minty.emanata.data.Library
import minty.emanata.data.Prefs
import minty.emanata.data.ReadingDirection
import minty.emanata.files.FileWork
import minty.emanata.meta.BookMetadata
import minty.emanata.meta.ComicInfoWriter
import minty.emanata.meta.EmbeddedSeed
import minty.emanata.reader.ComicInfo
import minty.emanata.reader.ZipReader
import minty.emanata.testing.FakeImages
import minty.emanata.testing.FakeJxl
import minty.emanata.testing.Xxh3Port
import org.junit.Assert.assertEquals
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
 * A book embedded through Convert and read back with the app's reader: every field another tool
 * wrote, standard or not, comes back equal; only `Manga`, `PageCount` and `<Pages>` change, as
 * Emanata owns them; Emanata's data reads back as written and bound to the new file's pages.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class EmbedRoundTripTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var context: Context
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
        jobs = FileJobs(context, Library(context), Prefs(context)) { PageWork(FakeJxl(), FakeImages()) }
    }

    private val names = listOf("01.png", "02.png", "03.png", "04.png")

    private fun page(n: Int) = ByteArray(2000 + n * 10) { ((it * 13 + n) % 249).toByte() }

    /** Every ComicInfo v2.1 field but those Emanata owns, each with a value of its own. */
    private val standard = ComicInfoWriter.ORDER.filter { it !in ComicInfoWriter.OWNED }.map { name ->
        name to when (name) {
            "Year" -> "1999"
            "Month" -> "7"
            "Day" -> "4"
            "Count", "AlternateCount" -> "12"
            "CommunityRating" -> "4.5"
            "BlackAndWhite" -> "No"
            "AgeRating" -> "Teen"
            "Summary" -> "Line one & <two>\nLine three"
            else -> "$name value"
        }
    }

    /** Fields no schema defines: an unofficial one other readers use, and a prefixed one whose namespace is not declared. */
    private val extras = listOf("SeriesSort" to "Sort key", "ty:PublishingStatusTachiyomi" to "Ongoing")

    private val source: ByteArray = buildString {
        append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<ComicInfo>\n  <!-- kept as written -->\n")
        for ((name, value) in standard) {
            append("  <$name>").append(ComicInfoWriter.escape(value, attribute = false)).append("</$name>\n")
            if (name == "Web") append("  <PageCount>99</PageCount>\n")
        }
        append("  <Pages>\n    <Page Image=\"0\" Type=\"FrontCover\" Key=\"01.png\" />\n    <Page Image=\"1\" Type=\"Story\" Key=\"02.png\" Bookmark=\"Chapter\" PagePosition=\"Near\" />\n  </Pages>\n")
        for ((name, value) in extras) append("  <$name>$value</$name>\n")
        append("</ComicInfo>\n")
    }.toByteArray()

    private fun book(name: String): File {
        val file = File(tmp.root, name)
        ZipOutputStream(file.outputStream()).use { zip ->
            for ((path, data) in names.mapIndexed { i, n -> n to page(i) } + ("ComicInfo.xml" to source)) {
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

    private val reviewed = BookMetadata(
        BookMetadata.Direction(ReadingDirection.RTL, BookMetadata.From.BOOK),
        cover = "02.png",
        alone = setOf("04.png"),
        pairedWithNext = setOf("01.png")
    )

    private fun assertRoundTrips(file: File) {
        val before = ComicInfo.parse(source)
        val (after, seed) = ZipReader(file, "UTF-8").use { r ->
            val info = ComicInfo.read(r)!!
            info to EmbeddedSeed.of(info, names, r.entries, Xxh3Port)!!
        }
        // Every field equal, in the file's order, but those Emanata owns.
        val owned = setOf("pagecount", "manga")
        assertEquals(before.fields.filter { it.first.lowercase() !in owned }, after.fields.filter { it.first.lowercase() !in owned })
        assertEquals(standard.map { it.first } + extras.map { it.first }, after.fields.map { it.first }.filter { it.lowercase() !in owned })
        assertEquals(ComicInfo.Manga.YES_RTL, after.manga)
        assertEquals(4, after.pageCount)
        // The comment stays; another tool's page attributes follow their page.
        val text = ZipFile(file).use { z -> String(z.getInputStream(z.getEntry("ComicInfo.xml")).readBytes()) }
        assertTrue(text.contains("<!-- kept as written -->"))
        val second = after.pages[1]
        assertEquals("Chapter", second.attribute("Bookmark"))
        assertEquals("Near", second.attribute("PagePosition"))
        // The thumbnail (02.png) travels in Emanata's element only; the other tool's types stay.
        assertEquals(listOf("FrontCover", "Story", null, null), after.pages.map { it.type })
        assertEquals(names, after.pages.map { it.key })
        assertEquals(names.indices.map { page(it).size.toLong() }, after.pages.map { it.size })
        // Emanata's data as written, bound to these pages.
        val data = after.emanata!!
        assertEquals(BookMetadata.Direction(ReadingDirection.RTL, BookMetadata.From.BOOK, vetted = true), data.direction)
        assertEquals("02.png", data.cover)
        assertEquals(setOf("04.png"), data.alone)
        assertEquals(listOf("01.png" to "02.png"), data.pairs)
        assertTrue(seed.bound)
        assertEquals(1, seed.cover)
        assertEquals(setOf(3), seed.alone)
        assertEquals(setOf(0), seed.paired)
    }

    @Test
    fun aRebuildRoundTrips() {
        val a = book("A.cbz")
        val paths = listOf(a.absolutePath)
        val outcome = jobs.rebuild(paths, FileJobs.Rebuild.REPACK, false, false, jobs.look(paths), Going, embed = FileJobs.Embed(mapOf(a.absolutePath to reviewed)))
        assertTrue(outcome.toString(), outcome is FileWork.Outcome.Done)
        assertRoundTrips(File(tmp.root, "A (repacked).cbz"))
    }

    @Test
    fun embeddingInPlaceRoundTrips() {
        val a = book("A.cbz")
        val paths = listOf(a.absolutePath)
        val outcome = jobs.embedInPlace(paths, mapOf(a.absolutePath to reviewed), jobs.look(paths), Going)
        assertTrue(outcome.toString(), outcome is FileWork.Outcome.Done)
        assertRoundTrips(a)
    }
}
