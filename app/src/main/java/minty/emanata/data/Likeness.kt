package minty.emanata.data

import minty.emanata.reader.ComicInfo
import minty.emanata.util.Hashes
import java.text.Normalizer
import java.util.Locale

/**
 * What tells a re-encoded copy of a book from another book, when its Book ID differs:
 * [strong] when its ComicInfo identifies the book (series and number, or a title), from
 * that ComicInfo without what Emanata writes into it (`<Pages>`, whose per-page sizes
 * change on re-encode, `PageCount`, a tagger's that may be stale, and `Manga`) plus the
 * page count of the book itself; else weak, from the page names without extensions, the
 * page count and the book's file name without extension. [stems] are the page names as
 * compared, so data kept by page can follow its page into the copy ([moves]).
 */
data class Likeness(val strong: Boolean, val print: String, val stems: List<String>) {

    companion object {
        /** Fields Emanata writes, left out of a likeness: the same book before and after has others. */
        private val WRITTEN = setOf("pages", "pagecount", "manga")

        /**
         * The likeness of a book of pages [pageNames] (stored names, null where unnamed),
         * with [info] its ComicInfo (null when it has none), [converted] the fields a rebuild
         * would add to it where it has none (ComicBookInfo in its comment) and [fileName] its file name.
         */
        fun of(info: ComicInfo?, pageNames: List<String?>, fileName: String, converted: List<Pair<String, String>> = emptyList()): Likeness {
            val stems = pageNames.map { stemOf(it.orEmpty().substringAfterLast('/').substringAfterLast('\\')) }
            val own = info?.fields.orEmpty()
            val all = own + converted.filter { (name, value) -> value.isNotBlank() && own.none { it.first.equals(name, ignoreCase = true) } }
            val strong = identifies(all)
            val text = if (strong) {
                val fields = all
                    .filterNot { it.first.lowercase(Locale.ROOT) in WRITTEN }
                    .map { (name, value) -> name.lowercase(Locale.ROOT) to normal(value) }
                    .sortedWith(compareBy({ it.first }, { it.second }))
                "strong\u0000${pageNames.size}\u0000" + fields.joinToString("\u0000") { "${it.first}=${it.second}" }
            } else {
                "weak\u0000${pageNames.size}\u0000${stemOf(fileName)}\u0000" + stems.joinToString("\u0000")
            }
            return Likeness(strong, Hashes.sha256Hex(text, bytes = 16), stems)
        }

        /** True when [info] says which book it is: a series and its number, or a title. */
        fun identifies(info: ComicInfo): Boolean = identifies(info.fields)

        private fun identifies(fields: List<Pair<String, String>>): Boolean {
            fun has(name: String) = fields.any { it.first.equals(name, ignoreCase = true) && it.second.isNotBlank() }
            return (has("Series") && has("Number")) || has("Title")
        }

        /** [name] without its extension, compared without regard to case, accents composed alike and spaces collapsed. */
        fun stemOf(name: String): String {
            val dot = name.lastIndexOf('.')
            val stem = if (dot > 0) name.substring(0, dot) else name
            return normal(stem).lowercase(Locale.ROOT)
        }

        private val SPACES = Regex("\\s+")

        private fun normal(value: String): String = Normalizer.normalize(value, Normalizer.Form.NFC).trim().replace(SPACES, " ")

        /**
         * Where each page of a book of page stems [from] went in its copy of stems [to]: the
         * page of the same name where there is one, else the page at the same place, else -1.
         */
        fun moves(from: List<String>, to: List<String>): IntArray {
            val byName = HashMap<String, ArrayDeque<Int>>()
            to.forEachIndexed { i, s -> byName.getOrPut(s) { ArrayDeque() }.addLast(i) }
            val taken = BooleanArray(to.size)
            val out = IntArray(from.size) { -1 }
            from.forEachIndexed { i, s ->
                val j = byName[s]?.removeFirstOrNull() ?: return@forEachIndexed
                out[i] = j
                taken[j] = true
            }
            for (i in from.indices) if (out[i] < 0 && i < to.size && !taken[i]) {
                out[i] = i
                taken[i] = true
            }
            return out
        }
    }
}
