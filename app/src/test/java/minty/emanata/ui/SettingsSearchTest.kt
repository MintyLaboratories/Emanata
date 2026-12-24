package minty.emanata.ui

import android.app.Application
import android.content.Context
import android.os.Looper
import android.view.View
import androidx.appcompat.widget.SearchView
import androidx.preference.Preference
import androidx.preference.PreferenceGroup
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.appbar.MaterialToolbar
import minty.emanata.R
import minty.emanata.ai.ChainKind
import minty.emanata.data.Prefs
import minty.emanata.data.WidePages
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
import java.util.concurrent.TimeUnit

/** Settings search finds settings by title or summary and opens them; one button collapses or expands every section. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsSearchTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext<Application>()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        context.getSharedPreferences("ui", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun open(): Pair<ActivityController<SettingsActivity>, SettingsFragment> {
        val controller = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        idle()
        val fragment = controller.get().supportFragmentManager.findFragmentById(R.id.settings_container) as SettingsFragment
        return controller to fragment
    }

    private fun SettingsActivity.item(id: Int) = findViewById<MaterialToolbar>(R.id.settings_toolbar).menu.findItem(id)

    private fun SettingsFragment.pref(key: String) = findPreference<Preference>(key)!!

    /** Opens the search and types [text]. */
    private fun search(activity: SettingsActivity, text: String) {
        val item = activity.item(R.id.settings_search)
        item.expandActionView()
        idle()
        (item.actionView as SearchView).setQuery(text, false)
        idle()
    }

    private fun resultsList(fragment: SettingsFragment) = fragment.requireView().findViewById<RecyclerView>(R.id.settings_results_list)

    @Test
    fun findsATitleWhateverTheCaseAndShowsItsSection() {
        val (controller, fragment) = open()
        search(controller.get(), "KEEP THE SCREEN")
        // The title match first; a summary holding every word follows.
        val found = fragment.shownResults().first()
        assertEquals("pref_keep_screen_on", found.key)
        assertEquals(context.getString(R.string.pref_cat_screen), found.place)
        assertEquals(View.VISIBLE, fragment.requireView().findViewById<View>(R.id.settings_results).visibility)
        val list = resultsList(fragment)
        list.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY))
        list.layout(0, 0, 1080, 1920)
        val row = list.getChildAt(0)
        assertEquals(context.getString(R.string.pref_keep_on), row.findViewById<android.widget.TextView>(R.id.setting_result_title).text.toString())
        assertEquals(context.getString(R.string.pref_cat_screen), row.findViewById<android.widget.TextView>(R.id.setting_result_place).text.toString())
    }

    @Test
    fun findsThePaceWarningInImageProcessingNotAdvanced() {
        val (controller, fragment) = open()
        assertTrue("shown under Keep it simple", fragment.pref("pref_ai_pace_warn").isVisible)
        search(controller.get(), "keep up")
        val found = fragment.shownResults().single { it.key == "pref_ai_pace_warn" }
        assertEquals(context.getString(R.string.pref_cat_ai), found.place)
        assertFalse(found.advanced)
    }

    @Test
    fun findsASummary() {
        val (controller, fragment) = open()
        search(controller.get(), "gliding")
        assertEquals(listOf("pref_fling"), fragment.shownResults().map { it.key })
    }

    @Test
    fun findsAListByAnOptionNotChosen() {
        Prefs(context).widePages = WidePages.NOTHING
        val (controller, fragment) = open()
        search(controller.get(), "rotate")
        assertTrue(fragment.shownResults().map { it.key }.toString(), fragment.shownResults().any { it.key == "pref_wide_pages" })
        search(controller.get(), "orientation")
        assertTrue(fragment.shownResults().any { it.key == "pref_wide_pages" })
    }

    @Test
    fun theEmbedChoiceIsNoSetting() {
        val (controller, fragment) = open()
        assertNull(fragment.findPreference<Preference>("pref_embed_metadata"))
        search(controller.get(), "embed metadata")
        assertTrue(fragment.shownResults().map { it.key }.toString(), fragment.shownResults().none { it.key == "pref_embed_metadata" })
    }

    @Test
    fun saysWhenNothingMatches() {
        val (controller, fragment) = open()
        search(controller.get(), "zzqx")
        assertTrue(fragment.shownResults().isEmpty())
        assertEquals(View.VISIBLE, fragment.requireView().findViewById<View>(R.id.settings_results_empty).visibility)
    }

    @Test
    fun anAdvancedSettingIsFoundUnderKeepItSimpleAndOpensWithoutTurningAnythingOn() {
        val (controller, fragment) = open()
        assertTrue(Prefs(context).keepSimple)
        assertFalse(fragment.pref("pref_sharpen").isVisible)
        search(controller.get(), "rcas")
        val found = fragment.shownResults().single()
        assertEquals("pref_sharpen", found.key)
        assertTrue(found.advanced)
        assertEquals(context.getString(R.string.pref_sharpen), found.title.toString())

        val list = resultsList(fragment)
        list.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY))
        list.layout(0, 0, 1080, 1920)
        list.getChildAt(0).performClick()
        idle()
        assertFalse(controller.get().item(R.id.settings_search).isActionViewExpanded)
        assertTrue(fragment.pref("pref_sharpen").isVisible)
        assertTrue(Prefs(context).keepSimple)
        // Other advanced settings stay hidden.
        assertFalse(fragment.pref("pref_scale_pages").isVisible)
        assertEquals("pref_sharpen", fragment.flashing)
    }

    @Test
    fun anAiStepIsPlacedUnderItsChain() {
        val (controller, fragment) = open()
        Prefs(context).keepSimple = false
        search(controller.get(), context.getString(R.string.pref_ai_artifacts))
        val places = fragment.shownResults().filter { it.key == "pref_ai_artifacts" || it.key == "pref_ai_manga_artifacts" }.associate { it.key to it.place }
        val ai = context.getString(R.string.pref_cat_ai)
        assertEquals(ai + SettingsSearch.PLACE_SEPARATOR + context.getString(R.string.ai_chain_manga), places["pref_ai_manga_artifacts"])
        assertEquals(ai + SettingsSearch.PLACE_SEPARATOR + context.getString(R.string.ai_chain_other), places["pref_ai_artifacts"])
    }

    @Test
    fun theQuickFiltersAreFoundByNameUnderBothChains() {
        val (controller, fragment) = open()
        for (name in listOf("Emanata Quick Manga", "quick smooth")) {
            search(controller.get(), name)
            val keys = fragment.shownResults().map { it.key }
            assertTrue("$name: $keys", keys.containsAll(listOf("pref_ai_artifacts", "pref_ai_manga_artifacts")))
        }
    }

    @Test
    fun theFallbackUpscalersAreFoundByTheirPurposeUnderTheirChains() {
        val (controller, fragment) = open()
        Prefs(context).keepSimple = false
        search(controller.get(), "large pages")
        val places = fragment.shownResults().filter { it.key.endsWith("_fallback") }.associate { it.key to it.place }
        val ai = context.getString(R.string.pref_cat_ai)
        assertEquals(ai + SettingsSearch.PLACE_SEPARATOR + context.getString(R.string.ai_chain_manga), places[Prefs.fallbackKey(ChainKind.MANGA)])
        assertEquals(ai + SettingsSearch.PLACE_SEPARATOR + context.getString(R.string.ai_chain_other), places[Prefs.fallbackKey(ChainKind.OTHER)])
        // By its summary too.
        search(controller.get(), "never reduced")
        assertTrue(fragment.shownResults().any { it.key == Prefs.fallbackKey() })
    }

    @Test
    fun openingAResultExpandsItsSectionScrollsAndTintsBriefly() {
        val (controller, fragment) = open()
        (fragment.pref("section_network") as CollapsibleCategory).performClick()
        assertFalse(fragment.pref("pref_similar_shares").isVisible)
        fragment.reveal("pref_similar_shares")
        idle()
        assertFalse((fragment.pref("section_network") as CollapsibleCategory).collapsed)
        assertFalse("section_network" in Prefs(context).collapsedSettings)
        assertTrue(fragment.pref("pref_similar_shares").isVisible)
        assertEquals("pref_similar_shares", fragment.flashing)
        shadowOf(Looper.getMainLooper()).idleFor(SettingFlash.HOLD_MS + SettingFlash.FADE_MS + 100, TimeUnit.MILLISECONDS)
        assertNull(fragment.flashing)
        controller.pause()
    }

    @Test
    fun aSettingAloneInAHiddenSectionIsFoundAndOpensWithItsHeader() {
        val (controller, fragment) = open()
        val section = fragment.pref("section_performance") as CollapsibleCategory
        assertFalse(section.isVisible)
        search(controller.get(), "recalibrate")
        val found = fragment.shownResults().first()
        assertEquals("pref_recalibrate", found.key)
        assertEquals(context.getString(R.string.pref_cat_performance), found.place)
        fragment.reveal(found.key)
        idle()
        assertTrue(section.isVisible)
        assertTrue(fragment.pref("pref_recalibrate").isVisible)
        assertTrue(Prefs(context).keepSimple)
        // Folded before Keep it simple hid it, it unfolds.
        SettingsFolds.setAll(fragment.preferenceScreen, true)
        AdvancedSettings.apply(fragment.preferenceScreen, true)
        fragment.reveal(found.key)
        assertFalse(section.collapsed)
        assertTrue(section.isVisible && fragment.pref("pref_recalibrate").isVisible)
        controller.pause()
    }

    @Test
    fun anOpenedResultStaysThroughFoldingUntilKeepItSimpleChanges() {
        val (controller, fragment) = open()
        val section = fragment.pref("section_performance") as CollapsibleCategory
        val row = fragment.pref("pref_recalibrate")
        fragment.reveal(row.key)
        section.performClick()
        assertTrue("its header stays to unfold it", section.isVisible && section.collapsed)
        assertFalse(row.isVisible)
        section.performClick()
        assertTrue(section.isVisible && row.isVisible)
        // Nor do other sections, folded alone or all at once, take it away.
        (fragment.pref("section_reader") as CollapsibleCategory).performClick()
        assertTrue(row.isVisible)
        fragment.foldAll(true)
        assertTrue(section.isVisible)
        fragment.foldAll(false)
        assertTrue(row.isVisible)
        // Another result opened leaves it.
        fragment.reveal("pref_name_charset")
        assertTrue(row.isVisible && fragment.pref("pref_name_charset").isVisible)
        repeat(2) { fragment.pref("pref_keep_simple").performClick() }
        idle()
        assertFalse(section.isVisible)
        assertFalse(fragment.pref("pref_name_charset").isVisible)
        controller.pause()
    }

    @Test
    fun anOpenedResultStaysAsTheScreenTurns() {
        val (controller, fragment) = open()
        fragment.reveal("pref_name_charset")
        fragment.reveal("pref_recalibrate")
        controller.recreate()
        idle()
        val again = controller.get().supportFragmentManager.findFragmentById(R.id.settings_container) as SettingsFragment
        assertTrue(again.pref("pref_name_charset").isVisible)
        assertTrue(again.pref("section_performance").isVisible && again.pref("pref_recalibrate").isVisible)
        assertFalse("others stay hidden", again.pref("pref_linear_light").isVisible)
        repeat(2) { again.pref("pref_keep_simple").performClick() }
        idle()
        assertFalse(again.pref("pref_name_charset").isVisible)
        controller.pause()
    }

    @Test
    fun aResultOpenedWithAdvancedSettingsShownHidesOnceAResetHidesThem() {
        Prefs(context).keepSimple = false
        val (controller, fragment) = open()
        fragment.reveal("pref_name_charset")
        // As Reset all settings does.
        Prefs(context).reset()
        controller.recreate()
        idle()
        val again = controller.get().supportFragmentManager.findFragmentById(R.id.settings_container) as SettingsFragment
        assertFalse(again.pref("pref_name_charset").isVisible)
        controller.pause()
    }

    @Test
    fun aSettingUnderAHeadingIsPlacedThereAndTheHeadingIsFound() {
        val (controller, fragment) = open()
        fun place(key: String) = fragment.shownResults().single { it.key == key }.place
        search(controller.get(), context.getString(R.string.adjust_contrast))
        assertEquals("Screen › Default adjustments", place("pref_adjust_contrast"))
        search(controller.get(), context.getString(R.string.pref_surround))
        assertEquals("Screen", place("pref_surround"))
        // Advanced ones too.
        search(controller.get(), context.getString(R.string.pref_pair_variants))
        assertEquals("Reader › Page grouping", place("pref_pair_variants"))
        search(controller.get(), "page grouping")
        assertEquals("Reader", place("heading_page_grouping"))
        // After the second chain's steps come settings of both.
        search(controller.get(), context.getString(R.string.pref_ai_suggest))
        assertEquals("Image processing", place("pref_ai_suggest"))
    }

    @Test
    fun clearingTheStatisticsIsFoundByTheirRow() {
        val (controller, fragment) = open()
        search(controller.get(), "clear statistics")
        assertEquals("pref_stats", fragment.shownResults().first().key)
    }

    @Test
    fun aSettingInAFoldedGeneralIsFoundAndOpened() {
        val (controller, fragment) = open()
        (fragment.pref("section_general") as CollapsibleCategory).performClick()
        idle()
        assertFalse(fragment.pref("pref_locale").isVisible)
        search(controller.get(), "language")
        val found = fragment.shownResults().first()
        assertEquals("pref_locale", found.key)
        assertEquals(context.getString(R.string.pref_cat_general), found.place)
        fragment.reveal(found.key)
        idle()
        assertFalse((fragment.pref("section_general") as CollapsibleCategory).collapsed)
        assertFalse("section_general" in Prefs(context).collapsedSettings)
        assertTrue(fragment.pref("pref_locale").isVisible)
        assertTrue(fragment.pref("pref_theme").isVisible)
        assertEquals("pref_locale", fragment.flashing)
        controller.pause()
    }

    @Test
    fun openingASettingNearTheEndScrollsToIt() {
        val (_, fragment) = open()
        (fragment.pref("section_data") as CollapsibleCategory).performClick()
        idle()
        val list = fragment.listView
        fun lay() {
            list.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY))
            list.layout(0, 0, 1080, 800)
        }
        lay()
        fragment.reveal("pref_reset")
        lay()
        idle()
        lay()
        val position = (list.adapter as PreferenceGroup.PreferencePositionCallback).getPreferenceAdapterPosition("pref_reset")
        assertTrue(position > 0)
        val row = list.layoutManager!!.findViewByPosition(position)
        assertNotNull(row)
        assertTrue(row!!.bottom > 0 && row.top < list.height)
    }

    @Test
    fun closingTheSearchHidesTheResults() {
        val (controller, fragment) = open()
        search(controller.get(), "gap")
        assertTrue(fragment.shownResults().isNotEmpty())
        controller.get().item(R.id.settings_search).collapseActionView()
        idle()
        assertTrue(fragment.shownResults().isEmpty())
        assertEquals(View.GONE, fragment.requireView().findViewById<View>(R.id.settings_results).visibility)
    }

    @Test
    fun theResultsHideTheSettingsUnderThemFromAccessibility() {
        val (controller, fragment) = open()
        search(controller.get(), "gap")
        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS, fragment.listView.importantForAccessibility)
        (controller.get().item(R.id.settings_search).actionView as SearchView).setQuery("", false)
        idle()
        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO, fragment.listView.importantForAccessibility)
        search(controller.get(), "gap")
        controller.get().item(R.id.settings_search).collapseActionView()
        idle()
        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO, fragment.listView.importantForAccessibility)
    }

    @Test
    fun theButtonCollapsesAllWhileAnySectionIsExpandedElseExpandsAll() {
        val (controller, fragment) = open()
        val activity = controller.get()
        assertEquals(context.getString(R.string.settings_collapse_all), activity.item(R.id.settings_fold_all).title.toString())
        // One section collapsed, others expanded: still Collapse all.
        (fragment.pref("section_reader") as CollapsibleCategory).performClick()
        idle()
        assertEquals(context.getString(R.string.settings_collapse_all), activity.item(R.id.settings_fold_all).title.toString())

        assertTrue(shadowOf(activity).clickMenuItem(R.id.settings_fold_all))
        idle()
        val sections = SettingsFolds.sections(fragment.preferenceScreen)
        assertTrue(sections.size > 3)
        assertTrue(sections.all { it.collapsed })
        assertEquals(sections.map { it.key }.toSet(), Prefs(context).collapsedSettings)
        assertFalse(fragment.pref("pref_fullscreen").isVisible)
        assertFalse(fragment.pref("pref_similar_shares").isVisible)
        // General folds too.
        assertTrue("section_general" in Prefs(context).collapsedSettings)
        assertFalse(fragment.pref("pref_theme").isVisible)
        assertEquals(context.getString(R.string.settings_expand_all), activity.item(R.id.settings_fold_all).title.toString())

        // Expanding one by hand makes it Collapse all again.
        (fragment.pref("section_network") as CollapsibleCategory).performClick()
        idle()
        assertEquals(context.getString(R.string.settings_collapse_all), activity.item(R.id.settings_fold_all).title.toString())
        (fragment.pref("section_network") as CollapsibleCategory).performClick()
        idle()

        assertTrue(shadowOf(activity).clickMenuItem(R.id.settings_fold_all))
        idle()
        assertTrue(sections.none { it.collapsed })
        assertEquals(emptySet<String>(), Prefs(context).collapsedSettings)
        assertTrue(fragment.pref("pref_fullscreen").isVisible)
        // Advanced settings stay hidden under Keep it simple.
        assertFalse(fragment.pref("pref_scale_pages").isVisible)
        assertEquals(context.getString(R.string.settings_collapse_all), activity.item(R.id.settings_fold_all).title.toString())
    }

    @Test
    fun theButtonStepsAsideWhileSearching() {
        val (controller, _) = open()
        val activity = controller.get()
        search(activity, "page")
        assertFalse(activity.item(R.id.settings_fold_all).isVisible)
        activity.item(R.id.settings_search).collapseActionView()
        idle()
        assertTrue(activity.item(R.id.settings_fold_all).isVisible)
    }

    @Test
    fun foldingASectionLeavesTheOpenSearchFieldAlone() {
        val (controller, fragment) = open()
        val activity = controller.get()
        val item = activity.item(R.id.settings_search)
        item.expandActionView()
        idle()
        val field = item.actionView
        (fragment.pref("section_network") as CollapsibleCategory).performClick()
        idle()
        assertSame(field, activity.item(R.id.settings_search).actionView)
        assertTrue(activity.item(R.id.settings_search).isActionViewExpanded)
        assertFalse(activity.item(R.id.settings_fold_all).isVisible)
    }

    @Test
    fun theSearchSurvivesTheScreenBeingMadeAgain() {
        val (controller, _) = open()
        search(controller.get(), "gliding")
        controller.recreate()
        idle()
        val fragment = controller.get().supportFragmentManager.findFragmentById(R.id.settings_container) as SettingsFragment
        assertTrue(controller.get().item(R.id.settings_search).isActionViewExpanded)
        assertEquals(listOf("pref_fling"), fragment.shownResults().map { it.key })
    }

    @Test
    fun turningTheScreenBringsNoKeyboardOverTheResults() {
        for (typing in listOf(false, true)) {
            val (controller, _) = open()
            search(controller.get(), "gliding")
            fun field() = controller.get().item(R.id.settings_search).actionView as SearchView
            assertTrue(field().hasFocus())
            // The keyboard's search key closes it.
            if (!typing) field().setQuery("gliding", true)
            assertEquals(typing, field().hasFocus())
            controller.recreate()
            idle()
            assertEquals("after a turn", typing, field().hasFocus())
            controller.get().invalidateMenu()
            idle()
            assertEquals("after a new toolbar", typing, field().hasFocus())
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun theSearchSurvivesLeavingTheAppAndComingBack() {
        val (controller, fragment) = open()
        search(controller.get(), "gliding")
        controller.pause()
        idle()
        controller.stop()
        idle()
        controller.restart().resume()
        idle()
        assertTrue(controller.get().item(R.id.settings_search).isActionViewExpanded)
        assertEquals(listOf("pref_fling"), fragment.shownResults().map { it.key })
    }

    @Test
    fun theSearchSurvivesTheToolbarBeingMadeAgain() {
        val (controller, fragment) = open()
        val activity = controller.get()
        search(activity, "gliding")
        activity.invalidateMenu()
        idle()
        val item = activity.item(R.id.settings_search)
        assertTrue(item.isActionViewExpanded)
        assertEquals("gliding", (item.actionView as SearchView).query.toString())
        assertEquals(listOf("pref_fling"), fragment.shownResults().map { it.key })
    }
}
