package minty.emanata.meta

import minty.emanata.data.ReadingDirection
import minty.emanata.meta.BookMetadata.Direction
import minty.emanata.meta.BookMetadata.From
import minty.emanata.meta.ComicInfoWriter.OutputPage
import minty.emanata.reader.ComicInfo
import minty.emanata.reader.ComicInfo.Manga
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler
import java.io.StringReader
import javax.xml.parsers.SAXParserFactory

class ComicInfoWriterTest {

    private fun parse(bytes: ByteArray) = ComicInfo.parse(bytes)

    @Test
    fun aNewFileHoldsOnlyWhatEmanataKnowsInSchemaOrder() {
        val pages = listOf(
            OutputPage("001.jxl", 1200, 1000, 1500, wide = false),
            OutputPage("002-003.jxl", 2400, 3000, 1500, wide = true),
            OutputPage("004.jxl", 900)
        )
        val out = ComicInfoWriter.create(BookMetadata(Direction(ReadingDirection.RTL, From.BOOK)), pages)
        assertEquals(
            """
            <?xml version="1.0" encoding="utf-8"?>
            <ComicInfo>
              <PageCount>3</PageCount>
              <Manga>YesAndRightToLeft</Manga>
              <Pages>
                <Page Image="0" ImageSize="1200" Key="001.jxl" ImageWidth="1000" ImageHeight="1500" />
                <Page Image="1" DoublePage="true" ImageSize="2400" Key="002-003.jxl" ImageWidth="3000" ImageHeight="1500" />
                <Page Image="2" ImageSize="900" Key="004.jxl" />
              </Pages>
            </ComicInfo>

            """.trimIndent(),
            String(out, Charsets.UTF_8)
        )
        val back = parse(out)
        assertEquals(Manga.YES_RTL, back.manga)
        assertEquals(3, back.pageCount)
        assertEquals(ComicInfoWriter.pages(pages), back.pages)
        assertEquals(listOf("001.jxl", "002-003.jxl", "004.jxl"), back.pages.map { it.key })
        assertEquals(listOf(false, true, false), back.pages.map { it.doublePage })
        assertEquals(listOf(1200L, 2400L, 900L), back.pages.map { it.size })
        assertEquals(listOf(1500, 1500, -1), back.pages.map { it.height })
    }

    @Test
    fun noBibliographicDataIsMadeUp() {
        val out = String(ComicInfoWriter.create(BookMetadata(), listOf(OutputPage("Series v01 (2014)/001.jpg", 10))), Charsets.UTF_8)
        val info = ComicInfo.parse(out)
        assertEquals(listOf("PageCount" to "1"), info.fields)
        assertNull(info.series)
        assertFalse(out.contains("<Manga>"))
    }

    @Test
    fun mangaIsWrittenOnlyForAVettedDirection() {
        fun manga(existing: Manga, dir: ReadingDirection, from: From = From.BOOK, vetted: Boolean = from != From.DETECTED) =
            ComicInfoWriter.manga(existing, Direction(dir, from, vetted))
        for (existing in Manga.entries) assertEquals(Manga.YES_RTL, manga(existing, ReadingDirection.RTL))
        assertEquals(Manga.YES_RTL, manga(Manga.NO, ReadingDirection.RTL, From.FOLDER))
        // Left to right: "No" only where nothing is said; "Yes" never becomes "No".
        assertEquals(Manga.NO, manga(Manga.UNKNOWN, ReadingDirection.LTR))
        assertEquals(Manga.YES, manga(Manga.YES_RTL, ReadingDirection.LTR))
        assertEquals(Manga.YES, manga(Manga.YES, ReadingDirection.LTR))
        assertEquals(Manga.NO, manga(Manga.NO, ReadingDirection.LTR))
        // Top to bottom has no standard value.
        for (existing in Manga.entries) assertEquals(existing, manga(existing, ReadingDirection.TTB))
        // Detected, unless confirmed: the file keeps what it says.
        for (existing in Manga.entries) {
            assertEquals(existing, manga(existing, ReadingDirection.RTL, From.DETECTED))
            assertEquals(existing, manga(existing, ReadingDirection.LTR, From.DETECTED))
            assertEquals(existing, ComicInfoWriter.manga(existing, null))
        }
        assertEquals(Manga.YES_RTL, manga(Manga.UNKNOWN, ReadingDirection.RTL, From.DETECTED, vetted = true))
        assertEquals(Manga.UNKNOWN, manga(Manga.UNKNOWN, ReadingDirection.RTL, From.BOOK, vetted = false))
        val detected = ComicInfoWriter.create(BookMetadata(Direction(ReadingDirection.RTL, From.DETECTED)), listOf(OutputPage("1.png", 1)))
        assertEquals(Manga.UNKNOWN, parse(detected).manga)
        assertFalse(String(detected, Charsets.UTF_8).contains("Manga"))
        assertEquals(Manga.NO, parse(ComicInfoWriter.create(BookMetadata(Direction(ReadingDirection.LTR, From.FOLDER)), listOf(OutputPage("1.png", 1)))).manga)
    }

