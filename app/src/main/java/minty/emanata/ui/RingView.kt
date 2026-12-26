package minty.emanata.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityEvent
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat
import androidx.customview.widget.ExploreByTouchHelper
import minty.emanata.R
import kotlin.math.asin
import kotlin.math.roundToInt

/**
 * The view ring's sections, drawn around this square view's center ([shape]) in [colors]:
 * each an annular sector with its option's icon, the [lit] one in the primary color and a
 * little longer. Every section's path, lit and not, is made once; lighting one only picks others.
 * Fingers and keys go to the [Listener]; TalkBack finds each section as a button.
 */
@SuppressLint("ViewConstructor") // Made in code only.
internal class RingView(context: Context, private val shape: RingShape, private val colors: RingColors, private val listener: Listener) : View(context) {

    interface Listener {
        /** A finger's [action] at [dx], [dy] from the center; false for one put down off the ring. */
        fun onFinger(action: Int, dx: Float, dy: Float): Boolean

        /** Key focus moved to section [i]; -1 for none. */
        fun onFocus(i: Int)

        /** The confirm key goes [down] or up on the focused section. */
        fun onConfirm(down: Boolean)

        /** Key focus moves on past the ring's end. */
        fun onLeave()

        /** An accessibility service taps section [i]. */
        fun onTapped(i: Int)

        /** An accessibility service holds section [i]. */
        fun onHeld(i: Int)
    }

    /** A dp at the ring's usual size, larger with the ring. */
    private val dp = resources.displayMetrics.density * shape.scale

    /** Half this view's side: the ring's outer edge, lit, and its shadow. */
    private val half = shape.outer + shape.grow + SHADOW_DP * dp

    /** This view's width and height. */
    val side: Int = (2 * half).roundToInt()

    private var items: List<ViewRingOverlay.Item> = emptyList()

    /** Each section's path, and the one it has while lit. */
    private val paths = Array(shape.count) { trace(it, lit = false) }
    private val litPaths = Array(shape.count) { trace(it, lit = true) }

    /** Every section in one, for the shadow: with none lit, then with each. */
    private val wholes = Array(shape.count + 1) { at -> Path().apply { for (i in paths.indices) addPath(pathOf(i, at - 1)) } }

    /** Each section's colors while neither lit nor gray, and as it is now. */
    private val plain = Array(shape.count) { colors.section(part(it)) }
    private val shades = Array(shape.count) { colors.gray }
    private val icons = arrayOfNulls<Drawable>(shape.count)

