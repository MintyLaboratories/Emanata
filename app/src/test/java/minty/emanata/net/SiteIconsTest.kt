package minty.emanata.net

import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.Socket
import java.net.SocketAddress
import java.net.URI
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory

/** Search sites' icons: the site's favicon, an icon its home page links to, DuckDuckGo's when asked; kept and noted. */
class SiteIconsTest {
    private companion object {
        const val HOST = "site.example"
    }

    @get:Rule
    val tmp = TemporaryFolder()

    /** A public site's server (https), and one in the user's network (plain http); both answer from [pages]. */
    private val server = MockWebServer()
    private val lan = MockWebServer()

    private val cert = HeldCertificate.Builder().addSubjectAlternativeName("*.example").addSubjectAlternativeName("localhost").build()
    private val clientCerts = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()

    /** Every name reaches the test servers. */
    private val loopback = object : Dns {
        override fun lookup(hostname: String) = listOf(InetAddress.getLoopbackAddress())
    }

    private fun testClient() = OkHttpClient.Builder().dns(loopback).sslSocketFactory(clientCerts.sslSocketFactory(), clientCerts.trustManager)

    /** What each path answers; anything else is not found. */
    private val pages = HashMap<String, ByteArray>()

    /** Paths that redirect, to where. */
    private val moved = HashMap<String, String>()

    /** Paths that answer with a status and no body. */
    private val status = HashMap<String, Int>()

    /** Bodies sent without a length, in chunks. */
    private var chunked = false

    /** How long the server waits before answering. */
    private var slowMs = 0L
    private val asked = ArrayList<String>()

    private lateinit var dir: File
    private lateinit var origin: String
    private val client = SiteIcons.client
    private val ownAddress = WebGuard.ownAddress

    /** Stands in for an image: bytes starting "IMG". */
    private fun image(tag: String) = "IMG$tag".toByteArray()
    private val decodes: (ByteArray) -> Boolean = { String(it).startsWith("IMG") }

