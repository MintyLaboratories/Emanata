package minty.emanata.ui

import android.app.Application
import android.content.DialogInterface
import android.os.Looper
import android.text.format.Formatter
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import minty.emanata.R
import minty.emanata.data.Library
import minty.emanata.data.Prefs
import minty.emanata.files.FileClipboard
import minty.emanata.files.FileWork
import minty.emanata.net.DocTree
import minty.emanata.net.FakeRemoteFs
import minty.emanata.net.Metered
import minty.emanata.net.MeteredStart
import minty.emanata.net.MeteredUse
import minty.emanata.net.RemoteFs
import minty.emanata.net.RemoteStat
import minty.emanata.net.Remotes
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
import java.io.RandomAccessFile

/** Copy and move to or from a share on a metered connection follow "Actions I start on metered connections". */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FileActionsMeteredTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var context: Application
    private lateinit var prefs: Prefs
    private lateinit var controller: ActivityController<AboutActivity>
    private lateinit var actions: FileActions
    private val finished = ArrayList<FileWork.Outcome>()

    /** The share's folder, served as /net/s1 and, as a folder another app serves, /net/d1. */
    private lateinit var shared: File

    /** A folder on the device to paste into. */
    private lateinit var dest: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        prefs = Prefs(context)
        // Asks above 1 MB.
        prefs.meteredWarnMb = 1
        FileWork.reset()
        shared = tmp.newFolder("share")
        RandomAccessFile(File(shared, "Large.cbz"), "rw").use { it.setLength(2_000_000) }
        File(shared, "Small.cbz").writeBytes(ByteArray(10))
        val fake = FakeRemoteFs(shared)
        val docs = FakeRemoteFs.share().copy(id = "d1", path = DocTree("content://provider/tree/books"))
        Remotes.serve(listOf(FakeRemoteFs.share(), docs)) { fake }
        dest = tmp.newFolder("Dest")
        controller = Robolectric.buildActivity(AboutActivity::class.java).create()
        actions = FileActions(controller.get(), Library(context), prefs, { "Device" }, { finished += it }, {})
        controller.start().resume()
        metered(true)
    }

    @After
    fun tearDown() {
        metered(false)
        idleUntil("every operation done") { FileWork.operations.value.isEmpty() }
        controller.pause().stop().destroy()
        FileClipboard.clear()
        Remotes.serve(emptyList()) { throw AssertionError("no shares") }
    }

    private fun metered(on: Boolean) {
        Metered.probe = { Metered.Link(connected = true, notMetered = !on, activeMetered = on, cellular = on) }
        Metered.forget()
    }

    private fun shown(): AlertDialog? = (ShadowDialog.getLatestDialog() as? AlertDialog)?.takeIf { it.isShowing }

    /** Picks up [paths] and pastes them into [into]. */
    private fun paste(vararg paths: String, into: File = dest, move: Boolean = false) {
        ShadowDialog.reset()
        ShadowToast.reset()
        actions.pickUp(paths.map { FileClipboard.Item(it, File(it).isDirectory) }, move)
        actions.paste(into)
        shadowOf(Looper.getMainLooper()).idle()
    }

    /** Waits for the paste under way to finish. */
    private fun pasted() {
        idleUntil("the paste finished") { finished.isNotEmpty() }
        idleUntil("every operation done") { FileWork.operations.value.isEmpty() }
        finished.clear()
    }

    @Test
    fun blockAndNonePasteNothingToOrFromAShareAndSaySo() {
        prefs.meteredStart = MeteredStart.BLOCK
        paste("/net/s1/Small.cbz")
        assertEquals(context.getString(R.string.paste_blocked), ShadowToast.getTextOfLatestToast())
        assertNull(shown())
        // The pick stays for later.
        assertEquals(1, FileClipboard.clips.value.size)
        val local = File(tmp.root, "a.cbz").apply { writeBytes(ByteArray(10)) }
        FileClipboard.clear()
        paste(local.absolutePath, into = Remotes.file("/net/s1"))
        assertEquals(context.getString(R.string.paste_blocked), ShadowToast.getTextOfLatestToast())
        assertFalse(File(shared, "a.cbz").exists())
        FileClipboard.clear()
        // None blocks it whatever the choice.
        prefs.meteredStart = MeteredStart.ALLOW
        prefs.meteredUse = MeteredUse.NONE
        paste("/net/s1/Small.cbz")
        assertEquals(context.getString(R.string.paste_blocked), ShadowToast.getTextOfLatestToast())
        FileClipboard.clear()
        // On the device, or off a metered connection, it pastes.
        paste(local.absolutePath)
        pasted()
        assertTrue(File(dest, "a.cbz").exists())
        metered(false)
        paste("/net/s1/Small.cbz")
        pasted()
        assertTrue(File(dest, "Small.cbz").exists())
    }

    @Test
    fun askAsksAboveTheSizeAndPasteAnywayPastes() {
        paste("/net/s1/Large.cbz")
        idleUntil("asked") { shown() != null }
        val dialog = shown()!!
        val size = Formatter.formatShortFileSize(context, 2_000_000)
        assertEquals(context.getString(R.string.paste_large_msg, "Large.cbz", size), dialog.findViewById<TextView>(android.R.id.message)!!.text.toString())
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(File(dest, "Large.cbz").exists())
        assertEquals(1, FileClipboard.clips.value.size)
        actions.paste(dest)
        idleUntil("asked again") { shown() != null }
        shown()!!.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        pasted()
        assertEquals(2_000_000, File(dest, "Large.cbz").length())
    }

    @Test
    fun askPastesSmallOnesAndMovesWithinTheShareAtOnce() {
        paste("/net/s1/Small.cbz")
        pasted()
        assertTrue(File(dest, "Small.cbz").exists())
        // A move within the share is a rename: nothing crosses the connection.
        File(shared, "Shelf").mkdir()
        paste("/net/s1/Large.cbz", into = Remotes.file("/net/s1/Shelf"), move = true)
        pasted()
        assertTrue(File(shared, "Shelf/Large.cbz").exists())
        assertNull(shown())
    }

    @Test
    fun aFolderAnotherAppServesIsLeftToItsApp() {
        prefs.meteredStart = MeteredStart.BLOCK
        paste("/net/d1/Small.cbz")
        pasted()
        assertTrue(File(dest, "Small.cbz").exists())
        prefs.meteredStart = MeteredStart.ASK
        paste("/net/d1/Large.cbz")
        pasted()
        assertTrue(File(dest, "Large.cbz").exists())
    }

    @Test
    fun booksListedWithoutASizeAreAskedForIt() {
        val fake = FakeRemoteFs(shared)
        fun RemoteStat.unsized() = if (isDirectory) this else copy(size = -1, about = if (name == "Listed.cbz") 3_000_000 else -1)
        Remotes.serve(listOf(FakeRemoteFs.share())) {
            object : RemoteFs by fake {
                override fun stat(path: String) = fake.stat(path)?.unsized()
                override fun list(path: String) = fake.list(path).map { it.unsized() }
                override fun list(path: String, unread: (name: String) -> Unit) = list(path)
            }
        }
        val folder = File(shared, "Series").apply { mkdir() }
        File(folder, "Listed.cbz").writeBytes(ByteArray(10))
        RandomAccessFile(File(folder, "Told.cbz"), "rw").use { it.setLength(600_000) }
        paste("/net/s1/Large.cbz", "/net/s1/Series")
        idleUntil("asked") { shown() != null }
        // As listed where told, else as the file itself tells.
        val size = Formatter.formatShortFileSize(context, 5_600_000)
        assertEquals(context.resources.getQuantityString(R.plurals.paste_large_many_msg, 2, 2, size), shown()!!.findViewById<TextView>(android.R.id.message)!!.text.toString())
        shown()!!.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        FileClipboard.clear()
        paste("/net/s1/Small.cbz")
        pasted()
        assertTrue(File(dest, "Small.cbz").exists())
    }

    @Test
    fun aFolderIsWeighedByWhatItHolds() {
        val folder = File(shared, "Series").apply { mkdir() }
        RandomAccessFile(File(folder, "1.cbz"), "rw").use { it.setLength(600_000) }
        RandomAccessFile(File(folder, "2.cbz"), "rw").use { it.setLength(600_000) }
        ShadowDialog.reset()
        actions.pickUp(listOf(FileClipboard.Item("/net/s1/Series", true), FileClipboard.Item("/net/s1/Small.cbz", false)), false)
        actions.paste(dest)
        idleUntil("asked") { shown() != null }
        val size = Formatter.formatShortFileSize(context, 1_200_010)
        assertEquals(
            context.resources.getQuantityString(R.plurals.paste_large_many_msg, 2, 2, size),
            shown()!!.findViewById<TextView>(android.R.id.message)!!.text.toString()
        )
    }
}
