package minty.emanata.ai

import android.graphics.Bitmap
import minty.emanata.util.Traces
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * The light de-JPEG filter: a JPEG page cleaned of block edges and ringing using the steps its
 * file was quantized with ([JpegTables]), on the CPU. Own code from published ideas: luma averaged
 * over [SHIFTS] grid shifts of an 8 x 8 DCT dropping AC coefficients below [SPP_THRESHOLD] times
 * their step (Nosratinia 2001), then a 7 x 7 bilateral filter (range sigma [RANGE] times the mean
 * of the four lowest-frequency steps, spatial sigma [SPATIAL]) taken only beside ink and in plain
 * areas, so texture keeps its grain, then each coefficient on the file's own grid put back into
 * the step the file stored (a projection onto the quantization constraint, as in POCS); chroma
 * follows the cleaned luma by a guided filter (He et al., radius 1, [EPS_SUBSAMPLED] or [EPS_FULL]).
 *
 * Runs only on a page decoded at full size: the file's 8 x 8 grid is found in the pixels
 * ([grid]), so a crop or a turn by quarter turns still fits, and a page reduced, enlarged or of
 * another file has no grid and is left alone.
 */
internal object DeJpeg {
    /** AC coefficients below this share of their step are dropped in each shifted DCT. */
    const val SPP_THRESHOLD = 0.4f

    /** The grid shifts averaged: every second pixel each way, 16 in all. */
    val SHIFTS: List<IntArray> = (0 until 16).map { intArrayOf(2 * (it / 4), 2 * (it % 4)) }

    /** The bilateral filter's range sigma, as a multiple of the mean of the four lowest-frequency luma steps. */
    const val RANGE = 1.5f

    /** The bilateral filter's spatial sigma, in pixels. */
    const val SPATIAL = 2.5f

    /** The bilateral filter's radius: a 7 x 7 window, its corners left out. */
    const val RADIUS = 3

    /** Radius of the mean the decoded luma is read through to find ink edges: 5 x 5. */
    const val EDGE_BLUR = 2

    /** Smallest step between side neighbors of that mean that marks an ink edge, in luma codes. */
    const val EDGE_STEP = 20f

    /** How far beside an ink edge the bilateral filter is taken in full, in pixels (a square). */
    const val EDGE_REACH = 3

    /** Radius of the mean that feathers the edge weight: 5 x 5. */
    const val EDGE_FEATHER = 2

    /** Radius of the window whose standard deviation tells plain areas: 7 x 7 (the bilateral filter's reach). */
    const val FLAT_RADIUS = RADIUS

    /** At or below this standard deviation (luma codes) an area is plain: the bilateral filter is taken in full. */
    const val FLAT_LOW = 3f

    /** From this standard deviation an area is texture: left as decoded unless beside ink. */
    const val FLAT_HIGH = 8f

    /** The guided filter's regularization for chroma stored at reduced resolution. */
    const val EPS_SUBSAMPLED = 64f

    /** The guided filter's regularization for chroma stored at full resolution. */
    const val EPS_FULL = 16f

    /** Rows of the page's grid each worker cleans at a time. */
    const val STRIP = 128

    /** Rows read around a strip: what the shifted DCTs, the bilateral filter and the projection reach. */
    private const val MARGIN = 24

    /** Below this mean of the four lowest-frequency steps a file is clean enough: nothing is done. */
    const val MIN_STEP = 2f

    /** True when the luma steps [q] of a file are coarse enough for the filter to do anything ([MIN_STEP]): told before its page is decoded. */
    fun cleans(q: FloatArray): Boolean = (q[0] + q[1] + q[8] + q[9]) / 4 >= MIN_STEP

    /**
     * How the bilateral output is blended into the page. [masked]: taken only by the edge and flat
     * weights (else everywhere); outside them the luma stays at [base] of the way from the decoded
     * luma to the shifted-DCT luma. [spp]: the shifted DCTs' threshold; [edgeStep], [edgeReach]: the
     * edge weight's. [stretch]: levels 0 to [STRETCH_WHITE] spread to 0 to 255 after.
     */
    enum class Variant(val spp: Float, val masked: Boolean, val base: Float, val edgeStep: Float, val edgeReach: Int, val stretch: Boolean) {
        /** Bilateral everywhere: smooth and thorough. */
        SMOOTH(SPP_THRESHOLD, false, 0f, EDGE_STEP, EDGE_REACH, false),

        /** Bilateral beside ink and in plain areas; texture as decoded. */
        KEEP(SPP_THRESHOLD, true, 0f, EDGE_STEP, EDGE_REACH, false),

        /** As [KEEP] with a softer edge mask, texture half way to the shifted-DCT luma. */
        HALF(SPP_THRESHOLD, true, 0.5f, 16f, 2, false),

        /** [HALF], then the level stretch: manga's grayed whites back to white. */
        MANGA(SPP_THRESHOLD, true, 0.5f, 16f, 2, true),
    }

    /** The level the [Variant.stretch] maps to white: v becomes min(255, floor(v x 255 / 246 + 0.5)) in each channel. */
    const val STRETCH_WHITE = 246

    /** [STRETCH_WHITE]'s stretch by byte. */
    private val STRETCH = IntArray(256) { min(255, (it * 255 + STRETCH_WHITE / 2) / STRETCH_WHITE) }

    /** Byte [v] after the level stretch ([Variant.stretch]). */
    fun stretched(v: Int): Int = STRETCH[v]

    /** The grid of a page: its first whole 8 x 8 block at ([y], [x]), with the luma steps [q] as the page lies (turned a quarter: transposed). */
    class Grid(val y: Int, val x: Int, val q: FloatArray)

