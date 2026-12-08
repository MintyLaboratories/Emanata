package minty.emanata.ai

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The pass plan of Emanata Quick Descreen against the prototype's numbers, and the plan against its shaders. */
class DescreenPlanTest {
    private val p = 7.542472332656508

    @Test
    fun lineMaskSkipsTheDirectionsAlongTheLatticeAxes() {
        assertEquals(listOf(0.0, 22.5, 67.5, 90.0, 112.5, 157.5), DescreenPlan.directions(45.0))
        assertEquals(listOf(45.0, 67.5, 135.0, 157.5), DescreenPlan.directions(11.25))
        assertEquals(listOf(0.0, 45.0, 67.5, 90.0, 135.0, 157.5), DescreenPlan.directions(26.565))
    }

    @Test
    fun segmentsStepAsThePrototypes() {
        fun taps(deg: Double) = DescreenPlan.segment(0.65 * p, deg).map { it[0] to it[1] }.sortedWith(compareBy({ it.first }, { it.second }))
        assertEquals((-5..4).map { it to 0 }, taps(0.0))
        assertEquals(listOf(-5 to 2, -4 to 1, -3 to 1, -2 to 1, -1 to 0, 0 to 0, 1 to -1, 2 to -1, 3 to -1, 4 to -2), taps(22.5))
        assertEquals(listOf(-4 to -2, -3 to -1, -2 to -1, -1 to -1, 0 to 0, 1 to 0, 2 to 1, 3 to 1, 4 to 1, 5 to 2), taps(157.5))
        // The longest segment, at the longest period searched, fits the programs.
        for (d in 0 until 8) {
            val seg = DescreenPlan.segment(0.65 * ScreenFinder.MAX_PERIOD, d * 22.5)
            assertTrue(seg.size <= DescreenPlan.MAX_TAPS)
            assertTrue(DescreenPlan.gathers(seg).size <= DescreenPlan.MAX_GATHERS)
        }
    }

    @Test
    fun gathersCoverEachTapOnce() {
        for (deg in listOf(0.0, 22.5, 67.5, 90.0, 112.5, 157.5)) {
            val seg = DescreenPlan.segment(0.65 * p, deg)
            val covered = ArrayList<Pair<Int, Int>>()
            for ((x, y, m) in DescreenPlan.gathers(seg).map { Triple(it[0], it[1], it[2]) }) {
                if (m and 1 != 0) covered += x to y + 1
                if (m and 2 != 0) covered += x + 1 to y + 1
                if (m and 4 != 0) covered += x + 1 to y
                if (m and 8 != 0) covered += x to y
            }
            assertEquals(seg.map { it[0] to it[1] }.toSet(), covered.toSet())
            assertEquals(seg.size, covered.size)
            // Neighbors share a gather: about half as many reads as taps.
            assertTrue("$deg: ${DescreenPlan.gathers(seg).size} of ${seg.size}", DescreenPlan.gathers(seg).size * 2 <= seg.size + 2)
        }
    }

    @Test
    fun bilinearPairsReadALinearRampAsTheirTapsDo() {
        for (sigma in listOf(0.45 * p, p, 1.5)) {
            val (r, w) = DescreenPlan.gauss(sigma, 3.0)
            val (packed, n) = DescreenPlan.pairs(r, w)
            val pairs = (0 until n).map { packed[2 * it].toDouble() to packed[2 * it + 1].toDouble() }
            assertEquals(1 + 2 * ((r + 1) / 2), n)
            assertEquals(1.0, pairs.sumOf { it.second }, 1e-6)
            // f(x) = 3 + 2x around 0: the taps give 3, so do the pairs (bilinear reads are exact on a line).
            assertEquals(3.0, pairs.sumOf { (o, wt) -> wt * (3 + 2 * o) }, 1e-5)
            // Each pair stays between its two taps.
            assertTrue(pairs.all { (o, _) -> kotlin.math.abs(o) <= r })
        }
    }

