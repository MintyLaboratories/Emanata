package minty.emanata.ui.colorpicker

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Bundle
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat
import com.google.android.material.color.MaterialColors
import minty.emanata.R
import minty.emanata.util.Locales
import kotlin.math.roundToInt

/**
 * The fine pane's square: OKLCh lightness (top 1, bottom 0) by chroma (left 0, right
 * [MAX_CHROMA]) for one [hue]. Colors sRGB cannot show are hatched; a touch there clamps to
 * the most chroma that lightness holds, with a haptic tick as clamping starts. Left and
 * right keys step chroma; up and down move the focus on, or step lightness while
 * [adjusting], which Enter or the D-pad center turns on and off. Accessibility services get
 * the four steps as actions.
 */
class ToneSquareView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    /** OKLCh hue shown, in degrees; the point is clamped into its gamut, and goes back to the chroma set where a later hue holds it. */
    var hue: Float = 0f
        set(v) {
            val h = if (v >= 0f && v < 360f) v else ((v % 360f) + 360f) % 360f
            if (field == h) return
            field = h
            plane = null
            chroma = wanted.coerceAtMost(PickerColors.maxChroma(lightness, h))
            invalidate()
        }

    /** OKLab lightness of the point, 0..1. */
    var lightness: Float = 0.5f
        private set

    /** OKLCh chroma of the point, within the gamut at [lightness] and [hue]. */
    var chroma: Float = 0f
        private set

    /** The chroma set on the square or by [show], which [hue]'s gamut may cut. */
    private var wanted = 0f

    /** True while the up and down keys step lightness instead of moving the focus on. */
    var adjusting = false
        private set(value) {
            if (field == value) return
            field = value
            invalidate()
            sendStateChanged()
        }

    /** The point's color. */
    val color: Int get() = PickerColors.fromOklch(lightness, chroma, hue)

    /** Hears the point moved by the user, with the new color. */
    var onMoved: ((Int) -> Unit)? = null

    /** How often a drag started clamping into the gamut (each gave a haptic tick). */
    var clampTicks = 0
        private set

    private var clamping = false
    private var plane: Bitmap? = null
    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    private val hatch = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = MaterialColors.getColor(this@ToneSquareView, com.google.android.material.R.attr.colorOutline)
        strokeWidth = dp(1f)
    }
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val onSurface = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurface)
    private val surface = MaterialColors.getColor(this, com.google.android.material.R.attr.colorSurface)
    private val focusColor = MaterialColors.getColor(this, androidx.appcompat.R.attr.colorPrimary)
    private val area = RectF()

    init {
        isFocusable = true
        isClickable = true
        contentDescription = context.getString(R.string.color_picker_tone)
        ViewCompat.setAccessibilityDelegate(this, object : androidx.core.view.AccessibilityDelegateCompat() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.stateDescription = stateText()
                for ((id, label) in ACTIONS) info.addAction(AccessibilityActionCompat(id, context.getString(label)))
            }

            override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean {
                val i = ACTIONS.indexOfFirst { it.first == action }
                if (i < 0) return super.performAccessibilityAction(host, action, args)
                return step(STEPS[i].first, STEPS[i].second)
            }
        })
    }

    /** Puts the point on [c] without calling [onMoved]; a gray keeps the hue. */
    fun show(c: Int) {
        val lch = PickerColors.toOklch(c)
        if (lch[1] >= HUE_KEPT_BELOW) hue = lch[2]
        lightness = lch[0].coerceIn(0f, 1f)
        wanted = lch[1]
        chroma = wanted.coerceAtMost(PickerColors.maxChroma(lightness, hue))
        invalidate()
        sendStateChanged()
    }

    /** "Lightness 52%, chroma 0.12", and what the up and down keys do while [adjusting]. */
    fun stateText(): String {
        val state = context.getString(R.string.color_picker_tone_state, (lightness * 100).roundToInt(), Locales.decimal(resources, chroma.toDouble(), 2, fixed = true))
        return if (adjusting) context.getString(R.string.color_picker_tone_adjusting, state) else state
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = resolveSize(dp(DEFAULT_DP).roundToInt(), widthMeasureSpec)
        val h = resolveSize((w * HEIGHT_SHARE).roundToInt(), heightMeasureSpec)
        setMeasuredDimension(w, h)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        val inset = dp(THUMB_DP / 2 + 2f)
        area.set(paddingLeft + inset, paddingTop + inset, w - paddingRight - inset, h - paddingBottom - inset)
    }

    /** The point ([lightness], [chroma]) for view point ([x], [y]), chroma not yet clamped. */
    fun valuesAt(x: Float, y: Float): Pair<Float, Float> {
        val l = 1f - ((y - area.top) / area.height()).coerceIn(0f, 1f)
        val c = ((x - area.left) / area.width()).coerceIn(0f, 1f) * MAX_CHROMA
        return l to c
    }

    /** View x of chroma [c] and y of lightness [l]. */
    fun pointOf(l: Float, c: Float): Pair<Float, Float> = area.left + c / MAX_CHROMA * area.width() to area.top + (1f - l) * area.height()

    override fun onDraw(canvas: Canvas) {
        // Hatching first: the plane's out-of-gamut pixels are transparent over it.
        canvas.save()
        canvas.clipRect(area)
        val step = dp(HATCH_DP)
        var d = -area.height()
        while (d < area.width()) {
            canvas.drawLine(area.left + d, area.bottom, area.left + d + area.height(), area.top, hatch)
            d += step
        }
        canvas.restore()
        val bmp = plane ?: render().also { plane = it }
        canvas.drawBitmap(bmp, null, area, bitmapPaint)

        val (x, y) = pointOf(lightness, chroma)
        val shown = color
        ring.strokeWidth = dp(RING_DP)
        ring.color = if (PickerColors.contrast(shown, onSurface) >= PickerColors.contrast(shown, surface)) onSurface else surface
        canvas.drawCircle(x, y, dp(THUMB_DP / 2), ring)
        if (isFocused) {
            ring.color = focusColor
            canvas.drawCircle(x, y, dp(THUMB_DP / 2 + RING_DP), ring)
            if (adjusting) canvas.drawCircle(x, y, dp(THUMB_DP / 2 + RING_DP * 3), ring)
        }
    }

    /** The plane for [hue] at a fixed small size; the canvas scales it. */
    private fun render(): Bitmap {
        val px = IntArray(PLANE * PLANE)
        for (row in 0 until PLANE) {
            val l = 1f - row / (PLANE - 1f)
            val max = PickerColors.maxChroma(l, hue)
            for (col in 0 until PLANE) {
                val c = col / (PLANE - 1f) * MAX_CHROMA
                px[row * PLANE + col] = if (c <= max) PickerColors.fromOklch(l, c, hue) else 0
            }
        }
        return Bitmap.createBitmap(px, PLANE, PLANE, Bitmap.Config.ARGB_8888)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                clamping = false
                moveTo(event.x, event.y)
            }
            MotionEvent.ACTION_MOVE -> moveTo(event.x, event.y)
            MotionEvent.ACTION_UP -> {
                moveTo(event.x, event.y)
                performClick()
            }
        }
        return true
    }

    override fun performClick(): Boolean = super.performClick()

    private fun moveTo(x: Float, y: Float) {
        val (l, c) = valuesAt(x, y)
        val max = PickerColors.maxChroma(l, hue)
        val clamped = c > max
        if (clamped && !clamping) {
            clampTicks++
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
        clamping = clamped
        set(l, minOf(c, max))
    }

    private fun set(l: Float, c: Float): Boolean {
        wanted = c
        if (l == lightness && c == chroma) return false
        lightness = l
        chroma = c
        invalidate()
        sendStateChanged()
        onMoved?.invoke(color)
        return true
    }

    private fun sendStateChanged() {
        if (isAttachedToWindow) ViewCompat.setStateDescription(this, stateText())
    }

    /** Moves the point by [dl] lightness and [dc] chroma, chroma clamped into the gamut; true when it moved. */
    fun step(dl: Float, dc: Float): Boolean {
        val l = (lightness + dl).coerceIn(0f, 1f)
        val c = (chroma + dc).coerceIn(0f, MAX_CHROMA).coerceAtMost(PickerColors.maxChroma(l, hue))
        return set(l, c)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (isEnabled) {
            val moved = when (keyCode) {
                KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_DPAD_CENTER -> {
                    if (event.repeatCount == 0) adjusting = !adjusting
                    true
                }
                KeyEvent.KEYCODE_DPAD_UP -> adjusting && step(KEY_STEP, 0f)
                KeyEvent.KEYCODE_DPAD_DOWN -> adjusting && step(-KEY_STEP, 0f)
                KeyEvent.KEYCODE_DPAD_RIGHT -> step(0f, KEY_STEP)
                KeyEvent.KEYCODE_DPAD_LEFT -> step(0f, -KEY_STEP)
                else -> null
            }
            // A key that steps nothing, as at an edge, moves the focus on.
            if (moved == true) return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        adjusting = false
        invalidate()
    }

    companion object {
        /** Right edge of the square: a little past sRGB's most chroma (about 0.32). */
        const val MAX_CHROMA = 0.33f

        /** Below this chroma a color's hue is noise: the square keeps its own. */
        const val HUE_KEPT_BELOW = 0.02f

        /** One key press or accessibility step. */
        const val KEY_STEP = 0.01f

        private const val PLANE = 96
        private const val DEFAULT_DP = 280f
        private const val HEIGHT_SHARE = 0.75f
        private const val HATCH_DP = 6f
        private const val THUMB_DP = 20f
        private const val RING_DP = 2.5f

        private val ACTIONS = listOf(
            R.id.color_picker_lighter to R.string.color_picker_lighter,
            R.id.color_picker_darker to R.string.color_picker_darker,
            R.id.color_picker_more_vivid to R.string.color_picker_more_vivid,
            R.id.color_picker_less_vivid to R.string.color_picker_less_vivid
        )
        private val STEPS = listOf(KEY_STEP to 0f, -KEY_STEP to 0f, 0f to KEY_STEP, 0f to -KEY_STEP)
    }
}
