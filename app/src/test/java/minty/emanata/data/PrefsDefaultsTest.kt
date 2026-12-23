package minty.emanata.data

import android.app.Application
import android.content.Context
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import minty.emanata.R
import minty.emanata.net.Remotes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PrefsDefaultsTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
    }

    @Test
    fun autoNextChapterIsOn() {
        assertTrue(Prefs(context).autoNext)
    }

    @Test
    fun theReaderIsBlackAroundThePages() {
        val prefs = Prefs(context)
        assertEquals(Surround.BLACK, prefs.surround)
        PreferenceManager.setDefaultValues(context, R.xml.settings, true)
        assertEquals(Surround.BLACK, prefs.surround)
        for (s in Surround.entries) {
            prefs.surround = s
            assertEquals(s, prefs.surround)
        }
        assertEquals(Surround.BLACK, Surround.of("plaid"))
    }

    @Test
    fun tapZonesAreFifteenPercentWideAndDoubleTapAnywhereIsOff() {
        val prefs = Prefs(context)
        assertEquals(15, prefs.tapZoneWidth)
        assertFalse(prefs.doubleTapAnywhere)
        // The settings screen writes the same defaults.
        PreferenceManager.setDefaultValues(context, R.xml.settings, true)
        assertEquals(15, Prefs(context).tapZoneWidth)
        assertFalse(Prefs(context).doubleTapAnywhere)
    }

    @Test
    fun theTapZoneWidthIsHeldTo5To33Percent() {
        val prefs = Prefs(context)
        prefs.tapZoneWidth = 2
        assertEquals(5, prefs.tapZoneWidth)
        prefs.tapZoneWidth = 50
        assertEquals(33, prefs.tapZoneWidth)
        prefs.tapZoneWidth = 20
        assertEquals(20, prefs.tapZoneWidth)
        // A value stored out of range (an edited backup) reads clamped.
        PreferenceManager.getDefaultSharedPreferences(context).edit().putInt(Prefs.KEY_TAP_ZONE_WIDTH, 90).commit()
        assertEquals(33, prefs.tapZoneWidth)
        PreferenceManager.getDefaultSharedPreferences(context).edit().putInt(Prefs.KEY_TAP_ZONE_WIDTH, 0).commit()
        assertEquals(5, prefs.tapZoneWidth)
    }

    @Test
    fun momentumScrollingIsOn() {
        assertTrue(Prefs(context).fling)
    }

    @Test
    fun spreadsMergeAndWidePagesRotateTheImage() {
        val prefs = Prefs(context)
        assertEquals(SpreadDisplay.MERGE, prefs.spreads)
        assertEquals(WidePages.IMAGE, prefs.widePages)
        assertTrue(prefs.joinSpreads)
        // The settings screen writes the same defaults.
        PreferenceManager.setDefaultValues(context, R.xml.settings, true)
        assertEquals(SpreadDisplay.MERGE, Prefs(context).spreads)
        assertEquals(WidePages.IMAGE, Prefs(context).widePages)
        assertTrue(Prefs(context).joinSpreads)
    }

    @Test
    fun networkRequestsWaitThirtySecondsWithinBounds() {
        val prefs = Prefs(context)
        assertEquals(30_000L, prefs.networkTimeoutMs)
        assertEquals(Remotes.DEFAULT_ANSWER_MS, prefs.networkTimeoutMs)
        PreferenceManager.setDefaultValues(context, R.xml.settings, true)
        assertEquals(30_000L, Prefs(context).networkTimeoutMs)
        prefs.networkTimeoutMs = 60_000
        assertEquals(60_000L, prefs.networkTimeoutMs)
        assertEquals(5_000L, Prefs.timeoutMsOf("1"))
        assertEquals(600_000L, Prefs.timeoutMsOf("99999"))
        assertEquals(30_000L, Prefs.timeoutMsOf("soon"))
    }

    @Test
    fun coversAndInsertedPagesShowAsTheyAre() {
        fun check(prefs: Prefs) {
            assertEquals(InsertedPages.ALONE, prefs.insertedPages)
            assertFalse(prefs.pairVariants)
            assertFalse(prefs.coverFronts)
        }
        check(Prefs(context))
        // The settings screen writes the same defaults.
        PreferenceManager.setDefaultValues(context, R.xml.settings, true)
        check(Prefs(context))
        val values = context.resources.getStringArray(R.array.inserted_pages_values).toList()
        assertEquals(InsertedPages.entries.map { it.key }, values)
        assertEquals(values.size, context.resources.getStringArray(R.array.inserted_pages_entries).size)
    }
}
