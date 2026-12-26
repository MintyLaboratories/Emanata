package minty.emanata.ui

import android.app.Activity
import android.app.Application
import android.app.LocaleManager
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.os.Parcel
import android.provider.Settings
import android.view.View
import android.view.autofill.AutofillManager
import android.widget.CheckBox
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatDelegate
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.textfield.TextInputLayout
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import minty.emanata.R
import minty.emanata.data.AskedWrites
import minty.emanata.data.BookId
import minty.emanata.data.BookRef
import minty.emanata.data.Library
import minty.emanata.data.Prefs
import minty.emanata.net.AesGcmBox
import minty.emanata.net.OpdsAddress
import minty.emanata.net.SecretBox
import minty.emanata.net.Share
import minty.emanata.net.SharePath
import minty.emanata.net.ShareStore
import minty.emanata.testing.awaitJob
import minty.emanata.testing.awaitUntil
import minty.emanata.testing.closeRightAfter
import minty.emanata.testing.idleUntil
import minty.emanata.testing.whileNotStored
import minty.emanata.testing.whileOnItsWay
import minty.emanata.theme.LiveTheme
import minty.emanata.theme.ThemePresets
import minty.emanata.util.AppDispatchers
import minty.emanata.util.Backup
import minty.emanata.util.Languages
import minty.emanata.util.Locales
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.json.JSONObject
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowAutofillManager
import org.robolectric.shadows.ShadowDialog
import javax.crypto.spec.SecretKeySpec
import org.robolectric.shadows.ShadowToast

