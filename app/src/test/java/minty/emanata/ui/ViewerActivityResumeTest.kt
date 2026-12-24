package minty.emanata.ui

import minty.emanata.testing.idleUntil
import minty.emanata.testing.ref
import minty.emanata.testing.bookId
import android.app.Application
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.os.Looper
import android.view.View
import android.widget.CheckBox
import android.widget.SeekBar
import androidx.appcompat.app.AlertDialog
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import minty.emanata.R
import minty.emanata.data.HistoryItem
import minty.emanata.data.Library
import minty.emanata.data.OpenBooks
import minty.emanata.data.Prefs
import minty.emanata.data.ResumeMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.concurrent.thread

/** Where a book opens under each "Resume where I left off" choice, and the Ask dialog. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ViewerActivityResumeTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var context: Application
    private lateinit var prefs: Prefs
    private lateinit var library: Library
    private lateinit var book: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit().clear().commit()
        prefs = Prefs(context)
        library = Library(context)
        book = File(tmp.newFolder("attic"), "one.cbz")
        ZipOutputStream(book.outputStream()).use { zip ->
            repeat(8) {
                zip.putNextEntry(ZipEntry("p%02d.png".format(it)))
                zip.write(byteArrayOf(0))
                zip.closeEntry()
            }
        }
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun savePosition(page: Int) =
        library.addHistory(HistoryItem(book.absolutePath, book.name, page, 8, 1L, bookId(book)))

    /** Opens the book without a start page and waits until it is shown. */
    private fun launch(): ViewerActivity {
        val intent = Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, book.absolutePath)
        val viewer = Robolectric.buildActivity(ViewerActivity::class.java, intent).setup().get()
        val progress = viewer.findViewById<View>(R.id.viewer_progress)
        idleUntil("the book open") { progress.visibility != View.VISIBLE }
        return viewer
    }

    private fun ViewerActivity.page(): Int = findViewById<SeekBar>(R.id.viewer_seek).progress

    private fun askDialog(): AlertDialog? = ShadowDialog.getLatestDialog() as? AlertDialog

    @Test
    fun noSavedPositionNeverAsks() {
        val viewer = launch()
        assertNull(askDialog())
        assertEquals(0, viewer.page())
    }

    @Test
    fun finishedBookOpensAtTheFirstPage() {
        savePosition(5)
        library.setRead(ref(book), true)
        val viewer = launch()
        assertNull(askDialog())
        assertEquals(0, viewer.page())
    }

    @Test
    fun yesAndNoDoNotAsk() {
        savePosition(5)
        prefs.resumeMode = ResumeMode.YES
        assertEquals(5, launch().page())
        assertNull(askDialog())

        prefs.resumeMode = ResumeMode.NO
        assertEquals(0, launch().page())
        assertNull(askDialog())
    }

    @Test
    fun askOffersBothWithDontAskAgainOff() {
        savePosition(5)
        val viewer = launch()
        val dialog = askDialog()
        assertNotNull(dialog)
        dialog!!
        val box = dialog.findViewById<CheckBox>(R.id.resume_dont_ask)!!
        assertFalse(box.isChecked)
        dialog.getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
        idle()
        assertEquals(0, viewer.page())
        assertEquals(ResumeMode.ASK, prefs.resumeMode)
    }

    @Test
    fun dontAskAgainWithResumeMeansYes() {
        savePosition(5)
        val viewer = launch()
        val dialog = askDialog()!!
        dialog.findViewById<CheckBox>(R.id.resume_dont_ask)!!.isChecked = true
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        idle()
        assertEquals(5, viewer.page())
        assertEquals(ResumeMode.YES, prefs.resumeMode)
    }

    @Test
    fun dontAskAgainWithFirstPageMeansNo() {
        savePosition(5)
        val viewer = launch()
        val dialog = askDialog()!!
        dialog.findViewById<CheckBox>(R.id.resume_dont_ask)!!.isChecked = true
        dialog.getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
        idle()
        assertEquals(0, viewer.page())
        assertEquals(ResumeMode.NO, prefs.resumeMode)
    }

    /** Opens the book, turns it on to its last page and [back] pages back, then leaves it; the page it opened at. */
    private fun readToTheEndAnd(back: Int): Int {
        val intent = Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, book.absolutePath)
        val controller = Robolectric.buildActivity(ViewerActivity::class.java, intent).setup()
        val viewer = controller.get()
        idleUntil("the book open") { viewer.findViewById<View>(R.id.viewer_progress).visibility != View.VISIBLE }
        val opened = viewer.page()
        while (viewer.page() < 7) viewer.findViewById<View>(R.id.btn_next_page).performClick()
        repeat(back) { viewer.findViewById<View>(R.id.btn_prev_page).performClick() }
        idle()
        controller.pause().stop().destroy()
        return opened
    }

    @Test
    fun aFinishedBookLeftPartwaySinceResumesThereAndStaysRead() {
        prefs.resumeMode = ResumeMode.YES
        assertEquals(0, readToTheEndAnd(back = 3))
        assertEquals(true, library.isRead(bookId(book)))
        assertEquals("resumed, then finished again", 4, readToTheEndAnd(back = 0))
        assertEquals("finished", 0, readToTheEndAnd(back = 2))
        assertEquals(true, library.isRead(bookId(book)))
        // The backup holds it too.
        val kept = library.exportAll()
        library.clearHistory()
        library.importAll(kept)
        prefs.resumeMode = ResumeMode.ASK
        launch()
        assertNotNull(askDialog())
    }

    @Test
    fun aFinishedBookMarkedUnreadStartsOverUnaskedAndStaysUnread() {
        savePosition(7)
        library.setRead(ref(book), true)
        library.setRead(ref(book), false)
        for (mode in listOf(ResumeMode.YES, ResumeMode.ASK)) {
            savePosition(7)
            prefs.resumeMode = mode
            assertEquals("$mode", 0, launch().page())
            assertNull("$mode", askDialog())
            assertFalse("$mode", library.isRead(bookId(book)))
        }
    }

    /** Left as it opens, by Back or the arrow; it is let go at once, and the screen ends a little later. */
    @Test
    fun aBookLeftWhileItOpensAsksNothing() {
        savePosition(5)
        val begun = CountDownLatch(1)
        val go = CountDownLatch(1)
        val main = Thread.currentThread()
        val handler = main.uncaughtExceptionHandler
        val uncaught = CopyOnWriteArrayList<Throwable>()
        main.uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, e -> uncaught += e }
        // Its opening waits for a file taking its place.
        val placing = thread { OpenBooks.unlessOpen(book.path) { begun.countDown(); go.await() } }
        try {
            begun.await()
            val intent = Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, book.absolutePath)
            val controller = Robolectric.buildActivity(ViewerActivity::class.java, intent).setup()
            val viewer = controller.get()
            assertFalse(viewer.openSettled())
            viewer.finish()
            controller.pause()
            go.countDown()
            idleUntil("the opening ended") { viewer.openSettled() }
            assertEquals(emptyList<Throwable>(), uncaught.toList())
            assertNull(askDialog())
            controller.stop().destroy()
        } finally {
            main.uncaughtExceptionHandler = handler
            go.countDown()
            placing.join()
        }
        assertEquals(5, library.pageFor(bookId(book)))
    }
}
