package minty.emanata.ai

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import minty.emanata.data.Prefs
import minty.emanata.data.Thrift
import minty.emanata.reader.BitmapUtils
import minty.emanata.reader.Calibration
import minty.emanata.reader.Cancellation
import minty.emanata.reader.Plan
import minty.emanata.reader.Scaling
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * When AI runs stop: with battery saver on, unless the Battery settings let AI run under it
 * ([Thrift.pausedAi]), once the device is [HOT] or hotter ([Heat]: by battery temperature
 * where there is no thermal status), or once the thermal headroom forecast [FORECAST_S] seconds
 * ahead reaches [MAX_HEADROOM].
 */
object AiConditions {
    private const val TAG = "AiConditions"

    /** The thermal status that stops runs: moderate, where the system starts throttling. */
    @SuppressLint("InlinedApi") // A constant; below Android 10 Heat rates battery temperature on the same scale.
    const val HOT = PowerManager.THERMAL_STATUS_MODERATE

    /**
     * The forecast headroom that stops runs: 1.0 is where the system throttles hard, and the
     * status lags it; stopping a little before keeps runs from adding to the heat.
     */
    const val MAX_HEADROOM = 0.9f

    /** Seconds ahead the headroom is forecast. */
    const val FORECAST_S = 10

    /** The least time between headroom readings: the system answers NaN to more frequent ones. */
    const val HEADROOM_EVERY_MS = 1_000L

    /** The least time between battery temperature readings: it changes slowly, and each is a call to the system. */
    const val BATTERY_EVERY_MS = 10_000L

    /** Why to stop for battery saver [saver], thermal status [thermal] and forecast [headroom] (NaN: unknown); null to go on. */
    fun stop(saver: Boolean, thermal: Int, headroom: Float = Float.NaN): Fallback? =
        if (saver || thermal >= HOT || headroom >= MAX_HEADROOM) Fallback.PAUSED else null

    /** A gate for [TileEngine.run] reading [context]'s power state and the Battery settings at each call. */
    fun gate(context: Context): () -> Fallback? {
        val pm = context.getSystemService(PowerManager::class.java) ?: return { null }
        val prefs = Prefs(context)
        val heat = Heat(
            Build.VERSION.SDK_INT, SystemClock::elapsedRealtime,
            thermal = { if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) pm.currentThermalStatus else null },
            headroom = { if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) pm.getThermalHeadroom(FORECAST_S) else Float.NaN },
            batteryTenthsC = { batteryTenthsC(context) }
        )
        return { stop(Thrift.of(pm.isPowerSaveMode, prefs).pausedAi, heat.status(), heat.headroom()) }
    }

    /** Whether battery saver holds AI back now ([Thrift.pausedAi]), read from [context]'s power state and the Battery settings at each call. */
    fun saving(context: Context): () -> Boolean {
        val pm = context.getSystemService(PowerManager::class.java) ?: return { false }
        val prefs = Prefs(context)
        return { Thrift.of(pm.isPowerSaveMode, prefs).pausedAi }
    }

    /** Battery temperature in tenths of a degree C from the last battery broadcast; null when there is none. */
    private fun batteryTenthsC(context: Context): Int? =
        context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)?.takeIf { it != Int.MIN_VALUE }

    /**
     * The heat [stop] reads, as calibration reads it ([Calibration.heatStatus]): the [thermal]
     * status where a thermal HAL answers (the [headroom] forecast reads as a number), battery
     * temperature's ([batteryTenthsC]) before Android 10 (no thermal status), and the higher of
     * both where that cannot be told (Android 10, or no headroom read yet). [sdk] is the
     * Android version; [clock] spaces the readings ([HEADROOM_EVERY_MS], [BATTERY_EVERY_MS]).
     * The battery is not read where the thermal status is known to be real. Once the battery
     * reaches [Calibration.HOT]'s temperature it counts as that until it falls below
     * [Calibration.LIGHT]'s, as calibration waits while cooling ([Calibration.waitReason]).
     */
    internal class Heat(
        private val sdk: Int,
        clock: () -> Long,
        private val thermal: () -> Int?,
        headroom: () -> Float,
        batteryTenthsC: () -> Int?
    ) {
        private val forecast = Sampled(clock, HEADROOM_EVERY_MS, headroom)
        private val battery = Sampled(clock, BATTERY_EVERY_MS) { batteryTenthsC()?.toFloat() ?: Float.NaN }

        /** The forecast headroom ([FORECAST_S] seconds ahead); NaN while unknown. */
        fun headroom(): Float = forecast.get()

        /** Whether the battery reached [Calibration.HOT] and has not yet fallen below [Calibration.LIGHT]. */
        private var cooling = false

        /** The heat as a thermal status. */
        @Synchronized
        fun status(): Int {
            val known = when {
                sdk < 29 -> false
                sdk >= 30 && !forecast.get().isNaN() -> true
                else -> null
            }
            val tenths = if (known == true) null else battery.get().takeUnless { it.isNaN() }?.toInt()
            val read = tenths?.let { Calibration.batteryStatus(it) } ?: 0
            val was = cooling
            cooling = when {
                read >= Calibration.HOT -> true
                read < Calibration.LIGHT -> false
                else -> cooling
            }
            if (cooling != was && tenths != null) {
                Log.i(TAG, "battery at ${tenths / 10.0} °C: " + if (cooling) "AI pauses until below ${Calibration.BATTERY_LIGHT_C} °C" else "AI goes on")
            }
            return Calibration.heatStatusOf(thermal(), known, if (cooling) Calibration.HOT else read)
        }
    }

    /** The number [read] gives, read at most every [everyMs] by [clock]; a NaN reading keeps the one before. */
    internal class Sampled(private val clock: () -> Long, private val everyMs: Long = HEADROOM_EVERY_MS, private val read: () -> Float) {
        private var at = Long.MIN_VALUE
        private var last = Float.NaN

        @Synchronized
        fun get(): Float {
            val now = clock()
            if (at == Long.MIN_VALUE || now - at >= everyMs) {
                at = now
                val h = read()
                if (!h.isNaN()) last = h
            }
            return last
        }
    }
}

