package minty.emanata.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.os.Bundle
import android.os.Looper
import android.view.ContextThemeWrapper
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.test.core.app.ApplicationProvider
import minty.emanata.R
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CropViewTest {

    private fun view(w: Int, h: Int, bitmapW: Int, bitmapH: Int): CropView =
        CropView(ContextThemeWrapper(ApplicationProvider.getApplicationContext<Application>(), R.style.Theme_Emanata)).apply {
            setBitmap(Bitmap.createBitmap(bitmapW, bitmapH, Bitmap.Config.ARGB_8888))
            measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
            layout(0, 0, w, h)
        }

    @Test
    fun pageIsShownAtItsOnScreenSize() {
        assertArrayEquals(intArrayOf(1000, 1333), view(1000, 1600, 2400, 3200).previewSize)
        // A bitmap that already fits is shown as it is.
        assertArrayEquals(intArrayOf(800, 600), view(800, 1600, 800, 600).previewSize)
    }

    @Test
    fun cropMapsBackToSourcePixels() {
        // The initial crop is inset by a tenth of the shown page on every side.
        val crop = view(1000, 1600, 2400, 3200).bitmapCropRect()
        assertEquals(240f, crop.left.toFloat(), 2f)
        assertEquals(320f, crop.top.toFloat(), 2f)
        assertEquals(2160f, crop.right.toFloat(), 2f)
        assertEquals(2880f, crop.bottom.toFloat(), 2f)
    }

    /** The nodes of [view]'s edges as a screen reader gets them. */
    private fun edge(view: CropView, edge: CropView.Edge) = view.accessibilityNodeProvider.createAccessibilityNodeInfo(edge.ordinal)!!

    @Test
    fun aScreenReaderMovesEachEdge() {
        val view = view(1000, 1500, 1000, 1500)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("Left edge", "Top edge", "Right edge", "Bottom edge"), CropView.Edge.entries.map { edge(view, it).contentDescription.toString() })
        assertEquals(listOf(10f, 10f, 90f, 90f), CropView.Edge.entries.map { edge(view, it).rangeInfo.current })
        fun act(edge: CropView.Edge, action: Int, value: Float? = null) = view.accessibilityNodeProvider.performAction(
            edge.ordinal, action, value?.let { Bundle().apply { putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, it) } }
        )
        assertTrue(act(CropView.Edge.LEFT, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD))
        assertTrue(act(CropView.Edge.BOTTOM, AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD))
        val set = AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id
        assertTrue(act(CropView.Edge.TOP, set, 40f))
        assertEquals(Rect(110, 600, 900, 1335), view.bitmapCropRect())
        // No further than the page, nor past the edge across.
        assertTrue(act(CropView.Edge.RIGHT, set, 150f))
        assertFalse(act(CropView.Edge.RIGHT, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD))
        assertTrue(act(CropView.Edge.LEFT, set, 100f))
        assertEquals(Rect(952, 600, 1000, 1335), view.bitmapCropRect())
        assertEquals("95%", AccessibilityNodeInfoCompat.wrap(edge(view, CropView.Edge.LEFT)).stateDescription.toString())
    }

    @Test
    fun keysMoveTheFocusedEdgeAlongItsWayAndTabGoesToTheNext() {
        val view = view(1000, 1500, 1000, 1500)
        val activity = Robolectric.buildActivity(android.app.Activity::class.java).setup().get()
        activity.setContentView(view, ViewGroup.LayoutParams(1000, 1500))
        shadowOf(Looper.getMainLooper()).idle()
        view.layout(0, 0, 1000, 1500)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(view.requestFocus())
        fun press(code: Int, shift: Boolean = false) =
            view.dispatchKeyEvent(KeyEvent(0, 0, KeyEvent.ACTION_DOWN, code, 0, if (shift) KeyEvent.META_SHIFT_ON else 0))
        fun focused() = CropView.Edge.entries.single { edge(view, it).isFocused }
        val order = ArrayList<CropView.Edge>()
        repeat(4) {
            if (it > 0 || CropView.Edge.entries.none { e -> edge(view, e).isFocused }) press(KeyEvent.KEYCODE_TAB)
            order += focused()
        }
        assertEquals("each edge once", CropView.Edge.entries.toSet(), order.toSet())
        while (focused() != CropView.Edge.RIGHT) press(KeyEvent.KEYCODE_TAB, shift = true)
        val before = view.bitmapCropRect()
        assertTrue(press(KeyEvent.KEYCODE_DPAD_LEFT))
        assertTrue(press(KeyEvent.KEYCODE_DPAD_LEFT, shift = true))
        assertEquals(Rect(before.left, before.top, before.right - 110, before.bottom), view.bitmapCropRect())
        // Across its way the keys go to another edge.
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        assertEquals(CropView.Edge.BOTTOM, focused())
        assertTrue(press(KeyEvent.KEYCODE_DPAD_UP))
        assertEquals(before.bottom - 15, view.bitmapCropRect().bottom)
    }

    @Test
    fun theCropGoesAsFarAsThePageHoweverFastItIsDragged() {
        val view = view(1000, 1500, 1000, 1500)
        shadowOf(Looper.getMainLooper()).idle()
        fun touch(action: Int, x: Float, y: Float) = view.onTouchEvent(MotionEvent.obtain(0, 0, action, x, y, 0))
        assertEquals(Rect(100, 150, 900, 1350), view.bitmapCropRect())
        touch(MotionEvent.ACTION_DOWN, 500f, 700f)
        touch(MotionEvent.ACTION_MOVE, 200f, 700f)
        assertEquals(Rect(0, 150, 800, 1350), view.bitmapCropRect())
        // Along that edge it goes on up.
        touch(MotionEvent.ACTION_MOVE, 190f, 640f)
        assertEquals(Rect(0, 90, 800, 1290), view.bitmapCropRect())
    }

    @Test
    fun theBackGestureLeavesTheCornersAlone() {
        val view = view(1000, 1500, 1000, 1500)
        shadowOf(Looper.getMainLooper()).idle()
        fun draw() = view.draw(Canvas(Bitmap.createBitmap(1000, 1500, Bitmap.Config.ARGB_8888)))
        fun touch(action: Int, x: Float, y: Float) = view.onTouchEvent(MotionEvent.obtain(0, 0, action, x, y, 0))
        fun kept(x: Int, y: Int) = view.systemGestureExclusionRects.any { it.contains(x, y) }
        draw()
        // Dragged out to the screen's left edge, half way down.
        touch(MotionEvent.ACTION_DOWN, 100f, 150f)
        touch(MotionEvent.ACTION_MOVE, 0f, 700f)
        touch(MotionEvent.ACTION_UP, 0f, 700f)
        draw()
        val crop = view.bitmapCropRect()
        assertEquals(Rect(0, 700, 900, 1350), crop)
        for (x in listOf(crop.left, crop.right)) for (y in listOf(crop.top, crop.bottom)) assertTrue("$x, $y", kept(x, y))
        assertTrue(kept(20, 670))
        // The rest of the edge goes back as ever.
        assertFalse(kept(0, 150))
        assertFalse(kept(0, 1000))
    }

    @Test
    fun aCropToThePagesEdgesTakesTheWholePage() {
        val cut = ArrayList<String>()
        for ((w, h) in listOf(1988 to 3056, 2000 to 3000, 1080 to 1657, 1201 to 1799, 2999 to 1987, 1733 to 2771, 3000 to 1949)) {
            for ((vw, vh) in listOf(1000 to 1500, 1840 to 2700, 1079 to 2113, 2933 to 1711)) {
                val view = view(vw, vh, w, h)
                shadowOf(Looper.getMainLooper()).idle()
                view.moveTo(CropView.Edge.LEFT, 0f)
                view.moveTo(CropView.Edge.TOP, 0f)
                view.moveTo(CropView.Edge.RIGHT, 100f)
                view.moveTo(CropView.Edge.BOTTOM, 100f)
                view.bitmapCropRect().let { if (it != Rect(0, 0, w, h)) cut += "$w x $h in $vw x $vh: $it" }
            }
        }
        assertEquals(emptyList<String>(), cut)
    }

    @Test
    fun aNewSizeKeepsTheCropOnTheSamePartOfTheImage() {
        val view = view(1000, 1500, 1000, 1500)
        shadowOf(Looper.getMainLooper()).idle()
        fun touch(action: Int, x: Float, y: Float) = view.onTouchEvent(MotionEvent.obtain(0, 0, action, x, y, 0))
        touch(MotionEvent.ACTION_DOWN, 100f, 150f)
        touch(MotionEvent.ACTION_MOVE, 400f, 700f)
        touch(MotionEvent.ACTION_UP, 400f, 700f)
        assertEquals(Rect(400, 700, 900, 1350), view.bitmapCropRect())
        view.measure(View.MeasureSpec.makeMeasureSpec(1500, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, 1500, 1000)
        val crop = view.bitmapCropRect()
        for ((was, now) in listOf(400 to crop.left, 700 to crop.top, 900 to crop.right, 1350 to crop.bottom)) assertEquals(was.toFloat(), now.toFloat(), 2f)
    }
}
