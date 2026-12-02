package minty.emanata.ai

import kotlin.math.roundToInt

/**
 * Pixels to and from a float tensor of one tile, height x width x RGB, as the ncnn path reads
 * and writes them (`ai_ncnn.cpp`): channels times an input scale in, times an output scale
 * out, rounded and clamped to 8 bits, opaque.
 */
internal object TensorPixels {
    /**
     * Fills [out] with tile [input] (square or not, [input] width x height x 3) from [region],
     * the pixels of [input] that lie on the page ([regionBox], row by row): pixels past the page
     * repeat its nearest edge, as [TileModel.run] reads them. Channels are scaled by [inScale].
     */
    fun pack(region: IntArray, regionBox: Box, input: Box, inScale: Float, out: FloatArray) {
        require(regionBox.width > 0 && regionBox.height > 0) { "Tile $input misses the page" }
        require(out.size == input.width * input.height * 3) { "${out.size} values for ${input.width} x ${input.height} x 3" }
        var o = 0
        for (ty in 0 until input.height) {
            val ry = (input.y + ty).coerceIn(regionBox.y, regionBox.y + regionBox.height - 1) - regionBox.y
            val row = ry * regionBox.width
            for (tx in 0 until input.width) {
                val rx = (input.x + tx).coerceIn(regionBox.x, regionBox.x + regionBox.width - 1) - regionBox.x
                val p = region[row + rx]
                out[o++] = ((p shr 16) and 0xFF) * inScale
                out[o++] = ((p shr 8) and 0xFF) * inScale
                out[o++] = (p and 0xFF) * inScale
            }
        }
    }

    /**
     * Window [crop] of an output tile [width] wide ([values], height x width x RGB) as opaque
     * ARGB pixels in [out], row by row: each channel times [outScale], rounded, clamped to 0..255.
     */
    fun unpack(values: FloatArray, width: Int, crop: Box, outScale: Float, out: IntArray) {
        require(out.size >= crop.width * crop.height) { "${out.size} pixels for ${crop.width} x ${crop.height}" }
        var o = 0
        for (y in crop.y until crop.y + crop.height) {
            var i = (y * width + crop.x) * 3
            for (x in 0 until crop.width) {
                val r = code(values[i] * outScale)
                val g = code(values[i + 1] * outScale)
                val b = code(values[i + 2] * outScale)
                out[o++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                i += 3
            }
        }
    }

    private fun code(v: Float): Int = if (v.isNaN()) 0 else v.roundToInt().coerceIn(0, 255)
}
