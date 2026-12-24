package minty.emanata.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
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
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat
import androidx.customview.widget.ExploreByTouchHelper
import com.google.android.material.color.MaterialColors
import minty.emanata.R
import minty.emanata.theme.UiFont
import minty.emanata.data.TabView

/** Grid picker geometry and wording, free of Android types. */
object GridPick {
    /** Cells per side: Auto, then 1..[TabView.MAX_CELLS]. */
    const val SIDE = TabView.MAX_CELLS + 1

    /**
     * The cell index (0 = Auto) under [pos] along an axis of [SIDE] cells [cell] long
     * with [gap] between, a gap counting with the cell before it; -1 outside the grid.
     */
    fun cellAt(pos: Float, cell: Float, gap: Float): Int =
        if (pos < 0f || pos >= SIDE * cell + (SIDE - 1) * gap) -1
        else (pos / (cell + gap)).toInt().coerceAtMost(SIDE - 1)

    /** "4 × 3", "Auto × 3": columns first, [auto] for 0. */
    fun label(columns: Int, rows: Int, auto: String): String {
        fun part(n: Int) = if (n <= 0) auto else n.toString()
        return "${part(columns)} × ${part(rows)}"
    }
}

/**
 * A 7 x 7 table picker for grid columns x rows: the first column and row stand for
 * Auto, the rest for 1..6. The cells from the top-left to the chosen one are
 * highlighted, with the choice written below. The cells shrink where they would not
 * all fit, as on a phone. Tap a cell, or drag and release;
 * [onPick] gets the columns and rows on release. Touches starting outside the grid
 * are ignored; releasing outside it picks nothing. Each cell is a button for
 * accessibility services and the keyboard: arrows move among cells, Enter picks.
 */
