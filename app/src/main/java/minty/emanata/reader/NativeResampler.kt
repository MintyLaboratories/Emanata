package minty.emanata.reader

import android.content.ComponentCallbacks2
import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.hardware.HardwareBuffer
import android.os.Build
import android.util.Log
import androidx.annotation.VisibleForTesting
import java.nio.ByteBuffer
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/** Where bitmaps are resampled: [Resampler] in Kotlin, or native code on the CPU or the GPU ([NativeResampler]). */
enum class PixelEngine(val key: String) {
    KOTLIN("kotlin"),
    NATIVE("native"),
    GPU("gpu");

    companion object {
        fun of(key: String?): PixelEngine? = entries.firstOrNull { it.key == key }
    }
}

/**
 * What [NativeResampler] needs of native code: a job resampling one ARGB_8888 bitmap into
 * another, both premultiplied, as [Resampler] does with premultiplied rows. A job holds
 * both bitmaps' pixels until [end]. A CPU job's rows go through [band], a GPU job's through
 * one [gpuBand] for all of them. On the device this is [LibPixels]; JVM tests stand in their
 * own, since they cannot load native code.
 */
internal interface PixelKernels {
    /** A job resampling [src] into [dst] on [workers] CPU workers, or on the GPU; 0 when not possible. */
    fun begin(src: Bitmap, dst: Bitmap, linear: Boolean, workers: Int, gpu: Boolean): Long

    /** Hands [job] the taps of its [vertical] axis or its horizontal one; false when they do not fit or the GPU is unusable. */
    fun axis(job: Long, vertical: Boolean, axis: Resampler.Axis): Boolean

    /**
     * Filters output rows [y0] until [y1] as [worker], below the job's workers, on the
     * cores in [cores] (bit n = core n; 0 = any) for its length; false on failure.
     */
    fun band(job: Long, worker: Int, y0: Int, y1: Int, cores: Long): Boolean

    /**
     * Filters output rows [y0] until [y1] of a GPU job on the calling thread, on [cores] as
     * [band] says, asking [stop] (null: never) before each chunk: [BAND_DONE],
     * [BAND_CANCELED] once it said so (rethrowing what it threw), else [BAND_FAILED]. By
     * default, one [band] after asking once.
     */
    fun gpuBand(job: Long, y0: Int, y1: Int, cores: Long, stop: Stop?): Int = when {
        stop?.stop() == true -> BAND_CANCELED
        band(job, 0, y0, y1, cores) -> BAND_DONE
        else -> BAND_FAILED
    }

    fun end(job: Long)

    /**
     * Frees the buffers the GPU path keeps between jobs, and with [programs] its compiled
     * shaders too; by default nothing. Never blocks on a job: while one runs, it frees once
     * that job ends.
     */
    fun trim(programs: Boolean) {}

    /**
     * False once the GPU path turned itself off for the process: no usable GPU, a chunk that
     * hung or jobs that failed in a row. Quick; true by default.
     */
    fun gpuUsable(): Boolean = true

    /**
     * A GPU job resampling [src] into a new [width] x [height] buffer that stays on the GPU,
     * its rows through [gpuBand], its output then [keptBitmap]; 0 when not possible, as by
     * default.
     */
    fun beginKept(src: Bitmap, width: Int, height: Int, linear: Boolean): Long = 0L

    /**
     * The output of [job], a [beginKept] job whose band is done, as an immutable hardware
     * bitmap holding the buffer (freed with it); [opaque] when the source has no alpha. Null
     * when it cannot be wrapped. Called before [end], at most once per job.
     */
    fun keptBitmap(job: Long, opaque: Boolean): Bitmap? = null

    /**
     * The largest width or height a [beginKept] job's output may have here; 0 when such jobs
     * cannot run (as by default): the GPU path unusable, its driver unable to bind the buffer
     * as a shader image, or a bind that failed. Blocks while a GPU job runs.
     */
    fun gpuKeepLimit(): Int = 0

    /**
     * A job sharpening [dst] in place by [amount] ([Rcas]) in [bands] bands
     * ([Rcas.bandStart]) on [workers] workers, [rim]'s one-pixel strips past its edges; 0 when
     * not possible, as by default.
     */
    fun sharpenBegin(dst: Bitmap, rim: Rcas.Rim<Bitmap>, amount: Float, bands: Int, workers: Int): Long = 0L

    /** Sharpens band [band] of [job] as [worker], on [cores] as [band] says; false on a bad request. */
    fun sharpenBand(job: Long, worker: Int, band: Int, cores: Long): Boolean = false

    fun sharpenEnd(job: Long) {}

    /**
     * Asked before each chunk of a GPU band and every 100 ms while it waits for the GPU, on
     * its thread; true stops the band. Runs while
     * the band holds the GPU: it must only read a flag (an AtomicBoolean, a job's isActive),
     * never block, take locks, do I/O or call [PixelKernels].
     */
    fun interface Stop {
        fun stop(): Boolean
    }

