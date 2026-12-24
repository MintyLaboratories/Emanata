package minty.emanata.ui

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.os.PowerManager
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceGroupAdapter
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
import org.junit.Assert.assertSame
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

    /** Every advanced setting, in the order of its section. */
    private val advanced = listOf(
        "pref_name_charset",
        "pref_fab_tap", "view_ring", "toolbar_buttons", "more_actions", "page_actions", "pref_fab_one", "pref_fab_many",
        "pref_prev_chapter_backs", "pref_detect_direction", "pref_filter", "pref_hide_scanner_tags", "pref_preload", "pref_linear_light",
        "pref_scale_pages", "pref_scale_zoom", "pref_scale_thumbs", "pref_ring_up", "pref_ring_down", "pref_sharpen", "pref_tall_threshold",
        "pref_join_spreads", "pref_inserted_pages", "pref_pair_variants", "pref_cover_fronts",
        "pref_ai_manga_artifacts", "pref_ai_manga_upscale_fallback", "pref_ai_descreen", "pref_ai_upscale_fallback", "pref_ai_sizes", "pref_ai_dot",
        "pref_double_tap_anywhere", "pref_fling",
        "pref_output_location", "pref_show_hidden", "pref_suggest_repack", "pref_crop_anchor", "pref_site_icons_ddg",
        "pref_network_timeout", "pref_similar_shares", "pref_metered_skip", "pref_metered_warn_mb", "pref_slow_skip",
        "pref_saver_covers", "pref_saver_read_ahead", "pref_saver_scans",
        "pref_recalibrate",
        "pref_forget_missing", "pref_clear_library", "pref_clear_favorites", "pref_clear_history", "pref_clear_bookmarks", "pref_reset"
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
        assertEquals(advanced, all(fragment.preferenceScreen).filter(AdvancedSettings::isAdvanced).map { it.key })
    }

    /** A summary that names a setting not on screen sends its reader looking for it. */
    @Test
    fun underKeepItSimpleNoSummaryNamesAHiddenSetting() {
        val (_, fragment) = open()
        val hidden = advanced.map { fragment.pref(it).title.toString() }
        for (pref in all(fragment.preferenceScreen).filter { it.isVisible }) {
            val summary = pref.summary?.toString().orEmpty()
            assertEquals(pref.key, emptyList<String>(), hidden.filter { summary.contains(it, ignoreCase = true) })
        }
    }

    @Test
    fun aSectionOfAdvancedSettingsAloneShowsNoHeaderUnderKeepItSimple() {
        val (_, fragment) = open()
        val performance = fragment.pref("section_performance") as CollapsibleCategory
        fun rows() = (fragment.listView.adapter as PreferenceGroupAdapter).let { a -> (0 until a.itemCount).map { a.getItem(it)!!.key } }
        fun idle() = shadowOf(Looper.getMainLooper()).idle()
        assertFalse(performance.isVisible)
        assertFalse("section_performance" in rows())
        // Every header shown has settings under it.
        val shown = SettingsFolds.sections(fragment.preferenceScreen).filter { it.isVisible }
        assertEquals(SettingsFolds.sections(fragment.preferenceScreen).size - 1, shown.size)
        for (s in shown) assertTrue(s.key, (0 until s.preferenceCount).any { s.getPreference(it).isVisible })
        // Folded, a header stays; the hidden one doesn't count as left expanded.
        for (s in shown) s.performClick()
        idle()
        assertTrue(shown.all { it.isVisible })
        assertFalse(SettingsFolds.anyExpanded(fragment.preferenceScreen))
        for (s in shown) s.performClick()

        fragment.pref("pref_keep_simple").performClick()
        idle()
        assertTrue(performance.isVisible)
        assertEquals("pref_recalibrate", rows()[rows().indexOf("section_performance") + 1])
        // Folded, it stays too.
        performance.performClick()
        assertTrue(performance.isVisible)
        assertFalse(fragment.pref("pref_recalibrate").isVisible)
    }

    @Test
    fun screenFollowsReaderAndDataHoldsHarmlessActionsFirst() {
        val (_, fragment) = open()
        fun keys(section: String) = (fragment.pref(section) as CollapsibleCategory).let { s -> (0 until s.preferenceCount).map { s.getPreference(it).key } }
        val sections = SettingsFolds.sections(fragment.preferenceScreen).map { it.key }
        assertEquals(sections.indexOf("section_reader") + 1, sections.indexOf("section_screen"))
        assertEquals(
            listOf(
                "pref_screen_brightness", "pref_brightness_gesture", "pref_fullscreen", "pref_keep_screen_on", "pref_surround",
                "heading_adjustments", "pref_adjust_brightness", "pref_adjust_contrast", "pref_adjust_saturation"
            ),
            keys("section_screen")
        )
        assertEquals(
            listOf(
                "heading_page_grouping", "pref_spreads", "pref_two_page_mode", "pref_wide_pages", "pref_cover_alone",
                "pref_join_spreads", "pref_inserted_pages", "pref_pair_variants", "pref_cover_fronts"
            ),
            keys("section_reader").dropWhile { it != "heading_page_grouping" }
        )
        assertEquals(
            listOf(
                "pref_stats", "pref_clear_cache", "pref_backup", "pref_restore", "pref_forget_missing",
                "pref_clear_library", "pref_clear_favorites", "pref_clear_history", "pref_clear_bookmarks", "pref_reset"
            ),
            keys("section_data")
        )
    }

    @Test
    fun aHeadingShowsWhileAnySettingUnderItDoes() {
        val (_, fragment) = open()
        val heading = fragment.pref("heading_page_grouping")
        assertTrue(heading.isVisible)
        assertSame(heading, SettingsHeading.over(fragment.pref("pref_cover_fronts")))
        assertEquals(null, SettingsHeading.over(fragment.pref("pref_fit")))
        val reader = fragment.pref("section_reader")
        reader.performClick()
        assertFalse(heading.isVisible)
        reader.performClick()
        assertTrue(heading.isVisible)
        // With advanced settings alone under it, it goes under Keep it simple, and comes back with the one a search opens.
        for (key in listOf("pref_spreads", "pref_two_page_mode", "pref_wide_pages", "pref_cover_alone")) fragment.pref(key).extras.putBoolean(AdvancedSettings.EXTRA, true)
        AdvancedSettings.apply(fragment.preferenceScreen, true)
        assertFalse(heading.isVisible)
        assertTrue(reader.isVisible)
        AdvancedSettings.apply(fragment.preferenceScreen, true, setOf(fragment.pref("pref_spreads")))
        assertTrue(heading.isVisible)
        assertTrue(fragment.pref("pref_spreads").isVisible)
        assertFalse(fragment.pref("pref_two_page_mode").isVisible)
        // So does the heading itself, found by its own name.
        AdvancedSettings.apply(fragment.preferenceScreen, true, setOf(heading))
        assertTrue(heading.isVisible)
        assertFalse(fragment.pref("pref_spreads").isVisible)
        AdvancedSettings.apply(fragment.preferenceScreen, false)
        assertTrue(heading.isVisible)
    }

    @Test
    fun headingsAreHeadingsForAScreenReader() {
        val (_, fragment) = open()
        val list = fragment.listView
        val adapter = list.adapter as PreferenceGroupAdapter
        val headings = (0 until adapter.itemCount).filter { adapter.getItem(it) is SettingsHeading }
        assertEquals(listOf("heading_page_grouping", "heading_adjustments", "ai_chain_manga", "ai_chain_other"), headings.map { adapter.getItem(it)!!.key })
        for (i in headings) {
            val holder = adapter.onCreateViewHolder(list, adapter.getItemViewType(i))
            adapter.onBindViewHolder(holder, i)
            val title = holder.itemView.findViewById<android.widget.TextView>(android.R.id.title)
            assertEquals(adapter.getItem(i)!!.title.toString(), title.text.toString())
            assertTrue(title.isAccessibilityHeading)
            assertFalse("no button", holder.itemView.isClickable)
        }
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
        assertFalse(fragment.pref("pref_fit").isVisible)
        assertTrue(fragment.pref("pref_theme").isVisible)
        assertEquals(setOf("section_reader"), Prefs(context).collapsedSettings)
        controller.pause().stop().destroy()

        val (_, again) = open()
        val folded = again.pref("section_reader") as CollapsibleCategory
        assertTrue(folded.collapsed)
        assertFalse(again.pref("pref_fit").isVisible)
        // Unfolded, advanced settings stay hidden while Keep it simple is on.
        folded.performClick()
        assertTrue(again.pref("pref_fit").isVisible)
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

    @Test
    fun theBatterySaverRowFollowsItWithEveryChoiceOff() {
        Prefs(context).apply {
            saverCovers = false
            saverReadAhead = false
            saverScans = false
            saverAi = false
        }
        val (_, fragment) = open()
        fun saver(on: Boolean): String {
            shadowOf(context.getSystemService(PowerManager::class.java)).setIsPowerSaveMode(on)
            context.sendBroadcast(Intent(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED))
            shadowOf(Looper.getMainLooper()).idle()
            return fragment.pref("battery_saver_state").summary.toString()
        }
        assertEquals(context.getString(R.string.battery_saver_on), saver(true))
        assertEquals(context.getString(R.string.battery_saver_off), saver(false))
    }
}
