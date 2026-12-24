package minty.emanata.ui

import android.app.Application
import android.graphics.Rect
import android.os.Bundle
import android.view.ContextThemeWrapper
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.ScrollView
import androidx.core.widget.NestedScrollView
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.slider.Slider
import minty.emanata.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** A slider in a vertical page: a tap or a sideways drag moves it, a vertical swipe never does. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SidewaysSliderTest {

    private val context = ContextThemeWrapper(ApplicationProvider.getApplicationContext<Application>(), R.style.Theme_Emanata)
    private val heard = ArrayList<String>()

    private val slider = SidewaysSlider(context).apply {
        valueTo = 10f
        stepSize = 1f
        value = 5f
        addOnChangeListener { _, value, _ -> heard += "$value" }
        addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: Slider) {
                heard += "start"
            }

            override fun onStopTrackingTouch(slider: Slider) {
                heard += "stop"
            }
        })
    }

    /** [page] 1000 by 1000 px with the slider in its middle, its content [content] px high. */
    private fun lay(page: ViewGroup, content: Int): ViewGroup {
        (slider.parent as? ViewGroup)?.removeView(slider)
        val box = FrameLayout(context).apply {
            minimumHeight = content
            addView(slider, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = 400 })
        }
        page.addView(box, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        val side = View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY)
        page.measure(side, side)
        page.layout(0, 0, 1000, 1000)
        slider.value = 5f
        heard.clear()
        return page
    }

    /** Pages too short to scroll, and pages that scroll, of both kinds the app has. */
    private fun pages(): List<ViewGroup> = listOf(ScrollView(context), NestedScrollView(context), FrameLayout(context))

    private fun x(value: Float) = slider.trackSidePadding + value / slider.valueTo * slider.trackWidth

    /** A finger on [page] going through [points], then up (or [end]) at the last one. */
    private fun touch(page: ViewGroup, vararg points: Pair<Float, Float>, end: Int = MotionEvent.ACTION_UP) {
        val at = Rect(0, 0, slider.width, slider.height).also { page.offsetDescendantRectToMyCoords(slider, it) }
        var t = 0L
        fun send(action: Int, p: Pair<Float, Float>) {
            t += 16
            val e = MotionEvent.obtain(0L, t, action, at.left + p.first, at.exactCenterY() + p.second, 0)
            page.dispatchTouchEvent(e)
            e.recycle()
        }
        send(MotionEvent.ACTION_DOWN, points.first())
        points.drop(1).forEach { send(MotionEvent.ACTION_MOVE, it) }
        send(end, points.last())
    }

    @Test
    fun aVerticalSwipeChangesNothing() {
        for (content in listOf(0, 3000)) for (page in pages()) {
            lay(page, content)
            val what = "${page.javaClass.simpleName} $content"
            if (content == 0) assertFalse(what, page.canScrollVertically(1) || page.canScrollVertically(-1))
            // Straight up, up and a little sideways, and one coarse step.
            touch(page, *Array(12) { x(9f) to -30f * it })
            touch(page, *Array(12) { x(2f) + 12f * it to -30f * it })
            touch(page, x(9f) to 0f, x(9f) to -300f)
            assertEquals(what, 5f, slider.value)
            assertEquals(what, emptyList<String>(), heard)
        }
    }

    @Test
    fun aTouchTakenAwayBeforeItMovesChangesNothing() {
        lay(ScrollView(context), 0)
        touch(slider.parent.parent as ViewGroup, x(9f) to 0f, end = MotionEvent.ACTION_CANCEL)
        assertEquals(5f, slider.value)
        assertEquals(emptyList<String>(), heard)
    }

    @Test
    fun aTapSetsTheValueUnderIt() {
        for (content in listOf(0, 3000)) for (page in pages()) {
            lay(page, content)
            touch(page, x(9f) to 0f)
            assertEquals(9f, slider.value)
            // A finger that trembles still taps.
            touch(page, x(2f) to 0f, x(2f) + 2f to 3f)
            assertEquals(2f, slider.value)
            assertEquals(2, heard.count { it == "stop" })
            assertFalse(slider.isPressed)
        }
    }

    @Test
    fun aSidewaysDragFollowsTheFinger() {
        for (content in listOf(0, 3000)) for (page in pages()) {
            lay(page, content)
            // Sideways first, it stays the slider's though the finger then wanders down.
            touch(page, x(5f) to 0f, x(6f) to 10f, x(7f) to 20f, x(8f) to 300f)
            assertEquals(8f, slider.value)
            assertEquals(listOf("6.0", "7.0", "8.0"), heard.filter { it[0].isDigit() })
            assertEquals("stop", heard.last())
            assertEquals(0, page.scrollY)
        }
    }

    @Test
    fun turnedOffItIgnoresTouches() {
        val page = lay(ScrollView(context), 0)
        slider.isEnabled = false
        touch(page, x(9f) to 0f)
        assertEquals(5f, slider.value)
    }

    @Test
    fun keysAndScreenReadersStillSetIt() {
        lay(ScrollView(context), 0)
        slider.onKeyDown(KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT))
        assertEquals(6f, slider.value)
        val provider = slider.accessibilityNodeProvider!!
        val to = Bundle().apply { putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, 3f) }
        assertTrue(provider.performAction(0, android.R.id.accessibilityActionSetProgress, to))
        assertEquals(3f, slider.value)
        assertTrue(provider.performAction(0, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null))
        assertEquals(4f, slider.value)
    }

    @Test
    fun everyLayoutUsesIt() {
        val raw = File("src/main/res").walk().filter { it.extension == "xml" && "<${Slider::class.java.name}" in it.readText() }.map { it.name }.toList()
        assertEquals(emptyList<String>(), raw)
    }
}
