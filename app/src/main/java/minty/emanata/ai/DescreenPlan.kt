package minty.emanata.ai

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The GPU passes of Emanata Quick Descreen ([QuickDescreen]) for a page and its screens
 * ([ScreenFinder]): the programs of [DescreenShaders] in order, with their textures and uniforms.
 * Pure Kotlin, so the plan is tested on the JVM; [GlesDescreen] runs it.
 *
 * Per screen, coarsest first (prototype "o", F883):
 * - line mask M: grayscale openings of K = 1 - luma by segments of [SEG] P in the directions off
 *   the lattice axes ([directions]);
 * - demodulation at the lattice's fundamentals, blurred by [SIG_D] P, on a grid reduced by
 *   [demodStep] (smooth, read back bilinearly);
 * - the lattice rules: M2, lines without the screen's dots;
 * - from [REGION_MIN_P] px, the tone region R (closing of dark pixels, cell check, gate, edge
 *   dots, antialiasing) and the tone over R; below it the plain tone, claimed where the lattice
 *   is clear;
 * - each pixel goes to the coarsest screen claiming it; unclaimed pixels stay as they are.
 *
 * A page past [tiles]' budget runs in tiles with [margin] px of overlap.
 */
internal object DescreenPlan {
    /** Half-length of the line mask's segments, in periods. */
    const val SEG = 0.65

    /** Sigma of the demodulation's Gaussian, in periods. */
    const val SIG_D = 1.0

    /** Sigma of the tone's Gaussian, in periods. */
    const val SIG_T = 0.45

    /** From this period on, the tone region step runs; below it the plain tone. */
    const val REGION_MIN_P = 5.0

    /** Closing of the dark pixels: a disc of this radius, in periods. */
    const val RHO = 0.8

    /** Clear dots open a region within this many periods. */
    const val NEAR = 2.0

    /** The gate is closed by a disc of this radius, in periods. */
    const val GATE_CLOSE = 1.5

    /** Dark pixels within this many periods of R join it. */
    const val EDGE = 0.35

    /** Dark blobs gone under an opening of this radius (periods) are sparse remnants. */
    const val SMALL = 0.3

    /** The sparse remnants' density Gaussian, in periods. */
    const val SIG_S = 0.6

    /** R is rounded by a Gaussian of this sigma (periods) and kept where it reaches [R_TH]. */
    const val SIG_R = 0.4
    const val R_TH = 0.35

    /** Mesh tones' Gaussian (periods), and the dense dark areas' (periods). */
    const val SIG_MESH = 0.35
    const val SIG_DENSE = 0.5

    /** Most taps of a segment the erode and dilate programs hold. */
    const val MAX_TAPS = 24

    /** Most directions of the line mask. */
    const val MAX_DIRS = 8

    /** Most weights of a Gaussian (half and center) the programs hold. */
    const val MAX_WEIGHTS = 100

    enum class Format(val bytes: Int) { RGBA8(4), R8(1), R16F(2), RG16F(4), RGBA16F(8), RGBA32F(16) }

    /** A texture of the plan: [id] within its tile, sampled bilinearly where [linear]. */
    class Tex(val id: Int, val width: Int, val height: Int, val format: Format, val linear: Boolean = false) {
        val bytes: Long get() = width.toLong() * height * format.bytes
    }

    /** A uniform's value: [size] components each ([FloatArray] or [IntArray]), as many as the array holds. */
    class Value(val floats: FloatArray?, val ints: IntArray?, val size: Int) {
        companion object {
            fun f(vararg v: Float) = Value(v, null, v.size)
            fun i(vararg v: Int) = Value(null, v, v.size)
            fun fv(v: FloatArray, size: Int) = Value(v, null, size)
            fun iv(v: IntArray, size: Int) = Value(null, v, size)
        }
    }

    /** One draw: [program] reading [inputs] (sampler name to texture), writing [outputs] in order. */
    class Pass(val program: String, val label: String, val inputs: List<Pair<String, Tex>>, val outputs: List<Tex>, val uniforms: Map<String, Value>)

