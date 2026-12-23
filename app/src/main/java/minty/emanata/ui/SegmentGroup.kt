package minty.emanata.ui

import android.content.Context
import android.icu.text.BreakIterator
import android.text.Layout
import android.text.StaticLayout
import android.util.AttributeSet
import android.view.View
import android.widget.LinearLayout
import androidx.core.view.children
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import minty.emanata.util.Locales

/**
 * Segmented buttons of one width, side by side while every text shows whole on one line or two;
 * where one does not, as in a long language on a phone, one under another.
 */
class SegmentGroup @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : MaterialButtonToggleGroup(context, attrs) {

    /** The buttons' space above and below them as styled, taken away while they are stacked. */
    private var inset = -1

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED) arrange(MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight)
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    private fun arrange(room: Int) {
        val shown = children.filterIsInstance<MaterialButton>().filter { it.visibility != View.GONE }.toList()
        if (shown.isEmpty()) return
        val lines = shown.maxOf { linesIn(it, room / shown.size - it.compoundPaddingLeft - it.compoundPaddingRight) }
        val stacked = lines > MOST_LINES
        if (inset < 0) inset = shown[0].insetTop
        val to = if (stacked) VERTICAL else HORIZONTAL
        if (orientation != to) orientation = to
        for (button in shown) {
            val most = if (stacked) Int.MAX_VALUE else lines
            if (button.maxLines != most) button.maxLines = most
            val space = if (stacked) 0 else inset
            if (button.insetTop != space) {
                button.insetTop = space
                button.insetBottom = space
            }
            // Read by this very pass, so no new one is asked for.
            (button.layoutParams as LinearLayout.LayoutParams).apply {
                width = if (stacked) LinearLayout.LayoutParams.MATCH_PARENT else 0
                height = if (!stacked && lines > 1) LinearLayout.LayoutParams.MATCH_PARENT else LinearLayout.LayoutParams.WRAP_CONTENT
                weight = if (stacked) 0f else 1f
            }
        }
    }

    /** The lines [button]'s text takes in [width] without breaking inside a word; more than [MOST_LINES] where one would. */
    private fun linesIn(button: MaterialButton, width: Int): Int {
        val text = button.text
        if (Layout.getDesiredWidth(text, button.paint) <= width) return 1
        if (width <= 0) return MOST_LINES + 1
        val layout = StaticLayout.Builder.obtain(text, 0, text.length, button.paint, width).build()
        val breaks = BreakIterator.getLineInstance(Locales.of(resources)).apply { setText(text.toString()) }
        val whole = (0 until layout.lineCount - 1).all { breaks.isBoundary(layout.getLineEnd(it)) }
        return if (whole) layout.lineCount else MOST_LINES + 1
    }

    private companion object {
        const val MOST_LINES = 2
    }
}
