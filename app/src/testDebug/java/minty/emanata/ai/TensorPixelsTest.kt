package minty.emanata.ai

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TensorPixelsTest {
    /** A [w] x [h] page whose pixel at (x, y) has red x, green y, blue x + 10 y. */
    private fun page(w: Int, h: Int) = IntArray(w * h) { i -> val x = i % w; val y = i / w; (0xFF shl 24) or (x shl 16) or (y shl 8) or (x + 10 * y) }

    @Test
    fun tilesPastThePageRepeatItsNearestEdgeAsRgb() {
        val w = 5
        val h = 4
        val px = page(w, h)
        // A 4 x 4 tile from (-2, 2): its region on the page is x 0..1, y 2..3.
        val input = Box(-2, 2, 4, 4)
        val box = Box(0, 2, 2, 2)
        val region = IntArray(4) { i -> px[(box.y + i / 2) * w + box.x + i % 2] }
        val out = FloatArray(4 * 4 * 3)
        TensorPixels.pack(region, box, input, 0.5f, out)
        for (ty in 0 until 4) for (tx in 0 until 4) {
            val x = (input.x + tx).coerceIn(0, 1)
            val y = (input.y + ty).coerceIn(2, 3)
            val at = (ty * 4 + tx) * 3
            assertArrayEquals("($tx, $ty)", floatArrayOf(x * 0.5f, y * 0.5f, (x + 10 * y) * 0.5f), out.copyOfRange(at, at + 3), 0f)
        }
    }

    @Test
    fun outputIsScaledRoundedClampedAndOpaque() {
        // A 2 x 2 output; the crop is its right column.
        val values = floatArrayOf(
            0f, 0f, 0f, 100.4f, -3f, 300f,
            0f, 0f, 0f, 254.6f, Float.NaN, 0.5f
        )
        val out = IntArray(2)
        TensorPixels.unpack(values, 2, Box(1, 0, 1, 2), 1f, out)
        assertEquals(0xFF64_00FF.toInt(), out[0])
        assertEquals(0xFFFF_0001.toInt(), out[1])
    }

    @Test
    fun aTileThroughAnIdentityComesBackUnchanged() {
        val w = 7
        val h = 6
        val px = page(w, h)
        val values = FloatArray(w * h * 3)
        TensorPixels.pack(px, Box(0, 0, w, h), Box(0, 0, w, h), 1f / 255, values)
        val out = IntArray(w * h)
        TensorPixels.unpack(values, w, Box(0, 0, w, h), 255f, out)
        assertArrayEquals(px, out)
    }

    @Test
    fun onlySquareRgbTensorsHaveASide() {
        assertEquals(384, LiteRt.side(384 * 384 * 3))
        assertEquals(1, LiteRt.side(3))
        assertNull(LiteRt.side(0))
        assertNull(LiteRt.side(384 * 384))
        assertNull(LiteRt.side(2 * 3 * 3))
    }
}
