package minty.emanata.ui

import minty.emanata.data.DetailDisplay
import minty.emanata.data.ListDensity
import minty.emanata.data.RingOption
import minty.emanata.data.RingOptions
import minty.emanata.data.TabView
import minty.emanata.data.TitleDisplay
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** What the view ring offers per tab, and what each option changes; free of Android types. */
internal object ViewRing {

    /** [tab]'s options, from the top of the ring inward: those [chosen] that apply to it. */
    fun options(tab: String, chosen: RingOptions = RingOptions.DEFAULT): List<RingOption> = chosen.forTab(tab)

    /** What the grid/list button's tap runs in [tab]: [chosen], or Layout where that does not apply. */
    fun tapAction(tab: String, chosen: RingOption): RingOption = if (chosen.appliesTo(tab)) chosen else RingOption.LAYOUT

    /** [view] with larger covers or rows: one column fewer than the [columns] shown (and one row, when set), or the next density up; null at the end. */
    fun larger(view: TabView, columns: Int): TabView? = if (view.grid) grid(view, columns, -1) else density(view, +1)

    /** [view] with smaller covers or rows: one column more than the [columns] shown (and one row, when set), or the next density down; null at the end. */
    fun smaller(view: TabView, columns: Int): TabView? = if (view.grid) grid(view, columns, +1) else density(view, -1)

    /** Columns and set rows stepped together, keeping the grid's shape; null once either would leave 1..[TabView.MAX_CELLS]. */
    private fun grid(view: TabView, columns: Int, step: Int): TabView? {
        val cells = 1..TabView.MAX_CELLS
        val c = columns + step
        val r = if (view.rows > 0) view.rows + step else 0
        if (c !in cells || (view.rows > 0 && r !in cells)) return null
        return view.copy(columns = c, rows = r)
    }

    private fun density(view: TabView, step: Int): TabView? {
        val d = ListDensity.ofStep(view.density.step + step)
        return if (d == view.density) null else view.copy(density = d)
    }

    /** The detail display after [detail], round and round. */
    fun nextDetail(detail: DetailDisplay): DetailDisplay = DetailDisplay.entries[(detail.ordinal + 1) % DetailDisplay.entries.size]

    /** The title display after [title], round and round. */
    fun nextTitle(title: TitleDisplay): TitleDisplay = TitleDisplay.entries[(title.ordinal + 1) % TitleDisplay.entries.size]

    /**
     * [current] and [next] with the words they share said once: leading words kept on the
     * current side only ("Dir. LTR", "RTL"), else trailing words on the next side only ("4",
     * "5 columns"); as they are when they share none, when one only adds words to the other
     * ("1 line", "1 line, middle"), or when nothing but a sign would be left ("Name ↑", "Name ↓").
     */
    fun compact(current: String, next: String): Pair<String, String> {
        val a = current.split(' ')
        val b = next.split(' ')
        fun List<String>.bare() = map { w -> w.trim { !it.isLetterOrDigit() } }
        val (short, long) = listOf(a.bare(), b.bare()).sortedBy { it.size }
        if (long.take(short.size) == short || long.takeLast(short.size) == short) return current to next
        val most = min(a.size, b.size) - 1
        val lead = (0 until most).takeWhile { a[it] == b[it] }.count()
        if (lead > 0) return current to b.drop(lead).joinToString(" ")
        val trail = (0 until most).takeWhile { a[a.size - 1 - it] == b[b.size - 1 - it] }.count()
        if (trail > 0) return a.dropLast(trail).joinToString(" ") to next
        return current to next
    }
}

/** An option's value as the ring says it: [current], and what a tap makes it, [next]; null where only [current] is said. */
internal data class RingValue(val current: String, val next: String?)

/**
 * A value's forms, fullest first: [currents] and [nexts] pair up form by form (the shorter
 * list's last repeating), shared words said once ([ViewRing.compact]); repeats are dropped.
 * With [nexts] null, the currents alone.
 */
internal fun ringForms(currents: List<String>, nexts: List<String>?): List<RingValue> {
    if (nexts == null) return currents.distinct().map { RingValue(it, null) }
    return List(max(currents.size, nexts.size)) {
        val (c, x) = ViewRing.compact(currents[min(it, currents.lastIndex)], nexts[min(it, nexts.lastIndex)])
        RingValue(c, x)
    }.distinct()
}

