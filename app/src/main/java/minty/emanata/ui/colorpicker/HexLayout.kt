package minty.emanata.ui.colorpicker

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Where the picker's hexagons sit, in units of a swatch tile's circumradius. Hexagons are
 * pointy-top; tiles of neighboring swatches touch, and each swatch is drawn a little inside
 * its tile, so a touch in the gap between two swatches still lands in exactly one tile.
 */
class HexLayout(val cells: List<Cell>) {
    enum class Kind { SWATCH, GRAY, CURRENT }

    /**
     * One hexagon: its [color] (unused for [Kind.CURRENT], which shows the picked color),
     * its tile's center and circumradius [size].
     */
    data class Cell(val kind: Kind, val color: Int, val x: Float, val y: Float, val size: Float = 1f) {
        val pickable: Boolean get() = kind != Kind.CURRENT
    }

    val left: Float = cells.minOf { it.x - HALF_WIDTH * it.size }
    val right: Float = cells.maxOf { it.x + HALF_WIDTH * it.size }
    val top: Float = cells.minOf { it.y - it.size }
    val bottom: Float = cells.maxOf { it.y + it.size }
    val width: Float get() = right - left
    val height: Float get() = bottom - top

    /** Index of the pickable cell whose tile holds ([x], [y]), the nearest center on a shared edge; -1 for none. */
    fun hit(x: Float, y: Float): Int {
        var best = -1
        var bestDistance = Float.MAX_VALUE
        for ((i, c) in cells.withIndex()) {
            if (!c.pickable || !contains(c, x, y)) continue
            val d = (x - c.x) * (x - c.x) + (y - c.y) * (y - c.y)
            if (d < bestDistance) {
                best = i
                bestDistance = d
            }
        }
        return best
    }

    /** Index of the first pickable cell of [color], or -1. */
    fun indexOf(color: Int): Int = cells.indexOfFirst { it.pickable && it.color == PickerColors.opaque(color) }

    /** Index of the cell showing the picked color, or -1. */
    val currentIndex: Int get() = cells.indexOfFirst { it.kind == Kind.CURRENT }

    companion object {
        /** Half a pointy-top hexagon's width over its circumradius. */
        val HALF_WIDTH = sqrt(3f) / 2f

        /** Distance between neighboring tile centers in a row. */
        val PITCH = sqrt(3f)

        /** Distance between rows. */
        const val ROW = 1.5f

        /** True when ([x], [y]) lies inside [cell]'s tile, edges included. */
        fun contains(cell: Cell, x: Float, y: Float): Boolean {
            val dx = abs(x - cell.x) / cell.size
            val dy = abs(y - cell.y) / cell.size
            return dx <= HALF_WIDTH + EDGE && dy <= 1f + EDGE - dx / sqrt(3f)
        }

        /** Float slack on tile edges, so a point on a shared edge lies in both tiles. */
        private const val EDGE = 1e-4f

        /**
         * The coarse pane: a honeycomb of [rings] rings around a white center (hue by angle,
         * lighter and paler inward, darker outward), under it [grays] grays from white to black
         * in a zigzag row, and right of them the current color in a larger hexagon.
         */
        fun coarse(rings: Int = RINGS, grays: Int = GRAYS): HexLayout {
            val cells = ArrayList<Cell>()
            for (r in -rings..rings) {
                for (q in -rings..rings) {
                    val ring = maxOf(abs(q), abs(r), abs(q + r))
                    if (ring > rings) continue
                    val x = PITCH * (q + r / 2f)
                    val y = ROW * r
                    cells += Cell(Kind.SWATCH, honeycombColor(x, y, ring, rings), x, y)
                }
            }
            // Gray zigzag: each gray touches the next along a slanted edge.
            val top = ROW * rings + 1f + STRIP_GAP + 1f
            val left = -PITCH * rings
            for (i in 0 until grays) {
                cells += Cell(Kind.GRAY, gray(i, grays), left + i * PITCH / 2f, top + (i % 2) * ROW)
            }
            val right = PITCH * (rings + 0.5f)
            val size = CURRENT_SIZE
            cells += Cell(Kind.CURRENT, 0, right - HALF_WIDTH * size, top + ROW / 2f, size)
            return HexLayout(cells)
        }

        /** [colors] in a zigzag row like the grays, each pickable; empty for none. */
        fun strip(colors: IntArray): HexLayout? {
            if (colors.isEmpty()) return null
            return HexLayout(colors.mapIndexed { i, c -> Cell(Kind.SWATCH, PickerColors.opaque(c), i * PITCH / 2f, (i % 2) * ROW) })
        }

        /** Gray [i] of [count], OKLab lightness evenly from white to black. */
        fun gray(i: Int, count: Int): Int = PickerColors.fromOklch(1f - i / (count - 1f), 0f, 0f)

        /**
         * The swatch at ([x], [y]) on ring [ring] of [rings]: hue by its angle (red at the bottom,
         * violet right, cyan top, yellow-green left), lightness falling and chroma (as a share
         * of what sRGB holds there) rising outward.
         */
        fun honeycombColor(x: Float, y: Float, ring: Int, rings: Int): Int {
            if (ring == 0) return PickerColors.fromOklch(1f, 0f, 0f)
            val t = ring / rings.toFloat()
            val angle = Math.toDegrees(atan2(-y, x).toDouble()).toFloat()
            val hue = ((BOTTOM_HUE + 270f - angle) % 360f + 360f) % 360f
            val lightness = 1f - LIGHTNESS_DROP * t.pow(LIGHTNESS_CURVE)
            val share = minOf(1f, t * VIVID_RATE)
            return PickerColors.fromOklch(lightness, share * PickerColors.maxChroma(lightness, hue), hue)
        }

        /** The default coarse pane, made once. */
        val COARSE: HexLayout by lazy { coarse() }

        const val RINGS = 6
        const val GRAYS = 15

        /** Circumradius of the current color's hexagon, in tiles. */
        const val CURRENT_SIZE = 1.6f

        /** Space between the honeycomb's tiles and the gray row's. */
        const val STRIP_GAP = 0.75f

        /** OKLCh hue at the bottom of the honeycomb (red). */
        private const val BOTTOM_HUE = 29f

        /** Lightness lost from center to edge: the edge ring sits at about 0.42. */
        private const val LIGHTNESS_DROP = 0.58f
        private const val LIGHTNESS_CURVE = 1.25f

        /** Chroma reaches the gamut's edge at 1 / this of the way out. */
        private const val VIVID_RATE = 1.6f
    }
}