    companion object {
        const val BAND_FAILED = 0
        const val BAND_DONE = 1
        const val BAND_CANCELED = -2
    }
}

/** The resampler built from source (`src/main/cpp/resample*.c`), through JNI. */
internal object LibPixels : PixelKernels {
    /** True once the native library is loaded; false where it cannot be, as on the JVM. */
    val loaded: Boolean = runCatching { System.loadLibrary("avifjni") }.isSuccess

    override fun begin(src: Bitmap, dst: Bitmap, linear: Boolean, workers: Int, gpu: Boolean): Long =
        nBegin(src, dst, linear, workers, gpu)

    override fun axis(job: Long, vertical: Boolean, axis: Resampler.Axis): Boolean =
        nAxis(job, vertical, axis.start, axis.count, axis.weights, axis.stride, axis.ring, axis.ringLo, axis.ringHi)

    override fun band(job: Long, worker: Int, y0: Int, y1: Int, cores: Long): Boolean = nBand(job, worker, y0, y1, cores)

    override fun gpuBand(job: Long, y0: Int, y1: Int, cores: Long, stop: PixelKernels.Stop?): Int =
        nGpuBand(job, y0, y1, cores, stop)

    override fun end(job: Long) {
        nEnd(job)
        // The bitmap wrapping it, if any, holds the buffer on its own.
        keptBuffers.remove(job)?.close()
    }

    /** The buffers of [beginKept] jobs not yet ended, by job. */
    private val keptBuffers = java.util.concurrent.ConcurrentHashMap<Long, HardwareBuffer>()

    override fun beginKept(src: Bitmap, width: Int, height: Int, linear: Boolean): Long {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return 0L
        val buffer = try {
            HardwareBuffer.create(width, height, HardwareBuffer.RGBA_8888, 1, KEPT_USAGE)
        } catch (e: RuntimeException) {
            return 0L
        }
        val job = nBeginKept(src, buffer, linear)
        if (job == 0L) buffer.close() else keptBuffers[job] = buffer
        return job
    }

