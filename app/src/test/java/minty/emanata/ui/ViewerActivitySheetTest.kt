package minty.emanata.ui

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Rect
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
import android.widget.CompoundButton
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.descendants
import androidx.core.widget.NestedScrollView
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import androidx.viewpager2.widget.ViewPager2
import minty.emanata.R
import minty.emanata.data.AskedWrites
import minty.emanata.data.BookRef
import minty.emanata.data.FolderLayout
import minty.emanata.data.Library
import minty.emanata.data.Prefs
import minty.emanata.data.ResumeMode
import minty.emanata.data.ScreenBrightness
import minty.emanata.data.TwoPage
import minty.emanata.data.WidePages
import minty.emanata.reader.Adjustments
import minty.emanata.reader.Filters
import minty.emanata.reader.Fixtures
import minty.emanata.testing.bookId
import minty.emanata.testing.close
import minty.emanata.testing.idleUntil
import minty.emanata.testing.withIoBusy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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

/** The reader settings sheet: one choice always selected, and each control reaching the reader. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ViewerActivitySheetTest {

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
        book = Fixtures.zip(File(tmp.newFolder("shelf"), "Book 01.cbz"), *(0 until 4).map { Fixtures.entry("p%02d.png".format(it), byteArrayOf(0)) }.toTypedArray())
    }

    private fun launch(): ViewerActivity {
        val intent = Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, book.absolutePath)
        val viewer = Robolectric.buildActivity(ViewerActivity::class.java, intent).setup().get()
        val progress = viewer.findViewById<View>(R.id.viewer_progress)
        idleUntil("the book open") { progress.visibility != View.VISIBLE }
        return viewer
    }

    private val groups = listOf(R.id.sheet_scope, R.id.sheet_page_mode, R.id.sheet_dir, R.id.sheet_fit, R.id.sheet_two_page, R.id.sheet_orientation, R.id.sheet_wide_pages, R.id.sheet_ai_scope)

    @Test
    fun everySingleChoiceShowsOneSelection() {
        val sheet = ReaderSheet(launch())
        for (id in groups) assertNotEquals(View.NO_ID, sheet.view<MaterialButtonToggleGroup>(id).checkedButtonId)
        assertEquals(R.id.chip_filter_none, sheet.view<ChipGroup>(R.id.sheet_filter).checkedChipId)
    }

    @Test
    fun aiProcessingShowsWhoseModelsRun() {
        val sheet = ReaderSheet(launch())
        val scope = sheet.view<MaterialButtonToggleGroup>(R.id.sheet_ai_scope)
        assertEquals(R.id.btn_ai_default, scope.checkedButtonId)
        for (id in listOf(R.id.btn_ai_folder, R.id.btn_ai_book, R.id.btn_ai_folder, R.id.btn_ai_default)) {
            sheet.tap(id)
            assertEquals(listOf(id), scope.checkedButtonIds)
        }
    }

    @Test
    fun aFreshSheetMergesSpreadsAndRotatesWidePages() {
        val sheet = ReaderSheet(launch())
        assertEquals(R.id.btn_spreads_merge, sheet.view<MaterialButtonToggleGroup>(R.id.sheet_spreads).checkedButtonId)
        assertEquals(R.id.btn_wide_image, sheet.view<MaterialButtonToggleGroup>(R.id.sheet_wide_pages).checkedButtonId)
    }

    @Test
    fun theSheetPicksWhatWidePagesDo() {
        val sheet = ReaderSheet(launch())
        sheet.tap(R.id.btn_wide_orientation)
        assertEquals(WidePages.ORIENTATION, prefs.widePages)
        sheet.tap(R.id.btn_wide_nothing)
        assertEquals(WidePages.NOTHING, prefs.widePages)
        assertEquals(R.id.btn_wide_nothing, sheet.view<MaterialButtonToggleGroup>(R.id.sheet_wide_pages).checkedButtonId)
    }

    @Test
    fun tappingTheSelectedFilterAgainKeepsIt() {
        val sheet = ReaderSheet(launch())
        sheet.tap(R.id.chip_filter_invert)
        assertEquals(Filters.INVERT, prefs.filter)
        sheet.tap(R.id.chip_filter_invert)
        assertTrue(sheet.view<Chip>(R.id.chip_filter_invert).isChecked)
        assertEquals(Filters.INVERT, prefs.filter)
        sheet.tap(R.id.chip_filter_none)
        assertEquals(Filters.NONE, prefs.filter)
        assertFalse(sheet.view<Chip>(R.id.chip_filter_invert).isChecked)
    }

    @Test
    fun tappingTheSelectedSegmentAgainKeepsIt() {
        val sheet = ReaderSheet(launch())
        sheet.tap(R.id.btn_fit_height).tap(R.id.btn_fit_height)
        assertEquals("height", prefs.fit)
        assertEquals(R.id.btn_fit_height, sheet.view<MaterialButtonToggleGroup>(R.id.sheet_fit).checkedButtonId)
    }

    @Test
    fun theOpenSheetFollowsTheReaderIntoTheNextBook() {
        prefs.twoPage = TwoPage.ON
        val next = Fixtures.zip(File(book.parentFile!!, "Book 02.cbz"), *(0 until 5).map { Fixtures.entry("p%02d.png".format(it), byteArrayOf(1)) }.toTypedArray())
        val library = Library(context)
        val ref = BookRef(bookId(next), next.path)
        library.setAdjustments(ref, Adjustments(0, 30, 0))
        library.setFirstPageAlone(ref, false)
        for (strip in listOf(false, true)) {
            if (strip) {
                prefs.readingDir = "ttb"
                prefs.pageMode = "continuous"
            }
            val controller = Robolectric.buildActivity(ViewerActivity::class.java, Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, book.absolutePath)).setup()
            val viewer = controller.get()
            fun awaitOpen() = idleUntil("the book open") { viewer.findViewById<View>(R.id.viewer_progress).visibility != View.VISIBLE && viewer.openSettled() }
            awaitOpen()
            val sheet = ReaderSheet(viewer)
            val contrast = sheet.view<Slider>(R.id.adjust_contrast)
            val alone = sheet.view<CompoundButton>(R.id.sheet_first_alone)
            assertEquals(0f, contrast.value, 0f)
            assertTrue(alone.isChecked)
            // As auto-scroll does at the end of a book, the sheet open.
            if (strip) {
                idleUntil("the next book laid in") { viewer.pageAdapter!!.itemCount == 9 }
                repeat(4) { viewer.findViewById<View>(R.id.btn_next_page).performClick() }
            } else {
                viewer.findViewById<View>(R.id.btn_next_chapter).performClick()
                controller.newIntent(shadowOf(viewer).nextStartedActivity)
            }
            awaitOpen()
            assertEquals("strip: $strip", 30, viewer.pageAdapter!!.adjustments.contrast)
            assertEquals("strip: $strip", 30f, contrast.value, 0f)
            // Read with the next book's page sizes, in the background.
            idleUntil("strip: $strip, the next book's First page alone") { !alone.isChecked }
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun anAdjustmentChangedWhileTheBookOpensIsKeptBesideThoseStored() {
        val library = Library(context)
        val id = bookId(book)
        for (own in listOf(null, Adjustments(contrast = 30, saturation = 10))) {
            library.setAdjustments(BookRef(id, book.path), own)
            val intent = Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, book.absolutePath)
            val controller = Robolectric.buildActivity(ViewerActivity::class.java, intent)
            val viewer = controller.get()
            // The sheet left open the first time, closed before the book opened the second.
            val contrast = withIoBusy {
                controller.setup()
                val sheet = ReaderSheet(viewer)
                val slider = sheet.view<Slider>(R.id.adjust_contrast)
                assertEquals("still opening", 0f, slider.value, 0f)
                slider.onKeyDown(KeyEvent.KEYCODE_PLUS, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_PLUS))
                shadowOf(Looper.getMainLooper()).idle()
                assertTrue("$own", slider.value > 0f)
                if (own != null) sheet.dialog.dismiss()
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals("still opening", View.VISIBLE, viewer.findViewById<View>(R.id.viewer_progress).visibility)
                slider.value.toInt()
            }
            idleUntil("the book open") { viewer.findViewById<View>(R.id.viewer_progress).visibility != View.VISIBLE && viewer.openSettled() }
            val kept = Adjustments(contrast = contrast, saturation = own?.saturation ?: 0)
            assertEquals(kept, library.adjustmentsFor(id))
            assertEquals(kept, viewer.pageAdapter!!.adjustments)
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun anAdjustmentChangedWhileTheBookOpensIsKeptThoughTheReaderCloses() {
        val library = Library(context)
        val id = bookId(book)
        for (own in listOf(null, Adjustments(contrast = 30, saturation = 10))) for (turned in listOf(false, true)) {
            library.setAdjustments(BookRef(id, book.path), own)
            val controller = Robolectric.buildActivity(ViewerActivity::class.java, Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, book.absolutePath))
            val contrast = withIoBusy {
                controller.setup()
                val slider = ReaderSheet(controller.get()).view<Slider>(R.id.adjust_contrast)
                slider.onKeyDown(KeyEvent.KEYCODE_PLUS, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_PLUS))
                shadowOf(Looper.getMainLooper()).idle()
                // For good, or to be made anew.
                if (!turned) controller.get().finish()
                controller.close()
                slider.value.toInt()
            }
            idleUntil("all asked for made") { !AskedWrites.busy }
            assertEquals("$own", Adjustments(contrast = contrast, saturation = own?.saturation ?: 0), library.adjustmentsFor(id))
        }
    }

    /** Reset while the book's own adjustments aren't known yet, and so can't be asked about. */
    @Test
    fun aResetWhileTheBookOpensLeavesItsStoredAdjustments() {
        val library = Library(context)
        val own = Adjustments(contrast = 30)
        library.setAdjustments(BookRef(bookId(book), book.path), own)
        val controller = Robolectric.buildActivity(ViewerActivity::class.java, Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, book.absolutePath))
        val viewer = controller.get()
        withIoBusy {
            controller.setup()
            ReaderSheet(viewer).tap(R.id.adjust_reset)
        }
        idleUntil("the book open") { viewer.findViewById<View>(R.id.viewer_progress).visibility != View.VISIBLE && viewer.openSettled() }
        assertEquals(own, library.adjustmentsFor(bookId(book)))
        assertEquals(own, viewer.pageAdapter!!.adjustments)
    }

    @Test
    fun aNewFitKeepsThePagesAdapter() {
        val viewer = launch()
        val pager = viewer.findViewById<androidx.viewpager2.widget.ViewPager2>(R.id.viewer_pager)
        val adapter = pager.adapter
        ReaderSheet(viewer).tap(R.id.btn_fit_height).tap(R.id.btn_fit_width).tap(R.id.btn_fit_stretch)
        assertEquals("stretch", prefs.fit)
        assertTrue(pager.adapter === adapter)
    }

    @Test
    fun continuousIsOfferedTopToBottomOnly() {
        val viewer = launch()
        val sheet = ReaderSheet(viewer)
        assertTrue(sheet.view<View>(R.id.btn_two_on).isEnabled)
        assertFalse(sheet.view<View>(R.id.btn_mode_continuous).isEnabled)
        sheet.tap(R.id.btn_dir_ttb)
        assertEquals(FolderLayout.Direction("ttb"), Library(context).folderLayout(book.parent!!))
        // Paged top to bottom: an upright pager, no two-page or split spreads.
        val pager = viewer.findViewById<ViewPager2>(R.id.viewer_pager)
        assertEquals(View.VISIBLE, pager.visibility)
        assertEquals(ViewPager2.ORIENTATION_VERTICAL, pager.orientation)
        assertFalse(sheet.view<View>(R.id.btn_two_on).isEnabled)
        assertFalse(sheet.view<View>(R.id.btn_spreads_split).isEnabled)
        assertTrue(sheet.view<View>(R.id.btn_mode_continuous).isEnabled)
        sheet.tap(R.id.btn_mode_continuous)
        assertEquals("continuous", prefs.pageMode)
        assertEquals(View.VISIBLE, viewer.findViewById<View>(R.id.viewer_vertical).visibility)
        assertFalse(sheet.view<View>(R.id.btn_fit_screen).isEnabled)
        // A column crops and spaces its pages as it is told.
        assertTrue(sheet.view<View>(R.id.sheet_auto_crop).isEnabled)
        assertTrue(sheet.view<View>(R.id.sheet_spacing).isEnabled)
        // Fit screen reads as fit width in a column.
        assertEquals(R.id.btn_fit_width, sheet.view<MaterialButtonToggleGroup>(R.id.sheet_fit).checkedButtonId)
        // Left to right pages again, keeping continuous for books read top to bottom.
        sheet.tap(R.id.btn_dir_ltr)
        assertEquals(View.VISIBLE, pager.visibility)
        assertEquals(ViewPager2.ORIENTATION_HORIZONTAL, pager.orientation)
        assertEquals("continuous", prefs.pageMode)
        assertEquals(R.id.btn_mode_paged, sheet.view<MaterialButtonToggleGroup>(R.id.sheet_page_mode).checkedButtonId)
    }

    @Test
    fun twoPageAndOrientationReachTheReader() {
        val viewer = launch()
        val sheet = ReaderSheet(viewer)
        sheet.tap(R.id.btn_two_landscape)
        assertEquals(TwoPage.LANDSCAPE, prefs.twoPage)
        sheet.tap(R.id.btn_orient_landscape)
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE, viewer.requestedOrientation)
        sheet.tap(R.id.sheet_keep_on)
        assertTrue(prefs.keepScreenOn)
    }

    @Test
    fun screenBrightnessActsOnTheReadersWindowWithAutoBesideIt() {
        val viewer = launch()
        fun asked() = viewer.window.attributes.screenBrightness
        val sheet = ReaderSheet(viewer)
        val auto = sheet.view<MaterialSwitch>(R.id.screen_brightness_auto)
        val slider = sheet.view<Slider>(R.id.screen_brightness)
        val label = sheet.view<TextView>(R.id.screen_brightness_value)
        assertTrue(auto.isChecked)
        assertEquals(50f, slider.value, 0f)
        assertEquals("Screen brightness", label.text.toString())
        assertEquals(BRIGHTNESS_OVERRIDE_NONE, asked(), 0f)
        // A key press moves the slider a step and turns Auto off; the image's own brightness stays.
        slider.onKeyDown(KeyEvent.KEYCODE_MINUS, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MINUS))
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(auto.isChecked)
        assertEquals("Screen brightness · 49%", label.text.toString())
        assertEquals(ScreenBrightness.levelOf(49), asked(), 0f)
        assertEquals(ScreenBrightness(auto = false, percent = 49), prefs.screenBrightness)
        assertEquals(0f, sheet.view<Slider>(R.id.adjust_brightness).value, 0f)
        assertEquals("Brightness · 0", sheet.view<TextView>(R.id.adjust_brightness_value).text.toString())
        // The sheet asks for no brightness of its own: the reader's behind it stays.
        assertEquals(BRIGHTNESS_OVERRIDE_NONE, sheet.dialog.window!!.attributes.screenBrightness, 0f)
        sheet.tap(R.id.screen_brightness_auto)
        assertEquals(BRIGHTNESS_OVERRIDE_NONE, asked(), 0f)
        assertEquals(ScreenBrightness(auto = true, percent = 49), prefs.screenBrightness)
        assertEquals("Screen brightness", label.text.toString())
    }

    @Test
    fun theOpenSheetFollowsAScreenBrightnessChangedElsewhere() {
        val sheet = ReaderSheet(launch())
        prefs.screenBrightness = ScreenBrightness(auto = false, percent = 33)
        val label = sheet.view<TextView>(R.id.screen_brightness_value)
        idleUntil("the sheet told") { label.text.toString() == "Screen brightness · 33%" }
        assertFalse(sheet.view<MaterialSwitch>(R.id.screen_brightness_auto).isChecked)
        assertEquals(33f, sheet.view<Slider>(R.id.screen_brightness).value, 0f)
    }

    /** On a screen so tall that the sheet, once at full height, has a slider to drag. */
    @Test
    @Config(qualifiers = "w800dp-h4000dp")
    fun draggingScreenBrightnessShowsAtOnceAndIsStoredOnRelease() {
        val viewer = launch()
        val sheet = ReaderSheet(viewer)
        sheet.dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        val slider = sheet.view<SidewaysSlider>(R.id.screen_brightness)
        idleUntil("the slider laid out") { slider.trackWidth > 0 && !slider.isLayoutRequested }
        val t = SystemClock.uptimeMillis()
        fun send(action: Int, step: Int, percent: Float) {
            val x = slider.trackSidePadding + (percent - slider.valueFrom) / (slider.valueTo - slider.valueFrom) * slider.trackWidth
            MotionEvent.obtain(t, t + 16 * step, action, x, slider.height / 2f, 0).let {
                slider.dispatchTouchEvent(it)
                it.recycle()
            }
        }
        send(MotionEvent.ACTION_DOWN, 0, 50f)
        send(MotionEvent.ACTION_MOVE, 1, 35f)
        send(MotionEvent.ACTION_MOVE, 2, 20f)
        assertEquals(ScreenBrightness.levelOf(20), viewer.window.attributes.screenBrightness, 0f)
        assertEquals(ScreenBrightness(), prefs.screenBrightness)
        send(MotionEvent.ACTION_UP, 3, 20f)
        assertEquals(ScreenBrightness(auto = false, percent = 20), prefs.screenBrightness)
        // Auto again, a tap where the slider already stands turns it off as well.
        sheet.tap(R.id.screen_brightness_auto)
        assertTrue(prefs.screenBrightness.auto)
        send(MotionEvent.ACTION_DOWN, 4, 20f)
        send(MotionEvent.ACTION_UP, 5, 20f)
        assertEquals(ScreenBrightness(auto = false, percent = 20), prefs.screenBrightness)
    }

    /** On a screen so tall that the sheet, once at full height, has nothing to scroll. */
    @Test
    @Config(qualifiers = "w800dp-h4000dp")
    fun aVerticalSwipeOverASliderMovesTheSheetNotTheSlider() {
        val sheet = ReaderSheet(launch())
        val behavior = sheet.dialog.behavior
        val decor = sheet.dialog.window!!.decorView as ViewGroup
        val page = sheet.view<View>(R.id.sheet_spacing).parent.parent as NestedScrollView
        val panel = page.parent as View
        fun rest(state: Int) {
            behavior.state = state
            idleUntil("the sheet at rest") { behavior.state == state && !decor.isLayoutRequested && panel.height > 0 }
        }
        /** Swipes [dy] px from [slider], at the end its value is farthest from. */
        fun swipe(slider: Slider, dy: Float) {
            val at = Rect(0, 0, slider.width, slider.height).also { decor.offsetDescendantRectToMyCoords(slider, it) }
            assertTrue("$at", at.top >= 0 && at.bottom <= decor.height)
            val x = at.left + at.width() * if (slider.value - slider.valueFrom < (slider.valueTo - slider.valueFrom) / 2) 0.9f else 0.1f
            val t = SystemClock.uptimeMillis()
            fun send(action: Int, step: Int) = MotionEvent.obtain(t, t + 16 * step, action, x, at.exactCenterY() + dy * minOf(step, 10) / 10, 0).let {
                decor.dispatchTouchEvent(it)
                it.recycle()
            }
            send(MotionEvent.ACTION_DOWN, 0)
            for (i in 1..10) send(MotionEvent.ACTION_MOVE, i)
            send(MotionEvent.ACTION_UP, 11)
        }
        rest(BottomSheetBehavior.STATE_EXPANDED)
        val sliders = page.descendants.filterIsInstance<Slider>().toList()
        assertEquals(6, sliders.size)
        val values = sliders.map { it.value }
        val stored = PreferenceManager.getDefaultSharedPreferences(context).all.toMap()
        for (slider in sliders) {
            rest(BottomSheetBehavior.STATE_EXPANDED)
            assertFalse(page.canScrollVertically(1) || page.canScrollVertically(-1))
            val top = panel.top
            swipe(slider, -200f)
            assertEquals(values, sliders.map { it.value })
            assertEquals(top, panel.top)
            rest(BottomSheetBehavior.STATE_EXPANDED)
            swipe(slider, 200f)
            assertEquals(values, sliders.map { it.value })
            assertTrue("$top ${panel.top}", panel.top > top)
        }
        // From half the screen, a swipe up opens the sheet.
        rest(BottomSheetBehavior.STATE_COLLAPSED)
        val top = panel.top
        swipe(sheet.view(R.id.sheet_spacing), -200f)
        assertTrue("$top ${panel.top}", panel.top < top)
        assertEquals(values, sliders.map { it.value })
        assertEquals(stored, PreferenceManager.getDefaultSharedPreferences(context).all.toMap())
    }

    @Test
    fun thePageShowsUndimmedBehindTheSheet() {
        val sheet = ReaderSheet(launch())
        assertEquals(0f, sheet.dialog.window!!.attributes.dimAmount, 0f)
    }

    @Test
    fun theSheetKeepsHalfTheScreenWhenTheTabletTurns() {
        val viewer = launch()
        val sheet = ReaderSheet(viewer)
        val portrait = sheet.dialog.behavior.peekHeight
        RuntimeEnvironment.setQualifiers("land")
        viewer.onConfigurationChanged(viewer.resources.configuration)
        val half = viewer.resources.displayMetrics.heightPixels / 2
        assertNotEquals(portrait, half)
        assertEquals(half, sheet.dialog.behavior.peekHeight)
    }

    @Test
    fun everySliderSaysWhatItSets() {
        val viewer = launch()
        val seek = viewer.findViewById<View>(R.id.viewer_seek)
        assertEquals("Pages", seek.contentDescription)
        assertEquals("1 / 4", ViewCompat.getStateDescription(seek).toString())
        viewer.findViewById<View>(R.id.btn_next_page).performClick()
        assertEquals("2 / 4", ViewCompat.getStateDescription(seek).toString())

        val sheet = ReaderSheet(viewer)
        val names = listOf(R.id.sheet_spacing, R.id.sheet_auto_speed, R.id.screen_brightness, R.id.adjust_brightness, R.id.adjust_contrast, R.id.adjust_saturation)
            .map { sheet.view<View>(it).contentDescription }
        assertEquals(listOf("Page gap", "Auto-scroll speed", "Screen brightness", "Brightness", "Contrast", "Saturation"), names)
    }
}