    /**
     * The passes of one tile: the page's pixels [left], [top] on, [width] x [height] (the
     * [source] texture); the [core] (x, y, width, height in the tile) is what it gives the page.
     */
    class Tile(
        val left: Int, val top: Int, val width: Int, val height: Int, val core: IntArray,
        val passes: List<Pass>, val source: Tex, val result: Tex
    ) {
        /** Each texture's last pass, by id. */
        val lastUse: Map<Int, Int> = HashMap<Int, Int>().also { m -> passes.forEachIndexed { i, p -> (p.inputs.map { it.second } + p.outputs).forEach { m[it.id] = i } } }

        /** Bytes the textures hold at most at once, a texture made at its first pass and let go of after its last, reused by a later one of its kind. */
        val peakBytes: Long
            get() {
                val first = HashMap<Int, Int>()
                val tex = HashMap<Int, Tex>()
                passes.forEachIndexed { i, p -> (p.inputs.map { it.second } + p.outputs).forEach { first.putIfAbsent(it.id, i); tex[it.id] = it } }
                var live = 0L
                var peak = 0L
                val free = HashMap<String, Int>()
                for (i in passes.indices) {
                    for ((id, f) in first) {
                        if (f != i) continue
                        val t = tex.getValue(id)
                        val kind = kind(t)
                        val n = free[kind] ?: 0
                        if (n > 0) free[kind] = n - 1 else live += t.bytes
                    }
                    peak = max(peak, live)
                    for ((id, l) in lastUse) if (l == i) free.merge(kind(tex.getValue(id)), 1, Int::plus)
                }
                return peak
            }
    }

    /** Textures of one kind stand in for each other in a pool. */
    fun kind(t: Tex): String = "${t.width}x${t.height}:${t.format}:${t.linear}"

    /** The screens that run, coarsest first: extra screens under [REGION_MIN_P] are left out (often dense hatching voting as a screen). */
    fun running(screens: List<Screen>): List<Screen> {
        val s = screens.sortedWith(compareByDescending<Screen> { it.period }.thenByDescending { it.angle })
        if (s.size <= 1) return s
        return listOf(s[0]) + s.drop(1).filter { it.period >= REGION_MIN_P }
    }

    /** The lattice directions the line mask skips: those within 12 degrees of the screen's axes. */
    fun directions(angle: Double): List<Double> {
        val axes = listOf(angle.mod(180.0), (angle + 90).mod(180.0))
        return (0 until 8).map { it * 180.0 / 8 }.filter { d -> axes.all { a -> min(abs(d - a), 180 - abs(d - a)) > 12 } }
    }

    /** A segment of half-length [half] px at [deg], as nearest texels (dx, dy; y down) stepped as the prototype does. */
    fun segment(half: Double, deg: Double): List<IntArray> {
        val c = cos(Math.toRadians(deg))
        val s = -sin(Math.toRadians(deg))
        val step = 1.0 / max(abs(c), abs(s))
        val n = ceil((half + 1e-6 + half) / step).toInt()
        val taps = LinkedHashSet<Long>()
        for (i in 0 until n) {
            val t = -half + i * step
            val dx = Math.rint(t * c).toInt()
            val dy = Math.rint(t * s).toInt()
            taps += (dx.toLong() shl 32) or (dy.toLong() and 0xFFFFFFFFL)
        }
        return taps.map { intArrayOf((it shr 32).toInt(), it.toInt()) }
    }

    /** A Gaussian's radius and weights from the center out, as scipy cuts it at [truncate] sigmas. */
    fun gauss(sigma: Double, truncate: Double): Pair<Int, FloatArray> {
        val r = (truncate * sigma + 0.5).toInt()
        val w = DoubleArray(r + 1) { exp(-0.5 * it * it / (sigma * sigma)) }
        val sum = w[0] + 2 * (1..r).sumOf { w[it] }
        require(r < MAX_WEIGHTS) { "Gaussian too wide: $r" }
        val out = FloatArray(MAX_WEIGHTS)
        for (i in 0..r) out[i] = (w[i] / sum).toFloat()
        return r to out
    }

