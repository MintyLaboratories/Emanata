package minty.emanata.data

import androidx.annotation.VisibleForTesting
import java.io.File

/**
 * Which folders the folder picker suggests: folders named like "Comics", and folders
 * holding `.cbz` or `.cbr` books in themselves or one level below. Device storage only;
 * the search lists at most a set number of folders, so it stays light.
 */
object ComicFolders {
    /** Words that make a folder name read like a comics folder, in lower case. */
    private val WORDS = setOf(
        "comic", "comics", "comix", "manga", "mangas", "manhwa", "manhua", "webtoon", "webtoons",
        "fumetti", "komiks", "komiksy", "tebeos", "historietas"
    )

    /** Whole names that read like a comics folder only on their own (`BD` is the French word). */
    private val NAMES = setOf("bd", "graphic novels")

    private val BOOKS = setOf("cbz", "cbr")

    /** How many folders one search may list. */
    const val MAX_LISTINGS = 400

    /** How many folders a new [Budget] may list. */
    @VisibleForTesting
    @Volatile
    var maxListings = MAX_LISTINGS

    /** Runs before each listing, on the thread listing. */
    @VisibleForTesting
    @Volatile
    var beforeLook: ((File) -> Unit)? = null

    /** True when [name] reads like a comics folder: "Comics", "My manga", "BD". */
    fun namedLikeComics(name: String): Boolean {
        val lower = name.lowercase().trim()
        if (lower in NAMES) return true
        return lower.split(Regex("[^\\p{L}\\p{N}]+")).any { it in WORDS }
    }

    /** True when [file] is a book the search looks for. */
    fun isBook(file: File): Boolean = file.extension.lowercase() in BOOKS

    /** What one listing found: books in the folder, else its folders (dot-folders left out). */
    class Look(val hasBooks: Boolean, val folders: List<File>)

    /** Counts the folders a search lists against [limit]. */
    class Budget(private var limit: Int = maxListings) {
        val spent: Boolean get() = limit <= 0

        /** Lists [dir]; null when the budget is spent or it cannot be listed. Blocking. */
        fun look(dir: File): Look? {
            if (limit <= 0) return null
            limit--
            beforeLook?.invoke(dir)
            val entries = dir.listFiles() ?: return null
            if (entries.any { isBook(it) && it.isFile }) return Look(true, emptyList())
            return Look(false, entries.filter { !it.name.startsWith(".") && it.isDirectory })
        }
    }
}
