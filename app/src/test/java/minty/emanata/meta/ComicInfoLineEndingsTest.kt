package minty.emanata.meta

import minty.emanata.data.Likeness
import minty.emanata.meta.ComicInfoWriter.OutputPage
import minty.emanata.reader.ComicInfo
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Multi-line fields (Summary, Notes, Review) read and written with `\r\n`, `\n` or `\r`
 * line breaks: the same values, no false change on splicing, the same file bytes kept, and
 * the same likeness print. What normalizes: the XML parser turns every literal `\r\n` and
 * lone `\r` into `\n` (XML 1.0 end-of-line handling); [Likeness] collapses all white space
 * runs to one space; the splice copies every byte it does not own; the pages hash covers
 * page entries only, never ComicInfo.xml.
 */
class ComicInfoLineEndingsTest {

    private val pages = listOf(OutputPage("1.jpg", 10))
    private val pageNames = listOf("1.jpg")

    private val summary = listOf("First line.", "", "  Indented second paragraph.", "Last line.")
    private val notes = listOf("Scanned from print.", "Tagged by hand.")
    private val review = listOf("Good.", "Very good.")

    /** A ComicInfo.xml already right for [pages], its lines and its fields' lines broken by [eol]. */
    private fun document(eol: String, fieldEol: String = eol): String {
        fun multi(lines: List<String>) = lines.joinToString(fieldEol)
        return listOf(
            "<?xml version=\"1.0\" encoding=\"utf-8\"?>",
            "<ComicInfo>",
            "  <Title>T</Title>",
            "  <Series>S</Series>",
            "  <Number>1</Number>",
            "  <Summary>${multi(summary)}</Summary>",
            "  <Notes>${multi(notes)}</Notes>",
            "  <PageCount>1</PageCount>",
            "  <Pages>",
            "    <Page Image=\"0\" ImageSize=\"10\" Key=\"1.jpg\" />",
            "  </Pages>",
            "  <Review>${multi(review)}</Review>",
            "</ComicInfo>",
            ""
        ).joinToString(eol)
    }

    private val styles = listOf("\r\n" to "\r\n", "\n" to "\n", "\r" to "\r", "\r\n" to "\n", "\n" to "\r\n")

    @Test
    fun everyLineBreakReadsAsTheSameValues() {
        val expected = ComicInfo.parse(document("\n")).fields
        assertEquals(summary.joinToString("\n").trim(), expected.first { it.first == "Summary" }.second)
        for ((eol, fieldEol) in styles) {
            val fields = ComicInfo.parse(document(eol, fieldEol).toByteArray()).fields
            assertEquals("${eol.escaped()} / ${fieldEol.escaped()}", expected, fields)
            assertFalse(fields.any { '\r' in it.second })
        }
    }

    @Test
    fun aFileAlreadyRightIsSplicedBackByteForByte() {
        for ((eol, fieldEol) in styles) {
            val source = document(eol, fieldEol).toByteArray()
            assertArrayEquals("${eol.escaped()} / ${fieldEol.escaped()}", source, ComicInfoSplice.splice(source, pages))
        }
    }

    @Test
    fun splicingKeepsTheFieldsBytesAndIsStable() {
        for ((eol, fieldEol) in styles) {
            // Two pages now: PageCount and Pages change, the multi-line fields' bytes stay.
            val source = document(eol, fieldEol)
            val two = pages + OutputPage("2.jpg", 20)
            val once = String(ComicInfoSplice.splice(source.toByteArray(), two)!!)
            for (lines in listOf(summary, notes, review)) assertTrue(once.contains(lines.joinToString(fieldEol)))
            assertEquals(String(ComicInfoSplice.splice(once.toByteArray(), two)!!), once)
            assertEquals(ComicInfo.parse(source).fields.filter { it.first != "PageCount" }, ComicInfo.parse(once).fields.filter { it.first != "PageCount" })
        }
    }

    @Test
    fun theLikenessPrintIsTheSameForEveryLineBreak() {
        val expected = Likeness.of(ComicInfo.parse(document("\n")), pageNames, "Book.cbz")
        assertTrue(expected.strong)
        for ((eol, fieldEol) in styles) {
            assertEquals(expected, Likeness.of(ComicInfo.parse(document(eol, fieldEol)), pageNames, "Book.cbz"))
        }
    }

    @Test
    fun aNewFileFromFieldsReadWithEitherBreakIsTheSame() {
        val made = styles.map { (eol, fieldEol) -> ComicInfoWriter.document(ComicInfo.parse(document(eol, fieldEol)).fields, emptyList()) }.toSet()
        assertEquals(1, made.size)
    }

    @Test
    fun aCarriageReturnHeldInAValueSurvivesAndLooksAlike() {
        // A value that holds `\r` itself (a converted ComicBookInfo comment, say) is written as a reference, read back as it was.
        val crlf = listOf("Title" to "T", "Summary" to "a\r\nb")
        val written = ComicInfoWriter.document(crlf, emptyList())
        assertTrue(written.contains("a&#13;\nb"))
        assertEquals("a\r\nb", ComicInfo.parse(written).fields.first { it.first == "Summary" }.second)
        val lf = ComicInfoWriter.document(listOf("Title" to "T", "Summary" to "a\nb"), emptyList())
        assertEquals(Likeness.of(ComicInfo.parse(lf), pageNames, "Book.cbz"), Likeness.of(ComicInfo.parse(written), pageNames, "Book.cbz"))
        // Filled into a file that has no Summary, it is the same.
        val filled = String(ComicInfoSplice.splice(ComicInfoSplice.EMPTY, pages, listOf("Summary" to "a\r\nb"))!!)
        assertEquals("a\r\nb", ComicInfo.parse(filled).fields.first { it.first == "Summary" }.second)
    }

    @Test
    fun thePagesHashNeverCoversComicInfo() {
        assertFalse(PagesHash.isPage("ComicInfo.xml", 100))
        assertFalse(PagesHash.isPage("ComicBook.xml", 100))
    }

    private fun String.escaped() = replace("\r", "\\r").replace("\n", "\\n")
}