    /** DCT basis: row u holds a(u) cos((2n + 1) u pi / 16). */
    private val C = FloatArray(64).also { c ->
        for (u in 0 until 8) for (n in 0 until 8) {
            val a = if (u == 0) sqrt(1.0 / 8) else sqrt(2.0 / 8)
            c[u * 8 + n] = (a * cos((2 * n + 1) * u * PI / 16)).toFloat()
        }
    }

    /**
     * [src] (ARGB_8888) cleaned as the JPEG of [tables] it was decoded from; null when its grid
     * is not found ([grid]): not decoded at full size, or not from that file. With [gray] the
     * page stays gray. Works on [threads] threads; throws [CancellationException] once [canceled].
     */
    fun filter(src: Bitmap, tables: JpegTables, gray: Boolean, threads: Int = 1, canceled: () -> Boolean = { false }, variant: Variant = Variant.KEEP): Bitmap? {
        if (src.config != Bitmap.Config.ARGB_8888 || src.isRecycled) return null
        val grid = Traces.section("quick grid") { grid(src, tables.luma) } ?: return null
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        try {
            val job = Job(src, out, grid, gray, if (tables.subsampled) EPS_SUBSAMPLED else EPS_FULL, variant)
            val next = AtomicInteger()
            val failed = AtomicReference<Throwable?>()
            val work = Runnable {
                try {
                    val strip = Strip(job)
                    while (failed.get() == null) {
                        val s0 = next.getAndIncrement() * STRIP
                        if (s0 >= job.h8) break
                        if (canceled()) throw CancellationException("de-JPEG canceled")
                        strip.run(s0, min(s0 + STRIP, job.h8))
                    }
                } catch (t: Throwable) {
                    failed.compareAndSet(null, t)
                }
            }
            val n = threads.coerceIn(1, (job.h8 + STRIP - 1) / STRIP)
            val others = (1 until n).map { Thread(work, "de-jpeg-$it").apply { start() } }
            work.run()
            others.forEach { it.join() }
            failed.get()?.let { throw it }
            return out
        } catch (t: Throwable) {
            out.recycle()
            throw t
        }
    }

    /**
     * Where [src]'s 8 x 8 grid lies for luma steps [q]: the block offset and turn under which
     * its DCT coefficients sit closest to whole multiples of their steps, black and white let
     * past their limits ([unclipped]); null when none stands out, or the steps are too fine to
     * matter ([cleans]).
     */
    fun grid(src: Bitmap, q: FloatArray): Grid? {
        val w = src.width
        val h = src.height
        if (w < 16 || h < 16 || !cleans(q)) return null
        val t = FloatArray(64) { q[(it % 8) * 8 + it / 8] }
        val turns = if (t.contentEquals(q)) listOf(q) else listOf(q, t)
        val windows = windows(src)
        if (windows.isEmpty()) return null
        val sum = Array(turns.size) { DoubleArray(64) }
        val count = Array(turns.size) { IntArray(64) }
        val block = FloatArray(64)
        val coef = FloatArray(64)
        val work = Array(4) { FloatArray(64) }
        for (clipped in booleanArrayOf(false, true)) {
            for (win in windows) {
                if (win.clipped != clipped) continue
                for (phase in 0 until 64) {
                    val py = phase / 8
                    val px = phase % 8
                    for (r in 0 until 8) System.arraycopy(win.luma, (py + r) * 16 + px, block, r * 8, 8)
                    for (i in 0 until 64) block[i] -= 128f
                    for ((o, steps) in turns.withIndex()) {
                        unclipped(block, steps, coef, work)
                        for (k in 1 until 64) {
                            val s = steps[k]
                            val c = abs(coef[k])
                            if (s < 3f || c < 0.5f * s) continue
                            val f = c / s
                            sum[o][phase] += abs(f - round(f))
                            count[o][phase]++
                        }
                    }
                }
            }
            // Clipped blocks (a channel at 0 or 255) stray from the grid; read only when no grid stands out in the others,
            // where its own offset may have too few coefficients: quantizing left it the most zeros.
            if (clipped || count.all { c -> c.maxOrNull()!! >= MIN_SAMPLES }) standing(turns, sum, count)?.let { return it }
        }
        return null
    }

    /** The grid that stands out among the [turns] and offsets, their distances summed in [sum] over [count] coefficients; null when none does. */
    private fun standing(turns: List<FloatArray>, sum: Array<DoubleArray>, count: Array<IntArray>): Grid? {
        val scores = ArrayList<Triple<Int, Int, Double>>()
        for (o in turns.indices) for (p in 0 until 64) if (count[o][p] >= MIN_SAMPLES) scores += Triple(o, p, sum[o][p] / count[o][p])
        if (scores.size < 2) return null
        scores.sortBy { it.third }
        val best = scores[0]
        val others = scores.drop(1).map { it.third }
        val median = others[others.size / 2]
        if (best.third > MAX_RESIDUAL || best.third > median * MAX_RATIO) return null
        return Grid(best.second / 8, best.second % 8, turns[best.first].copyOf())
    }

    /** Rounds of [unclipped]. */
    private const val UNCLIP_ROUNDS = 4

    /**
     * The DCT of [block] (level-shifted luma) into [coef], its pixels at black or white let past
     * the limit: a decoder clips what the quantized block overshoots, which moves every
     * coefficient off its step. Each round requantizes with [q], and the clipped pixels take the
     * requantized block's values where they lie beyond the limit (projections onto both sets).
     * [work]: four scratch blocks.
     */
    private fun unclipped(block: FloatArray, q: FloatArray, coef: FloatArray, work: Array<FloatArray>) {
        val (b, rec, x, tmp) = work
        fdct(block, coef, tmp)
        if (block.none { it <= -127.5f || it >= 126.5f }) return
        System.arraycopy(block, 0, b, 0, 64)
        repeat(UNCLIP_ROUNDS) {
            for (k in 0 until 64) rec[k] = round(coef[k] / q[k]) * q[k]
            idct(rec, x, tmp)
            for (i in 0 until 64) {
                if (block[i] <= -127.5f) b[i] = min(x[i], -128f)
                else if (block[i] >= 126.5f) b[i] = max(x[i], 127f)
            }
            fdct(b, coef, tmp)
        }
    }

