package minty.emanata.ui

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SoundEffectConstants
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import androidx.annotation.DrawableRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.color.MaterialColors
import com.google.android.material.floatingactionbutton.FloatingActionButton
import minty.emanata.R
import minty.emanata.data.RingOption
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The view ring: over a scrim, a quarter ring of sections around the floating button, toward
 * the screen's inside ([RingView]), icons only; and one hint above it ([RingHint]) for the
 * section under the finger: its option's name and what letting go does, "now→next". A gray
 * section, at its end, hints only its value and does nothing.
 *
 * Pressing a section shows its hint, letting go runs [onTap] (the caller writes the setting
 * and calls [refresh]) and hints the new value for a moment; sliding off cancels, sliding on
 * to another section takes that one. Holding one with an [Item.longLabel] runs [onLongTap].
 * The hub in the button's place, a tap on the scrim, or Back ([close]) closes the ring. Keys
 * move along the sections, the focused one hinting as under a finger.
 *
 * The finger that opened it may also drag without lifting ([follow], [drag]): the section it
 * points at lights up, lifting there runs [onTap] and closes the ring, lifting on the hub or
 * a gray section only closes it.
 */
internal class ViewRingOverlay(private val activity: AppCompatActivity) {

    /**
     * One section: the hint shows [name] over the fullest form of its value that fits, from
     * [current] to [next], each fullest first; null for an option at its end. Services hear
     * [spoken], the value in full words. [all] holds the forms of every value taps can give it,
     * with what a tap makes it and alone, which the hint has room for from the start.
     */
    data class Item(
        val option: RingOption,
        @DrawableRes val icon: Int,
        val name: String,
        val current: List<String>,
        val next: List<String>?,
        val longLabel: String? = null,
        val spoken: RingValue = RingValue(current.first(), next?.first()),
        val all: List<List<RingValue>> = emptyList()
    ) {
        val enabled: Boolean get() = next != null
        val forms: List<RingValue> get() = ringForms(current, next)

        /** Whether a finger on this and on [other] brings the same hint. */
        fun hintsLike(other: Item) = icon == other.icon && name == other.name && current == other.current && next == other.next
    }

    var onTap: (RingOption) -> Unit = {}
    var onLongTap: (RingOption) -> Unit = {}

    private var root: FrameLayout? = null
    private var hub: FloatingActionButton? = null
    private var items: List<Item> = emptyList()

    /** The open ring's sections, hint and measures, made together by [lay]. */
    private var ring: RingView? = null
    private var hint: RingHint? = null
    private var plan: RingPlan? = null

    /** What the hint shows for a finger on each section, made with the ring; null where nothing fits. */
    private var ready: List<RingHint.Content?> = emptyList()
    private val colors by lazy { RingColors { MaterialColors.getColor(activity, it, 0) } }
    private val words by lazy { RingHintText(activity) }

    /** The hub's center in the overlay, and its radius. */
    private var cx = 0f
    private var cy = 0f
    private var hubRadius = 0f

    /** The host's place in the window. */
    private var hostX = 0
    private var hostY = 0

    /** The views hidden from accessibility while the ring shows, and how they were. */
    private val hidden = ArrayList<Pair<View, Int>>()

    /** The views whose descendants take no key focus while the ring shows, and how they were. */
    private val blocked = ArrayList<Pair<ViewGroup, Int>>()

    /** The floating button the ring opened from; key focus returns to it. */
    private var anchor: View? = null

    /** The finger still down from the long press that opened the ring, if any. */
    private var gesture: RingGesture? = null

    /** Whether a finger put down on the ring, or the confirm key, is still down. */
    private var pressed = false

    /** The section under the finger, the one with key focus, and the one just tapped, whose new value shows; -1 for none. */
    private var touched = -1
    private var focused = -1
    private var done = -1
    private val doneOver = Runnable {
        done = -1
        show()
    }

    /** Runs once a section with a long press was held; and where the finger was, from the hub, when that began to count. */
    private val held = Runnable { onHeld() }
    private var stillX = 0f
    private var stillY = 0f
    private val slop by lazy { ViewConfiguration.get(activity).scaledTouchSlop.toFloat() }