/** A page rendered for display: [bitmap], from the model's output when [run] finished, else from the page alone. */
class AiRendered(val bitmap: Bitmap, val run: PageRun)

/**
 * A page through a chain ([AiPages.chain]): [bitmap] when it finished, else why not
 * ([fallback]); [ran] models in [ms]. [early]: it fell back as [Fallback.TIMEOUT] before any
 * model ran, its expected time past the limit. [detail]: the last model's output at full size,
 * when asked for ([AiPages.chain]'s `keepBytes`); the caller frees it. For a page at the last
 * model's full size [ms] is the models' own time, time held aside. [gray]: the page was
 * found gray, and so is [bitmap].
 */
class ChainRun(
    val bitmap: Bitmap?, val fallback: Fallback?, val ran: Int, val ms: Long, val early: Boolean = false, val detail: Bitmap? = null, val gray: Boolean = false
)

/**
 * A model of a chain that runs on a whole page at once, not in tiles ([AiPages.chain]): [apply]
 * gives [page] cleaned or enlarged (kept gray when [gray]), or null to pass it on as it is
 * ([DeJpeg]); it throws [PageRefused] for a page the chain must not show made ([PixelArt]).
 */
internal fun interface PageFilter {
    fun apply(page: Bitmap, gray: Boolean, canceled: () -> Boolean): Bitmap?
}

/** Thrown by a [PageFilter] that cannot take a page: its chain falls back, for [why]. */
internal class PageRefused(val why: Fallback) : RuntimeException("Page refused: $why")

/**
 * A model of a chain that runs on a page: [index] in the chain, on an input of [pixels]. Only a
 * descreen model's input is ever reduced: to [reading], the page at its reading size, when it
 * runs last on it ([AiPages.atReading]). Where its output would pass the output cap ([PageLimits.maxOutputPixels]): [half],
 * its 2x choice ([Models.twoX]) runs in its place; [fallback], the fallback 2x model
 * ([Oversize.TwoX]); [shrunk], its output is reduced evenly to the cap as it is made
 * ([TileEngine.Shrink]).
 */
