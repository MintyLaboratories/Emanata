package minty.emanata.reader

import minty.emanata.data.InsertedPages
import minty.emanata.reader.Spreads.Kind
import minty.emanata.util.NaturalOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** [Spreads] on invented names. */
class SpreadsTest {

    private val portrait = intArrayOf(1300, 2000)
    private val wide = intArrayOf(2620, 2000)

    /** Page names [prefix] + each number of [range], zero-padded to [pad], + [suffix]. */
    private fun run(prefix: String, range: IntRange, pad: Int = 3, suffix: String = "") =
        range.map { prefix + it.toString().padStart(pad, '0') + suffix + ".jpg" }

    /** [names] as an archive lists its pages: in natural order. */
    private fun book(vararg parts: List<String>): List<String> = parts.flatMap { it }.sortedWith(NaturalOrder)

    private fun page(paths: List<String>, stem: String, sizes: List<IntArray?> = emptyList()): Spreads.Page {
        val i = paths.indexOfFirst { Spreads.stemOf(it) == stem }
        assertTrue("no page $stem", i >= 0)
        return Spreads.classify(paths, sizes).pages[i]
    }

    /** The screens of [paths] as `[a|b][c]…`, each page by its stem less [strip]. */
    private fun screens(
        paths: List<String>,
        strip: String,
        sizes: List<IntArray?> = emptyList(),
        options: Spreads.Options = Spreads.Options()
    ): String = Spreads.pair(Spreads.classify(paths, sizes), options).joinToString("") { view ->
        view.joinToString("|", "[", "]") { Spreads.stemOf(paths[it]).removePrefix(strip) }
    }

    private fun sizes(paths: List<String>, wideStems: Set<String>) =
        paths.map { if (Spreads.stemOf(it) in wideStems) wide else portrait }

    // -------------------------------------------------------------- 1, 2, 38

    private val harbor = book(run("Pale Harbor 018-", 0..22), listOf("Pale Harbor 018-023-024.jpg"), run("Pale Harbor 018-", 25..30), listOf("zWave.jpg"))

    @Test
    fun v01_filenameSpreadAfterIssueNumber() {
        val p = page(harbor, "Pale Harbor 018-023-024")
        assertEquals(Kind.SPREAD, p.kind)
        assertEquals(23L, p.number)
        assertEquals(24L, p.last)
    }

    @Test
    fun v02_spreadVotesOddLeftPages() {
        val expected = "[000]" + (1..21 step 2).joinToString("") { "[%03d|%03d]".format(it, it + 1) } +
            "[023-024][025|026][027|028][029|030][zWave]"
        assertEquals(expected, screens(harbor, "Pale Harbor 018-"))
    }

    @Test
    fun v38_portraitFilenameSpreadIsAHalfSpreadAlone() {
        val sizes = harbor.map { portrait }
        assertEquals(Kind.HALF_SPREAD, page(harbor, "Pale Harbor 018-023-024", sizes).kind)
        assertTrue(screens(harbor, "Pale Harbor 018-", sizes).contains("[021|022][023-024][025|026]"))
    }

    // -------------------------------------------------------------- 3, 4, 36, 37

    private val gate = book(run("Iron Gate 001-", 0..30))

    @Test
    fun v03_issuePageNamesAreNotSpreads() {
        val p = page(gate, "Iron Gate 001-002")
        assertEquals(Kind.STORY, p.kind)
        assertEquals(2L, p.number)
    }

    @Test
    fun v04_defaultParityStartsAfterTheCover() {
        val expected = "[000]" + (1..29 step 2).joinToString("") { "[%03d|%03d]".format(it, it + 1) }
        assertEquals(expected, screens(gate, "Iron Gate 001-"))
    }

    @Test
    fun v36_widePageWithItsNextNumberMissingIsAWideSpread() {
        val paths = book(run("Iron Gate 001-", 0..12), run("Iron Gate 001-", 14..30))
        val sizes = sizes(paths, setOf("Iron Gate 001-012"))
        val p = page(paths, "Iron Gate 001-012", sizes)
        assertEquals(Kind.SPREAD_WIDE, p.kind)
        assertEquals(13L, p.last)
        // It votes even: 2|3 … 10|11, so the story before it starts with page 1 alone.
        assertTrue(screens(paths, "Iron Gate 001-", sizes).startsWith("[000][001][002|003]"))
        assertTrue(screens(paths, "Iron Gate 001-", sizes).contains("[010|011][012][014|015]"))
    }

    @Test
    fun v37_widePageWithItsNextNumberPresentIsWideAndPairingRestarts() {
        val sizes = sizes(gate, setOf("Iron Gate 001-012"))
        assertEquals(Kind.WIDE, page(gate, "Iron Gate 001-012", sizes).kind)
        assertTrue(screens(gate, "Iron Gate 001-", sizes).contains("[009|010][011][012][013|014]"))
    }

    // -------------------------------------------------------------- 5, 6

    @Test
    fun v05_spreadVoteOverridesTheDefault() {
        val paths = book(run("Sky Lanterns v1-", 0..1), listOf("Sky Lanterns v1-002-003.jpg"), run("Sky Lanterns v1-", 4..6))
        assertEquals(Kind.SPREAD, page(paths, "Sky Lanterns v1-002-003").kind)
        assertEquals("[000][001][002-003][004|005][006]", screens(paths, "Sky Lanterns v1-"))
    }

    @Test
    fun v06_spreadAndTrailingTag() {
        val paths = book(run("Complete-Night-Watch-", 1..31), listOf("Complete-Night-Watch-032-033.jpg"), run("Complete-Night-Watch-", 34..148), listOf("zzzz.jpg"))
        val p = page(paths, "Complete-Night-Watch-032-033")
        assertEquals(Kind.SPREAD, p.kind)
        assertEquals(32L, p.number)
        assertEquals(Kind.TAG, page(paths, "zzzz").kind)
    }

    // -------------------------------------------------------------- 7, 8, 9, 10, 11

    @Test
    fun v07_prefixedRangeIgnoresNumbersInTrailingTags() {
        val tail = " [Pub] [Digital] [t4g2x] {HQ}"
        val paths = book(run("Silver Thread - c005 (v01) - p", 186..189, suffix = tail), listOf("Silver Thread - c005 (v01) - p190-p191$tail.jpg"), run("Silver Thread - c005 (v01) - p", 192..195, suffix = tail))
        val p = page(paths, "Silver Thread - c005 (v01) - p190-p191$tail")
        assertEquals(Kind.SPREAD, p.kind)
        assertEquals(190L, p.number)
        assertEquals(191L, p.last)
    }

    private val omnibusTail = " [dig] [Old Title (1989) - c033]"
    private fun chapter(c: String, letter: String, range: IntRange) = run("Omnibus - $c (v01) - $letter", range, suffix = omnibusTail)

    @Test
    fun v08_paddingDifferenceInsideARangeIsIgnored() {
        val paths = book(chapter("c034", "p", 800..807), listOf("Omnibus - c034 (v01) - p808-0809$omnibusTail.jpg"), chapter("c034", "p", 810..815))
        val p = page(paths, "Omnibus - c034 (v01) - p808-0809$omnibusTail")
        assertEquals(Kind.SPREAD, p.kind)
        assertEquals(809L, p.last)
    }

    @Test
    fun v09_v11_prefixLetterQAndBackCover() {
        val paths = book(
            chapter("c042", "q", 1050..1055), listOf("Omnibus - c042 (v01) - q1056-1057$omnibusTail.jpg"),
            chapter("c042", "q", 1058..1064), listOf("Omnibus - c042 (v01) - q1065 [Cover]$omnibusTail.jpg")
        )
        assertEquals(Kind.SPREAD, page(paths, "Omnibus - c042 (v01) - q1056-1057$omnibusTail").kind)
        assertEquals(Kind.BACK_COVER, page(paths, "Omnibus - c042 (v01) - q1065 [Cover]$omnibusTail").kind)
    }

