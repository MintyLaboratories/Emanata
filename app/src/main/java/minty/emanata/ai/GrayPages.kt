package minty.emanata.ai

import android.graphics.Bitmap
import kotlin.math.abs

/**
 * Keeps black-and-white pages black and white through AI models. Models get RGB (three equal
 * planes on a gray page) and may tint their output; on a page whose source is gray, each model's
 * output is collapsed back to gray as its tiles are written ([TileEngine.run]), before the
 * next model or the resampling reads it. Color pages are left as the models make them.
 *
 * A page is gray when its chroma averages to about zero over the page and over each block
 * ([Finder]); single pixels may differ. Chroma noise of a scanned or color-encoded
 * black-and-white page averages out; a paper tint (sepia) is a steady offset and keeps its color,
 * and so does a colored area such as a title.
 */
object GrayPages {
    /** Rows read at a time. */
    private const val ROWS = 16

    /** Side, in pixels, of the square blocks whose chroma must average out ([Finder]). */
    const val BLOCK = 64

    /**
     * Most a gray page's red and blue may average from its green over the whole page, in codes:
     * a one-channel file with a gray color profile decodes with a channel a code off; a steady
     * tint of two codes is color.
     */
    const val PAGE_MEAN = 1.5

    /**
     * Most a gray page's red and blue may average from its green over a [BLOCK] block, in codes.
     * A scanner's color fringes around lines (red on one side, cyan on the other) cancel within
     * a block but not where a block's edge splits them; a colored area of about 200 pixels
     * (saturated) or 1,600 (pastel) within a block is color.
     */
    const val BLOCK_MEAN = 8.0

    /**
     * True when [page] is gray ([Finder]). A one-channel source (gray JPEG, PNG, JPEG XL) is, as
     * its decoder writes the channel to all three. Read up to its first colored block; a chain
     * finds it in the read that looks for transparency ([TileEngine.scan]). Translucent pixels
     * count by their color channels alone.
     */
    fun isGray(page: Bitmap): Boolean = TileEngine.scan(page, findGray = true, alpha = false).gray

    /**
     * Finds whether a [width]-pixel-wide page is gray from its rows, read top to bottom ([add]):
     * its red minus green and blue minus green average within [PAGE_MEAN] codes over the page
     * and within [BLOCK_MEAN] over each [BLOCK]-square block. Blocks cut by the right and bottom
     * edges are measured against a whole block's area, so a sliver of color there does not count
     * as a colored block.
     */
    class Finder(private val width: Int) {
        private val across = (width + BLOCK - 1) / BLOCK
        private val red = LongArray(across)
        private val blue = LongArray(across)
        private var bandRows = 0
        private var pageRed = 0L
        private var pageBlue = 0L
        private var pixels = 0L

        /** False once a block was found colored; the page's mean is judged only by [gray]. */
        var possible = true
            private set

        /** Adds the first [n] rows of ARGB [rows], [width] pixels each; false once the page is found colored. */
        fun add(rows: IntArray, n: Int): Boolean {
            var r = 0
            while (r < n && possible) {
                val row = r * width
                for (b in 0 until across) {
                    var dr = 0
                    var db = 0
                    for (i in row + b * BLOCK until row + minOf(width, (b + 1) * BLOCK)) {
                        val p = rows[i]
                        val g = (p shr 8) and 0xFF
                        dr += ((p shr 16) and 0xFF) - g
                        db += (p and 0xFF) - g
                    }
                    red[b] += dr
                    blue[b] += db
                }
                pixels += width
                if (++bandRows == BLOCK) endBand()
                r++
            }
            return possible
        }

        /** True when the rows added were a gray page; ends a band left part-read. */
        fun gray(): Boolean {
            if (bandRows > 0) endBand()
            return possible && abs(pageRed) <= PAGE_MEAN * pixels && abs(pageBlue) <= PAGE_MEAN * pixels
        }

        private fun endBand() {
            val most = BLOCK_MEAN * BLOCK * BLOCK
            for (b in 0 until across) {
                if (abs(red[b]) > most || abs(blue[b]) > most) possible = false
                pageRed += red[b]
                pageBlue += blue[b]
                red[b] = 0
                blue[b] = 0
            }
            bandRows = 0
        }
    }

    /**
     * The largest difference between a pixel's red, green and blue over [page] (ARGB_8888):
     * 0 on a gray page. Stops reading at the first pixel over [stopAbove]. To see what a model
     * makes of a gray page before the collapse, read it on [TileEngine.run] with gray false
     * (its default) or [AiPages.render] with gray false; both collapse a gray page otherwise.
     */
    fun spread(page: Bitmap, stopAbove: Int = 255): Int {
        val w = page.width
        val h = page.height
        if (w <= 0 || h <= 0) return 0
        val rows = IntArray(w * minOf(ROWS, h))
        var most = 0
        var y = 0
        while (y < h) {
            val n = minOf(ROWS, h - y)
            page.getPixels(rows, 0, w, 0, y, w, n)
            for (i in 0 until w * n) {
                val s = spreadOf(rows[i])
                if (s > most) {
                    most = s
                    if (most > stopAbove) return most
                }
            }
            y += n
        }
        return most
    }

    /** The difference between the largest and smallest of [argb]'s red, green and blue. */
    fun spreadOf(argb: Int): Int {
        val r = (argb shr 16) and 0xFF
        val g = (argb shr 8) and 0xFF
        val b = argb and 0xFF
        return maxOf(r, g, b) - minOf(r, g, b)
    }

    /**
     * [argb] with its luma in all three channels and its alpha kept: Rec. 601 weights as 77,
     * 150 and 29 of 256. A gray pixel stays as it is.
     */
    fun luma(argb: Int): Int {
        val y = (((argb shr 16) and 0xFF) * 77 + ((argb shr 8) and 0xFF) * 150 + (argb and 0xFF) * 29 + 128) shr 8
        return (argb and 0xFF000000.toInt()) or (y shl 16) or (y shl 8) or y
    }

    /** Sets each pixel of [area] (all by default) of [output] (mutable ARGB_8888) to its [luma]. */
    fun toGray(output: Bitmap, area: Box = Box(0, 0, output.width, output.height)) {
        if (area.width <= 0 || area.height <= 0) return
        val rows = IntArray(area.width * minOf(ROWS, area.height))
        var y = 0
        while (y < area.height) {
            val n = minOf(ROWS, area.height - y)
            output.getPixels(rows, 0, area.width, area.x, area.y + y, area.width, n)
            for (i in 0 until area.width * n) rows[i] = luma(rows[i])
            output.setPixels(rows, 0, area.width, area.x, area.y + y, area.width, n)
            y += n
        }
    }
}
