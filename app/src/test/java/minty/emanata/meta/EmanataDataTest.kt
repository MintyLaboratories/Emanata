package minty.emanata.meta

import minty.emanata.data.ReadingDirection
import minty.emanata.meta.BookMetadata.Direction
import minty.emanata.meta.BookMetadata.From
import minty.emanata.reader.ComicInfo
import minty.emanata.reader.SpreadSeams.Seam
import minty.emanata.reader.SpreadSeams.Verdict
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

class EmanataDataTest {

    private val data = EmanataData(
        pages = 0x0123456789abcdefL,
        tool = "Emanata 1.0",
        written = "2026-11-27",
        direction = Direction(ReadingDirection.RTL, From.BOOK),
        cover = "003.jpg",
        firstAlone = false,
        alone = setOf("010.jpg"),
        pairs = listOf("004.jpg" to "005.jpg"),
        seams = listOf(EmanataData.Seam("006.jpg", "007.jpg", Verdict(Seam.MATCH, 0.93), Verdict(Seam.NO_MATCH, 0.4))),
        sizes = mapOf("003.jpg" to 300L, "004.jpg" to 400L, "005.jpg" to 500L, "006.jpg" to 600L, "007.jpg" to 700L, "010.jpg" to 1000L)
    )

    private fun inComicInfo(element: String, before: String = "", after: String = "", root: String = "<ComicInfo>") =
        "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n$root\n  <Series>S</Series>\n$before  $element\n$after</ComicInfo>\n"

    @Test
    fun theElementReadsBackWhole() {
        assertEquals(data, ComicInfo.parse(inComicInfo(data.xml())).emanata)
    }

