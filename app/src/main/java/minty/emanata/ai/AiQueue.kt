package minty.emanata.ai

import android.graphics.Bitmap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import minty.emanata.reader.PageDetail
import java.util.concurrent.atomic.AtomicBoolean

/** How a page's AI work ended. */
sealed class AiOutcome {
    /**
     * Processed: [bitmap] shows in place of the plain page; [stored] when read back from disk
     * rather than made, in [ms]. [detail]: the page as the model made it, before it was shrunk
     * to [bitmap], for zoomed views; whoever takes the outcome frees it.
     */
    class Done(val bitmap: Bitmap, val stored: Boolean = false, val ms: Long = 0, val detail: PageDetail? = null) : AiOutcome()

    /** Never processed this time ([why]): the plain page stays, and the page is not tried again until [AiQueue.reset]. */
    class Skipped(val why: Fallback) : AiOutcome()

    /** Not now (heat, battery saver, models still downloading): tried again after a back-off. */
    object Later : AiOutcome()
}

/**
 * AI work on pages, one at a time in reading order: the pages [want]ed, first first (those
 * shown, then the next screen's). A page no longer wanted stops at once ([work]'s `canceled`
 * turns true); a page done or skipped is not tried again until [forget] or [reset]. A page put
 * off ([AiOutcome.Later]) holds the whole queue back for a back-off that doubles each time in
 * a row, from [backoffMs] up to [maxBackoffMs], so a hot or saving device is asked seldom; a
 * page wanted first in its place is tried at once (one kept on disk shows meanwhile).
 * A page skipped for a model that would not open ([Fallback.UNOPENED]) is tried again at
 * [resume], as the reader's models close while it is out of sight.
 * [busy] hears when models start or stop working on a page ([working]), never per tile: [work]
 * calls its `models` as they start on its page, from any thread, once or more.
 * Work runs on [worker]; [deliver] and [busy] run on [scope]'s thread (the main one), as do all calls.
 */
