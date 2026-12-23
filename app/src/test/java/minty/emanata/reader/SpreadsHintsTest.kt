package minty.emanata.reader

import minty.emanata.data.InsertedPages
import minty.emanata.reader.Spreads.Cover
import minty.emanata.reader.Spreads.Kind
import minty.emanata.reader.Spreads.Mark
import minty.emanata.util.NaturalOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * What the spread engine makes of a book's ComicInfo, wide spreads of two pages' size, foldouts,
 * wraparound and variant covers and inserted pages; and the look-alikes each rule leaves alone.
 */
class SpreadsHintsTest {
    private val portrait = intArrayOf(1300, 2000)
    private val twoPages = intArrayOf(2620, 2000)
    private val threePages = intArrayOf(3900, 2000)

    private val prefix = "Iron Gate 001-"

    /** Pages named by [stems] after [prefix], in the archive's order. */
    private fun book(vararg stems: String): List<String> = stems.map { "$prefix$it.jpg" }.sortedWith(NaturalOrder)

    private fun numbers(range: IntRange): Array<String> = range.map { "%03d".format(it) }.toTypedArray()

    private fun List<String>.at(stem: String) = indexOf("$prefix$stem.jpg").also { assertTrue("no page $stem", it >= 0) }

    private fun List<String>.marks(vararg marks: Pair<String, Mark>): List<Mark?> =
        arrayOfNulls<Mark>(size).also { for ((stem, mark) in marks) it[at(stem)] = mark }.toList()

    /** Every page portrait, but for those [others] gives. */
    private fun List<String>.sizes(vararg others: Pair<String, IntArray?>): List<IntArray?> =
        MutableList<IntArray?>(size) { portrait }.also { for ((stem, size) in others) it[at(stem)] = size }

    private fun List<String>.kind(stem: String, sizes: List<IntArray?> = emptyList(), marks: List<Mark?> = emptyList()): Kind =
        Spreads.classify(this, sizes, marks).pages[at(stem)].kind

    private fun List<String>.shown(views: List<IntArray>) =
        views.joinToString("") { v -> v.joinToString("|", "[", "]") { Spreads.stemOf(this[it]).removePrefix(prefix) } }

    private fun List<String>.screens(sizes: List<IntArray?> = emptyList(), marks: List<Mark?> = emptyList(), options: Spreads.Options = Spreads.Options()) =
        shown(Spreads.pair(Spreads.classify(this, sizes, marks), options))

    private val spread = Mark(spread = true)

    // -------------------------------------------------------------- ComicInfo

    @Test
    fun aDoublePageOfUnknownSizeIsASpreadAloneAndVotes() {
        val paths = book(*numbers(0..10), *numbers(12..16))
        assertEquals("[000][001|002][003|004][005|006][007|008][009|010][012][013|014][015|016]", paths.screens())
        val marks = paths.marks("010" to spread)
        val p = Spreads.classify(paths, marks = marks).pages[10]
        assertEquals(Kind.SPREAD, p.kind)
        assertEquals(11L, p.last)
        assertEquals("[000][001][002|003][004|005][006|007][008|009][010][012|013][014|015][016]", paths.screens(marks = marks))
    }

    @Test
    fun aDoublePageWhoseNextNumberExistsStandsAloneWithoutAVote() {
        val paths = book(*numbers(0..13))
        val marks = paths.marks("010" to spread)
        assertEquals(Kind.WIDE, paths.kind("010", marks = marks))
        assertEquals("[000][001|002][003|004][005|006][007|008][009][010][011|012][013]", paths.screens(marks = marks))
    }

    @Test
    fun aDoublePageKnownToBePortraitPairsLikeAnyPage() {
        val paths = book(*numbers(0..10), *numbers(12..16))
        val marks = paths.marks("010" to spread)
        assertEquals(paths.screens(paths.sizes()), paths.screens(paths.sizes(), marks))
        assertEquals("square", Kind.STORY, paths.kind("010", paths.sizes("010" to intArrayOf(2000, 2000)), marks))
    }

