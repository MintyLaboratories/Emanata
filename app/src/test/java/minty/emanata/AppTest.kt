package minty.emanata

import android.app.Activity
import android.app.Notification
import android.app.NotificationManager
import androidx.test.core.app.ApplicationProvider
import minty.emanata.ai.ModelCatalog
import minty.emanata.compact.Compactor
import minty.emanata.compact.UpscaledPages
import minty.emanata.data.BookFactsCache
import minty.emanata.data.BookId
import minty.emanata.data.BookIds
import minty.emanata.data.LikenessStore
import minty.emanata.files.FileWork
import minty.emanata.files.SharedKeys
import minty.emanata.files.UpscaleJournal
import minty.emanata.testing.awaitUntil
import minty.emanata.testing.joined
import minty.emanata.testing.openDatabases
import minty.emanata.ui.OutcomeNotices
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.experimental.LazyApplication
import java.io.File
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@LazyApplication(LazyApplication.LazyLoad.ON)
class AppTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun endWaitsForEachStartWork() {
        val reached = Collections.synchronizedMap(HashMap<String, Thread>())
        val joinedBy = Collections.synchronizedSet(HashSet<String>())
        val abandon = AtomicBoolean(false)
        // Holds each start work until something joins its thread: created lazily, the app starts after this.
        App.startGate = { name ->
            val me = Thread.currentThread()
            reached[name] = me
            awaitUntil("the app's end to wait for $name") { joined(me) || abandon.get() }
            if (!abandon.get()) joinedBy += name
        }
        try {
            val app = ApplicationProvider.getApplicationContext<App>()
            awaitUntil("all start work to reach the gate") { reached.keys == START_WORK }
            app.onTerminate()
            // A start work the end did not join is still held here.
            assertEquals(START_WORK, joinedBy.toSet())
        } finally {
            abandon.set(true)
            App.startGate = {}
            synchronized(reached) { reached.values.toList() }.forEach { awaitUntil("${it.name} to end") { !it.isAlive } }
        }
    }

    @Test
    fun endClosesTheAppDatabases() {
        val app = ApplicationProvider.getApplicationContext<App>()
        val book = tmp.newFile("a.cbz").apply { writeBytes(Random(1).nextBytes(4096)) }
        BookIds.of(book)
        BookFactsCache(app).load()
        LikenessStore(app).get(BookId(1))
        val dir = app.getDatabasePath("x").parent!!
        assertTrue(openDatabases(dir).containsAll(DATABASES.map { app.getDatabasePath(it).path }))
        app.onTerminate()
        assertEquals(emptyList<String>(), openDatabases(dir))
    }

    @Test
    fun endLetsGoOfWhatTheIndexKept() {
        val app = ApplicationProvider.getApplicationContext<App>()
        val book = tmp.newFile("a.cbz").apply { writeBytes(Random(1).nextBytes(4096)) }
        assertEquals(BookIds.of(book), BookIds.known(book))
        app.onTerminate()
        assertTrue(app.deleteDatabase("book_ids.db"))
        // Opened again, the index knows only what is on disk now.
        BookIds.init(app)
        assertNull(BookIds.known(book))
    }

    @Test
    fun anUpscaleTheAppWasStoppedInIsQueuedWithTheFirstScreen() {
        FileWork.reset()
        val app = ApplicationProvider.getApplicationContext<App>()
        val gone = UpscaleJournal.Item(File(tmp.root, "gone.cbz").path, null, listOf(ModelCatalog.DEFAULT_UPSCALE), "none")
        UpscaleJournal(File(app.filesDir, "upscale-runs")).begin().keep(UpscaleJournal.Run(listOf(gone), 90, 7, inPlace = false, skipHidden = false))
        UpscaleJournal.stopped()
        assertTrue("not before", FileWork.operations.value.isEmpty())
        Robolectric.buildActivity(Activity::class.java).setup()
        awaitUntil("its queuing and end") { FileWork.operations.value.singleOrNull()?.outcome != null }
        // Failed at once: libjxl is not there on the JVM.
        val status = FileWork.operations.value.single()
        assertEquals(FileWork.Kind.UPSCALE to "gone.cbz", status.kind to status.name)
        assertTrue(status.outcome is FileWork.Outcome.Failed)
        app.onTerminate()
        FileWork.reset()
    }

    /** A reader or crop screen restored once the app was stopped still reads its copy, however old. */
    @Test
    fun startKeepsTheBookHandedInAndThePictureBeingCropped() {
        val go = CountDownLatch(1)
        App.startGate = { name -> if (name == "cache-cleanup") go.await() }
        try {
            val app = ApplicationProvider.getApplicationContext<App>()
            fun old(path: String) = File(app.cacheDir, path).apply {
                parentFile!!.mkdirs()
                writeBytes(ByteArray(8))
                assertTrue(setLastModified(System.currentTimeMillis() - 60L * 60 * 1000))
            }
            val book = old("incoming/a.cbz")
            val page = old("crop/page.png")
            val shared = old("shared/page.png")
            go.countDown()
            app.onTerminate()
            assertTrue(book.exists())
            assertTrue(page.exists())
            assertFalse(shared.exists())
        } finally {
            go.countDown()
            App.startGate = {}
        }
    }

    @Test
    fun anOperationThatEndsWithNoScreenThereIsNotifiedOf() {
        FileWork.reset()
        val app = ApplicationProvider.getApplicationContext<App>()
        try {
            FileWork.start(FileWork.Kind.COPY, "a.cbz") { FileWork.Outcome.Done(null) }
            awaitUntil("it to end") { !FileWork.busy }
            val notice = shadowOf(app.getSystemService(NotificationManager::class.java)).allNotifications.single()
            assertEquals(app.getString(R.string.file_copied), notice.extras.getString(Notification.EXTRA_TEXT))
        } finally {
            app.onTerminate()
            FileWork.reset()
            OutcomeNotices.stopped()
        }
    }

    @Test
    fun startDeletesWhatAConversionLeftAndExpiredPagesAndLinks() {
        val go = CountDownLatch(1)
        App.startGate = { name -> if (name == "cache-cleanup") go.await() }
        try {
            val app = ApplicationProvider.getApplicationContext<App>()
            fun left(name: String) = File(Compactor.scratchIn(app), name).apply {
                mkdirs()
                File(this, "0").writeBytes(ByteArray(8))
            }
            val old = left("book-1")
            // The app opened again at once.
            assertTrue(old.setLastModified(System.currentTimeMillis() - 60_000))
            // One that started since.
            val new = left("book-2")
            fun page(name: String, age: Long) = File(UpscaledPages.dirIn(app), name).apply {
                parentFile!!.mkdirs()
                writeBytes(ByteArray(8))
                assertTrue(setLastModified(System.currentTimeMillis() - age))
            }
            val expired = page("a-0.jxl", UpscaledPages.KEEP_MS + 60_000)
            val kept = page("b-0.jxl", 60_000)
            val links = File(app.filesDir, SharedKeys.FILE)
            SharedKeys(links) { System.currentTimeMillis() - SharedKeys.LIFE_MS }.issue("/books/a.cbz")
            assertEquals(1, links.readLines().size)
            go.countDown()
            app.onTerminate()
            assertFalse(old.exists())
            assertTrue(File(new, "0").exists())
            assertFalse(expired.exists())
            assertTrue(kept.exists())
            assertEquals(emptyList<String>(), links.readLines())
        } finally {
            go.countDown()
            App.startGate = {}
        }
    }

    private companion object {
        /** The names [App] gives its start work's threads. */
        val START_WORK = setOf("calibration-load", "book-index", "cover-detector", "cache-cleanup", "model-tidy")

        /** The files of the databases the app keeps open while it runs. */
        val DATABASES = listOf("book_ids.db", "book_facts.db", "likeness.db")
    }
}