    @Test
    fun givenFieldsNeverReplaceWhatEmanataOwns() {
        val given = listOf("pagecount" to "99", "MANGA" to "No", "Manga" to "Yes", "PageCount" to "7", "Series" to "S")
        val page = listOf(OutputPage("1.png", 1))
        val vetted = parse(ComicInfoWriter.create(BookMetadata(Direction(ReadingDirection.RTL, From.BOOK)), page, given))
        assertEquals(listOf("Series" to "S", "PageCount" to "1", "Manga" to "YesAndRightToLeft"), vetted.fields)
        // Unvetted: no Manga at all, not the given one.
        val unvetted = parse(ComicInfoWriter.create(BookMetadata(Direction(ReadingDirection.RTL, From.DETECTED)), page, given))
        assertEquals(listOf("Series" to "S", "PageCount" to "1"), unvetted.fields)
        assertEquals(Manga.UNKNOWN, unvetted.manga)
        assertEquals(1, unvetted.pageCount)
    }

    /** A ComicInfo.xml as another tool leaves it: keys, a bookmark, attributes outside the schema. */
    private val tagged = ComicInfo.parse(
        """
        <?xml version="1.0"?>
        <ComicInfo>
          <Series>S</Series>
          <Pages>
            <Page Image="0" Type="FrontCover" ImageSize="500" Key="Book/a.jpg" ImageWidth="800" ImageHeight="1200" Rotation="None" />
            <Page Image="1" Type="Story" DoublePage="True" ImageSize="700" Key="Book/b.jpg" Bookmark="Chapter 2" PagePosition="Near" />
            <Page Image="2" ImageSize="600" ImageWidth="800" ImageHeight="1200" />
            <Page Image="3" Type="Advertisement Other" ImageSize="650" />
          </Pages>
        </ComicInfo>
        """.trimIndent()
    )

    @Test
    fun otherToolsPageAttributesAreCarriedByKeyOrIndex() {
        // b first, a re-encoded, the keyless third kept as it was, the fourth left out.
        val pages = listOf(
            OutputPage("Book_b.jxl", 300, source = "Book/b.jpg", sourceIndex = 1),
            OutputPage("Book_a.jxl", 200, source = "Book/a.jpg", sourceIndex = 0),
            OutputPage("c.jpg", 600, source = "c.jpg", sourceIndex = 2, same = true)
        )
        val out = ComicInfoWriter.pages(pages, tagged.pages)
        assertEquals(
            listOf(
                listOf("Image" to "0", "Type" to "Story", "DoublePage" to "True", "ImageSize" to "300", "Key" to "Book_b.jxl", "Bookmark" to "Chapter 2", "PagePosition" to "Near"),
                // Re-encoded with its pixel size unknown: the old one is not carried.
                listOf("Image" to "1", "Type" to "FrontCover", "ImageSize" to "200", "Key" to "Book_a.jxl", "Rotation" to "None"),
                listOf("Image" to "2", "ImageSize" to "600", "Key" to "c.jpg", "ImageWidth" to "800", "ImageHeight" to "1200")
            ),
            out.map { it.attributes }
        )
        // A key that matches nothing is not matched by index instead.
        assertEquals(
            listOf("Image" to "0", "ImageSize" to "5", "Key" to "x.jpg"),
            ComicInfoWriter.pages(listOf(OutputPage("x.jpg", 5, source = "Book/x.jpg", sourceIndex = 0)), tagged.pages).single().attributes
        )
        // The keyless fourth page matches by its index.
        assertEquals("Advertisement Other", ComicInfoWriter.pages(listOf(OutputPage("d.jpg", 1, source = "d.jpg", sourceIndex = 3)), tagged.pages).single().type)
        // A key naming the file without its folder matches too.
        val bare = listOf(ComicInfo.Page.of(listOf("Image" to "0", "Key" to "b.jpg", "Type" to "InnerCover"))!!)
        assertEquals("InnerCover", ComicInfoWriter.pages(listOf(OutputPage("b.jxl", 1, source = "Book/b.jpg", sourceIndex = 5)), bare).single().type)
    }