    @Test
    fun gaussiansAreCutAsScipys() {
        val (r, w) = DescreenPlan.gauss(p, 3.0)
        assertEquals(23, r)
        assertArrayEquals(floatArrayOf(0.05298927f, 0.05252558f, 0.05115873f), w.copyOf(3), 1e-7f)
        val (r2, w2) = DescreenPlan.gauss(0.7, 4.0)
        assertEquals(3, r2)
        assertArrayEquals(floatArrayOf(0.56984578f, 0.20539965f, 0.00961893f), w2.copyOf(3), 1e-7f)
        assertEquals(1.0, w2[0] + 2.0 * (1..3).sumOf { w2[it].toDouble() }, 1e-6)
        // The widest Gaussian at the longest period fits the programs.
        assertTrue(DescreenPlan.gauss(ScreenFinder.MAX_PERIOD, 4.0).first < DescreenPlan.MAX_WEIGHTS)
    }

    @Test
    fun discsReachAsThePrototypesWithin1eMinus6() {
        assertEquals(2 to 4.000001f, DescreenPlan.disc(2.0))
        assertEquals(6, DescreenPlan.disc(0.8 * p).first)
        assertEquals(15, DescreenPlan.disc(2.0 * p).first)
    }

    @Test
    fun coarsestScreenFirstAndFineExtrasLeftOut() {
        val s = listOf(Screen(5.33, 0.0), Screen(4.3, 2.0), Screen(7.54, 45.0))
        assertEquals(listOf(7.54, 5.33), DescreenPlan.running(s).map { it.period })
        // A single fine screen runs (the plain tone, no region step).
        assertEquals(listOf(4.3), DescreenPlan.running(listOf(Screen(4.3, 45.0))).map { it.period })
    }

    @Test
    fun theMostVotedScreenRunsThoughFinerThanACoarserOne() {
        val s = listOf(Screen(5.5, 0.0, 40), Screen(4.76, 45.0, 300), Screen(3.4, 0.0, 35))
        assertEquals(listOf(5.5, 4.76), DescreenPlan.running(s).map { it.period })
        // A coarse stray under 5 px stays first; the most voted runs after it.
        assertEquals(listOf(4.9, 4.1), DescreenPlan.running(listOf(Screen(4.1, 45.0, 200), Screen(4.9, 0.0, 30))).map { it.period })
    }

    @Test
    fun aRegionScreenRunsNineteenPassesAFineOneSevenAfterTheLuma() {
        val coarse = DescreenPlan.tiles(300, 200, listOf(Screen(p, 45.0)), Long.MAX_VALUE, 4096).single()
        assertEquals(20, coarse.passes.size)
        assertEquals("luma", coarse.passes.first().program)
        assertEquals("tone_v", coarse.passes.last().program)
        assertEquals(DescreenPlan.Format.RGBA8, coarse.result.format)
        val fine = DescreenPlan.tiles(300, 200, listOf(Screen(4.0, 45.0)), Long.MAX_VALUE, 4096).single()
        assertEquals(8, fine.passes.size)
        assertEquals("plain_v", fine.passes.last().program)
        val two = DescreenPlan.tiles(300, 200, listOf(Screen(5.33, 0.0), Screen(p, 45.0)), Long.MAX_VALUE, 4096).single()
        assertEquals(39, two.passes.size)
        // The first screen blends into the float accumulator, the last into the 8-bit result.
        val blends = two.passes.filter { it.program == "tone_v" }
        assertEquals(DescreenPlan.Format.RGBA32F, blends[0].outputs.single().format)
        assertEquals(blends[0].outputs.single().id, blends[1].inputs.first { it.first == "uAcc" }.second.id)
        assertEquals(listOf(1, 0), blends.map { it.uniforms.getValue("uFirst").ints!![0] })
        assertEquals(listOf(0, 1), blends.map { it.uniforms.getValue("uFinal").ints!![0] })
        assertEquals(p.toFloat(), two.passes.first { it.program == "rules" }.uniforms.getValue("uP").floats!![0])
    }

