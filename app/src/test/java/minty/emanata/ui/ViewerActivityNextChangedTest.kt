package minty.emanata.ui

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.view.View
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import minty.emanata.R
import minty.emanata.data.Library
import minty.emanata.data.OpenBooks
import minty.emanata.data.Prefs
import minty.emanata.data.ResumeMode
import minty.emanata.files.FileWork
import minty.emanata.reader.Fixtures
import minty.emanata.reader.TestImages
import minty.emanata.testing.bookId
import minty.emanata.testing.idleUntil
import minty.emanata.testing.ref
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

    /** A book of three pages far taller than the screen in a strip; [seed] makes its bytes its own. */
    private fun book(dir: File, name: String, seed: Int): File =
        Fixtures.zip(File(dir, name), *Array(3) { Fixtures.entry("p%02d.png".format(it), TestImages.png(10 + seed, 80)) })

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun launch(file: File): ViewerActivity {
        val intent = Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, file.absolutePath)
        controller = Robolectric.buildActivity(ViewerActivity::class.java, intent).setup()
        val viewer = controller.get()
        idleUntil("the book open") { viewer.findViewById<View>(R.id.viewer_progress).visibility != View.VISIBLE }
        return viewer
    }

    private fun ViewerActivity.strip(): RecyclerView = findViewById(R.id.viewer_vertical)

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

    /** Reached just as its new file takes its place, or before the reader heard of that. */
    @Test
    fun aNextChapterReachedAsItIsRepackedOpensAsTheNewOne() {
        Prefs(context).pageMode = "paged"
        val third = book(first.parentFile!!, "c.cbz", seed = 3)
        val viewer = launch(first)
        idleUntil("all the open started done") { viewer.openSettled() }
        fun reach(file: File) {
            viewer.findViewById<View>(R.id.btn_next_chapter).performClick()
            val opened = shadowOf(viewer).nextStartedActivity
            assertEquals(file.absolutePath, opened.getStringExtra(ViewerActivity.EXTRA_PATH))
            controller.pause().newIntent(opened).resume()
        }
        // Nothing the reader hears of ([OpenBooks]) before it goes on.
        val made = File(second.parentFile, "b.zip")
        idleUntil("the book let go of") { second.renameTo(made) }
        reach(second)
        idleUntil("the repacked book open") { viewer.openSettled() && viewer.openPath() == made.absolutePath }
        assertFalse(viewer.isFinishing)
        assertEquals(made.absolutePath, library.pathOf(bookId(made)))
        // Deleted, the last book has none after it.
        idleUntil("the book let go of") { third.delete() }
        reach(third)
        idleUntil("the reader closed") { viewer.isFinishing }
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