    /** Fewest coefficients a grid is judged by. */
    private const val MIN_SAMPLES = 200

    /**
     * Largest mean distance from a whole multiple of the step, in steps, at the grid found: on
     * test pages 0.01 to 0.05 there, 0.19 to 0.26 off the grid or on a page resized.
     */
    private const val MAX_RESIDUAL = 0.1

    /** Largest share of the other offsets' median distance the grid found may have. */
    private const val MAX_RATIO = 0.5

    /** Windows read to find the grid, at most. */
    private const val WINDOWS = 512

    /** A 16 x 16 window of luma at a multiple of 8 each way; [clipped] when a channel there reaches 0 or 255. */
    private class Window(val luma: FloatArray, val clipped: Boolean)

    /** Up to [WINDOWS] windows with detail (luma deviation at least 2), spread evenly over [src]. */
    private fun windows(src: Bitmap): List<Window> {
        val w = src.width
        val h = src.height
        val across = (w - 8) / 8
        val down = (h - 8) / 8
        // Every n-th window position each way: about four times as many as kept, as flat ones are left out.
        val stride = max(1, sqrt(across.toDouble() * down / (4.0 * WINDOWS)).toInt())
        val found = ArrayList<Window>()
        val rows = IntArray(w * 16)
        var wy = 0
        while (wy + 16 <= h) {
            src.getPixels(rows, 0, w, 0, wy, w, 16)
            var wx = 0
            while (wx + 16 <= w) {
                val luma = FloatArray(256)
                var clipped = false
                var s = 0.0
                var s2 = 0.0
                for (r in 0 until 16) for (c in 0 until 16) {
                    val p = rows[r * w + wx + c]
                    val red = (p shr 16) and 0xFF
                    val green = (p shr 8) and 0xFF
                    val blue = p and 0xFF
                    if (red == 0 || red == 255 || green == 0 || green == 255 || blue == 0 || blue == 255) clipped = true
                    val y = 0.299f * red + 0.587f * green + 0.114f * blue
                    luma[r * 16 + c] = y
                    s += y
                    s2 += y * y
                }
                val mean = s / 256
                if (s2 / 256 - mean * mean >= 4.0) found += Window(luma, clipped)
                wx += 8 * stride
            }
            wy += 8 * stride
        }
        if (found.size <= WINDOWS) return found
        return List(WINDOWS) { found[(it.toLong() * found.size / WINDOWS).toInt()] }
    }

    /** Forward 8 x 8 DCT of [x] (row by row) into [f] (vertical frequency first), orthonormal, as JPEG's. */
    internal fun fdct(x: FloatArray, f: FloatArray, tmp: FloatArray) {
        for (n in 0 until 8) forward(x, n, 8, tmp, n, 8)
        for (u in 0 until 8) forward(tmp, u * 8, 1, f, u * 8, 1)
    }

    /** Inverse of [fdct]: coefficients [f] back to pixels [x]. */
    internal fun idct(f: FloatArray, x: FloatArray, tmp: FloatArray) {
        for (v in 0 until 8) inverse(f, v, 8, tmp, v, 8)
        for (y in 0 until 8) inverse(tmp, y * 8, 1, x, y * 8, 1)
    }

    /**
     * One 8-point DCT, [a] from [ai] by [step] into [b] from [bi] by [step2]: sums and differences of
     * mirrored samples feed the even and the odd coefficients, as the basis is symmetric or not.
     */
    private fun forward(a: FloatArray, ai: Int, step: Int, b: FloatArray, bi: Int, step2: Int) {
        val x0 = a[ai]
        val x1 = a[ai + step]
        val x2 = a[ai + 2 * step]
        val x3 = a[ai + 3 * step]
        val x4 = a[ai + 4 * step]
        val x5 = a[ai + 5 * step]
        val x6 = a[ai + 6 * step]
        val x7 = a[ai + 7 * step]
        val s0 = x0 + x7
        val s1 = x1 + x6
        val s2 = x2 + x5
        val s3 = x3 + x4
        val d0 = x0 - x7
        val d1 = x1 - x6
        val d2 = x2 - x5
        val d3 = x3 - x4
        for (m in 0 until 4) {
            val e = (2 * m) * 8
            val o = (2 * m + 1) * 8
            b[bi + 2 * m * step2] = C[e] * s0 + C[e + 1] * s1 + C[e + 2] * s2 + C[e + 3] * s3
            b[bi + (2 * m + 1) * step2] = C[o] * d0 + C[o + 1] * d1 + C[o + 2] * d2 + C[o + 3] * d3
        }
    }

    /** One 8-point inverse DCT, as [forward] lays out its arguments; all-zero coefficients give zeros at once. */
    private fun inverse(a: FloatArray, ai: Int, step: Int, b: FloatArray, bi: Int, step2: Int) {
        val c0 = a[ai]
        val c1 = a[ai + step]
        val c2 = a[ai + 2 * step]
        val c3 = a[ai + 3 * step]
        val c4 = a[ai + 4 * step]
        val c5 = a[ai + 5 * step]
        val c6 = a[ai + 6 * step]
        val c7 = a[ai + 7 * step]
        if (c1 == 0f && c2 == 0f && c3 == 0f && c4 == 0f && c5 == 0f && c6 == 0f && c7 == 0f) {
            val v = C[0] * c0
            for (k in 0 until 8) b[bi + k * step2] = v
            return
        }
        for (k in 0 until 4) {
            val e = C[k] * c0 + C[16 + k] * c2 + C[32 + k] * c4 + C[48 + k] * c6
            val o = C[8 + k] * c1 + C[24 + k] * c3 + C[40 + k] * c5 + C[56 + k] * c7
            b[bi + k * step2] = e + o
            b[bi + (7 - k) * step2] = e - o
        }
    }

