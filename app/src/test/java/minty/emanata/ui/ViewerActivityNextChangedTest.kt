package minty.emanata.ui

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.view.View
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import minty.emanata.R
import minty.emanata.data.Library
import minty.emanata.data.OpenBooks
import minty.emanata.data.Prefs
import minty.emanata.data.ResumeMode
import minty.emanata.files.FileWork
import minty.emanata.net.FakeRemoteFs
import minty.emanata.net.Remotes
import minty.emanata.reader.Fixtures
import minty.emanata.reader.TestImages
import minty.emanata.testing.bookId
import minty.emanata.testing.idleUntil
import minty.emanata.testing.ref
import minty.emanata.testing.withIoBusy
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
import java.io.File
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

/** Books beside the open one renamed, repacked or deleted while it is read. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ViewerActivityNextChangedTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var context: Application
    private lateinit var library: Library
    private lateinit var first: File
    private lateinit var second: File
    private lateinit var controller: ActivityController<ViewerActivity>

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit().clear().commit()
        Prefs(context).apply {
            pageMode = "continuous"
            readingDir = "ttb"
            resumeMode = ResumeMode.NO
        }
        library = Library(context)
        val dir = tmp.newFolder("books")
        first = book(dir, "a.cbz", seed = 1)
        second = book(dir, "b.cbz", seed = 2)
    }

    @After
    fun tearDown() = FileWork.reset()

    /** A book of [pages] pages far taller than the screen in a strip; [seed] makes its bytes its own. */
    private fun book(dir: File, name: String, seed: Int, pages: Int = 3): File =
        Fixtures.zip(File(dir, name), *Array(pages) { Fixtures.entry("p%02d.png".format(it), TestImages.png(10 + seed, 80)) })

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun launch(file: File): ViewerActivity {
        val intent = Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, file.absolutePath)
        controller = Robolectric.buildActivity(ViewerActivity::class.java, intent).setup()
        val viewer = controller.get()
        idleUntil("the book open") { viewer.findViewById<View>(R.id.viewer_progress).visibility != View.VISIBLE }
        return viewer
    }

    private fun ViewerActivity.strip(): RecyclerView = findViewById(R.id.viewer_vertical)

    /** The first page on screen, counted from the strip's top. */
    private fun ViewerActivity.firstShown(): Int = (strip().layoutManager as LinearLayoutManager).findFirstVisibleItemPosition()

    /** Where the second book's first page starts on screen; null when it is on none. */
    private fun ViewerActivity.secondTop(): Int? = strip().layoutManager!!.findViewByPosition(3)?.top?.takeIf { it in 1 until strip().height }

    /** Hears of pages taken out of the strip from the second book on. */
    private fun ViewerActivity.takenOut(): List<Int> = ArrayList<Int>().also { taken ->
        strip().adapter!!.registerAdapterDataObserver(object : RecyclerView.AdapterDataObserver() {
            override fun onItemRangeRemoved(positionStart: Int, itemCount: Int) {
                if (positionStart >= 3) taken += itemCount
            }
        })
    }

    /** Taps the button [id], which opens [file], and lets the reader open it. */
    private fun ViewerActivity.reach(file: File, id: Int = R.id.btn_next_chapter) {
        findViewById<View>(id).performClick()
        openStarted(file)
    }

    /** Lets the reader open [file], which it just asked for. */
    private fun ViewerActivity.openStarted(file: File) {
        val opened = shadowOf(this).nextStartedActivity
        assertEquals(file.absolutePath, opened.getStringExtra(ViewerActivity.EXTRA_PATH))
        controller.pause().newIntent(opened).resume()
    }

    private fun ViewerActivity.openPath(): String? = intent.getStringExtra(ViewerActivity.EXTRA_PATH)

    /** Scrolls the strip down half a screen at a time until [done], named [what]. */
    private fun ViewerActivity.scrollUntil(what: String, done: () -> Boolean) {
        val strip = strip()
        idleUntil(what, step = { strip.scrollBy(0, strip.height / 2); idle() }, done = done)
    }

    /** [second] as a RAR, which stays readable while it is renamed or deleted. */
    private fun secondAsRar(name: String = "b.cbr") {
        assertTrue(second.delete())
        second = File(second.parentFile, name).apply {
            writeBytes(Fixtures.rar4Bytes(*Array(3) { Fixtures.entry("p%02d.png".format(it), TestImages.png(12, 80)) }))
        }
    }

    /** Renames [second] to [name], as the file queue does. */
    private fun renameSecond(name: String): File {
        val jobs = FileJobs(context, library, Prefs(context))
        jobs.rename(second.path, name, jobs.look(listOf(second.path)))
        return File(second.parentFile, name).also { assertTrue(it.isFile) }
    }

    @Test
    fun aNextChapterRenamedMeanwhileIsReadOnIntoByItsNewName() {
        secondAsRar()
        val id = bookId(second)
        val viewer = launch(first)
        idleUntil("the second book laid in behind") { (viewer.strip().adapter?.itemCount ?: 0) >= 6 }
        val renamed = renameSecond("b2.cbr")
        viewer.scrollUntil("the next book open") { viewer.openPath() != first.absolutePath }
        assertEquals(renamed.absolutePath, viewer.openPath())
        controller.pause().stop()
        assertEquals(renamed.absolutePath, library.historyFor(id)?.path)
        assertEquals(renamed.absolutePath, library.pathOf(id))
    }

    /** Its data went to the new file, which another name and ID tell from the one laid in. */
    @Test
    fun aNextChapterRepackedInPlaceMeanwhileIsReadOnIntoAsTheNewOne() {
        secondAsRar()
        val old = bookId(second)
        library.setFavorite(ref(second), true)
        val viewer = launch(first)
        idleUntil("the second book laid in behind") { (viewer.strip().adapter?.itemCount ?: 0) >= 6 }
        FileWork.reset()
        FileActions.startRebuild(FileJobs(context, library, Prefs(context)), listOf(second.path), FileJobs.Rebuild.REPACK, inPlace = true)
        idleUntil("the second book repacked") { !FileWork.busy }
        val made = File(second.parentFile, "b.cbz")
        assertTrue(made.isFile && !second.exists())
        viewer.scrollUntil("the next book open") { viewer.openPath() != first.absolutePath }
        assertEquals(made.absolutePath, viewer.openPath())
        controller.pause().stop()
        assertNull(library.historyFor(old))
        assertEquals(made.absolutePath, library.historyFor(bookId(made))?.path)
        assertEquals(setOf(bookId(made)), library.favoriteBooks())
    }

    @Test
    fun aNextChapterBeingReplacedIsNotScrolledInto() {
        val viewer = launch(first)
        idleUntil("the second book laid in behind") { (viewer.strip().adapter?.itemCount ?: 0) >= 6 }
        val begun = CountDownLatch(1)
        val go = CountDownLatch(1)
        val placing = thread { OpenBooks.unlessOpen(second.path) { begun.countDown(); go.await() } }
        try {
            begun.await()
            viewer.scrollUntil("the second book let go") { viewer.strip().adapter?.itemCount == 3 }
            assertEquals(first.absolutePath, viewer.openPath())
        } finally {
            go.countDown()
            placing.join()
        }
        idleUntil("the second book laid in again") { (viewer.strip().adapter?.itemCount ?: 0) >= 6 }
    }

    /** Left as it was: converted to a new file, or an attempt that failed. */
    @Test
    fun aNextChapterLeftAsItWasStaysWhereItIsRead() {
        val viewer = launch(first)
        idleUntil("the second book laid in behind") { (viewer.strip().adapter?.itemCount ?: 0) >= 6 && viewer.openSettled() }
        viewer.scrollUntil("the second book's start on screen") { viewer.secondTop() != null }
        val top = viewer.secondTop()
        val taken = viewer.takenOut()
        val previous = viewer.findViewById<View>(R.id.btn_prev_chapter)
        assertFalse(previous.isEnabled)
        OpenBooks.unlessOpen(second.path) { book(first.parentFile!!, "0.cbz", seed = 9) }
        idleUntil("the books listed again") { previous.isEnabled }
        assertEquals(emptyList<Int>(), taken)
        assertEquals(top, viewer.secondTop())
        viewer.scrollUntil("the second book open") { viewer.openPath() == second.absolutePath }
    }

    @Test
    fun aNextChapterScrolledIntoBeforeItIsKnownLeftAsItWasOpensOnceItIs() {
        val viewer = launch(first)
        idleUntil("the second book laid in behind") { (viewer.strip().adapter?.itemCount ?: 0) >= 6 && viewer.openSettled() }
        val taken = viewer.takenOut()
        withIoBusy {
            OpenBooks.unlessOpen(second.path) { }
            viewer.scrollUntil("the second book on screen") { viewer.firstShown() >= 3 }
            assertEquals(first.absolutePath, viewer.openPath())
        }
        idleUntil("the second book open") { viewer.openPath() == second.absolutePath }
        assertEquals(emptyList<Int>(), taken)
    }

    /** The books are still being listed for the third one as the second is renamed. */
    @Test
    fun aNextChapterRenamedWhileAnotherIsFollowedIsNotReadOnIntoByItsOldName() {
        secondAsRar()
        val id = bookId(second)
        val third = book(first.parentFile!!, "c.cbz", seed = 3)
        val viewer = launch(first)
        idleUntil("the second book laid in behind") { (viewer.strip().adapter?.itemCount ?: 0) >= 6 && viewer.openSettled() }
        val renamed = File(second.parentFile, "b2.cbr")
        withIoBusy {
            OpenBooks.unlessOpen(third.path) { }
            idle()
            OpenBooks.unlessOpen(second.path) { assertTrue(second.renameTo(renamed)) }
            viewer.scrollUntil("the second book on screen") { viewer.firstShown() >= 3 }
            assertEquals(first.absolutePath, viewer.openPath())
        }
        viewer.scrollUntil("the next book open") { viewer.openPath() != first.absolutePath }
        assertEquals(renamed.absolutePath, viewer.openPath())
        controller.pause().stop()
        assertEquals(renamed.absolutePath, library.historyFor(id)?.path)
    }

    /** Listed as it was just before, for the third one. */
    @Test
    fun aNextChapterReplacedOnItsShareWhileAnotherIsFollowedIsLaidInAsTheNewOne() {
        book(first.parentFile!!, "c.cbz", seed = 3)
        val fake = FakeRemoteFs(first.parentFile!!)
        Remotes.serve(listOf(FakeRemoteFs.share())) { fake }
        val go = CountDownLatch(1)
        try {
            val viewer = launch(Remotes.file("/net/s1/a.cbz"))
            idleUntil("the second book laid in behind") { (viewer.strip().adapter?.itemCount ?: 0) >= 6 && viewer.openSettled() }
            val listed = CountDownLatch(1)
            fake.step = { what, done -> if (done && what.startsWith("list")) { listed.countDown(); go.await() } }
            OpenBooks.unlessOpen("/net/s1/c.cbz") { }
            idleUntil("the books listed for the third one") { listed.count == 0L }
            OpenBooks.unlessOpen("/net/s1/b.cbz") { book(second.parentFile!!, second.name, seed = 7, pages = 4) }
            viewer.scrollUntil("the second book on screen") { viewer.firstShown() >= 3 }
            assertEquals("/net/s1/a.cbz", viewer.openPath())
            go.countDown()
            idleUntil("the new second book laid in") { viewer.strip().adapter?.itemCount == 7 }
            assertEquals("/net/s1/a.cbz", viewer.openPath())
        } finally {
            go.countDown()
            controller.pause().stop().destroy()
            Remotes.serve(emptyList()) { throw AssertionError("no shares") }
        }
    }

    /** Reached just as its new file takes its place, or before the reader heard of that. */
    @Test
    fun aNextChapterReachedAsItIsRepackedOpensAsTheNewOne() {
        Prefs(context).pageMode = "paged"
        val third = book(first.parentFile!!, "c.cbz", seed = 3)
        val viewer = launch(first)
        idleUntil("all the open started done") { viewer.openSettled() }
        // Nothing the reader hears of ([OpenBooks]) before it goes on.
        val made = File(second.parentFile, "b.zip")
        idleUntil("the book let go of") { second.renameTo(made) }
        viewer.reach(second)
        idleUntil("the repacked book open") { viewer.openSettled() && viewer.openPath() == made.absolutePath }
        assertFalse(viewer.isFinishing)
        assertEquals(made.absolutePath, library.pathOf(bookId(made)))
        // Deleted, the last book has none after it.
        idleUntil("the book let go of") { third.delete() }
        viewer.reach(third)
        idleUntil("the reader closed") { viewer.isFinishing }
    }

    /** Kept after its conversion, the one read has the name of the one gone. */
    @Test
    fun aChapterGoneIsNeverReplacedByTheOneComeFrom() {
        Prefs(context).pageMode = "paged"
        val copy = book(first.parentFile!!, "a.cbz", seed = 1)
        val rar = File(copy.parentFile, "a.cbr").apply { writeBytes(Fixtures.rar4Bytes(Fixtures.entry("p00.png", TestImages.png(12, 80)))) }
        val viewer = launch(rar)
        idleUntil("all the open started done") { viewer.openSettled() }
        idleUntil("the copy let go of") { copy.delete() }
        viewer.reach(copy)
        idleUntil("the book after it open") { viewer.openSettled() && viewer.openPath() == second.absolutePath }
        // Back over one gone.
        val third = book(copy.parentFile!!, "a2.cbz", seed = 4)
        controller.pause().newIntent(Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, second.absolutePath)).resume()
        idleUntil("the second book open again") { viewer.openSettled() && viewer.findViewById<View>(R.id.btn_prev_chapter).isEnabled }
        idleUntil("the new book let go of") { third.delete() }
        viewer.reach(third, R.id.btn_prev_chapter)
        idleUntil("the book before it open") { viewer.openSettled() && viewer.openPath() == rar.absolutePath }
    }

    /** As Open anyway does, once the books were listed again under the question. */
    @Test
    fun aChapterConfirmedOnceItsRenameIsKnownOpensByItsNewName() {
        Prefs(context).pageMode = "paged"
        val third = book(first.parentFile!!, "c.cbz", seed = 3)
        val viewer = launch(second)
        idleUntil("all the open started done") { viewer.openSettled() }
        val renamed = File(third.parentFile, "c2.cbz")
        val next = viewer.findViewById<View>(R.id.btn_next_chapter)
        OpenBooks.unlessOpen(third.path) { idleUntil("the book let go of") { third.renameTo(renamed) } }
        idleUntil("the renamed book next") {
            next.performClick()
            shadowOf(viewer).nextStartedActivity?.getStringExtra(ViewerActivity.EXTRA_PATH) == renamed.absolutePath
        }
        viewer.openConfirmed(third.absolutePath, ViewerActivity.KEPT_PAGE)
        viewer.openStarted(third)
        idleUntil("the renamed book open") { viewer.openSettled() && viewer.openPath() == renamed.absolutePath }
    }

    @Test
    fun nextChapterFollowsBooksRenamedAndDeletedMeanwhile() {
        Prefs(context).pageMode = "paged"
        val third = book(first.parentFile!!, "c.cbz", seed = 3)
        val viewer = launch(first)
        idleUntil("all the open started done") { viewer.openSettled() }
        val renamed = renameSecond("b2.cbz")
        fun next(): String? {
            viewer.findViewById<View>(R.id.btn_next_chapter).performClick()
            return shadowOf(viewer).nextStartedActivity?.getStringExtra(ViewerActivity.EXTRA_PATH)
        }
        idleUntil("the renamed book next") { next() == renamed.absolutePath }
        val jobs = FileJobs(context, library, Prefs(context))
        OpenBooks.unlessOpenUnder(listOf(renamed.path)) { assertTrue(renamed.delete()) }
        idleUntil("the third book next") { next() == third.absolutePath }
        jobs.rename(third.path, "0.cbz", jobs.look(listOf(third.path)))
        idleUntil("no book next") { !viewer.findViewById<View>(R.id.btn_next_chapter).isEnabled }
    }
}
