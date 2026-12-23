package minty.emanata.ui

import android.app.Application
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Looper
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import minty.emanata.catalog.CatalogBook
import minty.emanata.catalog.CatalogFolder
import minty.emanata.catalog.CatalogShare
import minty.emanata.catalog.Closed
import minty.emanata.catalog.FakeArchive
import minty.emanata.catalog.Follows
import minty.emanata.data.BookIds
import minty.emanata.data.Library
import minty.emanata.data.Prefs
import minty.emanata.data.ResumeMode
import minty.emanata.net.FakeWeb
import minty.emanata.net.Remotes
import minty.emanata.reader.Fixtures
import minty.emanata.testing.idleUntil
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowToast
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.random.Random

/** Books of an online catalog in the reader: what opening one asks the server for, and what follows it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ViewerActivityCatalogTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var context: Application
    private val web = FakeWeb()
    private val archive = FakeArchive(web)
    private lateinit var share: CatalogShare
    private val pdf = "%PDF-1.4 made up".toByteArray() + Random(5).nextBytes(300_000)

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit().clear().commit()
        Prefs(context).resumeMode = ResumeMode.YES
        CatalogShare.metered(false)
        share = CatalogShare(archive.catalog, tmp.newFolder("store"))
        Remotes.onMainThread = { Looper.getMainLooper().thread === Thread.currentThread() }
    }

    @After
    fun tearDown() {
        share.close()
        web.close()
    }

    private fun noise(seed: Int): ByteArray {
        val random = Random(seed)
        val bitmap = Bitmap.createBitmap(IntArray(200 * 300) { (0xFF shl 24) or random.nextInt(0x1000000) }, 200, 300, Bitmap.Config.ARGB_8888)
        return ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
    }

    private fun book(name: String, pages: Int) =
        FakeArchive.Book(name, pdf, Fixtures.zipBytes(*Array(pages) { "p_%04d.png".format(it) to noise(it) }), pages)

    private fun launch(path: String, page: Int = -1) =
        Robolectric.buildActivity(ViewerActivity::class.java, Intent(context, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_PATH, path).putExtra(ViewerActivity.EXTRA_PAGE, page)).setup()

    private fun ViewerActivity.chapterNames(): List<String> =
        (ViewerActivity::class.java.getDeclaredField("chapters").apply { isAccessible = true }.get(this) as List<*>).map { (it as File).name }

    private fun history() = Library(context).history().firstOrNull()

    @Test
    fun openingABookReadsThePagesShownAndAFewAhead() {
        archive.item("item-a", "Item A", book("One.pdf", 60))
        val screen = launch(CatalogShare.path("item-a", "One.pdf"), page = 3)
        idleUntil("the book open") { history() != null }
        assertEquals(60 to 3, history()!!.let { it.total to it.page })
        idleUntil("the reads settled") {
            val before = web.asked.size
            Thread.sleep(300)
            web.asked.size == before
        }
        // One page is about 180 KB of the ZIP; its headers are never asked for one after another.
        val zip = web.asked.filter { it.path.endsWith("One_jp2.zip") }
        assertTrue("${zip.size}: $zip", zip.size <= 16)
        // Of the PDF only its ends, for its Book ID; its metadata once.
        val whole = web.asked.filter { it.path.endsWith("One.pdf") && it.host != "archive.org" }
        assertTrue("$whole", whole.size <= 2 && whole.all { it.range != null })
        assertEquals(1, web.paths("archive.org").count { it.startsWith("/metadata/") })
        // Read as a downloaded copy would be.
        val copy = File(tmp.root, "One.pdf").apply { writeBytes(pdf) }
        assertEquals(BookIds.of(copy), history()!!.id)
        screen.pause().stop().destroy()
    }

    @Test
    fun whatFollowsABookIsWhatItsListSays() {
        archive.item("item-a", "Item A", book("B.pdf", 2), book("A.pdf", 2), book("C.pdf", 2))
        val kept = archive.catalog.folder("item-a")!!
        fun chaptersOf(order: Follows): List<String> {
            // As a feed lists them, not by name; one of them closed.
            val books = listOf("B.pdf", "A.pdf", "C.pdf").map { n -> kept.books.single { it.name == n } }
            share.store.put(CatalogFolder("item-a", "Item A", books + CatalogBook("D.pdf", "D", "d", closed = Closed.PRIVATE), order))
            Library(context).clearHistory()
            val screen = launch(CatalogShare.path("item-a", "A.pdf"))
            idleUntil("the book open") { history() != null }
            return screen.get().chapterNames().also { screen.pause().stop().destroy() }
        }
        assertEquals(listOf("B.pdf", "A.pdf", "C.pdf"), chaptersOf(Follows.AS_LISTED))
        assertEquals(listOf("A.pdf"), chaptersOf(Follows.NOTHING))
    }

    @Test
    fun aBookThatCannotBeReadSaysWhy() {
        share.store.put(CatalogFolder("item-a", "Item A", listOf(CatalogBook("A.pdf", "A", "a", closed = Closed.LENDING)), Follows.BY_NAME))
        val screen = launch(CatalogShare.path("item-a", "A.pdf"))
        idleUntil("the reader closed") { screen.get().isFinishing }
        assertEquals("Catalog does not let this book be read here: it is lent to members or private", ShadowToast.getTextOfLatestToast())
    }
}
