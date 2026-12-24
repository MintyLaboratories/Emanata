package minty.emanata.ui

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import minty.emanata.R
import minty.emanata.data.Prefs
import minty.emanata.util.Languages
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** In every language, a setting is found by its title typed on a keyboard without the language's accents and special letters. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsSearchLanguagesTest {
    private val context: Context = ApplicationProvider.getApplicationContext<Application>()

    @Before
    fun setUp() {
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        Prefs(context).keepSimple = false
    }

    /** Every setting as search knows it, in the language of [qualifiers]. */
    private fun index(qualifiers: String): List<SettingEntry> {
        RuntimeEnvironment.setQualifiers(qualifiers)
        val activity = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
        shadowOf(Looper.getMainLooper()).idle()
        val fragment = activity.supportFragmentManager.findFragmentById(R.id.settings_container) as PreferenceFragmentCompat
        return SettingsSearch.index(fragment.preferenceScreen).also { activity.finish() }
    }

    /** [text] with each letter of [from] typed as the text at its place in [to]. */
    private fun typed(text: CharSequence, from: String, to: List<String>) =
        text.toString().lowercase().map { c -> from.indexOf(c).let { if (it < 0) c.toString() else to[it] } }.joinToString("")

    private fun each(letters: String) = letters.map { it.toString() }

    @Test
    fun everyTitleIsFoundWithoutItsSpecialLetters() {
        val plain = mapOf(
            "es" to listOf("áéíóúüñ" to each("aeiouun")),
            "fr" to listOf("àâçéèêëîïôùûüœ’" to each("aaceeeeiiouuu") + listOf("oe", "'"), "àâçéèêëîïôùûüœ'" to each("aaceeeeiiouuu") + listOf("oe", "")),
            "de" to listOf("äöüß" to listOf("a", "o", "u", "ss"), "äöüß" to listOf("ae", "oe", "ue", "ss")),
            "pl" to listOf("ąćęłńóśźż" to each("acelnoszz")),
            "uk" to listOf("їйґ'" to listOf("і", "и", "г", ""), "'" to listOf("’"))
        )
        val missed = ArrayList<String>()
        for (tag in Languages.shipped.map { it.tag }) {
            val entries = index(if (tag == "en-Qaaa") "b+en+Qaaa" else tag.replace("-", "-r"))
            assertTrue("$tag: ${entries.size}", entries.size > 90)
            for ((from, to) in listOf("" to emptyList<String>()) + plain[tag].orEmpty()) for (entry in entries) {
                val query = typed(entry.title, from, to)
                for (text in listOf(query, query.uppercase())) {
                    if (SettingsSearch.find(entries, text).none { it.key == entry.key }) missed += "$tag: \"$text\" for \"${entry.title}\""
                }
            }
        }
        assertEquals(missed.joinToString("\n"), 0, missed.size)
    }
}
