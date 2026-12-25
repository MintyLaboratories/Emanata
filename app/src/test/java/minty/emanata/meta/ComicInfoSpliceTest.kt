package minty.emanata.meta

import minty.emanata.data.ReadingDirection
import minty.emanata.meta.BookMetadata.Direction
import minty.emanata.meta.BookMetadata.From
import minty.emanata.meta.ComicInfoSplice.Embed
import minty.emanata.meta.ComicInfoWriter.OutputPage
import minty.emanata.reader.ComicInfo
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler
import java.io.ByteArrayInputStream
import javax.xml.parsers.SAXParserFactory

class ComicInfoSpliceTest {

    private val one = listOf(OutputPage("1.jpg", 10))

    private fun splice(xml: String, pages: List<OutputPage> = one, fields: List<Pair<String, String>> = emptyList(), embed: Embed? = null): String =
        String(ComicInfoSplice.splice(xml.toByteArray(Charsets.UTF_8), pages, fields, embed)!!, Charsets.UTF_8)

    /** Parses [xml] as namespace-aware XML: throws when it is not well formed or a prefix is not bound. */
    private fun assertNamespaceWellFormed(xml: String) {
        val factory = SAXParserFactory.newInstance().apply { isNamespaceAware = true }
        factory.newSAXParser().parse(InputSource(ByteArrayInputStream(xml.toByteArray())), DefaultHandler())
    }

    @Test
    fun aWrongDeclarationOrOneTooLateIsPutRight() {
        val root = "<ComicInfo><Title>Été</Title><PageCount>1</PageCount><Pages><Page Image=\"0\" ImageSize=\"10\" Key=\"1.jpg\" /></Pages></ComicInfo>"
        val right = "<?xml version=\"1.0\" encoding=\"utf-8\"?>$root"
        assertEquals(right, splice("<?xml version=\"1.0\" encoding=\"utf-16\"?>$root"))
        assertEquals(right, splice("\n$right"))
    }

    @Test
    fun onlyWhatEmanataOwnsChangesEveryOtherByteStays() {
        val source = """<?xml version="1.0" encoding="utf-8"?>
<!-- tagged by hand -->
<ComicInfo xmlns:xsd="http://www.w3.org/2001/XMLSchema" xmlns:ty="http://www.w3.org/2001/XMLSchema">
	<Title><![CDATA[A < B]]></Title>
	<Series>S &amp; T</Series>
	<!-- <PageCount>5</PageCount> -->
	<LocalizedSeries>L</LocalizedSeries>
	<PageCount>9</PageCount>
	<Pages>
		<Page Image="0" Type="FrontCover" Key="a/01.jpg" Rotation="90" ty:Mine="x" ImageSize="5" />
		<Page Image="1" Bookmark="Ch 1" ImageSize="6"/>
		<Page Image="2" ImageSize="7"></Page>
	</Pages>
	<ty:Categories>c</ty:Categories>
</ComicInfo>
"""
        // Page 1 left out; page 0 made anew (matched by Key), page 2 kept (matched by place).
        val pages = listOf(OutputPage("01.jxl", 100, source = "a/01.jpg", sourceIndex = 0), OutputPage("03.jpg", 7, source = "a/03.jpg", sourceIndex = 2, same = true))
        val out = splice(source, pages)
        assertEquals(
            source.replace("<PageCount>9<", "<PageCount>2<").replace(
                source.substring(source.indexOf("<Pages>"), source.indexOf("</Pages>") + 8),
                """<Pages>
		<Page Image="0" Type="FrontCover" ImageSize="100" Key="01.jxl" Rotation="90" ty:Mine="x" />
		<Page Image="1" ImageSize="7" Key="03.jpg" />
	</Pages>"""
            ),
            out
        )
        assertNamespaceWellFormed(out)
        val back = ComicInfo.parse(out)
        assertEquals(2, back.pageCount)
        assertEquals("A < B", back.fields.first { it.first == "Title" }.second)
    }

    @Test
    fun aMissingElementGoesInAtItsSchemaPlaceIndentedAsTheFileIs() {
        val source = "<?xml version=\"1.0\"?>\r\n<ComicInfo>\r\n    <Series>S</Series>\r\n    <Web>w</Web>\r\n    <CommunityRating>4</CommunityRating>\r\n    <Kavita>k</Kavita>\r\n</ComicInfo>"
        assertEquals(
            "<?xml version=\"1.0\"?>\r\n<ComicInfo>\r\n    <Series>S</Series>\r\n    <Web>w</Web>\r\n    <PageCount>1</PageCount>\r\n    <Pages>\r\n" +
                "        <Page Image=\"0\" ImageSize=\"10\" Key=\"1.jpg\" />\r\n    </Pages>\r\n    <CommunityRating>4</CommunityRating>\r\n    <Kavita>k</Kavita>\r\n</ComicInfo>",
            splice(source)
        )
    }

