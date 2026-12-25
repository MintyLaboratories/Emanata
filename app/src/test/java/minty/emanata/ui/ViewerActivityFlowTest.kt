package minty.emanata.ui

import android.app.Application
import android.content.Context
import android.content.Intent
import android.view.View
import android.widget.SeekBar
import android.widget.TextView
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import androidx.viewpager2.widget.ViewPager2
import com.google.android.material.button.MaterialButtonToggleGroup
import minty.emanata.R
import minty.emanata.data.FolderLayout
import minty.emanata.data.Library
import minty.emanata.data.Prefs
import minty.emanata.data.ReaderLayout
import minty.emanata.data.ResumeMode
import minty.emanata.data.Thumbs
import minty.emanata.reader.Fixtures
import minty.emanata.testing.CoverLooks
import minty.emanata.testing.bookId
import minty.emanata.testing.idleUntil
import minty.emanata.testing.ref
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.concurrent.CountDownLatch

/** Page flow and reading direction in the reader's sheet: Continuous is always there and reads top to bottom, Paged as before it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ViewerActivityFlowTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var context: Application
    private lateinit var prefs: Prefs
    private lateinit var library: Library
    private lateinit var dir: File
    private val open = ArrayList<ActivityController<ViewerActivity>>()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit().clear().commit()
        prefs = Prefs(context)
        prefs.resumeMode = ResumeMode.NO
        library = Library(context)
        dir = tmp.newFolder("shelf")
    }

    @After
    fun tearDown() = open.forEach { it.pause().stop().destroy() }

    /** A book of six pages; a [manga] says so in its ComicInfo.xml. */
    private fun book(name: String, manga: Boolean = false): File {
        val pages = (0 until 6).map { Fixtures.entry("p%02d.png".format(it), "$name $it".toByteArray()) }
        val info = if (manga) listOf(Fixtures.entry("ComicInfo.xml", "<ComicInfo><Manga>YesAndRightToLeft</Manga></ComicInfo>".toByteArray())) else emptyList()
        return Fixtures.zip(File(dir, name), *(pages + info).toTypedArray())
    }

    private fun start(book: File, page: Int = 0): ViewerActivity {
        val intent = Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, book.absolutePath).putExtra(ViewerActivity.EXTRA_PAGE, page)
        return Robolectric.buildActivity(ViewerActivity::class.java, intent).setup().also { open += it }.get()
    }

    private fun launch(book: File, page: Int = 0): ViewerActivity = start(book, page).also { it.settle() }

    private fun ViewerActivity.settle() = idleUntil("the book open") { pageAdapter != null && openSettled() }

    /** How the reader reads: strip, or paged ltr, rtl or ttb. */
    private fun ViewerActivity.reads(): String {
        if (findViewById<View>(R.id.viewer_vertical).visibility == View.VISIBLE) return "strip"
        val pager = findViewById<ViewPager2>(R.id.viewer_pager)
        if (pager.orientation == ViewPager2.ORIENTATION_VERTICAL) return "ttb"
        return if (pager.layoutDirection == View.LAYOUT_DIRECTION_RTL) "rtl" else "ltr"
    }

    private fun ReaderSheet.flow() = view<MaterialButtonToggleGroup>(R.id.sheet_page_mode).checkedButtonId
    private fun ReaderSheet.direction() = view<MaterialButtonToggleGroup>(R.id.sheet_dir).checkedButtonId
    private fun ReaderSheet.hint() = view<TextView>(R.id.sheet_dir_hint).text.toString()

    private fun folder() = library.folderLayout(dir.absolutePath)

    @Test
    fun continuousTurnsAChosenDirectionAndPagedTurnsItBack() {
        library.setFolderLayout(dir.absolutePath, FolderLayout.Direction("rtl"))
        val book = book("Book 1.cbz")
        val viewer = launch(book)
        val sheet = ReaderSheet(viewer)
        assertTrue(sheet.view<View>(R.id.btn_mode_continuous).isEnabled)
        sheet.tap(R.id.btn_mode_continuous)
        assertEquals("strip", viewer.reads())
        assertEquals(R.id.btn_dir_ttb, sheet.direction())
        assertEquals(FolderLayout.Direction("ttb", pagedDir = "rtl"), folder())
        assertEquals(listOf("continuous", "ttb"), listOf(prefs.pageMode, prefs.readingDir))
        // Still known in a later session.
        val again = launch(book)
        assertEquals("strip", again.reads())
        val later = ReaderSheet(again).tap(R.id.btn_mode_paged)
        assertEquals("rtl", again.reads())
        assertEquals(R.id.btn_dir_rtl, later.direction())
        assertEquals(FolderLayout.Direction("rtl"), folder())
        assertEquals(listOf("paged", "ltr"), listOf(prefs.pageMode, prefs.readingDir))
    }

    @Test
    fun inAFolderWithItsOwnLayoutTheDefaultsStay() {
        library.setFolderLayout(dir.absolutePath, FolderLayout.Frozen(ReaderLayout(dir = "rtl")))
        val viewer = launch(book("Book 1.cbz"))
        val sheet = ReaderSheet(viewer).tap(R.id.btn_mode_continuous)
        assertEquals("strip", viewer.reads())
        assertEquals(FolderLayout.Frozen(ReaderLayout("continuous", "ttb", pagedDir = "rtl")), folder())
        assertEquals("paged", prefs.pageMode)
        sheet.tap(R.id.btn_mode_paged)
        assertEquals("rtl", viewer.reads())
        assertEquals(FolderLayout.Frozen(ReaderLayout(dir = "rtl")), folder())
    }

    @Test
    fun leftOrRightPickedInContinuousPages() {
        library.setFolderLayout(dir.absolutePath, FolderLayout.Frozen(ReaderLayout(dir = "rtl").withMode("continuous")))
        val viewer = launch(book("Book 1.cbz"))
        assertEquals("strip", viewer.reads())
        val sheet = ReaderSheet(viewer).tap(R.id.btn_dir_ltr)
        assertEquals("ltr", viewer.reads())
        assertEquals(R.id.btn_mode_paged, sheet.flow())
        assertEquals(FolderLayout.Frozen(ReaderLayout(dir = "ltr")), folder())
        // The folder is paged from then on.
        sheet.tap(R.id.btn_dir_ttb)
        assertEquals("ttb", viewer.reads())
        assertEquals(FolderLayout.Frozen(ReaderLayout(dir = "ttb")), folder())
    }

    @Test
    fun autoInAContinuousFolderMeansTopToBottom() {
        val manga = book("Book 1.cbz", manga = true)
        val viewer = launch(manga)
        assertEquals("rtl", viewer.reads())
        val sheet = ReaderSheet(viewer).tap(R.id.btn_scope_folder).tap(R.id.btn_mode_continuous)
        assertEquals("strip", viewer.reads())
        assertEquals(R.id.btn_dir_auto, sheet.direction())
        assertEquals("Top to bottom (set for this folder, overriding Right to left from ComicInfo)", sheet.hint())
        assertEquals(false, folder()!!.dirChosen)
        val again = launch(manga)
        assertEquals("strip", again.reads())
        val later = ReaderSheet(again).tap(R.id.btn_mode_paged)
        assertEquals("rtl", again.reads())
        assertEquals(R.id.btn_dir_auto, later.direction())
        assertEquals("Right to left (from ComicInfo)", later.hint())
    }

    @Test
    fun autoTappedInAContinuousFolderStaysAStrip() {
        library.setFolderLayout(dir.absolutePath, FolderLayout.Frozen(ReaderLayout("continuous", "ttb")))
        val viewer = launch(book("Book 1.cbz", manga = true))
        val sheet = ReaderSheet(viewer).tap(R.id.btn_dir_auto)
        viewer.settle()
        assertEquals("strip", viewer.reads())
        assertEquals(R.id.btn_dir_auto, sheet.direction())
        sheet.tap(R.id.btn_mode_paged)
        assertEquals("rtl", viewer.reads())
    }

    @Test
    fun autoTappedInContinuousStaysAStripInALaterSessionToo() {
        val manga = book("Book 1.cbz", manga = true)
        for (chosen in listOf("rtl", "ttb")) {
            library.setFolderLayout(dir.absolutePath, FolderLayout.Direction(chosen))
            ReaderSheet(launch(manga)).tap(R.id.btn_mode_continuous)
            val later = launch(manga)
            assertEquals(chosen, "strip", later.reads())
            val sheet = ReaderSheet(later).tap(R.id.btn_dir_auto)
            later.settle()
            assertEquals(chosen, "strip", later.reads())
            assertEquals(chosen, listOf(R.id.btn_mode_continuous, R.id.btn_dir_auto), listOf(sheet.flow(), sheet.direction()))
            assertNull(chosen, folder())
            assertEquals(chosen, "strip", launch(manga).reads())
            sheet.tap(R.id.btn_mode_paged)
            assertEquals(chosen, "rtl", later.reads())
            assertEquals(chosen, R.id.btn_dir_auto, sheet.direction())
        }
    }

    @Test
    fun continuousForAllBooksKeepsTheOpenOneAStripAgainstWhatItTells() {
        val manga = book("Book 1.cbz", manga = true)
        val viewer = launch(manga)
        val sheet = ReaderSheet(viewer).tap(R.id.btn_mode_continuous)
        assertEquals("strip", viewer.reads())
        assertEquals(R.id.btn_mode_continuous, sheet.flow())
        assertEquals(R.id.btn_dir_auto, sheet.direction())
        assertEquals("Top to bottom (set for this book, overriding Right to left from ComicInfo)", sheet.hint())
        assertNull(folder())
        assertEquals("strip", launch(manga).reads())
        // For another book it is only the default: what that tells comes first, else it reads top to bottom.
        assertEquals("rtl", launch(book("Book 2.cbz", manga = true)).reads())
        assertEquals("strip", launch(book("Book 3.cbz")).reads())
        // Paged again, the book reads as detected, now and later.
        val again = launch(manga)
        ReaderSheet(again).tap(R.id.btn_mode_paged)
        assertEquals("rtl", again.reads())
        assertEquals("rtl", launch(manga).reads())
        assertEquals(false, library.tallStrip(bookId(manga)))
        assertEquals("ltr", launch(File(dir, "Book 3.cbz")).reads())
    }

    @Test
    fun withoutPerFolderLayoutTheDefaultsTurnAndTurnBack() {
        prefs.perSeries = false
        prefs.readingDir = "rtl"
        val viewer = launch(book("Book 1.cbz"))
        val sheet = ReaderSheet(viewer).tap(R.id.btn_mode_continuous)
        assertEquals("strip", viewer.reads())
        assertEquals(R.id.btn_dir_ttb, sheet.direction())
        sheet.tap(R.id.btn_mode_paged)
        assertEquals("rtl", viewer.reads())
        sheet.tap(R.id.btn_mode_continuous).tap(R.id.btn_dir_ltr)
        assertEquals("ltr", viewer.reads())
        assertEquals(listOf("paged", "ltr", null), listOf(prefs.pageMode, prefs.readingDir, prefs.pagedDir))
    }

    /**
     * Opens a book whose cover alone tells right to left and turns a page while that is looked at,
     * then runs [meanwhile]; once the direction is found, [then] runs with the reader and the book.
     */
    private fun foundLate(meanwhile: (ViewerActivity) -> Unit = {}, then: (ViewerActivity, File) -> Unit) {
        val detector = Thumbs.detector
        val asked = CountDownLatch(1)
        val look = CountDownLatch(1)
        Thumbs.clear(context)
        try {
            Thumbs.detector = {
                CoverLooks.titleOnRed {
                    asked.countDown()
                    look.await()
                }
            }
            val pages = (1 until 6).map { Fixtures.entry("p%02d.png".format(it), byteArrayOf(it.toByte())) }
            val book = Fixtures.zip(File(dir, "Book 1.cbz"), Fixtures.entry("p00.png", CoverLooks.wraparound()), *pages.toTypedArray())
            val viewer = start(book)
            idleUntil("the cover looked at") { viewer.pageAdapter != null && asked.count == 0L }
            viewer.findViewById<ViewPager2>(R.id.viewer_pager).setCurrentItem(1, false)
            idleUntil("the page turned") { viewer.findViewById<SeekBar>(R.id.viewer_seek).progress == 1 }
            meanwhile(viewer)
            look.countDown()
            viewer.settle()
            then(viewer, book)
        } finally {
            look.countDown()
            Thumbs.detector = detector
            Thumbs.clear(context)
        }
    }

    @Test
    fun continuousPickedBeforeTheDirectionIsFoundStays() = foundLate({ ReaderSheet(it).tap(R.id.btn_mode_continuous).dialog.dismiss() }) { viewer, book ->
        assertEquals("strip", viewer.reads())
        assertEquals("strip", launch(book).reads())
        ReaderSheet(viewer).tap(R.id.btn_mode_paged)
        assertEquals("rtl", viewer.reads())
    }

    @Test
    fun continuousPickedAfterADirectionWasFoundLateStays() = foundLate { viewer, book ->
        assertEquals("read on as it opened", "ltr", viewer.reads())
        ReaderSheet(viewer).tap(R.id.btn_mode_continuous).dialog.dismiss()
        assertEquals("strip", viewer.reads())
        assertEquals("strip", launch(book).reads())
        ReaderSheet(viewer).tap(R.id.btn_mode_paged)
        assertEquals("rtl", viewer.reads())
    }

    @Test
    fun inAContinuousFolderABooksOwnDirectionPagesIt() {
        library.setFolderLayout(dir.absolutePath, FolderLayout.Frozen(ReaderLayout("continuous", "ttb"), dirChosen = false))
        val book = book("Book 1.cbz")
        library.setBookLayout(ref(book), FolderLayout.Direction("rtl"))
        assertEquals("rtl", launch(book).reads())
    }

    @Test
    fun inAContinuousFolderABookToldRightToLeftIsReadOnInto() {
        library.setFolderLayout(dir.absolutePath, FolderLayout.Frozen(ReaderLayout("continuous", "ttb"), dirChosen = false))
        val first = book("Book 1.cbz")
        book("Book 2.cbz", manga = true)
        val strip = launch(first).findViewById<RecyclerView>(R.id.viewer_vertical)
        idleUntil("the next book laid in behind") { strip.adapter?.itemCount == 12 }
    }

    @Test
    fun thePlaceStaysAsTheFlowChanges() {
        val manga = book("Book 1.cbz", manga = true)
        val viewer = launch(manga, page = 3)
        val sheet = ReaderSheet(viewer)
        for (id in listOf(R.id.btn_mode_continuous, R.id.btn_mode_paged, R.id.btn_mode_continuous, R.id.btn_dir_ltr, R.id.btn_mode_continuous, R.id.btn_dir_rtl)) {
            sheet.tap(id)
            viewer.settle()
            assertEquals(viewer.resources.getResourceEntryName(id), 3, viewer.findViewById<SeekBar>(R.id.viewer_seek).progress)
        }
        sheet.dialog.dismiss()
        shadowOf(viewer).clickMenuItem(R.id.menu_bookmark)
        assertEquals(listOf(3), library.bookmarksFor(bookId(manga)).map { it.page })
    }

    @Test
    fun continuousPickedInOneWindowReachesTheOther() {
        library.setFolderLayout(dir.absolutePath, FolderLayout.Direction("rtl"))
        val book = book("Book 1.cbz")
        val first = launch(book)
        ReaderSheet(launch(book)).tap(R.id.btn_mode_continuous).dialog.dismiss()
        open[0].windowFocusChanged(false).windowFocusChanged(true)
        first.settle()
        assertEquals("strip", first.reads())
        ReaderSheet(first).tap(R.id.btn_mode_paged)
        assertEquals("rtl", first.reads())
        assertEquals(FolderLayout.Direction("rtl"), folder())
    }

    @Test
    fun continuousKeptForTheBookReachesTheOtherWindow() {
        val manga = book("Book 1.cbz", manga = true)
        val first = launch(manga)
        assertEquals("rtl", first.reads())
        val second = launch(manga)
        ReaderSheet(second).tap(R.id.btn_mode_continuous).dialog.dismiss()
        open[0].windowFocusChanged(false).windowFocusChanged(true)
        first.settle()
        assertEquals("strip", first.reads())
        ReaderSheet(first).tap(R.id.btn_mode_paged).dialog.dismiss()
        open[1].windowFocusChanged(false).windowFocusChanged(true)
        second.settle()
        assertEquals("rtl", second.reads())
        assertEquals(false, library.tallStrip(bookId(manga)))
    }
}