/** Exporting a backup says what stays readable and what becomes of saved share passwords; restoring one asks for the password it was locked with. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsBackupTest {

    private val share = Share("a1b2c3", "Share A", SharePath("nas.local", 445, "books", ""), "user", "pw")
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
        ShareStore(context).put(share)
    }

    @After
    fun tearDown() {
        ShareStore.defaultBox = before
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
        LiveTheme.resetForTest()
    }

    /** The settings, opened. */
    private fun settings(): PreferenceFragmentCompat {
        controller = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        shown = controller.get()
        shadowOf(Looper.getMainLooper()).idle()
        return fragment()
    }

    private fun fragment() = shown.supportFragmentManager.findFragmentById(R.id.settings_container) as PreferenceFragmentCompat

    /** What the settings shown now work on. */
    private fun work() = fragment().lifecycleScope.coroutineContext[Job]!!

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

    /** Picks [uri] for the file [requestCode] asked for, or none unless [found]. */
    private fun pick(requestCode: Int = shadowOf(shown).nextStartedActivityForResult.requestCode, found: Boolean = true) =
        shown.activityResultRegistry.dispatchResult(requestCode, if (found) Activity.RESULT_OK else Activity.RESULT_CANCELED, if (found) Intent().setData(uri) else null)

    /** Turns the device: the settings are made again. */
    private fun turn() {
        controller.recreate()
        shown = controller.get()
    }

    private fun close() {
        controller.pause().stop().destroy()
    }

    private fun awaitSaved(told: Int = R.string.backup_done) {
        idleUntil("the backup told saved") { ShadowToast.getTextOfLatestToast() != null }
        assertEquals(context.getString(told), ShadowToast.getTextOfLatestToast())
    }

    /** What is written to [uri] from now on. */
    private fun output() = ByteArrayOutputStream().also {
        shadowOf(context.contentResolver).registerOutputStream(uri, it)
        ShadowToast.reset()
    }

    /** The backup written once a file is picked for it, which is [told]. */
    private fun written(told: Int = R.string.backup_done): String {
        val out = output()
        pick()
        awaitSaved(told)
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

    /** While Android cannot open what is saved; not told of what is left out on request. */
    @Test
    fun aBackupWithoutPasswordsThatCannotBeOpenedSaysSo() {
        deviceId("0123456789abcdef")
        val catalog = Share("c1", "Books", OpdsAddress(true, "books.example", 443, "/opds/key"), "", "")
        ShareStore(context).put(catalog)
        val box = ShareStore.defaultBox
        var down = false
        ShareStore.defaultBox = object : SecretBox by box {
            override fun open(sealed: ByteArray): ByteArray = if (down) error("busy") else box.open(sealed)
        }
        for (removed in listOf(null, share.id)) {
            removed?.let { ShareStore(context).remove(it) }
            for (without in listOf(false, true)) {
                down = false
                val dialog = tapBackup()
                dialog.without().isChecked = without
                dialog.press(DialogInterface.BUTTON_POSITIVE)
                down = true
                val written = written(if (without) R.string.backup_done else R.string.backup_partly)
                down = false
                assertEquals(ShareStore(context).all().size, JSONObject(written).getJSONObject("shares").getJSONArray("list").length())
            }
        }
        // None could be opened before the question either.
        down = true
        tapBackup().press(DialogInterface.BUTTON_POSITIVE)
        written(R.string.backup_partly)
        // One never entered here is not among those saved.
        down = false
        ShareStore(context).remove(catalog.id)
        ShareStore(context).put(share.copy(password = "", passwordLost = true))
        tapBackup().press(DialogInterface.BUTTON_POSITIVE)
        written()
    }

    /** One that lacks nothing says nothing then. */
    @Test
    fun aBackupWithoutPasswordsThatCannotBeOpenedSaysSoOnceSettingsAreLeft() {
        deviceId("0123456789abcdef")
        val box = ShareStore.defaultBox
        for (down in listOf(false, true)) {
            if (down) ShareStore.defaultBox = object : SecretBox by box {
                override fun open(sealed: ByteArray): ByteArray = error("busy")
            }
            tapBackup().press(DialogInterface.BUTTON_POSITIVE)
            val writing = CountDownLatch(1)
            val left = CountDownLatch(1)
            shadowOf(context.contentResolver).registerOutputStream(uri, object : ByteArrayOutputStream() {
                override fun write(b: ByteArray, off: Int, len: Int) {
                    writing.countDown()
                    left.await()
                    super.write(b, off, len)
                }
            })
            ShadowToast.reset()
            pick()
            idleUntil("the file written to") { writing.count == 0L }
            val work = work()
            close()
            left.countDown()
            idleUntil("the backup done") { work.children.none() }
            assertEquals(context.getString(R.string.backup_partly).takeIf { down }, ShadowToast.getTextOfLatestToast())
        }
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
        turn()
        val out = output()
        pick(request)
        awaitSaved()
        assertNotNull(Backup.read(out.toString("UTF-8"))!!.unlock("zebra".toCharArray()))
    }

    @Test
    fun aTypedPasswordIsWipedOnceUsedOrOnceNoFileIsPickedOrTheScreenCloses() {
        val ends = mapOf<String, () -> Unit>("used" to { written() }, "no file" to { pick(found = false) }, "closed" to { close() })
        for ((how, end) in ends) {
            val dialog = tapBackup()
            dialog.field().setText("zebra")
            dialog.press(DialogInterface.BUTTON_POSITIVE)
            val kept = ViewModelProvider(fragment())[BackupPassword::class.java]
            val typed = kept.take()!!.also(kept::hold)
            assertEquals("zebra", String(typed))
            end()
            assertTrue(how, typed.all { it == '\u0000' })
        }
        val replaced = "zebra".toCharArray()
        BackupPassword().apply { hold(replaced) }.hold(null)
        assertTrue("another typed", replaced.all { it == '\u0000' })
    }

    /** Counts the autofill sessions ended. */
    @Implements(AutofillManager::class)
    class CountedAutofill : ShadowAutofillManager() {
        @Implementation
        fun cancel() {
            ended++
        }

        companion object {
            var ended = 0
        }
    }

    @Test
    @Config(sdk = [34], shadows = [CountedAutofill::class])
    fun noPasswordManagerIsLeftToOfferToSaveThePassword() {
        fun endedBy(what: String, close: () -> Unit) {
            val before = CountedAutofill.ended
            close()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(what, before + 1, CountedAutofill.ended)
        }
        for (which in listOf(DialogInterface.BUTTON_POSITIVE, DialogInterface.BUTTON_NEGATIVE)) tapBackup().let { endedBy("export, button $which") { it.press(which) } }
        tapBackup().let { endedBy("export, back", it::cancel) }
        for (which in listOf(DialogInterface.BUTTON_NEGATIVE, DialogInterface.BUTTON_NEUTRAL)) restoreLocked().let { endedBy("restore, button $which") { it.press(which) } }
        awaitRestored()
        restoreLocked().let { endedBy("restore, back", it::cancel) }
        val dialog = restoreLocked()
        endedBy("restored") {
            dialog.field().setText("zebra")
            dialog.press(DialogInterface.BUTTON_POSITIVE)
            awaitRestored()
        }
    }

    /** A backup made elsewhere with [password] and volume keys on; here they are off and no share is. */
    private fun madeElsewhere(password: String? = "zebra"): String {
        Prefs(context).volumeKeys = true
        ShareStore(context).put(share)
        val backup = Backup.export(context, deviceId = "elsewhere", password = password?.toCharArray())
        Prefs(context).volumeKeys = false
        ShareStore(context).remove(share.id)
        return backup
    }

    /** Picks the file [content] reads as the backup to restore; the dialog that asked whether to. */
    private fun restore(content: InputStream): AlertDialog {
        val pref = settings().findPreference<Preference>("pref_restore")!!
        pref.onPreferenceClickListener!!.onPreferenceClick(pref)
        shadowOf(Looper.getMainLooper()).idle()
        val confirm = ShadowDialog.getLatestDialog() as AlertDialog
        confirm.press(DialogInterface.BUTTON_POSITIVE)
        shadowOf(context.contentResolver).registerInputStream(uri, content)
        ShadowToast.reset()
        pick()
        return confirm
    }

    /** The dialog that asks for the password, once it follows [earlier]. */
    private fun unlockAfter(earlier: AlertDialog): AlertDialog {
        idleUntil("the password asked for") { ShadowDialog.getLatestDialog() !== earlier }
        return ShadowDialog.getLatestDialog() as AlertDialog
    }

    /** Restores the backup [madeElsewhere], up to the dialog that asks for its password. */
    private fun restoreLocked(): AlertDialog = unlockAfter(restore(madeElsewhere().byteInputStream()))

    /** [text] as a file that gives nothing until [go]. */
    private class HeldFile(text: String) : InputStream() {
        val asked = CountDownLatch(1)
        val go = CountDownLatch(1)
        private val rest = text.byteInputStream()

        private fun hold() {
            asked.countDown()
            go.await()
        }

        override fun read(): Int = hold().let { rest.read() }

        override fun read(b: ByteArray, off: Int, len: Int): Int = hold().let { rest.read(b, off, len) }
    }

    private fun nothingRestored() = !Prefs(context).volumeKeys && ShareStore(context).all().isEmpty()

    private fun awaitRestored(told: Int = R.string.restore_done, language: String = Languages.SYSTEM) {
        idleUntil("the backup told restored") { ShadowToast.getTextOfLatestToast() != null }
        // In the [language] restored, though the screens are not in it yet.
        assertEquals(Locales.speaking(context, language).getString(told), ShadowToast.getTextOfLatestToast())
    }

    private val locales get() = context.getSystemService(LocaleManager::class.java)

    /** Restores a backup made with [settings] over the defaults, then does [next]: the app's language each time a screen was made again meanwhile, and at the end. */
    private fun languagesOnRestoring(next: () -> Unit = {}, settings: Prefs.() -> Unit): List<String> {
        val prefs = Prefs(context).apply(settings)
        val backup = Backup.export(context, deviceId = "elsewhere", password = null)
        val language = prefs.localeTag
        prefs.reset()
        restore(backup.byteInputStream())
        val made = ArrayList<String>()
        (context as Application).registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                made += locales.applicationLocales.toLanguageTags()
            }
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
        awaitRestored(language = language)
        shadowOf(Looper.getMainLooper()).idle()
        next()
        shadowOf(Looper.getMainLooper()).idle()
        return made + locales.applicationLocales.toLanguageTags()
    }

    /** From Android 13 the system does, which Robolectric's does not; one recreated here beside that would keep the old language. */
    @Test
    fun aRestoredLanguageLeavesMakingTheScreenAgainToTheSystem() {
        assertEquals(listOf("pl"), languagesOnRestoring { localeTag = "pl" })
        assertEquals("Przywr\u00F3cono kopi\u0119 zapasow\u0105", ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun aRestoreInTheLanguageShownMakesTheScreenAgain() {
        assertEquals(listOf("", ""), languagesOnRestoring { volumeKeys = true })
        // The device's own, by name: the texts stay as they are.
        assertEquals(listOf("en-US", "en-US"), languagesOnRestoring { localeTag = "en-US" })
    }

    @Test
    fun aRestoredLanguageComesOnlyAfterDarkModeMadeTheScreenAgain() {
        assertEquals(listOf("", "pl"), languagesOnRestoring {
            theme = "dark"
            localeTag = "pl"
        })
    }

    /** A screen lies behind the settings, which are left right after the restore. */
    private fun languagesOnRestoringATheme(tag: String): List<String> {
        Robolectric.buildActivity(AboutActivity::class.java).setup().pause().stop()
        return languagesOnRestoring(next = { controller.pause() }) {
            themePreset = ThemePresets.INK
            localeTag = tag
        }
    }

    @Test
    fun aRestoredThemeMakesTheScreenBehindAgainAsTheSettingsAreLeft() = assertEquals(listOf("", "", ""), languagesOnRestoringATheme("system"))

    @Test
    fun aRestoredThemeAndLanguageLeaveTheScreenBehindToTheSystem() = assertEquals(listOf("pl"), languagesOnRestoringATheme("pl"))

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
    fun turningTheDeviceAsksForThePasswordAgain() {
        val first = restoreLocked()
        first.field().setText("zeb")
        turn()
        assertFalse(first.isShowing)
        val second = unlockAfter(first)
        assertTrue(second.isShowing)
        assertTrue(nothingRestored())
        second.field().setText("zebra")
        second.press(DialogInterface.BUTTON_POSITIVE)
        awaitRestored()
        assertEquals("pw", ShareStore(context).all().single().password)

        // One canceled is not asked for again.
        val canceled = restoreLocked()
        canceled.press(DialogInterface.BUTTON_NEGATIVE)
        turn()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(ShadowDialog.getLatestDialog() === canceled)
        assertTrue(nothingRestored())
    }

    @Test
    fun turningTheDeviceWhileTheFileIsReadStillAsksForThePassword() {
        val file = HeldFile(madeElsewhere())
        val confirm = restore(file)
        awaitUntil("the file read") { file.asked.count == 0L }
        turn()
        file.go.countDown()
        assertTrue(unlockAfter(confirm).isShowing)
    }

    @Test
    fun aRestoreFinishesThoughTheScreenCloses() {
        val file = HeldFile(madeElsewhere(password = null))
        restore(file)
        awaitUntil("the file read") { file.asked.count == 0L }
        val work = work()
        close()
        file.go.countDown()
        idleUntil("the restore done") { work.children.none() }
        assertNull("nothing told", ShadowToast.getTextOfLatestToast())
        assertTrue(Prefs(context).volumeKeys)
        assertEquals(share.id, ShareStore(context).all().single().id)
    }

    @Test
    fun aRestoreThereIsNoRoomForSaysSoAndRestoresTheRest() {
        val backup = madeElsewhere(password = null)
        whileNotStored(context, "shares") {
            restore(backup.byteInputStream())
            awaitRestored(R.string.restore_partly)
        }
        assertTrue(Prefs(context).volumeKeys)
        assertTrue(ShareStore(context).all().isEmpty())
    }

    @Test
    fun aRestoreThereIsNoRoomForSaysSoOnceSettingsAreLeftOrTurned() {
        for (leave in listOf(::close, ::turn)) {
            val file = HeldFile(madeElsewhere(password = null))
            whileNotStored(context, "shares") {
                restore(file)
                awaitUntil("the file read") { file.asked.count == 0L }
                leave()
                file.go.countDown()
                awaitRestored(R.string.restore_partly)
            }
            assertTrue(leave.name, Prefs(context).volumeKeys)
        }
    }

    private val one = BookRef(BookId(1), "/net/s1/one.cbz")

    /** Does [tap] while [one] is still on its way to be marked read, up to where the screen says [told]. */
    private fun whileMarkedRead(told: Int, tap: () -> Unit) {
        whileOnItsWay(AskedWrites.Kind.READ, "/net/s1/one.cbz", { Library(context).setRead(one, true) }, tap)
        assertTrue("what it waits for told", ShadowToast.showedToast(context.getString(R.string.op_waiting)))
        idleUntil("all told") { ShadowToast.getTextOfLatestToast() == context.getString(told) }
    }

    @Test
    fun aMarkStillOnItsWayIsReplacedByTheRestore() {
        Library(context).clearLibraryData()
        val backup = madeElsewhere(password = null)
        whileMarkedRead(R.string.restore_done) { restore(backup.byteInputStream()) }
        assertTrue(Prefs(context).volumeKeys)
        assertFalse(Library(context).isRead(one.id))
    }

    @Test
    fun aMarkStillOnItsWayIsInTheBackupAskedForAfterItAndAClearComesAfterBoth() {
        Library(context).clearLibraryData()
        tapBackup().press(DialogInterface.BUTTON_POSITIVE)
        val out = output()
        var clear: Job? = null
        whileMarkedRead(R.string.backup_done) {
            pick()
            clear = CoroutineScope(AppDispatchers.main).launch { AskedWrites.make(AskedWrites.EVERYTHING) { Library(context).clearLibraryData() } }
        }
        awaitJob("the clear", clear!!)
        assertFalse(Library(context).isRead(one.id))
        assertTrue(Backup.import(context, out.toString("UTF-8")))
        assertTrue(Library(context).isRead(one.id))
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
        val work = work()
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
    fun aBackupIsWrittenThoughSettingsClosesAtOnce() {
        Settings.Secure.putString(context.contentResolver, Settings.Secure.ANDROID_ID, null)
        tapBackup().getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        val asked = shadowOf(shown).nextStartedActivityForResult
        val uri = Uri.parse("content://test.files/closed.json")
        val out = ByteArrayOutputStream()
        shadowOf(context.contentResolver).registerOutputStream(uri, out)
        controller.closeRightAfter { shown.activityResultRegistry.dispatchResult(asked.requestCode, Activity.RESULT_OK, Intent().setData(uri)) }
        idleUntil("the backup written") { out.size() > 0 }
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

    @Test
    fun aBackupThatFailsOnceSettingsAreLeftIsStillTold() {
        deviceId(null)
        tapBackup().press(DialogInterface.BUTTON_POSITIVE)
        val writing = CountDownLatch(1)
        val left = CountDownLatch(1)
        shadowOf(shown.contentResolver).registerOutputStream(uri, object : OutputStream() {
            override fun write(b: Int) {
                writing.countDown()
                left.await()
                throw IOException("write failed: ENOSPC (No space left on device)")
            }
        })
        ShadowToast.reset()
        pick()
        idleUntil("the file written to") { writing.count == 0L }
        close()
        left.countDown()
        idleUntil("the failure told") { ShadowToast.getTextOfLatestToast() != null }
        assertEquals("Couldn't save the backup: Not enough free space", ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun aRestoreThatFailsOnceSettingsAreLeftOrTurnedIsStillTold() {
        for ((how, leave) in mapOf<String, () -> Unit>("left" to ::close, "turned" to ::turn)) {
            val file = HeldFile("no backup")
            restore(file)
            awaitUntil("the file read") { file.asked.count == 0L }
            leave()
            file.go.countDown()
            idleUntil("the failure told, $how") { ShadowToast.getTextOfLatestToast() != null }
            assertEquals(how, context.getString(R.string.restore_failed), ShadowToast.getTextOfLatestToast())
        }
    }

    @Test
    fun turningTheDeviceKeepsWhatIsTypedForABackup() {
        deviceId(null)
        val first = tapBackup()
        first.field().setText("zebra")
        turn()
        assertFalse(first.isShowing)
        val again = ShadowDialog.getLatestDialog() as AlertDialog
        assertTrue(again !== first && again.isShowing)
        assertEquals("zebra", again.field().text.toString())
        assertNull("handed over", ViewModelProvider(fragment())[BackupPassword::class.java].take())
        again.press(DialogInterface.BUTTON_POSITIVE)
        assertNotNull(Backup.read(written())!!.unlock("zebra".toCharArray()))

        tapBackup().without().isChecked = true
        turn()
        val without = ShadowDialog.getLatestDialog() as AlertDialog
        assertTrue(without.without().isChecked)
        assertFalse(without.field().isEnabled)
        // One canceled is not asked again.
        without.press(DialogInterface.BUTTON_NEGATIVE)
        turn()
        assertTrue(ShadowDialog.getLatestDialog() === without)

        val locked = restoreLocked()
        locked.field().setText("zebra")
        turn()
        val unlock = unlockAfter(locked)
        assertEquals("zebra", unlock.field().text.toString())
        unlock.press(DialogInterface.BUTTON_POSITIVE)
        awaitRestored()
        assertEquals("pw", ShareStore(context).all().single().password)
    }
}
