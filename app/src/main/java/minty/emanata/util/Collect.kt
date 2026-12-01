package minty.emanata.util

import androidx.annotation.VisibleForTesting
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * A garbage collection asked for once a large owner of memory is gone, as a reader closing.
 * A bitmap's pixels are native memory freed only once the bitmap is collected, and
 * collections start as the app allocates: in an idle library a closed reader's pages
 * (100-180 MB on a large tablet) stayed until the next one, and so did their GPU textures.
 */
object Collect {
    /** How long after the last [soon] the collection runs: past the reader's destroy and the decodes it left. */
    const val DELAY_MS = 2_000L

    /** Collects garbage; tests count the calls. */
    @Volatile
    @VisibleForTesting
    internal var gc: () -> Unit = { Runtime.getRuntime().gc() }

    /** Runs a task on another thread after a delay in milliseconds; tests run it at will. */
    @Volatile
    @VisibleForTesting
    internal var later: (Long, Runnable) -> Unit = { ms, task -> timer.schedule(task, ms, TimeUnit.MILLISECONDS) }

    private val timer by lazy {
        ScheduledThreadPoolExecutor(1) { r -> Thread(r, "collect").apply { isDaemon = true } }
    }

    /** Calls to [soon] so far: only the last one's collection runs. */
    private var asked = 0

    /** Collects garbage [DELAY_MS] from now, once for calls close together. Any thread. */
    fun soon() {
        val mine = synchronized(this) { ++asked }
        later(DELAY_MS) {
            if (synchronized(this) { asked == mine }) gc()
        }
    }
}
