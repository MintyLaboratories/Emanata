package minty.emanata.ui

import minty.emanata.data.CoverShape
import minty.emanata.data.ListDensity
import kotlin.math.roundToInt

/** Sizes of cover boxes in grid cells and list rows, free of Android types. */
object CoverGeometry {

    /** Shape of a list row's thumbnail slot, and of its box with [CoverShape.AUTO]: today's 54 x 72 dp. */
    const val LIST_SLOT_RATIO = 3f / 4f

    /**
     * The largest box of [ratio] (width / height) inside [width] x [height], as
     * `[width, height]`; the whole space when [ratio] is 0.
     */
    fun box(width: Int, height: Int, ratio: Float): IntArray {
        if (ratio <= 0f || width <= 0 || height <= 0) return intArrayOf(width.coerceAtLeast(0), height.coerceAtLeast(0))
        return if (width <= height * ratio) {
            intArrayOf(width, (width / ratio).roundToInt().coerceIn(1, height))
        } else {
            intArrayOf((height * ratio).roundToInt().coerceIn(1, width), height)
        }
    }

    /** Height of a grid cover area [width] wide whose height is free: the shape's, or [cellHeight] for the cell's shape. */
    fun freeHeight(width: Int, ratio: Float, cellHeight: Int): Int =
        if (ratio <= 0f) cellHeight else (width / ratio).roundToInt()

    /** The most of the window's width a list row's thumbnail takes, so that its title keeps room. */
    private const val LIST_SHARE = 0.5f

    /** Height of a list row's thumbnail, in dp, where the window is wide enough ([listBoxDp]). */
    fun listHeightDp(density: ListDensity): Int = when (density) {
        ListDensity.TINY -> 36
        ListDensity.COMPACT -> 48
        ListDensity.NORMAL -> 72
        ListDensity.LARGE -> 120
        ListDensity.EXTRA_LARGE -> 176
        ListDensity.HUGE -> 240
    }

    /** `[width, height]` of a list row's thumbnail in a window [windowDp] wide, in dp; one too wide shrinks in its shape. */
    fun listBoxDp(density: ListDensity, shape: CoverShape, windowDp: Int): IntArray {
        val ratio = if (shape == CoverShape.AUTO) LIST_SLOT_RATIO else shape.ratio
        val width = minOf(listHeightDp(density) * ratio, windowDp * LIST_SHARE)
        return intArrayOf(width.roundToInt(), (width / ratio).roundToInt())
    }
}