    @Test
    fun v10_pageZeroIsTheFrontCover() {
        val paths = book(listOf("Omnibus - c001 (v01) - p000 [Cover]$omnibusTail.jpg"), chapter("c001", "p", 1..8))
        assertEquals(Kind.FRONT_COVER, page(paths, "Omnibus - c001 (v01) - p000 [Cover]$omnibusTail").kind)
    }

    @Test
    fun chaptersSharingOneNumberingAreOneGroup() {
        val paths = book(chapter("c034", "p", 800..807), chapter("c035", "p", 808..815))
        val a = Spreads.classify(paths)
        assertNotEquals(a.pages.first().family, a.pages.last().family)
        assertEquals(a.pages.first().group, a.pages.last().group)
        // No break at the chapter change: 806|807 then 808|809 by the page numbers.
        assertTrue(screens(paths, "Omnibus - ", options = Spreads.Options(coverAlone = false)).contains("[c034 (v01) - p806$omnibusTail|c034 (v01) - p807$omnibusTail][c035 (v01) - p808$omnibusTail|"))
    }

    // -------------------------------------------------------------- 12, 13, 14

    @Test
    fun v12_plusSeparator() {
        val paths = book(run("MarigoldSketches01-1-", 1..21, pad = 2), listOf("MarigoldSketches01-1-22+23.jpg"), run("MarigoldSketches01-1-", 24..44, pad = 2))
        val p = page(paths, "MarigoldSketches01-1-22+23")
        assertEquals(Kind.SPREAD, p.kind)
        assertEquals(22L, p.number)
    }

    private val suffixed = book(run("", 1..64, suffix = "s"), listOf("065-066s.jpg"), run("", 67..97, suffix = "s"))

    @Test
    fun v13_constantSuffix() {
        val p = page(suffixed, "065-066s")
        assertEquals(Kind.SPREAD, p.kind)
        assertEquals(66L, p.last)
    }

    @Test
    fun v14_constantSuffixIsNotAnInsertedPage() {
        val p = page(suffixed, "097s")
        assertEquals(Kind.STORY, p.kind)
        assertEquals(97L, p.number)
    }

    // -------------------------------------------------------------- 15, 16, 17

    private val signal = book(
        run("Deep Signal 001 - ", 0..7), listOf("Deep Signal 001 - 008-009.jpg"), run("Deep Signal 001 - ", 10..35),
        run("Deep Signal 006 (2025) (Digital) (Group-Team) ", 0..30, pad = 5)
    )

    @Test
    fun v15_spreadInsideOneIssueOfAMergedBook() {
        assertEquals(Kind.SPREAD, page(signal, "Deep Signal 001 - 008-009").kind)
    }

    @Test
    fun v16_anotherIssueIsAnotherFamily() {
        val p = page(signal, "Deep Signal 006 (2025) (Digital) (Group-Team) 00023")
        assertEquals(Kind.STORY, p.kind)
        assertEquals(23L, p.number)
        val first = page(signal, "Deep Signal 001 - 035")
        assertNotEquals(first.family, p.family)
        assertNotEquals(first.group, p.group)
    }

    @Test
    fun v17_fourDigitRange() {
        val paths = book(run("Lost Rounds - Deluxe Edition-", 1..2, pad = 4), listOf("Lost Rounds - Deluxe Edition-0003-0004.jpg"), run("Lost Rounds - Deluxe Edition-", 5..12, pad = 4))
        assertEquals(Kind.SPREAD, page(paths, "Lost Rounds - Deluxe Edition-0003-0004").kind)
    }

    // -------------------------------------------------------------- 18, 19, 20, 21, 22

    @Test
    fun v18_dualNumberingIsNotASpread() {
        val paths = book((100..140).map { "Grand Rivals v01 (2014) (Digital) (Group)-$it-0$it.jpg" })
        val p = page(paths, "Grand Rivals v01 (2014) (Digital) (Group)-137-0137")
        assertEquals(Kind.STORY, p.kind)
        assertEquals(137L, p.number)
    }

    @Test
    fun v19_dualNumberingOffByOneIsNotASpread() {
        val paths = book((100..120).map { "2The-Story-v02-$it-0${it - 1}.jpg" })
        assertEquals(Kind.STORY, page(paths, "2The-Story-v02-108-0107").kind)
    }

    @Test
    fun v20_everyPageOneHigherIsDualNumbering() {
        val paths = book((10..30).map { "X-%03d-%04d.jpg".format(it, it + 1) })
        val a = Spreads.classify(paths)
        assertTrue(a.pages.none { it.kind == Kind.SPREAD || it.kind == Kind.HALF_SPREAD })
    }

    @Test
    fun v21_yearRangeIsNotAPageNumber() {
        val paths = book(run("Stone Weights ( 2011 -2012)-", 1..190))
        val p = page(paths, "Stone Weights ( 2011 -2012)-189")
        assertEquals(Kind.STORY, p.kind)
        assertEquals(189L, p.number)
    }

    @Test
    fun v22_aLoneRangeNameIsAnExtra() {
        val paths = book(run("Book-", 1..10), listOf("P00001 - P00500 A1.jpg"))
        assertEquals(Kind.EXTRA, page(paths, "P00001 - P00500 A1").kind)
    }

    // -------------------------------------------------------------- 23, 24, 39

    @Test
    fun v23_insertedPageStandsAloneAndKeepsParity() {
        val paths = book(run("Dry Plains-", 0..168), listOf("Dry Plains-156b.jpg"))
        assertEquals("Dry Plains-156b", Spreads.stemOf(paths[157]))
        assertEquals(Kind.INSERTED, page(paths, "Dry Plains-156b").kind)
        val s = screens(paths, "Dry Plains-")
        assertTrue(s, s.contains("[155|156][156b][157|158]"))
    }

    @Test
    fun v24_spreadRightAfterTheCover() {
        val paths = book(listOf("Dry Plains-000.jpg", "Dry Plains-001-002.jpg"), run("Dry Plains-", 3..20))
        val p = page(paths, "Dry Plains-001-002")
        assertEquals(Kind.SPREAD, p.kind)
        assertTrue(screens(paths, "Dry Plains-").startsWith("[000][001-002][003|004]"))
    }

    @Test
    fun v39_v40_naturalOrderComparesStems() {
        assertEquals(
            listOf("Dry Plains-000.jpg", "Dry Plains-001-002.jpg", "Dry Plains-003.jpg"),
            listOf("Dry Plains-003.jpg", "Dry Plains-001-002.jpg", "Dry Plains-000.jpg").sortedWith(NaturalOrder)
        )
        assertEquals(listOf("C - p999.jpg", "C - q1064.jpg"), listOf("C - q1064.jpg", "C - p999.jpg").sortedWith(NaturalOrder))
    }

    // -------------------------------------------------------------- 25, 26, 27, 28

    @Test
    fun v25_variantCoverBlock() {
        val paths = book(
            listOf("Bright Pals # 001 - 000a Cover A.jpg", "Bright Pals # 001 - 000b Cover B.jpg", "Bright Pals # 001 - 000c Cover B.jpg", "Bright Pals # 001 - 000d Cover RI.jpg"),
            run("Bright Pals # 001 - ", 1..26)
        )
        assertEquals(Kind.FRONT_COVER, page(paths, "Bright Pals # 001 - 000a Cover A").kind)
        assertEquals(Kind.VARIANT_COVER, page(paths, "Bright Pals # 001 - 000c Cover B").kind)
        assertTrue(screens(paths, "Bright Pals # 001 - ").startsWith("[000a Cover A][000b Cover B][000c Cover B][000d Cover RI][001|002]"))
    }

    @Test
    fun v26_v27_suffixedCoversSortAndClassify() {
        val covers = listOf("001a", "001b", "001b2 Cover B textless", "001c", "001d", "001e", "001k1 alt", "001k12 alt").map { "Bright Tales # 005 - $it.jpg" }
        val paths = book(covers, run("Bright Tales # 005 - ", 2..24))
        val stems = paths.map { Spreads.stemOf(it).removePrefix("Bright Tales # 005 - ") }
        assertTrue(stems.indexOf("001b") < stems.indexOf("001b2 Cover B textless"))
        assertTrue(stems.indexOf("001b2 Cover B textless") < stems.indexOf("001c"))
        assertTrue(stems.indexOf("001k1 alt") < stems.indexOf("001k12 alt"))
        assertEquals(Kind.VARIANT_COVER, page(paths, "Bright Tales # 005 - 001b2 Cover B textless").kind)
        assertEquals(Kind.FRONT_COVER, page(paths, "Bright Tales # 005 - 001a").kind)
    }

