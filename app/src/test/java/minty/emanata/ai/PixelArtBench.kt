package minty.emanata.ai

import android.app.Application
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/**
 * Wall time of [PixelArt.scale] on the JVM for a 1000 x 1500 page, warmed: art drawn at that size,
 * art enlarged 2 and 4 times, a scan (shades and dots with grain at every pixel, as photographed or
 * JPEG pages are) and noise (a rule at every corner: the worst), at 1 and 4 threads.
 * Runs only with EMANATA_BENCH set. Results go to build/pixel-art-bench.txt.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PixelArtBench {
    @Test
    fun pageTimes() {
        assumeTrue("set EMANATA_BENCH to run", System.getenv("EMANATA_BENCH") != null)
        val random = Random(1)
        val pages = listOf(
            "art" to PixelArtTest.art(1000, 1500), "art enlarged 2x" to PixelArtTest.blown(PixelArtTest.art(500, 750), 2),
            "art enlarged 4x" to PixelArtTest.blown(PixelArtTest.art(250, 375), 4),
            "scan" to PixelArtTest.page(1000, 1500) { x, y ->
                val dot = if (sin(x * 0.9) * sin(y * 0.9) > 0.3) 60 else 0
                val v = (200 + 40 * sin(x / 37.0) * cos(y / 53.0) - dot + random.nextInt(-10, 11)).toInt().coerceIn(0, 255)
                0xFF000000.toInt() or (v shl 16) or (v * 95 / 100 shl 8) or v * 85 / 100
            },
            "noise" to PixelArtTest.page(1000, 1500) { _, _ -> random.nextInt() or 0xFF000000.toInt() }
        )
        val out = StringBuilder()
        for ((name, page) in pages) for (scale in intArrayOf(2, 4)) for (threads in intArrayOf(1, 4)) {
            val ms = List(WARM + ROUNDS) {
                val t0 = System.nanoTime()
                PixelArt.scale(page, page.width * scale, page.height * scale, gray = false, threads = threads).recycle()
                (System.nanoTime() - t0) / 1e6
            }.drop(WARM).sorted()
            out.append("%-16s %dx T=%d median %6.1f ms  min %6.1f ms\n".format(name, scale, threads, ms[ROUNDS / 2], ms[0]))
        }
        File("build/pixel-art-bench.txt").writeText(out.toString())
        println(out)
    }

    private companion object {
        const val WARM = 5
        const val ROUNDS = 11
    }
}