data class ChainStep(
    val index: Int, val pixels: Long, val half: Boolean = false, val fallback: Boolean = false, val shrunk: Boolean = false, val reading: Dims? = null
)

/**
 * What runs in place of an upscaler whose output would pass the output cap even as its 2x
 * choice, or that has none to step down to: the fallback setting
 * ([minty.emanata.data.Prefs.aiFallback]). No upscaler ever runs on a reduced input.
 */
sealed interface Oversize {
    /** Nothing: the upscaler is left out; Page info says why. */
    object Skip : Oversize

    /** The upscaler itself on the whole page, its output reduced to the cap as it is made. */
    object Main : Oversize

    /** [model], a 2x upscaler; its output too is reduced to the cap where it would pass it. */
    data class TwoX(val model: AiModel) : Oversize

    companion object {
        /** What [prefs]' fallback setting of [kind]'s default chain names; [Skip] for a 2x model that is not [usable], or no longer there. */
        fun of(prefs: Prefs, kind: ChainKind, usable: (AiModel) -> Boolean = { true }): Oversize = when (val v = prefs.aiFallback(kind)) {
            Prefs.AI_NONE -> Skip
            Prefs.AI_FALLBACK_MAIN -> Main
            else -> Models.byId(v)?.takeIf { it.step == AiStep.UPSCALE && it.scale == 2 && usable(it) }?.let(::TwoX) ?: Skip
        }
    }
}

/**
 * A model of a chain as the step decisions ([AiPages.steps]) see it: what it does ([step]),
 * times larger out than in ([scale]), whether a 2x choice may run in its place ([half]),
 * what runs where even that would pass the output cap ([over]), and whether it may take the
 * page at its reading size ([reading], [AiPages.atReading]).
 */
data class ChainModel(
    val step: AiStep, val scale: Int, val half: Boolean = false, val over: Oversize = Oversize.Skip, val reading: Boolean = false
) {
    /**
     * The step whose rule ([AiThresholds.runs]) decides it: Upscale for any enlarging model,
     * Artifacts for any 1x one (descreen included, and one picked as Upscale).
     */
    val rule: AiStep
        get() = if (scale > 1) AiStep.UPSCALE else AiStep.ARTIFACTS

    companion object {
        fun of(m: AiModel) = ChainModel(m.step, m.scale, Models.twoX(m) != null, reading = readsReduced(m))

        /** [m] with [over] in its oversize: its 2x choice where it has one that is not [blocked] ([ReaderAi]). */
        fun of(m: AiModel, over: Oversize, blocked: (AiModel) -> Boolean): ChainModel =
            ChainModel(m.step, m.scale, Models.twoX(m)?.let { !blocked(it) } == true, over, readsReduced(m))

        /** True for the descreen models, slow and as good on a reduced page; not the built-in descreen, quick and finding its dot screens at full size only. */
        private fun readsReduced(m: AiModel) = m.step == AiStep.DESCREEN && m.scale == 1 && m.neural
    }
}

/**
 * Pages through a model, then to their display size by Lanczos3; a run that falls back
 * leaves the page as it would be without AI: the page itself by Lanczos3. Which models run
 * depends on the size the page shows at ([steps], [AiThresholds]). A gray page stays gray: each
 * model's output on it is collapsed to gray before anything reads it ([GrayPages]).
 */