    @Test
    fun v28_underscoreCoverSortsFirst() {
        val paths = book(listOf("Bright Days # 31 - 000a.jpg", "Bright Days # 31 - 000_ Promo.jpg", "Bright Days # 31 - 000b.jpg"), run("Bright Days # 31 - ", 1..20))
        assertEquals("Bright Days # 31 - 000_ Promo", Spreads.stemOf(paths[0]))
        assertTrue(page(paths, "Bright Days # 31 - 000_ Promo").cover)
        assertTrue(page(paths, "Bright Days # 31 - 000a").cover)
    }

    // -------------------------------------------------------------- 29, 30

    @Test
    fun v29_scannerTags() {
        val tags = listOf("zzzz", "ZZZZZ", "zA-Note", "zzzQzzz", "zWave", "zztag-alpha-beta", "zztag-beta-gamma2", "zzzzz - Group-Team")
        for (tag in tags) {
            val paths = book(run("Tag Test-", 1..20), listOf("$tag.jpg"))
            assertEquals(tag, Kind.TAG, page(paths, tag).kind)
        }
        // Mid-book or lowercase second letter: not a tag.
        val paths = book(run("Tag Test-", 1..20), listOf("zombie walk.jpg"))
        assertEquals(Kind.EXTRA, page(paths, "zombie walk").kind)
    }

    @Test
    fun trailingTagsAreTheTagsEndingANumberedBook() {
        val paths = book(run("Tag Test-", 1..20), listOf("zzzz.jpg", "zWave.jpg"))
        assertEquals(setOf(20, 21), Spreads.trailingTags(paths))
        // A tag page before another folder's numbered pages stays: only the book's own end goes.
        val chapters = run("A/Tag Test-", 1..10) + listOf("A/zzzz.jpg") + run("B/Tag Test-", 11..20) + listOf("B/zzzz.jpg")
        assertEquals(setOf(21), Spreads.trailingTags(chapters))
        // No numbered page: nothing is left out.
        assertEquals(emptySet<Int>(), Spreads.trailingTags(listOf("Front.jpg", "Middle.jpg", "zzzz.jpg")))
        assertEquals(emptySet<Int>(), Spreads.trailingTags(listOf("zzzz.jpg", "zWave.jpg")))
        // Not tags: a lowercase second letter, and `xsou2`-style names.
        assertEquals(emptySet<Int>(), Spreads.trailingTags(book(run("Tag Test-", 1..20), listOf("zombie walk.jpg"))))
        assertEquals(emptySet<Int>(), Spreads.trailingTags(book(run("Tag Test-", 1..20), listOf("xsou2.jpg"))))
    }

    @Test
    fun v30_coverGalleryPagesAreExtras() {
        val gallery = listOf("Cover Artist box", "2nd Printing B", "promo_cover_2014")
        val paths = book(run("Bright Days # 001 - ", 0..24)) + gallery.map { "$it.jpg" }
        for (g in gallery) assertEquals(g, Kind.EXTRA, page(paths, g).kind)
    }

    // -------------------------------------------------------------- 31 to 35

    @Test
    fun v31_constantNumberPairIsNotThePageNumber() {
        val paths = book(listOf("Twenty Pub 20-20 - 000a.jpg", "Twenty Pub 20-20 - 000b.jpg"), run("Twenty Pub 20-20 - ", 1..25))
        val p = page(paths, "Twenty Pub 20-20 - 025")
        assertEquals(Kind.STORY, p.kind)
        assertEquals(25L, p.number)
    }

    @Test
    fun v32_issueThenPage() {
        val paths = book(run("Brass Lab - Tales 007-", 1..20))
        val p = page(paths, "Brass Lab - Tales 007-008")
        assertEquals(Kind.STORY, p.kind)
        assertEquals(8L, p.number)
    }

    @Test
    fun v33_v34_textAfterTheRangeDoesNotMatter() {
        val three = book(run("Fine Hound 3 03-", 1..10, suffix = "_result"), listOf("Fine Hound 3 03-011-012_result.jpg"), run("Fine Hound 3 03-", 13..30, suffix = "_result"))
        val p = page(three, "Fine Hound 3 03-011-012_result")
        assertEquals(Kind.SPREAD, p.kind)
        assertEquals(11L, p.number)
        val two = book(run("Fine Hound 2 04-", 1..32, suffix = "_result"), listOf("Fine Hound 2 04-033-034.jpg"), run("Fine Hound 2 04-", 35..50, suffix = "_result"))
        assertEquals(Kind.SPREAD, page(two, "Fine Hound 2 04-033-034").kind)
    }

    @Test
    fun v35_pageNumberAfterTags() {
        val paths = book(run("Oakfield 001 (1991) (Digital-HD) (color) (Group-Team) ", 1..30))
        val p = page(paths, "Oakfield 001 (1991) (Digital-HD) (color) (Group-Team) 025")
        assertEquals(Kind.STORY, p.kind)
        assertEquals(25L, p.number)
    }

    // -------------------------------------------------------------- options and fallbacks

    @Test
    fun firstPageAloneThenPairsFromTheSecond() {
        val paths = book(run("page", 1..7, pad = 2))
        assertEquals("[01][02|03][04|05][06|07]", screens(paths, "page"))
    }

    @Test
    fun coverAloneOffPairsTheFirstPage() {
        val paths = book(run("page", 1..7, pad = 2))
        assertEquals("[01|02][03|04][05|06][07]", screens(paths, "page", options = Spreads.Options(coverAlone = false)))
    }

    @Test
    fun anUnnumberedFirstPagePairsWithFirstPageAloneOff() {
        val paths = book(listOf("Tale - cover.jpg"), run("Tale - p", 1..7, pad = 2))
        assertEquals(Kind.FRONT_MATTER, page(paths, "Tale - cover").kind)
        assertEquals("[cover][p01|p02][p03|p04][p05|p06][p07]", screens(paths, "Tale - "))
        assertEquals("[cover|p01][p02|p03][p04|p05][p06|p07]", screens(paths, "Tale - ", options = Spreads.Options(coverAlone = false)))
    }

    @Test
    fun aFirstPageInAnotherFolderPairsWithFirstPageAloneOff() {
        val paths = listOf("cover.jpg") + run("pages/Tale - p", 1..5, pad = 2)
        assertEquals("[cover][p01|p02][p03|p04][p05]", screens(paths, "Tale - "))
        assertEquals("[cover|p01][p02|p03][p04|p05]", screens(paths, "Tale - ", options = Spreads.Options(coverAlone = false)))
        // Before unnumbered pages, the first page joins their run by position.
        val plain = listOf("cover.jpg", "pages/alpha.jpg", "pages/bravo.jpg", "pages/charlie.jpg")
        assertEquals("[cover|alpha][bravo|charlie]", screens(plain, "", options = Spreads.Options(coverAlone = false)))
    }

    @Test
    fun aSpreadVoteSetsTheFirstRunsPairsWhateverTheFirstPage() {
        // The spread 04-05 votes even left pages, page 02 included: with the first page alone,
        // page 01 shows alone too; with it off, the first page pairs.
        val paths = book(run("page", 0..3, pad = 2), listOf("page04-05.jpg"), run("page", 6..7, pad = 2))
        assertEquals("[00][01][02|03][04-05][06|07]", screens(paths, "page"))
        assertEquals("[00|01][02|03][04-05][06|07]", screens(paths, "page", options = Spreads.Options(coverAlone = false)))
    }

