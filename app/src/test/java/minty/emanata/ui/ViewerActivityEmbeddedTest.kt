package minty.emanata.ui

import android.app.Application
import android.content.Context
import android.content.Intent
import android.view.View
import android.widget.TextView
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.materialswitch.MaterialSwitch
import minty.emanata.R
import minty.emanata.data.BookRef
import minty.emanata.data.FolderLayout
import minty.emanata.data.Library
import minty.emanata.data.LibraryData
import minty.emanata.data.Prefs
import minty.emanata.data.ReadingDirection
import minty.emanata.data.ResumeMode
import minty.emanata.data.SpreadOverrides
import minty.emanata.data.TwoPage
import minty.emanata.meta.BookMetadata.Direction
import minty.emanata.meta.BookMetadata.From
import minty.emanata.meta.EmanataData
import minty.emanata.meta.PagesHash
import minty.emanata.reader.Fixtures
import minty.emanata.reader.PageSeams
import minty.emanata.reader.PreviewStore
import minty.emanata.reader.SpreadSeams.Seam
import minty.emanata.reader.SpreadSeams.Verdict
import minty.emanata.reader.ZipReader
import minty.emanata.testing.Xxh3Port
import minty.emanata.testing.bookId
import minty.emanata.testing.idleUntil
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** Emanata data embedded in a book: read into the library once, and where its direction ranks. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ViewerActivityEmbeddedTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val context: Context get() = ApplicationProvider.getApplicationContext<Application>()
    private lateinit var prefs: Prefs
    private lateinit var library: Library
    private lateinit var dir: File

    private val names = (0 until 4).map { "p%02d.png".format(it) }
    private val match = Verdict(Seam.MATCH, 0.6)
    private val none = Verdict(Seam.NO_MATCH, 0.2)

    @Before
    fun setUp() {
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        prefs = Prefs(context)
        prefs.resumeMode = ResumeMode.NO
        library = Library(context)
        dir = tmp.newFolder("books")
    }

    private fun pages() = names.mapIndexed { i, n -> Fixtures.entry(n, byteArrayOf(i.toByte())) }

    /** Emanata data for the book [pages] make, bound to them. */
    private fun data(direction: Direction?) = EmanataData(
        pages = ZipReader(Fixtures.zip(tmp.newFile(), *pages().toTypedArray()), "UTF-8").use { PagesHash.of(it.entries, Xxh3Port) },
        direction = direction,
        cover = "p02.png",
        pairs = listOf("p00.png" to "p01.png"),
        seams = listOf(EmanataData.Seam("p02.png", "p03.png", match, none))
    )

    private fun book(name: String, data: EmanataData?, manga: String = ""): File {
        val info = "<ComicInfo>$manga${data?.xml().orEmpty()}</ComicInfo>"
        return Fixtures.zip(File(dir, name), *(pages() + Fixtures.entry("ComicInfo.xml", info.toByteArray())).toTypedArray())
    }

    private fun open(book: File): ViewerActivity {
        val intent = Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, book.absolutePath)
        val viewer = Robolectric.buildActivity(ViewerActivity::class.java, intent).setup().get()
        val progress = viewer.findViewById<View>(R.id.viewer_progress)
        idleUntil("the book open") { progress.visibility != View.VISIBLE }
        return viewer
    }

    private fun ViewerActivity.pagerDirection() = findViewById<View>(R.id.viewer_pager).layoutDirection

    private fun ViewerActivity.dirHint() = ReaderSheet(this).view<TextView>(R.id.sheet_dir_hint).text.toString()

    private val vettedRtl = Direction(ReadingDirection.RTL, From.BOOK, vetted = true)

    @Test
    fun aVettedEmbeddedDirectionBeatsTheFoldersAndSaysSo() {
        library.setFolderLayout(dir.absolutePath, FolderLayout.Direction("ltr"))
        val book = book("Series A 001.cbz", data(vettedRtl))
        val viewer = open(book)
        assertEquals(View.LAYOUT_DIRECTION_RTL, viewer.pagerDirection())
        assertEquals(FolderLayout.Direction("rtl"), library.bookLayout(bookId(book)))
        assertEquals("Right to left (embedded in the book; the folder's is Left to right)", viewer.dirHint())
    }

    @Test
    fun changingTheDirectionThenIsTheBooksOwn() {
        library.setFolderLayout(dir.absolutePath, FolderLayout.Direction("ltr"))
        val book = book("Series A 001.cbz", data(vettedRtl))
        val viewer = open(book)
        ReaderSheet(viewer).tap(R.id.btn_dir_ttb).dialog.dismiss()
        assertEquals(FolderLayout.Direction("ttb"), library.bookLayout(bookId(book)))
        assertEquals(FolderLayout.Direction("ltr"), library.folderLayout(dir.absolutePath))
        assertEquals("Top to bottom (set for this book, overriding Right to left from the book's embedded data)", viewer.dirHint())
        // Not read in again: the book keeps the reader's choice.
        open(book)
        assertEquals(FolderLayout.Direction("ttb"), library.bookLayout(bookId(book)))
    }

    @Test
    fun anUnvettedEmbeddedDirectionIsDetectedAndTheFolderBeatsIt() {
        val unvetted = book("Series A 001.cbz", data(Direction(ReadingDirection.RTL, From.DETECTED, vetted = false)))
        val viewer = open(unvetted)
        assertEquals(View.LAYOUT_DIRECTION_RTL, viewer.pagerDirection())
        assertEquals("Right to left (from the book's embedded data)", viewer.dirHint())
        assertNull(library.bookLayout(bookId(unvetted)))

        library.setFolderLayout(dir.absolutePath, FolderLayout.Direction("ltr"))
        assertEquals(View.LAYOUT_DIRECTION_LTR, open(book("Series A 002.cbz", data(Direction(ReadingDirection.RTL, From.DETECTED, vetted = false)))).pagerDirection())
    }

    @Test
    fun comicInfosMangaOutranksAnUnvettedEmbeddedDirection() {
        val book = book("Series A 001.cbz", data(Direction(ReadingDirection.LTR, From.DETECTED, vetted = false)), "<Manga>YesAndRightToLeft</Manga>")
        val viewer = open(book)
        assertEquals(View.LAYOUT_DIRECTION_RTL, viewer.pagerDirection())
        assertEquals("Right to left (from ComicInfo)", viewer.dirHint())
    }

    @Test
    fun anEmbeddedFirstPageAloneIsTheBooksOwnFromTheFirstOpen() {
        prefs.twoPage = TwoPage.ON
        val book = book("Series A 001.cbz", data(null).copy(firstAlone = false))
        val viewer = open(book)
        assertEquals(false, library.firstPageAlone(bookId(book)))
        assertFalse(ReaderSheet(viewer).view<MaterialSwitch>(R.id.sheet_first_alone).isChecked)
        // The setting does not undo it.
        assertTrue(prefs.coverAlone)
    }

    @Test
    fun emanataDataStoredBeforeTheFirstPageIsReadInDespiteALateComicBook() {
        val info = Fixtures.entry("ComicInfo.xml", "<ComicInfo>${data(vettedRtl).xml()}</ComicInfo>".toByteArray())
        val series = Fixtures.entry("ComicBook.xml", "<ComicBook><Series>Sample</Series></ComicBook>".toByteArray())
        val book = File(dir, "Series A 001.cbr").apply { writeBytes(Fixtures.rar5Bytes(info, *pages().toTypedArray(), series, solid = true)) }
        open(book)
        assertTrue(library.embedSeeded(bookId(book)))
        assertEquals(FolderLayout.Direction("rtl"), library.bookLayout(bookId(book)))
    }

    @Test
    fun choicesAndSeamsAreReadInOnceAndNeverRefilled() {
        val book = book("Series A 001.cbz", data(null))
        open(book)
        val id = bookId(book)
        assertEquals(2, library.coverPage(id))
        assertEquals(SpreadOverrides(paired = setOf(0)), library.spreadOverrides(id))
        val seams = PageSeams(PageSeams.dirIn(context.cacheDir)).read(PreviewStore.bookId(book), names)!!
        assertEquals(match, seams.of(rightToLeft = false)[2])
        assertEquals(none, seams.of(rightToLeft = true)[2])
        assertTrue(library.embedSeeded(id))
        // Cleared by the reader: the next open does not fill them again.
        val ref = BookRef(id, book.absolutePath)
        library.setCoverPage(ref, null)
        library.setSpreadOverrides(ref, SpreadOverrides())
        open(book)
        assertNull(library.coverPage(id))
        assertTrue(library.spreadOverrides(id).isEmpty)
    }

    @Test
    fun aBookWithoutEmanataDataKeepsNothingNew() {
        val book = book("Series A 001.cbz", null)
        open(book)
        val id = bookId(book)
        assertTrue(library.embedSeeded(id))
        assertNull(library.bookLayout(id))
        assertNull(library.coverPage(id))
        assertTrue(library.spreadOverrides(id).isEmpty)
    }

    @Test
    fun theBooksOwnDirectionNamesNoFolderWithoutOneOrWithTheSame() {
        val embedded = book("Series A 001.cbz", data(vettedRtl))
        assertEquals("Right to left (embedded in the book)", open(embedded).dirHint())
        library.setFolderLayout(dir.absolutePath, FolderLayout.Direction("rtl"))
        assertEquals("Right to left (embedded in the book)", open(embedded).dirHint())

        library.setFolderLayout(dir.absolutePath, null)
        val own = book("Series A 002.cbz", null)
        library.setBookLayout(BookRef(bookId(own), own.absolutePath), FolderLayout.Direction("rtl"))
        assertEquals("Right to left (set for this book)", open(own).dirHint())
        library.setFolderLayout(dir.absolutePath, FolderLayout.Direction("rtl"))
        assertEquals("Right to left (set for this book)", open(own).dirHint())
    }

    @Test
    fun forgettingOrClearingTheBookReadsItsDataInAgain() {
        val book = book("Series A 001.cbz", data(vettedRtl))
        val id = bookId(book)
        open(book)
        assertEquals(FolderLayout.Direction("rtl"), library.bookLayout(id))
        LibraryData.forget(context, library, setOf(id))
        assertFalse(library.embedSeeded(id))
        open(book)
        assertEquals(FolderLayout.Direction("rtl"), library.bookLayout(id))
        assertEquals(ReadingDirection.RTL, library.embeddedDirection(id))
        LibraryData.clear(context, library)
        assertFalse(library.embedSeeded(id))
        open(book)
        assertEquals(FolderLayout.Direction("rtl"), library.bookLayout(id))
        assertEquals(2, library.coverPage(id))
    }

    @Test
    fun aChangeOfTheBooksOwnDirectionIsToldToTheLibrary() {
        DirectionOffers.take()
        val book = book("Series A 001.cbz", data(vettedRtl))
        val viewer = open(book)
        assertTrue("opening changes nothing", DirectionOffers.take().isEmpty())
        ReaderSheet(viewer).tap(R.id.btn_dir_ltr).dialog.dismiss()
        val changed = DirectionOffers.take().single()
        assertEquals(BookRef(bookId(book), book.absolutePath), changed)
        assertEquals(ReadingDirection.RTL, DirectionOffers.due(changed, library, prefs))
        // A choice kept for the folder is not the book's.
        val plain = open(book("Series A 002.cbz", null))
        ReaderSheet(plain).tap(R.id.btn_dir_rtl).dialog.dismiss()
        assertEquals(FolderLayout.Direction("rtl"), library.folderLayout(dir.absolutePath))
        assertTrue(DirectionOffers.take().isEmpty())
    }
}
