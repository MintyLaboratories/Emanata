package minty.emanata.data

import minty.emanata.reader.ComicInfo
import org.junit.Assert.assertEquals
import org.junit.Test

/** The query a book or folder is searched for by. */
class SearchQueryTest {

    @Test
    fun aFolderIsSearchedByItsName() {
        assertEquals("Zorp Tales (2019) [x]", SearchQuery.ofFolder(" Zorp Tales (2019) [x] "))
    }

    @Test
    fun aBookWithASeriesIsSearchedBySeriesAndNumber() {
        assertEquals("Zorp Tales 12", SearchQuery.ofBook("zt12 (2019).cbz", ComicInfo(series = " Zorp Tales ", number = "12")))
        assertEquals("Zorp Tales", SearchQuery.ofBook("zt.cbz", ComicInfo(series = "Zorp Tales", number = " ")))
        // No series: the file name decides, whatever the number.
        assertEquals("Quux 3", SearchQuery.ofBook("Quux 3.cbz", ComicInfo(series = " ", number = "9")))
    }

    @Test
    fun aYearEndsTheFileName() {
        assertEquals("Zorp Tales 003 (2019)", SearchQuery.ofBook("Zorp Tales 003 (2019) (Digital) (Zorp-Scans).cbz"))
        assertEquals("Zorp Tales 1999 Annual (1999)", SearchQuery.ofBook("Zorp Tales 1999 Annual (1999) (c2c).cbr"))
        assertEquals("Zorp Tales v01 (of 4) (2020)", SearchQuery.ofBook("[Grp] Zorp Tales v01 (of 4) (2020) (2021).cb7"))
        // A year inside a bracket or brace tag goes with the tag.
        assertEquals("Zorp Tales (2020)", SearchQuery.ofBook("[Scans (2019)] Zorp Tales (2020).cbz"))
        assertEquals("Zorp Tales 01", SearchQuery.ofBook("{HQ (2018)} Zorp Tales 01.cbz"))
        // A name starting with its year: the words after it, without tags.
        assertEquals("Zorp Tales", SearchQuery.ofBook("(2019) Zorp Tales (Digital).cbz"))
        assertEquals("Zorp Tales 01", SearchQuery.ofBook("[Grp] _(2019)_ Zorp_Tales_01.cbz"))
        assertEquals("(2019)", SearchQuery.ofBook("(2019).cbz"))
        // Only years from 1900 to 2099, in parentheses.
        assertEquals("Zorp Tales", SearchQuery.ofBook("Zorp Tales (1899) (2150).pdf"))
    }

    private val anySite = SearchSite("Any", "https://any.example/{q}")
    private val seriesSite = SearchSite("Series", "https://series.example/{q}", seriesOnly = true)

    @Test
    fun aSiteThatListsSeriesOnlyGetsTheSeriesAlone() {
        val info = ComicInfo(series = " Zorp 2099 ", number = "12")
        assertEquals("Zorp 2099 12", SearchQuery.forSite(anySite, "x.cbz", info))
        assertEquals("a series named is sent as it is", "Zorp 2099", SearchQuery.forSite(seriesSite, "x.cbz", info))
        assertEquals("Zorp Tales 7", SearchQuery.forSite(seriesSite, "x.cbz", ComicInfo(series = "Zorp Tales 7", number = "7")))
        // No series: the file name decides.
        assertEquals("Quux 3", SearchQuery.forSite(anySite, "Quux 3.cbz", ComicInfo(series = " ", number = "9")))
        assertEquals("Quux", SearchQuery.forSite(seriesSite, "Quux 3.cbz", ComicInfo(series = " ", number = "9")))
    }

    @Test
    fun aFileNamesTagsAndYearGoBeforeItsNumber() {
        val expected = mapOf(
            "Zorp Tales 003 (2019) (Digital) (Zorp-Scans).cbz" to "Zorp Tales",
            "[Grp] Zorp Tales v01 (of 4) (2020).cb7" to "Zorp Tales",
            "[Grp] Zorp_Tales_-_01.cbz" to "Zorp Tales",
            "Zorp Tales (2019).cbz" to "Zorp Tales",
            "Zorp (Un)bound 3 (2019).cbz" to "Zorp (Un)bound",
            "Zorp Tales 1999 Annual (1999).cbr" to "Zorp Tales 1999 Annual",
            "(2019) Zorp Tales 02.cbz" to "Zorp Tales",
            "Zorp 007 03 (2019).cbz" to "Zorp 007",
            "Zorp (Blorb) (2019).cbz" to "Zorp",
            // Nothing but tags or a number: searched as on any site.
            "(2019).cbz" to "(2019)",
            "[only tags 3].cbz" to "[only tags 3]",
            "012 (2019).cbz" to "012",
        )
        assertEquals(expected, expected.mapValues { (name, _) -> SearchQuery.seriesOfBook(name) })
    }

