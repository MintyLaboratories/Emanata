package minty.emanata.ui

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.Intent
import android.graphics.drawable.BitmapDrawable
import android.os.Bundle
import android.os.Environment
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.ScrollView
import androidx.appcompat.app.AlertDialog
import androidx.browser.customtabs.CustomTabsIntent
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.tabs.TabLayout
import minty.emanata.R
import minty.emanata.data.BookFactsCache
import minty.emanata.data.LibraryFilter
import minty.emanata.data.MoreAction
import minty.emanata.data.Prefs
import minty.emanata.data.SearchOpen
import minty.emanata.data.SearchSite
import minty.emanata.data.SearchSites
import minty.emanata.data.SortKey
import minty.emanata.data.SortLevel
import minty.emanata.data.TabSort
import minty.emanata.data.ToolbarButton
import minty.emanata.data.ToolbarButtons
import minty.emanata.net.Metered
import minty.emanata.net.Remotes
import minty.emanata.net.SiteIcons
import minty.emanata.reader.Fixtures
import minty.emanata.reader.TestImages
import minty.emanata.testing.idleUntil
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Searching sites from the library: the search field's site picker, and selection ⋮ "Search…" for one book or folder. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "w900dp-h1400dp")
class ListActivitySearchTest {

    private lateinit var context: Application
    private lateinit var prefs: Prefs
    private lateinit var dir: File
    private lateinit var book: File
    private lateinit var tagged: File
    private lateinit var folder: File

    private val a = SearchSite("Alpha", "https://a.example/s?q={q}")
    private val b = SearchSite("Beta", "https://b.example/{q}", enabled = false)
    private val c = SearchSite("Gamma", "http://c.example/?k={q}")

    /** Hosts icons were asked of; no request leaves the machine. */
    private val asked = ArrayList<String>()
    private val client = SiteIcons.client
    private val probe = Metered.probe

