package minty.emanata.ui

import android.content.Context
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView

/**
 * A vertical grid that keeps its place when laid out again. Under a top padding, [GridLayoutManager]
 * takes the row ending right at the padding for the first one shown and moves it below,
 * going up a row with every layout.
 */
class SteadyGridLayoutManager(context: Context, spanCount: Int) : GridLayoutManager(context, spanCount) {

    override fun onLayoutChildren(recycler: RecyclerView.Recycler, state: RecyclerView.State) {
        // A focused cell holds the place by itself.
        if (!state.isPreLayout && focusedChild == null) scrapRowAbove(recycler, state)
        super.onLayoutChildren(recycler, state)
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
}
