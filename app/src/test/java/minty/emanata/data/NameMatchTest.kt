package minty.emanata.data

import minty.emanata.data.NameMatch.ADJACENT
import minty.emanata.data.NameMatch.ANY_ORDER
import minty.emanata.data.NameMatch.LITERAL
import minty.emanata.data.NameMatch.NONE
import minty.emanata.data.NameMatch.ORDERED
import minty.emanata.util.NaturalOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The library search's matching: ranks, normalization, order within a rank, speed. */
class NameMatchTest {

    private fun rank(query: String, name: String) = NameMatch.rank(NameMatch.Query(query), name)

    /** [names] matching [query], best first, by name within a rank, as the library lists them. */
    private fun listed(query: String, names: List<String>): List<String> {
        val q = NameMatch.Query(query)
        return names.filter { NameMatch.rank(q, it) != NONE }.sortedWith(compareBy<String> { NameMatch.rank(q, it) }.then(NaturalOrder))
    }

    @Test
    fun theFourRanks() {
        assertEquals(LITERAL, rank("tales_-_0", "Zorp_Tales_-_01.cbz"))
        assertEquals(LITERAL, rank("ZORP tales", "zorp Tales 01.cbz"))
        assertEquals(ADJACENT, rank("Zorp Tales - 01", "[Grp] Zorp_Tales_-_01.cbz"))
        assertEquals(ORDERED, rank("Title (2019)", "Title [x] (2019).cbz"))
        assertEquals(ANY_ORDER, rank("tales zorp", "Zorp Tales.cbz"))
        assertEquals(NONE, rank("zorp quux", "Zorp Tales.cbz"))
    }

    @Test
    fun theUsersExampleRanksAsAsked() {
        val names = listOf("Tales of Zorp.cbz", "Zorp's New Tales.cbz", "Zorp_Tales_-_01.cbz", "Quux.cbz")
        assertEquals(listOf("Zorp_Tales_-_01.cbz", "Zorp's New Tales.cbz", "Tales of Zorp.cbz"), listed("Zorp_Tales", names))
        assertEquals(LITERAL, rank("Zorp_Tales", "Zorp_Tales_-_01.cbz"))
        assertEquals(ORDERED, rank("Zorp_Tales", "Zorp's New Tales.cbz"))
        assertEquals(ANY_ORDER, rank("Zorp_Tales", "Tales of Zorp.cbz"))
    }

    @Test
    fun searchForQueriesFindTheirBook() {
        // SearchQuery's rewrites of a file name find that file again.
        for (name in listOf("[Grp] Zorp_Tales_-_01.cbz", "Title [x] (2019).cbz", "Zorp Tales 003 (2019) (Digital) (Zorp-Scans).cbz", "{HQ (2018)} Zorp Tales 01.cbz", "(2019) Zorp Tales.cbz")) {
            val query = SearchQuery.ofBook(name)
            assertTrue("$query in $name", rank(query, name) != NONE)
        }
    }

    @Test
    fun aWordIsFoundInsideLongerWords() {
        assertEquals(ADJACENT, rank("zorp tale", "Zorp_Tales.cbz"))
        assertEquals(ORDERED, rank("zorp 01", "Zorp Tales v01.cbz"))
        assertEquals(ORDERED, rank("zorp tales", "ZorpTales 01.cbz"))
        // In order, two words never share letters; in any order they may.
        assertEquals(ORDERED, rank("zorp zorp", "Zorp x Zorp.cbz"))
        assertEquals(ANY_ORDER, rank("zorp zorp", "Zorp.cbz"))
        assertEquals(ANY_ORDER, rank("tales tale", "Tales of Zorp.cbz"))
    }

    @Test
    fun normalizationFoldsCaseAccentsApostrophesAndPunctuation() {
        assertEquals("zorps new tales cbz", NameMatch.normalize("Zorp's New  Tales.cbz"))
        assertEquals("zorp tales 01 cbz", NameMatch.normalize("__Zorp_Tales_-_01.cbz__"))
        assertEquals("cafe uber strasse", NameMatch.normalize("Café Über-Straße"))
        assertEquals("zorps", NameMatch.normalize("Zorp’s"))
        assertEquals("zorp 01", NameMatch.normalize("Ｚｏｒｐ　０１"))
        assertEquals("file", NameMatch.normalize("ﬁle"))
        assertEquals("oeuvre aero lodz", NameMatch.normalize("Œuvre Ærø Łódź"))
        assertEquals(ADJACENT, rank("cafe uber", "Café_Über.cbz"))
        assertEquals(ADJACENT, rank("Café Über", "cafe-uber.cbz"))
        // A dotted capital I folds to i.
        assertEquals(ADJACENT, rank("istanbul zorp", "İSTANBUL_Zorp.cbz"))
        // Combining diacritics go in every script.
        assertEquals("и е", NameMatch.normalize("й ё"))
        assertEquals("гудзик", NameMatch.normalize("Ґудзик"))
        assertEquals("αθηνα", NameMatch.normalize("Αθήνα"))
    }

