package minty.emanata.ui

import android.app.Application
import android.content.Context
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.widget.SearchView
import androidx.preference.ListPreference
import androidx.preference.PreferenceGroup
import androidx.preference.PreferenceManager
import androidx.preference.SeekBarPreference
import androidx.preference.SwitchPreferenceCompat
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.appbar.MaterialToolbar
import minty.emanata.R
import minty.emanata.data.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

/** Tap zone width and "Double-tap to zoom anywhere" in Settings: range, summaries, Off, search. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsTapZonesTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext<Application>()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        context.getSharedPreferences("ui", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun open(): Pair<ActivityController<SettingsActivity>, SettingsFragment> {
        val controller = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        idle()
        return controller to controller.get().supportFragmentManager.findFragmentById(R.id.settings_container) as SettingsFragment
    }

    private fun SettingsFragment.width() = findPreference<SeekBarPreference>(Prefs.KEY_TAP_ZONE_WIDTH)!!
    private fun SettingsFragment.layout() = findPreference<ListPreference>("pref_tap_zone_layout")!!
    private fun SettingsFragment.anywhere() = findPreference<SwitchPreferenceCompat>(Prefs.KEY_DOUBLE_TAP_ANYWHERE)!!
    private fun SettingsFragment.doubleTap() = findPreference<SwitchPreferenceCompat>("pref_double_tap")!!

    /** Chooses [value] as a tap on the list would. */
    private fun ListPreference.choose(value: String) {
        if (callChangeListener(value)) this.value = value
        idle()
    }

    private fun SwitchPreferenceCompat.flip(on: Boolean) {
        if (callChangeListener(on)) isChecked = on
        idle()
    }

    @Test
    fun theWidthRunsFrom5To33PercentFrom15() {
        val (_, fragment) = open()
        val width = fragment.width()
        assertEquals(5, width.min)
        assertEquals(33, width.max)
        assertEquals(15, width.value)
        assertTrue(width.showSeekBarValue)
        assertEquals(context.getString(R.string.pref_tap_zone_width_desc), width.summary.toString())
    }

    /** The width's row, laid out in a list 1080 px wide. */
    private fun SettingsFragment.widthRow(): View {
        reveal(Prefs.KEY_TAP_ZONE_WIDTH)
        val list = listView
        fun lay() {
            list.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY))
            list.layout(0, 0, 1080, 1600)
        }
        lay()
        idle()
        lay()
        val position = (list.adapter as PreferenceGroup.PreferencePositionCallback).getPreferenceAdapterPosition(Prefs.KEY_TAP_ZONE_WIDTH)
        return list.layoutManager!!.findViewByPosition(position)!!
    }

    /** A finger drag on [bar] from [from] to [to], values of a slider from [min] to [max]. */
    private fun drag(bar: SeekBar, min: Int, max: Int, from: Int, to: Int) {
        val track = bar.width - bar.paddingLeft - bar.paddingRight
        fun x(value: Int) = bar.paddingLeft + track * (value - min).toFloat() / (max - min)
        val y = bar.height / 2f
        val t = SystemClock.uptimeMillis()
        bar.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x(from), y, 0))
        bar.dispatchTouchEvent(MotionEvent.obtain(t, t + 50, MotionEvent.ACTION_MOVE, (x(from) + x(to)) / 2, y, 0))
        bar.dispatchTouchEvent(MotionEvent.obtain(t, t + 100, MotionEvent.ACTION_MOVE, x(to), y, 0))
        bar.dispatchTouchEvent(MotionEvent.obtain(t, t + 150, MotionEvent.ACTION_UP, x(to), y, 0))
        idle()
    }

    @Test
    fun draggingTheWidthShowsAndStoresTheNewValue() {
        val (_, fragment) = open()
        val row = fragment.widthRow()
        val bar = row.findViewById<SeekBar>(androidx.preference.R.id.seekbar)
        val shown = row.findViewById<TextView>(androidx.preference.R.id.seekbar_value)
        assertTrue(bar.width > 0)
        assertEquals(View.VISIBLE, shown.visibility)
        assertEquals("15", shown.text.toString())
        drag(bar, 5, 33, from = 15, to = 25)
        assertEquals(25, fragment.width().value)
        assertEquals(25, Prefs(context).tapZoneWidth)
        // The same row, not rebound: the label follows the drag itself.
        assertEquals("25", shown.text.toString())
        assertEquals(context.getString(R.string.pref_tap_zone_width_desc), row.findViewById<TextView>(android.R.id.summary).text.toString())
    }

    @Test
    fun offSaysWhatEdgeTapsDoAndGraysTheWidth() {
        val (_, fragment) = open()
        val layout = fragment.layout()
        assertTrue(fragment.width().isEnabled)
        assertEquals(context.getString(R.string.tap_zones_left_right), layout.summary.toString())
        layout.choose("disabled")
        assertFalse(fragment.width().isEnabled)
        assertEquals(context.getString(R.string.tap_zones_disabled) + "\n" + context.getString(R.string.tap_zones_off_desc), layout.summary.toString())
        layout.choose("top_bottom")
        assertTrue(fragment.width().isEnabled)
    }

    @Test
    fun zonesStoredOffShowTheWidthGrayedOnOpening() {
        Prefs(context).tapZones = "disabled"
        val (_, fragment) = open()
        assertFalse(fragment.width().isEnabled)
    }

    @Test
    fun anywhereIsAdvancedOffAndNeedsDoubleTapToZoom() {
        val (_, fragment) = open()
        val anywhere = fragment.anywhere()
        assertFalse(anywhere.isChecked)
        assertTrue(AdvancedSettings.isAdvanced(anywhere))
        assertFalse(AdvancedSettings.isAdvanced(fragment.width()))
        assertTrue(anywhere.isEnabled)
        fragment.doubleTap().flip(false)
        assertFalse(anywhere.isEnabled)
    }

    @Test
    fun doubleTapToZoomSaysWhereItWorks() {
        val (_, fragment) = open()
        assertEquals(context.getString(R.string.pref_double_tap_desc), fragment.doubleTap().summary.toString())
        fragment.anywhere().flip(true)
        assertTrue(Prefs(context).doubleTapAnywhere)
        assertEquals(context.getString(R.string.pref_double_tap_anywhere_on_desc), fragment.doubleTap().summary.toString())
        fragment.anywhere().flip(false)
        assertEquals(context.getString(R.string.pref_double_tap_desc), fragment.doubleTap().summary.toString())
    }

    @Test
    fun withZonesOffDoubleTapToZoomSaysAnywhere() {
        val (_, fragment) = open()
        fragment.layout().choose("disabled")
        assertEquals(context.getString(R.string.pref_double_tap_zones_off_desc), fragment.doubleTap().summary.toString())
        fragment.anywhere().flip(true)
        assertEquals(context.getString(R.string.pref_double_tap_zones_off_desc), fragment.doubleTap().summary.toString())
        fragment.layout().choose("right_left")
        assertEquals(context.getString(R.string.pref_double_tap_anywhere_on_desc), fragment.doubleTap().summary.toString())
        fragment.anywhere().flip(false)
        fragment.layout().choose("disabled")
        fragment.layout().choose("left_right")
        assertEquals(context.getString(R.string.pref_double_tap_desc), fragment.doubleTap().summary.toString())
    }

    @Test
    fun zonesStoredOffShowInDoubleTapsSummaryOnOpening() {
        Prefs(context).tapZones = "disabled"
        val (_, fragment) = open()
        assertEquals(context.getString(R.string.pref_double_tap_zones_off_desc), fragment.doubleTap().summary.toString())
    }

    @Test
    fun anywhereStoredOnShowsInDoubleTapsSummaryOnOpening() {
        Prefs(context).doubleTapAnywhere = true
        val (_, fragment) = open()
        assertEquals(context.getString(R.string.pref_double_tap_anywhere_on_desc), fragment.doubleTap().summary.toString())
    }

    private fun search(controller: ActivityController<SettingsActivity>, text: String) {
        val item = controller.get().findViewById<MaterialToolbar>(R.id.settings_toolbar).menu.findItem(R.id.settings_search)
        item.expandActionView()
        idle()
        (item.actionView as SearchView).setQuery(text, false)
        idle()
    }

    @Test
    fun searchFindsBoth() {
        val (controller, fragment) = open()
        assertTrue(Prefs(context).keepSimple)
        search(controller, "tap zone width")
        assertTrue(fragment.shownResults().map { it.key }.toString(), fragment.shownResults().any { it.key == Prefs.KEY_TAP_ZONE_WIDTH })
        search(controller, "zoom anywhere")
        val found = fragment.shownResults().single { it.key == Prefs.KEY_DOUBLE_TAP_ANYWHERE }
        assertTrue(found.advanced)
        assertEquals(context.getString(R.string.pref_cat_gestures), found.place)
    }
}
