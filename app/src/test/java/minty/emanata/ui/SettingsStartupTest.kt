package minty.emanata.ui

import android.app.Application
import android.content.DialogInterface
import android.os.Environment
import android.os.Looper
import android.widget.ListView
import androidx.appcompat.app.AlertDialog
import androidx.preference.ListPreference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import minty.emanata.R
import minty.emanata.data.Library
import minty.emanata.data.Prefs
import minty.emanata.data.StartupLocation
import minty.emanata.net.AesGcmBox
import minty.emanata.net.FakeRemoteFs
import minty.emanata.net.Remotes
import minty.emanata.net.ShareStore
import minty.emanata.testing.idleUntil
import minty.emanata.testing.toggleFavorite
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.io.File
import javax.crypto.spec.SecretKeySpec

/** The Startup location setting: the device's Location, a library's, or a folder of its own. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsStartupTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var context: Application
    private lateinit var prefs: Prefs
    private lateinit var device: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        for (name in listOf("ui", "library", "shares")) context.getSharedPreferences(name, 0).edit().clear().commit()
        prefs = Prefs(context)
        device = Environment.getExternalStorageDirectory()
        val dir = tmp.newFolder("share")
        File(dir, "Series").mkdirs()
        ShareStore.defaultBox = AesGcmBox { SecretKeySpec(ByteArray(32) { it.toByte() }, "AES") }
        ShareStore(context).put(FakeRemoteFs.share())
        Remotes.init(context)
        Remotes.connector = { FakeRemoteFs(dir) }
    }

    @After
    fun tearDown() = Remotes.serve(emptyList()) { throw AssertionError("no shares") }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun setting(): ListPreference {
        val activity = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
        idle()
        val fragment = activity.supportFragmentManager.findFragmentById(R.id.settings_container) as PreferenceFragmentCompat
        return fragment.findPreference("pref_startup_location")!!
    }

    private fun AlertDialog.items() = (0 until listView.adapter.count).map { listView.adapter.getItem(it).toString() }

    /** Chooses Custom and returns the list it opens. */
    private fun ListPreference.custom(): AlertDialog {
        callChangeListener(StartupLocation.CUSTOM)
        idle()
        return ShadowDialog.getLatestDialog() as AlertDialog
    }

    @Test
    fun theDevicesLocationComesFirstUnderItsNameAndSaysTheFolder() {
        assertEquals("Device's Location: not set yet, so last seen", setting().summary.toString())
        prefs.deviceName = "Slate"
        prefs.setLocationStart(device.absolutePath, File(device, "Comics").absolutePath)
        val pref = setting()
        assertEquals(
            listOf("Slate's Location", "Last seen", "First favorite folder", "Most recent favorite folder", "Custom"),
            pref.entries.map { it.toString() }
        )
        assertEquals(StartupLocation.DEVICE, pref.value)
        assertEquals("Slate's Location: Slate / Comics", pref.summary.toString())
    }

    @Test
    fun customListsTheLibrariesLocationsThenOtherFolder() {
        File(device, "Fav").mkdirs()
        Library(context).toggleFavorite(File(device, "Fav"))
        prefs.setLocationStart("/net/s1", "/net/s1/Series")
        val pref = setting()
        val list = pref.custom()
        assertEquals(listOf("Device", "Share A / Series", "Other folder…"), list.items())
        list.listView.performItemClick(null, 1, 1)
        idle()
        assertEquals(StartupLocation.CUSTOM, pref.value)
        assertEquals("/net/s1", prefs.startupLibrary)
        assertEquals("Custom: Share A's Location", pref.summary.toString())
        // A share removed since is not named.
        ShareStore(context).remove("s1")
        assertEquals("Custom", setting().summary.toString())
    }

    @Test
    fun aLibrarysTopPickedThroughOtherFolderIsAFolder() {
        File(device, "Comics").mkdirs()
        prefs.setLocationStart(device.absolutePath, File(device, "Comics").absolutePath)
        val pref = setting()
        val list = pref.custom()
        assertEquals("Device / Comics", list.items().first())
        list.listView.performItemClick(null, 2, 2)
        idleUntil("the folders of the device") { ShadowDialog.getLatestDialog() !== list && ShadowDialog.getLatestDialog().findViewById<ListView>(R.id.picker_list) != null }
        (ShadowDialog.getLatestDialog() as AlertDialog).getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        idle()
        assertNull(prefs.startupLibrary)
        assertEquals(device.absolutePath, prefs.startupPath)
        assertEquals("Custom: Device", pref.summary.toString())
    }
}