    @Test
    fun aFirstPageNotNumberedJustBeforeTheSecondPairsWithFirstPageAloneOff() {
        val off = Spreads.Options(coverAlone = false)
        // A variant cover of the same number.
        val variant = book(listOf("Tale 000.jpg", "Tale 000b.jpg"), run("Tale ", 1..7))
        assertEquals(Kind.VARIANT_COVER, page(variant, "Tale 000b").kind)
        assertEquals("[000][000b][001|002][003|004][005|006][007]", screens(variant, "Tale "))
        assertEquals("[000|000b][001|002][003|004][005|006][007]", screens(variant, "Tale ", options = off))
        // The same number twice.
        val twice = book(listOf("Tale 001.jpg", "Tale 001 cover.jpg"), run("Tale ", 2..7))
        assertEquals("[001][001 cover][002|003][004|005][006|007]", screens(twice, "Tale "))
        assertEquals("[001|001 cover][002|003][004|005][006|007]", screens(twice, "Tale ", options = off))
        // A gap in the numbers.
        val gap = book(listOf("Tale 000.jpg"), run("Tale ", 2..9))
        assertEquals("[000][002|003][004|005][006|007][008|009]", screens(gap, "Tale "))
        assertEquals("[000|002][003|004][005|006][007|008][009]", screens(gap, "Tale ", options = off))
    }

    @Test
    fun spreadVotesStillCountWhenTheSecondPageIsNumberedZero() {
        // The spread 006-007 votes even left pages: after the first two pages, 001 shows alone.
        val paths = listOf("cover.jpg") + book(run("Tale - ", 0..5), listOf("Tale - 006-007.jpg"), run("Tale - ", 8..11))
        assertEquals(
            "[cover|000][001][002|003][004|005][006-007][008|009][010|011]",
            screens(paths, "Tale - ", options = Spreads.Options(coverAlone = false))
        )
    }

    @Test
    fun firstPageAloneOffPairsOnlyTheFirstCover() {
        val paths = book(
            listOf("Omnibus - c001 (v01) - p000 [Cover]$omnibusTail.jpg"), chapter("c001", "p", 1..6),
            listOf("Omnibus - c002 (v01) - p000 [Cover]$omnibusTail.jpg"), chapter("c002", "p", 1..6)
        )
        val off = screens(paths, "Omnibus - ", options = Spreads.Options(coverAlone = false)).replace(omnibusTail, "").replace(" (v01) - ", " ")
        assertEquals("[c001 p000 [Cover]|c001 p001][c001 p002|c001 p003][c001 p004|c001 p005][c001 p006][c002 p000 [Cover]][c002 p001|c002 p002][c002 p003|c002 p004][c002 p005|c002 p006]", off)
    }

    @Test
    fun unnumberedPagesPairByPosition() {
        val paths = listOf("alpha.jpg", "bravo.jpg", "charlie.jpg", "delta.jpg", "echo.jpg")
        assertEquals("[alpha][bravo|charlie][delta|echo]", screens(paths, ""))
    }

    @Test
    fun wideFirstPageIsAloneAndNotPairedWithPageTwo() {
        val paths = book(run("Fold Test 01 - ", 1..9, pad = 2))
        val sizes = sizes(paths, setOf("Fold Test 01 - 01"))
        assertEquals(Kind.WIDE, page(paths, "Fold Test 01 - 01", sizes).kind)
        assertTrue(screens(paths, "Fold Test 01 - ", sizes).startsWith("[01][02|03]"))
        assertTrue(screens(paths, "Fold Test 01 - ", sizes, Spreads.Options(coverAlone = false)).startsWith("[01][02|03]"))
    }

    @Test
    fun wideCoverIsAloneWithFirstPageAloneOff() {
        val paths = book(run("Fold Test 02 - ", 0..9))
        val sizes = sizes(paths, setOf("Fold Test 02 - 000"))
        assertEquals(Kind.FRONT_COVER, page(paths, "Fold Test 02 - 000", sizes).kind)
        assertTrue(screens(paths, "Fold Test 02 - ", sizes, Spreads.Options(coverAlone = false)).startsWith("[000][001|002]"))
    }

    @Test
    fun widePageNamedAsCoverIsAloneWithFirstPageAloneOff() {
        val paths = book(listOf("Fold Test 03 - 01 cover.jpg"), run("Fold Test 03 - ", 2..9, pad = 2))
        val sizes = sizes(paths, setOf("Fold Test 03 - 01 cover"))
        assertEquals(Kind.FRONT_COVER, page(paths, "Fold Test 03 - 01 cover", sizes).kind)
        assertTrue(screens(paths, "Fold Test 03 - ", sizes, Spreads.Options(coverAlone = false)).startsWith("[01 cover][02|03]"))
    }

    @Test
    fun folderChangeBreaksPairing() {
        val paths = book(run("one/page", 1..3, pad = 2), run("two/page", 1..4, pad = 2))
        val views = Spreads.pair(Spreads.classify(paths), Spreads.Options(coverAlone = false))
        assertEquals(listOf(listOf(0, 1), listOf(2), listOf(3, 4), listOf(5, 6)), views.map { it.toList() })
    }

    @Test
    fun tallPagesNeverShareAScreen() {
        val paths = book(run("page", 1..6, pad = 2))
        val views = Spreads.pair(Spreads.classify(paths), Spreads.Options(coverAlone = false, alone = setOf(2)))
        assertEquals(listOf(listOf(0, 1), listOf(2), listOf(3, 4), listOf(5)), views.map { it.toList() })
    }

    @Test
    fun aPageShownAloneBreaksItsRun() {
        val paths = book(run("page", 1..9, pad = 2))
        assertEquals("[01][02|03][04][05|06][07|08][09]", screens(paths, "page", options = Spreads.Options(alone = setOf(3))))
        // Merging in one-page reading leaves it alone too.
        val match = SpreadSeams.Verdict(SpreadSeams.Seam.MATCH, 0.9)
        val seams = List(paths.size) { if (it == 3) match else null }
        val a = Spreads.classify(paths)
        assertEquals(listOf(3, 4), Spreads.merge(a, Spreads.Options(seams = seams))[3].toList())
        assertEquals(listOf(3), Spreads.merge(a, Spreads.Options(seams = seams, alone = setOf(3)))[3].toList())
    }

    @Test
    fun aPagePairedWithTheNextSharesItsScreenAndTheRunAfterStartsOnTheLeft() {
        val paths = book(run("page", 1..9, pad = 2))
        assertEquals("[01][02][03|04][05|06][07|08][09]", screens(paths, "page", options = Spreads.Options(paired = setOf(2))))
        // Whatever seams say of the run after it.
        val match = SpreadSeams.Verdict(SpreadSeams.Seam.MATCH, 0.9)
        val seams = List(paths.size) { if (it == 5) match else null }
        val options = Spreads.Options(seams = seams, visited = setOf(5), paired = setOf(2))
        assertEquals("[01][02][03|04][05|06][07|08][09]", screens(paths, "page", options = options))
        // A cover shown alone by default pairs when asked; pairs that overlap keep the first.
        assertEquals("[01|02][03|04][05|06][07|08][09]", screens(paths, "page", options = Spreads.Options(paired = setOf(0))))
        assertEquals("[01][02][03|04][05|06][07|08][09]", screens(paths, "page", options = Spreads.Options(paired = setOf(2, 3, 8))))
        // Unnumbered pages likewise.
        val loose = listOf("alpha.jpg", "bravo.jpg", "charlie.jpg", "delta.jpg", "echo.jpg")
        assertEquals("[alpha][bravo][charlie|delta][echo]", screens(loose, "", options = Spreads.Options(paired = setOf(2))))
    }

    @Test
    fun pairsChosenHoldInLandscapeBooksAndOnePageReading() {
        val paths = book(run("strip", 1..6, pad = 2))
        val landscape = Spreads.classify(paths, paths.map { wide })
        assertEquals(listOf(listOf(0), listOf(1, 2), listOf(3), listOf(4), listOf(5)), Spreads.pair(landscape, Spreads.Options(paired = setOf(1))).map { it.toList() })
        val a = Spreads.classify(book(run("page", 1..5, pad = 2)))
        val options = Spreads.Options(paired = setOf(2))
        val views = Spreads.merge(a, options)
        assertEquals(listOf(listOf(0), listOf(1), listOf(2, 3), listOf(4)), views.map { it.toList() })
        // Not one picture unless its seam says so.
        assertTrue(Spreads.joined(views, options).isEmpty())
    }

