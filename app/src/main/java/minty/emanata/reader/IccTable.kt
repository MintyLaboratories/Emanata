package minty.emanata.reader

import android.graphics.Bitmap
import java.nio.ByteBuffer
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * The way from CMYK or Lab samples to sRGB, which Android gives no access to: an ICC profile's
 * table ([of]), computed as ICC.1 lays it out, or JPEG 2000's own CIELab color space ([cielab]).
 * As Android does with a CMYK JPEG, the perceptual table (`A2B0`) counts, else the colorimetric one
 * (`A2B1`); between grid points it interpolates linearly along every axis, and colors sRGB cannot
 * show are clipped. [cmyk]: four samples, held in a bitmap's red, green, blue and alpha; else Lab,
 * in red, green and blue.
 */
class IccTable private constructor(val cmyk: Boolean, private val stages: Stages) {

    /** One curve of a table, from 0..1 to 0..1. */
    private fun interface Curve {
        fun at(x: Float): Float
    }

    /** A grid of colors, [points] along each input, the last input fastest, three values each. */
    private class Grid(val points: IntArray, val values: FloatArray)

    /** What [stages] end in: how three results in 0..1 say a color. */
    private enum class Space { LAB, LAB_OLD_16, XYZ }

    /**
     * A table's steps: each input's value by its 8-bit sample ([inputs], its first curve applied), then
     * those there are of [grid], [middle] curves, [matrix] (three rows of factors, then what is added)
     * and [outputs] curves, giving a color in [space].
     */
    private class Stages(
        val inputs: Array<FloatArray>, val grid: Grid?, val middle: List<Curve>?, val matrix: FloatArray?, val outputs: List<Curve>?, val space: Space
    )

    /**
     * [bitmap], whose pixels hold samples of this kind, as sRGB in a new bitmap; [bitmap] is recycled.
     * One of CMYK must not be premultiplied, as its black is where alpha goes; it comes out opaque.
     * A large one is converted on as many threads as resampling takes, fewer where nobody waits ([Urgency]).
     */
    fun toSrgb(bitmap: Bitmap): Bitmap {
        val w = bitmap.width
        val rows = (STRIP_PIXELS / w).coerceIn(1, bitmap.height)
        val threads = when {
            w.toLong() * bitmap.height <= STRIP_PIXELS -> 1
            Urgency.current()() -> NativeResampler.threads.coerceAtLeast(1)
            else -> NativeResampler.laterThreads.coerceAtLeast(1)
        }
        var out: Bitmap? = null
        try {
            val made = Bitmap.createBitmap(w, bitmap.height, Bitmap.Config.ARGB_8888, !cmyk && bitmap.hasAlpha()).also { out = it }
            val converters = arrayOfNulls<Converter>(threads)
            val strips = arrayOfNulls<IntArray>(threads)
            Resampler.inBands(bitmap.height, threads, { false }) { worker, from, to ->
                val converter = converters[worker] ?: Converter().also { converters[worker] = it }
                val strip = strips[worker] ?: IntArray(w * rows).also { strips[worker] = it }
                for (y in from until to step rows) {
                    val h = minOf(rows, to - y)
                    bitmap.getPixels(strip, 0, w, 0, y, w, h)
                    for (i in 0 until w * h) strip[i] = converter.shown(strip[i])
                    synchronized(made) { made.setPixels(strip, 0, w, 0, y, w, h) }
                }
                true
            }
            out = null
            return made
        } finally {
            out?.recycle()
            bitmap.recycle()
        }
    }

    /** The sRGB color of the samples in [color], a pixel as [toSrgb] takes it. */
    internal fun srgbOf(color: Int): Int = Converter().shown(color)