    /** Sums of [src] from [si] over [r] columns each side (edge columns repeated), for [w] columns, into [dst] from [di]. */
    private fun boxRow(src: FloatArray, si: Int, dst: FloatArray, di: Int, w: Int, r: Int) {
        var s = 0.0
        for (d in -r..r) s += src[si + d.coerceIn(0, w - 1)]
        dst[di] = s.toFloat()
        for (x in 1 until w) {
            s += src[si + min(x + r, w - 1)] - src[si + max(x - r - 1, 0)]
            dst[di + x] = s.toFloat()
        }
    }

    /** [i] mirrored into 0 until [n] without repeating the edge (dcb|abcd|cba). */
    private fun reflect101(i: Int, n: Int): Int = when {
        n == 1 -> 0
        i < 0 -> min(-i, n - 1)
        i >= n -> max(2 * n - 2 - i, 0)
        else -> i
    }

    /** [i] mirrored into 0 until [n] repeating the edge (cba|abcd|dcb). */
    private fun reflect(i: Int, n: Int): Int = when {
        i < 0 -> min(-i - 1, n - 1)
        i >= n -> max(2 * n - 1 - i, 0)
        else -> i
    }

    /**
     * One page's work: [src] into [out] on [grid]. The page is read in "grid" coordinates: padded
     * by repeating its edges to whole blocks, its first block at 0 ([padT], [padL]), [h8] x [w8].
     */
    private class Job(val src: Bitmap, val out: Bitmap, grid: Grid, val gray: Boolean, val eps: Float, val variant: Variant) {
        val w = src.width
        val h = src.height
        val q = grid.q
        val padT = (8 - grid.y) % 8
        val padL = (8 - grid.x) % 8
        val h8 = (h + padT + 7) / 8 * 8
        val w8 = (w + padL + 7) / 8 * 8

        /** Thresholds of the shifted DCTs, by coefficient; the DC is never dropped. */
        val drop = FloatArray(64) { if (it == 0) 0f else variant.spp * q[it] }

        /** The bilateral filter's range weight by |difference| in 1/[LUT_STEPS] of a code. */
        val rangeLut: FloatArray

        /** The bilateral filter's window: offsets (dy, dx) and spatial weights. */
        val taps: IntArray
        val tapWeights: FloatArray

        /** Image column of each column of the extended plane (grid columns -8 until w8 + 8). */
        val columns = IntArray(w8 + 16) { (reflect101(it - 8, w8) - padL).coerceIn(0, w - 1) }

        init {
            val sigma = RANGE * (q[0] + q[1] + q[8] + q[9]) / 4
            rangeLut = FloatArray(256 * LUT_STEPS + 1) { exp(-(it.toFloat() / LUT_STEPS).let { d -> d * d } / (2 * sigma * sigma)) }
            val t = ArrayList<Int>()
            val wt = ArrayList<Float>()
            for (dy in -RADIUS..RADIUS) for (dx in -RADIUS..RADIUS) {
                if (dy * dy + dx * dx > RADIUS * RADIUS) continue
                t += dy
                t += dx
                wt += exp(-(dy * dy + dx * dx) / (2 * SPATIAL * SPATIAL))
            }
            taps = t.toIntArray()
            tapWeights = wt.toFloatArray()
        }

        /** Image row of grid row [ay] of the extended plane (-8 until h8 + 8). */
        fun row(ay: Int): Int = (reflect101(ay, h8) - padT).coerceIn(0, h - 1)
    }

    private const val LUT_STEPS = 64

    /** One worker's buffers, cleaning strips of grid rows of [job]. */
    private class Strip(private val job: Job) {
        private val block = FloatArray(64)
        private val coef = FloatArray(64)
        private val ref = FloatArray(64)
        private val tmp = FloatArray(64)
        private var pixels = IntArray(0)
        private var luma = FloatArray(0)
        private var ext = FloatArray(0)
        private var vertical = FloatArray(0)
        private var plane = FloatArray(0)
        private var aPlane = FloatArray(0)
        private var bPlane = FloatArray(0)
        private var columnSides = IntArray(0)
        private var spp = FloatArray(0)
        private var bil = FloatArray(0)
        private var clean = FloatArray(0)
        private var weight = FloatArray(0)
        private var rowSum = FloatArray(0)
        private var rowSquares = FloatArray(0)
        private var blurred = FloatArray(0)
        private var strong = FloatArray(0)
        private var dilated = FloatArray(0)
        private var columnSums = DoubleArray(0)

        private fun floats(a: FloatArray, n: Int): FloatArray = if (a.size >= n) a else FloatArray(n)

        /** Cleans grid rows [s0] until [s1] (whole blocks) and writes their image rows to the output. */
        fun run(s0: Int, s1: Int) {
            val j = job
            val h = j.h
            // Image rows written: the strip's, in grid rows.
            val o0 = max(s0, j.padT)
            val o1 = min(s1, j.padT + h)
            if (o0 >= o1) return
            // Grid rows of the blocks projected (one block beyond, for the guided filter), and their image rows.
            val q0 = max(0, s0 - 8)
            val q1 = min(j.h8, s1 + 8)
            val f0 = max(q0, j.padT)
            val f1 = min(q1, j.padT + h)
            // Grid rows the bilateral filter reads.
            val g0 = max(j.padT, f0 - RADIUS)
            val g1 = min(j.padT + h, f1 + RADIUS)
            // Rows of the extended plane (grid rows -8 until h8 + 8) the shifted DCTs read.
            val a = max(-8, s0 - MARGIN)
            val b = min(j.h8 + 8, s1 + MARGIN)
            var r0 = h
            var r1 = 0
            for (ay in a until b) {
                val r = j.row(ay)
                r0 = min(r0, r)
                r1 = max(r1, r + 1)
            }
            r0 = min(r0, f0 - j.padT)
            r1 = max(r1, f1 - j.padT)
            readLuma(r0, r1)
            shifted(a, b, g0, g1, r0)
            weights(f0, f1, g0, r0)
            bilateral(f0, f1, g0, r0)
            project(q0, q1, f0, f1, r0)
            write(o0, o1, f0, r0)
        }

