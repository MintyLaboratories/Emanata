package minty.emanata.ui

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.os.Looper
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import minty.emanata.R
import minty.emanata.catalog.CatalogShare
import minty.emanata.catalog.FakeArchive
import minty.emanata.data.BookIds
import minty.emanata.data.BookRef
import minty.emanata.data.Library
import minty.emanata.data.Prefs
import minty.emanata.net.ArchiveAddress
import minty.emanata.net.FakeWeb
import minty.emanata.net.MeteredStart
import minty.emanata.net.MeteredUse
import minty.emanata.net.RemoteFile
import minty.emanata.net.Remotes
import minty.emanata.net.ShareStore
import minty.emanata.testing.idleUntil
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
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

/** An archive.org link shared to the app: what it asks before it goes anywhere, and the book and page it opens. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w900dp-h700dp")
class ArchiveLinkActivityTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var context: Application
    private lateinit var prefs: Prefs
    private val web = FakeWeb()
    private val archive = FakeArchive(web)
    private lateinit var share: CatalogShare
    private var catalog: ActivityController<CatalogActivity>? = null

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        context.getSharedPreferences("library", 0).edit().clear().commit()
        prefs = Prefs(context)
        CatalogShare.metered(false)
        ShadowToast.reset()
        ShadowDialog.reset()
        share = CatalogShare(archive.catalog, tmp.newFolder("store"))
        Remotes.onMainThread = { Looper.getMainLooper().thread === Thread.currentThread() }
    }

    @After
    fun tearDown() {
        catalog?.let { c -> idleUntil("the screen's leftover work") { c.get().model.top.job?.isActive != true } }
        catalog?.pause()?.stop()?.destroy()
        share.close()
        web.close()
    }

    private fun sent(text: CharSequence?, type: String = "text/plain", action: String = Intent.ACTION_SEND) =
        Intent(action).setComponent(ComponentName(context, ArchiveLinkActivity::class.java)).setType(type).putExtra(Intent.EXTRA_TEXT, text)

    private fun shareLink(intent: Intent) = Robolectric.buildActivity(ArchiveLinkActivity::class.java, intent).create().start().resume()

    /** Shares [text] and follows it on the catalog's screen, up to the book opened or the list shown. */
    private fun follow(text: String): Intent? {
        val taker = shareLink(sent(text)).get()
        assertTrue(taker.isFinishing)
        catalog = Robolectric.buildActivity(CatalogActivity::class.java, shadowOf(taker).nextStartedActivity).setup()
        return followed()
    }

    private fun followed(): Intent? {
        idleUntil("the link followed") { screen.model.let { !it.top.loading && !it.following } && grid.settled }
        shadowOf(Looper.getMainLooper()).idle()
        return shadowOf(screen).nextStartedActivity
    }

    private val screen: CatalogActivity get() = catalog!!.get()

    private val grid get() = screen.findViewById<RecyclerView>(R.id.catalog_grid).adapter as CatalogAdapter

    private fun titles() = grid.currentList.mapNotNull { it.entry?.title }

    private fun Intent.book() = getStringExtra(ViewerActivity.EXTRA_PATH) to getIntExtra(ViewerActivity.EXTRA_PAGE, -9)

    @Test
    fun aLinkOpensItsBookAtItsPage() {
        archive.item("item-a", "Item A", archive.pdf("One.pdf"), archive.pdf("Two.pdf"))
        val reader = follow("Two, by Ann\nhttps://archive.org/details/item-a/Two/page/n3/mode/2up")!!
        assertEquals(ViewerActivity::class.java.name, reader.component!!.className)
        assertEquals(CatalogShare.path("item-a", "Two.pdf") to 3, reader.book())
        // Its item stays behind it, and Back from there leaves.
        assertEquals(listOf("One", "Two"), titles())
        screen.onBackPressedDispatcher.onBackPressed()
        assertTrue(screen.isFinishing)
    }

    @Test
    fun withoutAPageItOpensWhereItWasLeft() {
        archive.item("item-a", "Item A", archive.pdf("One.pdf"))
        assertEquals(CatalogShare.path("item-a", "One.pdf") to -1, follow("https://archive.org/details/item-a")!!.book())
    }

    @Test
    fun aPageIsCountedWithoutTheHiddenOnesBeforeIt() {
        archive.item("item-a", "Item A", archive.pdf("One.pdf"))
        val library = Library(context)
        val file = Remotes.file(CatalogShare.path("item-a", "One.pdf")) as RemoteFile
        thread { library.setHiddenPages(BookRef(BookIds.of(file), file.path), setOf(0, 1, 4), 5) }.join()
        assertEquals(1, follow("https://archive.org/details/item-a/One/page/n3")!!.book().second)
    }

    @Test
    fun severalBooksOrACollectionAreListed() {
        archive.item("item-a", "Item A", archive.pdf("One.pdf"), archive.pdf("Two.pdf"))
        assertNull(follow("https://archive.org/details/item-a"))
        assertEquals(listOf("One", "Two"), titles())
        assertFalse(screen.findViewById<View>(R.id.catalog_pending).isShown)
        archive.collection("shelf-a", "Shelf A")
        archive.listed("item-1", "Item 1", inside = listOf("shelf-a"))
        assertNull(follow("https://archive.org/details/shelf-a"))
        assertEquals(listOf("Item 1"), titles())
    }

    @Test
    fun anItemThatIsGoneOrOnlyLentSaysSo() {
        web.text("archive.org", "/metadata/gone", "{}")
        assertNull(follow("https://archive.org/details/gone"))
        assertEquals("This item is no longer there", screen.findViewById<TextView>(R.id.catalog_empty_text).text)
        archive.item("item-b", "Item B", archive.pdf("One.pdf"), meta = JSONObject().put("access-restricted-item", "true"))
        assertNull(follow("https://archive.org/details/item-b/One/page/n2"))
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        assertEquals(context.getString(R.string.catalog_lent_msg), dialog.findViewById<TextView>(android.R.id.message)!!.text)
    }

    @Test
    fun aFailureIsTriedAgainAndStillLeadsToTheBook() {
        web.status("archive.org", "/metadata/item-a", 503)
        assertNull(follow("https://archive.org/details/item-a/One/page/n2"))
        assertFalse(screen.findViewById<View>(R.id.catalog_pending).isShown)
        archive.item("item-a", "Item A", archive.pdf("One.pdf"))
        screen.findViewById<View>(R.id.catalog_retry).performClick()
        assertEquals(CatalogShare.path("item-a", "One.pdf") to 2, followed()!!.book())
    }

    @Test
    fun aSecondLinkReplacesOneStillFollowed() {
        archive.item("item-b", "Item B", archive.pdf("Two.pdf"))
        val gate = CountDownLatch(1)
        archive.item("item-a", "Item A", archive.pdf("One.pdf"))
        val metadata = web.answerOf("archive.org", "/metadata/item-a")
        web.on("archive.org", "/metadata/item-a") { gate.await(); metadata(it) }
        val taker = shareLink(sent("https://archive.org/details/item-a")).get()
        val first = shadowOf(taker).nextStartedActivity
        assertEquals(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP, first.flags)
        catalog = Robolectric.buildActivity(CatalogActivity::class.java, first).setup()
        assertTrue(screen.findViewById<View>(R.id.catalog_pending).isShown)
        catalog!!.newIntent(shadowOf(shareLink(sent("https://archive.org/details/item-b/Two/page/n1")).get()).nextStartedActivity)
        assertEquals(CatalogShare.path("item-b", "Two.pdf") to 1, followed()!!.book())
        gate.countDown()
        idleUntil("the first link answered") { web.paths("archive.org").size >= 2 }
        shadowOf(Looper.getMainLooper()).idle()
        assertNull("the first one opens nothing", shadowOf(screen).nextStartedActivity)
    }

    @Test
    fun cancelLeavesTheItemListed() {
        val gate = CountDownLatch(1)
        archive.item("item-a", "Item A", archive.pdf("One.pdf"))
        val metadata = web.answerOf("archive.org", "/metadata/item-a")
        web.on("archive.org", "/metadata/item-a") { gate.await(); metadata(it) }
        catalog = Robolectric.buildActivity(CatalogActivity::class.java, shadowOf(shareLink(sent("https://archive.org/details/item-a")).get()).nextStartedActivity).setup()
        screen.findViewById<View>(R.id.catalog_pending_cancel).performClick()
        assertFalse(screen.findViewById<View>(R.id.catalog_pending).isShown)
        gate.countDown()
        assertNull(followed())
        assertEquals(listOf("One"), titles())
    }

    @Test
    fun afterTheProcessEndedTheLinkIsStillFollowed() {
        web.status("archive.org", "/metadata/item-a", 503)
        assertNull(follow("https://archive.org/details/item-a/One/page/n2"))
        archive.item("item-a", "Item A", archive.pdf("One.pdf"))
        val saved = android.os.Bundle()
        val intent = screen.intent
        catalog!!.pause().stop().saveInstanceState(saved).destroy()
        // As if later: a failure keeps the server quiet for a while.
        Remotes.retry(CatalogShare.ID)
        catalog = Robolectric.buildActivity(CatalogActivity::class.java, intent).setup(saved)
        assertEquals(CatalogShare.path("item-a", "One.pdf") to 2, followed()!!.book())
    }

    @Test
    fun notAddedYetItAsksBeforeAnyRequest() {
        Remotes.serve({ ShareStore(context).all() }) { throw AssertionError("not asked") }
        val taker = shareLink(sent("https://archive.org/details/item-a")).get()
        assertNull(shadowOf(taker).nextStartedActivity)
        assertFalse(taker.isFinishing)
        (ShadowDialog.getLatestDialog() as AlertDialog).getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(taker.isFinishing)
        assertEquals(emptyList<Any>(), ShareStore(context).all())

        val again = shareLink(sent("https://archive.org/details/item-a")).get()
        (ShadowDialog.getLatestDialog() as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idleUntil("the library added") { again.isFinishing }
        assertEquals(listOf(ArchiveAddress.ID), ShareStore(context).all().map { it.id })
        val next = shadowOf(again).nextStartedActivity
        assertEquals(CatalogActivity::class.java.name, next.component!!.className)
        assertEquals(emptyList<Any>(), web.asked)
        ShareStore(context).remove(ArchiveAddress.ID)
    }

    @Test
    fun blockAndNoneStopItBeforeAnyRequest() {
        archive.item("item-a", "Item A", archive.pdf("One.pdf"))
        CatalogShare.metered(true)
        for (set in listOf<() -> Unit>({ prefs.meteredStart = MeteredStart.BLOCK }, { prefs.meteredStart = MeteredStart.ALLOW; prefs.meteredUse = MeteredUse.NONE })) {
            set()
            ShadowToast.reset()
            val taker = shareLink(sent("https://archive.org/details/item-a")).get()
            assertTrue(taker.isFinishing)
            assertNull(shadowOf(taker).nextStartedActivity)
            assertEquals(context.getString(R.string.archive_link_blocked), ShadowToast.getTextOfLatestToast())
        }
        assertEquals(emptyList<Any>(), web.asked)
        prefs.meteredUse = MeteredUse.FULL
    }

    @Test
    fun aLargeBookAsksFirstOnAMeteredConnection() {
        archive.item("item-a", "Item A", FakeArchive.Book("One.pdf", ByteArray(2_000_000)))
        CatalogShare.metered(true)
        prefs.meteredWarnMb = 1
        assertNull(follow("https://archive.org/details/item-a/One/page/n2"))
        idleUntil("the question") { screen.supportFragmentManager.fragments.any { it is LargeBookWarning.Ask } }
    }

    @Test
    fun anythingElseStartsNothing() {
        val good = "https://archive.org/details/item-a"
        for (intent in listOf(
            sent("no link"), sent("https://archive.org.example/details/item-a"), sent(null), sent(good, action = Intent.ACTION_VIEW),
            sent(good, type = "text/html"), sent(good + " ".repeat(ArchiveLinkActivity.MAX_TEXT)), Intent(context, ArchiveLinkActivity::class.java)
        )) {
            ShadowToast.reset()
            val taker = shareLink(intent).get()
            assertTrue("$intent", taker.isFinishing)
            assertNull("$intent", shadowOf(taker).nextStartedActivity)
            assertEquals("Not an Internet Archive link", ShadowToast.getTextOfLatestToast())
        }
        assertEquals(emptyList<Any>(), web.asked)
        assertNotNull(ArchiveLinkActivity.linkIn(sent(good, type = "text/plain; charset=utf-8")))
    }

    @Test
    fun onlySharedPlainTextReachesIt() {
        val packages = context.packageManager
        val takers = { intent: Intent -> packages.queryIntentActivities(intent.setPackage(context.packageName), 0).map { it.activityInfo.name } }
        assertEquals(listOf(ArchiveLinkActivity::class.java.name), takers(Intent(Intent.ACTION_SEND).setType("text/plain")))
        assertEquals(emptyList<String>(), takers(Intent(Intent.ACTION_SEND).setType("image/png")))
        assertFalse(packages.getActivityInfo(ComponentName(context, CatalogActivity::class.java), 0).exported)
    }
}