    @Test
    fun aDoublePageWiderThanTallIsASpreadEvenWhenNotClearlyWide() {
        val paths = book(*numbers(0..10), *numbers(12..16))
        // Barely wider than tall among pages of 0.72: under 1.45 of theirs.
        val sizes = paths.map { intArrayOf(1440, 2000) }.toMutableList<IntArray?>().also { it[10] = intArrayOf(2040, 2000) }
        assertEquals(Kind.STORY, paths.kind("010", sizes))
        assertEquals(Kind.SPREAD, paths.kind("010", sizes, paths.marks("010" to spread)))
    }

    @Test
    fun aDoublePageCoverStaysACover() {
        val paths = book(*numbers(0..8))
        assertEquals(Kind.FRONT_COVER, paths.kind("000", marks = paths.marks("000" to Mark(Cover.FRONT, spread = true))))
    }

    @Test
    fun aWideOrDoubleBackCoverHasNoSayOnThePairs() {
        val paths = book(*numbers(1..21))
        val plain = "[001]" + (2..18 step 2).joinToString("") { "[%03d|%03d]".format(it, it + 1) }
        val double = paths.marks("021" to Mark(Cover.BACK, spread = true))
        assertEquals(Kind.BACK_COVER, paths.kind("021", marks = double))
        assertEquals("$plain[020][021]", paths.screens(marks = double))
        val sizes = paths.sizes("021" to twoPages)
        val back = paths.marks("021" to Mark(Cover.BACK))
        assertEquals(Kind.BACK_COVER, paths.kind("021", sizes, back))
        assertEquals("$plain[020][021]", paths.screens(sizes, back))
        assertFalse("no story spread to split", Spreads.classify(paths, sizes, back).splittable(20))
        // Called nothing, it is a spread and votes.
        assertEquals(Kind.SPREAD_WIDE, paths.kind("021", sizes))
    }

    @Test
    fun aBackCoverNumberedAsTwoPagesHasNoSayOnThePairs() {
        val paths = book(*numbers(1..8), "009-010")
        assertEquals("[001][002][003|004][005|006][007|008][009-010]", paths.screens())
        val marks = paths.marks("009-010" to Mark(Cover.BACK))
        val p = Spreads.classify(paths, marks = marks).pages.last()
        assertEquals(Kind.BACK_COVER to 10L, p.kind to p.last)
        assertEquals("[001][002|003][004|005][006|007][008][009-010]", paths.screens(marks = marks))
    }

    @Test
    fun aWideFrontCoverInMidBookHasNoSayOnThePairs() {
        val paths = book(*numbers(1..7), *numbers(9..13))
        val sizes = paths.sizes("007" to twoPages)
        val marks = paths.marks("007" to Mark(Cover.FRONT))
        assertEquals(Kind.INTERIOR_COVER, paths.kind("007", sizes, marks))
        assertEquals("[001][002|003][004|005][006][007][009|010][011|012][013]", paths.screens(sizes, marks))
        assertEquals("called nothing, it votes", "[001][002][003|004][005|006][007][009|010][011|012][013]", paths.screens(sizes))
    }

    @Test
    fun aWideInnerCoverFillsItsScreenAndPairingStartsOverAfterIt() {
        val paths = book(*numbers(1..8))
        val expected = "[001][002|003][004][005|006][007|008]"
        val sizes = paths.sizes("004" to twoPages)
        val marks = paths.marks("004" to Mark(Cover.INNER))
        assertEquals(Kind.INNER_COVER, paths.kind("004", sizes, marks))
        assertEquals(expected, paths.screens(sizes, marks))
        assertEquals("before its size is read", expected, paths.screens(marks = paths.marks("004" to Mark(Cover.INNER, spread = true))))
        // Known to be one page, it holds its place.
        assertEquals("[001][002|003][004][005][006|007][008]", paths.screens(paths.sizes(), paths.marks("004" to Mark(Cover.INNER, spread = true))))
    }

