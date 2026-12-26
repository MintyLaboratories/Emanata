package minty.emanata.ui

import android.content.Context
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.children
import androidx.core.view.isVisible

/**
 * A first view filling the room beside the others, as wide as they are; where that would break a
 * word of its texts, as large text on a phone does, the others go under it, at the row's end.
 */
class SideRow @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : LinearLayout(context, attrs) {

    /** Whether the others go under the first, where [SideRows] says so for all its rows. */
    internal var together: Boolean? = null

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED) arrange(MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight)
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    /** Whether a word of the first view would break beside the others in [room]. */
    internal fun breaks(room: Int): Boolean {
        val first = getChildAt(0) ?: return false
        val free = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        val beside = children.drop(1).filter { it.visibility != View.GONE }.sumOf {
            it.measure(free, free)
            val lp = it.layoutParams as MarginLayoutParams
            it.measuredWidth + lp.marginStart + lp.marginEnd
        }
        return beside > 0 && needs(first) > room - beside
    }

    private fun arrange(room: Int) {
        val first = getChildAt(0) ?: return
        val stacked = together ?: breaks(room)
        if (stacked == (orientation == VERTICAL)) return
        orientation = if (stacked) VERTICAL else HORIZONTAL
        // Read by this very pass, so no new one is asked for.
        for (child in children) (child.layoutParams as LayoutParams).apply {
            if (child === first) {
                width = if (stacked) LayoutParams.MATCH_PARENT else 0
                weight = if (stacked) 0f else 1f
            } else {
                gravity = if (stacked) Gravity.END else Gravity.CENTER_VERTICAL
            }
        }
    }

    /** The width at which no word under [view] breaks. */
    private fun needs(view: View): Int = when {
        !view.isVisible -> 0
        view is TextView -> view.compoundPaddingLeft + WholeWords.widest(view) + view.compoundPaddingRight
        view is ViewGroup -> view.paddingLeft + (view.children.maxOfOrNull(::needs) ?: 0) + view.paddingRight
        else -> 0
    }
}

/** [SideRow]s one under another, all alike: where a word would break in one, what stands beside the first view goes under it in each. */
class SideRows @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : LinearLayout(context, attrs) {

    init {
        orientation = VERTICAL
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED) {
            val room = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
            val rows = children.filterIsInstance<SideRow>().toList()
            val stacked = rows.any { it.breaks(room - it.paddingLeft - it.paddingRight) }
            for (row in rows) {
                if (row.together == stacked) continue
                row.together = stacked
                // Measured anew though its width is the same.
                row.forceLayout()
            }
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}