    override fun keptBitmap(job: Long, opaque: Boolean): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val buffer = keptBuffers[job] ?: return null
        val bitmap = Bitmap.wrapHardwareBuffer(buffer, ColorSpace.get(ColorSpace.Named.SRGB)) ?: return null
        if (opaque) runCatching { bitmap.setHasAlpha(false) }
        return bitmap
    }

    override fun gpuKeepLimit(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && loaded && nGpuUsable() &&
            HardwareBuffer.isSupported(1, 1, HardwareBuffer.RGBA_8888, 1, KEPT_USAGE)
        ) {
            nGpuKeepLimit()
        } else {
            0
        }

    /** A kept output's buffer: written by the resampler's shader, drawn by the UI. */
    private const val KEPT_USAGE = HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or HardwareBuffer.USAGE_GPU_COLOR_OUTPUT

    override fun sharpenBegin(dst: Bitmap, rim: Rcas.Rim<Bitmap>, amount: Float, bands: Int, workers: Int): Long =
        nSharpenBegin(dst, rim.top, rim.bottom, rim.left, rim.right, amount, bands, workers)

    override fun sharpenBand(job: Long, worker: Int, band: Int, cores: Long): Boolean = nSharpenBand(job, worker, band, cores)

    override fun sharpenEnd(job: Long) = nSharpenEnd(job)

    /** Never blocks on a job; does nothing where the native library is not loaded. */
    override fun trim(programs: Boolean) {
        if (loaded) nTrim(programs)
    }

    override fun gpuUsable(): Boolean = loaded && nGpuUsable()

    /** Bytes of scratch memory one screen search worker needs ([screenVote]): a direct buffer, reused tile after tile. */
    fun screenScratchBytes(): Int = nScreenScratchBytes()

    /**
     * The screen search's vote of the 128 px tile at [tx], [ty] of a page of RGBA bytes [rgba]
     * (direct), [width] px wide (`screen_find.c`, as [minty.emanata.ai.ScreenFinder] votes): true
     * with [out] = (period, angle 0 to 180 degrees) when it holds a dot lattice.
     */
    fun screenVote(rgba: java.nio.ByteBuffer, width: Int, tx: Int, ty: Int, scratch: java.nio.ByteBuffer, out: DoubleArray): Boolean =
        nScreenVote(rgba, width, tx, ty, scratch, out)

    /**
     * Pins the calling thread to [cores] (bit n = core n), or ends its pin for every core's bit
     * (-1); the cores it could use before, 0 when refused or a pin is in effect (pins never nest).
     */
    fun pin(cores: Long): Long = nPin(cores)

    /**
     * Opens the core ledger (resetting it) or closes it: while open, native resampling bands
     * (a GPU band on its calling thread, not the driver's) and JPEG XL decodes count their
     * threads' CPU time core by core ([ledgerNs]) and thread by thread ([ledgerThreads]).
     * Calibration only.
     */
    fun ledger(open: Boolean) = nLedger(open)

    /** Nanoseconds of CPU time per core counted since the last call, zeroed. */
    fun ledgerNs(cores: Int): LongArray {
        val out = LongArray(cores.coerceIn(0, 64))
        nLedgerNs(out)
        return out
    }

    /** The nanoseconds of CPU time each thread counted since the last call, by thread id; forgotten. */
    fun ledgerThreads(): Map<Int, Long> {
        val tids = IntArray(128)
        val ns = LongArray(128)
        val n = nLedgerThreads(tids, ns)
        return HashMap<Int, Long>(n * 2).apply { for (i in 0 until n) put(tids[i], ns[i]) }
    }

    /**
     * Turns on or off a log line per GPU job under "ResampleGpu": chunk (output rows per
     * chunk; 0 and "failed" when the job did not open), slots, chunks, and rows (source rows
     * uploaded, summed over chunks); milliseconds per step, once per job for lock, begin
     * (context), compile (shader), alloc and free, summed over chunks for upload, submit,
     * wait, map (up/down) and copy, and total for the job. Wait is the fence waits and timer
     * query collection; map is the waits inside mapping the source / output buffers, apart
     * from wait, upload and copy. Then each pass's GPU time summed over chunks where the
     * driver has timer queries, the across pass' tap count (across_taps), the cores the
     * copies ran on, and the buffers made and bytes
     * kept. A trim of the kept buffers logs a line whether tracing or not. Off by default;
     * debug checks only. Does nothing where the native library is not loaded.
     */
    fun trace(on: Boolean) {
        if (loaded) nTrace(on)
    }

    @JvmStatic
    private external fun nTrace(on: Boolean)

    @JvmStatic
    private external fun nPin(cores: Long): Long

    @JvmStatic
    private external fun nLedger(open: Boolean)

    @JvmStatic
    private external fun nLedgerNs(out: LongArray): Int

    @JvmStatic
    private external fun nLedgerThreads(tids: IntArray, ns: LongArray): Int

    @JvmStatic
    private external fun nBegin(src: Bitmap, dst: Bitmap, linear: Boolean, workers: Int, gpu: Boolean): Long

    @JvmStatic
    private external fun nAxis(
        job: Long, vertical: Boolean, start: IntArray, count: IntArray, weights: FloatArray, stride: Int, ring: Float,
        ringLo: IntArray, ringHi: IntArray
    ): Boolean

    @JvmStatic
    private external fun nBand(job: Long, worker: Int, y0: Int, y1: Int, cores: Long): Boolean

    @JvmStatic
    private external fun nGpuBand(job: Long, y0: Int, y1: Int, cores: Long, stop: PixelKernels.Stop?): Int

    @JvmStatic
    private external fun nEnd(job: Long)

    @JvmStatic
    private external fun nBeginKept(src: Bitmap, dst: HardwareBuffer, linear: Boolean): Long

    @JvmStatic
    private external fun nGpuKeepLimit(): Int

    @JvmStatic
    private external fun nTrim(programs: Boolean)

    @JvmStatic
    private external fun nSharpenBegin(
        dst: Bitmap, top: Bitmap?, bottom: Bitmap?, left: Bitmap?, right: Bitmap?, amount: Float, bands: Int, workers: Int
    ): Long

    @JvmStatic
    private external fun nSharpenBand(job: Long, worker: Int, band: Int, cores: Long): Boolean

    @JvmStatic
    private external fun nSharpenEnd(job: Long)

    @JvmStatic
    private external fun nGpuUsable(): Boolean

    @JvmStatic
    private external fun nScreenScratchBytes(): Int

    @JvmStatic
    private external fun nScreenVote(rgba: java.nio.ByteBuffer, width: Int, tx: Int, ty: Int, scratch: java.nio.ByteBuffer, out: DoubleArray): Boolean
}

/**
 * Resamples a bitmap with native code, reading and writing pixels where the bitmaps hold
 * them: no row copies through Java arrays, no lock on the output. The taps are
 * [Resampler.axis]'s, the CPU's bands [Resampler.inBands]'s; the GPU takes all rows as one
 * band ([PixelKernels.gpuBand]) on the calling thread, asking to cancel before each of its
 * chunks.
 *
 * CPU workers are pinned to the large cores ([CpuCores]): work someone waits on
 * ([Urgency]) runs on [threads] of them, other work (pages read ahead, previews) on
 * [laterThreads], growing to [threads] once it is waited on. A GPU band's calling thread,
 * which copies its rows to and from the GPU, is placed as a CPU worker would be when
 * [gpuPinned].
 */
