package minty.emanata.ui

import android.Manifest
import android.app.Application
import android.content.DialogInterface
import android.os.Environment
import android.os.Looper
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import androidx.appcompat.app.AlertDialog
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.appbar.MaterialToolbar
import minty.emanata.R
import minty.emanata.data.AskedWrites
import minty.emanata.data.BookId
import minty.emanata.data.BookRef
import minty.emanata.data.Bookmark
import minty.emanata.data.Library
import minty.emanata.data.MoreAction
import minty.emanata.data.MoreActions
import minty.emanata.data.Prefs
import minty.emanata.files.FileWork
import minty.emanata.net.AesGcmBox
import minty.emanata.net.FakeRemoteFs
import minty.emanata.net.Remotes
import minty.emanata.net.ShareStore
import minty.emanata.reader.Fixtures
import minty.emanata.reader.ArchiveSource
import minty.emanata.reader.NameCharset
import minty.emanata.reader.ZipReader
import minty.emanata.reader.TestImages
import minty.emanata.testing.bookId
import minty.emanata.testing.close
import minty.emanata.testing.closeRightAfter
import minty.emanata.testing.idleUntil
import minty.emanata.testing.whileOnItsWay
import minty.emanata.testing.withHeldWrite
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
import java.nio.charset.Charset
import java.util.concurrent.CountDownLatch
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.crypto.spec.SecretKeySpec

