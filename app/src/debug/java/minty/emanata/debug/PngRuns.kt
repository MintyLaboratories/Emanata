package minty.emanata.debug

import android.graphics.ColorSpace
import minty.emanata.compact.PageProbe
import minty.emanata.reader.ImageHeaders
import minty.emanata.reader.ImageKind
import minty.emanata.reader.PngPages
import java.io.File
import java.nio.ByteBuffer
import java.util.zip.ZipFile
import kotlin.math.abs

/** Parts of [PngCheckService] that need no device: the decoders it compares, and the pages it takes. */
internal object PngRuns {
    /** What [name] of the `kinds` extra gives the candidate: `app`, the kinds the app gives it, also when absent, or `all`; null for another. */
    fun kinds(name: String?): PngPages.Use? = when (name) {
        null, "app" -> PngPages.Use.FASTER
        "all" -> PngPages.Use.ALL
        else -> null
    }

    /**
     * What is compared: Android's own decoder, the candidate ([PngPages]), and
     * the candidate with the copy the reader makes of its mutable bitmap for a page shown at its own size.
     */
    enum class Arm(val key: String) {
        PLATFORM("platform"),
        LIBDEFLATE("libdeflate"),
        SHOWN("shown")
    }

    /** A PNG page: what [kind] it is ("RGB 8"), its size, its file, whether it has a color profile. */
    class Page(val bytes: ByteArray, val width: Int, val height: Int, val kind: String) {
        val profiled: Boolean = PageProbe.pngChunk(bytes, "iCCP") != null
    }

    private val COLORS = mapOf(0 to "gray", 2 to "RGB", 3 to "palette", 4 to "gray+alpha", 6 to "RGBA")

    /** [bytes] as a page; null when they are not a PNG with a readable header. */
    fun page(bytes: ByteArray): Page? {
        if (bytes.size < 29 || ImageKind.sniff(bytes) != ImageKind.PNG) return null
        val (w, h) = ImageHeaders.pngSize(bytes) ?: return null
        val color = COLORS[bytes[25].toInt()] ?: return null
        return Page(bytes, w, h, "$color ${bytes[24]}" + if (ImageHeaders.pngInterlaced(bytes)) " interlaced" else "")
    }

    /**
     * [use] with the first [most] PNG files by name of [source], a folder or a ZIP or CBZ: how many
     * they are, and what reads the one of an index, null when it is no PNG.
     */
    fun <T> pages(source: File, most: Int, use: (count: Int, read: (Int) -> Page?) -> T): T {
        if (source.isDirectory) {
            val files = source.listFiles { f -> f.isFile && isPngName(f.name) }.orEmpty().sortedBy { it.name }.take(most)
            return use(files.size) { page(files[it].readBytes()) }
        }
        if (!source.isFile) return use(0) { null }
        return ZipFile(source).use { zip ->
            val entries = zip.entries().asSequence().filter { !it.isDirectory && isPngName(it.name) }.sortedBy { it.name }.take(most).toList()
            use(entries.size) { i -> page(zip.getInputStream(entries[i]).use { it.readBytes() }) }
        }
    }

    private fun isPngName(name: String) = name.endsWith(".png", ignoreCase = true)

    /** True when each of [pixels], RGBA, is gray, its channels a conversion's rounding apart at most. */
    fun gray(pixels: ByteBuffer): Boolean {
        for (i in 0 until pixels.capacity() step 4) {
            val r = pixels.get(i).toInt() and 0xFF
            val g = pixels.get(i + 1).toInt() and 0xFF
            val b = pixels.get(i + 2).toInt() and 0xFF
            if (abs(r - g) > 1 || abs(g - b) > 1 || abs(r - b) > 1) return false
        }
        return true
    }

    /** True when [a] and [b] are one color space, or two of the same curve whose matrices are a rounding apart. */
    fun alike(a: ColorSpace?, b: ColorSpace?): Boolean {
        if (a == b) return true
        if (a !is ColorSpace.Rgb || b !is ColorSpace.Rgb || a.transferParameters != b.transferParameters) return false
        val x = a.transform
        val y = b.transform
        return x.indices.all { abs(x[it] - y[it]) < 1e-5f }
    }

    /** The middle of [values], of an even number the mean of the two; 0 of none. */
    fun median(values: List<Double>): Double {
        if (values.isEmpty()) return 0.0
        val s = values.sorted()
        return if (s.size % 2 == 1) s[s.size / 2] else (s[s.size / 2 - 1] + s[s.size / 2]) / 2
    }
}