internal object AiPages {
    /**
     * [src] rendered as [plan] (in [src]'s pixels) and [scaling] say: through [session]'s model
     * and then resampled, never sharpened ([Scaling.unsharpened]), or, when the run falls back,
     * [src] resampled alone, sharpened as a plain page is. An upscaling model
     * runs only where [thresholds] let it ([Fallback.UNNEEDED]); a 1x one always runs. The model's
     * output is collapsed to gray with [gray], or with [gray] null when [src] is gray ([GrayPages]).
     * Throws [java.util.concurrent.CancellationException] once [canceled].
     */
    fun render(
        session: Session,
        src: Bitmap,
        plan: Plan,
        scaling: Scaling = Scaling.DEFAULT,
        linear: Boolean = false,
        limits: PageLimits = PageLimits(),
        canceled: () -> Boolean = { false },
        gate: () -> Fallback? = { null },
        gray: Boolean? = null,
        thresholds: AiThresholds = AiThresholds()
    ): AiRendered {
        val run = if (session.geometry.scale > 1 && !thresholds.upscales(AiThresholds.shownPercent(plan))) {
            PageRun(null, Fallback.UNNEEDED, RunStats.NONE)
        } else {
            TileEngine.run(session, src, limits, canceled, gate, gray = gray)
        }
        val big = run.bitmap
        return Cancellation.during(canceled) {
            if (big == null) {
                AiRendered(BitmapUtils.resample(src, plan, linear, scaling), run)
            } else {
                try {
                    AiRendered(BitmapUtils.resample(big, scaled(plan, session.geometry.scale), linear, scaling.unsharpened), run)
                } finally {
                    big.recycle()
                }
            }
        }
    }

