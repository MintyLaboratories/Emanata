package minty.emanata.ui

import android.content.Context
import android.util.AttributeSet
import android.view.View.MeasureSpec
import android.widget.LinearLayout

/**
 * A vertical [LinearLayout] that takes all the height it is offered, up to [maxHeight]
 * pixels, however little its content needs: a dialog holding it keeps one size while
 * its content changes.
 */
class FillHeightLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : LinearLayout(context, attrs) {

    /** The most it takes; by default [MAX_HEIGHT_DP]. */
    var maxHeight: Int = (MAX_HEIGHT_DP * resources.displayMetrics.density).toInt()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, fill(heightMeasureSpec, maxHeight))
    }

    companion object {
        /** Tall enough for about ten rows, short enough not to tower over a tablet. */
        const val MAX_HEIGHT_DP = 640

        /** [spec] turned exact: the size offered, at most [max]; with no size offered, [max]. */
        fun fill(spec: Int, max: Int): Int {
            val size = MeasureSpec.getSize(spec)
            val height = if (MeasureSpec.getMode(spec) == MeasureSpec.UNSPECIFIED) max else minOf(size, max)
            return MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY)
        }
    }
}
