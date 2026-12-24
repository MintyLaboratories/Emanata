package minty.emanata.ui

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.os.Parcel
import android.provider.Settings
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.textfield.TextInputLayout
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import kotlinx.coroutines.Job
import minty.emanata.R
import minty.emanata.data.Prefs
import minty.emanata.net.AesGcmBox
import minty.emanata.net.OpdsAddress
import minty.emanata.net.SecretBox
import minty.emanata.net.Share
import minty.emanata.net.SharePath
import minty.emanata.net.ShareStore
import minty.emanata.testing.idleUntil
import minty.emanata.util.Backup
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import javax.crypto.spec.SecretKeySpec
import org.robolectric.shadows.ShadowToast

/** Exporting a backup says what stays readable and what becomes of saved share passwords; restoring one asks for the password it was locked with. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsBackupTest {

    private lateinit var context: Context
    private lateinit var before: SecretBox
    private lateinit var controller: ActivityController<SettingsActivity>
    private lateinit var shown: SettingsActivity

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext<Application>()
        before = ShareStore.defaultBox
        ShareStore.defaultBox = AesGcmBox { SecretKeySpec(ByteArray(32) { it.toByte() }, "AES") }
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        context.getSharedPreferences("shares", Context.MODE_PRIVATE).edit().clear().commit()
        ShareStore(context).put(Share("a1b2c3", "Share A", SharePath("nas.local", 445, "books", ""), "user", "pw"))
    }

    @After
    fun tearDown() {
        ShareStore.defaultBox = before
    }

    /** The settings, opened. */
    private fun settings(): PreferenceFragmentCompat {
        controller = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        shown = controller.get()
        shadowOf(Looper.getMainLooper()).idle()
        return shown.supportFragmentManager.findFragmentById(R.id.settings_container) as PreferenceFragmentCompat
    }

    /** Taps "Export backup" and waits for the dialog it opens. */
    private fun tapBackup(): AlertDialog {
        val pref = settings().findPreference<Preference>("pref_backup")!!
        val earlier = ShadowDialog.getLatestDialog()
        pref.onPreferenceClickListener!!.onPreferenceClick(pref)
        idleUntil("the backup dialog") { ShadowDialog.getLatestDialog().let { it !== earlier && (it as? AlertDialog)?.isShowing == true } }
        return ShadowDialog.getLatestDialog() as AlertDialog
    }

    private fun AlertDialog.message() = (findViewById<TextView>(R.id.dialog_message) ?: findViewById(android.R.id.message)!!).text.toString()

    private fun AlertDialog.field() = findViewById<EditText>(R.id.backup_password)!!

    private fun AlertDialog.layout() = findViewById<TextInputLayout>(R.id.backup_password_layout)!!

    private fun AlertDialog.without() = findViewById<CheckBox>(R.id.dialog_check)!!

    private fun AlertDialog.press(which: Int) {
        getButton(which).performClick()
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun deviceId(id: String?) = Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, id)

    @Test
    fun theExportSaysWhatStaysReadableAndWhereThePasswordsWork() {
        deviceId("0123456789abcdef")
        val dialog = tapBackup()
        assertEquals(context.getString(R.string.backup_readable), dialog.message())
        assertEquals(View.VISIBLE, dialog.layout().visibility)
        assertEquals(context.getString(R.string.backup_password_hint), dialog.layout().helperText.toString())
        assertEquals(View.VISIBLE, dialog.without().visibility)
        dialog.without().isChecked = true
        assertFalse(dialog.field().isEnabled)
        assertEquals(context.getString(R.string.backup_without_passwords_hint), dialog.layout().helperText.toString())
    }

    /** An OPDS address may hold a key even where no password is set. */
    @Test
    fun aCatalogsAddressCountsAsASecret() {
        ShareStore(context).remove("a1b2c3")
        ShareStore(context).put(Share("c1", "Books", OpdsAddress(true, "books.example", 443, "/opds/key"), "", ""))
        assertEquals(View.VISIBLE, tapBackup().layout().visibility)
    }

    @Test
    fun withoutSavedPasswordsOnlyWhatStaysReadableIsSaid() {
        ShareStore(context).remove("a1b2c3")
        val dialog = tapBackup()
        assertEquals(context.getString(R.string.backup_readable), dialog.message())
        assertEquals(View.GONE, dialog.layout().visibility)
        assertEquals(View.GONE, dialog.without().visibility)
    }

    @Test
    fun withoutADeviceIdOnlyATypedPasswordKeepsThem() {
        deviceId(null)
        val dialog = tapBackup()
        assertEquals(context.getString(R.string.backup_password_hint_unsealable), dialog.layout().helperText.toString())
        dialog.press(DialogInterface.BUTTON_POSITIVE)
        assertFalse(written().contains("\"password\""))
    }

    private val uri = Uri.parse("content://test.files/backup.json")

    /** Picks [uri] for the file [requestCode] asked for. */
    private fun pick(requestCode: Int = shadowOf(shown).nextStartedActivityForResult.requestCode) =
        shown.activityResultRegistry.dispatchResult(requestCode, Activity.RESULT_OK, Intent().setData(uri))

    private fun awaitSaved() {
        idleUntil("the backup told saved") { ShadowToast.getTextOfLatestToast() != null }
        assertEquals(context.getString(R.string.backup_done), ShadowToast.getTextOfLatestToast())
    }

    /** What is written to [uri] from now on. */
    private fun output() = ByteArrayOutputStream().also {
        shadowOf(context.contentResolver).registerOutputStream(uri, it)
        ShadowToast.reset()
    }

    /** The backup written once a file is picked for it. */
    private fun written(): String {
        val out = output()
        pick()
        awaitSaved()
        return out.toString("UTF-8")
    }

    @Test
    fun aTypedPasswordLocksThemUnlessTheyAreLeftOut() {
        deviceId("0123456789abcdef")
        val dialog = tapBackup()
        dialog.field().setText("zebra")
        dialog.press(DialogInterface.BUTTON_POSITIVE)
        val locked = written()
        assertFalse(locked.contains("zebra"))
        assertTrue(Backup.read(locked)!!.needsPassword)

        val again = tapBackup()
        again.field().setText("zebra")
        again.without().isChecked = true
        again.press(DialogInterface.BUTTON_POSITIVE)
        assertFalse(written().contains("\"password\""))

        tapBackup().press(DialogInterface.BUTTON_POSITIVE)
        val sealed = written()
        assertFalse(Backup.read(sealed)!!.needsPassword)
        assertTrue(sealed.contains("\"password\""))
    }

    /** All bytes of [this] as text, in each way a parcel may hold text. */
    private fun Bundle.texts(): String {
        val parcel = Parcel.obtain()
        parcel.writeBundle(this)
        val bytes = parcel.marshall()
        parcel.recycle()
        return String(bytes, Charsets.UTF_16LE) + String(bytes, 1, bytes.size - 1, Charsets.UTF_16LE) + String(bytes, Charsets.UTF_8)
    }

    @Test
    fun aPasswordIsNotInTheSavedStateAndIsAskedForAgainWhenLost() {
        assertTrue("texts are found", Bundle().apply { putString("a", "zebra") }.texts().contains("zebra"))
        val dialog = tapBackup()
        dialog.field().setText("zebra")
        val typing = Bundle()
        controller.saveInstanceState(typing)
        assertFalse("while typed", typing.texts().contains("zebra"))
        dialog.press(DialogInterface.BUTTON_POSITIVE)
        val request = shadowOf(shown).nextStartedActivityForResult.requestCode
        val picking = Bundle()
        controller.pause().stop().saveInstanceState(picking)
        assertFalse("while the file is picked", picking.texts().contains("zebra"))
        controller.destroy()

        // The app was stopped meanwhile: a new screen, with what was saved alone.
        controller = Robolectric.buildActivity(SettingsActivity::class.java).setup(picking)
        shown = controller.get()
        val earlier = ShadowDialog.getLatestDialog()
        val out = output()
        pick(request)
        idleUntil("the password asked for again") { ShadowDialog.getLatestDialog() !== earlier }
        assertEquals(0, out.size())
        val again = ShadowDialog.getLatestDialog() as AlertDialog
        again.field().setText("zebra")
        again.press(DialogInterface.BUTTON_POSITIVE)
        awaitSaved()
        assertTrue(Backup.read(out.toString("UTF-8"))!!.needsPassword)
    }

    @Test
    fun aPasswordOutlivesTurningTheDeviceWhileTheFileIsPicked() {
        val dialog = tapBackup()
        dialog.field().setText("zebra")
        dialog.press(DialogInterface.BUTTON_POSITIVE)
        val request = shadowOf(shown).nextStartedActivityForResult.requestCode
        controller.recreate()
        shown = controller.get()
        val out = output()
        pick(request)
        awaitSaved()
        assertNotNull(Backup.read(out.toString("UTF-8"))!!.unlock("zebra".toCharArray()))
    }

    /** Restores a backup made elsewhere with password "zebra" and volume keys on, here where they are off and no share is; the dialog that asks for the password. */
    private fun restoreLocked(): AlertDialog {
        Prefs(context).volumeKeys = true
        val backup = Backup.export(context, deviceId = "elsewhere", password = "zebra".toCharArray())
        Prefs(context).volumeKeys = false
        ShareStore(context).remove("a1b2c3")
        val pref = settings().findPreference<Preference>("pref_restore")!!
        pref.onPreferenceClickListener!!.onPreferenceClick(pref)
        shadowOf(Looper.getMainLooper()).idle()
        val confirm = ShadowDialog.getLatestDialog() as AlertDialog
        confirm.press(DialogInterface.BUTTON_POSITIVE)
        shadowOf(context.contentResolver).registerInputStream(uri, backup.byteInputStream())
        ShadowToast.reset()
        pick()
        idleUntil("the password asked for") { ShadowDialog.getLatestDialog() !== confirm }
        return ShadowDialog.getLatestDialog() as AlertDialog
    }

    private fun nothingRestored() = !Prefs(context).volumeKeys && ShareStore(context).all().isEmpty()

    private fun awaitRestored() {
        idleUntil("the backup told restored") { ShadowToast.getTextOfLatestToast() != null }
        assertEquals(context.getString(R.string.restore_done), ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun aWrongPasswordIsSaidAndRestoresNothingThenTheRightOneRestoresAll() {
        val dialog = restoreLocked()
        assertFalse(dialog.getButton(DialogInterface.BUTTON_POSITIVE).isEnabled)
        dialog.field().setText("horse")
        dialog.press(DialogInterface.BUTTON_POSITIVE)
        idleUntil("the password told wrong") { dialog.layout().error != null }
        assertEquals(context.getString(R.string.backup_password_wrong), dialog.layout().error.toString())
        assertTrue(dialog.isShowing)
        assertTrue(nothingRestored())
        dialog.field().setText("zebra")
        assertNull(dialog.layout().error)
        dialog.press(DialogInterface.BUTTON_POSITIVE)
        awaitRestored()
        assertFalse(dialog.isShowing)
        assertTrue(Prefs(context).volumeKeys)
        assertEquals("pw", ShareStore(context).all().single().password)
    }

    @Test
    fun skippingThePasswordRestoresTheRest() {
        restoreLocked().press(DialogInterface.BUTTON_NEUTRAL)
        awaitRestored()
        assertTrue(Prefs(context).volumeKeys)
        assertTrue(ShareStore(context).all().single().passwordLost)
    }

    @Test
    fun cancelingWhileThePasswordIsCheckedRestoresNothing() {
        val dialog = restoreLocked()
        val work = shown.supportFragmentManager.findFragmentById(R.id.settings_container)!!.lifecycleScope.coroutineContext[Job]!!
        shadowOf(Looper.getMainLooper()).idle()
        val others = work.children.count()
        dialog.field().setText("zebra")
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        assertEquals("the check under way", others + 1, work.children.count())
        dialog.press(DialogInterface.BUTTON_NEGATIVE)
        idleUntil("the password checked") { work.children.count() == others }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(nothingRestored())
        assertNull(ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun aBackupThatFailsSaysWhy() {
        deviceId(null)
        val dialog = tapBackup()
        dialog.press(DialogInterface.BUTTON_POSITIVE)
        shadowOf(shown.contentResolver).registerOutputStream(uri, object : OutputStream() {
            override fun write(b: Int) = throw IOException("write failed: ENOSPC (No space left on device)")
        })
        ShadowToast.reset()
        pick()
        idleUntil("the outcome told") { ShadowToast.getTextOfLatestToast() != null }
        assertEquals("Couldn't save the backup: Not enough free space", ShadowToast.getTextOfLatestToast())
    }
}
