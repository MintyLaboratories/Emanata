package minty.emanata.ai

import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import minty.emanata.reader.BitmapUtils
import minty.emanata.reader.Plan
import minty.emanata.reader.Scaling
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Why a page kept its plain (Lanczos3) rendering instead of a model's. */
enum class Fallback {
    /** The page would not finish within its time. */
    TIMEOUT,

    /** Its output would take more memory than a page may. */
    TOO_LARGE,

    /** It has transparency, which models do not keep. */
    TRANSLUCENT,

    /** Its pixels are not readable: recycled, or not ARGB_8888 (a hardware or 16-bit bitmap). */
    UNREADABLE,

    /** It is shown no larger than it is, so an upscale would be resampled away ([AiPages]). */
    UNNEEDED,

    /** Conditions say stop: the device is hot, or battery saver is on ([AiConditions]). */
    PAUSED,

    /** The model failed on a tile, or was closed. */
    FAILED,

    /** A model of its chain would not open ([ReaderAi]): tried again once the reader's models close. */
    UNOPENED
}

/** Bounds on one page's run: [timeoutMs] for all its tiles, at most [maxOutputPixels] of output. */
data class PageLimits(val timeoutMs: Long = DEFAULT_TIMEOUT_MS, val maxOutputPixels: Long = DEFAULT_MAX_OUTPUT_PIXELS) {
    companion object {
        const val DEFAULT_TIMEOUT_MS = 30_000L

        /** 32 MP, 128 MB of ARGB_8888: a 2000 x 4000 page at 2x. */
        const val DEFAULT_MAX_OUTPUT_PIXELS = 32L shl 20
    }
}

/**
 * What one page's run did: tiles run of all planned, each tile's milliseconds, the whole run's,
 * the tile [size] (0: pieces, or a shrunk run's tiles), and why it stopped before its last tile
 * ([stop]; null when it ran all, or when it was not said).
 */
class RunStats(val tiles: Int, val planned: Int, val tileMs: LongArray, val totalMs: Long, val size: Int = 0, val stop: Fallback? = null) {
    /**
     * The run's time for all [planned] tiles: [totalMs] once all ran; else, with at least
     * [TileEngine.PACE_AFTER] or half of them run, the time outside tiles, the first tile's (it
     * carries the GPU's warm-up) and the later ones' mean for each tile left (the first's when it
     * ran alone, as one of two large pieces); null with fewer.
     */
    val fullMs: Long?
        get() = when {
            planned <= 0 -> null
            tiles >= planned -> totalMs
            tiles < minOf(TileEngine.PACE_AFTER, (planned + 1) / 2) -> null
            else -> {
                val inTiles = tileMs.take(tiles).sum()
                val later = if (tiles == 1) tileMs[0].toDouble() else (inTiles - tileMs[0]).toDouble() / (tiles - 1)
                totalMs - inTiles + tileMs[0] + (later * (planned - 1)).toLong()
            }
        }

    companion object {
        /** A run that never started. */
        val NONE = RunStats(0, 0, LongArray(0), 0)
    }
}

/** A page's run: [bitmap] when it finished, else why not ([fallback]); [gray] when its output was collapsed to gray. */
class PageRun(val bitmap: Bitmap?, val fallback: Fallback?, val stats: RunStats, val gray: Boolean = false)

/** What one read of a page found: whether every pixel is [opaque], and whether it is [gray] ([GrayPages.isGray]) when asked. */
class PageScan(val opaque: Boolean, val gray: Boolean)

/**
 * A model ready to run tiles: opened ([model]), measured ([geometry]), with its tile [size],
 * computing in fp16 when [fp16]; with [pick], each page's tile size is its choice for the
 * page's width and height, at most [size] ([sizeFor]); with [tooLarge], sizes past the default
 * may be given up as too large for the device ([shrink]; true when one was); with [paced], it
 * hears how its pages ran ([heard]); with [geometries], a size runs at its own margin there
 * ([geometryFor]). Closing it closes the model; a run in progress then falls
 * back. A model of one tile size ([TileModel.fixedSize]) runs only at that size. With
 * [untiled] (whether one run may take an input of so many pixels wide and high), a 1x page
 * runs in one go where it fits, else in the fewest large pieces that fit ([pieces]). Tiles
 * of a size in [tight], and pieces of so many input pixels as [crowded] says, share their GPU
 * buffers on every page ([shares]).
 */