/** An axis-aligned rectangle; y grows downward. */
internal data class RingBox(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width get() = right - left
    val height get() = bottom - top

    /** How far [x], [y] lies from this; 0 inside. */
    fun distance(x: Float, y: Float): Float = hypot(x - x.coerceIn(left, right), y - y.coerceIn(top, bottom))

    fun within(b: RingBox) = left >= b.left - EPS && top >= b.top - EPS && right <= b.right + EPS && bottom <= b.bottom + EPS

    private companion object {
        const val EPS = 0.01f
    }
}

/**
 * The ring's [count] sections around the hub, between the radii [inner] and [outer]: from
 * straight up to straight toward the screen's inside, to the [left] of the hub or to its
 * right, and [edge] past both ends. The lit section reaches [grow] farther. Icons, gaps and
 * corners are [scale] times their usual size. Points are offsets from the hub's center, y growing
 * downward; angles are in radians, from the inside upward.
 */
internal class RingShape(val count: Int, val left: Boolean, val inner: Float, val outer: Float, edge: Float, val grow: Float = 0f, val scale: Float = 1f) {
    private val side = if (left) -1 else 1
    private val past = asin((edge / outer).toDouble())

    /** The angle a section takes. */
    val span = (PI / 2 + 2 * past) / count

    /** The radius halfway across the ring, where the icons are. */
    val middle = (inner + outer) / 2

    /** The angle of section [i]'s middle; the first is the topmost. */
    fun angle(i: Int): Double = -past + span * (count - 1 - i + 0.5)

    /** The point at [angle] and [radius]. */
    fun point(angle: Double, radius: Float): Pair<Float, Float> = (side * radius * cos(angle)).toFloat() to (-radius * sin(angle)).toFloat()

    /** Section [i]'s middle. */
    fun center(i: Int): Pair<Float, Float> = point(angle(i), middle)

    /** The rectangle around section [i]. */
    fun box(i: Int): RingBox {
        val a0 = angle(i) - span / 2
        val a1 = angle(i) + span / 2
        val points = listOf(a0, a1, 0.0.coerceIn(a0, a1), (PI / 2).coerceIn(a0, a1)).flatMap { listOf(point(it, inner), point(it, outer)) }
        return RingBox(points.minOf { it.first }, points.minOf { it.second }, points.maxOf { it.first }, points.maxOf { it.second })
    }

    /** How far the direction [dx], [dy] is from section [i]'s middle. */
    private fun apart(i: Int, dx: Float, dy: Float): Double {
        val d = abs(atan2(-dy.toDouble(), side * dx.toDouble()) - angle(i)) % (2 * PI)
        return min(d, 2 * PI - d)
    }

    /** The section nearest to the direction [dx], [dy], at any distance; [held] keeps it up to [SLIP] past its border. */
    fun nearest(dx: Float, dy: Float, held: Int = -1): Int {
        if (held in 0 until count && apart(held, dx, dy) <= span / 2 + SLIP) return held
        return (0 until count).minByOrNull { apart(it, dx, dy) } ?: -1
    }

    /** The section at [dx], [dy], or -1 off the ring; [held] keeps it up to [SLIP] past its border. */
    fun at(dx: Float, dy: Float, held: Int = -1): Int {
        if (hypot(dx, dy) !in inner..outer + grow) return -1
        val i = nearest(dx, dy, held)
        return if (i >= 0 && apart(i, dx, dy) <= span / 2 + if (i == held) SLIP else 1e-6) i else -1
    }

    companion object {
        /** How far past its border a section keeps the finger: 2°, so that a finger on the border does not flicker between two. */
        val SLIP = Math.toRadians(2.0)
    }
}

/**
 * The hint's one place within [room], as [box] at its tallest: [above] the ring it grows
 * upward, beside it downward. Keeps [clear] of a dragged finger by moving on ahead of it, up
 * or sideways, as far as [room] goes. Offsets from the hub's center.
 */
internal class RingHintPlace(val above: Boolean, val box: RingBox, private val room: RingBox, private val clear: Float) {

    /** Where a hint [height] tall shows. */
    fun shown(height: Float): RingBox =
        if (above) box.copy(top = box.bottom - height) else box.copy(bottom = box.top + height)

