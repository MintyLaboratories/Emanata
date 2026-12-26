package minty.emanata.ui

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.graphics.Matrix
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import androidx.viewpager2.widget.ViewPager2
import com.google.android.material.slider.Slider
import minty.emanata.R
import minty.emanata.data.BookRef
import minty.emanata.data.Library
import minty.emanata.data.Prefs
import minty.emanata.data.ResumeMode
import minty.emanata.data.TwoPage
import minty.emanata.reader.Adjustments
import minty.emanata.reader.AutoScroll
import minty.emanata.reader.Fixtures
import minty.emanata.testing.idleUntil
import org.junit.Assert.assertEquals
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
import org.robolectric.annotation.Config
import java.io.File
import java.io.RandomAccessFile
import java.time.Duration
import java.util.concurrent.CountDownLatch
import minty.emanata.net.FakeRemoteFs
import minty.emanata.net.Metered
import minty.emanata.net.MeteredStart
import minty.emanata.net.Remotes
import minty.emanata.reader.TestImages
import minty.emanata.testing.bookId
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

/** Paged auto-scroll turns at the speed's pace, a bar along the bottom filling meanwhile. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ViewerActivityAutoScrollTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var context: Application
    private lateinit var prefs: Prefs
    private lateinit var book: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit().clear().commit()
        prefs = Prefs(context)
        prefs.resumeMode = ResumeMode.NO
        book = Fixtures.zip(File(tmp.newFolder("shelf"), "Book 01.cbz"), *(0 until 3).map { Fixtures.entry("p%02d.png".format(it), byteArrayOf(0)) }.toTypedArray())
    }

    /** Opens the book and waits until everything its open started is done: a late result would land mid-run on the fake clock. */
    private fun launch(): ViewerActivity = launched().get()

    private fun launched(): ActivityController<ViewerActivity> {
        val intent = Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, book.absolutePath)
        val controller = Robolectric.buildActivity(ViewerActivity::class.java, intent).setup()
        val viewer = controller.get()
        val progress = viewer.findViewById<View>(R.id.viewer_progress)
        idleUntil("the book open and all its open started done") { progress.visibility != View.VISIBLE && viewer.openSettled() }
        assertTrue("book still opening", progress.visibility != View.VISIBLE && viewer.openSettled())
        return controller
    }

    private fun pass(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    @Test
    fun aPageTurnsOnceAScreenHeightsTimeIsUpWithTheBarFillingMeanwhile() {
        prefs.autoSpeed = 6f
        val viewer = launch()
        val pager = viewer.findViewById<ViewPager2>(R.id.viewer_pager)
        val bar = viewer.findViewById<View>(R.id.auto_progress)
        shadowOf(viewer).clickMenuItem(R.id.menu_auto_scroll)

        // 6 screens a minute: 10 s a page.
        pass(5_000)
        assertEquals(0, pager.currentItem)
        assertEquals(View.VISIBLE, bar.visibility)
        assertEquals(0.5f, bar.scaleX, 0.01f)
        pass(5_100)
        assertEquals(1, pager.currentItem)
        assertEquals(0f, bar.scaleX, 0.02f)

        // A page turned by hand gets its full time.
        pass(6_000)
        viewer.findViewById<View>(R.id.btn_prev_page).performClick()
        pass(5_000)
        assertEquals(0, pager.currentItem)
        assertEquals(0.5f, bar.scaleX, 0.02f)
        pass(5_200)
        assertEquals(1, pager.currentItem)

        shadowOf(viewer).clickMenuItem(R.id.menu_auto_scroll)
        assertEquals(View.GONE, bar.visibility)
    }

    @Test
    fun thePagesGridHoldsItUntilItClosesAndAPagePickedThereKeepsItPaused() {
        prefs.autoSpeed = 45f
        for (picked in listOf(false, true)) {
            val controller = launched()
            val viewer = controller.get()
            viewer.scrollWithoutBars()
            viewer.tapPage()
            viewer.tap(R.id.auto_play)
            // The grid counts the pages of the book it was asked in: the reader stays there until it shows, and behind it.
            viewer.tap(R.id.btn_pages)
            pass(2 * AutoScroll.pageMs(45f))
            controller.pause().stop()
            pass(2 * AutoScroll.pageMs(45f))
            assertEquals(0, page(viewer))
            assertFalse(flagged(viewer))
            controller.start()
            val result = if (picked) Intent().putExtra(PagesActivity.EXTRA_RESULT_PAGE, 1) else null
            shadowOf(viewer).receiveResult(shadowOf(viewer).nextStartedActivityForResult.intent, if (picked) Activity.RESULT_OK else Activity.RESULT_CANCELED, result)
            controller.resume()
            pass(AutoScroll.pageMs(45f) + 100)
            assertEquals("picked: $picked", 1, page(viewer))
            assertEquals("picked: $picked", !picked, viewer.running())
            assertTrue(viewer.chipShown())
            viewer.finish()
        }
    }

    @Test
    fun theLastPageGetsItsTimeBeforeTheRunEnds() {
        prefs.autoSpeed = 45f
        val viewer = launch()
        val pager = viewer.findViewById<ViewPager2>(R.id.viewer_pager)
        val bar = viewer.findViewById<View>(R.id.auto_progress)
        shadowOf(viewer).clickMenuItem(R.id.menu_auto_scroll)
        pass(2 * AutoScroll.pageMs(45f) + 100)
        assertEquals(2, pager.currentItem)
        assertEquals(View.VISIBLE, bar.visibility)
        pass(AutoScroll.pageMs(45f))
        assertEquals(View.GONE, bar.visibility)
    }

    @Test
    fun theSheetSlidesThroughTheSpeedsAndNamesThePace() {
        val sheet = ReaderSheet(launch())
        val slider = sheet.view<Slider>(R.id.sheet_auto_speed)
        assertEquals((AutoScroll.SPEEDS.size - 1).toFloat(), slider.valueTo, 0f)
        assertEquals(AutoScroll.indexOf(AutoScroll.DEFAULT).toFloat(), slider.value, 0f)
        assertEquals("Auto-scroll speed · 3 screens/min · 20 s a page", sheet.view<TextView>(R.id.sheet_auto_speed_value).text.toString())
    }

    @Test
    fun paceTextReadsInSecondsOrMinutes() {
        val res = context.resources
        assertEquals("1 screen/min · 1 min a page", AutoScrollText.of(res, 1f))
        assertEquals("0.75 screens/min · 1 min 20 s a page", AutoScrollText.of(res, 0.75f))
        assertEquals("45 screens/min · 1.3 s a page", AutoScrollText.of(res, 45f))
        assertEquals("8 screens/min · 7.5 s a page", AutoScrollText.of(res, 8f))
        assertEquals("1.5 screens/min · 40 s a page", AutoScrollText.of(res, 1.5f))
    }

    private fun flagged(viewer: ViewerActivity) = viewer.window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun aTallPageScrollsToItsBottomBeforeItTurns() {
        prefs.detectDirection = false
        prefs.autoSpeed = 6f
        book = Fixtures.zip(File(tmp.root, "Tall.cbz"), *listOf(1000, 140, 140).mapIndexed { i, h -> Fixtures.entry("p%02d.png".format(i), TestImages.png(100, h)) }.toTypedArray())
        val viewer = launch()
        val pager = viewer.findViewById<ViewPager2>(R.id.viewer_pager)
        fun image() = ((pager.getChildAt(0) as RecyclerView).findViewHolderForAdapterPosition(0) as? PageAdapter.PageHolder)?.images?.get(0)
        idleUntil("the tall page at fit width") { image()?.let { it.drawable != null && it.fitMode == ZoomImageView.FitMode.WIDTH } == true }
        fun top() = FloatArray(9).also { image()!!.imageMatrix.getValues(it) }[Matrix.MTRANS_Y]
        shadowOf(viewer).clickMenuItem(R.id.menu_auto_scroll)
        // 3200 px in a 470 px high view: seven screens of 90 %, the last one short.
        var above = 0f
        repeat(7) { screen ->
            pass(10_500 - if (screen == 0) 0L else 500L)
            assertEquals("screen $screen", 0, pager.currentItem)
            assertTrue("screen $screen at ${top()}", top() < above)
            above = top()
        }
        assertEquals(image()!!.height - 3200f, top(), 1f)
        pass(10_000)
        assertEquals(1, pager.currentItem)
    }

    /** The reader on the first of two books in a folder, on a share when [shared], auto-scrolling; [change] is made to the second. */
    private fun scrolling(shared: Boolean, change: (File) -> Unit = {}): ActivityController<ViewerActivity> {
        prefs.autoSpeed = 45f
        prefs.keepScreenOn = false
        val shelf = book.parentFile!!
        change(book.copyTo(File(shelf, "Book 02.cbz")))
        val path = if (shared) "/net/s1/Book 01.cbz" else book.absolutePath
        val intent = Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, path)
        val controller = Robolectric.buildActivity(ViewerActivity::class.java, intent).setup()
        awaitOpen(controller.get())
        shadowOf(controller.get()).clickMenuItem(R.id.menu_auto_scroll)
        assertTrue(flagged(controller.get()))
        pass(3 * AutoScroll.pageMs(45f) + 200)
        return controller
    }

    private fun awaitOpen(viewer: ViewerActivity) =
        idleUntil("the book open and all its open started done") { viewer.findViewById<View>(R.id.viewer_progress).visibility != View.VISIBLE && viewer.openSettled() }

    private fun page(viewer: ViewerActivity) = viewer.findViewById<ViewPager2>(R.id.viewer_pager).currentItem

    private fun ViewerActivity.tap(id: Int) = findViewById<View>(id).performClick()

    /** Taps the page where a tap shows or hides the bars. */
    private fun ViewerActivity.tapPage() = shownImage(this).performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null)

    private fun ViewerActivity.chipShown(): Boolean = findViewById<View>(R.id.auto_chip).visibility == View.VISIBLE

    /** Whether the chip's button would pause: auto-scroll goes on, or is only held. */
    private fun ViewerActivity.running(): Boolean = findViewById<ImageButton>(R.id.auto_play).contentDescription == getString(R.string.auto_pause)

    @Test
    fun showingTheBarsPausesItAndHidingThemGoesOn() {
        prefs.autoSpeed = 6f
        prefs.keepScreenOn = false
        val viewer = launch()
        viewer.scrollWithoutBars()
        assertFalse(viewer.chipShown())
        // The bars took 150 ms to go.
        val at = viewer.findViewById<View>(R.id.auto_progress)
        idleUntil("half the page's time", { pass(100) }) { at.scaleX >= 0.5f }
        viewer.tapPage()
        assertTrue(viewer.chipShown())
        assertFalse(viewer.running())
        assertFalse("the screen held on", flagged(viewer))
        val part = at.scaleX
        pass(30_000)
        assertEquals(0, page(viewer))
        assertEquals(part, at.scaleX, 0f)

        // The page keeps the time it had.
        viewer.tapPage()
        assertTrue(flagged(viewer))
        pass(5_500)
        assertEquals(1, page(viewer))
        assertFalse(viewer.chipShown())
    }

    @Test
    fun playGoesOnWithTheBarsShownAndIntoTheNextBook() {
        prefs.autoSpeed = 45f
        book.copyTo(File(book.parentFile!!, "Book 02.cbz"))
        val controller = launched()
        val viewer = controller.get()
        viewer.scrollWithoutBars()
        viewer.tapPage()
        val play = viewer.findViewById<View>(R.id.auto_play)
        assertTrue(play.requestFocus())
        viewer.tap(R.id.auto_play)
        assertTrue(viewer.running())
        // The chip stays while the next book opens, with the focus of a keyboard on it.
        pass(3 * AutoScroll.pageMs(45f) + 400)
        assertTrue(viewer.chipShown() && play.isFocused)
        controller.newIntent(shadowOf(viewer).nextStartedActivity)
        awaitOpen(viewer)
        assertEquals(listOf(true, true), barsShown(viewer))
        assertTrue(viewer.chipShown() && viewer.running() && play.isFocused)
        pass(AutoScroll.pageMs(45f) + 100)
        assertEquals(1, page(viewer))

        // Hidden and shown again, the bars pause it again.
        viewer.tapPage()
        viewer.tapPage()
        assertFalse(viewer.running())
        viewer.tap(R.id.auto_play)
        viewer.tap(R.id.auto_play)
        pass(3 * AutoScroll.pageMs(45f))
        assertEquals(1, page(viewer))
    }

    @Test
    fun stopEndsItAndTheChipGoes() {
        prefs.autoSpeed = 45f
        val viewer = launch()
        viewer.scrollWithoutBars()
        viewer.tapPage()
        viewer.tap(R.id.auto_stop)
        idleUntil("the chip gone") { !viewer.chipShown() }
        assertEquals(View.GONE, viewer.findViewById<View>(R.id.auto_progress).visibility)
        assertEquals(listOf(true, true), barsShown(viewer))
        viewer.tapPage()
        pass(3 * AutoScroll.pageMs(45f))
        assertEquals(0, page(viewer))
    }

    @Test
    fun stopWhileTheNextBookOpensEndsItToo() {
        prefs.autoSpeed = 45f
        book.copyTo(File(book.parentFile!!, "Book 02.cbz"))
        val controller = launched()
        val viewer = controller.get()
        viewer.scrollWithoutBars()
        viewer.tapPage()
        viewer.tap(R.id.auto_play)
        pass(3 * AutoScroll.pageMs(45f) + 200)
        val next = shadowOf(viewer).nextStartedActivity
        viewer.tap(R.id.auto_stop)
        idleUntil("the chip gone") { !viewer.chipShown() }
        controller.newIntent(next)
        awaitOpen(viewer)
        pass(3 * AutoScroll.pageMs(45f))
        assertEquals(0, page(viewer))
        assertFalse(viewer.chipShown())
    }

    @Test
    fun aTapBesideTheChipsButtonsReachesNeitherThePageNorAScreenReader() {
        val viewer = launch()
        viewer.scrollWithoutBars()
        viewer.tapPage()
        val chip = viewer.findViewById<View>(R.id.auto_chip)
        idleUntil("the chip laid out") { chip.height > 0 && !chip.isLayoutRequested }
        val node = chip.createAccessibilityNodeInfo()
        assertFalse(node.isClickable)
        assertFalse(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK in node.actionList)
        val at = IntArray(2).also(viewer.findViewById<View>(R.id.auto_speed)::getLocationInWindow)
        val t = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) viewer.dispatchTouchEvent(MotionEvent.obtain(t, t + 20, action, at[0] + 2f, at[1] + 2f, 0))
        pass(1_000)
        assertEquals(listOf(true, true), barsShown(viewer))
        assertTrue(viewer.chipShown())
    }

    @Test
    fun theChipStepsThroughTheSheetsSpeedsAndBothStayInStep() {
        prefs.autoSpeed = 1.5f
        val viewer = launch()
        viewer.scrollWithoutBars()
        viewer.tapPage()
        val text = viewer.findViewById<TextView>(R.id.auto_speed)
        fun shown() = text.text.toString().replace('\u00A0', ' ')
        fun enabled() = listOf(R.id.auto_slower, R.id.auto_faster).map { viewer.findViewById<View>(it).isEnabled }
        assertEquals("1.5 screens/min · 40 s a page", shown())
        viewer.tap(R.id.auto_faster)
        assertEquals(2f, prefs.autoSpeed, 0f)
        assertEquals("2 screens/min · 30 s a page", shown())
        assertEquals("Auto-scroll speed · 2 screens/min · 30 s a page", text.contentDescription.toString())
        repeat(AutoScroll.SPEEDS.size) { viewer.tap(R.id.auto_slower) }
        assertEquals(AutoScroll.SPEEDS.first(), prefs.autoSpeed, 0f)
        assertEquals(listOf(false, true), enabled())
        repeat(AutoScroll.SPEEDS.size) { viewer.tap(R.id.auto_faster) }
        assertEquals(AutoScroll.SPEEDS.last(), prefs.autoSpeed, 0f)
        assertEquals(listOf(true, false), enabled())

        val sheet = ReaderSheet(viewer)
        val slider = sheet.view<Slider>(R.id.sheet_auto_speed)
        assertEquals(slider.valueTo, slider.value, 0f)
        // Changed elsewhere, as by the sheet or in Settings.
        prefs.autoSpeed = 3f
        idleUntil("the chip to follow") { shown() == "3 screens/min · 20 s a page" }
        assertEquals(listOf(true, true), enabled())
    }

    @Test
    fun aVolumeKeyPausesItWithTheChipInViewAndEndsItWithout() {
        prefs.autoSpeed = 45f
        prefs.volumeKeys = true
        for (chip in listOf(true, false)) {
            val viewer = launch()
            viewer.scrollWithoutBars()
            if (chip) {
                viewer.tapPage()
                viewer.tap(R.id.auto_play)
            }
            viewer.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_UP))
            val at = page(viewer)
            pass(3 * AutoScroll.pageMs(45f))
            assertEquals(at, page(viewer))
            viewer.tapPage()
            idleUntil("the bars there or gone") { barsShown(viewer) == listOf(!chip, !chip) }
            assertFalse("chip: $chip", viewer.chipShown())
            pass(AutoScroll.pageMs(45f) + 100)
            assertEquals("chip: $chip", if (chip) at + 1 else at, page(viewer))
            viewer.finish()
        }
    }

    @Test
    fun aSwipePausesItWithTheChipInViewAndEndsItWithout() {
        prefs.detectDirection = false
        prefs.autoSpeed = 45f
        prefs.keepScreenOn = false
        prefs.autoNext = false
        book = Fixtures.zip(File(tmp.root, "Long.cbz"), *(0 until 12).map { Fixtures.entry("p%02d.png".format(it), byteArrayOf(0)) }.toTypedArray())
        for (strip in listOf(false, true)) for (chip in listOf(true, false)) {
            val name = "strip: $strip, chip: $chip"
            prefs.readingDir = if (strip) "ttb" else "ltr"
            prefs.pageMode = if (strip) "continuous" else "paged"
            val viewer = launch()
            viewer.scrollWithoutBars()
            // No picture decodes in a strip to tap.
            fun showBars() = viewer.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
            if (chip) {
                showBars()
                viewer.tap(R.id.auto_play)
                assertTrue(name, viewer.running())
            }
            pass(200)
            val list = viewer.findViewById<RecyclerView>(R.id.viewer_vertical)
            fun at() = if (strip) list.computeVerticalScrollOffset() else page(viewer)
            val from = at()
            val root = viewer.findViewById<View>(R.id.viewer_root)
            val t = SystemClock.uptimeMillis()
            // From right to left, or upward from above the chip.
            fun touch(action: Int, part: Float) {
                val x = root.width * if (strip) 0.5f else part
                val y = root.height * if (strip) part - 0.15f else 0.4f
                viewer.dispatchTouchEvent(MotionEvent.obtain(t, SystemClock.uptimeMillis(), action, x, y, 0))
            }
            touch(MotionEvent.ACTION_DOWN, 0.7f)
            for (i in 1..8) {
                pass(10)
                touch(MotionEvent.ACTION_MOVE, 0.7f - 0.06f * i)
            }
            touch(MotionEvent.ACTION_UP, 0.22f)
            pass(2_000)
            val landed = at()
            assertTrue("$name: from $from to $landed", landed > from)
            pass(3 * AutoScroll.pageMs(45f))
            assertEquals(name, landed, at())
            assertFalse(name, flagged(viewer))
            if (!chip) showBars()
            assertEquals(name, chip, viewer.chipShown())
            if (chip) {
                assertFalse(name, viewer.running())
                viewer.tap(R.id.auto_play)
                pass(AutoScroll.pageMs(45f) + 100)
                assertTrue(name, at() > landed)
            }
            viewer.finish()
        }
    }

    @Test
    fun aJumpPausesItWithTheChipInView() {
        prefs.autoSpeed = 45f
        val viewer = launch()
        viewer.scrollWithoutBars()
        viewer.tapPage()
        viewer.tap(R.id.auto_play)
        shadowOf(viewer).clickMenuItem(R.id.menu_jump)
        val dialog = latestDialogOf(viewer) as AlertDialog
        pass(3 * AutoScroll.pageMs(45f))
        assertEquals(0, page(viewer))
        val field = dialog.window!!.decorView.findFocus() as TextView
        field.text = "2"
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        pass(3 * AutoScroll.pageMs(45f))
        assertEquals(1, page(viewer))
        assertTrue(viewer.chipShown())
        assertFalse(viewer.running())
        viewer.tap(R.id.auto_play)
        pass(AutoScroll.pageMs(45f) + 100)
        assertEquals(2, page(viewer))
    }

    @Test
    fun thePreviewStripHoldsItInTheChipsPlace() {
        prefs.autoSpeed = 45f
        val viewer = launch()
        viewer.scrollWithoutBars()
        viewer.tapPage()
        viewer.tap(R.id.auto_play)
        viewer.openSeekPanel()
        idleUntil("the chip gone") { !viewer.chipShown() }
        pass(3 * AutoScroll.pageMs(45f))
        assertEquals(0, page(viewer))
        viewer.onBackPressedDispatcher.onBackPressed()
        assertTrue(viewer.chipShown() && viewer.running())
        pass(AutoScroll.pageMs(45f) + 100)
        assertEquals(1, page(viewer))
    }

    @Test
    fun aDragOnTheSeekBarHoldsItUntilTheFingerLifts() {
        prefs.autoSpeed = 45f
        val viewer = launch()
        viewer.scrollWithoutBars()
        viewer.tapPage()
        viewer.tap(R.id.auto_play)
        val seek = viewer.findViewById<SeekBar>(R.id.viewer_seek)
        val from = seek.paddingLeft.toFloat()
        val middle = seek.width / 2f
        val t = SystemClock.uptimeMillis()
        fun touch(action: Int, x: Float) = seek.dispatchTouchEvent(MotionEvent.obtain(t, SystemClock.uptimeMillis(), action, x, seek.height / 2f, 0))
        touch(MotionEvent.ACTION_DOWN, from)
        touch(MotionEvent.ACTION_MOVE, middle)
        pass(3 * AutoScroll.pageMs(45f))
        assertEquals(1, page(viewer))
        touch(MotionEvent.ACTION_UP, middle)
        assertTrue(viewer.running())
        pass(AutoScroll.pageMs(45f) + 100)
        assertEquals(2, page(viewer))
    }

    @Test
    fun anyWindowOverThePageHoldsItButNotTheAppBesideIt() {
        prefs.autoSpeed = 45f
        val controller = launched()
        val viewer = controller.get()
        viewer.scrollWithoutBars()
        controller.windowFocusChanged(false)
        pass(3 * AutoScroll.pageMs(45f))
        assertEquals(0, page(viewer))
        controller.windowFocusChanged(true)
        pass(AutoScroll.pageMs(45f) + 100)
        assertEquals(1, page(viewer))

        shadowOf(viewer).setInMultiWindowMode(true)
        controller.topActivityResumed(false).windowFocusChanged(false)
        pass(AutoScroll.pageMs(45f))
        assertEquals(2, page(viewer))
    }

    @Test
    fun aHiddenPageIsNoJump() {
        prefs.autoSpeed = 45f
        val viewer = launch()
        viewer.scrollWithoutBars()
        shadowOf(viewer).clickMenuItem(R.id.menu_hide_page)
        awaitOpen(viewer)
        assertEquals(2, viewer.pageAdapter!!.itemCount)
        pass(AutoScroll.pageMs(45f) + 100)
        assertEquals(1, page(viewer))
    }

    @Test
    fun aStripStandsStillWhilePausedAndGoesOnFromThere() {
        prefs.detectDirection = false
        prefs.readingDir = "ttb"
        prefs.pageMode = "continuous"
        prefs.autoSpeed = 6f
        prefs.autoNext = false
        val viewer = launch()
        val strip = viewer.findViewById<RecyclerView>(R.id.viewer_vertical)
        fun at() = strip.computeVerticalScrollOffset()
        viewer.scrollWithoutBars()
        pass(2_000)
        val from = at()
        assertTrue("at $from", from > 0)
        // No picture decodes here to tap.
        viewer.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
        pass(5_000)
        assertEquals(from, at())
        assertTrue(viewer.chipShown())
        viewer.tap(R.id.auto_play)
        pass(2_000)
        assertTrue("from $from to ${at()}", at() > from)
    }

    @Test
    fun aPauseIsNoReadingTime() {
        prefs.autoSpeed = 1f
        val controller = launched()
        val viewer = controller.get()
        viewer.scrollWithoutBars()
        pass(20_000)
        viewer.tapPage()
        pass(300_000)
        viewer.tapPage()
        pass(10_000)
        controller.pause().stop()
        assertEquals(30.0, Library(context).stats().seconds.toDouble(), 2.0)
    }

    @Test
    fun pagesTurnedByHandWhilePausedCountAsReading() {
        prefs.autoSpeed = 1f
        val controller = launched()
        val viewer = controller.get()
        viewer.scrollWithoutBars()
        viewer.tapPage()
        pass(300_000)
        viewer.tap(R.id.btn_next_page)
        pass(60_000)
        viewer.tap(R.id.btn_next_page)
        pass(20_000)
        // Paused anew, it is no reading again.
        viewer.tap(R.id.auto_play)
        viewer.tap(R.id.auto_play)
        pass(300_000)
        controller.pause().stop()
        assertEquals(80.0, Library(context).stats().seconds.toDouble(), 2.0)
    }

    @Test
    fun aMenuOpenAsALargeNextBookIsConfirmedKeepsTheBookOnScreen() {
        val shelf = book.parentFile!!
        Remotes.serve(listOf(FakeRemoteFs.share())) { FakeRemoteFs(shelf) }
        metered(true)
        prefs.meteredStart = MeteredStart.ASK
        try {
            for (menu in listOf(true, false)) {
                File(shelf, "Book 02.cbz").delete()
                val controller = scrolling(shared = true) { RandomAccessFile(it, "rw").use { f -> f.setLength(2_000_000_000L) } }
                val viewer = controller.get()
                val ask = latestDialogOf(viewer) as AlertDialog
                controller.windowFocusChanged(false)
                if (menu) viewer.showPageActions(2)
                ask.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
                pass(100)
                assertEquals("menu: $menu", menu, shadowOf(viewer).nextStartedActivity == null)
                controller.pause().stop().destroy()
            }
        } finally {
            metered(false)
            Remotes.serve(emptyList()) { throw AssertionError("no shares") }
        }
    }

    /** Waits until the chip is laid out for the window it shows in, its speed above or beside its buttons. */
    private fun awaitChipLaidOut(viewer: ViewerActivity) {
        val chip = viewer.findViewById<View>(R.id.auto_chip)
        val root = viewer.findViewById<View>(R.id.viewer_root)
        idleUntil("the chip laid out") { chip.height > 0 && !root.isLayoutRequested }
        // What its place asked to change.
        shadowOf(Looper.getMainLooper()).idle()
        idleUntil("the chip laid out anew") { !root.isLayoutRequested }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun theEndCardNeverCoversTheChip() {
        val wrong = ArrayList<String>()
        for ((screen, scale, both) in listOf(
            Triple("w740dp-h360dp-land-xhdpi", 1f, false), Triple("w740dp-h360dp-land-xhdpi", 2f, false), Triple("w360dp-h360dp-xhdpi", 1f, false),
            Triple("w360dp-h740dp-xhdpi", 1f, true), Triple("w360dp-h740dp-xhdpi", 2f, true)
        )) {
            RuntimeEnvironment.setQualifiers(screen)
            RuntimeEnvironment.setFontScale(scale)
            val viewer = launch()
            viewer.scrollWithoutBars()
            viewer.tapPage()
            repeat(2) { viewer.tap(R.id.btn_next_page) }
            val chip = viewer.findViewById<View>(R.id.auto_chip)
            val card = viewer.findViewById<View>(R.id.viewer_end)
            idleUntil("the end card") { card.visibility == View.VISIBLE && card.height > 0 }
            awaitChipLaidOut(viewer)
            val at = "$screen at $scale"
            if (viewer.chipShown() != both) wrong += "$at: chip ${viewer.chipShown()}"
            if (viewer.chipShown() && card.bottom + card.translationY > chip.top + chip.translationY) wrong += "$at: card over the chip"
            // Shown again with the UI, it is still out of the way.
            repeat(2) { shown ->
                viewer.tapPage()
                idleUntil("the bars there or gone") { barsShown(viewer) == List(2) { shown == 1 } }
            }
            awaitChipLaidOut(viewer)
            if (viewer.chipShown() != both) wrong += "$at: chip ${viewer.chipShown()} with the bars back"
            viewer.tap(R.id.end_close)
            idleUntil("$at: the chip back") { viewer.chipShown() }
            viewer.finish()
        }
        assertEquals(emptyList<String>(), wrong)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun theChipStandsClearOfTheBarsOnEveryScreen() {
        prefs.autoSpeed = 0.75f
        val wrong = ArrayList<String>()
        val low = listOf("", "de-", "es-", "fr-", "ja-", "ko-", "pl-", "uk-", "zh-rCN-").map { "${it}w360dp-h230dp-xhdpi" to 2f }
        for ((screen, scale) in low + listOf(
            "w360dp-h740dp-xhdpi" to 1f, "w360dp-h740dp-xhdpi" to 2f, "w910dp-h1435dp-xhdpi" to 1f, "w910dp-h1435dp-xhdpi" to 2f, "w360dp-h360dp-xhdpi" to 1f,
            "w360dp-h230dp-xhdpi" to 1f, "w360dp-h230dp-xhdpi" to 1.3f, "w360dp-h280dp-xhdpi" to 2f, "w740dp-h230dp-land-xhdpi" to 2f
        )) {
            RuntimeEnvironment.setQualifiers(screen)
            RuntimeEnvironment.setFontScale(scale)
            val viewer = launch()
            viewer.scrollWithoutBars()
            viewer.tapPage()
            val chip = viewer.findViewById<LinearLayout>(R.id.auto_chip)
            val root = viewer.findViewById<View>(R.id.viewer_root)
            awaitChipLaidOut(viewer)
            fun top(id: Int) = viewer.findViewById<View>(id).let { it.top + it.translationY }
            fun bottom(id: Int) = viewer.findViewById<View>(id).let { it.bottom + it.translationY }
            val at = "$screen at $scale"
            if (bottom(R.id.auto_chip) >= top(R.id.viewer_bottom)) wrong += "$at: over the bottom bar"
            if (top(R.id.auto_chip) < bottom(R.id.viewer_toolbar)) wrong += "$at: over the toolbar"
            if (chip.left < 0 || chip.right > root.width) wrong += "$at: off the screen"
            val text = viewer.findViewById<TextView>(R.id.auto_speed)
            if (text.layout.height > text.height || text.right > chip.width) wrong += "$at: speed cut"
            val lines = (0 until text.lineCount).map { text.text.substring(text.layout.getLineStart(it), text.layout.getLineEnd(it)).trim(' ') }
            val parts = text.text.split(' ')
            if (lines != parts && lines != listOf(text.text.toString())) wrong += "$at: speed broken as $lines"
            if (!text.contentDescription.endsWith(AutoScrollText.of(viewer.resources, 0.75f))) wrong += "$at: read out as ${text.contentDescription}"
            val least = (48 * viewer.resources.displayMetrics.density).toInt()
            for (id in listOf(R.id.auto_slower, R.id.auto_play, R.id.auto_faster, R.id.auto_stop)) viewer.findViewById<View>(id).let {
                if (it.width < least || it.height < least) wrong += "$at: a button of ${it.width} x ${it.height}"
            }
            viewer.finish()
        }
        assertEquals(emptyList<String>(), wrong)
    }

    @Test
    fun aMenuOfTheBooksPagesHoldsItSoNoneActsOnTheNextBook() {
        prefs.autoSpeed = 45f
        prefs.twoPage = TwoPage.ON
        val shelf = book.parentFile!!
        book.copyTo(File(shelf, "Book 02.cbz"))
        val menus = listOf<Pair<String, (ViewerActivity) -> Unit>>(
            "page menu" to { it.showPageActions(1) },
            "bookmarks" to { v -> shadowOf(v).clickMenuItem(R.id.menu_bookmark); shadowOf(v).clickMenuItem(R.id.menu_bookmark_list) },
            "which page to hide" to { shadowOf(it).clickMenuItem(R.id.menu_hide_page) },
            "go to page" to { shadowOf(it).clickMenuItem(R.id.menu_jump) },
            "chapters" to { shadowOf(it).clickMenuItem(R.id.menu_chapters) },
            "book info" to { it.bookInfo() },
            "reset adjustments" to { ReaderSheet(it).tap(R.id.adjust_reset) },
            // Page 1, hidden below.
            "hidden pages" to { shadowOf(it).clickMenuItem(R.id.menu_unhide_pages) }
        )
        Library(context).setAdjustments(BookRef(bookId(book), book.path), Adjustments(contrast = 10))
        val wentOn = ArrayList<String>()
        val stayed = ArrayList<String>()
        for ((name, open) in menus) {
            if (name == "hidden pages") Library(context).setHiddenPages(BookRef(bookId(book), book.path), setOf(0), 3)
            val viewer = launch()
            if (name != "hidden pages") viewer.findViewById<View>(R.id.btn_next_page).performClick()
            shadowOf(viewer).clickMenuItem(R.id.menu_auto_scroll)
            pass(100)
            val before = ShadowDialog.getLatestDialog()
            open(viewer)
            assertNotSame(name, before, ShadowDialog.getLatestDialog())
            pass(4 * AutoScroll.pageMs(45f))
            if (shadowOf(viewer).nextStartedActivity != null) wentOn += name
            // Closed without a choice, it goes on, at the end into the next book.
            ShadowDialog.getShownDialogs().filter { it.isShowing }.forEach { it.dismiss() }
            pass(4 * AutoScroll.pageMs(45f))
            if (shadowOf(viewer).nextStartedActivity == null) stayed += name
            viewer.finish()
        }
        assertEquals(emptyList<String>(), wentOn)
        assertEquals(emptyList<String>(), stayed)
    }

    @Test
    fun atTheEndItGoesOnInTheNextBook() {
        val controller = scrolling(shared = false)
        val viewer = controller.get()
        controller.newIntent(shadowOf(viewer).nextStartedActivity)
        awaitOpen(viewer)
        assertTrue(flagged(viewer))
        pass(AutoScroll.pageMs(45f) + 100)
        assertEquals(1, page(viewer))
    }

    @Test
    fun aNextBookBlockedOnAMeteredConnectionStopsItForGood() {
        val shelf = book.parentFile!!
        Remotes.serve(listOf(FakeRemoteFs.share())) { FakeRemoteFs(shelf) }
        metered(true)
        prefs.meteredStart = MeteredStart.BLOCK
        try {
            val controller = scrolling(shared = true)
            val viewer = controller.get()
            assertNull(shadowOf(viewer).nextStartedActivity)
            assertFalse("the screen held on", flagged(viewer))
            // The next book opened by hand stays at its first page.
            prefs.meteredStart = MeteredStart.ALLOW
            viewer.findViewById<View>(R.id.btn_next_chapter).performClick()
            controller.newIntent(shadowOf(viewer).nextStartedActivity)
            awaitOpen(viewer)
            pass(3 * AutoScroll.pageMs(45f))
            assertEquals(0, page(viewer))
            assertFalse(flagged(viewer))
            controller.pause().stop().destroy()
        } finally {
            metered(false)
            Remotes.serve(emptyList()) { throw AssertionError("no shares") }
        }
    }

    @Test
    fun leavingWhileTheNextBookOpensStopsItForGood() {
        val shelf = book.parentFile!!
        Remotes.serve(listOf(FakeRemoteFs.share())) { FakeRemoteFs(shelf) }
        val hold = CountDownLatch(1)
        try {
            val controller = scrolling(shared = true)
            val viewer = controller.get()
            // The share holds the next book at opening.
            Remotes.serve(listOf(FakeRemoteFs.share())) { FakeRemoteFs(shelf).apply { slow = hold } }
            controller.newIntent(shadowOf(viewer).nextStartedActivity).pause().stop()
            assertEquals("still opening", View.VISIBLE, viewer.findViewById<View>(R.id.viewer_progress).visibility)
            hold.countDown()
            awaitOpen(viewer)
            pass(3 * AutoScroll.pageMs(45f))
            assertEquals(0, page(viewer))
            controller.start().resume()
            pass(3 * AutoScroll.pageMs(45f))
            assertEquals(0, page(viewer))
            assertFalse(flagged(viewer))
            controller.pause().stop().destroy()
        } finally {
            hold.countDown()
            Remotes.serve(emptyList()) { throw AssertionError("no shares") }
        }
    }

    private fun metered(on: Boolean) {
        Metered.probe = { Metered.Link(connected = true, notMetered = !on, activeMetered = on, cellular = on) }
        Metered.forget()
    }

    /** The page image on screen. */
    private fun shownImage(viewer: ViewerActivity): View {
        val pager = viewer.findViewById<ViewPager2>(R.id.viewer_pager)
        return ((pager.getChildAt(0) as RecyclerView).findViewHolderForAdapterPosition(pager.currentItem) as PageAdapter.PageHolder).images[0]
    }

    private fun barsShown(viewer: ViewerActivity) = listOf(R.id.viewer_toolbar, R.id.viewer_bottom).map { viewer.findViewById<View>(it).visibility == View.VISIBLE }

    /** Starts auto-scroll, which hides the bars. */
    private fun ViewerActivity.scrollWithoutBars() {
        shadowOf(this).clickMenuItem(R.id.menu_auto_scroll)
        idleUntil("the bars gone") { barsShown(this) == listOf(false, false) }
    }

    @Test
    fun aKeyBringsTheBarsBackAndPausesIt() {
        prefs.autoSpeed = 6f
        val viewer = launch()
        viewer.scrollWithoutBars()
        assertTrue(viewer.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN)))
        assertEquals(listOf(true, true), barsShown(viewer))
        val at = page(viewer)
        pass(3 * AutoScroll.pageMs(6f))
        assertEquals("still scrolling", at, page(viewer))
        assertTrue(viewer.chipShown())
    }

    @Test
    fun aScreenReaderFindsThePageAndItsClickBringsTheBarsBack() {
        prefs.autoSpeed = 6f
        val viewer = launch()
        viewer.scrollWithoutBars()
        val image = shownImage(viewer)
        val node = image.createAccessibilityNodeInfo()
        assertTrue(image.isImportantForAccessibility)
        // Pages here do not decode, which is said after the name.
        assertEquals("Page ${page(viewer) + 1}", node.contentDescription.toString().substringBefore(", " + viewer.getString(R.string.error_load)))
        assertTrue(node.isClickable)
        assertTrue(image.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
        assertEquals(listOf(true, true), barsShown(viewer))
    }
}