    @Test
    fun anIssueChapterOrVolumeNumberAtTheEndGoes() {
        val gone = listOf(
            "Zorp 3", "Zorp 003", "Zorp 1202", "Zorp #3", "Zorp # 3", "Zorp#3", "Zorp - 03", "Zorp-003",
            "Zorp v3", "Zorp V03", "Zorp v.3", "Zorp Vol. 3", "Zorp vol3", "Zorp, Volume 3", "Zorp Tome 3",
            "Zorp c12", "Zorp ch.12", "Zorp Ch 12", "Zorp Chapter 12", "Zorp Ep. 12", "Zorp Episode 12", "Zorp Issue #12",
            "Zorp Tomo 3", "Zorp Band 3", "Zorp Bd. 3",
            "Zorp Vols 1-6", "Zorp Vols. 1-6", "Zorp Volumes 1-3", "Zorp Volumes 2 & 3", "Zorp Chs. 1-10", "Zorp Chapters 1 - 10",
            "Zorp Eps 1-2", "Zorp Episodes 1-2", "Zorp Issues 1-6", "Zorp Issues #1-6", "Zorp Tomes 1-2", "Zorp Tomos 1-2",
            // A year only when marked.
            "Zorp v2019", "Zorp #1999",
            // A letter after a clear number.
            "Zorp 003b", "Zorp #3a", "Zorp c012v2",
            // Marked numbers before it.
            "Zorp v02 #05", "Zorp Vol. 2 Ch. 13", "Zorp v02c013", "Zorp v2 13", "Zorp v02 013",
            // Decimals and rising ranges.
            "Zorp 12.5", "Zorp ch 012.5", "Zorp 0.5", "Zorp 1-6", "Zorp 001-006", "Zorp v01-v03", "Zorp v1-3", "Zorp #1-#6", "Zorp 1–6",
            // Spaced ranges: from 1, zero padded alike, or marked.
            "Zorp 1 - 6", "Zorp 1 – 6", "Zorp 1, 2", "Zorp 1 & 2", "Zorp 1 - 12", "Zorp 01 - 02", "Zorp 001 - 006", "Zorp 007 - 012", "Zorp 05 - 100",
            "Zorp v1 - v3", "Zorp Vol. 1 - 6", "Zorp Vol. 2 & 3", "Zorp #1 - #6",
        )
        assertEquals(gone.associateWith { "Zorp" }, gone.associateWith(SearchQuery::withoutNumber))
    }

    @Test
    fun onlyTheLastNumberGoesUnlessThoseBeforeItAreMarked() {
        val expected = mapOf(
            "Zorp 2 03" to "Zorp 2",
            "Zorp 2 - 03" to "Zorp 2",
            "Zorp 2 - 13" to "Zorp 2",
            "Zorp 007 #3" to "Zorp 007",
            "Zorp 007 03" to "Zorp 007",
            "Zorp 007 13" to "Zorp 007",
            "Zorp 007 013" to "Zorp 007",
            "Zorp 007 - 03" to "Zorp 007",
            "Zorp 007 - 13" to "Zorp 007",
            "Zorp 007 v02 #3" to "Zorp 007",
            "Zorp X1 - 06" to "Zorp X1",
            "Zorp 1.1 - 6" to "Zorp 1.1",
            "Zorp Part 1 - 6" to "Zorp Part 1",
            "Zorp 2099 - 12" to "Zorp 2099",
            "Zorp 2099 12" to "Zorp 2099",
            "Zorp Part 2 #03" to "Zorp Part 2",
            "12 Zorps 3" to "12 Zorps",
            "Zorp No. 6 v02" to "Zorp No. 6",
        )
        assertEquals(expected, expected.mapValues { (title, _) -> SearchQuery.withoutNumber(title) })
    }

    @Test
    fun aNumberLikelyPartOfTheTitleStays() {
        val kept = listOf(
            // The whole name, or nothing but digits or a mark before it.
            "300", "012", "300 001", "#3", "v01", "Volume 3", "Chapter 12",
            // At the start, or inside.
            "12 Zorps", "3 Zorp", "Zorp 03 - The Blorb",
            // Years and larger.
            "Zorp 1999", "Zorp 2099", "Zorp 3000", "Zorp 20190102", "Zorp 1234567890123456789012", "Zorp 2019-2020", "Zorp 2019-03",
            // Words that lead up to a number.
            "Zorp No. 6", "Zorp No 6", "Zorp Nº 6", "Zorp № 6", "Zorp Number 9", "Zorp Part 2", "Zorp: Book 2", "Zorp Season 2",
            "Zorp Bk 2", "Zorp Bk. 2", "Zorp Teil 2", "Zorp Parte 2", "Zorp Partie 2", "Zorp Nos. 1-6", "Zorp Parts 1-2", "Zorp Books 1-3", "Zorp Seasons 1-2",
            "Zorp 3 of 4", "Zorp & 7", "Zorp and 7", "Zorp the 7", "Zorp + 1",
            // Part of a word.
            "Zorp 20th", "Zorp 3D", "Zorp 2B", "Zorp 4x4", "Zorp9", "Zorp-9", "Zorp X5", "ZorpV2", "Zorp 100%", "Zorp 7!",
            // Decimals that read as versions or constants, and falling or equal ranges.
            "Zorp 2.0", "Zorp 3.14", "Zorp 1.2.3", "Zorp 24-7", "Zorp 50-50",
            "Zorp", "Zorp IV", "",
        )
        assertEquals(kept.associateWith { it }, kept.associateWith(SearchQuery::withoutNumber))
    }

    @Test
    fun withoutAYearTheExtensionAndTagsGo() {
        assertEquals("Zorp Tales v02", SearchQuery.ofBook("Zorp Tales v02 (of 4) [Scanners] {HQ}.cbr"))
        assertEquals("Zorp Tales - 01", SearchQuery.ofBook("[Grp] Zorp_Tales_-_01.cbz"))
        assertEquals("Zorp Tales", SearchQuery.ofBook("Zorp Tales -  (Digital).zip"))
        // A name that is nothing but tags keeps them rather than search for nothing.
        assertEquals("[only tags]", SearchQuery.ofBook("[only tags].cbz"))
        // Not a book's extension: a dot in the name stays.
        assertEquals("Zorp. Tales", SearchQuery.ofBook("Zorp. Tales"))
    }
}
