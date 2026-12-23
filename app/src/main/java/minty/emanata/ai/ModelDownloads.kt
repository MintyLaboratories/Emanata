package minty.emanata.ai

import android.os.SystemClock
import android.util.Log
import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import minty.emanata.net.NetPolicy
import minty.emanata.net.NetRules
import minty.emanata.net.NetWork
import okhttp3.OkHttpClient
import java.util.concurrent.CancellationException

/** A model's download as shown: running or waiting ([Running]), or stopped by a failure ([Failed]). */
sealed interface DownloadState {
    data class Running(val done: Long, val total: Long) : DownloadState {
        /** Percent done, 0..100. */
        val percent: Int get() = if (total <= 0) 0 else (done * 100 / total).toInt().coerceIn(0, 100)
    }

    data class Failed(val failure: DownloadFailure) : DownloadState
}

/**
 * What [ModelDownloads] is doing: the [states] of downloads running, waiting or failed, by
 * model id, and a [generation] that grows whenever a model is installed or deleted, imported
 * ones too.
 */
data class Downloads(val states: Map<String, DownloadState> = emptyMap(), val generation: Int = 0)

/**
 * Model downloads asked for in the app, one at a time in the order asked, in the app's own
 * process: they go on when the screen that asked is left. A download cut short keeps its parts
 * and resumes when asked again. A finished one leaves [state], its model installed.
 */
@OptIn(ExperimentalCoroutinesApi::class)
object ModelDownloads {
    private const val TAG = "ModelDownloads"

    /** Least time between progress updates. */
    private const val PROGRESS_EVERY_MS = 250L

    /** Failures that only held a download back: on a metered connection, or waiting for the user's OK. */
    private val HELD = setOf(DownloadFailure.METERED, DownloadFailure.BLOCKED, DownloadFailure.LARGE, DownloadFailure.UNCONFIRMED)

    /** Failures that held a download the user asked for ([NetPolicy.start]). */
    private val ASKED = setOf(DownloadFailure.BLOCKED, DownloadFailure.LARGE)

    private val _state = MutableStateFlow(Downloads())
    val state: StateFlow<Downloads> = _state

    /** Runs downloads one at a time; replaced by [reset]. */
    @Volatile
    private var scope = worker()
    private val jobs = HashMap<String, Job>()

    /** The download at work, canceled or not, with its model's id; null between downloads. Guarded by [jobs]. */
    private var running: Pair<String, Job>? = null

    /** The last delete of each model, by id. Guarded by [jobs]. */
    private val deletes = HashMap<String, Job>()

