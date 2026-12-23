package minty.emanata.util

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import minty.emanata.data.BookRef
import minty.emanata.data.FileFolder
import minty.emanata.data.Library
import minty.emanata.data.LibrarySnapshot
import minty.emanata.data.MissingBooks
import minty.emanata.net.FakeRemoteFs
import minty.emanata.net.Remotes
import minty.emanata.testing.bookId
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** What lists leave out: dot names everywhere, `~` books on shares only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class HiddenNamesTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var dir: File

    @Before
    fun setUp() {
        dir = tmp.newFolder("share")
        for (name in listOf("Book.cbz", "~Book.cbz", "~page.jpg", ".dot.cbz")) File(dir, name).writeBytes(ByteArray(10))
        File(dir, "~Folder").mkdirs()
        Remotes.serve(listOf(FakeRemoteFs.share())) { FakeRemoteFs(dir) }
    }

    @After
    fun tearDown() {
        Remotes.serve(emptyList()) { throw AssertionError("no shares") }
    }

    private fun shareFiles() = Remotes.list("/net/s1")

    @Test
    fun aTildeHidesBooksOnSharesOnly() {
        for (name in listOf("~a.cbz", "~a.CBR", "~a (2).pdf", ".a.cbz", ".a")) assertTrue(name, HiddenNames.isHidden(name, onShare = true))
        for (name in listOf("a.cbz", "a~.cbz", "~a", "~a.jpg", "~")) assertFalse(name, HiddenNames.isHidden(name, onShare = true))
        assertFalse(HiddenNames.isHidden(File("/storage/emulated/0/~a.cbz")))
        assertTrue(HiddenNames.isHidden(File("/storage/emulated/0/.a.cbz")))
        assertTrue(HiddenNames.isHidden(Remotes.file("/net/s1/~a.cbz")))
        assertTrue(Remotes.file("/net/s1/~a.cbz").isHidden)
    }

    @Test
    fun listingsCountAndSortWithoutThemUnlessHiddenFilesAreShown() {
        assertEquals(listOf("Book.cbz", "~Folder", "~page.jpg"), LibrarySnapshot.visibleOf(shareFiles(), showHidden = false).map { it.name }.sorted())
        assertEquals(5, LibrarySnapshot.visibleOf(shareFiles(), showHidden = true).size)
        assertEquals(listOf("Book.cbz", "~page.jpg"), FileFolder(Remotes.file("/net/s1")).fileNames().sorted())
        // On the device the same name is any book's.
        assertTrue("~Book.cbz" in LibrarySnapshot.visibleOf(dir.listFiles()!!.asList(), showHidden = false).map { it.name })
    }

    /** An upload under way holds the moved book's bytes, yet is not where the book is. */
    @Test
    fun theSearchForMissingBooksPassesOverThem() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit().clear().commit()
        val library = Library(context)
        val book = BookRef(bookId(File(dir, "~Book.cbz").apply { writeBytes(ByteArray(300) { it.toByte() }) }), "/net/s1/Gone.cbz")
        library.setRead(book, true)
        MissingBooks(library, listOf(MissingBooks.Location("share:s1", "Share A", "/net/s1"))).run()!!
        assertEquals("/net/s1/Gone.cbz", library.pathOf(book.id))
        assertTrue(File(dir, "~Book.cbz").renameTo(File(dir, "Moved.cbz")))
        MissingBooks(library, listOf(MissingBooks.Location("share:s1", "Share A", "/net/s1"))).run()!!
        assertEquals("/net/s1/Moved.cbz", library.pathOf(book.id))
    }
}
