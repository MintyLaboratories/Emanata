package minty.emanata.meta

import minty.emanata.data.ReadingDirection
import minty.emanata.meta.BookMetadata.Direction
import minty.emanata.meta.BookMetadata.From
import minty.emanata.meta.ComicInfoWriter.OutputPage
import minty.emanata.net.DavXml
import minty.emanata.reader.ComicInfo
import minty.emanata.testing.SaxMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler
import java.io.StringReader
import javax.xml.parsers.SAXParserFactory

/** The app's XML readers with each kind of SAX parser: the JDK's defaults, Android's, and one always checking namespaces. */
@RunWith(Parameterized::class)
class SaxModesTest(private val mode: SaxMode) {
    private val data = EmanataData(
        pages = 0x0123456789abcdefL,
        direction = Direction(ReadingDirection.RTL, From.BOOK),
        cover = "003.jpg",
        alone = setOf("001.jpg"),
        pairs = listOf("003.jpg" to "004.jpg"),
        sizes = mapOf("001.jpg" to 100L, "003.jpg" to 300L, "004.jpg" to 400L)
    )

    private fun parse(xml: String): ComicInfo = mode.use { ComicInfo.parse(xml) }

    @Test
    fun theEmbeddedElementReadsBack() {
        val info = parse("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<ComicInfo>\n  <Series>S</Series>\n  ${data.xml()}\n</ComicInfo>\n")
        assertEquals(data, info.emanata)
        assertEquals("S", info.series)
    }

    @Test
    fun theElementIsFoundByItsNamespaceAlone() {
        val rebound = data.xml().replace(" xmlns:em=\"urn:emanata:meta\"", "").replace("em:", "ns0:")
        assertEquals(data, parse("<ComicInfo xmlns:ns0=\"urn:emanata:meta\">$rebound</ComicInfo>").emanata)
        val byDefault = data.xml().replace("em:", "").replace("xmlns:em=", "xmlns=")
        assertEquals(data, parse("<ComicInfo>$byDefault</ComicInfo>").emanata)
        val other = data.xml().replace("urn:emanata:meta", "urn:someone:else")
        assertNull(parse("<ComicInfo>$other</ComicInfo>").emanata)
    }

    @Test
    fun aDeclarationHoldsOnlyInsideItsElement() {
        val shadowed = "<w xmlns:em=\"urn:someone:else\"><em:Emanata v=\"1\" /></w>"
        val own = data.xml().replace(" xmlns:em=\"urn:emanata:meta\"", "")
        assertEquals(data, parse("<ComicInfo xmlns:em=\"urn:emanata:meta\">$shadowed$own</ComicInfo>").emanata)
        // A record's attribute under a prefix is another tool's.
        val foreign = "<em:Emanata xmlns:em=\"urn:emanata:meta\" xmlns:x=\"urn:x\" v=\"1\"><em:Alone x:k=\"a.jpg\" /><x:Alone k=\"b.jpg\" /></em:Emanata>"
        assertEquals(EmanataData(version = 1), parse("<ComicInfo>$foreign</ComicInfo>").emanata)
    }

    @Test
    fun fieldsAndPageAttributesAreNamedAsInTheFile() {
        val info = parse(
            "<ComicInfo xmlns:x=\"urn:x\"><x:Series>theirs</x:Series><Series>S</Series>" +
                "<Pages><x:Page Image=\"7\" /><Page Image=\"0\" x:Mine=\"1\" /></Pages></ComicInfo>"
        )
        assertEquals(listOf("x:Series" to "theirs", "Series" to "S"), info.fields)
        assertEquals("S", info.series)
        assertEquals(listOf(listOf("Image" to "0", "x:Mine" to "1")), info.pages.map { it.attributes })
    }

    private val prefixed = "<c:ComicInfo xmlns:c=\"urn:c\">\n  <c:Series>S</c:Series>\n  <c:Number></c:Number>\n  <c:PageCount>1</c:PageCount>\n" +
        "  <c:Manga>YesAndRightToLeft</c:Manga>\n  <c:Pages>\n    <c:Page Image=\"0\" Type=\"FrontCover\" />\n  </c:Pages>\n</c:ComicInfo>\n"

