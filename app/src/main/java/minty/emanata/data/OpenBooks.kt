package minty.emanata.data

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import minty.emanata.files.Transfer
import minty.emanata.net.ChangeRefused
import minty.emanata.net.RemoteFile
import java.io.File
import java.util.Collections
import java.util.WeakHashMap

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

    /** Those following a file, for as long as they are held. */
    private val watches: MutableSet<Watch> = Collections.newSetFromMap(WeakHashMap())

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

    /** True while a book at one of [paths], or below one that is a folder, is open. */
    @Synchronized
    fun isOpenUnder(paths: List<String>): Boolean = open.keys.any { book -> paths.any { Transfer.isWithin(book, it) } }

    /**
     * Follows [file], a book opened ahead but not told open, so that it may still be replaced or taken
     * away: [isUnsure] once that was done or tried, until [isSame] finds it as [look] did.
     */
    class Watch internal constructor(val file: File) {
        /** The claims on it that ended, each counted before [isPlacing] stops telling it. */
        @Volatile
        internal var ends = 0

        @Volatile
        private var checked = 0

        @Volatile
        private var stamp: Pair<Long, Long>? = null

        /** True when the file may be another than the one looked at. */
        val isUnsure: Boolean get() = ends != checked

        /** Takes the file as it is now for the one followed. Blocking. */
        fun look() {
            val seen = ends
            (file as? RemoteFile)?.refresh()
            stamp = stampNow()
            checked = seen
        }

        /** Whether the file is still the one looked at, by its size and time; false when its share does not tell. Blocking. */
        fun isSame(): Boolean {
            val seen = ends
            if (runCatching { (file as? RemoteFile)?.fresh() }.isFailure) return false
            if (stamp == null || stampNow() != stamp) return false
            checked = seen
            return true
        }

        private fun stampNow() = file.takeIf { it.isFile }?.let { it.length() to it.lastModified() }
    }

    @Synchronized
    fun watch(file: File): Watch = Watch(file).also { watches += it }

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
            synchronized(this) { for (w in watches) if (claim.covers(w.file.absolutePath)) w.ends++ }
            claims.update { list -> list.filter { it !== claim } }
            ended.tryEmit(claim.covers)
        }
    }
}
