package minty.emanata.ai

import android.os.SystemClock
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * Who goes first where the reader and a job on a whole book ([JobAi]) both want the AI models:
 * the reader. It says while a page of its needs them ([began], [ended]); the job, asked to let
 * go of its own, stops its page and closes them, so the reader's open with the memory free,
 * and takes them again ([take]) once the reader has wanted none for [quietMs]: a job's page
 * begun between two of the reader's would only be thrown away. Each one thrown away all the same
 * ([thrownAway]) doubles that, up to [MAX_QUIET_MS], until one is [finished], so a reader turning
 * steadily costs the device few pages for nothing. A page of the reader's put off for heat
 * ([putOff]) still goes first: the job leaves it the first cool moment. A reader [moving] is
 * waited out between tiles, as its own AI work does. Any thread.
 */
internal class AiTurns(private val clock: () -> Long = SystemClock::elapsedRealtime, private val quietMs: Long = QUIET_MS) {
    private val lock = Object()

    /** The reader's pages that need models now, and when the last one ended (null: none yet). Guarded by [lock]. */
    private var pages = 0
    private var endedAt: Long? = null

    /** Until when a page of the reader's put off for heat counts as wanting the models: it is tried again before; null for none. Guarded by [lock]. */
    private var wantedUntil: Long? = null

    /** The job's pages thrown away for the reader since one was finished. Guarded by [lock]. */
    private var thrown = 0

    /** The jobs that are under way, at work or waiting. Guarded by [lock]. */
    private var jobs = 0

    /** Asks the job to close the models it holds; null while it holds none. Guarded by [lock]. */
    private var letGo: Runnable? = null

    private val motions = CopyOnWriteArrayList<() -> Boolean>()

    /** True while the reader's AI goes first: a page of its needs models, or one did just now. */
    val readerFirst: Boolean get() = synchronized(lock) { first() }

    private fun first(): Boolean {
        if (pages > 0) return true
        val now = clock()
        val quiet = maxOf(quietMs, (quietMs shl thrown.coerceAtMost(MAX_DOUBLINGS)).coerceAtMost(MAX_QUIET_MS))
        return endedAt?.let { now < it + quiet } == true || wantedUntil?.let { now < it } == true
    }

    /** True while a job on a whole book is under way ([jobBegan], [jobEnded]): heat may be its doing. */
    val job: Boolean get() = synchronized(lock) { jobs > 0 }

    fun jobBegan() = synchronized(lock) { jobs++ }

    fun jobEnded() = synchronized(lock) { jobs-- }

    /** A page of the job's was stopped midway for the reader, its work lost. */
    fun thrownAway() = synchronized(lock) { thrown++ }

    /** A page of the job's was finished. */
    fun finished() = synchronized(lock) { thrown = 0 }

    /** The reader's page was put off for heat: it wants the models at its next try, [AiQueue.MAX_BACKOFF_MS] later at most. */
    fun putOff() = synchronized(lock) { wantedUntil = clock() + AiQueue.MAX_BACKOFF_MS + SLACK_MS }

    /** True while a reader watched ([watch]) moves. */
    val moving: Boolean get() = motions.any { it() }

    /** A page of the reader needs models from now until [ended]: waits until the job has let go of its own, [LET_GO_MS] at most, or until [canceled]. */
    fun began(canceled: () -> Boolean) {
        val ask = synchronized(lock) {
            pages++
            wantedUntil = null
            letGo
        } ?: return
        ask.run()
        val until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(LET_GO_MS)
        synchronized(lock) {
            while (letGo != null && !canceled() && System.nanoTime() < until) lock.wait(POLL_MS)
        }
    }

    fun ended() = synchronized(lock) {
        pages--
        endedAt = clock()
    }

    /** The job opens models, closed again when [letGo] asks (from the reader's thread) and then told ([gone]); false, and it may not, while the reader goes first. */
    fun take(letGo: Runnable): Boolean = synchronized(lock) {
        if (first()) return false
        this.letGo = letGo
        true
    }

    /** The job holds no models any more. */
    fun gone() = synchronized(lock) {
        letGo = null
        lock.notifyAll()
    }

    /** Counts a reader as moving while [motion] says so, until [unwatch]. */
    fun watch(motion: () -> Boolean) {
        motions += motion
    }

    fun unwatch(motion: () -> Boolean) {
        motions -= motion
    }

    companion object {
        /** How long after the reader's last AI page a job goes on. */
        const val QUIET_MS = 15_000L

        /** The longest that grows to by pages thrown away. */
        const val MAX_QUIET_MS = 120_000L
        private const val MAX_DOUBLINGS = 10

        /** What a page put off may come later than its back-off says. */
        private const val SLACK_MS = 5_000L

        /** The longest the reader waits for the job's models to close: past it both are open. */
        const val LET_GO_MS = 10_000L

        private const val POLL_MS = 50L

        /** The app's readers and its one job. */
        val shared = AiTurns()
    }
}