    @Test
    fun mostlyWideBookIsReadOneAtATime() {
        val paths = book(run("strip", 1..10, pad = 2))
        val a = Spreads.classify(paths, paths.map { wide })
        assertTrue(a.landscape)
        assertEquals(10, Spreads.pair(a).size)
        assertFalse(a.splittable(4))
    }

    @Test
    fun aMostlyWideBookOpeningOnTwoPortraitPagesShowsThemAlone() {
        val paths = book(run("strip", 1..10, pad = 2))
        val a = Spreads.classify(paths, List(10) { if (it < 2) portrait else wide })
        assertTrue(a.landscape)
        assertEquals(paths.indices.map { listOf(it) }, Spreads.pair(a, Spreads.Options(coverAlone = false)).map { it.toList() })
    }

    @Test
    fun aFewKnownWidePagesAreNoLandscapeBook() {
        val paths = book(run("page", 1..10, pad = 2))
        // Two wide pages and one portrait known at opening: two spreads, not a landscape book.
        val opening = List(10) { i -> if (i in 3..5) (if (i == 3) portrait else wide) else null }
        val a = Spreads.classify(paths, opening)
        assertFalse(a.landscape)
        assertTrue(a.splittable(4))
        // Five known, all wide: landscape.
        assertTrue(Spreads.classify(paths, List(10) { i -> if (i in 2..6) wide else null }).landscape)
        // A shorter book is judged on all its pages.
        assertTrue(Spreads.classify(book(run("page", 1..3, pad = 2)), List(3) { wide }).landscape)
    }

    @Test
    fun onlyWideSpreadsAfterTheFirstPageSplit() {
        val sizes = sizes(gate, setOf("Iron Gate 001-000", "Iron Gate 001-012"))
        val a = Spreads.classify(gate, sizes)
        assertTrue(a.splittable(12))
        assertFalse(a.splittable(0))
        assertFalse(a.splittable(11))
        assertTrue(a.wide(0))
    }

    @Test
    fun everyPageIsShownOnceInOrder() {
        for (paths in listOf(harbor, gate, signal, suffixed)) {
            val views = Spreads.pair(Spreads.classify(paths))
            assertEquals(paths.indices.toList(), views.flatMap { it.toList() })
        }
    }

    // -------------------------------------------------------------- seams

    private val match = SpreadSeams.Verdict(SpreadSeams.Seam.MATCH, 0.9)
    private val weakMatch = SpreadSeams.Verdict(SpreadSeams.Seam.MATCH, 0.4)
    private val noMatch = SpreadSeams.Verdict(SpreadSeams.Seam.NO_MATCH, 1.0)

    /** Seams after each of [count] pages: [matches] at the pages given, the rest not matching. */
    private fun seams(count: Int, matches: Map<Int, SpreadSeams.Verdict>): List<SpreadSeams.Verdict?> =
        List(count) { matches[it] ?: noMatch }

    @Test
    fun aMatchingSeamAcrossTwoScreensShiftsTheRun() {
        val paths = book(run("page", 1..9, pad = 2))
        assertEquals("[01][02|03][04|05][06|07][08|09]", screens(paths, "page"))
        // page03 runs on into page04: they share a screen, the reader being near.
        val options = Spreads.Options(seams = seams(paths.size, mapOf(2 to match)), visited = setOf(0))
        assertEquals("[01][02][03|04][05|06][07|08][09]", screens(paths, "page", options = options))
        // A seam that agrees with the pairing changes nothing.
        assertEquals("[01][02|03][04|05][06|07][08|09]", screens(paths, "page", options = Spreads.Options(seams = seams(paths.size, mapOf(3 to match)))))
    }

    @Test
    fun aWeakLoneMatchOrMixedMatchesChangeNothing() {
        val paths = book(run("page", 1..9, pad = 2))
        val plain = "[01][02|03][04|05][06|07][08|09]"
        assertEquals(plain, screens(paths, "page", options = Spreads.Options(seams = seams(paths.size, mapOf(2 to weakMatch)))))
        // Two say shift, one says not: not three times as many.
        assertEquals(plain, screens(paths, "page", options = Spreads.Options(seams = seams(paths.size, mapOf(2 to match, 4 to match, 3 to match)))))
        // Two weak ones together do tell.
        assertEquals("[01][02][03|04][05|06][07|08][09]", screens(paths, "page", options = Spreads.Options(seams = seams(paths.size, mapOf(2 to weakMatch, 4 to weakMatch)))))
    }

    @Test
    fun aLoneStrongMatchSettlesItsRunOnlyNearTheReader() {
        val paths = book(run("page", 1..30, pad = 2))
        val plain = screens(paths, "page")
        assertTrue(plain.startsWith("[01][02|03][04|05]"))
        // page21 runs on into page22, against the pairing by number.
        val lone = Spreads.Options(seams = seams(paths.size, mapOf(20 to match)))
        assertEquals(plain, screens(paths, "page", options = lone))
        assertEquals(plain, screens(paths, "page", options = lone.copy(visited = setOf(0, 1, 2))))
        val shifted = "[01][02][03|04][05|06]"
        assertTrue(screens(paths, "page", options = lone.copy(visited = setOf(20 - Spreads.NEAR))).startsWith(shifted))
        assertTrue(screens(paths, "page", options = lone.copy(visited = setOf(21 + Spreads.NEAR))).startsWith(shifted))
        assertEquals(plain, screens(paths, "page", options = lone.copy(visited = setOf(22 + Spreads.NEAR))))
        // A second match settles it wherever the reader is.
        val two = Spreads.Options(seams = seams(paths.size, mapOf(20 to match, 24 to weakMatch)))
        assertTrue(screens(paths, "page", options = two).startsWith(shifted))
    }

    @Test
    fun withTheFirstPageNotAloneSeamsPairThePagesAfterTheFirstTwo() {
        val paths = book(run("page", 1..9, pad = 2))
        val off = Spreads.Options(coverAlone = false)
        assertEquals("[01|02][03|04][05|06][07|08][09]", screens(paths, "page", options = off))
        // 04 runs on into 05 and 06 into 07: page 03 shows alone so they share screens.
        val joined = off.copy(seams = seams(paths.size, mapOf(3 to match, 5 to match)))
        assertEquals("[01|02][03][04|05][06|07][08|09]", screens(paths, "page", options = joined))
        // 02 runs on into 03: the first two pages stay together, and it does not count for the pages after.
        val across = off.copy(seams = seams(paths.size, mapOf(1 to match, 3 to weakMatch)), visited = setOf(0))
        assertEquals("[01|02][03|04][05|06][07|08][09]", screens(paths, "page", options = across))
    }

    @Test
    fun withTheFirstPageNotAloneSpreadVotesPairThePagesAfterTheFirstTwo() {
        // The spread votes odd left pages: 002 shows alone, the first two pages share a screen.
        val off = Spreads.Options(coverAlone = false)
        val expected = "[000|001][002]" + (3..21 step 2).joinToString("") { "[%03d|%03d]".format(it, it + 1) } + "[023-024][025|026][027|028][029|030][zWave]"
        assertEquals(expected, screens(harbor, "Pale Harbor 018-", options = off))
        // Without the spread, the first page pairs.
        val plain = book(run("Pale Harbor 018-", 0..8))
        assertEquals("[000|001][002|003][004|005][006|007][008]", screens(plain, "Pale Harbor 018-", options = off))
        assertEquals("[000][001|002][003|004][005|006][007|008]", screens(plain, "Pale Harbor 018-"))
    }

    // -------------------------------------------------------------- first screen

    /** What the first or second page of a book is, for the first-screen rule. */
    private enum class Opening { ORDINARY, COVER, EXTRA, WIDE, SPREAD }

