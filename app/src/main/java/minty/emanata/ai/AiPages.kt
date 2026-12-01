package minty.emanata.ai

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
        val sdk = Build.VERSION.SDK_INT
        val heat = Heat(
            sdk, SystemClock::elapsedRealtime,
            thermal = { if (sdk >= 29) pm.currentThermalStatus else null },
            headroom = { if (sdk >= 30) pm.getThermalHeadroom(FORECAST_S) else Float.NaN },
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
 * when asked for ([AiPages.chain]'s `keepBytes`); the caller frees it.
 */
class ChainRun(val bitmap: Bitmap?, val fallback: Fallback?, val ran: Int, val ms: Long, val early: Boolean = false, val detail: Bitmap? = null)

/**
 * A model of a chain that runs on a whole page at once, not in tiles ([AiPages.chain]): [apply]
 * gives [page] cleaned (kept gray when [gray]), or null to pass it on as it is ([DeJpeg]).
 */
internal fun interface PageFilter {
    fun apply(page: Bitmap, gray: Boolean, canceled: () -> Boolean): Bitmap?
}

/**
 * A model of a chain that runs on a page: [index] in the chain, on an input of [pixels]. Where
 * its output would pass the output cap ([PageLimits.maxOutputPixels]): [half], its 2x choice
 * ([ModelCatalog.twoX]) runs in its place; [reduced], its input was reduced evenly to fit.
 */
data class ChainStep(val index: Int, val pixels: Long, val half: Boolean = false, val reduced: Boolean = false)

/**
 * A model of a chain as the step decisions ([AiPages.steps]) see it: what it does ([step]),
 * times larger out than in ([scale]), and whether a 2x choice may run in its place ([half]).
 */
data class ChainModel(val step: AiStep, val scale: Int, val half: Boolean = false) {
    /**
     * The step whose rule ([AiThresholds.runs]) decides it: Upscale for any enlarging model,
     * Artifacts for any 1x one (descreen included, and one picked as Upscale).
     */
    val rule: AiStep
        get() = if (scale > 1) AiStep.UPSCALE else AiStep.ARTIFACTS

    companion object {
        fun of(m: AiModel) = ChainModel(m.step, m.scale, ModelCatalog.twoX(m) != null)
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
     * and [scaling] say, never sharpened ([Scaling.unsharpened]); no bitmap when the chain falls back ([ChainRun.fallback]), when
     * nothing else is made: the page shows as it would without AI. Only the models of [steps]
     * run (by default: an upscaler where the page shows larger than its input to it, and every
     * 1x model); the chain falls back as [Fallback.UNNEEDED] when
     * [steps] is empty. All models share [limits]' time, toward which
     * time [hold] held them back does not count. [expect] gives the milliseconds a model is
     * expected to take on an input of so many pixels (0: unknown): a chain expected to take
     * longer than the limit falls back at once, and each model stops as soon as it would leave
     * the models after it too little time. A model whose output would pass [limits]' output
     * cap runs on its input reduced evenly to fit ([fitted]); [sessions] hold, at each step's
     * index, the session that runs it (a [ChainStep.half] step's 2x choice), null for a filter.
     * [onStep] hears each model's run on its input, once it ran a tile. With [keepBytes] above 0
     * the last model's output is kept as the run's [ChainRun.detail], reduced evenly to at most
     * [keepBytes] ([reduced]). Throws [java.util.concurrent.CancellationException] once
     * [canceled]. [src] is only read. A filter that leaves the page as it is counts as not run;
     * when none of [steps] ran, the chain falls back as [Fallback.UNNEEDED].
     */
    fun chain(
        sessions: List<Session?>,
        src: Bitmap,
        plan: Plan,
        scaling: Scaling = Scaling.DEFAULT,
        linear: Boolean = false,
        limits: PageLimits = PageLimits(),
        canceled: () -> Boolean = { false },
        gate: () -> Fallback? = { null },
        clock: () -> Long = SystemClock::elapsedRealtime,
        hold: () -> Boolean = { false },
        expect: (index: Int, pixels: Long) -> Long = { _, _ -> 0L },
        onStep: (index: Int, pixels: Long, stats: RunStats) -> Unit = { _, _, _ -> },
        steps: List<ChainStep> = steps(
            sessions.map { ChainModel(AiStep.ARTIFACTS, it?.geometry?.scale ?: 1) }, src.width, src.height, plan,
            AiThresholds(cleanupPct = AiThresholds.ALWAYS), maxOutput = limits.maxOutputPixels
        ),
        keepBytes: Long = 0,
        filters: Map<Int, PageFilter> = emptyMap()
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
                    val out = Cancellation.during(canceled) { filter.apply(page, g, canceled) }
                    val ms = clock() - t0
                    spent += ms
                    if (out == null) continue
                    onStep(step.index, step.pixels, RunStats(1, 1, longArrayOf(ms), ms))
                    if (page !== src) page.recycle()
                    page = out
                    ran++
                    continue
                }
                val session = sessions[step.index] ?: return ChainRun(null, Fallback.FAILED, ran, clock() - start)
                val fit = fitted(page.width, page.height, session.geometry.scale, limits.maxOutputPixels)
                if (fit[0] != page.width || fit[1] != page.height) {
                    val small = Cancellation.during(canceled) {
                        BitmapUtils.resample(page, Plan(fit[0], fit[1], 0.0, 0.0, page.width.toDouble(), page.height.toDouble()), linear, scaling.unsharpened)
                    }
                    if (page !== src) page.recycle()
                    page = small
                }
                val run = TileEngine.run(session, page, limits.copy(timeoutMs = left), canceled, gate, clock, hold, gray)
                spent += run.stats.totalMs
                if (run.stats.tiles > 0) onStep(step.index, step.pixels, run.stats)
                val out = run.bitmap ?: return ChainRun(null, run.fallback ?: Fallback.FAILED, ran, clock() - start)
                gray = run.gray
                if (page !== src) page.recycle()
                page = out
                ran++
            }
            if (ran == 0) return ChainRun(null, Fallback.UNNEEDED, 0, clock() - start)
            val sx = page.width.toDouble() / src.width
            val sy = page.height.toDouble() / src.height
            val out = Cancellation.during(canceled) { BitmapUtils.resample(page, scaled(plan, sx, sy), linear, scaling.unsharpened) }
            if (keepBytes <= 0 || page === src) return ChainRun(out, null, ran, clock() - start)
            val full = page
            // Owned by [reduced] from here: it hands back the output or frees it.
            page = src
            val detail = try {
                Cancellation.during(canceled) { reduced(full, keepBytes, linear, scaling) }
            } catch (t: Throwable) {
                out.recycle()
                throw t
            }
            return ChainRun(out, null, ran, clock() - start, detail = detail)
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
     * [width] x [height] is the chain's input: the page after its reduction to
     * [ReaderAi.MAX_INPUT_PIXELS], as [plan] is in its pixels. [read] scales the shown size to
     * the size the page is read at, against the page's own pixels ([Judged.steps]). A model whose output would pass
     * [maxOutput] runs as its 2x choice where it has one ([ChainModel.half]), else on its input
     * reduced evenly to fit ([fitted]); a 2x choice whose output would pass it is reduced too.
     */
    fun steps(
        models: List<ChainModel>, width: Int, height: Int, plan: Plan, thresholds: AiThresholds = AiThresholds(), read: Double = 1.0,
        maxOutput: Long = PageLimits.DEFAULT_MAX_OUTPUT_PIXELS
    ): List<ChainStep> = walk(models, width, height, maxOutput) { _, m, scale -> thresholds.runs(m.rule, AiThresholds.shownPercent(plan, scale) * read) }

    /**
     * The steps of [models] on a [width] x [height] input that [runs] lets run, told each
     * model's index and its input's side over the chain input's; each step's input and output
     * kept within [maxOutput] as [steps] says.
     */
    private fun walk(models: List<ChainModel>, width: Int, height: Int, maxOutput: Long, runs: (Int, ChainModel, Double) -> Boolean): List<ChainStep> {
        val out = ArrayList<ChainStep>()
        var w = width
        var h = height
        for ((i, m) in models.withIndex()) {
            if (!runs(i, m, w.toDouble() / width)) continue
            val half = m.half && m.scale > 2 && w.toLong() * h * m.scale * m.scale > maxOutput
            val scale = if (half) 2 else m.scale
            val fit = fitted(w, h, scale, maxOutput)
            out += ChainStep(i, fit[0].toLong() * fit[1], half, reduced = fit[0] != w || fit[1] != h)
            w = fit[0] * scale
            h = fit[1] * scale
        }
        return out
    }

    /**
     * The size a [w] x [h] input is reduced to, evenly, so a model [scale] times larger out
     * than in makes at most [maxOutput] pixels of it: its own when that fits.
     */
    fun fitted(w: Int, h: Int, scale: Int, maxOutput: Long): IntArray {
        val square = scale.toLong() * scale
        if (w.toLong() * h * square <= maxOutput) return intArrayOf(w, h)
        val f = sqrt(maxOutput.toDouble() / (w.toLong() * h * square))
        var fw = (w * f).toInt().coerceIn(1, w)
        var fh = (h * f).toInt().coerceIn(1, h)
        while (fw.toLong() * fh * square > maxOutput && (fw > 1 || fh > 1)) if (fw >= fh) fw-- else fh--
        return intArrayOf(fw, fh)
    }

    /**
     * The handles of [thresholds] that decide some of [models] ([ChainModel.rule]), as part of a
     * processed page's key where the models that run are not known before its decode: "u" and
     * the upscale handle, "c" and the cleanup one, [MEASURE], then what decides the read size
     * ([ReadSize.key]) after "|"; empty for no models.
     */
    fun handles(models: List<ChainModel>, thresholds: AiThresholds, read: ReadSize? = null): String = buildString {
        if (models.any { it.rule == AiStep.UPSCALE }) append("u").append(thresholds.upscalePct)
        if (models.any { it.rule == AiStep.ARTIFACTS }) append("c").append(thresholds.cleanupPct)
        if (isNotEmpty()) append(MEASURE)
        if (isNotEmpty() && read != null) append('|').append(read.key)
    }

    /**
     * What the handles' percentages are of, in [handles]: the page's own side ([Judged.percent]).
     * Pages kept under a key without it were judged against another measure and are not read back.
     */
    const val MEASURE = "@own"

    /** The models that run, [run] (indices into the chain), as part of a processed page's key: "r" and the indices, as "r0,2". */
    fun runKey(run: List<Int>): String = run.joinTo(StringBuilder("r"), ",").toString()

    /** The models [run] (indices into [models], in order) as the steps of a chain on a [width] x [height] input, kept within [maxOutput] as [steps] keeps them. */
    fun stepsOf(run: List<Int>, models: List<ChainModel>, width: Int, height: Int, maxOutput: Long = PageLimits.DEFAULT_MAX_OUTPUT_PIXELS): List<ChainStep> {
        val ran = run.toSet()
        return walk(models, width, height, maxOutput) { i, _, _ -> i in ran }
    }

    /** [plan] for a source [scale] times larger. */
    fun scaled(plan: Plan, scale: Int): Plan = scaled(plan, scale.toDouble(), scale.toDouble())

    /** [plan] for a source [sx] times wider and [sy] times taller. */
    fun scaled(plan: Plan, sx: Double, sy: Double): Plan =
        plan.copy(x = plan.x * sx, y = plan.y * sy, spanW = plan.spanW * sx, spanH = plan.spanH * sy)
}