    @Test
    fun anEmptyRootOpensAndAOneLineFileStaysOnOneLine() {
        val page = "<Page Image=\"0\" ImageSize=\"10\" Key=\"1.jpg\" />"
        assertEquals("<ComicInfo>\n  <PageCount>1</PageCount>\n  <Pages>\n    $page\n  </Pages>\n</ComicInfo>", splice("<ComicInfo/>"))
        assertEquals("<ComicInfo xmlns:xsi=\"x\">\n  <PageCount>1</PageCount>\n  <Pages>\n    $page\n  </Pages>\n</ComicInfo>", splice("<ComicInfo xmlns:xsi=\"x\" />"))
        assertEquals("<ComicInfo>\n  <PageCount>1</PageCount>\n  <Pages>\n    $page\n  </Pages>\n</ComicInfo>", splice("<ComicInfo>\n</ComicInfo>"))
        assertEquals(
            "<ComicInfo><Series>S</Series><PageCount>1</PageCount><Pages>$page</Pages></ComicInfo>",
            splice("<ComicInfo><Series>S</Series><PageCount>4</PageCount></ComicInfo>")
        )
    }

    @Test
    fun aRepeatedOwnedElementInAnyCaseGoes() {
        val source = "<ComicInfo>\n  <PageCount>1</PageCount>\n  <pagecount>7</pagecount>\n  <Pages />\n  <PAGES></PAGES>\n  <ty:PageCount>3</ty:PageCount>\n</ComicInfo>"
        assertEquals(
            "<ComicInfo>\n  <PageCount>1</PageCount>\n  <Pages>\n    <Page Image=\"0\" ImageSize=\"10\" Key=\"1.jpg\" />\n  </Pages>\n  <ty:PageCount>3</ty:PageCount>\n</ComicInfo>",
            splice(source)
        )
    }

    @Test
    fun aFileAlreadyRightComesBackByteForByte() {
        val pages = listOf(OutputPage("1.jpg", 10, 800, 1200), OutputPage("2.jpg", 20, 2400, 1200, wide = true))
        val once = ComicInfoSplice.splice("<?xml version=\"1.0\"?>\n<ComicInfo>\n\t<Title>T</Title>\n</ComicInfo>\n".toByteArray(), pages)!!
        assertArrayEquals(once, ComicInfoSplice.splice(once, pages))
    }

    @Test
    fun otherEncodingsBecomeUtf8AndSaySo() {
        val text = "<?xml version=\"1.0\" encoding=\"UTF-16\"?>\n<ComicInfo>\n  <Title>Été</Title>\n</ComicInfo>\n"
        val out = String(ComicInfoSplice.splice(text.toByteArray(Charsets.UTF_16), one)!!, Charsets.UTF_8)
        assertTrue(out, out.startsWith("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<ComicInfo>\n  <Title>Été</Title>\n  <PageCount>1</PageCount>"))
        val latin = "<?xml version='1.0' encoding='ISO-8859-1'?><ComicInfo><Title>Été</Title></ComicInfo>"
        val fromLatin = ComicInfoSplice.splice(latin.toByteArray(Charsets.ISO_8859_1), one)!!
        assertTrue(String(fromLatin, Charsets.UTF_8).startsWith("<?xml version='1.0' encoding='utf-8'?><ComicInfo><Title>Été</Title><PageCount>"))
        assertEquals("Été", ComicInfo.parse(fromLatin).fields.first().second)
        // UTF-8 keeps its byte order mark and its declaration as written.
        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        val utf8 = ComicInfoSplice.splice(bom + "<?xml version=\"1.0\" encoding=\"UTF-8\"?><ComicInfo/>".toByteArray(), one)!!
        assertArrayEquals(bom, utf8.copyOf(3))
        assertTrue(String(utf8, Charsets.UTF_8).startsWith("\uFEFF<?xml version=\"1.0\" encoding=\"UTF-8\"?><ComicInfo>"))
    }