    @Test
    fun theElementDeclaresItsNamespaceOnItself() {
        val xml = data.xml()
        assertTrue(xml, xml.startsWith("<em:Emanata xmlns:em=\"urn:emanata:meta\" v=\"3\" pages=\"0123456789abcdef\""))
        // A namespace-aware parser takes the whole document: every prefix is bound.
        var found = 0
        val factory = SAXParserFactory.newInstance().apply { isNamespaceAware = true }
        factory.newSAXParser().parse(InputSource(StringReader(inComicInfo(xml))), object : DefaultHandler() {
            override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
                if (uri == EmanataData.NAMESPACE) found++
            }
        })
        // The element and its records: Book, six Img, Alone, Pair and Seam.
        assertEquals(1 + 1 + 6 + 1 + 1 + 1, found)
    }

    @Test
    fun readByNamespaceNotByPrefixOrPlace() {
        // As ComicTagger leaves it: another prefix, declared on the root.
        val tagger = data.xml().replace(" xmlns:em=\"urn:emanata:meta\"", "").replace("em:", "ns0:")
        assertEquals(data, ComicInfo.parse(inComicInfo(tagger, root = "<ComicInfo xmlns:ns0=\"urn:emanata:meta\">")).emanata)
        // As ComicRack CE leaves it: before <Pages>.
        val pages = "  <Pages>\n    <Page Image=\"0\" Key=\"001.jpg\" />\n  </Pages>\n"
        val moved = ComicInfo.parse("<ComicInfo><Series>S</Series>${data.xml()}$pages</ComicInfo>")
        assertEquals(data, moved.emanata)
        assertEquals(listOf("001.jpg"), moved.pages.map { it.key })
        // A default namespace instead of a prefix.
        val plain = data.xml().replace("em:", "").replace("xmlns:em=", "xmlns=")
        assertEquals(data, ComicInfo.parse(inComicInfo(plain)).emanata)
    }

    @Test
    fun anElementOfAnotherNamespaceOrNoneIsNotOurs() {
        val other = data.xml().replace("urn:emanata:meta", "urn:someone:else")
        assertNull(ComicInfo.parse(inComicInfo(other)).emanata)
        val bare = data.xml().replace(" xmlns:em=\"urn:emanata:meta\"", "").replace("em:", "")
        assertNull(ComicInfo.parse(inComicInfo(bare)).emanata)
        // Our records outside our element mean nothing.
        val loose = "<em:Book xmlns:em=\"urn:emanata:meta\" dir=\"rtl\" from=\"book\" vetted=\"true\" />"
        assertNull(ComicInfo.parse(inComicInfo(loose)).emanata)
    }

    @Test
    fun aDeclarationHoldsOnlyInsideItsElement() {
        fun undeclared(d: EmanataData) = d.xml().replace(" xmlns:em=\"urn:emanata:meta\"", "")
        // Declared on a sibling already closed: the prefix is unbound after it.
        assertNull(ComicInfo.parse("<ComicInfo><a xmlns:em=\"urn:emanata:meta\" />${undeclared(data)}</ComicInfo>").emanata)
        // Shadowed inside another element, then bound again by the root's once that closes.
        val shadowed = "<w xmlns:em=\"urn:someone:else\">${undeclared(data.copy(cover = "009.jpg"))}</w>"
        assertEquals(data, ComicInfo.parse("<ComicInfo xmlns:em=\"urn:emanata:meta\">$shadowed${undeclared(data)}</ComicInfo>").emanata)
    }

    @Test
    fun recordsOfAnotherNamespaceInsideAreNotOurs() {
        val xml = "<ComicInfo><em:Emanata xmlns:em=\"urn:emanata:meta\" v=\"1\">" +
            "<x:Book xmlns:x=\"urn:someone:else\" dir=\"ltr\" vetted=\"true\" /><Alone k=\"a.jpg\" />" +
            "</em:Emanata></ComicInfo>"
        assertEquals(EmanataData(version = 1), ComicInfo.parse(xml).emanata)
    }

    @Test
    fun onlyDirectChildrenAreRecords() {
        val xml = "<ComicInfo><em:Emanata xmlns:em=\"urn:emanata:meta\" v=\"1\">" +
            "<x:W xmlns:x=\"urn:x\"><em:Pair a=\"001.jpg\" b=\"002.jpg\" /><em:Alone k=\"009.jpg\" /></x:W>" +
            "<em:Book from=\"book\"><em:Book dir=\"rtl\" from=\"book\" vetted=\"true\" /></em:Book>" +
            "<em:Pair a=\"003.jpg\" b=\"004.jpg\" />" +
            "</em:Emanata></ComicInfo>"
        val read = ComicInfo.parse(xml).emanata!!
        assertEquals(listOf("003.jpg" to "004.jpg"), read.pairs)
        assertTrue(read.alone.isEmpty())
        assertNull(read.direction)
    }

    @Test
    fun aCutOffElementIsIgnoredAndTheRestStillReads() {
        // The read cap cuts from the end, where the element sits.
        val xml = inComicInfo(data.xml())
        val cut = xml.substring(0, xml.indexOf("<em:Seam"))
        val info = ComicInfo.parse(cut)
        assertNull(info.emanata)
        assertEquals("S", info.series)
    }

    @Test
    fun itAddsNoFieldAndNoPage() {
        val info = ComicInfo.parse(inComicInfo(data.xml(), after = "  <Pages><Page Image=\"0\" /></Pages>\n"))
        assertEquals(listOf("Series" to "S"), info.fields)
        assertEquals(1, info.pages.size)
        // A record named like a page is not one.
        val paged = ComicInfo.parse("<ComicInfo><x:Emanata xmlns:x=\"urn:emanata:meta\"><x:Page Image=\"3\" /></x:Emanata></ComicInfo>")
        assertTrue(paged.pages.isEmpty())
    }

    @Test
    fun undeclaredPrefixesElsewhereStillRead() {
        val info = ComicInfo.parse(inComicInfo(data.xml(), before = "  <ty:Extra>1</ty:Extra>\n"))
        assertEquals(data, info.emanata)
        assertEquals(listOf("Series" to "S", "ty:Extra" to "1"), info.fields)
    }

    @Test
    fun theFirstWholeElementIsRead() {
        val second = data.copy(cover = "009.jpg").xml()
        assertEquals("003.jpg", ComicInfo.parse(inComicInfo(data.xml() + "\n  " + second)).emanata?.cover)
    }

    @Test
    fun aDirectionIsVettedOnlyWhenItSaysSo() {
        fun dirOf(book: String) = ComicInfo.parse("<ComicInfo><em:Emanata xmlns:em=\"urn:emanata:meta\" v=\"1\">$book</em:Emanata></ComicInfo>").emanata?.direction
        assertEquals(Direction(ReadingDirection.LTR, From.FOLDER, vetted = true), dirOf("<em:Book dir=\"ltr\" from=\"folder\" vetted=\"true\" />"))
        assertEquals(Direction(ReadingDirection.RTL, From.BOOK, vetted = false), dirOf("<em:Book dir=\"rtl\" from=\"book\" />"))
        assertEquals(Direction(ReadingDirection.TTB, From.DETECTED, vetted = false), dirOf("<em:Book dir=\"ttb\" vetted=\"no\" />"))
        assertNull(dirOf("<em:Book dir=\"up\" vetted=\"true\" />"))
        val written = EmanataData(direction = Direction(ReadingDirection.TTB, From.DETECTED, vetted = false)).xml()
        assertFalse(ComicInfo.parse(inComicInfo(written)).emanata!!.direction!!.vetted)
    }

    @Test
    fun theBooksOwnFirstPageAloneReadsBack() {
        fun firstOf(book: String) = ComicInfo.parse("<ComicInfo><em:Emanata xmlns:em=\"urn:emanata:meta\" v=\"2\">$book</em:Emanata></ComicInfo>").emanata?.firstAlone
        assertEquals(true, firstOf("<em:Book first=\"alone\" />"))
        assertEquals(false, firstOf("<em:Book first=\" Paired \" />"))
        assertNull(firstOf("<em:Book dir=\"rtl\" />"))
        assertNull(firstOf("<em:Book first=\"yes\" />"))
        // Alone, it still gets a Book record of its own.
        for (first in listOf(true, false)) {
            val written = EmanataData(firstAlone = first).xml()
            assertTrue(written, written.contains("<em:Book first=\"${if (first) "alone" else "paired"}\" />"))
            assertEquals(first, ComicInfo.parse(inComicInfo(written)).emanata!!.firstAlone)
        }
        assertFalse(EmanataData().xml().contains("em:Book"))
    }

    @Test
    fun malformedRecordsDrop() {
        val info = ComicInfo.parse(
            "<ComicInfo><em:Emanata xmlns:em=\"urn:emanata:meta\" v=\"1\" pages=\"zz\">" +
                "<em:Img k=\"a\" n=\"-1\" /><em:Img n=\"5\" /><em:Img k=\"b\" n=\"x\" /><em:Img k=\"c\" n=\"7\" />" +
                "<em:Pair a=\"a\" /><em:Seam a=\"a\" b=\"b\" ltr=\"maybe 0.5\" rtl=\"none 0.1\" /><em:Seam a=\"a\" b=\"b\" ltr=\"match 3\" rtl=\"unknown 0.9\" />" +
                "<em:Alone k=\"\" /><em:Future x=\"1\" />" +
                "</em:Emanata></ComicInfo>"
        ).emanata!!
        assertNull(info.pages)
        assertEquals(mapOf("c" to 7L), info.sizes)
        assertTrue(info.pairs.isEmpty())
        assertTrue(info.alone.isEmpty())
        // A confidence out of range reads as 0; unknown always has 0.
        assertEquals(listOf(EmanataData.Seam("a", "b", Verdict(Seam.MATCH, 0.0), Verdict(Seam.UNKNOWN, 0.0))), info.seams)
    }

    @Test
    fun namesAreEscaped() {
        val odd = EmanataData(cover = "a&b \"<c>\".jpg", sizes = mapOf("a&b \"<c>\".jpg" to 1L))
        assertEquals(odd.copy(direction = null), ComicInfo.parse(inComicInfo(odd.xml())).emanata)
    }

    @Test
    fun onlyPagesWithAKnownSizeGetOne() {
        val xml = data.copy(sizes = mapOf("003.jpg" to 1L, "999.jpg" to 9L)).xml()
        assertTrue(xml.contains("<em:Img k=\"003.jpg\" n=\"1\" />"))
        assertFalse(xml.contains("999.jpg"))
    }
}
