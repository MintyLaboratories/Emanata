package minty.emanata.ui

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.os.Environment
import android.os.Looper
import android.view.MenuItem
import android.view.View
import android.widget.CheckBox
import android.widget.RadioButton
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.Toolbar
import androidx.lifecycle.lifecycleScope
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Job
import minty.emanata.R
import minty.emanata.data.DropChoice
import minty.emanata.data.DropDoes
import minty.emanata.data.HistoryItem
import minty.emanata.data.Library
import minty.emanata.data.OpenBooks
import minty.emanata.data.Prefs
import minty.emanata.data.SearchSite
import minty.emanata.data.SearchSites
import minty.emanata.net.FakeRemoteFs
import minty.emanata.net.Remotes
import minty.emanata.testing.bookId
import minty.emanata.testing.closeRightAfter
import minty.emanata.testing.idleUntil
import minty.emanata.testing.withIoBusy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
import org.robolectric.shadows.ShadowDialog
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** The reader's ⋮ Drop… and Undrop for the open book. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ViewerActivityDropTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var context: Application
    private lateinit var library: Library
    private lateinit var prefs: Prefs
    private lateinit var book: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit().clear().commit()
        library = Library(context)
        prefs = Prefs(context)
        val attic = File(Environment.getExternalStorageDirectory(), "attic").apply {
            deleteRecursively()
            mkdirs()
        }
        book = zipBook(File(attic, "Zorp Tales 002.cbz"))
    }

    /** A three-page book at [file]. */
    private fun zipBook(file: File): File = file.also {
        ZipOutputStream(it.outputStream()).use { zip ->
            repeat(3) { i ->
                zip.putNextEntry(ZipEntry("p%02d.png".format(i)))
                zip.write(byteArrayOf(0))
                zip.closeEntry()
            }
        }
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private lateinit var controller: ActivityController<ViewerActivity>

    private fun launch(path: String = book.absolutePath): ViewerActivity {
        val intent = Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, path)
        val viewer = Robolectric.buildActivity(ViewerActivity::class.java, intent).also { controller = it }.setup().get()
        val progress = viewer.findViewById<View>(R.id.viewer_progress)
        idleUntil("the book open") { progress.visibility != View.VISIBLE }
        return viewer
    }

    private fun ViewerActivity.item(id: Int): MenuItem {
        invalidateOptionsMenu()
        idle()
        return findViewById<Toolbar>(R.id.viewer_toolbar).menu.findItem(id)
    }

    private fun ViewerActivity.click(id: Int) {
        shadowOf(this).clickMenuItem(id)
        idle()
    }

    @Test
    fun dropMarksTheOpenBookAndUndropRestoresWhatWasKept() {
        val viewer = launch()
        val before = library.exportAll().toString()
        assertTrue(viewer.item(R.id.menu_drop).isVisible)
        assertEquals(context.getString(R.string.more_drop), viewer.item(R.id.menu_drop).title.toString())
        viewer.click(R.id.menu_drop)
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        assertTrue(dialog.findViewById<RadioButton>(R.id.drop_mark)!!.isChecked)
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        idleUntil("dropped") { library.isDropped(bookId(book)) }
        assertFalse(viewer.isFinishing)
        assertEquals(context.getString(R.string.more_undrop), viewer.item(R.id.menu_drop).title.toString())
        viewer.click(R.id.menu_drop)
        idleUntil("undropped") { !library.isDropped(bookId(book)) }
        assertEquals(before, library.exportAll().toString())
    }

    @Test
    fun dropAndUndropAreMadeThoughTheReaderClosesAtOnce() {
        launch().click(R.id.menu_drop)
        controller.closeRightAfter { (ShadowDialog.getLatestDialog() as AlertDialog).getButton(DialogInterface.BUTTON_POSITIVE).performClick() }
        idleUntil("dropped") { library.isDropped(bookId(book)) }

        val viewer = launch()
        controller.closeRightAfter { viewer.click(R.id.menu_drop) }
        idleUntil("undropped") { !library.isDropped(bookId(book)) }
    }

    @Test
    fun aDropThatSearchesTooIsMadeThoughTheReaderClosesAtOnce() {
        prefs.searchSites = SearchSites(listOf(SearchSite("Alpha", "https://a.example/s?q={q}")))
        prefs.dropChoice = DropChoice(DropDoes.MARK, search = true, site = "Alpha")
        launch().click(R.id.menu_drop)
        controller.closeRightAfter { (ShadowDialog.getLatestDialog() as AlertDialog).getButton(DialogInterface.BUTTON_POSITIVE).performClick() }
        idleUntil("dropped") { library.isDropped(bookId(book)) }
    }

    @Test
    fun aCopyAnotherAppHandedOverOffersNoDrop() {
        val copy = File(context.cacheDir, "opened").apply { mkdirs() }.let { book.copyTo(File(it, book.name), overwrite = true) }
        val viewer = launch(copy.absolutePath)
        assertFalse(viewer.item(R.id.menu_favorites).isVisible)
        assertFalse(viewer.item(R.id.menu_drop).isVisible)
    }

    @Test
    fun searchOpensOverTheReaderWithTheBooksName() {
        prefs.searchSites = SearchSites(listOf(SearchSite("Alpha", "https://a.example/s?q={q}")))
        prefs.dropChoice = DropChoice(DropDoes.MARK, search = true, site = "Alpha")
        val viewer = launch()
        viewer.click(R.id.menu_drop)
        (ShadowDialog.getLatestDialog() as AlertDialog).getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        idleUntil("dropped and searched") { library.isDropped(bookId(book)) && shadowOf(viewer).peekNextStartedActivity() != null }
        assertEquals("https://a.example/s?q=Zorp%20Tales%20002", shadowOf(viewer).nextStartedActivity.data.toString())
    }

    @Test
    fun aSiteThatListsSeriesOnlyIsSearchedWithoutTheNumber() {
        prefs.searchSites = SearchSites(listOf(SearchSite("Alpha", "https://a.example/s?q={q}", seriesOnly = true)))
        prefs.dropChoice = DropChoice(DropDoes.MARK, search = true, site = "Alpha")
        val viewer = launch()
        viewer.click(R.id.menu_drop)
        (ShadowDialog.getLatestDialog() as AlertDialog).getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        idleUntil("dropped and searched") { library.isDropped(bookId(book)) && shadowOf(viewer).peekNextStartedActivity() != null }
        assertEquals("https://a.example/s?q=Zorp%20Tales", shadowOf(viewer).nextStartedActivity.data.toString())
    }

    @Test
    fun deleteClosesTheBookAndHandsItToTheLibrary() {
        library.addHistory(HistoryItem(book.absolutePath, book.name, 0, 3, 1L, bookId(book)))
        prefs.dropChoice = DropChoice(DropDoes.DELETE)
        val viewer = launch()
        viewer.click(R.id.menu_drop)
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        assertTrue(dialog.findViewById<RadioButton>(R.id.drop_delete)!!.isChecked)
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        idleUntil("the library asked") { viewer.isFinishing }
        val started = shadowOf(viewer).nextStartedActivity
        assertEquals(ListActivity::class.java.name, started.component?.className)
        assertEquals("the intent carries only a token", setOf(ListActivity.EXTRA_DROP_DELETE), started.extras!!.keySet())
        assertNotEquals(book.absolutePath, started.getStringExtra(ListActivity.EXTRA_DROP_DELETE))
        assertTrue("deleted only once confirmed there", book.exists())
        assertFalse(library.isDropped(bookId(book)))
    }

    /** Drops the open book with Delete the file and Search, and closes the reader at once, with [next] shown then. */
    private fun deleteAndClose(next: () -> Unit): ViewerActivity {
        prefs.searchSites = SearchSites(listOf(SearchSite("Alpha", "https://a.example/s?q={q}")))
        prefs.dropChoice = DropChoice(DropDoes.DELETE, search = true, site = "Alpha")
        val viewer = launch()
        viewer.click(R.id.menu_drop)
        withIoBusy {
            (ShadowDialog.getLatestDialog() as AlertDialog).getButton(DialogInterface.BUTTON_POSITIVE).performClick()
            idle()
            controller.pause()
            next()
            controller.stop().destroy()
        }
        idleUntil("the reader's work over") { viewer.lifecycleScope.coroutineContext[Job]!!.children.all { it.isCompleted } }
        assertTrue("deleted only once confirmed", book.exists())
        return viewer
    }

    private fun giveAccess() = shadowOf(context).grantPermissions(Manifest.permission.READ_EXTERNAL_STORAGE)

    /** True when the library asked about deleting the book. */
    private fun askedToDelete(): Boolean = ShadowDialog.getShownDialogs().any { dialog ->
        val title = (dialog as? AlertDialog)?.findViewById<TextView>(androidx.appcompat.R.id.alertTitle)?.text?.toString()
        title == context.getString(R.string.delete_item_title, book.name)
    }

    @Test
    @Config(sdk = [29])
    fun deleteWithSearchLeavesTheNextBookOpenAndIsAskedOnceTheLibraryShows() {
        giveAccess()
        val other = zipBook(File(book.parentFile, "other.cbz"))
        val open = Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, other.absolutePath)
        lateinit var next: ActivityController<ViewerActivity>
        deleteAndClose { next = Robolectric.buildActivity(ViewerActivity::class.java, open).setup() }
        assertNull(shadowOf(context).nextStartedActivity)
        assertFalse(next.get().isFinishing)
        assertFalse(askedToDelete())
        next.pause().stop().destroy()
        val library = Robolectric.buildActivity(ListActivity::class.java).setup()
        assertTrue(askedToDelete())
        library.pause().stop().destroy()
        awaitLeftoverWork()
    }

    @Test
    @Config(sdk = [29])
    fun deleteWithSearchIsHandedToTheLibraryThoughTheReaderClosesAtOnce() {
        giveAccess()
        lateinit var shown: ActivityController<ListActivity>
        deleteAndClose { shown = Robolectric.buildActivity(ListActivity::class.java).setup() }
        val started = shadowOf(context).nextStartedActivity
        shown.pause().stop().destroy()
        awaitLeftoverWork()
        assertEquals(ListActivity::class.java.name, started.component?.className)
        assertEquals(setOf(ListActivity.EXTRA_DROP_DELETE), started.extras!!.keySet())
    }

    @Test
    fun deleteAsksNothingOnceTheAppIsLeft() {
        deleteAndClose {}
        assertNull(shadowOf(context).nextStartedActivity)
        assertFalse(library.isDropped(bookId(book)))
    }

    @Test
    fun aBookLeftIsLetGoBeforeTheReaderEnds() {
        val viewer = launch()
        val id = bookId(book)
        viewer.finish()
        controller.pause()
        assertFalse(OpenBooks.isOpen(book.absolutePath))
        assertEquals("its place is kept", book.absolutePath, library.historyFor(id)?.path)
        // Deleted from the library, which shows before the reader ends.
        library.removePathsUnder(book.absolutePath)
        controller.stop().destroy()
        assertNull(library.historyFor(id))
    }

    @Test
    fun theLibraryKeepsTrackOfABookRenamedWhileItIsRead() {
        // Loose images: no page is held open, which storage here may not let be renamed.
        val series = File(book.parentFile, "Zorp Tales").apply { mkdirs() }
        val image = File(series, "p00.png").apply { writeBytes(byteArrayOf(0)) }
        File(series, "p01.png").writeBytes(byteArrayOf(1))
        launch(image.absolutePath)
        val id = bookId(image)
        val jobs = FileJobs(context, library, prefs)
        runCatching { jobs.rename(series.absolutePath, "Zorp Tales 1", jobs.look(listOf(series.absolutePath))) }
        controller.pause().stop()
        assertTrue(library.historyFor(id)!!.path, File(library.historyFor(id)!!.path).exists())
    }

    @Test
    fun aBookOutsideEveryLocationCannotBeDeletedFromTheReader() {
        prefs.dropChoice = DropChoice(DropDoes.DELETE)
        val outside = zipBook(File(tmp.newFolder("elsewhere"), "Zorp Tales 003.cbz"))
        val viewer = launch(outside.absolutePath)
        viewer.click(R.id.menu_drop)
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        assertFalse(dialog.findViewById<RadioButton>(R.id.drop_delete)!!.isEnabled)
        assertTrue(dialog.findViewById<RadioButton>(R.id.drop_mark)!!.isChecked)
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        idleUntil("dropped") { library.isDropped(bookId(outside)) }
        assertFalse(viewer.isFinishing)
        assertTrue(outside.exists())
    }

    @Test
    fun aBookAtAShareTopNamesTheShareForItsFolder() {
        Remotes.serve(listOf(FakeRemoteFs.share())) { FakeRemoteFs(book.parentFile!!) }
        try {
            val viewer = launch("/net/s1/" + book.name)
            viewer.click(R.id.menu_drop)
            val dialog = ShadowDialog.getLatestDialog() as AlertDialog
            assertEquals(context.getString(R.string.drop_folder, "Share A"), dialog.findViewById<CheckBox>(R.id.drop_folder)!!.text.toString())
        } finally {
            Remotes.serve(emptyList()) { throw AssertionError("no shares") }
        }
    }
}
