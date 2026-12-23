package minty.emanata.ui.colorpicker

import android.app.Activity
import android.app.Application
import android.graphics.Rect
import android.os.Looper
import android.os.Parcelable
import android.os.SystemClock
import android.util.SparseArray
import android.view.ContextThemeWrapper
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import minty.emanata.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** The hexagon swatch view: size, taps, the picked mark, keys, accessibility and saved state. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class HexSwatchViewTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val context = ContextThemeWrapper(app, R.style.Theme_Emanata)
    private val density get() = app.resources.displayMetrics.density
    private lateinit var view: HexSwatchView
    private val picks = mutableListOf<Int>()

    @Before
    fun setUp() {
        view = HexSwatchView(context).apply { id = View.generateViewId() }
        view.onPicked = { picks += it }
        lay(View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
    }

    private fun lay(widthSpec: Int) {
        view.measure(widthSpec, View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        view.layout(0, 0, view.measuredWidth, view.measuredHeight)
    }

    private fun tap(x: Float, y: Float) {
        val now = SystemClock.uptimeMillis()
        view.dispatchTouchEvent(MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0))
        view.dispatchTouchEvent(MotionEvent.obtain(now, now + 50, MotionEvent.ACTION_UP, x, y, 0))
    }

    private fun index(kind: HexLayout.Kind, n: Int = 0) = view.layout.cells.withIndex().filter { it.value.kind == kind }[n].index

    private val centerIndex get() = view.layout.cells.indexOfFirst { it.x == 0f && it.y == 0f }

    @Test
    fun tilesArePitchedAtLeast48dpAndScaleUpToFillAnExactWidth() {
        val minScale = 48f * density / sqrt(3f)
        assertEquals(minScale, view.scale, 1e-3f)
        assertTrue(view.measuredWidth >= (view.layout.width * minScale).roundToInt())
        // A neighbor's center is one pitch away: at least a 48 dp target.
        val (x0, _) = view.centerOf(centerIndex)
        val right = view.layout.cells.indexOfFirst { kotlin.math.abs(it.x - sqrt(3f)) < 1e-3f && it.y == 0f }
        assertTrue(view.centerOf(right).first - x0 >= 48f * density - 0.01f)

        lay(View.MeasureSpec.makeMeasureSpec(10_000, View.MeasureSpec.EXACTLY))
        assertEquals(64f * density / sqrt(3f), view.scale, 1e-3f)
        assertEquals(10_000, view.measuredWidth)
        // Centered in the width.
        assertEquals(5_000f, view.centerOf(centerIndex).first, 1f)

        // Too narrow: never squeezed below 48 dp; the parent scrolls.
        lay(View.MeasureSpec.makeMeasureSpec(100, View.MeasureSpec.EXACTLY))
        assertEquals(minScale, view.scale, 1e-3f)
        assertTrue(view.measuredWidth > 100)
    }

    @Test
    fun aTapPicksTheSwatchAndMarksIt() {
        val i = index(HexLayout.Kind.SWATCH, 40)
        val (x, y) = view.centerOf(i)
        tap(x, y)
        assertEquals(listOf(view.layout.cells[i].color), picks)
        assertEquals(view.layout.cells[i].color, view.color)
        assertEquals(i, view.selectedIndex)

        val gray = index(HexLayout.Kind.GRAY, 7)
        tap(view.centerOf(gray).first, view.centerOf(gray).second)
        assertEquals(gray, view.selectedIndex)
    }

    @Test
    fun ofTwoSwatchesOfOneColorTheOneTappedIsMarked() {
        val white = index(HexLayout.Kind.GRAY, 0)
        assertEquals(view.layout.cells[centerIndex].color, view.layout.cells[white].color)
        for (i in listOf(white, centerIndex, white)) {
            tap(view.centerOf(i).first, view.centerOf(i).second)
            assertEquals(i, view.selectedIndex)
            assertTrue(view.accessibilityNodeProvider!!.createAccessibilityNodeInfo(i)!!.isSelected)
        }
        val state = SparseArray<Parcelable>()
        view.saveHierarchyState(state)
        val again = HexSwatchView(context).apply { id = view.id }
        again.restoreHierarchyState(state)
        assertEquals(white, again.selectedIndex)
        // Set by other means, a color marks the first swatch of it.
        view.color = PickerColors.pack(1, 2, 3)
        view.color = PickerColors.pack(255, 255, 255)
        assertEquals(centerIndex, view.selectedIndex)
    }

    @Test
    fun aTapInTheGapPicksTheNearerSwatchAndOutsidePicksNothing() {
        val (x, y) = view.centerOf(centerIndex)
        // Just left of the shared edge with the right neighbor, in the drawn gap.
        val edge = view.scale * sqrt(3f) / 2f
        tap(x + edge - 1f, y)
        assertEquals(centerIndex, view.selectedIndex)
        tap(x + edge + 1f, y)
        assertNotEquals(centerIndex, view.selectedIndex)
        assertEquals(2, picks.size)

        // The current color's hexagon and the empty corner pick nothing.
        val current = view.layout.currentIndex
        tap(view.centerOf(current).first, view.centerOf(current).second)
        tap(2f, 2f)
        assertEquals(2, picks.size)
    }

    @Test
    fun settingTheColorMarksItsSwatchOrNoneWithoutCallingBack() {
        val c = view.layout.cells[index(HexLayout.Kind.SWATCH, 10)].color
        view.color = c
        assertEquals(index(HexLayout.Kind.SWATCH, 10), view.selectedIndex)
        view.color = PickerColors.pack(1, 2, 3)
        assertEquals(-1, view.selectedIndex)
        assertTrue(picks.isEmpty())
    }

    @Test
    fun eachSwatchIsANamedButtonAndThePickedOneIsSelected() {
        view.color = PickerColors.pack(255, 255, 255)
        val provider = view.accessibilityNodeProvider!!
        val node = provider.createAccessibilityNodeInfo(centerIndex)!!
        assertEquals("android.widget.Button", node.className)
        assertEquals("white, #FFFFFF", node.contentDescription)
        assertTrue(node.isSelected)
        assertEquals("Selected", node.stateDescription)
        assertTrue(node.isClickable)
        assertTrue(node.isFocusable)
        // A detached view sits at the screen's origin: screen bounds are the view's.
        val bounds = Rect().also { node.getBoundsInScreen(it) }
        assertEquals(view.boundsOf(centerIndex), bounds)
        assertTrue("width $bounds", bounds.width() >= (48 * density).toInt())
        assertTrue(bounds.height() >= (48 * density).toInt())

        val gray = index(HexLayout.Kind.GRAY, 14)
        val black = provider.createAccessibilityNodeInfo(gray)!!
        assertEquals("black, #000000", black.contentDescription)
        assertFalse(black.isSelected)
        assertTrue(provider.performAction(gray, AccessibilityNodeInfo.ACTION_CLICK, null))
        assertEquals(PickerColors.pack(0, 0, 0), picks.single())
        assertTrue(provider.createAccessibilityNodeInfo(gray)!!.isSelected)

        // The current color's hexagon is not offered as a button.
        val ids = (0 until view.layout.cells.size).filter { view.layout.cells[it].pickable }
        assertEquals(142, ids.size)
        assertFalse(provider.performAction(view.layout.currentIndex, AccessibilityNodeInfo.ACTION_CLICK, null))
    }

    @Test
    fun keysMoveFromThePickedSwatchAndEnterPicks() {
        view.color = PickerColors.pack(255, 255, 255)
        // Key focus needs a window.
        Robolectric.buildActivity(Activity::class.java).setup().get().setContentView(FrameLayout(context).apply { addView(view) })
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(view.requestFocus())
        view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT))
        view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_RIGHT))
        view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
        view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
        val right = view.layout.cells.indexOfFirst { kotlin.math.abs(it.x - sqrt(3f)) < 1e-3f && it.y == 0f }
        assertEquals(listOf(view.layout.cells[right].color), picks)

        view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN))
        view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER))
        val picked = view.layout.cells.indexOfFirst { it.color == picks.last() && it.pickable }
        assertTrue("moved down", view.layout.cells[picked].y > 0f)
    }

    @Test
    fun thePickedColorSurvivesSavedState() {
        val c = view.layout.cells[index(HexLayout.Kind.SWATCH, 77)].color
        view.color = c
        val state = SparseArray<Parcelable>()
        view.saveHierarchyState(state)
        val again = HexSwatchView(context).apply { id = view.id }
        again.restoreHierarchyState(state)
        assertEquals(c, again.color)
        assertEquals(index(HexLayout.Kind.SWATCH, 77), again.selectedIndex)
    }

    @Test
    fun swatchesCloseToTheBackgroundGetAnOutlineInLightDarkAndPureBlack() {
        val white = PickerColors.pack(255, 255, 255)
        val black = PickerColors.pack(0, 0, 0)
        assertTrue(view.outlined(white))
        assertFalse(view.outlined(black))

        RuntimeEnvironment.setQualifiers("+night")
        val dark = HexSwatchView(ContextThemeWrapper(app, R.style.Theme_Emanata))
        assertFalse(dark.outlined(white))
        val pure = HexSwatchView(ContextThemeWrapper(app, R.style.Theme_Emanata).apply { theme.applyStyle(R.style.ThemeOverlay_Emanata_PureBlack, true) })
        assertTrue(pure.outlined(black))
        assertFalse(pure.outlined(white))
    }

    @Test
    fun aDisabledViewPicksNothing() {
        view.isEnabled = false
        val (x, y) = view.centerOf(centerIndex)
        tap(x, y)
        assertFalse(view.accessibilityNodeProvider!!.performAction(centerIndex, AccessibilityNodeInfo.ACTION_CLICK, null))
        assertTrue(picks.isEmpty())
    }
}
