package minty.emanata.ai

import android.content.Context
import android.os.Process
import minty.emanata.files.FileWork
import minty.emanata.reader.Calibrator
import java.util.concurrent.CancellationException

/** The AI models as a job on a whole book uses them: [JobAi] in the app; tests stand in their own. One caller at a time. */
interface PageUpscaler : AutoCloseable {
    /** Why no page may start now: heat, battery saver, a calibration, or a reader's AI pages going first; null when one may. Cheap. */
    fun waitsFor(): FileWork.Pause?

    /** The page the image [file] holds through [chain] at its full output size ([Upscaled]); throws [CancellationException] once [canceled]. Blocking. */
    fun upscale(file: ByteArray, chain: UpscaleChain, canceled: () -> Boolean): Upscaled

    /** Closes the models open, those that did not open tried afresh with the next page. Blocking. */
    fun letGo()
}

/**
 * [ai]'s models for a job on a whole book. They live on [thread] alone, apart from the
 * readers', and close when a reader wants its own ([turns]), when memory runs out
 * ([onTrimMemory]) and with the job. A page under way stops for a reader's AI page within a
 * tile, as for a calibration ([measuring]), and waits between tiles while a reader moves; one
 * stopped is told [Upscaled.Paused].
 */
internal class JobAi(
    private val ai: ReaderAi,
    private val thread: OneThread,
    private val turns: AiTurns,
    /** Why models may not run now (heat, battery saver), and whether battery saver is why ([AiConditions]). */
    private val gate: () -> Fallback?,
    private val saving: () -> Boolean,
    /** True while a calibration runs: the job's work would skew its timings and keep it from ending. */
    private val measuring: () -> Boolean = { false }
) : PageUpscaler {
    private var closed = false

    init {
        turns.jobBegan()
    }

    override fun waitsFor(): FileWork.Pause? = when {
        measuring() -> FileWork.Pause.CALIBRATION
        gate() != null -> if (saving()) FileWork.Pause.SAVER else FileWork.Pause.HEAT
        turns.readerFirst -> FileWork.Pause.READER
        else -> null
    }

    override fun upscale(file: ByteArray, chain: UpscaleChain, canceled: () -> Boolean): Upscaled = thread.run {
        Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
        if (measuring() || !turns.take { thread.later { if (turns.readerFirst) close(false) } }) return@run Upscaled.Paused
        try {
            Calibrator.working { ai.upscale(file, chain, held = { turns.moving && !turns.readerFirst && !measuring() }, canceled = { canceled() || turns.readerFirst || measuring() }) }
                .also { if (it is Upscaled.Made) turns.finished() }
        } catch (e: CancellationException) {
            if (canceled()) throw e
            if (turns.readerFirst) turns.thrownAway()
            Upscaled.Paused
        } finally {
            if (turns.readerFirst || measuring()) close(false)
        }
    }

    override fun letGo() = thread.run { close(false) }

    override fun close() = thread.run { close(true) }

    /** Closes the models, for good when [done]. On [thread]. */
    private fun close(done: Boolean) {
        if (done && !closed) {
            closed = true
            turns.jobEnded()
        }
        if (done) ai.close() else ai.closeModels()
        turns.gone()
        if (done) synchronized(Companion) { if (current === this) current = null }
    }

    companion object {
        private val THREAD by lazy { OneThread("ai-job") }

        /** The job's models, while one runs. Guarded by this. */
        private var current: JobAi? = null

        /** The app's models for one job; [close] it with the job. */
        fun of(context: Context): PageUpscaler {
            val app = context.applicationContext
            // One gate for both: the system answers a headroom reading too soon after another with none.
            val gate = AiConditions.gate(app)
            val job = JobAi(ReaderAi.forJob(app, gate) { THREAD.later(it) }, THREAD, AiTurns.shared, gate, AiConditions.saving(app)) { Calibrator.running }
            synchronized(this) { current = job }
            return job
        }

        /** Closes a job's models after the page under way when a memory trim at [level] asks for it ([ReaderAi.closesHeld]); its next page opens them again. */
        fun onTrimMemory(level: Int) {
            if (!ReaderAi.closesHeld(level)) return
            val job = synchronized(this) { current } ?: return
            job.thread.later { job.close(false) }
        }
    }
}
