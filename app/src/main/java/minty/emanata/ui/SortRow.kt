package minty.emanata.ui

import android.annotation.SuppressLint
import android.content.Context
import android.text.Layout
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.ceil

/**
 * A [name] and, at the other end, its [detail]; in a [Compact] window too narrow for both on
 * one line, the detail goes under the name.
 */
@SuppressLint("ViewConstructor")
internal class SortRow(context: Context, private val name: TextView, private val detail: TextView?) : LinearLayout(context) {
    private val density = resources.displayMetrics.density
    private val gap = (GAP_DP * density).toInt()

    init {
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = (HEIGHT_DP * density).toInt()
        addView(name)
        detail?.let(::addView)
        arrange(stacked = false)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (detail != null && Compact.of(resources) && View.MeasureSpec.getMode(widthMeasureSpec) != View.MeasureSpec.UNSPECIFIED) {
            val stacked = 2 * gap + natural(name) + gap + natural(detail) > View.MeasureSpec.getSize(widthMeasureSpec)
            if (stacked != (orientation == VERTICAL)) arrange(stacked)
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    /** The width [text] needs on one line. */
    private fun natural(text: TextView): Int = ceil(Layout.getDesiredWidth(text.text, text.paint)).toInt()

    private fun arrange(stacked: Boolean) {
        orientation = if (stacked) VERTICAL else HORIZONTAL
        val vertical = if (stacked) gap / 2 else 0
        setPaddingRelative(gap, vertical, gap, vertical)
        name.layoutParams = if (stacked) LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT) else LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
        detail?.layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = if (stacked) 0 else gap }
    }

    private companion object {
        const val HEIGHT_DP = 48

        /** The room beside the texts and between them. */
        const val GAP_DP = 12
    }
}