internal class Session(
    val model: TileModel,
    val geometry: Geometry,
    val size: Int,
    val fp16: Boolean = false,
    private val pick: ((Int, Int) -> Int)? = null,
    private val tooLarge: ((Int) -> Boolean)? = null,
    private val paced: ((RunStats) -> Unit)? = null,
    private val untiled: ((Int, Int) -> Boolean)? = null,
    private val geometries: Map<Int, Geometry> = emptyMap(),
    private val tight: Set<Int> = emptySet(),
    private val crowded: ((Long) -> Boolean)? = null
) : AutoCloseable {
    init {
        require(TilePlan.fits(size, geometry)) { "Tile $size too small for margin ${geometry.margin}" }
        model.fixedSize?.let { require(it == size) { "Model runs $it px tiles only, not $size" } }
    }

    /** The largest tile size runs take: [size], until a feature map past the GPU's largest buffer lowers it ([smaller]). */
    @Volatile
    var ceiling: Int = size
        private set

    /** The tile size of the latest run ([TileEngine.run]); [size] before any. */
    @Volatile
    var lastSize: Int = size
        internal set

    /** The tile sizes its pages may run in: those with a geometry of their own (pages explore them), else [size]. */
    val sizes: Set<Int> get() = geometries.keys.ifEmpty { setOf(size) }

    /** The geometry tiles of [size] run at: their own margin where it was widened for them, else [geometry]. */
    fun geometryFor(size: Int): Geometry = geometries[size] ?: geometry

    /** The tile size for a [width] x [height] page: [pick]'s within [ceiling] when it fits, else [ceiling]; always [size] for a model of one size. */
    fun sizeFor(width: Int, height: Int): Int =
        if (model.fixedSize != null) size else pick?.invoke(width, height)?.takeIf { it <= ceiling && TilePlan.fits(it, geometryFor(it)) } ?: ceiling

    /**
     * After a run in [failed] px tiles took a feature map past the GPU's largest buffer: runs
     * take the next smaller of [TileSizing.SIZES] that fits from now on, and [failed] is given
     * up when past the default ([shrink]). False when none is smaller, or the model runs one size.
     */
    fun smaller(failed: Int): Boolean {
        if (model.fixedSize != null) return false
        val next = TileSizing.SIZES.filter { it < failed && TilePlan.fits(it, geometry) }.maxOrNull() ?: return false
        ceiling = minOf(ceiling, next)
        shrink(failed)
        return true
    }

    /** Inputs of this many pixels or more are not run whole: one this large took a buffer past the GPU's largest ([runTooLarge]). */
    @Volatile
    private var runBelow: Long = Long.MAX_VALUE

    /**
     * The pieces a [width] x [height] page runs in, untiled: one ([TilePlan.whole]) where its
     * input fits [untiled], else the fewest that fit ([TilePlan.pieces]), when their inputs
     * hold fewer pixels in all than the page's tiles at [sizeFor] would. Null for tiles: a
     * model that is not 1x, runs one size, or has no [untiled].
     */
    fun pieces(width: Int, height: Int): List<Tile>? {
        if (geometry.scale != 1 || model.fixedSize != null) return null
        val fits = untiled ?: return null
        val size = sizeFor(width, height)
        val core = TilePlan.core(size, geometry)
        val columns = TilePlan.starts(width, core).size
        val rows = TilePlan.starts(height, core).size
        val pieces = TilePlan.pieces(width, height, geometry, columns, rows) { w, h -> w.toLong() * h < runBelow && fits(w, h) } ?: return null
        val tiled = columns.toLong() * rows * size * size
        return pieces.takeIf { p -> p.sumOf { it.input.width.toLong() * it.input.height } < tiled }
    }

    /**
     * Whether a [width] x [height] page in tiles of [size], or in [pieces] where given, shares its
     * GPU buffers ([TileModel.shareBuffers]): a page large with its output, which is [shrinkTo]
     * where given (`[width, height]`), else at the model's scale ([LARGE_PIXELS]); or one whose
     * tiles ([tight]) or pieces ([crowded]) fit the memory budget but may pass it with what
     * ncnn's pool holds for them ([TileSizing.tight]). The GPU's largest single buffer does not
     * count: the pool makes none larger. Others take the pool: whether sharing slows a page is
     * open.
     */
    fun shares(width: Int, height: Int, size: Int, pieces: List<Tile>? = null, shrinkTo: IntArray? = null): Boolean {
        val page = width.toLong() * height
        val output = shrinkTo?.let { (w, h) -> w.toLong() * h } ?: (page * geometry.scale * geometry.scale)
        return when {
            page + output >= LARGE_PIXELS -> true
            pieces == null -> size in tight
            else -> pieces.any { crowded?.invoke(it.input.width.toLong() * it.input.height) == true }
        }
    }

    /** True when a [width] x [height] page runs in one go ([pieces]). */
    fun whole(width: Int, height: Int): Boolean = pieces(width, height)?.size == 1

    /**
     * The input pixels a run on [pixels] of a page shaped as [width] x [height] works through:
     * its pieces' inputs, overlaps included, where it runs in two or more ([pieces]); else [pixels].
     */
    fun workPixels(pixels: Long, width: Int, height: Int): Long {
        if (pixels <= 0 || width <= 0 || height <= 0) return pixels
        val f = sqrt(pixels.toDouble() / (width.toLong() * height))
        val p = pieces(max(1, (width * f).roundToInt()), max(1, (height * f).roundToInt()))
        return if (p == null || p.size < 2) pixels else p.sumOf { it.input.width.toLong() * it.input.height }
    }

    /** After a run on an input of [pixels] took a buffer past the GPU's largest: no input that large runs whole from now on. */
    fun runTooLarge(pixels: Long) {
        runBelow = minOf(runBelow, pixels)
    }

    /**
     * After a run in [failed] px tiles (by default the latest run's) failed: remembers it as too
     * large on this device when it is past the default ([TileTuning]), so the model opens next
     * in smaller tiles. False when there is nothing to give up.
     */
    fun shrink(failed: Int = lastSize): Boolean = tooLarge?.invoke(failed) ?: false

    /** Hears a page's run ([stats]): its tile times explore or hold the tile sizes ([TileTiming.heard]). */
    fun heard(stats: RunStats) = paced?.invoke(stats)

    override fun close() = model.close()

    companion object {
        /** A page and its output of this many pixels together, 128 MB beside the tiles' buffers, count as large ([shares]): 16.8 MP at 1x, 6.7 MP at 2x. */
        const val LARGE_PIXELS = PageLimits.DEFAULT_MAX_OUTPUT_PIXELS
    }
}