        /** Reads image rows [r0] until [r1] into [pixels] and their luma into [luma]. */
        private fun readLuma(r0: Int, r1: Int) {
            val w = job.w
            val n = (r1 - r0) * w
            if (pixels.size < n) pixels = IntArray(n)
            luma = floats(luma, n)
            synchronized(job.src) { job.src.getPixels(pixels, 0, w, 0, r0, w, r1 - r0) }
            for (i in 0 until n) {
                val p = pixels[i]
                luma[i] = 0.299f * ((p shr 16) and 0xFF) + 0.587f * ((p shr 8) and 0xFF) + 0.114f * (p and 0xFF)
            }
        }

        /** The mean of the shifted DCTs over grid rows [g0] until [g1], image columns, into [spp]; the extended plane is rows [a] until [b]. */
        private fun shifted(a: Int, b: Int, g0: Int, g1: Int, r0: Int) {
            val j = job
            val w = j.w
            val ew = j.w8 + 16
            val n = b - a
            ext = floats(ext, n * ew)
            for (i in 0 until n) {
                val src = (j.row(a + i) - r0) * w
                val dst = i * ew
                for (c in 0 until ew) ext[dst + c] = luma[src + j.columns[c]]
            }
            val rows = g1 - g0
            spp = floats(spp, rows * w)
            java.util.Arrays.fill(spp, 0, rows * w, 0f)
            // Wanted: extended rows g0 - a until g1 - a, columns 8 + padL until 8 + padL + w.
            val top = g0 - a
            val bottom = g1 - a
            val left = 8 + j.padL
            val right = left + w
            // By vertical shift: a block row's column DCTs, the same sums each block's own fdct makes, serve
            // all four horizontal shifts; each pixel still adds its shifts in the order of [SHIFTS].
            vertical = floats(vertical, 8 * ew)
            val v = vertical
            for (sy in 0 until 8 step 2) {
                var by = sy
                while (by + 8 <= n) {
                    if (by + 8 > top && by < bottom) {
                        for (c in 0 until ew) forward(ext, by * ew + c, ew, v, c, ew)
                        for (sx in 0 until 8 step 2) {
                            var bx = sx
                            while (bx + 8 <= ew) {
                                if (bx + 8 > left && bx < right) {
                                    for (u in 0 until 8) forward(v, u * ew + bx, 1, coef, u * 8, 1)
                                    for (k in 1 until 64) if (abs(coef[k]) < j.drop[k]) coef[k] = 0f
                                    idct(coef, block, tmp)
                                    val ry0 = max(by, top)
                                    val ry1 = min(by + 8, bottom)
                                    val cx0 = max(bx, left)
                                    val cx1 = min(bx + 8, right)
                                    for (ry in ry0 until ry1) {
                                        val o = (ry - top) * w - left
                                        val bo = (ry - by) * 8 - bx
                                        for (cx in cx0 until cx1) spp[o + cx] += block[bo + cx]
                                    }
                                }
                                bx += 8
                            }
                        }
                    }
                    by += 8
                }
            }
            val k = 1f / SHIFTS.size
            for (i in 0 until rows * w) spp[i] *= k
        }

        /**
         * How much of the bilateral filter each pixel of grid rows [f0] until [f1] takes, into [weight]: the
         * larger of [edgeWeights] (beside ink) and [flatWeights] (plain areas); 0 leaves texture at its base. 1 everywhere unless [Variant.masked].
         */
        private fun weights(f0: Int, f1: Int, g0: Int, r0: Int) {
            val n = (f1 - f0) * job.w
            weight = floats(weight, n)
            if (!job.variant.masked) {
                java.util.Arrays.fill(weight, 0, n, 1f)
                return
            }
            edgeWeights(f0 - job.padT, f1 - job.padT, r0)
            flatWeights(f0, f1, g0)
        }

