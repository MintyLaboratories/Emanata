package minty.emanata.ui

import android.content.Context
import android.util.AttributeSet
import android.widget.FrameLayout
import kotlin.math.roundToInt

/**
 * A thumbnail's box. In a grid it is as high as [ratio] (width / height) makes it at its width, or
 * [shorter] px less high and as much narrower; without a ratio it is as laid out.
 */
class CoverBox @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    var ratio = 0f
        set(value) {
            if (field == value) return
            field = value
            requestLayout()
        }

    var shorter = 0
        set(value) {
            if (field == value) return
            field = value
            requestLayout()
        }

    /** Its size as last measured in a grid, but for [shorter]. */
    var fullWidth = 0
        private set
    var fullHeight = 0
        private set

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (ratio <= 0f) return super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        fullWidth = MeasureSpec.getSize(widthMeasureSpec)
        fullHeight = (fullWidth / ratio).roundToInt()
        val height = (fullHeight - shorter).coerceAtLeast(0)
        val fitting = if (shorter == 0) fullWidth else (height * ratio).roundToInt()
        super.onMeasure(MeasureSpec.makeMeasureSpec(fitting, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY))
    }
}