/**
 * Runs a model over whole pages in fixed-size tiles ([TilePlan]), one page at a time in the
 * process: a run waits for the one before ([exclusive]). Between tiles a run stops for:
 * - [canceled]: throws [CancellationException], nothing kept but what [run]'s `onCut` hears;
 * - its time ([PageLimits.timeoutMs]): falls back, also as soon as the tiles left would
 *   take longer than the time left at the pace so far, so no work is spent on a page that
 *   would miss it anyway;
 * - [gate] (heat, battery saver): falls back;
 * - [hold] (the reader turning a page or zooming): waits, the time waited not counted, so
 *   the GPU leaves the reader's frames alone.
 * Output memory is bounded by [PageLimits.maxOutputPixels]; the model's own buffers are freed
 * after every page ([TileModel.trim]), on the GPU and the CPU. A tile whose feature map is past
 * the GPU's largest buffer ([BufferTooLarge]) writes nothing: the page runs again in the next
 * smaller tiles ([Session.smaller]), and falls back when there are none. An untiled page
 * ([Session.pieces]) runs as one input or a few large ones, one after another, each piece's
 * buffers freed before the next; one past that buffer runs again in smaller pieces, or tiles.
 */
internal object TileEngine {
    private const val TAG = "TileEngine"

    private val lock = ReentrantLock(true)

    /** For a bench: every page's tiles share their GPU buffers (true) or take ncnn's pool (false); null: as [Session.shares] says. */
    @Volatile
    var sharing: Boolean? = null

    /** How often a waiting run checks whether it was canceled. */
    private const val WAIT_POLL_MS = 50L

    /** How often a held run checks whether it may go on. */
    private const val HOLD_POLL_MS = 16L

    /**
     * Tiles timed before the pace predicts a miss, the first left out of it: it carries the
     * GPU's warm-up, often several times a later tile's time.
     */
    internal const val PACE_AFTER = 4