object NativeResampler {
    /**
     * The GPU path's revision, part of what calibration is made of ([Calibration.method]): it
     * sets the method's pinned hash apart for a [Calibration.VERSION] bump that changes only
     * the GPU path. Never changed without such a bump.
     */
    internal const val GPU_REVISION = 2

    /**
     * The engine bitmaps are resampled with; [PixelEngine.GPU] falls back to the native CPU
     * code and that, where it cannot load, to [Resampler]. Moving off the GPU frees the
     * buffers and compiled shaders its path keeps, unless [screen] picks the GPU ([trimUnlessGpu]).
     */
    @Volatile
    var engine: PixelEngine = PixelEngine.NATIVE
        set(value) {
            val was = field
            field = value
            if (was == PixelEngine.GPU) trimUnlessGpu()
        }

    /** CPU workers for work someone waits on: one per large core. */
    @Volatile
    var threads: Int = defaultThreads(CpuCores.device, Runtime.getRuntime().availableProcessors())

    /** CPU workers for work nobody waits on yet. */
    @Volatile
    var laterThreads: Int = threads

    /** Whether workers are pinned to the large cores ([CpuCores]); off leaves placement to the system. */
    @Volatile
    var pinned: Boolean = true

    /** Whether the GPU's calling thread is pinned as a CPU worker would be ([pinned] aside); off leaves it to the system. */
    @Volatile
    var gpuPinned: Boolean = true

    /**
     * How pages shown on screen are resampled, by [PageClass]: calibration's picks
     * ([Tuning.screen]); a class left out goes as [engine] says.
     */
    @Volatile
    var screen: Map<PageClass, ScreenPick> = emptyMap()

    /**
     * The pick for pages shown of [pageClass] when it keeps the GPU's output on the GPU
     * ([resampleKept]); else null. Sharpened pages stay on the GPU only where the views sharpen
     * them as they draw them ([sharpensAtDraw]).
     */
    fun keeps(pageClass: PageClass): ScreenPick? =
        screen[pageClass]?.takeIf { it.kept && (pageClass != PageClass.SHARPENED || sharpensAtDraw) }

    /**
     * True where pages kept on the GPU unsharpened can be sharpened as they are drawn: Android
     * 13 and later (runtime shaders), until a view found its sharpening shader failing
     * ([drawSharpeningFailed]).
     */
    val sharpensAtDraw: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !drawSharpeningOff

    @Volatile
    private var drawSharpeningOff = false

    /** A view could not sharpen pages as it draws them: sharpened pages shown resample into software bitmaps from now on, sharpened on the CPU. */
    fun drawSharpeningFailed() {
        if (drawSharpeningOff) return
        drawSharpeningOff = true
        Log.w(TAG, "Sharpening as pages are drawn failed: sharpened pages go the usual way")
    }

    /** Forgets [drawSharpeningFailed]; for tests. */
    @VisibleForTesting
    internal fun forgetDrawSharpening() {
        drawSharpeningOff = false
    }

    /** How pages shown of each class were last resampled, as logged ([shown]). */
    private val shownHow = ConcurrentHashMap<PageClass, String>()

    /**
     * Logs how a page shown of [pageClass] was resampled ([how]: kept on the GPU, or the engine
     * of software bitmaps), once per change for each class.
     */
    fun shown(pageClass: PageClass, how: String) {
        if (shownHow.put(pageClass, how) != how) Log.i(TAG, "Pages shown ${pageClass.key}: $how")
    }

    /** Pins work nobody waits on to the little cores instead, for A/B runs (slower and, by the power model, costlier). */
    @Volatile
    internal var laterOnLittle: Boolean = false

    /** Pins every worker to the fastest cores alone ([CpuCores.prime]) instead, for A/B runs. */
    @Volatile
    internal var onPrime: Boolean = false

    /** The cores the workers are pinned to. */
    internal var cores: CpuCores? = null
        get() = field ?: CpuCores.device

    internal var kernels: PixelKernels? = null
        get() = field ?: LibPixels.takeIf { it.loaded }

    /**
     * Frees the buffers the GPU path keeps between jobs once memory runs low or the UI
     * hides ([trim]); true when [level] asks for it. From API 34 on, apps get
     * only [ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN] and
     * [ComponentCallbacks2.TRIM_MEMORY_BACKGROUND]; in front, [idleTrimMs] frees them.
     */
    fun onTrimMemory(level: Int): Boolean {
        @Suppress("DEPRECATION")
        if (level < ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) return false
        trim()
        return true
    }

    /**
     * Frees the buffers and compiled shaders the GPU path keeps between jobs ([PixelKernels.trim])
     * on the idle timer's thread: its GL calls take milliseconds, kept off the caller (the main
     * thread, say).
     */
    fun trim() {
        val k = kernels ?: return
        idleTimer.execute { k.trim(programs = true) }
    }