    @Test
    fun aFrontCoverInMidBookShowsAloneAndTheNumbersKeepPairing() {
        val paths = book(*numbers(1..9))
        val marks = paths.marks("005" to Mark(Cover.FRONT))
        assertEquals(Kind.INTERIOR_COVER, paths.kind("005", marks = marks))
        assertEquals("[001][002|003][004][005][006|007][008|009]", paths.screens(marks = marks))
    }

    @Test
    fun frontCoversOpeningTheBookAreItsCoverBlock() {
        val paths = book(*numbers(1..7))
        val marks = paths.marks("001" to Mark(Cover.FRONT), "002" to Mark(Cover.FRONT))
        assertEquals(Kind.FRONT_COVER, paths.kind("001", marks = marks))
        assertEquals(Kind.VARIANT_COVER, paths.kind("002", marks = marks))
        assertEquals("[001][002][003|004][005|006][007]", paths.screens(marks = marks))
    }

    @Test
    fun anInnerCoverShowsAloneAndNeverMovesThePairsAfterIt() {
        val paths = book(*numbers(1..8))
        assertEquals("[001][002|003][004|005][006|007][008]", paths.screens())
        val marks = paths.marks("001" to Mark(Cover.FRONT), "002" to Mark(Cover.INNER))
        assertEquals("[001][002][003][004|005][006|007][008]", paths.screens(marks = marks))
        // Sharing the first screen, it has no say on the pairs after it.
        assertEquals("[001|002][003|004][005|006][007|008]", paths.screens(marks = marks, options = Spreads.Options(coverAlone = false)))
        assertEquals("[001][002|003][004|005][006][007][008]", paths.screens(marks = paths.marks("007" to Mark(Cover.INNER))))
    }

    @Test
    fun aBackCoverShowsAlone() {
        val paths = book(*numbers(1..7))
        val marks = paths.marks("007" to Mark(Cover.BACK))
        assertEquals(Kind.BACK_COVER, paths.kind("007", marks = marks))
        assertEquals("[001][002|003][004|005][006][007]", paths.screens(marks = marks))
        assertEquals(Kind.INTERIOR_COVER, paths.kind("004", marks = paths.marks("004" to Mark(Cover.BACK))))
    }

    @Test
    fun marksOnUnnumberedPages() {
        val paths = listOf("a", "b", "c", "d", "e", "f", "g").map { "$prefix$it.jpg" }
        assertEquals("[a][b|c][d|e][f|g]", paths.screens())
        assertEquals("[a][b|c][d][e][f|g]", paths.screens(marks = paths.marks("e" to Mark(Cover.FRONT))))
        assertEquals("[a][b][c][d|e][f|g]", paths.screens(marks = paths.marks("c" to spread)))
        // No number says which page an inner cover would face: it pairs as before.
        assertEquals("[a][b|c][d|e][f|g]", paths.screens(marks = paths.marks("b" to Mark(Cover.INNER))))
        assertEquals(Kind.BACK_COVER, paths.kind("g", marks = paths.marks("g" to Mark(Cover.BACK))))
    }

    // -------------------------------------------------------------- strong wide spreads

    /** Pages 0 to 40: a filename spread voting odd near the first pages, and wide pages 20 and 30, each covering the number after it, voting even far from them. */
    private val split = book(*numbers(0..4), "005-006", *numbers(7..20), *numbers(22..30), *numbers(32..40))

    /** The screens before the filename spread, with pages 20 and 30 of size [wide]. */
    private fun opening(wide: IntArray, size: (Int) -> IntArray? = { portrait }): String {
        val sizes = split.indices.map(size).toMutableList()
        for (stem in listOf("020", "030")) sizes[split.at(stem)] = wide
        sizes[split.at("005-006")] = null
        return split.screens(sizes).substringBefore("[005-006]")
    }