    /**
     * [src] through [sessions]' models in turn (where [filters] has one for its index, that
     * filter instead, on the whole page; null sessions are such), then resampled as [plan] (in [src]'s pixels)
     * and [scaling] say, never sharpened ([Scaling.unsharpened]), or with a null [plan] the last
     * model's output as it is, at its full size; no bitmap when the chain falls back ([ChainRun.fallback]), when
     * nothing else is made: the page shows as it would without AI. Only the models of [steps]
     * run (by default: an upscaler where the page shows larger than its input to it, and every
     * 1x model); the chain falls back as [Fallback.UNNEEDED] when
     * [steps] is empty. All models share [limits]' time, toward which
     * time [hold] held them back does not count. [expect] gives the milliseconds a model is
     * expected to take on an input of so many pixels (0: unknown): a chain expected to take
     * longer than the limit falls back at once, and each model stops as soon as it would leave
     * the models after it too little time. A [ChainStep.shrunk] step's output is reduced evenly
     * to [limits]' output cap as it is made ([outputSize]); a [ChainStep.reading] step's input is
     * reduced to that size first ([toReading]), and no other is. [sessions]
     * hold, at each step's index, the session that runs it (a [ChainStep.half] step's 2x choice,
     * a [ChainStep.fallback] step's fallback model), null for a filter. With [consume], [src] is
     * recycled as soon as the first model's output replaces it, to hold one page less.
     * [onStep] hears each model's run on its input, once it ran a tile, and [onCut] one [canceled]
     * after its first tile ([TileEngine.run]). [onOutput] hears each output as a model starts on
     * it, or once a filter has made it. With [keepBytes] above 0
     * the last model's output is kept as the run's [ChainRun.detail], reduced evenly to at most
     * [keepBytes] ([reduced]). Throws [java.util.concurrent.CancellationException] once
     * [canceled]. [src] is only read, unless [consume]. A filter that leaves the page as it is counts as not run;
     * when none of [steps] ran, the chain falls back as [Fallback.UNNEEDED].
     */
    fun chain(
        sessions: List<Session?>,
        src: Bitmap,
        plan: Plan?,
        scaling: Scaling = Scaling.DEFAULT,
        linear: Boolean = false,
        limits: PageLimits = PageLimits(),
        canceled: () -> Boolean = { false },
        gate: () -> Fallback? = { null },
        clock: () -> Long = SystemClock::elapsedRealtime,
        hold: () -> Boolean = { false },
        expect: (index: Int, pixels: Long) -> Long = { _, _ -> 0L },
        onStep: (index: Int, pixels: Long, stats: RunStats) -> Unit = { _, _, _ -> },
        onCut: (index: Int, pixels: Long, stats: RunStats) -> Unit = { _, _, _ -> },
        onOutput: () -> Unit = {},
        steps: List<ChainStep> = sessions.map { ChainModel(AiStep.ARTIFACTS, it?.geometry?.scale ?: 1) }.let { models ->
            if (plan == null) stepsOf(models.indices.toList(), models, src.width, src.height, limits.maxOutputPixels)
            else steps(models, src.width, src.height, plan, AiThresholds(cleanupPct = AiThresholds.ALWAYS), maxOutput = limits.maxOutputPixels)
        },
        keepBytes: Long = 0,
        filters: Map<Int, PageFilter> = emptyMap(),
        consume: Boolean = false
    ): ChainRun {
        val start = clock()
        if (steps.isEmpty()) return ChainRun(null, Fallback.UNNEEDED, 0, 0)
        val expected = steps.map { expect(it.index, it.pixels).coerceAtLeast(0) }
        if (expected.sum() > limits.timeoutMs) return ChainRun(null, Fallback.TIMEOUT, 0, 0, early = true)
        // Found by the first model's read of the page; each model's output on a gray page is collapsed, so the next one's input stays gray.
        var gray: Boolean? = null
        // The models' own time, without time held.
        var spent = 0L
        var page = src
        var ran = 0
        // The page a model's output replaces is let go of: [src] too, when [consume].
        fun replace(out: Bitmap) {
            if (page !== src || consume) page.recycle()
            page = out
        }
        val srcW = src.width
        val srcH = src.height
        try {
            for ((n, step) in steps.withIndex()) {
                // Time left for this model: what the models after it are expected to take is kept for them.
                val left = limits.timeoutMs - spent - expected.drop(n + 1).sum()
                if (left <= 0) return ChainRun(null, Fallback.TIMEOUT, ran, clock() - start)
                val filter = filters[step.index]
                if (filter != null) {
                    gate()?.let { return ChainRun(null, it, ran, clock() - start) }
                    TileEngine.held(hold, canceled, clock)
                    val t0 = clock()
                    val g = gray ?: GrayPages.isGray(page).also { gray = it }
                    val out = try {
                        Cancellation.during(canceled) { filter.apply(page, g, canceled) }
                    } catch (e: PageRefused) {
                        return ChainRun(null, e.why, ran, clock() - start)
                    }
                    val ms = clock() - t0
                    spent += ms
                    if (out == null) continue
                    onOutput()
                    onStep(step.index, step.pixels, RunStats(1, 1, longArrayOf(ms), ms))
                    replace(out)
                    ran++
                    continue
                }
                val session = sessions[step.index] ?: return ChainRun(null, Fallback.FAILED, ran, clock() - start)
                step.reading?.let { size ->
                    TileEngine.held(hold, canceled, clock)
                    val t0 = clock()
                    replace(Cancellation.during(canceled) { toReading(page, size, scaling) })
                    spent += clock() - t0
                }
                val shrinkTo = if (step.shrunk) outputSize(page.width, page.height, session.geometry.scale, limits.maxOutputPixels) else null
                val run = TileEngine.run(
                    session, page, limits.copy(timeoutMs = left), canceled, gate, clock, hold, gray, shrinkTo = shrinkTo, scaling = scaling.unsharpened,
                    onCut = { onCut(step.index, step.pixels, it) }, onOutput = onOutput
                )
                spent += run.stats.totalMs
                if (run.stats.tiles > 0) onStep(step.index, step.pixels, run.stats)
                val out = run.bitmap ?: return ChainRun(null, run.fallback ?: Fallback.FAILED, ran, clock() - start)
                gray = run.gray
                replace(out)
                ran++
            }
            if (ran == 0) return ChainRun(null, Fallback.UNNEEDED, 0, clock() - start)
            if (plan == null) {
                val whole = page
                // The caller's from here.
                page = src
                return ChainRun(whole, null, ran, spent, gray = gray == true)
            }
            val sx = page.width.toDouble() / srcW
            val sy = page.height.toDouble() / srcH
            val out = Cancellation.during(canceled) { BitmapUtils.resample(page, scaled(plan, sx, sy), linear, scaling.unsharpened) }
            if (keepBytes <= 0 || page === src) return ChainRun(out, null, ran, clock() - start, gray = gray == true)
            val full = page
            // Owned by [reduced] from here: it hands back the output or frees it.
            page = src
            val detail = try {
                Cancellation.during(canceled) { reduced(full, keepBytes, linear, scaling) }
            } catch (t: Throwable) {
                out.recycle()
                throw t
            }
            return ChainRun(out, null, ran, clock() - start, detail = detail, gray = gray == true)
        } finally {
            if (page !== src) page.recycle()
        }
    }