    @Test
    fun cjkNamesKeepTheirLettersAndMarks() {
        assertEquals(LITERAL, rank("東京", "東京物語.cbz"))
        assertEquals(ORDERED, rank("東京 物語", "東京の物語 01.cbz"))
        assertEquals(ANY_ORDER, rank("物語 東京", "東京の物語.cbz"))
        // Voicing marks stay: が is not か.
        assertEquals(NONE, rank("かき", "がき.cbz"))
        assertEquals(LITERAL, rank("がき", "がき.cbz"))
        // Half width kana unfold to full width.
        assertEquals(ADJACENT, rank("ガキ", "ｶﾞｷ 01.cbz"))
        assertEquals(ADJACENT, rank("만화 01", "만화_01.cbz"))
        // Letters past the basic plane are letters.
        assertEquals("𠀋 1", NameMatch.normalize("𠀋_1"))
    }

    @Test
    fun punctuationAloneAndEmptyQueries() {
        assertEquals("", NameMatch.normalize("!!!___..."))
        assertEquals(LITERAL, rank("_", "a_b.cbz"))
        // Without words, only the literal text can match.
        assertEquals(NONE, rank("_", "a b.cbz"))
        assertEquals(NONE, rank("...", "!!!.cbz"))
        assertEquals(LITERAL, rank("!!!", "!!!.cbz"))
        assertEquals(NONE, rank("", "a.cbz"))
        assertEquals(NONE, rank("   ", "a.cbz"))
        // Spaces around a query are not part of it.
        assertEquals(LITERAL, rank(" zorp ", "Zorp_Tales.cbz"))
        assertEquals(ORDERED, rank("zorp tales", "!!!.cbz zorp-x-tales"))
    }

    @Test
    fun veryLongNames() {
        val long = "Zorp " + "x".repeat(5_000) + " Tales.cbz"
        assertEquals(ORDERED, rank("zorp tales", long))
        assertEquals(ANY_ORDER, rank("tales zorp", long))
        assertEquals(NONE, rank("zorp quux", long))
        assertEquals(LITERAL, rank("x".repeat(4_000), long))
    }

    @Test
    fun orderWithinARankIsTheChosenSort() {
        val names = listOf("b Zorp Tales.cbz", "Tales Zorp a.cbz", "a Zorp Tales.cbz", "Zorp x Tales.cbz", "c zorp tales.cbz")
        assertEquals(listOf("a Zorp Tales.cbz", "b Zorp Tales.cbz", "c zorp tales.cbz", "Zorp x Tales.cbz", "Tales Zorp a.cbz"), listed("zorp tales", names))
        // The same names in another order list the same.
        assertEquals(listed("zorp tales", names), listed("zorp tales", names.reversed()))
    }

    @Test
    fun bestKeepsTheBestRanksNotTheFirstFound() {
        val ranked = (List(600) { "weak$it" to ANY_ORDER } + listOf("in order" to ORDERED, "skip" to NONE, "literal" to LITERAL, "side by side" to ADJACENT)).asSequence()
        val best = NameMatch.best(ranked, 500)
        assertEquals(500, best.size)
        assertEquals(listOf("literal", "side by side", "in order", "weak0", "weak1"), best.take(5))
        // Within a rank the first found are kept.
        assertEquals("weak496", best.last())
        assertEquals(emptyList<String>(), NameMatch.best(ranked, 0))
        assertEquals(listOf("literal", "in order"), NameMatch.best(sequenceOf("in order" to ORDERED, "literal" to LITERAL), 5))
    }

    @Test
    fun bestStopsOnceEveryKeptMatchIsLiteral() {
        var read = 0
        val ranked = generateSequence(0) { it + 1 }.map { read++; it to if (it % 2 == 0) LITERAL else ORDERED }
        assertEquals(listOf(0, 2, 4), NameMatch.best(ranked, 3))
        assertEquals(5, read)
    }

    @Test
    fun twentyThousandNamesPerKeystrokeAreFast() {
        val words = listOf("zorp", "tales", "quux", "chronicle", "annual", "digital", "scans", "vol", "special", "edition")
        val random = java.util.Random(7)
        val names = List(20_000) { i ->
            val title = List(2 + random.nextInt(4)) { words[random.nextInt(words.size)] }.joinToString(if (i % 2 == 0) " " else "_")
            "[Grp$i] $title ${"%03d".format(i % 500)} (${1990 + i % 30}) (Digital).cbz"
        }
        val normStart = System.nanoTime()
        val normalized = names.map(NameMatch::normalize)
        val normMs = (System.nanoTime() - normStart) / 1e6
        val queries = listOf("z", "zo", "zor", "zorp", "zorp ", "zorp t", "zorp ta", "zorp tales", "tales zorp", "chronicle 042", "Zorp_Tales_-_01")
        var best = Double.MAX_VALUE
        var found = 0
        repeat(5) {
            val start = System.nanoTime()
            for (text in queries) {
                val q = NameMatch.Query(text)
                found = 0
                for (i in names.indices) if (NameMatch.rank(q, names[i], normalized[i]) != NONE) found++
            }
            best = minOf(best, (System.nanoTime() - start) / 1e6 / queries.size)
        }
        println("NameMatch: normalized 20000 names in %.1f ms; one keystroke over them %.2f ms (best of 5)".format(normMs, best))
        assertTrue("found $found", found > 0)
        // A frame is 16 ms; the shared test machine may be slow, so the bound is loose.
        assertTrue("one keystroke took $best ms", best < 50)
        assertTrue("normalizing took $normMs ms", normMs < 2_000)
    }
}