    val isOpen: Boolean get() = root != null

    /** Whether [drag] follows a finger. */
    val following: Boolean get() = gesture != null

    private val density get() = activity.resources.displayMetrics.density

    /** The system bars' and display cutout's insets over a view in the window; tests stand in their own. */
    internal var barInsets: (View) -> Insets = { v ->
        ViewCompat.getRootWindowInsets(v)?.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()) ?: Insets.NONE
    }

    /** Opens the ring around [fab] with [items], from the top inward. */
    fun open(fab: View, items: List<Item>) {
        if (isOpen) return
        val host = activity.findViewById<ViewGroup>(android.R.id.content)
        val root = FrameLayout(activity).apply {
            setBackgroundColor(ColorUtils.setAlphaComponent(MaterialColors.getColor(this, R.attr.colorScrim), SCRIM_ALPHA))
            setOnClickListener { close() }
            // Keys close the ring with the hub.
            isFocusable = false
            contentDescription = activity.getString(R.string.view_ring_close)
            ViewCompat.setAccessibilityPaneTitle(this, activity.getString(R.string.view_ring_open))
        }
        for (i in 0 until host.childCount) {
            val v = host.getChildAt(i)
            hidden += v to v.importantForAccessibility
            v.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            if (v is ViewGroup) {
                blocked += v to v.descendantFocusability
                v.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            }
        }
        activity.currentFocus?.clearFocus()
        anchor = fab
        host.addView(root, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        this.root = root

        val at = IntArray(2).also { fab.getLocationInWindow(it) }
        val origin = IntArray(2).also { host.getLocationInWindow(it) }
        cx = at[0] - origin[0] + fab.width / 2f
        cy = at[1] - origin[1] + fab.height / 2f
        hostX = origin[0]
        hostY = origin[1]
        hubRadius = fab.width / 2f
        val main = fab as? FloatingActionButton
        hub = FloatingActionButton(activity).apply {
            setImageResource(R.drawable.ic_close)
            contentDescription = activity.getString(R.string.view_ring_close)
            backgroundTintList = main?.backgroundTintList
            imageTintList = main?.imageTintList
            setOnClickListener { close() }
            setOnKeyListener { _, code, event -> event.action == KeyEvent.ACTION_DOWN && onHubKey(code, event) }
        }.also { place(it, cx - fab.width / 2f, cy - fab.height / 2f, fab.width, fab.height) }

        lay(items)
        // Keys go to the ring's first section, never to the list beneath.
        if (!root.isInTouchMode) ring?.focus()
        animateIn()
    }

    /** Shows [items] anew after a tap: icons, values and gray sections change in place; other options are laid out again. */
    fun refresh(items: List<Item>) {
        if (!isOpen) return
        if (items.map { it.option } != this.items.map { it.option }) return lay(items)
        val was = this.items
        this.items = items
        ring?.bind(items)
        ready = items.mapIndexed { i, item -> if (item.hintsLike(was[i])) ready[i] else contentOf(item) }
        show()
    }

    /** Closes the ring, at once or [animate]d back into the hub. */
    @SuppressLint("ClickableViewAccessibility")
    fun close(animate: Boolean = true) {
        val root = root ?: return
        letGo()
        endDone()
        hint?.hide()
        val ring = ring
        this.root = null
        this.ring = null
        hint = null
        plan = null
        ready = emptyList()
        hub = null
        for ((v, was) in hidden) v.importantForAccessibility = was
        hidden.clear()
        val host = root.parent as? ViewGroup
        // While it fades, the scrim still takes every touch, so none reaches the list beneath.
        root.setOnTouchListener { _, _ -> true }
        root.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        for ((v, was) in blocked) v.descendantFocusability = was
        blocked.clear()
        if (!root.isInTouchMode) anchor?.requestFocus()
        anchor = null
        if (!animate || !ValueAnimator.areAnimatorsEnabled()) {
            host?.removeView(root)
            return
        }
        for (i in 0 until root.childCount) root.getChildAt(i).isEnabled = false
        ring?.animate()?.scaleX(SCALE_FROM)?.scaleY(SCALE_FROM)?.alpha(0f)?.setDuration(CLOSE_MS)?.start()
        root.animate().alpha(0f).setDuration(CLOSE_MS).withEndAction { host?.removeView(root) }.start()
    }

    // ------------------------------------------------------------------ the finger that opened the ring

    /** Follows the finger that opened the ring, still down at [x], [y] in the window; [drag] gets its moves. */
    fun follow(x: Float, y: Float) {
        val shape = plan?.shape ?: return
        gesture = RingGesture(shape, hubRadius, slop, x - hostX - cx, y - hostY - cy)
    }

    /**
     * The followed finger's [action] (move, up or cancel) at [x], [y] in the window. Till it
     * drags, it is a tap and the ring stays open; once dragging, lifting runs [onTap] on the
     * lit section and closes the ring, or only closes it when none is lit.
     */
    fun drag(action: Int, x: Float, y: Float) {
        val g = gesture ?: return
        // A cancel's place is not the finger's: views pass it on unmoved into their own frame.
        if (action == MotionEvent.ACTION_CANCEL) {
            letGo()
            if (g.dragging) close()
            return
        }
        val dx = x - hostX - cx
        val dy = y - hostY - cy
        g.move(dx, dy)
        when (action) {
            MotionEvent.ACTION_MOVE -> if (g.dragging) touch(g.picked, dx, dy, tick = true)
            MotionEvent.ACTION_UP -> {
                letGo()
                if (!g.dragging) return
                items.getOrNull(g.picked)?.takeIf { it.enabled }?.let { onTap(it.option) }
                close()
            }
        }
    }

    // ------------------------------------------------------------------ fingers and keys on the ring

    private val onRing = object : RingView.Listener {
        override fun onFinger(action: Int, dx: Float, dy: Float): Boolean {
            val shape = plan?.shape ?: return false
            when (action) {
                MotionEvent.ACTION_DOWN -> {
                    val i = shape.at(dx, dy)
                    if (i < 0) return false
                    // A second finger, while the first still drags, does nothing.
                    if (following) return true
                    pressed = true
                    touch(i, dx, dy, tick = false)
                }
                MotionEvent.ACTION_MOVE -> if (pressed) shape.at(dx, dy, touched).let { touch(it, dx, dy, tick = it >= 0) }
                MotionEvent.ACTION_UP -> if (pressed) touched.let { i ->
                    letGo()
                    tap(i)
                }
                MotionEvent.ACTION_CANCEL -> if (pressed) letGo()
            }
            return true
        }

        override fun onFocus(i: Int) {
            focused = i
            if (i >= 0) endDone()
            show()
        }

        override fun onConfirm(down: Boolean) {
            if (down) {
                pressed = true
                touch(focused, 0f, 0f, tick = false)
            } else if (pressed) {
                letGo()
                tap(focused)
            }
        }

        override fun onLeave() {
            hub?.requestFocus()
        }

        override fun onTapped(i: Int) = tap(i)

        override fun onHeld(i: Int) {
            items.getOrNull(i)?.let { onLongTap(it.option) }
        }
    }

    /** Keys on the hub: Tab, up and inward go to the ring; the other arrows stay. */
    private fun onHubKey(code: Int, event: KeyEvent): Boolean {
        val inward = if (plan?.shape?.left == true) KeyEvent.KEYCODE_DPAD_LEFT else KeyEvent.KEYCODE_DPAD_RIGHT
        when (code) {
            KeyEvent.KEYCODE_TAB -> ring?.focus(last = event.isShiftPressed)
            KeyEvent.KEYCODE_DPAD_UP -> ring?.focus()
            inward -> ring?.focus(last = true)
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_DOWN -> Unit
            else -> return false
        }
        return true
    }

    /** Runs section [i]'s option, unless it is at its end, and hints its new value for [DONE_MS]. */
    private fun tap(i: Int) {
        val option = items.getOrNull(i)?.takeIf { it.enabled }?.option ?: return
        ring?.playSoundEffect(SoundEffectConstants.CLICK)
        onTap(option)
        if (!isOpen) return
        ring?.clicked(i)
        endDone()
        done = items.indexOfFirst { it.option == option }
        root?.postDelayed(doneOver, DONE_MS)
        show()
    }

    /** No longer hints a new value. */
    private fun endDone() {
        root?.removeCallbacks(doneOver)
        done = -1
    }

    /**
     * The finger is on section [i], -1 for none, at [dx], [dy] from the hub: a new one lights
     * up, or only hints when it is gray, with a [tick]; staying on one with a long press counts
     * as holding it.
     */
    private fun touch(i: Int, dx: Float, dy: Float, tick: Boolean) {
        val moved = i != touched
        if (moved) {
            touched = i
            if (i >= 0) endDone()
            show()
            // Without the flag that ignores it, the system's touch feedback setting applies.
            if (tick) hub?.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
        hint?.follow(dx, dy)
        // As with a long press, a finger that moves past the slop has not held still yet.
        if (moved || hypot(dx - stillX, dy - stillY) > slop) countHold(dx, dy)
    }

    /** Counts from now how long the finger holds the section it is on, if that has a long press. */
    private fun countHold(dx: Float, dy: Float) {
        stillX = dx
        stillY = dy
        root?.removeCallbacks(held)
        if (items.getOrNull(touched)?.longLabel != null) root?.postDelayed(held, holdMs())
    }

    /** The section under the finger was held: its long press runs instead of its tap. */
    private fun onHeld() {
        val option = items.getOrNull(touched)?.option ?: return
        letGo()
        hub?.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        onLongTap(option)
    }

    /** Lets go of every finger and key: none is followed, no section is touched. */
    private fun letGo() {
        gesture = null
        pressed = false
        touched = -1
        root?.removeCallbacks(held)
        hint?.settle()
        show()
    }

    // ------------------------------------------------------------------ what shows

    /** Lights the section touched or focused and shows its hint; for one just tapped, its new value alone. */
    private fun show() {
        val ring = ring ?: return
        val hint = hint ?: return
        val i = if (done >= 0) done else if (touched >= 0) touched else focused
        val item = items.getOrNull(i)
        ring.light(if (item?.enabled == true && done < 0) i else -1)
        if (item == null) return hint.hide()
        val content = if (done >= 0) contentOf(item, ringForms(item.current, null), colors.doneHint(ring.part(i)), bold = true) else ready[i]
        hint.show(content ?: return hint.hide())
    }

    /** What the hint shows for [item]: [forms] in [look], at the size and width it keeps; as under a finger unless said. */
    private fun contentOf(
        item: Item, forms: List<RingValue> = item.forms, look: RingColors.Hint = if (item.enabled) colors.litHint else colors.grayHint, bold: Boolean = false
    ): RingHint.Content? {
        val plan = plan ?: return null
        val words = RingWords.entries.firstNotNullOfOrNull { words.set(item.name, forms, plan.text, plan.wide, it, bold, look) } ?: return null
        return hint?.ready(item.icon, words, look)
    }

    /** Lays the ring of [items] out around the hub, and its hint, one width for every value taps can give any of them. */
    private fun lay(items: List<Item>) {
        val root = root ?: return
        letGo()
        endDone()
        focused = -1
        ring?.let(root::removeView)
        hint?.let(root::removeView)
        this.items = items
        val room = room(root.parent as View)
        val window = root.rootView
        val most = RingPlan.most(min(window.width, window.height) / density)
        val text = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, RingPlan.TEXT_DP, activity.resources.displayMetrics)
        val plan = RingPlan.of(items.size, left = room.left + room.right < 0, room, density, text, min(text, RingPlan.TEXT_DP * density), most) { size, max, lines -> measure(items, size, max, lines) }
        this.plan = plan
        ring = RingView(activity, plan.shape, colors, onRing).also {
            it.bind(items)
            place(it, cx - it.side / 2f, cy - it.side / 2f, it.side, it.side, at = 0)
        }
        hint = RingHint(activity, plan.hint).also {
            val box = plan.hint.box
            place(it, cx + box.left, cy + box.top, ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        ready = items.map { contentOf(it) }
    }

    /** The width and height the hints of [items], in every value, take with their value [size] tall; null where one does not fit. */
    private fun measure(items: List<Item>, size: Float, max: Float, lines: RingWords): Pair<Float, Float>? {
        var width = 0f
        var height = 0f
        for (item in items) for (forms in item.all.ifEmpty { listOf(item.forms, ringForms(item.current, null)) }) {
            val set = words.set(item.name, forms, size, max, lines, bold = true) ?: return null
            width = max(width, set.width)
            height = max(height, set.height)
        }
        return width to height
    }

    /** The room around the hub's center: inside the system bars and display cutout, [MARGIN_DP] in. */
    private fun room(host: View): RingBox {
        val m = MARGIN_DP * density
        val bars = barInsets(host)
        val window = host.rootView
        val left = maxOf(0, bars.left - hostX)
        val top = maxOf(0, bars.top - hostY)
        val right = minOf(host.width, window.width - bars.right - hostX)
        val bottom = minOf(host.height, window.height - bars.bottom - hostY)
        return RingBox(left + m - cx, top + m - cy, right - m - cx, bottom - m - cy)
    }

    /** From the left in a right-to-left language too: the ring opens around a point. */
    @SuppressLint("RtlHardcoded")
    private fun place(view: View, x: Float, y: Float, width: Int, height: Int, at: Int = -1) {
        root?.addView(view, at, FrameLayout.LayoutParams(width, height, Gravity.TOP or Gravity.LEFT).apply {
            leftMargin = x.roundToInt()
            topMargin = y.roundToInt()
        })
    }

    /** The scrim fades in while the ring grows out of the hub. */
    private fun animateIn() {
        val root = root ?: return
        if (!ValueAnimator.areAnimatorsEnabled()) return
        root.alpha = 0f
        root.animate().alpha(1f).setDuration(OPEN_MS).start()
        ring?.run {
            scaleX = SCALE_FROM
            scaleY = SCALE_FROM
            animate().scaleX(1f).scaleY(1f).setDuration(OPEN_MS).setInterpolator(DecelerateInterpolator()).start()
        }
    }

    /** The open ring's sections; for tests. */
    internal fun ring(): RingView? = ring

    /** The open ring's hint; for tests. */
    internal fun hint(): RingHint? = hint

    /** How many texts the hints were laid out as so far; for tests. */
    internal fun textsLaid(): Int = words.laid

    /** The hub in the floating button's place; for tests. */
    internal fun hub(): FloatingActionButton? = hub

    /** The scrim the ring shows on; for tests. */
    internal fun scrim(): View? = root

    /** The open ring's measures; for tests. */
    internal fun plan(): RingPlan? = plan

    /** The open ring's section for [option], -1 for none; for tests. */
    internal fun section(option: RingOption): Int = if (isOpen) items.indexOfFirst { it.option == option } else -1

    /** The middle of the open ring's section for [option] in the window; for tests. */
    internal fun centerOf(option: RingOption): Pair<Float, Float> {
        val (dx, dy) = plan!!.shape.center(section(option))
        return (hostX + cx + dx) to (hostY + cy + dy)
    }

    internal companion object {
        /** Material's scrim: 32%. */
        private const val SCRIM_ALPHA = 82
        private const val MARGIN_DP = 8f
        private const val SCALE_FROM = 0.4f
        private const val OPEN_MS = 200L
        private const val CLOSE_MS = 150L

        /** How long a tapped section's new value shows. */
        const val DONE_MS = 1500L

        /** How long a section is held for its long press: long enough to read its hint first, and no shorter than the system's own [longPress]. */
        fun holdMs(longPress: Int = ViewConfiguration.getLongPressTimeout()): Long = max(600L, longPress.toLong())
    }
}
