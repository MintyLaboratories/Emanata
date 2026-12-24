package minty.emanata.ui

import android.content.Context
import android.os.Bundle
import android.os.Parcelable
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView

/**
 * A vertical grid that keeps its place when laid out again. Under a top padding, [GridLayoutManager]
 * takes the row ending right at the padding for the first one shown and moves it below,
 * going up a row with every layout. Saved, the place is the first item in view, not one hidden
 * above it, so that a grid of other columns comes back to it too. A place given back is the one
 * saved again until the grid is scrolled, so that turning there and back moves nothing.
 */
class SteadyGridLayoutManager(context: Context, spanCount: Int) : GridLayoutManager(context, spanCount) {

    /** The item the place given back is at; none once the grid was scrolled or items before it came or went. */
    private var held = RecyclerView.NO_POSITION

    /** Where the row of [held] started below the top padding when it was saved. */
    private var heldTop = 0

    /** Whether [held] is still to be laid out. */
    private var waiting = false

    /** Whether a scroll was asked for since the last layout: a place given back does not undo it. */
    private var asked = false

    override fun onLayoutChildren(recycler: RecyclerView.Recycler, state: RecyclerView.State) {
        asked = false
        // A focused cell holds the place by itself.
        if (!state.isPreLayout && focusedChild == null) scrapRowAbove(recycler, state)
        super.onLayoutChildren(recycler, state)
        if (waiting && !state.isPreLayout) showHeld(recycler, state)
    }

    /** Shows the row of [held] whole where rows are less tall than those it was saved with, and all of it went above the top. */
    private fun showHeld(recycler: RecyclerView.Recycler, state: RecyclerView.State) {
        waiting = false
        // Without that item, the grid begins at its start.
        if (held >= state.itemCount) return letGo()
        val cell = findViewByPosition(held) ?: return
        if (bottomOf(cell) > paddingTop) return
        super.scrollToPositionWithOffset(held, 0)
        super.onLayoutChildren(recycler, state)
    }

    override fun onSaveInstanceState(): Parcelable? {
        if (held in 0 until itemCount || waiting) return placeOf(held, heldTop)
        val cells = (0 until childCount).mapNotNull(::getChildAt)
        val first = cells.firstOrNull { bottomOf(it) > paddingTop } ?: cells.firstOrNull() ?: return super.onSaveInstanceState()
        return placeOf(getPosition(first), topOf(first) - paddingTop)
    }

    private fun placeOf(first: Int, top: Int) = Bundle().apply {
        putInt(KEY_FIRST, first)
        putInt(KEY_TOP, top)
    }

    override fun onRestoreInstanceState(state: Parcelable?) {
        if (state !is Bundle) return super.onRestoreInstanceState(state)
        if (asked) return
        held = state.getInt(KEY_FIRST)
        heldTop = state.getInt(KEY_TOP)
        waiting = true
        super.scrollToPositionWithOffset(held, heldTop)
    }

    private fun letGo() {
        held = RecyclerView.NO_POSITION
        waiting = false
    }

    override fun scrollToPosition(position: Int) {
        letGo()
        asked = true
        super.scrollToPosition(position)
    }

    override fun scrollToPositionWithOffset(position: Int, offset: Int) {
        letGo()
        asked = true
        super.scrollToPositionWithOffset(position, offset)
    }

    override fun scrollVerticallyBy(dy: Int, recycler: RecyclerView.Recycler, state: RecyclerView.State): Int =
        super.scrollVerticallyBy(dy, recycler, state).also { if (it != 0) letGo() }

    /** Items from [position] on came, went or moved: known when a place still waiting was given back. */
    private fun shifted(position: Int) {
        if (!waiting && position <= held) letGo()
    }

    override fun onItemsAdded(recyclerView: RecyclerView, positionStart: Int, itemCount: Int) {
        super.onItemsAdded(recyclerView, positionStart, itemCount)
        shifted(positionStart)
    }

    override fun onItemsRemoved(recyclerView: RecyclerView, positionStart: Int, itemCount: Int) {
        super.onItemsRemoved(recyclerView, positionStart, itemCount)
        shifted(positionStart)
    }

    override fun onItemsMoved(recyclerView: RecyclerView, from: Int, to: Int, itemCount: Int) {
        super.onItemsMoved(recyclerView, from, to, itemCount)
        shifted(minOf(from, to))
    }

    /** Takes out the row ending right at the top padding, if a row in view can hold the place instead. */
    private fun scrapRowAbove(recycler: RecyclerView.Recycler, state: RecyclerView.State) {
        val cells = (0 until childCount).mapNotNull(::getChildAt)
        val above = cells.filter { bottomOf(it) == paddingTop }
        if (above.isNotEmpty() && cells.any { holdsPlace(it, state) }) above.forEach { detachAndScrapView(it, recycler) }
    }

    /** True when [cell] is in view, still in the list and the first of its row. */
    private fun holdsPlace(cell: View, state: RecyclerView.State): Boolean {
        val position = getPosition(cell)
        return bottomOf(cell) > paddingTop && topOf(cell) < height - paddingBottom &&
            !(cell.layoutParams as RecyclerView.LayoutParams).isItemRemoved &&
            position in 0 until state.itemCount && spanSizeLookup.getSpanIndex(position, spanCount) == 0
    }

    private fun topOf(cell: View) = getDecoratedTop(cell) - (cell.layoutParams as ViewGroup.MarginLayoutParams).topMargin

    private fun bottomOf(cell: View) = getDecoratedBottom(cell) + (cell.layoutParams as ViewGroup.MarginLayoutParams).bottomMargin

    private companion object {
        const val KEY_FIRST = "first"
        const val KEY_TOP = "top"
    }
}