    /**
     * A book opening on [first] and [second], then [tail] story pages; with [votes], four times
     * a wide filename spread and two story pages after them. A spread right before another is
     * told by its shape only, so that one is wide.
     */
    private fun opening(first: Opening, second: Opening, tail: Int, votes: Boolean): Spreads.Analysis {
        val names = ArrayList<String>()
        val sizes = ArrayList<IntArray?>()
        var number = 1
        fun add(page: Opening, wideFile: Boolean = page == Opening.WIDE) {
            val n = "%02d".format(number)
            names += when (page) {
                Opening.ORDINARY, Opening.WIDE -> "T $n.jpg"
                Opening.COVER -> "T $n cover.jpg"
                Opening.EXTRA -> "insert ${'a' + names.size}.jpg"
                Opening.SPREAD -> "T $n-%02d.jpg".format(number + 1)
            }
            sizes += if (wideFile) wide else portrait
            number += when (page) {
                Opening.EXTRA -> 0
                Opening.SPREAD -> 2
                else -> 1
            }
        }
        if (first == Opening.SPREAD && second == Opening.SPREAD) add(first, wideFile = true) else add(first)
        add(second)
        repeat(tail) { add(Opening.ORDINARY) }
        if (votes) {
            repeat(4) {
                add(Opening.SPREAD, wideFile = true)
                repeat(2) { add(Opening.ORDINARY) }
            }
        }
        val a = Spreads.classify(names, sizes)
        fun check(i: Int, page: Opening) {
            val p = a.pages[i]
            val right = when (page) {
                Opening.ORDINARY -> p.kind == Kind.STORY
                Opening.COVER -> p.cover
                Opening.EXTRA -> p.kind == Kind.FRONT_MATTER || p.kind == Kind.EXTRA
                Opening.WIDE -> p.kind == Kind.WIDE || p.kind == Kind.SPREAD_WIDE
                Opening.SPREAD -> p.kind in spreadKinds
            }
            assertTrue("$names: page $i is ${p.kind}, not $page", right)
        }
        check(0, first)
        check(1, second)
        return a
    }

    /** Screens by page position, from 1: `[1][2 3]`. */
    private fun positions(views: List<IntArray>) = views.joinToString("") { v -> v.joinToString(" ", "[", "]") { "${it + 1}" } }

    /** One cell of the first-screen rule: the screens before the run, and the page the run starts at. */
    private fun opens(first: Opening, second: Opening, coverAlone: Boolean, screens: String, run: Int) {
        val options = Spreads.Options(coverAlone = coverAlone)
        fun check(expected: String, a: Spreads.Analysis, o: Spreads.Options = options) {
            val got = positions(Spreads.pair(a, o))
            assertTrue("$first, $second, alone $coverAlone: $got, not $expected", got.startsWith(expected))
        }
        // No spread after the first two pages, then the run's own seams. In three books the first
        // page is a spread 01-02 whose own vote, odd left pages, leaves page 04 alone.
        val plain = opening(first, second, 6, votes = false)
        val against = first == Opening.SPREAD && second in listOf(Opening.COVER, Opening.WIDE) || first == Opening.WIDE && second == Opening.SPREAD
        check(screens + if (run == 2) "[2 3][4 5][6 7][8]" else if (against) "[3][4 5][6 7][8]" else "[3 4][5 6][7 8]", plain)
        val shifted = options.copy(seams = List(8) { if (it == run || it == run + 2) match else noMatch })
        check(screens + if (run == 2) "[2][3 4][5 6][7 8]" else "[3][4 5][6 7][8]", plain, shifted)
        // Spreads from page 8, then from page 9.
        check(screens + if (run == 2) "[2 3][4 5][6 7][8]" else "[3][4 5][6 7][8]", opening(first, second, 5, votes = true))
        check(screens + if (run == 2) "[2][3 4][5 6][7 8][9]" else "[3 4][5 6][7 8][9]", opening(first, second, 6, votes = true))
    }

    /** The rule with the first page alone: the same whatever the first page is. */
    private fun opensAlone(first: Opening) {
        opens(first, Opening.ORDINARY, true, "[1]", run = 2)
        for (second in Opening.entries - Opening.ORDINARY) opens(first, second, true, "[1][2]", run = 3)
    }

    /** The rule with "First page alone" off, for a [first] page that may pair. */
    private fun opensPaired(first: Opening) {
        for (second in listOf(Opening.ORDINARY, Opening.COVER, Opening.EXTRA)) opens(first, second, false, "[1 2]", run = 3)
        for (second in listOf(Opening.WIDE, Opening.SPREAD)) opens(first, second, false, "[1][2]", run = 3)
    }

    /** The rule with "First page alone" off, for a [first] page that never pairs. */
    private fun opensAloneThoughOff(first: Opening) {
        opens(first, Opening.ORDINARY, false, "[1]", run = 2)
        for (second in Opening.entries - Opening.ORDINARY) opens(first, second, false, "[1][2]", run = 3)
    }

    @Test
    fun onAnOrdinaryFirstPageShowsAlone() = opensAlone(Opening.ORDINARY)

    @Test
    fun onACoverFirstPageShowsAlone() = opensAlone(Opening.COVER)

    @Test
    fun onAnExtraFirstPageShowsAlone() = opensAlone(Opening.EXTRA)

    @Test
    fun onAWideFirstPageShowsAlone() = opensAlone(Opening.WIDE)

    @Test
    fun onAFilenameSpreadFirstPageShowsAlone() = opensAlone(Opening.SPREAD)

    @Test
    fun offAnOrdinaryFirstPagePairsWithTheSecond() = opensPaired(Opening.ORDINARY)

    @Test
    fun offACoverFirstPagePairsWithTheSecond() = opensPaired(Opening.COVER)

    @Test
    fun offAnExtraFirstPagePairsWithTheSecond() = opensPaired(Opening.EXTRA)

    @Test
    fun offAWideFirstPageShowsAlone() = opensAloneThoughOff(Opening.WIDE)

    @Test
    fun offAFilenameSpreadFirstPageShowsAlone() = opensAloneThoughOff(Opening.SPREAD)

    @Test
    fun aFilenameSpreadFirstPageKeepsTheChapterPairsOnAndOff() {
        val paths = listOf("T 01-02.jpg") + run("T ", 3..10, pad = 2) + "T 11-12.jpg" + run("T ", 13..20, pad = 2)
        val expected = "[01-02][03|04][05|06][07|08][09|10][11-12][13|14][15|16][17|18][19|20]"
        for (coverAlone in listOf(true, false)) for (sizes in listOf(emptyList(), paths.map { portrait })) {
            assertEquals(expected, screens(paths, "T ", sizes, Spreads.Options(coverAlone = coverAlone)))
        }
    }

    @Test
    fun aFilenameSpreadSecondPageNeverJoinsTheFirst() {
        val paths = listOf("cover.jpg", "T 01-02.jpg") + run("T ", 3..8, pad = 2)
        for (sizes in listOf(emptyList(), paths.map { portrait })) {
            assertEquals("[cover][T 01-02][T 03|T 04][T 05|T 06][T 07|T 08]", screens(paths, "", sizes, Spreads.Options(coverAlone = false)))
        }
    }

    @Test
    fun theReadersChoicesOnTheFirstTwoPagesComeBeforeTheSwitch() {
        val paths = book(run("page", 1..6, pad = 2))
        val off = Spreads.Options(coverAlone = false)
        assertEquals("[01][02|03][04|05][06]", screens(paths, "page", options = off.copy(alone = setOf(0))))
        assertEquals("[01][02][03|04][05|06]", screens(paths, "page", options = off.copy(alone = setOf(1))))
        assertEquals("[01][02|03][04|05][06]", screens(paths, "page", options = off.copy(paired = setOf(1))))
        // The pages after start over: the first page, alone, hands no left page on over an interior cover.
        val gap = listOf("page01.jpg", "page02 cover.jpg") + run("page", 4..7, pad = 2)
        assertEquals("[01][02 cover][04|05][06|07]", screens(gap, "page", options = off.copy(alone = setOf(1))))
    }