    /** What searches held by [holdSearch] wait for. */
    private val searchGo = CountDownLatch(1)

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        shadowOf(context).grantPermissions(Manifest.permission.READ_EXTERNAL_STORAGE)
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        for (name in listOf("ui", "library")) context.getSharedPreferences(name, 0).edit().clear().commit()
        prefs = Prefs(context)
        dir = File(Environment.getExternalStorageDirectory(), "shelf").apply { mkdirs() }
        val page = TestImages.png(4, 6)
        book = Fixtures.zip(File(dir, "Zorp Tales 003 (2019) (Digital).cbz"), "01.png" to page)
        tagged = Fixtures.zip(
            File(dir, "qc07.cbz"),
            "ComicInfo.xml" to "<ComicInfo><Series>Quux Chronicle</Series><Number>7</Number></ComicInfo>".toByteArray(),
            "01.png" to page
        )
        folder = File(dir, "Zorp Folder").apply { mkdirs() }
        prefs.lastPath = dir.absolutePath
        prefs.searchSites = SearchSites(listOf(a, b, c))
        SiteIconViews.forget()
        SiteIconViews.dir(context).deleteRecursively()
        SiteIcons.client = {
            OkHttpClient.Builder().addInterceptor { chain ->
                synchronized(asked) { asked += chain.request().url.host }
                throw IOException("offline in tests")
            }.build()
        }
        Metered.probe = { Metered.Link(connected = true, notMetered = true, activeMetered = false) }
        Metered.forget()
    }

    @After
    fun tearDown() {
        searchGo.countDown()
        awaitLeftoverWork()
        SiteIcons.client = client
        Metered.probe = probe
        Metered.forget()
        SiteIconViews.forget()
    }

    private fun ListActivity.quiet() =
        listJob?.isCompleted == true && listOf(classifyJob, factsJob, presenceJob, moreLook).none { it?.isCompleted == false }

    private fun ListActivity.settle() = idleUntil("the library screen quiet") { quiet() }

    /** Holds this screen's search of subfolders until [searchGo] opens. */
    private fun ListActivity.holdSearch() {
        val search = searchBelow
        searchBelow = { root, text, alive ->
            searchGo.await()
            search(root, text, alive)
        }
    }

    private fun launch(): ListActivity = Robolectric.buildActivity(ListActivity::class.java).setup().get().also { it.settle() }

    private fun ListActivity.searchItem() = findViewById<MaterialToolbar>(R.id.toolbar).menu.findItem(R.id.menu_search)

    private fun ListActivity.openSearch() {
        searchItem().expandActionView()
        settle()
    }

    private fun ListActivity.listed(): List<String> =
        (findViewById<RecyclerView>(R.id.recycler).adapter as BookAdapter).entries().map { it.name }

    /** Taps the search field's picker and the row for [site] (null: Files). */
    private fun ListActivity.pick(site: SearchSite?) {
        searchPicker!!.performClick()
        settle()
        val rows = searchTargets!!
        (0 until rows.childCount).map { rows.getChildAt(it) }.single { (it.tag as WebSearch.Target).site == site }.performClick()
        settle()
    }

    private fun ListActivity.longPress(file: File) {
        val recycler = findViewById<RecyclerView>(R.id.recycler)
        val position = (recycler.adapter as BookAdapter).positionOf(file.absolutePath)
        recycler.findViewHolderForAdapterPosition(position)!!.itemView.performLongClick()
        settle()
    }

    /** The selection ⋮ menu's items. */
    private fun ListActivity.moreItems(): List<Any?> {
        findViewById<View>(R.id.selection_more).performClick()
        settle()
        val menu = moreMenu ?: return emptyList()
        return (0 until menu.childCount).map { menu.getChildAt(it).tag }
    }

    /** Selection ⋮ "Search…" for [file]: its dialog. */
    private fun ListActivity.searchFor(file: File): WebSearch.ForItem {
        longPress(file)
        findViewById<View>(R.id.selection_more).performClick()
        settle()
        val menu = moreMenu!!
        (0 until menu.childCount).map { menu.getChildAt(it) }.single { it.tag == MoreAction.SEARCH }.performClick()
        return searchItem!!
    }

    private fun WebSearch.ForItem.targets(): List<SearchSite?> =
        WebSearch.targetsOf(dialog.findViewById<ViewGroup>(R.id.search_item_targets)!!).map { it.site }

    private fun WebSearch.ForItem.tap(site: SearchSite?) {
        val rows = dialog.findViewById<ViewGroup>(R.id.search_item_targets)!!
        (0 until rows.childCount).map { rows.getChildAt(it) }.single { (it.tag as WebSearch.Target).site == site }.performClick()
    }

    private fun ListActivity.started(): Intent = shadowOf(this).nextStartedActivity

    @Test
    fun thePickerShowsOnlyWithAnEnabledSiteAndStartsOnFiles() {
        prefs.searchSites = SearchSites(listOf(b))
        val activity = launch()
        activity.openSearch()
        assertEquals(View.GONE, activity.searchPicker!!.visibility)
        activity.searchItem().collapseActionView()
        prefs.searchSites = SearchSites(listOf(a, b, c))
        activity.openSearch()
        assertEquals(View.VISIBLE, activity.searchPicker!!.visibility)
        assertEquals("Search in: Files", activity.searchPicker!!.contentDescription)
        activity.searchPicker!!.performClick()
        activity.settle()
        assertEquals(listOf(null, a, c), WebSearch.targetsOf(activity.searchTargets!!).map { it.site })
    }

    @Test
    fun aSiteSearchOpensItsResultsOverTheAppAndLeavesTheListAlone() {
        val activity = launch()
        val all = activity.listed()
        activity.openSearch()
        activity.pick(a)
        assertEquals(a, activity.searchSite)
        assertEquals("Search in: Alpha", activity.searchPicker!!.contentDescription)
        assertEquals("Search Alpha…", activity.searchView!!.queryHint)
        activity.searchView!!.setQuery("zorp tales", false)
        activity.settle()
        assertEquals(all, activity.listed())
        activity.searchView!!.setQuery("zorp tales", true)
        val intent = activity.started()
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals("https://a.example/s?q=zorp%20tales", intent.dataString)
        assertTrue(intent.hasExtra(CustomTabsIntent.EXTRA_SESSION))
        // Back to Files, the text filters the list.
        activity.pick(null)
        assertEquals(listOf(book.name), activity.listed())
        // Each time search opens, it searches the files.
        activity.pick(c)
        activity.searchItem().collapseActionView()
        activity.openSearch()
        assertNull(activity.searchSite)
        assertEquals(context.getString(R.string.search_hint), activity.searchView!!.queryHint)
    }

    @Test
    fun anOpenSearchKeepsItsTextAndTargetThroughARecreate() {
        val screen = Robolectric.buildActivity(ListActivity::class.java).setup()
        screen.get().apply {
            settle()
            openSearch()
            searchView!!.setQuery("zorp tales", false)
            settle()
        }
        screen.recreate()
        screen.get().apply {
            settle()
            assertTrue(searchItem().isActionViewExpanded)
            assertEquals("zorp tales", searchView!!.query.toString())
            assertNull(searchSite)
            assertEquals(listOf(book.name), listed())
            pick(a)
        }
        screen.recreate()
        screen.get().apply {
            settle()
            assertEquals(a, searchSite)
            assertEquals("zorp tales", searchView!!.query.toString())
            assertEquals(3, listed().size)
            searchItem().collapseActionView()
            settle()
        }
        // Closed, it stays closed.
        screen.recreate()
        screen.get().apply {
            settle()
            assertFalse(searchItem().isActionViewExpanded)
            assertEquals(3, listed().size)
        }
    }

    /** Runs [check] with the Search button on the toolbar, then with it in the menu. */
    private fun withAndWithoutTheButton(check: () -> Unit) {
        for (shown in listOf(true, false)) {
            prefs.toolbarButtons = ToolbarButtons.DEFAULT.with(ToolbarButton.SEARCH, shown)
            prefs.lastPath = dir.absolutePath
            check()
        }
    }

    private fun ListActivity.assertSearching(text: String, site: SearchSite?, typing: Boolean, listed: List<String>) {
        settle()
        assertTrue(searchItem().isActionViewExpanded)
        assertEquals(text, searchView!!.query.toString())
        assertEquals(site, searchSite)
        assertEquals(typing, searchView!!.hasFocus())
        assertEquals(listed, listed())
    }

    private fun ListActivity.assertNotSearching(listed: List<String>) {
        settle()
        assertFalse(searchItem().isActionViewExpanded)
        assertEquals("", searchView!!.query.toString())
        assertEquals(listed.toSet(), listed().toSet())
    }

    @Test
    fun aRecreateKeepsTheFieldFocusedOnlyWhileTypedIn() = withAndWithoutTheButton {
        val screen = Robolectric.buildActivity(ListActivity::class.java).setup()
        screen.get().apply {
            settle()
            openSearch()
            searchView!!.setQuery("zorp tales", false)
            assertSearching("zorp tales", null, typing = true, listOf(book.name))
        }
        screen.recreate()
        screen.get().apply {
            assertSearching("zorp tales", null, typing = true, listOf(book.name))
            searchView!!.setQuery("zorp tales", true)
        }
        screen.recreate()
        screen.get().assertSearching("zorp tales", null, typing = false, listOf(book.name))
        screen.pause().stop().destroy()
    }

    @Test
    fun listingTheSameFolderAgainKeepsTheSearch() = withAndWithoutTheButton {
        val screen = Robolectric.buildActivity(ListActivity::class.java).setup()
        screen.get().apply {
            settle()
            openSearch()
            searchView!!.setQuery("zorp tales", false)
            settle()
            invalidateOptionsMenu()
            assertSearching("zorp tales", null, typing = true, listOf(book.name))
            shadowOf(this).clickMenuItem(R.id.menu_refresh)
            assertSearching("zorp tales", null, typing = true, listOf(book.name))
            searchView!!.setQuery("zorp tales", true)
        }
        // Another screen over the library, then back.
        screen.pause().stop()
        val added = Fixtures.zip(File(dir, "Zorp Tales 004.cbz"), "01.png" to TestImages.png(4, 6))
        screen.restart().start().resume()
        screen.get().apply {
            assertSearching("zorp tales", null, typing = false, listOf(book.name, added.name))
            pick(a)
            invalidateOptionsMenu()
            settle()
            assertEquals(a, searchSite)
            assertEquals("zorp tales", searchView!!.query.toString())
            // Closed, it stays closed.
            searchItem().collapseActionView()
            invalidateOptionsMenu()
            assertNotSearching(listOf(folder.name, book.name, added.name, tagged.name))
        }
        // Windows deletes no file a cover is being read from.
        idleUntil("the covers read") { !(screen.get().findViewById<RecyclerView>(R.id.recycler).adapter as BookAdapter).coversBusy }
        assertTrue(added.delete())
        screen.pause().stop().destroy()
    }

    @Test
    fun anotherFolderOrTabClosesTheSearch() = withAndWithoutTheButton {
        val inner = Fixtures.zip(File(folder, "Other 1.cbz"), "01.png" to TestImages.png(4, 6))
        val activity = launch()
        activity.openSearch()
        activity.searchView!!.setQuery("zorp folder", false)
        activity.assertSearching("zorp folder", null, typing = true, listOf(folder.name))
        val recycler = activity.findViewById<RecyclerView>(R.id.recycler)
        recycler.findViewHolderForAdapterPosition((recycler.adapter as BookAdapter).positionOf(folder.absolutePath))!!.itemView.performClick()
        activity.assertNotSearching(listOf(inner.name))
        activity.openSearch()
        activity.searchView!!.setQuery("nothing", false)
        activity.assertSearching("nothing", null, typing = true, emptyList())
        activity.findViewById<TabLayout>(R.id.tabs).getTabAt(2)!!.select()
        activity.assertNotSearching(emptyList())
        // A search on a tab stays through its refresh.
        activity.openSearch()
        activity.searchView!!.setQuery("x", false)
        shadowOf(activity).clickMenuItem(R.id.menu_refresh)
        activity.assertSearching("x", null, typing = true, emptyList())
    }

    @Test
    fun aFolderGoneDuringARecreateTakesItsSearchAlong() {
        prefs.lastPath = folder.absolutePath
        val screen = Robolectric.buildActivity(ListActivity::class.java).setup()
        screen.get().apply {
            settle()
            openSearch()
            searchView!!.setQuery("nothing", false)
            settle()
        }
        folder.deleteRecursively()
        screen.recreate()
        screen.get().settle()
        assertFalse(screen.get().searchItem().isActionViewExpanded)
    }

    @Test
    fun otherToolbarButtonsRebuildTheMenuAroundTheSearch() {
        val screen = Robolectric.buildActivity(ListActivity::class.java).setup()
        val activity = screen.get()
        activity.settle()
        activity.openSearch()
        activity.searchView!!.setQuery("zorp tales", true)
        screen.pause().stop()
        prefs.toolbarButtons = ToolbarButtons.DEFAULT.with(ToolbarButton.SEARCH, false).with(ToolbarButton.SORT, false)
        screen.restart().start().resume()
        activity.assertSearching("zorp tales", null, typing = false, listOf(book.name))
        assertNull(activity.findViewById<MaterialToolbar>(R.id.toolbar).menu.findItem(R.id.menu_bar_sort))
    }

    @Test
    fun aSearchedSiteTurnedOffGivesWayToTheFiles() {
        val activity = launch()
        activity.openSearch()
        activity.pick(a)
        activity.searchView!!.setQuery("zorp tales", false)
        activity.settle()
        assertEquals(3, activity.listed().size)
        prefs.searchSites = SearchSites(listOf(a.copy(enabled = false), c))
        activity.invalidateOptionsMenu()
        activity.assertSearching("zorp tales", null, typing = true, listOf(book.name))
        assertEquals(View.VISIBLE, activity.searchPicker!!.visibility)
        prefs.searchSites = SearchSites(listOf(b))
        activity.invalidateOptionsMenu()
        assertEquals(View.GONE, activity.searchPicker!!.visibility)
    }

    @Test
    fun aBookOpenedFromTheResultsPutsTheKeyboardAway() {
        val activity = launch()
        activity.openSearch()
        activity.searchView!!.setQuery("zorp tales", false)
        activity.settle()
        val recycler = activity.findViewById<RecyclerView>(R.id.recycler)
        recycler.findViewHolderForAdapterPosition((recycler.adapter as BookAdapter).positionOf(book.absolutePath))!!.itemView.performClick()
        activity.assertSearching("zorp tales", null, typing = false, listOf(book.name))
    }

    @Test
    fun theBrowserAppChoiceHandsTheAddressOff() {
        prefs.searchOpen = SearchOpen.BROWSER
        val activity = launch()
        activity.openSearch()
        activity.pick(c)
        activity.searchView!!.setQuery("a|b [c]", true)
        val intent = activity.started()
        assertEquals("http://c.example/?k=a%7Cb%20%5Bc%5D", intent.dataString)
        assertFalse(intent.hasExtra(CustomTabsIntent.EXTRA_SESSION))
        assertTrue(intent.hasCategory(Intent.CATEGORY_BROWSABLE))
    }

    @Test
    fun withoutABrowserItSaysSo() {
        val activity = launch()
        shadowOf(context).checkActivities(true)
        try {
            activity.openSearch()
            activity.pick(a)
            activity.searchView!!.setQuery("x", true)
            assertEquals(context.getString(R.string.search_no_browser), ShadowToast.getTextOfLatestToast())
        } finally {
            shadowOf(context).checkActivities(false)
        }
    }

    @Test
    fun searchIsOfferedForOneItemNeverSeveral() {
        val activity = launch()
        activity.longPress(book)
        assertTrue(MoreAction.SEARCH in activity.moreItems())
        activity.longPress(folder)
        assertFalse(MoreAction.SEARCH in activity.moreItems())
    }

    @Test
    fun searchForOneBookOffersFilesAndTheEnabledSitesWithItsQuery() {
        val activity = launch()
        val search = activity.searchFor(book)
        activity.settle()
        assertTrue(search.dialog.isShowing)
        assertEquals("Zorp Tales 003 (2019)", search.input.text.toString())
        assertEquals(listOf(null, a, c), search.targets())
        search.input.setText("Zorp Tales 3")
        search.tap(c)
        assertFalse(search.dialog.isShowing)
        assertEquals("http://c.example/?k=Zorp%20Tales%203", activity.started().dataString)
    }

    @Test
    fun filesPutsTheQueryInTheLibrarySearchAtOnce() {
        val activity = launch()
        val search = activity.searchFor(folder)
        activity.settle()
        assertEquals("Zorp Folder", search.input.text.toString())
        search.tap(null)
        activity.settle()
        assertTrue(activity.searchItem().isActionViewExpanded)
        assertEquals("Zorp Folder", activity.searchView!!.query.toString())
        assertNull(activity.searchSite)
        assertEquals(listOf(folder.name), activity.listed())
    }

    @Test
    fun filesFindsABookWhoseQueryWasRewrittenFromItsName() {
        val page = TestImages.png(4, 6)
        val grouped = Fixtures.zip(File(dir, "[Grp] Zorp_Tales_-_01.cbz"), "01.png" to page)
        val bracketed = Fixtures.zip(File(dir, "Title [x] (2019).cbz"), "01.png" to page)
        val activity = launch()
        for ((file, query) in listOf(grouped to "Zorp Tales - 01", bracketed to "Title (2019)")) {
            val search = activity.searchFor(file)
            activity.settle()
            assertEquals(query, search.input.text.toString())
            search.tap(null)
            activity.settle()
            assertEquals(query, activity.searchView!!.query.toString())
            assertEquals(file.name, activity.listed().first())
            activity.searchItem().collapseActionView()
            activity.settle()
        }
    }

    @Test
    fun searchingSubfoldersMatchesTheSameWay() {
        val inner = Fixtures.zip(File(folder, "[Grp] Zorp_Tales_-_07.cbz"), "01.png" to TestImages.png(4, 6))
        // Hidden files are left out as in a listing.
        inner.copyTo(File(folder, ".Zorp Tales 07.cbz"))
        prefs.deepSearch = true
        val activity = launch()
        activity.openSearch()
        activity.searchView!!.setQuery("zorp tales 07", false)
        idleUntil("subfolders searched", step = { shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(100)) }) {
            inner.name in activity.listed()
        }
        assertEquals(listOf(inner.name), activity.listed())
    }

    /** Types [text] in the search and waits until the list holds [names]. */
    private fun ListActivity.searchTill(text: String, vararg names: String) {
        openSearch()
        searchView!!.setQuery(text, false)
        idleUntil("found $names", step = { shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(100)) }) { listed() == names.toList() }
    }

    @Test
    fun aFilterReadsTheBooksFoundInSubfolders() {
        BookFactsCache.reset()
        val page = TestImages.png(4, 6)
        val long = Fixtures.zip(File(folder, "Zorp Tales 20.cbz"), "01.png" to page, "02.png" to TestImages.png(5, 6))
        Fixtures.zip(File(folder, "Zorp Tales 21.cbz"), "01.png" to TestImages.png(6, 6))
        prefs.deepSearch = true
        prefs.setFilter(Prefs.TAB_BROWSE, LibraryFilter(minLength = 2))
        launch().searchTill("zorp tales", long.name)
    }

    @Test
    fun subfoldersOfAHiddenFolderOpenedItselfAreSearched() {
        val hidden = File(dir, ".vault").apply { mkdirs() }
        val own = Fixtures.zip(File(hidden, "Zorp Tales 30.cbz"), "01.png" to TestImages.png(4, 6))
        val inner = Fixtures.zip(File(File(hidden, "Inner").apply { mkdirs() }, "Zorp Tales 31.cbz"), "01.png" to TestImages.png(5, 6))
        prefs.deepSearch = true
        prefs.lastPath = hidden.absolutePath
        launch().searchTill("zorp tales", own.name, inner.name)
    }

    /** The keyboard's search key only puts the keyboard away: what was found as the text was typed stays. */
    @Test
    fun committingASearchKeepsWhatWasFoundInSubfolders() {
        val inner = File(folder, "Zorp Tales 10.cbz").apply { writeBytes(ByteArray(0)) }
        prefs.deepSearch = true
        val activity = launch()
        activity.openSearch()
        activity.searchView!!.setQuery("zorp tales", false)
        idleUntil("subfolders searched", step = { shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(100)) }) { inner.name in activity.listed() }
        val found = activity.listed()
        activity.holdSearch()
        activity.searchView!!.setQuery("zorp tales", true)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(500))
        assertEquals(found, activity.listed())
    }

    @Test
    fun comingBackKeepsWhatWasFoundInSubfoldersAndSelected() {
        val inner = List(3) { File(folder, "Zorp Tales 1$it.cbz").apply { writeBytes(ByteArray(0)) } }
        prefs.deepSearch = true
        val controller = Robolectric.buildActivity(ListActivity::class.java).setup()
        val activity = controller.get().also { it.settle() }
        fun searched(done: () -> Boolean) =
            idleUntil("subfolders searched", step = { shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(100)) }, done = done)
        activity.openSearch()
        activity.searchView!!.setQuery("zorp tales", false)
        searched { activity.listed().size == 4 }
        val recycler = activity.findViewById<RecyclerView>(R.id.recycler)
        val at = (recycler.adapter as BookAdapter).positionOf(inner[2].absolutePath)
        idleUntil("the row laid out") { recycler.findViewHolderForAdapterPosition(at) != null }
        recycler.findViewHolderForAdapterPosition(at)!!.itemView.performLongClick()
        assertEquals(listOf(inner[2].name), activity.selection.entries.map { it.name })

        controller.pause().stop()
        // Windows deletes no file a cover is being read from.
        idleUntil("the covers read") { !(recycler.adapter as BookAdapter).coversBusy }
        // Gone meanwhile, a result leaves at once; one new is found once the folder is searched again.
        assertTrue(inner[0].delete())
        File(folder, "Zorp Tales 19.cbz").writeBytes(ByteArray(0))
        activity.holdSearch()
        controller.start().resume()
        activity.settle()
        assertEquals(3, activity.listed().size)
        assertEquals(listOf(inner[2].name), activity.selection.entries.map { it.name })
        searchGo.countDown()
        searched { activity.listed().size == 4 }
        assertEquals(listOf(inner[2].name), activity.selection.entries.map { it.name })
    }

    @Test
    fun aRecreateKeepsWhatWasSelectedInSubfolders() {
        val inner = List(3) { File(folder, "Zorp Tales 1$it.cbz").apply { writeBytes(ByteArray(0)) } }
        prefs.deepSearch = true
        val controller = Robolectric.buildActivity(ListActivity::class.java).setup()
        fun searched() = idleUntil("subfolders searched", step = { shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(100)) }) {
            controller.get().listed().containsAll(inner.map { it.name })
        }
        controller.get().apply {
            settle()
            openSearch()
            searchView!!.setQuery("zorp tales", false)
            searched()
            val recycler = findViewById<RecyclerView>(R.id.recycler)
            for (file in listOf(book, inner[1], inner[2])) {
                val at = (recycler.adapter as BookAdapter).positionOf(file.absolutePath)
                idleUntil("the row laid out") { recycler.findViewHolderForAdapterPosition(at) != null }
                recycler.findViewHolderForAdapterPosition(at)!!.itemView.performLongClick()
            }
        }
        val picked = setOf(book.name, inner[1].name, inner[2].name)
        fun selected() = controller.get().selection.entries.map { it.name }.toSet()
        assertEquals(picked, selected())
        // Held from the start: a screen made anew may search before the test has it.
        context.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, state: Bundle?) = (activity as? ListActivity)?.holdSearch() ?: Unit
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
        controller.recreate()
        // Turned again before its subfolders are searched.
        controller.recreate()
        fun bar() = controller.get().findViewById<MaterialToolbar>(R.id.selection_bar)
        fun move() = controller.get().findViewById<View>(R.id.selection_move)
        fun count(n: Int) = context.resources.getQuantityString(R.plurals.selected_count, n, n)
        controller.get().settle()
        // All count, and nothing is done to a part of them.
        assertEquals(setOf(book.name), selected())
        assertEquals(View.VISIBLE, bar().visibility)
        assertEquals(count(3), bar().title)
        assertEquals(context.getString(R.string.selection_waiting), bar().subtitle)
        assertFalse(move().isEnabled)
        move().performClick()
        assertEquals(count(3), bar().title)
        // With the one listed let go, a tap still selects.
        fun tapBook() = controller.get().findViewById<RecyclerView>(R.id.recycler).run {
            val at = (adapter as BookAdapter).positionOf(book.absolutePath)
            idleUntil("the row laid out") { findViewHolderForAdapterPosition(at) != null }
            findViewHolderForAdapterPosition(at)!!.itemView.performClick()
        }
        tapBook()
        assertEquals(count(2), bar().title)
        tapBook()
        assertEquals(count(3), bar().title)
        assertNull(shadowOf(controller.get()).nextStartedActivity)
        searchGo.countDown()
        searched()
        assertEquals(picked, selected())
        assertEquals(count(3), bar().title)
        assertTrue(move().isEnabled)
    }

    @Test
    fun searchingSubfoldersKeepsTheBestMatchesNotTheFirstFound() {
        // More weak matches than are kept, in a folder walked before the literal one.
        val weak = File(dir, "a weak").apply { mkdirs() }
        repeat(520) { File(weak, "Zorp x Tales $it.cbz").writeBytes(ByteArray(0)) }
        val literal = File(File(dir, "z literal").apply { mkdirs() }, "Zorp Tales.cbz").apply { writeBytes(ByteArray(0)) }
        prefs.deepSearch = true
        val activity = launch()
        activity.openSearch()
        activity.searchView!!.setQuery("zorp tales", false)
        idleUntil("subfolders searched", step = { shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(100)) }) {
            activity.listed().size > 100
        }
        // The literal matches (it and the shelf's own book) lead; 500 are kept.
        val listed = activity.listed()
        assertEquals(setOf(literal.name, book.name), listed.take(2).toSet())
        assertEquals(500, listed.size)
    }

    @Test
    fun whileSearchingBestMatchesComeFirstThenTheChosenSort() {
        val page = TestImages.png(4, 6)
        val names = listOf("Tales of Zorp.cbz", "Zorp's New Tales.cbz", "Zorp_Tales_-_01.cbz", "Zorp_Tales_-_02.cbz")
        for (name in names) Fixtures.zip(File(dir, name), "01.png" to page)
        val activity = launch()
        val unsearched = activity.listed()
        activity.openSearch()
        activity.searchView!!.setQuery("Zorp_Tales", false)
        activity.settle()
        // Literal, then words side by side, then in order, then in any order.
        assertEquals(listOf("Zorp_Tales_-_01.cbz", "Zorp_Tales_-_02.cbz", book.name, "Zorp's New Tales.cbz", "Tales of Zorp.cbz"), activity.listed())
        activity.searchItem().collapseActionView()
        activity.settle()
        assertEquals(unsearched, activity.listed())

        prefs.setSort(Prefs.TAB_BROWSE, TabSort(SortLevel(SortKey.NAME, flipped = true)))
        val flipped = launch()
        flipped.openSearch()
        flipped.searchView!!.setQuery("Zorp_Tales", false)
        flipped.settle()
        assertEquals(listOf("Zorp_Tales_-_02.cbz", "Zorp_Tales_-_01.cbz", book.name, "Zorp's New Tales.cbz", "Tales of Zorp.cbz"), flipped.listed())
    }

    @Test
    fun aBlankQuerySearchesNowhere() {
        val activity = launch()
        val search = activity.searchFor(folder)
        activity.settle()
        search.input.setText("  ")
        search.tap(a)
        assertTrue(search.dialog.isShowing)
        assertEquals(context.getString(R.string.search_item_empty), search.dialog.findViewById<com.google.android.material.textfield.TextInputLayout>(R.id.search_item_query_layout)!!.error)
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test
    fun aBooksComicInfoSeriesReplacesItsFileNameUnlessTypedOver() {
        val activity = launch()
        val search = activity.searchFor(tagged)
        idleUntil("the series read") { search.input.text.toString() != "qc07" }
        assertEquals("Quux Chronicle 7", search.input.text.toString())
        search.dialog.dismiss()
        activity.settle()

        val typed = activity.searchFor(tagged)
        typed.input.setText("my own")
        idleUntil("the series read") { activity.searchRead?.isCompleted != false }
        assertEquals("my own", typed.input.text.toString())
    }

    private val s = SearchSite("Series", "https://s.example/{q}", seriesOnly = true)

    /** What the row of [site] says it is searched for; null when it says nothing. */
    private fun WebSearch.ForItem.note(site: SearchSite?): String? {
        val rows = dialog.findViewById<ViewGroup>(R.id.search_item_targets)!!
        val note = (0 until rows.childCount).map { rows.getChildAt(it) }.single { (it.tag as WebSearch.Target).site == site }
            .findViewById<android.widget.TextView>(R.id.more_action_reason)
        return note.text.toString().takeIf { note.visibility == View.VISIBLE }
    }

    @Test
    fun aSiteThatListsSeriesOnlySaysItIsSearchedWithoutTheNumber() {
        prefs.searchSites = SearchSites(listOf(a, s))
        val activity = launch()
        val search = activity.searchFor(book)
        activity.settle()
        assertEquals("Zorp Tales 003 (2019)", search.input.text.toString())
        assertEquals(listOf(null, null, "Searches for “Zorp Tales”"), listOf(null, a, s).map { search.note(it) })
        search.tap(s)
        assertEquals("https://s.example/Zorp%20Tales", activity.started().dataString)

        val again = activity.searchFor(tagged)
        idleUntil("the series read") { again.input.text.toString() == "Quux Chronicle 7" }
        assertEquals("Searches for “Quux Chronicle”", again.note(s))
        again.tap(a)
        assertEquals("https://a.example/s?q=Quux%20Chronicle%207", activity.started().dataString)

        // A folder's name is the same everywhere.
        val shelf = activity.searchFor(folder)
        activity.settle()
        assertNull(shelf.note(s))
        shelf.tap(s)
        assertEquals("https://s.example/Zorp%20Folder", activity.started().dataString)
    }

    @Test
    fun whatWasTypedGoesToASeriesOnlySiteAsTyped() {
        prefs.searchSites = SearchSites(listOf(a, s))
        val activity = launch()
        val search = activity.searchFor(book)
        activity.settle()
        search.input.setText("Zorp Tales 4")
        assertNull(search.note(s))
        // Typed back to what the field first held: still typed.
        search.input.setText("Zorp Tales 003 (2019)")
        assertNull(search.note(s))
        search.tap(s)
        assertEquals("https://s.example/Zorp%20Tales%20003%20%282019%29", activity.started().dataString)

        activity.openSearch()
        activity.pick(s)
        activity.searchView!!.setQuery("Zorp Tales 5", true)
        assertEquals("https://s.example/Zorp%20Tales%205", activity.started().dataString)
    }

    @Test
    fun closingSearchForStopsTheComicInfoRead() {
        val activity = launch()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        activity.searchComicInfo = { started.countDown(); release.await(10, TimeUnit.SECONDS); null }
        try {
            val search = activity.searchFor(tagged)
            assertTrue(started.await(10, TimeUnit.SECONDS))
            val read = activity.searchRead!!
            assertTrue(read.isActive)
            search.dialog.dismiss()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(read.isCancelled)
        } finally {
            release.countDown()
        }
    }

    @Test
    fun aBookOnAShareHasItsComicInfoReadOnlyWhereTheNetworkRulesAllow() {
        val onShare = Remotes.rootOf("s1") + "/x.cbz"
        assertTrue(WebSearch.readsComicInfo(onShare))
        Metered.probe = { Metered.Link(connected = true, notMetered = false, activeMetered = true, cellular = true) }
        Metered.forget()
        assertFalse(WebSearch.readsComicInfo(onShare))
        assertTrue(WebSearch.readsComicInfo(book.absolutePath))
    }

    @Test
    fun withoutTheSearchButtonFilesOpensTheFieldFromTheMenu() {
        prefs.toolbarButtons = ToolbarButtons.DEFAULT.with(ToolbarButton.SEARCH, false)
        val activity = launch()
        val search = activity.searchFor(folder)
        activity.settle()
        assertEquals(listOf(null, a, c), search.targets())
        search.tap(null)
        activity.settle()
        assertTrue(activity.searchItem().isActionViewExpanded)
        assertEquals("Zorp Folder", activity.searchView!!.query.toString())
        assertEquals(listOf(folder.name), activity.listed())
        activity.searchItem().collapseActionView()
        activity.settle()
        // With no site enabled, Search… still searches the files.
        prefs.searchSites = SearchSites(listOf(b))
        val files = activity.searchFor(book)
        activity.settle()
        assertEquals(listOf(null), files.targets())
    }

    @Test
    fun searchForFilesWhileASearchIsOpenReplacesItsTextAndSearchesTheFiles() {
        prefs.toolbarButtons = ToolbarButtons.DEFAULT.with(ToolbarButton.SEARCH, false)
        val activity = launch()
        activity.searchItem().expandActionView()
        activity.settle()
        activity.pick(a)
        activity.searchView!!.setQuery("something else", false)
        activity.settle()
        val search = activity.searchFor(folder)
        activity.settle()
        search.tap(null)
        activity.settle()
        assertTrue(activity.searchItem().isActionViewExpanded)
        assertNull(activity.searchSite)
        assertEquals("Zorp Folder", activity.searchView!!.query.toString())
        assertEquals(listOf(folder.name), activity.listed())
    }

    @Test
    fun aKeptIconShowsAndASiteWithoutOneShowsItsLetterWhileItsIconIsAskedFor() {
        SiteIconViews.dir(context).mkdirs()
        File(SiteIconViews.dir(context), SiteIcons.keyOf("https://a.example") + ".icon").writeBytes(TestImages.png(16, 16))
        val activity = launch()
        activity.openSearch()
        activity.searchPicker!!.performClick()
        idleUntil("the icons read") { !SiteIconViews.busy }
        val rows = activity.searchTargets!!
        fun icon(site: SearchSite) = (0 until rows.childCount).map { rows.getChildAt(it) }
            .single { (it.tag as WebSearch.Target).site == site }.findViewById<ImageView>(R.id.more_action_icon).drawable
        assertTrue(icon(a) is BitmapDrawable)
        assertEquals("G", (icon(c) as LetterIcon).letter)
        // Alpha's icon is kept; Gamma's is asked for (from Gamma itself: DuckDuckGo is off by default).
        assertEquals(listOf("c.example"), synchronized(asked) { asked.distinct() })
        activity.pick(a)
        assertTrue(activity.searchPicker!!.drawable is BitmapDrawable)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE) // decodes as a device does: garbage is no image
    fun aKeptIconThatNoLongerDecodesIsFetchedAgain() {
        val kept = File(SiteIconViews.dir(context).apply { mkdirs() }, SiteIcons.keyOf("https://a.example") + ".icon")
        kept.writeBytes("not an image".toByteArray())
        File(SiteIconViews.dir(context), SiteIcons.keyOf("http://c.example") + ".icon").writeBytes(TestImages.png(16, 16))
        val activity = launch()
        activity.openSearch()
        activity.searchPicker!!.performClick()
        idleUntil("the icons read") { !SiteIconViews.busy }
        assertEquals(listOf("a.example"), synchronized(asked) { asked.distinct() })
        assertFalse(kept.exists())
    }

    @Test
    fun closingTheScreenClosesTheSearchListAndSearchFor() {
        val listed = Robolectric.buildActivity(ListActivity::class.java).setup()
        listed.get().apply {
            settle()
            openSearch()
            searchPicker!!.performClick()
            settle()
            assertTrue(searchTargets != null)
        }
        listed.pause().stop().destroy()
        assertNull(listed.get().searchTargets)

        val searching = Robolectric.buildActivity(ListActivity::class.java).setup()
        val search = searching.get().also { it.settle() }.searchFor(book)
        searching.get().settle()
        assertTrue(search.dialog.isShowing)
        searching.pause().stop().destroy()
        assertFalse(search.dialog.isShowing)
    }

    @Test
    fun noIconIsAskedForOnAMeteredConnection() {
        Metered.probe = { Metered.Link(connected = true, notMetered = false, activeMetered = true, cellular = true) }
        Metered.forget()
        val activity = launch()
        activity.openSearch()
        activity.searchPicker!!.performClick()
        idleUntil("the icons read") { !SiteIconViews.busy }
        assertEquals(emptyList<String>(), synchronized(asked) { asked.toList() })
    }

    @Test
    fun openingTheSearchFieldOnFilesAsksNoSite() {
        val activity = launch()
        activity.openSearch()
        idleUntil("the icons asked for") { !SiteIconViews.busy }
        assertEquals(emptyList<String>(), synchronized(asked) { asked.toList() })
        activity.searchPicker!!.performClick()
        idleUntil("the icons asked for") { !SiteIconViews.busy }
        assertEquals(listOf("a.example", "c.example"), synchronized(asked) { asked.distinct().sorted() })
    }

    @Test
    fun duckDuckGoIsAskedOnlyWhenTheSettingIsOn() {
        prefs.siteIconsDdg = true
        val activity = launch()
        activity.openSearch()
        activity.searchPicker!!.performClick()
        idleUntil("the icons asked for") { !SiteIconViews.busy }
        val hosts = synchronized(asked) { asked.toList() }
        assertTrue(hosts.toString(), hosts.containsAll(listOf("a.example", "c.example", "icons.duckduckgo.com")))
    }

    @Test
    fun aListOfSitesTallerThanTheScreenScrolls() {
        val many = List(40) { SearchSite("Site $it", "https://s$it.example/?q={q}") }
        prefs.searchSites = SearchSites(many)
        val activity = launch()
        activity.openSearch()
        activity.searchPicker!!.performClick()
        activity.settle()
        val rows = activity.searchTargets!!
        assertEquals(41, rows.childCount)
        val scroll = rows.parent as ScrollView
        val screen = activity.window.decorView.height
        assertTrue("taller than the screen", rows.height > screen)
        assertTrue("${scroll.height} of $screen", scroll.height in 1..screen)
        activity.pick(many.last())
        assertEquals(many.last(), activity.searchSite)
    }
}