    @Before
    fun setUp() {
        val answers = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path!!
                synchronized(asked) { asked += path }
                moved[path]?.let { return MockResponse().setResponseCode(302).setHeader("Location", it) }
                status[path]?.let { return MockResponse().setResponseCode(it) }
                val body = pages[path] ?: return MockResponse().setResponseCode(404)
                return (if (chunked) MockResponse().setChunkedBody(Buffer().write(body), 4096) else MockResponse().setBody(Buffer().write(body)))
                    .setHeadersDelay(slowMs, TimeUnit.MILLISECONDS)
            }
        }
        server.dispatcher = answers
        lan.dispatcher = answers
        server.useHttps(HandshakeCertificates.Builder().heldCertificate(cert).build().sslSocketFactory(), false)
        // HTTP/1.1, so chunked bodies are sent as chunks.
        server.protocols = listOf(Protocol.HTTP_1_1)
        server.start()
        lan.start()
        dir = tmp.newFolder("icons")
        SiteIcons.client = { testClient().build() }
        WebGuard.ownAddress = { false }
        origin = "https://$HOST:${server.port}"
        SiteIcons.ddgBase = "https://ddg.example:${server.port}/ddg/"
    }

    @After
    fun tearDown() {
        server.shutdown()
        lan.shutdown()
        SiteIcons.ddgBase = "https://icons.duckduckgo.com/ip3/"
        SiteIcons.client = client
        WebGuard.ownAddress = ownAddress
        SiteIcons.fetchMs = SiteIcons.FETCH_MS
    }

    @Test
    fun theFaviconComesFirstAndIsKept() {
        pages["/favicon.ico"] = image("fav")
        pages["/"] = "<link rel=icon href=/a.png>".toByteArray()
        assertTrue(SiteIcons.wanted(dir, origin, ddg = false))
        var decoded = 0
        assertArrayEquals(image("fav"), SiteIcons.fetch(dir, origin, ddg = true, decodes = { decoded++; decodes(it) }))
        assertEquals("decoded once", 1, decoded)
        assertEquals(listOf("/favicon.ico"), asked)
        assertArrayEquals(image("fav"), SiteIcons.kept(dir, origin))
        assertFalse(SiteIcons.wanted(dir, origin, ddg = true))
    }

    @Test
    fun withoutAFaviconTheHomePagesIconLinkIsUsedSvgLeftOut() {
        pages["/favicon.ico"] = "<html>not an icon</html>".toByteArray()
        pages["/"] = """<head><link rel="icon" type="image/svg+xml" href="/v.svg"><LINK REL='shortcut icon' HREF='i/a.png?v=2'></head>""".toByteArray()
        pages["/i/a.png?v=2"] = image("linked")
        assertArrayEquals(image("linked"), SiteIcons.fetch(dir, origin, ddg = false, decodes))
        assertEquals(listOf("/favicon.ico", "/", "/i/a.png?v=2"), asked)
    }

    @Test
    fun aLinkedIconComesBeforeDuckDuckGo() {
        val host = HOST
        pages["/"] = "<link rel=apple-touch-icon href=/t.png>".toByteArray()
        pages["/t.png"] = image("touch")
        pages["/ddg/$host.ico"] = image("ddg")
        assertArrayEquals(image("touch"), SiteIcons.fetch(dir, origin, ddg = true, decodes))
        assertEquals(listOf("/favicon.ico", "/", "/t.png"), asked)
    }

    @Test
    fun duckDuckGoIsAskedOnlyWhenAllowedAndLast() {
        val host = HOST
        pages["/ddg/$host.ico"] = image("ddg")
        assertNull(SiteIcons.fetch(dir, origin, ddg = false, decodes))
        assertTrue(asked.none { it.startsWith("/ddg/") })
        // Noted as without an icon: not asked again soon, unless DuckDuckGo may be asked now.
        assertFalse(SiteIcons.wanted(dir, origin, ddg = false))
        assertTrue(SiteIcons.wanted(dir, origin, ddg = true))
        assertArrayEquals(image("ddg"), SiteIcons.fetch(dir, origin, ddg = true, decodes))
        assertEquals("/ddg/$host.ico", asked.last())
        assertArrayEquals(image("ddg"), SiteIcons.kept(dir, origin))
    }

    @Test
    fun aSiteWithoutAnIconIsAskedAgainAfterAWeek() {
        assertNull(SiteIcons.fetch(dir, origin, ddg = true, decodes))
        val note = dir.listFiles()!!.single()
        val at = note.lastModified()
        assertFalse(SiteIcons.wanted(dir, origin, ddg = true, now = at + SiteIcons.RETRY_MS - 1))
        assertTrue(SiteIcons.wanted(dir, origin, ddg = true, now = at + SiteIcons.RETRY_MS))
    }

    @Test
    fun aKeptIconIsAskedForAgainAfterThreeMonthsAndStaysUntilAnotherIsFound() {
        pages["/favicon.ico"] = image("old")
        assertArrayEquals(image("old"), SiteIcons.fetch(dir, origin, ddg = false, decodes))
        val at = dir.listFiles()!!.single().lastModified()
        assertFalse(SiteIcons.wanted(dir, origin, ddg = true, now = at + SiteIcons.REFRESH_MS - 1))
        assertTrue(SiteIcons.wanted(dir, origin, ddg = true, now = at + SiteIcons.REFRESH_MS))
        // None found now: the old one stays, for as long again.
        pages.clear()
        assertNull(SiteIcons.fetch(dir, origin, ddg = false, decodes))
        assertArrayEquals(image("old"), SiteIcons.kept(dir, origin))
        val noted = dir.listFiles()!!.single { it.name.endsWith(".none") }.lastModified()
        assertFalse(SiteIcons.wanted(dir, origin, ddg = true, now = noted + SiteIcons.REFRESH_MS - 1))
        assertTrue(SiteIcons.wanted(dir, origin, ddg = true, now = noted + SiteIcons.REFRESH_MS))
        pages["/favicon.ico"] = image("new")
        assertArrayEquals(image("new"), SiteIcons.fetch(dir, origin, ddg = false, decodes))
        assertArrayEquals(image("new"), SiteIcons.kept(dir, origin))
        assertEquals("the icon alone, no note", 1, dir.listFiles()!!.size)
    }

    @Test
    fun noAnswerLeavesNoNoteSoTheNextFetchTriesAgain() {
        SiteIcons.client = { OkHttpClient.Builder().addInterceptor { throw IOException("offline") }.build() }
        assertNull(SiteIcons.fetch(dir, origin, ddg = true, decodes))
        assertTrue(dir.listFiles()!!.isEmpty())
        assertTrue(SiteIcons.wanted(dir, origin, ddg = false))
    }

    @Test
    fun anIconOverTheCapIsNotUsedAndAPageOverItIsCut() {
        pages["/"] = ("<link rel=icon href=/a.png>" + " ".repeat(SiteIcons.MAX_PAGE_BYTES) + "<link rel=icon href=/b.png>").toByteArray()
        pages["/a.png"] = image("a")
        pages["/b.png"] = image("b")
        val fits = image("y".repeat(SiteIcons.MAX_ICON_BYTES - 3))
        // With a length and without one (chunked).
        for (chunks in listOf(false, true)) {
            chunked = chunks
            dir.listFiles()!!.forEach { it.delete() }
            asked.clear()
            pages["/favicon.ico"] = image("x".repeat(SiteIcons.MAX_ICON_BYTES - 2))
            assertArrayEquals("chunked $chunks", image("a"), SiteIcons.fetch(dir, origin, ddg = false, decodes))
            assertEquals(listOf("/favicon.ico", "/", "/a.png"), asked)
            // At the cap is used.
            pages["/favicon.ico"] = fits
            dir.listFiles()!!.forEach { it.delete() }
            assertArrayEquals("chunked $chunks", fits, SiteIcons.fetch(dir, origin, ddg = false, decodes))
        }
    }

    @Test
    fun redirectsAreFollowedOnlyToWebAddresses() {
        moved["/favicon.ico"] = "/real.ico"
        pages["/real.ico"] = image("real")
        assertArrayEquals(image("real"), SiteIcons.fetch(dir, origin, ddg = false, decodes))
        dir.listFiles()!!.forEach { it.delete() }
        asked.clear()
        for (to in listOf("file:///etc/hosts", "content://x/y", "javascript:alert(1)", "ftp://x.example/i.ico")) {
            moved["/favicon.ico"] = to
            moved["/"] = to
            assertNull(to, SiteIcons.fetch(dir, origin, ddg = false, decodes))
        }
        assertEquals(List(4) { listOf("/favicon.ico", "/") }.flatten(), asked)
    }

    @Test
    fun onlyTheSitesOwnPlacesAreAskedForNoPathOrQueryOfTheUsers() {
        val site = minty.emanata.data.SearchSite("S", "$origin/private/path?q={q}&name=secret")
        assertNull(SiteIcons.fetch(dir, site.origin!!, ddg = true, decodes))
        val host = HOST
        assertEquals(listOf("/favicon.ico", "/", "/ddg/$host.ico"), asked)
    }

    @Test
    fun nothingIsAskedWhileTheRulesSayNoAndAStopMidwayLeavesNoNote() {
        assertNull(SiteIcons.fetch(dir, origin, ddg = true, decodes) { false })
        assertTrue(asked.isEmpty())
        assertTrue(dir.listFiles().orEmpty().isEmpty())
        // Allowed for the first request only: the rest are not made, and the site is asked again later.
        var left = 1
        assertNull(SiteIcons.fetch(dir, origin, ddg = false, decodes) { left-- > 0 })
        assertEquals(listOf("/favicon.ico"), asked)
        assertTrue(dir.listFiles().orEmpty().isEmpty())
        assertTrue(SiteIcons.wanted(dir, origin, ddg = false))
    }

    @Test
    fun aSlowSiteIsLeftWhenItsTimeIsUpAndAskedAgainLater() {
        SiteIcons.fetchMs = 300
        slowMs = 3_000
        pages["/favicon.ico"] = image("fav")
        pages["/"] = "<link rel=icon href=/a.png>".toByteArray()
        // Plain http, so no TLS handshake eats the time allowed.
        val site = "http://shelf:${lan.port}"
        val start = System.nanoTime()
        assertNull(SiteIcons.fetch(dir, site, ddg = true, decodes))
        val tookMs = (System.nanoTime() - start) / 1_000_000
        assertTrue("took $tookMs ms", tookMs < 1_500)
        assertEquals(listOf("/favicon.ico"), asked)
        assertTrue(dir.listFiles().orEmpty().isEmpty())
        assertTrue(SiteIcons.wanted(dir, site, ddg = false))
    }

    @Test
    fun duckDuckGoIsNeverAskedForTheUsersOwnNetwork() {
        val own = listOf(
            "shelf", "box.local", "box.lan", "x.home.arpa", "nas.internal", "192.0.2.1", "0x7f.1", "2001:db8::1", "[2001:db8::1]",
            "x.onion", "box.localdomain", "x.test", "x.invalid", "fritz.box", "nas.fritz.box", "box.lan."
        )
        for (host in own) assertFalse(host, WebGuard.publicName(host))
        for (host in listOf("x.example", "www.comics.org", "anilist.co", "localhost.example", "fritz.box.example", "onion.example")) assertTrue(host, WebGuard.publicName(host))
        // A site at an address, and one with a single-label name.
        val ip = InetAddress.getLoopbackAddress().hostAddress
        for (o in listOf("http://$ip:${lan.port}", "http://shelf:${lan.port}")) {
            asked.clear()
            assertNull(o, SiteIcons.fetch(dir, o, ddg = true, decodes))
            assertEquals(o, listOf("/favicon.ico", "/"), asked)
        }
    }

    @Test
    fun anIconIsReturnedEvenWhenItCannotBeKept() {
        val file = tmp.newFile("not-a-folder")
        pages["/favicon.ico"] = image("fav")
        assertArrayEquals(image("fav"), SiteIcons.fetch(file, origin, ddg = false, decodes))
        pages.clear()
        assertNull(SiteIcons.fetch(File(file, "sub"), origin, ddg = false, decodes))
    }

    @Test
    fun iconLinksListIconsThenTouchIcons() {
        val html = """
            <link rel="apple-touch-icon" href="/t.png">
            <link href="/a.ico" rel="shortcut icon">
            <link rel="mask-icon" href="/m.svg">
            <link rel="stylesheet" href="/s.css">
            <link rel=icon href=/b.png sizes=32x32>
            <link rel="icon" href="">
        """.trimIndent()
        assertEquals(listOf("/a.ico", "/b.png", "/t.png"), SiteIcons.iconLinks(html))
    }

    @Test
    fun keysAreFileNamesPerOrigin() {
        assertEquals("https_3a_2f_2fx.example_3a443", SiteIcons.keyOf("https://X.example/"))
        assertEquals("https_3a_2f_2fx.example_3a443", SiteIcons.keyOf("https://x.example:443"))
        assertEquals("http_3a_2f_2fx.example_3a8080", SiteIcons.keyOf("http://x.example:8080"))
        assertEquals("http_3a_2f_2f_3a_3a1_3a80", SiteIcons.keyOf("http://[::1]"))
        // Scheme, port and an underscore in the host never meet in one key.
        val origins = listOf("https://x.example:8080", "http://x.example_8080", "http://x.example:8080", "https://x.example", "http://x.example", "http://x.example_3a8080")
        assertEquals(origins.size, origins.map(SiteIcons::keyOf).distinct().size)
        // A long host: a readable start, then a hash.
        val long = SiteIcons.keyOf("https://" + "a".repeat(63) + "." + "b".repeat(63) + ".example")
        assertTrue(long, long.length <= 120 && long.all { it.isLetterOrDigit() || it in ".-_+" })
        assertTrue(long != SiteIcons.keyOf("https://" + "a".repeat(63) + "." + "b".repeat(62) + "c.example"))
    }

    @Test
    fun aServerErrorOrTooManyRequestsLeavesNoNoteAndANotFoundDoes() {
        for (code in listOf(503, 500, 429, 408)) {
            asked.clear()
            status["/favicon.ico"] = code
            status["/"] = code
            assertNull("$code", SiteIcons.fetch(dir, origin, ddg = false, decodes))
            // OkHttp asks again once after a 408.
            assertEquals("$code", listOf("/favicon.ico", "/"), asked.distinct())
            assertTrue("$code", dir.listFiles()!!.isEmpty())
            assertTrue("$code", SiteIcons.wanted(dir, origin, ddg = false))
        }
        status["/favicon.ico"] = 404
        status["/"] = 403
        assertNull(SiteIcons.fetch(dir, origin, ddg = false, decodes))
        assertFalse(SiteIcons.wanted(dir, origin, ddg = false))
    }

    @Test
    fun relativeIconLinksFollowTheHomePagesRedirect() {
        moved["/"] = "/en/"
        pages["/en/"] = "<link rel=icon href=i.png>".toByteArray()
        pages["/en/i.png"] = image("en")
        assertArrayEquals(image("en"), SiteIcons.fetch(dir, origin, ddg = false, decodes))
        assertEquals(listOf("/favicon.ico", "/", "/en/", "/en/i.png"), asked)
    }

    @Test
    fun aPublicSiteNeverLeadsIntoTheUsersOwnNetwork() {
        // Every name reaches the test server, so a request that went there would be listed.
        moved["/favicon.ico"] = "https://shelf:${server.port}/lan.ico"
        pages["/"] = "<link rel=icon href=https://box.lan:${server.port}/lan.png><link rel=icon href=/own.png>".toByteArray()
        pages["/lan.ico"] = image("lan")
        pages["/lan.png"] = image("lan")
        pages["/own.png"] = image("own")
        assertArrayEquals(image("own"), SiteIcons.fetch(dir, origin, ddg = false, decodes))
        assertEquals(listOf("/favicon.ico", "/", "/own.png"), asked)
        // A site on the user's network may use another there.
        dir.listFiles()!!.forEach { it.delete() }
        asked.clear()
        moved["/favicon.ico"] = "http://shelf:${lan.port}/lan.ico"
        assertArrayEquals(image("lan"), SiteIcons.fetch(dir, "http://nas.lan:${lan.port}", ddg = false, decodes))
        assertEquals(listOf("/favicon.ico", "/lan.ico"), asked)
        assertFalse(WebGuard.mayGo("https://x.example/".toHttpUrl(), "https://x.example/".toHttpUrl(), "https://169.254.0.9/i.png".toHttpUrl()))
        assertTrue(WebGuard.mayGo("http://192.0.2.9/".toHttpUrl(), "http://192.0.2.9/".toHttpUrl(), "https://cdn.example/i.png".toHttpUrl()))
        // A public address is public: where it leads is checked when connecting.
        assertTrue(WebGuard.mayGo("https://x.example/".toHttpUrl(), "https://x.example/".toHttpUrl(), "https://192.0.2.9/i.png".toHttpUrl()))
        assertFalse(WebGuard.mayGo("https://192.0.2.9/".toHttpUrl(), "https://192.0.2.9/".toHttpUrl(), "https://box.lan/i.png".toHttpUrl()))
    }

    /** The addresses [toLoopback]'s sockets were asked to connect to. */
    private val connected = java.util.concurrent.CopyOnWriteArrayList<InetAddress>()

    /** Sockets that reach this machine whatever address they are given: an address that skips the name lookup still reaches the test servers. */
    private val toLoopback = object : SocketFactory() {
        override fun createSocket(): Socket = object : Socket() {
            override fun connect(endpoint: SocketAddress, timeout: Int) {
                connected += (endpoint as InetSocketAddress).address
                super.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), endpoint.port), timeout)
            }
        }

        override fun createSocket(host: String, port: Int): Socket = throw UnsupportedOperationException()
        override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket = throw UnsupportedOperationException()
        override fun createSocket(host: InetAddress, port: Int): Socket = throw UnsupportedOperationException()
        override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket = throw UnsupportedOperationException()
    }

    /** [testClient] whose every address reaches this machine, certificates checked but not their names (the test certificate names no address). */
    private fun anyAddressClient() = testClient().socketFactory(toLoopback).hostnameVerifier { _, _ -> true }

    @Test
    fun aSiteAtAPublicAddressNeverLeadsIntoTheUsersOwnNetwork() {
        // Loopback is the user's own network here; the site's address is not.
        WebGuard.ownAddress = ownAddress
        SiteIcons.client = { anyAddressClient().build() }
        moved["/favicon.ico"] = "http://169.254.1.2:${lan.port}/lan.ico"
        pages["/"] = "<link rel=icon href=https://box.lan:${server.port}/lan.png><link rel=icon href=https://rebind.example:${server.port}/r.png><link rel=icon href=/own.png>".toByteArray()
        pages["/lan.ico"] = image("lan")
        pages["/lan.png"] = image("lan")
        pages["/r.png"] = image("rebind")
        pages["/own.png"] = image("own")
        assertArrayEquals(image("own"), SiteIcons.fetch(dir, "https://203.0.113.5:${server.port}", ddg = false, decodes))
        assertEquals(listOf("/favicon.ico", "/", "/own.png"), asked)
        assertEquals(0, lan.requestCount)
    }

    @Test
    fun aPublicSitesRequestThatConnectsIntoTheUsersNetworkIsNotSent() {
        // An address is never looked up: only the address connected tells. This one stands in for the user's network.
        val inside = "203.0.113.7"
        WebGuard.ownAddress = { it.hostAddress == inside || ownAddress(it) }
        SiteIcons.client = { anyAddressClient().build() }
        moved["/favicon.ico"] = "https://$inside:${server.port}/z.ico"
        pages["/"] = "<link rel=icon href=https://$inside:${server.port}/z.png><link rel=icon href=/own.png>".toByteArray()
        pages["/z.ico"] = image("zero")
        pages["/z.png"] = image("zero")
        pages["/own.png"] = image("own")
        assertArrayEquals(image("own"), SiteIcons.fetch(dir, origin, ddg = false, decodes))
        assertEquals(listOf("/favicon.ico", "/", "/own.png"), asked)
        // A site in the user's network may.
        dir.listFiles()!!.forEach { it.delete() }
        asked.clear()
        assertArrayEquals(image("zero"), SiteIcons.fetch(dir, "https://nas.lan:${server.port}", ddg = false, decodes))
        assertEquals(listOf("/favicon.ico", "/z.ico"), asked)
    }

    @Test
    fun addressesNoSiteServesAreRefusedBeforeAnyConnection() {
        WebGuard.ownAddress = ownAddress
        SiteIcons.client = { anyAddressClient().build() }
        val refused = listOf("0.0.0.0", "[::]", "224.0.0.1", "[ff02::1]", "[fec0::1]")
        moved["/favicon.ico"] = "https://0.0.0.0:${server.port}/z.ico"
        pages["/"] = (refused.joinToString("") { "<link rel=icon href=https://$it:${server.port}/z.png>" } + "<link rel=icon href=/own.png>").toByteArray()
        pages["/z.ico"] = image("zero")
        pages["/z.png"] = image("zero")
        pages["/own.png"] = image("own")
        assertArrayEquals(image("own"), SiteIcons.fetch(dir, "https://203.0.113.5:${server.port}", ddg = false, decodes))
        assertEquals(listOf("/favicon.ico", "/", "/own.png"), asked)
        assertEquals(listOf("203.0.113.5"), connected.map { it.hostAddress }.distinct())
        val public = "https://x.example/".toHttpUrl()
        val own = "https://nas.lan/".toHttpUrl()
        fun goes(origin: HttpUrl, host: String) = WebGuard.mayGo(origin, origin, "https://$host/i.png".toHttpUrl())
        // Unspecified and multicast from any site; the rest of the user's network from a public one.
        for (host in listOf("0.0.0.0", "[::]", "224.0.0.1", "239.255.255.250", "[ff02::1]", "[::ffff:0.0.0.0]")) {
            assertFalse(host, goes(public, host))
            assertFalse(host, goes(own, host))
        }
        for (host in listOf("[fec0::1]", "[::ffff:127.0.0.1]", "[::ffff:169.254.1.2]", "127.1", "2130706433", "010.0.0.1")) assertFalse(host, goes(public, host))
        assertTrue(goes(own, "[fec0::1]"))
        for (host in listOf("192.0.2.9", "[2001:db8::1]", "cdn.example")) assertTrue(host, goes(public, host))
    }

    @Test
    fun throughAProxyTheProxyIsReachedAndNothingIsFiltered() = throughAProxy { port ->
        proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("proxy.lan", port)))
    }

    @Test
    fun aLinkedHostsOwnProxyIsReachedToo() = throughAProxy { port ->
        // As a proxy script may pick them: one proxy for the site, another for the host of its icon.
        proxySelector(object : ProxySelector() {
            override fun select(uri: URI) =
                listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved(if (uri.host == HOST) "proxy.lan" else "Proxy2.lan", port)))

            override fun connectFailed(uri: URI?, address: SocketAddress?, error: IOException?) = Unit
        })
    }

    /** Fetches an icon on another host than its site's through a proxy on this machine, at the port [set] gets. */
    private fun throughAProxy(set: OkHttpClient.Builder.(port: Int) -> OkHttpClient.Builder) {
        // The proxy is in the user's network (loopback); the app connects to it, never to the sites.
        WebGuard.ownAddress = ownAddress
        val proxy = MockWebServer()
        val answers = server.dispatcher
        proxy.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (request.method == "CONNECT") MockResponse().setSocketPolicy(SocketPolicy.UPGRADE_TO_SSL_AT_END) else answers.dispatch(request)

            override fun peek(): MockResponse = MockResponse().setSocketPolicy(SocketPolicy.UPGRADE_TO_SSL_AT_END)
        }
        proxy.useHttps(HandshakeCertificates.Builder().heldCertificate(cert).build().sslSocketFactory(), true)
        proxy.start()
        try {
            SiteIcons.client = { testClient().set(proxy.port).build() }
            pages["/"] = "<link rel=icon href=https://cdn.example/c.png>".toByteArray()
            pages["/c.png"] = image("cdn")
            // The linked icon, on another name, came through the proxy. (Under load the test server's
            // tunnel has dropped the first request, so the whole list is not compared.)
            assertArrayEquals(image("cdn"), SiteIcons.fetch(dir, "https://$HOST", ddg = false, decodes))
            assertEquals(listOf("/", "/c.png"), asked.takeLast(2))
        } finally {
            proxy.shutdown()
        }
    }

    @Test
    fun anHttpsSiteNeverLeadsToHttp() {
        val cert = HeldCertificate.Builder().addSubjectAlternativeName("secure.example").build()
        val serverCerts = HandshakeCertificates.Builder().heldCertificate(cert).build()
        val clientCerts = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
        val secure = MockWebServer()
        val plain = "http://$HOST:${lan.port}"
        secure.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/favicon.ico" -> MockResponse().setResponseCode(301).setHeader("Location", "$plain/fav.ico")
                "/" -> MockResponse().setBody("<link rel=icon href=$plain/linked.png><link rel=icon href=/own.png>")
                "/own.png" -> MockResponse().setBody(Buffer().write(image("own")))
                else -> MockResponse().setResponseCode(404)
            }
        }
        secure.useHttps(serverCerts.sslSocketFactory(), false)
        secure.start()
        try {
            val loopback = object : Dns {
                override fun lookup(hostname: String) = listOf(InetAddress.getLoopbackAddress())
            }
            SiteIcons.client = { OkHttpClient.Builder().dns(loopback).sslSocketFactory(clientCerts.sslSocketFactory(), clientCerts.trustManager).build() }
            pages["/fav.ico"] = image("plain")
            pages["/linked.png"] = image("plain")
            assertArrayEquals(image("own"), SiteIcons.fetch(dir, "https://secure.example:${secure.port}", ddg = false, decodes))
            assertTrue(asked.toString(), asked.isEmpty())
            assertEquals(3, secure.requestCount)
        } finally {
            secure.shutdown()
        }
    }

    @Test
    fun aPublicHttpSiteIsAskedOverHttpsAndNeverInPlainHttp() {
        // The https server answers; the plain one would list any plain request.
        val site = "http://$HOST:${server.port}"
        pages["/"] = "<link rel=icon href=http://cdn.example:${lan.port}/plain.png><link rel=icon href=/own.png>".toByteArray()
        pages["/plain.png"] = image("plain")
        pages["/own.png"] = image("own")
        assertArrayEquals(image("own"), SiteIcons.fetch(dir, site, ddg = false, decodes))
        assertEquals(listOf("/favicon.ico", "/", "/own.png"), asked)
        assertEquals(0, lan.requestCount)
        // Kept for the site as written.
        assertArrayEquals(image("own"), SiteIcons.kept(dir, site))
        // A public site never sends one to plain http, nor does a redirect.
        assertFalse(WebGuard.mayGo("https://x.example/".toHttpUrl(), "https://x.example/".toHttpUrl(), "http://cdn.example/i.png".toHttpUrl()))
        assertFalse(WebGuard.mayGo("http://192.0.2.9/".toHttpUrl(), "http://192.0.2.9/".toHttpUrl(), "http://cdn.example/i.png".toHttpUrl()))
        assertTrue(WebGuard.mayGo("http://nas.lan/".toHttpUrl(), "http://nas.lan/".toHttpUrl(), "http://169.254.0.2/i.png".toHttpUrl()))
        for (host in listOf("shelf", "nas.lan", "box.local", "169.254.1.2", "127.0.0.1", "[fe80::1]", "[fd00::1]", "[::1]")) assertTrue(host, WebGuard.ownNetwork(host))
        for (host in listOf("x.example", "192.0.2.9", "8.8.8.8", "[2001:db8::1]", "0x7f.1")) assertFalse(host, WebGuard.ownNetwork(host))
    }

    @Test
    fun carrierGradeNatAddressesAreTheUsersOwnNetwork() {
        // As the lookup filter reads them: plain http stays plain.
        // Built from parts, so the source holds no whole address of the range.
        fun ip(vararg n: Int) = n.joinToString(".")
        for (host in listOf(ip(100, 64, 0, 1), ip(100, 127, 255, 254))) {
            assertTrue(host, WebGuard.ownNetwork(host))
            assertTrue(host, WebGuard.mayGo("http://$host/".toHttpUrl(), "http://$host/".toHttpUrl(), "http://$host/i.png".toHttpUrl()))
        }
        for (host in listOf(ip(100, 63, 255, 255), ip(100, 128, 0, 1), "100.064.0.1", ip(100, 64, 0), ip(100, 64, 0, 1, 5))) assertFalse(host, WebGuard.ownNetwork(host))
    }

    @Test
    fun tailscaleNamesAreTheUsersOwnNetwork() {
        for (host in listOf("box.tail0a1b2c.ts.net", "BOX.tail0a1b2c.TS.NET.", "ts.net")) {
            assertFalse(host, WebGuard.publicName(host))
            assertTrue(host, WebGuard.ownNetwork(host))
            assertFalse(host, WebGuard.mayGo("https://x.example/".toHttpUrl(), "https://x.example/".toHttpUrl(), "https://$host/i.png".toHttpUrl()))
        }
        assertTrue(WebGuard.mayGo("http://box.tail0a1b2c.ts.net/".toHttpUrl(), "http://box.tail0a1b2c.ts.net/".toHttpUrl(), "http://nas.tail0a1b2c.ts.net/i.png".toHttpUrl()))
        for (host in listOf("ts.net.example", "posts.network", "xts.net")) assertTrue(host, WebGuard.publicName(host))
        // Asked in plain http, DuckDuckGo never.
        pages["/ddg/box.tail0a1b2c.ts.net.ico"] = image("ddg")
        assertNull(SiteIcons.fetch(dir, "http://box.tail0a1b2c.ts.net:${lan.port}", ddg = true, decodes))
        assertEquals(listOf("/favicon.ico", "/"), asked)
    }

    @Test
    fun onionSitesAreNeverAsked() {
        pages["/favicon.ico"] = image("fav")
        assertNull(SiteIcons.fetch(dir, "https://zorp.onion:${server.port}", ddg = true, decodes))
        assertNull(SiteIcons.fetch(dir, "http://zorp.onion:${lan.port}", ddg = true, decodes))
        assertTrue(asked.isEmpty())
        // Nor where a site in the user's network points.
        pages.remove("/favicon.ico")
        pages["/"] = "<link rel=icon href=http://zorp.onion:${lan.port}/o.png>".toByteArray()
        pages["/o.png"] = image("onion")
        assertNull(SiteIcons.fetch(dir, "http://shelf:${lan.port}", ddg = false, decodes))
        assertEquals(listOf("/favicon.ico", "/"), asked)
    }

    @Test
    fun aPublicSitesOtherNamesLeadingIntoTheUsersNetworkAreNotAsked() {
        // Every name resolves to this machine: the site's own name is asked (the user chose it), another is not.
        WebGuard.ownAddress = ownAddress
        pages["/"] = "<link rel=icon href=https://rebind.example:${server.port}/r.png><link rel=icon href=/own.png>".toByteArray()
        pages["/r.png"] = image("rebind")
        pages["/own.png"] = image("own")
        assertArrayEquals(image("own"), SiteIcons.fetch(dir, origin, ddg = false, decodes))
        assertEquals(listOf("/favicon.ico", "/", "/own.png"), asked)
        // Such a name counts as no icon there, not as no answer.
        dir.listFiles()!!.forEach { it.delete() }
        asked.clear()
        pages["/"] = "<link rel=icon href=https://rebind.example:${server.port}/r.png>".toByteArray()
        assertNull(SiteIcons.fetch(dir, origin, ddg = false, decodes))
        assertEquals(listOf("/favicon.ico", "/"), asked)
        assertFalse(SiteIcons.wanted(dir, origin, ddg = false))
        // A site in the user's network keeps its names.
        asked.clear()
        pages["/"] = "<link rel=icon href=http://nas.lan:${lan.port}/r.png>".toByteArray()
        assertArrayEquals(image("rebind"), SiteIcons.fetch(dir, "http://shelf:${lan.port}", ddg = false, decodes))
    }
}
