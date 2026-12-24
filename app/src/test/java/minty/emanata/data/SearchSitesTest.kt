package minty.emanata.data

import android.app.Application
import android.content.Context
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import minty.emanata.data.SearchSites.Problem
import minty.emanata.util.Backup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Search sites: presets, validation, order, URLs, storage and backups. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SearchSitesTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("library", Context.MODE_PRIVATE).edit().clear().commit()
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
    }

    private val a = SearchSite("A", "https://a.example/?q={q}")
    private val b = SearchSite("B", "https://b.example/find/{q}", enabled = false)
    private val c = SearchSite("C", "http://c.example/s?k={q}&x=1")

    @Test
    fun presetsStartWithLeagueOfComicGeeksAndLeaveTheLastTwoOff() {
        val sites = Prefs(context).searchSites
        assertEquals(SearchSites.PRESETS, sites)
        assertEquals(
            listOf("League of Comic Geeks", "ComicVine", "Grand Comics Database", "MangaUpdates", "AniList", "Goodreads", "Internet Archive", "DuckDuckGo"),
            sites.all.map { it.name }
        )
        assertEquals("https://leagueofcomicgeeks.com/search?keyword={q}", sites.all[0].template)
        assertEquals(listOf("Internet Archive", "DuckDuckGo"), sites.all.filter { !it.enabled }.map { it.name })
        assertEquals(listOf("MangaUpdates", "AniList"), sites.all.filter { it.seriesOnly }.map { it.name })
        assertTrue(sites.all.none { "google" in it.template.lowercase() })
        assertTrue(sites.all.all { SearchSites.templateProblem(it.template) == null })
    }

    @Test
    fun aTemplateMustBeHttpOrHttpsWithAHostAndHoldTheQuery() {
        assertNull(SearchSites.templateProblem("https://x.example/?q={q}"))
        assertNull(SearchSites.templateProblem("HTTP://x.example/{q}"))
        assertEquals(Problem.NO_QUERY, SearchSites.templateProblem("https://x.example/?q="))
        assertEquals(Problem.NOT_WEB, SearchSites.templateProblem("ftp://x.example/{q}"))
        assertEquals(Problem.NOT_WEB, SearchSites.templateProblem("javascript:alert({q})"))
        assertEquals(Problem.NOT_WEB, SearchSites.templateProblem("https:///{q}"))
        assertEquals(Problem.NOT_WEB, SearchSites.templateProblem("x.example/?q={q}"))
        assertEquals(Problem.NOT_WEB, SearchSites.templateProblem("https://x .example/{q}"))
    }

    @Test
    fun templatesAStrictUriRefusesStillPassAndBuildValidUris() {
        val templates = listOf(
            "https://x.example/?f[]=1&q={q}",
            "https://x.example/a|b?q={q}",
            "https://x.example/?q={q}&s=^x",
            "https://x.example/{lang}/search?q={q}",
            "https://bücher.example/suche?q={q}",
        )
        for (t in templates) {
            assertNull(t, SearchSites.templateProblem(t))
            val url = SearchSite("S", t).url("a b")!!
            assertEquals(url, "http", java.net.URI(url).scheme.take(4))
            assertTrue(url, "a%20b" in url)
        }
        assertEquals("https://x.example/?f%5B%5D=1&q=a%20b", SearchSite("S", templates[0]).url("a b"))
        assertEquals("https://x.example/a%7Cb?q=z", SearchSite("S", templates[1]).url("z"))
        assertEquals("https://x.example/%7Blang%7D/search?q=z", SearchSite("S", templates[3]).url("z"))
        assertEquals("https://xn--bcher-kva.example/suche?q=z", SearchSite("S", templates[4]).url("z"))
        assertEquals("xn--bcher-kva.example", SearchSite("S", templates[4]).host)
        assertEquals("leagueofcomicgeeks.com", SearchSites.PRESETS.all[0].host)
    }

    @Test
    fun theQueryNeverChangesTheHost() {
        // {q} must follow the host; a `\` before the path would end the host in a browser.
        assertEquals(Problem.NOT_WEB, SearchSites.templateProblem("https://{q}.example/"))
        assertEquals(Problem.NOT_WEB, SearchSites.templateProblem("https://x.example:{q}/"))
        assertEquals(Problem.NO_QUERY, SearchSites.templateProblem("https://{q}@x.example/"))
        assertEquals(Problem.NOT_WEB, SearchSites.templateProblem("https://evil.example\\@x.example/?q={q}"))
        assertNull(SearchSite("S", "https://{q}.example/").url("evil.example"))
        assertNull(SearchSite("S", "https://{q}.example/").origin)
        assertNull(SearchSite("S", "javascript:alert({q})").url("x"))
        for (t in listOf("https://x.example/{q}", "https://x.example/?q={q}", "https://x.example/#{q}")) {
            for (q in listOf("@evil.example/", "//evil.example", "\\\\evil.example", "a#b@c", "x?y=1&z", "../..", "%2F@e", "e。example:1@")) {
                val url = SearchSite("S", t).url(q)!!
                assertEquals("$t $q $url", "x.example", java.net.URI(url).host)
                assertEquals("$t $q", "x.example", android.net.Uri.parse(url).host)
            }
        }
    }

    @Test
    fun aUserNameBeforeTheHostIsRefused() {
        // The familiar name before `@` is not the host searched.
        for (t in listOf("https://www.comics.org@evil.example/?q={q}", "https://u:p@x.example/{q}", "https://@x.example/{q}")) {
            assertEquals(t, Problem.USER_INFO, SearchSites.templateProblem(t))
            assertNull(t, SearchSite("S", t).url("x"))
            assertNull(t, SearchSite("S", t).origin)
            assertFalse(t, SearchSite("S", t).usable)
        }
        // An `@` after the host is part of the path or query.
        assertNull(SearchSites.templateProblem("https://x.example/@zorp?q={q}"))
        assertNull(SearchSites.templateProblem("https://x.example/?q={q}&by=a@b"))
    }

    @Test
    fun aHostIdnWouldMapToAnotherIsRefused() {
        for (t in listOf("https://straße.example/?q={q}", "https://a\u200Db.example/?q={q}", "https://αας.example/{q}")) {
            assertEquals(t, Problem.NOT_WEB, SearchSites.templateProblem(t))
            assertNull(t, SearchSite("S", t).url("x"))
            assertNull(t, SearchSite("S", t).origin)
        }
    }

    @Test
    fun aNameMustBeGivenAndUnlikeTheOthers() {
        val sites = SearchSites(listOf(a, b))
        assertEquals(Problem.NO_NAME, sites.problem("  ", a.template))
        assertEquals(Problem.SAME_NAME, sites.problem(" a ", c.template))
        // A site keeps its own name when edited.
        assertNull(sites.problem("A", c.template, index = 0))
        assertEquals(Problem.SAME_NAME, sites.problem("A", c.template, index = 1))
        assertEquals(Problem.NO_QUERY, sites.problem("C", "https://c.example/"))
        assertNull(sites.problem("C", c.template))
    }

    @Test
    fun theUrlHoldsTheQueryEncoded() {
        assertEquals("https://a.example/?q=Zorp%20%231%20%26%20%C3%A9t%C3%A9%2Bx", a.url(" Zorp #1 & été+x "))
        assertEquals("https://b.example/find/a%2Fb", b.url("a/b"))
        assertEquals("http://c.example/s?k=x&x=1", c.url("x"))
        assertEquals("https://d.example/x%3F", SearchSite("D", "https://d.example/{q}").url("x?"))
    }

    @Test
    fun enabledSitesKeepTheirOrderAndDisabledOnesStayListed() {
        val sites = SearchSites(listOf(a, b, c))
        assertEquals(listOf(a, c), sites.enabled)
        assertEquals(c, sites.enabled("c"))
        assertNull(sites.enabled("B"))
        val on = sites.withEnabled(1, true)
        assertEquals(listOf("A", "B", "C"), on.enabled.map { it.name })
        assertEquals(listOf("A", "B", "C"), sites.withEnabled(0, false).all.map { it.name })
    }

    @Test
    fun sitesAreAddedEditedRemovedAndMoved() {
        val sites = SearchSites(listOf(a, b))
        assertEquals(listOf(a, b, c), sites.added(c).all)
        assertEquals(listOf(c, b), sites.replaced(0, c).all)
        assertEquals(listOf(b), sites.removed(0).all)
        val three = SearchSites(listOf(a, b, c))
        assertEquals(listOf(c, a, b), three.moved(2, 0).all)
        assertEquals(listOf(b, c, a), three.moved(0, 2).all)
        assertSame(three, three.moved(1, 1))
        assertSame(three, three.moved(0, 3))
    }

    @Test
    fun theSeriesOnlyMarkFollowsItsSite() {
        val s = SearchSite("S", "https://s.example/{q}", seriesOnly = true)
        val sites = SearchSites(listOf(a, s, b))
        assertEquals(listOf(s, a, b), sites.moved(1, 0).all)
        assertEquals(s.copy(enabled = false), sites.withEnabled(1, false).all[1])
        assertTrue(sites.enabled("s")!!.seriesOnly)
        Prefs(context).searchSites = sites
        assertEquals(sites, Prefs(context).searchSites)
        val json = """[{"name":"A","url":"https://a.example/?q={q}"},{"name":"S","url":"https://s.example/{q}","series":"yes"}]"""
        assertEquals("off unless stored as on", listOf(false, false), SearchSites.decode(json).all.map { it.seriesOnly })
    }

    @Test
    fun aResetBringsThePresetsMarksBack() {
        val prefs = Prefs(context)
        prefs.searchSites = SearchSites(prefs.searchSites.all.map { it.copy(seriesOnly = !it.seriesOnly) })
        assertFalse(prefs.searchSites.enabled("AniList")!!.seriesOnly)
        prefs.reset()
        assertEquals(SearchSites.PRESETS, prefs.searchSites)
    }

    @Test
    fun storedSitesRoundTripAndEmptyStaysEmpty() {
        val prefs = Prefs(context)
        val sites = SearchSites(listOf(c, b))
        prefs.searchSites = sites
        assertEquals(sites, Prefs(context).searchSites)
        prefs.searchSites = SearchSites(emptyList())
        assertEquals(emptyList<SearchSite>(), Prefs(context).searchSites.all)
    }

    @Test
    fun decodingDropsNamelessSitesKeepsUnusableOnesUnofferedAndFallsBackToPresetsOnGarbage() {
        val json = """[{"name":"A","url":"https://a.example/?q={q}"},{"name":"X","url":"https://{q}.example/"},{"name":"a","url":"https://z.example/{q}"},""" +
            """{"url":"https://y.example/{q}"},3,{"name":" ","url":"https://w.example/{q}"},{"name":"B","url":"https://b.example/find/{q}","on":false}]"""
        val x = SearchSite("X", "https://{q}.example/")
        val sites = SearchSites.decode(json)
        assertEquals(listOf(a, x, b), sites.all)
        assertEquals(listOf(a), sites.enabled)
        assertNull(sites.enabled("X"))
        assertEquals(listOf("A", "B"), sites.withEnabled(2, true).enabled.map { it.name })
        assertEquals(SearchSites.PRESETS, SearchSites.decode("not json"))
        assertEquals(SearchSites.PRESETS, SearchSites.decode(null))
    }

    @Test
    fun aBackupCarriesTheSites() {
        val sites = SearchSites(listOf(b, a.copy(seriesOnly = true), c))
        Prefs(context).searchSites = sites
        val json = Backup.export(context, withPasswords = false, deviceId = null)
        setUp()
        assertEquals(SearchSites.PRESETS, Prefs(context).searchSites)
        assertTrue(Backup.import(context, json, deviceId = null))
        assertEquals(sites, Prefs(context).searchSites)
    }
}
