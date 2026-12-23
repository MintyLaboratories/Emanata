package minty.emanata.catalog

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Addresses with variables, as catalogs write them for searches and pages. */
class UriTemplateTest {
    private fun fill(template: String, vararg values: Pair<String, String>) = UriTemplate.fill(template, mapOf(*values))

    @Test
    fun variablesAreFilledAndOthersLeftOut() {
        assertEquals("/s?q=red%20moon&p=1&l=", fill("/s?q={searchTerms}&p={startPage?}&l={language?}", "searchTerms" to "red moon", "startPage" to "1"))
        assertEquals("/search?query=a%26b%3D%22c%22", fill("/search{?query}", "query" to "a&b=\"c\""))
        assertEquals("/search?query=x", fill("/search{?title,query,author}", "query" to "x"))
        assertEquals("/search?a=1&query=x", fill("/search?a=1{&query}", "query" to "x"))
        assertEquals("a query already begun", "/search?a=1&query=x", fill("/search?a=1{?query}", "query" to "x"))
        assertEquals("/search", fill("/search{?title}", "query" to "x"))
        assertEquals("/%C3%A9t%C3%A9", fill("/{query}", "query" to "été"))
        assertEquals("/{unclosed", fill("/{unclosed", "unclosed" to "x"))
    }

    @Test
    fun aRelativeTemplateKeepsItsBraces() {
        val base = "https://books.example:8443/opds/feed?key=1".toHttpUrl()
        assertEquals("https://books.example:8443/opds/p/{pageNumber}?w={maxWidth}", UriTemplate.resolve(base, "p/{pageNumber}?w={maxWidth}"))
        assertEquals("https://books.example:8443/p?n={pageNumber}", UriTemplate.resolve(base, "/p?n=%7BpageNumber%7d"))
        assertEquals("https://other.example/zq/{pageNumber}", UriTemplate.resolve(base, "https://other.example/zq/{pageNumber}"))
        assertEquals("https://books.example:8443/s{?query}", UriTemplate.resolve(base, "/s{?query}"))
        assertNull(UriTemplate.resolve(base, "ftp://x.example/{pageNumber}"))
        val many = (0..11).joinToString("/") { "{v$it}" }
        assertEquals("https://books.example:8443/$many", UriTemplate.resolve(base, "/$many"))
    }

    @Test
    fun onlyTheVariablesNamedStay() {
        assertEquals("/p/{pageNumber}?w={maxWidth}&x=", UriTemplate.only("/p/{pageNumber}?w={maxWidth}&x={other}{?more}", setOf("pageNumber", "maxWidth")))
    }
}
