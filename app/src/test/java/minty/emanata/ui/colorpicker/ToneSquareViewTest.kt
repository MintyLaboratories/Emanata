package minty.emanata.ui.colorpicker

import android.app.Application
import android.os.SystemClock
import android.view.ContextThemeWrapper
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ApplicationProvider
import minty.emanata.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The fine pane's lightness by chroma square and its hue strip. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ToneSquareViewTest {
    private val context = ContextThemeWrapper(ApplicationProvider.getApplicationContext<Application>(), R.style.Theme_Emanata)
    private lateinit var square: ToneSquareView
    private lateinit var strip: HueStripView
    private val moves = mutableListOf<Int>()
    private val hues = mutableListOf<Float>()

    @Before
    fun setUp() {
        square = ToneSquareView(context)
        square.onMoved = { moves += it }
        square.measure(View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        square.layout(0, 0, square.measuredWidth, square.measuredHeight)
        square.hue = 264f
        strip = HueStripView(context)
        strip.onHue = { hues += it }
        strip.measure(View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        strip.layout(0, 0, strip.measuredWidth, strip.measuredHeight)
    }

    private fun touch(v: View, action: Int, x: Float, y: Float) {
        val now = SystemClock.uptimeMillis()
        v.dispatchTouchEvent(MotionEvent.obtain(now, now, action, x, y, 0))
    }

    @Test
    fun aSidewaysDragSetsTheHueAVerticalSwipeDoesNot() {
        strip.hue = 264f
        val x = strip.xOf(60f)
        touch(strip, MotionEvent.ACTION_DOWN, x, 40f)
        for (y in 30 downTo -200 step 10) touch(strip, MotionEvent.ACTION_MOVE, x, y.toFloat())
        touch(strip, MotionEvent.ACTION_UP, x, -200f)
        assertEquals(264f, strip.hue)
        assertTrue("$hues", hues.isEmpty())
        touch(strip, MotionEvent.ACTION_DOWN, x, 20f)
        touch(strip, MotionEvent.ACTION_MOVE, strip.xOf(180f), 30f)
        assertEquals(180f, strip.hue, 0.5f)
        // Once sideways, the drag stays the strip's wherever the finger goes.
        touch(strip, MotionEvent.ACTION_MOVE, strip.xOf(200f), 300f)
        touch(strip, MotionEvent.ACTION_UP, strip.xOf(200f), 300f)
        assertEquals(200f, strip.hue, 0.5f)
    }

    @Test
    fun aTapInsideTheGamutSetsLightnessAndChroma() {
        val (x, y) = square.pointOf(0.5f, 0.1f)
        touch(square, MotionEvent.ACTION_DOWN, x, y)
        touch(square, MotionEvent.ACTION_UP, x, y)
        assertEquals(0.5f, square.lightness, 0.01f)
        assertEquals(0.1f, square.chroma, 0.002f)
        assertEquals(PickerColors.fromOklch(square.lightness, square.chroma, 264f), moves.last())
        assertEquals(0, square.clampTicks)
        // Top is white, bottom black, whatever the chroma asked.
        touch(square, MotionEvent.ACTION_DOWN, x, -50f)
        assertEquals(1f, square.lightness)
        assertEquals(0f, square.chroma)
        assertEquals(PickerColors.pack(255, 255, 255), square.color)
    }

    @Test
    fun aDragIntoTheHatchedAreaClampsWithOneTickPerEntry() {
        val max = PickerColors.maxChroma(0.8f, 264f)
        val (x, y) = square.pointOf(0.8f, max + 0.1f)
        touch(square, MotionEvent.ACTION_DOWN, square.pointOf(0.8f, 0.01f).first, y)
        touch(square, MotionEvent.ACTION_MOVE, x, y)
        assertEquals(max, square.chroma, 1e-4f)
        assertEquals(1, square.clampTicks)
        touch(square, MotionEvent.ACTION_MOVE, x + 10f, y)
        assertEquals(1, square.clampTicks)
        // Back inside, then out again: a second tick.
        touch(square, MotionEvent.ACTION_MOVE, square.pointOf(0.8f, 0.01f).first, y)
        touch(square, MotionEvent.ACTION_MOVE, x, y)
        touch(square, MotionEvent.ACTION_UP, x, y)
        assertEquals(2, square.clampTicks)
        assertTrue(PickerColors.inGamut(square.lightness, square.chroma, 264f))
    }

    @Test
    fun aNewHueKeepsThePointInsideItsGamut() {
        square.show(PickerColors.pack(0x30, 0x60, 0xE0))
        val before = square.chroma
        square.hue = 110f
        assertTrue(square.chroma < before)
        assertEquals(PickerColors.maxChroma(square.lightness, 110f), square.chroma, 1e-4f)
    }

    @Test
    fun theChromaSetComesBackAcrossAHueThatHoldsLess() {
        square.show(PickerColors.pack(0x30, 0x60, 0xE0))
        val (hue, before) = square.hue to square.chroma
        square.hue = 110f
        square.hue = hue
        assertEquals(before, square.chroma, 1e-4f)
        // One set on the square at the narrow hue is the one to keep.
        square.hue = 110f
        square.step(0f, -0.02f)
        val set = square.chroma
        square.hue = hue
        assertEquals(set, square.chroma, 1e-6f)
    }

    @Test
    fun aGrayKeepsTheSquaresHue() {
        square.show(PickerColors.pack(0x80, 0x80, 0x80))
        assertEquals(264f, square.hue)
        assertEquals(0f, square.chroma, 0.002f)
        square.show(PickerColors.pack(200, 30, 30))
        assertTrue(square.hue in 20f..40f)
    }

    @Test
    fun keysStepChromaAndLightnessOnceEnteredAndPassOnAtTheEdge() {
        square.show(PickerColors.pack(0x80, 0x80, 0x80))
        val l = square.lightness
        // Up and down leave the square, until Enter.
        for (key in listOf(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN)) assertFalse(square.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, key)))
        assertEquals(l, square.lightness)
        assertTrue(square.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER)))
        assertTrue(square.adjusting)
        assertTrue(square.stateText(), square.stateText().endsWith("up and down keys change lightness"))
        assertTrue(square.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_UP)))
        assertEquals(l + ToneSquareView.KEY_STEP, square.lightness, 1e-5f)
        assertTrue(square.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT)))
        assertEquals(ToneSquareView.KEY_STEP, square.chroma, 0.002f)
        // At chroma 0 left cannot move, so the key is not taken.
        repeat(3) { square.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT)) }
        assertEquals(0f, square.chroma)
        assertFalse(square.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT)))
        assertTrue(moves.size >= 3)
        // Black is the bottom edge.
        square.show(PickerColors.pack(0, 0, 0))
        assertFalse(square.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN)))
        assertTrue(square.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER)))
        assertFalse(square.adjusting)
        assertTrue(square.stateText(), square.stateText().endsWith("vividness 0.00"))
        assertFalse(square.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_UP)))
    }

    @Test
    fun theSquareOffersFourNamedStepsToAccessibilityServices() {
        square.show(PickerColors.pack(0x80, 0x80, 0x80))
        // A detached view's node carries only what the delegate adds; the name is the view's own.
        val info = square.createAccessibilityNodeInfo()
        assertEquals("Lightness and vividness", square.contentDescription)
        assertEquals(square.stateText(), info.stateDescription)
        val labels = info.actionList.mapNotNull { it.label?.toString() }
        assertTrue(labels.containsAll(listOf("Lighter", "Darker", "More vivid", "Less vivid")))
        val l = square.lightness
        assertTrue(square.performAccessibilityAction(R.id.color_picker_darker, null))
        assertEquals(l - ToneSquareView.KEY_STEP, square.lightness, 1e-5f)
        assertTrue(square.stateText().startsWith("Lightness 59%"))
    }

    @Test
    fun theHueStripMapsXToHueAndStepsByFiveDegrees() {
        touch(strip, MotionEvent.ACTION_DOWN, strip.xOf(120f), 20f)
        touch(strip, MotionEvent.ACTION_UP, strip.xOf(120f), 20f)
        assertEquals(120f, strip.hue, 0.5f)
        assertEquals(strip.hue, hues.last())
        assertTrue(strip.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT)))
        assertEquals(hues.first() + HueStripView.STEP, strip.hue, 1e-3f)
        // Past either end it stops.
        touch(strip, MotionEvent.ACTION_DOWN, -100f, 20f)
        touch(strip, MotionEvent.ACTION_UP, -100f, 20f)
        assertEquals(0f, strip.hue)
        assertFalse(strip.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT)))
        touch(strip, MotionEvent.ACTION_DOWN, 10_000f, 20f)
        touch(strip, MotionEvent.ACTION_UP, 10_000f, 20f)
        assertEquals(HueStripView.MAX_HUE, strip.hue)
    }

    @Test
    fun theHueStripIsASliderForAccessibilityServices() {
        strip.hue = 264f
        val info = strip.createAccessibilityNodeInfo()
        assertEquals("android.widget.SeekBar", info.className)
        assertEquals("Hue", strip.contentDescription)
        assertEquals("blue, 264°", info.stateDescription)
        assertEquals(264f, info.rangeInfo.current)
        assertTrue(strip.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null))
        assertEquals(269f, strip.hue)
        assertTrue(strip.height >= (48 * context.resources.displayMetrics.density).toInt())
    }
}
