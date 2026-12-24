package minty.emanata.data

import java.text.Normalizer
import java.util.Locale

/**
 * How well a file or folder name matches the library's search, best first:
 * 1. [LITERAL]: the query, trimmed, is in the name as typed (case ignored);
 * 2. [ADJACENT]: normalized ([normalize]), the query's words are in the name side by side, in order;
 * 3. [ORDERED]: its words are in the name in order, other text between;
 * 4. [ANY_ORDER]: its words are all in the name, in any order.
 *
 * A word is found anywhere in the normalized name, inside a longer word too ("tale" in "Tales",
 * "01" in "v01", "zorp tales" in "ZorpTales"), and two words never share the same letters in
 * ranks 2 and 3. A query of punctuation alone has no words: only rank 1 can match it.
 */
object NameMatch {
    const val NONE = 0
    const val LITERAL = 1
    const val ADJACENT = 2
    const val ORDERED = 3
    const val ANY_ORDER = 4

    /** A search as typed, read once for every name it is matched against. */
    class Query(text: String) {
        val literal: String = text.trim()

        /** The normalized words, in order. */
        val words: List<String> = normalize(literal).split(' ').filter { it.isNotEmpty() }

        /** The words joined by single spaces, as they appear side by side in a normalized name. */
        val phrase: String = words.joinToString(" ")
    }

    /** How well [name] matches [query]: [LITERAL] to [ANY_ORDER], or [NONE]. [normalized] is [normalize] of [name], kept by callers matching often. */
    fun rank(query: Query, name: String, normalized: String = normalize(name)): Int {
        if (query.literal.isEmpty()) return NONE
        if (name.contains(query.literal, ignoreCase = true)) return LITERAL
        val words = query.words
        if (words.isEmpty()) return NONE
        if (normalized.contains(query.phrase)) return ADJACENT
        var from = 0
        for (w in words) {
            val at = normalized.indexOf(w, from)
            if (at < 0) return if (words.all { normalized.contains(it) }) ANY_ORDER else NONE
            from = at + w.length
        }
        return ORDERED
    }

    /**
     * The best [limit] of [ranked] (item, rank) pairs: by rank, in their given order within a rank,
     * [NONE] left out. Reads until [ranked] ends or [limit] are [LITERAL], none better then being possible.
     */
    fun <T> best(ranked: Sequence<Pair<T, Int>>, limit: Int): List<T> {
        if (limit <= 0) return emptyList()
        val byRank = Array(ANY_ORDER + 1) { ArrayList<T>() }
        var kept = 0
        for ((item, rank) in ranked) {
            if (rank == NONE) continue
            if (kept == limit) {
                val worst = (ANY_ORDER downTo LITERAL).first { byRank[it].isNotEmpty() }
                if (rank >= worst) continue
                byRank[worst].removeAt(byRank[worst].lastIndex)
                kept--
            }
            byRank[rank] += item
            kept++
            if (byRank[LITERAL].size == limit) break
        }
        return byRank.flatMap { it }
    }

    /** Straight, curly and look-alike ones. */
    const val APOSTROPHES = "'‘’ʼ`´＇"

    /** Letters with no decomposition, each to the plain ones it reads as. */
    private val PLAIN = mapOf(
        'ø' to "o", 'Ø' to "o", 'đ' to "d", 'Đ' to "d", 'ł' to "l", 'Ł' to "l", 'æ' to "ae", 'Æ' to "ae", 'œ' to "oe", 'Œ' to "oe",
        'ґ' to "г", 'Ґ' to "г"
    )

    /** What [c] reads as without its strokes and joins (`ł` as `l`), where decomposing it does not tell; null for any other. */
    fun plain(c: Char): String? = PLAIN[c]

    /**
     * [text] for matching: compatibility forms unfolded (full width, ligatures), combining
     * diacritics (U+0300-036F) dropped in any script (`é` as `e`, `й` as `и`, Greek tonos), stroked
     * and joined letters made [plain], case folded (`ß` as `ss`), apostrophes dropped, every run
     * of other characters that are not letters, digits or marks (`_`, punctuation, symbols,
     * spaces) as one space, no space at either end. Other marks stay (Japanese voicing marks).
     */
    fun normalize(text: String): String {
        if (text.all { it < '\u0080' }) return ascii(text)
        val unfolded = Normalizer.normalize(text.filterNot { it in APOSTROPHES }, Normalizer.Form.NFKD)
        val out = StringBuilder(unfolded.length)
        var i = 0
        while (i < unfolded.length) {
            val cp = unfolded.codePointAt(i)
            i += Character.charCount(cp)
            when {
                cp in 0x300..0x36F || cp == '\''.code -> {}
                Character.isLetterOrDigit(cp) || isMark(cp) -> {
                    val plain = if (cp < 0x10000) plain(cp.toChar()) else null
                    if (plain != null) out.append(plain) else out.appendCodePoint(cp)
                }
                out.isNotEmpty() && out[out.length - 1] != ' ' -> out.append(' ')
            }
        }
        val folded = out.toString().trimEnd().uppercase(Locale.ROOT).lowercase(Locale.ROOT)
        return Normalizer.normalize(folded, Normalizer.Form.NFC)
    }

    private fun ascii(text: String): String {
        val out = StringBuilder(text.length)
        for (c in text) {
            when {
                c in 'a'..'z' || c in '0'..'9' -> out.append(c)
                c in 'A'..'Z' -> out.append(c + ('a' - 'A'))
                c == '\'' || c == '`' -> {}
                out.isNotEmpty() && out[out.length - 1] != ' ' -> out.append(' ')
            }
        }
        return out.trimEnd().toString()
    }

    private fun isMark(cp: Int): Boolean = when (Character.getType(cp)) {
        Character.NON_SPACING_MARK.toInt(), Character.COMBINING_SPACING_MARK.toInt(), Character.ENCLOSING_MARK.toInt() -> true
        else -> false
    }
}