    /** Rows of a page read at a time when looking for transparency or color. */
    internal const val SCAN_ROWS = 64

    /**
     * [block] run while no page or model check runs; throws [CancellationException] once
     * [canceled] while waiting for one.
     */
    fun <T> exclusive(canceled: () -> Boolean, block: () -> T): T {
        while (!lock.tryLock(WAIT_POLL_MS, TimeUnit.MILLISECONDS)) {
            if (canceled()) throw CancellationException("AI work canceled while waiting")
        }
        try {
            return block()
        } finally {
            lock.unlock()
        }
    }

    /**
     * [src] through [session]'s model, the output [Geometry.scale] times its size; with [gray]
     * (a gray page), each tile collapsed to gray as it is written ([GrayPages.toGray]); with
     * [gray] null, as [src] is found to be in the read that looks for transparency ([PageRun.gray]).
     * With [shrinkTo] (`[width, height]`, at most the full output) the output is that size
     * instead, each tile's output resampled into it by [scaling] as it is made ([Shrink]): no
     * full-size output is ever held. [onCut] hears the tiles of a run [canceled] after its first
     * one, their time alone. [onOutput] hears when the output is about to be made: not for a page
     * refused before.
     */
    fun run(
        session: Session,
        src: Bitmap,
        limits: PageLimits = PageLimits(),
        canceled: () -> Boolean = { false },
        gate: () -> Fallback? = { null },
        clock: () -> Long = SystemClock::elapsedRealtime,
        hold: () -> Boolean = { false },
        gray: Boolean? = false,
        onTile: (done: Int, of: Int, ms: Long) -> Unit = { _, _, _ -> },
        shrinkTo: IntArray? = null,
        scaling: Scaling = Scaling.DEFAULT.unsharpened,
        onCut: (RunStats) -> Unit = {},
        onOutput: () -> Unit = {}
    ): PageRun = exclusive(canceled) {
        var run: PageRun? = null
        while (run == null) {
            val size = session.sizeFor(src.width, src.height)
            val pieces = if (shrinkTo == null) session.pieces(src.width, src.height) else null
            session.lastSize = size
            val shares = sharing ?: session.shares(src.width, src.height, size, pieces, shrinkTo)
            if (shares) Log.d(TAG, "${src.width} x ${src.height} page: tiles share GPU buffers")
            session.model.shareBuffers(shares)
            try {
                run = runAlone(session, size, pieces, src, limits, canceled, gate, clock, hold, gray, onTile, shrinkTo, scaling, onCut, onOutput)
            } catch (e: BufferTooLarge) {
                if (pieces != null) {
                    // Pieces are near one size: the largest stands for the one that failed.
                    val most = pieces.maxOf { it.input.width.toLong() * it.input.height }
                    Log.w(TAG, "${src.width} x ${src.height} page in ${pieces.size} piece(s) of up to $most px: ${e.message}; smaller pieces or tiles")
                    session.runTooLarge(most)
                    continue
                }
                Log.w(TAG, "$size px tiles: ${e.message}")
                if (!session.smaller(size)) run = PageRun(null, Fallback.FAILED, RunStats.NONE)
            } finally {
                session.model.trim()
                session.model.shareBuffers(false)
            }
        }
        run
    }

    /** Waits while [hold] says so; throws [CancellationException] once [canceled]. The milliseconds waited by [clock]. */
    fun held(hold: () -> Boolean, canceled: () -> Boolean, clock: () -> Long = SystemClock::elapsedRealtime): Long {
        val t0 = clock()
        if (!hold()) return 0
        while (hold()) {
            if (canceled()) throw CancellationException("AI work canceled while held")
            Thread.sleep(HOLD_POLL_MS)
        }
        return clock() - t0
    }

