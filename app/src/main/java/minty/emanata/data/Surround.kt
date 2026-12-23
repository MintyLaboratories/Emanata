package minty.emanata.data

/** What fills the reader around the pages. */
enum class Surround(val key: String) {
    BLACK("black"),
    WHITE("white"),

    /** The theme's background image over its surface color. */
    THEME("theme"),

    /** A gradient between the colors of each paged page's own edges ([minty.emanata.ui.PageSurround]); black in a continuous column. */
    PAGE("page");

    companion object {
        /** The choice stored as [key]; black when unknown. */
        fun of(key: String?): Surround = entries.firstOrNull { it.key == key } ?: BLACK
    }
}