    /** The lit section, or -1. */
    var lit = -1
        private set

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL_AND_STROKE
        strokeJoin = Paint.Join.ROUND
    }
    private val access = Access()

    /** The id of the finger followed: the first put down, till it lifts. */
    private var finger = MotionEvent.INVALID_POINTER_ID

    init {
        isFocusable = true
        isFocusableInTouchMode = false
        defaultFocusHighlightEnabled = false
        ViewCompat.setAccessibilityDelegate(this, access)
    }

    /** Shows [items], one per section. */
    fun bind(items: List<ViewRingOverlay.Item>) {
        val old = this.items
        this.items = items
        for ((i, item) in items.withIndex()) {
            if (old.getOrNull(i)?.icon != item.icon) {
                val (x, y) = shape.center(i)
                val r = ICON_DP * dp / 2
                icons[i] = AppCompatResources.getDrawable(context, item.icon)!!.mutate().apply {
                    setBounds((x - r).roundToInt(), (y - r).roundToInt(), (x + r).roundToInt(), (y + r).roundToInt())
                }
            }
            shade(i)
            if (old.getOrNull(i)?.spoken != item.spoken) access.invalidateVirtualView(i, AccessibilityEvent.CONTENT_CHANGE_TYPE_CONTENT_DESCRIPTION)
        }
        invalidate()
    }

    /** Lights section [i] alone; none for -1. */
    fun light(i: Int) {
        if (i == lit) return
        val was = lit
        lit = i
        if (was >= 0) shade(was)
        if (i >= 0) shade(i)
        invalidate()
    }

    /** Tells accessibility services that section [i] was tapped. */
    fun clicked(i: Int) {
        access.sendEventForVirtualView(i, AccessibilityEvent.TYPE_VIEW_CLICKED)
    }

    /** How far along the ring section [i] is, 0 the first and 1 the last. */
    fun part(i: Int): Float = if (shape.count < 2) 0f else i / (shape.count - 1f)

    private fun shade(i: Int) {
        shades[i] = if (items.getOrNull(i)?.enabled == false) colors.gray else if (i == lit) colors.lit else plain[i]
        icons[i]?.setTint(shades[i].on)
    }

    /** Section [i]'s path while [lit] is lit. */
    private fun pathOf(i: Int, lit: Int) = if (i == lit) litPaths[i] else paths[i]

    /**
     * Section [i]'s outline, [lit] or not, inset by half the gap and the corners' radius: a round-joined
     * stroke in its own color fills it out again, corners rounded.
     */
    private fun trace(i: Int, lit: Boolean): Path {
        val corner = CORNER_DP * dp
        val inset = GAP_DP * dp / 2 + corner
        val inner = shape.inner + corner
        val outer = shape.outer - corner + if (lit) shape.grow else 0f
        val from = shape.angle(i) - shape.span / 2
        val to = shape.angle(i) + shape.span / 2
        val atInner = asin((inset / inner).toDouble())
        val atOuter = asin((inset / outer).toDouble())
        return Path().apply {
            arc(outer, from + atOuter, to - atOuter)
            arc(inner, to - atInner, from + atInner)
            close()
        }
    }

    /** Adds the arc of [radius] around the center between two of the shape's angles. */
    private fun Path.arc(radius: Float, from: Double, to: Double) {
        // The canvas counts clockwise from the right.
        val start = if (shape.left) 180 + Math.toDegrees(from) else -Math.toDegrees(from)
        val sweep = Math.toDegrees(to - from) * if (shape.left) 1 else -1
        arcTo(-radius, -radius, radius, radius, start.toFloat(), sweep.toFloat(), false)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) = setMeasuredDimension(side, side)

    override fun onDraw(canvas: Canvas) {
        canvas.save()
        canvas.translate(half, half)
        val corners = 2 * CORNER_DP * dp
        canvas.translate(0f, SHADOW_DROP_DP * dp)
        paint.color = ColorUtils.setAlphaComponent(colors.shadow, SHADOW_ALPHA)
        for (k in 1..SHADOW_LAYERS) {
            paint.strokeWidth = corners + 2 * k * SHADOW_STEP_DP * dp
            canvas.drawPath(wholes[lit + 1], paint)
        }
        canvas.translate(0f, -SHADOW_DROP_DP * dp)
        paint.strokeWidth = corners
        for (i in paths.indices) {
            paint.color = shades[i].fill
            canvas.drawPath(pathOf(i, lit), paint)
            icons[i]?.draw(canvas)
        }
        canvas.restore()
    }

    // ------------------------------------------------------------------ fingers and keys

    /** Reports the first finger alone; the others do nothing, also once it has lifted. */
    @SuppressLint("ClickableViewAccessibility") // Each section is a button of its own to services ([Access]).
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return false
        if (event.actionMasked == MotionEvent.ACTION_DOWN) finger = event.getPointerId(0)
        val at = event.findPointerIndex(finger)
        if (at < 0) return true
        val action = when (event.actionMasked) {
            MotionEvent.ACTION_POINTER_DOWN -> return true
            MotionEvent.ACTION_POINTER_UP -> if (event.actionIndex == at) MotionEvent.ACTION_UP else return true
            else -> event.actionMasked
        }
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) finger = MotionEvent.INVALID_POINTER_ID
        return listener.onFinger(action, event.getX(at) - half, event.getY(at) - half)
    }

    /** Gives key focus to the first section, or the last, that is not at its end. */
    fun focus(last: Boolean = false) {
        val i = items.indices.filter { items[it].enabled }.let { if (last) it.lastOrNull() else it.firstOrNull() } ?: return
        if (isFocused || requestFocus()) access.requestKeyboardFocusForVirtualView(i)
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        if (gainFocus) focus() else access.onFocusChanged(false, direction, previouslyFocusedRect)
    }

    /** Moves key focus [by] one section along the ring, past those at their end; false at the ring's end. */
    private fun moveFocus(by: Int): Boolean {
        var i = access.keyboardFocusedVirtualViewId
        if (i !in items.indices) return false
        do i += by while (i in items.indices && !items[i].enabled)
        return i in items.indices && access.requestKeyboardFocusForVirtualView(i)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val inward = if (shape.left) KeyEvent.KEYCODE_DPAD_LEFT else KeyEvent.KEYCODE_DPAD_RIGHT
        when (keyCode) {
            KeyEvent.KEYCODE_TAB -> if (!moveFocus(if (event.isShiftPressed) -1 else 1)) listener.onLeave()
            KeyEvent.KEYCODE_DPAD_DOWN -> if (!moveFocus(1)) listener.onLeave()
            KeyEvent.KEYCODE_DPAD_UP -> moveFocus(-1)
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> moveFocus(if (keyCode == inward) 1 else -1)
            else -> {
                if (!confirms(keyCode)) return super.onKeyDown(keyCode, event)
                if (event.repeatCount == 0) listener.onConfirm(down = true)
            }
        }
        return true
    }

    private fun confirms(keyCode: Int) = when (keyCode) {
        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_SPACE -> true
        else -> false
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (!confirms(keyCode)) return super.onKeyUp(keyCode, event)
        listener.onConfirm(down = false)
        return true
    }

    // ------------------------------------------------------------------ accessibility services

    override fun dispatchHoverEvent(event: MotionEvent): Boolean = access.dispatchHoverEvent(event) || super.dispatchHoverEvent(event)

    /** Each section as a button that says its option's value and what a tap makes it. */
    private inner class Access : ExploreByTouchHelper(this@RingView) {
        override fun getVirtualViewAt(x: Float, y: Float): Int = shape.at(x - half, y - half).takeIf { it in items.indices } ?: INVALID_ID

        override fun getVisibleVirtualViews(virtualViewIds: MutableList<Int>) {
            virtualViewIds += items.indices
        }

        override fun onPopulateNodeForVirtualView(virtualViewId: Int, node: AccessibilityNodeInfoCompat) {
            val item = items.getOrNull(virtualViewId)
            node.className = "android.widget.Button"
            node.contentDescription = item?.let { describe(it) }.orEmpty()
            shape.box(virtualViewId.coerceIn(0, shape.count - 1)).let { b ->
                @Suppress("DEPRECATION") // The helper makes the bounds on screen from these.
                node.setBoundsInParent(Rect((b.left + half).toInt(), (b.top + half).toInt(), (b.right + half).toInt(), (b.bottom + half).toInt()))
            }
            node.isEnabled = item?.enabled == true
            if (item?.enabled != true) return
            node.isFocusable = true
            node.isClickable = true
            node.addAction(AccessibilityActionCompat.ACTION_CLICK)
            if (item.longLabel != null) {
                node.isLongClickable = true
                node.addAction(AccessibilityActionCompat(AccessibilityNodeInfoCompat.ACTION_LONG_CLICK, item.longLabel))
            }
        }

        override fun onPerformActionForVirtualView(virtualViewId: Int, action: Int, arguments: Bundle?): Boolean {
            val item = items.getOrNull(virtualViewId)?.takeIf { it.enabled && this@RingView.isEnabled } ?: return false
            when {
                action == AccessibilityNodeInfoCompat.ACTION_CLICK -> listener.onTapped(virtualViewId)
                action == AccessibilityNodeInfoCompat.ACTION_LONG_CLICK && item.longLabel != null -> listener.onHeld(virtualViewId)
                else -> return false
            }
            return true
        }

        override fun onVirtualViewKeyboardFocusChanged(virtualViewId: Int, hasFocus: Boolean) = listener.onFocus(if (hasFocus) virtualViewId else -1)
    }

    /** What a service says for [item]: "Smaller: 3 columns, tap for 4 columns", or "Smaller: 6 columns" at its end. */
    private fun describe(item: ViewRingOverlay.Item): String {
        val (current, next) = item.spoken
        return if (next == null) context.getString(R.string.view_ring_item, item.name, current)
        else context.getString(R.string.view_ring_item_next, item.name, current, next)
    }

    private companion object {
        const val ICON_DP = 28f

        /** The gap between two sections, and the corners' radius. */
        const val GAP_DP = 3f
        const val CORNER_DP = 5f

        /** The shadow: layers of the scrim's color, each reaching a step farther, a little below the ring; and the room for it. */
        const val SHADOW_LAYERS = 3
        const val SHADOW_STEP_DP = 1f
        const val SHADOW_DROP_DP = 1.5f
        const val SHADOW_ALPHA = 28
        const val SHADOW_DP = SHADOW_LAYERS * SHADOW_STEP_DP + SHADOW_DROP_DP
    }
}
