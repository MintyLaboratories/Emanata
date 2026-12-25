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
}
