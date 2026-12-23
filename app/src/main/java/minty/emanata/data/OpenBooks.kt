package minty.emanata.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import minty.emanata.files.Transfer
import minty.emanata.net.ChangeRefused

/**
 * The books open in the reader, by path. Rebuilding one would leave the reader saving
 * progress for its old file, so a rebuild leaves them alone ([unlessOpen]). Telling a book
 * open never waits, however slow a file taking its place is (on a share, say): the reader
 * waits before it reads the book ([whenPlaced]).
 */
object OpenBooks {
    private val open = HashMap<String, Int>()

    /** A book, or with [folder] every book right in a folder, whose file is being replaced. */
    private class Claim(val path: String, val folder: Boolean) {
        fun covers(book: String) = if (folder) Transfer.parentOf(book) == path else book == path
    }

    private val claims = MutableStateFlow<List<Claim>>(emptyList())

    /** The reader opened the book at [path]; never waits ([whenPlaced]). */
    @Synchronized
    fun opened(path: String) {
        open[path] = (open[path] ?: 0) + 1
    }

    @Synchronized
    fun closed(path: String) {
        val n = (open[path] ?: return) - 1
        if (n > 0) open[path] = n else open.remove(path)
    }

    @Synchronized
    fun isOpen(path: String): Boolean = path in open

    /** True while any book right in the folder at [dir] is open. */
    @Synchronized
    fun isOpenIn(dir: String): Boolean = open.keys.any { Transfer.parentOf(it) == dir }

    /** Returns once no file is taking the place of the book at [path] ([unlessOpen], [unlessOpenIn]). */
    suspend fun whenPlaced(path: String) {
        claims.first { list -> list.none { it.covers(path) } }
    }

    /**
     * Runs [block] unless the book at [path] is open; throws [ChangeRefused] (in use) when it is.
     * A reader opening it meanwhile waits for it ([whenPlaced]).
     */
    fun <T> unlessOpen(path: String, block: () -> T): T = claimed(Claim(path, folder = false), block)

    /** [unlessOpen] for every book in the folder at [dir] (not in its subfolders). */
    fun <T> unlessOpenIn(dir: String, block: () -> T): T = claimed(Claim(dir, folder = true), block)

    private fun <T> claimed(claim: Claim, block: () -> T): T {
        synchronized(this) {
            if (open.keys.any(claim::covers)) throw ChangeRefused(ChangeRefused.Why.IN_READER)
            claims.update { it + claim }
        }
        try {
            return block()
        } finally {
            claims.update { list -> list.filter { it !== claim } }
        }
    }
}
