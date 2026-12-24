/*
 * This file is part of Emanata. It is a port of xBRZ 1.9 (https://sourceforge.net/projects/xbrz/),
 * translated from C++ to Kotlin and changed in 2026 for Emanata.
 *
 * xBRZ: Copyright (C) Zenju (zenju AT gmx DOT de) - All Rights Reserved.
 * It is distributed under the GNU General Public License, version 3:
 * https://www.gnu.org/licenses/gpl-3.0 (assets/licenses/gpl-3.0.txt), and so is this file. The
 * original's exception for linking with some other programs is not extended to this version.
 */
package minty.emanata.ai

import kotlin.math.sqrt

/**
 * xBRZ, "scale by rules", Zenju's pixel-art scaler after Hyllian's xBR: each pixel of [width] x
 * [height] art becomes a block of [factor] x [factor], its corners blended toward the neighbors
 * where the 4 x 4 pixels around a corner tell an edge. The reference's opaque format
 * (`ColorFormat::rgb`, past the art's border its edge repeats), its settings and its results, bit
 * for bit (`XbrzTest`, against what `tools/xbrz/golden.cpp` prints). Changed from it: color
 * distances are worked out, to the values of its 64 MB table, those across each corner once for all
 * the corners that weigh them ([Diagonals]); the rules of each factor are tables ([dabs]), not code;
 * output rows go to an array of their own.
 *
 * Holds no state between calls: threads may scale rows of the same art at once.
 */
internal class Xbrz(val factor: Int, private val width: Int, private val height: Int) {
    init {
        require(factor in MIN_FACTOR..MAX_FACTOR) { "xBRZ ${factor}x" }
        require(width > 0 && height > 0) { "$width x $height art" }
    }

    private val outWidth = width * factor

    /** What each rule paints, by rule and quarter turns clockwise: for each dab its offset from the block's top left, then its M and N ([Dab]). */
    private val paint: Array<IntArray> = Array(RULES * 4) { at ->
        val turns = at % 4
        dabs(factor, at / 4).flatMap { d ->
            var i = d.row
            var j = d.column
            repeat(turns) { i = factor - 1 - j.also { j = i } }
            listOf(i * outWidth + j, d.m, d.n)
        }.toIntArray()
    }

    /**
     * Rows [first] until [last] of [src] (opaque ARGB, [width] a row) scaled into [out] (opaque
     * ARGB, `width * factor` a row) from its start. Reads two more rows of [src] on each side.
     */
    fun scale(src: IntArray, first: Int, last: Int, out: IntArray) {
        require(first in 0..last && last <= height && src.size >= width * height) { "rows $first until $last of $height" }
        require(out.size >= (last - first) * factor * outWidth) { "${out.size} pixels for ${last - first} rows" }
        if (first == last) return
        // The corners known of each pixel of the row under way, then of the next: two bits each from the top left, clockwise.
        val known = IntArray(width)
        var above = Diagonals(width).apply { read(src, (first - 2).row(), (first - 1).row()) }
        var here = Diagonals(width).apply { read(src, (first - 1).row(), first.row()) }
        var under = Diagonals(width)
        for (y in first - 1 until last) {
            val top = (y - 1).row()
            val row = y.row()
            val next = (y + 1).row()
            under.read(src, next, (y + 2).row())
            val painted = y >= first
            var at = (y - first) * factor * outWidth
            // The pixels of the 3 x 3 from (x - 1, y - 1), read a column at a time.
            var b = src[top]
            var c = b
            var e = src[row]
            var f = e
            var h = src[next]
            var i = h
            // The corners known of the pixel below the one under way.
            var below = 0
            for (x in -1 until width) {
                val a = b
                val d = e
                val g = h
                if (x >= 0) {
                    b = c
                    e = f
                    h = i
                    c = src[top + minOf(x + 1, width - 1)]
                    f = src[row + minOf(x + 1, width - 1)]
                    i = src[next + minOf(x + 1, width - 1)]
                }
                val corners = corners(e, f, h, i, above, here, under, x + 2)
                val ofE = corners and 3
                val ofF = corners shr 2 and 3
                val ofH = corners shr 4 and 3
                val ofI = corners shr 6
                if (x < 0) {
                    below = ofI
                    known[0] = known[0] or (ofF shl BOTTOM_LEFT)
                    continue
                }
                val all = known[x] or (ofE shl BOTTOM_RIGHT)
                known[x] = below or (ofH shl TOP_RIGHT)
                if (x + 1 < width) {
                    below = ofI
                    known[x + 1] = known[x + 1] or (ofF shl BOTTOM_LEFT)
                }
                if (!painted) continue
                for (r in 0 until factor) out.fill(e, at + r * outWidth, at + r * outWidth + factor)
                if (all != 0) {
                    blend(0, all, b, c, d, e, f, g, h, i, out, at)
                    blend(1, all, d, a, h, e, b, i, f, c, out, at)
                    blend(2, all, h, g, f, e, d, c, b, a, out, at)
                    blend(3, all, f, i, b, e, h, a, d, g, out, at)
                }
                at += factor
            }
            above = here.also { here = under.also { under = above } }
        }
    }