    @Test
    fun aFileThatCannotBeReadIsLeftAlone() {
        for (broken in listOf(
            "<ComicInfo><Title>A</ComicInfo>",
            "<ComicInfo><Title>&nbsp;</Title></ComicInfo>",
            "<MetronInfo><Series>x</Series></MetronInfo>",
            "<ComicInfo/><ComicInfo/>",
            ""
        )) assertNull(broken, ComicInfoSplice.splice(broken.toByteArray(), one))
        val malformed = "<?xml version=\"1.0\" encoding=\"utf-8\"?><ComicInfo><Title>".toByteArray() + byteArrayOf(0xFF.toByte()) + "</Title></ComicInfo>".toByteArray()
        assertNull(ComicInfoSplice.splice(malformed, one))
    }

    @Test
    fun oneWithADocumentTypeIsKeptAsItIs() {
        for (type in listOf("<!DOCTYPE ComicInfo>", "<!DOCTYPE ComicInfo [<!ENTITY pub \"Pub>lisher\">]>\n", "<!DOCTYPE ComicInfo SYSTEM \"x><y>\">")) {
            assertNull(type, ComicInfoSplice.splice("$type<ComicInfo>\n  <Year>2003</Year>\n</ComicInfo>".toByteArray(), one))
        }
        assertNotNull(ComicInfoSplice.splice("<!-- <!DOCTYPE ComicInfo> --><ComicInfo/>".toByteArray(), one))
    }

    @Test
    fun embeddingSetsMangaAndReplacesOurElementFoundByItsNamespace() {
        val source = """<?xml version="1.0" encoding="utf-8"?>
<ComicInfo xmlns:e="urn:emanata:meta">
  <Series>S</Series>
  <BlackAndWhite>Yes</BlackAndWhite>
  <Characters>C</Characters>
  <e:Emanata v="1"><e:Book dir="ltr"/></e:Emanata>
  <x:Emanata xmlns:x="urn:other">keep</x:Emanata>
  <em:Emanata xmlns:em="urn:emanata:meta" v="1" />
</ComicInfo>
"""
        val rtl = Direction(ReadingDirection.RTL, From.BOOK)
        val out = splice(source, embed = Embed(BookMetadata(rtl), EmanataData(direction = rtl)))
        assertEquals(
            """<?xml version="1.0" encoding="utf-8"?>
<ComicInfo xmlns:e="urn:emanata:meta">
  <Series>S</Series>
  <PageCount>1</PageCount>
  <BlackAndWhite>Yes</BlackAndWhite>
  <Manga>YesAndRightToLeft</Manga>
  <Characters>C</Characters>
  <Pages>
    <Page Image="0" ImageSize="10" Key="1.jpg" />
  </Pages>
  <em:Emanata xmlns:em="urn:emanata:meta" v="3">
    <em:Book dir="rtl" from="book" vetted="true" />
  </em:Emanata>
  <x:Emanata xmlns:x="urn:other">keep</x:Emanata>
</ComicInfo>
""",
            out
        )
        assertNamespaceWellFormed(out)
        assertEquals(EmanataData(direction = rtl), ComicInfo.parse(out).emanata)
    }

    @Test
    fun ourElementGoesLastAndAnUnvettedDirectionLeavesManga() {
        val source = "<ComicInfo>\n  <Manga>Yes</Manga>\n  <ty:Foo xmlns:ty=\"t\">f</ty:Foo>\n</ComicInfo>"
        val out = splice(source, embed = Embed(BookMetadata(Direction(ReadingDirection.RTL, From.DETECTED)), EmanataData(tool = "T")))
        assertEquals(
            "<ComicInfo>\n  <PageCount>1</PageCount>\n  <Manga>Yes</Manga>\n  <Pages>\n    <Page Image=\"0\" ImageSize=\"10\" Key=\"1.jpg\" />\n  </Pages>\n" +
                "  <ty:Foo xmlns:ty=\"t\">f</ty:Foo>\n  <em:Emanata xmlns:em=\"urn:emanata:meta\" v=\"3\" tool=\"T\">\n  </em:Emanata>\n</ComicInfo>",
            out
        )
        // A vetted left to right keeps manga, no longer right to left; without embedding, Manga is never touched.
        val ltr = Embed(BookMetadata(Direction(ReadingDirection.LTR, From.FOLDER)))
        assertTrue(splice("<ComicInfo><Manga>YesAndRightToLeft</Manga></ComicInfo>", embed = ltr).startsWith("<ComicInfo><PageCount>1</PageCount><Manga>Yes</Manga>"))
        assertTrue(splice("<ComicInfo><Manga>YesAndRightToLeft</Manga></ComicInfo>").startsWith("<ComicInfo><PageCount>1</PageCount><Manga>YesAndRightToLeft</Manga>"))
    }

