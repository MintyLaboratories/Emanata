package minty.emanata.ui

import android.app.Application
import android.os.Bundle
import android.os.Looper
import android.view.MenuItem
import android.view.View
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.SearchView
import androidx.appcompat.widget.Toolbar
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.MainScope
import minty.emanata.R
import minty.emanata.catalog.Catalog
import minty.emanata.catalog.CatalogEntry
import minty.emanata.catalog.CatalogFs
import minty.emanata.catalog.CatalogShare
import minty.emanata.catalog.CatalogStore
import minty.emanata.catalog.CatalogThumbs
import minty.emanata.catalog.FakeOpds
import minty.emanata.catalog.OpdsCatalog
import minty.emanata.net.AesGcmBox
import minty.emanata.net.FakeWeb
import minty.emanata.net.OpdsAddress
import minty.emanata.net.Remotes
import minty.emanata.net.SecretBox
import minty.emanata.net.Share
import minty.emanata.net.ShareSpeed
import minty.emanata.net.ShareStore
import minty.emanata.testing.idleUntil
import minty.emanata.testing.whileNotStored
import okhttp3.mockwebserver.MockResponse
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
import org.robolectric.shadows.ShadowDialog
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.spec.SecretKeySpec

/** An OPDS catalog on the catalog's screen, stored as the app stores it, and the form that edits it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w900dp-h700dp")
class CatalogOpdsScreenTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var context: Application
    private lateinit var store: ShareStore
    private val web = FakeWeb()
    private val server = FakeOpds(web)
    private var controller: ActivityController<CatalogActivity>? = null

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        for (name in listOf("library", "shares")) context.getSharedPreferences(name, 0).edit().clear().commit()
        CatalogShare.metered(false)
        ShadowDialog.reset()
        ShareStore.defaultBox = AesGcmBox { SecretKeySpec(ByteArray(32) { it.toByte() }, "AES") }
        store = ShareStore(context)
        Remotes.serve({ store.all() }) { share ->
            val address = share.path as OpdsAddress
            val catalog: Catalog = OpdsCatalog(share.name, address.url ?: address.copy(feed = "/").url!!, share.user, share.password, address.secrets, web.client)
            CatalogFs(catalog, CatalogStore(CatalogStore.dirIn(tmp.root, share.id), address.secrets))
        }
        Remotes.onMainThread = { Looper.getMainLooper().thread === Thread.currentThread() }
    }

    @After
    fun tearDown() {
        controller?.let { c -> idleUntil("the screen's leftover work") { c.get().model.top.job?.isActive != true && c.get().copyJob?.isActive != true } }
        controller?.pause()?.stop()?.destroy()
        Remotes.serve(emptyList()) { throw AssertionError("no shares") }
        web.close()
    }

    private fun add(user: String = "", password: String = "", address: OpdsAddress = server.address) =
        store.put(Share("s1", "Books", address, user, password, speed = ShareSpeed.FAST))

    private val screen: CatalogActivity get() = controller!!.get()
    private val grid: RecyclerView get() = screen.findViewById(R.id.catalog_grid)

    private fun launch() {
        controller = Robolectric.buildActivity(CatalogActivity::class.java, CatalogActivity.intentOf(context, "/net/s1")).setup()
        settle()
    }

    private fun settle() {
        idleUntil("the catalog listed") { !screen.model.top.loading && (grid.adapter as CatalogAdapter).settled }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun entries() = (grid.adapter as CatalogAdapter).currentList.mapNotNull { it.entry }

    private fun titles() = entries().map { it.title }

    private fun tap(title: String) {
        val at = entries().indexOfFirst { it.title == title }
        grid.scrollToPosition(at)
        shadowOf(Looper.getMainLooper()).idle()
        grid.findViewHolderForAdapterPosition(at)!!.itemView.performClick()
        settle()
    }

    private fun form(): AlertDialog? = CatalogDialog.find(screen)?.dialog as? AlertDialog

    private fun AlertDialog.type(id: Int, text: String) = findViewById<EditText>(id)!!.setText(text)

    private fun AlertDialog.layout(id: Int) = findViewById<TextInputLayout>(id)!!

    private fun AlertDialog.save() {
        getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun aBookOpensInTheReaderFromASeries() {
        server.feed("", "Books", server.place("All", "/all"))
        server.feed("/all", "All", server.place("Series", "/series"))
        server.feed("/series", "Series", server.book("urn:1", "One", server.stream("/p/{pageNumber}", 12)))
        add()
        launch()
        assertEquals("its name, not its feed's, until told", "Books", screen.supportActionBar!!.title)
        tap("All")
        tap("Series")
        assertEquals(listOf("One"), titles())
        assertEquals("12 pages", grid.findViewHolderForAdapterPosition(0)!!.itemView.findViewById<TextView>(R.id.catalog_detail).text)
        assertNull("one book of a series is still a list", shadowOf(screen).nextStartedActivity)
        tap("One")
        val path = shadowOf(screen).nextStartedActivity.getStringExtra(ViewerActivity.EXTRA_PATH)!!
        assertTrue(path, path.startsWith("/net/s1/") && path.endsWith("/One.cbz"))
        // Its folder is listed again from a path alone, as Show in folder has it.
        controller!!.pause().stop().destroy()
        web.asked.clear()
        controller = Robolectric.buildActivity(CatalogActivity::class.java, CatalogActivity.intentOf(context, path.substringBeforeLast('/'), path)).setup()
        settle()
        assertEquals("Series" to listOf("One"), screen.supportActionBar!!.title to titles())
        assertEquals("/opds/series", web.paths("books.example").first())
    }

    @Test
    fun aRefusedSignInOpensTheFormOnce() {
        web.on("books.example", "/opds") { r ->
            if (r.getHeader("Authorization") == "Basic YW5uOnNlY3JldA==") MockResponse().setBody(server.document("Books", server.place("All", "/all"))) else MockResponse().setResponseCode(401)
        }
        add()
        launch()
        assertEquals("Books doesn't allow guests: add a user name", screen.findViewById<TextView>(R.id.catalog_empty_text).text)
        assertNotNull(form())
        form()!!.dismiss()
        shadowOf(Looper.getMainLooper()).idle()
        // Neither a rotation nor coming back asks again by itself.
        controller!!.recreate()
        settle()
        assertNull(form())
        assertEquals(1, web.asked.size)
        screen.findViewById<View>(R.id.catalog_edit).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        form()!!.apply {
            type(R.id.catalog_user, "ann")
            type(R.id.catalog_password, "secret")
            save()
        }
        idleUntil("the catalog listed") { titles() == listOf("All") }
        assertNull(form())
        assertEquals(2, web.asked.size)
    }

    @Test
    fun aWebPageIsToldFromACatalog() {
        web.text("books.example", "/opds", "<!DOCTYPE html><html></html>", "text/html")
        add()
        launch()
        assertEquals("Books isn't an OPDS catalog: check its address", screen.findViewById<TextView>(R.id.catalog_empty_text).text)
        assertTrue(screen.findViewById<View>(R.id.catalog_edit).isShown)
        assertNull("nothing was refused", form())
    }

    @Test
    fun aLostAddressIsAskedForAndNothingElse() {
        add(address = server.address.copy(feed = null))
        launch()
        assertEquals("The address of Books has to be entered again", screen.findViewById<TextView>(R.id.catalog_empty_text).text)
        assertEquals(emptyList<Any>(), web.asked)
        server.feed("", "Books", server.place("All", "/all"))
        form()!!.apply {
            assertTrue("${layout(R.id.catalog_address_layout).helperText}", "enter it again" in layout(R.id.catalog_address_layout).helperText!!)
            save()
            assertEquals("Enter the catalog's address", layout(R.id.catalog_address_layout).error)
            type(R.id.catalog_address, server.address.url.toString())
            save()
        }
        idleUntil("the catalog listed") { titles() == listOf("All") }
    }

    @Test
    fun aSearchWithoutOneAndOtherOrdersAreTold() {
        val facet = """<link rel="http://opds-spec.org/facet" href="?new" title="Newest" opds:facetGroup="Sort"/><link rel="http://opds-spec.org/facet" href="?" title="By name" opds:activeFacet="true" thr:count="3"/>"""
        server.feed("", "Books", server.place("All", "/all"), search = false)
        server.feed("/all", "All", server.book("urn:1", "One", server.stream("/p/{pageNumber}")), links = facet)
        add()
        launch()
        assertFalse(screen.findViewById<View>(R.id.menu_catalog_facets)?.isShown == true)
        screen.search("one")
        settle()
        assertEquals("Books can't be searched", screen.findViewById<TextView>(R.id.catalog_empty_text).text)
        screen.onBackPressedDispatcher.onBackPressed()
        settle()
        tap("All")
        assertTrue(shadowOf(screen).clickMenuItem(R.id.menu_catalog_facets))
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        assertEquals(listOf("Sort: Newest", "By name (3)"), (0..1).map { dialog.listView.adapter.getItem(it).toString() })
        assertEquals(listOf(false, true), (0..1).map { dialog.listView.isItemChecked(it) })
        dialog.listView.performItemClick(null, 0, 0)
        settle()
        assertEquals("/opds/all?new", web.paths("books.example").last { it.startsWith("/opds/all") })
        screen.onBackPressedDispatcher.onBackPressed()
        settle()
        assertEquals("All" to listOf("One"), screen.supportActionBar!!.title to titles())
    }

    @Test
    fun onlyAFolderListedWholeIsFilteredInsteadOfSearched() {
        val book = { i: Int -> server.book("urn:$i", "Book $i", server.stream("/p/{pageNumber}")) }
        server.feed("", "Books", server.place("Series", "/series"), server.place("Shelf", "/shelf"))
        server.feed("/series", "Series", book(1), book(2))
        server.feed("/shelf", "Shelf", book(1), links = """<link rel="next" href="/opds/shelf2"/>""")
        server.feed("/shelf2", "Shelf", book(2))
        server.feed("/find", "Found", book(2))
        server.search()
        add()
        launch()
        assertFalse(screen.model.top.isFolder)
        tap("Series")
        assertTrue(screen.model.top.isFolder)
        screen.filter("2")
        settle()
        assertEquals(listOf("Book 2"), titles())
        screen.onBackPressedDispatcher.onBackPressed()
        settle()
        tap("Shelf")
        idleUntil("its second page") { titles().size == 2 }
        assertFalse("some of it may not be here", screen.model.top.isFolder)
        screen.search("2")
        settle()
        assertEquals(listOf("Book 2"), titles())
        assertFalse("searched again from its results", screen.model.top.isFolder)
    }

    @Test
    fun aListLeftBeforeItWasListedAgainIsListedOnReturn() {
        pages("/shelf", comic(1), comic(2))
        server.feed("", "Books", server.place("Shelf", "/shelf"))
        server.feed("/find", "Found", comic(2))
        server.search()
        add()
        launch()
        tap("Shelf")
        idleUntil("its second page") { titles().size == 2 }
        settle()
        screen.onBackPressedDispatcher.onBackPressed()
        settle()
        pages("/shelf", comic(3), comic(1), comic(2))
        val newer = web.answerOf("books.example", "/opds/shelf")
        val gate = CountDownLatch(1)
        web.on("books.example", "/opds/shelf") { gate.await(); newer(it) }
        try {
            grid.findViewHolderForAdapterPosition(0)!!.itemView.performClick()
            idleUntil("the list as kept") { titles() == listOf("Book 1", "Book 2") }
            assertTrue(screen.model.top.loading)
            screen.search("2")
            idleUntil("the search") { titles() == listOf("Book 2") }
        } finally {
            gate.countDown()
        }
        settle()
        screen.onBackPressedDispatcher.onBackPressed()
        shadowOf(Looper.getMainLooper()).idle()
        repeat(5) { settle() }
        assertEquals(listOf("Book 3", "Book 1", "Book 2"), titles())
    }

    @Test
    fun aListLeftWhileItIsRefreshedIsListedOnReturn() {
        pages("/shelf", comic(1), comic(2))
        server.feed("", "Books", server.place("Shelf", "/shelf"))
        server.feed("/find", "Found", comic(2))
        server.search()
        add()
        launch()
        tap("Shelf")
        idleUntil("its second page") { titles().size == 2 }
        settle()
        pages("/shelf", comic(3), comic(1), comic(2))
        val newer = web.answerOf("books.example", "/opds/shelf")
        val gate = CountDownLatch(1)
        web.on("books.example", "/opds/shelf") { gate.await(); newer(it) }
        try {
            screen.model.refresh()
            assertTrue(screen.model.top.loading)
            screen.search("2")
            idleUntil("the search") { titles() == listOf("Book 2") }
        } finally {
            gate.countDown()
        }
        settle()
        screen.onBackPressedDispatcher.onBackPressed()
        shadowOf(Looper.getMainLooper()).idle()
        repeat(5) { settle() }
        assertEquals(listOf("Book 3", "Book 1", "Book 2"), titles())
    }

    @Test
    fun aListThatNeverEndsEnds() {
        // Each page leads to another of the same books.
        web.on("books.example", "/opds") { r ->
            val p = r.requestUrl!!.queryParameter("p")?.toInt() ?: 0
            MockResponse().setBody(server.document("Books", server.book("urn:1", "One", server.stream("/p/{pageNumber}")), """<link rel="next" href="/opds?p=${p + 1}"/>"""))
        }
        add()
        launch()
        repeat(5) { settle() }
        assertEquals(listOf("One"), titles())
        assertEquals(2, web.paths("books.example").count { it.startsWith("/opds") && "/cover/" !in it })
    }

    private fun comic(i: Int) = server.book("urn:$i", "Book $i", server.stream("/p/{pageNumber}"))

    private fun novel(i: Int) = server.book("urn:$i", "Novel $i", server.file("/f/$i", "application/epub+zip"))

    /** Serves a list at [path], a page after another, each of the entries [pages] gives it. */
    private fun pages(path: String, vararg pages: String) = web.on("books.example", "/opds$path") { r ->
        val p = r.requestUrl!!.queryParameter("p")?.toInt() ?: 0
        val next = if (p < pages.lastIndex) """<link rel="next" href="/opds$path?p=${p + 1}"/>""" else ""
        MockResponse().setBody(server.document("Mixed", pages[p], next))
    }

    private fun foot() = (grid.adapter as CatalogAdapter).currentList.lastOrNull()?.foot

    private fun emptyText() = screen.findViewById<TextView>(R.id.catalog_empty_text).takeIf { screen.findViewById<View>(R.id.catalog_empty).isShown }?.text?.toString()

    private fun asked(path: String) = web.paths("books.example").count { it.startsWith(path) }

    @Test
    fun pagesWithoutAComicArePassedOver() {
        pages("/first", novel(1) + novel(2), comic(3) + comic(4))
        pages("/middle", comic(1), novel(2), comic(3))
        server.feed("", "Books", server.place("First", "/first"), server.place("Middle", "/middle"))
        add()
        launch()
        tap("First")
        assertEquals(listOf("Book 3", "Book 4"), titles())
        assertNull(emptyText())
        screen.onBackPressedDispatcher.onBackPressed()
        settle()
        tap("Middle")
        idleUntil("the last page") { titles() == listOf("Book 1", "Book 3") }
        settle()
        assertNull(foot())
    }

    @Test
    fun pagesRepeatingWhatIsListedAmongOtherBooksArePassedOver() {
        val shelf = server.place("Shelf", "/shelf")
        pages("/places", shelf + novel(1), shelf + novel(2), shelf + comic(3))
        pages("/shifted", comic(1), comic(1) + novel(2), comic(3))
        server.feed("", "Books", server.place("Places", "/places"), server.place("Shifted", "/shifted"), server.place("Same", "/same"))
        web.on("books.example", "/opds/same") { r ->
            val p = r.requestUrl!!.queryParameter("p")?.toInt() ?: 0
            MockResponse().setBody(server.document("Same", comic(1) + novel(2), """<link rel="next" href="/opds/same?p=${p + 1}"/>"""))
        }
        add()
        launch()
        for ((list, all) in listOf("Places" to listOf("Shelf", "Book 3"), "Shifted" to listOf("Book 1", "Book 3"))) {
            tap(list)
            idleUntil("the last page of $list") { titles() == all }
            settle()
            assertNull(foot())
            screen.onBackPressedDispatcher.onBackPressed()
            settle()
        }
        // One of the same books forever stops to ask.
        tap("Same")
        idleUntil("its foot") { foot() == CatalogAdapter.Foot.HELD }
        settle()
        assertEquals(listOf("Book 1") to 6, titles() to asked("/opds/same"))
    }

    @Test
    fun aListOfOtherBooksIsGoneThroughAFewPagesAtATime() {
        pages("/novels", *Array(7) { novel(it) }, comic(7), *Array(6) { novel(it + 8) }, comic(14))
        server.feed("", "Books", server.place("Novels", "/novels"))
        add()
        launch()
        tap("Novels")
        assertEquals("Nothing to read so far", emptyText())
        assertEquals(5, asked("/opds/novels"))
        val on = screen.findViewById<TextView>(R.id.catalog_retry)
        assertTrue(on.isShown)
        assertEquals("Keep looking", on.text)
        on.performClick()
        idleUntil("the comic behind them") { titles() == listOf("Book 7") }
        idleUntil("the pages after it") { foot() == CatalogAdapter.Foot.HELD }
        assertEquals(13, asked("/opds/novels"))
        val cell = grid.findViewHolderForAdapterPosition(1)!!.itemView
        assertEquals("Nothing more to read so far", cell.findViewById<TextView>(R.id.catalog_more_text).text)
        cell.findViewById<View>(R.id.catalog_more_retry).performClick()
        idleUntil("the last comic") { titles() == listOf("Book 7", "Book 14") }
        settle()
        assertNull(foot())
        assertEquals("each page once", 15, asked("/opds/novels"))
    }

    /** What the bar at the bottom says; null without one. */
    private fun note() = screen.window.decorView.findViewById<TextView>(com.google.android.material.R.id.snackbar_text)?.text?.toString()

    @Test
    fun aRefreshThatFailsSaysSoInAListThatGoesOn() {
        pages("/long", (1..60).joinToString("") { comic(it) }, comic(61))
        server.feed("", "Books", server.place("Long", "/long"))
        add()
        launch()
        tap("Long")
        assertEquals(60, titles().size)
        web.status("books.example", "/opds/long", 503)
        assertNull(note())
        shadowOf(screen).clickMenuItem(R.id.menu_catalog_refresh)
        settle()
        assertEquals("Books isn't reachable", note())
        assertEquals("the old list stays", 60, titles().size)
        assertNull("its rest did not fail", foot())
        // Its Retry asks for the list again, not for the rest.
        pages("/long", comic(1) + comic(2))
        screen.window.decorView.findViewById<View>(com.google.android.material.R.id.snackbar_action).performClick()
        idleUntil("the list as it is now") { titles() == listOf("Book 1", "Book 2") }
        assertNull(foot())
    }

    @Test
    fun afterARefreshThatFailedTheListGoesOnAsScrolled() {
        val first = (1..60).joinToString("") { comic(it) }
        pages("/long", first, comic(61))
        server.feed("", "Books", server.place("Long", "/long"))
        add()
        launch()
        tap("Long")
        web.status("books.example", "/opds/long", 503)
        shadowOf(screen).clickMenuItem(R.id.menu_catalog_refresh)
        settle()
        assertEquals("Books isn't reachable" to 2, note() to asked("/opds/long"))
        grid.scrollBy(0, 1_000_000)
        idleUntil("the rest asked for") { foot() == CatalogAdapter.Foot.FAILED }
        pages("/long", first, comic(61))
        grid.scrollToPosition(60)
        shadowOf(Looper.getMainLooper()).idle()
        grid.findViewHolderForAdapterPosition(60)!!.itemView.findViewById<View>(R.id.catalog_more_retry).performClick()
        idleUntil("the rest after what was listed") { titles().size == 61 }
        settle()
        assertNull(foot())
    }

    @Test
    fun aRestThatFailsIsToldByTheFootAlone() {
        web.on("books.example", "/opds/long") { r ->
            if (r.requestUrl!!.queryParameter("p") != null) MockResponse().setResponseCode(503)
            else MockResponse().setBody(server.document("Mixed", comic(1), """<link rel="next" href="/opds/long?p=1"/>"""))
        }
        server.feed("", "Books", server.place("Long", "/long"))
        add()
        launch()
        tap("Long")
        idleUntil("its foot") { foot() == CatalogAdapter.Foot.FAILED }
        assertNull(screen.window.decorView.findViewById<View>(com.google.android.material.R.id.snackbar_text))
        pages("/long", comic(1), comic(2))
        grid.findViewHolderForAdapterPosition(1)!!.itemView.findViewById<View>(R.id.catalog_more_retry).performClick()
        idleUntil("the rest") { titles() == listOf("Book 1", "Book 2") }
    }

    private fun search(): MenuItem = screen.findViewById<Toolbar>(R.id.catalog_toolbar).menu.findItem(R.id.menu_catalog_search)

    /** What the search field holds; null while it is closed. */
    private fun typed(): String? = search().takeIf { it.isActionViewExpanded }?.let { (it.actionView as SearchView).query.toString() }

    private fun type(text: String) {
        search().expandActionView()
        (search().actionView as SearchView).setQuery(text, false)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun whatIsTypedInTheSearchFieldOutlivesARotation() {
        server.feed("", "Books", server.place("Series", "/series"))
        server.feed("/series", "Series", comic(1), comic(2))
        server.feed("/find", "Found", comic(2))
        server.search()
        add()
        launch()
        type("harb")
        controller!!.recreate()
        settle()
        assertEquals("harb", typed())
        // Sent, or left with its list, it is gone.
        (search().actionView as SearchView).setQuery("2", true)
        settle()
        assertEquals(listOf("Book 2") to null, titles() to typed())
        screen.onBackPressedDispatcher.onBackPressed()
        settle()
        assertNull(typed())
        type("harb")
        tap("Series")
        assertNull(typed())
        // A folder's filter stays with it.
        type("2")
        assertEquals(listOf("Book 2"), titles())
        controller!!.recreate()
        settle()
        assertEquals(listOf("Book 2") to "2", titles() to typed())
        screen.onBackPressedDispatcher.onBackPressed()
        settle()
        assertEquals(listOf("Book 1", "Book 2") to null, titles() to typed())
        screen.onBackPressedDispatcher.onBackPressed()
        settle()
        assertEquals(listOf("Series") to null, titles() to typed())
    }

    @Test
    fun aListComingInLeavesTheSearchFieldOpenAsTyped() {
        val facet = """<link rel="http://opds-spec.org/facet" href="?new" title="Newest"/>"""
        server.feed("", "Books", server.place("Series", "/series"), server.place("Shelf", "/shelf"))
        val answer = arrayOfNulls<CountDownLatch>(1)
        fun held(path: String, body: String) = web.on("books.example", "/opds$path") { answer[0]!!.await(30, TimeUnit.SECONDS); MockResponse().setBody(body) }
        held("/series", server.document("Series", comic(1) + comic(2)))
        held("/shelf", server.document("Shelf", comic(1) + comic(2), facet + """<link rel="next" href="/opds/shelf2"/>"""))
        server.feed("/shelf2", "Shelf", comic(3))
        add()
        launch()
        fun openTyping(title: String, text: String) {
            answer[0] = CountDownLatch(1)
            grid.findViewHolderForAdapterPosition(entries().indexOfFirst { it.title == title })!!.itemView.performClick()
            shadowOf(Looper.getMainLooper()).idle()
            type(text)
            assertTrue(screen.model.top.loading)
            answer[0]!!.countDown()
            settle()
            assertEquals(title, text, typed())
        }
        openTyping("Series", "book 2")
        assertTrue(screen.model.top.isFolder)
        assertEquals("it filters the folder", listOf("Book 2"), titles())
        repeat(2) { screen.onBackPressedDispatcher.onBackPressed() }
        settle()
        openTyping("Shelf", "2")
        assertFalse(screen.model.top.isFolder)
        assertTrue(screen.findViewById<Toolbar>(R.id.catalog_toolbar).menu.findItem(R.id.menu_catalog_facets).isVisible)
        assertTrue("nothing is filtered here", titles().size >= 2)
    }

    @Test
    fun bothVersionsShowTheSameLibraryAndItsGroupsOpen() {
        val json = { path: String, body: String -> web.text("books.example", path, body, "application/opds+json") }
        val books = listOf("One", "Two")
        server.feed("", "Books", server.place("All", "/all"))
        server.feed("/all", "All", *books.map { server.book("urn:$it", it, server.stream("/p/$it/{pageNumber}", 9)) }.toTypedArray())
        val listed = books.joinToString(",") { "{\"metadata\":{\"title\":\"$it\",\"identifier\":\"urn:$it\",\"numberOfPages\":9},\"links\":[{\"href\":\"/m/$it\",\"type\":\"application/divina+json\"}]}" }
        json("/v2", "{\"metadata\":{\"title\":\"Books\"},\"navigation\":[{\"title\":\"All\",\"href\":\"/v2/all\"}]}")
        json("/v2/all", "{\"metadata\":{\"title\":\"All\"},\"publications\":[$listed]}")
        val shown = listOf("/opds", "/v2").map { root ->
            add(address = (OpdsAddress.parse(web.https("books.example", root).toString()) as OpdsAddress.Parsed.Valid).address)
            launch()
            tap("All")
            val cells = titles() to (0..1).map { grid.findViewHolderForAdapterPosition(it)!!.itemView.findViewById<TextView>(R.id.catalog_detail).text.toString() }
            tap("Two")
            val opened = shadowOf(screen).nextStartedActivity.getStringExtra(ViewerActivity.EXTRA_PATH)!!.substringAfterLast('/')
            controller!!.pause().stop().destroy()
            cells to opened
        }
        assertEquals((books to listOf("9 pages", "9 pages")) to "Two.cbz", shown[0])
        assertEquals(shown[0], shown[1])
        // A group's heading leads to the whole of it.
        json("/v2", "{\"metadata\":{\"title\":\"Books\"},\"groups\":[{\"metadata\":{\"title\":\"Latest\"},\"links\":[{\"rel\":\"self\",\"href\":\"/v2/all\"}],\"publications\":[$listed]}]}")
        launch()
        assertEquals(listOf("Latest", "One", "Two"), titles())
        tap("Latest")
        assertEquals("Latest" to books, screen.supportActionBar!!.title to titles())
    }

    @Test
    fun aHeadingTakesARow() {
        val adapter = CatalogAdapter(MainScope(), CatalogThumbs(tmp.root, "s1"), {}, {}, {})
        adapter.show(listOf(CatalogEntry.Heading("New"), CatalogEntry.Place("x", "X")), CatalogAdapter.Foot.CUT)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(true, false, true), (0..2).map(adapter::isWide))
        assertEquals(listOf(false, false, true), (0..2).map(adapter::isFoot))
    }

    @Test
    fun theFormSaysWhetherThereWasNoRoomOrThePasswordCannotBeSealed() {
        server.feed("", "Books", server.place("All", "/all"))
        add("ann", "secret")
        launch()
        fun failure(): String {
            CatalogDialog.show(screen, "s1")
            shadowOf(Looper.getMainLooper()).idle()
            val dialog = form()!!
            dialog.type(R.id.catalog_name, "Comics")
            dialog.save()
            idleUntil("the failure said") { dialog.layout(R.id.catalog_password_layout).error != null }
            assertTrue(dialog.isShowing)
            return dialog.layout(R.id.catalog_password_layout).error.toString().also {
                dialog.dismiss()
                idleUntil("the form closed") { form() == null }
            }
        }
        assertEquals(context.getString(R.string.share_not_stored), whileNotStored(context, "shares", ::failure))
        val box = ShareStore.defaultBox
        ShareStore.defaultBox = object : SecretBox by box {
            override fun seal(plain: ByteArray): ByteArray = throw java.security.GeneralSecurityException("keystore")
        }
        assertEquals(context.getString(R.string.share_save_failed), failure())
        assertEquals("Books", store.get("s1")!!.name)
    }

    @Test
    fun theFormNeverShowsTheAddressItKeeps() {
        val key = "0f1e2d3c-4b5a"
        val address = (OpdsAddress.parse(web.https("books.example", "/api/opds/$key").toString()) as OpdsAddress.Parsed.Valid).address
        web.text("books.example", "/api/opds/$key", server.document("Books", ""))
        add("ann", "secret", address)
        launch()
        CatalogDialog.show(screen, "s1")
        shadowOf(Looper.getMainLooper()).idle()
        val dialog = form()!!
        assertEquals("", dialog.findViewById<EditText>(R.id.catalog_address)!!.text.toString())
        assertFalse(key in dialog.layout(R.id.catalog_address_layout).helperText!!)
        dialog.type(R.id.catalog_name, "Comics")
        dialog.save()
        idleUntil("the edit stored") { store.get("s1")!!.name == "Comics" }
        assertEquals(Triple(address, "ann", "secret"), store.get("s1")!!.let { Triple(it.path, it.user, it.password) })
        // On another server the password is asked for again.
        idleUntil("the form closed") { form() == null }
        settle()
        CatalogDialog.show(screen, "s1")
        shadowOf(Looper.getMainLooper()).idle()
        form()!!.apply {
            type(R.id.catalog_address, "https://other.example/opds")
            save()
            assertEquals("Enter the password again for the new server", layout(R.id.catalog_password_layout).error)
            type(R.id.catalog_address, "http://books.example/opds")
            save()
            assertEquals("Use https://; plain http:// reaches only your own network", layout(R.id.catalog_address_layout).error)
            type(R.id.catalog_address, "http://nas.lan/opds")
            // A password is saved for the catalog.
            assertEquals(context.getString(R.string.share_http_password_warning), layout(R.id.catalog_address_layout).helperText)
            findViewById<View>(R.id.catalog_password_clear)!!.performClick()
            assertEquals(context.getString(R.string.share_http_warning), layout(R.id.catalog_address_layout).helperText)
            // What may be a key in the address is as good as a password.
            type(R.id.catalog_address, "http://nas.lan/api/opds/$key")
            assertEquals(context.getString(R.string.opds_http_address_warning), layout(R.id.catalog_address_layout).helperText)
            type(R.id.catalog_password, "other")
            assertEquals(context.getString(R.string.share_http_password_warning), layout(R.id.catalog_address_layout).helperText)
            type(R.id.catalog_address, "https://ann@books.example/opds")
            save()
            assertEquals("Not a web address. The user and password have fields of their own.", layout(R.id.catalog_address_layout).error)
            dismiss()
        }
        assertEquals(address, store.get("s1")!!.path)
        // The one kept is warned of too, never shown.
        val plain = (OpdsAddress.parse("http://nas.lan/api/opds/$key") as OpdsAddress.Parsed.Valid).address
        add(address = plain)
        settle()
        CatalogDialog.show(screen, "s1")
        shadowOf(Looper.getMainLooper()).idle()
        form()!!.apply {
            val hint = context.getString(R.string.opds_address_keep, plain.toString()) + "\n" + context.getString(R.string.opds_http_address_warning)
            assertEquals(hint, layout(R.id.catalog_address_layout).helperText)
            assertFalse(key in hint)
            dismiss()
        }
    }

    @Test
    fun afterTheProcessEndedAListInsideIsListedAgain() {
        server.feed("", "Books", server.place("All", "/all"))
        server.feed("/all", "All", server.book("urn:1", "One", server.stream("/p/{pageNumber}")))
        add()
        launch()
        tap("All")
        val saved = Bundle()
        val intent = screen.intent
        controller!!.pause().stop().saveInstanceState(saved).destroy()
        controller = Robolectric.buildActivity(CatalogActivity::class.java, intent).setup(saved)
        settle()
        assertEquals("All" to listOf("One"), screen.supportActionBar!!.title to titles())
        assertTrue((grid.layoutManager as GridLayoutManager).spanCount >= 2)
        screen.onBackPressedDispatcher.onBackPressed()
        settle()
        assertEquals(listOf("All"), titles())
    }
}