    /** How far a hint [height] tall moves up for a finger at [dx], [dy]; 0 or less. */
    fun up(dx: Float, dy: Float, height: Float): Float {
        val b = shown(height)
        if (!above || dx <= b.left - clear || dx >= b.right + clear) return 0f
        return max(min(0f, room.top - b.top), min(0f, dy - clear - b.bottom))
    }

    /** How far a hint [height] tall beside the ring moves sideways, away from the hub, for a finger at [dx], [dy]. */
    fun aside(dx: Float, dy: Float, height: Float): Float {
        val b = shown(height)
        if (above || dy <= b.top - clear || dy >= b.bottom + clear) return 0f
        return if (b.right <= 0f) max(min(0f, room.left - b.left), min(0f, dx - clear - b.right))
        else min(max(0f, room.right - b.right), max(0f, dx + clear - b.left))
    }
}

/** How a hint shows its words: whole on the usual lines, whole on more of them, or cut with "…"; its option's name on [title] lines at most, the value on [value]. */
internal enum class RingWords(val title: Int, val value: Int) { WHOLE(1, 2), MORE_LINES(2, 3), CUT(1, 2) }

/** Where everything goes once the ring opens: its [shape] and the [hint], whose value is [text] tall and whose words are set [wide] pixels wide. */
internal class RingPlan(val shape: RingShape, val hint: RingHintPlace, val text: Float, val wide: Float) {

