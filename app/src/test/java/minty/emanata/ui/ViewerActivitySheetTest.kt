package minty.emanata.ui

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Rect
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.core.view.descendants
import androidx.core.widget.NestedScrollView
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.slider.Slider
import androidx.viewpager2.widget.ViewPager2
import minty.emanata.R
import minty.emanata.data.FolderLayout
import minty.emanata.data.Library
import minty.emanata.data.Prefs
import minty.emanata.data.ResumeMode
import minty.emanata.data.TwoPage
import minty.emanata.data.WidePages
import minty.emanata.reader.Filters
import minty.emanata.reader.Fixtures
import minty.emanata.testing.idleUntil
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
        assertEquals(5, sliders.size)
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
}
