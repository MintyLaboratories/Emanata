package minty.emanata.ui

import android.app.Application
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.graphics.Rect
import android.os.Looper
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import minty.emanata.R
import minty.emanata.data.Library
import minty.emanata.data.OpenBooks
import minty.emanata.data.Prefs
import minty.emanata.data.ResumeMode
import minty.emanata.files.ConvertRates
import minty.emanata.files.FileWork
import minty.emanata.files.WorkRates
import minty.emanata.reader.Fixtures
import minty.emanata.reader.Fixtures.entry
import minty.emanata.testing.bookId
import minty.emanata.testing.idleUntil
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import java.io.File
import java.time.Duration
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

/** A solid archive opened in the reader: the offer to repack it as CBZ, and what each answer does. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ViewerActivityRepackTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var context: Application
    private lateinit var library: Library
    private lateinit var dir: File
    private val pages = Array(4) { entry("p%02d.png".format(it), byteArrayOf(it.toByte())) }
    private val controllers = ArrayList<ActivityController<ViewerActivity>>()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit().clear().commit()
        Prefs(context).resumeMode = ResumeMode.NO
        library = Library(context)
        dir = tmp.newFolder("shelf")
        FileWork.reset()
        ConvertRates.reset(context)
    }

    @After
    fun tearDown() {
        controllers.forEach { if (!it.get().isDestroyed) it.pause().stop().destroy() }
        ConvertRates.reset(context)
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun solid(name: String = "one.cbr") = File(dir, name).apply { writeBytes(Fixtures.rar5Bytes(*pages, solid = true)) }

    /**
     * Opens [book] and runs the main looper, a frame's time passing each round (sizes learned
     * are kept after a delay), until it shows and all its open started, the check for solid
     * with it, is done.
     */
    private fun launch(book: File): ViewerActivity {
        val intent = Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, book.absolutePath)
        val controller = Robolectric.buildActivity(ViewerActivity::class.java, intent).setup()
        controllers += controller
        val viewer = controller.get()
        val progress = viewer.findViewById<View>(R.id.viewer_progress)
        idleUntil("the book open and its check for solid done", step = { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16)) }) {
            progress.visibility != View.VISIBLE && viewer.openSettled()
        }
        return viewer
    }

    /** The offer to repack, while it shows. */
    private fun offer(): AlertDialog? = (ShadowDialog.getLatestDialog() as? AlertDialog)?.takeIf {
        it.isShowing && it.findViewById<TextView>(R.id.dialog_message)?.text?.toString() == context.getString(R.string.repack_note)
    }

    /** A file taking the opened book's place, as on a slow share: the reader starts at once and shows the book once that is done. */
    @Test
    fun aBookBeingReplacedOpensOnceItIsInPlace() {
        val book = solid()
        val placing = CountDownLatch(1)
        val go = CountDownLatch(1)
        val work = thread { OpenBooks.unlessOpen(book.absolutePath) { placing.countDown(); go.await() } }
        placing.await()
        val intent = Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, book.absolutePath)
        val controller = Robolectric.buildActivity(ViewerActivity::class.java, intent).setup()
        controllers += controller
        val progress = controller.get().findViewById<View>(R.id.viewer_progress)
        idle()
        assertEquals(View.VISIBLE, progress.visibility)
        assertEquals(null, controller.get().pageAdapter)
        go.countDown()
        work.join()
        idleUntil("the book open", step = { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16)) }) { progress.visibility != View.VISIBLE && controller.get().openSettled() }
        assertNotNull(controller.get().pageAdapter)
    }

    @Test
    fun aSolidArchiveIsOfferedRepackingAndNotNowIsKept() {
        val book = solid()
        launch(book)
        val dialog = offer() ?: throw AssertionError("no offer")
        val title = dialog.findViewById<TextView>(androidx.appcompat.R.id.alertTitle)!!.text.toString()
        assertEquals(context.getString(R.string.repack_title_one, book.name), title)
        dialog.getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
        idle()
        assertTrue(library.repackDeclined(bookId(book)))
        // Not asked again for that book.
        ShadowDialog.reset()
        launch(book)
        assertEquals(null, offer())
    }

    @Test
    fun neverSuggestAgainTurnsTheSettingOffAndKeepsNothingForTheBook() {
        val book = solid()
        launch(book)
        val dialog = offer() ?: throw AssertionError("no offer")
        assertEquals("Never suggest again", dialog.getButton(DialogInterface.BUTTON_NEUTRAL).text.toString())
        dialog.getButton(DialogInterface.BUTTON_NEUTRAL).performClick()
        idle()
        assertFalse(dialog.isShowing)
        assertFalse(Prefs(context).suggestRepack)
        assertFalse(library.repackDeclined(bookId(book)))
        assertTrue(book.exists())
        // Neither this book nor another asks.
        ShadowDialog.reset()
        launch(book)
        assertEquals(null, offer())
        launch(solid("two.cbr"))
        assertEquals(null, offer())
        // Turned on again, this one does.
        Prefs(context).suggestRepack = true
        launch(book)
        assertNotNull(offer())
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun theThreeButtonsFitOnAPhone() {
        for (language in listOf("", "en-rXA-")) {
            RuntimeEnvironment.setQualifiers("${language}w360dp-h780dp-port-xhdpi")
            ShadowDialog.reset()
            val viewer = launch(solid("fits$language.cbr"))
            val dialog = (ShadowDialog.getLatestDialog() as? AlertDialog)?.takeIf { it.isShowing } ?: throw AssertionError("no offer")
            val window = dialog.window!!.decorView
            assertTrue("${window.width}", window.width in 1..viewer.resources.displayMetrics.widthPixels)
            val places = listOf(DialogInterface.BUTTON_POSITIVE, DialogInterface.BUTTON_NEGATIVE, DialogInterface.BUTTON_NEUTRAL).map { which ->
                val button = dialog.getButton(which)
                val at = IntArray(2).also(button::getLocationInWindow)
                val place = Rect(at[0], at[1], at[0] + button.width, at[1] + button.height)
                assertTrue("${button.text} at $place of ${window.width}x${window.height}", !place.isEmpty && Rect(0, 0, window.width, window.height).contains(place))
                val text = button.layout
                assertTrue("${button.text} is cut", (0 until text.lineCount).none { text.getEllipsisCount(it) > 0 } && text.height <= button.height)
                place
            }
            for (i in places.indices) for (j in 0 until i) assertFalse("$places", Rect.intersects(places[i], places[j]))
        }
    }

    @Test
    fun theNoteDismissedByBackOrATapOutsideCountsAsNotNow() {
        val book = solid()
        launch(book)
        val dialog = offer() ?: throw AssertionError("no offer")
        // Back and a tap outside both cancel the dialog.
        dialog.cancel()
        idle()
        assertTrue(library.repackDeclined(bookId(book)))
    }

    @Test
    fun theBookClosedWhileTheNoteShowsLeavesItUnanswered() {
        val book = solid()
        launch(book)
        val dialog = offer() ?: throw AssertionError("no offer")
        controllers.last().pause().stop().destroy()
        idle()
        assertFalse(dialog.isShowing)
        assertFalse(library.repackDeclined(bookId(book)))
        // Offered again on the next open.
        ShadowDialog.reset()
        launch(book)
        assertNotNull(offer())
    }

    @Test
    fun notOfferedWhenTheSettingIsOffOrTheArchiveIsNotSolid() {
        Prefs(context).suggestRepack = false
        launch(solid())
        assertEquals(null, offer())
        Prefs(context).suggestRepack = true
        ShadowDialog.reset()
        launch(File(dir, "plain.cbr").apply { writeBytes(Fixtures.rar4Bytes(*pages)) })
        assertEquals(null, offer())
    }

    @Test
    fun repackingLetsTheBookGoAndQueuesTheOperation() {
        val book = solid()
        val viewer = launch(book)
        val dialog = offer() ?: throw AssertionError("no offer")
        dialog.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.compact_in_place)!!.isChecked = true
        dialog.findViewById<com.google.android.material.checkbox.MaterialCheckBox>(R.id.convert_embed)!!.isChecked = true
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        idle()
        assertTrue(viewer.isFinishing)
        assertTrue(Prefs(context).embedMetadata)
        assertFalse(OpenBooks.isOpen(book.absolutePath))
        assertTrue(Prefs(context).compactInPlace)
        val cbz = File(dir, "one.cbz")
        idleUntil("the repack done") { FileWork.operations.value.isNotEmpty() && FileWork.operations.value.all { it.outcome != null } }
        val status = FileWork.operations.value.single()
        assertEquals(FileWork.Kind.REPACK, status.kind)
        assertTrue("${status.outcome}", status.outcome is FileWork.Outcome.Done)
        assertTrue(cbz.isFile)
        assertFalse(book.exists())
        assertNotEquals(0, cbz.length())
        // Embed metadata checked: Emanata's data in a new ComicInfo.xml.
        val info = java.util.zip.ZipFile(cbz).use { z -> minty.emanata.reader.ComicInfo.parse(z.getInputStream(z.getEntry("ComicInfo.xml")).readBytes()) }
        assertNotNull(info.emanata)
        assertFalse("not offered for the CBZ", library.repackDeclined(bookId(cbz)))
    }

    @Test
    fun theOfferSaysHowLongRepackingTakes() {
        val book = solid()
        // Reading this device's RARs as slow as three minutes for this book.
        val perByte = 180.0 / book.length()
        File(context.noBackupFilesDir, "convert_rates.txt").writeText("read/device/rar=1e12,${1e12 * perByte}")
        ConvertRates.reset()
        launch(book)
        val dialog = offer() ?: throw AssertionError("no offer")
        val line = dialog.findViewById<TextView>(R.id.convert_estimate)!!
        idleUntil("the estimate") { line.text.toString() != context.getString(R.string.takes_estimating) }
        assertEquals(View.VISIBLE, line.visibility)
        val away = TimeText.span(context, 180 * WorkRates.BACK_SLOWDOWN)
        assertEquals(context.getString(R.string.takes_away, context.getString(R.string.takes_minutes, 3), away), line.text.toString())
    }
}
