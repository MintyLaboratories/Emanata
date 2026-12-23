package minty.emanata.util

import android.app.Application
import android.app.LocaleManager
import android.content.res.Configuration
import android.os.LocaleList
import android.text.Spanned
import android.text.style.RelativeSizeSpan
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import minty.emanata.R
import minty.emanata.data.Prefs
import minty.emanata.ui.AutoScrollText
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.Locale

/** The languages offered, the one chosen, and numbers and lists as a language writes them. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LanguagesTest {
    private val context: Application = ApplicationProvider.getApplicationContext()
    private val prefs = Prefs(context)

    @Before
    fun setUp() {
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
    }

    @After
    fun tearDown() = AppCompatDelegate.setApplicationLocales(LocaleListCompat.getEmptyLocaleList())

    private fun resources(tag: String) =
        context.createConfigurationContext(Configuration(context.resources.configuration).apply { setLocales(LocaleList.forLanguageTags(tag)) })

    // ------------------------------------------------------------------ the list

    @Test
    fun onlyEnglishShips() {
        assertEquals(listOf("en-US"), Languages.shipped.map { it.tag })
        assertEquals("Language", Languages.title())
    }

    @Test
    fun anEnglishShowsItsMarkSmallerOnTheSameLine() {
        val label = Languages.label(Languages.shipped.single()) as Spanned
        assertEquals("English (Simplified)\u00A0\u00A0\u00A0en-US", label.toString())
        val small = label.getSpans(0, label.length, RelativeSizeSpan::class.java).single()
        assertEquals("en-US", label.subSequence(label.getSpanStart(small), label.getSpanEnd(small)).toString())
    }

    @Test
    fun machineTranslationsHaveAnAsterisk() {
        assertEquals(listOf("es", "fr", "de", "uk", "ko", "ja", "zh-CN"), Languages.known.filter { it.machine }.map { it.tag })
        assertEquals("Deutsch*", Languages.label(Languages.known.first { it.tag == "de" }).toString())
        assertEquals("Polski", Languages.label(Languages.known.first { it.tag == "pl" }).toString())
    }

    @Test
    fun theSettingIsNamedInEveryLanguageOffered() {
        assertEquals("Language", Languages.title(Languages.of(listOf("en-US", "en-Qaaa"))))
        assertEquals("Language · Język · 언어", Languages.title(Languages.of(listOf("ko", "pl", "en-US"))))
    }

    @Test
    fun aLocaleFindsItsLanguageInAnyRegion() {
        val languages = Languages.of(listOf("en-US", "en-Qaaa", "pl", "zh-CN"))
        fun tag(locale: String) = Languages.matching(Locale.forLanguageTag(locale), languages)?.tag
        assertEquals("pl", tag("pl-PL"))
        assertEquals("en-Qaaa", tag("en-Qaaa"))
        assertEquals("en-US", tag("en-GB"))
        assertNull(tag("de"))
    }

    // ------------------------------------------------------------------ the choice

    private val system get() = context.getSystemService(LocaleManager::class.java)

    @Test
    fun fromAndroid13TheSystemKeepsTheChoice() {
        assertEquals("system", Locales.chosen(context, prefs))
        Locales.apply(context, "en-US")
        assertEquals("en-US", system.applicationLocales.toLanguageTags())
        assertEquals("en-US", Locales.chosen(context, prefs))
        // Kept for backups.
        assertEquals("en-US", prefs.localeTag)
        // Changed in the system's own settings.
        system.applicationLocales = LocaleList.getEmptyLocaleList()
        Locales.start(context, prefs)
        assertEquals("system", prefs.localeTag)
        assertEquals("system", Locales.chosen(context, prefs))
    }

    @Test
    fun aLanguageNotShippedIsTheSystems() {
        Locales.apply(context, "pl")
        assertEquals("", system.applicationLocales.toLanguageTags())
    }

    @Test
    @Config(sdk = [32])
    fun beforeAndroid13TheAppAppliesTheStoredChoice() {
        prefs.localeTag = "en-US"
        assertEquals("en-US", Locales.chosen(context, prefs))
        Locales.start(context, prefs)
        assertEquals("en-US", AppCompatDelegate.getApplicationLocales().toLanguageTags())
        prefs.localeTag = "pl"
        assertEquals("system", Locales.chosen(context, prefs))
        Locales.apply(context, Languages.SYSTEM)
        assertEquals("", AppCompatDelegate.getApplicationLocales().toLanguageTags())
    }

    @Test
    @Config(sdk = [32])
    fun beforeAndroid13ServicesTakeTheAppsLanguage() {
        RuntimeEnvironment.setQualifiers("pl-rPL")
        assertSame(context, Locales.localized(context))
        Locales.apply(context, "en-US")
        assertEquals("en-US", Locales.of(Locales.localized(context).resources).toLanguageTag())
        RuntimeEnvironment.setQualifiers("en-rUS")
        assertSame(context, Locales.localized(context))
    }

    // ------------------------------------------------------------------ as the language writes it

    @Test
    fun numbersFollowTheLanguage() {
        val (en, pl, fr) = listOf("en-US", "pl", "fr").map { resources(it).resources }
        assertEquals(listOf("1.5", "3", "0.75"), listOf(1.5, 3.0, 0.75).map { Locales.decimal(en, it, 2) })
        assertEquals("1,5", Locales.decimal(pl, 1.5, 2))
        assertEquals("1.50", Locales.decimal(en, 1.5, 2, fixed = true))
        assertEquals("1.13", Locales.decimal(en, 1.125, 2))
        assertEquals("12,345", Locales.count(en, 12_345))
        assertEquals(listOf("25 MB", "512 MB", "1 GB", "1 GB", "8 GB"), listOf(25, 512, 1000, 1024, 8192).map { Locales.megabytes(en, it) })
        assertEquals("512Mo", Locales.megabytes(fr, 512).filterNot { it.isWhitespace() || it == '\u00A0' || it == '\u202F' })
    }

    /** The English texts stand in, as Polish has none; its numbers do not. */
    @Test
    fun autoScrollSpeedsFollowTheLanguage() {
        assertEquals("0,25 screens/min · 4 min a page", AutoScrollText.of(resources("pl").resources, 0.25f))
        assertEquals("45 screens/min · 1,3 s a page", AutoScrollText.of(resources("pl").resources, 45f))
        assertEquals("1 screen/min · 1 min a page", AutoScrollText.of(resources("en-US").resources, 1f))
    }

    @Test
    fun aListIsJoinedInTheLanguagesWay() {
        assertEquals("a, b, c", listOf("a", "b", "c").listed(context))
        assertEquals("1, 2", listOf(1, 2).listed(context))
        assertEquals("", emptyList<String>().listed(context))
        // The pseudo-locale's separator is a text of its own.
        assertEquals("a${resources("en-XA").getString(R.string.list_separator)}b", listOf("a", "b").listed(resources("en-XA")))
    }

    // ------------------------------------------------------------------ one English among several

    /** Android gives en-XA a script code of its own, as the Pirate has: it shows only when chosen, and every other English is plain. */
    @Test
    fun anEnglishOfItsOwnShowsOnlyWhenChosen() {
        for (tag in listOf("en", "en-US", "en-GB", "en-CA", "en-AU", "en-PH", "en-PL", "de", "ja")) {
            assertEquals(tag, "Settings", resources(tag).getString(R.string.settings))
            assertEquals(tag, "2 items", resources(tag).resources.getQuantityString(R.plurals.books_count, 2, 2))
        }
        val own = resources("en-XA").getString(R.string.settings)
        assertEquals(own, false, own == "Settings")
        // A text it lacks is in plain English.
        assertEquals(context.getString(R.string.app_name), resources("en-XA").getString(R.string.app_name))
    }
}
