package minty.emanata.ui.colorpicker

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.os.Parcel
import android.os.Parcelable
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityEvent
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.customview.widget.ExploreByTouchHelper
import com.google.android.material.color.MaterialColors
import minty.emanata.R
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Hexagon swatches ([HexLayout]); one tap picks a swatch's color. The picked swatch is
 * ringed (not only colored); a [HexLayout.Kind.CURRENT] hexagon shows [color] whether or
 * not a swatch holds it. Tiles keep a pitch of at least [minPitchDp] (48 dp, the touch
 * target size): a parent narrower than that scrolls it; an exact width up to [maxPitchDp]
 * per tile scales it up, centered. Each swatch is a virtual view for accessibility services
 * and the keyboard: arrows move among swatches, Enter or the D-pad center picks.
 */
class HexSwatchView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    /** The hexagons shown; a new layout keeps [color]. */
    var layout: HexLayout = HexLayout.COARSE
        set(v) {
            field = v
            pickedIndex = -1
            requestLayout()
            invalidate()
            access.invalidateRoot()
        }

    /** The picked color; the swatch holding it, if any, is marked. Setting it does not call [onPicked]. */
    var color: Int = PickerColors.pack(255, 255, 255)
        set(v) {
            val c = PickerColors.opaque(v)
            if (field == c) return
            field = c
            pickedIndex = -1
            invalidate()
            access.invalidateRoot()
        }

    /** Hears a color picked by touch, key or accessibility action. */
    var onPicked: ((Int) -> Unit)? = null

    /** The color behind the view: swatches close to it get an outline so they stay visible (black on pure black). */
    var backdrop: Int = MaterialColors.getColor(this, com.google.android.material.R.attr.colorSurfaceContainerHigh)
        set(v) {
            field = v
            invalidate()
        }

    var minPitchDp = MIN_PITCH_DP
    var maxPitchDp = MAX_PITCH_DP

    /** The cell [pick] took [color] from; -1 for a color set otherwise. */
    private var pickedIndex = -1

    /** Index of the cell marked as picked: the one picked, else the first that holds [color]; -1 when none does. */
    val selectedIndex: Int get() = if (pickedIndex >= 0) pickedIndex else layout.indexOf(color)

    private val access = Access()
    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    /** Pixels per tile circumradius, from the last measure. */
    var scale = 0f
        private set
    private var originX = 0f
    private var originY = 0f

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val path = Path()

    private val outline = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOutline)
    private val onSurface = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurface)
    private val surface = MaterialColors.getColor(this, com.google.android.material.R.attr.colorSurface)
    private val focusColor = MaterialColors.getColor(this, androidx.appcompat.R.attr.colorPrimary)

    /** Room around the layout for the focus ring. */
    private val margin = dp(FOCUS_DP + 1f)

    init {
        isFocusable = true
        isClickable = true
        ViewCompat.setAccessibilityDelegate(this, access)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val padX = paddingLeft + paddingRight + 2 * margin
        val padY = paddingTop + paddingBottom + 2 * margin
        val min = dp(minPitchDp) / HexLayout.PITCH
        val max = dp(maxPitchDp) / HexLayout.PITCH
        scale = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.EXACTLY) {
            ((MeasureSpec.getSize(widthMeasureSpec) - padX) / layout.width).coerceIn(min, maxOf(min, max))
        } else {
            min
        }
        val w = (layout.width * scale + padX).roundToInt()
        val h = (layout.height * scale + padY).roundToInt()
        // Never narrower than the layout at its smallest pitch: a narrow parent scrolls or clips, it does not squeeze.
        val exact = MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.EXACTLY
        setMeasuredDimension(if (exact) maxOf(w, MeasureSpec.getSize(widthMeasureSpec)) else w, h)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        val inner = width - paddingLeft - paddingRight
        originX = paddingLeft + (inner - layout.width * scale) / 2f - layout.left * scale
        originY = paddingTop + margin - layout.top * scale
    }

    /** Index of the pickable cell under view point ([x], [y]), or -1. */
    fun cellAt(x: Float, y: Float): Int = if (scale <= 0f) -1 else layout.hit((x - originX) / scale, (y - originY) / scale)

    /** Center of cell [i] in view pixels. */
    fun centerOf(i: Int): Pair<Float, Float> = layout.cells[i].let { originX + it.x * scale to originY + it.y * scale }

    /** Cell [i]'s tile bounds in view pixels. */
    fun boundsOf(i: Int, out: Rect = Rect()): Rect {
        val c = layout.cells[i]
        val (x, y) = centerOf(i)
        val hw = HexLayout.HALF_WIDTH * c.size * scale
        val hh = c.size * scale
        out.set((x - hw).toInt(), (y - hh).toInt(), (x + hw).roundToInt(), (y + hh).roundToInt())
        return out
    }

    override fun onDraw(canvas: Canvas) {
        val gap = dp(GAP_DP)
        val selected = selectedIndex
        for ((i, c) in layout.cells.withIndex()) {
            val (x, y) = centerOf(i)
            val shown = if (c.kind == HexLayout.Kind.CURRENT) color else c.color
            hexagon(x, y, c.size * scale - gap)
            fill.color = shown
            canvas.drawPath(path, fill)
            if (outlined(shown)) {
                stroke.color = outline
                stroke.strokeWidth = dp(1f)
                canvas.drawPath(path, stroke)
            }
            if (i == selected) {
                // A ring inside the swatch in whichever of two theme colors stands out on it.
                stroke.color = if (PickerColors.contrast(shown, onSurface) >= PickerColors.contrast(shown, surface)) onSurface else surface
                stroke.strokeWidth = dp(RING_DP)
                hexagon(x, y, (c.size * scale - gap) * RING_AT)
                canvas.drawPath(path, stroke)
            }
        }
        val focused = access.keyboardFocusedVirtualViewId
        if (hasFocus() && focused in layout.cells.indices) {
            val (x, y) = centerOf(focused)
            stroke.color = focusColor
            stroke.strokeWidth = dp(FOCUS_DP)
            hexagon(x, y, layout.cells[focused].size * scale + dp(FOCUS_DP) / 2f)
            canvas.drawPath(path, stroke)
        }
    }

    /** True when a swatch of [shown] gets an outline: too close to [backdrop] to stand out by itself. */
    fun outlined(shown: Int): Boolean = PickerColors.contrast(shown, backdrop) < OUTLINE_BELOW

    /** Sets [path] to a pointy-top hexagon around ([cx], [cy]) of circumradius [r]. */
    private fun hexagon(cx: Float, cy: Float, r: Float) {
        path.rewind()
        for (k in 0 until 6) {
            val a = Math.toRadians(-90.0 + 60.0 * k)
            val px = cx + r * cos(a).toFloat()
            val py = cy + r * sin(a).toFloat()
            if (k == 0) path.moveTo(px, py) else path.lineTo(px, py)
        }
        path.close()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return false
        if (event.actionMasked == MotionEvent.ACTION_UP) {
            val hit = cellAt(event.x, event.y)
            if (hit >= 0) {
                pick(hit)
                performClick()
            }
        }
        return true
    }

    override fun performClick(): Boolean = super.performClick()

    /** Makes cell [i]'s color the picked one and tells [onPicked]. */
    fun pick(i: Int) {
        val c = layout.cells.getOrNull(i)?.takeIf { it.pickable } ?: return
        val before = selectedIndex
        color = c.color
        // Two swatches may be of one color, as the honeycomb's white and the grays'.
        pickedIndex = i
        invalidate()
        if (before >= 0) access.invalidateVirtualView(before)
        access.invalidateVirtualView(i)
        access.sendEventForVirtualView(i, AccessibilityEvent.TYPE_VIEW_CLICKED)
        onPicked?.invoke(c.color)
    }

    override fun dispatchHoverEvent(event: MotionEvent): Boolean = access.dispatchHoverEvent(event) || super.dispatchHoverEvent(event)

    override fun dispatchKeyEvent(event: KeyEvent): Boolean = access.dispatchKeyEvent(event) || super.dispatchKeyEvent(event)

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        access.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        // Keys start from the picked swatch.
        val selected = selectedIndex
        if (gainFocus && selected >= 0) access.requestKeyboardFocusForVirtualView(selected)
        invalidate()
    }

    override fun onSaveInstanceState(): Parcelable = SavedState(super.onSaveInstanceState()).also {
        it.color = color
        it.picked = pickedIndex
    }

    override fun onRestoreInstanceState(state: Parcelable?) {
        if (state !is SavedState) return super.onRestoreInstanceState(state)
        super.onRestoreInstanceState(state.superState)
        color = state.color
        if (layout.cells.getOrNull(state.picked)?.color == color) pickedIndex = state.picked
    }

    internal class SavedState : BaseSavedState {
        var color = 0
        var picked = -1

        constructor(superState: Parcelable?) : super(superState)
        private constructor(source: Parcel) : super(source) {
            color = source.readInt()
            picked = source.readInt()
        }

        override fun writeToParcel(out: Parcel, flags: Int) {
            super.writeToParcel(out, flags)
            out.writeInt(color)
            out.writeInt(picked)
        }

        companion object {
            @JvmField
            val CREATOR = object : Parcelable.Creator<SavedState> {
                override fun createFromParcel(source: Parcel) = SavedState(source)
                override fun newArray(size: Int) = arrayOfNulls<SavedState>(size)
            }
        }
    }

    /** Each pickable swatch as a button for accessibility services and the keyboard. */
    private inner class Access : ExploreByTouchHelper(this@HexSwatchView) {
        private val bounds = Rect()

        override fun getVirtualViewAt(x: Float, y: Float): Int = cellAt(x, y).takeIf { it >= 0 } ?: INVALID_ID

        override fun getVisibleVirtualViews(virtualViewIds: MutableList<Int>) {
            for ((i, c) in layout.cells.withIndex()) if (c.pickable) virtualViewIds.add(i)
        }

        override fun onPopulateNodeForVirtualView(virtualViewId: Int, node: AccessibilityNodeInfoCompat) {
            val c = layout.cells.getOrNull(virtualViewId)
            if (c == null || !c.pickable) {
                // A stale id after a layout change: required bounds, nothing else.
                node.contentDescription = ""
                node.setBoundsInParent(Rect(0, 0, 1, 1))
                return
            }
            node.className = "android.widget.Button"
            node.contentDescription = ColorNames.describe(context, c.color)
            val picked = virtualViewId == selectedIndex
            node.isSelected = picked
            node.stateDescription = if (picked) context.getString(R.string.color_picker_selected) else null
            node.isClickable = true
            node.isFocusable = true
            node.isEnabled = isEnabled
            node.addAction(AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_CLICK)
            node.setBoundsInParent(boundsOf(virtualViewId, bounds))
        }

        override fun onPerformActionForVirtualView(virtualViewId: Int, action: Int, arguments: Bundle?): Boolean {
            if (action != AccessibilityNodeInfoCompat.ACTION_CLICK || !isEnabled) return false
            if (layout.cells.getOrNull(virtualViewId)?.pickable != true) return false
            pick(virtualViewId)
            return true
        }

        override fun onVirtualViewKeyboardFocusChanged(virtualViewId: Int, hasFocus: Boolean) {
            if (hasFocus && virtualViewId in layout.cells.indices) requestRectangleOnScreen(boundsOf(virtualViewId))
            invalidate()
        }
    }

    companion object {
        /** The touch target size: tiles are never pitched closer. */
        const val MIN_PITCH_DP = 48f
        const val MAX_PITCH_DP = 64f

        /** Space between neighboring swatches. */
        private const val GAP_DP = 1.5f

        private const val RING_DP = 3f

        /** The picked ring's circumradius, as a share of its swatch's. */
        private const val RING_AT = 0.62f
        private const val FOCUS_DP = 3f

        /** Swatches contrasting less than this with [backdrop] get an outline. */
        private const val OUTLINE_BELOW = 1.4
    }
}
