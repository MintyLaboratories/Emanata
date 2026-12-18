package minty.emanata.data

import minty.emanata.reader.ComicInfo
import minty.emanata.testing.IcuRegex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The query a book or folder is searched for by. */
class SearchQueryTest {

    @Test
    fun itsPatternsUseNoSyntaxAndroidsIcuRegexRefuses() {
        val patterns = SearchQuery::class.java.declaredFields.filter { it.type == Regex::class.java }
            .map { f -> f.isAccessible = true; (f.get(null) as Regex).pattern }
        assertEquals(4, patterns.size)
        for (p in patterns) assertEquals(p, emptyList<String>(), IcuRegex.problems(p))
        // The pattern that crashed on the device is caught; quantifiers and quoting are not.
        assertTrue(IcuRegex.problems("\\[[^\\]]*]|\\{[^}]*}").isNotEmpty())
        assertTrue(IcuRegex.problems("a}").isNotEmpty())
        assertTrue(IcuRegex.problems("(?U)\\w+").isNotEmpty())
        assertTrue(IcuRegex.problems("\\p{javaLowerCase}").isNotEmpty())
        for (ok in listOf("\\d{2}", "\\d{2,}", "x{1,3}", "\\{a\\}", "\\Q{}\\E", "(?i)a", "(?:a)", "(?<n>a)", "\\p{L}")) {
            assertEquals(ok, emptyList<String>(), IcuRegex.problems(ok))
        }
    }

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
