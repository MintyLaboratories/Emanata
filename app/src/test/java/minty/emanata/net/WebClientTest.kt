package minty.emanata.net

import minty.emanata.testing.awaitUntil
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** How an online catalog is asked: where requests may go, who gets the sign-in, limits, pauses, turns. */
class WebClientTest {
    private var web = FakeWeb()
    private var now = 1_000_000_000_000L
    private val clients = ArrayList<WebClient>()

    @After
    fun tearDown() {
        clients.forEach { it.close() }
        web.close()
    }

    private fun client(
        site: HttpUrl = web.https("books.example"), user: String = "", password: String = "", agent: String? = null,
        ownName: Boolean = true, allowed: (HttpUrl) -> Boolean = { true }
    ) = WebClient("Books", site, user, password, agent, ownName, allowed, { 10_000L }, web.client, { now }).also { clients += it }

    private fun reasonOf(block: () -> Unit): RemoteException = assertThrows(RemoteException::class.java) { block() }

    private fun refused(block: () -> Unit) {
        assertThrows(WebClient.Refused::class.java) { block() }
    }

    @Test
    fun theSignInGoesToTheCatalogsOwnServerAlone() {
        val basic = Credentials.basic("ann", "secret")
        web.text("books.example", "/feed", "feed")
        web.text("covers.example", "/c.jpg", "cover")
        web.moved("books.example", "/book", web.https("cdn.example", "/book.cbz"))
        web.text("cdn.example", "/book.cbz", "book")
        web.moved("cdn.example", "/back", web.https("books.example", "/feed"))
        val client = client(user = "ann", password = "secret")
        client.bytes(web.https("books.example", "/feed"), 100)
        client.bytes(web.https("covers.example", "/c.jpg"), 100)
        client.bytes(web.https("books.example", "/book"), 100)
        client.bytes(web.https("cdn.example", "/back"), 100)
        assertEquals(
            listOf("books.example/feed" to basic, "covers.example/c.jpg" to null, "books.example/book" to basic, "cdn.example/book.cbz" to null, "cdn.example/back" to null, "books.example/feed" to basic),
            web.asked.map { it.toString() to it.auth }
        )
    }

    @Test
    fun aSignInGivenByTheCallerNeverLeavesTheCatalog() {
        web.text("covers.example", "/c.jpg", "cover")
        client(user = "ann", password = "secret").send(Request.Builder().url(web.https("covers.example", "/c.jpg")).header("Authorization", "Basic x")) {}.close()
        assertNull(web.asked.single().auth)
    }

    @Test
    fun aLinkToTheCatalogsHostByAnotherSchemeOrPortIsAskedAtTheCatalogItself() {
        web.text("books.example", "/a", "a")
        web.moved("books.example", "/b", web.http("books.example", "/a"))
        val client = client()
        assertEquals("a", String(client.bytes(web.http("books.example", "/a"), 100)))
        assertEquals("a", String(client.bytes(web.https("books.example", "/a").newBuilder().port(8443).build(), 100)))
        assertEquals("a", String(client.bytes(web.https("books.example", "/b"), 100)))
        assertTrue(web.asked.all { it.secure })
    }

    @Test
    fun plainHttpOutsideTheUsersNetworkIsRefused() {
        web.moved("books.example", "/a", web.http("cdn.example", "/a"))
        refused { client().bytes(web.https("books.example", "/a"), 100) }
        refused { client().bytes(web.http("cdn.example", "/a"), 100) }
        refused { client(site = web.http("books.example")).bytes(web.http("books.example", "/a"), 100) }
        assertEquals(listOf("/a"), web.asked.map { it.path })
        web.text("nas.lan", "/a", "lan")
        assertEquals("lan", String(client(site = web.http("nas.lan")).bytes(web.http("nas.lan", "/a"), 100)))
    }

    @Test
    fun aPublicCatalogNeverLeadsIntoTheUsersNetwork() {
        for (host in listOf("nas.lan", "x.onion", "169.254.7.9", "127.0.0.1", "169.254.1.1")) {
            web.moved("books.example", "/a", web.https(host, "/a"))
            refused { client().bytes(web.https("books.example", "/a"), 100) }
            refused { client().bytes(web.https(host, "/a"), 100) }
        }
        assertEquals(setOf("books.example"), web.asked.map { it.host }.toSet())
    }

