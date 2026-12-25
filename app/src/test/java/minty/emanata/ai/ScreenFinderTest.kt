package minty.emanata.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.management.ManagementFactory
import java.nio.ByteBuffer
import java.util.concurrent.CancellationException
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/** The screen search on pages the test draws: round print dots at known periods and angles, hatching, plain paper. */
class ScreenFinderTest {

    @Test
    fun findsA45DegreeScreenAndItsPeriod() {
        val page = Pages.screened(512, 512, 7.5, 45.0) { _, _ -> 0.3 }
        val found = ScreenFinder.find(page, 512, 512)
        assertEquals(1, found.size)
        assertEquals(7.5, found[0].period, 0.3)
        assertEquals(45.0, found[0].angle, 3.0)
        assertTrue("most tiles vote", found[0].votes > 30)
    }

    @Test
    fun findsTwoScreensSideBySideCoarsestFirst() {
        val w = 768
        val h = 512
        val coarse = Pages.screened(w, h, 7.5, 45.0) { _, _ -> 0.25 }
        val fine = Pages.screened(w, h, 5.33, 0.0) { _, _ -> 0.4 }
        val page = FloatArray(w * h) { if (it % w < w / 2) coarse[it] else fine[it] }
        val found = ScreenFinder.find(page, w, h)
        assertEquals(found.toString(), 2, found.size)
        val sorted = DescreenPlan.running(found)
        assertEquals(7.5, sorted[0].period, 0.3)
        assertEquals(5.33, sorted[1].period, 0.3)
        assertEquals(0.0, minOf(sorted[1].angle, 90 - sorted[1].angle), 3.0)
    }

    @Test
    fun plainPaperHatchingAndNoiseHaveNoScreen() {
        val w = 512
        val h = 384
        assertTrue(ScreenFinder.find(FloatArray(w * h) { 1f }, w, h).isEmpty())
        // Parallel lines are no lattice: no 90 degree partner.
        val hatch = FloatArray(w * h) { i -> if ((i % w + i / w) % 9 < 2) 0f else 1f }
        assertTrue(ScreenFinder.find(hatch, w, h).isEmpty())
        val r = Random(3)
        assertTrue(ScreenFinder.find(FloatArray(w * h) { r.nextFloat() }, w, h).isEmpty())
    }

    @Test
    fun aPageSmallerThanATileHasNoScreen() {
        val page = Pages.screened(100, 400, 7.5, 45.0) { _, _ -> 0.3 }
        assertTrue(ScreenFinder.find(page, 100, 400).isEmpty())
    }

    @Test
    fun readsRgbaPagesAsLuma() {
        val w = 384
        val h = 256
        val luma = Pages.screened(w, h, 6.0, 45.0) { _, _ -> 0.35 }
        val rgba = ByteBuffer.allocate(w * h * 4)
        for (v in luma) {
            val b = (v * 255).toInt().toByte()
            rgba.put(b).put(b).put(b).put(-1)
        }
        val a = ScreenFinder.find(rgba, w, h, threads = 3)
        assertEquals(1, a.size)
        assertEquals(6.0, a[0].period, 0.3)
    }

    @Test
    fun manyThreadsVoteAsOne() {
        val page = Pages.screened(640, 640, 9.0, 45.0) { x, y -> 0.1 + 0.6 * x / 640.0 + 0.0 * y }
        assertEquals(ScreenFinder.find(page, 640, 640, 1), ScreenFinder.find(page, 640, 640, 6))
    }

    @Test(expected = CancellationException::class)
    fun stopsWhenCanceled() {
        val page = Pages.screened(1024, 1024, 7.5, 45.0) { _, _ -> 0.3 }
        ScreenFinder.find(page, 1024, 1024, 2) { true }
    }

    @Test
    fun votesClusterByPeriodAndAngle() {
        fun v(p: Double, a: Double) = doubleArrayOf(p, a)
        // 30 votes at 7.5 px 45 deg, 3 at 5.3 px 0 deg (above the 10 % floor), 2 at 12 px 0 deg (below it), 1 alone at 4 px.
        val votes = List(30) { v(7.5 + (it % 3) * 0.05, 45.0 + (it % 2)) } + List(3) { v(5.3, 90.0 * (it % 2)) } + List(2) { v(12.0, 0.0) } + v(4.0, 30.0)
        val s = ScreenFinder.screens(votes)
        assertEquals(2, s.size)
        assertEquals(7.55, s[0].period, 1e-9)
        assertEquals(5.3, s[1].period, 1e-9)
        assertEquals(30, s[0].votes)
        assertEquals(3, s[1].votes)
        // Angles near 0 and 90 are one axis pair.
        assertEquals(3, ScreenFinder.screens(List(3) { v(5.3, if (it == 0) 1.0 else 89.0) }).single().votes)
        // A screen under the smallest period is dropped, however many votes it has.
        assertTrue(ScreenFinder.screens(List(50) { v(2.4, 45.0) }).isEmpty())
        // One vote is no screen.
        assertTrue(ScreenFinder.screens(listOf(v(7.5, 45.0))).isEmpty())
    }

