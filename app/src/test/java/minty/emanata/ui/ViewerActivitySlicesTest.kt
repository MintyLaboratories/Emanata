package minty.emanata.ui

import minty.emanata.testing.bookId
import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.os.Looper
import android.view.View
import android.widget.TextView
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.google.android.material.materialswitch.MaterialSwitch
import minty.emanata.R
import minty.emanata.data.BookFacts
import minty.emanata.data.BookFactsCache
import minty.emanata.data.FolderLayout
import minty.emanata.data.Library
import minty.emanata.data.Prefs
import minty.emanata.data.ReaderLayout
import minty.emanata.data.ResumeMode
import minty.emanata.reader.BookDirection
import minty.emanata.reader.BookFactsReader
import minty.emanata.reader.DirectionDetection
import minty.emanata.reader.Fixtures
import minty.emanata.reader.Slices
import minty.emanata.reader.SyntheticStrips
import minty.emanata.reader.TestImages
import minty.emanata.testing.idleUntil
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.File

/** Books of slices of one strip read top to bottom in one column, unless the folder says otherwise. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ViewerActivitySlicesTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var prefs: Prefs
    private lateinit var library: Library
    private lateinit var dir: File

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        context.getSharedPreferences("library", android.content.Context.MODE_PRIVATE).edit().clear().commit()
        prefs = Prefs(context)
        prefs.resumeMode = ResumeMode.NO
        library = Library(context)
        dir = tmp.newFolder("shelf")
    }

    /** Slices of varying heights: their shape alone tells. */
    private fun shapedBook(): File =
        Fixtures.zip(File(dir, "Strip 01.cbz"), *listOf(300, 380, 260, 450, 320).mapIndexed { i, h -> Fixtures.entry("p%02d.png".format(i), TestImages.png(100, h)) }.toTypedArray())

    /** Slices of one height cut from one picture: only their seams tell. */
    private fun seamedBook(): File {
        val width = 240
        val heights = List(7) { 720 }
        val pages = SyntheticStrips.cut(SyntheticStrips.strip(width, heights.sum(), seed = 31), width, heights).map { pixels ->
            val bitmap = Bitmap.createBitmap(pixels, width, pixels.size / width, Bitmap.Config.ARGB_8888)
            ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        }
        return Fixtures.zip(File(dir, "Strip 02.cbz"), *pages.mapIndexed { i, p -> Fixtures.entry("p%02d.png".format(i), p) }.toTypedArray())
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun launch(book: File): ViewerActivity {
        val intent = Intent(ApplicationProvider.getApplicationContext(), ViewerActivity::class.java)
            .putExtra(ViewerActivity.EXTRA_PATH, book.absolutePath)
        val viewer = Robolectric.buildActivity(ViewerActivity::class.java, intent).setup().get()
        val progress = viewer.findViewById<View>(R.id.viewer_progress)
        idleUntil("the book open") { progress.visibility != View.VISIBLE }
        return viewer
    }

    private fun ViewerActivity.continuous() = findViewById<View>(R.id.viewer_vertical).visibility == View.VISIBLE

    private fun ViewerActivity.hint() = findViewById<TextView>(R.id.viewer_hint)

    /** Looked at by the library before its inner archives were copied out, it could not be counted. */
    @Test
    fun openingABookOfInnerArchivesTellsTheLibraryItsPageCount() {
        val pages = List(3) { Fixtures.entry("p$it.png", TestImages.png(100, 150)) }
        val book = Fixtures.zip(File(dir, "Omnibus.cbz"), Fixtures.entry("Vol 1.cbz", Fixtures.zipBytes(*pages.toTypedArray())))
        val context = ApplicationProvider.getApplicationContext<Application>()
        val facts = BookFactsCache(context)
        val id = bookId(book)
        facts.put(id, BookFactsReader.read(book, "UTF-8", context.cacheDir))
        assertEquals(-1, facts.get(id)?.pages)
        launch(book)
        assertEquals(3, facts.get(id)?.pages)
    }

    @Test
    fun slicesReadInOneColumnFromTheFirstPage() {
        val viewer = launch(shapedBook())
        assertEquals(true, viewer.continuous())
        assertEquals("Top to bottom (from page shapes)", viewer.hint().text.toString())
        // The defaults stay as they were.
        assertEquals("paged", prefs.pageMode)
        assertEquals("ltr", prefs.readingDir)
    }

    @Test
    fun slicesOfOneHeightReadInOneColumnOnceTheirSeamsTell() {
        val viewer = launch(seamedBook())
        idleUntil("one column") { viewer.continuous() }
        assertEquals(true, viewer.continuous())
        assertEquals("Top to bottom (from page shapes and seams)", viewer.hint().text.toString())
    }

    @Test
    fun seamsFoundOnceShowTheNextOpenInOneColumnAtOnce() {
        val book = seamedBook()
        val first = launch(book)
        idleUntil("one column") { first.continuous() }
        assertEquals(DirectionDetection.Source.SEAMS, BookDirection.checkedSlices(book)?.found?.source)
        first.finish()
        idle()
        val again = launch(book)
        assertEquals(true, again.continuous())
        assertEquals("Top to bottom (from page shapes and seams)", again.hint().text.toString())
    }

    @Test
    fun seamsFoundAreKeptWithTheLibrarysFacts() {
        val book = seamedBook()
        val facts = BookFactsCache(ApplicationProvider.getApplicationContext())
        facts.put(bookId(book), BookFacts(7, 0))
        val viewer = launch(book)
        idleUntil("one column") { viewer.continuous() }
        assertEquals(DirectionDetection.Source.SEAMS, facts.get(bookId(book))?.slices?.found?.source)
    }

    @Test
    fun turningAPageWhileSeamsAreCheckedStillShowsOneColumn() {
        val viewer = launch(seamedBook())
        viewer.findViewById<ViewPager2>(R.id.viewer_pager).setCurrentItem(1, false)
        idle()
        idleUntil("one column") { viewer.continuous() }
        assertEquals(true, viewer.continuous())
    }

    @Test
    fun aFolderDirectionIsNeverOverridden() {
        library.setFolderLayout(dir.absolutePath, FolderLayout.Direction("ltr"))
        val viewer = launch(shapedBook())
        val pager = viewer.findViewById<ViewPager2>(R.id.viewer_pager)
        assertEquals(View.VISIBLE, pager.visibility)
        assertEquals(ViewPager2.ORIENTATION_HORIZONTAL, pager.orientation)
        assertNotEquals(View.VISIBLE, viewer.hint().visibility)
    }

    @Test
    fun aFolderReadTopToBottomShowsSlicesInOneColumn() {
        library.setFolderLayout(dir.absolutePath, FolderLayout.Direction("ttb"))
        val viewer = launch(shapedBook())
        assertEquals(true, viewer.continuous())
        // The folder decided the direction: nothing to note.
        assertNotEquals(View.VISIBLE, viewer.hint().visibility)
    }

    @Test
    fun bookInfoNamesTheSlicesASetDirectionOverrides() {
        library.setFolderLayout(dir.absolutePath, FolderLayout.Direction("ltr"))
        val shaped = launch(shapedBook()).bookInfo()
        assertTrue(shaped, "Left to right (set for this folder, overriding Top to bottom from page shapes)" in shaped)

        // Seams are named once found, not looked for.
        val seamed = seamedBook()
        val unseen = launch(seamed).bookInfo()
        assertTrue(unseen, "Left to right (set for this folder)" in unseen)
        BookDirection.rememberSlices(seamed, Slices.Checked(Slices.verdict(Slices.Shape.SURE)!!.copy(source = DirectionDetection.Source.SEAMS)))
        val seen = launch(seamed).bookInfo()
        assertTrue(seen, "Left to right (set for this folder, overriding Top to bottom from page shapes and seams)" in seen)
    }

    @Test
    fun bookInfoPutsSlicesBeforeComicInfo() {
        val book = Fixtures.zip(
            File(dir, "Strip 03.cbz"),
            *listOf(300, 380, 260, 450, 320).mapIndexed { i, h -> Fixtures.entry("p%02d.png".format(i), TestImages.png(100, h)) }.toTypedArray(),
            Fixtures.entry("ComicInfo.xml", "<ComicInfo><Manga>YesAndRightToLeft</Manga></ComicInfo>".toByteArray())
        )
        library.setFolderLayout(dir.absolutePath, FolderLayout.Direction("ttb"))
        val same = launch(book).bookInfo()
        assertTrue(same, "Top to bottom (set for this folder)" in same)
        // A frozen layout never looks for slices: its direction overrides ComicInfo's.
        library.setFolderLayout(dir.absolutePath, FolderLayout.Frozen(ReaderLayout(dir = "ltr"), dirChosen = true))
        val frozen = launch(book).bookInfo()
        assertTrue(frozen, "Left to right (set for this folder, overriding Right to left from ComicInfo)" in frozen)
    }

    @Test
    fun aFrozenLayoutKeepsItsPages() {
        library.setFolderLayout(dir.absolutePath, FolderLayout.Frozen(ReaderLayout(dir = "ttb")))
        val viewer = launch(shapedBook())
        assertEquals(View.VISIBLE, viewer.findViewById<View>(R.id.viewer_pager).visibility)
    }

    @Test
    fun detectionOffPagesAsTheDefaultsSay() {
        prefs.detectDirection = false
        val viewer = launch(shapedBook())
        assertEquals(false, viewer.continuous())
    }

    @Test
    fun pickingPagedPagesTopToBottom() {
        val viewer = launch(shapedBook())
        ReaderSheet(viewer).tap(R.id.btn_mode_paged)
        val pager = viewer.findViewById<ViewPager2>(R.id.viewer_pager)
        assertEquals(View.VISIBLE, pager.visibility)
        assertEquals(ViewPager2.ORIENTATION_VERTICAL, pager.orientation)
    }

    @Test
    fun autoHandsTheFolderBackToSlices() {
        library.setFolderLayout(dir.absolutePath, FolderLayout.Direction("ltr"))
        val viewer = launch(shapedBook())
        assertEquals(false, viewer.continuous())
        ReaderSheet(viewer).tap(R.id.btn_dir_auto)
        idleUntil("one column") { viewer.continuous() }
        assertEquals(true, viewer.continuous())
        assertEquals(null, library.folderLayout(dir.absolutePath))
    }

    @Test
    fun aDirectionPickedWithoutAFolderStays() {
        prefs.perSeries = false
        val viewer = launch(shapedBook())
        assertEquals(true, viewer.continuous())
        ReaderSheet(viewer).tap(R.id.btn_dir_rtl)
        // Late detection, if any, has run.
        idleUntil("all the open started done") { viewer.openSettled() }
        val pager = viewer.findViewById<ViewPager2>(R.id.viewer_pager)
        assertEquals(false, viewer.continuous())
        assertEquals(View.VISIBLE, pager.visibility)
        assertEquals(ViewPager2.ORIENTATION_HORIZONTAL, pager.orientation)
        assertEquals("rtl", prefs.readingDir)
    }

    @Test
    fun aDirectionPickedForTheFolderStays() {
        val viewer = launch(shapedBook())
        ReaderSheet(viewer).tap(R.id.btn_dir_rtl)
        idle()
        assertEquals(false, viewer.continuous())
        assertEquals(FolderLayout.Direction("rtl"), library.folderLayout(dir.absolutePath))
    }

    private fun ViewerActivity.columnCrops() = (findViewById<RecyclerView>(R.id.viewer_vertical).adapter as PageAdapter).autoCrop

    @Test
    fun slicesAreNeverAutoCropped() {
        prefs.autoCrop = true
        val viewer = launch(shapedBook())
        assertEquals(true, viewer.continuous())
        assertEquals(false, viewer.columnCrops())
        assertEquals(false, ReaderSheet(viewer).view<MaterialSwitch>(R.id.sheet_auto_crop).isEnabled)
        assertEquals(true, prefs.autoCrop)
    }

    @Test
    fun aChosenColumnAutoCropsOrdinaryPages() {
        prefs.autoCrop = true
        prefs.pageMode = "continuous"
        prefs.readingDir = "ttb"
        val book = Fixtures.zip(File(dir, "Book 01.cbz"), *(0 until 5).map { Fixtures.entry("p%02d.png".format(it), TestImages.png(200, 300)) }.toTypedArray())
        val viewer = launch(book)
        assertEquals(true, viewer.continuous())
        assertEquals(true, viewer.columnCrops())
        assertEquals(true, ReaderSheet(viewer).view<MaterialSwitch>(R.id.sheet_auto_crop).isEnabled)
    }

    @Test
    fun ordinaryPagesPageAsBefore() {
        val book = Fixtures.zip(File(dir, "Book 01.cbz"), *(0 until 5).map { Fixtures.entry("p%02d.png".format(it), TestImages.png(200, 300)) }.toTypedArray())
        val viewer = launch(book)
        assertEquals(false, viewer.continuous())
        assertNotEquals(View.VISIBLE, viewer.hint().visibility)
    }
}