    @Test
    fun mergingLeavesASecondCoverApartFromTheThirdPage() {
        val paths = book(listOf("Tale 000.jpg", "Tale 000b.jpg"), run("Tale ", 1..5))
        val a = Spreads.classify(paths)
        val options = Spreads.Options(coverAlone = false, seams = seams(paths.size, mapOf(1 to match)))
        assertEquals(paths.indices.map { listOf(it) }, Spreads.merge(a, options).map { it.toList() })
        assertEquals(listOf(0, 1), Spreads.merge(a, options.copy(seams = seams(paths.size, mapOf(0 to match)))).first().toList())
    }

    /** A made-up book: names of every kind in one or two chapters, some with tag pages last, some sizes known, seams, pages shown alone or paired with the next. */
    private class Made(val analysis: Spreads.Analysis, val options: Spreads.Options, val text: String)

    private fun made(random: Random): Made {
        val names = ArrayList<String>()
        val sizes = ArrayList<IntArray?>()
        val known = random.nextInt(4) > 0
        for (chapter in 1..random.nextInt(1, 3)) {
            var number = random.nextInt(0, 4)
            repeat(random.nextInt(1, 16)) {
                val stem = "$chapter/T %02d".format(number)
                val roll = random.nextInt(100)
                names += when {
                    roll < 12 -> "$stem-%02d.jpg".format(++number)
                    roll < 18 -> "$stem cover.jpg"
                    roll < 24 -> "$chapter/insert ${names.size}.jpg"
                    roll < 28 -> "${stem}b.jpg"
                    else -> "$stem.jpg"
                }
                // Now and then a number missing or used twice.
                number += if (random.nextInt(12) == 0) random.nextInt(0, 3) else 1
                sizes += if (!known) null else when (random.nextInt(20)) {
                    0, 1 -> wide
                    2 -> strip
                    else -> portrait
                }
            }
            if (random.nextInt(4) == 0) {
                names += "$chapter/zzTag.jpg"
                sizes += if (known) portrait else null
            }
        }
        val seams = List(names.size) { if (random.nextInt(5) == 0) match else if (random.nextBoolean()) noMatch else null }
        val alone = names.indices.filterTo(HashSet()) { random.nextInt(15) == 0 }
        val paired = names.indices.filterTo(HashSet()) { random.nextInt(10) == 0 }
        val options = Spreads.Options(
            seams = if (random.nextBoolean()) seams else emptyList(),
            visited = setOf(random.nextInt(names.size)),
            alone = if (random.nextInt(3) == 0) alone else emptySet(),
            paired = if (random.nextInt(3) == 0) paired else emptySet()
        )
        val shapes = "wide ${sizes.indices.filter { sizes[it] === wide }} tall ${sizes.indices.filter { sizes[it] === strip }}"
        return Made(Spreads.classify(names, sizes), options, "$names $shapes $options")
    }

    /** A strip, far taller than the book's pages. */
    private val strip = intArrayOf(200, 3000)

    /** The first pages of the pairs the reader chose in [options] of a book of [count] pages: the earlier of two that overlap. */
    private fun chosen(options: Spreads.Options, count: Int): Set<Int> {
        val out = HashSet<Int>()
        for (p in 0 until count - 1) if (p in options.paired && p - 1 !in out) out += p
        return out
    }

    /**
     * The screens of the pages of [a] from [from] on as a run that starts there gives them: after
     * a wide page in place of the pages before, which keeps the votes those cast and the pairs chosen.
     */
    private fun startingAt(a: Spreads.Analysis, from: Int, options: Spreads.Options): List<List<Int>> {
        val before = a.pages.take(from).map { p ->
            if (p.kind in spreadKinds) p.copy(dir = "before") else Spreads.Page(Kind.WIDE, aspect = 1.3, dir = "before")
        }
        val rest = Spreads.Analysis(before + a.pages.drop(from), landscape = false)
        val seams = options.seams.mapIndexed { i, s -> s.takeIf { i >= from } }
        return Spreads.pair(rest, options.copy(coverAlone = true, seams = seams)).map { it.toList() }.filter { it.first() >= from }
    }

    private val spreadKinds = setOf(Kind.SPREAD, Kind.HALF_SPREAD, Kind.SPREAD_WIDE)

    @Test
    fun anyBookOpensByTheSwitchAndPairsOnFromThere() {
        val random = Random(272)
        var paired = 0
        var keptApart = 0
        var landscape = 0
        var chosenFirst = 0
        val kinds = HashMap<Kind, Int>()
        repeat(5000) {
            val book = made(random)
            val a = book.analysis
            val single = { i: Int -> a.wide(i) || a.pages[i].kind in spreadKinds || a.pages[i].kind == Kind.WIDE || a.pages[i].kind == Kind.TALL }
            val chosen = chosen(book.options, a.size)
            val mayPair = !a.landscape && a.size >= 2 && (0..1).none { single(it) || it in book.options.alone || it in chosen }
            for (p in a.pages) kinds.merge(p.kind, 1, Int::plus)
            for (coverAlone in listOf(true, false)) {
                val options = book.options.copy(coverAlone = coverAlone)
                val views = Spreads.pair(a, options).map { it.toList() }
                val text = "alone $coverAlone: $views of ${book.text}"
                assertEquals(text, a.pages.indices.toList(), views.flatten())
                assertTrue(text, chosen.all { listOf(it, it + 1) in views })
                for (v in views.filter { it.first() !in chosen }) {
                    assertTrue(text, v.sumOf { p -> if (single(p)) 2L else 1L } <= 2)
                    assertTrue(text, v.size == 1 || v.none { it in options.alone })
                }
                val opening = if (0 in chosen || !coverAlone && mayPair) listOf(0, 1) else listOf(0)
                assertEquals(text, opening, views.first())
                if (a.landscape) {
                    assertEquals(text, a.size - chosen.size, views.size)
                } else {
                    assertEquals(text, startingAt(a, opening.size, options), views.drop(1))
                }
            }
            if (a.landscape) landscape++ else if (0 in chosen) chosenFirst++ else if (mayPair) paired++ else keptApart++
        }
        // Every case came up often.
        assertTrue(
            "$paired paired, $keptApart kept apart, $landscape landscape, $chosenFirst chosen, $kinds",
            paired > 500 && keptApart > 500 && landscape > 10 && chosenFirst > 50 && kinds.getValue(Kind.TALL) > 50 && kinds.getValue(Kind.TAG) > 500
        )
    }

    @Test
    fun seamsOutrankSpreadVotesFromElsewhere() {
        // The spread votes odd left pages; after it, page 026 runs on into 027.
        val at = harbor.indexOfFirst { Spreads.stemOf(it) == "Pale Harbor 018-026" }
        val options = Spreads.Options(seams = seams(harbor.size, mapOf(at to match)), visited = setOf(at))
        assertTrue(screens(harbor, "Pale Harbor 018-", options = options).endsWith("[023-024][025][026|027][028|029][030][zWave]"))
        assertTrue(screens(harbor, "Pale Harbor 018-", options = options).startsWith("[000][001|002]"))
    }

    @Test
    fun unnumberedPagesShiftByTheirSeams() {
        val paths = listOf("alpha.jpg", "bravo.jpg", "charlie.jpg", "delta.jpg", "echo.jpg", "foxtrot.jpg")
        assertEquals("[alpha][bravo|charlie][delta|echo][foxtrot]", screens(paths, ""))
        val options = Spreads.Options(seams = seams(paths.size, mapOf(2 to match)), visited = setOf(0))
        assertEquals("[alpha][bravo][charlie|delta][echo|foxtrot]", screens(paths, "", options = options))
    }

    @Test
    fun mergeShowsMatchingPagesAsOne() {
        val paths = book(run("page", 1..7, pad = 2))
        val a = Spreads.classify(paths)
        val options = Spreads.Options(seams = seams(paths.size, mapOf(2 to match, 3 to match)))
        val views = Spreads.merge(a, options)
        assertEquals(listOf(listOf(0), listOf(1), listOf(2, 3), listOf(4), listOf(5), listOf(6)), views.map { it.toList() })
        assertEquals(setOf(2), Spreads.joined(views, options))
        // Without matches, every page alone.
        assertEquals(paths.indices.map { listOf(it) }, Spreads.merge(a, Spreads.Options()).map { it.toList() })
    }

