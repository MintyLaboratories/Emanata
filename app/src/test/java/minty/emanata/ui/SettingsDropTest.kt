package minty.emanata.ui

import android.app.Application
import android.content.Context
import android.os.Looper
import android.widget.CheckBox
import android.widget.RadioButton
import androidx.appcompat.app.AlertDialog
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import minty.emanata.R
import minty.emanata.data.DropChoice
import minty.emanata.data.DropDoes
import minty.emanata.data.Prefs
import minty.emanata.data.SearchSite
import minty.emanata.data.SearchSites
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/** Settings › Library › Drop: the default of what Drop does, found by search and set through its dialog. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsDropTest {

    private lateinit var context: Context
    private lateinit var prefs: Prefs

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext<Application>()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        prefs = Prefs(context)
        prefs.searchSites = SearchSites(listOf(SearchSite("Alpha", "https://a.example/?q={q}"), SearchSite("Beta", "https://b.example/?q={q}")))
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun settings(): PreferenceFragmentCompat {
        val activity = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
        idle()
        return activity.supportFragmentManager.findFragmentById(R.id.settings_container) as PreferenceFragmentCompat
    }

    @Test
    fun itIsFoundAndSaysWhatDropDoes() {
        val fragment = settings()
        assertEquals("drop_default", SettingsSearch.find(SettingsSearch.index(fragment.preferenceScreen), "drop").first().key)
        assertEquals(context.getString(R.string.drop_mark), fragment.findPreference<Preference>("drop_default")!!.summary.toString())
    }

    @Test
    fun itsDialogSetsTheDefaultAndTheSummaryFollows() {
        val fragment = settings()
        val row = fragment.findPreference<Preference>("drop_default")!!
        row.performClick()
        idle()
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        assertNull("no folder here", dialog.findViewById<CheckBox>(R.id.drop_folder))
        dialog.findViewById<CheckBox>(R.id.drop_search)!!.isChecked = true
        dialog.findViewById<android.widget.Spinner>(R.id.drop_site)!!.setSelection(1)
        dialog.findViewById<RadioButton>(R.id.drop_delete)!!.isChecked = true
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        assertEquals(DropChoice(DropDoes.DELETE, search = true, site = "Beta"), prefs.dropChoice)
        assertEquals(context.getString(R.string.drop_summary_search, "Beta", context.getString(R.string.drop_delete)), row.summary.toString())
    }

    /** Opens Settings' Drop dialog and taps Done, first picking site [pick] when given. */
    private fun saveDropDefault(pick: Int? = null) {
        settings().findPreference<Preference>("drop_default")!!.performClick()
        idle()
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        pick?.let { dialog.findViewById<android.widget.Spinner>(R.id.drop_site)!!.setSelection(it) }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
    }

    @Test
    fun aStoredSiteNotOfferedNowStaysUnlessAnotherIsPicked() {
        prefs.dropChoice = DropChoice(DropDoes.MARK, search = true, site = "Gamma")
        saveDropDefault()
        assertEquals(DropChoice(DropDoes.MARK, search = true, site = "Gamma"), prefs.dropChoice)
        saveDropDefault(pick = 1)
        assertEquals("Beta", prefs.dropChoice.site)
    }
}