    @Test
    fun aDocumentWhollyUnderAPrefixReads() {
        val info = parse(prefixed)
        assertEquals(listOf("Series" to "S", "PageCount" to "1", "Manga" to "YesAndRightToLeft"), info.fields)
        assertEquals("S", info.series)
        assertEquals(ComicInfo.Manga.YES_RTL, info.manga)
        assertEquals(1, info.pageCount)
        assertEquals(listOf("FrontCover"), info.pages.map { it.type })
    }

    @Test
    fun splicingADocumentUnderAPrefixReplacesUnderIt() {
        val pages = listOf(OutputPage("1.jpg", 10, source = "1.jpg", sourceIndex = 0), OutputPage("2.jpg", 20))
        val fields = listOf("Number" to "4", "Year" to "2001", "Series" to "other")
        val embed = ComicInfoSplice.Embed(BookMetadata(Direction(ReadingDirection.LTR, From.BOOK)), data)
        val out = String(mode.use { ComicInfoSplice.splice(prefixed.toByteArray(), pages, fields, embed) }!!)
        val info = parse(out)
        assertEquals(listOf("S", "4", 2001, 2), listOf(info.series, info.number, info.year, info.pageCount))
        assertEquals(listOf(0 to "FrontCover", 1 to null), info.pages.map { it.image to it.type })
        assertEquals(data, info.emanata)
        // Each element once, under the document's prefix, the new one at its place.
        val names = Regex("<([\\w:]+)").findAll(out).map { it.groupValues[1] }.toList()
        assertEquals(listOf("c:ComicInfo", "c:Series", "c:Number", "c:Year", "c:PageCount", "c:Manga", "c:Pages", "c:Page", "c:Page"), names.takeWhile { !it.startsWith("em:") })
        // A second time changes nothing.
        assertEquals(out, String(mode.use { ComicInfoSplice.splice(out.toByteArray(), pages, fields, embed) }!!))
    }

    @Test
    fun splicingReplacesTheElementAndKeepsPageDeclarations() {
        val source = "<ComicInfo>\n  <Pages>\n    <Page Image=\"0\" xmlns:y=\"urn:y\" y:Two=\"3\" />\n  </Pages>\n  ${data.xml()}\n</ComicInfo>\n"
        val embed = ComicInfoSplice.Embed(BookMetadata(data.direction), data.copy(cover = "001.jpg"))
        val out = String(mode.use { ComicInfoSplice.splice(source.toByteArray(), listOf(OutputPage("001.jpg", 100, sourceIndex = 0)), embed = embed) }!!)
        assertEquals("001.jpg", parse(out).emanata?.cover)
        assertEquals(1, Regex("<em:Emanata").findAll(out).count())
        assertEquals("3", parse(out).pages.single().attribute("y:Two"))
        // Every prefix is still bound.
        val factory = SAXParserFactory.newInstance().apply { isNamespaceAware = true }
        factory.newSAXParser().parse(InputSource(StringReader(out)), DefaultHandler())
    }

    @Test
    fun undeclaredPrefixesStillReadWhereTheParserLetsThem() {
        val xml = "<ComicInfo><ty:Tag>t</ty:Tag><Series>S</Series></ComicInfo>"
        if (mode == SaxMode.ALWAYS_AWARE) return
        assertEquals(listOf("ty:Tag" to "t", "Series" to "S"), parse(xml).fields)
        val out = mode.use { ComicInfoSplice.splice(xml.toByteArray(), listOf(OutputPage("1.jpg", 10))) }
        assertEquals("<ComicInfo><ty:Tag>t</ty:Tag><Series>S</Series>", out?.let { String(it) }?.substringBefore("<PageCount>"))
    }

    @Test
    fun webDavAnswersRead() {
        val xml = """<D:multistatus xmlns:D="DAV:" xmlns:x="urn:x"><D:response><D:href>/dav/a.cbz</D:href><D:propstat><D:prop>
            <D:getcontentlength>12</D:getcontentlength><x:getcontentlength>99</x:getcontentlength></D:prop>
            <D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response></D:multistatus>"""
        assertEquals(listOf("/dav/a.cbz" to 12L), mode.use { DavXml.parse(xml.byteInputStream()) }.map { it.href to it.size })
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun modes() = SaxMode.entries.map { arrayOf(it) }
    }
}
