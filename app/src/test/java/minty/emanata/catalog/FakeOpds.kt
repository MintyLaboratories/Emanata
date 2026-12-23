package minty.emanata.catalog

import minty.emanata.net.FakeWeb
import minty.emanata.net.OpdsAddress
import minty.emanata.reader.Fixtures
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
import kotlin.random.Random

/** An OPDS 1.2 server on `books.example` of [web], its feeds below [root], in the shapes real ones answer with. Its books are made up. */
class FakeOpds(private val web: FakeWeb, val root: String = "/opds", private val host: String = "books.example") {
    /** The first feed's address, as a user enters it. */
    val address: OpdsAddress = (OpdsAddress.parse(web.https(host, root).toString()) as OpdsAddress.Parsed.Valid).address

    fun catalog(user: String = "", password: String = "", at: OpdsAddress = address) = OpdsCatalog("Books", at.url!!, user, password, at.secrets, web.client)

    /** Serves at [path] below [root] a feed called [title] of [entries]; [links] are its own besides the start and the search. */
    fun feed(path: String, title: String, vararg entries: String, links: String = "", total: Int? = null, search: Boolean = true) =
        web.text(host, root + path, document(title, entries.joinToString("\n"), links + if (search) searchLink() else "", total), ATOM)

    fun document(title: String, entries: String, links: String = "", total: Int? = null) = """<?xml version="1.0" encoding="UTF-8"?>
        <feed xmlns="http://www.w3.org/2005/Atom" xmlns:opds="http://opds-spec.org/2010/catalog" xmlns:pse="http://vaemendis.net/opds-pse/ns"
          xmlns:opensearch="http://a9.com/-/spec/opensearch/1.1/" xmlns:thr="http://purl.org/syndication/thread/1.0">
        <id>urn:feed:$title</id><title>$title</title><updated>2026-01-10T10:01:11Z</updated><author><name>Books</name></author>
        <link rel="start" href="$root" type="$ATOM"/>$links
        ${total?.let { "<opensearch:totalResults>$it</opensearch:totalResults>" }.orEmpty()}$entries</feed>"""

    private fun searchLink() = """<link rel="search" type="application/opensearchdescription+xml" href="$root/search.xml"/>"""

    /** The description of the search, answering at [template]. */
    fun search(template: String = "$root/find?q={searchTerms}") = web.text(
        host, "$root/search.xml",
        """<OpenSearchDescription xmlns="http://a9.com/-/spec/opensearch/1.1/"><ShortName>S</ShortName><Url type="application/atom+xml" template="${escaped(template)}"/></OpenSearchDescription>""",
        "application/opensearchdescription+xml"
    )

    /** An entry leading to [href], by default the feed at [path] below [root]. */
    fun place(title: String, path: String, rel: String = "subsection", more: String = "", href: String = root + path) =
        """<entry><title>$title</title><id>urn:place:$title</id><updated>2026-01-10T10:01:11Z</updated><content type="text">Browse</content>
        <link rel="$rel" type="$ATOM" href="${escaped(href)}"/>$more</entry>"""

    /** A book's entry: [id] and [title], with [links]. */
    fun book(id: String, title: String, vararg links: String, updated: String = "2026-01-10T10:01:11Z") =
        """<entry><title>$title</title><id>$id</id><updated>$updated</updated><author><name>Ann</name></author>${links.joinToString("")}
        <link rel="http://opds-spec.org/image" type="image/jpeg" href="$root/cover/$id"/></entry>"""

    fun file(href: String, type: String = "application/zip", rel: String = Opds.ACQUISITION, length: Long? = null) =
        """<link rel="$rel" type="$type" href="${escaped(href)}"${length?.let { " length=\"$it\"" }.orEmpty()}/>"""

    fun stream(href: String, count: Any? = 4, type: String = "image/jpeg") =
        """<link rel="${Opds.STREAM}" type="$type" href="${escaped(href)}"${count?.let { " pse:count=\"$it\"" }.orEmpty()}/>"""

    private fun escaped(text: String) = text.replace("&", "&amp;")

    /** Serves [count] pages at `<path>/<n>`, from 0; page `i` is [image]`(from + i)`. */
    fun pages(path: String, count: Int = 4, from: Int = 0) =
        repeat(count) { i -> web.on(host, "$path/$i") { MockResponse().setHeader("Content-Type", "image/jpeg").setBody(Buffer().write(image(from + i))) } }

    companion object {
        const val ATOM = "application/atom+xml;profile=opds-catalog;kind=navigation"

        /** The bytes of page [i]: a JPEG's first ones, and some of its own. */
        fun image(i: Int, bytes: Int = 100_000) = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), i.toByte()) + Random(i).nextBytes(bytes)

        /** A ZIP of [count] pages, page `i` being [image]`(from + i)`. */
        fun zip(count: Int = 4, from: Int = 0) = Fixtures.zipBytes(*Array(count) { Fixtures.entry("p%02d.jpg".format(it), image(from + it)) })
    }
}