    /**
     * [full] when it holds at most [maxBytes], else [full] reduced evenly to fit, as [scaling]
     * resamples without sharpening ([linear]: in linear light), and [full] recycled.
     */
    fun reduced(full: Bitmap, maxBytes: Long, linear: Boolean = false, scaling: Scaling = Scaling.DEFAULT): Bitmap {
        if (full.byteCount.toLong() <= maxBytes) return full
        try {
            val (w, h) = reducedSize(full.width, full.height, maxBytes, full.byteCount.toLong())
            return BitmapUtils.resample(full, Plan(w, h, 0.0, 0.0, full.width.toDouble(), full.height.toDouble()), linear, scaling.unsharpened)
        } finally {
            full.recycle()
        }
    }

    /**
     * [page] whole at [size], as [scaling] resamples without sharpening: a descreen model's
     * input ([ChainStep.reading]). Never in linear light, which would lighten the dots' tone
     * before the model evens them out.
     */
    private fun toReading(page: Bitmap, size: Dims, scaling: Scaling): Bitmap =
        BitmapUtils.resample(page, Plan(size.width, size.height, 0.0, 0.0, page.width.toDouble(), page.height.toDouble()), false, scaling.unsharpened)

    /** The size [reduced] makes of a [width] x [height] page holding [bytes] (ARGB by default) to fit [maxBytes]: its own when it fits. */
    fun reducedSize(width: Int, height: Int, maxBytes: Long, bytes: Long = width.toLong() * height * 4): IntArray {
        if (bytes <= maxBytes) return intArrayOf(width, height)
        val f = sqrt(maxBytes.toDouble() / bytes)
        return intArrayOf((width * f).toInt().coerceAtLeast(1), (height * f).toInt().coerceAtLeast(1))
    }

    /**
     * The [models] of a chain that run on a [width] x [height] page shown as [plan], each with
     * its input's pixels: those [thresholds] let run at the size the page shows at against
     * their input ([AiThresholds.shownPercent]), the models before them having enlarged it.
     * [width] x [height] is the chain's input: the page as decoded ([ReaderAi.inputOf]), as
     * [plan] is in its pixels. [read] scales the shown size to
     * the size the page is read at, against the page's own pixels ([Judged.steps]). Every model here
     * runs on its whole input ([atReading] reduces a descreen model's); one whose output would pass [maxOutput] runs as its 2x choice
     * where that fits ([ChainModel.half]), else as its [ChainModel.over] says: left out, or the
     * fallback 2x model or the upscaler itself, its output reduced to fit as it is made
     * ([ChainStep.shrunk]). With [skipped], the indices of upscalers left out so go to it.
     */
    fun steps(
        models: List<ChainModel>, width: Int, height: Int, plan: Plan, thresholds: AiThresholds = AiThresholds(), read: Double = 1.0,
        maxOutput: Long = PageLimits.DEFAULT_MAX_OUTPUT_PIXELS, skipped: MutableList<Int>? = null
    ): List<ChainStep> = walk(models, width, height, maxOutput, skipped) { _, m, scale -> thresholds.runs(m.rule, AiThresholds.shownPercent(plan, scale) * read) }