internal class AiQueue<K : Any>(
    private val scope: CoroutineScope,
    private val worker: CoroutineDispatcher,
    private val work: (key: K, canceled: () -> Boolean, models: () -> Unit) -> AiOutcome,
    private val deliver: (K, AiOutcome.Done) -> Unit,
    private val backoffMs: Long = BACKOFF_MS,
    private val maxBackoffMs: Long = MAX_BACKOFF_MS,
    private val busy: (Boolean) -> Unit = {},
    /** Hears each page skipped ([AiOutcome.Skipped]) and why. */
    private val skipped: (K, Fallback) -> Unit = { _, _ -> },
    /** Hears each page put off ([AiOutcome.Later]). */
    private val later: (K) -> Unit = {}
) {
    private var wanted: List<K> = emptyList()
    private val finished = HashSet<K>()

    /** The pages of [finished] skipped for a model that would not open. */
    private val unopened = HashSet<K>()
    private var running: K? = null
    private var job: Job? = null
    private var wait: Job? = null
    private var backoffs = 0
    private var released = false
    private var paused = false

    /** The page put off last ([AiOutcome.Later]). */
    private var putOff: K? = null

    /** The page running said its models started. */
    private var reported = false

    /**
     * The page running started straight after one whose models worked: counted as working until
     * it ends, so the indicator does not blink between two pages that both run models.
     */
    private var carried = false

    /** The page that ended last had said its models started, or the one stopped last counted as [working]; read once by the [next] that follows. */
    private var lastReported = false

    /** The page stopped last while its models still work on: a model opening or a tile ends later than its page. */
    private var ending: Job? = null

    /** What [busy] heard last. */
    private var told = false

    /** The page being worked on; null when none is. */
    val current: K? get() = running

    /** The page whose models said they started; null when none runs, or none of its has yet. */
    val modeled: K? get() = running.takeIf { reported }

    /** True while put off ([AiOutcome.Later]). */
    val waiting: Boolean get() = wait?.isActive == true

    /** The queue as a line for the log: paused, put off, the page running, and which of [keys] are done, each as [name] says. */
    fun describe(keys: Collection<K>, name: (K) -> Any): String =
        "queue paused=$paused waiting=$waiting running=${running?.let(name)} done=${keys.filter { it in finished }.map(name)}"

    /** True while models work on a page, one stopped until they end: not while idle, put off, paused, or reading a kept page back. */
    val working: Boolean get() = !paused && !released && (ending != null || running != null && (reported || carried))

    /** Tells [busy] when [working] changed since it last heard. */
    private fun tell() {
        lastReported = false
        val now = working
        if (now == told) return
        told = now
        busy(now)
    }

    /** The work of [self] said its models started. */
    private fun modelsStarted(self: Job) {
        if (job === self) {
            if (reported) return
            reported = true
        } else {
            // Stopped before this report arrived, its work still going.
            if (!self.isCancelled || self.isCompleted) return
            ending = self
            carried = running != null
        }
        tell()
    }

    /** The work of [self] ended. */
    private fun workEnded(self: Job) {
        if (ending !== self) return
        ending = null
        tell()
    }

    /** Wants [keys], in this order, instead of those before; stops the page running when it is no longer among them. */
    fun want(keys: List<K>) {
        if (released) return
        wanted = keys
        running?.let { if (it !in keys) stop() }
        // Another page first: tried now, the back-off still doubling should it be put off too.
        if (waiting && keys.firstOrNull { it !in finished }.let { it != null && it != putOff }) {
            wait?.cancel()
            wait = null
        }
        next()
        tell()
    }

    /** Forgets what was done and skipped, as when the chain changes: every page wanted is worked on again. */
    fun reset() {
        finished.clear()
        unopened.clear()
        stop()
        wait?.cancel()
        wait = null
        backoffs = 0
        next()
        tell()
    }

    /** Ends a back-off now, as when a model finished downloading or battery saver turned off. */
    fun wake() {
        if (!waiting) return
        wait?.cancel()
        wait = null
        next()
        tell()
    }

    /**
     * Works on the pages [picked] picks again when wanted, among those done, skipped and the one
     * running, as when the models they need changed: the page running stops only when picked.
     */
    fun again(picked: (K) -> Boolean) {
        finished.removeAll { picked(it).also { p -> if (p) unopened -= it } }
        running?.let { if (picked(it)) stop() }
        next()
        tell()
    }

    /** True when [key] was done or skipped and waits for [forget], [again], [reset] or (skipped for a model that would not open) [resume]. */
    fun tried(key: K): Boolean = key in finished

    /** Works on [key] again when wanted, as when its page was decoded afresh after leaving the cache. */
    fun forget(key: K) {
        finished -= key
        unopened -= key
    }

    /**
     * Stops the page running, its work lost, and starts none until [resume]: while the reader
     * is out of sight. What is wanted, done and skipped is kept.
     */
    fun pause() {
        if (paused) return
        paused = true
        stop()
        tell()
    }

    /** Goes on from [pause] with the pages wanted, those skipped for a model that would not open tried again. */
    fun resume() {
        if (!paused) return
        paused = false
        finished -= unopened
        unopened.clear()
        next()
        tell()
    }

    /** Stops for good. */
    fun release() {
        released = true
        stop()
        wait?.cancel()
        tell()
    }

    private fun stop() {
        val worked = working
        if (reported) ending = job
        job?.cancel()
        job = null
        ended()
        // Stopped before it showed whether its models run: the worker may still be at the page before it.
        lastReported = worked
    }

    /** No page runs any more. */
    private fun ended() {
        running = null
        lastReported = reported
        reported = false
        carried = false
    }

    private fun next() {
        val carry = lastReported || ending != null
        lastReported = false
        if (released || paused || job != null || waiting) return
        val key = wanted.firstOrNull { it !in finished } ?: return
        running = key
        reported = false
        carried = carry
        // Started once it is the job: work that ends before the caller suspends goes on inline.
        val started = scope.launch(start = CoroutineStart.LAZY) {
            val queued = coroutineContext.job
            val models = AtomicBoolean(false)
            val outcome = try {
                withContext(worker) {
                    val self = coroutineContext.job
                    work(key, { self.isCancelled }) {
                        models.set(true)
                        scope.launch { modelsStarted(queued) }
                    }
                }
            } catch (e: CancellationException) {
                return@launch
            } catch (t: Throwable) {
                AiOutcome.Skipped(Fallback.FAILED)
            } finally {
                workEnded(queued)
            }
            // A page no longer wanted: its bitmap may still be on its way to disk, so the GC frees it; its detail is freed here.
            if (job !== queued) {
                (outcome as? AiOutcome.Done)?.detail?.release()
                return@launch
            }
            // Work ending before the report that its models started arrives: told now, so busy hears they ran.
            if (models.get()) modelsStarted(queued)
            job = null
            ended()
            when (outcome) {
                is AiOutcome.Done -> {
                    finished += key
                    backoffs = 0
                    deliver(key, outcome)
                }
                is AiOutcome.Skipped -> {
                    finished += key
                    if (outcome.why == Fallback.UNOPENED) unopened += key
                    skipped(key, outcome.why)
                }
                AiOutcome.Later -> {
                    putOff = key
                    later(key)
                    val ms = (backoffMs shl backoffs.coerceAtMost(MAX_DOUBLINGS)).coerceAtMost(maxBackoffMs)
                    backoffs++
                    wait = scope.launch {
                        delay(ms)
                        wait = null
                        next()
                        tell()
                    }
                    tell()
                    return@launch
                }
            }
            next()
            tell()
        }
        job = started
        started.start()
    }

    companion object {
        /** The first back-off after a page is put off. */
        const val BACKOFF_MS = 15_000L

        /** The longest back-off. */
        const val MAX_BACKOFF_MS = 120_000L

        private const val MAX_DOUBLINGS = 10
    }
}
