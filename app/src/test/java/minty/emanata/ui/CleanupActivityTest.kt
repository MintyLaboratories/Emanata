package minty.emanata.ui

import android.Manifest
import android.app.Application
import android.content.DialogInterface
import android.content.Intent
import android.os.Environment
import android.os.Looper
import android.os.SystemClock
import android.text.format.Formatter
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.button.MaterialButton
import minty.emanata.R
import minty.emanata.data.OpenBooks
import minty.emanata.data.Thumbs
import minty.emanata.files.DeviceSpace
import minty.emanata.reader.Fixtures
import minty.emanata.reader.TestImages
import minty.emanata.testing.closeRightAfter
import minty.emanata.testing.idleUntil
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/** Bit-identical copies show as one cover with every place a copy is. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class CleanupActivityTest {

    private lateinit var context: Application
    private lateinit var root: File
    private lateinit var copies: List<File>

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        shadowOf(context).grantPermissions(Manifest.permission.READ_EXTERNAL_STORAGE)
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        root = File(Environment.getExternalStorageDirectory(), "stacks").apply { deleteRecursively(); mkdirs() }
        val content = Random(7).nextBytes(4096)
        copies = listOf("first/Tale.cbz", "second/Tale.cbz", "third/Tale again.cbz").map {
            File(root, it).apply { parentFile!!.mkdirs(); writeBytes(content) }
        }
        File(root, "first/Other.cbz").writeBytes(Random(8).nextBytes(4096))
    }

    /** Waits until the search is over: its progress gone and the similar-books bar no longer running. */
    private fun settle(activity: CleanupActivity) {
        val progress = activity.findViewById<View>(R.id.cleanup_progress)
        val bar = activity.findViewById<View>(R.id.similar_bar)
        val stop = activity.findViewById<View>(R.id.similar_stop)
        idleUntil("the search over") { progress.visibility != View.VISIBLE && !(bar.visibility == View.VISIBLE && stop.visibility == View.VISIBLE) }
    }

    /** Confirms the delete asked, and waits until the list has dropped what it deleted: then nothing is left ticked. */
    private fun confirmDelete(activity: CleanupActivity) {
        (ShadowDialog.getLatestDialog() as AlertDialog).getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        val delete = activity.findViewById<MaterialButton>(R.id.cleanup_delete)
        idleUntil("the ticked books deleted") { !delete.isEnabled }
    }

    /** The screen [launch] started. */
    private lateinit var controller: ActivityController<CleanupActivity>

    /** Opens the screen and waits for its search and, unless not [covers], the covers in view: a file being read cannot be deleted on every system. */
    private fun launch(covers: Boolean = true): Pair<CleanupActivity, RecyclerView> {
        val intent = Intent(context, CleanupActivity::class.java)
            .putExtra(CleanupActivity.EXTRA_MODE, CleanupActivity.MODE_DUPES)
            .putExtra(CleanupActivity.EXTRA_ROOT, root.absolutePath)
        controller = Robolectric.buildActivity(CleanupActivity::class.java, intent).setup()
        val activity = controller.get()
        settle(activity)
        val list = activity.findViewById<RecyclerView>(R.id.cleanup_list)
        list.measure(0, 0)
        list.layout(0, 0, 1200, 2400)
        if (covers) awaitLeftoverWork()
        return activity to list
    }

    private fun RecyclerView.row(position: Int): View = findViewHolderForAdapterPosition(position)!!.itemView

    /** No work of this test's screens runs on into the next. */
    @After
    fun awaitLeftovers() = awaitLeftoverWork()

    @Test
    fun identicalCopiesShowOneCoverAndEveryPlace() {
        val (_, list) = launch()
        assertEquals(2, list.adapter!!.itemCount)
        assertEquals(context.getString(R.string.dupes_identical), list.row(0).findViewById<TextView>(R.id.title).text.toString())
        val group = list.row(1)
        assertTrue(group.findViewById<View>(R.id.box) != null)
        val places = group.findViewById<LinearLayout>(R.id.locations)
        assertEquals(3, places.childCount)
        val titles = (0 until places.childCount).map { places.getChildAt(it).findViewById<TextView>(R.id.title).text.toString() }
        assertTrue(titles.toString(), titles[0].endsWith("first"))
        // Copies whose names differ show their names.
        assertEquals("Tale again.cbz", places.getChildAt(2).findViewById<TextView>(R.id.subtitle).text.toString())
    }

    @Test
    fun synologyThumbnailsAreNoCopies() {
        val thumbnail = Random(9).nextBytes(2048)
        for (dir in listOf("first", "second")) File(root, "$dir/@eaDir/Tale.cbz/SYNOFILE_THUMB_M.jpg").apply { parentFile!!.mkdirs(); writeBytes(thumbnail) }
        val (_, list) = launch()
        assertEquals("the books' header and group", 2, list.adapter!!.itemCount)
        assertEquals(3, list.row(1).findViewById<LinearLayout>(R.id.locations).childCount)
    }

    @Test
    fun aHiddenFolderOpenedItselfIsSearched() {
        val hidden = File(root, ".vault")
        for (name in listOf("a", "b")) File(hidden, "$name/Tale.cbz").apply { parentFile!!.mkdirs(); writeBytes(copies[0].readBytes()) }
        root = hidden
        val (_, list) = launch()
        assertEquals(2, list.adapter!!.itemCount)
        assertEquals(2, list.row(1).findViewById<LinearLayout>(R.id.locations).childCount)
    }

    @Test
    fun withNoCopiesKeepOneOfEachIsOff() {
        copies.drop(1).forEach { assertTrue(it.delete()) }
        val (activity, _) = launch()
        assertFalse(activity.findViewById<View>(R.id.cleanup_select).isEnabled)
    }

    @Test
    fun keepOneOfEachDeletesTheOtherCopies() {
        val (activity, list) = launch()
        assertTrue(activity.findViewById<View>(R.id.cleanup_select).isEnabled)
        activity.findViewById<MaterialButton>(R.id.cleanup_select).performClick()
        val delete = activity.findViewById<MaterialButton>(R.id.cleanup_delete)
        assertTrue(delete.isEnabled)
        delete.performClick()
        confirmDelete(activity)
        assertTrue(copies[0].exists())
        assertFalse(copies[1].exists())
        assertFalse(copies[2].exists())
        // Nothing left to compare: the group and its header are gone.
        assertEquals(0, list.adapter!!.itemCount)
        assertFalse(activity.findViewById<View>(R.id.cleanup_select).isEnabled)
    }

    /** Taps Delete, confirms it and gives what is said of files left. */
    private fun deleteTold(activity: CleanupActivity): String {
        ShadowToast.reset()
        activity.findViewById<MaterialButton>(R.id.cleanup_delete).performClick()
        (ShadowDialog.getLatestDialog() as AlertDialog).getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        idleUntil("the failure told") { ShadowToast.getTextOfLatestToast() != null }
        return ShadowToast.getTextOfLatestToast()
    }

    /** The list may be old by the time Delete is tapped. */
    @Test
    fun theLastCopiesStayWhenTheOneToKeepIsGoneOrAnother() {
        for (gone in listOf(true, false)) {
            setUp()
            val (activity, _) = launch()
            activity.findViewById<MaterialButton>(R.id.cleanup_select).performClick()
            if (gone) assertTrue(copies[0].delete()) else copies[0].writeBytes(ByteArray(10))
            val name = "Tale.cbz"
            val why = context.getString(if (gone) R.string.file_gone else R.string.file_altered, name)
            assertEquals(context.getString(R.string.failed_because, "Couldn't delete 2 files", why), deleteTold(activity))
            assertEquals(listOf(true, true), copies.drop(1).map { it.exists() })
            controller.close()
            awaitLeftoverWork()
        }
    }

    @Test
    fun aCopyWrittenAnewSinceItWasFoundStays() {
        val (activity, _) = launch()
        activity.findViewById<MaterialButton>(R.id.cleanup_select).performClick()
        copies[1].writeBytes(Random(9).nextBytes(5000))
        val why = context.getString(R.string.file_altered, "Tale.cbz")
        assertEquals(context.getString(R.string.failed_because, "Couldn't delete 1 file", why), deleteTold(activity))
        assertEquals(listOf(true, true, false), copies.map { it.exists() })
        assertEquals(5000, copies[1].length())
    }

    @Test
    fun everyCopyTickedGoes() {
        val (activity, list) = launch()
        val places = list.row(1).findViewById<LinearLayout>(R.id.locations)
        for (i in 0 until places.childCount) places.getChildAt(i).performClick()
        activity.findViewById<MaterialButton>(R.id.cleanup_delete).performClick()
        confirmDelete(activity)
        assertEquals(listOf(false, false, false), copies.map { it.exists() })
    }

    /** As in another window. */
    @Test
    fun aBookOpenInTheReaderStays() {
        val (activity, _) = launch()
        activity.findViewById<MaterialButton>(R.id.cleanup_select).performClick()
        OpenBooks.opened(copies[1].absolutePath)
        try {
            assertEquals(context.getString(R.string.failed_because, "Couldn't delete 1 file", context.getString(R.string.file_in_reader)), deleteTold(activity))
        } finally {
            OpenBooks.closed(copies[1].absolutePath)
        }
        assertEquals(listOf(true, true, false), copies.map { it.exists() })
    }

    @Test
    fun theCopiesGoThoughTheScreenClosesAtOnce() {
        val (activity, _) = launch()
        activity.findViewById<MaterialButton>(R.id.cleanup_select).performClick()
        activity.findViewById<MaterialButton>(R.id.cleanup_delete).performClick()
        controller.closeRightAfter { (ShadowDialog.getLatestDialog() as AlertDialog).getButton(DialogInterface.BUTTON_POSITIVE).performClick() }
        awaitLeftoverWork()
        assertEquals(listOf(true, false, false), copies.map { it.exists() })
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun aClosedScreenMakesNoMoreCovers() {
        root.deleteRecursively()
        val book = Fixtures.zip(File(root.apply { mkdirs() }, "a.cbz"), "01.png" to TestImages.png(37, 53))
        book.copyTo(File(root, "b.cbz"))
        val covers = File(context.cacheDir, "covers").apply { deleteRecursively() }
        val release = CountDownLatch(1)
        val held = AtomicInteger()
        val before = Thumbs.arrivals
        // Asked as each cover starts, before its page is read.
        Thumbs.arrivals = {
            held.incrementAndGet()
            release.await()
            0
        }
        try {
            launch(covers = false)
            idleUntil("a cover started") { held.get() > 0 }
            controller.close()
            release.countDown()
            awaitLeftoverWork()
            assertEquals(emptyList<String>(), covers.walk().filter { it.isFile }.map { it.name }.toList())
        } finally {
            release.countDown()
            Thumbs.arrivals = before
        }
    }

    @Test
    fun deletingTheShownCopyKeepsTheGroupOnTheOthers() {
        val (activity, list) = launch()
        list.row(1).findViewById<LinearLayout>(R.id.locations).getChildAt(0).performClick()
        activity.findViewById<MaterialButton>(R.id.cleanup_delete).performClick()
        confirmDelete(activity)
        assertFalse(copies[0].exists())
        list.layout(0, 0, 1200, 2400)
        val places = list.row(1).findViewById<LinearLayout>(R.id.locations)
        assertEquals(2, places.childCount)
        assertTrue(places.getChildAt(0).findViewById<TextView>(R.id.title).text.endsWith("second"))
        assertEquals("Tale.cbz", list.row(1).findViewById<TextView>(R.id.title).text.toString())
    }

    /** A touch with fingers at [xs], all at height [y]. */
    private fun touch(action: Int, y: Float, vararg xs: Float): MotionEvent {
        val properties = Array(xs.size) { i ->
            MotionEvent.PointerProperties().apply {
                id = i
                toolType = MotionEvent.TOOL_TYPE_FINGER
            }
        }
        val coords = Array(xs.size) { i ->
            MotionEvent.PointerCoords().apply {
                x = xs[i]
                this.y = y
                pressure = 1f
                size = 1f
            }
        }
        val now = SystemClock.uptimeMillis()
        return MotionEvent.obtain(now, now, action, xs.size, properties, coords, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
    }

    @Test
    fun aSpreadOnTheGroupPeeksIntoTheBook() {
        val (activity, list) = launch()
        val group = list.row(1)
        val x = group.left + group.width / 4f
        val y = group.top + group.height / 2f
        val second = 1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT
        // Two fingers on the group spread part-way, which leaves a peek open.
        list.dispatchTouchEvent(touch(MotionEvent.ACTION_DOWN, y, x))
        list.dispatchTouchEvent(touch(MotionEvent.ACTION_POINTER_DOWN or second, y, x, x + 10))
        for (step in 1..4) list.dispatchTouchEvent(touch(MotionEvent.ACTION_MOVE, y, x, x + 10 + 30f * step))
        list.dispatchTouchEvent(touch(MotionEvent.ACTION_POINTER_UP or second, y, x, x + 130))
        list.dispatchTouchEvent(touch(MotionEvent.ACTION_UP, y, x))
        shadowOf(Looper.getMainLooper()).idle()
        val content = activity.findViewById<ViewGroup>(android.R.id.content)
        val peek = (0 until content.childCount).map { content.getChildAt(it) }.filterIsInstance<PeekOverlay>().single()
        assertTrue(peek.isShowing)
        @Suppress("DEPRECATION")
        activity.onBackPressed()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(peek.isShowing)
        assertFalse(activity.isFinishing)
    }

    @Test
    fun keepOneOfEachLeavesThePagesOfChapters() {
        val pages = listOf("Chapter 1/001.png", "Chapter 1/004.png", "Chapter 2/002.png", "Chapter 3/002.png").map {
            File(root, it).apply { parentFile!!.mkdirs(); writeBytes(Random(9).nextBytes(2048)) }
        }
        val (activity, list) = launch()
        assertEquals("the pages are listed", 3, list.adapter!!.itemCount)
        activity.findViewById<MaterialButton>(R.id.cleanup_select).performClick()
        assertEquals(context.getString(R.string.dupes_images_left), ShadowToast.getTextOfLatestToast())
        activity.findViewById<MaterialButton>(R.id.cleanup_delete).performClick()
        confirmDelete(activity)
        assertEquals(listOf(true, false, false), copies.map { it.exists() })
        assertTrue(pages.all { it.exists() })
    }

    @Test
    fun turningTheDeviceKeepsWhatIsTicked() {
        val intent = Intent(context, CleanupActivity::class.java)
            .putExtra(CleanupActivity.EXTRA_MODE, CleanupActivity.MODE_DUPES)
            .putExtra(CleanupActivity.EXTRA_ROOT, root.absolutePath)
        val controller = Robolectric.buildActivity(CleanupActivity::class.java, intent).setup()
        val activity = controller.get()
        settle(activity)
        activity.findViewById<MaterialButton>(R.id.cleanup_select).performClick()
        val said = activity.findViewById<MaterialButton>(R.id.cleanup_delete).text.toString()
        RuntimeEnvironment.setQualifiers("+land")
        controller.configurationChange()
        assertSame(activity, controller.get())
        val delete = controller.get().findViewById<MaterialButton>(R.id.cleanup_delete)
        assertEquals(true to said, delete.isEnabled to delete.text.toString())
    }

    /** As a change of dark mode, font size or language does. */
    @Test
    fun theScreenMadeAgainTicksWhatWasTickedOnceFound() {
        val intent = Intent(context, CleanupActivity::class.java)
            .putExtra(CleanupActivity.EXTRA_MODE, CleanupActivity.MODE_DUPES)
            .putExtra(CleanupActivity.EXTRA_ROOT, root.absolutePath)
        val controller = Robolectric.buildActivity(CleanupActivity::class.java, intent).setup()
        val before = controller.get()
        settle(before)
        before.findViewById<MaterialButton>(R.id.cleanup_select).performClick()
        // One of the two ticked goes meanwhile: it is not found again, so not ticked.
        assertTrue(copies[2].delete())
        controller.recreate()
        val activity = controller.get()
        assertNotSame(before, activity)
        settle(activity)
        val delete = activity.findViewById<MaterialButton>(R.id.cleanup_delete)
        assertEquals(context.getString(R.string.delete_selected_n, 1, Formatter.formatShortFileSize(context, 4096)), delete.text.toString())
        delete.performClick()
        confirmDelete(activity)
        assertEquals(listOf(true, false), copies.take(2).map { it.exists() })
    }

    @Test
    fun aFileThatCannotBeDeletedIsToldWithTheReasonAndStaysTicked() {
        val (activity, _) = launch()
        fun deleteTicked(): String {
            ShadowToast.reset()
            activity.findViewById<MaterialButton>(R.id.cleanup_delete).performClick()
            (ShadowDialog.getLatestDialog() as AlertDialog).getButton(DialogInterface.BUTTON_POSITIVE).performClick()
            idleUntil("the failure told") { ShadowToast.getTextOfLatestToast() != null }
            return ShadowToast.getTextOfLatestToast()
        }
        activity.findViewById<MaterialButton>(R.id.cleanup_select).performClick()
        // A folder with something inside takes the place of one: deleting it as a file fails.
        assertTrue(copies[1].delete())
        File(copies[1], "x").apply { parentFile!!.mkdirs(); writeText("x") }
        DeviceSpace.canWrite = { false }
        try {
            assertEquals("Couldn't delete 1 file: Tale.cbz is in a read-only location", deleteTicked())
            assertTrue(copies[1].exists())
            assertFalse(copies[2].exists())
        } finally {
            DeviceSpace.canWrite = { it.canWrite() }
        }
        // Nothing tells why now.
        assertEquals("Couldn't delete 1 file", deleteTicked())
        assertTrue(copies[1].exists())
    }
}
