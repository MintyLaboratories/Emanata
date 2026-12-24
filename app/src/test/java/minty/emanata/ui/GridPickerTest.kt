package minty.emanata.ui

import android.app.Activity
import android.app.Application
import android.graphics.Rect
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.LinearLayout
import androidx.appcompat.view.ContextThemeWrapper
import androidx.test.core.app.ApplicationProvider
import minty.emanata.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GridPickerTest {

    private val context = ContextThemeWrapper(ApplicationProvider.getApplicationContext<Application>(), R.style.Theme_Emanata)
    private val picker = GridPicker(context)
    private var picked: Pair<Int, Int>? = null

    /** The grid's side and the picker's full height, the label below the grid. */
    private var grid = 0
    private var height = 0
    private val width = 1000

    /** Left edge of the centered grid. */
    private val left get() = (width - grid) / 2f

    @Before
    fun setUp() {
        picker.measure(
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        grid = picker.measuredWidth
        height = picker.measuredHeight
        picker.layout(0, 0, width, height)
        picker.onPick = { c, r -> picked = c to r }
    }

    private fun touch(action: Int, x: Float, y: Float): Boolean {
        val now = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(now, now, action, x, y, 0)
        return picker.onTouchEvent(event).also { event.recycle() }
    }

    private fun tap(x: Float, y: Float) {
        if (touch(MotionEvent.ACTION_DOWN, x, y)) touch(MotionEvent.ACTION_UP, x, y)
    }

    @Test
    fun tappingACellPicksIt() {
        // The middle of seven cells is the fourth: 3 x 3.
        tap(left + grid / 2f, grid / 2f)
        assertEquals(3 to 3, picked)
        tap(left + grid - 1f, grid - 1f)
        assertEquals(6 to 6, picked)
    }

    @Test
    fun tapsOnTheLabelOrBesideTheGridPickNothing() {
        tap(left + grid / 2f, grid + (height - grid) / 2f)
        tap(5f, grid / 2f)
        tap(width - 5f, grid / 2f)
        assertNull(picked)
        assertEquals(0, picker.columns)
        assertEquals(0, picker.rows)
    }

    @Test
    fun releasingOutsideTheGridCancels() {
        touch(MotionEvent.ACTION_DOWN, left + grid / 2f, grid / 2f)
        touch(MotionEvent.ACTION_MOVE, left + grid / 2f, grid + 10f)
        touch(MotionEvent.ACTION_UP, left + grid / 2f, grid + 10f)
        assertNull(picked)
    }

    /** The cell of [columns] x [rows], 0 for Auto, as an accessibility service sees it. */
    private fun cell(columns: Int, rows: Int) = rows * GridPick.SIDE + columns

    @Test
    fun aScreenReaderFindsEachCellAsAButtonThatPicksIt() {
        picker.select(4, 0)
        val provider = picker.accessibilityNodeProvider!!
        val chosen = provider.createAccessibilityNodeInfo(cell(4, 0))!!
        assertEquals("4 × Auto", chosen.contentDescription)
        assertTrue(chosen.isSelected)
        val other = provider.createAccessibilityNodeInfo(cell(3, 2))!!
        assertEquals("3 × 2", other.contentDescription)
        assertFalse(other.isSelected)
        assertTrue(other.isClickable)

        assertTrue(provider.performAction(cell(3, 2), AccessibilityNodeInfo.ACTION_CLICK, null))
        assertEquals(3 to 2, picked)
        assertTrue(provider.createAccessibilityNodeInfo(cell(3, 2))!!.isSelected)
        assertEquals("3 × 2", picker.contentDescription)
        // The grid as a whole takes no click: it would pick nothing.
        assertFalse(provider.createAccessibilityNodeInfo(View.NO_ID)!!.isClickable)
    }

    @Test
    fun keysMoveFromTheChoiceAndEnterPicks() {
        val next = Button(context)
        Robolectric.buildActivity(Activity::class.java).setup().get().setContentView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(picker)
            addView(next)
        })
        shadowOf(Looper.getMainLooper()).idle()
        picker.select(2, 2)
        assertTrue(picker.requestFocus())
        fun press(key: Int) = listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP).map { picker.dispatchKeyEvent(KeyEvent(it, key)) }.first()
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        press(KeyEvent.KEYCODE_DPAD_UP)
        assertNull(picked)
        press(KeyEvent.KEYCODE_ENTER)
        assertEquals(3 to 1, picked)
        // Tab goes on past the grid.
        assertFalse(press(KeyEvent.KEYCODE_TAB))
    }

    /** Lays the picker out in a dialog leaving it at most [w] x [h] dp and taps the middle of each cell from corner to corner. */
    private fun diagonalIn(w: Int, h: Int): List<Pair<Int, Int>?> {
        val density = context.resources.displayMetrics.density
        fun atMost(dp: Int) = View.MeasureSpec.makeMeasureSpec((dp * density).toInt(), View.MeasureSpec.AT_MOST)
        picker.measure(atMost(w), atMost(h))
        picker.layout(0, 0, picker.measuredWidth, picker.measuredHeight)
        val side = minOf(picker.measuredWidth.toFloat(), picker.measuredHeight - 40 * density)
        val start = (picker.measuredWidth - side) / 2
        return (0 until GridPick.SIDE).map { i ->
            picked = null
            val at = (i + 0.5f) * side / GridPick.SIDE
            tap(start + at, at)
            picked
        }
    }

    @Test
    fun everyCellFitsAPhonesDialogEitherWayUp() {
        val all = (0 until GridPick.SIDE).map { it to it }
        assertEquals(all, diagonalIn(280, 600))
        assertEquals(all, diagonalIn(600, 240))
        assertEquals(all, diagonalIn(600, 600))
    }

    /** A tab's view settings in a phone's low window: the table is taller than what shows of them. */
    @Test
    fun whatScrollsAroundItFollowsTheKeys() {
        val density = context.resources.displayMetrics.density
        val root = LayoutInflater.from(context).inflate(R.layout.dialog_tab_view, null)
        Robolectric.buildActivity(Activity::class.java).setup().get().setContentView(root, ViewGroup.LayoutParams((500 * density).toInt(), (220 * density).toInt()))
        shadowOf(Looper.getMainLooper()).idle()
        val inside = root.findViewById<GridPicker>(R.id.grid_size)
        inside.onPick = { c, r -> picked = c to r }
        assertTrue(inside.height > root.height)
        assertTrue(inside.requestFocus())
        fun press(key: Int) = listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP).forEach { inside.dispatchKeyEvent(KeyEvent(it, key)) }
        fun assertInSight(row: Int) {
            @Suppress("DEPRECATION")
            val bounds = Rect().also(inside.accessibilityNodeProvider!!.createAccessibilityNodeInfo(cell(0, row))!!::getBoundsInParent)
            val shown = Rect().also { inside.getLocalVisibleRect(it) }
            assertTrue("row $row at $bounds in $shown", shown.contains(bounds))
        }
        assertInSight(0)
        for (row in 1..6) {
            press(KeyEvent.KEYCODE_DPAD_DOWN)
            assertInSight(row)
        }
        press(KeyEvent.KEYCODE_ENTER)
        assertEquals(0 to 6, picked)
        for (row in 5 downTo 0) {
            press(KeyEvent.KEYCODE_DPAD_UP)
            assertInSight(row)
        }
    }
}
