package minty.emanata.ai

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** [Xbrz] against the reference xBRZ 1.9: what `tools/xbrz/golden.cpp` printed, built with it, for the sprites made here the same way. */
class XbrzTest {
    /** The tool's random numbers. */
    private class Random(private var state: Int) {
        fun next(): Int {
            state = state * 1664525 + 1013904223
            return state ushr 16
        }

        fun color(): Int {
            val high = next()
            return ((high shl 8) xor next()) and 0xFFFFFF
        }
    }

    private class Sprite(val width: Int, val height: Int, val pixels: IntArray)

    /** The tool's sprite [seed], opaque. */
    private fun sprite(seed: Int): Sprite {
        val random = Random(seed * 7919 + 17)
        val width = if (seed < 9) 1 + seed % 3 else 4 + random.next() % 29
        val height = if (seed < 9) 1 + seed / 3 else 4 + random.next() % 29
        val palette = IntArray(4) { random.color() }
        val cx = random.next() % width
        val cy = random.next() % height
        val r = 2 + random.next() % 12
        val a = 1 + random.next() % 4
        val b = 1 + random.next() % 4
        val pixels = IntArray(width * height) {
            val x = it % width
            val y = it / width
            val color = when (seed % 4) {
                0 -> palette[random.next() % 4]
                1 -> when {
                    x == 1 || y == 1 -> palette[3]
                    (x - cx) * (x - cx) + (y - cy) * (y - cy) < r * r -> palette[2]
                    (a * x + b * y) % 17 < 3 -> palette[1]
                    else -> palette[0]
                }
                2 -> random.color()
                else -> (palette[(x / 3 + y / 2) % 2] and 0xF0F0F0) + (random.color() and 0x0F0F0F)
            }
            OPAQUE or color
        }
        return Sprite(width, height, pixels)
    }

    private fun hash(pixels: IntArray): String {
        var h = 0xcbf29ce484222325uL
        for (p in pixels) for (shift in intArrayOf(16, 8, 0)) h = (h xor (p shr shift and 0xFF).toULong()) * 0x100000001b3uL
        return h.toString(16).padStart(16, '0')
    }

    private fun scaled(s: Sprite, factor: Int) =
        IntArray(s.pixels.size * factor * factor).also { Xbrz(factor, s.width, s.height).scale(s.pixels, 0, s.height, it) }

    @Test
    fun everySpriteComesOutAsTheReferenceMakesIt() {
        val lines = javaClass.getResource("/xbrz/golden.txt")!!.readText().lines().filter { it.isNotBlank() }
        assertEquals(96, lines.size)
        for ((seed, line) in lines.withIndex()) {
            val golden = line.split(' ')
            val s = sprite(seed)
            assertEquals("sprite $seed", golden.take(4), listOf("$seed", "${s.width}", "${s.height}", hash(s.pixels)))
            for (factor in Xbrz.MIN_FACTOR..Xbrz.MAX_FACTOR) {
                val out = scaled(s, factor)
                assertTrue("opaque", out.all { it ushr 24 == 0xFF })
                assertEquals("sprite $seed at ${factor}x", golden[2 + factor], hash(out))
            }
        }
    }

    @Test
    fun rowsScaledAloneAreThoseOfTheWhole() {
        for (seed in listOf(12, 13, 14, 15)) {
            val s = sprite(seed)
            val whole = scaled(s, 3)
            val row = s.width * 3
            for (first in 0 until s.height) for (last in first + 1..minOf(first + 3, s.height)) {
                val out = IntArray((last - first) * 3 * row)
                Xbrz(3, s.width, s.height).scale(s.pixels, first, last, out)
                assertArrayEquals("rows $first until $last", whole.copyOfRange(first * 3 * row, last * 3 * row), out)
                // Its reach is all of the art it needs.
                val top = maxOf(0, first - Xbrz.REACH)
                val bottom = minOf(s.height, last + Xbrz.REACH)
                val cut = IntArray(out.size)
                Xbrz(3, s.width, bottom - top).scale(s.pixels.copyOfRange(top * s.width, bottom * s.width), first - top, last - top, cut)
                assertArrayEquals("rows $first until $last cut out", out, cut)
            }
        }
    }

    @Test
    fun onlyItsOwnFactorsAreTaken() {
        for (factor in listOf(0, 1, 7)) assertThrows(IllegalArgumentException::class.java) { Xbrz(factor, 4, 4) }
    }

    private companion object {
        const val OPAQUE = 0xFF000000.toInt()
    }
}
