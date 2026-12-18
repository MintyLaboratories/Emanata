package minty.emanata.util

import minty.emanata.data.BookEntry
import minty.emanata.data.EntryType
import minty.emanata.data.LibrarySort
import minty.emanata.data.SortKey
import minty.emanata.data.SortLevel
import minty.emanata.data.SortValues
import minty.emanata.data.TabSort
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.util.Collections
import kotlin.random.Random

/**
 * The library's and reader's name orders ([NaturalOrder], [LibrarySort.comparator]) are
 * consistent on awkward names: leading, trailing and double spaces, no-break and other
 * Unicode spaces, digit runs with leading zeros, mixed case, articles, accents composed or
 * not, separators and empty names. Exhaustive over short names, then random triples (fixed seed).
 */
class NaturalOrderPropertyTest {

    /** Pieces names are made of. */
    private val pieces = listOf(
        "", " ", "  ", "\u00A0", "\u2009", "\u202F", "\u3000", "\t",
        "0", "00", "1", "01", "007", "7", "10", "99", "100", "1000000000000000000000", "\uFF11",
        "a", "A", "b", "B", "z", "Z", "é", "e\u0301", "É", "ß", "İ", "ı",
        "The ", "the ", "A ", "An ", ", The",
        ".", "-", "_", "/", "\\", "(", ")", "#", "~", "\uD83D\uDE00",
        ".jpg", ".JPG", ".png", ".cbz"
    )

    private fun name(random: Random): String {
        val n = random.nextInt(0, 7)
        return buildString { repeat(n) { append(pieces[random.nextInt(pieces.size)]) } }
    }

    private fun sign(x: Int) = Integer.signum(x)

    /** Throws unless [c] is a total preorder on [x], [y], [z]: antisymmetric, transitive, equal-consistent. */
    private fun <T> checkTriple(c: Comparator<T>, x: T, y: T, z: T) {
        val xy = sign(c.compare(x, y))
        val yz = sign(c.compare(y, z))
        val xz = sign(c.compare(x, z))
        if (xy != -sign(c.compare(y, x))) fail("not antisymmetric: <$x> <$y>")
        if (xy < 0 && yz < 0 && xz >= 0) fail("not transitive: <$x> < <$y> < <$z> but not <$x> < <$z>")
        if (xy > 0 && yz > 0 && xz <= 0) fail("not transitive: <$x> > <$y> > <$z> but not <$x> > <$z>")
        if (xy == 0 && xz != sign(c.compare(y, z))) fail("not equal-consistent: <$x> = <$y> but they compare with <$z> differently")
    }

    /**
     * Every short name of [alphabet]: sorted, each earlier name must compare below every later
     * one, which holds only for a strict total order (transitive and antisymmetric by construction).
     */
    @Test
    fun everyShortNameIsInOneTotalOrder() {
        val alphabet = listOf("0", "1", "a", "A", " ", "\u00A0", ".", "/", "é", "e\u0301")
        var names = listOf("")
        val all = ArrayList<String>()
        repeat(3) {
            names = names.flatMap { n -> alphabet.map { n + it } }
            all += names
        }
        all += ""
        val sorted = all.sortedWith(NaturalOrder)
        for (i in sorted.indices) for (j in i + 1 until sorted.size) {
            if (NaturalOrder.compare(sorted[i], sorted[j]) >= 0) fail("<${sorted[i]}> sorts before <${sorted[j]}> but does not compare below it")
        }
        assertEquals(all.toSet().size, sorted.toSet().size)
    }

    @Test
    fun naturalOrderHoldsOnRandomTriples() {
        val random = Random(20261218)
        repeat(300_000) {
            checkTriple(NaturalOrder, name(random), name(random), name(random))
        }
    }

    @Test
    fun onlyEqualNamesCompareEqual() {
        val random = Random(42)
        repeat(100_000) {
            val a = name(random)
            val b = name(random)
            assertEquals("<$a> <$b>", a == b, NaturalOrder.compare(a, b) == 0)
        }
    }

    @Test
    fun sortingNeverThrowsAndAgreesWithEveryPair() {
        // TimSort throws when it meets an inconsistent comparator; large lists make that likely.
        val random = Random(7)
        repeat(40) {
            val list = MutableList(2000) { name(random) }
            Collections.shuffle(list, java.util.Random(it.toLong()))
            list.sortWith(NaturalOrder)
            for (i in 0 until list.size - 1) assertTrue("<${list[i]}> <${list[i + 1]}>", NaturalOrder.compare(list[i], list[i + 1]) <= 0)
        }
    }

    @Test
    fun pathsWithSeparatorsHoldToo() {
        val random = Random(99)
        fun path() = List(random.nextInt(1, 4)) { name(random) }.joinToString("/")
        repeat(200_000) { checkTriple(NaturalOrder, path(), path(), path()) }
    }

    private fun entry(random: Random): BookEntry {
        val name = name(random)
        val type = EntryType.entries[random.nextInt(EntryType.entries.size)]
        return BookEntry(File("/books/$name"), name, type == EntryType.FOLDER, type, random.nextLong(0, 4), random.nextLong(0, 4))
    }

    @Test
    fun everyLibraryOrderHoldsOnRandomTriples() {
        val random = Random(1218)
        // Few distinct values, some missing, so ties and "no value" are frequent.
        val values = SortValues { e, key -> (e.name.length + key.ordinal + e.size.toInt()).let { if (it % 5 == 0) null else (it % 3).toLong() } }
        val sorts = SortKey.entries.flatMap { by ->
            listOf(false, true).flatMap { flipped ->
                listOf(false, true).flatMap { folders ->
                    (listOf<SortLevel?>(null) + SortKey.entries.map { SortLevel(it) } + SortKey.entries.map { SortLevel(it, true) })
                        .map { then -> TabSort(SortLevel(by, flipped), then, folders) }
                }
            }
        }
        for (sort in sorts) {
            val c = LibrarySort.comparator(sort, values)
            repeat(2_000) { checkTriple(c, entry(random), entry(random), entry(random)) }
            val list = MutableList(500) { entry(random) }
            list.sortWith(c)
        }
    }
}