        /**
         * Into [weight]: 1 within [Variant.edgeReach] px of a pixel whose step to a side neighbor is at least
         * [Variant.edgeStep] on a 5 x 5 mean of the decoded luma (so grain is no edge), then a 5 x 5 mean.
         * Image rows [y0] until [y1]; the image's edge rows and columns repeat.
         */
        private fun edgeWeights(y0: Int, y1: Int, r0: Int) {
            val j = job
            val w = j.w
            val h = j.h
            // Rows each pass needs, within the image: the feather's, the dilation's, the steps', the blur's.
            val dA = max(0, y0 - EDGE_FEATHER)
            val dB = min(h, y1 + EDGE_FEATHER)
            val reach = j.variant.edgeReach
            val step = j.variant.edgeStep
            val sA = max(0, dA - reach)
            val sB = min(h, dB + reach)
            val bA = max(0, sA - 1)
            val bB = min(h, sB + 1)
            val lA = max(0, bA - EDGE_BLUR)
            val lB = min(h, bB + EDGE_BLUR)
            rowSum = floats(rowSum, (lB - lA) * w)
            for (y in lA until lB) boxRow(luma, (y - r0) * w, rowSum, (y - lA) * w, w, EDGE_BLUR)
            blurred = floats(blurred, (bB - bA) * w)
            boxColumns(rowSum, lA, blurred, bA, bA, bB, EDGE_BLUR, 1f / ((2 * EDGE_BLUR + 1) * (2 * EDGE_BLUR + 1)))
            // Edge pixels, rows sA until sB.
            strong = floats(strong, (sB - sA) * w)
            for (y in sA until sB) {
                val o = (y - bA) * w
                val so = (y - sA) * w
                for (x in 0 until w) {
                    val c = blurred[o + x]
                    val edge = (x > 0 && abs(c - blurred[o + x - 1]) >= step) ||
                        (x < w - 1 && abs(c - blurred[o + x + 1]) >= step) ||
                        (y > 0 && abs(c - blurred[o + x - w]) >= step) ||
                        (y < h - 1 && abs(c - blurred[o + x + w]) >= step)
                    strong[so + x] = if (edge) 1f else 0f
                }
            }
            // Dilated (any edge pixel within the square), rows dA until dB.
            rowSum = floats(rowSum, (sB - sA) * w)
            for (y in sA until sB) boxRow(strong, (y - sA) * w, rowSum, (y - sA) * w, w, reach)
            dilated = floats(dilated, (dB - dA) * w)
            boxColumns(rowSum, sA, dilated, dA, dA, dB, reach, 1f, binary = true)
            // Feathered.
            for (y in dA until dB) boxRow(dilated, (y - dA) * w, strong, (y - dA) * w, w, EDGE_FEATHER)
            boxColumns(strong, dA, weight, y0, y0, y1, EDGE_FEATHER, 1f / ((2 * EDGE_FEATHER + 1) * (2 * EDGE_FEATHER + 1)))
        }

        /**
         * Raises [weight] to 1 where the standard deviation of [spp] over 7 x 7 is at most [FLAT_LOW],
         * falling to 0 at [FLAT_HIGH]: plain areas, whose blocks the bilateral filter smooths away.
         */
        private fun flatWeights(f0: Int, f1: Int, g0: Int) {
            val j = job
            val w = j.w
            val y0 = f0 - j.padT
            val y1 = f1 - j.padT
            val gA = g0 - j.padT
            val gB = min(j.h, y1 + FLAT_RADIUS)
            val n = (gB - gA) * w
            rowSum = floats(rowSum, n)
            rowSquares = floats(rowSquares, n)
            val r = FLAT_RADIUS
            // Sums and sums of squares across, edge columns repeated.
            for (y in gA until gB) {
                val o = (y - gA) * w
                var s1 = 0.0
                var s2 = 0.0
                for (d in -r..r) {
                    val v = spp[o + d.coerceIn(0, w - 1)]
                    s1 += v
                    s2 += v * v
                }
                rowSum[o] = s1.toFloat()
                rowSquares[o] = s2.toFloat()
                for (x in 1 until w) {
                    val a = spp[o + min(x + r, w - 1)]
                    val b = spp[o + max(x - r - 1, 0)]
                    s1 += a - b
                    s2 += a * a - b * b
                    rowSum[o + x] = s1.toFloat()
                    rowSquares[o + x] = s2.toFloat()
                }
            }
            // Down, edge rows repeated; then the weight from the standard deviation.
            if (columnSums.size < 2 * w) columnSums = DoubleArray(2 * w)
            val col = columnSums
            java.util.Arrays.fill(col, 0, 2 * w, 0.0)
            val last = j.h - 1
            for (d in -r..r) {
                val o = ((y0 + d).coerceIn(0, last) - gA) * w
                for (x in 0 until w) {
                    col[x] += rowSum[o + x]
                    col[w + x] += rowSquares[o + x]
                }
            }
            val k = 1f / ((2 * r + 1) * (2 * r + 1))
            val low2 = FLAT_LOW * FLAT_LOW
            val high2 = FLAT_HIGH * FLAT_HIGH
            for (y in y0 until y1) {
                if (y > y0) {
                    val add = (min(y + r, last) - gA) * w
                    val sub = (max(y - r - 1, 0) - gA) * w
                    for (x in 0 until w) {
                        col[x] += rowSum[add + x] - rowSum[sub + x]
                        col[w + x] += rowSquares[add + x] - rowSquares[sub + x]
                    }
                }
                val o = (y - y0) * w
                for (x in 0 until w) {
                    if (weight[o + x] >= 1f) continue
                    val mean = (col[x] * k).toFloat()
                    val v = (col[w + x] * k).toFloat() - mean * mean
                    val flat = when {
                        v <= low2 -> 1f
                        v >= high2 -> 0f
                        else -> (FLAT_HIGH - sqrt(v)) / (FLAT_HIGH - FLAT_LOW)
                    }
                    if (flat > weight[o + x]) weight[o + x] = flat
                }
            }
        }

        /**
         * Sums of rows of [src] (its row y at (y - [s0]) x w) over [r] rows each side, the image's edge
         * rows repeated, times [scale], for image rows [ya] until [yb], into [dst] (row y at (y - [d0]) x w);
         * with [binary], 1 where the sum is above 0.5 and 0 elsewhere.
         */
        private fun boxColumns(src: FloatArray, s0: Int, dst: FloatArray, d0: Int, ya: Int, yb: Int, r: Int, scale: Float, binary: Boolean = false) {
            if (ya >= yb) return
            val w = job.w
            val last = job.h - 1
            if (columnSums.size < w) columnSums = DoubleArray(w)
            val col = columnSums
            java.util.Arrays.fill(col, 0, w, 0.0)
            for (d in -r..r) {
                val o = ((ya + d).coerceIn(0, last) - s0) * w
                for (x in 0 until w) col[x] += src[o + x]
            }
            for (y in ya until yb) {
                if (y > ya) {
                    val add = (min(y + r, last) - s0) * w
                    val sub = (max(y - r - 1, 0) - s0) * w
                    for (x in 0 until w) col[x] += src[add + x] - src[sub + x]
                }
                val o = (y - d0) * w
                if (binary) for (x in 0 until w) dst[o + x] = if (col[x] > 0.5) 1f else 0f
                else for (x in 0 until w) dst[o + x] = (col[x] * scale).toFloat()
            }
        }

