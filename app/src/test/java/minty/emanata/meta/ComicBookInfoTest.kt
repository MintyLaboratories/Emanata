package minty.emanata.meta

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ComicBookInfoTest {

    private val body = """{"series": "Star Route", "title": "First Light", "publisher": "Small Press", "publicationMonth": 3, "publicationYear": 2012,
 "issue": "1", "numberOfIssues": 12, "volume": 1, "numberOfVolumes": 2, "genre": "Science Fiction", "language": "English", "country": "Nowhere",
 "rating": 4.50, "credits": [{"person": "Ann Writer", "role": "Writer", "primary": true}, {"person": "Bo Artist", "role": "Artist"},
 {"person": "Bo Artist", "role": "Cover"}, {"person": "Cy Letters", "role": "letterer"}, {"person": "Di Ink", "role": "Inker"}, {"person": "Ed Hue", "role": "Colourist"}, {"person": "", "role": "Editor"}],
 "tags": ["space", "war", "space"], "comments": "Line one\nline é \"two\"", "x-Other": {"k": "v"}}"""

    private val cbi = """{"appID": "Tagger/1.0", "lastModified": "2024-01-02 03:04:05", "ComicBookInfo/1.0": $body}"""

    @Test
    fun everyFieldWithAComicInfoPlaceIsConverted() {
        val found = ComicBookInfo.find(cbi.toByteArray())!!
        assertEquals(
            listOf(
                "Title" to "First Light",
                "Series" to "Star Route",
                "Number" to "1",
                "Count" to "12",
                "Volume" to "1",
                "Summary" to "Line one\nline é \"two\"",
                "Year" to "2012",
                "Month" to "3",
                "Writer" to "Ann Writer",
                "Penciller" to "Bo Artist",
                "Inker" to "Bo Artist, Di Ink",
                "Colorist" to "Ed Hue",
                "Letterer" to "Cy Letters",
                "CoverArtist" to "Bo Artist",
                "Publisher" to "Small Press",
                "Genre" to "Science Fiction",
                "Tags" to "space, war",
                "LanguageISO" to "en",
                "CommunityRating" to "4.5"
            ),
            found.fields
        )
        assertEquals(0, found.without.size)
    }

    @Test
    fun valuesOfTheWrongKindAreLeftOut() {
        val odd = """{"ComicBookInfo/1.1": {"series": 7, "issue": 2, "publicationMonth": 13, "publicationYear": "abc", "volume": 1.5, "rating": 7,
            "language": "ja", "numberOfIssues": -1, "tags": "one", "credits": {"person": "x"}, "title": "  "}}"""
        assertEquals(listOf("Series" to "7", "Number" to "2", "LanguageISO" to "ja"), ComicBookInfo.find(odd.toByteArray())!!.fields)
        assertEquals(emptyList<Pair<String, String>>(), ComicBookInfo.find("""{"ComicBookInfo/1.0": {"language": "Klingonese"}}""".toByteArray())!!.fields)
    }

    @Test
    fun itsLinesGoAndTheRestOfTheCommentStays() {
        fun without(comment: String) = ComicBookInfo.find(comment.toByteArray())?.without?.let { String(it) }
        val block = "[i: Emanata:compact:v1 | 0123456789abcdef]"
        assertEquals(block, without("$cbi\n$block"))
        assertEquals(block, without("$cbi\r\n$block"))
        assertEquals("Scanned by us", without("Scanned by us\n$cbi"))
        assertEquals("Scanned by us\r\n$block", without("Scanned by us\r\n  $cbi  \r\n$block"))
        // Pretty-printed over several lines.
        assertEquals("Credits", without("{\n  \"ComicBookInfo/1.0\": {\"series\": \"S\"}\n}\nCredits"))
    }

    @Test
    fun onlyAnObjectHoldingComicBookInfoAloneOnItsLinesIsTakenForIt() {
        for (comment in listOf(
            "",
            "Scanned {by us}",
            """{"appID": "Tagger/1.0"}""",
            """{"ComicBookInfo/1.0": {"series": "S"}} and more""",
            """Text {"ComicBookInfo/1.0": {"series": "S"}}""",
            """{"ComicBookInfo/1.0": {"series": "S"}""",
            """{"ComicBookInfo/1.0": "not an object"}""",
            """{"ComicBookInfo/1.0": {"series": "S\x"}}"""
        )) assertNull(comment, ComicBookInfo.find(comment.toByteArray()))
        // Its format is UTF-8: a comment that is not is never read as it.
        assertNull(ComicBookInfo.find("""{"ComicBookInfo/1.0": {"series": "Été"}}""".toByteArray(Charsets.ISO_8859_1)))
        // A second object after one that is not ComicBookInfo is found.
        assertEquals(listOf("Series" to "S"), ComicBookInfo.find("{\"a\": 1}\n{\"ComicBookInfo/1.0\": {\"series\": \"S\"}}".toByteArray())!!.fields)
    }

    @Test
    fun onlyTheFirstSixteenLinesOpeningAnObjectAreTried() {
        val one = "{\"ComicBookInfo/1.0\": {\"series\": \"S\"}}"
        fun after(lines: Int) = ComicBookInfo.find(("{\"a\": [1,\n".repeat(lines) + one).toByteArray())
        assertEquals(listOf("Series" to "S"), after(15)!!.fields)
        assertNull(after(16))
        // Lines not opening one cost nothing.
        assertEquals(listOf("Series" to "S"), ComicBookInfo.find(("text {\n".repeat(100) + one).toByteArray())!!.fields)
    }
}
