package minty.emanata.ui

import android.Manifest
import android.app.Application
import android.content.Context
import android.os.Looper
import android.view.View
import androidx.appcompat.app.AlertDialog
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import minty.emanata.R
import minty.emanata.catalog.BookPages
import minty.emanata.catalog.CatalogBook
import minty.emanata.catalog.CatalogFolder
import minty.emanata.catalog.CatalogShare
import minty.emanata.catalog.FakeCatalog
import minty.emanata.catalog.Follows
import minty.emanata.data.BookEntry
import minty.emanata.data.BookFactsCache
import minty.emanata.data.BookId
import minty.emanata.data.BookIds
import minty.emanata.data.BookRef
import minty.emanata.data.Bookmark
import minty.emanata.data.EntryType
import minty.emanata.data.HistoryItem
import minty.emanata.data.Library
import minty.emanata.data.MoreAction
import minty.emanata.data.PageCounts
import minty.emanata.data.Prefs
import minty.emanata.data.SortKey
import minty.emanata.data.SortLevel
import minty.emanata.data.TabSort
import minty.emanata.data.Thumbs
import minty.emanata.net.FakeWeb
import minty.emanata.net.Remotes
import minty.emanata.reader.Fixtures
import minty.emanata.reader.TestImages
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
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.io.File

