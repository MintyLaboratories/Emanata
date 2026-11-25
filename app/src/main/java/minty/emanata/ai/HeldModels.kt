package minty.emanata.ai

import java.util.concurrent.Executor

/**
 * Models a reader let go ([ReaderAi.releaseModels]), held open [holdMs] so the reader coming
 * back, or the next one reading a book with the same models, skips their setup; then closed.
 * While a reader waits for its book to load ([waitFor] until [done]), nothing held closes: its
 * book may need them; once it says which models its books run ([keepOnly]), the others close. Sessions close on [worker], the thread that runs them; [later] runs a task
 * on another thread after a delay in milliseconds, [clock] in milliseconds never jumps. Any thread.
 */
internal class HeldModels(
    private val worker: Executor,
    private val later: (Long, Runnable) -> Unit,
    private val clock: () -> Long,
    val holdMs: Long = HOLD_MS
) {
    /** [session] of model [id] with files [fingerprint], opened by [owner] (the runtime), held until [until]. */
    private class Held(val id: String, val fingerprint: String, val owner: Any, val session: Session, var until: Long)

    /** Guarded by this. */
    private val held = ArrayList<Held>()

    /** Readers waiting for their book to load. Guarded by this. */
    private var waiting = 0

    /** A reader starts waiting for its book to load: nothing held closes until it is [done]. */
    fun waitFor() {
        synchronized(this) { waiting++ }
    }

    /** A reader stops waiting: its book loaded, or it hid or closed first. Models whose time is up close now. */
    fun done() {
        synchronized(this) { waiting = maxOf(0, waiting - 1) }
        expire()
    }

    /** A reader shown runs only the models [keep] (ids): those held but [keep] close now, those of [keep] are held at least another [holdMs]. */
    fun keepOnly(keep: Set<String>) {
        val gone = synchronized(this) {
            val now = clock()
            val (kept, others) = held.partition { it.id in keep }
            for (h in kept) h.until = maxOf(h.until, now + holdMs)
            held.removeAll(others)
            others
        }
        close(gone)
    }

    /** Holds [session], model [m] opened by [owner], for [holdMs]; another held for the same model and owner closes. */
    fun hold(m: AiModel, owner: Any, session: Session) {
        val gone = synchronized(this) {
            val same = held.filter { it.id == m.id && it.owner === owner }
            held.removeAll(same)
            held += Held(m.id, m.fingerprint, owner, session, clock() + holdMs)
            same
        }
        close(gone)
        later(holdMs) { expire() }
    }

    /** The session held for model [m] as its files are now, opened by [owner]; null when none. Its caller owns it from here. */
    fun take(m: AiModel, owner: Any): Session? = synchronized(this) {
        val h = held.firstOrNull { it.id == m.id && it.fingerprint == m.fingerprint && it.owner === owner } ?: return null
        held.remove(h)
        h.session
    }

    /** Closes the models whose time is up, unless a reader is waiting; checks again when the next one's is. */
    fun expire() {
        var next = 0L
        val gone = synchronized(this) {
            if (waiting > 0) return
            val now = clock()
            val (over, left) = held.partition { it.until <= now }
            held.removeAll(over)
            next = left.minOfOrNull { it.until - now } ?: 0L
            over
        }
        close(gone)
        if (next > 0) later(next) { expire() }
    }

    /** Closes every model held, on [worker] after the work queued there (models being let go included): memory is needed. */
    fun closeAll() = worker.execute {
        val gone = synchronized(this) { held.toList().also { held.clear() } }
        for (h in gone) runCatching { h.session.close() }
    }

    private fun close(gone: List<Held>) {
        if (gone.isEmpty()) return
        worker.execute { for (h in gone) runCatching { h.session.close() } }
    }

    companion object {
        /** How long a model let go stays open: wide enough to leave a book and open the next. */
        const val HOLD_MS = 15_000L
    }
}
