package minty.emanata.data

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import minty.emanata.testing.PrefsDisk
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.TreeMap
import java.util.TreeSet
import kotlin.random.Random

/**
 * A made-up book read online and in a copy that leaves out some of its pages, by turns, what is kept for it
 * set at random in either: each page keeps what it was given in both ([Library.countPages]). A failure
 * prints its seed and the fewest steps found that fail. `-Demanata.library.runs=5000` runs more.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RandomPageCountsTest {

    private enum class Op { SWITCH, READ, MARK, HIDE, SHOW, SHOW_ALL, COVER, ALONE, PAIR, PLAIN, CLEAR }

    private data class Step(val op: Op, val n: Int)

    @Test
    fun eachPageKeepsWhatItWasGivenInBothVersions() {
        val runs = System.getProperty("emanata.library.runs")?.toInt() ?: 1000
        for (seed in 1L..runs) {
            var least = Random(seed).let { r -> List(25) { Step(if (r.nextInt(4) == 0) Op.SWITCH else Op.entries.random(r), r.nextInt(1000)) } }
            wrong(seed, least) ?: continue
            var i = 0
            while (i < least.size) least.filterIndexed { k, _ -> k != i }.let { if (wrong(seed, it) != null) { least = it; i = 0 } else i++ }
            fail("seed $seed: ${wrong(seed, least)}\n$least")
        }
    }

    /** What the library has otherwise than it must after [steps]; null for nothing. */
    private fun wrong(seed: Long, steps: List<Step>): String? {
        val r = Random(seed)
        val online = List(r.nextInt(3, 9)) { it }
        val out = online.filter { r.nextInt(3) == 0 }.take(online.size - 2).ifEmpty { listOf(online.random(r)) }.toSet()
        val copy = online - out
        val library = Library(PrefsDisk(ApplicationProvider.getApplicationContext()))
        val book = BookRef(BookId(0xa), "/books/a.pdf")
        library.setPageCounts(book.id, PageCounts(online.size, copy.size, out))

        // The book as it must be, its pages by their places online.
        var pages = online
        val hidden = TreeSet<Int>()
        val marks = TreeMap<Int, Set<String>>()
        var place: Int? = null
        var cover: Int? = null
        var spreads = SpreadOverrides()
        // Choices for pages the copy leaves out, while it is read.
        var away = SpreadOverrides()

        fun shown() = pages - hidden
        fun landing(page: Int) = shown().firstOrNull { it >= page } ?: shown().last()
        fun settle() {
            val was = TreeMap(marks)
            marks.clear()
            for ((page, notes) in was) landing(page).let { marks[it] = TreeSet(marks[it].orEmpty() + notes) }
            place = place?.let(::landing)
        }
        fun at(page: Int) = pages.indexOf(page)
        fun of(all: Set<Int>) = all.filter { it in pages }.mapTo(HashSet(), ::at)
        fun spread(to: SpreadOverrides) {
            library.setSpreadOverrides(book, SpreadOverrides(of(to.alone), of(to.paired)))
            spreads = to
        }

        /** Choices for pages not in the copy wait, and come back but where those made in it leave no room for them. */
        fun turnSpreads() {
            val here = pages.toSet()
            if (pages === copy) {
                away = SpreadOverrides(spreads.alone - here, spreads.paired - here)
                spreads = SpreadOverrides(spreads.alone intersect here, spreads.paired intersect here)
            } else {
                val alone = away.alone.filter { it - 1 !in spreads.paired }
                val paired = away.paired.filter { it - 1 !in spreads.paired && it + 1 !in spreads.paired && it + 1 !in spreads.alone }
                spreads = SpreadOverrides(spreads.alone + alone, spreads.paired + paired)
            }
        }

        fun differs(): String? {
            val shown = shown()
            val hides = library.hiddenPages(book.id).map { pages.getOrNull(it) }.toSet()
            if (hides != hidden.filter { it in pages }.toSet()) return "hides $hides, not ${hidden.filter { it in pages }}"
            val marked = library.bookmarksFor(book.id).associate { shown.getOrNull(it.page) to TreeSet(it.note.lines()) }
            if (marked != marks) return "bookmarks $marked, not $marks"
            val left = library.historyFor(book.id)?.let { shown.getOrNull(it.page) to it.total }
            if (left != place?.let { it to shown.size }) return "left at $left, not $place of ${shown.size}"
            val covers = library.coverPage(book.id)?.let { pages.getOrNull(it) }
            if (covers != cover?.takeIf { it in pages && at(it) > 0 }) return "cover $covers, not $cover"
            val chosen = library.spreadOverrides(book.id).let { o -> SpreadOverrides(o.alone.mapTo(HashSet()) { pages[it] }, o.paired.mapTo(HashSet()) { pages[it] }) }
            if (chosen != spreads) return "spreads $chosen, not $spreads"
            return null
        }

        for ((i, step) in steps.withIndex()) {
            val page = shown()[step.n % shown().size]
            val spot = shown().indexOf(page)
            when (step.op) {
                Op.SWITCH -> {
                    val last = place == shown().last()
                    pages = if (pages === online) copy else online
                    if ((pages - hidden).isEmpty()) return null
                    library.countPages(book.id, pages.size)
                    settle()
                    turnSpreads()
                    // One read to its end still is.
                    if (last) place = shown().last()
                }
                Op.CLEAR -> {
                    library.clearLibraryData()
                    if (library.pageCounts(book.id) != null) return "page counts left by clearing"
                    // Downloaded again.
                    library.setPageCounts(book.id, PageCounts(online.size, copy.size, out))
                    pages = online
                    hidden.clear()
                    marks.clear()
                    place = null
                    cover = null
                    spreads = SpreadOverrides()
                    away = SpreadOverrides()
                }
                Op.READ -> {
                    library.addHistory(HistoryItem(book.path, "a.pdf", spot, shown().size, i.toLong(), book.id))
                    place = page
                }
                Op.MARK -> {
                    library.addBookmark(Bookmark(book.path, "a.pdf", spot, "$i", i.toLong(), book.id))
                    marks[page] = setOf("$i")
                }
                Op.HIDE -> if (shown().size > 1) {
                    library.setHiddenPages(book, of(hidden + page), pages.size)
                    hidden += page
                    settle()
                }
                Op.SHOW, Op.SHOW_ALL -> {
                    val back = pages.filter { it in hidden }.let { all -> if (step.op == Op.SHOW) all.take(1) else all }.toSet()
                    hidden -= back
                    library.setHiddenPages(book, of(hidden), pages.size)
                }
                Op.COVER -> {
                    library.setCoverPage(book, at(page))
                    cover = page.takeIf { at(it) > 0 }
                }
                Op.ALONE, Op.PAIR, Op.PLAIN -> {
                    val before = pages.getOrElse(at(page) - 1) { -1 }
                    val after = pages.getOrNull(at(page) + 1)
                    spread(if (step.op == Op.ALONE) spreads.showingAlone(page, before) else if (step.op == Op.PAIR && after != null) spreads.pairing(page, after, before) else spreads.cleared(page, before))
                }
            }
            differs()?.let { return "$it after step $i of a book of $online without $out" }
        }
        return null
    }
}
