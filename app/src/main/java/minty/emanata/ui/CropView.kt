package minty.emanata.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Bundle
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityEventCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.RangeInfoCompat
import androidx.customview.widget.ExploreByTouchHelper
import com.google.android.material.color.MaterialColors
import minty.emanata.R
import minty.emanata.reader.BitmapUtils
import minty.emanata.reader.Plan
import kotlin.math.roundToInt

/**
 * Displays a bitmap fitted to the view and lets the user drag a crop rectangle
 * over it. Corners resize; the inside of the rectangle moves it. Without touch, each edge
 * is a slider ([Edge]) for accessibility services and the keyboard: the arrows along its way
 * move it, with Shift further, the others and Tab go to another. The bitmap is shown
 * through a resampled copy at its on-screen size, drawn 1:1.
 */
class CropView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyle: Int = 0
) : View(context, attrs, defStyle) {

    private var bitmap: Bitmap? = null
    private var preview: Bitmap? = null
    private val imageMatrix = Matrix()
    private val displayRect = RectF()
    private val cropRect = RectF()

    /** An edge of the crop, by its place in the list a virtual view for accessibility services; [across] moves left and right. */
    internal enum class Edge(val label: Int, val across: Boolean) {
        LEFT(R.string.crop_edge_left, true),
        TOP(R.string.crop_edge_top, false),
        RIGHT(R.string.crop_edge_right, true),
        BOTTOM(R.string.crop_edge_bottom, false)
    }

    private val access = Access()

    /** Where a finger takes hold of each corner, kept from the system's back gesture at the screen's edges. */
    private val corners = List(4) { Rect() }

    private var activeHandle = HANDLE_NONE
    private var lastX = 0f
    private var lastY = 0f

    private val dimPaint = Paint().apply { color = ColorUtils.setAlphaComponent(MaterialColors.getColor(this@CropView, R.attr.colorScrim), DIM_ALPHA) }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = MaterialColors.getColor(this@CropView, R.attr.colorOnReader)
        style = Paint.Style.STROKE
        strokeWidth = 4f
    }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = MaterialColors.getColor(this@CropView, R.attr.colorOnReader)
        style = Paint.Style.FILL
    }
    private val focusPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = MaterialColors.getColor(this@CropView, R.attr.colorReaderAccent)
        strokeWidth = 12f
        strokeCap = Paint.Cap.ROUND
    }

    init {
        isFocusable = true
        contentDescription = context.getString(R.string.crop_area)
        ViewCompat.setAccessibilityDelegate(this, access)
    }

    fun setBitmap(value: Bitmap) {
        bitmap = value
        preview = null
        requestLayout()
        post {
            computeMatrix()
            resetCrop()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val before = RectF(displayRect)
        computeMatrix()
        if (before.isEmpty) resetCrop() else carryCrop(before)
    }

    /** Keeps the crop on the same part of the image, shown at [before] until now. */
    private fun carryCrop(before: RectF) {
        activeHandle = HANDLE_NONE
        Matrix().apply { setRectToRect(before, displayRect, Matrix.ScaleToFit.FILL) }.mapRect(cropRect)
        invalidate()
        access.invalidateRoot()
    }

    private fun computeMatrix() {
        val b = bitmap ?: return
        val vw = width.toFloat()
        val vh = height.toFloat()
        if (vw <= 0f || vh <= 0f) return
        val bw = b.width.toFloat()
        val bh = b.height.toFloat()
        val scale = minOf(vw / bw, vh / bh)
        val dw = (bw * scale).roundToInt().coerceIn(1, width)
        val dh = (bh * scale).roundToInt().coerceIn(1, height)
        val dx = (width - dw) / 2
        val dy = (height - dh) / 2
        displayRect.set(dx.toFloat(), dy.toFloat(), (dx + dw).toFloat(), (dy + dh).toFloat())
        imageMatrix.reset()
        imageMatrix.postScale(dw / bw, dh / bh)
        imageMatrix.postTranslate(dx.toFloat(), dy.toFloat())
        val p = preview
        if (p == null || p.width != dw || p.height != dh) {
            preview = if (dw == b.width && dh == b.height) b
            else BitmapUtils.resample(b, Plan(dw, dh, 0.0, 0.0, bw.toDouble(), bh.toDouble()), linear = false)
        }
    }

    /** `[width, height]` of the bitmap as drawn, or null before layout; for tests. */
    internal val previewSize: IntArray? get() = preview?.let { intArrayOf(it.width, it.height) }

    private fun resetCrop() {
        if (displayRect.isEmpty) return
        val insetX = displayRect.width() * 0.1f
        val insetY = displayRect.height() * 0.1f
        cropRect.set(
            displayRect.left + insetX,
            displayRect.top + insetY,
            displayRect.right - insetX,
            displayRect.bottom - insetY
        )
        invalidate()
        access.invalidateRoot()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val p = preview ?: return
        keepCorners()
        canvas.drawBitmap(p, displayRect.left, displayRect.top, null)

        // Dim the area outside the crop rectangle.
        canvas.drawRect(0f, 0f, width.toFloat(), cropRect.top, dimPaint)
        canvas.drawRect(0f, cropRect.bottom, width.toFloat(), height.toFloat(), dimPaint)
        canvas.drawRect(0f, cropRect.top, cropRect.left, cropRect.bottom, dimPaint)
        canvas.drawRect(cropRect.right, cropRect.top, width.toFloat(), cropRect.bottom, dimPaint)

        canvas.drawRect(cropRect, borderPaint)

        val r = 14f
        canvas.drawCircle(cropRect.left, cropRect.top, r, handlePaint)
        canvas.drawCircle(cropRect.right, cropRect.top, r, handlePaint)
        canvas.drawCircle(cropRect.left, cropRect.bottom, r, handlePaint)
        canvas.drawCircle(cropRect.right, cropRect.bottom, r, handlePaint)

        if (hasFocus()) focusedEdge()?.let { edge ->
            val at = positionOf(edge)
            if (edge.across) canvas.drawLine(at, cropRect.top, at, cropRect.bottom, focusPaint)
            else canvas.drawLine(cropRect.left, at, cropRect.right, at, focusPaint)
        }
    }

    /** Tells the system where the corners now are ([corners]). */
    private fun keepCorners() {
        val r = HANDLE_REACH.toInt()
        corners.forEachIndexed { i, corner ->
            val x = (if (i % 2 == 0) cropRect.left else cropRect.right).toInt()
            val y = (if (i < 2) cropRect.top else cropRect.bottom).toInt()
            corner.set(x - r, y - r, x + r, y + r)
        }
        ViewCompat.setSystemGestureExclusionRects(this, corners)
    }

    private fun focusedEdge(): Edge? = Edge.entries.getOrNull(access.keyboardFocusedVirtualViewId)

    private fun positionOf(edge: Edge): Float = when (edge) {
        Edge.LEFT -> cropRect.left
        Edge.TOP -> cropRect.top
        Edge.RIGHT -> cropRect.right
        Edge.BOTTOM -> cropRect.bottom
    }

    /** How far [edge] is from the page's left or top, in percent of its width or height. */
    internal fun percentOf(edge: Edge): Float =
        if (edge.across) (positionOf(edge) - displayRect.left) / displayRect.width() * 100
        else (positionOf(edge) - displayRect.top) / displayRect.height() * 100

    /** Puts [edge] at [percent] ([percentOf]), within the page and [MIN_SIZE] from the edge across; false when it stays where it was. */
    internal fun moveTo(edge: Edge, percent: Float): Boolean {
        if (bitmap == null || displayRect.isEmpty) return false
        val before = positionOf(edge)
        val side = if (edge.across) displayRect.width() else displayRect.height()
        val at = (if (edge.across) displayRect.left else displayRect.top) + side * percent / 100
        when (edge) {
            Edge.LEFT -> cropRect.left = at.coerceAtMost(cropRect.right - MIN_SIZE).coerceAtLeast(displayRect.left)
            Edge.TOP -> cropRect.top = at.coerceAtMost(cropRect.bottom - MIN_SIZE).coerceAtLeast(displayRect.top)
            Edge.RIGHT -> cropRect.right = at.coerceAtLeast(cropRect.left + MIN_SIZE).coerceAtMost(displayRect.right)
            Edge.BOTTOM -> cropRect.bottom = at.coerceAtLeast(cropRect.top + MIN_SIZE).coerceAtMost(displayRect.bottom)
        }
        if (positionOf(edge) == before) return false
        invalidate()
        access.invalidateVirtualView(edge.ordinal, AccessibilityEventCompat.CONTENT_CHANGE_TYPE_STATE_DESCRIPTION)
        return true
    }

    override fun dispatchHoverEvent(event: MotionEvent): Boolean = access.dispatchHoverEvent(event) || super.dispatchHoverEvent(event)

    /** An arrow along the focused edge's way moves it. At its end the key goes on to move the focus, unless it is held down. */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val edge = focusedEdge().takeIf { hasFocus() && event.action == KeyEvent.ACTION_DOWN }
        val way = if (edge == null) 0 else when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> if (edge.across) -1 else 0
            KeyEvent.KEYCODE_DPAD_RIGHT -> if (edge.across) 1 else 0
            KeyEvent.KEYCODE_DPAD_UP -> if (edge.across) 0 else -1
            KeyEvent.KEYCODE_DPAD_DOWN -> if (edge.across) 0 else 1
            else -> 0
        }
        if (edge != null && way != 0) {
            if (moveTo(edge, percentOf(edge) + way * if (event.isShiftPressed) FAR_PERCENT else STEP_PERCENT) || event.repeatCount > 0) return true
        }
        return access.dispatchKeyEvent(event) || super.dispatchKeyEvent(event)
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        access.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        invalidate()
    }

    /** Each [Edge] as a slider. */
    private inner class Access : ExploreByTouchHelper(this@CropView) {
        private fun boundsOf(edge: Edge): Rect {
            val half = (TOUCH_DP / 2 * resources.displayMetrics.density).toInt()
            val r = Rect().also(cropRect::roundOut)
            val at = positionOf(edge).toInt()
            if (edge.across) r.set(at - half, r.top, at + half, r.bottom) else r.set(r.left, at - half, r.right, at + half)
            // Never empty, as a crop close to the view's border or not laid out yet would be.
            if (!r.intersect(0, 0, width, height)) r.set(0, 0, 1, 1)
            return r
        }

        override fun getVirtualViewAt(x: Float, y: Float): Int =
            Edge.entries.firstOrNull { boundsOf(it).contains(x.toInt(), y.toInt()) }?.ordinal ?: INVALID_ID

        override fun getVisibleVirtualViews(virtualViewIds: MutableList<Int>) {
            if (!displayRect.isEmpty) Edge.entries.forEach { virtualViewIds += it.ordinal }
        }

        override fun onPopulateNodeForVirtualView(virtualViewId: Int, node: AccessibilityNodeInfoCompat) {
            val edge = Edge.entries[virtualViewId]
            val percent = if (displayRect.isEmpty) 0f else percentOf(edge)
            node.className = "android.widget.SeekBar"
            node.contentDescription = context.getString(edge.label)
            node.stateDescription = context.getString(R.string.op_percent, percent.roundToInt())
            node.rangeInfo = RangeInfoCompat.obtain(RangeInfoCompat.RANGE_TYPE_PERCENT, 0f, 100f, percent)
            node.isFocusable = true
            node.addAction(AccessibilityActionCompat.ACTION_SCROLL_FORWARD)
            node.addAction(AccessibilityActionCompat.ACTION_SCROLL_BACKWARD)
            node.addAction(AccessibilityActionCompat.ACTION_SET_PROGRESS)
            node.setBoundsInParent(boundsOf(edge))
        }

        override fun onPerformActionForVirtualView(virtualViewId: Int, action: Int, arguments: Bundle?): Boolean {
            val edge = Edge.entries.getOrNull(virtualViewId) ?: return false
            return when (action) {
                AccessibilityNodeInfoCompat.ACTION_SCROLL_FORWARD -> moveTo(edge, percentOf(edge) + STEP_PERCENT)
                AccessibilityNodeInfoCompat.ACTION_SCROLL_BACKWARD -> moveTo(edge, percentOf(edge) - STEP_PERCENT)
                AccessibilityActionCompat.ACTION_SET_PROGRESS.id ->
                    arguments != null && moveTo(edge, arguments.getFloat(AccessibilityNodeInfoCompat.ACTION_ARGUMENT_PROGRESS_VALUE, percentOf(edge)))
                else -> false
            }
        }

        override fun onVirtualViewKeyboardFocusChanged(virtualViewId: Int, hasFocus: Boolean) = invalidate()
    }

    @SuppressLint("ClickableViewAccessibility") // Drags the crop and its corners; a tap does nothing.
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (bitmap == null || displayRect.isEmpty) return false
        val x = event.x
        val y = event.y
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                activeHandle = hitTest(x, y)
                lastX = x
                lastY = y
                return activeHandle != HANDLE_NONE
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = x - lastX
                val dy = y - lastY
                when (activeHandle) {
                    HANDLE_MOVE -> moveCrop(dx, dy)
                    HANDLE_TL -> {
                        cropRect.left += dx; cropRect.top += dy
                    }
                    HANDLE_TR -> {
                        cropRect.right += dx; cropRect.top += dy
                    }
                    HANDLE_BL -> {
                        cropRect.left += dx; cropRect.bottom += dy
                    }
                    HANDLE_BR -> {
                        cropRect.right += dx; cropRect.bottom += dy
                    }
                }
                normalize()
                lastX = x
                lastY = y
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                activeHandle = HANDLE_NONE
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun hitTest(x: Float, y: Float): Int {
        val r = HANDLE_REACH
        if (near(x, y, cropRect.left, cropRect.top, r)) return HANDLE_TL
        if (near(x, y, cropRect.right, cropRect.top, r)) return HANDLE_TR
        if (near(x, y, cropRect.left, cropRect.bottom, r)) return HANDLE_BL
        if (near(x, y, cropRect.right, cropRect.bottom, r)) return HANDLE_BR
        if (cropRect.contains(x, y)) return HANDLE_MOVE
        return HANDLE_NONE
    }

    private fun near(x: Float, y: Float, px: Float, py: Float, r: Float): Boolean {
        val dx = x - px
        val dy = y - py
        return dx * dx + dy * dy <= r * r
    }

    /** Moves the crop by [dx] and [dy], each as far as the page goes. */
    private fun moveCrop(dx: Float, dy: Float) {
        cropRect.offset(
            dx.coerceAtMost(displayRect.right - cropRect.right).coerceAtLeast(displayRect.left - cropRect.left),
            dy.coerceAtMost(displayRect.bottom - cropRect.bottom).coerceAtLeast(displayRect.top - cropRect.top)
        )
    }

    private fun normalize() {
        if (cropRect.left > cropRect.right - MIN_SIZE) cropRect.left = cropRect.right - MIN_SIZE
        if (cropRect.top > cropRect.bottom - MIN_SIZE) cropRect.top = cropRect.bottom - MIN_SIZE
        if (cropRect.left < displayRect.left) cropRect.left = displayRect.left
        if (cropRect.top < displayRect.top) cropRect.top = displayRect.top
        if (cropRect.right > displayRect.right) cropRect.right = displayRect.right
        if (cropRect.bottom > displayRect.bottom) cropRect.bottom = displayRect.bottom
    }

    /** The current crop rectangle expressed in source-bitmap pixel coordinates. */
    fun bitmapCropRect(): Rect {
        val b = bitmap ?: return Rect()
        val inverse = Matrix()
        imageMatrix.invert(inverse)
        val points = floatArrayOf(cropRect.left, cropRect.top, cropRect.right, cropRect.bottom)
        inverse.mapPoints(points)
        // Rounded: an edge at the page's own may come out a hair before it.
        val left = points[0].roundToInt().coerceIn(0, b.width - 1)
        val top = points[1].roundToInt().coerceIn(0, b.height - 1)
        var right = points[2].roundToInt().coerceIn(left + 1, b.width)
        var bottom = points[3].roundToInt().coerceIn(top + 1, b.height)
        if (right <= left) right = (left + 1).coerceAtMost(b.width)
        if (bottom <= top) bottom = (top + 1).coerceAtMost(b.height)
        return Rect(left, top, right, bottom)
    }

    companion object {
        /** The dim outside the crop: the scrim at 60%. */
        private const val DIM_ALPHA = 0x99

        /** The least width and height a crop has on screen, in pixels. */
        private const val MIN_SIZE = 48f

        /** How far from a corner a finger takes hold of it, in pixels. */
        private const val HANDLE_REACH = 44f

        /** What a key or an accessibility service's step moves an edge by, in percent of the page's side, and what it does with Shift. */
        private const val STEP_PERCENT = 1f
        private const val FAR_PERCENT = 10f

        /** The width of an edge's place for touch exploration. */
        private const val TOUCH_DP = 48f

        private const val HANDLE_NONE = 0
        private const val HANDLE_MOVE = 1
        private const val HANDLE_TL = 2
        private const val HANDLE_TR = 3
        private const val HANDLE_BL = 4
        private const val HANDLE_BR = 5
    }
}
