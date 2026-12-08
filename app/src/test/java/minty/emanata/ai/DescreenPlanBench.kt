package minty.emanata.ai

import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Time per [QuickDescreen.uploadsAhead] call on the JVM, warmed: the plans it builds for a
 * page ([DescreenPlan.mostBytes]). Runs only with EMANATA_BENCH set; results go to
 * build/descreen-plan-bench.txt.
 */
class DescreenPlanBench {
    @Test
    fun uploadsAheadTime() {
        assumeTrue("set EMANATA_BENCH to run", System.getenv("EMANATA_BENCH") != null)
        val out = StringBuilder()
        val sizes = listOf(1000 to 1500, 1700 to 1800, 2000 to 3000)
        for ((w, h) in sizes) {
            repeat(WARM) { QuickDescreen.uploadsAhead(w, h, DescreenPlan.Format.RGBA16F) }
            val ns = LongArray(ROUNDS) {
                val t0 = System.nanoTime()
                repeat(CALLS) { QuickDescreen.uploadsAhead(w, h, DescreenPlan.Format.RGBA16F) }
                (System.nanoTime() - t0) / CALLS
            }
            ns.sort()
            out.append("${w}x$h uploadsAhead: median %.1f us, min %.1f us a call\n".format(ns[ROUNDS / 2] / 1e3, ns[0] / 1e3))
        }
        System.getProperty("emanata.buildDir")?.let { File(it, "descreen-plan-bench.txt").writeText(out.toString()) }
        println(out)
    }

    private companion object {
        const val WARM = 2000
        const val ROUNDS = 11
        const val CALLS = 200
    }
}
