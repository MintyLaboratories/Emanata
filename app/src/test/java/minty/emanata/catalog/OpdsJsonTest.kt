package minty.emanata.catalog

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.io.InputStream

/** OPDS 2.0 feeds, publications and manifests as servers write them, and with fields no reader expects. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class OpdsJsonTest {
    private fun read(text: String) = OpdsJson.read(text.byteInputStream())

    private fun only(publication: String) = read("""{"metadata":{"title":"F"},"publications":[$publication]}""").sections.single().entries.single()

    @Test
    fun aFeedIsReadWithItsNavigationPublicationsAndGroups() {
        val feed = read(
            """{"metadata":{"title":"Books","numberOfItems":321,"itemsPerPage":20},
            "links":[{"rel":"self","href":"/v2","type":"application/opds+json"},{"rel":["search"],"href":"/v2/search{?query}","type":"application/opds+json","templated":true},{"rel":"next","href":"/v2?page=2"}],
            "publications":[{"metadata":{"@type":"http://schema.org/Book","title":"One","identifier":"urn:1","modified":"2026-01-10T10:01:11Z","numberOfPages":24,"belongsTo":{"series":{"name":"Red","position":1}}},
              "links":[{"rel":"http://opds-spec.org/acquisition","href":"/f/1.cbz","type":"Application/ZIP","size":1234}],
              "images":[{"href":"/c/large.jpg","type":"image/jpeg","width":1200},{"href":"/c/cell.jpg","width":300},{"href":"/c/tiny.jpg","width":64}]}],
            "navigation":[{"title":"All","href":"/v2/all","type":"application/opds+json","properties":{"numberOfItems":12}},{"title":"New","href":"/v2/new"}],
            "groups":[{"metadata":{"title":"Latest"},"links":[{"rel":"self","href":"/v2/latest"}],"publications":[{"metadata":{"title":"Two"},"links":[{"rel":"self","href":"/p/2"}]}]}],
            "facets":[{"metadata":{"title":"Sort"},"links":[{"title":"By name","href":"/v2?s=a","rel":"self"},{"title":"Newest","href":"/v2?s=b","properties":{"numberOfItems":3}}]}]}"""
        )
        assertEquals("Books" to 321L, feed.title to feed.total)
        assertFalse(feed.single)
        assertEquals(listOf("/v2", "/v2/search{?query}", "/v2?page=2", "/v2?s=a", "/v2?s=b"), feed.links.map { it.href })
        assertTrue(feed.links[1].templated && feed.links[1].isRel("search"))
        assertEquals(OpdsLink("/v2?s=b", listOf(Opds.FACET), "", "Newest", count = 3, group = "Sort"), feed.links[4])
        assertTrue(feed.links[3].active)
        val (top, latest) = feed.sections
        assertEquals("places first", listOf("All", "New", "One"), top.entries.map { it.title })
        assertEquals(listOf(12, -1), top.entries.take(2).map { it.links.single().count })
        assertTrue(top.entries[1].links.single().let { it.isCatalog && it.isRel("subsection") })
        val one = top.entries[2]
        assertEquals(OpdsEntry("urn:1", "One", 1768039271000L, one.links, pageCount = 24, series = "Red"), one)
        assertEquals("application/zip" to 1234L, one.links[0].let { it.type to it.length })
        assertEquals("the image of a cell's size", "/c/cell.jpg", one.links.single { it.isRel(Opds.THUMBNAIL) }.href)
        assertEquals("Latest" to "/v2/latest", latest.title to latest.links.single().href)
        assertEquals("its own link stands for an identifier", "/p/2", latest.entries.single().id)
    }

    @Test
    fun aPublicationOnItsOwnIsReadToo() {
        val feed = read("""{"metadata":{"title":{"fr":"Un","en":"One"},"belongsTo":{"series":["Red"]}},"links":[{"rel":"http://opds-spec.org/acquisition/open-access","href":"1.pdf","type":"application/pdf"}],"images":[{"href":"c.jpg"}]}""")
        assertTrue(feed.single)
        assertEquals("Un" to "Red", feed.sections.single().entries.single().let { it.title to it.series })
    }

    @Test
    fun wrongFieldsAreLeftOutAndNotTheFeed() {
        val feed = read(
            """{"metadata":null,"links":"none","groups":{"a":1},"facets":[null,3,{"metadata":[],"links":[{"title":"x"}]}],
            "navigation":[null,"x",{"title":"No address"},{"title":7,"href":"/seven","rel":{"x":1},"properties":"many"},[{"href":"/inner"}],{"title":null,"href":["/list","/more"]}],
            "publications":[{"metadata":"One"},{"links":[{"href":null},{"href":"/f","rel":[["deep"],"http://opds-spec.org/acquisition",null],"type":5}],"images":{},"metadata":{"title":[],"numberOfPages":"many","modified":12,"belongsTo":"x"}},17]}"""
        )
        assertNull(feed.title)
        assertEquals(-1L, feed.total)
        assertEquals(listOf("7", "", "", ""), feed.sections.single().entries.map { it.title })
        assertEquals(listOf("/seven", "/list"), feed.sections.single().entries.take(2).map { it.links.single().href })
        val book = feed.sections.single().entries[3]
        assertEquals(listOf("http://opds-spec.org/acquisition") to "5", book.links.single().let { it.rels to it.type })
        assertEquals(-1 to 0L, book.pageCount to book.updated)
    }

    @Test
    fun whatIsNoFeedOrBrokenFails() {
        for (text in listOf("{}", "[]", """{"status":401,"error":"Unauthorized"}""")) assertThrows(text, NotOpds::class.java) { read(text) }
        for (text in listOf("", "{", """{"links":[""", """{"links":[}""", """{"links":[]""", """{'links':[]}""")) {
            assertFalse(text, assertThrows(text, IOException::class.java) { read(text) } is NotOpds)
        }
        val gone = IOException("gone")
        assertEquals(gone, assertThrows(IOException::class.java) { OpdsJson.read(object : InputStream() { override fun read(): Int = throw gone }) })
    }

    @Test
    fun aFeedIsKeptUpToItsBounds() {
        val nav = List(3_000) { """{"title":"n","href":"/$it"}""" }.joinToString(",")
        val many = read("""{"navigation":[$nav],"groups":[{"navigation":[$nav]}],"links":[$nav]}""")
        assertEquals(Opds.MAX_ENTRIES, many.sections.sumOf { it.entries.size })
        assertEquals(Opds.MAX_LINKS, many.links.size)
        val long = only("""{"metadata":{"title":"${"t".repeat(100_000)}"},"links":[{"href":"/${"x".repeat(5000)}","rel":"a"}]}""")
        assertEquals(Opds.MAX_TEXT to 0, long.title.length to long.links.size)
        // Whatever nests, where a field was expected or not.
        val deep = "[".repeat(10_000) + "]".repeat(10_000)
        val objects = """{"a":""".repeat(10_000) + "1" + "}".repeat(10_000)
        for (nested in listOf(deep, objects)) {
            assertEquals("One", only("""{"x":$nested,"metadata":{"belongsTo":{"series":$nested},"y":$nested,"title":"One"},"links":$nested,"images":[$nested]}""").title)
        }
    }

    @Test
    fun aManifestGivesABooksPages() {
        fun pages(order: String) = OpdsJson.pages("""{"@context":"x","metadata":{"title":"One"},"links":[{"rel":"self","href":"m"}],"readingOrder":$order,"resources":[{"href":"c.css","type":"text/css"}]}""".byteInputStream()).map { it.href }
        assertEquals(listOf("1.jpg", "2.webp"), pages("""[{"href":"1.jpg","type":"image/jpeg","width":100,"height":150,"alternate":[{"href":"1.png","type":"image/png"}]},{"href":"2.webp","type":"image/webp"}]"""))
        for (other in listOf(
            """[{"href":"1.jpg","type":"image/jpeg"},{"href":"2.html","type":"text/html"}]""", """[{"href":"1.mp3","type":"audio/mpeg"}]""", """[{"href":"1.svg","type":"image/svg+xml"}]""",
            """[{"href":"1.jpg"}]""", """[{"href":"{n}.jpg","type":"image/jpeg","templated":true}]""", "[]", "null"
        )) assertEquals(other, emptyList<String>(), pages(other))
        assertEquals(10_000, pages("[" + List(100_000) { """{"href":"$it","type":"image/png"}""" }.joinToString(",") + "]").size)
    }

    @Test
    fun aGeneralManifestCountsWhereThePublicationIsAComic() {
        val link = """"links":[{"rel":"self","href":"/m","type":"application/webpub+json"}]"""
        assertEquals(Opds.DIVINA, only("""{"metadata":{"title":"One","conformsTo":"https://readium.org/webpub-manifest/profiles/divina"},$link}""").links.single().type)
        assertEquals("application/webpub+json", only("""{"metadata":{"title":"One","conformsTo":["https://readium.org/webpub-manifest/profiles/epub"]},$link}""").links.single().type)
    }
}
