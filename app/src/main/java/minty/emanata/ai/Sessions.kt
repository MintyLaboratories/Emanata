package minty.emanata.ai

import android.app.ActivityManager
import android.content.Context
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.CancellationException
import kotlin.math.max
import kotlin.math.min

/** Why a model does not open, or is not taken in ([ModelCheck]). */
enum class ModelRefusal {
    /** The inference library does not load on this device. */
    RUNTIME,

    /** The files do not load as an ncnn model, or do not belong together. */
    NOT_LOADED,

    /** Layers mix the whole tile ([ModelParam.wholeTileLayers]): tiles would show. */
    WHOLE_TILE,

    /** It fails on an RGB tile. */
    DOES_NOT_RUN,

    /** Its output is not its input enlarged a whole number of times, less a fixed edge. */
    SHAPE,

    /** Its output depends on content too far away for tiles to share. */
    REACH,

    /** It needs more memory than the device can spare ([ModelMemory]). */
    MEMORY,

    /** It would take longer than the reader ever gives a page, or checking it took too long. */
    TOO_SLOW
}

/**
 * A model opened ([session]), or why not ([refusal]; for memory, the [bytes] it would need,
 * weights included, and the [limit] it would pass; 0 when unknown).
 */
internal class Opening(val session: Session?, val refusal: ModelRefusal?, val bytes: Long = 0, val limit: Long = 0) {
    companion object {
        fun refused(why: ModelRefusal, bytes: Long = 0, limit: Long = 0) = Opening(null, why, bytes, limit)
    }
}

/**
 * The memory a model may take: its weights and the working memory of its tiles, on the GPU
 * and the CPU alike (a phone's GPU shares its RAM). A model needing more is refused: past
 * this, 4x ESRGAN-class models opened to 2 GB and more and the system ended the app.
 */
object ModelMemory {
    /** The share of the device's memory a model may take. */
    const val SHARE = 8

    /** The share of the memory available when a model opens that it may take. */
    const val AVAILABLE_SHARE = 2

    /** The budget for [total] bytes of memory, [available] of them free now. */
    fun budget(total: Long, available: Long): Long = min(total / SHARE, available / AVAILABLE_SHARE)

    /** Times its file's size, at most, that a model's weights are taken to hold: ncnn's fast 3x3 convolutions transform them to up to about 7 times. */
    const val MAX_WEIGHT_GROWTH = 8

    /**
     * The bytes a model's weights hold: as [measured] while it opened ([TileModel.weightBytes]),
     * within what its [file] can come to: no less than the file (half of it in fp16 on the
     * [gpu]), no more than [MAX_WEIGHT_GROWTH] times it, other threads' allocations aside.
     */
    fun weights(measured: Long, file: Long, gpu: Boolean): Long =
        measured.coerceIn(if (gpu) file / 2 else file, max(file, 1L) * MAX_WEIGHT_GROWTH)