/** What is asked for in the library with a tap is kept though it closes before that is done, and the last of two taps wins. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class ListActivityAskedWritesTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var context: Application
    private lateinit var library: Library
    private lateinit var prefs: Prefs
    private lateinit var shelf: File
    private lateinit var one: File
    private lateinit var controller: ActivityController<ListActivity>

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        shadowOf(context).grantPermissions(Manifest.permission.READ_EXTERNAL_STORAGE)
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        for (name in listOf("ui", "library", "favorite_kinds", "shares")) context.getSharedPreferences(name, 0).edit().clear().commit()
        shelf = File(Environment.getExternalStorageDirectory(), "shelf").apply {
            deleteRecursively()
            mkdirs()
        }
        one = Fixtures.zip(File(shelf, "one.cbz"), "01.png" to TestImages.png(4, 7))
        library = Library(context)
        prefs = Prefs(context)
        prefs.lastPath = shelf.absolutePath
        prefs.thumbnails = false
        prefs.keepSimple = false
        prefs.moreActions = MoreActions.DEFAULT.with(MoreAction.NAME_CHARSET, true)
        FileWork.reset()
        Remotes.serve(emptyList()) { throw AssertionError("no shares") }
    }

    @After
    fun tearDown() {
        awaitLeftoverWork()
        if (!controller.get().isDestroyed) controller.close()
        NameCharset.overrides = emptyMap()
        Remotes.serve(emptyList()) { throw AssertionError("no shares") }
    }

    private fun ListActivity.quiet() =
        listJob?.isCompleted == true && listOf(classifyJob, factsJob, presenceJob, moreLook, markJob).none { it?.isCompleted == false }

    private fun idle() = idleUntil("the library screen quiet") { controller.get().quiet() }

    private fun launch(): ListActivity {
        controller = Robolectric.buildActivity(ListActivity::class.java).setup()
        idle()
        return controller.get()
    }

    private fun ListActivity.holder(path: String): BookAdapter.BookHolder {
        val recycler = findViewById<RecyclerView>(R.id.recycler).apply {
            measure(0, 0)
            layout(0, 0, 1000, 20000)
        }
        return recycler.findViewHolderForAdapterPosition((recycler.adapter as BookAdapter).positionOf(path)) as BookAdapter.BookHolder
    }

    private fun ListActivity.select(file: File) {
        holder(file.absolutePath).itemView.performLongClick()
        idle()
    }

    /** Selects [file] and gives what taps ⋮ [action] for it. */
    private fun ListActivity.more(action: MoreAction, file: File): () -> Unit {
        select(file)
        findViewById<View>(R.id.selection_more).performClick()
        idle()
        val menu = moreMenu!!
        val item = (0 until menu.childCount).map { menu.getChildAt(it) }.single { it.tag == action }
        return { item.performClick() }
    }

    private fun ListActivity.item(id: Int): MenuItem = findViewById<MaterialToolbar>(R.id.toolbar).menu.findItem(id)

    private fun ok() = (ShadowDialog.getLatestDialog() as AlertDialog).getButton(DialogInterface.BUTTON_POSITIVE)

    /** Asks to mark every book of the folder shown, by menu item [id], and confirms. */
    private fun ListActivity.markAll(id: Int) {
        shadowOf(this).clickMenuItem(id)
        shadowOf(Looper.getMainLooper()).idle()
        ok().performClick()
    }

    /** Opens the library at a share holding "far.cbz". */
    private fun share(): FakeRemoteFs {
        val dir = tmp.newFolder("share")
        Fixtures.zip(File(dir, "far.cbz"), "01.png" to TestImages.png(9, 7))
        ShareStore.defaultBox = AesGcmBox { SecretKeySpec(ByteArray(32) { it.toByte() }, "AES") }
        ShareStore(context).put(FakeRemoteFs.share())
        Remotes.init(context)
        val fake = FakeRemoteFs(dir)
        Remotes.connector = { fake }
        prefs.lastPath = "/net/s1"
        return fake
    }

    /** Does [tap] with [fake] slow to answer, closes the library while it is asked, and lets it answer. */
    private fun closeWhileAsked(fake: FakeRemoteFs, tap: () -> Unit) {
        val slow = CountDownLatch(1)
        fake.slow = slow
        tap()
        idleUntil("the share asked") { fake.held.get() > 0 }
        controller.close()
        fake.slow = null
        slow.countDown()
        awaitLeftoverWork()
    }

    @Test
    fun readMarksOfTheSelectionAreMadeThoughTheLibraryClosesAtOnce() {
        for ((action, read) in listOf(MoreAction.MARK_READ to true, MoreAction.MARK_UNREAD to false)) {
            val tap = launch().more(action, one)
            controller.closeRightAfter(tap)
            awaitLeftoverWork()
            assertEquals(action.name, read, library.isRead(bookId(one)))
        }
    }

    @Test
    fun favoritesOfTheSelectionAreMadeThoughTheLibraryClosesAtOnce() {
        for (favorite in listOf(true, false)) {
            val activity = launch()
            activity.select(one)
            controller.closeRightAfter { activity.findViewById<View>(R.id.selection_favorite).performClick() }
            awaitLeftoverWork()
            assertEquals(favorite, library.isFavorite(bookId(one)))
        }
    }

    @Test
    fun aBookStarredOnASlowShareIsAFavoriteThoughTheLibraryClosesMeanwhile() {
        val fake = share()
        val star = launch().holder("/net/s1/far.cbz").star
        closeWhileAsked(fake) { star.performClick() }
        assertEquals(listOf("/net/s1/far.cbz"), library.favorites())
    }

    @Test
    fun aFolderOnASlowShareIsMarkedReadThoughTheLibraryClosesMeanwhile() {
        val fake = share()
        val activity = launch()
        closeWhileAsked(fake) { activity.markAll(R.id.menu_mark_all_read) }
        assertEquals(1, library.readSet().size)
    }

    @Test
    fun aShareGoneAfterTheTapIsToldThoughTheLibraryClosesMeanwhile() {
        val taps = listOf<Pair<(ListActivity) -> () -> Unit, String>>(
            { a: ListActivity -> { a.markAll(R.id.menu_mark_all_read) } } to "Share A isn't reachable",
            { a: ListActivity -> a.more(MoreAction.MARK_READ, Remotes.file("/net/s1/far.cbz")) } to context.getString(R.string.error_open)
        )
        for ((tap, said) in taps) {
            val fake = share()
            val go = tap(launch())
            ShadowToast.reset()
            val slow = CountDownLatch(1)
            fake.slow = slow
            go()
            idleUntil("the share asked") { fake.held.get() > 0 }
            controller.close()
            fake.offline = true
            fake.slow = null
            slow.countDown()
            awaitLeftoverWork()
            assertEquals(said, ShadowToast.getTextOfLatestToast())
            assertEquals(emptySet<BookId>(), library.readSet())
            tmp.root.resolve("share").deleteRecursively()
        }
    }

    @Test
    fun aMarkMadeAfterTheLibraryClosedSaysNothing() {
        val fake = share()
        val tap = launch().more(MoreAction.MARK_READ, Remotes.file("/net/s1/far.cbz"))
        ShadowToast.reset()
        closeWhileAsked(fake, tap)
        assertEquals(1, library.readSet().size)
        assertNull(ShadowToast.getTextOfLatestToast())
    }

    /** Time for a write that wrongly does not wait for an earlier one to be made. */
    private fun letLaterWritesRun() = repeat(25) {
        shadowOf(Looper.getMainLooper()).idle()
        Thread.sleep(20)
    }

    @Test
    fun theLastOfTwoTapsWinsThoughTheFirstTakesLonger() {
        val fake = share()
        val activity = launch()
        val slow = CountDownLatch(1)
        fake.slow = slow
        activity.markAll(R.id.menu_mark_all_read)
        idleUntil("the share asked") { fake.held.get() > 0 }
        fake.slow = null
        activity.markAll(R.id.menu_mark_all_unread)
        letLaterWritesRun()
        slow.countDown()
        awaitLeftoverWork()
        assertEquals(emptySet<BookId>(), library.readSet())
    }

    @Test
    fun aFolderWhoseShareIsOfflineIsNotSaidToBeMarkedNorReadThrough() {
        val fake = share()
        val activity = launch()
        fake.offline = true
        val offline = activity.getString(R.string.share_unreachable_named, "Share A")
        for (id in listOf(R.id.menu_mark_all_read, R.id.menu_mark_all_unread)) {
            ShadowToast.reset()
            activity.markAll(id)
            idle()
            assertEquals(offline, ShadowToast.getTextOfLatestToast())
        }
        assertEquals(emptySet<BookId>(), library.readSet())
        ShadowToast.reset()
        activity.onOptionsItemSelected(activity.item(R.id.menu_continue))
        idleUntil("the reason told") { ShadowToast.getTextOfLatestToast() != null }
        assertEquals(offline, ShadowToast.getTextOfLatestToast())

        fake.offline = false
        Remotes.retry("s1")
        ShadowToast.reset()
        activity.markAll(R.id.menu_mark_all_read)
        idle()
        assertEquals(activity.getString(R.string.marked_read), ShadowToast.getTextOfLatestToast())
        assertEquals(1, library.readSet().size)
    }

    @Test
    fun aFolderStarredWhileAnEarlierChangeWaitsComesAfterIt() {
        val activity = launch()
        withHeldWrite(AskedWrites.Kind.FAVORITES, one.absolutePath) {
            activity.onOptionsItemSelected(activity.item(R.id.menu_bar_favorite))
            letLaterWritesRun()
            assertFalse("kept before the earlier change", library.isFavoriteFolder(shelf.absolutePath))
        }
        idleUntil("the folder a favorite") { library.isFavoriteFolder(shelf.absolutePath) }
        idle()
        // Nothing waits: two taps in a row undo each other.
        repeat(2) { activity.onOptionsItemSelected(activity.item(R.id.menu_bar_favorite)) }
        assertTrue(library.isFavoriteFolder(shelf.absolutePath))
    }

    @Test
    fun aFolderStarredAndUnstarredWhileAnEarlierChangeWaitsIsNoFavorite() {
        val activity = launch()
        val titles = ArrayList<String>()
        fun tap() {
            activity.onOptionsItemSelected(activity.item(R.id.menu_bar_favorite))
            shadowOf(Looper.getMainLooper()).idle()
            titles += activity.item(R.id.menu_bar_favorite).title.toString()
        }
        withHeldWrite(AskedWrites.Kind.FAVORITES, one.absolutePath) {
            repeat(2) { tap() }
            assertFalse("kept before the earlier change", library.isFavoriteFolder(shelf.absolutePath))
        }
        awaitLeftoverWork()
        idle()
        assertFalse(library.isFavoriteFolder(shelf.absolutePath))
        // The star shows each tap at once.
        assertEquals(listOf(R.string.menu_remove_favorite, R.string.menu_add_favorite).map(activity::getString), titles)
        tap()
        assertTrue(library.isFavoriteFolder(shelf.absolutePath))
    }

    @Test
    fun aFileNameCharsetIsKeptThoughTheLibraryClosesAtOnce() {
        launch().more(MoreAction.NAME_CHARSET, one)()
        val list = (ShadowDialog.getLatestDialog() as AlertDialog).listView
        val at = (0 until list.adapter.count).first { list.adapter.getItem(it).toString() == "Shift_JIS (Japanese)" }
        controller.closeRightAfter { shadowOf(list).performItemClick(at) }
        awaitLeftoverWork()
        assertEquals("Shift_JIS", library.nameCharset(bookId(one)))
    }

    /** Read in another charset a book's pages come in another order, and its bookmarks move with them: the list follows. */
    @Test
    fun aBookmarkShownFollowsItsPageToAnotherCharset() {
        val names = listOf("表紙.jpg", "目次.jpg", "第一話.jpg", "第二話.jpg", "あとがき.jpg", "奥付.jpg", "裏表紙.jpg", "001.jpg")
        val book = File(shelf, "sjis.cbz")
        ZipOutputStream(book.outputStream(), Charset.forName("Shift_JIS")).use { zip ->
            for ((i, name) in names.withIndex()) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(i)
                zip.closeEntry()
            }
        }
        val id = bookId(book)
        fun order(charset: String) = ArchiveSource(ZipReader(book, charset)).use { pages -> (0 until pages.pageCount).map { i -> pages.readPage(i) { it.read() } } }
        val (before, after) = order(NameCharset.AUTO) to order("windows-1251")
        val page = before.indices.first { before[it] != after[it] }
        library.addBookmark(Bookmark(book.absolutePath, book.name, page, "", 1L, id))
        prefs.startupTab = Prefs.TAB_BOOKMARKS
        val activity = launch()
        fun told() = activity.holder(book.absolutePath).subtitle.text.toString()
        assertEquals(activity.getString(R.string.page_number, page + 1), told())
        activity.more(MoreAction.NAME_CHARSET, book)()
        val list = (ShadowDialog.getLatestDialog() as AlertDialog).listView
        val at = (0 until list.adapter.count).first { list.adapter.getItem(it).toString().contains("windows-1251", ignoreCase = true) }
        shadowOf(list).performItemClick(at)
        idleUntil("the charset kept") { library.nameCharset(id) != null && !AskedWrites.busy }
        idle()
        val now = after.indexOf(before[page])
        assertEquals(now, library.bookmarksFor(id).single().page)
        assertEquals(activity.getString(R.string.page_number, now + 1), told())
    }

    @Test
    fun aNewFolderIsMadeThoughTheLibraryClosesAtOnce() {
        val activity = launch()
        activity.onOptionsItemSelected(activity.item(R.id.menu_new_folder))
        idle()
        fun edit(v: View): EditText? = v as? EditText ?: (v as? ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { edit(g.getChildAt(it)) } }
        edit(ShadowDialog.getLatestDialog().window!!.decorView)!!.setText("Fresh")
        controller.closeRightAfter { ok().performClick() }
        awaitLeftoverWork()
        assertTrue(File(shelf, "Fresh").isDirectory)
    }

    @Test
    fun aStarStillOnItsWayIsClearedWithTheFavorites() {
        library.toggleFavoriteFolder(shelf.absolutePath)
        prefs.startupTab = Prefs.TAB_FAVORITES
        val activity = launch()
        activity.invalidateOptionsMenu()
        whileOnItsWay(AskedWrites.Kind.FAVORITES, "/net/s1/far.cbz", { library.setFavorite(BookRef(BookId(1), "/net/s1/far.cbz"), true) }) {
            shadowOf(activity).clickMenuItem(R.id.menu_clear_all)
            shadowOf(Looper.getMainLooper()).idle()
            ok().performClick()
        }
        idle()
        assertEquals(emptyList<String>(), library.favorites())
    }
}
