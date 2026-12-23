package minty.emanata.data

/** What fills the reader around the pages. */
enum class Surround(val key: String) {
    BLACK("black"),
    WHITE("white"),

    /** The theme's surface color. */
    THEME("theme");

    companion object {
        /** The choice stored as [key]; black when unknown. */
        fun of(key: String?): Surround = entries.firstOrNull { it.key == key } ?: BLACK
    }
}
