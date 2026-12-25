package minty.emanata.data

import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.withContext
import minty.emanata.net.Remotes
import minty.emanata.util.AppDispatchers

/**
 * Writes asked for with a tap that wait for something slow first, such as a book's ID or a
 * share's answer. Once asked, a write is made even when the screen it was asked on closes.
 * Writes about the same thing are made in the order they were asked, so the last tap wins.
 */
object AskedWrites {
    /** What a write changes. */
    enum class Kind {
        READ, FAVORITES, DROPPED, NAME_CHARSET, ADJUSTMENTS;

        /**
         * What a write of this kind to the books and folders at [paths] is about: this kind on
         * the device, or on each share. Not path by path, as marking a folder marks its books
         * and a book may have copies. One about several of them holds up later ones about any.
         */
        fun at(paths: Collection<String>): Set<Any> = paths.mapTo(HashSet()) { Place(this, Remotes.idOf(it)) }

        /** What a write of this kind to all there are is about, on the device and every share. */
        val everywhere: Set<Any> get() = setOf(this)
    }

    /** Writes of [kind] on share [share], or on the device (null). */
    private data class Place(val kind: Kind, val share: String?)

    /**
     * What a write that replaces the whole library is about: it waits for every write about
     * something asked for before, and those asked for after wait for it.
     */
    val EVERYTHING: Set<Any> = setOf("everything")

    /** A write made, and who asked for it ([make]). */
    class Made(val by: Any?)

    /** The last write asked for about each thing, until it is made. Guarded by itself. */
    private val last = HashMap<Any, Job>()

    /** The last write asked for about [EVERYTHING], until it is made. Guarded by [last]. */
    private var whole: Job? = null

    /** Every write asked for and not made yet. Guarded by [last]. */
    private val waiting = HashSet<Job>()

    private val _made = MutableStateFlow<Made?>(null)

    /** The write made last; a list shown meanwhile lacks it. */
    val made: StateFlow<Made?> = _made

    /** True while any write asked for is not made yet; tests wait for none. */
    internal val busy: Boolean get() = synchronized(last) { waiting.isNotEmpty() }

    /** True while a write [about] any of the same things is not made yet: one asked for now would wait. */
    fun pending(about: Set<Any>): Boolean = synchronized(last) { earlier(about).isNotEmpty() }

    /** The writes about any of the same things as one [about] these. Called under [last]. */
    private fun earlier(about: Set<Any>): List<Job> = when {
        about.isEmpty() -> emptyList()
        about == EVERYTHING -> listOfNotNull(whole) + last.values
        else -> listOfNotNull(whole) + last.filterKeys { l -> about.any { it == l || (it as? Place)?.kind == l || (l as? Place)?.kind == it } }.values
    }

    /**
     * Runs [read], waits for the writes [about] the same things asked for before, then runs
     * [write], all off the main thread, and gives what it returned. When the caller's screen
     * closed meanwhile, both still run and the caller ends here. [by] is told in [made].
     */
    suspend fun <T, R> make(about: Set<Any>, by: Any? = null, read: suspend () -> T, write: (T) -> R): R {
        val own = Job()
        val before = synchronized(last) {
            waiting += own
            earlier(about).also {
                if (about == EVERYTHING) {
                    whole = own
                    last.clear()
                } else {
                    for (key in about) last[key] = own
                }
            }
        }
        val result = withContext(NonCancellable + AppDispatchers.io) {
            try {
                // One whose read fails keeps its turn too: those after it wait only for it.
                val found = try {
                    read()
                } finally {
                    before.joinAll()
                }
                write(found).also { _made.value = Made(by) }
            } finally {
                synchronized(last) {
                    waiting -= own
                    if (whole === own) whole = null
                    for (key in about) if (last[key] === own) last.remove(key)
                }
                own.complete()
            }
        }
        currentCoroutineContext().ensureActive()
        return result
    }

    /** [make] with nothing to read first. */
    suspend fun <R> make(about: Set<Any> = emptySet(), by: Any? = null, write: () -> R): R = make(about, by, read = {}) { write() }
}