    /** Returns once the trims asked for so far ran. */
    @VisibleForTesting
    internal fun awaitTrims() {
        idleTimer.submit {}.get()
    }

    /** Milliseconds after the last GPU job at which the GPU path's buffers are freed. */
    @Volatile
    internal var idleTrimMs: Long = IDLE_TRIM_MS

    private val idleTimer by lazy {
        ScheduledThreadPoolExecutor(1) { r -> Thread(r, "resample-idle").apply { isDaemon = true } }
            .apply { removeOnCancelPolicy = true }
    }
    private val idleLock = Any()
    private var idleTrim: ScheduledFuture<*>? = null

    /**
     * Has [k] free the GPU path's buffers [idleTrimMs] from now, unless called again before;
     * its compiled shaders, kilobytes that take a compile to remake, stay.
     */
    private fun trimWhenIdle(k: PixelKernels) {
        synchronized(idleLock) {
            idleTrim?.cancel(false)
            idleTrim = idleTimer.schedule({ k.trim(programs = false) }, idleTrimMs, TimeUnit.MILLISECONDS)
        }
    }

    /**
     * False once the GPU path turned itself off for the process ([PixelKernels.gpuUsable]):
     * GPU jobs then go to the CPU at once.
     */
    val gpuUsable: Boolean
        get() = kernels?.gpuUsable() == true

    private val gpuOffNoted = AtomicBoolean()

    /** Logs once per process that GPU jobs go to the CPU. */
    private fun noteGpuOff() {
        if (gpuOffNoted.compareAndSet(false, true)) Log.w(TAG, "GPU path off for this process: GPU jobs go to the CPU")
    }

    private const val TAG = "NativeResampler"

    /** [trim]s unless pages are resampled on the GPU ([engine], [screen]), whose buffers serve them alone. */
    fun trimUnlessGpu() {
        if (engine != PixelEngine.GPU && screen.values.none { it.engine == PixelEngine.GPU }) trim()
    }

    /** A minute: page turns at reading pace keep the buffers, a pause frees them. */
    private const val IDLE_TRIM_MS = 60_000L

    /** One worker per large core; where speeds are unknown, at most 4. */
    internal fun defaultThreads(cores: CpuCores, processors: Int): Int =
        if (cores.known) cores.bigCount.coerceAtLeast(1) else minOf(4, processors).coerceAtLeast(1)

    /**
     * Resamples [window] of [src] into all of [dst] as [scaling] says, with [engine]; false
     * when it is [PixelEngine.KOTLIN] or native code cannot do it, so the caller uses
     * [Resampler]; with [fallback] false, also when the GPU was asked for and could not do it.
     * Throws [CancellationException] once [canceled], asked before each CPU band, a GPU job
     * and each of its chunks, returns true. [urgent] says, before each CPU band and once
     * before the GPU band, whether someone waits on the result. [workers] above 0 sets the
     * CPU workers whatever the urgency, [pin] whether they or the GPU's calling thread are
     * pinned, for timing a setup; null pins CPU workers as [pinned] says and the GPU's
     * caller as [gpuPinned] does.
     */
    fun resample(
        src: Bitmap,
        dst: Bitmap,
        window: Resampler.Window,
        linear: Boolean,
        scaling: Scaling,
        canceled: () -> Boolean = { false },
        engine: PixelEngine = this.engine,
        fallback: Boolean = true,
        urgent: () -> Boolean = Urgency.current(),
        workers: Int = 0,
        pin: Boolean? = null
    ): Boolean {
        if (engine == PixelEngine.KOTLIN || !fits(src) || !fits(dst)) return false
        val k = kernels ?: return false
        val ax = Resampler.axis(src.width, window.x, window.width, dst.width, scaling)
        val ay = Resampler.axis(src.height, window.y, window.height, dst.height, scaling)
        if (engine == PixelEngine.GPU) {
            val done = if (!k.gpuUsable()) {
                noteGpuOff()
                false
            } else {
                try {
                    run(k, src, dst, ax, ay, linear, gpu = true, canceled, urgent, workers, pin ?: gpuPinned)
                } finally {
                    trimWhenIdle(k)
                }
            }
            if (done) return true
            if (!fallback) return false
        }
        return run(k, src, dst, ax, ay, linear, gpu = false, canceled, urgent, workers, pin ?: pinned)
    }

