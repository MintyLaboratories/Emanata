package minty.emanata.ui

import android.Manifest
import android.app.Application
import android.os.Bundle
import android.os.Environment
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.snackbar.Snackbar
import minty.emanata.R
import minty.emanata.data.BookIds
import minty.emanata.data.BookRef
import minty.emanata.data.FolderLayout
import minty.emanata.data.Library
import minty.emanata.data.Prefs
import minty.emanata.data.ReadingDirection
import minty.emanata.files.FileWork
import minty.emanata.reader.Fixtures
import minty.emanata.testing.idleUntil
import minty.emanata.testing.ref
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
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
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.shadows.ShadowDialog
import java.io.File
import java.lang.ref.WeakReference

/** The library's offer to update the files of books whose direction was changed in the reader. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class DirectionOffersTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private lateinit var prefs: Prefs
    private lateinit var library: Library
    private lateinit var dir: File
    private lateinit var controller: ActivityController<ListActivity>

    @Before
    fun setUp() {
        shadowOf(context).grantPermissions(Manifest.permission.READ_EXTERNAL_STORAGE)
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        context.getSharedPreferences("ui", 0).edit().clear().commit()
        context.getSharedPreferences("library", 0).edit().clear().commit()
        DirectionOffers.take()
        FileWork.reset()
        prefs = Prefs(context)
        library = Library(context)
        dir = File(Environment.getExternalStorageDirectory(), "shelf").apply { deleteRecursively(); mkdirs() }
        prefs.lastPath = dir.absolutePath
    }

    @After
    fun awaitLeftovers() = awaitLeftoverWork()

    /** A book reading right to left by its own choice, its file saying left to right. */
    private fun book(name: String): BookRef {
        val file = Fixtures.zip(File(dir, name), Fixtures.entry("1.png", name.toByteArray()))
        BookIds.find(file)
        return ref(file).also {
            library.setBookLayout(it, FolderLayout.Direction("rtl"))
            library.setEmbedSeeded(it, ReadingDirection.LTR)
        }
    }

    private fun launch(): ListActivity {
        controller = Robolectric.buildActivity(ListActivity::class.java).setup()
        return controller.get().also { a -> idleUntil("the listing") { a.listJob?.isCompleted == true } }
    }

    /** Away in the reader and back, all the library starts then done. */
    private fun back() {
        controller.pause().stop().start().resume()
        idleUntil("the library shown again") { controller.get().let { it.listJob?.isCompleted == true && it.offerJob?.isActive != true } }
    }

    /** [back], the library made anew on the way, as after a rotation in the reader. */
    private fun backRecreated() {
        val state = Bundle()
        controller.pause().stop().saveInstanceState(state).destroy()
        controller = Robolectric.buildActivity(ListActivity::class.java).setup(state)
        idleUntil("the library shown again") { controller.get().let { it.listJob?.isCompleted == true && it.offerJob?.isActive != true } }
    }

    private fun ListActivity.note(): String? =
        window.decorView.findViewById<TextView>(com.google.android.material.R.id.snackbar_text)?.takeIf { it.isShown }?.text?.toString()

    private fun due(book: BookRef) = DirectionOffers.due(book, library, prefs)

    @Test
    fun aFileSayingAnotherDirectionIsOfferedOnceAndUpdated() {
        val book = book("Book.cbz")
        val list = launch()
        assertNull("nothing was changed", list.note())
        DirectionOffers.changed(book)
        back()
        assertEquals("The file “Book.cbz” still says “Left to right”", list.note())
        list.window.decorView.findViewById<View>(com.google.android.material.R.id.snackbar_action).performClick()
        idleUntil("the Embed dialog") { ShadowDialog.getLatestDialog()?.findViewById<View>(R.id.embed_direction) != null }
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idleUntil("the book written") { FileWork.operations.value.isEmpty() && BookIds.known(File(book.path)).let { it != null && it != book.id } }
        val now = ref(File(book.path))
        assertEquals(ReadingDirection.RTL, library.embeddedDirection(now.id))
        assertEquals("rtl", library.bookLayout(now.id)!!.dir)
        assertNull(due(now))
    }

    @Test
    fun theOfferComesOncePerChange() {
        val book = book("Book.cbz")
        val list = launch()
        DirectionOffers.changed(book)
        back()
        assertTrue(list.note() != null)
        idleUntil("the note gone", step = { shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(1)) }) { list.note() == null }
        back()
        assertNull(list.note())
        DirectionOffers.changed(book)
        back()
        assertTrue(list.note() != null)
    }

    @Test
    fun anOfferWaitingBehindAnotherNoteOutlivesACollection() {
        val book = book("Book.cbz")
        val list = launch()
        Snackbar.make(list.findViewById(R.id.recycler), "Before", Snackbar.LENGTH_INDEFINITE).show()
        idleUntil("the note before") { list.note() == "Before" }
        // Frames come only as the clock is moved on, so the note before stays while it slides out.
        ShadowChoreographer.setPaused(true)
        DirectionOffers.changed(book)
        back()
        assertTrue(DirectionOffers.pending().isEmpty())
        // One frame: messages waiting for it, which hold the new note's views, run.
        shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(16))
        collect()
        assertEquals("Before", list.note())
        idleUntil("the offer", step = { shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(50)) }) { list.note() == "The file “Book.cbz” still says “Left to right”" }
    }

    /** Collects what nothing holds: done once an object only weakly held is gone. */
    private fun collect() {
        val gone = WeakReference(Any())
        idleUntil("a collection") { System.gc(); gone.get() == null }
    }

    @Test
    fun aLibraryMadeAnewOffersToo() {
        val book = book("Book.cbz")
        val first = launch()
        DirectionOffers.changed(book)
        backRecreated()
        val list = controller.get()
        assertNotSame(first, list)
        assertEquals("The file “Book.cbz” still says “Left to right”", list.note())
        assertTrue(DirectionOffers.pending().isEmpty())
    }

    @Test
    fun anOfferNotShownYetWaitsForTheNextReturn() {
        val book = book("Book.cbz")
        launch()
        DirectionOffers.changed(book)
        controller.pause().stop().start().resume().pause().stop()
        // Time for the look to end behind the reader.
        repeat(30) { shadowOf(android.os.Looper.getMainLooper()).idle(); Thread.sleep(10) }
        assertEquals(listOf(book), DirectionOffers.pending())
        controller.start().resume()
        idleUntil("the offer looked for") { controller.get().offerJob?.isActive != true }
        assertTrue(controller.get().note() != null)
    }

    @Test
    fun aChangeTakenBackIsNotOffered() {
        val book = book("Book.cbz")
        val list = launch()
        DirectionOffers.changed(book)
        library.setBookLayout(book, FolderLayout.Direction("ltr"))
        back()
        assertNull(list.note())
    }

    @Test
    fun aDirectionOnlyContinuousTurnedIsNotOffered() {
        val book = book("Book.cbz")
        library.setBookLayout(book, FolderLayout.Direction("ltr").withMode("continuous"))
        assertNull(due(book))
    }

    @Test
    fun severalBooksAreOfferedTogether() {
        val books = listOf("A.cbz", "B.cbz").map(::book)
        val list = launch()
        books.forEach(DirectionOffers::changed)
        back()
        assertEquals("2 files still say another reading direction", list.note())
    }

    @Test
    fun onlyWhatEmbedCanWriteAndDiffersIsDue() {
        val book = book("Book.cbz")
        assertEquals(ReadingDirection.LTR, due(book))
        assertEquals(ReadingDirection.LTR, due(book("Book.zip")))
        assertNull("a RAR book", due(book("Book.cbr")))
        assertNull("on a share", due(BookRef(book.id, "/net/s1/Book.cbz")))
        val readOnly = book("Fixed.cbz")
        assertTrue(File(readOnly.path).setWritable(false))
        assertNull("read-only", due(readOnly))
        File(readOnly.path).setWritable(true)
        val silent = book("Silent.cbz").also { library.setEmbeddedDirection(it.id, null) }
        assertNull("no direction in the file", due(silent))
        val folders = book("Folders.cbz").also { library.setBookLayout(it, null) }
        assertNull("no direction of its own", due(folders))
        val gone = book("Gone.cbz").also { assertTrue(File(it.path).delete()) }
        assertNull("gone", due(gone))
        val replaced = book("Replaced.cbz")
        File(replaced.path).writeBytes(ByteArray(900))
        assertNull("another file by now", due(replaced))
        prefs.perSeries = false
        assertNull("Per-folder layout off", due(book))
    }
}
