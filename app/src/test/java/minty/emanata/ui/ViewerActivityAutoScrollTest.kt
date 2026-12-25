package minty.emanata.ui

import android.app.Application
import android.content.Context
import android.content.Intent
import android.graphics.Matrix
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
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
    private fun launch(): ViewerActivity {
        val intent = Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, book.absolutePath)
        val viewer = Robolectric.buildActivity(ViewerActivity::class.java, intent).setup().get()
        val progress = viewer.findViewById<View>(R.id.viewer_progress)
        idleUntil("the book open and all its open started done") { progress.visibility != View.VISIBLE && viewer.openSettled() }
        assertTrue("book still opening", progress.visibility != View.VISIBLE && viewer.openSettled())
        return viewer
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
    fun askingForThePagesGridEndsTheRun() {
        prefs.autoSpeed = 45f
        val viewer = launch()
        shadowOf(viewer).clickMenuItem(R.id.menu_auto_scroll)
        // The grid counts the pages of the book it was asked in: the reader stays there until it shows.
        viewer.findViewById<View>(R.id.btn_pages).performClick()
        pass(AutoScroll.pageMs(45f) + 100)
        assertEquals(0, viewer.findViewById<ViewPager2>(R.id.viewer_pager).currentItem)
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

    /** The reader on the first of two books in a folder, on a share when [shared], auto-scrolling. */
    private fun scrolling(shared: Boolean): ActivityController<ViewerActivity> {
        prefs.autoSpeed = 45f
        prefs.keepScreenOn = false
        val shelf = book.parentFile!!
        book.copyTo(File(shelf, "Book 02.cbz"))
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

    @Test
    fun aMenuOfTheBooksPagesStopsItSoNoneActsOnTheNextBook() {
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
            viewer.finish()
        }
        assertEquals(emptyList<String>(), wentOn)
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
    fun aKeyBringsTheBarsBackAndStopsIt() {
        prefs.autoSpeed = 6f
        val viewer = launch()
        viewer.scrollWithoutBars()
        assertTrue(viewer.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN)))
        assertEquals(listOf(true, true), barsShown(viewer))
        val at = page(viewer)
        pass(3 * AutoScroll.pageMs(6f))
        assertEquals("still scrolling", at, page(viewer))
    }

    @Test
    fun aScreenReaderFindsThePageAndItsClickBringsTheBarsBack() {
        prefs.autoSpeed = 6f
        val viewer = launch()
        viewer.scrollWithoutBars()
        val image = shownImage(viewer)
        val node = image.createAccessibilityNodeInfo()
        assertTrue(image.isImportantForAccessibility)
        assertEquals("Page ${page(viewer) + 1}", node.contentDescription)
        assertTrue(node.isClickable)
        assertTrue(image.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
        assertEquals(listOf(true, true), barsShown(viewer))
    }
}
