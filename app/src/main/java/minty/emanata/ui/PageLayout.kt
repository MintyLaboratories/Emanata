package minty.emanata.ui

import minty.emanata.reader.Half

/**
 * Maps pager items to pages. Without [views], a single-page layout shows page i as
 * item i and a spread pairs pages (0, 1), (2, 3), ... with an odd last page alone.
 * With [views], item i shows `views[i]`: one or two parts, each a page or one half of
 * one, in reading order, as the spread engine laid them out; a page split in halves
 * spans two items. A [spread] layout's items are two-slot rows; [rtl] puts the first
 * part of a pair on the right. The items in [joined] show two pages that are one picture,
 * a spread in two files. No item shows the pages [leftOut] of [views]: each stands for the
 * next page shown, or the last one at the end.
 */
class PageLayout(
    val spread: Boolean,
    private val rtl: Boolean = false,
    private val views: List<List<Part>>? = null,
    private val joined: Set<Int> = emptySet(),
    private val leftOut: Set<Int> = emptySet()
) {

    /** What one slot shows: [page], whole or one [half] of it. */
    data class Part(val page: Int, val half: Half = Half.WHOLE)

    /** True when [other] maps items to the same parts on screen. */
    fun sameAs(other: PageLayout): Boolean = spread == other.spread && rtl == other.rtl && views == other.views && joined == other.joined

    /** True when [other] shows the same items as this, out of [pageCount] pages, however either is made. */
    fun sameItems(other: PageLayout, pageCount: Int): Boolean {
        if (spread != other.spread || rtl != other.rtl) return false
        val n = itemCount(pageCount)
        if (n != other.itemCount(pageCount)) return false
        return (0 until n).all { readingParts(it, pageCount) == other.readingParts(it, pageCount) && joined(it) == other.joined(it) }
    }

    /** True when [item] shows the two halves of one picture, in two files. */
    fun joined(item: Int): Boolean = item in joined

    /** True when items are laid out from [views] (or as pairs), so chapters cannot be laid end to end. */
    val grouped: Boolean get() = spread || views != null

    /** The first item showing each page, or standing for one [leftOut], for [views]. */
    private val itemOfPage: IntArray? = views?.let { v ->
        val pages = maxOf(v.maxOfOrNull { parts -> parts.maxOfOrNull { it.page } ?: -1 } ?: -1, leftOut.maxOrNull() ?: -1) + 1
        IntArray(pages) { -1 }.also { map ->
            for ((item, parts) in v.withIndex()) for (p in parts) if (map[p.page] < 0) map[p.page] = item
            for (p in leftOut.sortedDescending()) if (map[p] < 0) map[p] = map.getOrNull(p + 1) ?: (v.size - 1)
        }
    }

    /** The item showing each part, for [views]. */
    private val itemOfPart: Map<Part, Int>? = views?.let { v ->
        HashMap<Part, Int>().also { map -> for ((item, parts) in v.withIndex()) for (p in parts) map.putIfAbsent(p, item) }
    }

    /** The item showing [part]; for a part no view holds, the first item showing its page. */
    fun itemOf(part: Part): Int = itemOfPart?.get(part) ?: itemOf(part.page)

    /** The item showing the [half][Part.half] [part] is; null for a whole page, and where no view holds that half. */
    fun itemShowing(part: Part): Int? = if (part.half == Half.WHOLE) null else itemOfPart?.get(part)


    /** Items needed to show [pageCount] pages. */
    fun itemCount(pageCount: Int): Int = when {
        views != null -> views.size
        spread -> (pageCount.coerceAtLeast(0) + 1) / 2
        else -> pageCount.coerceAtLeast(0)
    }

    /** The first item showing [page]. */
    fun itemOf(page: Int): Int {
        val map = itemOfPage ?: return if (spread) page / 2 else page
        return when {
            page < 0 -> -1
            page >= map.size -> views!!.size + (page - map.size)
            else -> map[page]
        }
    }

    /** The last item showing [page]: its second half's, once it is split in two. */
    fun lastItemOf(page: Int): Int {
        val item = itemOf(page)
        return if (views?.getOrNull(item + 1)?.first()?.page == page) item + 1 else item
    }

    /** [page], or the first page of the item standing for it when it is [leftOut]. */
    fun shownPage(page: Int): Int = if (page in leftOut) firstPage(itemOf(page)) else page

    /** The first page, in reading order, that [item] shows; outside the views, the page it would be. */
    fun firstPage(item: Int): Int {
        val v = views ?: return if (spread) item * 2 else item
        return when {
            item < 0 -> -1
            item >= v.size -> (itemOfPage?.size ?: 0) + (item - v.size)
            else -> v[item].first().page
        }
    }

    /** The last page, in reading order, that [item] shows out of [pageCount]. */
    fun lastPage(item: Int, pageCount: Int): Int {
        val v = views ?: return minOf(if (spread) item * 2 + 1 else item, pageCount - 1)
        return v.getOrNull(item)?.last()?.page ?: minOf(firstPage(item), pageCount - 1)
    }

    /**
     * The first page of the item [delta] items away from the one showing [page];
     * below 0 or at least the page count when that steps out of the book.
     */
    fun step(page: Int, delta: Int): Int = firstPage(itemOf(page) + delta)

    /** True when [item] holds a single part. */
    fun alone(item: Int, pageCount: Int): Boolean = slots(item, pageCount).count { it != NONE } <= 1

    /** True when [page] has its item to itself: always, or a spread's lone page. */
    fun shownAlone(page: Int, pageCount: Int): Boolean = alone(itemOf(page), pageCount)

    /** True when [page] is on the item that shows the last of [pageCount] pages. */
    fun onLastItem(page: Int, pageCount: Int): Boolean =
        itemOf(page) >= itemOf((pageCount - 1).coerceAtLeast(0))

    /** True when [item] is the last item of [pageCount] pages, or past it. */
    fun isLastItem(item: Int, pageCount: Int): Boolean = item >= itemCount(pageCount) - 1

    /**
     * The page each slot of [item] shows, left to right on screen, or [NONE] for a
     * slot with no page (past the end, or the empty half beside a lone page).
     */
    fun slots(item: Int, pageCount: Int): IntArray = parts(item, pageCount).let { p -> IntArray(p.size) { p[it]?.page ?: NONE } }

    /** The part each slot of [item] shows, left to right on screen, as [slots]; null for an empty slot. */
    fun parts(item: Int, pageCount: Int): Array<Part?> {
        val v = views
        if (v != null) {
            val parts = v.getOrNull(item)?.filter { it.page in 0 until pageCount }.orEmpty()
            val ordered = if (rtl && spread) parts.reversed() else parts
            return if (spread) {
                if (ordered.size >= 2) arrayOf(ordered[0], ordered[1]) else arrayOf(ordered.firstOrNull(), null)
            } else {
                arrayOf(ordered.firstOrNull())
            }
        }
        if (!spread) return arrayOf(partOrNone(item, pageCount))
        val first = partOrNone(item * 2, pageCount)
        val second = partOrNone(item * 2 + 1, pageCount)
        return if (rtl) arrayOf(second, first) else arrayOf(first, second)
    }

    /** The parts of [item] in reading order, out of [pageCount] pages. */
    private fun readingParts(item: Int, pageCount: Int): List<Part> {
        views?.let { v -> return v.getOrNull(item)?.filter { it.page in 0 until pageCount }.orEmpty() }
        val first = if (spread) item * 2 else item
        return (first..(if (spread) first + 1 else first)).filter { it in 0 until pageCount }.map { Part(it) }
    }

    /**
     * This layout through [item], then [next] for the pages after it: [next]'s items that
     * start past them, each page in between alone but those it leaves out. The items up to
     * [item] keep their parts and joins whatever [next] makes of them.
     */
    fun keeping(item: Int, next: PageLayout, pageCount: Int): PageLayout {
        val kept = (0..item.coerceAtMost(itemCount(pageCount) - 1)).map { readingParts(it, pageCount) }
        val last = kept.lastOrNull()?.maxOfOrNull { it.page } ?: -1
        val out = ArrayList<List<Part>>(kept)
        val outJoined = (0 until kept.size).filterTo(HashSet()) { joined(it) }
        val without = leftOut.filterTo(HashSet()) { it <= last } + next.leftOut.filter { it > last }
        var page = last + 1
        for (i in 0 until next.itemCount(pageCount)) {
            val parts = next.readingParts(i, pageCount)
            val first = parts.firstOrNull()?.page ?: continue
            if (first <= last) continue
            while (page < first) page++.let { if (it !in without) out += listOf(Part(it)) }
            if (next.joined(i)) outJoined += out.size
            out += parts
            page = parts.maxOf { it.page } + 1
        }
        while (page < pageCount) page++.let { if (it !in without) out += listOf(Part(it)) }
        // Two-slot rows only where some item holds two parts, as a merged layout has them.
        val rows = if (out.any { it.size > 1 }) spread || next.spread else spread
        return PageLayout(rows, next.rtl, out, outJoined, without)
    }

    /**
     * This layout of [pageCount] pages with only the front of each of [covers], wrapped around
     * the book in one image: its right half, or its left one read right to left.
     */
    fun showingFronts(covers: Set<Int>, pageCount: Int): PageLayout {
        if (covers.isEmpty()) return this
        val front = if (rtl) Half.LEFT else Half.RIGHT
        val fronts = (0 until itemCount(pageCount)).map { item ->
            readingParts(item, pageCount).map { if (it.page in covers && it.half == Half.WHOLE) it.copy(half = front) else it }
        }
        return PageLayout(spread, rtl, fronts, joined, leftOut)
    }

    /** The first item through [item] that pairs a whole page [alone] says needs a screen of its own; -1 for none. */
    fun firstPairing(item: Int, pageCount: Int, alone: (Int) -> Boolean): Int =
        (0..item.coerceAtMost(itemCount(pageCount) - 1)).firstOrNull { i ->
            val parts = readingParts(i, pageCount)
            parts.size > 1 && parts.any { it.half == Half.WHOLE && alone(it.page) }
        } ?: -1

    /** The slot of its item that [page] shows in, left to right on screen; -1 when out of the book. */
    fun slotOf(page: Int, pageCount: Int): Int = slots(itemOf(page), pageCount).indexOf(page)

    private fun partOrNone(page: Int, pageCount: Int) = if (page in 0 until pageCount) Part(page) else null

    companion object {
        const val NONE = -1

        /** A [spread] layout of [views] given as page indices in reading order, each page whole; [joined] and [leftOut] as for [PageLayout]. */
        fun of(views: List<IntArray>, spread: Boolean, rtl: Boolean, joined: Set<Int> = emptySet(), leftOut: Set<Int> = emptySet()): PageLayout =
            PageLayout(spread, rtl, views.map { v -> v.map { Part(it) } }, joined, leftOut)

        /**
         * One page a screen for [count] pages but those [leftOut], each page [splittable] says is a
         * spread in one file shown as its two halves in reading order: the right one first when [rtl].
         */
        fun split(count: Int, rtl: Boolean, leftOut: Set<Int> = emptySet(), splittable: (Int) -> Boolean): PageLayout {
            val first = if (rtl) Half.RIGHT else Half.LEFT
            val second = if (rtl) Half.LEFT else Half.RIGHT
            val views = (0 until count).filter { it !in leftOut }.flatMap { i ->
                if (splittable(i)) listOf(listOf(Part(i, first)), listOf(Part(i, second))) else listOf(listOf(Part(i)))
            }
            return PageLayout(false, rtl, views, leftOut = leftOut)
        }
    }
}