    /** The horizontal reach of a disc of radius [r] (the prototype's, x^2 + y^2 <= r^2 + 1e-6), and its squared radius. */
    fun disc(r: Double): Pair<Int, Float> {
        val r2 = r * r + 1e-6
        return floor(sqrt(r2)).toInt() to r2.toFloat()
    }

    /** Columns and rows between the demodulation's samples at period [p]: its Gaussian (sigma P) is smooth on that grid. */
    fun demodStep(p: Double): Int = max(1, floor(p / 3).toInt())

    /** Overlap a tile needs at period [p] so its core is as the whole page would make it: the passes' reaches added up. */
    fun margin(p: Double): Int = ceil(13 * p + 24).toInt()

    /**
     * The tiles of a [width] x [height] page with [screens] ([running]): one when the page's
     * textures fit [maxBytes] and its sides [maxSide], else tiles of full rows (or columns too,
     * past [maxSide]) with [margin] px of overlap. [accumulator]: the float format screens
     * after the first blend into.
     */
    fun tiles(
        width: Int, height: Int, screens: List<Screen>, maxBytes: Long, maxSide: Int, accumulator: Format = Format.RGBA32F, step: (Double) -> Int = ::demodStep
    ): List<Tile> {
        val run = running(screens)
        require(run.isNotEmpty()) { "no screen" }
        val whole = tile(width, height, 0, 0, width, height, run, accumulator, step)
        if (whole.peakBytes <= maxBytes && width <= maxSide && height <= maxSide) return listOf(whole)
        val m = margin(run.maxOf { it.period })
        val perPx = whole.peakBytes.toDouble() / (width.toLong() * height)
        val cw = if (width <= maxSide) width else max(64, maxSide - 2 * m)
        val tw = min(width, cw + 2 * m)
        // A tenth to spare: reduced grids round up.
        val rows = (0.9 * maxBytes / perPx / tw).toInt()
        val ch = max(64, min(maxSide, rows) - 2 * m)
        val out = ArrayList<Tile>()
        var y = 0
        while (y < height) {
            val y1 = min(height, y + ch)
            var x = 0
            while (x < width) {
                val x1 = min(width, x + cw)
                val left = max(0, x - m)
                val top = max(0, y - m)
                val right = min(width, x1 + m)
                val bottom = min(height, y1 + m)
                val t = tile(right - left, bottom - top, -left, -top, width - left, height - top, run, accumulator, step)
                out += Tile(left, top, t.width, t.height, intArrayOf(x - left, y - top, x1 - x, y1 - y), t.passes, t.source, t.result)
                x = x1
            }
            y = y1
        }
        return out
    }

