package minty.emanata.ui

import android.app.Activity
import android.app.Application
import android.app.LocaleManager
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Bundle
import android.os.LocaleList
import android.os.Looper
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import androidx.preference.ListPreference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceGroupAdapter
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.test.core.app.ApplicationProvider
import minty.emanata.R
import minty.emanata.ai.AiStep
import minty.emanata.ai.ChainKind
import minty.emanata.data.Prefs
import minty.emanata.net.MeteredUse
import minty.emanata.util.Languages
import minty.emanata.util.Locales
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.util.Locale

/** The Language setting, and the choices whose names are numbers with units. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsLanguageTest {
    private val context: Application = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
    }

    @After
    fun tearDown() = AppCompatDelegate.setApplicationLocales(LocaleListCompat.getEmptyLocaleList())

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
        assertEquals("Language · Idioma · Langue · Sprache · Język · Мова · 언어 · 言語 · 语言", pref.title)
        assertEquals("Language", pref.dialogTitle)
        assertEquals(
            listOf(
                "System default", "English (Simplified)\u00A0\u00A0\u00A0en-US", "English (Pirate)\u00A0\u00A0\u00A0\u2620",
                "Español*", "Français*", "Deutsch*", "Polski", "Українська*", "한국어*", "日本語*", "简体中文*"
            ),
            pref.choices()
        )
        assertEquals(listOf("system", "en-US", "en-Qaaa", "es", "fr", "de", "pl", "uk", "ko", "ja", "zh-CN"), pref.entryValues.toList())
        assertEquals("system", pref.value)
        assertEquals("System default\n* Machine-translated", pref.summary.toString())
    }

    /** The asterisk is explained where the languages are listed, and choosing one still works above that line. */
    @Test
    fun theListEndsWithWhatTheAsteriskMeans() {
        val settings = settings()
        settings.onDisplayPreferenceDialog(settings.list("pref_locale"))
        shadowOf(Looper.getMainLooper()).idle()
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        val list = dialog.listView
        assertEquals(1, list.footerViewsCount)
        val note = list.adapter.getView(list.adapter.count - 1, null, list) as TextView
        assertEquals("* Machine-translated", note.text.toString())
        assertFalse(list.adapter.isEnabled(list.adapter.count - 1))
        val polish = Languages.shipped.indexOfFirst { it.tag == "pl" } + 1
        list.performItemClick(list.adapter.getView(polish, null, list), polish, list.adapter.getItemId(polish))
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(dialog.isShowing)
        assertEquals("pl", Prefs(context).localeTag)
    }

    @Test
    @Config(sdk = [34], qualifiers = "pl-rPL")
    fun theListIsHeadedInTheLanguageShown() {
        val pref = settings().list("pref_locale")
        assertEquals("Język", pref.dialogTitle)
        assertEquals("Anuluj", pref.negativeButtonText)
    }

    /** The language changed in the system's settings meanwhile: the choices, the title and the button follow. */
    @Test
    fun choicesOpenAsTheLanguageChangesAreInTheNewOne() {
        for (key in listOf("pref_locale", "pref_reading_dir", Prefs.aiKey(AiStep.UPSCALE, ChainKind.MANGA))) {
            RuntimeEnvironment.setQualifiers("+en-rUS")
            val controller = Robolectric.buildActivity(SettingsActivity::class.java).setup()
            fun settings() = controller.get().supportFragmentManager.findFragmentById(R.id.settings_container) as PreferenceFragmentCompat
            shadowOf(Looper.getMainLooper()).idle()
            settings().onDisplayPreferenceDialog(settings().list(key))
            shadowOf(Looper.getMainLooper()).idle()
            RuntimeEnvironment.setQualifiers("+pl-rPL")
            controller.configurationChange()
            shadowOf(Looper.getMainLooper()).idle()
            val dialog = ShadowDialog.getLatestDialog() as AlertDialog
            assertTrue(key, dialog.isShowing)
            val title = dialog.findViewById<TextView>(androidx.appcompat.R.id.alertTitle)!!.text.toString()
            assertEquals(settings().list(key).dialogTitle.toString(), title)
            assertTrue(key, dialog.getButton(AlertDialog.BUTTON_NEGATIVE).text.toString() in listOf("Anuluj", "Zamknij"))
            if (key == "pref_reading_dir") assertEquals(settings().list(key).choices(), List(dialog.listView.count) { dialog.listView.getItemAtPosition(it).toString() })
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun aChoiceGoesToTheSystemAndABackup() {
        val pref = settings().list("pref_locale")
        pref.onPreferenceChangeListener!!.onPreferenceChange(pref, "en-US")
        assertEquals("en-US", context.getSystemService(LocaleManager::class.java).applicationLocales.toLanguageTags())
        assertEquals("en-US", Prefs(context).exportAll()["pref_locale"])
        assertEquals("en-US", settings().list("pref_locale").value)
    }

    /** The settings, and every screen made from now on. */
    private fun watched(): Pair<ActivityController<SettingsActivity>, List<Activity>> {
        val controller = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        shadowOf(Looper.getMainLooper()).idle()
        val made = ArrayList<Activity>()
        context.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                made += activity
            }
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
        return controller to made
    }

    private fun ActivityController<SettingsActivity>.fragment() =
        get().supportFragmentManager.findFragmentById(R.id.settings_container) as PreferenceFragmentCompat

    /** The system makes the screens again, which Robolectric's does not. */
    @Test
    fun aChoiceLeavesMakingTheScreenAgainToTheSystem() {
        val (controller, made) = watched()
        for (tag in listOf("pl", "en-US", "system")) {
            assertTrue(controller.fragment().list("pref_locale").callChangeListener(tag))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(tag, Locales.chosen(context))
        }
        assertEquals(emptyList<Activity>(), made)
    }

    @Test
    @Config(sdk = [32])
    fun beforeAndroid13AChoiceMakesTheScreenAgainOnceInTheNewLanguage() {
        val (controller, made) = watched()
        controller.fragment().list("pref_locale").callChangeListener("pl")
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf<Activity>(controller.get()), made)
        assertEquals("Ustawienia", controller.get().title.toString())
        assertEquals("Anuluj", controller.fragment().list("pref_locale").negativeButtonText)
    }

    @Test
    fun theSettingsStayScrolledAsTheLanguageChanges() {
        val controller = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        shadowOf(Looper.getMainLooper()).idle()
        fun rows() = controller.fragment().listView.layoutManager as LinearLayoutManager
        // By its setting: rows above may still come or go once the screen is up.
        fun top() = (controller.fragment().listView.adapter as PreferenceGroupAdapter).getItem(rows().findFirstVisibleItemPosition())!!.let { it.key ?: it.javaClass.simpleName }
        rows().scrollToPositionWithOffset(12, 0)
        shadowOf(Looper.getMainLooper()).idle()
        // The list may still settle: near row 12 will do.
        assertTrue(rows().findFirstVisibleItemPosition() > 5)
        val was = top()
        RuntimeEnvironment.setQualifiers("+pl-rPL")
        controller.configurationChange()
        // Robolectric puts the new screen in no window yet.
        if (!controller.fragment().listView.isAttachedToWindow) controller.visible()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("Anuluj", controller.fragment().list("pref_locale").negativeButtonText)
        assertEquals(was, top())
    }

    /** So the screens behind the settings, the reader too, are made again in it as they show. */
    @Test
    fun noScreenKeepsThroughAChangeOfLanguage() {
        val screens = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_ACTIVITIES).activities!!.filter { it.name.startsWith("minty.emanata.ui.") }
        assertTrue(screens.any { it.name == ViewerActivity::class.java.name })
        assertEquals(emptyList<String>(), screens.filter { it.configChanges and ActivityInfo.CONFIG_LOCALE != 0 }.map { it.name })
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

    /** The settings that are not stored themselves, after [change] and the screen made again. */
    private fun remadeAfter(change: () -> Unit): PreferenceFragmentCompat {
        val controller = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        shadowOf(Looper.getMainLooper()).idle()
        change()
        controller.recreate()
        shadowOf(Looper.getMainLooper()).idle()
        return controller.get().supportFragmentManager.findFragmentById(R.id.settings_container) as PreferenceFragmentCompat
    }

    @Test
    fun aLanguageChosenInTheSystemShowsOnceTheScreenIsMadeAgain() {
        val pref = remadeAfter { context.getSystemService(LocaleManager::class.java).applicationLocales = LocaleList.forLanguageTags("en-US") }.list("pref_locale")
        assertEquals("en-US", pref.value)
        assertEquals("English (Simplified)\u00A0\u00A0\u00A0en-US\n* Machine-translated", pref.summary.toString())
    }

    @Test
    @Config(sdk = [32])
    fun aRestoredLanguageShowsOnceTheScreenIsMadeAgain() {
        val pref = remadeAfter {
            Prefs(context).localeTag = "en-US"
            Locales.apply(context, "en-US")
        }.list("pref_locale")
        assertEquals("en-US", pref.value)
    }

    @Test
    fun restoredNetworkChoicesShowOnceTheScreenIsMadeAgain() {
        val pref = remadeAfter { Prefs(context).meteredUse = MeteredUse.FULL }.list(Prefs.KEY_METERED_USE)
        assertEquals(MeteredUse.FULL.key, pref.value)
    }

    /** The device stays in English: the system's label for the screen is too. */
    @Test
    @Config(sdk = [32])
    fun aScreensTitleIsInTheAppsLanguage() {
        val app = "en-XA"
        assertEquals("Settings", context.getString(R.string.settings))
        AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(app))
        val title = Robolectric.buildActivity(SettingsActivity::class.java).setup().get().title.toString()
        assertEquals(context.createConfigurationContext(Configuration().apply { setLocale(Locale.forLanguageTag(app)) }).getString(R.string.settings), title)
        assertNotEquals("Settings", title)
    }
}
