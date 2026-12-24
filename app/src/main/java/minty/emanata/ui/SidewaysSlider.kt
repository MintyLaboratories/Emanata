package minty.emanata.ui

import android.annotation.SuppressLint
import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import com.google.android.material.slider.Slider
import kotlin.math.abs

/**
 * The touches of a horizontal slider [view]: [handle] gets only those that are a tap or start
 * out more sideways than not, from their first event on. The page around may take any other for
 * scrolling; [handle] never hears of it, whether or not the page scrolls.
 */
class SidewaysTouch(private val view: View, private val handle: (MotionEvent) -> Unit) {
    private val slop = ViewConfiguration.get(view.context).scaledTouchSlop

    /** The touch's first event, until its way is known. */
    private var down: MotionEvent? = null

    /** True while the touch is [handle]'s. */
    private var ours = false

    /** For the view's own `onTouchEvent`. */
    fun onTouchEvent(event: MotionEvent): Boolean {
        val action = event.actionMasked
        if (action == MotionEvent.ACTION_DOWN) {
            drop()
            ours = false
            down = MotionEvent.obtain(event)
            return true
        }
        down?.let { first ->
            val x = abs(event.x - first.x)
            val y = abs(event.y - first.y)
            when {
                action == MotionEvent.ACTION_CANCEL -> drop()
                x > slop || y > slop -> if (x > y) take(first) else drop()
                action == MotionEvent.ACTION_UP -> take(first)
            }
        }
        if (ours) handle(event)
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) ours = false
        return true
    }

    /** Gives the touch to [handle], its [first] event first, and keeps the page from scrolling with it. */
    private fun take(first: MotionEvent) {
        ours = true
        view.parent?.requestDisallowInterceptTouchEvent(true)
        handle(first)
        drop()
    }

    private fun drop() {
        down?.recycle()
        down = null
    }
}

/**
 * Material's slider for vertical pages: a tap or a sideways drag moves it, a vertical swipe never
 * does ([SidewaysTouch]). Material's own moves at the first touch wherever the page is too short to scroll.
 */
class SidewaysSlider @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : Slider(context, attrs) {
    private val touch = SidewaysTouch(this) { super.onTouchEvent(it) }

    @SuppressLint("ClickableViewAccessibility") // As in Material's slider, a tap sets the value and clicks nothing.
    override fun onTouchEvent(event: MotionEvent): Boolean = if (isEnabled) touch.onTouchEvent(event) else super.onTouchEvent(event)
}
