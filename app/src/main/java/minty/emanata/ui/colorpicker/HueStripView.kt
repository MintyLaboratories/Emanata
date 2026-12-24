package minty.emanata.ui.colorpicker

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Bundle
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.RangeInfoCompat
import com.google.android.material.color.MaterialColors
import minty.emanata.R
import minty.emanata.ui.SidewaysTouch
import kotlin.math.roundToInt

/**
 * The fine pane's hue strip: OKLCh hue 0° (left) to 360° (right), each hue at its most vivid
 * color. Dragging sideways or tapping sets [hue] ([SidewaysTouch]); left and right keys and the
 * accessibility service's scroll actions step it by [STEP] degrees.
 */
class HueStripView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    /** The hue in degrees, 0 until 360. */
    var hue: Float = 0f
        set(v) {
            val h = if (v >= 0f && v < 360f) v else ((v % 360f) + 360f) % 360f
            if (field == h) return
            field = h
            invalidate()
            if (isAttachedToWindow) ViewCompat.setStateDescription(this, stateText())
        }

    /** Hears a hue set by the user. */
    var onHue: ((Float) -> Unit)? = null

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density
    private val area = RectF()
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val onSurface = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurface)
    private val focusColor = MaterialColors.getColor(this, androidx.appcompat.R.attr.colorPrimary)

    init {
        isFocusable = true
        isClickable = true
        contentDescription = context.getString(R.string.color_picker_hue)
        ViewCompat.setAccessibilityDelegate(this, object : AccessibilityDelegateCompat() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = "android.widget.SeekBar"
                info.stateDescription = stateText()
                info.rangeInfo = RangeInfoCompat.obtain(RangeInfoCompat.RANGE_TYPE_FLOAT, 0f, 360f, hue)
                if (isEnabled) {
                    info.addAction(AccessibilityActionCompat.ACTION_SCROLL_FORWARD)
                    info.addAction(AccessibilityActionCompat.ACTION_SCROLL_BACKWARD)
                }
            }

            override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean = when (action) {
                AccessibilityNodeInfoCompat.ACTION_SCROLL_FORWARD -> isEnabled && step(STEP)
                AccessibilityNodeInfoCompat.ACTION_SCROLL_BACKWARD -> isEnabled && step(-STEP)
                else -> super.performAccessibilityAction(host, action, args)
            }
        })
    }

    /** "blue, 264°": the hue's name at its most vivid, and its angle. */
    fun stateText(): String {
        val vivid = vivid(hue)
        return context.getString(R.string.color_picker_hue_state, ColorNames.name(context, vivid), hue.roundToInt())
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(resolveSize(dp(DEFAULT_WIDTH_DP).roundToInt(), widthMeasureSpec), resolveSize(dp(HEIGHT_DP).roundToInt(), heightMeasureSpec))
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        val inset = dp(RING_DP * 2)
        area.set(paddingLeft + inset, paddingTop + dp(BAND_INSET_DP), w - paddingRight - inset, h - paddingBottom - dp(BAND_INSET_DP))
    }

    /** Hue at view x [x]. */
    fun hueAt(x: Float): Float = ((x - area.left) / area.width()).coerceIn(0f, 1f) * 360f

    /** View x of [h]. */
    fun xOf(h: Float): Float = area.left + h / 360f * area.width()

    override fun onDraw(canvas: Canvas) {
        canvas.drawBitmap(STRIP, null, area, bitmapPaint)
        val x = xOf(hue)
        val half = dp(THUMB_DP / 2)
        ring.strokeWidth = dp(RING_DP)
        ring.color = if (isFocused) focusColor else onSurface
        canvas.drawRoundRect(x - half, area.top - dp(RING_DP), x + half, area.bottom + dp(RING_DP), half, half, ring)
    }

    private val touch = SidewaysTouch(this, ::slide)

    @SuppressLint("ClickableViewAccessibility") // slide clicks.
    override fun onTouchEvent(event: MotionEvent): Boolean = isEnabled && touch.onTouchEvent(event)

    private fun slide(event: MotionEvent) {
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> set(hueAt(event.x))
            MotionEvent.ACTION_UP -> {
                set(hueAt(event.x))
                performClick()
            }
        }
    }

    override fun performClick(): Boolean = super.performClick()

    private fun set(h: Float): Boolean {
        val wrapped = h.coerceIn(0f, MAX_HUE)
        if (wrapped == hue) return false
        hue = wrapped
        onHue?.invoke(hue)
        return true
    }

    /** Steps the hue by [by] degrees, stopping at the ends; true when it moved. */
    fun step(by: Float): Boolean = set((hue + by).coerceIn(0f, MAX_HUE))

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (isEnabled) {
            val moved = when (keyCode) {
                KeyEvent.KEYCODE_DPAD_RIGHT -> step(STEP)
                KeyEvent.KEYCODE_DPAD_LEFT -> step(-STEP)
                else -> false
            }
            if (moved) return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        invalidate()
    }

    companion object {
        /** Degrees per key press or accessibility step. */
        const val STEP = 5f

        /** The last hue the strip reaches (360° is 0° again). */
        const val MAX_HUE = 359.9f

        private const val DEFAULT_WIDTH_DP = 280f

        /** The touch target's height. */
        private const val HEIGHT_DP = 48f
        private const val BAND_INSET_DP = 12f
        private const val THUMB_DP = 10f
        private const val RING_DP = 2.5f

        /** [hue] at its most vivid. */
        fun vivid(hue: Float): Int {
            val l = PickerColors.cuspLightness(hue)
            return PickerColors.fromOklch(l, PickerColors.maxChroma(l, hue), hue)
        }

        /** Degrees each of [STRIP]'s pixels stands for; drawn smoothly between them. */
        private const val STRIP_STEP = 4

        /** Every hue at its most vivid. Made in the first draw, so with few pixels. */
        private val STRIP: Bitmap by lazy {
            val px = IntArray(360 / STRIP_STEP) { vivid((it + 0.5f) * STRIP_STEP) }
            Bitmap.createBitmap(px, px.size, 1, Bitmap.Config.ARGB_8888)
        }
    }
}
