package minty.emanata.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Web addresses read as browsers read them, and written back as valid URIs. */
class WebUrlTest {

    @Test
    fun readsSchemeHostPortAndTheRest() {
        assertEquals(WebUrl("https", null, "x.example", null, "/a?b=1#c"), WebUrl.parse(" HTTPS://X.Example/a?b=1#c "))
        assertEquals(WebUrl("http", null, "x.example", 8080, ""), WebUrl.parse("http://x.example:8080"))
        assertEquals(WebUrl("http", "u:p", "x.example", null, "/"), WebUrl.parse("http://u:p@x.example/"))
        assertEquals(WebUrl("http", null, "[::1]", 81, "/"), WebUrl.parse("http://[::1]:81/"))
        assertEquals("x.example", WebUrl.parse("http://x.example:/")!!.host)
    }

    @Test
    fun refusesWhatIsNoWebAddress() {
        for (bad in listOf(
            "ftp://x.example/", "x.example/", "mailto:a@x.example", "https://", "https:///a", "https://x .example/",
            "https://x.example:0/", "https://x.example:65536/", "https://x.example:8o/", "https://[::1/", "https://[::1]x/",
            "https://a..example/", "https://x{q}.example/", "https://x.example\\@y.example/", "https://x.example\\a"
        )) assertNull(bad, WebUrl.parse(bad))
    }

    @Test
    fun anIdnHostBecomesPunycode() {
        assertEquals("xn--bcher-kva.example", WebUrl.asciiHost("Bücher.example"))
        assertEquals("x.example", WebUrl.asciiHost("x.example."))
        assertEquals("xn--bcher-kva.example", WebUrl.asciiHost("BÜCHER.example."))
        assertEquals("xn--fiq228c.example", WebUrl.asciiHost("中文.example"))
    }

    @Test
    fun aHostIdnWouldMapToAnotherIsRefused() {
        // IDNA2003 maps these where browsers keep or refuse them: ß→ss, ς→σ, joiners dropped, ⒈→"1." (a new label), full width.
        for (bad in listOf("faß.example", "straße.example", "αας.example", "a\u200Db.example", "a\u200Cb.example", "a⒈example", "ｘ.example")) {
            assertNull(bad, WebUrl.asciiHost(bad))
            assertNull(bad, WebUrl.parse("https://$bad/?q={q}"))
        }
        // Letters newer than Unicode 3.2 (U+2C00, U+A640, U+1C90): IDNA2003 leaves their case unmapped, so they would name another host.
        for (bad in listOf("Ⰰ.example", "Ꙁ.example", "Ა.example")) {
            assertNull(bad, WebUrl.asciiHost(bad))
            assertNull(bad, WebUrl.parse("https://$bad/?q={q}"))
        }
        // Typed in Punycode, the host is the one typed.
        assertEquals("xn--strae-oqa.example", WebUrl.asciiHost("xn--strae-oqa.example"))
    }

    @Test
    fun encodingEscapesOnlyWhatAUriCannotHold() {
        fun enc(url: String) = WebUrl.parse(url)!!.encoded()
        assertEquals("https://x.example/a-._~!\$&'()*+,;=:@/?q=1", enc("https://x.example/a-._~!\$&'()*+,;=:@/?q=1"))
        assertEquals("https://x.example/%5B%5D%7C%5E%20%22%3C%3E%5C%60", enc("https://x.example/[]|^ \"<>\\`"))
        assertEquals("https://x.example/?q=%C3%A9%F0%9F%98%80", enc("https://x.example/?q=é😀"))
        assertEquals("https://x.example/?q=%41%25%41%25", enc("https://x.example/?q=%41%%41%"))
        assertEquals("https://x.example/a#b%23c", enc("https://x.example/a#b#c"))
        assertEquals("https://u%20v@x.example:8/", enc("https://u v@x.example:8/"))
    }
}
