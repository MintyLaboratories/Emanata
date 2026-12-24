package minty.emanata.ui

import android.app.Application
import android.os.Looper
import androidx.preference.ListPreference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import minty.emanata.R
import minty.emanata.data.CoverShape
import minty.emanata.data.Prefs
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Settings › Library › Thumbnail shape: five named choices, 2:3 unless another is stored. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsThumbnailShapeTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val stored = PreferenceManager.getDefaultSharedPreferences(context)

    @Before
    fun setUp() {
        stored.edit().clear().commit()
    }

    private fun setting(): ListPreference {
        val activity = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
        shadowOf(Looper.getMainLooper()).idle()
        val fragment = activity.supportFragmentManager.findFragmentById(R.id.settings_container) as PreferenceFragmentCompat
        return fragment.findPreference("pref_cover_shape")!!
    }

    @Test
    fun itOffersFiveNamedShapes() {
        val shape = setting()
        assertEquals("Thumbnail shape", shape.title.toString())
        assertEquals(listOf("2:3 (standard)", "5:7 (manga)", "3:4 (digital)", "1:1 (square)", "Auto"), shape.entries.map { it.toString() })
        assertEquals("2:3 (standard)", shape.summary.toString())
        for (s in CoverShape.entries) {
            shape.value = s.key
            assertEquals(s, Prefs(context).coverShape)
        }
        assertEquals("Auto", shape.summary.toString())
    }

    @Test
    fun aShapeNotKnownShowsAsTheOneUsed() {
        stored.edit().putString("pref_cover_shape", "9:16").commit()
        assertEquals("2:3 (standard)", setting().summary.toString())
        assertEquals(CoverShape.STANDARD, Prefs(context).coverShape)
    }
}
