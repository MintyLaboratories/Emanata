package minty.emanata.ai

import minty.emanata.reader.LibPixels
import java.nio.ByteBuffer
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** A print screen: dots [period] px apart along lattice axes at [angle] degrees (0 to 90), found in [votes] tiles. */
data class Screen(val period: Double, val angle: Double, val votes: Int = 0)

/**
 * Finds the halftone screens of a page from its luma, on the CPU ([QuickDescreen]). Each
 * half-overlapping [TILE] px tile votes for a dot lattice: the Hann-windowed FFT's magnitude,
 * each bin over the median of its frequency ring, has a peak in the [MIN_PERIOD] to
 * [MAX_PERIOD] px band that reaches 0.3 of the tile's strongest and [MIN_PROMINENCE] times its
 * ring, whose 90 degree rotation is a peak too ([MIN_PARTNER] of it); the tile votes for the
 * longest such period (the fundamental, not the diagonal). A near-flat tile ([MIN_CONTRAST])
 * does not vote. Votes within 10 % in period and 10 degrees in angle make a screen, the densest
 * first ([screens]), with at least [VOTES] tiles and [VOTE_FLOOR] of the most voted one's, at
 * [SCREEN_MIN_P] px or more.
 */
internal object ScreenFinder {
    const val TILE = 128
    private const val N = TILE
    private const val HALF = N / 2

    /** Shortest and longest dot period a tile looks for, in px. */
    const val MIN_PERIOD = 2.2
    const val MAX_PERIOD = 16.0

    /** A peak's height over its ring's median. */
    const val MIN_PROMINENCE = 8.0

    /** A peak's share of the tile's strongest. */
    const val MIN_SHARE = 0.3

    /** The 90 degree partner's share of the peak: a lattice, not hatching or text. */
    const val MIN_PARTNER = 0.7

    /** A tile's luma standard deviation (0 black to 1 white) under which it does not vote: flat ink or paper, whose faint noise the rings' medians would make a lattice. */
    const val MIN_CONTRAST = 3.0 / 255

    /** Tiles that must agree on a screen. */
    const val VOTES = 2

    /** A screen's votes as a share of the most voted screen's. */
    const val VOTE_FLOOR = 0.1

    /** Finer screens are dropped: aliases of the tile grid more often than print. */
    const val SCREEN_MIN_P = 2.5

    /** Bins (row-major index) of each frequency ring in the band, by ring. */
    private val ringBins: Array<IntArray>

    /** Ring of each bin, -1 outside the band. */
    private val ringOf = IntArray(N * N)

    /** Radial frequency of each bin, cycles per px. */
    private val rad = DoubleArray(N * N)

    /** The band's bins, row-major. */
    private val band: IntArray

    private val window = DoubleArray(N)
    private val cosT = DoubleArray(HALF)
    private val sinT = DoubleArray(HALF)
    private val bitRev = IntArray(N)

    init {
        for (n in 0 until N) window[n] = 0.5 - 0.5 * cos(2 * PI * n / (N - 1))
        for (k in 0 until HALF) {
            cosT[k] = cos(2 * PI * k / N)
            sinT[k] = -sin(2 * PI * k / N)
        }
        val bits = Integer.numberOfTrailingZeros(N)
        for (i in 0 until N) bitRev[i] = Integer.reverse(i) ushr (32 - bits)
        val lists = HashMap<Int, ArrayList<Int>>()
        for (iy in 0 until N) {
            for (ix in 0 until N) {
                val i = iy * N + ix
                val r = hypot(freq(ix), freq(iy))
                rad[i] = r
                ringOf[i] = -1
                if (r >= 1.0 / MAX_PERIOD && r <= 1.0 / MIN_PERIOD) {
                    val ring = Math.rint(r * N).toInt()
                    ringOf[i] = ring
                }
            }
        }
        // Each ring's median is over all its bins, in the band or not.
        val rings = ringOf.filter { it >= 0 }.toSortedSet()
        for (iy in 0 until N) {
            for (ix in 0 until N) {
                val ring = Math.rint(rad[iy * N + ix] * N).toInt()
                if (ring in rings) lists.getOrPut(ring) { ArrayList() }.add(iy * N + ix)
            }
        }
        val top = rings.max()
        ringBins = Array(top + 1) { lists[it]?.toIntArray() ?: IntArray(0) }
        band = (0 until N * N).filter { ringOf[it] >= 0 }.toIntArray()
    }

