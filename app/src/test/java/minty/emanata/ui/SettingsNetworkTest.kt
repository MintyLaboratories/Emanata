package minty.emanata.ui

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Looper
import android.text.format.Formatter
import android.widget.ListView
import androidx.appcompat.app.AlertDialog
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceGroup
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import minty.emanata.R
import minty.emanata.data.BookCaches
import minty.emanata.data.Prefs
import minty.emanata.net.MeteredStart
import minty.emanata.net.MeteredUse
import minty.emanata.net.NetPolicy
import minty.emanata.net.NetRules
import minty.emanata.net.NetSkip
import minty.emanata.net.RemoteCache
import minty.emanata.net.Remotes
import minty.emanata.testing.idleUntil
import minty.emanata.util.Backup
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.io.File

/** Settings › Network: what is skipped on metered connections and slow shares, the background-use presets, what actions the user starts do, and the large-book size. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsNetworkTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext<Application>()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
    }

    @After
    fun tearDown() {
        NetPolicy.rules = NetRules()
        RemoteCache.limitBytes = RemoteCache.DEFAULT_LIMIT_BYTES
        Remotes.answerMs = Remotes.DEFAULT_ANSWER_MS
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun settings(): PreferenceFragmentCompat {
        val activity = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
        idle()
        return activity.supportFragmentManager.findFragmentById(R.id.settings_container) as PreferenceFragmentCompat
    }

    private fun ListView.tap(at: Int) {
        performItemClick(adapter.getView(at, null, this), at, adapter.getItemId(at))
        idle()
    }

    private fun ListView.ticked(): List<Boolean> = (0 until adapter.count).map { isItemChecked(it) }

    @Test
    fun theNetworkSectionHoldsTheNetworkSettings() {
        val fragment = settings()
        val section = fragment.findPreference<Preference>("section_network")!!
        for (key in listOf(
            Prefs.KEY_NETWORK_CACHE, Prefs.KEY_NETWORK_TIMEOUT, Prefs.KEY_SIMILAR_SHARES, Prefs.KEY_METERED_USE, Prefs.KEY_METERED_SKIP,
            Prefs.KEY_METERED_START, Prefs.KEY_METERED_WARN_MB, Prefs.KEY_SLOW_SKIP
        )) {
            assertEquals(key, section, fragment.findPreference<Preference>(key)!!.parent)
        }
        // The metered choices sit together, in this order; pref_metered_warn is stored only, not shown.
        val group = section as PreferenceGroup
        val keys = (0 until group.preferenceCount).map { group.getPreference(it).key }
        val metered = listOf(Prefs.KEY_METERED_USE, Prefs.KEY_METERED_SKIP, Prefs.KEY_METERED_START, Prefs.KEY_METERED_WARN_MB)
        assertEquals(metered, keys.subList(keys.indexOf(Prefs.KEY_METERED_USE), keys.indexOf(Prefs.KEY_METERED_USE) + metered.size))
        assertEquals(null, fragment.findPreference<Preference>(Prefs.KEY_METERED_WARN))
        val size = fragment.findPreference<ListPreference>(Prefs.KEY_METERED_WARN_MB)!!
        assertEquals("100", size.value)
        assertEquals(context.getString(R.string.pref_metered_warn_mb_desc, "100 MB"), size.summary.toString())
        assertTrue(size.isEnabled)
        assertEquals(100, Prefs(context).meteredWarnMb)
        // Defaults: Limited, Ask.
        assertEquals(context.getString(R.string.metered_use_limited), fragment.findPreference<Preference>(Prefs.KEY_METERED_USE)!!.summary.toString())
        assertEquals(MeteredUse.LIMITED.key, fragment.findPreference<ListPreference>(Prefs.KEY_METERED_USE)!!.value)
        assertEquals(context.getString(R.string.metered_start_ask, "100 MB"), fragment.findPreference<Preference>(Prefs.KEY_METERED_START)!!.summary.toString())
        assertEquals(MeteredStart.ASK, Prefs(context).meteredStart)
    }

    @Test
    fun meteredSkipsEverythingOptionalByDefaultAndUntickingOneUnticksAny() {
        val fragment = settings()
        val pref = fragment.findPreference<Preference>(Prefs.KEY_METERED_SKIP)!!
        assertEquals(context.getString(R.string.net_skip_any), pref.summary.toString())
        pref.performClick()
        idle()
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        val list = dialog.listView
        assertEquals(NetSkip.METERED_CHOICES.size, list.adapter.count)
        assertEquals(List(NetSkip.METERED_CHOICES.size) { true }, list.ticked())
        // Unticking hashing unticks Any too.
        list.tap(NetSkip.METERED_CHOICES.indexOf(NetSkip.HASHING))
        assertEquals(listOf(true, false, true, true, false), list.ticked())
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        val kept = setOf(NetSkip.COVERS, NetSkip.READ_AHEAD, NetSkip.DOWNLOADS)
        assertEquals(kept, Prefs(context).meteredSkip)
        assertEquals(kept, NetPolicy.rules.metered)
        assertEquals(
            listOf(R.string.net_skip_covers, R.string.net_skip_read_ahead, R.string.net_skip_downloads).joinToString(", ") { context.getString(it) },
            pref.summary.toString()
        )
        // Neither every choice nor none: the preset shows Custom.
        assertEquals(context.getString(R.string.metered_use_custom), fragment.findPreference<Preference>(Prefs.KEY_METERED_USE)!!.summary.toString())
        assertEquals(null, fragment.findPreference<ListPreference>(Prefs.KEY_METERED_USE)!!.value)
    }

    @Test
    fun slowSharesOfferTheirOwnChoicesAndAnyTicksThemAll() {
        val fragment = settings()
        val pref = fragment.findPreference<Preference>(Prefs.KEY_SLOW_SKIP)!!
        pref.performClick()
        idle()
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        val list = dialog.listView
        assertEquals(NetSkip.SLOW_CHOICES.size, list.adapter.count)
        assertEquals(context.getString(R.string.net_skip_covers_slow), list.adapter.getItem(0).toString())
        assertEquals(listOf(true, true, true, false), list.ticked())
        list.tap(NetSkip.SLOW_CHOICES.indexOf(NetSkip.COVERS))
        list.tap(NetSkip.SLOW_CHOICES.indexOf(NetSkip.ANY))
        assertEquals(listOf(true, true, true, true), list.ticked())
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        assertEquals(NetSkip.SLOW_CHOICES.toSet(), Prefs(context).slowSkip)
        assertFalse(NetSkip.DOWNLOADS in NetPolicy.rules.slow)
    }

    @Test
    fun cancelKeepsTheChoices() {
        val fragment = settings()
        fragment.findPreference<Preference>(Prefs.KEY_SLOW_SKIP)!!.performClick()
        idle()
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        dialog.listView.tap(0)
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        idle()
        assertEquals(NetRules.SLOW_DEFAULT, Prefs(context).slowSkip)
    }

    @Test
    fun nothingSkippedIsStoredAsNothing() {
        val prefs = Prefs(context)
        prefs.meteredSkip = emptySet()
        assertEquals(emptySet<NetSkip>(), prefs.meteredSkip)
        assertEquals(context.getString(R.string.net_skip_nothing), NetSkipDialog.summary(context, NetSkipDialog.Kind.METERED, emptySet()))
        assertEquals(context.getString(R.string.net_skip_none), NetSkipDialog.summary(context, NetSkipDialog.Kind.SLOW, emptySet()))
        // Backed up and restored like any other setting.
        val saved = prefs.exportAll()
        assertEquals("", saved[Prefs.KEY_METERED_SKIP])
    }

    private fun PreferenceFragmentCompat.summary(key: String) = findPreference<Preference>(key)!!.summary.toString()

    private fun PreferenceFragmentCompat.pick(key: String, value: String) {
        findPreference<ListPreference>(key)!!.callChangeListener(value)
        idle()
    }

    @Test
    fun backgroundUsePresetsSetTheSkipChoices() {
        val fragment = settings()
        val prefs = Prefs(context)
        fragment.pick(Prefs.KEY_METERED_USE, MeteredUse.FULL.key)
        assertEquals(emptySet<NetSkip>(), prefs.meteredSkip)
        assertEquals(context.getString(R.string.metered_use_full), fragment.summary(Prefs.KEY_METERED_USE))
        assertEquals(context.getString(R.string.net_skip_nothing), fragment.summary(Prefs.KEY_METERED_SKIP))
        assertEquals(emptySet<NetSkip>(), NetPolicy.rules.metered)

        fragment.pick(Prefs.KEY_METERED_USE, MeteredUse.NONE.key)
        assertEquals(NetRules.METERED_DEFAULT, prefs.meteredSkip)
        assertTrue(prefs.meteredNone)
        assertTrue(NetPolicy.rules.meteredNone)
        assertEquals(MeteredUse.NONE.key, fragment.findPreference<ListPreference>(Prefs.KEY_METERED_USE)!!.value)
        assertEquals(context.getString(R.string.metered_use_none), fragment.summary(Prefs.KEY_METERED_USE))
        // The actions choice is kept, but blocked; the size it would use is grayed.
        assertEquals(MeteredStart.ASK, prefs.meteredStart)
        assertEquals(context.getString(R.string.metered_start_none), fragment.summary(Prefs.KEY_METERED_START))
        assertFalse(fragment.findPreference<Preference>(Prefs.KEY_METERED_WARN_MB)!!.isEnabled)

        fragment.pick(Prefs.KEY_METERED_USE, MeteredUse.LIMITED.key)
        assertEquals(NetRules.METERED_DEFAULT, prefs.meteredSkip)
        assertFalse(prefs.meteredNone)
        assertFalse(NetPolicy.rules.meteredNone)
        assertEquals(context.getString(R.string.metered_use_limited), fragment.summary(Prefs.KEY_METERED_USE))
        assertEquals(context.getString(R.string.metered_start_ask, "100 MB"), fragment.summary(Prefs.KEY_METERED_START))
    }

    @Test
    fun theActionsChoiceIsStoredAndOnlyAskUsesTheSize() {
        val fragment = settings()
        fragment.pick(Prefs.KEY_METERED_START, MeteredStart.BLOCK.key)
        assertEquals(MeteredStart.BLOCK, Prefs(context).meteredStart)
        assertEquals(MeteredStart.BLOCK, NetPolicy.rules.started)
        assertEquals(MeteredStart.BLOCK.key, fragment.findPreference<ListPreference>(Prefs.KEY_METERED_START)!!.value)
        assertEquals(context.getString(R.string.metered_start_block), fragment.summary(Prefs.KEY_METERED_START))
        assertFalse(fragment.findPreference<Preference>(Prefs.KEY_METERED_WARN_MB)!!.isEnabled)
        fragment.pick(Prefs.KEY_METERED_START, MeteredStart.ALLOW.key)
        assertEquals(context.getString(R.string.metered_start_allow), fragment.summary(Prefs.KEY_METERED_START))
        assertFalse(fragment.findPreference<Preference>(Prefs.KEY_METERED_WARN_MB)!!.isEnabled)
        fragment.pick(Prefs.KEY_METERED_START, MeteredStart.ASK.key)
        assertTrue(fragment.findPreference<Preference>(Prefs.KEY_METERED_WARN_MB)!!.isEnabled)
        // Its summary names the size, as chosen.
        fragment.pick(Prefs.KEY_METERED_WARN_MB, "50")
        assertEquals(context.getString(R.string.metered_start_ask, "50 MB"), fragment.summary(Prefs.KEY_METERED_START))
        // The preset only follows the skip choices.
        assertEquals(context.getString(R.string.metered_use_limited), fragment.summary(Prefs.KEY_METERED_USE))
    }

    @Test
    fun aHandChangeLiftsNoneAndThePresetFollowsTheSkipChoices() {
        val fragment = settings()
        val prefs = Prefs(context)
        // Picking an actions choice under None lifts it: every choice still ticked reads as Limited.
        fragment.pick(Prefs.KEY_METERED_USE, MeteredUse.NONE.key)
        fragment.pick(Prefs.KEY_METERED_START, MeteredStart.ALLOW.key)
        assertFalse(prefs.meteredNone)
        assertEquals(MeteredUse.LIMITED, prefs.meteredUse)
        assertEquals(context.getString(R.string.metered_start_allow), fragment.summary(Prefs.KEY_METERED_START))

        // Saving the skip choices unchanged keeps None.
        fragment.pick(Prefs.KEY_METERED_USE, MeteredUse.NONE.key)
        fragment.findPreference<Preference>(Prefs.KEY_METERED_SKIP)!!.performClick()
        idle()
        (ShadowDialog.getLatestDialog() as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        assertTrue(prefs.meteredNone)

        // Unticking one lifts it: Custom.
        fragment.findPreference<Preference>(Prefs.KEY_METERED_SKIP)!!.performClick()
        idle()
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        dialog.listView.tap(NetSkip.METERED_CHOICES.indexOf(NetSkip.COVERS))
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        assertFalse(prefs.meteredNone)
        assertEquals(null, prefs.meteredUse)
        assertEquals(context.getString(R.string.metered_use_custom), fragment.summary(Prefs.KEY_METERED_USE))
    }

    @Test
    fun theOldLargeBookSwitchReadsAsAskOrAllow() {
        val sp = PreferenceManager.getDefaultSharedPreferences(context)
        val prefs = Prefs(context)
        assertEquals(MeteredStart.ASK, prefs.meteredStart)
        sp.edit().putBoolean(Prefs.KEY_METERED_WARN, false).commit()
        assertEquals(MeteredStart.ALLOW, prefs.meteredStart)
        prefs.meteredStart = MeteredStart.BLOCK
        assertEquals(MeteredStart.BLOCK, prefs.meteredStart)
    }

    @Test
    fun theMeteredChoicesAreBackedUpAndRestoredTogether() {
        val prefs = Prefs(context)
        prefs.meteredUse = MeteredUse.NONE
        prefs.meteredStart = MeteredStart.BLOCK
        prefs.meteredWarnMb = 200
        val saved = prefs.exportAll()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        prefs.importAll(saved)
        assertEquals(NetRules(NetRules.METERED_DEFAULT, NetRules.SLOW_DEFAULT, meteredNone = true, started = MeteredStart.BLOCK, largeMb = 200), prefs.netRules)
        // A backup made before these choices: what it lacks goes back to its default, its large-book switch read as before.
        prefs.importAll(mapOf(Prefs.KEY_METERED_SKIP to "covers", Prefs.KEY_METERED_WARN to false))
        assertFalse(prefs.meteredNone)
        assertEquals(MeteredStart.ALLOW, prefs.meteredStart)
        assertEquals(100, prefs.meteredWarnMb)
        assertEquals(setOf(NetSkip.COVERS), prefs.meteredSkip)
    }

    @Test
    fun aRestoredCacheSizeAndTimeoutAreInForceAtOnce() {
        val sp = PreferenceManager.getDefaultSharedPreferences(context)
        sp.edit().putString(Prefs.KEY_NETWORK_CACHE, "1").putString(Prefs.KEY_NETWORK_TIMEOUT, "120").commit()
        val backup = Backup.export(context)
        sp.edit().clear().commit()
        val copy = File(RemoteCache.dirIn(context.cacheDir).apply { mkdirs() }, "copy").apply { writeBytes(ByteArray(2 shl 20)) }
        val activity = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
        idle()
        val fragment = activity.supportFragmentManager.findFragmentById(R.id.settings_container) as PreferenceFragmentCompat
        assertEquals(RemoteCache.DEFAULT_LIMIT_BYTES, RemoteCache.limitBytes)
        fragment.findPreference<Preference>("pref_restore")!!.performClick()
        idle()
        (ShadowDialog.getLatestDialog() as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        val asked = shadowOf(activity).nextStartedActivityForResult
        val uri = Uri.parse("content://test.files/backup.json")
        shadowOf(context.contentResolver).registerInputStream(uri, backup.byteInputStream())
        activity.activityResultRegistry.dispatchResult(asked.requestCode, Activity.RESULT_OK, Intent().setData(uri))
        idleUntil("the backup restored and the cache trimmed") { Prefs(context).networkTimeoutMs == 120_000L && !copy.exists() }
        assertEquals(1L shl 20, RemoteCache.limitBytes)
        assertEquals(120_000L, Remotes.answerMs)
    }

    @Test
    fun searchFindsTheMeteredChoicesByTitleAndOption() {
        val fragment = settings()
        val index = SettingsSearch.index(fragment.preferenceScreen)
        assertEquals(Prefs.KEY_METERED_USE, SettingsSearch.find(index, "background network use").first().key)
        assertTrue(SettingsSearch.find(index, "limited").any { it.key == Prefs.KEY_METERED_USE })
        assertEquals(Prefs.KEY_METERED_START, SettingsSearch.find(index, "actions I start").first().key)
        assertTrue(SettingsSearch.find(index, "block").any { it.key == Prefs.KEY_METERED_START })
        assertTrue(SettingsSearch.find(index, "large book size").any { it.key == Prefs.KEY_METERED_WARN_MB })
    }

    @Test
    fun theClearCacheRowFollowsASmallerNetworkCache() {
        val copy = File(RemoteCache.dirIn(context.cacheDir).apply { mkdirs() }, "copy").apply { writeBytes(ByteArray(2 shl 20)) }
        fun used() = context.getString(R.string.pref_cache_used, Formatter.formatShortFileSize(context, BookCaches.bytes(context)))
        val fragment = settings()
        val before = used()
        idleUntil("the space told") { fragment.summary("pref_clear_cache") == before }
        fragment.pick(Prefs.KEY_NETWORK_CACHE, "1")
        idleUntil("the space told without the copy") { !copy.exists() && fragment.summary("pref_clear_cache") == used() }
        assertFalse(fragment.summary("pref_clear_cache") == before)
    }
}
