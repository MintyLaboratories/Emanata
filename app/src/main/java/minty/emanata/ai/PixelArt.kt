package minty.emanata.ai

import android.graphics.Bitmap
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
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

    /** Changes of color each side needs, each at another place, to tell a grid of blocks: fewer line up by chance, or by design, as frames drawn at round coordinates do. */
    const val GRID_CHANGES = 16

    /** Pixels of the output made at a time by each thread. */
    private const val STRIP_PIXELS = 1 shl 20

    /**
     * The largest blocks of one color that [page] is made of whole: every block exact, so one
     * pixel off (JPEG noise) makes it 1, and so do fewer than [GRID_CHANGES] changes of color on
     * a side. The blocks may start anywhere, as in a page cropped after it was enlarged. Stops
     * reading once it can only be 1. Throws [CancellationException] once [canceled].
     */
    fun cells(page: Bitmap, canceled: () -> Boolean = { false }): Cells {
        val w = page.width
        val h = page.height
        val columns = Side()
        val rows = Side()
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

    /** Where colors change along a page side. */
    private class Side {
        private var first = 0
        private var count = 0

        /** The largest step every change found lies on, from the first; 0 before the second. */
        var step = 0
            private set

        fun changes(at: Int) {
            if (count++ == 0) first = at else step = gcd(step, abs(at - first))
        }

        /** The largest block this side tells of. */
        fun size(): Int = if (count >= GRID_CHANGES) step else 1

        /** What blocks of [size] lack of their first. */
        fun cut(size: Int): Int = (size - first % size) % size
    }

    /** The greatest common divisor; the other one with 0. */
    private tailrec fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)

    /**
     * The factors xBRZ runs at, one after the other, to enlarge art [times] times: one up to its
     * largest; past that the largest, then the least that reaches it, or the largest again. The
     * first run's blends grow with the second, so the finest come first.
     */
    fun passes(times: Int): List<Int> {
        val most = Xbrz.MAX_FACTOR
        return if (times <= most) listOf(max(times, Xbrz.MIN_FACTOR)) else listOf(most, min((times + most - 1) / most, most))
    }

    /**
     * [page] scaled to [width] x [height], its own shape: the art's pixels ([cells]) by xBRZ in
     * its [passes], then by the area each output pixel covers where those do not make that size
     * exactly. That adds no halos, and at a whole scale keeps the edges between the art's pixels
     * sharp. Collapsed to gray with [gray] ([GrayPages]). Works on [threads] threads, in strips
     * of about [stripPixels] output pixels. Throws [PageRefused] for a page it cannot take and
     * [CancellationException] once [canceled].
     */
    fun scale(
        page: Bitmap, width: Int, height: Int, gray: Boolean, threads: Int = 1, canceled: () -> Boolean = { false }, stripPixels: Int = STRIP_PIXELS
    ): Bitmap {
        if (page.isRecycled || page.config != Bitmap.Config.ARGB_8888) throw PageRefused(Fallback.UNREADABLE)
        if (!TileEngine.scan(page, findGray = false, canceled = canceled).opaque) throw PageRefused(Fallback.TRANSLUCENT)
        var out: Bitmap? = null
        var kept = false
        try {
            val art = Art(page, cells(page, canceled), gray)
            val made = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { out = it }
            art.scaleTo(made, threads, canceled, stripPixels)
            made.setHasAlpha(false)
            kept = true
            return made
        } catch (e: OutOfMemoryError) {
            throw PageRefused(Fallback.TOO_LARGE)
        } finally {
            if (!kept) out?.recycle()
        }
    }

    /**
     * What each of [out] pixels along a page side of [length] covers of the art's pixels, each of
     * them [product] scaled pixels: the blocks are [size] long, the first lacks [cut].
     */
    private class Axis(val out: Int, length: Int, size: Int, cut: Int, product: Int) {
        // In parts of a scaled pixel, [unit] to each: where output pixel x starts, and how much it covers.
        private val unit = size.toLong() * out
        private val start = product.toLong() * cut * out
        private val span = product.toLong() * length

        /** The first scaled pixel each output pixel covers. */
        val first = IntArray(out) { ((start + it * span) / unit).toInt() }

        /** The most scaled pixels one covers. */
        val taps = (0 until out).maxOf { end(it) - first[it] }

        /** The share of each, [taps] an output pixel, of [WHOLE]. */
        val shares = IntArray(out * taps).also {
            for (x in 0 until out) {
                var before = 0
                for (t in 0 until end(x) - first[x]) {
                    val covered = min((first[x] + t + 1) * unit - (start + x * span), span)
                    val until = ((covered * WHOLE + span / 2) / span).toInt()
                    it[x * taps + t] = until - before
                    before = until
                }
            }
        }

        /** Whether each output pixel is one scaled pixel. */
        val plain = span == unit && start % unit == 0L

        /** The scaled pixel after the last that output pixel [x] covers. */
        fun end(x: Int): Int = ((start + (x + 1) * span - 1) / unit).toInt() + 1
    }

    /** The shares of an output pixel along one side add up to this: over both sides, times a channel, they fit an Int. */
    private const val WHOLE = 1 shl 11

    /** The art of [page], in its [cells]: opaque; [gray]: collapsed to gray once scaled. */
    private class Art(private val page: Bitmap, private val cells: Cells, private val gray: Boolean) {
        private val columns = cells.across(page.width, cells.left)
        private val rows = cells.across(page.height, cells.top)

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

        /** Rows [from] until [until] of the art after [passes], each run on the rows it needs of the one before. */
        private fun scaled(passes: List<Int>, from: Int, until: Int): IntArray {
            if (passes.isEmpty()) return read(from, until)
            val factor = passes.last()
            val before = passes.dropLast(1)
            val enlarged = before.fold(1, Int::times)
            val first = from / factor
            val last = (until + factor - 1) / factor
            // The rows the rules read beyond those; past the art's own edges xBRZ repeats them.
            val top = max(0, first - Xbrz.REACH)
            val bottom = min(rows * enlarged, last + Xbrz.REACH)
            val across = columns * enlarged
            val made = IntArray((last - first) * factor * across * factor)
            Xbrz(factor, across, bottom - top).scale(scaled(before, top, bottom), first - top, last - top, made)
            if (from == first * factor && until == last * factor) return made
            return made.copyOfRange((from - first * factor) * across * factor, (until - first * factor) * across * factor)
        }

        /** Fills [out] with the art scaled to its size, in strips of whole rows of the art, on [threads] threads: the scaled art is never held whole. */
        fun scaleTo(out: Bitmap, threads: Int, canceled: () -> Boolean, stripPixels: Int) {
            val passes = passes(((out.width.toLong() * cells.size + page.width - 1) / page.width).toInt())
            val product = passes.fold(1, Int::times)
            val across = Axis(out.width, page.width, cells.size, cells.left, product)
            val down = Axis(out.height, page.height, cells.size, cells.top, product)
            val strip = (stripPixels.toLong() * rows / (out.width.toLong() * out.height)).coerceIn(2, 256).toInt()
            // The output row nearest to where row [row] of the art starts.
            fun start(row: Int): Int = (((row.toLong() * cells.size - cells.top) * out.height + page.height / 2) / page.height).coerceIn(0, out.height.toLong()).toInt()
            inParallel((rows + strip - 1) / strip, threads, canceled) { n ->
                val y0 = start(n * strip)
                val y1 = start(min(rows, (n + 1) * strip))
                if (y1 > y0) {
                    val top = down.first[y0]
                    val pixels = scaled(passes, top, down.end(y1 - 1))
                    if (gray) for (i in pixels.indices) pixels[i] = GrayPages.luma(pixels[i])
                    if (across.plain && down.plain) {
                        synchronized(out) { out.setPixels(pixels, across.first[0], columns * product, 0, y0, out.width, y1 - y0) }
                    } else {
                        val made = cover(pixels, columns * product, top, across, down, y0, y1)
                        synchronized(out) { out.setPixels(made, 0, out.width, 0, y0, out.width, y1 - y0) }
                    }
                }
            }
        }

        /** Output rows [y0] until [y1], each pixel the mean of what it covers of [src], whose rows of [stride] start at scaled row [top]. */
        private fun cover(src: IntArray, stride: Int, top: Int, across: Axis, down: Axis, y0: Int, y1: Int): IntArray {
            val made = IntArray(across.out * (y1 - y0))
            for (y in y0 until y1) {
                val row = (down.first[y] - top) * stride
                for (x in 0 until across.out) {
                    val at = row + across.first[x]
                    var r = HALF
                    var g = HALF
                    var b = HALF
                    for (j in 0 until down.taps) {
                        val share = down.shares[y * down.taps + j]
                        if (share == 0) continue
                        for (i in 0 until across.taps) {
                            val w = share * across.shares[x * across.taps + i]
                            if (w == 0) continue
                            val p = src[at + j * stride + i]
                            r += w * (p shr 16 and 0xFF)
                            g += w * (p shr 8 and 0xFF)
                            b += w * (p and 0xFF)
                        }
                    }
                    made[(y - y0) * across.out + x] = OPAQUE or (r / AREA shl 16) or (g / AREA shl 8) or b / AREA
                }
            }
            return made
        }
    }

    /** The shares of an output pixel over both sides, and half that, to round. */
    private const val AREA = WHOLE * WHOLE
    private const val HALF = AREA / 2

    private const val OPAQUE = 0xFF000000.toInt()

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