    /** Frequency of FFT bin [k], cycles per px (numpy's fftfreq). */
    private fun freq(k: Int): Double = (if (k < HALF) k else k - N).toDouble() / N

    /**
     * The screens of a [width] x [height] page of [luma] (0 black to 1 white, row-major), coarsest
     * first; empty when there is none. Works on [threads] threads; throws [CancellationException] once [canceled].
     */
    fun find(luma: FloatArray, width: Int, height: Int, threads: Int = 1, canceled: () -> Boolean = { false }): List<Screen> =
        screens(votes(width, height, threads, canceled) { kotlinVoter(rowsOf(luma, width)) })

    /**
     * [find] on a page of RGBA bytes ([rgba], [width] x [height]): luma as the prototype takes it,
     * (0.299 R + 0.587 G + 0.114 B) / 255. [native]: tiles vote in the app's native library
     * (`screen_find.c`, the same votes with single-precision FFTs, several times faster).
     */
    fun find(
        rgba: ByteBuffer, width: Int, height: Int, threads: Int = 1, canceled: () -> Boolean = { false },
        native: Boolean = rgba.isDirect && LibPixels.loaded
    ): List<Screen> = screens(votes(width, height, threads, canceled) { if (native) nativeVoter(rgba, width) else kotlinVoter(rowsOf(rgba, width)) })

    /** A worker's vote of the tile at (x, y), or null. */
    fun interface Voter {
        fun vote(tx: Int, ty: Int): DoubleArray?
    }

    private fun kotlinVoter(luma: Rows): Voter {
        val tile = Tile()
        return Voter { tx, ty -> tile.vote(luma, tx, ty) }
    }

    private fun nativeVoter(rgba: ByteBuffer, width: Int): Voter {
        val scratch = ByteBuffer.allocateDirect(LibPixels.screenScratchBytes())
        val out = DoubleArray(2)
        return Voter { tx, ty -> if (LibPixels.screenVote(rgba, width, tx, ty, scratch, out)) out.copyOf() else null }
    }

    /** A page's luma, [n] px of row [y] from column [x] into [out] at [at]. */
    fun interface Rows {
        fun read(x: Int, y: Int, n: Int, out: FloatArray, at: Int)
    }

    fun rowsOf(luma: FloatArray, width: Int) = Rows { x, y, n, out, at -> System.arraycopy(luma, y * width + x, out, at, n) }

    fun rowsOf(rgba: ByteBuffer, width: Int) = Rows { x, y, n, out, at ->
        var i = (y * width + x) * 4
        for (j in at until at + n) {
            val r = rgba.get(i).toInt() and 255
            val g = rgba.get(i + 1).toInt() and 255
            val b = rgba.get(i + 2).toInt() and 255
            out[j] = (r * 0.299f + g * 0.587f + b * 0.114f) / 255f
            i += 4
        }
    }

    /** One vote (period, angle in degrees 0 to 180) per tile of the page that holds a lattice, each worker voting with its own [voter]. */
    fun votes(width: Int, height: Int, threads: Int = 1, canceled: () -> Boolean = { false }, voter: () -> Voter): List<DoubleArray> {
        val origins = ArrayList<Long>()
        if (width >= N && height >= N) {
            for (ty in 0..height - N step HALF) for (tx in 0..width - N step HALF) origins += (ty.toLong() shl 32) or tx.toLong()
        }
        val found = arrayOfNulls<DoubleArray>(origins.size)
        val next = AtomicInteger()
        val failed = AtomicReference<Throwable?>()
        val work = Runnable {
            try {
                val v = voter()
                while (failed.get() == null) {
                    val i = next.getAndIncrement()
                    if (i >= origins.size) break
                    if (i % 16 == 0 && canceled()) throw CancellationException("screen search canceled")
                    val o = origins[i]
                    found[i] = v.vote((o and 0xFFFFFFFFL).toInt(), (o ushr 32).toInt())
                }
            } catch (t: Throwable) {
                failed.compareAndSet(null, t)
            }
        }
        val n = threads.coerceIn(1, max(1, origins.size / 8))
        val others = (1 until n).map { Thread(work, "screen-find-$it").apply { start() } }
        work.run()
        others.forEach { it.join() }
        failed.get()?.let { throw it }
        return found.filterNotNull()
    }

