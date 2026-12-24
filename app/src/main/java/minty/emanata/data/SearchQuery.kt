package minty.emanata.data

import minty.emanata.reader.ComicInfo
import minty.emanata.reader.Spreads
import minty.emanata.util.Formats

/** What a book or a folder is searched for by, on a search site or in the library. */
object SearchQuery {
    private val YEAR = Regex("\\((?:19|20)\\d\\d\\)")
    // Brackets and braces escaped, in classes too: Android's ICU regex refuses a bare `}`.
    private val BRACKETED = Regex("\\[[^\\]]*\\]|\\{[^\\}]*\\}")
    private val PARENTHESIZED = Regex("\\([^)]*\\)")
    private val SPACES = Regex("\\s+")
    private const val EDGES = " -–—_,;:"

    /** Tags in parentheses at the end. */
    private val END_TAGS = Regex("(?:\\s*\\([^)]*\\))+\\s*$")

    /** What marks the number after it as an issue, chapter or volume: `#`, `v` or `c` right before it, or a word for one. */
    private val MARKER = Regex(
        "(?:(?<![\\p{L}\\p{N}.])(?:[vc]\\.?|(?:vols?|volumes?|chs?|chaps?|chapters?|eps?|episodes?|issues?|tomes?|tomos?|band|bd)\\.?\\s*#?\\s*)|#\\s*)$",
        RegexOption.IGNORE_CASE
    )

    /** An ending whose number belongs to the title: "No. 6", "Part 2", "3 of 4", "Zorp & 7". */
    private val BINDS = Regex(
        "(?:[+&=/×*№]|n[°º]|(?<![\\p{L}\\p{N}])(?:nos?|nr|num|numbers?|parts?|pts?|parte|partie|teil|books?|bks?|act|seasons?|of|the|and|to|in|at|for|vs|plus|minus))\\.?\\s*$",
        RegexOption.IGNORE_CASE
    )

    /** From here on an unmarked number is a year or part of the title. */
    private const val FIRST_YEAR = 1900L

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

    /** A book's query for [site]: [ofBook], or [seriesOfBook] where only series are listed. */
    fun forSite(site: SearchSite, fileName: String, info: ComicInfo? = null): String =
        if (site.seriesOnly) seriesOfBook(fileName, info) else ofBook(fileName, info)

    /**
     * A book's query without its number: ComicInfo's Series alone when it names one, else
     * [ofBook]'s without the tags in parentheses at its end (its year) and [withoutNumber].
     */
    fun seriesOfBook(fileName: String, info: ComicInfo? = null): String {
        val series = info?.series?.trim().orEmpty()
        if (series.isNotEmpty()) return series
        val query = ofBook(fileName)
        val title = tidy(END_TAGS.replace(query, ""))
        return if (title.isEmpty()) query else withoutNumber(title)
    }

    /**
     * [title] without the issue, chapter or volume number at its end, and without those before
     * it that are marked ([MARKER]): "Zorp v02 013" is "Zorp", "Zorp 007 013" is "Zorp 007".
     * Numbers likely part of the title stay ([cut]).
     */
    internal fun withoutNumber(title: String): String {
        var left = cut(title, markedOnly = false) ?: return title
        while (true) left = cut(left, markedOnly = true) ?: return left
    }

    /**
     * [title] without the number it ends with, or null when that stays; [markedOnly] takes only
     * one that is marked. A rising range ("1-6", spaced: [spacedRange]) goes whole, and so does a
     * decimal of one digit other than 0 ("12.5"). These stay:
     * - a number with nothing but digits before it, or right after a letter or symbol ("Zorp-9");
     * - one with a letter after it ("3D"), unless marked or zero padded ("003b");
     * - a year or larger, unless marked;
     * - one that the words before it lead up to ([BINDS]).
     */
    private fun cut(title: String, markedOnly: Boolean): String? {
        val numbers = Spreads.tokens(title)
        val last = numbers.lastOrNull()?.takeIf { it.endAll == title.length } ?: return null
        val before = numbers.getOrNull(numbers.size - 2)
        val between = before?.let { title.substring(it.endAll, last.start) }.orEmpty()
        val first = when {
            before == null -> last
            between == "." && before.suffix.isEmpty() -> {
                if (last.end - last.start != 1 || last.value == 0L || last.suffix.isNotEmpty()) return null
                before
            }
            !Spreads.joined(title.replace('–', '-'), before, last) -> last
            between.none { it.isWhitespace() } -> {
                if (before.value >= last.value) return null
                before
            }
            before.value < last.value && spacedRange(title, before, last) -> before
            else -> last
        }
        if (first.value < 0 || last.value < 0) return null
        val mark = MARKER.find(title.substring(0, first.start))
        val padded = padded(title, first)
        if (mark == null && (markedOnly || last.suffix.isNotEmpty() && !padded)) return null
        if (mark == null && maxOf(first.value, last.value) >= FIRST_YEAR) return null
        val head = title.substring(0, mark?.range?.first ?: first.start)
        if (mark == null && !(head.endsWith(' ') || padded && head.endsWith('-'))) return null
        if (BINDS.containsMatchIn(head)) return null
        return tidy(head).takeIf { left -> left.any { it.isLetter() } }
    }

    /**
     * True when the numbers [a] and [b] of [title], with spaces between them, are a range and not
     * a title's number and the book's: [a] is marked, is 0 or 1 (a title's starts at 2), or both
     * are zero padded alike. "Zorp 1 - 6" and "Zorp 001 - 006" are, "Zorp 2 - 13" is not.
     */
    private fun spacedRange(title: String, a: Spreads.Token, b: Spreads.Token): Boolean {
        val head = title.substring(0, a.start)
        if (MARKER.containsMatchIn(head)) return true
        if (!head.endsWith(' ') || BINDS.containsMatchIn(head)) return false
        val longer = (b.end - b.start) - (a.end - a.start)
        return a.value in 0..1 || padded(title, a) && (longer == 0 || longer > 0 && !padded(title, b))
    }

    private fun padded(title: String, number: Spreads.Token): Boolean = title[number.start] == '0' && number.end - number.start > 1

    private fun tidy(text: String): String = text.replace('_', ' ').replace(SPACES, " ").trim { it in EDGES }
}
