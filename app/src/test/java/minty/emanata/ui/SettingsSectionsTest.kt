package minty.emanata.ui

import android.app.Application
import android.content.Context
import android.os.Looper
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceManager
import androidx.preference.TwoStatePreference
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.color.MaterialColors
import minty.emanata.R
import minty.emanata.ai.AiStep
import minty.emanata.ai.ChainKind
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

/** Keep it simple hides advanced settings; every section, General too, folds and stays folded. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsSectionsTest {

    private lateinit var context: Context

    private val advanced = listOf(
        "pref_name_charset", "pref_scale_pages", "pref_scale_zoom", "pref_scale_thumbs", "pref_ring_up", "pref_ring_down", "pref_sharpen",
        "pref_network_timeout", "pref_tall_threshold", "pref_ai_descreen", "pref_ai_manga_artifacts", "pref_ai_sizes", "pref_ai_dot",
        "pref_inserted_pages", "pref_pair_variants", "pref_cover_fronts"
    )

    /** AI steps shown with Keep it simple on. */
    private val simpleAi = listOf("pref_ai_artifacts", "pref_ai_upscale", "pref_ai_manga_descreen", "pref_ai_manga_upscale")

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext<Application>()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        context.getSharedPreferences("ui", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun open(): Pair<ActivityController<SettingsActivity>, PreferenceFragmentCompat> {
        val controller = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        shadowOf(Looper.getMainLooper()).idle()
        val fragment = controller.get().supportFragmentManager.findFragmentById(R.id.settings_container) as PreferenceFragmentCompat
        return controller to fragment
    }

    private fun PreferenceFragmentCompat.pref(key: String) = findPreference<Preference>(key)!!

    /** Every setting under [group], at any depth. */
    private fun all(group: androidx.preference.PreferenceGroup): List<Preference> =
        (0 until group.preferenceCount).map { group.getPreference(it) }.flatMap { listOf(it) + if (it is androidx.preference.PreferenceGroup) all(it) else emptyList() }

    @Test
    fun noSettingKeepsRoomForAnIconSoTitlesStartNearTheEdge() {
        val (controller, fragment) = open()
        assertTrue(all(fragment.preferenceScreen).none { it.isIconSpaceReserved })
        val list = fragment.listView
        list.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(1200, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(4000, android.view.View.MeasureSpec.EXACTLY)
        )
        list.layout(0, 0, 1200, 4000)
        val density = context.resources.displayMetrics.density
        val titles = (0 until list.childCount).mapNotNull { list.getChildAt(it).findViewById<android.widget.TextView>(android.R.id.title) }
        assertTrue(titles.size > 3)
        for (title in titles) {
            val at = IntArray(2).also { title.getLocationInWindow(it) }
            val listAt = IntArray(2).also { list.getLocationInWindow(it) }
            // The list's start padding (16 dp) and the window's own margin at most: no icon column.
            assertTrue("${title.text} at ${(at[0] - listAt[0]) / density} dp", at[0] - listAt[0] <= 24 * density)
        }
        controller.pause()
    }

    @Test
    fun keepItSimpleSitsInGeneralUnderLanguageAndHidesAdvancedSettings() {
        val (_, fragment) = open()
        val general = fragment.pref("section_general") as CollapsibleCategory
        assertEquals("section_general", fragment.preferenceScreen.getPreference(0).key)
        val keys = (0 until general.preferenceCount).map { general.getPreference(it).key }
        assertEquals(keys.indexOf("pref_locale") + 1, keys.indexOf("pref_keep_simple"))
        assertTrue((fragment.pref("pref_keep_simple") as TwoStatePreference).isChecked)
        assertTrue(fragment.pref("pref_keep_simple").isVisible)
        for (key in advanced) assertFalse(key, fragment.pref(key).isVisible)
        for (key in simpleAi) assertTrue(key, fragment.pref(key).isVisible)
        assertTrue(fragment.pref("pref_theme").isVisible)
        assertTrue(fragment.pref("pref_linear_light").isVisible)
    }

    @Test
    fun theTallThresholdShowsWhileItIsDragged() {
        val (_, fragment) = open()
        val pref = fragment.pref("pref_tall_threshold") as androidx.preference.SeekBarPreference
        assertTrue(pref.updatesContinuously)
        pref.value = 150
        assertTrue(pref.summary.toString().startsWith("1.50"))
    }

    @Test
    fun eachAiStepIsMarkedAdvancedAsTheReaderSheetHidesIt() {
        val (_, fragment) = open()
        for (kind in ChainKind.entries) for (step in AiStep.entries) {
            val pref = fragment.pref(Prefs.aiKey(step, kind))
            assertEquals(pref.key, AdvancedSettings.aiStep(step, kind), AdvancedSettings.isAdvanced(pref))
        }
    }

    @Test
    fun turnedOffAdvancedSettingsShowInTheTertiaryColorWithoutATag() {
        val (_, fragment) = open()
        fragment.pref("pref_keep_simple").performClick()
        assertFalse(Prefs(context).keepSimple)
        val tertiary = MaterialColors.getColor(fragment.requireContext(), com.google.android.material.R.attr.colorTertiary, 0)
        for (key in advanced) {
            val pref = fragment.pref(key)
            assertTrue(key, pref.isVisible)
            val title = pref.title as Spanned
            // The color is the only mark: no other span, no text added.
            assertEquals(key, listOf(ForegroundColorSpan::class.java), title.getSpans(0, title.length, Any::class.java).map { it.javaClass })
            assertEquals(key, title.toString().trim(), title.toString())
            val color = title.getSpans(0, title.length, ForegroundColorSpan::class.java).single().foregroundColor
            // The tertiary color, muted.
            assertEquals(tertiary and 0xFFFFFF, color and 0xFFFFFF)
            assertTrue(color ushr 24 < 0xFF)
        }
        assertEquals(context.getString(R.string.pref_theme), fragment.pref("pref_theme").title.toString())
        fragment.pref("pref_keep_simple").performClick()
        for (key in advanced) assertFalse(key, fragment.pref(key).isVisible)
    }

    @Test
    fun sectionsFoldAndStayFolded() {
        val (controller, fragment) = open()
        val reader = fragment.pref("section_reader") as CollapsibleCategory
        assertFalse(reader.collapsed)
        reader.performClick()
        assertTrue(reader.collapsed)
        assertFalse(fragment.pref("pref_fullscreen").isVisible)
        assertTrue(fragment.pref("pref_theme").isVisible)
        assertEquals(setOf("section_reader"), Prefs(context).collapsedSettings)
        controller.pause().stop().destroy()

        val (_, again) = open()
        val folded = again.pref("section_reader") as CollapsibleCategory
        assertTrue(folded.collapsed)
        assertFalse(again.pref("pref_fullscreen").isVisible)
        // Unfolded, advanced settings stay hidden while Keep it simple is on.
        folded.performClick()
        assertTrue(again.pref("pref_fullscreen").isVisible)
        assertFalse(again.pref("pref_scale_pages").isVisible)
        assertEquals(emptySet<String>(), Prefs(context).collapsedSettings)
    }

    @Test
    fun generalStartsExpandedFoldsAndStaysFolded() {
        val (controller, fragment) = open()
        val general = fragment.pref("section_general") as CollapsibleCategory
        assertFalse(general.collapsed)
        assertTrue(fragment.pref("pref_theme").isVisible)
        general.performClick()
        assertTrue(general.collapsed)
        assertFalse(fragment.pref("pref_theme").isVisible)
        assertFalse(fragment.pref("pref_locale").isVisible)
        assertFalse(fragment.pref("pref_keep_simple").isVisible)
        assertTrue(fragment.pref("pref_fullscreen").isVisible)
        assertEquals(setOf("section_general"), Prefs(context).collapsedSettings)
        controller.pause().stop().destroy()

        val (_, again) = open()
        val folded = again.pref("section_general") as CollapsibleCategory
        assertTrue(folded.collapsed)
        assertFalse(again.pref("pref_theme").isVisible)
        folded.performClick()
        assertTrue(again.pref("pref_theme").isVisible)
        // Unfolded, its advanced setting stays hidden while Keep it simple is on.
        assertFalse(again.pref("pref_name_charset").isVisible)
        assertEquals(emptySet<String>(), Prefs(context).collapsedSettings)
    }
}