    @Test
    fun widePagesAsLargeAsTwoOutvoteAFilenameSpreadTogether() {
        assertEquals("[000][001][002|003][004]", opening(twoPages))
    }

    @Test
    fun widePagesOfAnotherShapeLeaveTheNearestVoteToDecide() {
        val nearest = "[000][001|002][003|004]"
        assertEquals("too wide", nearest, opening(intArrayOf(3400, 2000)))
        assertEquals("too tall", nearest, opening(intArrayOf(2620, 2200)))
        assertEquals("too small", nearest, opening(intArrayOf(1965, 1500)))
        assertEquals("two portrait pages are too few to tell", nearest, opening(twoPages) { if (it in 1..2) portrait else null })
    }

    // -------------------------------------------------------------- foldouts

    private val folded = book(*numbers(0..9), "010-012", *numbers(13..20))

    @Test
    fun aFoldoutCoversItsNumbersAndTheNextPageIsALeftPage() {
        val sizes = folded.sizes("010-012" to threePages)
        val p = Spreads.classify(folded, sizes).pages[folded.at("010-012")]
        assertEquals(Kind.FOLDOUT, p.kind)
        assertEquals(12L, p.last)
        assertEquals("[000][001][002|003][004|005][006|007][008|009][010-012][013|014][015|016][017|018][019|020]", folded.screens(sizes))
    }

    @Test
    fun votesDoNotCrossAFoldoutOfThreePages() {
        val paths = book(*numbers(0..9), "010-012", *numbers(13..16), "017-018", *numbers(19..20), "021-022", "023")
        val sizes = paths.sizes("010-012" to threePages, "017-018" to twoPages, "021-022" to twoPages)
        assertEquals("[000][001][002|003][004|005][006|007][008|009][010-012][013|014][015|016][017-018][019|020][021-022][023]", paths.screens(sizes))
    }

    @Test
    fun aFoldoutOfFourPagesKeepsTheParity() {
        val paths = book(*numbers(0..9), "010-013", *numbers(14..18))
        val a = Spreads.classify(paths, paths.sizes("010-013" to intArrayOf(5200, 2000)))
        assertEquals(Kind.FOLDOUT, a.pages[10].kind)
        assertEquals("[000][001][002|003][004|005][006|007][008|009][010-013][014|015][016|017][018]", paths.shown(Spreads.pair(a)))
        assertTrue(a.splittable(10))
        assertFalse("three pages have no middle to split at", Spreads.classify(folded, folded.sizes("010-012" to threePages)).splittable(10))
    }

    @Test
    fun rangesThatAreNoFoldouts() {
        fun none(why: String, paths: List<String>, stem: String, size: IntArray?) {
            assertFalse(why, paths.kind(stem, paths.sizes(stem to size)) == Kind.FOLDOUT)
        }
        none("of unknown size", folded, "010-012", null)
        none("portrait", folded, "010-012", portrait)
        none("as wide as two pages only", folded, "010-012", twoPages)
        none("four numbers on three pages' width", book(*numbers(0..9), "010-013", *numbers(14..18)), "010-013", threePages)
        none("five numbers", book(*numbers(0..9), "010-014", *numbers(15..19)), "010-014", intArrayOf(6500, 2000))
        none("a number between is a page", book(*numbers(0..9), "010-012", *numbers(11..20)), "010-012", threePages)
        none("neither neighbor is a page", book(*numbers(0..7), "010-012", *numbers(15..20)), "010-012", threePages)
        none("every page has two numbers", book(*(1..12).map { "%03d-%03d".format(it, it + 2) }.toTypedArray()), "005-007", threePages)
        // An issue and its page.
        val issue = (1..12).map { "Hill 010-%03d.jpg".format(it) }
        val sizes = issue.map { portrait }.toMutableList<IntArray?>().also { it[11] = threePages }
        assertFalse(Spreads.classify(issue, sizes).pages.any { it.kind == Kind.FOLDOUT })
    }

    // -------------------------------------------------------------- inserted pages

