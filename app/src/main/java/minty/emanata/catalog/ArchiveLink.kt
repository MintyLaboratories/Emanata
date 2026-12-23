package minty.emanata.catalog

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * An address of the Internet Archive as shared or pasted: item (or collection) [item], and what
 * follows it, decoded: [rest] of the path and the [fragment]. Which book and page they name is
 * told only against the item's books ([bookIn]), whose names may hold anything, `/` included.
 */
data class ArchiveLink(val item: String, val rest: String = "", val fragment: String = "") {
    /** A page as the Archive's web reader names it. */
    sealed interface Page {
        /** Its place among the pages shown, from 0 (`n12`). */
        data class Index(val index: Int) : Page

        /** Its number among all leaves scanned (`leaf12`). */
        data class Leaf(val leaf: Int) : Page

        /** What is printed on it (`12`, `iv`). */
        data class Label(val label: String) : Page
    }

    /**
     * Which of the item's books the link names, by its place in [books], each the names it goes
     * by, and the page of it: the longest name that fits wins. Null for what it does not name.
     */
    fun bookIn(books: List<Set<String>>): Pair<Int?, Page?> {
        for (path in listOf(rest, rest.replace('+', ' ')).distinct()) {
            var best: Pair<Int, String>? = null
            for ((i, names) in books.withIndex()) for (name in names) {
                val fits = path == name || path.startsWith("$name/") || path == name + ArchiveItem.PAGES || (path.startsWith("$name.") && '/' !in path.substring(name.length))
                if (fits && name.length > (best?.second?.length ?: -1)) best = i to name
            }
            best?.let { (i, name) -> return i to (pageOf(path.substring(name.length).trimStart('/')) ?: pageOf(fragment)) }
        }
        return null to (pageOf(rest) ?: pageOf(fragment))
    }

    /** What [unpacked] takes back. */
    fun packed(): Array<String> = arrayOf(item, rest, fragment)

    private fun pageOf(text: String): Page? {
        val (kind, number, label) = PAGE.find(text)?.destructured ?: return null
        return when {
            label.isNotEmpty() -> Page.Label(label)
            else -> number.toIntOrNull()?.let { if (kind == "n") Page.Index(it) else Page.Leaf(it) }
        }
    }

    companion object {
        private val PAGE = Regex("^page/(?:(n|leaf)([0-9]{1,6})|([^/]{1,40}))(?:/|$)")
        private val ADDRESS = Regex("(?:https?://)?(?:www\\.)?archive\\.org/[^\\s<>\"]+", RegexOption.IGNORE_CASE)
        private val PLACES = setOf("details", "download", "stream", "embed")
        private const val MAX_LENGTH = 4096

        /** The first address in [text] that names an item of the Archive; null when none does. */
        fun of(text: String): ArchiveLink? = ADDRESS.findAll(text).firstNotNullOfOrNull { m ->
            // Not the end of another name or path, as in "notarchive.org" or "x.example/archive.org/…".
            val before = text.getOrNull(m.range.first - 1)
            if (before != null && (before.isLetterOrDigit() || before in "./@-_:%")) null else parse(m.value.trimEnd('.', ',', ';', ')', ']', '\'', '!'))
        }

        /** The link [packed] put into [parts]; null for anything else. */
        fun unpacked(parts: Array<String>): ArchiveLink? =
            if (parts.size == 3 && ArchiveOrg.isItem(parts[0])) ArchiveLink(parts[0], parts[1], parts[2]) else null

        private fun parse(address: String): ArchiveLink? {
            if (address.length > MAX_LENGTH) return null
            val url = (if ("://" in address) address else "https://$address").toHttpUrlOrNull() ?: return null
            if ((url.host != ArchiveOrg.HOST && url.host != "www.${ArchiveOrg.HOST}") || url.username.isNotEmpty() || url.password.isNotEmpty()) return null
            val names = url.pathSegments
            if (names.size < 2 || names[0] !in PLACES || !ArchiveOrg.isItem(names[1])) return null
            return ArchiveLink(names[1], names.drop(2).joinToString("/").trim('/'), url.fragment.orEmpty())
        }
    }
}
