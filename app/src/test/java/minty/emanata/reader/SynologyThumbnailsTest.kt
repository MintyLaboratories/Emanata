package minty.emanata.reader

import minty.emanata.compact.Compactor
import minty.emanata.compact.FlatNames
import minty.emanata.meta.PagesHash
import minty.emanata.reader.Fixtures.entry
import minty.emanata.reader.Fixtures.synology
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** The thumbnails a Synology NAS keeps in `@eaDir` folders are no pages wherever pages are listed; folders named much like it hold pages. */
class SynologyThumbnailsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val thumbnails = listOf(
        "@eaDir/001.jpg/SYNOFILE_THUMB_M.jpg", "Book/@eaDir/001.jpg/SYNOFILE_THUMB_XL.jpg", "@eadir/a.jpg", "Book/@EADIR/a.png",
        "Book\\@eaDir\\a.jpg", "./@eaDir/a.jpg", "@eaDir/Part 2.cbz"
    )

    private val pages = listOf(
        "eaDir/001.jpg", "@eaDirs/001.jpg", "My @eaDir/001.jpg", "@eaDir 2/001.jpg", "eaDir.jpg", "@eaDir.jpg", "Book/The eaDir Story/001.jpg"
    )

    @Test
    fun everyPageListAgrees() {
        for (path in thumbnails) {
            assertTrue(path, ArchiveJunk.isJunk(path, 10))
            assertTrue(path, FlatNames.isJunk(path))
            assertFalse(path, PagesHash.isPage(path, 10))
        }
        for (path in pages) {
            assertFalse(path, ArchiveJunk.isJunk(path, 10))
            assertFalse(path, FlatNames.isJunk(path))
            assertTrue(path, PagesHash.isPage(path, 10))
        }
        assertEquals(pages.indices.toSet(), Compactor.pagesOf((pages + thumbnails).map { it to 10L }).toSet())
    }

    /** A folder zipped whole, as each kind of archive; the thumbnails would read before pages named by letters. */
    private fun books(vararg entries: Pair<String, ByteArray>): List<File> = listOf(
        Fixtures.zip(File(tmp.root, "book.cbz"), *entries),
        Fixtures.sevenZip(File(tmp.root, "book.cb7"), *entries),
        File(tmp.root, "book.cbr").apply { writeBytes(Fixtures.rar5Bytes(*entries)) }
    )

    @Test
    fun theReaderAndThePageCountLeaveThemOut() {
        val entries = synology("Book/p1.jpg") + synology("Book/p2.jpg") + entry("Book/@eaDir/Part 2.cbz") + entry("Book/p1.jpg") + entry("Book/p2.jpg")
        for (book in books(*entries.toTypedArray())) {
            ArchiveSource(ArchiveReader.open(book, "UTF-8")!!).use { src ->
                assertEquals(book.name, listOf("Book/p1.jpg", "Book/p2.jpg"), src.pagePaths)
                assertEquals(book.name, "Book/p1.jpg", src.readPage(0) { String(it.readBytes()) })
            }
            assertEquals(book.name, 2, BookFactsReader.read(book, "UTF-8", tmp.newFolder()).pages)
        }
    }

    @Test
    fun aBookOfNothingElseHasNoPages() {
        for (book in books(*synology("Book/p1.jpg").toTypedArray())) {
            ArchiveSource(ArchiveReader.open(book, "UTF-8")!!).use { assertEquals(book.name, 0, it.pageCount) }
            assertEquals(book.name, 0, BookFactsReader.read(book, "UTF-8", tmp.newFolder()).pages)
        }
    }
}
