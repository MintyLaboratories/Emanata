package minty.emanata.ui

import android.app.Application
import android.content.Context
import android.content.DialogInterface
import android.os.Environment
import android.os.Looper
import android.view.View
import android.widget.CheckBox
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.button.MaterialButton
import minty.emanata.R
import minty.emanata.data.BookId
import minty.emanata.data.BookRef
import minty.emanata.data.Bookmark
import minty.emanata.data.Library
import minty.emanata.data.StorageRoots
import minty.emanata.net.FakeRemoteFs
import minty.emanata.net.RemoteFs
import minty.emanata.net.Remotes
import minty.emanata.testing.allFilesAccess
import minty.emanata.testing.bookId
import minty.emanata.testing.closeRightAfter
import minty.emanata.testing.idleUntil
import minty.emanata.testing.refuseDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
import org.robolectric.shadows.ShadowToast
import java.io.File
import java.io.IOException

/** Books found nowhere are listed, ticked, and forgotten only once confirmed. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MissingBooksActivityTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var library: Library

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext<Application>()
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit().clear().commit()
        library = Library(context)
        Environment.getExternalStorageDirectory().mkdirs()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    @Test
    fun aBookFoundNowhereIsListedTickedAndForgottenOnceConfirmed() {
        val root = Environment.getExternalStorageDirectory()
        val gone = BookRef(BookId(0x0123), File(root, "Comics/Gone/gone.cbz").path)
        library.setRead(gone, true)
        library.addHistory(minty.emanata.data.HistoryItem(gone.path, "gone.cbz", 1, 5, 1, gone.id))

        val activity = Robolectric.buildActivity(MissingBooksActivity::class.java).setup().get()
        val list = activity.findViewById<RecyclerView>(R.id.cleanup_list)
        idleUntil("the missing book's row") { list.adapter!!.itemCount == 1 && list.childCount == 1 }
        val row = list.getChildAt(0)
        assertEquals("gone.cbz", row.findViewById<TextView>(R.id.title).text.toString())
        assertTrue(row.findViewById<TextView>(R.id.subtitle).text.contains("Read"))
        assertTrue(row.findViewById<CheckBox>(R.id.check).isChecked)

        val forget = activity.findViewById<MaterialButton>(R.id.cleanup_delete)
        assertEquals(context.getString(R.string.missing_forget_n, 1), forget.text.toString())
        forget.performClick()
        idle()
        val confirm = ShadowDialog.getLatestDialog() as AlertDialog
        assertTrue(confirm.findViewById<TextView>(android.R.id.message)!!.text.startsWith("Favorite, read and Dropped marks"))
        confirm.getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
        idle()
        assertTrue(library.hasData(gone.id))

        forget.performClick()
        idle()
        (ShadowDialog.getLatestDialog() as AlertDialog).getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        idleUntil("the book forgotten and its row gone") { !library.hasData(gone.id) && list.adapter!!.itemCount == 0 }
        assertFalse(library.hasData(gone.id))
        assertTrue(library.history().isEmpty())
    }

    /** The list may be old by the time Forget is tapped. */
    @Test
    fun aBookPutBackSinceTheScanIsNotForgotten() {
        val folder = File(Environment.getExternalStorageDirectory(), "Comics").apply { mkdirs() }
        val file = File(folder, "back.cbz").apply { writeBytes(ByteArray(600) { (it * 7).toByte() }) }
        val back = BookRef(bookId(file), file.path)
        val gone = BookRef(BookId(0x0d01), File(folder, "gone.cbz").path)
        library.setRead(back, true)
        library.setRead(gone, true)
        val bytes = file.readBytes()
        assertTrue(file.delete())
        val activity = Robolectric.buildActivity(MissingBooksActivity::class.java).setup().get()
        val list = activity.findViewById<RecyclerView>(R.id.cleanup_list)
        val forget = activity.findViewById<MaterialButton>(R.id.cleanup_delete)
        idleUntil("both missing books ticked") { list.childCount == 2 && forget.text.toString() == context.getString(R.string.missing_forget_n, 2) }

        file.writeBytes(bytes)
        library.addBookmark(Bookmark(back.path, "back.cbz", 3, "new", 5, back.id))
        library.seen(back)
        ShadowToast.reset()
        forget.performClick()
        idle()
        (ShadowDialog.getLatestDialog() as AlertDialog).getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        idleUntil("the rows gone") { list.adapter!!.itemCount == 0 && !library.hasData(gone.id) }

        assertEquals(listOf("new"), library.bookmarksFor(back.id).map { it.note })
        assertTrue(library.isRead(back.id))
        assertEquals(context.resources.getQuantityString(R.plurals.missing_forgotten, 1, 1), ShadowToast.getTextOfLatestToast())
        assertEquals(View.GONE, activity.findViewById<View>(R.id.cleanup_progress).visibility)
        assertFalse(forget.isEnabled)
        assertTrue(file.delete())
    }

    /** The file there now may be the book, edited. */
    @Test
    fun aBookWhosePathHoldsAnotherFileSinceTheScanStaysListedUnticked() {
        val file = File(Environment.getExternalStorageDirectory(), "Comics/edited.cbz").apply { parentFile!!.mkdirs() }
        val book = BookRef(BookId(0x0d02), file.path)
        library.setRead(book, true)
        val activity = Robolectric.buildActivity(MissingBooksActivity::class.java).setup().get()
        val list = activity.findViewById<RecyclerView>(R.id.cleanup_list)
        val forget = activity.findViewById<MaterialButton>(R.id.cleanup_delete)
        idleUntil("the missing book ticked") { list.childCount == 1 && forget.isEnabled }
        file.writeBytes(ByteArray(300) { 9 })
        forget.performClick()
        idle()
        (ShadowDialog.getLatestDialog() as AlertDialog).getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        idleUntil("the row unticked, saying why") {
            list.childCount == 1 && list.getChildAt(0).findViewById<TextView>(R.id.subtitle).text.endsWith(context.getString(R.string.missing_changed))
        }
        assertFalse(list.getChildAt(0).findViewById<CheckBox>(R.id.check).isChecked)
        assertFalse(forget.isEnabled)
        assertTrue(library.isRead(book.id))
        assertTrue(file.delete())
    }

    @Test
    fun aBookKeptOnlyAsDroppedIsListedAndTheConfirmationNamesTheMark() {
        val root = Environment.getExternalStorageDirectory()
        val gone = BookRef(BookId(0x0789), File(root, "Comics/dropped.cbz").path)
        library.setDropped(listOf(gone), true)

        val activity = Robolectric.buildActivity(MissingBooksActivity::class.java).setup().get()
        val list = activity.findViewById<RecyclerView>(R.id.cleanup_list)
        idleUntil("the missing book's row") { list.adapter!!.itemCount == 1 && list.childCount == 1 }
        assertTrue(list.getChildAt(0).findViewById<TextView>(R.id.subtitle).text.contains("Dropped"))

        activity.findViewById<MaterialButton>(R.id.cleanup_delete).performClick()
        idle()
        val confirm = ShadowDialog.getLatestDialog() as AlertDialog
        assertTrue(confirm.findViewById<TextView>(android.R.id.message)!!.text.contains("Dropped marks"))
        confirm.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        idleUntil("the book forgotten") { !library.hasData(gone.id) }
        assertFalse(library.isDropped(gone.id))
    }

    @Test
    fun aBookOfAShareThatHoldsNoneAnyMoreSaysWhyItIsUnticked() {
        Remotes.serve(listOf(FakeRemoteFs.share())) { FakeRemoteFs(tmp.root) }
        try {
            library.setRead(BookRef(BookId(0x0c01), "/net/s1/Series/a.cbz"), true)
            val activity = Robolectric.buildActivity(MissingBooksActivity::class.java).setup().get()
            val list = activity.findViewById<RecyclerView>(R.id.cleanup_list)
            idleUntil("the missing book's row") { list.childCount == 1 }
            val row = list.getChildAt(0)
            assertFalse(row.findViewById<CheckBox>(R.id.check).isChecked)
            val said = row.findViewById<TextView>(R.id.subtitle).text.toString()
            assertTrue(said, said.endsWith("\n" + context.getString(R.string.missing_bare)))
        } finally {
            Remotes.serve(emptyList()) { throw AssertionError("no shares") }
        }
    }

    /** On a share that holds another book, so none is unticked for its location holding none. */
    @Test
    @Config(qualifiers = "w800dp-h1280dp")
    fun aBookUntickedForItsFileOrFolderSaysSo() {
        val fs = FakeRemoteFs(tmp.root)
        val listed = object : RemoteFs by fs {
            override fun list(path: String, unread: (name: String) -> Unit) = fs.list(path, unread).map { if (it.name == "Linked") it.copy(isLink = true) else it }
        }
        Remotes.serve(listOf(FakeRemoteFs.share())) { listed }
        try {
            for ((path, size) in listOf("top.cbz" to 300, ".kept/closed.cbz" to 800, "Linked/there.cbz" to 500)) {
                File(tmp.root, path).apply { parentFile!!.mkdirs() }.writeBytes(ByteArray(size) { 4 })
            }
            fs.step = { what, done -> if (!done && what.startsWith("open .kept")) throw IOException("Refused") }
            val books = listOf(".kept/closed.cbz", "Linked/gone.cbz", "Series/gone.cbz").mapIndexed { i, path -> BookRef(BookId(0x0c11L + i), "/net/s1/$path") }
            library.setReadMany(books, true)
            val activity = Robolectric.buildActivity(MissingBooksActivity::class.java).setup().get()
            val list = activity.findViewById<RecyclerView>(R.id.cleanup_list)
            idleUntil("the missing books' rows") { list.childCount == books.size }
            val said = (0 until list.childCount).map(list::getChildAt).map { row ->
                row.findViewById<TextView>(R.id.subtitle).text.lines().last() to row.findViewById<CheckBox>(R.id.check).isChecked
            }.toSet()
            assertEquals(
                setOf(
                    "Not selected: the file at its path couldn't be read" to false,
                    "Not selected: it was last in a linked folder, which isn't searched" to false,
                    context.getString(R.string.kept_read) to true
                ),
                said
            )
        } finally {
            Remotes.serve(emptyList()) { throw AssertionError("no shares") }
        }
    }

    @Test
    fun untickingLeavesABookBe() {
        val root = Environment.getExternalStorageDirectory()
        val gone = BookRef(BookId(0x0456), File(root, "Comics/gone.cbz").path)
        library.setRead(gone, true)
        val activity = Robolectric.buildActivity(MissingBooksActivity::class.java).setup().get()
        val list = activity.findViewById<RecyclerView>(R.id.cleanup_list)
        idleUntil("the missing book's row") { list.childCount == 1 }
        list.getChildAt(0).performClick()
        assertFalse(list.getChildAt(0).findViewById<CheckBox>(R.id.check).isChecked)
        assertFalse(activity.findViewById<MaterialButton>(R.id.cleanup_delete).isEnabled)
    }

    @Test
    fun aBookUntickedStaysUntickedAfterOthersAreForgotten() {
        val root = Environment.getExternalStorageDirectory()
        val first = BookRef(BookId(0x0a01), File(root, "Comics/a.cbz").path)
        val second = BookRef(BookId(0x0a02), File(root, "Comics/b.cbz").path)
        library.setRead(first, true)
        library.setRead(second, true)
        val activity = Robolectric.buildActivity(MissingBooksActivity::class.java).setup().get()
        val list = activity.findViewById<RecyclerView>(R.id.cleanup_list)
        idleUntil("both missing books' rows") { list.childCount == 2 }
        list.getChildAt(1).performClick()
        activity.findViewById<MaterialButton>(R.id.cleanup_delete).performClick()
        idle()
        (ShadowDialog.getLatestDialog() as AlertDialog).getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        idleUntil("the ticked book forgotten, one row left") { list.adapter!!.itemCount == 1 && list.childCount == 1 }
        assertFalse(library.hasData(first.id))
        assertEquals("b.cbz", list.getChildAt(0).findViewById<TextView>(R.id.title).text.toString())
        assertFalse(list.getChildAt(0).findViewById<CheckBox>(R.id.check).isChecked)
        assertFalse(activity.findViewById<MaterialButton>(R.id.cleanup_delete).isEnabled)
    }

    @Test
    fun booksAreForgottenThoughTheScreenClosesAtOnce() {
        val gone = BookRef(BookId(0x0b02), File(Environment.getExternalStorageDirectory(), "Comics/b.cbz").path)
        library.setRead(gone, true)
        val controller = Robolectric.buildActivity(MissingBooksActivity::class.java).setup()
        val forget = controller.get().findViewById<MaterialButton>(R.id.cleanup_delete)
        idleUntil("the missing book ticked") { forget.isEnabled }
        forget.performClick()
        idle()
        controller.closeRightAfter { (ShadowDialog.getLatestDialog() as AlertDialog).getButton(DialogInterface.BUTTON_POSITIVE).performClick() }
        idleUntil("the book forgotten") { !library.hasData(gone.id) }
    }

    @Test
    fun aBookIsForgottenAndItsRowGoesThoughTheLikenessesCannotBeOpened() {
        refuseDatabase(context, "likeness.db")
        val gone = BookRef(BookId(0x0b03), File(Environment.getExternalStorageDirectory(), "Comics/c.cbz").path)
        library.setRead(gone, true)
        val activity = Robolectric.buildActivity(MissingBooksActivity::class.java).setup().get()
        val forget = activity.findViewById<MaterialButton>(R.id.cleanup_delete)
        idleUntil("the missing book ticked") { forget.isEnabled }
        forget.performClick()
        idle()
        (ShadowDialog.getLatestDialog() as AlertDialog).getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        idleUntil("its row gone") { activity.findViewById<RecyclerView>(R.id.cleanup_list).adapter!!.itemCount == 0 }
        assertFalse(library.hasData(gone.id))
    }

    @Test
    fun aRecreateKeepsTheScanAndWhatIsTicked() {
        val root = Environment.getExternalStorageDirectory()
        val gone = BookRef(BookId(0x0b01), File(root, "Comics/a.cbz").path)
        library.setRead(gone, true)
        val controller = Robolectric.buildActivity(MissingBooksActivity::class.java).setup()
        var list = controller.get().findViewById<RecyclerView>(R.id.cleanup_list)
        idleUntil("the missing book's row") { list.childCount == 1 }
        list.getChildAt(0).performClick()

        controller.recreate()
        list = controller.get().findViewById(R.id.cleanup_list)
        idleUntil("the row after the recreate") { list.childCount == 1 }
        assertFalse(list.getChildAt(0).findViewById<CheckBox>(R.id.check).isChecked)
        assertEquals(context.getString(R.string.missing_select_all), controller.get().findViewById<MaterialButton>(R.id.cleanup_select).text.toString())
    }

    /** Android then lists the device's folders without the books in them. */
    @Test
    fun withoutAccessToStorageNoBookOnTheDeviceCountsAsMissing() {
        allFilesAccess(context as Application, given = false)
        val root = Environment.getExternalStorageDirectory()
        val unseen = BookRef(BookId(0x0321), File(root, "Comics/unseen.cbz").path)
        library.setRead(unseen, true)
        val activity = Robolectric.buildActivity(MissingBooksActivity::class.java).setup().get()
        val summary = activity.findViewById<TextView>(R.id.cleanup_summary)
        val skipped = context.getString(R.string.missing_skipped, StorageRoots.deviceName(context))
        idleUntil("the scan's end") { activity.findViewById<View>(R.id.cleanup_progress).visibility == View.GONE }
        assertEquals(skipped, summary.text.toString())
        assertEquals(0, activity.findViewById<RecyclerView>(R.id.cleanup_list).adapter!!.itemCount)
        assertFalse(activity.findViewById<MaterialButton>(R.id.cleanup_delete).isEnabled)
        assertTrue(library.isRead(unseen.id))
    }
}
