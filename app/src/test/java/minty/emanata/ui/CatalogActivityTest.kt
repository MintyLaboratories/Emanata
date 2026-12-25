package minty.emanata.ui

import android.app.Application
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.SearchView
import androidx.appcompat.widget.Toolbar
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.material.chip.ChipGroup
import minty.emanata.R
import minty.emanata.catalog.CatalogBook
import minty.emanata.catalog.CatalogEntry
import minty.emanata.catalog.CatalogFolder
import minty.emanata.catalog.CatalogShare
import minty.emanata.catalog.CatalogThumbsTest
import minty.emanata.catalog.Closed
import minty.emanata.catalog.FakeArchive
import minty.emanata.catalog.FakeCatalog
import minty.emanata.catalog.Follows
import minty.emanata.data.BookId
import minty.emanata.data.HistoryItem
import minty.emanata.data.Library
import minty.emanata.data.Prefs
import minty.emanata.net.FakeWeb
import minty.emanata.net.MeteredStart
import minty.emanata.net.NetPolicy
import minty.emanata.net.Remotes
import minty.emanata.testing.idleUntil
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import java.util.concurrent.CountDownLatch

/** The online catalog's screen over a made-up Internet Archive. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w900dp-h700dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CatalogActivityTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var context: Application
    private val web = FakeWeb()
    private val archive = FakeArchive(web)
    private lateinit var share: CatalogShare
    private var controller: ActivityController<CatalogActivity>? = null

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        context.getSharedPreferences("library", 0).edit().clear().commit()
        CatalogShare.metered(false)
        share = CatalogShare(archive.catalog, tmp.newFolder("store"))
        // As on a device: the main thread never waits on the network.
        Remotes.onMainThread = { Looper.getMainLooper().thread === Thread.currentThread() }
    }

    @After
    fun tearDown() {
        controller?.let { c -> idleUntil("the screen's leftover work") { c.get().model.top.job?.isActive != true } }
        controller?.pause()?.stop()?.destroy()
        share.close()
        web.close()
    }

    private val screen: CatalogActivity get() = controller!!.get()

    private fun launch(path: String = "/net/${CatalogShare.ID}", highlight: String? = null, saved: Bundle? = null) {
        val intent = CatalogActivity.intentOf(context, path, highlight)
        controller = Robolectric.buildActivity(CatalogActivity::class.java, intent).create(saved).start().also { if (saved != null) it.restoreInstanceState(saved) }.postCreate(saved).resume().visible()
        settle()
    }

    /** Runs the main looper until the list shown is in, and the grid shows it. */
    private fun settle() {
        idleUntil("the catalog listed") { !screen.model.top.loading && adapter.settled }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private val grid: RecyclerView get() = screen.findViewById(R.id.catalog_grid)
    private val adapter get() = grid.adapter as CatalogAdapter

    private fun titles() = adapter.currentList.mapNotNull { it.entry?.title }

    private fun foot() = adapter.currentList.lastOrNull()?.foot

    private fun tap(title: String) {
        val at = adapter.currentList.indexOfFirst { it.entry?.title == title }
        assertTrue("$title in ${titles()}", at >= 0)
        grid.scrollToPosition(at)
        shadowOf(Looper.getMainLooper()).idle()
        grid.findViewHolderForAdapterPosition(at)!!.itemView.performClick()
        settle()
    }

    private fun longTap(title: String): List<String> {
        val at = adapter.currentList.indexOfFirst { it.entry?.title == title }
        grid.findViewHolderForAdapterPosition(at)!!.itemView.performLongClick()
        return (ShadowDialog.getLatestDialog() as AlertDialog).listView.let { l -> (0 until l.adapter.count).map { l.adapter.getItem(it).toString() } }
    }

    private fun title() = screen.supportActionBar?.title?.toString()

    private fun emptyText() = screen.findViewById<TextView>(R.id.catalog_empty_text).takeIf { screen.findViewById<View>(R.id.catalog_empty).isShown }?.text?.toString()

    private fun started(): Intent? = shadowOf(screen).nextStartedActivity

    private fun items(count: Int) = (1..count).forEach { archive.listed("item-$it", "Item $it") }

    @Test
    @Config(qualifiers = "w360dp-h740dp")
    fun aLongTitleShowsWholeOnAPhone() {
        val name = "Harbor Light Keepers 1-90"
        archive.collection("shelf-a", name, items = 3)
        launch()
        tap(name)
        val bar = screen.findViewById<ViewGroup>(R.id.catalog_toolbar)
        val label = (0 until bar.childCount).map(bar::getChildAt).filterIsInstance<TextView>().first { it.text.toString() == name }
        assertEquals("${label.paint.measureText(name)} in ${label.width} at ${label.textSize}", 0, label.layout.getEllipsisCount(label.lineCount - 1))
    }

    @Test
    fun theTopListsCollectionsAndItemsWithTheirCovers() {
        archive.collection("shelf-a", "Shelf A", items = 1234)
        archive.listed("item-1", "Item 1", more = mapOf("creator" to "Ann", "year" to "1950"))
        web.on("archive.org", "/services/img/item-1") { MockResponse().setBody(Buffer().write(CatalogThumbsTest.png())) }
        launch()
        assertEquals(listOf("Shelf A", "Item 1"), titles())
        assertEquals("Catalog", title())
        val details = (0..1).map { grid.findViewHolderForAdapterPosition(it)!!.itemView.findViewById<TextView>(R.id.catalog_detail).text.toString() }
        assertEquals(listOf("1,234 items", "Ann · 1950"), details)
        val cell = grid.findViewHolderForAdapterPosition(1)!!.itemView
        idleUntil("the cover") { cell.findViewById<View>(R.id.catalog_placeholder).visibility == View.GONE }
        assertEquals(View.VISIBLE, grid.findViewHolderForAdapterPosition(0)!!.itemView.findViewById<View>(R.id.catalog_placeholder).visibility)
    }

    @Test
    fun coversAreAskedForOnlyByCellsOnTheScreen() {
        items(50)
        launch()
        val asked = { web.paths("archive.org").count { it.startsWith("/services/img/") } }
        idleUntil("covers asked for") { asked() > 0 && asked() >= grid.childCount }
        assertTrue("${asked()} of 50", asked() < 40)
    }

    @Test
    fun theNextPageIsAskedForOnceTheListsEndComesUp() {
        items(120)
        launch()
        assertEquals(50, titles().size)
        assertEquals(1, archive.queries.count { "mediatype:texts" in it.first })
        repeat(3) { grid.scrollToPosition(49); grid.scrollBy(0, 1) }
        idleUntil("the second page") { titles().size == 100 }
        settle()
        assertEquals("the end is far again", 2, archive.queries.count { "mediatype:texts" in it.first })
        grid.scrollToPosition(99)
        idleUntil("the last page") { titles().size == 120 }
        settle()
        assertNull(foot())
        assertEquals(listOf("1", "2", "3"), archive.queries.filter { "mediatype:texts" in it.first }.map { it.second })
        assertEquals("120 items", screen.supportActionBar?.subtitle)
    }

    @Test
    @Config(qualifiers = "w360dp-h740dp")
    fun aRowScrolledUpToStaysWhileCoversComeIn() {
        InstrumentationRegistry.getInstrumentation().setInTouchMode(true)
        items(50)
        launch()
        val layout = grid.layoutManager as GridLayoutManager
        grid.scrollToPosition(49)
        settle()
        val at = 5 * layout.spanCount
        assertTrue("${layout.findFirstVisibleItemPosition()}", layout.findFirstVisibleItemPosition() > at)
        grid.scrollToPosition(at)
        repeat(10) {
            grid.requestLayout()
            settle()
        }
        assertEquals(at, layout.findFirstVisibleItemPosition())
    }

    @Test
    fun aListLongerThanTheSearchGoesSaysSo() {
        items(3)
        archive.unlisted = 20_000
        launch()
        repeat(3) { settle() }
        assertEquals(3, titles().size)
        assertEquals(CatalogAdapter.Foot.CUT, foot())
        val text = grid.findViewHolderForAdapterPosition(3)!!.itemView.findViewById<TextView>(R.id.catalog_more_text).text
        assertEquals("Only the first 3 are listed: narrow the search", text)
    }

    @Test
    fun aSearchShowsWhatItFindsAndAnOlderOneNeverReplacesIt() {
        archive.listed("item-1", "Red Moon")
        archive.listed("item-2", "Blue Sun")
        launch()
        val gate = CountDownLatch(1)
        archive.beforeSearch = { if (it.startsWith("(red)")) gate.await() }
        screen.search("red")
        idleUntil("the first search asked") { archive.queries.any { it.first.startsWith("(red)") } }
        screen.search("blue")
        settle()
        assertEquals(listOf("Blue Sun"), titles())
        gate.countDown()
        idleUntil("the first search answered") { web.asked.size >= 4 }
        settle()
        assertEquals(listOf("Blue Sun"), titles())
        assertEquals("“blue”", title())
        // One Back leaves the search.
        screen.onBackPressedDispatcher.onBackPressed()
        settle()
        assertEquals(listOf("Red Moon", "Blue Sun"), titles())
        screen.search("green")
        settle()
        assertEquals("No matches", emptyText())
    }

    @Test
    fun theOtherTopIsBrowsedAndSearched() {
        archive.listed("item-1", "Red Moon")
        archive.listed("item-2", "Red Essay", inside = listOf("essays"))
        launch()
        val tops = screen.findViewById<ChipGroup>(R.id.catalog_tops)
        assertEquals(listOf("Comics", "All texts"), (0 until tops.childCount).map { (tops.getChildAt(it) as TextView).text.toString() })
        screen.search("red")
        settle()
        assertEquals(listOf("Red Moon"), titles())
        tops.getChildAt(1).performClick()
        settle()
        assertEquals(listOf("Red Moon", "Red Essay"), titles())
        assertEquals("“red”", title())
        screen.onBackPressedDispatcher.onBackPressed()
        settle()
        assertEquals(1, screen.model.top.root)
    }

    @Test
    fun anItemOfOneBookOpensItAndIsLeftBehind() {
        archive.item("item-a", "Item A", archive.pdf("One.pdf"))
        launch()
        tap("Item A")
        val reader = started()!!
        assertEquals(ViewerActivity::class.java.name, reader.component!!.className)
        assertEquals(CatalogShare.path("item-a", "One.pdf") to -1, reader.getStringExtra(ViewerActivity.EXTRA_PATH) to reader.getIntExtra(ViewerActivity.EXTRA_PAGE, 0))
        assertEquals("Back leads to the list", listOf("Item A"), titles())
        // Opened again, what is kept opens it at once, and is looked at anew.
        tap("Item A")
        assertNotNull(started())
        idleUntil("its list asked for again") { web.paths("archive.org").count { it == "/metadata/item-a" } == 2 }
    }

    @Test
    fun anItemOfManyBooksListsThemAndFiltersThem() {
        archive.item("item-a", "Item A", archive.pdf("One.pdf", count = 7), archive.cbz("Two.cbz"), archive.cbz("Three.cbz"))
        launch()
        tap("Item A")
        assertEquals("Item A", title())
        assertEquals(listOf("One", "Three", "Two"), titles())
        assertEquals("7 pages", grid.findViewHolderForAdapterPosition(0)!!.itemView.findViewById<TextView>(R.id.catalog_detail).text)
        assertNull(started())
        val asked = archive.queries.size
        screen.filter("t")
        settle()
        assertEquals(listOf("Three", "Two"), titles())
        assertEquals("the catalog is not searched", asked, archive.queries.size)
        tap("Two")
        assertEquals(CatalogShare.path("item-a", "Two.cbz"), started()!!.getStringExtra(ViewerActivity.EXTRA_PATH))
    }

    @Test
    fun aBookOnlyLentSaysSo() {
        archive.item("item-a", "Item A", archive.pdf("One.pdf"), meta = JSONObject().put("access-restricted-item", "true"))
        launch("/net/${CatalogShare.ID}/item-a")
        assertEquals(View.VISIBLE, grid.findViewHolderForAdapterPosition(0)!!.itemView.findViewById<View>(R.id.catalog_closed).visibility)
        tap("One")
        assertNull(started())
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        assertEquals(context.getString(R.string.catalog_lent_msg), dialog.findViewById<TextView>(android.R.id.message)!!.text)
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("https://archive.org/details/item-a/One", started()!!.dataString)
    }

    @Test
    fun anItemWhoseOnlyBookIsClosedListsIt() {
        archive.item("item-a", "Item A", archive.pdf("One.pdf"), meta = JSONObject().put("access-restricted-item", "true"))
        launch()
        tap("Item A")
        assertNull(started())
        assertEquals(listOf("One"), titles())
    }

    @Test
    fun aFailureSaysWhyAndIsTriedAgain() {
        archive.listed("item-1", "Item 1")
        web.status("archive.org", "/advancedsearch.php", 503)
        launch()
        assertEquals("Catalog isn't reachable", emptyText())
        val good = FakeArchive(web)
        good.listed("item-1", "Item 1")
        screen.findViewById<View>(R.id.catalog_retry).performClick()
        settle()
        assertEquals(listOf("Item 1"), titles())
        assertNull(emptyText())
        good.catalog.close()
    }

    @Test
    fun whatIsKeptShowsWhileTheCatalogCannotBeAsked() {
        share.store.put(CatalogFolder("item-a", "Item A", listOf("One", "Two").map { CatalogBook("$it.pdf", it, it) }, Follows.BY_NAME))
        web.status("archive.org", "/metadata/item-a", 503)
        launch("/net/${CatalogShare.ID}/item-a", highlight = "/net/${CatalogShare.ID}/item-a/Two.pdf")
        assertEquals(listOf("One", "Two"), titles())
        assertEquals("Item A", title())
        assertNull(emptyText())
        assertNotNull(screen.model.top.failure)
        // It was the first list: Back leaves the screen.
        screen.onBackPressedDispatcher.onBackPressed()
        assertTrue(screen.isFinishing)
    }

    @Test
    fun aRotationKeepsThePlaceWithoutAsking() {
        archive.item("item-a", "Item A", archive.pdf("One.pdf"), archive.pdf("Two.pdf"))
        launch()
        tap("Item A")
        val lists = { web.paths("archive.org").filter { "/img/" !in it && "/page/cover" !in it } }
        val asked = lists()
        controller!!.recreate()
        settle()
        assertEquals("Item A" to listOf("One", "Two"), title() to titles())
        assertEquals(asked, lists())
        screen.onBackPressedDispatcher.onBackPressed()
        settle()
        assertEquals(listOf("Item A"), titles())
    }

    @Test
    fun afterTheProcessEndedThePlaceIsListedAgain() {
        archive.listed("item-1", "Red Moon")
        archive.listed("item-2", "Blue Sun")
        launch()
        screen.search("red")
        settle()
        val saved = Bundle()
        controller!!.pause().stop().saveInstanceState(saved).destroy()
        launch(saved = saved)
        assertEquals("“red”" to listOf("Red Moon"), title() to titles())
        screen.onBackPressedDispatcher.onBackPressed()
        settle()
        assertEquals(listOf("Red Moon", "Blue Sun"), titles())
    }

    @Test
    fun whatIsTypedOutlivesTheProcess() {
        fun again() {
            val saved = Bundle()
            controller!!.pause().stop().saveInstanceState(saved).destroy()
            launch(saved = saved)
        }
        fun field() = screen.findViewById<Toolbar>(R.id.catalog_toolbar).menu.findItem(R.id.menu_catalog_search).let { it.isActionViewExpanded to (it.actionView as SearchView).query.toString() }
        archive.item("item-a", "Item A", archive.pdf("One.pdf"), archive.pdf("Two.pdf"))
        launch()
        screen.findViewById<Toolbar>(R.id.catalog_toolbar).menu.findItem(R.id.menu_catalog_search).expandActionView()
        (screen.findViewById<Toolbar>(R.id.catalog_toolbar).menu.findItem(R.id.menu_catalog_search).actionView as SearchView).setQuery("moon", false)
        again()
        assertEquals(true to "moon", field())
        assertEquals("a search not asked for yet", listOf("Item A"), titles())
        // A list left forgets it; a folder's filter filters again.
        tap("Item A")
        screen.filter("tw")
        again()
        assertEquals(true to "tw", field())
        assertEquals(listOf("Two"), titles())
        screen.onBackPressedDispatcher.onBackPressed()
        screen.onBackPressedDispatcher.onBackPressed()
        settle()
        assertEquals(listOf("Item A"), titles())
        assertEquals(false to "", field())
    }

    @Test
    fun underNoneNothingIsAsked() {
        archive.listed("item-1", "Item 1")
        NetPolicy.rules = NetPolicy.rules.copy(meteredNone = true)
        CatalogShare.metered(true)
        launch()
        assertEquals("Catalog: blocked on a metered connection", emptyText())
        assertEquals(emptyList<Any>(), web.asked)
    }

    @Test
    fun onAMeteredConnectionCoversWaitAndALargeBookAsksFirst() {
        archive.item("item-a", "Item A", archive.pdf("One.pdf"), archive.pdf("Two.pdf"))
        val prefs = Prefs(context)
        prefs.netRules.let { assertEquals(MeteredStart.ASK, it.started) }
        CatalogShare.metered(true)
        launch()
        tap("Item A")
        assertTrue(web.paths("archive.org").none { "/img/" in it || "/page/cover" in it })
        // One of 200 MB.
        val folder = share.store.get("item-a")!!
        share.store.put(folder.copy(books = folder.books.map { it.copy(size = 200_000_000) }))
        Remotes.forgetStat(CatalogShare.path("item-a", "One.pdf"))
        grid.findViewHolderForAdapterPosition(0)!!.itemView.performClick()
        idleUntil("the question") { screen.supportFragmentManager.fragments.any { it is LargeBookWarning.Ask } }
        assertNull(started())
    }

    @Test
    fun aLongPressOffersTheAddressWhereItIsPublic() {
        archive.collection("shelf-a", "Shelf A")
        launch()
        assertEquals(listOf("Open", "Share link", "Open in browser"), longTap("Shelf A"))
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        shadowOf(dialog.listView).performItemClick(1)
        val sent = started()!!.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)!!
        assertEquals("https://archive.org/details/shelf-a", sent.getStringExtra(Intent.EXTRA_TEXT))
    }

    @Test
    fun aCatalogOfTheUsersOwnGivesNoAddressAway() {
        share.close()
        val own = FakeCatalog(web)
        web.text("books.example", "/list/f", "")
        own.folders["f"] = CatalogFolder("f", "Folder", listOf(CatalogBook("a.cbz", "A", "a", closed = Closed.PRIVATE), CatalogBook("b.cbz", "B", "b")), Follows.NOTHING)
        share = CatalogShare(own, tmp.newFolder("own"))
        launch("/net/${CatalogShare.ID}/f")
        assertEquals(listOf("A", "B"), titles())
        assertEquals(listOf("Open"), longTap("A"))
        assertFalse(screen.findViewById<View>(R.id.catalog_tops).isShown)
    }

    @Test
    @Config(sdk = [29])
    fun theLibraryHandsItsFoldersOver() {
        val device = android.os.Environment.getExternalStorageDirectory().apply { mkdirs() }
        shadowOf(context).grantPermissions(android.Manifest.permission.READ_EXTERNAL_STORAGE)
        archive.item("item-a", "Item A", archive.pdf("One.pdf"), archive.pdf("Two.pdf"))
        val prefs = Prefs(context)
        prefs.lastPath = device.absolutePath
        // A catalog set as startup folder, as an edited backup could, is not opened at startup.
        prefs.setStartupFolder("/net/${CatalogShare.ID}/item-a")
        val book = CatalogShare.path("item-a", "One.pdf")
        Library(context).addHistory(HistoryItem(book, "One.pdf", 2, 5, 1000L, BookId(7)))
        val list = Robolectric.buildActivity(ListActivity::class.java).setup()
        val library = list.get()
        idleUntil("the library listed") { library.listJob?.isCompleted == true }
        assertEquals(emptyList<Any>(), web.asked)
        assertEquals(device.absolutePath, prefs.lastPath)
        // "Recent" leads to the folder of the book read last.
        ((library.findViewById<RecyclerView>(R.id.recycler).adapter as BookAdapter).header!!).onClick()
        val opened = shadowOf(library).nextStartedActivity
        assertEquals(CatalogActivity::class.java.name, opened.component!!.className)
        assertEquals(CatalogShare.ID to "item-a", opened.getStringExtra(CatalogActivity.EXTRA_SHARE) to opened.getStringExtra(CatalogActivity.EXTRA_FOLDER))
        assertEquals(device.absolutePath, prefs.lastPath)
        awaitLeftoverWork()
        list.pause().stop().destroy()
    }

    @Test
    fun entriesWithoutACatalogEndTheScreen() {
        Remotes.serve(emptyList()) { throw AssertionError("no shares") }
        val gone = Robolectric.buildActivity(CatalogActivity::class.java, Intent(context, CatalogActivity::class.java).putExtra(CatalogActivity.EXTRA_SHARE, "gone")).create().start()
        assertTrue(gone.get().isFinishing)
        assertNull(CatalogEntry.Place("x", "X").cover)
    }
}