    /** Converts pixels one after another, keeping the colors last seen: pages repeat few. */
    private inner class Converter {
        private val keys = IntArray(KEPT)
        private val kept: IntArray
        private val at = FloatArray(MAX_INPUTS)
        private val cell = IntArray(MAX_INPUTS)
        private val out = FloatArray(3)

        init {
            // Every place starts as the color 0, which the keys say already.
            val first = compute(0)
            kept = IntArray(KEPT) { first }
        }

        fun shown(color: Int): Int {
            val key = if (cmyk) color else color and 0xFFFFFF
            val place = key * -0x61c88647 ushr 32 - KEPT_BITS
            if (keys[place] != key) {
                kept[place] = compute(key)
                keys[place] = key
            }
            return kept[place] or (if (cmyk) OPAQUE else color and OPAQUE)
        }

        /** Red, green and blue in sRGB, without alpha. */
        private fun compute(color: Int): Int {
            for (i in stages.inputs.indices) at[i] = stages.inputs[i][color shr SHIFTS[i] and 0xFF]
            val grid = stages.grid
            if (grid != null) interpolate(grid) else for (c in 0..2) out[c] = at[c]
            stages.middle?.let { m -> for (c in 0..2) out[c] = m[c].at(out[c].coerceIn(0f, 1f)) }
            stages.matrix?.let { m ->
                val (x, y, z) = out
                for (c in 0..2) out[c] = m[3 * c] * x + m[3 * c + 1] * y + m[3 * c + 2] * z + m[9 + c]
            }
            stages.outputs?.let { o -> for (c in 0..2) out[c] = o[c].at(out[c].coerceIn(0f, 1f)) }
            return when (stages.space) {
                Space.LAB -> lab(out[0] * 100, out[1] * 255 - 128, out[2] * 255 - 128)
                Space.LAB_OLD_16 -> lab(out[0] * 65535 / 652.8f, out[1] * 65535 / 256 - 128, out[2] * 65535 / 256 - 128)
                Space.XYZ -> xyz(out[0] * XYZ_ONE, out[1] * XYZ_ONE, out[2] * XYZ_ONE)
            }
        }

        /** [out] at [at] in [grid]: the 2^n points around it, each weighed by how near it is. */
        private fun interpolate(grid: Grid) {
            val n = grid.points.size
            for (i in 0 until n) {
                val v = at[i].coerceIn(0f, 1f) * (grid.points[i] - 1)
                cell[i] = v.toInt().coerceAtMost(grid.points[i] - 2)
                at[i] = v - cell[i]
            }
            out.fill(0f)
            for (corner in 0 until (1 shl n)) {
                var weight = 1f
                var index = 0
                for (i in 0 until n) {
                    val upper = corner shr i and 1
                    weight *= if (upper == 1) at[i] else 1 - at[i]
                    index = index * grid.points[i] + cell[i] + upper
                }
                if (weight == 0f) continue
                for (c in 0..2) out[c] += weight * grid.values[3 * index + c]
            }
        }
    }