class GridPicker @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var onPick: ((columns: Int, rows: Int) -> Unit)? = null

    var columns = 0
        private set
    var rows = 0
        private set

    /** The cell under the finger while dragging, or with key focus; -1 for none. */
    private var hoverColumn = -1
    private var hoverRow = -1

    private val density = resources.displayMetrics.density
    /** A cell's side: [CELL_DP], or less where the grid would not fit. */
    private var cell = CELL_DP * density
    private val gap = GAP_DP * density
    private val labelHeight = LABEL_DP * density
    private val corner = 4 * density
    private val autoText = context.getString(R.string.grid_size_auto)
    private val autoMark = context.getString(R.string.grid_size_auto_mark)

    private val primary = MaterialColors.getColor(this, androidx.appcompat.R.attr.colorPrimary)
    private val outline = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOutline)
    private val onSurface = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurface)
    private val onSurfaceVariant = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant)

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = density
    }
    private val markPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = 10 * resources.displayMetrics.scaledDensity
        typeface = UiFont.typeface(context)
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = 16 * resources.displayMetrics.scaledDensity
        typeface = UiFont.typeface(context)
        color = onSurface
    }
    private val rect = RectF()
    private val access = Access()

    init {
        isFocusable = true
        isClickable = true
        ViewCompat.setAccessibilityDelegate(this, access)
        updateDescription()
    }

    /** Shows [columns] x [rows] as the current choice. */
    fun select(columns: Int, rows: Int) {
        this.columns = columns.coerceIn(0, GridPick.SIDE - 1)
        this.rows = rows.coerceIn(0, GridPick.SIDE - 1)
        updateDescription()
        invalidate()
    }

    private fun updateDescription() {
        contentDescription = GridPick.label(columns, rows, autoText)
        access.invalidateRoot()
    }

    private val gridSize get() = GridPick.SIDE * cell + (GridPick.SIDE - 1) * gap

    /** The largest side a cell may have with [beside] pixels taken from what [spec] gives; no limit where it gives none. */
    private fun cellRoom(spec: Int, beside: Float): Float =
        if (MeasureSpec.getMode(spec) == MeasureSpec.UNSPECIFIED) Float.MAX_VALUE
        else ((MeasureSpec.getSize(spec) - beside - (GridPick.SIDE - 1) * gap) / GridPick.SIDE).coerceAtLeast(0f)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        cell = minOf(
            CELL_DP * density,
            cellRoom(widthMeasureSpec, (paddingLeft + paddingRight).toFloat()),
            cellRoom(heightMeasureSpec, paddingTop + paddingBottom + labelHeight)
        )
        val w = (gridSize + paddingLeft + paddingRight).toInt()
        val h = (gridSize + labelHeight + paddingTop + paddingBottom).toInt()
        setMeasuredDimension(resolveSize(w, widthMeasureSpec), resolveSize(h, heightMeasureSpec))
    }

    /** Left edge of the grid: centered in the width. */
    private val left get() = paddingLeft + (width - paddingLeft - paddingRight - gridSize) / 2f

    override fun onDraw(canvas: Canvas) {
        val shownColumns = if (hoverColumn >= 0) hoverColumn else columns
        val shownRows = if (hoverRow >= 0) hoverRow else rows
        val x0 = left
        val y0 = paddingTop.toFloat()
        val markY = (markPaint.descent() + markPaint.ascent()) / 2
        for (r in 0 until GridPick.SIDE) for (c in 0 until GridPick.SIDE) {
            val x = x0 + c * (cell + gap)
            val y = y0 + r * (cell + gap)
            rect.set(x, y, x + cell, y + cell)
            val on = c <= shownColumns && r <= shownRows
            fill.color = if (on) ColorUtils.setAlphaComponent(primary, 0x55) else 0
            if (on) canvas.drawRoundRect(rect, corner, corner, fill)
            stroke.color = if (on) primary else outline
            canvas.drawRoundRect(rect, corner, corner, stroke)
            // The first column and row stand for Auto.
            if (c == 0 || r == 0) {
                markPaint.color = if (on) primary else onSurfaceVariant
                canvas.drawText(autoMark, rect.centerX(), rect.centerY() - markY, markPaint)
            }
        }
        val label = GridPick.label(shownColumns, shownRows, autoText)
        val labelY = y0 + gridSize + labelHeight / 2 - (labelPaint.descent() + labelPaint.ascent()) / 2
        canvas.drawText(label, width / 2f, labelY, labelPaint)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val c = GridPick.cellAt(event.x - left, cell, gap)
        val r = GridPick.cellAt(event.y - paddingTop, cell, gap)
        val inside = c >= 0 && r >= 0
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!inside) return false
                parent?.requestDisallowInterceptTouchEvent(true)
                hover(c, r)
            }
            MotionEvent.ACTION_MOVE -> if (inside) hover(c, r) else hover(-1, -1)
            MotionEvent.ACTION_UP -> {
                hover(-1, -1)
                if (inside) {
                    performClick()
                    pick(c, r)
                }
            }
            MotionEvent.ACTION_CANCEL -> hover(-1, -1)
        }
        return true
    }

    /** Makes cell [c], [r] the choice and tells [onPick]. */
    private fun pick(c: Int, r: Int) {
        select(c, r)
        onPick?.invoke(columns, rows)
    }

    /** Highlights up to cell [c], [r] while dragging or moving by keys; -1 shows the current choice. */
    private fun hover(c: Int, r: Int) {
        if (c == hoverColumn && r == hoverRow) return
        hoverColumn = c
        hoverRow = r
        invalidate()
    }

    override fun performClick(): Boolean = super.performClick()

    override fun dispatchHoverEvent(event: MotionEvent): Boolean = access.dispatchHoverEvent(event) || super.dispatchHoverEvent(event)

    /** Tab leaves the grid rather than stepping through every cell. */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean =
        (event.keyCode != KeyEvent.KEYCODE_TAB && access.dispatchKeyEvent(event)) || super.dispatchKeyEvent(event)

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        access.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        // Keys start from the choice.
        if (gainFocus) access.requestKeyboardFocusForVirtualView(rows * GridPick.SIDE + columns)
    }

    /** Each cell as a button named as the choice it makes, numbered row by row. */
    private inner class Access : ExploreByTouchHelper(this@GridPicker) {
        private val bounds = Rect()

        override fun getVirtualViewAt(x: Float, y: Float): Int {
            val c = GridPick.cellAt(x - left, cell, gap)
            val r = GridPick.cellAt(y - paddingTop, cell, gap)
            return if (c < 0 || r < 0) INVALID_ID else r * GridPick.SIDE + c
        }

        override fun getVisibleVirtualViews(virtualViewIds: MutableList<Int>) {
            for (id in 0 until GridPick.SIDE * GridPick.SIDE) virtualViewIds.add(id)
        }

        override fun onPopulateNodeForHost(node: AccessibilityNodeInfoCompat) {
            // Only its cells take a click.
            node.isClickable = false
            node.removeAction(AccessibilityActionCompat.ACTION_CLICK)
        }

        @Suppress("DEPRECATION") // The helper wants the bounds in its view.
        override fun onPopulateNodeForVirtualView(virtualViewId: Int, node: AccessibilityNodeInfoCompat) {
            val c = virtualViewId % GridPick.SIDE
            val r = virtualViewId / GridPick.SIDE
            node.className = "android.widget.Button"
            node.contentDescription = GridPick.label(c, r, autoText)
            node.isSelected = c == columns && r == rows
            node.isClickable = true
            node.isFocusable = true
            node.addAction(AccessibilityActionCompat.ACTION_CLICK)
            place(c, r)
            node.setBoundsInParent(bounds)
        }

        /** Sets [bounds] to cell [c], [r]. */
        private fun place(c: Int, r: Int) {
            val x = left + c * (cell + gap)
            val y = paddingTop + r * (cell + gap)
            bounds.set(x.toInt(), y.toInt(), (x + cell).toInt(), (y + cell).toInt())
        }

        override fun onPerformActionForVirtualView(virtualViewId: Int, action: Int, arguments: Bundle?): Boolean {
            if (action != AccessibilityNodeInfoCompat.ACTION_CLICK) return false
            pick(virtualViewId % GridPick.SIDE, virtualViewId / GridPick.SIDE)
            return true
        }

        override fun onVirtualViewKeyboardFocusChanged(virtualViewId: Int, hasFocus: Boolean) {
            if (!hasFocus) return hover(-1, -1)
            val c = virtualViewId % GridPick.SIDE
            val r = virtualViewId / GridPick.SIDE
            hover(c, r)
            // What scrolls around the grid follows.
            place(c, r)
            requestRectangleOnScreen(bounds, true)
        }
    }

    private companion object {
        const val CELL_DP = 48f
        const val GAP_DP = 4f
        const val LABEL_DP = 40f
    }
}
