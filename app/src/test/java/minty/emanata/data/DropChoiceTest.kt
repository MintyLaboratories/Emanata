package minty.emanata.data

import android.app.Application
import android.content.Context
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What Drop does: stored, read back, its search site picked among those enabled, kept in backups. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DropChoiceTest {

    private val a = SearchSite("Alpha", "https://a.example/?q={q}")
    private val b = SearchSite("Beta", "https://b.example/?q={q}")
    private val off = SearchSite("Off", "https://off.example/?q={q}", enabled = false)

    @Test
    fun roundTripsAndReadsWhatItCannotAsTheDefault() {
        val choice = DropChoice(DropDoes.DELETE, search = true, site = "Beta")
        assertEquals(choice, DropChoice.decode(choice.encode()))
        assertEquals(DropChoice(), DropChoice.decode(DropChoice().encode()))
        assertEquals(DropChoice.DEFAULT, DropChoice.decode(null))
        assertEquals(DropChoice.DEFAULT, DropChoice.decode("not json"))
        assertEquals(DropChoice(DropDoes.MARK, search = true), DropChoice.decode("{\"does\":\"burn\",\"search\":true,\"site\":\" \"}"))
    }

    @Test
    fun theSiteSearchedIsTheOneNamedWhileEnabledElseTheFirstEnabled() {
        val sites = SearchSites(listOf(off, a, b))
        assertNull(DropChoice(site = "Beta").siteIn(sites))
        assertEquals(b, DropChoice(search = true, site = "beta").siteIn(sites))
        assertEquals(a, DropChoice(search = true, site = "Off").siteIn(sites))
        assertEquals(a, DropChoice(search = true, site = "Gone").siteIn(sites))
        assertEquals(a, DropChoice(search = true).siteIn(sites))
        assertNull(DropChoice(search = true, site = "Alpha").siteIn(SearchSites(listOf(off))))
    }

    @Test
    fun theDefaultIsMarkWithoutSearchAndASettingsBackupKeepsIt() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        val prefs = Prefs(context)
        assertEquals(DropChoice(DropDoes.MARK, search = false, site = null), prefs.dropChoice)
        val choice = DropChoice(DropDoes.DELETE, search = true, site = "Alpha")
        prefs.dropChoice = choice
        val saved = prefs.exportAll()
        prefs.reset()
        assertEquals(DropChoice.DEFAULT, prefs.dropChoice)
        prefs.importAll(saved)
        assertEquals(choice, prefs.dropChoice)
    }
}
