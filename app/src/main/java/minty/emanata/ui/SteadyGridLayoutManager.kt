package minty.emanata.ui

import android.content.Context
import android.os.Bundle
import android.os.Parcelable
import android.view.View
import android.view.ViewGroup
import androidx.core.os.BundleCompat
import androidx.core.os.bundleOf
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView

/**
 * A vertical grid that keeps its place when laid out again. Under a top padding, [GridLayoutManager]
 * takes the row ending right at the padding for the first one shown and moves it below,
 * going up a row with every layout. Saved, the place is the first item in view, not one hidden
 * above it, so that a grid of other columns comes back to it too.
 */
class SteadyGridLayoutManager(context: Context, spanCount: Int) : GridLayoutManager(context, spanCount) {

    /** The first item in view when the place just given back was saved, until it is laid out. */
    private var savedFirst = RecyclerView.NO_POSITION

    override fun onLayoutChildren(recycler: RecyclerView.Recycler, state: RecyclerView.State) {
        // A focused cell holds the place by itself.
        if (!state.isPreLayout && focusedChild == null) scrapRowAbove(recycler, state)
        super.onLayoutChildren(recycler, state)
        if (savedFirst != RecyclerView.NO_POSITION && !state.isPreLayout && childCount > 0) showSavedFirst(recycler, state)
    }

    /** Shows the row of [savedFirst] whole where rows are less tall than those it was saved with, and all of it went above the top. */
    private fun showSavedFirst(recycler: RecyclerView.Recycler, state: RecyclerView.State) {
        val first = savedFirst
        savedFirst = RecyclerView.NO_POSITION
        val cell = findViewByPosition(first) ?: return
        if (bottomOf(cell) > paddingTop) return
        scrollToPositionWithOffset(first, 0)
        super.onLayoutChildren(recycler, state)
    }

    /** [GridLayoutManager] saves the place of the first cell attached, so those above the ones in view are detached meanwhile. */
    override fun onSaveInstanceState(): Parcelable {
        val cells = (0 until childCount).mapNotNull(::getChildAt)
        val above = cells.takeWhile { bottomOf(it) <= paddingTop }
        // Attached again, a focused cell would be scrolled to.
        val hidden = if (above.size == cells.size || focusedChild in above) emptyList() else above
        val first = cells.getOrNull(hidden.size)?.let(::getPosition) ?: savedFirst
        hidden.forEach(::detachView)
        val place = try {
            super.onSaveInstanceState()
        } finally {
            hidden.forEachIndexed { i, cell -> attachView(cell, i) }
        }
        return bundleOf(KEY_PLACE to place, KEY_FIRST to first)
    }

    override fun onRestoreInstanceState(state: Parcelable?) {
        if (state !is Bundle) return super.onRestoreInstanceState(state)
        state.classLoader = GridLayoutManager::class.java.classLoader
        savedFirst = state.getInt(KEY_FIRST, RecyclerView.NO_POSITION)
        super.onRestoreInstanceState(BundleCompat.getParcelable(state, KEY_PLACE, Parcelable::class.java))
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
        const val KEY_PLACE = "place"
        const val KEY_FIRST = "first"
    }
}
