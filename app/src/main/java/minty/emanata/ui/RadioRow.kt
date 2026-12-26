package minty.emanata.ui

import android.content.Context
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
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
        if (MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED) sideBySide = shareWidth(MeasureSpec.getSize(widthMeasureSpec))
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}

/** Buttons that act, with an equal share of the width each while that breaks no word of theirs; else one under another. [WholeWordsButton]s keep it so as their names change. */
class EvenRow @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : LinearLayout(context, attrs) {

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED) shareWidth(MeasureSpec.getSize(widthMeasureSpec))
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}

/**
 * Puts the buttons shown side by side with an equal share of [width], or one under another where that
 * would break a word of theirs. Returns the width that keeps them side by side; 0 once stacked.
 */
private fun LinearLayout.shareWidth(width: Int): Int {
    val shown = children.filterIsInstance<Button>().filter { it.visibility != View.GONE }.toList()
    if (shown.isEmpty()) return 0
    val widest = shown.maxOf { it.compoundPaddingLeft + WholeWords.widest(it) + it.compoundPaddingRight }
    val stacked = widest > (width - paddingLeft - paddingRight) / shown.size
    val to = if (stacked) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
    if (orientation != to) orientation = to
    // Read by the measuring under way, so no new one is asked for.
    for (button in shown) (button.layoutParams as LinearLayout.LayoutParams).apply {
        this.width = if (stacked) LinearLayout.LayoutParams.MATCH_PARENT else 0
        weight = if (stacked) 0f else 1f
    }
    return if (stacked) 0 else widest * shown.size + paddingLeft + paddingRight
}
