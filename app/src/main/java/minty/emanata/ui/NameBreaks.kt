package minty.emanata.ui

/** Where a file name wider than its line may break, free of Android types. */
internal object NameBreaks {
    /** Lets a line break, and shows nothing. */
    const val BREAK = '\u200B'

    /**
     * [name] with a [BREAK] at each good place in the words [measure] finds wider than [width]:
     * after `_ - + , & )`, before the extension's dot, between a small letter and a capital, and
     * between a letter and a number. Words that fit stay whole.
     */
    fun mark(name: String, width: Float, measure: (String) -> Float): String =
        name.split(' ').joinToString(" ") { word -> if (measure(word) <= width) word else mark(word) }

    private fun mark(word: String): String = buildString {
        val dot = word.lastIndexOf('.')
        for (i in word.indices) {
            if (i > 0 && (i == dot || breaks(word[i - 1], word[i]))) append(BREAK)
            append(word[i])
        }
    }

    /** [name] with its first line ending at [end]: after a hyphen where that cuts a word and the hyphen [fits] the line. */
    fun spellOut(name: String, end: Int, fits: (String) -> Boolean): String {
        if (end !in 1 until name.length) return name
        val line = name.substring(0, end)
        val rest = name.substring(end)
        return when {
            !line.last().isLetter() || !rest.first().isLetter() -> line.trimEnd() + "\n" + rest
            fits("$line-") -> "$line-\n$rest"
            else -> "$line\n$rest"
        }
    }

    private fun breaks(before: Char, after: Char): Boolean =
        before in "_-+,&)" || (before.isLowerCase() && after.isUpperCase()) || (before.isLetter() && after.isDigit())
}
