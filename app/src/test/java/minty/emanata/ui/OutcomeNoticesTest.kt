package minty.emanata.ui

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.ContextWrapper
import androidx.appcompat.app.AlertDialog
import androidx.test.core.app.ApplicationProvider
import minty.emanata.R
import minty.emanata.compact.UpscaleStopped
import minty.emanata.compact.UpscaleStopped.Why
import minty.emanata.data.Library
import minty.emanata.data.Prefs
import minty.emanata.files.FileWork
import minty.emanata.net.ChangeRefused
import minty.emanata.testing.awaitUntil
import minty.emanata.testing.idleUntil
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast
import java.io.File

/** Operations that end with no library screen there: a notification tells, then the library, also once the app was ended. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class OutcomeNoticesTest {
    private lateinit var context: Application
    private val screens = ArrayList<ActivityController<AboutActivity>>()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        Prefs(context).askedNotifications = true
        FileWork.reset()
        OutcomeNotices.stopped()
        FileWork.onUntold = { OutcomeNotices.untold(context, it) }
    }

    @After
    fun tearDown() {
        for (screen in screens) screen.pause().stop().destroy()
        FileWork.onUntold = {}
        FileWork.reset()
        OutcomeNotices.stopped()
    }

    /** A library screen comes to the front. */
    private fun open() {
        val screen = Robolectric.buildActivity(AboutActivity::class.java).create()
        FileActions(screen.get(), Library(context), Prefs(context), { "Device" }, {}, {})
        screens += screen.start().resume()
    }

    private fun shown(): List<Notification> = shadowOf(context.getSystemService(NotificationManager::class.java)).allNotifications

    private fun kept() = File(context.noBackupFilesDir, "untold-outcomes").list().orEmpty().toList()

    private fun ended(kind: FileWork.Kind, outcome: FileWork.Outcome, name: String = "A.cbz", count: Int = 3) {
        FileWork.start(kind, name, count) { outcome }
        awaitUntil("it to end") { !FileWork.busy }
    }

    private fun titles() = shown().map { it.extras.getString(Notification.EXTRA_TITLE) }

    private fun message() = (ShadowDialog.getLatestDialog() as AlertDialog).findViewById<android.widget.TextView>(android.R.id.message)!!.text.toString()

    private val givenUp = listOf(UpscaleStopped(Why.MODEL_FAILED, "A.cbz"), UpscaleStopped(Why.NOT_ENCODED, "B.cbz")).let {
        FileWork.Outcome.Failed(it[0], 1, 3, summary = FileWork.Summary(0, stopped = it))
    }

    @Test
    fun aRunThatEndedWithTheAppAwayAndThenEndedIsStillTold() {
        ended(FileWork.Kind.UPSCALE, givenUp)
        val notice = shown().single()
        assertEquals(context.getString(R.string.upscale_stopped_title), notice.extras.getString(Notification.EXTRA_TITLE))
        val whole = notice.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString()
        assertTrue(whole, "A.cbz" in whole && "B.cbz" in whole)
        assertEquals(Notification.VISIBILITY_PRIVATE, notice.visibility)
        val public = notice.publicVersion.extras
        assertEquals("File operations", public.getString(Notification.EXTRA_TITLE))
        assertEquals("An operation has ended", public.getString(Notification.EXTRA_TEXT))
        assertTrue(public.keySet().none { ".cbz" in public.get(it).toString() })
        assertEquals("goes when tapped, stays until then", Notification.FLAG_AUTO_CANCEL, notice.flags and (Notification.FLAG_AUTO_CANCEL or Notification.FLAG_ONGOING_EVENT))
        assertEquals(ListActivity::class.java.name, shadowOf(notice.contentIntent).savedIntent.component!!.className)

        // The app is ended, and opens again.
        FileWork.reset()
        OutcomeNotices.stopped()
        open()
        idleUntil("it to be told") { ShadowDialog.getLatestDialog() != null }
        assertEquals(whole, message())
        assertEquals(emptyList<Notification>(), shown())
        assertEquals(emptyList<String>(), kept())
    }

    @Test
    fun theLibraryTellsItOnceWhenTheAppIsStillThere() {
        ended(FileWork.Kind.COPY, FileWork.Outcome.Done(null, count = 3))
        val copied = context.resources.getQuantityString(R.plurals.copied_count, 3, 3)
        val copying = context.resources.getQuantityString(R.plurals.op_copying, 3, 3)
        assertEquals(copied, shown().single().extras.getString(Notification.EXTRA_TEXT))
        assertEquals(listOf(copying), titles())
        assertEquals(1, kept().size)
        open()
        idleUntil("it to be told") { FileWork.operations.value.isEmpty() && kept().isEmpty() }
        assertEquals("$copying\n$copied", ShadowToast.getTextOfLatestToast())
        assertEquals(1, ShadowToast.shownToastCount())
        assertEquals(emptyList<Notification>(), shown())
    }

    @Test
    fun aNoteOfPagesComesAfterWhatWasDone() {
        val summary = FileWork.Summary(0, failed = mapOf("A.cbz" to listOf("4.jxl")))
        ended(FileWork.Kind.COMPATIBLE, FileWork.Outcome.Done(null, count = 1, summary = summary))
        FileWork.reset()
        OutcomeNotices.stopped()
        open()
        idleUntil("it to be told") { ShadowDialog.getLatestDialog() != null }
        assertTrue(message(), "4.jxl" in message())
        // In a toast where it fits one, else in the dialog before.
        val first = ShadowToast.getTextOfLatestToast() ?: (ShadowDialog.getShownDialogs().first() as AlertDialog).findViewById<android.widget.TextView>(android.R.id.message)!!.text.toString()
        assertTrue(first, context.resources.getQuantityString(R.plurals.compatible_count, 1, 1) in first)
    }

    /** Three that failed alike, each on its own book. */
    private fun threeFailed(): List<String> {
        val full = FileWork.Outcome.Failed(ChangeRefused(ChangeRefused.Why.DEVICE_FULL))
        val each = listOf(
            Triple(FileWork.Kind.COMPACT, R.string.file_compacting, "A.cbz"), Triple(FileWork.Kind.PACK, R.string.file_packing, "B"),
            Triple(FileWork.Kind.COPY, R.string.file_copying, "C.cbz")
        )
        for ((kind, _, name) in each) ended(kind, full, name, 1)
        return each.map { (_, doing, name) -> context.getString(R.string.op_named, context.getString(doing), name) }
    }

    private fun toldInOneDialog(abouts: List<String>) {
        idleUntil("them to be told") { ShadowDialog.getLatestDialog() != null && kept().isEmpty() }
        val why = context.getString(R.string.file_failed, context.getString(R.string.no_free_space))
        assertEquals(abouts.joinToString("\n\n") { "$it\n$why" }, message())
        assertEquals(1, ShadowDialog.getShownDialogs().size)
        assertEquals(0, ShadowToast.shownToastCount())
        assertEquals(emptyList<Notification>(), shown())
    }

    @Test
    fun severalAreToldApartAndTogether() {
        val abouts = threeFailed()
        assertEquals(abouts.toSet(), titles().toSet())
        open()
        toldInOneDialog(abouts)
    }

    @Test
    fun severalOfAnEarlierProcessAreToldTogether() {
        val abouts = threeFailed()
        FileWork.reset()
        OutcomeNotices.stopped()
        open()
        toldInOneDialog(abouts)
    }

    @Test
    fun oneToldWhileItIsBeingKeptIsLetGo() {
        FileWork.onUntold = {}
        ended(FileWork.Kind.COPY, FileWork.Outcome.Done(null))
        val status = FileWork.operations.value.single()
        var told = false
        OutcomeNotices.untold(object : ContextWrapper(context) {
            override fun getNoBackupFilesDir(): File {
                if (!told) {
                    told = true
                    FileWork.acknowledge(status.id)
                    OutcomeNotices.told(baseContext, status.id)
                }
                return super.getNoBackupFilesDir()
            }
        }, status)
        assertTrue(told)
        assertEquals(emptyList<String>(), kept())
        assertEquals(emptyList<Notification>(), shown())
    }

    @Test
    fun oneToldByAScreenThereOrCanceledLeavesNone() {
        ended(FileWork.Kind.COPY, FileWork.Outcome.Canceled(1, 3))
        assertEquals(emptyList<Notification>(), shown())
        open()
        idleUntil("it to be told") { FileWork.operations.value.isEmpty() }
        FileWork.start(FileWork.Kind.COPY, "A.cbz") { FileWork.Outcome.Done(null) }
        idleUntil("it to be told") { FileWork.operations.value.isEmpty() }
        assertEquals(emptyList<Notification>(), shown())
        assertEquals(emptyList<String>(), kept())
    }

    @Test
    fun aDamagedOneIsDropped() {
        File(context.noBackupFilesDir, "untold-outcomes").mkdirs()
        File(context.noBackupFilesDir, "untold-outcomes/0-1").writeText("[{")
        assertEquals(0, OutcomeNotices.left(context).size)
        assertEquals(emptyList<String>(), kept())
        assertNull(ShadowDialog.getLatestDialog())
    }
}