    /**
     * [window] of [src] resampled on the GPU to [width] x [height] into a hardware bitmap
     * whose pixels stay on the GPU ([Bitmap.Config.HARDWARE]: drawn as is, never read by
     * the CPU); null when the GPU cannot keep its output here ([keepUsable]) or that is not
     * known yet ([findKeepLimit]: found in the background, so no page waits for it), this output
     * is past the size it can keep, or the job fails, so the caller resamples as [resample] does.
     * The same pixels as the GPU's [resample]. Cancellation, urgency and pinning as
     * [resample]'s GPU job.
     */
    fun resampleKept(
        src: Bitmap,
        window: Resampler.Window,
        width: Int,
        height: Int,
        linear: Boolean,
        scaling: Scaling,
        canceled: () -> Boolean = { false },
        urgent: () -> Boolean = Urgency.current(),
        pin: Boolean? = null
    ): Bitmap? {
        if (!fits(src)) return null
        val k = kernels ?: return null
        if (!k.gpuUsable()) return null
        val limit = keep?.takeIf { it.kernels === k }?.limit
        if (limit == null) {
            findKeepLimit(k)
            return null
        }
        // Past the largest side the driver can keep (or none): this page alone goes the usual way.
        if (width > limit || height > limit) return null
        val ax = Resampler.axis(src.width, window.x, window.width, width, scaling)
        val ay = Resampler.axis(src.height, window.y, window.height, height, scaling)
        if (canceled()) throw CancellationException("Resampling canceled")
        // No buffer for this page (memory short, say): it alone goes the usual way.
        val job = k.beginKept(src, width, height, linear)
        if (job == 0L) return null
        val made = keptJob(k, job, src, ax, ay, height, canceled, urgent, pin ?: gpuPinned)
        if (made == null) keptFailed(k) else keptFailures.set(0)
        return made
    }

    /**
     * Runs [job], a [PixelKernels.beginKept] job of [src] into [height] rows, and ends it: its
     * hardware bitmap, or null when it failed. Throws [CancellationException] once [canceled].
     */
    private fun keptJob(
        k: PixelKernels, job: Long, src: Bitmap, ax: Resampler.Axis, ay: Resampler.Axis, height: Int,
        canceled: () -> Boolean, urgent: () -> Boolean, pinning: Boolean
    ): Bitmap? {
        try {
            if (!k.axis(job, false, ax) || !k.axis(job, true, ay)) return null
            val band = try {
                k.gpuBand(job, 0, height, place(cores!!, pinning, urgent)) { canceled() }
            } catch (e: LinkageError) {
                PixelKernels.BAND_FAILED
            }
            return when (band) {
                PixelKernels.BAND_DONE -> k.keptBitmap(job, opaque = !src.hasAlpha())
                PixelKernels.BAND_CANCELED -> throw CancellationException("Resampling canceled")
                else -> null
            }
        } finally {
            k.end(job)
            trimWhenIdle(k)
        }
    }

    /** What [keepLimit] found for [kernels]: the largest side kept, 0 for none. */
    private class Keep(val kernels: PixelKernels, val limit: Int)

    /** [keepLimit]'s finding, for one kernels; reset by tests. */
    @Volatile
    private var keep: Keep? = null

    private val keepLock = Any()

    /** The thread finding [keepLimit] for the pages that ask ([findKeepLimit]); null before any did. */
    private var keepFinder: Thread? = null

    /** Finds [keepLimit] for [k] on a thread of its own, unless one is at it. */
    private fun findKeepLimit(k: PixelKernels) {
        synchronized(this) {
            if (keepFinder?.isAlive == true) return
            keepFinder = Thread({
                try {
                    keepLimit(k)
                } catch (t: Throwable) {
                    Log.w(TAG, "Finding whether output can stay on the GPU failed", t)
                    keep = Keep(k, 0)
                }
            }, "resample-keep").apply {
                isDaemon = true
                start()
            }
        }
    }

    /** Returns once the finding [resampleKept] last started, if any, is done. */
    @VisibleForTesting
    internal fun awaitKeepFound() {
        synchronized(this) { keepFinder }?.join()
    }

    /** Kept jobs that failed in a row since the last one that did not. */
    private val keptFailures = AtomicInteger()

    /** Kept jobs failing in a row that stop [resampleKept] for the process, as the native GPU path stops itself after as many. */
    private const val KEEP_FAILURES_OFF = 3

    /**
     * Whether GPU jobs can keep their output on the GPU with [k] ([keepLimit]); blocks the
     * first time while GPU jobs run. Never on the main thread.
     */
    internal fun keepUsable(k: PixelKernels? = kernels): Boolean = k != null && keepLimit(k) > 0

    /**
     * The largest side of an output [k] can keep on the GPU, 0 for none: [PixelKernels.gpuKeepLimit],
     * then, once, [keepsExactly] (none when it fails); found once per kernels, then remembered.
     */
    private fun keepLimit(k: PixelKernels): Int {
        keep?.let { if (it.kernels === k) return it.limit }
        synchronized(keepLock) {
            keep?.let { if (it.kernels === k) return it.limit }
            val limit = k.gpuKeepLimit().let { if (it > 0 && !keepsExactly(k)) 0 else it }
            keptFailures.set(0)
            keep = Keep(k, limit)
            return limit
        }
    }