    @Test
    fun aPublicNameThatResolvesIntoTheUsersNetworkIsRefusedUnlessItIsTheCatalogsOwn() {
        web.close()
        web = FakeWeb(realAddresses = true)
        web.text("books.example", "/a", "own")
        web.text("rebind.example", "/a", "other")
        assertEquals("own", String(client().bytes(web.https("books.example", "/a"), 100)))
        refused { client().bytes(web.https("rebind.example", "/a"), 100) }
        // A site whose name is fixed has no such exemption.
        refused { client(ownName = false).bytes(web.https("books.example", "/a"), 100) }
        assertEquals(listOf("books.example/a"), web.asked.map { it.toString() })
    }

    @Test
    fun onlyAllowedHostsAreAskedRedirectsIncluded() {
        web.moved("books.example", "/a", web.https("cdn.example", "/a"))
        val client = client(allowed = { it.host == "books.example" })
        refused { client.bytes(web.https("books.example", "/a"), 100) }
        refused { client.bytes(web.https("cdn.example", "/a"), 100) }
        assertEquals(listOf("books.example/a"), web.asked.map { it.toString() })
    }

    @Test
    fun fiveRedirectsAreFollowedAndNoMore() {
        for (i in 1..6) web.moved("books.example", "/$i", web.https("books.example", "/${i - 1}"))
        web.text("books.example", "/0", "end")
        assertEquals("end", String(client().bytes(web.https("books.example", "/5"), 100)))
        assertThrows(IOException::class.java) { client().bytes(web.https("books.example", "/6"), 100) }
        assertEquals(1, web.paths("books.example").count { it == "/0" })
    }

    @Test
    fun aBodyPastItsLimitIsRefusedCompressedOrNot() {
        val bytes = ByteArray(5_000) { 7 }
        web.file("books.example", "/plain", bytes)
        web.on("books.example", "/chunked") { MockResponse().setChunkedBody(okio.Buffer().write(bytes), 512) }
        web.on("books.example", "/gzip") { r ->
            assertEquals("gzip", r.getHeader("Accept-Encoding"))
            MockResponse().setHeader("Content-Encoding", "gzip").setBody(FakeWeb.gzip(bytes))
        }
        for (path in listOf("/plain", "/chunked", "/gzip")) {
            assertArrayEquals(path, bytes, client().bytes(web.https("books.example", path), 5_000))
            assertThrows(path, WebClient.TooLong::class.java) { client().bytes(web.https("books.example", path), 4_999) }
        }
    }

    @Test
    fun aPauseAskedForIsHonored() {
        val code = AtomicInteger(429)
        web.on("books.example", "/a") { if (code.get() == 200) MockResponse().setBody("a") else MockResponse().setResponseCode(code.get()).setHeader("Retry-After", "120") }
        web.text("cdn.example", "/b", "b")
        val client = client()
        val a = web.https("books.example", "/a")
        for (busy in listOf(429, 503)) {
            code.set(busy)
            assertEquals(RemoteException.Reason.BUSY, reasonOf { client.bytes(a, 100) }.reason)
            code.set(200)
            val asked = web.asked.size
            now += 119_000
            assertEquals(RemoteException.Reason.BUSY, reasonOf { client.bytes(a, 100) }.reason)
            assertEquals(asked, web.asked.size)
            // Another server is not held back by it.
            assertEquals("b", String(client.bytes(web.https("cdn.example", "/b"), 100)))
            now += 1_000
            assertEquals("a", String(client.bytes(a, 100)))
        }
    }

    @Test
    fun aPauseMayBeADateOrMissing() {
        val headers = listOf("Retry-After" to okhttp3.Headers.Builder().add("d", java.util.Date(now + 90_000)).build()["d"]!!)
        web.status("books.example", "/date", 503, *headers.toTypedArray())
        web.status("cdn.example", "/none", 429)
        web.status("other.example", "/down", 503)
        val client = client()
        reasonOf { client.bytes(web.https("books.example", "/date"), 100) }
        now += 89_000
        assertEquals(RemoteException.Reason.BUSY, reasonOf { client.bytes(web.https("books.example", "/date"), 100) }.reason)
        assertEquals(1, web.paths("books.example").size)
        reasonOf { client.bytes(web.https("cdn.example", "/none"), 100) }
        now += WebClient.DEFAULT_PAUSE_MS - 1
        reasonOf { client.bytes(web.https("cdn.example", "/none"), 100) }
        assertEquals(1, web.paths("cdn.example").size)
        // A 503 that names no pause is a server down: asked again when the user does.
        repeat(2) { assertEquals(RemoteException.Reason.UNREACHABLE, reasonOf { client.bytes(web.https("other.example", "/down"), 100) }.reason) }
        assertEquals(2, web.paths("other.example").size)
    }

