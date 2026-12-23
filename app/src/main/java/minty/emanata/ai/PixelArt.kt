package minty.emanata.ai

import android.graphics.Bitmap
import minty.emanata.reader.BitmapUtils
import minty.emanata.reader.Plan
import minty.emanata.reader.Scaling
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Pages of pixel art enlarged by [Xbrz], on the CPU. Art is often published enlarged already,
 * each of its pixels a square block of the page's: that is found ([cells]) and undone first, so
 * the rules see the art's own pixels, and then the art is scaled to the size asked for.
 */
internal object PixelArt {
    /**
     * A page as art enlarged [size] times: each of the art's pixels covers [size] x [size] of the
     * page's, but the first column's and row's lack [left] and [top] of them (a crop through
     * them). 1, 0 and 0: the page's own pixels are the art's.
     */
    data class Cells(val size: Int, val left: Int = 0, val top: Int = 0) {
        /** The art's columns, or rows, on a page side of [length] whose first lacks [cut]. */
        fun across(length: Int, cut: Int): Int = (cut + length + size - 1) / size
    }

    /** Changes of color a side needs, each at another place, for blocks that do not start at the page's edge: fewer may line up by chance. */
    const val OFFSET_CHANGES = 16

    /** Pixels of scaled art held at a time by each thread. */
    private const val STRIP_PIXELS = 1 shl 20

    /** Pixels of scaled art resampled at a time. */
    private const val BAND_PIXELS = 4 shl 20

    /**
     * The largest blocks of one color that [page] is made of whole: every block exact, so one
     * pixel off (JPEG noise) makes it 1. The blocks start at the page's edges, as in a page
     * enlarged; else, where [OFFSET_CHANGES] changes of color a side tell the grid, anywhere, as
     * in a page cropped after. Stops reading once it can only be 1. Throws
     * [CancellationException] once [canceled].
     */
    fun cells(page: Bitmap, canceled: () -> Boolean = { false }): Cells {
        val w = page.width
        val h = page.height
        val columns = Side(w)
        val rows = Side(h)
        val seen = BooleanArray(w)
        var above = IntArray(w)
        var row = IntArray(w)
        val read = IntArray(w * min(TileEngine.SCAN_ROWS, h))
        for (y0 in 0 until h step TileEngine.SCAN_ROWS) {
            if (canceled()) throw CancellationException("pixel art canceled")
            val n = min(TileEngine.SCAN_ROWS, h - y0)
            page.getPixels(read, 0, w, 0, y0, w, n)
            for (y in y0 until y0 + n) {
                System.arraycopy(read, (y - y0) * w, row, 0, w)
                if (y > 0) {
                    if (row.contentEquals(above)) continue
                    rows.changes(y)
                }
                for (x in 1 until w) {
                    if (row[x] == row[x - 1] || seen[x]) continue
                    seen[x] = true
                    columns.changes(x)
                }
                if (columns.step == 1 || rows.step == 1) return Cells(1)
                above = row.also { row = above }
            }
        }
        val size = gcd(columns.size(), rows.size())
        return Cells(size, columns.cut(size), rows.cut(size))
    }

    /** Where colors change along a page side of [length]. */
    private class Side(private val length: Int) {
        private var first = 0
        private var count = 0

        /** The largest step every change found lies on, from the first; 0 before the second. */
        var step = 0
            private set

        fun changes(at: Int) {
            if (count++ == 0) first = at else step = gcd(step, abs(at - first))
        }

        /** The largest block this side allows. */
        fun size(): Int = if (count >= OFFSET_CHANGES) step else gcd(gcd(step, first), length)

        /** What blocks of [size] lack of their first. */
        fun cut(size: Int): Int = (size - first % size) % size
    }