    /**
     * [votes] (period, angle 0 to 180) clustered into screens, as [find] says: the vote with the
     * most votes still free within 10 % of its period and 10 degrees takes them as a screen
     * (ties: the coarser), until none has [VOTES].
     */
    fun screens(votes: List<DoubleArray>): List<Screen> {
        val v = votes.map { doubleArrayOf(it[0], it[1] % 90) }
        val n = v.size
        // Told anew each time: a large page's votes for one screen are millions of pairs, too many to hold.
        fun reaches(c: Int, u: Int): Boolean = abs(v[c][0] - v[u][0]) <= 0.1 * v[c][0] && angleGap(v[c][1], v[u][1]) <= 10
        // The free votes each vote reaches.
        val free = IntArray(n)
        for (c in 0 until n) for (u in 0 until n) if (reaches(c, u)) free[c]++
        val taken = BooleanArray(n)
        val out = ArrayList<Screen>()
        while (true) {
            var best = -1
            for (c in 0 until n) {
                if (taken[c] || v[c][0] < SCREEN_MIN_P) continue
                val b = if (best < 0) null else v[best]
                if (b == null || free[c] > free[best] || (free[c] == free[best] && (v[c][0] > b[0] || (v[c][0] == b[0] && v[c][1] > b[1])))) best = c
            }
            if (best < 0 || free[best] < VOTES) break
            val grp = (0 until n).filter { !taken[it] && reaches(best, it) }
            out += Screen(median(grp.map { v[it][0] }), median(grp.map { v[it][1] }), grp.size)
            for (u in grp) {
                taken[u] = true
                for (c in 0 until n) if (reaches(c, u)) free[c]--
            }
        }
        if (out.isEmpty()) return out
        val top = out.maxOf { it.votes }
        return out.filter { it.votes >= VOTE_FLOOR * top }.sortedWith(compareByDescending<Screen> { it.period }.thenByDescending { it.angle })
    }

    private fun angleGap(a: Double, b: Double): Double = min(abs(a - b), 90 - abs(a - b))

    private fun median(xs: List<Double>): Double {
        val s = xs.sorted()
        val m = s.size / 2
        return if (s.size % 2 == 1) s[m] else (s[m - 1] + s[m]) / 2
    }

    /** One worker's buffers. */
    private class Tile {
        val re = DoubleArray(N * N)
        val im = DoubleArray(N * N)
        val mag = DoubleArray(N * N)
        val sb = DoubleArray(N * N)
        val ringMedian = DoubleArray(ringBins.size)
        val sortBuf = DoubleArray(ringBins.maxOf { it.size })
        val colRe = DoubleArray(N)
        val colIm = DoubleArray(N)

        val values = FloatArray(N * N)

        /** The vote of the tile at [tx], [ty] of [luma], or null. */
        fun vote(luma: Rows, tx: Int, ty: Int): DoubleArray? {
            for (y in 0 until N) luma.read(tx, ty + y, N, values, y * N)
            var sum = 0.0
            var squares = 0.0
            for (v in values) {
                sum += v
                squares += v.toDouble() * v
            }
            val m = sum / (N * N)
            if (squares / (N * N) - m * m < MIN_CONTRAST * MIN_CONTRAST) return null
            val mean = m.toFloat()
            for (y in 0 until N) {
                val wy = window[y]
                for (x in 0 until N) re[y * N + x] = ((values[y * N + x] - mean) * (wy * window[x]).toFloat()).toDouble()
            }
            spectrum()
            return peak()
        }

        /** [mag] = |FFT2| of the real tile in [re]: rows two at a time as one complex FFT, then the columns of half the plane. */
        private fun spectrum() {
            for (r in 0 until N step 2) {
                val a = r * N
                val b = a + N
                // z = row r + i row r+1
                for (x in 0 until N) {
                    colRe[x] = re[a + x]
                    colIm[x] = re[b + x]
                }
                fft(colRe, colIm)
                for (k in 0 until N) {
                    val nk = (N - k) and (N - 1)
                    val zr = colRe[k]
                    val zi = colIm[k]
                    val cr = colRe[nk]
                    val ci = -colIm[nk]
                    // X_r = (Z[k] + conj Z[-k]) / 2, X_{r+1} = (Z[k] - conj Z[-k]) / 2i
                    re[a + k] = (zr + cr) / 2
                    im[a + k] = (zi + ci) / 2
                    re[b + k] = (zi - ci) / 2
                    im[b + k] = -(zr - cr) / 2
                }
            }
            for (kx in 0..HALF) {
                for (y in 0 until N) {
                    colRe[y] = re[y * N + kx]
                    colIm[y] = im[y * N + kx]
                }
                fft(colRe, colIm)
                for (ky in 0 until N) mag[ky * N + kx] = sqrt(colRe[ky] * colRe[ky] + colIm[ky] * colIm[ky])
            }
            // A real input's spectrum mirrors through the origin.
            for (ky in 0 until N) {
                val my = (N - ky) and (N - 1)
                for (kx in HALF + 1 until N) mag[ky * N + kx] = mag[my * N + (N - kx)]
            }
        }

