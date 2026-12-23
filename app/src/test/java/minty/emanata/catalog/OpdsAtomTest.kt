package minty.emanata.catalog

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.io.InputStream

/** OPDS 1.2 feeds as servers write them, and what no feed may do. */
class OpdsAtomTest {
    private fun read(text: String) = OpdsAtom.read(text.byteInputStream())

    private fun feed(inside: String, more: String = "") = """<?xml version="1.0" encoding="UTF-8"?>
        <feed xmlns="http://www.w3.org/2005/Atom" xmlns:opds="http://opds-spec.org/2010/catalog" xmlns:thr="http://purl.org/syndication/thread/1.0"
          xmlns:opensearch="http://a9.com/-/spec/opensearch/1.1/" xmlns:pse="http://vaemendis.net/opds-pse/ns" xmlns:dcterms="http://purl.org/dc/terms/" $more>
          <id>urn:uuid:1</id><title> Shelf  </title><updated>2026-01-10T10:01:11Z</updated>$inside</feed>"""

    private fun only(inside: String) = read(feed(inside)).sections.single().entries.single()

    @Test
    fun aNavigationFeedIsReadWithItsLinksAndFacets() {
        val feed = read(
            feed(
                """<link rel="self" href="/opds" type="application/atom+xml;profile=opds-catalog;kind=navigation"/>
                <link rel="search" type="application/opensearchdescription+xml" href="search.xml"/>
                <link rel="http://opds-spec.org/facet" href="/s?sort=a" title="By author" opds:facetGroup="Sort" opds:activeFacet="true" thr:count="12"/>
                <opensearch:totalResults>321</opensearch:totalResults>
                <entry><title>All <b xmlns="http://www.w3.org/1999/xhtml">series</b></title><id>all</id><updated>2026-01-10T10:01:11+02:00</updated>
                  <content type="text">Browse</content><link rel="subsection" href="series" type="application/atom+xml;profile=opds-catalog;kind=acquisition"/></entry>"""
            )
        )
        assertEquals("Shelf", feed.title)
        assertEquals(321L, feed.total)
        assertFalse(feed.single)
        assertEquals(listOf("self", "search", Opds.FACET), feed.links.map { it.rels.single() })
        assertEquals(OpdsLink("/s?sort=a", listOf(Opds.FACET), "", "By author", count = 12, group = "Sort", active = true), feed.links[2])
        val entry = feed.sections.single().entries.single()
        assertEquals(Triple("All series", "all", 1768032071000L), Triple(entry.title, entry.id, entry.updated))
        assertEquals("series", entry.links.single().href)
        assertTrue(entry.links.single().isCatalog)
    }

    @Test
    fun aBookIsReadWithItsFilesAndPages() {
        val entry = only(
            """<entry><title>One</title><id>urn:one</id><updated>2026-01-10T10:01:11</updated>
              <author><name>Ann</name><id>urn:ann</id></author>
              <source><title>Elsewhere</title><link href="/no" rel="http://opds-spec.org/acquisition"/></source>
              <link rel="http://opds-spec.org/acquisition" type="Application/ZIP" href="/f/1.cbz" length="1234"/>
              <link rel="http://vaemendis.net/opds-pse/stream" type="image/jpeg" href="/p/{pageNumber}?w={maxWidth}" pse:count="24" pse:lastRead="3"/>
              <link rel="alternate http://opds-spec.org/image" type="image/png" href="/c.png"/></entry>"""
        )
        assertEquals("urn:one" to 1768039271000L, entry.id to entry.updated)
        assertEquals(3, entry.links.size)
        assertEquals("application/zip" to 1234L, entry.links[0].let { it.type to it.length })
        assertEquals(24, entry.links[1].count)
        assertTrue(entry.links[1].templated && entry.links[1].isRel(Opds.STREAM))
        assertTrue(entry.links[2].isRel(Opds.IMAGE))
    }

    @Test
    fun anEntryOnItsOwnIsReadToo() {
        val feed = read("""<entry xmlns="http://www.w3.org/2005/Atom" xml:base="https://books.example/x/"><title>One</title><id>1</id><link rel="http://opds-spec.org/acquisition" type="application/pdf" href="1.pdf"/></entry>""")
        assertTrue(feed.single)
        assertEquals("https://books.example/x/", feed.base)
        assertEquals("One", feed.sections.single().entries.single().title)
    }