    @Test
    fun onlyTheCatalogTurningItsSignInDownLasts() {
        web.status("books.example", "/a", 401)
        web.status("cdn.example", "/a", 401)
        web.status("books.example", "/b", 403)
        val signed = client(user = "ann", password = "secret")
        assertTrue(reasonOf { signed.bytes(web.https("books.example", "/a"), 100) }.lasting)
        assertFalse(reasonOf { signed.bytes(web.https("cdn.example", "/a"), 100) }.lasting)
        assertFalse(reasonOf { signed.bytes(web.https("books.example", "/b"), 100) }.lasting)
        val open = reasonOf { client().bytes(web.https("books.example", "/a"), 100) }
        assertFalse(open.lasting)
        assertEquals(RemoteException.Reason.DENIED, open.reason)
    }

    @Test
    fun aServerElsewhereFailingIsOneFilesTrouble() {
        web.status("cdn.example", "/a", 502)
        web.status("books.example", "/a", 502)
        web.on("cdn.example", "/cut") { MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST) }
        web.on("books.example", "/cut") { MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST) }
        for (path in listOf("/a", "/cut")) {
            assertTrue(reasonOf { client().bytes(web.https("cdn.example", path), 100) }.oneFile)
            assertFalse(reasonOf { client().bytes(web.https("books.example", path), 100) }.oneFile)
        }
    }

    @Test
    fun atMostFourRequestsRunAtOnce() {
        val gate = CountDownLatch(1)
        val running = AtomicInteger()
        val most = AtomicInteger()
        web.on("books.example", "/a") {
            most.accumulateAndGet(running.incrementAndGet(), ::maxOf)
            gate.await()
            running.decrementAndGet()
            MockResponse().setBody("a")
        }
        val client = client()
        val done = AtomicInteger()
        val threads = List(8) { thread { client.bytes(web.https("books.example", "/a"), 100).also { done.incrementAndGet() } } }
        awaitUntil("four requests") { running.get() == WebClient.MAX_AT_ONCE }
        gate.countDown()
        threads.forEach { it.join() }
        assertEquals(8, done.get())
        assertEquals(WebClient.MAX_AT_ONCE, most.get())
    }

    @Test
    fun closingCancelsWhatIsUnderWayAndRefusesTheRest() {
        val gate = CountDownLatch(1)
        web.on("books.example", "/a") {
            gate.await()
            MockResponse().setBody("a")
        }
        val client = client()
        val failures = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
        // One more than may run at once: it waits for its turn.
        val threads = List(WebClient.MAX_AT_ONCE + 1) { thread { runCatching { client.bytes(web.https("books.example", "/a"), 100) }.onFailure { failures += it } } }
        awaitUntil("requests under way") { web.asked.size == WebClient.MAX_AT_ONCE }
        client.close()
        threads.forEach { it.join() }
        gate.countDown()
        assertEquals(List(threads.size) { RemoteException.Reason.UNKNOWN_SHARE }, failures.map { (it as RemoteException).reason })
        assertEquals(RemoteException.Reason.UNKNOWN_SHARE, reasonOf { client.bytes(web.https("books.example", "/a"), 100) }.reason)
    }

    @Test
    fun theAppIsNamedOnlyWhereAskedTo() {
        web.text("books.example", "/a", "a")
        client(agent = "Emanata/1.2.3").bytes(web.https("books.example", "/a"), 100)
        client().bytes(web.https("books.example", "/a"), 100)
        assertEquals("Emanata/1.2.3", web.asked[0].request.getHeader("User-Agent"))
        assertFalse(web.asked[1].request.getHeader("User-Agent")!!.contains("Emanata"))
    }
}
