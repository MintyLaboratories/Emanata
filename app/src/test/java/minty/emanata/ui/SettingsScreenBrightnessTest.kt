package minty.emanata.ui

import android.app.Application
import android.content.Context
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.CompoundButton
import android.widget.TextView
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceGroupAdapter
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.slider.Slider
import minty.emanata.R
import minty.emanata.data.Prefs
import minty.emanata.data.ScreenBrightness
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The Screen brightness setting: Auto and the slider in one row. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsScreenBrightnessTest {

    private lateinit var context: Context
    private lateinit var prefs: Prefs

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext<Application>()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        context.getSharedPreferences("ui", Context.MODE_PRIVATE).edit().clear().commit()
        prefs = Prefs(context)
    }

    private fun open(): Pair<SettingsActivity, PreferenceFragmentCompat> {
        val activity = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
        shadowOf(Looper.getMainLooper()).idle()
        return activity to activity.supportFragmentManager.findFragmentById(R.id.settings_container) as PreferenceFragmentCompat
    }

    /** The setting's row, bound anew. */
    private fun PreferenceFragmentCompat.row(): View {
        val adapter = listView.adapter as PreferenceGroupAdapter
        val at = adapter.getPreferenceAdapterPosition("pref_screen_brightness")
        val holder = adapter.onCreateViewHolder(listView, adapter.getItemViewType(at))
        adapter.onBindViewHolder(holder, at)
        // Bound again as when scrolled back in, each change is still heard once.
        adapter.onBindViewHolder(holder, at)
        return holder.itemView
    }

    private fun View.title() = findViewById<TextView>(android.R.id.title).text.toString()

    private fun View.auto() = findViewById<CompoundButton>(R.id.screen_brightness_auto)

    private fun View.slider() = findViewById<Slider>(R.id.screen_brightness)

    @Test
    fun autoIsOnAndTheSliderAtHalf() {
        val (_, fragment) = open()
        val row = fragment.row()
        assertTrue(row.auto().isChecked)
        assertEquals(50f, row.slider().value)
        assertEquals("Screen brightness", row.title())
        assertEquals(context.getString(R.string.screen_brightness_desc), row.findViewById<TextView>(android.R.id.summary).text.toString())
    }

    @Test
    fun theSliderTurnsAutoOffAndTheSwitchBringsItBack() {
        val (activity, fragment) = open()
        val row = fragment.row()
        // One key press moves the slider a step, as a screen reader would.
        row.slider().onKeyDown(KeyEvent.KEYCODE_PLUS, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_PLUS))
        assertEquals(ScreenBrightness(auto = false, percent = 51), prefs.screenBrightness)
        assertFalse(row.auto().isChecked)
        assertEquals("Screen brightness · 51%", row.title())
        row.auto().performClick()
        // The percentage stays for the next time.
        assertEquals(ScreenBrightness(auto = true, percent = 51), prefs.screenBrightness)
        assertEquals("Screen brightness", row.title())
        row.auto().performClick()
        assertEquals(ScreenBrightness(auto = false, percent = 51), prefs.screenBrightness)
        // Settings itself keeps the system's brightness.
        assertEquals(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE, activity.window.attributes.screenBrightness)
    }

    @Test
    fun searchFindsItApartFromTheImagesBrightness() {
        val (_, fragment) = open()
        val found = SettingsSearch.find(SettingsSearch.index(fragment.preferenceScreen), "brightness").associate { it.key to it.place }
        assertEquals("Screen", found["pref_screen_brightness"])
        assertEquals("Screen › Default adjustments", found["pref_adjust_brightness"])
        // Its switch is found by name too.
        assertEquals("pref_screen_brightness", SettingsSearch.find(SettingsSearch.index(fragment.preferenceScreen), "auto screen brightness").first().key)
    }
}
