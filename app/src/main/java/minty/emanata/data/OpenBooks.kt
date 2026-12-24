package minty.emanata.data

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import minty.emanata.files.Transfer
import minty.emanata.net.ChangeRefused

/**
 * The books open in the reader, by path. Rebuilding one would leave the reader saving
 * progress for its old file, so a rebuild leaves them alone ([unlessOpen]), as do a move, a
 * rename and a delete ([unlessOpenUnder]). Telling a book
 * open never waits, however slow a file taking its place is (on a share, say): the reader
 * waits before it reads the book ([whenPlaced]).
 */
object OpenBooks {
    private val open = HashMap<String, Int>()

    /** The books, by path, whose files are being replaced or taken away. */
    private class Claim(val covers: (String) -> Boolean)

    private val claims = MutableStateFlow<List<Claim>>(emptyList())

    private val ended = MutableSharedFlow<(String) -> Boolean>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** Hears, each time files of books were replaced or taken away, or an attempt at it ended, what tells whether the book at a path was among them. */
    val placed: SharedFlow<(String) -> Boolean> = ended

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

    /** True while the file of the book at [path] is being replaced or taken away. */
    fun isPlacing(path: String): Boolean = claims.value.any { it.covers(path) }

    /** Returns once no file is taking the place of the book at [path] ([unlessOpen], [unlessOpenIn]). */
    suspend fun whenPlaced(path: String) {
        claims.first { list -> list.none { it.covers(path) } }
    }

    /**
     * Runs [block] unless the book at [path] is open; throws [ChangeRefused] (in use) when it is.
     * A reader opening it meanwhile waits for it ([whenPlaced]).
     */
    fun <T> unlessOpen(path: String, block: () -> T): T = claimed(Claim { it == path }, block)

    /** [unlessOpen] for every book in the folder at [dir] (not in its subfolders). */
    fun <T> unlessOpenIn(dir: String, block: () -> T): T = claimed(Claim { Transfer.parentOf(it) == dir }, block)

    /** [unlessOpen] for the books at [paths], and every book below those that are folders. */
    fun <T> unlessOpenUnder(paths: List<String>, block: () -> T): T = claimed(Claim { book -> paths.any { Transfer.isWithin(book, it) } }, block)

    private fun <T> claimed(claim: Claim, block: () -> T): T {
        synchronized(this) {
            if (open.keys.any(claim.covers)) throw ChangeRefused(ChangeRefused.Why.IN_READER)
            claims.update { it + claim }
        }
        try {
            return block()
        } finally {
            claims.update { list -> list.filter { it !== claim } }
            ended.tryEmit(claim.covers)
        }
    }
}
