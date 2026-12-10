package minty.emanata.ui

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.appcompat.widget.SearchView
import androidx.preference.ListPreference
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
        assertEquals(context.getString(R.string.pref_tap_zone_width_summary, 15), width.summary.toString())
        assertTrue(width.summary.toString().startsWith("15 %"))
        width.value = 25
        assertEquals(25, Prefs(context).tapZoneWidth)
        assertTrue(width.summary.toString().startsWith("25 %"))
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
