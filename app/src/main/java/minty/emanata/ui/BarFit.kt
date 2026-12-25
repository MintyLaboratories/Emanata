package minty.emanata.ui

/** The selection bar's buttons in a window, free of Android types. */
internal object BarFit {
    /** The least a name shrinks to, as a share of its size at normal text. */
    private const val LEAST = 0.8f

    /** Each button's width, and its name's size as a share of the styled one; 0 leaves the names out. */
    data class Fit(val width: Int, val scale: Float)

    /**
     * Equal buttons, [count] of them in [room]: [styled] wide, or as wide as the widest name
     * ([name] wide at full size, [gap] around it) needs while there is room. Names shrink
     * together to fit, down to [LEAST] of their size at normal text ([textScale] times smaller).
     */
    fun of(count: Int, room: Int, styled: Int, name: Float, gap: Int, textScale: Float): Fit {
        val width = maxOf(styled, kotlin.math.ceil(name).toInt() + gap).coerceAtMost(room / count)
        val scale = ((width - gap) / name).coerceAtMost(1f)
        return Fit(width, if (scale < LEAST / textScale) 0f else scale)
    }

    /** How wide [name] runs on two lines, broken at the best of [breaks]; on one where it has none. [measure] is a text's width. */
    fun twoLines(name: String, breaks: List<Int>, measure: (String) -> Float): Float =
        breaks.minOfOrNull { maxOf(measure(name.take(it).trimEnd()), measure(name.drop(it))) } ?: measure(name)
}
