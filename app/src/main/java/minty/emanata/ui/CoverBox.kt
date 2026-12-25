package minty.emanata.ui

import android.content.Context
import android.util.AttributeSet
import android.widget.FrameLayout
import kotlin.math.roundToInt

/** A thumbnail's box. In a grid it is as high as [ratio] (width / height) makes it at its width; without one it is as laid out. */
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

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val height = if (ratio <= 0f) heightMeasureSpec
        else MeasureSpec.makeMeasureSpec((MeasureSpec.getSize(widthMeasureSpec) / ratio).roundToInt(), MeasureSpec.EXACTLY)
        super.onMeasure(widthMeasureSpec, height)
    }
}