    /** The greatest common divisor; the other one with 0. */
    private tailrec fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)

    /**
     * [page] scaled to [width] x [height], its own shape: by xBRZ from the art's pixels
     * ([cells]) to the least of its factors that reaches that size, else to its largest, and by
     * [scaling] to the size exactly where the factor is not. Collapsed to gray with [gray]
     * ([GrayPages]). Works on [threads] threads; [bandPixels]: how many scaled pixels are resampled at a time. Throws [PageRefused] for a page it cannot take
     * and [CancellationException] once [canceled].
     */
    fun scale(
        page: Bitmap, width: Int, height: Int, gray: Boolean, threads: Int = 1, canceled: () -> Boolean = { false }, scaling: Scaling = Scaling.DEFAULT,
        bandPixels: Int = BAND_PIXELS
    ): Bitmap {
        if (page.isRecycled || page.config != Bitmap.Config.ARGB_8888) throw PageRefused(Fallback.UNREADABLE)
        if (!TileEngine.scan(page, findGray = false, canceled = canceled).opaque) throw PageRefused(Fallback.TRANSLUCENT)
        var out: Bitmap? = null
        var kept = false
        try {
            val art = Art(page, cells(page, canceled), gray)
            val made = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { out = it }
            val exact = art.exactFactor(width, height)
            if (exact != null) art.scaleTo(made, exact, threads, canceled) else art.resampleTo(made, threads, canceled, scaling.unsharpened, bandPixels)
            made.setHasAlpha(false)
            kept = true
            return made
        } catch (e: OutOfMemoryError) {
            throw PageRefused(Fallback.TOO_LARGE)
        } finally {
            if (!kept) out?.recycle()
        }
    }

    /** The art of [page], in its [cells]: opaque; [gray]: collapsed to gray once scaled. */
    private class Art(private val page: Bitmap, private val cells: Cells, private val gray: Boolean) {
        private val columns = cells.across(page.width, cells.left)
        private val rows = cells.across(page.height, cells.top)

        /** xBRZ's factor that makes exactly [width] x [height] of the page, its edges on whole pixels; null for none. */
        fun exactFactor(width: Int, height: Int): Int? {
            val factor = width * cells.size / page.width
            return factor.takeIf {
                it in Xbrz.MIN_FACTOR..Xbrz.MAX_FACTOR && it.toLong() * page.width == width.toLong() * cells.size &&
                    it.toLong() * page.height == height.toLong() * cells.size && cells.left * it % cells.size == 0 && cells.top * it % cells.size == 0
            }
        }

        /** Rows [from] until [until] of the art, [columns] a row. */
        private fun read(from: Int, until: Int): IntArray {
            val pixels = IntArray(columns * (until - from))
            synchronized(page) {
                if (cells.size == 1) {
                    page.getPixels(pixels, 0, columns, 0, from, columns, until - from)
                } else {
                    val row = IntArray(page.width)
                    for (r in from until until) {
                        page.getPixels(row, 0, page.width, 0, max(0, r * cells.size - cells.top), page.width, 1)
                        for (c in 0 until columns) pixels[(r - from) * columns + c] = row[max(0, c * cells.size - cells.left)]
                    }
                }
            }
            return pixels
        }

        /** Hands rows [from] until [until] of the art scaled by [factor] to [write], in strips on [threads] threads: each strip's first row, its end, and its pixels. */
        private fun strips(factor: Int, from: Int, until: Int, threads: Int, canceled: () -> Boolean, write: (Int, Int, IntArray) -> Unit) {
            val strip = (STRIP_PIXELS / (columns.toLong() * factor * factor)).coerceIn(8, 256).toInt()
            inParallel((until - from + strip - 1) / strip, threads, canceled) { n ->
                val first = from + n * strip
                val last = min(first + strip, until)
                // The rows the rules read beyond the strip; past the art's own edges xBRZ repeats them.
                val top = max(0, first - Xbrz.REACH)
                val bottom = min(rows, last + Xbrz.REACH)
                val scaled = IntArray((last - first) * factor * columns * factor)
                Xbrz(factor, columns, bottom - top).scale(read(top, bottom), first - top, last - top, scaled)
                if (gray) for (i in scaled.indices) scaled[i] = GrayPages.luma(scaled[i])
                write(first, last, scaled)
            }
        }

        /** Fills [out] with the art scaled by [factor], cut to the page's edges. */
        fun scaleTo(out: Bitmap, factor: Int, threads: Int, canceled: () -> Boolean) {
            val across = columns * factor
            val left = cells.left * factor / cells.size
            val top = cells.top * factor / cells.size
            strips(factor, 0, rows, threads, canceled) { first, last, scaled ->
                val y0 = max(top, first * factor)
                val y1 = min(top + out.height, last * factor)
                if (y1 > y0) synchronized(out) { out.setPixels(scaled, (y0 - first * factor) * across + left, across, 0, y0 - top, out.width, y1 - y0) }
            }
        }

        /**
         * Fills [out] with the art scaled by the least factor that reaches its size, else the
         * largest, then resampled to it, a band of rows at a time: the scaled art is never held
         * whole. Each band's art reaches past it as far as the filter reads.
         */
        fun resampleTo(out: Bitmap, threads: Int, canceled: () -> Boolean, scaling: Scaling, bandPixels: Int) {
            val factor = ceil(out.width.toDouble() * cells.size / page.width - 1e-9).toInt().coerceIn(Xbrz.MIN_FACTOR, Xbrz.MAX_FACTOR)
            val across = columns * factor
            // Scaled pixels per page pixel, and per output pixel.
            val perPage = factor.toDouble() / cells.size
            val perOut = page.height * perPage / out.height
            val left = cells.left * perPage
            val top = cells.top * perPage
            val reach = ceil(scaling.filter.radius * max(1.0, perOut)) + 2
            val band = ((bandPixels.toDouble() / across - 2 * reach) / perOut).toInt().coerceIn(MIN_BAND, out.height.coerceAtLeast(MIN_BAND))
            for (y0 in 0 until out.height step band) {
                val y1 = min(y0 + band, out.height)
                val first = floor((top + y0 * perOut - reach) / factor).toInt().coerceIn(0, rows - 1)
                val last = ceil((top + y1 * perOut + reach) / factor).toInt().coerceIn(first + 1, rows)
                val scaled = Bitmap.createBitmap(across, (last - first) * factor, Bitmap.Config.ARGB_8888)
                val piece = try {
                    strips(factor, first, last, threads, canceled) { a, b, pixels ->
                        synchronized(scaled) { scaled.setPixels(pixels, 0, across, 0, (a - first) * factor, across, (b - a) * factor) }
                    }
                    scaled.setHasAlpha(false)
                    val plan = Plan(out.width, y1 - y0, left, top + y0 * perOut - first * factor, page.width * perPage, (y1 - y0) * perOut)
                    BitmapUtils.resample(scaled, plan, false, scaling)
                } finally {
                    scaled.recycle()
                }
                try {
                    val pixels = IntArray(piece.width * min(TileEngine.SCAN_ROWS, piece.height))
                    for (y in 0 until piece.height step TileEngine.SCAN_ROWS) {
                        val n = min(TileEngine.SCAN_ROWS, piece.height - y)
                        piece.getPixels(pixels, 0, piece.width, 0, y, piece.width, n)
                        out.setPixels(pixels, 0, piece.width, 0, y0 + y, piece.width, n)
                    }
                } finally {
                    piece.recycle()
                }
            }
        }
    }

    /** The fewest output rows resampled at a time. */
    private const val MIN_BAND = 16

    /** Runs [work] on 0 until [count], on this thread and up to [threads] - 1 more; throws the first failure, or [CancellationException] once [canceled], when all have stopped. */
    private fun inParallel(count: Int, threads: Int, canceled: () -> Boolean, work: (Int) -> Unit) {
        val next = AtomicInteger()
        val failed = AtomicReference<Throwable?>()
        val run = Runnable {
            try {
                while (failed.get() == null) {
                    val n = next.getAndIncrement()
                    if (n >= count) break
                    if (canceled()) throw CancellationException("pixel art canceled")
                    work(n)
                }
            } catch (t: Throwable) {
                failed.compareAndSet(null, t)
            }
        }
        val others = (1 until threads.coerceIn(1, max(1, count))).map { Thread(run, "pixel-art-$it").apply { start() } }
        run.run()
        others.forEach { it.join() }
        failed.get()?.let { throw it }
    }
}