    @Test
    fun whatIsNoFeedSaysSo() {
        for (text in listOf(
            "<!DOCTYPE html><html><head><title>Sign in</title></head></html>", "<html xmlns=\"http://www.w3.org/1999/xhtml\"></html>", "<rss><channel/></rss>", "<feed><title>no namespace</title></feed>", "nothing", ""
        )) assertThrows(text, NotOpds::class.java) { read(text) }
    }

    @Test
    fun aDocumentTypeIsRefusedBeforeItsEntitiesExpand() {
        val bomb = "<!DOCTYPE f [<!ENTITY a \"aaaaaaaaaa\">" + (1..9).joinToString("") { "<!ENTITY ${'a' + it} \"${"&${'a' + it - 1};".repeat(10)}\">" } + "]>"
        assertThrows(IOException::class.java) { read(feed("<entry><title>&j;</title></entry>").replaceFirst("<feed", "$bomb<feed")) }
        assertThrows(IOException::class.java) { read(feed("").replaceFirst("<feed", "<!DOCTYPE f SYSTEM \"https://evil.example/x.dtd\"><feed")) }
    }

    @Test
    fun aBrokenFeedFailsWithoutBeingTakenForAWebPage() {
        for (text in listOf(feed("<entry><title>One</entry>"), feed("").dropLast(8), feed("<nope:x/>"))) {
            val error = assertThrows(IOException::class.java) { read(text) }
            assertFalse(error is NotOpds)
        }
    }

    @Test
    fun aFailureOfTheNetworkIsToldAsItIs() {
        val gone = IOException("gone")
        val text = feed("<entry><title>One</title></entry>").toByteArray()
        val input = object : InputStream() {
            var at = 0
            override fun read(): Int = if (at < 200) text[at++].toInt() else throw gone
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                b[off] = read().toByte()
                return 1
            }
        }
        assertEquals(gone, assertThrows(IOException::class.java) { OpdsAtom.read(input) })
    }

    @Test
    fun aFeedIsKeptUpToItsBounds() {
        val many = read(feed("<entry><title>e</title></entry>".repeat(100_000)))
        assertEquals(Opds.MAX_ENTRIES, many.sections.single().entries.size)
        val long = only("<entry><title>${"t".repeat(100_000)}</title>${"<link href=\"/x\" rel=\"y\"/>".repeat(5000)}<link href=\"/${"x".repeat(5000)}\"/></entry>")
        assertEquals(Opds.MAX_TEXT, long.title.length)
        assertEquals(Opds.MAX_LINKS, long.links.size)
        assertEquals(0, only("<entry><title>e</title><link href=\"/${"x".repeat(5000)}\"/><link href=\" \"/><link/></entry>").links.size)
        fun nested(depth: Int) = "<entry>${"<x>".repeat(depth)}${"</x>".repeat(depth)}<title>One</title></entry>"
        assertEquals("One", only(nested(50)).title)
        // However deep, it is read or refused: parsers differ.
        runCatching { only(nested(20_000)) }.onSuccess { assertEquals("One", it.title) }.onFailure { assertTrue("$it", it is IOException) }
    }

    @Test
    fun wrongNumbersAndTimesAreNotTold() {
        val entry = only("""<entry><title>One</title><updated>yesterday</updated><link href="/a" pse:count="many" length="-5"/><link href="/b" pse:count="99999999999"/></entry>""")
        assertEquals(0L, entry.updated)
        assertNull(entry.id)
        assertEquals(listOf(-1 to -1L, -1 to -1L), entry.links.map { it.count to it.length })
        assertEquals(-1L, read(feed("<opensearch:totalResults>lots</opensearch:totalResults>")).total)
    }

    @Test
    fun aSearchDescriptionGivesItsFeedTemplate() {
        fun template(urls: String) = OpdsAtom.searchTemplate("<OpenSearchDescription xmlns=\"http://a9.com/-/spec/opensearch/1.1/\"><ShortName>S</ShortName>$urls</OpenSearchDescription>".byteInputStream())
        assertEquals("/s?q={searchTerms}", template("<Url type=\"text/html\" template=\"/web?q={searchTerms}\"/><Url type=\"application/atom+xml\" template=\"/s?q={searchTerms}\"/>"))
        assertEquals("/o?q={searchTerms}", template("<Url type=\"application/atom+xml\" template=\"/s\"/><Url type=\"application/atom+xml;profile=opds-catalog\" template=\"/o?q={searchTerms}\"/>"))
        assertNull(template("<Url type=\"text/html\" template=\"/web?q={searchTerms}\"/>"))
    }
}