        /**
         * The bilateral filter of [spp] (from grid row [g0]) over grid rows [f0] until [f1], mirrored at the
         * image's edges, taken by each pixel as far as its [weight] from its base ([Variant.base]), into [bil].
         */
        private fun bilateral(f0: Int, f1: Int, g0: Int, r0: Int) {
            val j = job
            val w = j.w
            val h = j.h
            bil = floats(bil, (f1 - f0) * w)
            val taps = j.taps
            val weights = j.tapWeights
            val lut = j.rangeLut
            val last = lut.size - 1
            val mix = j.variant.base
            // Offsets of the taps in [spp] away from the image's edges.
            val inner = IntArray(weights.size) { taps[2 * it] * w + taps[2 * it + 1] }
            for (ay in f0 until f1) {
                val y = ay - j.padT
                val o = (ay - f0) * w
                val row = (ay - g0) * w
                val innerRow = y >= RADIUS && y < h - RADIUS
                val lumaRow = (y - r0) * w
                for (x in 0 until w) {
                    val m = weight[o + x]
                    val at = row + x
                    val base = luma[lumaRow + x].let { if (mix > 0f) it + mix * (spp[at] - it) else it }
                    if (m <= 0f) {
                        bil[o + x] = base
                        continue
                    }
                    val center = spp[at]
                    var sw = 0f
                    var sv = 0f
                    if (innerRow && x >= RADIUS && x < w - RADIUS) {
                        for (t in inner.indices) {
                            val v = spp[at + inner[t]]
                            val idx = (abs(v - center) * LUT_STEPS).toInt()
                            val wt = weights[t] * (if (idx < last) lut[idx] else 0f)
                            sw += wt
                            sv += wt * v
                        }
                    } else {
                        for (t in weights.indices) {
                            val yy = reflect101(y + taps[2 * t], h) + j.padT - g0
                            val xx = reflect101(x + taps[2 * t + 1], w)
                            val v = spp[yy * w + xx]
                            val idx = (abs(v - center) * LUT_STEPS).toInt()
                            val wt = weights[t] * (if (idx < last) lut[idx] else 0f)
                            sw += wt
                            sv += wt * v
                        }
                    }
                    val smooth = if (sw > 0f) sv / sw else center
                    bil[o + x] = base + m * (smooth - base)
                }
            }
        }

        /** Each block of grid rows [q0] until [q1] put back into the steps the file stored, into [clean] (image rows of grid rows [f0] until [f1]). */
        private fun project(q0: Int, q1: Int, f0: Int, f1: Int, r0: Int) {
            val j = job
            val w = j.w
            val h = j.h
            clean = floats(clean, (f1 - f0) * w)
            val q = j.q
            var by = q0
            while (by < q1) {
                var bx = 0
                while (bx < j.w8) {
                    for (r in 0 until 8) {
                        val y = (by + r - j.padT).coerceIn(0, h - 1)
                        val lo = (y - r0) * w
                        val bo = (y + j.padT - f0) * w
                        for (c in 0 until 8) {
                            val x = (bx + c - j.padL).coerceIn(0, w - 1)
                            ref[r * 8 + c] = luma[lo + x] - 128f
                            block[r * 8 + c] = bil[bo + x] - 128f
                        }
                    }
                    fdct(ref, coef, tmp)
                    for (k in 0 until 64) ref[k] = coef[k]
                    fdct(block, coef, tmp)
                    for (k in 0 until 64) {
                        val s = q[k]
                        val m = round(ref[k] / s)
                        coef[k] = coef[k].coerceIn((m - 0.5f) * s, (m + 0.5f) * s)
                    }
                    idct(coef, block, tmp)
                    for (r in 0 until 8) {
                        val ay = by + r
                        if (ay < f0 || ay >= f1) continue
                        val o = (ay - f0) * w
                        for (c in 0 until 8) {
                            val x = bx + c - j.padL
                            if (x < 0 || x >= w) continue
                            clean[o + x] = block[r * 8 + c] + 128f
                        }
                    }
                    bx += 8
                }
                by += 8
            }
        }

        /** Writes grid rows [o0] until [o1] of the output: cleaned luma, chroma guided by it ([guided]), or gray. */
        private fun write(o0: Int, o1: Int, f0: Int, r0: Int) {
            val j = job
            val w = j.w
            val y0 = o0 - j.padT
            val rows = o1 - o0
            val out = IntArray(rows * w)
            if (j.gray) {
                for (i in 0 until rows) for (x in 0 until w) {
                    val v = byte(clean[(o0 - f0 + i) * w + x])
                    val alpha = pixels[(y0 + i - r0) * w + x] and 0xFF000000.toInt()
                    out[i * w + x] = alpha or (v shl 16) or (v shl 8) or v
                }
            } else {
                val cb = guided(y0, rows, f0, r0, CB)
                val cr = guided(y0, rows, f0, r0, CR)
                for (i in 0 until rows) for (x in 0 until w) {
                    val yv = clean[(o0 - f0 + i) * w + x]
                    val u = cb[i * w + x] - 128f
                    val v = cr[i * w + x] - 128f
                    val alpha = pixels[(y0 + i - r0) * w + x] and 0xFF000000.toInt()
                    out[i * w + x] = alpha or (byte(yv + 1.402f * v) shl 16) or (byte(yv - 0.344136f * u - 0.714136f * v) shl 8) or byte(yv + 1.772f * u)
                }
            }
            if (j.variant.stretch) for (i in out.indices) {
                val p = out[i]
                out[i] = (p and 0xFF000000.toInt()) or (STRETCH[(p shr 16) and 0xFF] shl 16) or (STRETCH[(p shr 8) and 0xFF] shl 8) or STRETCH[p and 0xFF]
            }
            synchronized(j.out) { j.out.setPixels(out, 0, w, 0, y0, w, rows) }
        }

