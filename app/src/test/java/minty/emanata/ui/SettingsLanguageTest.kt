package minty.emanata.ui

import android.app.Application
import android.app.LocaleManager
import android.os.Looper
import androidx.preference.ListPreference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import minty.emanata.R
import minty.emanata.data.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The Language setting, and the choices whose names are numbers with units. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsLanguageTest {
    private val context: Application = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
    }

    private fun settings(): PreferenceFragmentCompat {
        val activity = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
        shadowOf(Looper.getMainLooper()).idle()
        return activity.supportFragmentManager.findFragmentById(R.id.settings_container) as PreferenceFragmentCompat
    }

    private fun PreferenceFragmentCompat.list(key: String): ListPreference = findPreference(key)!!
    private fun ListPreference.choices() = entries.map { it.toString() }

    @Test
    fun itOffersTheSystemsLanguageAndTheOnesShipped() {
        val pref = settings().list("pref_locale")
        assertEquals("Language", pref.title)
        assertEquals("Language", pref.dialogTitle)
        assertEquals(listOf("System default", "English (Simplified)\u00A0\u00A0\u00A0en-US"), pref.choices())
        assertEquals(listOf("system", "en-US"), pref.entryValues.toList())
        assertEquals("system", pref.value)
        assertEquals("System default", pref.summary.toString())
    }

    @Test
    fun aChoiceGoesToTheSystemAndABackup() {
        val pref = settings().list("pref_locale")
        pref.onPreferenceChangeListener!!.onPreferenceChange(pref, "en-US")
        assertEquals("en-US", context.getSystemService(LocaleManager::class.java).applicationLocales.toLanguageTags())
        assertEquals("en-US", Prefs(context).exportAll()["pref_locale"])
        assertEquals("en-US", settings().list("pref_locale").value)
    }

    @Test
    fun sizesTimesAndPagesAreNamedInEveryChoice() {
        val settings = settings()
        assertEquals(listOf("512 MB", "1 GB", "2 GB", "4 GB", "8 GB"), settings.list("pref_network_cache").choices())
        assertEquals(listOf("25 MB", "50 MB", "100 MB", "200 MB", "500 MB", "1 GB"), settings.list("pref_metered_warn_mb").choices())
        assertEquals(listOf("10 s", "20 s", "30 s", "45 s", "60 s", "90 s", "2 min"), settings.list("pref_network_timeout").choices())
        assertEquals(listOf("Off", "1 page", "2 pages", "4 pages", "6 pages"), settings.list("pref_preload").choices())
        assertEquals("2 pages", settings.list("pref_preload").summary.toString())
    }

    @Test
    @Config(sdk = [32])
    fun aScreensTitleIsInTheAppsLanguage() {
        RuntimeEnvironment.setQualifiers("en-rXA")
        val title = Robolectric.buildActivity(SettingsActivity::class.java).setup().get().title.toString()
        assertEquals(context.createConfigurationContext(android.content.res.Configuration().apply { setLocale(java.util.Locale.forLanguageTag("en-XA")) }).getString(R.string.settings), title)
        assertNull(title.takeIf { it == "Settings" })
    }
}