    /**
     * The steps of [models] on a [width] x [height] input that [runs] lets run, told each
     * model's index and its input's side over the chain input's; each step's output kept within
     * [maxOutput] as [steps] says, the upscalers left out for it added to [skipped].
     */
    private fun walk(
        models: List<ChainModel>, width: Int, height: Int, maxOutput: Long, skipped: MutableList<Int>?, runs: (Int, ChainModel, Double) -> Boolean
    ): List<ChainStep> {
        val out = ArrayList<ChainStep>()
        var w = width
        var h = height
        for ((i, m) in models.withIndex()) {
            if (!runs(i, m, w.toDouble() / width)) continue
            val px = w.toLong() * h
            val over = m.over
            val step: ChainStep
            val scale: Int
            when {
                px * m.scale * m.scale <= maxOutput -> {
                    step = ChainStep(i, px)
                    scale = m.scale
                }
                m.half && m.scale > 2 && px * 4 <= maxOutput -> {
                    step = ChainStep(i, px, half = true)
                    scale = 2
                }
                // An input past the cap: only reached by a chain not judged as the reader judges its pages.
                m.scale == 1 -> {
                    step = ChainStep(i, px, shrunk = true)
                    scale = 1
                }
                over is Oversize.TwoX -> {
                    step = ChainStep(i, px, fallback = true, shrunk = px * 4 > maxOutput)
                    scale = 2
                }
                over is Oversize.Main -> {
                    step = ChainStep(i, px, shrunk = true)
                    scale = m.scale
                }
                else -> {
                    skipped?.add(i)
                    continue
                }
            }
            out += step
            val size = outputSize(w, h, scale, maxOutput)
            w = size[0]
            h = size[1]
        }
        return out
    }

    /**
     * [steps] of [models] on a [width] x [height] page read at [scale] times its side, the last
     * one on the page reduced to that size where it may be ([ChainModel.reading]) and the page is
     * read smaller than it is. A model with another after it takes the whole page, so that no
     * other sees a reduced one. The larger axis decides, as for the thresholds
     * ([AiThresholds.shownPercent]); a page read just as it shows is reduced to exactly its
     * [shown] size, so that its output is not resampled again.
     */
    fun atReading(steps: List<ChainStep>, models: List<ChainModel>, width: Int, height: Int, scale: Double, shown: Dims? = null): List<ChainStep> {
        val last = steps.lastOrNull() ?: return steps
        if (!models[last.index].reading || scale >= 1 || last.pixels != width.toLong() * height) return steps
        val to = shown ?: Dims((width * scale).roundToInt().coerceAtLeast(1), (height * scale).roundToInt().coerceAtLeast(1))
        if (to.width == width && to.height == height) return steps
        return steps.dropLast(1) + last.copy(pixels = to.width.toLong() * to.height, reading = to)
    }

    /**
     * The size of the output of a model [scale] times larger out than in on a [w] x [h] input:
     * its full size, or that reduced evenly to at most [maxOutput] pixels.
     */
    fun outputSize(w: Int, h: Int, scale: Int, maxOutput: Long): IntArray {
        val fw = w.toLong() * scale
        val fh = h.toLong() * scale
        if (fw * fh <= maxOutput) return intArrayOf(fw.toInt(), fh.toInt())
        val f = sqrt(maxOutput.toDouble() / (fw * fh))
        var ow = (fw * f).toInt().coerceIn(1, fw.toInt())
        var oh = (fh * f).toInt().coerceIn(1, fh.toInt())
        while (ow.toLong() * oh > maxOutput && (ow > 1 || oh > 1)) if (ow >= oh) ow-- else oh--
        return intArrayOf(ow, oh)
    }

    /** The pixels of [step]'s output, [models] its chain's: its input's times its scale (2 for a 2x choice or fallback), at most [maxOutput] where it is reduced as it is made. */
    fun outputPixels(step: ChainStep, models: List<ChainModel>, maxOutput: Long = PageLimits.DEFAULT_MAX_OUTPUT_PIXELS): Long {
        val scale = if (step.half || step.fallback) 2 else models[step.index].scale
        val full = step.pixels * scale * scale
        return if (step.shrunk) minOf(full, maxOutput) else full
    }

    /**
     * The handles of [thresholds] that decide some of [models] ([ChainModel.rule]), as part of a
     * processed page's key where the models that run are not known before its decode: "u" and
     * the upscale handle (and the fallback setting's choice, as [runKey] names it, unless none),
     * "c" and the cleanup one, [MEASURE], then what decides the read size ([ReadSize.key]) after
     * "|"; empty for no models.
     */
    fun handles(models: List<ChainModel>, thresholds: AiThresholds, read: ReadSize? = null): String = buildString {
        val up = models.firstOrNull { it.rule == AiStep.UPSCALE }
        if (up != null) append("u").append(thresholds.upscalePct)
        when (val over = up?.over) {
            is Oversize.TwoX -> append("~").append(over.model.id)
            Oversize.Main -> append("!")
            else -> Unit
        }
        if (models.any { it.rule == AiStep.ARTIFACTS }) append("c").append(thresholds.cleanupPct)
        if (isNotEmpty()) append(MEASURE)
        if (isNotEmpty() && read != null) append('|').append(read.key)
    }