    /** Where row [this] of the art starts, its nearest one past the border. */
    private fun Int.row(): Int = coerceIn(0, height - 1) * width

    /**
     * Blends the bottom right corner of pixel [e], the art turned by [turns] quarters: [known] its
     * corners' strengths, unturned; the others its neighbors as turned ([b] above, [c] above to
     * the right, [d] left, [f] right, [g] below to the left, [h] below, [i] below to the right).
     * Its block starts at [at] of [out].
     */
    private fun blend(turns: Int, known: Int, b: Int, c: Int, d: Int, e: Int, f: Int, g: Int, h: Int, i: Int, out: IntArray, at: Int) {
        val turned = (known shl 2 * turns or (known shr 8 - 2 * turns)) and 0xFF
        val strength = turned shr BOTTOM_RIGHT and 3
        if (strength == NONE) return
        val line = when {
            strength >= DOMINANT -> true
            // No second blend beside another corner's: single pixels keep their shape. Right angles may take both.
            turned shr TOP_RIGHT and 3 != NONE && !alike(e, g) -> false
            turned shr BOTTOM_LEFT and 3 != NONE && !alike(e, c) -> false
            // An L shape: its corner only.
            else -> alike(e, i) || !alike(g, h) || !alike(h, i) || !alike(i, f) || !alike(f, c)
        }
        val ink = if (distance(e, f) <= distance(e, h)) f else h
        val rule = if (!line) {
            CORNER
        } else {
            val fg = distance(f, g)
            val hc = distance(h, c)
            val shallow = STEEP_DIRECTION * fg <= hc && e != g && d != g
            val steep = STEEP_DIRECTION * hc <= fg && e != c && b != c
            if (shallow) (if (steep) STEEP_AND_SHALLOW else SHALLOW) else if (steep) STEEP else DIAGONAL
        }
        val dabs = paint[rule * 4 + turns]
        for (n in dabs.indices step 3) {
            val p = at + dabs[n]
            out[p] = mix(ink, out[p], dabs[n + 1], dabs[n + 2])
        }
    }

    /**
     * How far apart the colors are across each corner between two rows, both ways: [rising] from the
     * pixel at its bottom left, [falling] from the one at its top left. The corner right of pixel x is
     * number x + 2, for x from -2 to [width].
     */
    private class Diagonals(private val width: Int) {
        val rising = FloatArray(width + 3)
        val falling = FloatArray(width + 3)

        /** Reads the corners between the rows of [src] that start at [row] and [next]. */
        fun read(src: IntArray, row: Int, next: Int) {
            var e = src[row]
            var h = src[next]
            // Left of the art and right of it its edge repeats.
            for (at in 0 until width + 3) {
                val x = (at - 1).coerceIn(0, width - 1)
                val f = src[row + x]
                val i = src[next + x]
                rising[at] = distance(h, f)
                falling[at] = distance(e, i)
                e = f
                h = i
            }
        }
    }

    /** A rule's paint on one pixel of a block, at ([row], [column]): the ink at [m] parts of [n]. */
    private class Dab(val row: Int, val column: Int, val m: Int, val n: Int) {
        /** The same across the block's diagonal. */
        fun flipped() = Dab(column, row, m, n)
    }

