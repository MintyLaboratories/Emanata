package minty.emanata.ui

import android.app.Application
import android.content.Context
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.widget.CheckBox
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import minty.emanata.R
import minty.emanata.data.DropChoice
import minty.emanata.data.DropDoes
import minty.emanata.data.Library
import minty.emanata.data.Prefs
import minty.emanata.data.SearchOpen
import minty.emanata.data.SearchSite
import minty.emanata.data.SearchSites
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/** Settings › Search sites: found by search, toggled, added, edited and deleted through its dialogs. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsSearchSitesTest {

    private lateinit var context: Context
    private lateinit var prefs: Prefs

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext<Application>()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        prefs = Prefs(context)
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun settings(): PreferenceFragmentCompat {
        val activity = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
        idle()
        return activity.supportFragmentManager.findFragmentById(R.id.settings_container) as PreferenceFragmentCompat
    }

    /** The setting's dialog, opened by tapping its row. */
    private fun open(fragment: PreferenceFragmentCompat): AlertDialog {
        fragment.findPreference<Preference>("search_sites")!!.performClick()
        idle()
        return ShadowDialog.getLatestDialog() as AlertDialog
    }

    private fun AlertDialog.rows(): RecyclerView = findViewById<RecyclerView>(R.id.search_sites_list)!!.apply {
        measure(0, 0)
        layout(0, 0, 800, 4000)
    }

    /** The sites' rows, after the one with the message. */
    private fun RecyclerView.sites() = (adapter as ConcatAdapter).adapters.last() as SearchSitesDialog.Rows

    private fun RecyclerView.site(at: Int) = findViewHolderForAdapterPosition(at + 1)

    private fun AlertDialog.fill(name: String, url: String) {
        findViewById<TextInputEditText>(R.id.search_site_name_input)!!.setText(name)
        findViewById<TextInputEditText>(R.id.search_site_url_input)!!.setText(url)
        getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
    }

    @Test
    fun settingsSearchFindsIt() {
        val entries = SettingsSearch.index(settings().preferenceScreen)
        assertEquals("search_sites", SettingsSearch.find(entries, "search sites").first().key)
    }

    @Test
    fun settingsSearchFindsWhereResultsOpenAndDuckDuckGosIcons() {
        val fragment = settings()
        val entries = SettingsSearch.index(fragment.preferenceScreen)
        assertEquals("pref_search_open", SettingsSearch.find(entries, "open search results").first().key)
        assertEquals("pref_search_open", SettingsSearch.find(entries, "browser app").first().key)
        assertEquals("pref_site_icons_ddg", SettingsSearch.find(entries, "site icons").first().key)
        assertEquals(context.getString(R.string.search_open_overlay), fragment.findPreference<Preference>("pref_search_open")!!.summary.toString())
        assertFalse(fragment.findPreference<androidx.preference.TwoStatePreference>("pref_site_icons_ddg")!!.isChecked)
        assertEquals(SearchOpen.OVERLAY, prefs.searchOpen)
        assertFalse(prefs.siteIconsDdg)
        val open = fragment.findPreference<androidx.preference.ListPreference>("pref_search_open")!!
        open.value = "browser"
        assertEquals(SearchOpen.BROWSER, prefs.searchOpen)
    }

    @Test
    fun settingsSearchFindsItByAnEnabledSitesName() {
        prefs.searchSites = SearchSites(listOf(SearchSite("Zorblax", "https://z.example/{q}"), SearchSite("Quuxly", "https://q.example/{q}", enabled = false)))
        val entries = SettingsSearch.index(settings().preferenceScreen)
        assertEquals(listOf("search_sites"), SettingsSearch.find(entries, "zorblax").map { it.key })
        assertTrue(SettingsSearch.find(entries, "quuxly").isEmpty())
    }

    @Test
    fun theSummaryNamesTheEnabledSitesAndACheckboxTurnsOneOff() {
        val fragment = settings()
        val pref = fragment.findPreference<Preference>("search_sites")!!
        assertEquals(SearchSites.PRESETS.enabled.joinToString(", ") { it.name }, pref.summary.toString())
        val dialog = open(fragment)
        val list = dialog.rows()
        assertEquals(SearchSites.PRESETS.all.size, list.sites().itemCount)
        list.site(0)!!.itemView.findViewById<CheckBox>(R.id.search_site_on).performClick()
        assertFalse(prefs.searchSites.all[0].enabled)
        assertEquals(SearchSites.PRESETS.all.size, prefs.searchSites.all.size)
        dialog.dismiss()
        idle()
        assertEquals(SearchSites.PRESETS.enabled.drop(1).joinToString(", ") { it.name }, pref.summary.toString())
    }

    @Test
    fun draggingASiteDownStoresTheNewOrderAndTheRowsFollow() {
        prefs.searchSites = SearchSites(listOf(SearchSite("A", "https://a.example/{q}"), SearchSite("B", "https://b.example/{q}"), SearchSite("C", "https://c.example/{q}")))
        val fragment = settings()
        val dialog = open(fragment)
        val list = dialog.rows()
        val rows = list.sites()
        // A drag past two rows moves one step at a time.
        rows.move(0, 1)
        rows.move(1, 2)
        assertEquals(listOf("B", "C", "A"), prefs.searchSites.all.map { it.name })
        rows.move(2, 3)
        assertEquals(listOf("B", "C", "A"), prefs.searchSites.all.map { it.name })
        list.layout(0, 0, 800, 4000)
        assertEquals(listOf("B", "C", "A"), (0..2).map { list.site(it)!!.itemView.findViewById<TextView>(R.id.search_site_name).text.toString() })
        dialog.dismiss()
        idle()
        assertEquals("B, C, A", fragment.findPreference<Preference>("search_sites")!!.summary.toString())
    }

    @Test
    fun aScreenReaderMovesASiteByItsHandle() {
        prefs.searchSites = SearchSites(listOf(SearchSite("A", "https://a.example/{q}"), SearchSite("B", "https://b.example/{q}"), SearchSite("C", "https://c.example/{q}")))
        val dialog = open(settings())
        fun handle(at: Int) = dialog.rows().site(at)!!.itemView.findViewById<View>(R.id.search_site_handle)
        fun offered(at: Int) = handle(at).createAccessibilityNodeInfo().actionList.mapNotNull { it.label?.toString() }
        assertEquals(listOf(listOf("Move down"), listOf("Move up", "Move down"), listOf("Move up")), (0..2).map(::offered))
        assertTrue(handle(0).performAccessibilityAction(R.id.order_move_down, null))
        idle()
        assertEquals(listOf("B", "A", "C"), prefs.searchSites.all.map { it.name })
        assertTrue(handle(2).performAccessibilityAction(R.id.order_move_up, null))
        idle()
        assertEquals(listOf("B", "C", "A"), prefs.searchSites.all.map { it.name })
        assertFalse("no further than the end", handle(2).performAccessibilityAction(R.id.order_move_down, null))
        assertEquals(listOf("B", "C", "A"), prefs.searchSites.all.map { it.name })
    }

    @Test
    fun aKeyboardMovesASiteByItsFocusedHandle() {
        prefs.searchSites = SearchSites(listOf(SearchSite("A", "https://a.example/{q}"), SearchSite("B", "https://b.example/{q}")))
        val dialog = open(settings())
        fun handle(at: Int) = dialog.rows().site(at)!!.itemView.findViewById<View>(R.id.search_site_handle)
        fun press(at: Int, code: Int, meta: Int) = handle(at).dispatchKeyEvent(KeyEvent(0, 0, KeyEvent.ACTION_DOWN, code, 0, meta)).also { idle() }
        fun order() = prefs.searchSites.all.joinToString("") { it.name }
        assertTrue(handle(0).isFocusable)
        assertTrue(press(0, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.META_ALT_ON))
        assertEquals("BA", order())
        assertTrue(press(1, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.META_CTRL_ON))
        assertEquals("AB", order())
        press(0, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.META_ALT_ON)
        press(1, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.META_ALT_ON)
        assertEquals("no further than the ends", "AB", order())
        assertFalse("without Alt or Ctrl the focus moves", press(0, KeyEvent.KEYCODE_DPAD_DOWN, 0))
        assertEquals("AB", order())
    }

    @Test
    fun aBadSiteIsRefusedAndAGoodOneAddedAtTheEnd() {
        val dialog = open(settings())
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).performClick()
        idle()
        val form = ShadowDialog.getLatestDialog() as AlertDialog
        form.fill("Shop", "https://shop.example/search")
        assertTrue(form.isShowing)
        assertEquals(context.getString(R.string.search_site_no_query), form.findViewById<TextInputLayout>(R.id.search_site_url_layout)!!.error.toString())
        form.fill("Shop", "https://www.comics.org@shop.example/?q={q}")
        assertTrue(form.isShowing)
        assertEquals(context.getString(R.string.search_site_user_info), form.findViewById<TextInputLayout>(R.id.search_site_url_layout)!!.error.toString())
        form.fill("AniList", "https://shop.example/?q={q}")
        assertTrue(form.isShowing)
        assertEquals(context.getString(R.string.search_site_same_name), form.findViewById<TextInputLayout>(R.id.search_site_name_layout)!!.error.toString())
        form.fill("Shop", "https://shop.example/?q={q}")
        assertFalse(form.isShowing)
        assertEquals(SearchSite("Shop", "https://shop.example/?q={q}"), prefs.searchSites.all.last())
        assertTrue(dialog.isShowing)
        assertEquals(SearchSites.PRESETS.all.size + 1, dialog.rows().sites().itemCount)
    }

    @Test
    fun aStoredSiteThatCannotBeSearchedStaysListedWithItsProblemAndIsOfferedOnceFixed() {
        val bad = SearchSite("Old", "https://{q}.example/")
        prefs.searchSites = SearchSites(listOf(SearchSite("A", "https://a.example/{q}"), bad))
        assertEquals(listOf("A", "Old"), Prefs(context).searchSites.all.map { it.name })
        val fragment = settings()
        assertEquals("A", fragment.findPreference<Preference>("search_sites")!!.summary.toString())
        val dialog = open(fragment)
        assertEquals(2, dialog.rows().sites().itemCount)
        fun urlColor(at: Int) = dialog.rows().site(at)!!.itemView.findViewById<TextView>(R.id.search_site_url).currentTextColor
        assertNotEquals(urlColor(0), urlColor(1))
        dialog.rows().site(1)!!.itemView.findViewById<android.view.View>(R.id.search_site_text).performClick()
        idle()
        val form = ShadowDialog.getLatestDialog() as AlertDialog
        assertEquals(context.getString(R.string.search_site_not_web), form.findViewById<TextInputLayout>(R.id.search_site_url_layout)!!.error.toString())
        form.fill("Old", "https://old.example/?q={q}")
        assertEquals(listOf("A", "Old"), prefs.searchSites.enabled.map { it.name })
    }

    private fun AlertDialog.seriesOnly(): MaterialSwitch = findViewById(R.id.search_site_series_only)!!

    @Test
    fun theFormShowsAndStoresWhetherASiteListsSeriesOnly() {
        prefs.searchSites = SearchSites(listOf(SearchSite("A", "https://a.example/{q}"), SearchSite("S", "https://s.example/{q}", enabled = false, seriesOnly = true)))
        val dialog = open(settings())
        fun edit(at: Int): AlertDialog {
            dialog.rows().site(at)!!.itemView.findViewById<View>(R.id.search_site_text).performClick()
            idle()
            return ShadowDialog.getLatestDialog() as AlertDialog
        }
        // Another change keeps the mark, and the site's place and state.
        val marked = edit(1)
        assertTrue(marked.seriesOnly().isChecked)
        marked.fill("S2", "https://s.example/{q}")
        assertEquals(SearchSite("S2", "https://s.example/{q}", enabled = false, seriesOnly = true), prefs.searchSites.all[1])
        val plain = edit(0)
        assertFalse(plain.seriesOnly().isChecked)
        plain.seriesOnly().performClick()
        assertFalse("nothing is stored before Save", prefs.searchSites.all[0].seriesOnly)
        plain.fill("A", "https://a.example/{q}")
        assertEquals(SearchSite("A", "https://a.example/{q}", seriesOnly = true), prefs.searchSites.all[0])
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).performClick()
        idle()
        val new = ShadowDialog.getLatestDialog() as AlertDialog
        assertFalse(new.seriesOnly().isChecked)
        new.seriesOnly().performClick()
        new.fill("New", "https://new.example/{q}")
        assertEquals(SearchSite("New", "https://new.example/{q}", seriesOnly = true), prefs.searchSites.all.last())
    }

    @Test
    fun tappingASiteEditsItKeepingItsPlaceAndStateAndDeleteRemovesIt() {
        prefs.searchSites = SearchSites(listOf(SearchSite("A", "https://a.example/{q}"), SearchSite("B", "https://b.example/{q}", enabled = false)))
        val dialog = open(settings())
        dialog.rows().site(1)!!.itemView.findViewById<android.view.View>(R.id.search_site_text).performClick()
        idle()
        val form = ShadowDialog.getLatestDialog() as AlertDialog
        assertEquals("https://b.example/{q}", form.findViewById<TextInputEditText>(R.id.search_site_url_input)!!.text.toString())
        form.fill("B2", "https://b2.example/?s={q}")
        assertEquals(listOf(SearchSite("A", "https://a.example/{q}"), SearchSite("B2", "https://b2.example/?s={q}", enabled = false)), prefs.searchSites.all)

        dialog.rows().site(0)!!.itemView.findViewById<android.view.View>(R.id.search_site_text).performClick()
        idle()
        (ShadowDialog.getLatestDialog() as AlertDialog).getButton(AlertDialog.BUTTON_NEUTRAL).performClick()
        idle()
        assertEquals(listOf("B2"), prefs.searchSites.all.map { it.name })
        assertEquals(1, dialog.rows().sites().itemCount)
        assertNull(prefs.searchSites.enabled.firstOrNull())
    }

    @Test
    fun dropGoesOnWithASiteRenamedAndSaysWhichItSearches() {
        prefs.searchSites = SearchSites(listOf(SearchSite("A", "https://a.example/{q}"), SearchSite("B", "https://b.example/{q}")))
        prefs.dropChoice = DropChoice(DropDoes.MARK, search = true, site = "B")
        val library = Library(context)
        library.setFolderDrop("/shelf", DropChoice(DropDoes.DELETE, search = true, site = "b"))
        library.setFolderDrop("/other", DropChoice(DropDoes.MARK, search = true, site = "A"))
        val fragment = settings()
        fun drops() = fragment.findPreference<Preference>("drop_default")!!.summary.toString()
        assertTrue(drops(), drops().startsWith("Search B,"))
        val dialog = open(fragment)
        dialog.rows().site(1)!!.itemView.findViewById<View>(R.id.search_site_text).performClick()
        idle()
        (ShadowDialog.getLatestDialog() as AlertDialog).fill("Bee", "https://b.example/{q}")
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        assertEquals("Bee", prefs.dropChoice.siteIn(prefs.searchSites)?.name)
        assertEquals(DropChoice(DropDoes.DELETE, search = true, site = "Bee"), library.folderDrop("/shelf"))
        assertEquals("A", library.folderDrop("/other")?.site)
        assertTrue(drops(), drops().startsWith("Search Bee,"))
    }

    @Test
    fun theDropRowFollowsASiteTurnedOff() {
        prefs.searchSites = SearchSites(listOf(SearchSite("A", "https://a.example/{q}"), SearchSite("B", "https://b.example/{q}")))
        prefs.dropChoice = DropChoice(DropDoes.MARK, search = true, site = "B")
        val fragment = settings()
        val dialog = open(fragment)
        dialog.rows().site(1)!!.itemView.findViewById<android.widget.CheckBox>(R.id.search_site_on).performClick()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        val row = fragment.findPreference<Preference>("drop_default")!!.summary.toString()
        assertTrue(row, row.startsWith("Search A,"))
    }

    @Test
    fun turningTheDeviceKeepsWhatIsTypedInASitesForm() {
        prefs.searchSites = SearchSites(listOf(SearchSite("A", "https://a.example/{q}"), SearchSite("B", "https://b.example/{q}")))
        val controller = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        fun fragment() = controller.get().supportFragmentManager.findFragmentById(R.id.settings_container) as PreferenceFragmentCompat
        fun latest() = ShadowDialog.getLatestDialog() as AlertDialog
        fun AlertDialog.input(id: Int) = findViewById<TextInputEditText>(id)!!
        fun turn(): AlertDialog {
            val before = latest()
            controller.recreate()
            idle()
            assertFalse(before.isShowing)
            return latest().also { assertTrue(it !== before && it.isShowing) }
        }
        idle()
        open(fragment()).rows().site(1)!!.itemView.findViewById<View>(R.id.search_site_text).performClick()
        idle()
        latest().input(R.id.search_site_name_input).setText("Bee")
        latest().seriesOnly().performClick()
        val form = turn()
        assertEquals("Bee", form.input(R.id.search_site_name_input).text.toString())
        assertEquals("https://b.example/{q}", form.input(R.id.search_site_url_input).text.toString())
        form.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        assertEquals(listOf(SearchSite("A", "https://a.example/{q}"), SearchSite("Bee", "https://b.example/{q}", seriesOnly = true)), prefs.searchSites.all)

        // The list came back under the form; a new site's form comes back as one.
        val list = ShadowDialog.getShownDialogs().last { it.isShowing } as AlertDialog
        list.getButton(AlertDialog.BUTTON_NEUTRAL).performClick()
        idle()
        latest().input(R.id.search_site_name_input).setText("C")
        turn().fill("C", "https://c.example/{q}")
        assertEquals(listOf("A", "Bee", "C"), prefs.searchSites.all.map { it.name })
        ShadowDialog.getShownDialogs().last { it.isShowing }.dismiss()
        idle()
        assertEquals("A, Bee, C", fragment().findPreference<Preference>("search_sites")!!.summary.toString())
    }
}
