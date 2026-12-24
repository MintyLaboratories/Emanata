package minty.emanata.ui

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import android.os.Looper
import android.view.View
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import minty.emanata.App
import minty.emanata.R
import minty.emanata.ai.OfflineDownloads
import minty.emanata.data.Prefs
import minty.emanata.reader.Fixtures
import minty.emanata.testing.idleUntil
import minty.emanata.testing.muteSettingsFeed
import minty.emanata.theme.LiveTheme
import minty.emanata.util.Backup
import minty.emanata.util.Languages
import minty.emanata.util.Locales
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowEnvironment
import java.io.File
import java.util.Collections

/** With every setting at values no screen would store, the app still starts, and the library, the reader and the settings open and work. */
@RunWith(RobolectricTestRunner::class)
// Themes recolor the app from API 30, and the system keeps its language from API 33.
@Config(sdk = [29, 34])
class OddSettingsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /** The AI models such settings turn on: kept off the network. */
    @get:Rule
    val downloads = OfflineDownloads()

    private lateinit var context: Application
    private lateinit var sp: SharedPreferences
    private lateinit var book: File

    /** What coroutines and threads threw with nobody to catch it: on a device each ends the app. */
    private val crashes = Collections.synchronizedList(ArrayList<Throwable>())
    private var before: Thread.UncaughtExceptionHandler? = null

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        LiveTheme.resetForTest()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            shadowOf(context).grantPermissions(Manifest.permission.READ_EXTERNAL_STORAGE)
        } else {
            // All-files access reads the first storage volume.
            ShadowEnvironment.addExternalDir("emulated")
            shadowOf(context).grantPermissions(Manifest.permission.MANAGE_EXTERNAL_STORAGE)
        }
        sp = PreferenceManager.getDefaultSharedPreferences(context)
        book = Fixtures.zip(File(tmp.newFolder("shelf"), "Book A.cbz"), *(0 until 3).map { Fixtures.entry("p0$it.png", byteArrayOf(0)) }.toTypedArray())
        before = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, e -> crashes += e }
    }

    @After
    fun tearDown() {
        awaitLeftoverWork()
        // What the app reads as it starts stays for the tests after this one.
        sp.edit().clear().commit()
        Locales.apply(context, Languages.SYSTEM)
        restart()
        LiveTheme.resetForTest()
        Thread.setDefaultUncaughtExceptionHandler(before)
    }

    /** Starts the app again, with what is stored now. */
    private fun restart() = (context as App).onCreate()

    /** The settings that store values of [value]'s type. */
    private fun keysLike(value: Any): Set<String> {
        sp.edit().clear().commit()
        Prefs(context).importAll(Prefs.KNOWN_KEYS.associateWith { value })
        return sp.all.keys.toSet().also { sp.edit().clear().commit() }
    }

    private val texts = listOf(
        "", " ", "nonsense", "0", "-1", "99999999999999999999", Long.MAX_VALUE.toString(), "NaN", "1e39", "null", "\u0000", "/", "../..", "/net/none/x",
        "{}", "[]", """[null,1,"a",{},{"name":1}]""", """{"/":5,"infinity":7,"does":[],"site":{}}""", "[".repeat(20_000), "x".repeat(50_000)
    )
    private val numbers = listOf(Int.MIN_VALUE, Int.MAX_VALUE, -1, 0, 1, 1_000_000)

    /** Odd values that are read further than [texts], which mostly read as unset. */
    private val led = mapOf<String, Any>(
        "pref_startup_location" to "custom", "pref_startup_path" to "\u0000/../",
        "pref_location_starts" to """{"/":"/\u0000","":"/a","/storage":"/storage/../.."}""",
        "pref_output_location" to "\u0000", "pref_device_name" to "x".repeat(50_000), "pref_page_mode" to "continuous", "pref_reading_dir" to "ttb",
        "pref_page_spacing" to Int.MAX_VALUE, "pref_ai" to true, "pref_ai_upscale" to "../..", "pref_ai_descreen" to "\u0000", "pref_auto_crop" to true,
        "pref_theme_preset" to "custom-odd",
        "theme_customs" to """[{"format":"emanata-theme","version":1,"id":"custom-odd","name":"","light":{"keys":{}}},{"id":""}]""",
        "pref_theme_backgrounds" to """{"infinity":{"image":"art/ink","opacity":99999,"adjust":{"dx":1e308,"dy":-1e308,"scale":0,"angle":1e300}},"ink":[]}""",
        "pref_search_sites" to """[{"name":"${"x".repeat(5_000)}","url":"{q}"},{"name":"b","url":"https://\u0000/{q}"}]""",
        "pref_view_browse_grid" to true, "pref_view_browse_columns" to Int.MAX_VALUE, "pref_view_browse_rows" to Int.MIN_VALUE, "pref_cover_spacing" to Int.MAX_VALUE
    )

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun <T : Activity> ActivityController<T>.close() {
        pause().stop().destroy()
        idle()
    }

    /** Opens the three screens one by one, with what is stored now. */
    private fun openAll(round: String) {
        val library = Robolectric.buildActivity(ListActivity::class.java).setup()
        library.get().run {
            idleUntil("the library listed, $round") {
                listJob?.isCompleted == true && listOf(classifyJob, factsJob, presenceJob, moreLook).none { it?.isCompleted == false }
            }
            assertFalse("the library closed, $round", isFinishing)
        }
        library.close()

        val intent = Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, book.path)
        val reader = Robolectric.buildActivity(ViewerActivity::class.java, intent).setup()
        reader.get().run {
            val progress = findViewById<View>(R.id.viewer_progress)
            idleUntil("the book open, $round") { progress.visibility != View.VISIBLE && openSettled() }
            assertFalse("the reader closed, $round", isFinishing)
        }
        reader.close()

        val settings = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        idle()
        settings.get().run {
            val fragment = supportFragmentManager.findFragmentById(R.id.settings_container) as SettingsFragment
            fragment.foldAll(collapse = false)
            idle()
            // Tall enough to hold every row.
            fragment.listView.run {
                measure(View.MeasureSpec.makeMeasureSpec(1200, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(60_000, View.MeasureSpec.EXACTLY))
                layout(0, 0, 1200, 60_000)
                assertTrue("only $childCount settings listed, $round", childCount > 30)
            }
            assertFalse("the settings closed, $round", isFinishing)
        }
        settings.close()
        assertEquals("thrown, $round", emptyList<Throwable>(), crashes.toList())
    }

    /** Restores [values] from a backup as the only settings, and opens the screens. */
    private fun restoreAndOpen(round: String, values: Map<String, Any>) {
        for (name in listOf("ui", "library")) context.getSharedPreferences(name, 0).edit().clear().commit()
        val backup = JSONObject().put("app", "Emanata").put("version", 1).put("library", JSONObject()).put("prefs", JSONObject(values)).toString()
        assertTrue(round, Backup.import(context, backup))
        assertTrue(round, sp.all.keys.containsAll(values.keys))
        // As the settings screen puts them in force, then as the next start does.
        LiveTheme.reload(context)
        Locales.apply(context, Prefs(context).localeTag)
        restart()
        openAll(round)
    }

    @Test
    fun everyScreenOpensWithEverySettingAtOddValues() {
        val strings = keysLike("x")
        val ints = keysLike(1)
        val switches = keysLike(true)
        assertEquals(Prefs.KNOWN_KEYS, strings + ints + switches)
        for ((i, text) in texts.withIndex()) {
            val number = numbers[i % numbers.size]
            val values = strings.associateWith { text } + ints.associateWith { number } + switches.associateWith { i % 2 == 0 }
            restoreAndOpen("\"${text.take(20)}\", $number, ${i % 2 == 0}", values)
        }
    }

    @Test
    fun everyScreenOpensWithKnownChoicesLeadingToOddValues() = restoreAndOpen("odd values behind known choices", led)

    @Test
    fun settingsStoredAsAnotherTypeAreDroppedAsTheAppStarts() {
        val strings = keysLike("x")
        val switches = keysLike(true)
        fun mistype() {
            val e = sp.edit()
            for (key in Prefs.KNOWN_KEYS) when (key) {
                in strings -> e.putInt(key, 7)
                in switches -> e.putString(key, "x")
                else -> e.putStringSet(key, setOf("x"))
            }
            e.putLong("pref_library_filter_browse", 1).putString("pref_theme", "dark").putInt("other", 3).commit()
        }
        val sound = mapOf("pref_theme" to "dark", "other" to 3)
        mistype()
        Prefs(context).dropMistyped()
        assertEquals(sound, sp.all)
        openAll("stored as another type")
        // Nothing listens before the app starts.
        muteSettingsFeed(context)
        mistype()
        restart()
        assertEquals(sound, sp.all.filterKeys { it in sound || it == "pref_library_filter_browse" })
        assertEquals("a type left wrong", emptyList<String>(), strings.filter { sp.all[it] is Int })
    }
}