    companion object {
        private const val MAX_INPUTS = 4

        /** Where each sample is in a pixel: red, green, blue, alpha. */
        private val SHIFTS = intArrayOf(16, 8, 0, 24)
        private const val OPAQUE = 0xFF shl 24

        /** Pixels a thread converts at a time; no more than these take one. */
        private const val STRIP_PIXELS = 1 shl 16

        /** Colors kept: 256 KB. */
        private const val KEPT_BITS = 15
        private const val KEPT = 1 shl KEPT_BITS

        /** What 1 stands for in XYZ of 16 bits: 1 + 32767/32768. */
        private const val XYZ_ONE = 65535 / 32768f

        /** The profile connection space's white, D50. */
        private const val WHITE_X = 0.9642f
        private const val WHITE_Z = 0.8249f

        /** Kinds of profile images hold, and the abstract ones that give Lab. */
        private val CLASSES = setOf("mntr", "scnr", "prtr", "spac", "abst")

        /** Most points of a curve; ICC's own limit for `mft2`. */
        private const val MAX_POINTS = 4096

        /**
         * The table of the CMYK or Lab profile [stored]; null for one damaged, over
         * [IccProfile.MAX_BYTES], of other samples, or without a table laid out as ICC.1 says.
         */
        fun of(stored: ByteArray): IccTable? {
            val tags = IccProfile.tagsIn(stored, CLASSES) ?: return null
            val cmyk = when (IccProfile.text(stored, 16)) {
                "CMYK" -> true
                "Lab " -> false
                else -> return null
            }
            val lab = when (IccProfile.text(stored, 20)) {
                "Lab " -> true
                "XYZ " -> false
                else -> return null
            }
            val (start, length) = tags["A2B0"] ?: tags["A2B1"] ?: return null
            val stages = try {
                stagesOf(ByteBuffer.wrap(stored, start, length).slice(), if (cmyk) 4 else 3, lab)
            } catch (e: IndexOutOfBoundsException) {
                null
            }
            return stages?.let { IccTable(cmyk, it) }
        }

        /**
         * JPEG 2000's CIELab space: a sample's share of its most, the first of [ranges]'
         * (range, offset) pairs for L, then a and b, times the range, less the share the offset
         * is; samples of [bits]. [ranges] null: the standard's own.
         */
        fun cielab(ranges: LongArray?, bits: Int): IccTable? {
            if (ranges != null && (0..2).any { ranges[2 * it] == 0L }) return null
            val range = ranges?.let { r -> DoubleArray(3) { r[2 * it].toDouble() } } ?: doubleArrayOf(100.0, 170.0, 200.0)
            val offset = ranges?.let { r -> DoubleArray(3) { r[2 * it + 1].toDouble() } }
                ?: doubleArrayOf(0.0, 2.0.pow(bits - 1), 2.0.pow(bits - 2) + 2.0.pow(bits - 3))
            val inputs = Array(3) { c ->
                FloatArray(256) { v ->
                    val value = range[c] * (v / 255.0 - offset[c] / (2.0.pow(bits) - 1))
                    // As Space.LAB says it.
                    (if (c == 0) value / 100 else (value + 128) / 255).toFloat()
                }
            }
            return IccTable(cmyk = false, Stages(inputs, null, null, null, null, Space.LAB))
        }

        /** The steps of the table [tag] from [n] inputs to Lab or XYZ; null for one of a kind not known. Throws [IndexOutOfBoundsException] when it ends early. */
        private fun stagesOf(tag: ByteBuffer, n: Int, lab: Boolean): Stages? {
            val type = tag.getInt(0)
            if (tag.get(8).toInt() != n || tag.get(9).toInt() != 3) return null
            return when (type) {
                LUT_8, LUT_16 -> oldStages(tag, n, type == LUT_16, lab)
                LUT_A2B -> newStages(tag, n, lab)
                else -> null
            }
        }

        /** `mft1` and `mft2`: input tables, a grid, output tables; their matrix is for XYZ inputs alone. */
        private fun oldStages(tag: ByteBuffer, n: Int, wide: Boolean, lab: Boolean): Stages? {
            val points = tag.get(10).toInt() and 0xFF
            val entriesIn = if (wide) u16(tag, 48) else 256
            val entriesOut = if (wide) u16(tag, 50) else 256
            if (points < 2 || entriesIn !in 2..MAX_POINTS || entriesOut !in 2..MAX_POINTS) return null
            var at = if (wide) 52 else 48
            fun table(entries: Int): Curve = Table(values(tag, at, entries, wide)).also { at += entries * (if (wide) 2 else 1) }
            val curves = List(n) { table(entriesIn) }
            val grid = grid(tag, at, IntArray(n) { points }, wide) ?: return null
            at += grid.values.size * (if (wide) 2 else 1)
            // Lab of 16 bits as ICC.1 first had it: 100 is 0xFF00, so a sample of 8 bits is its high byte.
            val old = wide && n == 3
            val inputs = Array(n) { c -> FloatArray(256) { v -> curves[c].at(if (old) v * 256 / 65535f else v / 255f) } }
            val outputs = List(3) { table(entriesOut) }
            return Stages(inputs, grid, null, null, outputs, if (!lab) Space.XYZ else if (wide) Space.LAB_OLD_16 else Space.LAB)
        }

        /** `mAB `: A curves and a grid, M curves and a matrix, B curves; each pair may be missing, the grid not with four inputs. */
        private fun newStages(tag: ByteBuffer, n: Int, lab: Boolean): Stages? {
            fun offset(at: Int) = tag.getInt(at).also { if (it < 0) throw IndexOutOfBoundsException() }
            val b = offset(12)
            val matrixAt = offset(16)
            val m = offset(20)
            val gridAt = offset(24)
            val a = offset(28)
            if (b == 0 || (gridAt == 0) != (a == 0) || gridAt == 0 && n != 3 || (m == 0) != (matrixAt == 0)) return null
            val grid = if (gridAt == 0) null else {
                val wide = when (tag.get(gridAt + 16).toInt()) {
                    1 -> false
                    2 -> true
                    else -> return null
                }
                grid(tag, gridAt + 20, IntArray(n) { tag.get(gridAt + it).toInt() and 0xFF }, wide) ?: return null
            }
            val first = if (a == 0) null else curves(tag, a, n) ?: return null
            val middle = if (m == 0) null else curves(tag, m, 3) ?: return null
            val matrix = if (matrixAt == 0) null else FloatArray(12) { tag.getInt(matrixAt + 4 * it) / 65536f }
            val outputs = curves(tag, b, 3) ?: return null
            val inputs = Array(n) { c -> FloatArray(256) { v -> (v / 255f).let { first?.get(c)?.at(it) ?: it } } }
            return Stages(inputs, grid, middle, matrix, outputs, if (lab) Space.LAB else Space.XYZ)
        }

        /** The grid of three values at [at] with [points] along each input; null when a side has under two or it is larger than [tag]. */
        private fun grid(tag: ByteBuffer, at: Int, points: IntArray, wide: Boolean): Grid? {
            var count = 3L
            for (p in points) {
                if (p < 2) return null
                count *= p
            }
            if (count * (if (wide) 2 else 1) > tag.capacity() - at) return null
            return Grid(points, values(tag, at, count.toInt(), wide))
        }

        /** [count] values of 8 or, [wide], 16 bits at [at], as 0..1. */
        private fun values(tag: ByteBuffer, at: Int, count: Int, wide: Boolean): FloatArray =
            if (wide) FloatArray(count) { u16(tag, at + 2 * it) / 65535f } else FloatArray(count) { (tag.get(at + it).toInt() and 0xFF) / 255f }

        private fun u16(tag: ByteBuffer, at: Int): Int = tag.getShort(at).toInt() and 0xFFFF

        /** The [n] curves stored one after another from [from], each at a multiple of 4 bytes; null for a kind not known. */
        private fun curves(tag: ByteBuffer, from: Int, n: Int): List<Curve>? {
            var at = from
            return List(n) {
                when (tag.getInt(at)) {
                    CURVE -> {
                        val count = tag.getInt(at + 8)
                        if (count !in 0..tag.capacity()) return null
                        val start = at + 12
                        at = start + (2 * count + 3) / 4 * 4
                        when (count) {
                            0 -> Curve { it }
                            1 -> (u16(tag, start) / 256f).let { gamma -> Curve { it.pow(gamma) } }
                            else -> Table(values(tag, start, count, wide = true))
                        }
                    }
                    FORMULA -> {
                        val kind = u16(tag, at + 8)
                        if (kind >= FORMULA_SIZES.size) return null
                        val start = at + 12
                        at = start + 4 * FORMULA_SIZES[kind]
                        formula(kind, FloatArray(FORMULA_SIZES[kind]) { tag.getInt(start + 4 * it) / 65536f })
                    }
                    else -> return null
                }
            }
        }

        /** A `para` curve of function [kind], its parameters [p] in ICC.1's order: g, a, b, c, d, e, f. */
        private fun formula(kind: Int, p: FloatArray): Curve {
            fun power(x: Float) = (p[1] * x + p[2]).coerceAtLeast(0f).pow(p[0])
            return Curve { x ->
                when (kind) {
                    0 -> x.pow(p[0])
                    1 -> if (p[1] * x + p[2] >= 0) power(x) else 0f
                    2 -> if (p[1] * x + p[2] >= 0) power(x) + p[3] else p[3]
                    3 -> if (x >= p[4]) power(x) else p[3] * x
                    else -> if (x >= p[4]) power(x) + p[5] else p[3] * x + p[6]
                }
            }
        }

        /** A curve through [values], evenly spread. */
        private class Table(private val values: FloatArray) : Curve {
            override fun at(x: Float): Float {
                val v = x.coerceIn(0f, 1f) * (values.size - 1)
                val i = v.toInt().coerceAtMost(values.size - 2)
                return values[i] + (values[i + 1] - values[i]) * (v - i)
            }
        }

        private fun code(s: String) = s.fold(0) { a, c -> (a shl 8) or c.code }

        private val LUT_8 = code("mft1")
        private val LUT_16 = code("mft2")
        private val LUT_A2B = code("mAB ")
        private val CURVE = code("curv")
        private val FORMULA = code("para")

        /** How many parameters each `para` function takes. */
        private val FORMULA_SIZES = intArrayOf(1, 3, 4, 5, 7)

        private fun lab(l: Float, a: Float, b: Float): Int {
            fun back(t: Float) = if (t > 6f / 29) t * t * t else (t - 4f / 29) * (108f / 841)
            val y = (l + 16) / 116
            return xyz(WHITE_X * back(y + a / 500), back(y), WHITE_Z * back(y - b / 200))
        }

        /** A color against D50 in sRGB, whose own white it is adapted to (Bradford), clipped. */
        private fun xyz(x: Float, y: Float, z: Float): Int =
            (encoded(3.1338561f * x - 1.6168667f * y - 0.4906146f * z) shl 16) or
                (encoded(-0.9787684f * x + 1.9161415f * y + 0.0334540f * z) shl 8) or
                encoded(0.0719453f * x - 0.2289914f * y + 1.4052427f * z)

        private fun encoded(linear: Float): Int = SRGB[(linear.coerceIn(0f, 1f) * (SRGB.size - 1)).roundToInt()].toInt() and 0xFF

        /** sRGB's 8-bit value for each linear one of 16 bits. */
        private val SRGB: ByteArray by lazy {
            ByteArray(65536) { i ->
                val v = i / 65535.0
                ((if (v <= 0.0031308) v * 12.92 else 1.055 * v.pow(1 / 2.4) - 0.055) * 255).roundToInt().toByte()
            }
        }
    }
}
