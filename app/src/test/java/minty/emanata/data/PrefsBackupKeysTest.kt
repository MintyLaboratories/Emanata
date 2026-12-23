package minty.emanata.data

import android.app.Application
import android.content.Context
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import minty.emanata.R
import minty.emanata.ai.AiStep
import minty.emanata.ai.ChainKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.xmlpull.v1.XmlPullParser

/** Every setting the settings screen stores is in a backup and comes back from one. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PrefsBackupKeysTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
    }

    /** Settings left out of backups on purpose, each with why. */
    private val leftOut = mapOf(
        // Stores nothing under its own key: its values are pref_ai_upscale_above and pref_ai_cleanup_above.
        "pref_ai_sizes" to "not persistent",
    )

    /** The `pref_*` keys of settings.xml's settings that store a value, each with one of its type: not plain [androidx.preference.Preference] rows, not marked not persistent. */
    private fun storedKeys(): Map<String, Any> {
        val keys = LinkedHashMap<String, Any>()
        val parser = context.resources.getXml(R.xml.settings)
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType != XmlPullParser.START_TAG || parser.name == "Preference") continue
            val value: Any = when (parser.name) {
                "SwitchPreferenceCompat" -> true
                "SeekBarPreference" -> 1
                else -> "x"
            }
            var key: String? = null
            var persistent = true
            for (i in 0 until parser.attributeCount) {
                when (parser.getAttributeName(i)) {
                    "key" -> key = parser.getAttributeValue(i)
                    "persistent" -> persistent = parser.getAttributeValue(i) != "false"
                }
            }
            if (key != null && key.startsWith("pref_") && persistent) keys[key] = value
        }
        return keys
    }

    @Test
    fun everyStoredSettingIsBackedUpAndRestored() {
        val keys = storedKeys() - leftOut.keys
        assertTrue(keys.toString(), keys.size > 50 && "pref_ai_dot" in keys && "pref_wide_pages" in keys)
        val sp = PreferenceManager.getDefaultSharedPreferences(context)
        sp.edit().also { Prefs.write(it, keys) }.commit()
        val prefs = Prefs(context)
        val saved = prefs.exportAll()
        assertEquals(emptyList<String>(), keys.keys.filter { it !in saved })
        sp.edit().clear().commit()
        prefs.importAll(saved)
        assertEquals(keys, sp.all.filterKeys { it in keys })
    }

    /** Reads every setting there is, naming those that throw. */
    private fun unreadable(prefs: Prefs): List<String> {
        val reads = Prefs::class.java.methods.filter { (it.name.startsWith("get") || it.name.startsWith("is")) && it.parameterCount == 0 && it.declaringClass == Prefs::class.java }
            .associate { m -> m.name to { m.invoke(prefs) } }.toMutableMap()
        assertTrue(reads.keys.toString(), reads.size > 80 && "getNightMode" in reads)
        for (tab in Prefs.TABS) {
            reads["view $tab"] = { prefs.view(tab) }
            reads["sort $tab"] = { prefs.sort(tab) }
        }
        for (kind in ChainKind.entries) {
            reads["fallback $kind"] = { prefs.aiFallback(kind) }
            for (step in AiStep.entries) reads["$step $kind"] = { prefs.aiModel(step, kind) }
        }
        return reads.filter { (_, read) -> runCatching(read).isFailure }.keys.toList()
    }

    @Test
    fun aValueOfAnotherTypeIsTakenAsAbsent() {
        val prefs = Prefs(context)
        val sp = PreferenceManager.getDefaultSharedPreferences(context)
        val taken = HashMap<String, Int>()
        for (value in listOf<Any>("1", true, 1)) {
            prefs.importAll(Prefs.KNOWN_KEYS.associateWith { value })
            assertEquals("every setting reads after a restore of $value everywhere", emptyList<String>(), unreadable(prefs))
            for (key in Prefs.KNOWN_KEYS) if (sp.all[key] == value) taken.merge(key, 1, Int::plus)
        }
        assertEquals("each setting takes one type", emptySet<String>(), Prefs.KNOWN_KEYS.filter { taken[it] != 1 }.toSet())
    }

    @Test
    fun aRestoreResetsWhatTheBackupLacksButTheUsersOwnThemes() {
        val prefs = Prefs(context)
        val sp = PreferenceManager.getDefaultSharedPreferences(context)
        prefs.volumeKeys = true
        val saved = prefs.exportAll()
        prefs.theme = "dark"
        prefs.themePreset = "ink"
        prefs.themeCustoms = "[]"
        prefs.dropChoice = DropChoice(DropDoes.DELETE)
        prefs.setGrid(Prefs.TAB_BROWSE, false)
        prefs.setSortBy(Prefs.TAB_BROWSE, SortLevel(SortKey.SIZE))
        prefs.setAiModel(AiStep.UPSCALE, null)
        val filter = LibraryFilter(statuses = setOf(ReadStatus.UNREAD))
        prefs.setFilter(Prefs.TAB_BROWSE, filter)
        prefs.importAll(saved)
        assertEquals(filter, prefs.filter(Prefs.TAB_BROWSE))
        prefs.setFilter(Prefs.TAB_BROWSE, LibraryFilter.NONE)
        assertEquals(saved + (Prefs.KEY_THEME_CUSTOMS to "[]"), sp.all)
    }

    @Test
    fun theRememberedEmbedChoiceStillComesBackFromABackup() {
        val prefs = Prefs(context)
        prefs.importAll(mapOf("pref_embed_metadata" to true))
        assertTrue(prefs.embedMetadata)
        assertEquals(true, prefs.exportAll()["pref_embed_metadata"])
    }
}
