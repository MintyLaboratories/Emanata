package minty.emanata.data

import minty.emanata.reader.ComicInfo
import minty.emanata.util.Formats

/** What a book or a folder is searched for by, on a search site or in the library. */
object SearchQuery {
    private val YEAR = Regex("\\((?:19|20)\\d\\d\\)")
    // Brackets and braces escaped, in classes too: Android's ICU regex refuses a bare `}`.
    private val BRACKETED = Regex("\\[[^\\]]*\\]|\\{[^\\}]*\\}")
    private val PARENTHESIZED = Regex("\\([^)]*\\)")
    private val SPACES = Regex("\\s+")
    private const val EDGES = " -–—_,;:"

    /** A folder's query: its name as it is. */
    fun ofFolder(name: String): String = name.trim()

    /**
     * A book's query: ComicInfo's Series, then its Number, when it names a series. Else its file
     * name [fileName] without its extension and its tags in square brackets or braces (scanner
     * groups), up to the first year in parentheses left, `(19xx)` or `(20xx)`, which drops the tags
     * after it; without one, or with nothing before it, without its tags in parentheses too.
     * Underscores read as spaces.
     */
    fun ofBook(fileName: String, info: ComicInfo? = null): String {
        val series = info?.series?.trim().orEmpty()
        if (series.isNotEmpty()) return listOf(series, info?.number?.trim().orEmpty()).filter { it.isNotEmpty() }.joinToString(" ")
        val stem = if (Formats.isOpenable(fileName)) fileName.substringBeforeLast('.') else fileName
        val bare = BRACKETED.replace(stem, " ")
        val year = YEAR.find(bare)?.takeIf { tidy(bare.substring(0, it.range.first)).isNotEmpty() }
        val kept = if (year != null) bare.substring(0, year.range.last + 1) else PARENTHESIZED.replace(bare, " ")
        return tidy(kept).ifEmpty { tidy(stem) }
    }

    private fun tidy(text: String): String = text.replace('_', ' ').replace(SPACES, " ").trim { it in EDGES }
}