    /** [how] inserted pages show, the picture running on after the pages [runsOn] says, else checked and not. */
    private fun inserted(how: InsertedPages, vararg runsOn: Pair<Int, Boolean?>) =
        Spreads.Options(inserted = how, runsOn = MutableList<Boolean?>(40) { false }.also { for ((i, on) in runsOn) it[i] = on })

    private val dry = book(*numbers(0..6), "003b")

    @Test
    fun anInsertedPageShowsAloneUnlessToldOtherwise() {
        assertEquals("[000][001|002][003][003b][004][005|006]", dry.screens())
        assertEquals(dry.screens(), dry.screens(options = inserted(InsertedPages.ALONE)))
    }

    @Test
    fun aNormalInsertedPagePairsAndThePagesAfterItMoveOn() {
        assertEquals("[000][001|002][003|003b][004|005][006]", dry.screens(options = inserted(InsertedPages.NORMAL)))
        // The spread after it moves on too, and so does its vote.
        val paths = book(*numbers(0..3), "003b", "004-005", *numbers(6..8))
        assertEquals("[000][001][002|003][003b][004-005][006|007][008]", paths.screens())
        assertEquals("[000][001|002][003|003b][004-005][006|007][008]", paths.screens(options = inserted(InsertedPages.NORMAL)))
    }

    @Test
    fun aNormalInsertedPageAfterASpreadPairsToo() {
        val normal = inserted(InsertedPages.NORMAL)
        val named = book(*numbers(0..2), "003-004", "004b", *numbers(5..9))
        assertEquals("[000][001|002][003-004][004b][005|006][007|008][009]", named.screens())
        assertEquals("[000][001|002][003-004][004b|005][006|007][008|009]", named.screens(options = normal))
        // Told by its size alone.
        val wide = book(*numbers(0..3), "004b", *numbers(5..9))
        val sizes = wide.sizes("003" to twoPages)
        assertEquals("[000][001|002][003][004b|005][006|007][008|009]", wide.screens(sizes, options = normal))
        // After the page before its number, it takes the number itself.
        val gap = book(*numbers(0..3), "004b", *numbers(5..8))
        assertEquals("[000][001|002][003|004b][005|006][007|008]", gap.screens(options = normal))
    }

    @Test
    fun aHiddenInsertedPageIsLeftOutAndItsNeighborsPair() {
        val hide = inserted(InsertedPages.HIDE)
        val sizes = dry.sizes()
        val a = Spreads.classify(dry, sizes)
        assertEquals("[000][001|002][003|004][005|006]", dry.screens(sizes, options = hide))
        assertEquals(setOf(4), Spreads.leftOut(a, hide))
        assertEquals(setOf(3, 4), Spreads.besideInserted(a))
        assertEquals("[000][001][002][003][004][005][006]", dry.shown(Spreads.merge(a, hide)))
        // The reader's choices keep to their pages.
        assertEquals("[000][001|002][003|004][005][006]", dry.screens(sizes, options = hide.copy(alone = setOf(6))))
        assertEquals("[000][001|002][003][004|005][006]", dry.screens(sizes, options = hide.copy(paired = setOf(5))))
    }

    @Test
    fun pagesWithoutAPlainOneOfTheirNumberAreNeverHidden() {
        val paths = book("000", "001", "002", "003a", "003b", "004", "005", "006")
        assertEquals("[000][001|002][003a][003b][004][005|006]", paths.screens(paths.sizes(), options = inserted(InsertedPages.HIDE)))
        assertEquals(emptySet<Int>(), Spreads.besideInserted(Spreads.classify(paths)))
        assertEquals("[000][001|002][003a|003b][004|005][006]", paths.screens(options = inserted(InsertedPages.NORMAL)))
    }

