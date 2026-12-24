package minty.emanata.catalog

import android.app.Application
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import minty.emanata.net.FakeWeb
import minty.emanata.net.NetPolicy
import minty.emanata.net.Remotes
import minty.emanata.testing.awaitUntil
import minty.emanata.util.AppDispatchers
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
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
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import javax.imageio.ImageIO
import kotlin.concurrent.thread

/** Covers of an online catalog's lists: how many are asked for, when none is, and what is kept. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CatalogThumbsTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val web = FakeWeb()
    private val archive = FakeArchive(web)
    private lateinit var share: CatalogShare
    private lateinit var cacheDir: File
    private lateinit var thumbs: CatalogThumbs

    @Before
    fun setUp() {
        cacheDir = tmp.newFolder("cache")
        share = CatalogShare(archive.catalog, tmp.newFolder("store"))
        thumbs = CatalogThumbs(cacheDir, CatalogShare.ID)
    }

    @After
    fun tearDown() {
        share.close()
        web.close()
    }

    private fun cover(id: String) = web.https("archive.org", "/services/img/$id").toString()

    private fun serve(id: String, bytes: ByteArray = png()) = web.on("archive.org", "/services/img/$id") { MockResponse().setBody(Buffer().write(bytes)) }

    private fun load(id: String, from: CatalogThumbs = thumbs) = runBlocking { from.load(cover(id), 100, 150) }

    @Test
    fun aCoverIsAskedForOnceAndKeptOnDisk() {
        serve("a")
        assertNotNull(load("a"))
        assertNotNull(thumbs.shown(cover("a"), 100, 150))
        assertNotNull(load("a"))
        assertNotNull("another screen", load("a", CatalogThumbs(cacheDir, CatalogShare.ID)))
        assertEquals(1, web.asked.size)
        // The address is in no file name.
        assertTrue(CatalogThumbs.dirIn(cacheDir).list()!!.none { "img" in it })
    }

    @Test
    fun threeAreAskedForAtOnce() {
        val gate = CountDownLatch(1)
        val running = AtomicInteger()
        for (i in 0 until 8) web.on("archive.org", "/services/img/$i") {
            running.incrementAndGet()
            gate.await()
            MockResponse().setBody(Buffer().write(png()))
        }
        val all = thread { runBlocking { (0 until 8).map { async(AppDispatchers.io) { load("$it") } }.awaitAll() } }
        awaitUntil("covers asked for") { running.get() == CatalogThumbs.AT_ONCE }
        // A list still gets its turn meanwhile.
        archive.listed("item-1", "Item 1")
        assertEquals(1, Remotes.catalog(CatalogShare.ID) { it.page("texts") }.entries.size)
        assertEquals(CatalogThumbs.AT_ONCE, running.get())
        gate.countDown()
        all.join()
        assertEquals(8, running.get())
    }

    @Test
    fun whatIsNoCoverIsNotAskedForAgain() {
        serve("page", "<html>".toByteArray())
        web.status("archive.org", "/services/img/lent", 403)
        web.moved("archive.org", "/services/img/none", web.https("archive.org", "/images/notfound.png"))
        web.on("archive.org", "/images/notfound.png") { MockResponse().setBody(Buffer().write(png())) }
        for (id in listOf("page", "gone", "lent", "none")) {
            assertNull(id, load(id))
            val asked = web.asked.size
            assertNull(id, load(id))
            assertEquals(id, asked, web.asked.size)
        }
        assertEquals(0, CatalogThumbs.dirIn(cacheDir).list().orEmpty().size)
    }

    @Test
    fun aFailingCoverLeavesTheCatalogReachableAndIsAskedForAgain() {
        web.status("archive.org", "/services/img/a", 503)
        assertNull(load("a"))
        assertFalse(Remotes.unreachable(CatalogShare.ID))
        serve("a")
        assertNotNull(load("a"))
    }

    @Test
    fun aSignInTurnedDownIsNotTriedForEachCover() {
        share.close()
        val server = FakeOpds(web)
        share = CatalogShare(server.catalog("ann", "changed since"), tmp.newFolder("own"))
        fun load(i: Int) = runBlocking { thumbs.load(web.https("books.example", "/c/$i.jpg").toString(), 100, 150) }
        for (i in 0 until 6) web.status("books.example", "/c/$i.jpg", 401)
        for (i in 0 until 6) assertNull(load(i))
        assertEquals(1, web.asked.size)
        // Told right again, the covers come.
        for (i in 0 until 2) web.on("books.example", "/c/$i.jpg") { MockResponse().setBody(Buffer().write(png())) }
        Remotes.retry(CatalogShare.ID)
        for (i in 0 until 2) assertNotNull(load(i))
    }

    @Test
    fun aCoverPastItsBoundIsRefusedOnce() {
        val large = png() + ByteArray(CatalogThumbs.MAX_BYTES.toInt())
        serve("a", large)
        // Without a word of its length it is read up to the bound.
        web.on("archive.org", "/services/img/b") { MockResponse().setChunkedBody(Buffer().write(large), 64 * 1024) }
        web.moved("archive.org", "/services/img/c", web.https("elsewhere.example", "/c.png"))
        for (id in listOf("a", "b", "c", "a", "b", "c")) assertNull(id, load(id))
        assertEquals(3, web.asked.size)
        assertEquals(0, CatalogThumbs.dirIn(cacheDir).list().orEmpty().size)
    }

    @Test
    fun noneIsAskedForWhereCoversAreSkipped() {
        serve("a")
        serve("b")
        assertNotNull(load("a"))
        web.asked.clear()
        CatalogShare.metered(true)
        assertNull(load("b"))
        assertNotNull("one kept is shown", load("a", CatalogThumbs(cacheDir, CatalogShare.ID)))
        assertEquals(emptyList<Any>(), web.asked)
        NetPolicy.rules = NetPolicy.rules.copy(metered = emptySet())
        assertNotNull(load("b"))
    }

    @Test
    fun theCoversUsedLongestAgoGo() {
        for (i in 1..3) serve("$i")
        for (i in 1..3) load("$i")
        val files = CatalogThumbs.dirIn(cacheDir).listFiles()!!
        assertEquals(3, files.size)
        CatalogThumbs.trim(cacheDir, maxBytes = 2 * 4096)
        assertEquals(2, CatalogThumbs.dirIn(cacheDir).listFiles()!!.size)
    }

    companion object {
        fun png(): ByteArray = ByteArrayOutputStream().also { ImageIO.write(BufferedImage(20, 30, BufferedImage.TYPE_INT_RGB), "png", it) }.toByteArray()
    }
}
