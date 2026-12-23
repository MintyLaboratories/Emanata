package minty.emanata.ui

import android.app.Application
import android.os.Environment
import android.os.Looper
import android.text.format.Formatter
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.materialswitch.MaterialSwitch
import minty.emanata.R
import minty.emanata.data.Library
import minty.emanata.data.Prefs
import minty.emanata.files.ConvertRates
import minty.emanata.files.FileWork
import minty.emanata.net.AesGcmBox
import minty.emanata.net.DocTree
import minty.emanata.net.FakeRemoteFs
import minty.emanata.net.Metered
import minty.emanata.net.MeteredStart
import minty.emanata.net.RemoteFs
import minty.emanata.net.Remotes
import minty.emanata.net.ShareStore
import minty.emanata.reader.Fixtures
import minty.emanata.reader.Fixtures.entry
import minty.emanata.testing.idleUntil
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast
import java.io.File
import javax.crypto.spec.SecretKeySpec

/** The Convert sheet for books on shares: Write back, what it does to In place and the time, a metered connection, and where new files went. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FileActionsShareConvertTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var context: Application
    private lateinit var prefs: Prefs
    private lateinit var store: ShareStore
    private lateinit var controller: ActivityController<AboutActivity>
    private lateinit var actions: FileActions
    private lateinit var shared: File
    private lateinit var output: File
    private val saved = ArrayList<Pair<String, String>>()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        for (name in listOf("ui", "library", "shares")) context.getSharedPreferences(name, 0).edit().clear().commit()
        FileWork.reset()
        ConvertRates.reset(context)
        ShareStore.defaultBox = AesGcmBox { SecretKeySpec(ByteArray(32) { it.toByte() }, "AES") }
        store = ShareStore(context)
        prefs = Prefs(context)
        output = File(Environment.getExternalStorageDirectory(), "Comics").apply { mkdirs() }
        prefs.outputLocation = output.path
        shared = tmp.newFolder("share")
        for (name in listOf("Book.cbr", "Other.cbr")) File(shared, name).writeBytes(Fixtures.rar5Bytes(*Array(3) { entry("0$it.jpg", ByteArray(4000) { b -> (b + it).toByte() }) }, solid = true))
        val docs = FakeRemoteFs.share().copy(id = "d1", path = DocTree("content://provider/tree/books"))
        store.put(FakeRemoteFs.share())
        store.put(docs)
        val fake = FakeRemoteFs(shared)
        Remotes.serve({ store.all() }) { fake }
        controller = Robolectric.buildActivity(AboutActivity::class.java).create()
        actions = FileActions(controller.get(), Library(context), prefs, { "Device" }, {}, {}, onSaved = { text, path -> saved += text to path })
        controller.start().resume()
    }

    @After
    fun tearDown() {
        metered(false)
        settle()
        controller.pause().stop().destroy()
        Remotes.serve(emptyList()) { throw AssertionError("no shares") }
    }

    private fun metered(on: Boolean) {
        Metered.probe = { Metered.Link(connected = true, notMetered = !on, activeMetered = on, cellular = on) }
        Metered.forget()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun settle() = idleUntil("every operation done") { !actions.busy && FileWork.operations.value.isEmpty() }

    private fun shown(): AlertDialog? = (ShadowDialog.getLatestDialog() as? AlertDialog)?.takeIf { it.isShowing }

    /** The Repack sheet for [paths]. */
    private fun sheet(vararg paths: String = arrayOf(BOOK)): AlertDialog {
        actions.rebuild(paths.toList(), FileJobs.Rebuild.REPACK)
        return shown()!!
    }

    private fun AlertDialog.inPlace() = findViewById<MaterialSwitch>(R.id.compact_in_place)!!

    private fun AlertDialog.back() = findViewById<MaterialCheckBox>(R.id.convert_write_back)!!

    private fun AlertDialog.time() = findViewById<TextView>(R.id.convert_estimate)!!.text.toString()

    private fun AlertDialog.go() {
        getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
    }

    private fun names() = shared.list()!!.sorted()

    @Test
    fun inPlaceNeedsWriteBackAndComesBackWithItAsItWas() {
        prefs.compactInPlace = true
        val sheet = sheet()
        assertFalse(sheet.inPlace().isEnabled)
        assertFalse(sheet.inPlace().isChecked)
        sheet.back().isChecked = true
        assertTrue(sheet.inPlace().isEnabled)
        assertTrue(sheet.inPlace().isChecked)
        sheet.back().isChecked = false
        assertFalse(sheet.inPlace().isChecked)
        sheet.go()
        settle()
        assertTrue("the choice for the device's books stays", prefs.compactInPlace)
        assertEquals(listOf("Book.cbr", "Other.cbr"), names())
    }

    @Test
    fun withADeviceBookAmongThemInPlaceStaysOffered() {
        val local = tmp.newFile("Local.cbr")
        val sheet = sheet(BOOK, local.path)
        assertTrue(sheet.inPlace().isEnabled)
        sheet.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
    }

    @Test
    fun tickedTheChoiceReachesTheJobAndIsRemembered() {
        val sheet = sheet()
        sheet.back().isChecked = true
        sheet.inPlace().isChecked = true
        sheet.go()
        settle()
        assertEquals(listOf("Book.cbz", "Other.cbr"), names())
        assertTrue(store.get("s1")!!.writeBack)
        assertEquals(context.resources.getQuantityString(R.plurals.repacked_count, 1, 1), ShadowToast.getTextOfLatestToast())
        assertEquals(emptyList<Pair<String, String>>(), saved)
        // What the copy here took is the device's speed; the share's is only what crossed.
        val rates = ConvertRates.get(context).encode().lines().map { it.substringBefore('=') }
        assertEquals(listOf("read/share:s1/other", "write/share:s1/upload"), rates.filter { "share:" in it }.sorted())
        assertTrue("$rates", "write/device/repack" in rates)
    }

    @Test
    fun untickedTheMessageSaysWhereTheNewFileIsAndLeadsThere() {
        val sheet = sheet()
        assertEquals(context.getString(R.string.convert_saved_in, "Device / Comics / Converted"), sheet.findViewById<TextView>(R.id.convert_saved_in)!!.text.toString())
        sheet.go()
        settle()
        assertEquals(listOf("Book.cbr", "Other.cbr"), names())
        val made = File(output, "!Converted/Book.cbz")
        assertTrue(made.isFile)
        val repacked = context.resources.getQuantityString(R.plurals.repacked_count, 1, 1)
        assertEquals(listOf("$repacked; 1 new file is in Device / Comics / Converted" to made.absolutePath), saved)
    }

    @Test
    fun theTimeFollowsTheBox() {
        // Slow enough for its upload to show in minutes.
        java.io.RandomAccessFile(File(shared, "Large.cbr"), "rw").use { it.setLength(1_000_000_000) }
        val sheet = sheet("/net/s1/Large.cbr")
        idleUntil("the time told") { sheet.time().any(Char::isDigit) }
        val here = sheet.time()
        sheet.back().isChecked = true
        idleUntil("the time told anew") { sheet.time().any(Char::isDigit) }
        assertTrue("$here, then ${sheet.time()}", sheet.time() != here)
        sheet.back().isChecked = false
        idleUntil("the time told again") { sheet.time().any(Char::isDigit) }
        assertEquals(here, sheet.time())
        sheet.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
    }

    @Test
    fun blockedOnAMeteredConnectionNothingIsAsked() {
        metered(true)
        prefs.meteredStart = MeteredStart.BLOCK
        ShadowDialog.reset()
        actions.rebuild(listOf(BOOK), FileJobs.Rebuild.REPACK)
        assertNull(shown())
        assertEquals(context.getString(R.string.convert_blocked), ShadowToast.getTextOfLatestToast())
        // A folder another app serves is left to that app.
        sheet("/net/d1/Book.cbr").getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
    }

    @Test
    fun askWeighsTheFetchAndForABookWrittenBackTheUploadAndItsCheck() {
        metered(true)
        prefs.meteredWarnMb = 1
        java.io.RandomAccessFile(File(shared, "Half.cbr"), "rw").use { it.setLength(500_000) }
        // Fetched only: under the size.
        sheet("/net/s1/Half.cbr").go()
        settle()
        assertNull(shown())
        // Written back it crosses three times.
        val sheet = sheet("/net/s1/Half.cbr")
        sheet.back().isChecked = true
        sheet.go()
        idleUntil("asked") { shown() != null }
        val size = Formatter.formatShortFileSize(context, 1_500_000)
        assertEquals(context.getString(R.string.convert_large_msg, size), shown()!!.findViewById<TextView>(android.R.id.message)!!.text.toString())
        shown()!!.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        idle()
        assertTrue(FileWork.operations.value.isEmpty())
        prefs.meteredStart = MeteredStart.ALLOW
        sheet("/net/s1/Book.cbr").go()
        settle()
        assertTrue(File(shared, "Book.cbz").isFile)
    }

    @Test
    fun askWeighsABookListedWithoutASizeToo() {
        metered(true)
        prefs.meteredWarnMb = 1
        java.io.RandomAccessFile(File(shared, "Told.cbr"), "rw").use { it.setLength(1_300_000) }
        val fake = FakeRemoteFs(shared)
        Remotes.serve({ store.all() }) {
            object : RemoteFs by fake {
                override fun stat(path: String) = fake.stat(path)?.copy(size = -1, about = if (path == "Book.cbr") 2_000_000 else -1)
            }
        }
        for ((name, bytes) in listOf("Book.cbr" to 2_000_000L, "Told.cbr" to 1_300_000L)) {
            sheet("/net/s1/$name").go()
            idleUntil("asked about $name") { !actions.busy && shown() != null }
            assertEquals(context.getString(R.string.convert_large_msg, Formatter.formatShortFileSize(context, bytes)), shown()!!.findViewById<TextView>(android.R.id.message)!!.text.toString())
            shown()!!.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
            idle()
        }
    }

    @Test
    fun convertAnywayConverts() {
        metered(true)
        prefs.meteredWarnMb = 1
        File(shared, "Book.cbr").writeBytes(Fixtures.rar5Bytes(entry("1.jpg", ByteArray(1_200_000) { it.toByte() })))
        var confirmed = 0
        actions.rebuild(listOf(BOOK), FileJobs.Rebuild.REPACK) { confirmed++ }
        shown()!!.go()
        idleUntil("asked") { shown() != null }
        assertEquals("the selection stays while asked", 0, confirmed)
        shown()!!.go()
        settle()
        assertEquals(1, confirmed)
        assertTrue(File(output, "!Converted/Book.cbz").isFile)
    }

    /** Tells the outcome of work with [summary]. */
    private fun told(outcome: FileWork.Outcome): String {
        saved.clear()
        ShadowToast.reset()
        FileWork.start(FileWork.Kind.REPACK, "Book.cbz", 2) { outcome }
        settle()
        return saved.singleOrNull()?.first ?: ShadowToast.getTextOfLatestToast()
    }

    @Test
    fun eachOutcomeSaysWhereItsFilesAre() {
        val folder = File(output, "!Converted").path
        val files = listOf("$folder/A.cbz", "$folder/B.cbz", "$folder/C.cbz")
        val lost = minty.emanata.net.RemoteException(minty.emanata.net.RemoteException.Reason.UNREACHABLE)
        assertEquals(
            "Could not finish: Not reachable; 1 new file couldn't be written back and is in Device / Comics / Converted",
            told(FileWork.Outcome.Failed(lost, 0, 1, summary = FileWork.Summary(0, onDevice = FileWork.OnDevice(folder, files.take(1), instead = 1))))
        )
        assertEquals(files[0], saved.single().second)
        assertEquals(
            "Repacked 3 books as CBZ; 1 new file is in Device / Comics / Converted; 2 new files couldn't be written back and are in Device / Comics / Converted",
            told(FileWork.Outcome.Done(files[0], count = 3, summary = FileWork.Summary(0, onDevice = FileWork.OnDevice(folder, files, instead = 2))))
        )
        assertEquals(
            "Repacked 1 book as CBZ; 1 new file is in Device / Comics / Converted, as Output location can't be written to now",
            told(FileWork.Outcome.Done(files[0], summary = FileWork.Summary(0, onDevice = FileWork.OnDevice(folder, files.take(1), fellBack = true))))
        )
        assertEquals(
            "Repacked 1 book as CBZ; couldn't delete Book.cbr, so it is still there beside its new file",
            told(FileWork.Outcome.Done("/net/s1/Book.cbz", summary = FileWork.Summary(0, originalsKept = listOf("Book.cbr"))))
        )
    }

    private companion object {
        const val BOOK = "/net/s1/Book.cbr"
    }
}