    @Test
    fun aLargePageFullOfOneScreenTakesLittleMemory() {
        // A 4000 x 6000 page: 61 x 92 tiles, each voting alike.
        val votes = List(5_612) { doubleArrayOf(7.5 + (it % 5) * 0.02, 45.0 + it % 3) }
        val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val before = threads.currentThreadAllocatedBytes
        assertEquals(votes.size, ScreenFinder.screens(votes).single().votes)
        val mb = (threads.currentThreadAllocatedBytes - before) shr 20
        assertTrue("$mb MB", mb < 16)
    }

    @Test
    fun aFewStrayCoarserVotesDoNotSwallowAScreen() {
        fun v(p: Double, a: Double) = doubleArrayOf(p, a)
        // Two strays just coarser than a 300-vote screen: the first within 10 % of the second, the second of the screen.
        val votes = List(300) { v(4.76, 45.0) } + v(5.3, 44.0) + v(5.13, 43.8) + List(24) { v(3.28, 0.0) }
        val s = ScreenFinder.screens(votes)
        assertEquals(s.toString(), 4.76, s.first().period, 1e-9)
        // The strays go with it: 5.13 px has the most votes within its reach, 5.3 px among them.
        assertEquals(302, s.first().votes)
        // The fine one keeps its own votes, under the 10 % floor here.
        assertEquals(1, s.size)
    }

    @Test
    fun nearFlatTilesWithFaintSpecksDoNotVote() {
        // A wide black margin whose faint specks form a coarse lattice above a 4.76 px 45 degree screen.
        val w = 768
        val h = 512
        val screen = Pages.screened(w, h, 4.76, 45.0) { _, _ -> 0.3 }
        val margin = Pages.specks(w, h, 128.0 / 11, 6.5f / 255)
        val page = FloatArray(w * h) { if (it / w < 192) margin[it] else screen[it] }
        val found = ScreenFinder.find(page, w, h)
        assertTrue(found.toString(), found.none { it.period > 8 })
        val running = DescreenPlan.running(found)
        assertEquals(found.toString(), 1, running.size)
        assertEquals(4.76, running[0].period, 0.2)
    }
}

/** Pages for the descreen tests: print screens of round dots, antialiased by 4 x 4 samples. */
internal object Pages {
    /** Black (0) [w] x [h] luma with single specks at [level] on a square lattice of [period] px along the axes: a scan's faint noise on solid ink. */
    fun specks(w: Int, h: Int, period: Double, level: Float): FloatArray {
        val out = FloatArray(w * h)
        var y = 0.0
        while (y < h) {
            var x = 0.0
            while (x < w) {
                out[y.toInt() * w + x.toInt()] = level
                x += period
            }
            y += period
        }
        return out
    }

    /**
     * Luma (1 white) of a [w] x [h] page screened at [period] px along axes at [angle] degrees,
     * [tone] (ink coverage 0 to 1) at each pixel; above half the dots merge and holes stay.
     */
    fun screened(w: Int, h: Int, period: Double, angle: Double, tone: (Int, Int) -> Double): FloatArray {
        val a = Math.toRadians(angle)
        val c = cos(a)
        val s = sin(a)
        val out = FloatArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            val t = tone(x, y).coerceIn(0.0, 1.0)
            var ink = 0
            for (sy in 0 until 4) for (sx in 0 until 4) {
                val px = x + (sx + 0.5) / 4
                val py = y + (sy + 0.5) / 4
                val u = (px * c + py * s) / period
                val v = (-px * s + py * c) / period
                val du = u - floor(u + 0.5)
                val dv = v - floor(v + 0.5)
                val d = hypot(du, dv) * period
                ink += if (t <= 0.5) {
                    if (d <= period * sqrt(t / PI)) 1 else 0
                } else {
                    // Holes centered half a cell off the dots.
                    val hu = abs(du) - 0.5
                    val hv = abs(dv) - 0.5
                    if (hypot(hu, hv) * period > period * sqrt((1 - t) / PI)) 1 else 0
                }
            }
            out[y * w + x] = 1f - ink / 16f
        }
        return out
    }
}