    @Test
    fun toneAveragesRunInLinearLightAndMasksOnK() {
        // The tone passes read the source and convert its luma; the masks read K as drawn.
        for (name in listOf("plain_h", "plain_v", "region_l")) assertTrue(name, "lightAt(uSrc, " in DescreenShaders.source(name))
        for (name in listOf("plain_v", "tone_v")) assertTrue(name, "blend(p, 1.0 - toSrgb(" in DescreenShaders.source(name))
        for (name in listOf("erode", "dilate", "region_a", "region_b")) assertFalse(name, "lightAt(" in DescreenShaders.source(name).substringAfter("void main()"))
        for (screens in listOf(listOf(Screen(p, 45.0)), listOf(Screen(4.1, 45.0)))) {
            val t = DescreenPlan.tiles(400, 300, screens, Long.MAX_VALUE, 4096).single()
            for (pass in t.passes.filter { it.program in setOf("plain_h", "plain_v", "region_l") }) {
                assertEquals(pass.label, t.source.id, pass.inputs.toMap().getValue("uSrc").id)
            }
        }
    }

    @Test
    fun everyInputIsMadeBeforeItIsReadAndNoPassReadsItsOwnOutput() {
        for (screens in listOf(listOf(Screen(p, 45.0)), listOf(Screen(4.1, 45.0)), listOf(Screen(9.3, 45.0), Screen(5.3, 0.0)))) {
            val t = DescreenPlan.tiles(400, 300, screens, Long.MAX_VALUE, 4096).single()
            val made = hashSetOf(t.source.id)
            for (pass in t.passes) {
                for ((name, tex) in pass.inputs) assertTrue("${pass.label} reads $name before it is made", tex.id in made)
                assertTrue(pass.label, pass.inputs.none { i -> pass.outputs.any { it.id == i.second.id } })
                assertTrue(pass.label, pass.outputs.size in 1..3)
                assertEquals(pass.label, 1, pass.outputs.map { it.width to it.height }.toSet().size)
                pass.outputs.forEach { made += it.id }
            }
            assertTrue(t.result.id in made)
        }
    }

    @Test
    fun everyPassGivesItsProgramEachUniformAndSamplerItDeclares() {
        val decl = Regex("""uniform\s+(?:highp\s+)?(\w+)\s+(\w+)""")
        val screens = listOf(Screen(9.3, 45.0), Screen(4.5, 0.0))
        val t = DescreenPlan.tiles(400, 300, listOf(Screen(p, 45.0)) + screens, Long.MAX_VALUE, 4096).single()
        val fine = DescreenPlan.tiles(400, 300, listOf(Screen(4.5, 0.0)), Long.MAX_VALUE, 4096).single()
        val programs = HashSet<String>()
        for (pass in t.passes + fine.passes) {
            programs += pass.program
            val src = DescreenShaders.source(pass.program)
            for (m in decl.findAll(src)) {
                val (type, name) = m.destructured
                if (type == "sampler2D") assertTrue("${pass.label}: sampler $name", pass.inputs.any { it.first == name })
                else assertTrue("${pass.label}: uniform $name", name in pass.uniforms)
            }
            for ((name, _) in pass.inputs) assertTrue("${pass.label}: $name not declared", Regex("""sampler2D\s+$name\b""").containsMatchIn(src))
        }
        assertEquals(DescreenShaders.names, programs)
    }