    /**
     * After a kept job failed: stops [resampleKept] for the process when keeping itself broke
     * (the native side gave it up: a bind failed, [PixelKernels.gpuKeepLimit] 0) or
     * [KEEP_FAILURES_OFF] jobs failed in a row; otherwise only that page went the usual way.
     */
    private fun keptFailed(k: PixelKernels) {
        if (keptFailures.incrementAndGet() < KEEP_FAILURES_OFF && k.gpuKeepLimit() > 0) return
        keep = Keep(k, 0)
        Log.w(TAG, "GPU jobs keeping their output failed: pages resample the usual way")
    }

    /**
     * True when kept jobs on [k] give exactly the pixels of the GPU copying its output back,
     * on [SELF_CHECKS], each kept output read back once ([BitmapUtils.readBack]): a driver
     * that stores into the buffer wrongly, with no error, would otherwise show broken pages.
     */
    private fun keepsExactly(k: PixelKernels): Boolean {
        val failed = SELF_CHECKS.firstOrNull { !keepsExactly(k, it) } ?: return true
        Log.w(TAG, "Kept output differs from the copied one (${failed.width}x${failed.height}): output not kept on the GPU")
        return false
    }

    private fun keepsExactly(k: PixelKernels, check: SelfCheck): Boolean {
        val src = check.source()
        val copied = Bitmap.createBitmap(check.width, check.height, Bitmap.Config.ARGB_8888, src.hasAlpha())
        var kept: Bitmap? = null
        var read: Bitmap? = null
        try {
            val ax = Resampler.axis(src.width, 0.0, src.width.toDouble(), check.width, Scaling.DEFAULT)
            val ay = Resampler.axis(src.height, 0.0, src.height.toDouble(), check.height, Scaling.DEFAULT)
            if (!run(k, src, copied, ax, ay, check.linear, gpu = true, { false }, { true }, 0, gpuPinned)) return false
            val job = k.beginKept(src, check.width, check.height, check.linear)
            if (job == 0L) return false
            kept = keptJob(k, job, src, ax, ay, check.height, { false }, { true }, gpuPinned) ?: return false
            read = BitmapUtils.readBack(kept)
            return samePixels(read, copied)
        } catch (e: RuntimeException) {
            Log.w(TAG, "Checking kept output failed", e)
            return false
        } finally {
            src.recycle()
            copied.recycle()
            kept?.recycle()
            read?.recycle()
        }
    }

    /** True when [a] and [b] hold the same bytes: ARGB_8888 pixels held premultiplied alike. */
    private fun samePixels(a: Bitmap, b: Bitmap): Boolean {
        if (a.width != b.width || a.height != b.height || a.config != b.config || a.byteCount != b.byteCount) return false
        val x = ByteBuffer.allocate(a.byteCount)
        val y = ByteBuffer.allocate(b.byteCount)
        a.copyPixelsToBuffer(x)
        b.copyPixelsToBuffer(y)
        x.rewind()
        y.rewind()
        return x == y
    }

    /**
     * A [width] x [height] resample of a noise page [srcW] x [srcH] ([seed]; translucent
     * unless [opaque]) that [keepsExactly] runs both ways.
     */
    private class SelfCheck(val srcW: Int, val srcH: Int, val width: Int, val height: Int, val linear: Boolean, val opaque: Boolean, val seed: Int) {
        fun source(): Bitmap {
            val r = Random(seed)
            val pixels = IntArray(srcW * srcH) { (if (opaque) 0xFF else r.nextInt(256)) shl 24 or r.nextInt(1 shl 24) }
            return Bitmap.createBitmap(srcW, srcH, Bitmap.Config.ARGB_8888, !opaque).apply { setPixels(pixels, 0, srcW, 0, 0, srcW, srcH) }
        }
    }

    /**
     * Shrinking translucent pixels in linear light, enlarging, a tall output the GPU makes in
     * several chunks (over its 1024 rows a chunk), and two as wide as pages shown, where drivers
     * tile or compress a buffer as they do a page's: one shrunk, one enlarged and translucent to
     * a width no multiple of 64 pixels.
     */
    private val SELF_CHECKS = listOf(
        SelfCheck(61, 47, 17, 13, linear = true, opaque = false, seed = 1),
        SelfCheck(23, 31, 40, 57, linear = false, opaque = true, seed = 2),
        SelfCheck(9, 2300, 5, 1100, linear = false, opaque = true, seed = 3),
        SelfCheck(2400, 160, 1200, 80, linear = false, opaque = true, seed = 4),
        SelfCheck(1500, 120, 1849, 148, linear = false, opaque = false, seed = 5)
    )

