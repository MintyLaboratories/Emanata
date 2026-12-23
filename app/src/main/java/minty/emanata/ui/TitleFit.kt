package minty.emanata.ui

/** The size and lines at which a toolbar shows its title whole, free of Android types. */
internal object TitleFit {
    /** How far one line shrinks before the title takes two, and how far any title shrinks at normal text size. */
    const val LEAST = 0.8f
    private const val STEP = 0.05f

    data class Fit(val scale: Float, val lines: Int)

    /**
     * The fit of a title in [width] by [height]: on one line while it shrinks little, else on two
     * when [two] are allowed, at the largest size showing it whole, down to [LEAST] of the size it
     * has at normal text ([textScale] times smaller); smaller still it is cut with "…".
     * [lineWidth] is the title's width on one line at full size, [lineHeight] a line's height;
     * [wraps] tells whether the title at a scale shows whole on two lines.
     */
    fun pick(lineWidth: Float, lineHeight: Float, width: Int, height: Int, textScale: Float, two: Boolean, wraps: (Float) -> Boolean): Fit {
        val least = LEAST / textScale
        val lines = if (two) 2 else 1
        steps(1f, if (two) LEAST else least).firstOrNull { lineWidth * it <= width && lineHeight * it <= height }?.let { return Fit(it, 1) }
        val tall = steps(if (two) LEAST else 1f, least).filter { lines * lineHeight * it <= height }
        return Fit(tall.firstOrNull { two && wraps(it) } ?: (if (two) tall.lastOrNull() else tall.firstOrNull()) ?: least, lines)
    }

    /** From [from] down to [to] by [STEP], [to] included. */
    private fun steps(from: Float, to: Float): List<Float> =
        generateSequence(0) { it + 1 }.map { from - it * STEP }.takeWhile { it > to + STEP / 4 }.toList() + to
}