    @Test
    fun aKeyThatNamesSeveralPagesGivesWayToTheIndex() {
        fun types(paths: List<String>, vararg keys: String): List<String?> {
            val source = keys.mapIndexed { i, key -> ComicInfo.Page.of(listOf("Image" to "$i", "Key" to key, "Type" to "T$i"))!! }
            return ComicInfoWriter.pages(paths.mapIndexed { i, path -> OutputPage("$i.jxl", 1, source = path, sourceIndex = i) }, source).map { it.type }
        }
        assertEquals(listOf("T0", "T1"), types(listOf("ch1/1.png", "ch2/1.png"), "1.png", "1.png"))
        assertEquals(listOf("T0", null), types(listOf("ch1/1.png", "ch2/1.png"), "1.png"))
        // Beside them a name only one page has still goes by its key.
        assertEquals(listOf("T1", null, "T2"), types(listOf("ch1/2.png", "ch2/1.png", "ch3/1.png"), "3.png", "2.png", "1.png"))
        // A whole path names its page; another of that name does not take it.
        assertEquals(listOf("T1", "T0"), types(listOf("1.png", "ch1/1.png"), "ch1/1.png", "1.png"))
        assertEquals(listOf(null, "T0"), types(listOf("ch1/1.png", "1.png"), "1.png"))
        assertEquals(listOf("T0"), types(listOf("ch1\\1.png"), "1.png"))
    }

    @Test
    fun knownSizesAndShapeReplaceTheSources() {
        val pages = listOf(
            OutputPage("a.jxl", 1, 1600, 2400, wide = false, source = "Book/a.jpg"),
            OutputPage("b.jxl", 2, 900, 1400, wide = false, source = "Book/b.jpg"),
            OutputPage("c.jxl", 3, wide = true, sourceIndex = 2)
        )
        val out = ComicInfoWriter.pages(pages, tagged.pages)
        assertEquals(listOf(1600, 900, -1), out.map { it.width })
        assertEquals(listOf(2400, 1400, -1), out.map { it.height })
        assertEquals(listOf(false, false, true), out.map { it.doublePage })
        assertNull(out[1].attribute("DoublePage"))
        assertEquals("true", out[2].attribute("DoublePage"))
    }

    @Test
    fun pageTypesAreCarriedExactly() {
        val pages = (0..3).map { i -> OutputPage("p$i.jxl", 1, sourceIndex = i, source = tagged.pages[i].key ?: "p$i.jpg") }
        assertEquals(listOf("FrontCover", "Story", null, "Advertisement Other"), ComicInfoWriter.pages(pages, tagged.pages).map { it.type })
        // Spacing and case as the other tool wrote them.
        val odd = listOf(ComicInfo.Page.of(listOf("Image" to "0", "type" to " story  FrontCover "))!!)
        assertEquals(" story  FrontCover ", ComicInfoWriter.pages(listOf(OutputPage("a.jpg", 1, sourceIndex = 0)), odd).single().attribute("Type"))
    }

    @Test
    fun aChosenThumbnailWritesNoPageType() {
        val written = parse(ComicInfoWriter.create(BookMetadata(cover = "2.png"), listOf(OutputPage("1.png", 1), OutputPage("2.png", 1))))
        assertEquals(listOf(null, null), written.pages.map { it.type })
    }

    @Test
    fun anyDocumentRoundTrips() {
        val fields = listOf(
            "GTIN" to "978-0",
            "Summary" to "Tom & Jerry <\"quoted\"> 'single' ]]> a\ttab\r\nnew line 日本 📚",
            "LocalizedSeries" to "Other tool's",
            "series" to "Lower-case name",
            "Manga" to "Yes",
            "Title" to "T",
            "CommunityRating" to "4.5",
            "PageCount" to "2"
        )
        val pages = ComicInfoWriter.pages(
            listOf(OutputPage("a \"b\" & <c>\n.jpg", 10, 5, 7, sourceIndex = 0), OutputPage("d\te.jpg", 20)),
            listOf(ComicInfo.Page.of(listOf("Image" to "0", "Bookmark" to "x\ry", "Odd" to "1 & 2"))!!)
        )
        val text = ComicInfoWriter.document(fields, pages)
        val back = ComicInfo.parse(text.toByteArray(Charsets.UTF_8))
        assertEquals(
            listOf("Title", "Series", "Summary", "PageCount", "Manga", "CommunityRating", "GTIN", "LocalizedSeries"),
            back.fields.map { it.first }
        )
        assertEquals(fields.associate { it.first.lowercase() to it.second }, back.fields.associate { it.first.lowercase() to it.second })
        assertEquals(pages, back.pages)
        assertEquals("a \"b\" & <c>\n.jpg", back.pages[0].key)
        assertEquals("x\ry", back.pages[0].attribute("Bookmark"))
        assertEquals("1 & 2", back.pages[0].attribute("Odd"))
        assertEquals("d\te.jpg", back.pages[1].key)
        // <Pages> sits before the four fields the schema puts after it.
        assertTrue(text.indexOf("<Manga>") < text.indexOf("<Pages>") && text.indexOf("<Pages>") < text.indexOf("<CommunityRating>"))
        // A second trip changes nothing.
        assertEquals(text, ComicInfoWriter.document(back.fields, back.pages))
    }