/** A book of an online catalog in History: what it offers, and what is found out about it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class ListActivityCatalogTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var context: Application
    private lateinit var share: CatalogShare
    private val id: BookId by lazy { BookIds.of(Remotes.file(path)) }
    private val web = FakeWeb()
    private val path = CatalogShare.path("f", "a.cbz")

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        shadowOf(context).grantPermissions(Manifest.permission.READ_EXTERNAL_STORAGE)
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        for (name in listOf("ui", "library", "shares")) context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        BookFactsCache.reset()
        val zip = Fixtures.zipBytes("1.png" to TestImages.png(4, 6), "2.png" to TestImages.png(5, 6))
        web.file("books.example", "/a.cbz", zip)
        fun url(path: String) = web.https("books.example", path).toString()
        CatalogShare.metered(false)
        share = CatalogShare(FakeCatalog(web), tmp.newFolder("store"))
        share.store.put(CatalogFolder("f", "F", listOf(CatalogBook("a.cbz", "A", "a", url("/a.cbz"), size = zip.size.toLong(), pages = BookPages.Each(url("/p/") + "{pageNumber}", "png", 7))), Follows.NOTHING))
        Library(context).addHistory(HistoryItem(path, "a.cbz", 0, 0, 1L, id))
        Remotes.onMainThread = { Looper.getMainLooper().thread === Thread.currentThread() }
        Prefs(context).startupTab = Prefs.TAB_HISTORY
    }

    @After
    fun tearDown() {
        awaitLeftoverWork()
        share.close()
        web.close()
    }

    private fun launch(): ListActivity = Robolectric.buildActivity(ListActivity::class.java).setup().get().also { it.settle() }

    private fun ListActivity.settle() = idleUntil("the library screen quiet") {
        listJob?.isCompleted == true && listOf(classifyJob, factsJob, presenceJob, moreLook).none { it?.isCompleted == false }
    }

    private fun ListActivity.recycler() = findViewById<RecyclerView>(R.id.recycler).apply {
        measure(0, 0)
        layout(0, 0, 1000, 2000)
    }

    @Test
    fun nothingThatChangesItsFileIsOffered() {
        val activity = launch()
        activity.recycler().findViewHolderForAdapterPosition((activity.recycler().adapter as BookAdapter).positionOf(path))!!.itemView.performLongClick()
        activity.settle()
        fun on(id: Int) = activity.findViewById<View>(id).isEnabled
        assertEquals(listOf(false, false, false), listOf(R.id.selection_move, R.id.selection_delete, R.id.selection_rename).map(::on))
        assertEquals(listOf(true, true), listOf(R.id.selection_copy, R.id.selection_share).map(::on))
        assertFalse(DropDialog.mayDelete(context, path, emptyList()))
    }

    @Test
    fun aBookmarkMadeOnlineOpensItsPageInTheCopy() {
        val library = Library(context)
        val copy = File(context.getExternalFilesDir(null), "a.cbz").apply { writeBytes(Fixtures.zipBytes("1.png" to TestImages.png(4, 6), "2.png" to TestImages.png(5, 6))) }
        assertEquals(id, BookIds.of(copy))
        library.addBookmark(Bookmark(path, "a.cbz", 3, "", 1L, id))
        library.setPageCounts(id, PageCounts(4, 2, setOf(0, 2)))
        Prefs(context).startupTab = Prefs.TAB_BOOKMARKS
        fun opened(at: String): Pair<String?, Int> {
            library.seen(BookRef(id, at))
            val activity = launch()
            activity.recycler().findViewHolderForAdapterPosition((activity.recycler().adapter as BookAdapter).positionOf(at))!!.itemView.performClick()
            activity.settle()
            return shadowOf(activity).nextStartedActivity.let { it.getStringExtra(ViewerActivity.EXTRA_PATH) to it.getIntExtra(ViewerActivity.EXTRA_PAGE, -9) }
        }
        assertEquals(copy.path to 1, opened(copy.path))
        assertEquals(path to 3, opened(path))
    }

    @Test
    fun theThumbnailsOfABookOnlineAndItsCopyAreKeptApart() {
        val library = Library(context)
        library.setPageCounts(id, PageCounts(7, 2, setOf(0, 2, 3, 4, 5)))
        library.setCoverPage(BookRef(id, path), 6)
        fun tag(at: String) = Thumbs.hiddenTag(BookEntry(Remotes.file(at), "a.cbz", false, EntryType.ARCHIVE, 1, 1, id = id), library.hiddenAll())
        val copy = File(tmp.root, "a.cbz").path
        assertEquals("|c6|o" to "|c1", tag(path) to tag(copy))
        assertEquals(mapOf(path to 6), library.hiddenAll().coversByPath)
        library.countPages(id, 2)
        assertEquals("|c6|o" to "|c1", tag(path) to tag(copy))
        assertEquals(mapOf(path to 6), library.hiddenAll().coversByPath)
        // Both show their first page: two images all the same.
        library.setCoverPage(BookRef(id, path), null)
        assertEquals("|o" to "", tag(path) to tag(copy))
    }

    @Test
    fun whatItsListTellsIsNotKeptAsItsContents() {
        Prefs(context).setSort(Prefs.TAB_HISTORY, TabSort(SortLevel(SortKey.LENGTH)))
        val activity = launch()
        assertEquals(7, (activity.recycler().adapter as BookAdapter).entries().single { it.path == path }.pages)
        val facts = BookFactsCache(context)
        assertTrue(facts.isLoaded)
        assertNull(facts.get(id))
        assertEquals(7, facts.listed(id)!!.pages)
    }

    @Test
    fun aBookOfPagesOnlyIsNotCopiedNorConvertedAndSharesNoFile() {
        val pagesOnly = CatalogShare.path("f", "b.cbz")
        val each = BookPages.Each(web.https("books.example", "/p/").toString() + "{pageNumber}", "png", 7)
        share.store.put(CatalogFolder("f", "F", share.store.get("f")!!.books + CatalogBook("b.cbz", "B", "b", pages = each), Follows.NOTHING))
        Library(context).addHistory(HistoryItem(pagesOnly, "b.cbz", 0, 0, 2L, BookId(0xb)))
        val activity = launch()
        fun select(path: String) {
            activity.recycler().findViewHolderForAdapterPosition((activity.recycler().adapter as BookAdapter).positionOf(path))!!.itemView.performLongClick()
            activity.settle()
        }
        fun converts(): Boolean {
            activity.findViewById<View>(R.id.selection_more).performClick()
            activity.settle()
            val menu = activity.moreMenu!!
            return (0 until menu.childCount).any { i -> menu.getChildAt(i).tag.let { it == ListActivity.MORE_CONVERT_TAG || it in MoreAction.REBUILDS } }
        }
        select(path)
        assertTrue("one with a file", activity.findViewById<View>(R.id.selection_copy).isEnabled && converts())
        // Let go again.
        select(path)
        select(pagesOnly)
        assertFalse(activity.findViewById<View>(R.id.selection_copy).isEnabled)
        assertFalse(converts())
        val send = activity.findViewById<View>(R.id.selection_share)
        assertTrue(send.isEnabled)
        send.performClick()
        activity.settle()
        val dialog = ShadowDialog.getShownDialogs().filterIsInstance<AlertDialog>().last { it.isShowing }
        assertEquals(View.GONE, dialog.findViewById<View>(R.id.share_file_row)!!.visibility)
        dialog.dismiss()
    }
}
