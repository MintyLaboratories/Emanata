package minty.emanata.ui

import android.content.Context
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import androidx.core.view.children
import kotlin.math.max

/** Radio buttons side by side, all as wide, while that breaks no word of theirs; else one under another. */
class RadioRow @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : RadioGroup(context, attrs) {

    /** The width at which every button's share holds its widest word; 0 while stacked. */
    private var sideBySide = 0

    init {
        // By their middles: where a baseline is shared, a button of two lines leaves the row.
        isBaselineAligned = false
        gravity = Gravity.CENTER_VERTICAL
    }

    /** Left to choose its width, the row takes what keeps its buttons side by side. */
    override fun getSuggestedMinimumWidth(): Int = max(super.getSuggestedMinimumWidth(), sideBySide)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED) arrange(MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight)
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    private fun arrange(room: Int) {
        val shown = children.filterIsInstance<RadioButton>().filter { it.visibility != View.GONE }.toList()
        if (shown.isEmpty()) return
        val widest = shown.maxOf { it.compoundPaddingLeft + WholeWords.widest(it) + it.compoundPaddingRight }
        val stacked = widest > room / shown.size
        sideBySide = if (stacked) 0 else widest * shown.size + paddingLeft + paddingRight
        val to = if (stacked) VERTICAL else HORIZONTAL
        if (orientation != to) orientation = to
        // Read by this very pass, so no new one is asked for.
        for (button in shown) (button.layoutParams as LinearLayout.LayoutParams).apply {
            width = if (stacked) LinearLayout.LayoutParams.MATCH_PARENT else 0
            weight = if (stacked) 0f else 1f
        }
    }
}