    @Test
    fun aLargePageRunsInRowsOfTilesThatCoverItOnce() {
        val w = 900
        val h = 2000
        val screens = listOf(Screen(p, 45.0))
        val whole = DescreenPlan.tiles(w, h, screens, Long.MAX_VALUE, 4096).single()
        val tiles = DescreenPlan.tiles(w, h, screens, whole.peakBytes / 3, 4096)
        assertTrue(tiles.size > 3)
        val m = DescreenPlan.margin(p)
        val covered = IntArray(h)
        for (t in tiles) {
            assertEquals(0, t.left)
            assertEquals(w, t.width)
            assertTrue(t.peakBytes <= whole.peakBytes / 3)
            val (cx, cy, cw, ch) = t.core.toList()
            assertEquals(0, cx)
            assertEquals(w, cw)
            for (y in t.top + cy until t.top + cy + ch) covered[y]++
            // A margin above and below the core, cut only by the page's edges.
            assertTrue(cy == minOf(m, t.top + cy))
            assertTrue(t.height - cy - ch == minOf(m, h - (t.top + cy + ch)))
            // The page's edges as the passes see them, in the tile's pixels.
            val page = t.passes[0].uniforms.getValue("uPage").ints!!
            assertArrayEquals(intArrayOf(0, -t.top, w, h - t.top), page)
            // The demodulation samples the page's own grid in every tile, so tiles join as the whole page would.
            val step = DescreenPlan.demodStep(p)
            val rows = t.passes.first { it.program == "demod_v" }.uniforms.getValue("uOff").ints!![0]
            assertEquals(step / 2, Math.floorMod(t.top + rows, step))
        }
        assertTrue(covered.all { it == 1 })
    }

    @Test
    fun aPageWiderThanTheGpuAllowsIsCutInColumnsToo() {
        val tiles = DescreenPlan.tiles(3000, 500, listOf(Screen(p, 45.0)), Long.MAX_VALUE, 1024)
        assertTrue(tiles.all { it.width <= 1024 && it.height <= 1024 })
        assertEquals(3000L * 500, tiles.sumOf { it.core[2].toLong() * it.core[3] })
    }

    @Test
    fun theDemodulationRunsOnAGridOfAThirdOfThePeriod() {
        assertEquals(1, DescreenPlan.demodStep(4.0))
        assertEquals(2, DescreenPlan.demodStep(p))
        assertEquals(3, DescreenPlan.demodStep(9.3))
        val t = DescreenPlan.tiles(301, 200, listOf(Screen(p, 45.0)), Long.MAX_VALUE, 4096).single()
        val v = t.passes.first { it.program == "demod_v" }.outputs[0]
        // Samples at x = 2 j + 1 up to the last column: 150 of them.
        assertEquals(150 to 100, v.width to v.height)
    }

    @Test
    fun peakBytesCountsTexturesReusedAfterTheirLastPass() {
        val t = DescreenPlan.tiles(100, 100, listOf(Screen(p, 45.0)), Long.MAX_VALUE, 4096).single()
        val all = t.passes.flatMap { it.inputs.map { i -> i.second } + it.outputs }.distinctBy { it.id }.sumOf { it.bytes }
        assertTrue(t.peakBytes in 1 until all)
        assertFalse(DescreenPlan.json(listOf(t)).isEmpty())
    }

    @Test
    fun mostBytesIsTheCostliestPlanOfAnyPeriodsTheFinderReports() {
        val w = 300
        val h = 450
        fun bytes(vararg ps: Double) = DescreenPlan.tile(w, h, 0, 0, w, h, ps.sortedDescending().map { Screen(it, 45.0) }, DescreenPlan.Format.RGBA32F).peakBytes
        fun periods(step: Double) = generateSequence(ScreenFinder.SCREEN_MIN_P) { it + step }.takeWhile { it <= ScreenFinder.MAX_PERIOD }.toList()
        assertEquals(periods(0.1).maxOf { bytes(it) }, DescreenPlan.mostBytes(w, h, 1))
        val pairs = periods(0.3)
        assertEquals(pairs.maxOf { a -> pairs.filter { it <= a }.maxOf { b -> bytes(a, b) } }, DescreenPlan.mostBytes(w, h, 2))
    }

    @Test
    fun aPageThatRunsAsOneTileWithAnyOneScreenIsUploadedAhead() {
        val acc = DescreenPlan.Format.RGBA32F
        assertTrue(DescreenPlan.mostBytes(1600, 1800, 1, acc) <= QuickDescreen.MAX_BYTES)
        assertTrue("two screens may need tiles", DescreenPlan.mostBytes(1600, 1800, 2, acc) > QuickDescreen.MAX_BYTES)
        assertTrue(QuickDescreen.uploadsAhead(1600, 1800, acc))
        assertFalse(QuickDescreen.uploadsAhead(1700, 1800, acc))
    }
}
