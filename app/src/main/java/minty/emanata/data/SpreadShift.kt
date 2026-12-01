package minty.emanata.data

import minty.emanata.reader.Spreads

/**
 * "Shift pairs by one page" as a spread choice at the start of the book's first run
 * ([Spreads.firstRun]): its first page shown alone, or paired with the next, so the pages
 * after it pair on from there. Runs after a break (a wide page, a page alone, another folder)
 * pair as they would without it.
 *
 * Choices are kept by book page ([SpreadOverrides]); [shown] gives them as the pages shown
 * count them, [book] the book page of a page shown, and [options] the pairing options with
 * the shown choices given.
 */
class SpreadShift(
    private val analysis: Spreads.Analysis,
    private val options: (SpreadOverrides) -> Spreads.Options,
    private val shown: (SpreadOverrides) -> SpreadOverrides = { it },
    private val book: (Int) -> Int = { it }
) {
    /** The first run as pairing finds it without the reader's choices. */
    private val run: List<Int>? = Spreads.firstRun(analysis, options(SpreadOverrides()))

    /** True when pairing without the reader's choices puts the run's first page on a screen with the next. */
    private val startsPaired: Boolean by lazy { run != null && paired(Spreads.pair(analysis, options(SpreadOverrides())), run[0]) }

    /** True when the book has a run to shift. */
    val available: Boolean get() = run != null

    /** True when the choices [stored] pair the first run's first page the other way from pairing without them. */
    fun isShifted(stored: SpreadOverrides): Boolean {
        val r = run ?: return false
        return paired(screens(stored), r[0]) != startsPaired
    }

    /**
     * [stored] with the first run shifted by one page ([on]) or not; [stored] itself when it
     * already is so, or without a run. Shifting shows the run's first page alone where the pages
     * after it then pair on from the next, else pairs the next page with the one after it; where
     * the first page stands alone without choices, it is paired with the next. Not shifting drops
     * the choices on the run's first two pages and the pair before them.
     */
    fun shifting(stored: SpreadOverrides, on: Boolean): SpreadOverrides {
        val r = run ?: return stored
        if (isShifted(stored) == on) return stored
        val first = book(r[0])
        val second = book(r[1])
        val before = if (r[0] > 0) book(r[0] - 1) else -1
        if (!on) return SpreadOverrides(stored.alone - first - second, stored.paired - before - first - second)
        if (!startsPaired) return stored.pairing(first, second, before)
        val alone = stored.showingAlone(first, before)
        if (r.size < 3 || paired(screens(alone), r[1])) return alone
        return stored.cleared(first, before).pairing(second, book(r[2]), first)
    }

    private fun screens(stored: SpreadOverrides): List<IntArray> = Spreads.pair(analysis, options(shown(stored)))

    /** True when [page] shares its screen with the page after it. */
    private fun paired(screens: List<IntArray>, page: Int): Boolean = screens.any { it.size == 2 && it[0] == page }
}