    @Test
    fun givenFieldsFillOnlyWhatIsMissing() {
        val source = "<ComicInfo>\n  <Title>Own</Title>\n  <Series />\n  <Notes>n</Notes>\n</ComicInfo>"
        val fields = listOf("Title" to "Other", "Series" to "S", "number" to "3", "Writer" to "W & V", "PageCount" to "99", "series" to "Again", "Summary" to " ")
        assertEquals(
            "<ComicInfo>\n  <Title>Own</Title>\n  <Series>S</Series>\n  <Number>3</Number>\n  <Notes>n</Notes>\n  <Writer>W &amp; V</Writer>\n" +
                "  <PageCount>1</PageCount>\n  <Pages>\n    <Page Image=\"0\" ImageSize=\"10\" Key=\"1.jpg\" />\n  </Pages>\n</ComicInfo>",
            splice(source, fields = fields)
        )
    }

    @Test
    fun theEmptyFileSplicedIsWhatANewOneIs() {
        val pages = listOf(OutputPage("1.jxl", 10, 800, 1200, wide = false, source = "a/1.png"), OutputPage("2.jxl", 30, 2400, 1200, wide = true, source = "a/2.png"))
        val metadata = BookMetadata(Direction(ReadingDirection.RTL, From.BOOK), cover = "a/2.png")
        val fields = listOf("Writer" to "W", "Series" to "S", "Number" to "1")
        assertEquals(
            String(ComicInfoWriter.create(metadata, pages, fields), Charsets.UTF_8),
            String(ComicInfoSplice.splice(ComicInfoSplice.EMPTY, pages, fields, Embed(metadata))!!, Charsets.UTF_8)
        )
    }

    @Test
    fun aCommentBeforeTheFirstChildKeepsTheLayout() {
        val source = "<ComicInfo>\r\n\t<!-- by hand -->\r\n\t<Title>T</Title>\r\n\t<Pages><!-- p -->\r\n\t\t<Page Image=\"0\" />\r\n\t</Pages>\r\n</ComicInfo>"
        assertEquals(
            "<ComicInfo>\r\n\t<!-- by hand -->\r\n\t<Title>T</Title>\r\n\t<PageCount>1</PageCount>\r\n" +
                "\t<Pages>\r\n\t\t<Page Image=\"0\" ImageSize=\"10\" Key=\"1.jpg\" />\r\n\t</Pages>\r\n</ComicInfo>",
            splice(source, listOf(OutputPage("1.jpg", 10, sourceIndex = 0)))
        )
    }

    @Test
    fun thePagesStartTagKeepsItsDeclarations() {
        val source = "<ComicInfo>\n  <Pages xmlns:p=\"urn:p\">\n    <Page Image=\"0\" p:Note=\"n\" />\n  </Pages>\n</ComicInfo>"
        val out = splice(source, listOf(OutputPage("1.jpg", 10, sourceIndex = 0)))
        assertEquals(
            "<ComicInfo>\n  <PageCount>1</PageCount>\n  <Pages xmlns:p=\"urn:p\">\n    <Page Image=\"0\" ImageSize=\"10\" Key=\"1.jpg\" p:Note=\"n\" />\n  </Pages>\n</ComicInfo>",
            out
        )
        assertNamespaceWellFormed(out)
    }

    @Test
    fun aLowercasePagesWithAttributesClosesWithItsOwnName() {
        val source = "<ComicInfo><Title>T</Title><pages a=\"1\"><Page Image=\"0\"/></pages></ComicInfo>"
        val out = splice(source, listOf(OutputPage("1.jpg", 10, sourceIndex = 0)))
        assertEquals("<ComicInfo><Title>T</Title><PageCount>1</PageCount><pages a=\"1\"><Page Image=\"0\" ImageSize=\"10\" Key=\"1.jpg\" /></pages></ComicInfo>", out)
        assertNamespaceWellFormed(out)
    }

    @Test
    fun aCommentInAChildlessRootStays() {
        val page = "<Page Image=\"0\" ImageSize=\"10\" Key=\"1.jpg\" />"
        assertEquals(
            "<ComicInfo>\n  <!-- keep me -->\n  <PageCount>1</PageCount>\n  <Pages>\n    $page\n  </Pages>\n</ComicInfo>",
            splice("<ComicInfo>\n  <!-- keep me -->\n</ComicInfo>")
        )
        assertEquals(
            "<ComicInfo><!-- c -->\n  <PageCount>1</PageCount>\n  <Pages>\n    $page\n  </Pages>\n</ComicInfo>",
            splice("<ComicInfo><!-- c --></ComicInfo>")
        )
    }
}
