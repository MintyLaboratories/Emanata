package minty.emanata.ui

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import androidx.core.view.children

/** Radio buttons side by side, all as wide, while that breaks no word of theirs; else one under another. */
class RadioRow @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : RadioGroup(context, attrs) {

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED) arrange(MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight)
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    private fun arrange(room: Int) {
        val shown = children.filterIsInstance<RadioButton>().filter { it.visibility != View.GONE }.toList()
        if (shown.isEmpty()) return
        val share = room / shown.size
        val stacked = shown.any { it.compoundPaddingLeft + WholeWords.widest(it) + it.compoundPaddingRight > share }
        val to = if (stacked) VERTICAL else HORIZONTAL
        if (orientation != to) orientation = to
        // Read by this very pass, so no new one is asked for.
        for (button in shown) (button.layoutParams as LinearLayout.LayoutParams).apply {
            width = if (stacked) LinearLayout.LayoutParams.MATCH_PARENT else 0
            weight = if (stacked) 0f else 1f
        }
    }
}