    private fun runAlone(
        session: Session, size: Int, pieces: List<Tile>?, src: Bitmap, limits: PageLimits, canceled: () -> Boolean, gate: () -> Fallback?,
        clock: () -> Long, hold: () -> Boolean, gray: Boolean?, onTile: (Int, Int, Long) -> Unit, shrinkTo: IntArray?, scaling: Scaling,
        onCut: (RunStats) -> Unit, onOutput: () -> Unit
    ): PageRun {
        if (src.isRecycled || src.config != Bitmap.Config.ARGB_8888) return PageRun(null, Fallback.UNREADABLE, RunStats.NONE)
        val shrink = shrinkTo?.let { Shrink.of(src.width, src.height, session.geometryFor(size), it, scaling, size) }
        if (shrinkTo != null && shrink == null) return PageRun(null, Fallback.TOO_LARGE, RunStats.NONE)
        // A shrunk run's tiles keep wider margins: the resampler reads past each core.
        val g = shrink?.geometry ?: session.geometryFor(size)
        val tiles = pieces ?: TilePlan.tiles(src.width, src.height, size, g)
        val times = LongArray(tiles.size)
        // Moved on by the time held, which counts toward neither the limit nor the pace.
        var start = clock()
        // Time spent once the first tile was done.
        var firstSpent = 0L
        // The size only for plain tiles: pieces and shrunk tiles (wider margins, a resample in each tile's time) do not pace it.
        fun stats(done: Int, stop: Fallback? = null) = RunStats(done, tiles.size, times.copyOf(done), clock() - start, if (pieces == null && shrink == null) size else 0, stop)
        fun fallback(why: Fallback, done: Int) = PageRun(null, why, stats(done, why))

        val outW = shrink?.width?.toLong() ?: (src.width.toLong() * g.scale)
        val outH = shrink?.height?.toLong() ?: (src.height.toLong() * g.scale)
        if (outW * outH > limits.maxOutputPixels) return fallback(Fallback.TOO_LARGE, 0)
        gate()?.let { return fallback(it, 0) }
        val read = scan(src, findGray = gray == null, canceled = canceled)
        if (!read.opaque) return fallback(Fallback.TRANSLUCENT, 0)
        val collapse = gray ?: read.gray
        onOutput()
        val out = try {
            Bitmap.createBitmap(outW.toInt(), outH.toInt(), Bitmap.Config.ARGB_8888)
        } catch (e: OutOfMemoryError) {
            return fallback(Fallback.TOO_LARGE, 0)
        }
        // A tile's whole output, before it is shrunk into [out].
        val whole = try {
            shrink?.let { TilePlan.outputSize(size, g).let { side -> Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888) } }
        } catch (e: OutOfMemoryError) {
            out.recycle()
            return fallback(Fallback.TOO_LARGE, 0)
        }
        var kept = false
        var done = 0
        try {
            for ((i, t) in tiles.withIndex()) {
                if (canceled()) throw CancellationException("AI page canceled")
                start += held(hold, canceled, clock)
                if (i > 0) {
                    gate()?.let { return fallback(it, i) }
                    val spent = clock() - start
                    val left = limits.timeoutMs - spent
                    if (i == 1) firstSpent = spent
                    // The tiles left at the pace of those after the first.
                    val ahead = if (i >= PACE_AFTER) (spent - firstSpent).toDouble() / (i - 1) * (tiles.size - i) else 0.0
                    if (left <= 0 || ahead > left) {
                        return fallback(Fallback.TIMEOUT, i)
                    }
                }
                // Pieces differ in shape: the last one's buffers go before the next is run, so no two are held.
                if (pieces != null && i > 0) session.model.trim()
                val t0 = clock()
                val written = if (shrink != null && whole != null) {
                    session.model.run(src, t.input, whole, Box(0, 0, whole.width, whole.height)) ?: return fallback(Fallback.FAILED, i)
                    shrink.into(whole, t, out)
                } else {
                    session.model.run(src, t.input, out, t.crop, t.dx, t.dy) ?: return fallback(Fallback.FAILED, i)
                    Box(t.dx, t.dy, t.crop.width, t.crop.height)
                }
                if (collapse && written != null) GrayPages.toGray(out, written)
                times[i] = clock() - t0
                done = i + 1
                onTile(done, tiles.size, times[i])
            }
            out.setHasAlpha(false)
            kept = true
            return PageRun(out, null, stats(tiles.size), collapse)
        } catch (e: CancellationException) {
            if (done > 0) onCut(RunStats(done, tiles.size, times.copyOf(done), times.take(done).sum()))
            throw e
        } finally {
            if (!kept) out.recycle()
            whole?.recycle()
        }
    }

    /**
     * A run's output reduced evenly to [width] x [height], [fx] x [fy] of its full size, tile by
     * tile: each output pixel is resampled by [scaling] from the one tile whose core holds its
     * center; the tiles' wider [geometry] keeps the filter's reach inside each tile's output.
     */
    class Shrink private constructor(
        val width: Int, val height: Int, private val fx: Double, private val fy: Double, val geometry: Geometry, private val scaling: Scaling
    ) {
        /**
         * Tile [t]'s [whole] output (its input times the scale, less the trim) resampled into
         * [out] at the pixels whose centers its core holds; the box written, null for none.
         */
        fun into(whole: Bitmap, t: Tile, out: Bitmap): Box? {
            val x0 = first(t.dx, fx)
            val x1 = first(t.dx + t.crop.width, fx).coerceAtMost(width)
            val y0 = first(t.dy, fy)
            val y1 = first(t.dy + t.crop.height, fy).coerceAtMost(height)
            if (x1 <= x0 || y1 <= y0) return null
            // Where the tile's output starts in the full-size output.
            val ox = t.dx - t.crop.x
            val oy = t.dy - t.crop.y
            val plan = Plan(x1 - x0, y1 - y0, x0 / fx - ox, y0 / fy - oy, (x1 - x0) / fx, (y1 - y0) / fy)
            val piece = BitmapUtils.resample(whole, plan, false, scaling)
            try {
                val px = IntArray(piece.width * piece.height)
                piece.getPixels(px, 0, piece.width, 0, 0, piece.width, piece.height)
                out.setPixels(px, 0, piece.width, x0, y0, piece.width, piece.height)
            } finally {
                piece.recycle()
            }
            return Box(x0, y0, x1 - x0, y1 - y0)
        }

        companion object {
            /** The first output pixel whose center maps to full-size position [at] or past it, at [f] of full size. */
            private fun first(at: Int, f: Double): Int = ceil(at * f - 0.5 - 1e-9).toInt().coerceAtLeast(0)

            /**
             * The shrink of a [w] x [h] input's output by [geometry] to [to] (`[width, height]`) in
             * tiles of [size]; null when [to] is empty or larger than the full output, or tiles of
             * [size] keep no core with the wider margins.
             */
            fun of(w: Int, h: Int, geometry: Geometry, to: IntArray, scaling: Scaling, size: Int): Shrink? {
                val fullW = w.toLong() * geometry.scale
                val fullH = h.toLong() * geometry.scale
                if (to[0] <= 0 || to[1] <= 0 || to[0] > fullW || to[1] > fullH) return null
                val fx = to[0].toDouble() / fullW
                val fy = to[1].toDouble() / fullH
                // Full-size output pixels the filter reads past a core, then the input pixels that make them.
                val reach = ceil(scaling.filter.radius / minOf(fx, fy)).toInt() + 1
                val wider = Geometry(geometry.scale, geometry.trim, geometry.context + (reach + geometry.scale - 1) / geometry.scale)
                if (!TilePlan.fits(size, wider)) return null
                return Shrink(to[0], to[1], fx, fy, wider, scaling)
            }
        }
    }

    /** True when every pixel of [src] is opaque ([scan]). */
    fun opaque(src: Bitmap): Boolean = scan(src, findGray = false).opaque

    /**
     * Reads [src] once, [SCAN_ROWS] rows at a time, each until settled: its alpha when [alpha]
     * (at once opaque when it says it has none; decoders mark opaque RGBA pages as having alpha),
     * whether it is gray ([GrayPages.Finder]) when [findGray]. A translucent page stops the read.
     * Throws [CancellationException] once [canceled], checked between reads.
     */
    fun scan(src: Bitmap, findGray: Boolean, alpha: Boolean = src.hasAlpha(), canceled: () -> Boolean = { false }): PageScan {
        var gray = findGray
        val w = src.width
        val h = src.height
        if (w <= 0 || h <= 0) return PageScan(true, gray)
        val finder = GrayPages.Finder(w)
        val rows = IntArray(w * minOf(SCAN_ROWS, h))
        var y = 0
        while (y < h && (alpha || gray)) {
            if (canceled()) throw CancellationException("AI page canceled")
            val n = minOf(SCAN_ROWS, h - y)
            src.getPixels(rows, 0, w, 0, y, w, n)
            if (alpha) for (i in 0 until w * n) if (rows[i] ushr 24 != 0xFF) return PageScan(opaque = false, gray = false)
            if (gray) gray = finder.add(rows, n)
            y += n
        }
        return PageScan(opaque = true, gray = gray && finder.gray())
    }
}
