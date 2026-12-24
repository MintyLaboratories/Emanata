package minty.emanata.ui

import minty.emanata.testing.bookId
import minty.emanata.testing.idleUntil
import android.Manifest
import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Environment
import android.os.Looper
import android.provider.OpenableColumns
import android.view.View
import android.widget.SeekBar
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import androidx.viewpager2.widget.ViewPager2
import minty.emanata.R
import minty.emanata.data.BookId
import minty.emanata.data.HistoryItem
import minty.emanata.data.Library
import minty.emanata.data.Prefs
import minty.emanata.data.ResumeMode
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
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
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.shadows.ShadowToast
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** A book another app opens with this one, by path or by content URI, resumes where it was left, as from the library. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class OpenFromOtherAppsResumeTest {

    private lateinit var context: Application
    private lateinit var prefs: Prefs
    private lateinit var library: Library
    private lateinit var book: File
    private val bytes = cbz()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        shadowOf(context).grantPermissions(Manifest.permission.READ_EXTERNAL_STORAGE)
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        for (name in listOf("ui", "library", "favorite_kinds")) context.getSharedPreferences(name, 0).edit().clear().commit()
        prefs = Prefs(context)
        prefs.resumeMode = ResumeMode.YES
        library = Library(context)
        val dir = File(Environment.getExternalStorageDirectory(), "shelf").apply { mkdirs() }
        book = File(dir, "one.cbz").apply { writeBytes(bytes) }
    }

    /** No work of this test's screens runs on into the next. */
    @After
    fun awaitLeftovers() = awaitLeftoverWork()

    /** A comic of [PAGES] one-byte pages. */
    private fun cbz(): ByteArray = ByteArrayOutputStream().also { bytes ->
        ZipOutputStream(bytes).use { zip ->
            repeat(PAGES) {
                zip.putNextEntry(ZipEntry("p%02d.png".format(it)))
                zip.write(byteArrayOf(0))
                zip.closeEntry()
            }
        }
    }.toByteArray()

    private fun savePosition(page: Int) =
        library.addHistory(HistoryItem(book.absolutePath, book.name, page, PAGES, 1L, bookId(book)))

    /** Hands [uri] to the library screen as another app's "Open with" does; returns the reader it starts. */
    private fun handIn(uri: Uri): Intent {
        val list = Robolectric.buildActivity(ListActivity::class.java, Intent(Intent.ACTION_VIEW, uri)).setup().get()
        var started: Intent? = null
        idleUntil("the reader started") { started = shadowOf(list).nextStartedActivity; started != null }
        val intent = started!!
        assertEquals(ViewerActivity::class.java.name, intent.component?.className)
        return intent
    }

    /** Another app's URI named [name] for [book]'s bytes, served by its provider. */
    private fun contentUri(name: String): Uri {
        val uri = Uri.parse("content://elsewhere.documents/document/$name")
        shadowOf(context.contentResolver).registerInputStreamSupplier(uri) { bytes.inputStream() }
        return uri
    }

    /** Opens the reader [intent] asks for and waits until the book shows. */
    private fun read(intent: Intent): ActivityController<ViewerActivity> {
        val controller = Robolectric.buildActivity(ViewerActivity::class.java, intent).setup()
        val progress = controller.get().findViewById<View>(R.id.viewer_progress)
        idleUntil("the book open") { progress.visibility != View.VISIBLE }
        return controller
    }

    private fun ActivityController<ViewerActivity>.page(): Int = get().findViewById<SeekBar>(R.id.viewer_seek).progress

    /** The name stored in [id]'s row of the library's [key] list, which rebuilding a book from its images matches by. */
    private fun storedName(key: String, id: BookId): String {
        val rows = JSONArray(context.getSharedPreferences("library", 0).getString(key, "[]"))
        return (0 until rows.length()).map(rows::getJSONObject).single { it.getString("id") == id.hex }.getString("name")
    }

    @Test
    fun aBookHandedInWithoutAccessSaysItCannotBeOpened() {
        val uri = Uri.parse("content://elsewhere.documents/document/copy.cbz")
        shadowOf(context.contentResolver).registerInputStreamSupplier(uri) { throw SecurityException("Permission Denial") }
        val list = Robolectric.buildActivity(ListActivity::class.java, Intent(Intent.ACTION_VIEW, uri)).setup().get()
        idleUntil("the failure told") { ShadowToast.getTextOfLatestToast() == context.getString(R.string.error_open) }
        assertNull(shadowOf(list).nextStartedActivity)
    }

    @Test
    fun aBookStillBeingCopiedAsTheScreenIsMadeAnewOpensOnce() {
        val uri = Uri.parse("content://elsewhere.documents/document/copy.cbz")
        val go = CountDownLatch(1)
        val asked = AtomicInteger()
        shadowOf(context.contentResolver).registerInputStreamSupplier(uri) {
            asked.incrementAndGet()
            go.await()
            bytes.inputStream()
        }
        val screen = Robolectric.buildActivity(ListActivity::class.java, Intent(Intent.ACTION_VIEW, uri)).setup()
        idleUntil("the copy begun") { asked.get() > 0 }
        screen.recreate()
        go.countDown()
        var started: Intent? = null
        idleUntil("the reader started") { started = shadowOf(screen.get()).nextStartedActivity; started != null }
        assertEquals(ViewerActivity::class.java.name, started!!.component?.className)
        assertEquals(PAGES, read(started!!).let { it.get().findViewById<SeekBar>(R.id.viewer_seek).max + 1 })
        assertEquals("read once", 1, asked.get())
        screen.recreate()
        shadowOf(Looper.getMainLooper()).idle()
        assertNull("opened once", shadowOf(screen.get()).nextStartedActivity)
    }

    @Test
    fun aBookOpenedByPathResumes() {
        savePosition(5)
        val intent = handIn(Uri.fromFile(book))
        assertEquals(book.canonicalPath, intent.getStringExtra(ViewerActivity.EXTRA_PATH))
        assertEquals(5, read(intent).page())
    }

    @Test
    fun aBookOpenedByContentUriResumesAndStaysWhereItIs() {
        savePosition(5)
        val intent = handIn(contentUri("copy.cbz"))
        val copy = File(intent.getStringExtra(ViewerActivity.EXTRA_PATH)!!)
        assertTrue("$copy is not a copy in the cache", copy.path.startsWith(context.cacheDir.path))
        val reader = read(intent)
        assertEquals(5, reader.page())

        // Reading the copy moves the book's position, never where the library keeps it.
        reader.get().findViewById<ViewPager2>(R.id.viewer_pager).setCurrentItem(6, false)
        reader.pause().stop()
        val id = bookId(book)
        assertEquals(6, library.pageFor(id))
        assertEquals(book.absolutePath, library.pathOf(id))
        assertEquals(book.absolutePath, library.historyFor(id)!!.path)
        assertEquals(book.name, library.historyFor(id)!!.name)
        assertEquals(book.name, storedName("history", id))
        reader.destroy()
    }

    @Test
    fun aBookmarkOnAHandedInCopyKeepsTheBookWhereItIs() {
        savePosition(5)
        val reader = read(handIn(contentUri("copy.cbz")))
        shadowOf(reader.get()).clickMenuItem(R.id.menu_bookmark)
        reader.pause().stop()
        val id = bookId(book)
        assertEquals(book.absolutePath, library.pathOf(id))
        assertEquals(book.absolutePath, library.bookmarksFor(id).single().path)
        assertEquals(book.name, library.bookmarksFor(id).single().name)
        assertEquals(book.name, storedName("bookmarks", id))
        assertEquals(book.name, storedName("history", id))
        assertEquals(book.absolutePath, library.historyFor(id)!!.path)
        reader.destroy()
    }

    /** Another app slow to name its document does not take the place of one handed in after it, on the same screen or another. */
    @Test
    fun aBookHandedInBeforeAnotherButNamedAfterItLeavesTheOtherAlone() {
        for (sameScreen in listOf(true, false)) {
            val names = SlowNames("first$sameScreen.cbz")
            ShadowContentResolver.registerProviderInternal(SlowNames.AUTHORITY, names)
            fun uri(name: String) = Uri.parse("content://${SlowNames.AUTHORITY}/document/$name")
            val (first, second) = uri(names.slow) to uri("second.cbz")
            val closed = CountDownLatch(1)
            shadowOf(context.contentResolver).registerInputStreamSupplier(first) {
                object : ByteArrayInputStream(bytes) {
                    override fun close() = closed.countDown()
                }
            }
            shadowOf(context.contentResolver).registerInputStreamSupplier(second) { bytes.inputStream() }
            val screen = Robolectric.buildActivity(ListActivity::class.java, Intent(Intent.ACTION_VIEW, first)).setup()
            idleUntil("the first one's name asked") { names.asked.count == 0L }
            val next = if (sameScreen) screen.newIntent(Intent(Intent.ACTION_VIEW, second))
            else Robolectric.buildActivity(ListActivity::class.java, Intent(Intent.ACTION_VIEW, second)).setup()
            var opened: Intent? = null
            idleUntil("the second one opened") { opened = shadowOf(next.get()).nextStartedActivity; opened != null }
            val copy = File(opened!!.getStringExtra(ViewerActivity.EXTRA_PATH)!!)
            assertEquals("second.cbz", copy.name)
            ShadowToast.reset()
            names.go.countDown()
            idleUntil("the first one given up") { closed.count == 0L }
            repeat(10) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            assertTrue("same screen $sameScreen", copy.isFile)
            assertArrayEquals(bytes, copy.readBytes())
            assertNull(shadowOf(screen.get()).nextStartedActivity)
            assertNull(ShadowToast.getTextOfLatestToast())
            assertEquals(View.GONE, screen.get().findViewById<View>(R.id.progress).visibility)
        }
    }

    /** Another app's documents, each named as its URI ends; it takes until [go] to name [slow]. */
    private class SlowNames(val slow: String) : ContentProvider() {
        val asked = CountDownLatch(1)
        val go = CountDownLatch(1)

        override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, sort: String?): Cursor {
            val name = uri.lastPathSegment!!
            if (name == slow) {
                asked.countDown()
                go.await()
            }
            return MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME)).apply { addRow(arrayOf(name)) }
        }

        override fun onCreate() = true
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0

        companion object {
            const val AUTHORITY = "elsewhere.slow"
        }
    }

    @Test
    fun aBookSeenNowhereElseResumesWhenHandedInAgain() {
        val id = bookId(book)
        book.delete()
        val first = read(handIn(contentUri("only.cbz")))
        assertEquals(0, first.page())
        first.get().findViewById<ViewPager2>(R.id.viewer_pager).setCurrentItem(3, false)
        first.pause().stop().destroy()
        assertEquals(3, library.pageFor(id))

        assertEquals(3, read(handIn(contentUri("only.cbz"))).page())
    }

    @Test
    fun aBookSeenNowhereElseIsKeptAtItsLatestCopy() {
        val id = bookId(book)
        book.delete()
        read(handIn(contentUri("only.cbz"))).apply {
            get().findViewById<ViewPager2>(R.id.viewer_pager).setCurrentItem(3, false)
            pause().stop().destroy()
        }

        // Handed in again under another name: the first copy is gone, so the library follows the new one.
        val intent = handIn(contentUri("renamed.cbz"))
        val copy = File(intent.getStringExtra(ViewerActivity.EXTRA_PATH)!!)
        val reader = read(intent)
        assertEquals(3, reader.page())
        reader.get().findViewById<ViewPager2>(R.id.viewer_pager).setCurrentItem(4, false)
        reader.pause().stop().destroy()
        assertEquals(4, library.pageFor(id))
        assertEquals(copy.absolutePath, library.pathOf(id))
        assertEquals(copy.absolutePath, library.historyFor(id)!!.path)
        assertEquals(copy.name, library.historyFor(id)!!.name)
        assertEquals(copy.name, storedName("history", id))
    }

    private companion object {
        const val PAGES = 8
    }
}
