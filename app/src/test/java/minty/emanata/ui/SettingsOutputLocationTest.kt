package minty.emanata.ui

import android.app.Application
import android.content.Context
import android.os.Environment
import android.os.Looper
import androidx.appcompat.app.AlertDialog
import androidx.preference.ListPreference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import minty.emanata.R
import minty.emanata.data.Library
import minty.emanata.data.Prefs
import minty.emanata.net.FakeRemoteFs
import minty.emanata.net.Remotes
import minty.emanata.testing.idleUntil
import minty.emanata.testing.toggleFavorite
import org.junit.After
import org.junit.Assert.assertEquals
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
import java.io.File

/** Settings › Library › Output location: names the folder, asks for another, and says when it cannot be used. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsOutputLocationTest {

    private lateinit var context: Context
    private lateinit var prefs: Prefs
    private lateinit var root: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext<Application>()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        context.getSharedPreferences("library", 0).edit().clear().commit()
        prefs = Prefs(context)
        root = Environment.getExternalStorageDirectory().apply { mkdirs() }
    }

    @After
    fun tearDown() = Remotes.serve(emptyList()) { throw AssertionError("no shares") }

    private fun row(): ListPreference {
        val activity = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
        shadowOf(Looper.getMainLooper()).idle()
        val fragment = activity.supportFragmentManager.findFragmentById(R.id.settings_container) as PreferenceFragmentCompat
        return fragment.findPreference(Prefs.KEY_OUTPUT_LOCATION)!!
    }

    private fun ListPreference.folder() = summary.toString().substringBefore('\n')

    @Test
    fun theDefaultIsTheDevicesStartFolder() {
        File(root, "Comics").mkdirs()
        prefs.setLocationStart(root.absolutePath, File(root, "Comics").absolutePath)
        val row = row()
        assertTrue(AdvancedSettings.isAdvanced(row))
        assertEquals("default", row.value)
        assertEquals("Device / Comics", row.folder())
        assertNull(prefs.outputLocation)
    }

    @Test
    fun anotherFolderIsAskedForAndTheDefaultComesBack() {
        val out = File(root, "Out").apply { mkdirs() }
        Library(context).toggleFavorite(out)
        Remotes.serve(listOf(FakeRemoteFs.share())) { throw AssertionError("not asked") }
        val row = row()
        assertTrue(!row.callChangeListener("custom"))
        // Nothing changes until a folder is picked.
        assertEquals("default", row.value)
        idleUntil("the picker") { ShadowDialog.getLatestDialog()?.isShowing == true }
        val list = (ShadowDialog.getLatestDialog() as AlertDialog).listView
        // No share among them.
        assertEquals(listOf("Out", "Device", "Other folder…"), (0 until list.adapter.count).map { list.adapter.getItem(it).toString() })
        list.performItemClick(null, 0, 0)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(out.absolutePath, prefs.outputLocation)
        assertEquals("custom", row.value)
        assertEquals("Out", row.folder())
        row.callChangeListener("default")
        assertNull(prefs.outputLocation)
        assertEquals("Device", row.folder())
    }

    @Test
    fun aFolderGoneSaysWhereBooksGoInstead() {
        prefs.outputLocation = File(root, "Gone").absolutePath
        assertEquals("Device / Gone can't be written to now, so Device is used", row().folder())
    }
}
