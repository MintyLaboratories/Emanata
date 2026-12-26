package minty.emanata.ui

/** Library grid geometry, kept free of Android types so it can be unit-tested. */
object GridSizing {

    /** Width per column when the column count is automatic. */
    const val AUTO_COLUMN_DP = 120f

    /** Columns for the [setting] (0 = auto: one per [AUTO_COLUMN_DP] of [widthDp], wider for text [textScale] times larger, 2..6). */
    fun columns(setting: Int, widthDp: Float, textScale: Float = 1f): Int {
        if (setting > 0) return setting
        return (widthDp / (AUTO_COLUMN_DP * textScale)).toInt().coerceIn(2, 6)
    }

    /**
     * By how many px rows [natural] px high are to grow, or below 0 to shrink, the least at which no
     * row's texts reach the span from [from] to [to] below the list's top before any scrolling: where the
     * floating button lies. Texts start [high] px above a row's end and end [low] px above it. 0 when
     * they are clear already, or no change up to [MAX_CHANGE] of the height clears them. [above]: what
     * lies above a row without the rows before it, headers and padding.
     */
    fun clearing(natural: Int, high: Int, low: Int, from: Int, to: Int, above: (Int) -> Int): Int {
        if (natural <= 0 || high <= low || to <= from) return 0
        fun clear(height: Int): Boolean {
            var row = 0
            while (true) {
                val end = above(row) + (row + 1) * height
                if (end - high >= to) return true
                if (end - low > from) return false
                row++
            }
        }
        val most = (natural * MAX_CHANGE).toInt()
        return (0..most).firstNotNullOfOrNull { d -> if (clear(natural - d)) -d else d.takeIf { clear(natural + d) } } ?: 0
    }

    /**
     * How many section headers lie above the end of the grid's row [row], from 0, where sections of
     * [sectionItems] cells each (0 when collapsed) stand in [columns] columns.
     */
    fun headersAbove(row: Int, sectionItems: List<Int>, columns: Int): Int {
        var rows = 0
        var headers = 0
        for (items in sectionItems) {
            if (rows > row) break
            headers++
            rows += (items + columns - 1) / columns
        }
        return headers
    }

    /** The most of its height a row grows or shrinks to keep its texts clear of the floating button. */
    private const val MAX_CHANGE = 1 / 3f
}
