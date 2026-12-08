package minty.emanata.ai

import android.app.Application
import minty.emanata.reader.Decoders
import minty.emanata.reader.Target
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * Wall time of the Quick filter's blend variants ([DeJpeg.Variant]) on the JVM: each page warmed,
 * then [ROUNDS] rounds, each running every variant once in a rotating order, at 1 and 4 threads.
 * Prints the median, the fastest run, and each variant's median per-round ratio to HALF's.
 * Runs only with EMANATA_BENCH set; EMANATA_BENCH_PAGE adds a JPEG file to the synthetic page.
 * Results go to build/dejpeg-bench.txt.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DeJpegBench {
    @Test
    fun variantTimes() {
        assumeTrue("set EMANATA_BENCH to run", System.getenv("EMANATA_BENCH") != null)
        val pages = ArrayList<Pair<String, ByteArray>>()
        System.getenv("EMANATA_BENCH_PAGE")?.let { File(it) }?.takeIf { it.isFile }?.let { pages += "file" to it.readBytes() }
        pages += "art" to DeJpegTest.jpeg(DeJpegTest.art(1000, 1500), 70)
        val variants = listOf(DeJpeg.Variant.HALF) + DeJpeg.Variant.entries.filter { it != DeJpeg.Variant.HALF }
        val out = StringBuilder()
        for ((name, bytes) in pages) {
            val tables = JpegTables.parse(bytes)!!
            val page = Decoders.decode(bytes, Target())
            out.append("$name ${page.width}x${page.height}\n")
            for (threads in intArrayOf(1, 4)) {
                fun once(v: DeJpeg.Variant): Long {
                    val t0 = System.nanoTime()
                    DeJpeg.filter(page, tables, gray = false, threads = threads, variant = v)!!.recycle()
                    return System.nanoTime() - t0
                }
                repeat(WARM) { variants.forEach { v -> once(v) } }
                val ns = variants.associateWith { LongArray(ROUNDS) }
                for (r in 0 until ROUNDS) {
                    for (k in variants.indices) {
                        val v = variants[(r + k) % variants.size]
                        ns.getValue(v)[r] = once(v)
                    }
                }
                val first = ns.getValue(variants[0])
                for (v in variants) {
                    val t = ns.getValue(v)
                    val ratio = median(DoubleArray(ROUNDS) { t[it].toDouble() / first[it] })
                    out.append(
                        "  T=$threads %-6s median %6.1f ms  min %6.1f ms  ratio to %s %.3f\n"
                            .format(v.name, median(t.map { it.toDouble() }.toDoubleArray()) / 1e6, t.min() / 1e6, variants[0].name, ratio)
                    )
                }
            }
        }
        System.getProperty("emanata.buildDir")?.let { File(it, "dejpeg-bench.txt").writeText(out.toString()) }
        println(out)
    }

    private fun median(a: DoubleArray): Double = a.sorted().let { (it[(it.size - 1) / 2] + it[it.size / 2]) / 2 }

    private companion object {
        const val WARM = 3
        const val ROUNDS = 15
    }
}
