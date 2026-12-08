package minty.emanata.net

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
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

/** Search sites' icons: the site's favicon, an icon its home page links to, DuckDuckGo's when asked; kept and noted. */
class SiteIconsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val server = MockWebServer()

    /** What each path answers; anything else is not found. */
    private val pages = HashMap<String, ByteArray>()

    /** Paths that redirect, to where. */
    private val moved = HashMap<String, String>()

    /** Bodies sent without a length, in chunks. */
    private var chunked = false
    private val asked = ArrayList<String>()

    private lateinit var dir: File
    private lateinit var origin: String
    private val client = SiteIcons.client

    /** Stands in for an image: bytes starting "IMG". */
    private fun image(tag: String) = "IMG$tag".toByteArray()
    private val decodes: (ByteArray) -> Boolean = { String(it).startsWith("IMG") }

    @Before
    fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path!!
                synchronized(asked) { asked += path }
                moved[path]?.let { return MockResponse().setResponseCode(302).setHeader("Location", it) }
                val body = pages[path] ?: return MockResponse().setResponseCode(404)
                return if (chunked) MockResponse().setChunkedBody(Buffer().write(body), 4096) else MockResponse().setBody(Buffer().write(body))
            }
        }
        server.start()
        dir = tmp.newFolder("icons")
        origin = server.url("/").toString().trimEnd('/')
        SiteIcons.ddgBase = server.url("/ddg/").toString()
    }

    @After
    fun tearDown() {
        server.shutdown()
        SiteIcons.ddgBase = "https://icons.duckduckgo.com/ip3/"
        SiteIcons.client = client
    }

    @Test
    fun theFaviconComesFirstAndIsKept() {
        pages["/favicon.ico"] = image("fav")
        pages["/"] = "<link rel=icon href=/a.png>".toByteArray()
        assertTrue(SiteIcons.wanted(dir, origin, ddg = false))
        assertArrayEquals(image("fav"), SiteIcons.fetch(dir, origin, ddg = true, decodes))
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
        val host = server.url("/").host
        pages["/"] = "<link rel=apple-touch-icon href=/t.png>".toByteArray()
        pages["/t.png"] = image("touch")
        pages["/ddg/$host.ico"] = image("ddg")
        assertArrayEquals(image("touch"), SiteIcons.fetch(dir, origin, ddg = true, decodes))
        assertEquals(listOf("/favicon.ico", "/", "/t.png"), asked)
    }

    @Test
    fun duckDuckGoIsAskedOnlyWhenAllowedAndLast() {
        val host = server.url("/").host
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
        val site = minty.emanata.data.SearchSite("S", server.url("/private/path").toString() + "?q={q}&name=secret")
        assertNull(SiteIcons.fetch(dir, site.origin!!, ddg = true, decodes))
        val host = server.url("/").host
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
        assertEquals("x.example", SiteIcons.keyOf("https://X.example/"))
        assertEquals("x.example_8080", SiteIcons.keyOf("http://x.example:8080"))
        assertEquals("___1_", SiteIcons.keyOf("http://[::1]"))
    }
}
