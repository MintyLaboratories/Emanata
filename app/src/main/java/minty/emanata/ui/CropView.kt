package minty.emanata.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import androidx.core.graphics.ColorUtils
import com.google.android.material.color.MaterialColors
import minty.emanata.R
import minty.emanata.reader.BitmapUtils
import minty.emanata.reader.Plan
import kotlin.math.roundToInt

/**
 * Displays a bitmap fitted to the view and lets the user drag a crop rectangle
 * over it. Corners resize; the inside of the rectangle moves it. The bitmap is shown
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
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val p = preview ?: return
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
        val r = 44f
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

    private fun moveCrop(dx: Float, dy: Float) {
        if (cropRect.left + dx < displayRect.left || cropRect.right + dx > displayRect.right) return
        if (cropRect.top + dy < displayRect.top || cropRect.bottom + dy > displayRect.bottom) return
        cropRect.offset(dx, dy)
    }

    private fun normalize() {
        val minSize = 48f
        if (cropRect.left > cropRect.right - minSize) cropRect.left = cropRect.right - minSize
        if (cropRect.top > cropRect.bottom - minSize) cropRect.top = cropRect.bottom - minSize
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
        val left = points[0].toInt().coerceIn(0, b.width - 1)
        val top = points[1].toInt().coerceIn(0, b.height - 1)
        var right = points[2].toInt().coerceIn(left + 1, b.width)
        var bottom = points[3].toInt().coerceIn(top + 1, b.height)
        if (right <= left) right = (left + 1).coerceAtMost(b.width)
        if (bottom <= top) bottom = (top + 1).coerceAtMost(b.height)
        return Rect(left, top, right, bottom)
    }

    companion object {
        /** The dim outside the crop: the scrim at 60%. */
        private const val DIM_ALPHA = 0x99
        private const val HANDLE_NONE = 0
        private const val HANDLE_MOVE = 1
        private const val HANDLE_TL = 2
        private const val HANDLE_TR = 3
        private const val HANDLE_BL = 4
        private const val HANDLE_BR = 5
    }
}
