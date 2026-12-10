package minty.emanata.reader

/**
 * Where tapping the page turns it. Each layout has a turn zone at both ends of one axis,
 * each [MIN_WIDTH] to [MAX_WIDTH] percent of it wide: the first goes one way, the last the
 * other, and the rest between them toggles the UI. [DISABLED] has no turn zones.
 */
enum class TapZones(val value: String) {
    DISABLED("disabled"),
    LEFT_RIGHT("left_right"),
    RIGHT_LEFT("right_left"),
    TOP_BOTTOM("top_bottom"),
    BOTTOM_TOP("bottom_top");

    enum class Action { PREVIOUS, NEXT, MENU }

    /**
     * What a tap at ([x], [y]), as fractions of the view's width and height, does, with
     * turn zones [widthPercent] percent of the axis wide ([widthOf]). With [mirror] a
     * right-to-left ([rtl]) book swaps the left and right zones; top and bottom zones never swap.
     */
    fun action(x: Float, y: Float, rtl: Boolean, mirror: Boolean, widthPercent: Int = DEFAULT_WIDTH): Action {
        val along = when (this) {
            DISABLED -> return Action.MENU
            LEFT_RIGHT, RIGHT_LEFT -> x
            TOP_BOTTOM, BOTTOM_TOP -> y
        }
        val width = widthOf(widthPercent)
        val first = when {
            along < width -> true
            along > 1f - width -> false
            else -> return Action.MENU
        }
        var firstIsPrevious = this == LEFT_RIGHT || this == TOP_BOTTOM
        if (rtl && mirror && (this == LEFT_RIGHT || this == RIGHT_LEFT)) firstIsPrevious = !firstIsPrevious
        return if (first == firstIsPrevious) Action.PREVIOUS else Action.NEXT
    }

    companion object {
        val DEFAULT = LEFT_RIGHT

        /** Turn zone widths, in percent of the axis they split. */
        const val MIN_WIDTH = 5
        const val MAX_WIDTH = 33
        const val DEFAULT_WIDTH = 15

        /** [percent] clamped to [MIN_WIDTH]..[MAX_WIDTH]. */
        fun clampWidth(percent: Int): Int = percent.coerceIn(MIN_WIDTH, MAX_WIDTH)

        /** A turn zone's width of [percent], clamped, as a fraction of its axis. */
        fun widthOf(percent: Int): Float = clampWidth(percent) / 100f

        fun of(value: String?): TapZones = entries.firstOrNull { it.value == value } ?: DEFAULT

        /**
         * The zones a book uses with the [stored] setting: for a book that reads
         * [topToBottom], top / bottom, the natural ones, in place of the default left /
         * right; else the setting's.
         */
        fun forBook(stored: String?, topToBottom: Boolean): TapZones {
            val zones = of(stored)
            return if (topToBottom && zones == DEFAULT) TOP_BOTTOM else zones
        }
    }
}
