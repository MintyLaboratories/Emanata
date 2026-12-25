package minty.emanata.ui

import minty.emanata.data.CoverShape
import minty.emanata.data.ListDensity
import kotlin.math.roundToInt

/** Sizes of cover boxes in list rows, free of Android types. */
object CoverGeometry {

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
        val width = minOf(listHeightDp(density) * shape.ratio, windowDp * LIST_SHARE)
        return intArrayOf(width.roundToInt(), (width / shape.ratio).roundToInt())
    }
}