    /**
     * The passes of one [w] x [h] tile whose page is the rectangle [px0], [py0] to [px1], [py1]
     * in its pixels (the page's edges: what lies past them counts as the prototype's borders).
     */
    fun tile(w: Int, h: Int, px0: Int, py0: Int, px1: Int, py1: Int, screens: List<Screen>, accumulator: Format, demod: (Double) -> Int = ::demodStep): Tile {
        var next = 0
        fun tex(width: Int, height: Int, format: Format, linear: Boolean = false) = Tex(next++, width, height, format, linear)
        val src = tex(w, h, Format.RGBA8)
        val passes = ArrayList<Pass>()
        val base = mapOf("uSize" to Value.i(w, h), "uPage" to Value.i(px0, py0, px1, py1))
        fun pass(program: String, label: String, inputs: List<Pair<String, Tex>>, outputs: List<Tex>, uniforms: Map<String, Value>) {
            passes += Pass(program, label, inputs, outputs, base + uniforms)
        }
        var acc: Tex? = null
        var result: Tex? = null
        for ((n, s) in screens.withIndex()) {
            val p = s.period
            val a = Math.toRadians(s.angle)
            val tag = "screen $n"
            // Line mask.
            val dirs = directions(s.angle)
            val taps = IntArray(MAX_DIRS * MAX_TAPS * 2)
            val counts = IntArray(MAX_DIRS)
            for ((d, deg) in dirs.withIndex()) {
                val seg = segment(SEG * p, deg)
                require(seg.size <= MAX_TAPS) { "segment too long: ${seg.size}" }
                counts[d] = seg.size
                for ((j, t) in seg.withIndex()) {
                    taps[(d * MAX_TAPS + j) * 2] = t[0]
                    taps[(d * MAX_TAPS + j) * 2 + 1] = t[1]
                }
            }
            val segU = mapOf("uTap" to Value.iv(taps, 4), "uCount" to Value.iv(counts, 1), "uDirs" to Value.i(dirs.size))
            val e0 = tex(w, h, Format.RGBA16F)
            val e1 = tex(w, h, Format.RGBA16F)
            pass("erode", "$tag erode", listOf("uSrc" to src), listOf(e0, e1), segU)
            val mask = tex(w, h, Format.R16F, linear = true)
            pass("dilate", "$tag line mask", listOf("uE0" to e0, "uE1" to e1), listOf(mask), segU)
            // Demodulation, on a reduced grid.
            val step = demod(p)
            val off = step / 2
            val wr = (w - 1 - off) / step + 1
            val hr = (h - 1 - off) / step + 1
            val f1 = floatArrayOf((cos(a) / p).toFloat(), (sin(a) / p).toFloat())
            val f2 = floatArrayOf((-sin(a) / p).toFloat(), (cos(a) / p).toFloat())
            val (rd, wd) = gauss(SIG_D * p, 3.0)
            val dh = List(3) { tex(wr, h, Format.RGBA16F) }
            pass(
                "demod_h", "$tag demodulate", listOf("uSrc" to src, "uM" to mask), dh,
                mapOf("uF1" to Value.fv(f1, 2), "uF2" to Value.fv(f2, 2), "uR" to Value.i(rd), "uW" to Value.fv(wd, 4), "uStep" to Value.i(step), "uOff" to Value.i(off))
            )
            val dv = List(3) { tex(wr, hr, Format.RGBA16F, linear = true) }
            pass(
                "demod_v", "$tag demodulate V", listOf("uA" to dh[0], "uB" to dh[1], "uC" to dh[2]), dv,
                mapOf("uR" to Value.i(rd), "uW" to Value.fv(wd, 4), "uStep" to Value.i(step), "uOff" to Value.i(off), "uRows" to Value.i(h))
            )
            val m2 = tex(w, h, Format.R16F)
            val lat = tex(w, h, Format.RGBA16F)
            val latU = mapOf(
                "uF1" to Value.fv(f1, 2), "uF2" to Value.fv(f2, 2), "uP" to Value.f(p.toFloat()), "uAxis" to Value.f(cos(a).toFloat(), sin(a).toFloat()),
                "uDStep" to Value.f(step.toFloat()), "uDOff" to Value.f(off.toFloat()), "uDSize" to Value.f(wr.toFloat(), hr.toFloat())
            )
            pass("rules", "$tag lattice rules", listOf("uM" to mask, "uDA" to dv[0], "uDB" to dv[1], "uDC" to dv[2]), listOf(m2, lat), latU)
            val last = n == screens.lastIndex
            val out = if (last) tex(w, h, Format.RGBA8) else tex(w, h, accumulator)
            val blendIn = listOf("uSrc" to src, "uAcc" to (acc ?: src))
            val blendU = mapOf("uFirst" to Value.i(if (acc == null) 1 else 0), "uFinal" to Value.i(if (last) 1 else 0))
            if (p < REGION_MIN_P) {
                val (rt, wt) = gauss(SIG_T * p, 3.0)
                val (rc, wc) = gauss(p, 4.0)
                val gu = mapOf("uRt" to Value.i(rt), "uWt" to Value.fv(wt, 4), "uRc" to Value.i(rc), "uWc" to Value.fv(wc, 4))
                val t0 = tex(w, h, Format.RGBA16F)
                val t1 = tex(w, h, Format.R16F)
                pass("plain_h", "$tag tone", listOf("uSrc" to src, "uM2" to m2, "uLat" to lat), listOf(t0, t1), gu)
                pass("plain_v", "$tag tone V", blendIn + listOf("uM2" to m2, "uT0" to t0, "uT1" to t1), listOf(out), gu + blendU)
            } else {
                region(p, w, h, src, m2, lat, out, blendIn, blendU, tag, ::tex, ::pass)
            }
            acc = out
            result = out
        }
        return Tile(0, 0, w, h, intArrayOf(0, 0, w, h), passes, src, result!!)
    }