    private fun worker() = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))

    /** The client downloads use unless given one; JVM tests stand in one that never reaches the network. */
    @Volatile
    internal var client: () -> OkHttpClient = { ModelDownloader.defaultClient }

    /**
     * Downloads [model] (a catalog model or another [FileSet]) into [store] unless it is
     * installed or already on its way. One nobody
     * asked for ([optional]: started or resumed by the app itself) is not started on a metered
     * connection when the user skips downloads there ([NetPolicy]): it shows as failed for that
     * ([DownloadFailure.METERED]) instead. One asked for follows [NetPolicy.start] there: blocked
     * ([DownloadFailure.BLOCKED]), or held when larger than the large-book size
     * ([DownloadFailure.LARGE]) until asked for again; the app does not start one held so while
     * it would still be held. One that waited its turn is judged again as it comes. While "AI model downloads" asks ([NetRules.askModels]), one not
     * [confirmed] by the user (or by that choice) is held for the user's OK
     * ([DownloadFailure.UNCONFIRMED]), unless its parts are already here: begun, it goes on.
     * Returns the download's job, the one on its way included; null when none runs.
     */
    fun start(store: ModelStore, model: FileSet, client: OkHttpClient = this.client(), optional: Boolean = false, confirmed: Boolean = false): Job? {
        synchronized(jobs) {
            // Being deleted, its files count as gone: the download waits for that.
            val deleting = deletes[model.id]?.takeIf { it.isActive }
            if (deleting == null && store.installed(model)) return null
            val here = if (deleting == null) store.bytesHeld(model) else 0L
            jobs[model.id]?.takeIf { it.isActive }?.let { return it }
            // One the user's ask held stays held, so that asked for again it downloads.
            if (optional && _state.value.states[model.id].let { it is DownloadState.Failed && it.failure in ASKED } &&
                NetPolicy.startNow(model.bytes - here) != NetPolicy.Start.RUN
            ) {
                return null
            }
            if (!confirmed && NetPolicy.rules.askModels && here == 0L) {
                set(model.id, DownloadState.Failed(DownloadFailure.UNCONFIRMED))
                return null
            }
            // Asked for again after it was held as large: the user knows.
            val large = _state.value.states[model.id] == DownloadState.Failed(DownloadFailure.LARGE)
            held(model.bytes - here, optional, large)?.let {
                set(model.id, DownloadState.Failed(it))
                return null
            }
            set(model.id, DownloadState.Running(here, model.bytes))
            // The job's own entry is checked under the lock, which this block holds until it is stored.
            return scope.launch {
                val job = coroutineContext[Job]!!
                var last = 0L
                // None on a metered connection stops it between chunks, its parts kept.
                var blocked = false
                try {
                    deleting?.join()
                    // Canceled before its turn: it never starts.
                    if (!synchronized(jobs) { (jobs[model.id] === job).also { if (it) running = model.id to job } }) return@launch
                    held(model.bytes - store.bytesHeld(model), optional, large)?.let {
                        finish(model.id, job, DownloadState.Failed(it), changed = false)
                        return@launch
                    }
                    ModelDownloader(store, client).download(model, canceled = { !job.isActive || NetPolicy.blocksAll().also { blocked = it } }) { done, total ->
                        val now = SystemClock.elapsedRealtime()
                        if (now - last >= PROGRESS_EVERY_MS || done == total) {
                            last = now
                            synchronized(jobs) { if (jobs[model.id] === job) set(model.id, DownloadState.Running(done, total)) }
                        }
                    }
                    finish(model.id, job, null)
                } catch (e: CancellationException) {
                    finish(model.id, job, DownloadState.Failed(DownloadFailure.BLOCKED).takeIf { blocked }, changed = false)
                } catch (e: DownloadException) {
                    Log.w(TAG, "${model.id}: ${e.message}")
                    finish(model.id, job, DownloadState.Failed(e.failure), changed = false)
                } catch (e: Exception) {
                    Log.w(TAG, "${model.id}: ${e.message}", e)
                    finish(model.id, job, DownloadState.Failed(DownloadFailure.NETWORK), changed = false)
                } finally {
                    synchronized(jobs) { if (running?.second === job) running = null }
                }
            }.also { jobs[model.id] = it }
        }
    }

    /**
     * Why the metered choices hold back a download of [bytes] now, [optional] or asked for; null
     * when it may run. [large]: asked for though larger than the large-book size.
     */
    private fun held(bytes: Long, optional: Boolean, large: Boolean): DownloadFailure? {
        if (optional) return DownloadFailure.METERED.takeIf { !NetPolicy.may(NetWork.DOWNLOAD) }
        return when (NetPolicy.startNow(bytes)) {
            NetPolicy.Start.BLOCK -> DownloadFailure.BLOCKED
            NetPolicy.Start.ASK -> DownloadFailure.LARGE.takeIf { !large }
            NetPolicy.Start.RUN -> null
        }
    }

    /** [id]'s download running or waiting; null when none is. */
    internal fun job(id: String): Job? = synchronized(jobs) { jobs[id]?.takeIf { it.isActive } }

    /**
     * Stops every download and forgets their states, and runs later ones on a worker of their
     * own, so none waits behind one stopped here that has yet to notice; for JVM tests, each
     * starting from none.
     */
    @VisibleForTesting
    fun reset() {
        synchronized(jobs) {
            scope.cancel()
            scope = worker()
            jobs.clear()
            deletes.clear()
            running = null
            _state.update { it.copy(states = emptyMap()) }
        }
    }

    /** Stops [id]'s download, keeping what arrived. */
    fun cancel(id: String) {
        synchronized(jobs) {
            jobs.remove(id)?.cancel()
            _state.update { it.copy(states = it.states - id) }
        }
    }

    /**
     * Stops [model]'s download at once (one still waiting never starts; one running stops at
     * its next chunk) and deletes it from [store] once it has stopped, beside the downloads of others.
     */
    fun delete(store: ModelStore, model: FileSet) {
        synchronized(jobs) {
            _state.update { it.copy(states = it.states - model.id) }
            jobs.remove(model.id)?.cancel()
            // One canceled before it is waited for too: it may still write.
            val stopping = running?.takeIf { it.first == model.id }?.second
            val before = deletes[model.id]
            deletes[model.id] = scope.launch(Dispatchers.IO) {
                before?.join()
                stopping?.join()
                store.delete(model)
                // A download asked for since then owns the state.
                _state.update { it.copy(generation = it.generation + 1) }
            }
        }
    }

    /** True when [state] leaves the app free to start [id]'s download by itself: none failed, or one held on a metered connection. */
    fun mayStartBySelf(state: Downloads, id: String): Boolean = when (val s = state.states[id]) {
        null -> true
        is DownloadState.Failed -> s.failure in HELD
        else -> false
    }

    /**
     * True when [state] shows [id]'s download failed or held for any reason but the user's OK
     * ([DownloadFailure.UNCONFIRMED]): a 2x choice so blocked counts as none ([ReaderAi]); one
     * waiting for the OK stays wanted, so the reader asks for it.
     */
    fun blocks(state: Downloads, id: String): Boolean =
        (state.states[id] as? DownloadState.Failed)?.failure.let { it != null && it != DownloadFailure.UNCONFIRMED }

    /** True when [state] shows [id]'s download held on a metered connection after the user asked for it, so confirmed then. */
    fun confirmedBefore(state: Downloads, id: String): Boolean = (state.states[id] as? DownloadState.Failed)?.failure in ASKED

    /** Says a model was installed or deleted some other way (imported ones): [Downloads.generation] grows. */
    fun changed() = _state.update { it.copy(generation = it.generation + 1) }

    private fun set(id: String, s: DownloadState) = _state.update { it.copy(states = it.states + (id to s)) }

    /**
     * Ends [job], [id]'s download: when it is still the one asked for, drops it and shows
     * [failed] (null: nothing); a job canceled or replaced since leaves the state to its
     * successor. [changed]: a model was installed.
     */
    private fun finish(id: String, job: Job?, failed: DownloadState?, changed: Boolean = true) = synchronized(jobs) {
        val own = jobs[id] === job
        if (own) jobs.remove(id)
        _state.update {
            Downloads(
                when {
                    !own -> it.states
                    failed == null -> it.states - id
                    else -> it.states + (id to failed)
                },
                if (changed) it.generation + 1 else it.generation
            )
        }
    }
}
