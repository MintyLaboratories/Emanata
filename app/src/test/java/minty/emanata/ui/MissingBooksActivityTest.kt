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
import minty.emanata.data.Library
import minty.emanata.data.StorageRoots
import minty.emanata.net.FakeRemoteFs
import minty.emanata.net.Remotes
import minty.emanata.testing.allFilesAccess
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
import java.io.File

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