    /** The tone region step and the tone over it, for a screen of period [p] from [m2] and [lat], blended into [out]. */
    private fun region(
        p: Double, w: Int, h: Int, src: Tex, m2: Tex, lat: Tex, out: Tex, blendIn: List<Pair<String, Tex>>, blendU: Map<String, Value>, tag: String,
        tex: (Int, Int, Format, Boolean) -> Tex, pass: (String, String, List<Pair<String, Tex>>, List<Tex>, Map<String, Value>) -> Unit
    ) {
        val (ra, wa) = gauss(0.7, 4.0)
        val (rb, wb) = gauss(SIG_MESH * p, 4.0)
        val (rc, wc) = gauss(SIG_DENSE * p, 4.0)
        val (reachC, discC) = disc(RHO * p)
        val (reachN, discN) = disc(NEAR * p)
        val (reachS, discS) = disc(SMALL * p)
        val (reachG, discG) = disc(GATE_CLOSE * p)
        val (reachE, discE) = disc(EDGE * p)
        val (rr, wr) = gauss(SIG_R * p, 4.0)
        val blurs = mapOf(
            "uRa" to Value.i(ra), "uWa" to Value.fv(wa, 4), "uRb" to Value.i(rb), "uWb" to Value.fv(wb, 4), "uRc" to Value.i(rc), "uWc" to Value.fv(wc, 4),
            "uReach" to Value.i(reachC), "uDisc2" to Value.f(discC)
        )
        val a = tex(w, h, Format.RGBA16F, false)
        pass("region_a", "$tag region K blurs", listOf("uSrc" to src), listOf(a), blurs)
        val kb = tex(w, h, Format.RG16F, true)
        val flags = tex(w, h, Format.R8, false)
        pass("region_b", "$tag region seeds", listOf("uSrc" to src, "uM2" to m2, "uLat" to lat, "uA" to a), listOf(kb, flags), blurs)
        val c = tex(w, h, Format.RGBA8, false)
        val reaches = mapOf(
            "uRc" to Value.i(reachC), "uDiscC" to Value.f(discC), "uRn" to Value.i(reachN), "uDiscN" to Value.f(discN),
            "uRs" to Value.i(reachS), "uDiscS" to Value.f(discS)
        )
        pass("region_c", "$tag region reach", listOf("uFlags" to flags), listOf(c), reaches)
        val flags2 = tex(w, h, Format.R8, false)
        pass(
            "region_d", "$tag region cells", listOf("uSrc" to src, "uFlags" to flags, "uLat" to lat, "uKb" to kb, "uC" to c), listOf(flags2),
            reaches + mapOf("uP" to Value.f(p.toFloat()))
        )
        val e = tex(w, h, Format.RGBA16F, false)
        val gateU = mapOf(
            "uRr" to Value.i(rr), "uWr" to Value.fv(wr, 4), "uRg" to Value.i(reachG), "uDiscG" to Value.f(discG),
            "uRs" to Value.i(reachS), "uDiscS" to Value.f(discS)
        )
        pass("region_e", "$tag region round", listOf("uFlags" to flags2), listOf(e), gateU)
        val flags3 = tex(w, h, Format.R8, false)
        pass("region_f", "$tag region round V", listOf("uE" to e), listOf(flags3), gateU)
        val g = tex(w, h, Format.R8, false)
        pass("region_g", "$tag region gate", listOf("uFlags" to flags3), listOf(g), gateU)
        val r1 = tex(w, h, Format.R8, false)
        pass("region_h", "$tag region gate V", listOf("uG" to g, "uFlags" to flags3), listOf(r1), gateU)
        val i = tex(w, h, Format.R8, false)
        val edgeU = mapOf("uRe" to Value.i(reachE), "uDiscE" to Value.f(discE))
        pass("region_i", "$tag region edge", listOf("uR" to r1), listOf(i), edgeU)
        val r2 = tex(w, h, Format.R8, false)
        pass("region_j", "$tag region edge V", listOf("uI" to i, "uR" to r1, "uFlags" to flags, "uFlags2" to flags2), listOf(r2), edgeU)
        val k = tex(w, h, Format.R16F, false)
        val aa = mapOf("uRa" to Value.i(ra), "uWa" to Value.fv(wa, 4))
        pass("region_k", "$tag region antialias", listOf("uR" to r2), listOf(k), aa)
        val t = tex(w, h, Format.RGBA16F, false)
        pass("region_l", "$tag region antialias V", listOf("uSrc" to src, "uM2" to m2, "uK" to k, "uFlags" to flags, "uFlags2" to flags2, "uFlags3" to flags3), listOf(t), aa)
        val (rt, wt) = gauss(SIG_T * p, 3.0)
        val (ro, wo) = gauss(1.5, 4.0)
        val (rs, ws) = gauss(SIG_S * p, 4.0)
        val toneU = mapOf("uRt" to Value.i(rt), "uWt" to Value.fv(wt, 4), "uRo" to Value.i(ro), "uWo" to Value.fv(wo, 4), "uRs" to Value.i(rs), "uWs" to Value.fv(ws, 4))
        val th = List(3) { tex(w, h, Format.RGBA16F, false) }
        pass("tone_h", "$tag tone", listOf("uT" to t), th, toneU)
        pass("tone_v", "$tag tone V", blendIn + listOf("uT" to t, "uLat" to lat, "uH0" to th[0], "uH1" to th[1], "uH2" to th[2]), listOf(out), toneU + blendU)
    }