    @Test
    fun anotherToolsFileRoundTrips() {
        val source = ComicInfo.parse(
            """
            <?xml version="1.0" encoding="utf-8"?>
            <ComicInfo xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance">
              <Series>Series &amp; Co</Series>
              <Number>3</Number>
              <Notes>Tagged with a tagger</Notes>
              <Web>https://example.org/?a=1&amp;b=2</Web>
              <PageCount>4</PageCount>
            </ComicInfo>
            """.trimIndent()
        )
        val again = ComicInfo.parse(ComicInfoWriter.document(source.fields, tagged.pages))
        assertEquals(source.fields, again.fields)
        assertEquals(tagged.pages, again.pages)
    }

    @Test
    fun prefixedPageAttributesAreLeftOutOfANewDocument() {
        val source = ComicInfo.parse(
            """
            <ComicInfo xmlns:x="urn:x">
              <Pages>
                <Page Image="0" Key="a.jpg" x:Mine="1" Odd="2" />
                <Page Image="1" Key="b.jpg" xmlns:y="urn:y" y:Two="3" />
              </Pages>
            </ComicInfo>
            """.trimIndent()
        )
        assertEquals("1", source.pages[0].attribute("x:Mine"))
        val out = listOf(OutputPage("a.jpg", 1, source = "a.jpg", sourceIndex = 0), OutputPage("b.jpg", 1, source = "b.jpg", sourceIndex = 1))
        val text = ComicInfoWriter.document(source.fields, ComicInfoWriter.pages(out, source.pages))
        // A namespace-aware reader, as other tools use, accepts it.
        val seen = ArrayList<List<String>>()
        val factory = SAXParserFactory.newInstance().apply { isNamespaceAware = true }
        factory.newSAXParser().parse(InputSource(StringReader(text)), object : DefaultHandler() {
            override fun startElement(uri: String, localName: String, qName: String, attributes: Attributes) {
                if (localName == "Page") seen += (0 until attributes.length).map { attributes.getQName(it) }
            }
        })
        assertEquals(listOf(listOf("Image", "ImageSize", "Key", "Odd"), listOf("Image", "ImageSize", "Key")), seen)
    }

    @Test
    fun whatXmlCannotHoldIsLeftOut() {
        val text = ComicInfoWriter.document(
            listOf("Title" to "a\u0001b\u0000c￾d", "1Bad" to "x", "has space" to "x", "ns:Prefixed" to "x", "xmlThing" to "x", "Title" to "second", "Pages" to "text"),
            emptyList()
        )
        assertEquals(listOf("Title" to "abcd"), ComicInfo.parse(text).fields)
        assertFalse(text.contains("<Pages"))
        assertEquals("<Pages />", ComicInfoWriter.pagesXml(emptyList()))
    }

    @Test
    fun aFieldRepeatedInAnotherCaseIsWrittenOnce() {
        val text = ComicInfoWriter.document(listOf("Series" to "a", "series" to "b", "SERIES" to "c"), emptyList())
        assertEquals(1, Regex("<Series>", RegexOption.IGNORE_CASE).findAll(text).count())
        assertEquals(listOf("Series" to "a"), ComicInfo.parse(text).fields)
    }

    @Test
    fun pagesFitTheIndentationTheyGoInto() {
        val pages = ComicInfoWriter.pages(listOf(OutputPage("1.png", 1)))
        assertEquals("<Pages>\r\n\t\t<Page Image=\"0\" ImageSize=\"1\" Key=\"1.png\" />\r\n\t</Pages>", ComicInfoWriter.pagesXml(pages, "\t", "\t", "\r\n"))
    }

    @Test
    fun ranksFollowTheSchema() {
        assertEquals(0, ComicInfoWriter.rank("title"))
        assertTrue(ComicInfoWriter.rank("PageCount") < ComicInfoWriter.rank("Manga"))
        assertTrue(ComicInfoWriter.rank("Manga") < ComicInfoWriter.rank("Pages"))
        assertEquals(ComicInfoWriter.ORDER.size, ComicInfoWriter.rank("LocalizedSeries"))
        assertEquals(44, ComicInfoWriter.ORDER.size)
    }
}