        private fun peak(): DoubleArray? {
            for (ring in ringBins.indices) {
                val bins = ringBins[ring]
                if (bins.isEmpty()) continue
                val n = bins.size
                for (j in 0 until n) sortBuf[j] = mag[bins[j]]
                val m = n / 2
                val upper = select(sortBuf, n, m)
                // For an even count, the largest of the lower half (all at or below the m-th once it is selected).
                val median = if (n % 2 == 1) upper else (upper + maxOf(sortBuf, m)) / 2
                ringMedian[ring] = median + 1e-9
            }
            // Outside the band sb stays 0.
            var top = 0.0
            for (i in band) {
                val v = mag[i] / ringMedian[ringOf[i]]
                sb[i] = v
                if (v > top) top = v
            }
            val floor = max(MIN_SHARE * top, MIN_PROMINENCE)
            var best: DoubleArray? = null
            for (i in band) {
                val v = sb[i]
                if (v < floor) continue
                val iy = i / N
                val ix = i % N
                if (v < around(iy, ix)) continue
                val part = around((N - ix) and (N - 1), iy) / v
                val per = 1 / rad[i]
                if (part >= MIN_PARTNER && (best == null || per > best[0] + 0.3)) {
                    var deg = Math.toDegrees(atan2(freq(iy), freq(ix))) % 180
                    if (deg < 0) deg += 180
                    best = doubleArrayOf(per, deg)
                }
            }
            return best
        }

        /** The largest of [a]'s first [n] values. */
        private fun maxOf(a: DoubleArray, n: Int): Double {
            var m = a[0]
            for (i in 1 until n) if (a[i] > m) m = a[i]
            return m
        }

        /** The [k]-th smallest of [a]'s first [n] values (0-based), [a] reordered so smaller ones come before it (Hoare's selection). */
        private fun select(a: DoubleArray, n: Int, k: Int): Double {
            var lo = 0
            var hi = n - 1
            while (hi > lo) {
                val pivot = a[(lo + hi) ushr 1]
                var i = lo
                var j = hi
                while (i <= j) {
                    while (a[i] < pivot) i++
                    while (a[j] > pivot) j--
                    if (i <= j) {
                        val t = a[i]; a[i] = a[j]; a[j] = t
                        i++
                        j--
                    }
                }
                if (k <= j) hi = j else if (k >= i) lo = i else return a[k]
            }
            return a[k]
        }

        /** The largest of [sb] over the 3 x 3 bins around ([y], [x]), wrapping. */
        private fun around(y: Int, x: Int): Double {
            var m = 0.0
            for (dy in -1..1) {
                val row = ((y + dy) and (N - 1)) * N
                for (dx in -1..1) m = max(m, sb[row + ((x + dx) and (N - 1))])
            }
            return m
        }

        /** In-place radix-2 FFT of [N] points. */
        private fun fft(xr: DoubleArray, xi: DoubleArray) {
            for (i in 0 until N) {
                val j = bitRev[i]
                if (j > i) {
                    var t = xr[i]; xr[i] = xr[j]; xr[j] = t
                    t = xi[i]; xi[i] = xi[j]; xi[j] = t
                }
            }
            var len = 2
            while (len <= N) {
                val half = len / 2
                val step = N / len
                var s = 0
                while (s < N) {
                    for (k in 0 until half) {
                        val wr = cosT[k * step]
                        val wi = sinT[k * step]
                        val p = s + k
                        val q = p + half
                        val tr = xr[q] * wr - xi[q] * wi
                        val ti = xr[q] * wi + xi[q] * wr
                        xr[q] = xr[p] - tr
                        xi[q] = xi[p] - ti
                        xr[p] += tr
                        xi[p] += ti
                    }
                    s += len
                }
                len *= 2
            }
        }
    }
}
