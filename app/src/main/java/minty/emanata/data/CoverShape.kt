package minty.emanata.data

/** The box a book's thumbnail is drawn in: [ratio] is width / height, 0 for the cell's own shape. [key] names it in Settings where it is a ratio. */
enum class CoverShape(val key: String, val ratio: Float) {
    STANDARD("2:3", 2f / 3f),
    MANGA("5:7", 5f / 7f),
    DIGITAL("3:4", 3f / 4f),
    SQUARE("1:1", 1f),

    /** The box in which next to no cover leaves room above or below it. */
    AUTO("cell", 3f / 4f);

    companion object {
        fun of(key: String?): CoverShape = entries.firstOrNull { it.key == key } ?: STANDARD
    }
}
