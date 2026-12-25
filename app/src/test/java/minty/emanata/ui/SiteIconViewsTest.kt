package minty.emanata.ui

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import minty.emanata.data.BookCaches
import minty.emanata.data.SearchSite
import minty.emanata.net.Metered
import minty.emanata.net.SiteIcons
import minty.emanata.reader.TestImages
import minty.emanata.testing.idleUntil
import minty.emanata.util.AppDispatchers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Search site icons: decoded with their size read first, and loaded once for every list waiting for them. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SiteIconViewsTest {

    private val site = SearchSite("Alpha", "https://a.example/?q={q}")
    private val client = SiteIcons.client
    private val probe = Metered.probe

    /** Paths asked for, in order; each answer waits for [answer] to open. */
    private val asked = ArrayList<String>()
    private val answer = CountDownLatch(1)
    private val icon = TestImages.png(16, 16)

    /** Whether the site has a favicon; without one, its home page is asked next. */
    @Volatile
    private var favicon = true

    @Before
    fun setUp() {
        SiteIconViews.forget()
        SiteIconViews.dir(ApplicationProvider.getApplicationContext()).deleteRecursively()
        Metered.probe = { Metered.Link(connected = true, notMetered = true, activeMetered = false) }
        Metered.forget()
        SiteIcons.client = {
            OkHttpClient.Builder().addInterceptor { chain ->
                val path = chain.request().url.encodedPath
                synchronized(asked) { asked += path }
                answer.await(10, TimeUnit.SECONDS)
                val found = favicon && path == "/favicon.ico"
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(if (found) 200 else 404).message("")
                    .body(if (found) icon.toResponseBody("image/png".toMediaType()) else "".toResponseBody(null)).build()
            }.build()
        }
    }

    @After
    fun tearDown() {
        answer.countDown()
        idleUntil("icon loads ended") { !SiteIconViews.busy }
        SiteIcons.client = client
        Metered.probe = probe
        Metered.forget()
        SiteIconViews.forget()
    }

    @Test
    fun samplesBringAnIconTo256PixelsAndHugeOnesAreRefused() {
        assertEquals(1, SiteIconViews.sampleFor(16, 16))
        assertEquals(1, SiteIconViews.sampleFor(256, 100))
        assertEquals(2, SiteIconViews.sampleFor(257, 1))
        assertEquals(2, SiteIconViews.sampleFor(1, 512))
        assertEquals(16, SiteIconViews.sampleFor(4096, 4096))
        assertNull(SiteIconViews.sampleFor(4097, 1))
        assertNull(SiteIconViews.sampleFor(1, 4097))
        assertNull(SiteIconViews.sampleFor(0, 16))
        assertNull(SiteIconViews.sampleFor(-1, -1))
    }

    @Test
    fun decodingReadsTheSizeFirst() {
        val small = SiteIconViews.decode(TestImages.png(16, 12))!!
        assertEquals(16 to 12, small.width to small.height)
        val large = SiteIconViews.decode(TestImages.png(1024, 512))!!
        assertEquals(256 to 128, large.width to large.height)
        // Wider than any icon: not decoded.
        assertNull(SiteIconViews.decode(TestImages.png(30_000, 1)))
        assertNull(SiteIconViews.decode("<html>no icon</html>".toByteArray()))
    }

    @Test
    fun everyListWaitingForAnIconHearsOfIt() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val scope = CoroutineScope(AppDispatchers.main + Job())
        var first = 0
        var second = 0
        SiteIconViews.load(context, scope, listOf(site), ddg = false) { first++ }
        // A second list opens while the first still waits for the icon.
        SiteIconViews.load(context, scope, listOf(site), ddg = false) { second++ }
        answer.countDown()
        idleUntil("the icon fetched") { !SiteIconViews.busy }
        assertEquals(1 to 1, first to second)
        assertEquals(listOf("/favicon.ico"), synchronized(asked) { asked.toList() })
        assertTrue(SiteIconViews.hasIcon(site))
        scope.cancel()
    }

    @Test
    fun aListStillOpenHearsOfTheIconWhenTheScreenThatAskedFirstCloses() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val closing = CoroutineScope(AppDispatchers.main + Job())
        val open = CoroutineScope(AppDispatchers.main + Job())
        var gone = 0
        var told = 0
        SiteIconViews.load(context, closing, listOf(site), ddg = false) { gone++ }
        idleUntil("the favicon asked for") { synchronized(asked) { asked.isNotEmpty() } }
        // The screen turns: the new one asks while the old one's fetch still runs.
        SiteIconViews.load(context, open, listOf(site), ddg = false) { told++ }
        closing.cancel()
        answer.countDown()
        idleUntil("the icon loaded") { !SiteIconViews.busy }
        assertEquals(0 to 1, gone to told)
        assertTrue(SiteIconViews.hasIcon(site))
        // The favicon came before the stop was seen: kept, and read from there.
        assertEquals(listOf("/favicon.ico"), synchronized(asked) { asked.toList() })
        open.cancel()
    }

    @Test
    fun aListClosedWhileAnotherOnesFetchRunsIsNotTold() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val open = CoroutineScope(AppDispatchers.main + Job())
        val closing = CoroutineScope(AppDispatchers.main + Job())
        var told = 0
        var gone = 0
        SiteIconViews.load(context, open, listOf(site), ddg = false) { told++ }
        idleUntil("the favicon asked for") { synchronized(asked) { asked.isNotEmpty() } }
        SiteIconViews.load(context, closing, listOf(site), ddg = false) { gone++ }
        closing.cancel()
        answer.countDown()
        idleUntil("the icon loaded") { !SiteIconViews.busy }
        assertEquals(1 to 0, told to gone)
        assertEquals(listOf("/favicon.ico"), synchronized(asked) { asked.toList() })
        open.cancel()
    }

    /** Keeps [bytes] as the site's icon, stored [ageMs] ago. */
    private fun keep(bytes: ByteArray, ageMs: Long): File {
        val dir = SiteIconViews.dir(ApplicationProvider.getApplicationContext()).apply { mkdirs() }
        return File(dir, SiteIcons.keyOf(site.origin!!) + ".icon").apply {
            writeBytes(bytes)
            setLastModified(System.currentTimeMillis() - ageMs)
        }
    }

    @Test
    fun aKeptIconShowsAtOnceAndAnOldOneIsFetchedAgain() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val scope = CoroutineScope(AppDispatchers.main + Job())
        val old = TestImages.png(8, 8)
        val file = keep(old, SiteIcons.REFRESH_MS / 2)
        var told = 0
        SiteIconViews.load(context, scope, listOf(site), ddg = false) { told++ }
        idleUntil("the kept icon read") { !SiteIconViews.busy }
        assertEquals(1, told)
        assertTrue(synchronized(asked) { asked.isEmpty() })

        SiteIconViews.forget()
        keep(old, SiteIcons.REFRESH_MS + 60_000)
        SiteIconViews.load(context, scope, listOf(site), ddg = false) { told++ }
        // Shown while the site has not answered yet.
        idleUntil("the favicon asked for") { synchronized(asked) { asked.isNotEmpty() } }
        assertEquals(2, told)
        assertTrue(SiteIconViews.hasIcon(site))
        assertArrayEquals(old, file.readBytes())
        answer.countDown()
        idleUntil("the icon fetched") { !SiteIconViews.busy }
        assertArrayEquals(icon, file.readBytes())
        assertEquals("a list already open keeps the one it shows", 2, told)
        assertEquals(16, SiteIconViews.drawable(context, site).intrinsicWidth)
        scope.cancel()
    }

    @Test
    fun anIconDeletedByClearCacheIsFetchedAgain() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val scope = CoroutineScope(AppDispatchers.main + Job())
        BookCaches.clear(context)
        val before = BookCaches.bytes(context)
        val file = keep(TestImages.png(8, 8), 0)
        val note = File(file.parentFile, SiteIcons.keyOf("https://b.example") + ".none").apply { writeText("") }
        assertTrue("counted with the cache", BookCaches.bytes(context) > before)
        BookCaches.clear(context)
        assertFalse(file.exists() || note.exists())
        answer.countDown()
        SiteIconViews.load(context, scope, listOf(site), ddg = false) {}
        idleUntil("the icon fetched") { !SiteIconViews.busy }
        assertArrayEquals(icon, file.readBytes())
        scope.cancel()
    }

    @Test
    fun aLoadStartedAgainForAnOpenListEndsWithoutAnIcon() {
        favicon = false
        val context = ApplicationProvider.getApplicationContext<Application>()
        val closing = CoroutineScope(AppDispatchers.main + Job())
        val open = CoroutineScope(AppDispatchers.main + Job())
        var told = 0
        SiteIconViews.load(context, closing, listOf(site), ddg = false) {}
        idleUntil("the favicon asked for") { synchronized(asked) { asked.isNotEmpty() } }
        SiteIconViews.load(context, open, listOf(site), ddg = false) { told++ }
        closing.cancel()
        answer.countDown()
        idleUntil("the loads ended") { !SiteIconViews.busy }
        // The first fetch stopped after the favicon; the second asked again, then the home page, and found none.
        assertEquals(listOf("/favicon.ico", "/favicon.ico", "/"), synchronized(asked) { asked.toList() })
        assertEquals(0, told)
        open.cancel()
    }

    @Test
    fun aFetchStopsOnceItsScreenCloses() {
        favicon = false
        val context = ApplicationProvider.getApplicationContext<Application>()
        val scope = CoroutineScope(AppDispatchers.main + Job())
        SiteIconViews.load(context, scope, listOf(site), ddg = false) {}
        idleUntil("the favicon asked for") { synchronized(asked) { asked.isNotEmpty() } }
        scope.cancel()
        answer.countDown()
        idleUntil("the fetch ended") { !SiteIconViews.busy }
        // The home page, asked next, is not.
        assertEquals(listOf("/favicon.ico"), synchronized(asked) { asked.toList() })
    }
}