        /**
         * Chroma [channel] of image rows [y0] until [y0] + [rows], guided by the cleaned luma: each
         * 3 x 3 neighborhood modeled as a * luma + b (He et al.), mirrored at the image's edges.
         */
        private fun guided(y0: Int, rows: Int, f0: Int, r0: Int, channel: Int): FloatArray {
            val j = job
            val w = j.w
            val h = j.h
            // Rows of a and b: one beyond each side, within the image.
            val ya = max(0, y0 - 1)
            val yb = min(h, y0 + rows + 1)
            val n = yb - ya
            // The chroma of the rows read (one beyond a and b each side), each pixel once.
            val ca = max(0, ya - 1)
            val cb = min(h, yb + 1)
            plane = floats(plane, (cb - ca) * w)
            val p = plane
            for (y in ca until cb) {
                val po = (y - r0) * w
                val o = (y - ca) * w
                for (x in 0 until w) p[o + x] = chroma(pixels[po + x], channel)
            }
            val left = sides(w)
            aPlane = floats(aPlane, n * w)
            bPlane = floats(bPlane, n * w)
            val av = aPlane
            val bv = bPlane
            val shift = j.padT - f0
            for (y in ya until yb) {
                val up = reflect(y - 1, h)
                val down = reflect(y + 1, h)
                val io0 = (up + shift) * w
                val io1 = (y + shift) * w
                val io2 = (down + shift) * w
                val po0 = (up - ca) * w
                val po1 = (y - ca) * w
                val po2 = (down - ca) * w
                for (x in 0 until w) {
                    val xl = left[x]
                    val xr = left[w + x]
                    var mi = 0f
                    var mp = 0f
                    var mip = 0f
                    var mii = 0f
                    var i = clean[io0 + xl]; var c = p[po0 + xl]; mi += i; mp += c; mip += i * c; mii += i * i
                    i = clean[io0 + x]; c = p[po0 + x]; mi += i; mp += c; mip += i * c; mii += i * i
                    i = clean[io0 + xr]; c = p[po0 + xr]; mi += i; mp += c; mip += i * c; mii += i * i
                    i = clean[io1 + xl]; c = p[po1 + xl]; mi += i; mp += c; mip += i * c; mii += i * i
                    i = clean[io1 + x]; c = p[po1 + x]; mi += i; mp += c; mip += i * c; mii += i * i
                    i = clean[io1 + xr]; c = p[po1 + xr]; mi += i; mp += c; mip += i * c; mii += i * i
                    i = clean[io2 + xl]; c = p[po2 + xl]; mi += i; mp += c; mip += i * c; mii += i * i
                    i = clean[io2 + x]; c = p[po2 + x]; mi += i; mp += c; mip += i * c; mii += i * i
                    i = clean[io2 + xr]; c = p[po2 + xr]; mi += i; mp += c; mip += i * c; mii += i * i
                    mi /= 9f
                    mp /= 9f
                    mip /= 9f
                    mii /= 9f
                    val a = (mip - mi * mp) / (mii - mi * mi + j.eps)
                    av[(y - ya) * w + x] = a
                    bv[(y - ya) * w + x] = mp - a * mi
                }
            }
            val out = FloatArray(rows * w)
            for (r in 0 until rows) {
                val y = y0 + r
                val o0 = (reflect(y - 1, h) - ya) * w
                val o1 = (y - ya) * w
                val o2 = (reflect(y + 1, h) - ya) * w
                val io = (y + shift) * w
                for (x in 0 until w) {
                    val xl = left[x]
                    val xr = left[w + x]
                    var ma = 0f
                    var mb = 0f
                    ma += av[o0 + xl]; mb += bv[o0 + xl]
                    ma += av[o0 + x]; mb += bv[o0 + x]
                    ma += av[o0 + xr]; mb += bv[o0 + xr]
                    ma += av[o1 + xl]; mb += bv[o1 + xl]
                    ma += av[o1 + x]; mb += bv[o1 + x]
                    ma += av[o1 + xr]; mb += bv[o1 + xr]
                    ma += av[o2 + xl]; mb += bv[o2 + xl]
                    ma += av[o2 + x]; mb += bv[o2 + x]
                    ma += av[o2 + xr]; mb += bv[o2 + xr]
                    out[r * w + x] = ma / 9f * clean[io + x] + mb / 9f
                }
            }
            return out
        }

        /** Column left of each of [w] columns, then right of each, mirrored at the edges as [reflect]. */
        private fun sides(w: Int): IntArray {
            if (columnSides.size != 2 * w) columnSides = IntArray(2 * w) { if (it < w) reflect(it - 1, w) else reflect(it - w + 1, w) }
            return columnSides
        }
    }

    private const val CB = 1
    private const val CR = 2

    /** JFIF chroma [channel] ([CB] or [CR]) of pixel [p]. */
    private fun chroma(p: Int, channel: Int): Float {
        val r = ((p shr 16) and 0xFF).toFloat()
        val g = ((p shr 8) and 0xFF).toFloat()
        val b = (p and 0xFF).toFloat()
        return if (channel == CB) -0.168736f * r - 0.331264f * g + 0.5f * b + 128f else 0.5f * r - 0.418688f * g - 0.081312f * b + 128f
    }

    private fun byte(v: Float): Int = v.roundToInt().coerceIn(0, 255)
}