    /** Debug: the plan as JSON (textures, passes, uniforms), for running it off the device. */
    fun json(tiles: List<Tile>): String {
        val sb = StringBuilder("[")
        for ((ti, t) in tiles.withIndex()) {
            if (ti > 0) sb.append(',')
            sb.append("{\"left\":${t.left},\"top\":${t.top},\"width\":${t.width},\"height\":${t.height},\"core\":[${t.core.joinToString(",")}],")
            sb.append("\"source\":${t.source.id},\"result\":${t.result.id},\"passes\":[")
            for ((pi, p) in t.passes.withIndex()) {
                if (pi > 0) sb.append(',')
                sb.append("{\"program\":\"${p.program}\",\"label\":\"${p.label}\",\"inputs\":[")
                sb.append(p.inputs.joinToString(",") { (n, x) -> "[\"$n\",${texJson(x)}]" })
                sb.append("],\"outputs\":[").append(p.outputs.joinToString(",") { texJson(it) }).append("],\"uniforms\":{")
                sb.append(
                    p.uniforms.entries.joinToString(",") { (n, v) ->
                        val vals = v.floats?.joinToString(",") { it.toString() } ?: v.ints!!.joinToString(",")
                        "\"$n\":{\"type\":\"${if (v.floats != null) "f" else "i"}\",\"size\":${v.size},\"v\":[$vals]}"
                    }
                )
                sb.append("}}")
            }
            sb.append("]}")
        }
        return sb.append("]").toString()
    }

    private fun texJson(t: Tex) = "{\"id\":${t.id},\"w\":${t.width},\"h\":${t.height},\"format\":\"${t.format}\",\"linear\":${t.linear}}"
}