    @Test
    fun mergeLeavesCoversAndWidePagesAlone() {
        val paths = book(run("page", 1..6, pad = 2))
        val sizes = paths.map { if (Spreads.stemOf(it) == "page04") wide else portrait }
        val a = Spreads.classify(paths, sizes)
        val options = Spreads.Options(seams = seams(paths.size, mapOf(0 to match, 2 to match, 3 to match)))
        assertEquals(paths.indices.map { listOf(it) }, Spreads.merge(a, options).map { it.toList() })
        // Covers join their neighbor only without "cover alone".
        assertEquals(listOf(0, 1), Spreads.merge(a, options.copy(coverAlone = false)).first().toList())
    }

    @Test
    fun pairsThatRunOnAreJoined() {
        val paths = book(run("page", 1..9, pad = 2))
        val options = Spreads.Options(seams = seams(paths.size, mapOf(3 to match)))
        val views = Spreads.pair(Spreads.classify(paths), options)
        assertEquals(setOf(2), Spreads.joined(views, options))
    }

    // -------------------------------------------------------------- naming habits

    @Test
    fun pagesPairHoweverTheirNamesAreNumbered() {
        val habits = mapOf<String, (Int) -> String>(
            "E06P04" to { "E06P%02d".format(it) },
            "e06p4" to { "e06p$it" },
            "mixed case" to { (if (it % 2 == 0) "E06P%02d" else "e06p%02d").format(it) },
            "ch01p02" to { "ch01p%02d".format(it) },
            "s01e02" to { "s01e%02d".format(it) },
            "s01e02p03" to { "s01e02p%02d".format(it) },
            "v1c02p003" to { "v1c02p%03d".format(it) },
            "v1s01c02p003" to { "v1s01c02p%03d".format(it) },
            "1x02" to { "1x%02d".format(it) },
            "after a title and a year" to { "Pale Harbor 2019 E06P%02d [1200x1800]".format(it) },
            "before a tag" to { "E06P%02d-tag2".format(it) },
            "V01_C02P003" to { "V01_C02P%03d".format(it) },
            "chapter 0" to { "c000p%03d".format(it) },
            "pages counted on over chapters" to { "c%02dp%03d".format((it + 4) / 5, it) },
            "with a revision" to { "E06P%02dr1".format(it) },
            "after an accent" to { "\u00c9pisode 06p%02d".format(it) },
            "p001" to { "p%03d".format(it) },
            "Page 1" to { "Page $it" },
            "001" to { "%03d".format(it) },
            "001x2" to { "%03dx2".format(it) },
            "012_001" to { "012_%03d".format(it) },
            "issue 006 p01" to { "Pale Harbor 006 p%02d".format(it) }
        )
        for ((habit, name) in habits) {
            val paths = (1..9).map { name(it) + ".jpg" }.sortedWith(NaturalOrder)
            val a = Spreads.classify(paths)
            assertEquals(habit, (1L..9L).toList(), a.pages.map { it.number })
            assertEquals(habit, "[0][1, 2][3, 4][5, 6][7, 8]", Spreads.pair(a).joinToString("") { it.contentToString() })
        }
    }

    /** Asserts that pages named by [stems] (chapter to page) are the same whether `P` or `-` joins the two. */
    private fun assertJoinedLikeApart(stems: List<Pair<String, String>>, extra: List<String> = emptyList()) {
        fun named(join: String) = book(stems.map { (c, p) -> "E$c$join$p.jpg" }, extra)
        val apart = named("-")
        val joined = named("P")
        assertEquals("the same order", apart, joined.map { it.replace(Regex("^(E[0-9]+)P"), "$1-") })
        for (sizes in listOf(emptyList(), apart.map { portrait }, apart.indices.map { if (it % 7 == 5) wide else portrait })) {
            val a = Spreads.classify(apart, sizes)
            val b = Spreads.classify(joined, sizes)
            assertEquals("$joined", a.pages, b.pages)
            for (inserted in InsertedPages.entries) for (coverAlone in listOf(true, false)) {
                val options = Spreads.Options(coverAlone = coverAlone, inserted = inserted)
                fun List<IntArray>.text() = joinToString("") { it.contentToString() }
                assertEquals("$joined $options", Spreads.pair(a, options).text(), Spreads.pair(b, options).text())
            }
        }
    }

    private fun numbers(range: IntRange) = range.map { "%02d".format(it) }

    @Test
    fun numbersJoinedByALetterKeepCoversInsertedPagesAndSpreads() {
        fun one(vararg pages: List<String>) = pages.flatMap { it }.map { "06" to it }
        assertJoinedLikeApart(one(numbers(0..12)))
        assertJoinedLikeApart(one(listOf("00a", "00b", "00c"), numbers(1..12)))
        assertJoinedLikeApart(one(listOf("00a1", "00a2"), numbers(1..12)))
        assertJoinedLikeApart(one(numbers(1..12), listOf("05a", "08b")))
        assertJoinedLikeApart(one(numbers(1..4), listOf("05-06"), numbers(7..12)))
        assertJoinedLikeApart(one(numbers(1..4), listOf("05_06"), numbers(7..12)))
        assertJoinedLikeApart(one(numbers(1..12)), listOf("E06 cover.jpg", "zzzz.jpg"))
        assertJoinedLikeApart(numbers(1..7).map { "06" to it } + numbers(1..8).map { "07" to it })
        assertJoinedLikeApart(numbers(1..7).map { "06" to it } + numbers(8..15).map { "07" to it })
    }

    @Test
    fun aSpreadAfterNumbersJoinedByALetterMayRepeatTheLetter() {
        val paths = book(run("E06P", 1..4, pad = 2), listOf("E06P05-P06.jpg"), run("E06P", 7..10, pad = 2))
        assertEquals(Kind.SPREAD, page(paths, "E06P05-P06").kind)
        assertEquals("[01][02][03|04][05-P06][07|08][09|10]", screens(paths, "E06P"))
    }

    @Test
    fun manyNumberedVariantsOfACoverStayCovers() {
        for ((covers, last) in listOf(3 to 24, 10 to 24, 10 to 6)) {
            val paths = book((1..covers).map { "Bright Tales 005-000a$it.jpg" }, run("Bright Tales 005-", 1..last))
            val expected = (1..covers).joinToString("") { "[000a$it]" } + (1..last step 2).joinToString("") { "[%03d|%03d]".format(it, it + 1) }
            assertEquals(expected, screens(paths, "Bright Tales 005-"))
        }
    }

    @Test
    fun numberedVariantsOfACoverStayCoversWithoutStoryPages() {
        for (letter in listOf("a", "b", "v")) {
            val covers = (1..8).map { "000$letter$it.jpg" }
            assertEquals((1..8).joinToString("") { "[000$letter$it]" }, screens(covers, ""))
        }
    }

    @Test
    fun aPageNumberApartFromJoinedNumbersCountsWhateverTheOtherNames() {
        val pages = run("v1c02p", 1..4)
        assertEquals("[ cover][ credits][p001|p002][p003|p004]", screens(book(pages, listOf("v1c02 cover.jpg", "v1c02 credits.jpg")), "v1c02"))
        for (join in listOf("-", " ")) {
            val paths = book(run("v1c02p", 1..6), run("v1c03$join", 1..6))
            val expected = "[2p001][2p002|2p003][2p004|2p005][2p006]" + (1..5 step 2).joinToString("") { "[3${join}00$it|3${join}00${it + 1}]" }
            assertEquals(expected, screens(paths, "v1c0"))
        }
    }

    @Test
    fun numberedPartsOfSomePagesStayInsertedPages() {
        val paths = book(run("", 1..9), listOf("005b1.jpg", "005b2.jpg"))
        assertEquals(Kind.INSERTED, page(paths, "005b1").kind)
        assertEquals("[001][002|003][004|005][005b1][005b2][006|007][008|009]", screens(paths, ""))
    }
}