    companion object {
        /** The ring's radii at its usual size, and how much farther the lit section reaches. */
        const val INNER_DP = 82f
        const val OUTER_DP = 164f
        const val LIT_DP = 5f

        /** The ring is larger than usual in a window whose smaller side is longer than [ROOMY_DP], by as much, up to [MOST] times. */
        const val ROOMY_DP = 600f
        const val MOST = 1.5f

        /** How far the ring runs past straight up and straight to the side, at any size: the button is no farther from the window's edge. */
        const val EDGE_DP = 34f

        /** From the ring to the hint, at the usual size. */
        const val GAP_DP = 14f

        /** From a dragged finger's center to the hint: as far as from an icon to the hint above the ring at its usual size. */
        const val CLEAR_DP = OUTER_DP + GAP_DP - (INNER_DP + OUTER_DP) / 2

        /** The hint's least height, its room for the icon before the words, after them, and above and below them together. */
        const val HINT_DP = 56f
        const val HINT_ICON_DP = 57f
        const val HINT_END_DP = 20f
        const val HINT_PAD_DP = 16f

        /** The widest a hint gets with its value at [TEXT_DP], wider with larger text. */
        const val HINT_MAX_DP = 320f

        /** The value's text size at the usual font size: the least it shrinks to. */
        const val TEXT_DP = 16f

        /** The text's and the ring's steps when they shrink, as shares, and how often the ring takes one. */
        private const val STEP = 0.05f
        private const val RING_STEPS = 10

        /** How many times its usual size the ring may be in a window whose smaller side is [side] dp. */
        fun most(side: Float): Float = (side / ROOMY_DP).coerceIn(1f, MOST)

        /** The inner radius, in dp, of a ring [share] times its usual size: a larger one starts only half as much farther out, to stay near the hub. */
        fun inner(share: Float): Float = INNER_DP * if (share > 1f) (1f + share) / 2 else share

        /** The text sizes to try, from [text] down to [least], each a [STEP] of [text] smaller. */
        fun sizes(text: Float, least: Float): List<Float> =
            generateSequence(0) { it + 1 }.map { text * (1 - STEP * it) }.takeWhile { it > least }.toList() + min(text, least)

        /**
         * Lays out [count] sections around a hub that has [room] around it, [dp] pixels to the
         * dp, and the hint above the ring at the hand's edge or, in a window too low for that,
         * beside it, level with its top. [measure] gives the width and height all hints' words
         * need at a text size, no wider than a width, or null where they do not fit. The ring is
         * as large as leaves the hint its room, up to [most] times its usual size. Where the
         * usual size leaves too little, the text shrinks first, down to [least]; then the ring,
         * down to half; then the words take more lines; at last they are cut.
         */
        fun of(
            count: Int, left: Boolean, room: RingBox, dp: Float, text: Float, least: Float, most: Float = 1f,
            measure: (size: Float, max: Float, words: RingWords) -> Pair<Float, Float>?
        ): RingPlan {
            val sides = (HINT_ICON_DP + HINT_END_DP) * dp
            val seen = HashMap<Triple<Float, Float, RingWords>, Pair<Float, Float>?>()
            val reach = if (left) -room.left else room.right
            val edge = minOf(EDGE_DP * dp, if (left) room.right else -room.left, room.bottom).coerceAtLeast(0f)
            fun shape(share: Float) = max(1f, share).let { RingShape(count, left, inner(share) * dp, OUTER_DP * dp * share, edge, LIT_DP * dp * it, it) }
            fun fits(shape: RingShape) = shape.outer + shape.grow <= min(-room.top, reach)
            fun place(above: Boolean, box: RingBox) = RingHintPlace(above, box, room, CLEAR_DP * dp)

            /** The words' width and the hint's height with them at [size], the hint no wider than [wide]; null where they do not fit. */
            fun hint(size: Float, wide: Float, words: RingWords): Pair<Float, Float>? {
                val max = min(HINT_MAX_DP * max(text / TEXT_DP, dp), wide) - sides
                if (max <= 0f) return null
                val (w, h) = seen.getOrPut(Triple(size, max, words)) { measure(size, max, words) } ?: return null
                return w to max(HINT_DP * dp, h + HINT_PAD_DP * dp)
            }

            fun plan(shape: RingShape, words: RingWords, sizes: List<Float>): RingPlan? {
                val out = shape.outer + GAP_DP * dp * shape.scale
                for (size in sizes) {
                    if (out + HINT_DP * dp <= -room.top) hint(size, room.width, words)?.let { (w, h) ->
                        if (out + h <= -room.top) {
                            val x = if (left) room.right - w - sides else room.left
                            return RingPlan(shape, place(true, RingBox(x, -out - h, x + w + sides, -out)), size, w)
                        }
                    }
                    hint(size, reach - out, words)?.let { (w, h) ->
                        if (shape.outer <= -room.top && h - shape.outer <= min(edge, room.bottom)) {
                            val x = if (left) -out - w - sides else out
                            return RingPlan(shape, place(false, RingBox(x, -shape.outer, x + w + sides, h - shape.outer)), size, w)
                        }
                    }
                }
                return null
            }

            val sizes = sizes(text, least)
            val larger = generateSequence(0) { it + 1 }.map { most - STEP * it }.takeWhile { it > 1f }.map(::shape).filter(::fits)
            for (shape in larger) plan(shape, RingWords.WHOLE, sizes.take(1))?.let { return it }
            val shapes = (0..RING_STEPS).map { shape(1 - STEP * it) }.filterIndexed { i, shape -> i == RING_STEPS || fits(shape) }
            for (words in listOf(RingWords.WHOLE, RingWords.MORE_LINES)) for (shape in shapes) plan(shape, words, sizes)?.let { return it }
            // Nowhere clear of the ring: as high as the window lets it.
            val shape = shapes.last()
            val size = min(text, least)
            val (w, h) = hint(size, room.width, RingWords.CUT) ?: (max(0f, room.width - sides) to HINT_DP * dp)
            val x = if (left) room.right - w - sides else room.left
            val y = max(room.top, -shape.outer - GAP_DP * dp - h)
            return RingPlan(shape, place(true, RingBox(x, y, x + w + sides, y + h)), size, w)
        }
    }
}

/**
 * A finger still down after the long press that opened the ring, given as offsets from the
 * hub's center (y grows downward), starting at [x0], [y0]. It stays a tap (the ring stays
 * open on lifting) while it keeps within [slop] of that start or within the hub's [hub]
 * radius; once past both it drags for good, and then picks the section of [shape] it points
 * at, at any distance beyond the hub; back on the hub it picks none.
 */
internal class RingGesture(
    private val shape: RingShape,
    private val hub: Float,
    private val slop: Float,
    private val x0: Float,
    private val y0: Float
) {
    var dragging = false
        private set

    /** The index of the picked section, or -1. */
    var picked = -1
        private set

    /** Follows the finger to [dx], [dy]; true when [picked] changed. */
    fun move(dx: Float, dy: Float): Boolean {
        val out = hypot(dx, dy) > hub
        if (!dragging && (!out || hypot(dx - x0, dy - y0) <= slop)) return false
        dragging = true
        val p = if (out) shape.nearest(dx, dy, picked) else -1
        if (p == picked) return false
        picked = p
        return true
    }
}