    @Test
    fun anInsertedPageIsHiddenOnlyOnceBothNeighborsAreKnownApart() {
        val sizes = dry.sizes()
        fun hidden(options: Spreads.Options, sizes: List<IntArray?>) = Spreads.leftOut(Spreads.classify(dry, sizes), options)
        for (seam in listOf(3, 4)) for (on in listOf(true, null)) {
            val hide = inserted(InsertedPages.HIDE, seam to on)
            assertEquals("$seam $on", emptySet<Int>(), hidden(hide, sizes))
            assertEquals(dry.indices.toList(), Spreads.pair(Spreads.classify(dry, sizes), hide).flatMap { it.toList() })
        }
        val hide = inserted(InsertedPages.HIDE)
        assertEquals("its size may make it a spread", emptySet<Int>(), hidden(hide, dry.sizes("003b" to null)))
        assertEquals("a spread itself", emptySet<Int>(), hidden(hide, dry.sizes("003b" to twoPages)))
        assertEquals("on screen", emptySet<Int>(), hidden(hide.copy(staying = setOf(4)), sizes))
        // No half of a spread in one file, whose seam is never checked.
        assertEquals(setOf(4), hidden(inserted(InsertedPages.HIDE, 4 to null), dry.sizes("004" to twoPages)))
        // The last page has one neighbor.
        val last = book(*numbers(0..6), "006b")
        assertEquals(setOf(7), Spreads.leftOut(Spreads.classify(last, last.sizes()), inserted(InsertedPages.HIDE, 7 to null)))
        assertEquals(setOf(6), Spreads.besideInserted(Spreads.classify(last)))
    }

    @Test
    fun twoInsertedPagesThatAreOnePictureBothStay() {
        val paths = book(*numbers(0..6), "003b", "003c")
        val a = Spreads.classify(paths, paths.sizes())
        assertEquals(emptySet<Int>(), Spreads.leftOut(a, inserted(InsertedPages.HIDE, 4 to true)))
        assertEquals(setOf(4, 5), Spreads.leftOut(a, inserted(InsertedPages.HIDE)))
    }

    @Test
    fun coversAndBooksOfSuffixedPagesHoldNoInsertedPages() {
        val covers = book("000a", "000b", "000c", *numbers(1..6))
        val suffixed = (1..8).map { "$prefix%03ds.jpg".format(it) }
        for (paths in listOf(covers, suffixed)) for (how in InsertedPages.entries) assertEquals(paths.screens(paths.sizes()), paths.screens(paths.sizes(), options = inserted(how)))
    }

    // -------------------------------------------------------------- variant covers

    private val block = book("000a", "000b", "000c", "000d", "000e", *numbers(1..4))
    private val pairing = Spreads.Options(pairVariants = true)

    @Test
    fun variantCoversPairOnlyWhenAsked() {
        assertEquals("[000a][000b][000c][000d][000e][001|002][003|004]", block.screens())
        assertEquals("[000a][000b|000c][000d|000e][001|002][003|004]", block.screens(options = pairing))
        assertEquals("[000a|000b][000c|000d][000e][001|002][003|004]", block.screens(options = pairing.copy(coverAlone = false)))
    }

    @Test
    fun aWideOrChosenVariantAndOtherCoversStayAlone() {
        assertEquals("[000a][000b][000c][000d|000e][001|002][003|004]", block.screens(block.sizes("000c" to twoPages), options = pairing))
        assertEquals("[000a][000b][000c|000d][000e][001|002][003|004]", block.screens(options = pairing.copy(alone = setOf(1))))
        val one = book("000a", "000b", *numbers(1..4))
        assertEquals("[000a][000b][001|002][003|004]", one.screens(options = pairing))
        val marks = one.marks("003" to Mark(Cover.INNER), "004" to Mark(Cover.BACK))
        assertEquals(one.screens(marks = marks), one.screens(marks = marks, options = pairing))
        // One page a screen shows each on its own.
        assertTrue(Spreads.merge(Spreads.classify(block), pairing).all { it.size == 1 })
    }

    // -------------------------------------------------------------- wraparound covers

