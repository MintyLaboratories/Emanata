package minty.emanata.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.view.FocusFinder
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.annotation.StringRes
import androidx.core.view.ViewCompat
import minty.emanata.R
import minty.emanata.theme.BackgroundAdjust
import kotlin.math.atan2
import kotlin.math.hypot

/**
 * Moves the image behind the library by hand, laid over it: a drag moves it, two fingers scale and turn
 * it, a double tap puts it back where its theme has it. Keys (arrows, + and -, [ and ], 0) and an
 * accessibility service's actions do the same in steps; Enter goes on to the buttons. [adjust] is the adjustment as the fingers made
 * it; [BackgroundDrawable] shows it turned upright when close ([BackgroundAdjust.snapped]).
 */
@SuppressLint("ViewConstructor")
class BackgroundAdjustOverlay(
    context: Context,
    private val drawable: BackgroundDrawable,
    adjust: BackgroundAdjust,
    onDone: (BackgroundAdjust) -> Unit,
    onCancel: () -> Unit,
) : FrameLayout(context) {
    var adjust = adjust
        private set(value) {
            field = value
            drawable.background = drawable.background?.copy(adjust = value.snapped())
        }

    private val inWindow = IntArray(2)

    /** Where the fingers were at the last event: their middle in the window, as the image is placed, how far apart (0 for a single one) and at what angle the first two are. */
    private class Fingers(val x: Float, val y: Float, val span: Float, val angle: Float)

    private var fingers: Fingers? = null

    private val taps = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDoubleTap(e: MotionEvent): Boolean {
            this@BackgroundAdjustOverlay.adjust = BackgroundAdjust.NONE
            return true
        }
    })

    init {
        LayoutInflater.from(context).inflate(R.layout.background_adjust, this)
        findViewById<View>(R.id.background_adjust_done).setOnClickListener { onDone(this.adjust.snapped()) }
        findViewById<View>(R.id.background_adjust_cancel).setOnClickListener { onCancel() }
        if (resources.configuration.keyboard == Configuration.KEYBOARD_QWERTY) findViewById<TextView>(R.id.background_adjust_hint).setText(R.string.background_adjust_hint_keys)
        isFocusableInTouchMode = true
        defaultFocusHighlightEnabled = false
        contentDescription = context.getString(R.string.theme_background)
        for (step in Step.entries) ViewCompat.addAccessibilityAction(this, context.getString(step.label)) { _, _ -> take(step) }
    }

    /** One step of the image by a key or an accessibility action: [x] and [y] in shares of the screen, [turn] in degrees. */
    private enum class Step(@StringRes val label: Int, val keys: Set<Int>, val x: Float = 0f, val y: Float = 0f, val zoom: Float = 1f, val turn: Float = 0f) {
        LEFT(R.string.background_adjust_left, setOf(KeyEvent.KEYCODE_DPAD_LEFT), x = -MOVE),
        RIGHT(R.string.background_adjust_right, setOf(KeyEvent.KEYCODE_DPAD_RIGHT), x = MOVE),
        UP(R.string.background_adjust_up, setOf(KeyEvent.KEYCODE_DPAD_UP), y = -MOVE),
        DOWN(R.string.background_adjust_down, setOf(KeyEvent.KEYCODE_DPAD_DOWN), y = MOVE),
        LARGER(R.string.background_adjust_larger, setOf(KeyEvent.KEYCODE_PLUS, KeyEvent.KEYCODE_EQUALS, KeyEvent.KEYCODE_NUMPAD_ADD), zoom = ZOOM),
        SMALLER(R.string.background_adjust_smaller, setOf(KeyEvent.KEYCODE_MINUS, KeyEvent.KEYCODE_NUMPAD_SUBTRACT), zoom = 1 / ZOOM),
        TURN_LEFT(R.string.background_adjust_turn_left, setOf(KeyEvent.KEYCODE_LEFT_BRACKET), turn = -TURN),
        TURN_RIGHT(R.string.background_adjust_turn_right, setOf(KeyEvent.KEYCODE_RIGHT_BRACKET), turn = TURN),
        RESET(R.string.background_adjust_reset, setOf(KeyEvent.KEYCODE_0, KeyEvent.KEYCODE_NUMPAD_0)),
    }

    /** Moves, scales or turns the image by [step], around the middle of the screen. */
    private fun take(step: Step): Boolean {
        val screen = drawable.bounds
        if (step == Step.RESET) adjust = BackgroundAdjust.NONE
        else drawable.moved(adjust, screen.exactCenterX(), screen.exactCenterY(), step.x * screen.width(), step.y * screen.height(), step.zoom, step.turn)?.let { adjust = it }
        return true
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        requestFocus()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode in TO_BUTTONS) return findViewById<View>(R.id.background_adjust_done).requestFocus()
        val step = Step.entries.firstOrNull { keyCode in it.keys } ?: return super.onKeyDown(keyCode, event)
        return take(step)
    }

    /** Keeps the focus off the library below: from the buttons it goes back to the image. */
    override fun focusSearch(focused: View?, direction: Int): View = FocusFinder.getInstance().findNextFocus(this, focused, direction) ?: this

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        taps.onTouchEvent(event)
        val now = read(event)
        val before = fingers
        fingers = now
        if (event.actionMasked != MotionEvent.ACTION_MOVE || now == null || before == null) return true
        val two = now.span > 0 && before.span > 0
        // The short way round where the angle passes 180 degrees.
        val turn = if (two) ((now.angle - before.angle + 540).mod(360f)) - 180 else 0f
        drawable.moved(adjust, before.x, before.y, now.x - before.x, now.y - before.y, if (two) now.span / before.span else 1f, turn)?.let { adjust = it }
        return true
    }

    /** The fingers still down after [event]; null when it was the last one lifted. */
    private fun read(event: MotionEvent): Fingers? {
        val action = event.actionMasked
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) return null
        val lifted = if (action == MotionEvent.ACTION_POINTER_UP) event.actionIndex else -1
        val down = (0 until event.pointerCount).filter { it != lifted }
        val xs = down.map { event.getX(it) }
        val ys = down.map { event.getY(it) }
        val dx = if (down.size > 1) xs[1] - xs[0] else 0f
        val dy = if (down.size > 1) ys[1] - ys[0] else 0f
        getLocationInWindow(inWindow)
        return Fingers(xs.average().toFloat() + inWindow[0], ys.average().toFloat() + inWindow[1], hypot(dx, dy), Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat())
    }

    private companion object {
        /** One step: a share of the screen, a factor, and degrees, past what [BackgroundAdjust.snapped] takes back. */
        const val MOVE = 0.02f
        const val ZOOM = 1.05f
        const val TURN = 5f

        val TO_BUTTONS = setOf(KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_TAB)
    }
}
