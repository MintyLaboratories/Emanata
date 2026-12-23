package minty.emanata.ui

import android.annotation.SuppressLint
import android.content.Context
import android.view.GestureDetector
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import minty.emanata.R
import minty.emanata.theme.BackgroundAdjust
import kotlin.math.atan2
import kotlin.math.hypot

/**
 * Moves the image behind the library by hand, laid over it: a drag moves it, two fingers scale and turn
 * it, a double tap puts it back where its theme has it. [adjust] is the adjustment as the fingers made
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
    }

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
}