    private fun List<String>.wraparounds(vararg sizes: Pair<String, IntArray?>) =
        Spreads.classify(this, sizes(*sizes)).wraparounds().map { Spreads.stemOf(this[it]).removePrefix(prefix) }.toSet()

    @Test
    fun aCoverAsLargeAsTwoPagesIsAWraparound() {
        assertEquals(setOf("000"), book(*numbers(0..8)).wraparounds("000" to twoPages))
        assertEquals(setOf("000a", "000c"), block.wraparounds("000a" to twoPages, "000c" to twoPages))
        // Called a cover, numbered or not.
        for (paths in listOf(book(*numbers(1..8)), book("a", "b", "c", "d", "e"), listOf("A opening.jpg") + book(*numbers(1..8)))) {
            val sizes = paths.map { portrait }.toMutableList<IntArray?>().also { it[0] = twoPages }
            val marks = listOf(Mark(Cover.FRONT, spread = true))
            assertEquals(setOf(0), Spreads.classify(paths, sizes, marks).wraparounds())
            assertEquals("not called one", emptySet<Int>(), Spreads.classify(paths, sizes).wraparounds())
            assertEquals("a double page of the story", emptySet<Int>(), Spreads.classify(paths, sizes, listOf(spread)).wraparounds())
        }
    }

    @Test
    fun widePagesThatAreNoWraparounds() {
        val paths = book(*numbers(0..8))
        val none = emptySet<String>()
        assertEquals("a cover drawn sideways", none, paths.wraparounds("000" to intArrayOf(2000, 1300)))
        assertEquals("a banner", none, paths.wraparounds("000" to intArrayOf(4000, 2000)))
        assertEquals("a story page", none, paths.wraparounds("004" to twoPages))
        assertEquals("a story spread opening the book", none, book("001", *numbers(3..9)).wraparounds("001" to twoPages))
        val landscape = Spreads.classify(paths, paths.map { twoPages })
        assertTrue(landscape.landscape)
        assertEquals(emptySet<Int>(), landscape.wraparounds())
    }

    // -------------------------------------------------------------- any book

    @Test
    fun everyPageShowsOnceInOrderButThoseLeftOut() {
        val random = Random(1170)
        val sizes = listOf(null, portrait, portrait, portrait, twoPages, threePages)
        val seam = listOf(null, SpreadSeams.Verdict(SpreadSeams.Seam.MATCH, 0.9), SpreadSeams.Verdict(SpreadSeams.Seam.NO_MATCH, 1.0))
        repeat(3000) { round ->
            val stems = LinkedHashSet<String>()
            var n = random.nextInt(3)
            if (random.nextInt(4) == 0) for (c in 'a'..'d') stems += "000$c"
            while (stems.size < 24) {
                val by = random.nextInt(12).let { if (it < 4) it else 0 }
                stems += if (by == 0) "%03d".format(n) else "%03d-%03d".format(n, n + by)
                if (random.nextInt(8) == 0) stems += "%03db".format(n)
                n += by + 1 + if (random.nextInt(10) == 0) 1 else 0
            }
            val paths = book(*stems.toTypedArray())
            val marks = paths.map { if (random.nextInt(8) == 0) Mark(Cover.entries.random(random).takeIf { random.nextBoolean() }, random.nextBoolean()) else null }
            val a = Spreads.classify(paths, paths.map { sizes.random(random) }, marks)
            fun some() = paths.indices.filterTo(HashSet()) { random.nextInt(12) == 0 }
            val options = Spreads.Options(
                random.nextBoolean(), paths.map { seam.random(random) }, some(), some(), some(), InsertedPages.entries.random(random), random.nextBoolean(),
                paths.map { listOf(null, true, false, false).random(random) }, some()
            )
            val expected = paths.indices - Spreads.leftOut(a, options)
            for (views in listOf(Spreads.pair(a, options), Spreads.merge(a, options))) {
                assertEquals("$round $paths", expected, views.flatMap { it.toList() })
                assertTrue("$round $paths", views.all { it.size in 1..2 })
            }
        }
    }
}