    /** The most [of] ever gives on this device, all its memory free. */
    fun most(context: Context): Long {
        val info = ActivityManager.MemoryInfo()
        (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(info)
        return budget(info.totalMem, info.totalMem)
    }

    /** The budget on this device now. */
    fun of(context: Context): Long {
        val info = ActivityManager.MemoryInfo()
        (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(info)
        return budget(info.totalMem, info.availMem)
    }
}

/** What a model's ncnn `.param` text says about tiling it. */
object ModelParam {
    /** Channels assumed when the model's layers cannot be read. */
    const val DEFAULT_WIDEST = 64

    private val CONVOLUTIONS = setOf("Convolution", "ConvolutionDepthWise", "Deconvolution", "DeconvolutionDepthWise")

    /** Layers that always mix the whole tile: reductions, fully connected layers, per-image normalizations. */
    private val WHOLE_TILE = setOf("Reduction", "InnerProduct", "InstanceNorm", "GroupNorm")

    /** A layer line's type, name and `key=value` parameters; null for the header lines. */
    private class Layer(val type: String, val name: String, val params: Map<String, String>)

    private fun layers(param: String): Sequence<Layer> = param.lineSequence().mapNotNull { line ->
        val parts = line.trim().split(Regex("\\s+"))
        if (parts.size < 4 || parts[0].first().isDigit()) return@mapNotNull null
        val params = parts.filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=') }
        Layer(parts[0], parts[1], params)
    }

    /** The most output channels of any convolution; [DEFAULT_WIDEST] when there is none. */
    fun widest(param: String): Int {
        val most = layers(param).filter { it.type in CONVOLUTIONS }.mapNotNull { it.params["0"]?.toIntOrNull() }.maxOrNull() ?: 0
        return if (most > 0) most else DEFAULT_WIDEST
    }

    /**
     * Names of the layers whose output depends on the whole tile rather than on nearby pixels:
     * global or adaptive pooling (squeeze-excitation blocks, as in Real-CUGAN), reductions,
     * fully connected layers and normalizations over the whole image. Tiles of such a model
     * differ by their content however much they overlap.
     */
    fun wholeTileLayers(param: String): List<String> = layers(param).filter { l ->
        when (l.type) {
            "Pooling" -> l.params["4"] == "1" || l.params["7"] == "1"
            "Normalize" -> l.params["0"] == "1"
            else -> l.type in WHOLE_TILE
        }
    }.map { it.name }.toList()
}

/**
 * Tile sizes: the largest whose working memory fits the budget and whose largest feature map
 * fits one GPU buffer, no larger than a cap unless the margins would leave too little core.
 * A tile's memory is estimated from the model's widest layer, as if every feature map were at
 * output resolution, three at a time: an upper bound for upscalers, whose last layers work at
 * output resolution.
 */
object TileSizing {
    /** Sizes tried, largest first. */
    val SIZES = intArrayOf(512, 384, 256, 192, 128, 96, 64)

    /**
     * The cap by default: on the reference tablet's GPU, a 2x compact model ran a
     * 1000 x 1500 page fastest in 192-pixel tiles (5.4 s in fp16; 128: 11.8 s, 256: 5.8 s, 384: 6.0 s),
     * with the least GPU memory of the fast sizes and 77 ms between chances to stop. Models
     * with candidates past it ([TileTuning]) may take larger tiles on the GPU.
     */
    const val DEFAULT_MAX = 192

    /**
     * The sizes a catalog model's GPU tiles are chosen among on the device, where they fit:
     * screened by timing, chosen by pages ([TileTiming]). On the reference tablet a 1000 x 1500
     * page took CuNNy 8x32 DS 2.9 s in 192 px tiles and 1.4 s in 384 px ones, ArtCNN C4F32 DS
     * 2.0 s and 1.5 s in 512 px ones, while OpenComic AI's compact 2x upscaler was fastest in
     * 192 px tiles.
     */
    val CANDIDATES = listOf(192, 256, 384, 512)

    /** Share of the GPU's memory budget one tile may take. */
    const val GPU_SHARE = 4

    /** Host memory one tile may take on the CPU. */
    const val CPU_BUDGET_BYTES = 256L shl 20

    /** The least share of a tile's input area its core may keep before a size past the cap is taken. */
    const val MIN_KEPT = 0.5

    /** Estimated working bytes per input pixel of a tile, in fp32. */
    fun bytesPerPixel(widest: Int, scale: Int): Long = widest.toLong() * 4 * 3 * scale * scale

    /** Working bytes per input pixel to plan by: the estimate, or [measured] when that is more. */
    fun bytesPerPixel(widest: Int, scale: Int, measured: Long): Long = max(bytesPerPixel(widest, scale), measured)

    /** Bytes of a [size] tile's largest feature map: [widest] channels at output resolution, [elementBytes] each. */
    fun largestMap(size: Int, widest: Int, scale: Int, elementBytes: Int): Long {
        val side = size.toLong() * scale
        return widest.toLong() * side * side * elementBytes
    }

    /**
     * Times what a tile uses at once that ncnn's pool is taken to hold for it. Measured on a
     * PC's GPU: up to 1.4, for waifu2x vgg_7 in 384 px tiles and compact models in smaller ones.
     * Computed for vgg_7: 1.3 (a 512 px tile, 397 MB) to 1.4 (256 px, 94 MB), and past this only
     * for tiles of 51 MB or less, up to 4 times (the pool's blocks are 16 MB at least). Other
     * models may differ.
     */
    const val POOL_GROWTH = 1.6

    /** True when the pool's buffers for a tile that uses [peakBytes] at once may pass [budgetBytes], which the tile itself fits. */
    fun tight(peakBytes: Long, budgetBytes: Long): Boolean = peakBytes * POOL_GROWTH > budgetBytes

    /** The share of a [size] tile's input area its core keeps for [geometry]. */
    fun kept(size: Int, geometry: Geometry): Double {
        val core = TilePlan.core(size, geometry).coerceAtLeast(0).toDouble()
        return core * core / (size.toDouble() * size)
    }

    /**
     * Sizes to use, best first, then each smaller one that also fits: all fit [budgetBytes]
     * (at the estimate's bytes per pixel, or the [measured] ones when more), keep each feature
     * map within [maxBufferBytes] (at [elementBytes] per value) and leave [geometry] a core.
     * The best is the largest up to [max], or, when its core keeps less than [MIN_KEPT] of it,
     * the smallest larger one that keeps that much (else the largest). With [measuredOnly] and
     * [measured] known, the measured bytes alone count, for memory and for the largest map
     * (a model whose features shrink, which the estimate would overstate many times).
     */
    fun candidates(
        budgetBytes: Long,
        widest: Int,
        geometry: Geometry,
        max: Int = DEFAULT_MAX,
        maxBufferBytes: Long = Long.MAX_VALUE,
        elementBytes: Int = 4,
        measured: Long = 0,
        measuredOnly: Boolean = false
    ): List<Int> {
        val only = measuredOnly && measured > 0
        val per = if (only) measured else bytesPerPixel(widest, geometry.scale, measured)
        val limit = BufferLimit(maxBufferBytes, widest, elementBytes)
        val fit = SIZES.filter {
            val bytes = it.toLong() * it * per
            bytes <= budgetBytes && if (only) bytes <= maxBufferBytes && TilePlan.fits(it, geometry) else TilePlan.fits(it, geometry, limit)
        }
        if (fit.isEmpty()) return emptyList()
        val capped = fit.firstOrNull { it <= max }
        val best = if (capped != null && kept(capped, geometry) >= MIN_KEPT) capped else fit.lastOrNull { kept(it, geometry) >= MIN_KEPT } ?: fit.first()
        return fit.filter { it <= best }
    }

    /** The best of [candidates]; null when none fits. */
    fun pick(
        budgetBytes: Long,
        widest: Int,
        geometry: Geometry,
        max: Int = DEFAULT_MAX,
        maxBufferBytes: Long = Long.MAX_VALUE,
        elementBytes: Int = 4,
        measured: Long = 0,
        measuredOnly: Boolean = false
    ): Int? = candidates(budgetBytes, widest, geometry, max, maxBufferBytes, elementBytes, measured, measuredOnly).firstOrNull()
}

/**
 * Opens models as [Session]s. Every model is first opened on the CPU, in fp32, where its
 * [Geometry] is measured ([ModelProbe.measure]): its true reach, free of fp16 rounding. On the
 * GPU it is then opened and checked at its tile size ([ModelProbe.verify]), against tiles
 * meeting elsewhere and against the CPU's output:
 * - seams of rounding noise in fp16 (content past the measured reach, too faint to count in
 *   fp32, rounds differently in each tile): a margin wider by [TilePlan.ALIGN], up to
 *   [MAX_WIDENINGS] times while that keeps fp16 the cheaper per pixel ([FP16_SPEEDUP]), else
 *   a smaller size at the measured margin where pages explore sizes, else fp32;
 * - any other seams, or output unlike the CPU's (a feature map past what the GPU addresses,
 *   broken arithmetic): the next smaller size, then fp32.
 * A model no GPU setup passes runs on the CPU. With [TileTuning.engines], the first GPU setup that
 * passes is then timed against the CPU (the GPU by its pages where they chose its tile size),
 * and a CPU [EngineTiming.CPU_FASTER] times as fast ([EngineTiming.pick]) runs the model's next
 * pages on trial, whose time decides ([EngineTiming.tried]); a CPU is kept once two such trials
 * at least an hour apart held, the GPU running the opens between them; the outcome is kept per GPU,
 * precision and [TileTuning.key], so later opens go straight to the engine chosen. Opening runs alone,
 * as a page does ([TileEngine]).
 *
 * Memory: the model's weights and its tiles' working memory stay within the memory it is
 * given ([ModelMemory]). Weights count as loading them took ([ModelMemory.weights]), the CPU's
 * and the GPU's copies both while the GPU is checked. Measuring counts what each run holds and
 * stops before a run that would need more ([ModelProbe.probe]); tiles are sized by the larger
 * of the estimate and the measured bytes per pixel; on the GPU, a size whose check held more
 * is passed over.
 */
internal object Sessions {
    private const val TAG = "AiSessions"

    /**
     * fp16's speed over fp32 per GPU tile, as measured on the reference tablet (1.95 times): a
     * wider fp16 margin pays while its tiles keep more than 1 / this of what fp32's keep.
     */
    const val FP16_SPEEDUP = 2.0

    /** Times an fp16 margin is widened for seams before fp32 is taken instead. */
    const val MAX_WIDENINGS = 3

    /**
     * [files] opened through [runtime] ([attempt]); null when it does not open.
     */
    fun open(
        runtime: InferenceRuntime,
        files: ModelFiles,
        threads: Int,
        gpu: Boolean = true,
        maxTile: Int = TileSizing.DEFAULT_MAX,
        fp16: Boolean = true,
        memoryBytes: Long = Long.MAX_VALUE,
        canceled: () -> Boolean = { false },
        tuning: TileTuning? = null,
        clock: () -> Long = SystemClock::elapsedRealtime,
        hold: () -> Boolean = { false },
        untiled: Untiled? = null
    ): Session? = attempt(runtime, files, threads, gpu, maxTile, fp16, memoryBytes, canceled, tuning, clock, hold, untiled).session

    /**
     * [files] opened through [runtime]: on the GPU when [gpu] and one is usable, in fp16 when
     * [fp16] and the GPU has it and the model passes in it, else on [threads] CPU threads; tiles
     * at most [maxTile] unless the margins call for more; weights and working memory within
     * [memoryBytes]. Refused when the model loads or measures nowhere, mixes the whole tile
     * ([ModelParam.wholeTileLayers]), or no tile fits its memory. Throws
     * [java.util.concurrent.CancellationException] once [canceled], checked between runs.
     *
     * With [tuning], GPU tiles may be larger, up to its largest candidate: the size this device's
     * pages chose for the model before; else the candidates [TileTiming] screens by timing them
     * by [clock] (timing waits while [hold], the reader moving), each checked, and the session's
     * pages explore them and choose one ([TileTiming.heard]); else [maxTile]'s sizes, as
     * without. A size past [maxTile] that fails to run is remembered as too
     * large ([TileChoice.ceiling]), also when the app ends while it runs for the first time.
     * A model that fails its checks in fp16 at every size is opened in fp32 from then on
     * ([TileTuning.fp16Fails]). With its [TileTuning.engines], the GPU setup that passed is timed
     * against the CPU once under a key ([choose]: at the first open, or for sizes pages explore,
     * the first open after the size they chose has its pace), and again for the CPU's second
     * trial once due ([EngineTiming.secondTrialDue]); where the CPU won, later opens skip the
     * GPU, its pages on trial first ([trialHearer]). A failed timing (other than a
     * cancel) keeps the GPU and nothing else. CPU tiles are sized as without [tuning] (at most
     * [maxTile], in the CPU's memory), never by the GPU's tile choice.
     *
     * With [untiled] (a 1x model the catalog marks): its reach is taken as given where the probe
     * cannot settle it, tiles are the largest that fit by the measured bytes per pixel (up to
     * [TileSizing.SIZES]' largest), and on the GPU a page whose working memory fits the budget
     * one tile may take runs in one go, a larger one in the fewest large pieces that do
     * ([Session.pieces]).
     */
    fun attempt(
        runtime: InferenceRuntime,
        files: ModelFiles,
        threads: Int,
        gpu: Boolean = true,
        maxTile: Int = TileSizing.DEFAULT_MAX,
        fp16: Boolean = true,
        memoryBytes: Long = Long.MAX_VALUE,
        canceled: () -> Boolean = { false },
        tuning: TileTuning? = null,
        clock: () -> Long = SystemClock::elapsedRealtime,
        hold: () -> Boolean = { false },
        untiled: Untiled? = null
    ): Opening = TileEngine.exclusive(canceled) {
        openAlone(runtime, files, threads, gpu, maxTile, fp16, memoryBytes, canceled, tuning, clock, hold, untiled)
    }

    private fun openAlone(
        runtime: InferenceRuntime, files: ModelFiles, threads: Int, gpu: Boolean, tileCap: Int, fp16: Boolean,
        memoryBytes: Long, canceled: () -> Boolean, tuning: TileTuning?, clock: () -> Long, hold: () -> Boolean, untiled: Untiled?
    ): Opening {
        val maxTile = if (untiled != null) TileSizing.SIZES.max() else tileCap
        val only = untiled != null
        if (!runtime.available) return Opening.refused(ModelRefusal.RUNTIME)
        val name = files.param.name
        val param = runCatching { files.param.readText() }.getOrNull()
        val whole = param?.let(ModelParam::wholeTileLayers).orEmpty()
        if (whole.isNotEmpty()) {
            Log.w(TAG, "$name: output depends on the whole tile (${whole.joinToString()}), so tiles would show; not opened")
            return Opening.refused(ModelRefusal.WHOLE_TILE)
        }
        val widest = param?.let(ModelParam::widest) ?: ModelParam.DEFAULT_WIDEST
        val file = files.bin.length()
        if (file >= memoryBytes) {
            Log.w(TAG, "$name: weights alone (${file shr 20} MB) take the ${memoryBytes shr 20} MB a model may")
            return Opening.refused(ModelRefusal.MEMORY, file, memoryBytes)
        }
        val cpu = runtime.open(files, false, threads, false) ?: return Opening.refused(ModelRefusal.NOT_LOADED)
        var keepCpu = false
        try {
            // Weights as the CPU holds them; what is left is for tiles.
            val weights = ModelMemory.weights(cpu.weightBytes(), file, gpu = false)
            Log.i(TAG, "$name: weights take ${weights shr 20} MB on the CPU (file ${file shr 20} MB)")
            if (weights >= memoryBytes) {
                Log.w(TAG, "$name: weights alone (${weights shr 20} MB) take the ${memoryBytes shr 20} MB a model may")
                return Opening.refused(ModelRefusal.MEMORY, weights, memoryBytes)
            }
            val work = memoryBytes - weights
            val t0 = SystemClock.elapsedRealtime()
            val probed = try {
                ModelProbe.probe(cpu, canceled, work, untiled?.reach ?: 0)
            } catch (e: ModelProbe.Unfit) {
                Log.w(TAG, "$name: cannot measure: ${e.message}")
                return Opening.refused(e.reason, if (e.bytes > 0) weights + e.bytes else 0, memoryBytes)
            }
            val geometry = probed.geometry
            val measured = probed.bytesPerPixel
            Log.i(TAG, "$name: $geometry, ${measured / 1024} KB per input pixel, measured on the CPU (${SystemClock.elapsedRealtime() - t0} ms)")
            val size = TileSizing.pick(min(TileSizing.CPU_BUDGET_BYTES, work), widest, geometry, maxTile, measured = measured, measuredOnly = only)
            val info = if (gpu) runtime.gpu() else null
            // The CPU's output to check the GPU's against, in tiles the CPU's memory holds when any does; the smallest for an untiled model, whose tiles are slow.
            val reference = if (only) {
                TileSizing.candidates(min(TileSizing.CPU_BUDGET_BYTES, work), widest, geometry, maxTile, measured = measured, measuredOnly = true).lastOrNull()
            } else size ?: TileSizing.SIZES.lastOrNull {
                TilePlan.fits(it, geometry) && it.toLong() * it * TileSizing.bytesPerPixel(widest, geometry.scale, measured) <= work
            }
            // The GPU timed against the CPU where tiles can run on both: not for an untiled model, whose GPU pages run whole.
            val engines = tuning?.takeIf { it.engines != null && !only && size != null }
            // The GPU and precision whose engine choice keeps the CPU on trial: its pages decide.
            var trial: Pair<String, String>? = null
            if (info != null && reference != null) {
                val usual = if (fp16 && info.fp16 && tuning?.fp16Fails(info.name) != true) "fp16" else "fp32"
                val before = engines?.engine(info.name, usual)
                if (before?.engine == Engine.CPU) {
                    Log.i(TAG, "$name: on the CPU, as timed against the GPU in $usual before ($before)")
                    if (before.onTrial) trial = info.name to usual
                } else {
                    val s = onGpu(runtime, files, threads, info, geometry, widest, maxTile, fp16 && info.fp16, cpu, reference, memoryBytes, weights, measured, canceled, tuning, clock, hold, only)
                    if (s != null) {
                        if (engines == null || size == null) return Opening(s, null)
                        val precision = if (s.fp16) "fp16" else "fp32"
                        val choice = try {
                            val kept = engines.engine(info.name, precision)
                            val timing = engines.engines!!
                            if (kept != null && !EngineTiming.secondTrialDue(kept, timing.wallClock(), timing.trialGapMs)) kept
                            else choose(engines, s, cpu, geometry, size, info, precision, name, engines.candidates.any { it > maxTile }, clock, canceled, hold, kept)
                        } catch (e: CancellationException) {
                            s.close()
                            throw e
                        } catch (e: InterruptedException) {
                            // The interrupt stays set for the caller; nothing kept, as for a cancel.
                            Thread.currentThread().interrupt()
                            Log.w(TAG, "$name: interrupted while timing the GPU against the CPU; on the GPU")
                            null
                        } catch (e: Exception) {
                            Log.w(TAG, "$name: timing the GPU against the CPU failed (${e.message}); on the GPU, kept", e)
                            engines.engineChosen(info.name, precision, EngineChoice.untimed(s.size, 0))
                            null
                        } catch (e: OutOfMemoryError) {
                            Log.w(TAG, "$name: timing the GPU against the CPU ran out of memory; on the GPU, kept")
                            engines.engineChosen(info.name, precision, EngineChoice.untimed(s.size, 0))
                            null
                        } catch (e: Throwable) {
                            s.close()
                            throw e
                        }
                        if (choice?.engine != Engine.CPU) return Opening(s, null)
                        s.close()
                        if (choice.onTrial) trial = info.name to precision
                    } else {
                        Log.w(TAG, "$name: not usable on the GPU, running on the CPU")
                    }
                }
            }
            if (size == null) {
                val smallest = TileSizing.SIZES.lastOrNull { TilePlan.fits(it, geometry) }
                val need = smallest?.let { weights + it.toLong() * it * TileSizing.bytesPerPixel(widest, geometry.scale, measured) } ?: 0
                Log.w(TAG, "$name: no tile fits $geometry in ${min(TileSizing.CPU_BUDGET_BYTES, work) shr 20} MB")
                return Opening.refused(ModelRefusal.MEMORY, need, weights + min(TileSizing.CPU_BUDGET_BYTES, work))
            }
            cpu.trim()
            val paced = trial?.let { (gpuName, precision) -> trialHearer(engines!!, gpuName, precision, name, size, TileTiming.tilesFor(TileTiming.PAGE, size, geometry)) }
            return Opening(Session(cpu, geometry, size, paced = paced), null).also { keepCpu = true }
        } finally {
            if (!keepCpu) cpu.close()
        }
    }

    /**
     * The engine for model [name] whose GPU [session] passed its checks in [precision] on GPU
     * [info], against [cpu] in [cpuSize] px tiles at [geometry], kept ([TileTuning.engineChosen]).
     * Where pages explore the model's GPU sizes ([explores]: its tiles pass [maxTile] on this
     * device), the GPU's page time is its pages' in the size they chose ([TileTiming.pageMsOf]),
     * once that size has the pages that set its pace ([TileChoice.needs] plus
     * [TileTiming.BASE_PAGES]); until then nothing is timed and the GPU runs. A timing burst in
     * another size than pages run misjudged the GPU. Else the GPU's timing counts, in the size
     * of [gpuSizeToTime]. Either way the GPU is timed by [timing]'s [TileTuning.engines]
     * ([EngineTiming.time]) for its CPU time, then the CPU, cut off once it falls behind. A CPU
     * the timing picks is on trial ([EngineChoice.onTrial]): its pages decide ([trialHearer]).
     * A GPU whose timing fails is kept untimed ([EngineChoice.untimed]). Null when nothing was kept: pages still explore.
     *
     * With [held] (a first trial that held, [EngineChoice.heldAt], now due its second): the
     * GPU's figure is its timing now, in the size pages chose, not its pages' figure, which
     * came from the moment the first trial was judged against; once more, a CPU the timing
     * picks goes on trial, the first trial's time kept, and one it does not pick, or a timing
     * that fails, leaves the GPU for good. While pages explore again, [held] is kept as it is.
     */
    private fun choose(
        timing: TileTuning, session: Session, cpu: TileModel, geometry: Geometry, cpuSize: Int, info: GpuInfo, precision: String, name: String,
        explores: Boolean, clock: () -> Long, canceled: () -> Boolean, hold: () -> Boolean, held: EngineChoice? = null
    ): EngineChoice? {
        val engines = timing.engines ?: return null
        val tiles = timing.choices.get(timing.slotKey(info.name, precision))
        val chosen = tiles.size.takeIf { it > 0 && it in session.sizes }
        val paced = chosen?.takeIf { (tiles.pages[it]?.size ?: 0) >= tiles.needs(it) + TileTiming.BASE_PAGES }
        val paged = paced?.takeIf { held == null }?.let { TileTiming.pageMsOf(tiles, it, session.geometryFor(it)) }
        if (held != null && explores && chosen == null && (tiles.exploring || tiles.size > 0)) return held
        if (held == null && explores && paged == null && (tiles.exploring || tiles.size > 0)) {
            Log.i(TAG, "$name: $precision on the GPU; timed against the CPU once pages chose its tile size and its pace")
            return null
        }
        val t0 = clock()
        val gpuSize = chosen ?: gpuSizeToTime(session, tiles)
        val gpu = engines.time(session.model, gpuSize, session.geometryFor(gpuSize), clock, canceled, hold)
        val timed = gpu.page
        if (timed == null) {
            Log.w(TAG, "$name: $precision, $gpuSize px tiles failed while timed against the CPU; on the GPU, kept")
            return EngineChoice.untimed(gpuSize, gpu.tookMs).also { timing.engineChosen(info.name, precision, it) }
        }
        val gpuPage = if (paged != null) timed.copy(pageMs = paged) else timed
        val c = engines.time(cpu, cpuSize, geometry, clock, canceled, hold, against = gpuPage)
        val engine = if (c.cut) Engine.GPU else EngineTiming.pick(gpuPage, c.page)
        val choice = EngineChoice(engine, gpuPage, c.page, c.cut, clock() - t0, heldAt = if (engine == Engine.CPU) held?.heldAt ?: 0 else 0)
        Log.i(
            TAG, "$name: $precision GPU (${if (paged != null) "its pages; timed ${timed.pageMs} ms" else "timed"} in ${gpu.tookMs} ms, ${gpu.ran} tiles) " +
                "against the CPU (${c.tookMs} ms, ${c.ran} tiles)${if (held != null) " for its second trial" else ""}: $choice"
        )
        timing.engineChosen(info.name, precision, choice)
        return choice
    }

    /**
     * What a CPU session of model [name] on trial against GPU [gpu] in [precision]
     * ([EngineChoice.onTrial]) does with each page's run, its tiles of [size] taking [tiles] a
     * [TileTiming.PAGE]: a page that ran all its tiles, past the session's first (the clock
     * ramps), counts ([EngineTiming.tried]); once the trial's pages are in, the CPU is kept (a
     * second trial that held) or the GPU runs from the next open (a first that held, until the
     * second is due, or one that failed). Where the CPU is kept, the GPU's tile choice is forgotten
     * but its ceiling ([TileChoice.ceiling]): should the GPU run the model again under this key,
     * its sizes are explored afresh. [TileTiming.STOPPED_PAGES] pages in a row that ran out of
     * time ([Fallback.TIMEOUT]) end the trial for the GPU ([EngineTiming.stalled]).
     */
    private fun trialHearer(timing: TileTuning, gpu: String, precision: String, name: String, size: Int, tiles: Int): (RunStats) -> Unit {
        var warm = false
        var timeouts = 0
        fun decided(change: (EngineChoice) -> EngineChoice) {
            var was: EngineChoice? = null
            val now = timing.engineUpdate(gpu, precision) { c -> c?.also { was = it }?.let(change) } ?: return
            if (was?.onTrial != true || now.onTrial) return
            val outcome = when {
                now.engine == Engine.CPU -> "the CPU kept"
                now.heldAt > 0 -> "held once: the GPU until a second trial"
                else -> "the GPU kept"
            }
            Log.i(TAG, "$name: the CPU's pages on trial against the GPU in $precision, $outcome: $now")
            if (now.engine == Engine.CPU) timing.choices.update(timing.slotKey(gpu, precision)) { TileChoice(ceiling = it.ceiling) }
        }
        return hear@{ stats ->
            if (stats.size != size) return@hear
            if (stats.tiles < stats.planned) {
                if (stats.stop == Fallback.TIMEOUT && ++timeouts >= TileTiming.STOPPED_PAGES) decided(EngineTiming::stalled)
                return@hear
            }
            val page = TileTiming.pagePace(stats) ?: return@hear
            timeouts = 0
            if (!warm) {
                warm = true
                return@hear
            }
            decided { EngineTiming.tried(it, page.wallUs, tiles, timing.engines?.wallClock?.invoke() ?: System.currentTimeMillis()) }
        }
    }

    /**
     * The tile size to time [session]'s GPU in against the CPU: the size [choice] chose, when the
     * session may run it; else of its sizes, the one whose explored pages, or failing those its
     * screened tiles ([TileChoice.tileMs]), take a [TileTiming.PAGE] through soonest; else the
     * size a page that large runs in.
     */
    internal fun gpuSizeToTime(session: Session, choice: TileChoice): Int {
        val sizes = session.sizes
        if (choice.size > 0 && choice.size in sizes) return choice.size
        val explored = sizes.mapNotNull { s -> TileTiming.pageMsOf(choice, s, session.geometryFor(s))?.let { s to it } }
        val screened = sizes.mapNotNull { s -> choice.tileMs[s]?.let { s to TileTiming.pageMs(it, s, session.geometryFor(s)) } }
        return (explored.ifEmpty { screened }).minByOrNull { it.second }?.first ?: session.sizeFor(TileTiming.PAGE.width, TileTiming.PAGE.height)
    }

    /**
     * Whether one run may take a [w] x [h] input untiled (a whole page's, [TilePlan.whole], or
     * a piece's, [TilePlan.pieces]): at [perPixel] working bytes within [budgetBytes], and at
     * [bufferPerPixel] bytes of its largest buffer within [BUFFER_SHARE] of one GPU buffer of
     * [maxBufferBytes] (with [bufferPerPixel] 0, unknown: [perPixel], as no buffer holds more
     * than all of them); null when [perPixel] is unknown.
     */
    fun wholeFits(perPixel: Long, bufferPerPixel: Long, budgetBytes: Long, maxBufferBytes: Long): ((Int, Int) -> Boolean)? {
        if (perPixel <= 0) return null
        val buffer = if (bufferPerPixel > 0) bufferPerPixel else perPixel
        val most = bufferShare(maxBufferBytes)
        return { w, h ->
            val px = w.toLong() * h
            px * perPixel <= budgetBytes && px * buffer <= most
        }
    }

    /**
     * Share of the GPU's largest buffer an untiled input is planned to fill: the largest buffer
     * per pixel, measured on a 512 px tile, came out a little larger on a 2,480 kpx input (past
     * 128 MiB on the reference tablet), so large inputs keep this much spare.
     */
    const val BUFFER_SHARE = 0.95

    /** [BUFFER_SHARE] of [maxBufferBytes]. */
    private fun bufferShare(maxBufferBytes: Long): Long =
        if (maxBufferBytes == Long.MAX_VALUE) maxBufferBytes else (maxBufferBytes * BUFFER_SHARE).toLong()

    /** Input pixels of the largest page that fits untiled by [wholeFits]' measures, for the log. */
    private fun wholeMost(perPixel: Long, bufferPerPixel: Long, budgetBytes: Long, maxBufferBytes: Long): Long =
        min(budgetBytes / perPixel, bufferShare(maxBufferBytes) / (if (bufferPerPixel > 0) bufferPerPixel else perPixel))

    /**
     * The model on the GPU at the first precision and size that passes [ModelProbe.verify]
     * within [memoryBytes], less the weights of both copies checked side by side (the CPU's
     * [cpuWeights] and the GPU's); null when none does. [measured]: the CPU's working bytes
     * per input pixel in fp32, a floor for the estimate. With [tuning], sizes past [maxTile] as
     * [attempt] says (while pages explore them, every one checked and the session's pages run in
     * the size [TileTiming.sizeToRun] gives), and fp16 skipped where it failed its checks before
     * ([TileTuning.fp16Fails]): where checks ran in fp16 and none passed, that is kept for later opens.
     *
     * Sizes to explore with fp16 seams are checked at wider margins before a smaller size is.
     * Where every one that passes needed a wider margin, a smaller size that may still take a
     * page through sooner ([TileTiming.maySooner]) is checked at the measured margin and, once
     * passed, explored too. A size whose pages ran at a wider margin is checked from there on.
     */
    private fun onGpu(
        runtime: InferenceRuntime, files: ModelFiles, threads: Int, info: GpuInfo, geometry: Geometry, widest: Int,
        maxTile: Int, fp16: Boolean, cpu: TileModel, cpuSize: Int, memoryBytes: Long, cpuWeights: Long, measured: Long,
        canceled: () -> Boolean, tuning: TileTuning?, clock: () -> Long, hold: () -> Boolean, untiled: Boolean
    ): Session? {
        val name = files.param.name
        val failedBefore = fp16 && tuning?.fp16Fails(info.name) == true
        if (failedBefore) Log.i(TAG, "$name: failed its checks in fp16 on this GPU before: fp32")
        for (half in if (fp16 && !failedBefore) listOf(true, false) else listOf(false)) {
            val precision = if (half) "fp16" else "fp32"
            val model = runtime.open(files, true, threads, half) ?: return null
            var kept = false
            // This device's choice for the model on this GPU in this precision; none without candidates past the cap, nor for an
            // untiled model (its pages run whole or in pieces, which pages do not explore).
            val candidates = tuning?.candidates.orEmpty()
            val slot = tuning?.takeIf { !untiled && candidates.any { it > maxTile } }?.let { TileSlot(it.choices, "${info.name}|$precision|${it.key}") }
            // Tile times are the same at any margin: timed once, screened again as the margin widens.
            var timings: List<TileTiming.Timing>? = null
            // Sizes screened this open and none passed: kept, so later opens skip the timing.
            fun nonePassed() {
                if (timings == null || slot == null || slot.choice.size != 0) return
                slot.update { it.copy(size = TileChoice.NONE, trying = 0, order = emptyList(), pages = emptyMap(), dropped = emptySet(), waited = 0) }
            }
            try {
                val weights = ModelMemory.weights(model.weightBytes(), files.bin.length(), gpu = true)
                val work = memoryBytes - cpuWeights - weights
                val modes = if (half) " (${info.fp16Modes.names()})" else ""
                Log.i(TAG, "$name: weights take ${weights shr 20} MB on the GPU in $precision$modes, ${max(0L, work) shr 20} MB left to check it")
                if (work <= 0) continue
                val budget = min(info.budgetMb.toLong() * (1L shl 20) / TileSizing.GPU_SHARE, work)
                // The chosen size kept from an earlier open, when its check found it wrong now (not short of memory).
                var choiceFailed = false
                // Whether any size's check passed, and any failed (not short of memory).
                var anyPassed = false
                var anyFailed = false
                var g = geometry
                var widenings = 0
                // Whether an fp16 margin of [at], widened [times] times, may widen once more for [size]: tiles fit it and still cost less than fp32's.
                fun widens(size: Int, at: Geometry, times: Int): Boolean {
                    val wider = at.copy(context = at.margin + TilePlan.ALIGN)
                    return times < MAX_WIDENINGS && TilePlan.fits(size, wider) && TileSizing.kept(size, wider) * FP16_SPEEDUP >= TileSizing.kept(size, geometry)
                }
                // Sizes to explore whose check passed, each at the margin it passed at, and those that failed.
                val passed = LinkedHashMap<Int, Geometry>()
                // Of those, the sizes whose pooled buffers may pass the budget.
                val tight = HashSet<Int>()
                val failed = ArrayList<Int>()
                // Sizes to explore checked in the next round: those whose fp16 check showed seams at the last margin, or a smaller size; none: the usual sizes.
                var pending: List<Int>? = null
                // Sizes to explore checked at this open, and whether a smaller one was considered.
                val checked = HashSet<Int>()
                var smallerSeen = false
                while (true) {
                    val element = info.mapElementBytes(half, widest)
                    val usual = TileSizing.candidates(budget, widest, g, maxTile, info.maxBufferBytes, element, measured * element / 4, untiled)
                    // Sizes up to the largest candidate below the ceiling.
                    val wide = slot?.let { s ->
                        val cap = max(maxTile, min(candidates.max(), s.choice.ceiling))
                        TileSizing.candidates(budget, widest, g, cap, info.maxBufferBytes, element, measured * element / 4, untiled)
                    }.orEmpty()
                    // The sizes this open's pages explore, all checked (none once a size is chosen).
                    var explore = emptyList<Int>()
                    val sizes = if (slot == null) usual else if (pending?.isEmpty() == true) usual.filter { it !in checked } else {
                        val c = slot.choice
                        if (c.size > 0) {
                            (wide.filter { it <= c.size } + usual).distinct()
                        } else if (c.size == TileChoice.NONE || c.order.isEmpty() && timings == null && c.timings >= TileTiming.MAX_TIMINGS) {
                            // None passed when screened, or explored as often as may be: the usual sizes, unexplored.
                            usual
                        } else {
                            if (c.order.isEmpty()) {
                                // A new exploration: the sizes screened by timing them, smallest first.
                                val t = timings ?: try {
                                    TileTiming.time(model, wide.filter { it in candidates }, g, clock, canceled, hold, tuning.pacing) { size ->
                                        if (size > maxTile) slot.trying(size)
                                    }
                                } catch (e: Throwable) {
                                    // Canceled or thrown: the app runs on, so the size being tried did not end it.
                                    slot.trying(0)
                                    throw e
                                }.also { t ->
                                    Log.i(TAG, "$name: $precision tiles timed: ${t.joinToString()}")
                                    TileTiming.blamed(t, maxTile)?.let { slot.failed(it) } ?: slot.trying(0)
                                    slot.update { it.copy(timings = it.timings + 1, tileMs = TileTiming.tileMs(t)) }
                                }
                                timings = t
                                val screened = TileTiming.order(TileTiming.screen(t, g, budget).filter { it in candidates && it in wide }, usual.firstOrNull() ?: 0)
                                Log.i(TAG, "$name: $precision sizes screened for pages: ${screened.joinToString { "$it px" }.ifEmpty { "none" }}")
                                slot.update { it.copy(order = screened, pages = emptyMap(), dropped = emptySet(), misses = 0, waited = 0, redo = false, stopped = emptyMap()) }
                            }
                            // Dropped sizes never run again in this exploration: not checked.
                            explore = (pending ?: slot.choice.order).filter { it in wide && it !in slot.choice.dropped }
                            (explore + usual).distinct()
                        }
                    }
                    if (sizes.isEmpty() && checked.isEmpty()) Log.w(TAG, "$name: no $precision tile fits $g in ${budget shr 20} MB")
                    // The usual size whose fp16 check showed seams at this margin; 0: none.
                    var noisy = 0
                    // Sizes to explore whose fp16 check showed seams at this margin.
                    val seams = ArrayList<Int>()
                    for (size in sizes) {
                        // Once a size to explore passed, the usual sizes are not needed; while a wider margin may help one, they wait for the measured margin.
                        if (size !in explore && (passed.isNotEmpty() || explore.isNotEmpty() && (g != geometry || seams.any { widens(it, g, widenings) }))) break
                        if (size in explore) checked += size
                        // Its pages ran at a wider margin: seams showed at this one.
                        if (half && slot != null && (slot.choice.margin(size) ?: 0) > g.margin && widens(size, g, widenings)) {
                            if (size in explore) {
                                seams += size
                                continue
                            }
                            noisy = size
                            break
                        }
                        // A size past the cap not yet known to run on this device (in a timing or on pages): marked while it first runs.
                        val unproven = slot != null && size > maxTile && size > slot.choice.size && size !in slot.choice.tileMs && slot.choice.pages[size].isNullOrEmpty()
                        if (unproven) slot?.trying(size)
                        val t0 = SystemClock.elapsedRealtime()
                        val check = try {
                            ModelProbe.verify(model, cpu, g, size, cpuSize, canceled)
                        } catch (e: ModelProbe.Unfit) {
                            if (slot == null || e.reference || size <= maxTile || e.reason != ModelRefusal.DOES_NOT_RUN) throw e
                            Log.w(TAG, "$name: $precision, $size px tiles fail to run: smaller from now on")
                            slot.failed(size)
                            continue
                        } catch (e: BufferTooLarge) {
                            Log.w(TAG, "$name: $precision, $size px tiles: ${e.message}; trying smaller")
                            if (slot != null && size > maxTile) slot.failed(size)
                            if (size in explore) failed += size
                            continue
                        } finally {
                            if (unproven) slot?.trying(0)
                        }
                        Log.i(TAG, "$name: $precision, $size px tiles, margin ${g.margin}: $check (${SystemClock.elapsedRealtime() - t0} ms)")
                        if (check.passes) anyPassed = true else anyFailed = true
                        if (!check.passes && size in explore && !(half && check.seams.noisy)) failed += size
                        if (check.passes && check.peakBytes > budget) {
                            // Short of memory now, not wrong: a size to explore waits for a later open ([TileTiming.waited]).
                            Log.w(TAG, "$name: $precision, $size px tiles held ${check.peakBytes shr 20} MB, over ${budget shr 20} MB")
                            continue
                        }
                        if (!check.passes && slot != null && size == slot.choice.size) choiceFailed = true
                        if (check.passes && size in explore) {
                            passed[size] = g
                            if (TileSizing.tight(check.peakBytes, budget)) tight += size
                            continue
                        }
                        if (check.passes) {
                            model.trim()
                            // No size to explore passed: those whose check failed leave the exploration, those short of memory wait; with none left, this size is chosen.
                            if (failed.isNotEmpty()) Log.i(TAG, "$name: $precision, ${failed.distinct().joinToString { "$it px" }} failed the check at every margin tried: left out")
                            if (slot != null && failed.isNotEmpty()) slot.update { c -> c.copy(order = c.order - failed.toSet(), pages = c.pages - failed.toSet(), stopped = c.stopped - failed.toSet()) }
                            val at = g
                            // This size at its checked margin; the others at the margin their pages ran at.
                            val geometryOf = slot?.let { s -> { other: Int -> if (other == size) at else TileTiming.atMargin(s.choice, other, at) } }
                            slot?.let { waited(it, name, precision, emptyList(), geometryOf!!) }
                            if (slot != null && (slot.choice.size <= 0 && !slot.choice.exploring || choiceFailed)) slot.update { it.copy(size = size, trying = 0, misses = 0) }
                            val tooLarge = slot?.takeIf { size > maxTile }?.let { s -> { failed: Int -> (failed > maxTile).also { if (it) s.failed(failed) } } }
                            val paced = slot?.let { s -> hearer(s, name, geometryOf!!, listOf(size)) }
                            val px = size.toLong() * size
                            val perPixel = max(measured * element / 4, check.peakBytes / px)
                            // The check's last run was a tile of this size: its largest buffer grows with the tile's pixels.
                            val bufferPerPixel = (model.largestBuffer() + px - 1) / px
                            val whole = if (untiled) wholeFits(perPixel, bufferPerPixel, budget, info.maxBufferBytes) else null
                            if (whole != null) {
                                Log.i(
                                    TAG, "$name: pages up to ${wholeMost(perPixel, bufferPerPixel, budget, info.maxBufferBytes) / 1000} kpx in one go, larger ones in pieces that size, " +
                                        "$perPixel working bytes and $bufferPerPixel of the largest buffer per pixel, ${budget shr 20} MB"
                                )
                            }
                            return Session(
                                model, g, size, half, tooLarge = tooLarge, paced = paced, untiled = whole,
                                tight = if (TileSizing.tight(check.peakBytes, budget)) setOf(size) else emptySet(),
                                crowded = if (whole != null) { pixels -> TileSizing.tight(pixels * perPixel, budget) } else null
                            ).also { kept = true }
                        }
                        // fp16 rounding past the margin: the margin widens; a size to explore is checked again at it.
                        if (half && check.seams.noisy) {
                            if (size in explore) seams += size else {
                                noisy = size
                                break
                            }
                        }
                    }
                    if (slot != null && explore.isNotEmpty()) {
                        // Each size whose seams showed is checked again at a wider margin while that pays for it, as below for one size.
                        val again = seams.filter { widens(it, g, widenings) }
                        failed += seams - again.toSet()
                        if (again.isNotEmpty()) {
                            pending = again
                            g = g.copy(context = g.margin + TilePlan.ALIGN)
                            widenings++
                            continue
                        }
                        if (passed.isEmpty()) {
                            // None passed at any margin: the usual sizes from here on, from the measured margin.
                            pending = emptyList()
                            if (g != geometry) {
                                g = geometry
                                widenings = 0
                                continue
                            }
                        } else if (!smallerSeen && passed.values.all { it.margin > geometry.margin }) {
                            // Every size needs a wider margin: a smaller one may do with the measured one, and pages compare them.
                            smallerSeen = true
                            val least = (slot.choice.order + passed.keys).min()
                            val smaller = wide.firstOrNull { it < least && TilePlan.fits(it, geometry) }
                            if (smaller != null && TileTiming.maySooner(slot.choice.tileMs, smaller, geometry, passed)) {
                                Log.i(TAG, "$name: $precision, $smaller px tiles at margin ${geometry.margin} may take a page through sooner than larger ones at theirs: checked too")
                                slot.update { it.copy(order = it.order + smaller) }
                                pending = listOf(smaller)
                                g = geometry
                                widenings = MAX_WIDENINGS
                                continue
                            }
                        }
                    }
                    if (slot != null && passed.isNotEmpty()) {
                        model.trim()
                        // Sizes whose check failed leave this exploration; those short of memory wait ([TileTiming.waited]).
                        val out = failed.toSet() - passed.keys
                        slot.update { c -> if (out.isEmpty()) c else c.copy(order = c.order - out, pages = c.pages - out, stopped = c.stopped - out) }
                        val sizesRun = passed.keys.toList()
                        val fallback = usual.firstOrNull { it in passed } ?: sizesRun.min()
                        val base = passed.getValue(fallback)
                        // Sizes checked at this open at their margin; the others at the margin their pages ran at.
                        val geometryOf = { size: Int -> passed[size] ?: TileTiming.atMargin(slot.choice, size, base) }
                        val c = waited(slot, name, precision, sizesRun, geometryOf)
                        val pick = { _: Int, _: Int -> TileTiming.sizeToRun(slot.choice, geometryOf, sizesRun, fallback) }
                        val tooLarge = { size: Int -> (size > maxTile).also { if (it) slot.failed(size) } }
                        Log.i(
                            TAG, "$name: $precision, pages explore ${passed.entries.joinToString { (s, at) -> "$s px (margin ${at.margin})" }} tiles " +
                                "(${c.order.count { c.explored(it) }} of ${c.order.size} done), ${if (c.size > 0) "chosen" else "next"} ${TileTiming.sizeToRun(c, geometryOf, sizesRun, fallback)} px"
                        )
                        return Session(
                            model, base, sizesRun.max(), half, pick = pick, tooLarge = tooLarge, paced = hearer(slot, name, geometryOf, sizesRun), geometries = passed.toMap(),
                            tight = tight
                        ).also { kept = true }
                    }
                    if (noisy == 0 || !widens(noisy, g, widenings)) break
                    g = g.copy(context = g.margin + TilePlan.ALIGN)
                    widenings++
                }
                if (slot != null && slot.choice.exploring && anyFailed && !anyPassed) {
                    // No size to explore passed at any margin: none is left for pages.
                    slot.update { it.copy(order = emptyList(), pages = emptyMap(), dropped = emptySet(), stopped = emptyMap()) }
                }
                nonePassed()
                if (half && anyFailed && !anyPassed && tuning != null) {
                    Log.i(TAG, "$name: fp16 fails its checks on this GPU: fp32 from now on")
                    tuning.fp16Failed(info.name)
                }
            } catch (e: ModelProbe.Unfit) {
                Log.w(TAG, "$name: $precision fails: ${e.message}")
                nonePassed()
            } finally {
                if (!kept) model.close()
            }
        }
        return null
    }

    /** [slot]'s choice after an open of model [name] in [precision] that could hold [held] of the sizes to explore ([TileTiming.waited]), kept. */
    private fun waited(slot: TileSlot, name: String, precision: String, held: Collection<Int>, geometry: (Int) -> Geometry): TileChoice {
        var was = slot.choice
        val now = slot.update { c -> TileTiming.waited(c.also { was = it }, held, geometry) }
        val waiting = was.order.filter { !was.explored(it) && it !in held }.joinToString { "$it px" }
        if (now != was && waiting.isEmpty()) {
            Log.i(TAG, "$name: $precision, nothing left to explore: " + if (now.size > 0) "${now.size} px chosen by pages" else "none chosen, explored afresh at a later open")
        } else if (now != was) {
            Log.i(
                TAG, "$name: $precision, $waiting short of memory at this open (${was.waited + 1} of ${TileTiming.WAIT_OPENS})" + when {
                    now.size > 0 -> ": left out, ${now.size} px chosen by pages"
                    now.waited == 0 -> ": left out"
                    else -> ": waits"
                }
            )
        }
        return now
    }

    /**
     * What a session of model [name], each size's tiles at [geometry] of it, whose pages may run
     * [available] tile sizes, does with each page's run: a page that ran all its tiles, in the
     * size of the session's paced page before it (after a switch the clock ramps), counts toward
     * [slot]'s choice ([TileTiming.heard]): it explores the sizes, chooses one, or holds the one
     * chosen to its pages. A page in the size explored next that ran out of time before its last
     * tile ([RunStats.stop]) counts toward dropping it ([TileTiming.stopped]). The choice is kept
     * after every such page.
     */
    private fun hearer(slot: TileSlot, name: String, geometry: (Int) -> Geometry, available: List<Int>): (RunStats) -> Unit {
        // The tile size of this session's latest paced page.
        var last = 0
        return hear@{ stats ->
            val size = stats.size
            val page = TileTiming.pagePace(stats, if (size > 0) geometry(size).margin else null) ?: return@hear
            val switched = size != last
            last = size
            if (size <= 0) return@hear
            if (stats.tiles < stats.planned) {
                var was = slot.choice
                val now = slot.update { c -> TileTiming.stopped(c.also { was = it }, size, stats.stop, geometry, available) }
                val stuck = "$name: $size px pages ran out of time ${TileTiming.STOPPED_PAGES} times in a row"
                if (was.exploring && !now.exploring && now.size == 0) {
                    Log.i(TAG, "$stuck, as every other size's did: none chosen, explored afresh at a later open")
                } else if (size in now.dropped && size !in was.dropped) {
                    Log.i(TAG, "$stuck: dropped" + if (now.size > 0) "; ${now.size} px chosen by pages" else "")
                }
                return@hear
            }
            if (switched) return@hear
            var was = slot.choice
            val now = slot.update { c -> TileTiming.heard(c.also { was = it }, size, page, geometry, available) }
            if (now == was) return@hear
            val ms = page.wallUs * TileTiming.tilesFor(TileTiming.PAGE, size, geometry(size)) / 1000
            val took = "$size px tiles took ${page.pace} ms in a page ($ms ms a ${TileTiming.PAGE.width}x${TileTiming.PAGE.height} page)"
            val past = "past ${if (was.bounded) "${TileTiming.TILE_MS} ms or " else ""}their pace (${now.pace(was.size)} ms) by ${(TileTiming.DRIFT * 100).toInt()} %"
            when {
                was.exploring && now.size > 0 -> Log.i(
                    TAG, "$name: $took; ${now.size} px chosen by pages: " + now.order.joinToString { s ->
                        now.pace(s)?.let { "$s px $it ms (${TileTiming.pageMsOf(now, s, geometry(s))} ms)${if (s in now.dropped) " dropped" else ""}" } ?: "$s px unexplored"
                    }
                )
                was.exploring -> Log.i(
                    TAG, "$name: $took, " + if (size in now.dropped) "past ${TileTiming.SCREEN_MS} ms: dropped" else "page ${now.pages[size]?.size} of ${now.needs(size)}"
                )
                now.redo && !was.redo -> Log.i(TAG, "$name: $took, $past for ${TileTiming.SLOW_PAGES} pages in a row: explored again at the next open")
                now.misses > was.misses -> Log.i(TAG, "$name: $took, $past: ${now.misses} of ${TileTiming.SLOW_PAGES}")
                now.pages[size].orEmpty().size > was.pages[size].orEmpty().size -> if (now.pages[size]?.size == now.needs(size) + TileTiming.BASE_PAGES) Log.i(
                    TAG, "$name: $took; ${now.pages[size]?.size} pages give it a pace of ${now.pace(size)} ms, held to from now on"
                )
            }
        }
    }
}
