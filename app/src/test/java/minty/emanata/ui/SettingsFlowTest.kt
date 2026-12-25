package minty.emanata.ui

import android.app.Application
import android.os.Looper
import androidx.preference.ListPreference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import minty.emanata.R
import minty.emanata.data.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

/** The default page flow and reading direction in Settings change together, so they never contradict each other. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsFlowTest {
    private val context get() = ApplicationProvider.getApplicationContext<Application>()
    private val stored get() = PreferenceManager.getDefaultSharedPreferences(context)
    private lateinit var controller: ActivityController<SettingsActivity>

    @Before
    fun setUp() {
        stored.edit().clear().commit()
        Prefs(context).readingDir = "rtl"
        controller = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun row(key: String): ListPreference =
        (controller.get().supportFragmentManager.findFragmentById(R.id.settings_container) as PreferenceFragmentCompat).findPreference(key)!!

    /** Picks [value], as the row's dialog does. */
    private fun pick(key: String, value: String) = row(key).run { if (callChangeListener(value)) this.value = value }

    private fun assertFlow(mode: String, dir: String) {
        assertEquals(listOf(mode, dir), listOf(row("pref_page_mode").value, row("pref_reading_dir").value))
        assertEquals(listOf(mode, dir), listOf("pref_page_mode", "pref_reading_dir").map { stored.getString(it, null) })
    }

    @Test
    fun pickingOneRowTakesTheOtherAlong() {
        assertTrue(row("pref_page_mode").isEnabled && row("pref_reading_dir").isEnabled)
        pick("pref_page_mode", "continuous")
        assertFlow("continuous", "ttb")
        assertEquals(context.getString(R.string.reading_ttb), "${row("pref_reading_dir").summary}")
        pick("pref_page_mode", "paged")
        assertFlow("paged", "rtl")
        pick("pref_page_mode", "continuous")
        pick("pref_reading_dir", "ltr")
        assertFlow("paged", "ltr")
        pick("pref_reading_dir", "ttb")
        pick("pref_page_mode", "continuous")
        pick("pref_page_mode", "paged")
        assertFlow("paged", "ttb")
    }

    @Test
    fun aChoiceMadeInTheReaderShowsOnReturn() {
        controller.pause()
        Prefs(context).pageMode = "continuous"
        controller.resume()
        assertFlow("continuous", "ttb")
    }
}
