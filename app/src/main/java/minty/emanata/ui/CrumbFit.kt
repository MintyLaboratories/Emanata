package minty.emanata.ui

/** Which crumbs of a path fit a narrow bar whole, free of Android types. */
internal object CrumbFit {

    /** The crumbs before [first] are left out, behind a "…"; the current one gets at most [currentMax] (null: all it wants). */
    data class Fit(val first: Int, val currentMax: Int?)

    /**
     * The most crumbs up to [current] that fit [room] whole. [widths] are the crumbs' own, each
     * after a [separator]; the "…" takes [more] once any is left out, [ahead] is kept for the crumbs
     * after the current one. The current crumb always shows, cut when even alone it does not fit.
     */
    fun of(widths: List<Int>, current: Int, room: Int, separator: Int, more: Int, ahead: Int): Fit {
        if (current !in widths.indices) return Fit(0, null)
        for (first in 0..current) {
            val needed = (if (first > 0) more else 0) + (first..current).sumOf { separator + widths[it] }
            if (needed + ahead <= room) return Fit(first, null)
        }
        // Alone it takes the space of the crumbs ahead too.
        val left = room - separator - if (current > 0) more else 0
        return Fit(current, if (widths[current] <= left) null else left.coerceAtLeast(0))
    }
}
