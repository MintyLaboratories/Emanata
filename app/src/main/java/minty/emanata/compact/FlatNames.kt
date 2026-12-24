package minty.emanata.compact

import minty.emanata.reader.ArchiveJunk
import minty.emanata.reader.ComicInfo
import minty.emanata.util.FileUtils
import minty.emanata.util.NaturalOrder
import java.util.Locale

/** Names in a rebuilt archive, and of the file it becomes. */
object FlatNames {
    private val JUNK_NAMES = setOf("thumbs.db", "desktop.ini", ".ds_store")

    /**
     * Left out: OS litter (`__MACOSX/`, `@eaDir/`, `._*` resource forks, `Thumbs.db`,
     * `desktop.ini`, `.DS_Store`) and whatever is in a dot-folder (`.cache/`), which the reader never shows.
     */
    fun isJunk(path: String): Boolean {
        val parts = parts(path)
        val name = parts.lastOrNull() ?: return true
        return parts.any(ArchiveJunk::isLitterFolder) || parts.dropLast(1).any(::isDotFolder) ||
            name.startsWith("._") || name.lowercase(Locale.ROOT) in JUNK_NAMES
    }

    /** True when archive path [path] is inside a dot-folder (`.cache/`). */
    fun inDotFolder(path: String): Boolean = parts(path).dropLast(1).any(::isDotFolder)

    /** A hidden folder's name; `...Extras` and other names opening with an ellipsis are not hidden. */
    private fun isDotFolder(name: String) = name.startsWith('.') && !name.startsWith("..")

    /** The file name at the end of archive path [path]. */
    fun baseName(path: String): String = parts(path).lastOrNull().orEmpty()

    /**
     * Flat names for the files at archive [paths], to be named [names] (their own, or
     * with another extension), keeping the reading order (natural order of their paths)
     * of [pages], the places of those the reader shows: bare when no two match ignoring case and the pages read in the same order;
     * otherwise each one under a folder takes the folder's path in front (`sub_001.jxl`,
     * folders joined by `_`), a name still taken getting ` 2`, ` 3`... after its stem; and
     * should even that change the order, each page also takes its place in it in front
     * (`07_sub_001.jxl`), other files keeping their names (`ComicInfo.xml`) unless a page
     * took one. The ComicInfo.xml ([comicInfoOf]) and the ComicBook.xml nearest the top always keep
     * their bare names, so the reader still finds them; any other is prefixed like any file. A hidden
     * file's folder goes in after its dot, less the dots and underscores it starts with, so it stays
     * hidden, never becomes a page and is no `._*` litter.
     */
    fun of(paths: List<String>, names: List<String>, pages: List<Int> = Compactor.pagesOf(paths.map { it to 1L })): List<String> {
        require(paths.size == names.size)
        if (names.map { it.lowercase(Locale.ROOT) }.toSet().size == names.size && keepsOrder(pages, paths, names)) return names
        val bare = setOfNotNull(comicInfoOf(paths, pages), nearest(paths, pages, ComicInfo::isComicBook))
        val prefixed = paths.indices.map { i ->
            val folders = parts(paths[i]).dropLast(1)
            val before = folders.joinToString("_") + "_"
            when {
                folders.isEmpty() || i in bare -> names[i]
                ArchiveJunk.isHidden(names[i]) -> "." + before.trimStart('.', '_') + names[i].drop(1)
                else -> before + names[i]
            }
        }
        val unique = distinct(prefixed, bare)
        if (keepsOrder(pages, paths, unique)) return unique
        val rank = IntArray(paths.size)
        pages.sortedWith(compareBy(NaturalOrder) { paths[it] }).forEachIndexed { place, i -> rank[i] = place + 1 }
        val width = pages.size.toString().length
        val numbered = unique.indices.map { i -> if (rank[i] == 0) unique[i] else rank[i].toString().padStart(width, '0') + "_" + unique[i] }
        return distinct(numbered, pages.toSet() + bare)
    }

    /**
     * The place in [paths] of the ComicInfo.xml (any case) that keeps its bare name: the
     * shallowest, then the first in natural order; never one of [pages]. Null when none.
     */
    fun comicInfoOf(paths: List<String>, pages: List<Int>): Int? = nearest(paths, pages, ComicInfo::isComicInfo)

    /** The place in [paths] of the shallowest file [named] so, then the first in natural order; never one of [pages]. Null when none. */
    private fun nearest(paths: List<String>, pages: List<Int>, named: (String) -> Boolean): Int? {
        val pageSet = pages.toSet()
        return paths.indices.filter { it !in pageSet && named(paths[it]) }
            .minWithOrNull(compareBy<Int> { parts(paths[it]).size }.thenBy(NaturalOrder) { paths[it] })
    }

    /** True when [pages] (places in [paths]) read in the same order named [flat]. */
    private fun keepsOrder(pages: List<Int>, paths: List<String>, flat: List<String>): Boolean =
        pages.sortedWith(compareBy(NaturalOrder) { paths[it] }) == pages.sortedWith(compareBy(NaturalOrder) { flat[it] })

    /**
     * [names] with no two matching ignoring case: those at [kept] (already distinct) as
     * they are, and of the others each name taken getting ` 2`, ` 3`... after its stem.
     */
    private fun distinct(names: List<String>, kept: Set<Int>): List<String> {
        val used = kept.mapTo(HashSet()) { names[it].lowercase(Locale.ROOT) }
        return names.mapIndexed { i, name ->
            if (i in kept) return@mapIndexed name
            var out = name
            var n = 1
            while (!used.add(out.lowercase(Locale.ROOT))) out = "${stem(name)} ${++n}${extension(name)}"
            out
        }
    }

    /** [name] with its extension made [ext] (without the dot). */
    fun withExtension(name: String, ext: String): String = "${stem(name)}.$ext"

    /** [name] without its extension. */
    fun stem(name: String): String {
        val dot = name.lastIndexOf('.')
        return if (dot > 0) name.substring(0, dot) else name
    }

    /** [name]'s extension with its dot, or nothing. */
    private fun extension(name: String): String {
        val dot = name.lastIndexOf('.')
        return if (dot > 0) name.substring(dot) else ""
    }

    /**
     * The name of a book [name] rebuilt as a `.cbz` beside it: `name.cbz` unless [taken],
     * else `name (suffix).cbz`, `name (suffix 2).cbz`...; a long [name] is cut short to fit.
     */
    fun output(name: String, suffix: String, taken: (String) -> Boolean): String {
        val plain = FileUtils.named(stem(name), ".cbz", name)
        return if (!taken(plain)) plain else suffixed(name, suffix, taken)
    }

    /** The name of the `.cbz` the folder named [folder] is packed into: a long one is cut short to fit. */
    fun packed(folder: String): String = FileUtils.named(folder, ".cbz", folder)

    /** The name of a new book beside [name] that always says what it is: `name (suffix).cbz` unless [taken], else `name (suffix 2).cbz`... */
    fun suffixed(name: String, suffix: String, taken: (String) -> Boolean): String {
        val stem = stem(name)
        var n = 1
        while (true) {
            val candidate = FileUtils.named(stem, if (n == 1) " ($suffix).cbz" else " ($suffix $n).cbz", name)
            if (!taken(candidate)) return candidate
            n++
        }
    }

    private fun parts(path: String): List<String> = path.split('/', '\\').filter { it.isNotEmpty() && it != "." }
}