    companion object {
        const val MIN_FACTOR = 2
        const val MAX_FACTOR = 6

        /** Rows the rules read past a row on each side. */
        const val REACH = 2

        // The reference's settings (`ScalerCfg`).

        /** Colors nearer than this are alike. */
        private const val EQUAL_COLOR = 30.0

        /** The weight of the two pixels a diagonal joins, against its four parallel pairs. */
        private const val CENTER_DIRECTION = 4.0

        /** How many times one diagonal must outdo the other to be a strong edge. */
        private const val DOMINANT_DIRECTION = 3.6

        /** How many times one side of a line must outdo the other for a shallow or steep line. */
        private const val STEEP_DIRECTION = 2.4

        /** How strongly a corner asks to be blended. */
        private const val NONE = 0
        private const val NORMAL = 1
        private const val DOMINANT = 2

        /** Where a pixel's corners sit in its byte, after the top left at 0. */
        private const val TOP_RIGHT = 2
        private const val BOTTOM_RIGHT = 4
        private const val BOTTOM_LEFT = 6

        /** The rules: a line at a low, a high or both angles, at 45 degrees, or a round corner. */
        private const val SHALLOW = 0
        private const val STEEP = 1
        private const val STEEP_AND_SHALLOW = 2
        private const val DIAGONAL = 3
        private const val CORNER = 4
        private const val RULES = 5

        /** What [rule] paints on the bottom right of a block of [factor] a side, as the reference's scalers do (`Scaler2x` to `Scaler6x`). */
        private fun dabs(factor: Int, rule: Int): List<Dab> {
            fun solid(row: Int, column: Int) = Dab(row, column, 1, 1)
            return when (rule) {
                // A line that climbs one row every two columns.
                SHALLOW -> (0 until factor).flatMap { up ->
                    (2 * up until factor).map { column ->
                        when (column - 2 * up) {
                            0 -> Dab(factor - 1 - up, column, 1, 4)
                            1 -> Dab(factor - 1 - up, column, 3, 4)
                            else -> solid(factor - 1 - up, column)
                        }
                    }
                }
                STEEP -> dabs(factor, SHALLOW).map { it.flipped() }
                STEEP_AND_SHALLOW -> when (factor) {
                    2 -> listOf(Dab(1, 0, 1, 4), Dab(0, 1, 1, 4), Dab(1, 1, 5, 6))
                    3 -> listOf(Dab(2, 0, 1, 4), Dab(0, 2, 1, 4), Dab(2, 1, 3, 4), Dab(1, 2, 3, 4), solid(2, 2))
                    4 -> listOf(Dab(3, 1, 3, 4), Dab(1, 3, 3, 4), Dab(3, 0, 1, 4), Dab(0, 3, 1, 4), Dab(2, 2, 1, 3), solid(3, 3), solid(3, 2), solid(2, 3))
                    5 -> listOf(
                        Dab(0, 4, 1, 4), Dab(2, 3, 1, 4), Dab(1, 4, 3, 4), Dab(4, 0, 1, 4), Dab(3, 2, 1, 4), Dab(4, 1, 3, 4), Dab(3, 3, 2, 3),
                        solid(2, 4), solid(3, 4), solid(4, 4), solid(4, 2), solid(4, 3)
                    )
                    else -> listOf(
                        Dab(0, 5, 1, 4), Dab(2, 4, 1, 4), Dab(1, 5, 3, 4), Dab(3, 4, 3, 4), Dab(5, 0, 1, 4), Dab(4, 2, 1, 4), Dab(5, 1, 3, 4), Dab(4, 3, 3, 4),
                        solid(2, 5), solid(3, 5), solid(4, 5), solid(5, 5), solid(4, 4), solid(5, 4), solid(5, 2), solid(5, 3)
                    )
                }
                DIAGONAL -> when (factor) {
                    2 -> listOf(Dab(1, 1, 1, 2))
                    3 -> listOf(Dab(1, 2, 1, 8), Dab(2, 1, 1, 8), Dab(2, 2, 7, 8))
                    4 -> listOf(Dab(3, 2, 1, 2), Dab(2, 3, 1, 2), solid(3, 3))
                    5 -> listOf(Dab(4, 2, 1, 8), Dab(3, 3, 1, 8), Dab(2, 4, 1, 8), Dab(4, 3, 7, 8), Dab(3, 4, 7, 8), solid(4, 4))
                    else -> listOf(Dab(5, 3, 1, 2), Dab(4, 4, 1, 2), Dab(3, 5, 1, 2), solid(4, 5), solid(5, 5), solid(5, 4))
                }
                else -> when (factor) {
                    2 -> listOf(Dab(1, 1, 21, 100))
                    3 -> listOf(Dab(2, 2, 45, 100))
                    4 -> listOf(Dab(3, 3, 68, 100), Dab(3, 2, 9, 100), Dab(2, 3, 9, 100))
                    5 -> listOf(Dab(4, 4, 86, 100), Dab(4, 3, 23, 100), Dab(3, 4, 23, 100))
                    else -> listOf(Dab(5, 5, 97, 100), Dab(4, 5, 42, 100), Dab(5, 4, 42, 100), Dab(5, 3, 6, 100), Dab(3, 5, 6, 100))
                }
            }
        }

        /** [ink] over [under] at [m] parts of [n], each channel rounded; opaque. */
        private fun mix(ink: Int, under: Int, m: Int, n: Int): Int {
            if (m == n) return ink
            val r = ((ink shr 16 and 0xFF) * m + (under shr 16 and 0xFF) * (n - m) + n / 2) / n
            val g = ((ink shr 8 and 0xFF) * m + (under shr 8 and 0xFF) * (n - m) + n / 2) / n
            val b = ((ink and 0xFF) * m + (under and 0xFF) * (n - m) + n / 2) / n
            return OPAQUE or (r shl 16) or (g shl 8) or b
        }

        private const val OPAQUE = 0xFF000000.toInt()

        private fun alike(a: Int, b: Int): Boolean = distance(a, b) < EQUAL_COLOR

        // Rec. ITU-R BT.2020 luma weights, and the scales of its two chroma differences.
        private const val K_B = 0.0593
        private const val K_R = 0.2627
        private const val K_G = 1 - K_B - K_R
        private const val SCALE_B = 0.5 / (1 - K_B)
        private const val SCALE_R = 0.5 / (1 - K_R)

        /** How far apart two colors are, as their Y'CbCr tell: each channel's difference halved toward zero, and the whole in single precision, as in the reference's table. */
        internal fun distance(a: Int, b: Int): Float {
            if (a == b) return 0f
            val r = ((a shr 16 and 0xFF) - (b shr 16 and 0xFF)) / 2 * 2
            val g = ((a shr 8 and 0xFF) - (b shr 8 and 0xFF)) / 2 * 2
            val blue = ((a and 0xFF) - (b and 0xFF)) / 2 * 2
            val y = K_R * r + K_G * g + K_B * blue
            val cb = SCALE_B * (blue - y)
            val cr = SCALE_R * (r - y)
            return sqrt(y * y + cb * cb + cr * cr).toFloat()
        }

        /**
         * How strongly the four pixels around a corner, [e] [f] over [h] [i], ask to be blended
         * at it: two bits each, [e]'s lowest, then [f]'s, [h]'s and [i]'s. The corner is number [at] of
         * [here]; each of its diagonals weighs against the other with those of the corners beside it,
         * [above] and [under] it.
         */
        private fun corners(e: Int, f: Int, h: Int, i: Int, above: Diagonals, here: Diagonals, under: Diagonals, at: Int): Int {
            if ((e == f && h == i) || (e == h && f == i)) return 0
            val rising = here.rising
            val falling = here.falling
            // Added up in the reference's order: another may round to another sum.
            val hf = rising[at - 1].toDouble() + above.rising[at] + under.rising[at] + rising[at + 1] + CENTER_DIRECTION * rising[at]
            val ei = falling[at - 1].toDouble() + under.falling[at] + above.falling[at] + falling[at + 1] + CENTER_DIRECTION * falling[at]
            var corners = 0
            if (hf < ei) {
                val strength = if (DOMINANT_DIRECTION * hf < ei) DOMINANT else NORMAL
                if (e != f && e != h) corners = strength
                if (i != h && i != f) corners = corners or (strength shl 6)
            } else if (ei < hf) {
                val strength = if (DOMINANT_DIRECTION * ei < hf) DOMINANT else NORMAL
                if (h != e && h != i) corners = strength shl 4
                if (f != e && f != i) corners = corners or (strength shl 2)
            }
            return corners
        }
    }
}