    /**
     * What the handles' percentages are of, in [handles]: the page's own side ([Judged.percent]).
     * Pages kept under a key without it were judged against another measure and are not read back.
     */
    const val MEASURE = "@own"

    /** What a step on the page at its reading size ends in, in [runKey]. */
    const val READING = "@"

    /** The models that run, [run] (indices into the chain), as part of a processed page's key: "r" and the indices, as "r0,2". */
    fun runKey(run: List<Int>): String = run.joinTo(StringBuilder("r"), ",").toString()

    /**
     * [runKey] of [steps] of a chain of [models], each in place of a model past the output cap
     * named as it runs: a fallback 2x model's id after "~", the upscaler itself shrunk "!", as
     * "r0~id,1"; such steps follow the fallback setting, which other pages kept do not. A step on
     * the page at its reading size ([ChainStep.reading]) ends in [READING]; the size is not
     * named, as the page shows alike whichever it was.
     */
    fun runKey(steps: List<ChainStep>, models: List<ChainModel>): String = steps.joinTo(StringBuilder("r"), ",") { s ->
        val over = models.getOrNull(s.index)?.over
        when {
            s.fallback && over is Oversize.TwoX -> "${s.index}~${over.model.id}"
            s.shrunk && !s.fallback && over is Oversize.Main -> "${s.index}!"
            s.reading != null -> "${s.index}$READING"
            else -> "${s.index}"
        }
    }.toString()

    /** The models [run] (indices into [models], in order) as the steps of a chain on a [width] x [height] input, kept within [maxOutput] as [steps] keeps them. */
    fun stepsOf(run: List<Int>, models: List<ChainModel>, width: Int, height: Int, maxOutput: Long = PageLimits.DEFAULT_MAX_OUTPUT_PIXELS): List<ChainStep> {
        val ran = run.toSet()
        return walk(models, width, height, maxOutput, null) { i, _, _ -> i in ran }
    }

    /**
     * Every one of [models] as the steps of a chain on a whole [width] x [height] page kept at
     * its full output ([ReaderAi.upscale]), kept within [maxOutput] as [steps] keeps them; null
     * when none left enlarges the page, or it is past [maxOutput] itself: it stays as it is.
     */
    fun wholeSteps(models: List<ChainModel>, width: Int, height: Int, maxOutput: Long = PageLimits.DEFAULT_MAX_OUTPUT_PIXELS): List<ChainStep>? {
        if (width <= 0 || height <= 0 || width.toLong() * height > maxOutput) return null
        return stepsOf(models.indices.toList(), models, width, height, maxOutput).takeIf { all -> all.any { models[it.index].scale > 1 } }
    }

    /**
     * What runs step [s] in place of its model of [chain] (seen as [models]): its 2x choice
     * ([Models.twoX]) or the fallback 2x model ([Oversize.TwoX]); null for the model itself.
     */
    fun alternateOf(chain: List<AiModel>, models: List<ChainModel>, s: ChainStep): AiModel? = when {
        s.half -> Models.twoX(chain[s.index])
        s.fallback -> (models.getOrNull(s.index)?.over as? Oversize.TwoX)?.model
        else -> null
    }

    /** [plan] for a source [scale] times larger. */
    fun scaled(plan: Plan, scale: Int): Plan = scaled(plan, scale.toDouble(), scale.toDouble())

    /** [plan] for a source [sx] times wider and [sy] times taller. */
    fun scaled(plan: Plan, sx: Double, sy: Double): Plan =
        plan.copy(x = plan.x * sx, y = plan.y * sy, spanW = plan.spanW * sx, spanH = plan.spanH * sy)
}