    /** Forgets what [keepUsable] found; for tests. */
    @VisibleForTesting
    internal fun forgetKeep() {
        awaitKeepFound()
        keep = null
        keptFailures.set(0)
    }

    /**
     * Sharpens [dst] in place by [amount] ([Rcas]) with native code on the CPU, whatever
     * [engine] resampled it, [rim]'s strips past its edges; false, with [dst] untouched, when
     * [engine] is [PixelEngine.KOTLIN] or native code cannot, so the caller uses [Rcas].
     * Bands, workers and their cores as a CPU resample's ([urgent], [workers], [pin]).
     * Throws [CancellationException] once [canceled], asked before each band, returns true.
     */
    fun sharpen(
        dst: Bitmap,
        amount: Float,
        rim: Rcas.Rim<Bitmap> = Rcas.Rim(),
        canceled: () -> Boolean = { false },
        engine: PixelEngine = this.engine,
        urgent: () -> Boolean = Urgency.current(),
        workers: Int = 0,
        pin: Boolean? = null
    ): Boolean {
        if (engine == PixelEngine.KOTLIN || !fits(dst) || !listOfNotNull(rim.top, rim.bottom, rim.left, rim.right).all(::fits)) return false
        val k = kernels ?: return false
        val now = (if (workers > 0) workers else threads).coerceAtLeast(1)
        val later = (if (workers > 0) workers else laterThreads).coerceAtLeast(1)
        val most = maxOf(now, later)
        val bands = minOf(dst.height, most * SHARPEN_BANDS_PER_WORKER)
        val job = k.sharpenBegin(dst, rim, amount, bands, most)
        if (job == 0L) return false
        val c = cores!!
        val pinning = pin ?: pinned
        try {
            Resampler.inBands(bands, most, canceled, { if (urgent()) now else later }) { worker, b0, b1 ->
                for (b in b0 until b1) {
                    // Only a bad request fails; the bands done stay sharpened, so none is redone.
                    if (!k.sharpenBand(job, worker, b, place(c, pinning, urgent))) Log.w(TAG, "Sharpening band $b failed")
                }
                true
            }
        } finally {
            k.sharpenEnd(job)
        }
        return true
    }

    /** Bands per sharpening worker, as a resample has: a few even out uneven progress. */
    private const val SHARPEN_BANDS_PER_WORKER = 3

    /** True for ARGB_8888 pixels held premultiplied, as an opaque bitmap's are too (it reports them as not). */
    private fun fits(b: Bitmap) = b.config == Bitmap.Config.ARGB_8888 && (b.isPremultiplied || !b.hasAlpha())

    /** One job on [k], a GPU one as a single band; false when it could not start or a band failed. */
    private fun run(
        k: PixelKernels, src: Bitmap, dst: Bitmap, ax: Resampler.Axis, ay: Resampler.Axis, linear: Boolean, gpu: Boolean,
        canceled: () -> Boolean, urgent: () -> Boolean, workers: Int, pinning: Boolean
    ): Boolean {
        val now = (if (workers > 0) workers else threads).coerceAtLeast(1)
        val later = (if (workers > 0) workers else laterThreads).coerceAtLeast(1)
        val most = if (gpu) 1 else maxOf(now, later)
        val c = cores!!
        // A GPU job waits for the one before it and sets up the GPU before its band asks.
        if (gpu && canceled()) throw CancellationException("Resampling canceled")
        val job = k.begin(src, dst, linear, most, gpu)
        if (job == 0L) return false
        try {
            if (!k.axis(job, false, ax) || !k.axis(job, true, ay)) return false
            if (gpu) {
                // A native library that does not match its Kotlin side fails the GPU job alone.
                val band = try {
                    k.gpuBand(job, 0, dst.height, place(c, pinning, urgent)) { canceled() }
                } catch (e: LinkageError) {
                    PixelKernels.BAND_FAILED
                }
                return when (band) {
                    PixelKernels.BAND_DONE -> true
                    PixelKernels.BAND_CANCELED -> throw CancellationException("Resampling canceled")
                    else -> false
                }
            }
            val failed = AtomicBoolean()
            try {
                Resampler.inBands(dst.height, most, canceled, { if (urgent()) now else later }) { worker, y0, y1 ->
                    k.band(job, worker, y0, y1, place(c, pinning, urgent)).also { if (!it) failed.set(true) }
                }
            } catch (e: CancellationException) {
                if (!failed.get()) throw e
            }
            return !failed.get()
        } finally {
            k.end(job)
        }
    }

    /** The cores of [c] a band runs on: 0 (any) unless [pinning], else as [onPrime], [laterOnLittle] and [urgent] say. */
    private fun place(c: CpuCores, pinning: Boolean, urgent: () -> Boolean): Long =
        if (!pinning) 0L else if (onPrime) c.prime else if (laterOnLittle && !urgent()) c.little else c.big
}
