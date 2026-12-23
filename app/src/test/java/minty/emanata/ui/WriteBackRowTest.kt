package minty.emanata.ui

import android.app.Application
import android.content.Context
import android.view.View
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.checkbox.MaterialCheckBox
import minty.emanata.R
import minty.emanata.data.Prefs
import minty.emanata.net.AesGcmBox
import minty.emanata.net.ArchiveAddress
import minty.emanata.net.DocTree
import minty.emanata.net.Remotes
import minty.emanata.net.Share
import minty.emanata.net.ShareBackup
import minty.emanata.net.ShareForm
import minty.emanata.net.SharePath
import minty.emanata.net.ShareStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import javax.crypto.spec.SecretKeySpec

/** Convert's "Write back to share" (#166a A): remembered per share, off for a new one, turned off with a reason where the share cannot be written. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WriteBackRowTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val box = AesGcmBox { SecretKeySpec(ByteArray(32) { it.toByte() }, "AES") }
    private lateinit var store: ShareStore

    @Before
    fun setUp() {
        context.getSharedPreferences("shares", 0).edit().clear().commit()
        store = ShareStore(context, box)
    }

    @After
    fun tearDown() {
        Remotes.serve(emptyList()) { throw AssertionError("no shares") }
    }

    private fun smb(id: String, writeBack: Boolean = false, lost: Boolean = false) =
        Share(id, "Share $id", SharePath("nas.local", 445, "books", "comics"), "user", if (lost) "" else "pw", passwordLost = lost, writeBack = writeBack)

    private fun book(share: Share, name: String = "Book.cbz") = share.root + "/" + name

    /** A Convert sheet's options for books at [paths], with the row bound. */
    private fun sheet(paths: List<String>): Pair<View, WriteBackRow> {
        val activity = Robolectric.buildActivity(AboutActivity::class.java).create().get()
        val view = FileActions.compactOptions(activity, Prefs(activity), skipHidden = false)
        return view to WriteBackRow(view, paths, store, "Device / Converted")
    }

    private fun View.box() = findViewById<MaterialCheckBox>(R.id.convert_write_back)

    private fun View.reason() = findViewById<TextView>(R.id.convert_write_back_why)

    @Test
    fun aCatalogTakesNoNewBooks() {
        val archive = Share(ArchiveAddress.ID, "Catalog", ArchiveAddress, "", "")
        store.put(archive)
        val (view, row) = sheet(listOf(archive.root + "/item/Book.cbz"))
        assertEquals("Online catalogs are read-only", view.reason().text)
        assertEquals(false, view.box().isEnabled)
        assertEquals(emptySet<String>(), row.confirm())
    }

    @Test
    fun booksOnTheDeviceShowNoRow() {
        val (view, row) = sheet(listOf("/sdcard/Books/Book.cbz"))
        assertEquals(View.GONE, view.box().visibility)
        assertEquals(View.GONE, view.reason().visibility)
        assertEquals(emptySet<String>(), row.confirm())
    }

    @Test
    fun aNewShareStartsOffAndTheChoiceIsKeptForThatShare() {
        val a = smb("a1")
        val b = smb("b2")
        store.put(a)
        store.put(b)
        val (view, row) = sheet(listOf(book(a), book(a, "Other.cbz")))
        assertEquals(View.VISIBLE, view.box().visibility)
        assertTrue(view.box().isEnabled)
        assertFalse(view.box().isChecked)
        view.box().isChecked = true
        assertEquals(setOf("a1"), row.confirm())
        assertTrue(store.get("a1")!!.writeBack)
        assertFalse(store.get("b2")!!.writeBack)
        // The next sheet for that share starts as confirmed; another share's stays off.
        assertTrue(sheet(listOf(book(a))).first.box().isChecked)
        assertFalse(sheet(listOf(book(b))).first.box().isChecked)
    }

    @Test
    fun untickedIsKeptToo() {
        val a = smb("a1", writeBack = true)
        store.put(a)
        val (view, row) = sheet(listOf(book(a)))
        assertTrue(view.box().isChecked)
        view.box().isChecked = false
        assertEquals(emptySet<String>(), row.confirm())
        assertFalse(store.get("a1")!!.writeBack)
    }

    @Test
    fun aFolderFromAnotherAppIsShownOffWithTheReason() {
        val docs = Share("d1", "Comics", DocTree("content://some.app.documents/tree/top%3AComics"), "", "", writeBack = true)
        store.put(docs)
        val (view, row) = sheet(listOf(book(docs)))
        assertEquals(View.VISIBLE, view.box().visibility)
        assertFalse(view.box().isEnabled)
        assertFalse(view.box().isChecked)
        assertEquals(View.VISIBLE, view.reason().visibility)
        assertEquals("Folders from other apps are read-only here", view.reason().text.toString())
        assertEquals(emptySet<String>(), row.confirm())
        // Turned off for a reason, the stored choice is left as it was.
        assertTrue(store.get("d1")!!.writeBack)
    }

    @Test
    fun aShareWhosePasswordIsLostIsShownOffWithTheReason() {
        val a = smb("a1", writeBack = true, lost = true)
        store.put(a)
        val (view, _) = sheet(listOf(book(a)))
        assertFalse(view.box().isEnabled)
        assertFalse(view.box().isChecked)
        assertEquals("Enter the share's password again first", view.reason().text.toString())
    }

    private fun View.saved() = findViewById<TextView>(R.id.convert_saved_in)

    @Test
    fun severalSharesHaveOneBoxTickedWhenAllAre() {
        val a = smb("a1", writeBack = true)
        val b = smb("b2")
        store.put(a)
        store.put(b)
        val (view, row) = sheet(listOf(book(a), book(b), "/sdcard/Books/Book.cbz"))
        assertEquals(View.VISIBLE, view.box().visibility)
        assertFalse(view.box().isChecked)
        assertEquals(View.VISIBLE, view.saved().visibility)
        view.box().isChecked = true
        assertEquals(View.GONE, view.saved().visibility)
        assertEquals(setOf("a1", "b2"), row.confirm())
        assertTrue(store.get("b2")!!.writeBack)
        assertTrue(sheet(listOf(book(a), book(b))).first.box().isChecked)
    }

    @Test
    fun aShareThatCannotBeWrittenIsLeftOutOfTheOthersChoice() {
        val a = smb("a1", writeBack = true)
        val docs = Share("d1", "Comics", DocTree("content://some.app.documents/tree/top%3AComics"), "", "")
        store.put(a)
        store.put(docs)
        val (view, row) = sheet(listOf(book(a), book(docs)))
        assertTrue(view.box().isEnabled)
        assertTrue(view.box().isChecked)
        // Its new files go to the device all the same.
        assertEquals("Folders from other apps are read-only here", view.reason().text.toString())
        assertEquals("New files of books on shares go to Device / Converted; the books there stay as they are", view.saved().text.toString())
        assertEquals(View.VISIBLE, view.saved().visibility)
        assertEquals(setOf("a1"), row.confirm())
        assertFalse(store.get("d1")!!.writeBack)
    }

    @Test
    fun theChoiceSurvivesTheStoreABackupAndAnEdit() {
        store.put(smb("a1", writeBack = true))
        assertTrue(ShareStore(context, box).get("a1")!!.writeBack)
        assertTrue(ShareBackup.import(ShareBackup.export(store.all(), null, withPasswords = false), null).single().writeBack)
        // Editing the share keeps it; a new share is off.
        val edited = ShareForm.build("Renamed", "nas.local/books/comics", "user", "", store.get("a1")) as ShareForm.Result.Ok
        assertTrue(edited.share.writeBack)
        val added = ShareForm.build("New", "nas.local/books", "", "", null) as ShareForm.Result.Ok
        assertFalse(added.share.writeBack)
    }
}
