package minty.emanata.debug

import android.graphics.ColorSpace
import minty.emanata.reader.ImageHeaders
import minty.emanata.reader.ImageKind
import java.io.File
import java.util.zip.ZipFile
import kotlin.math.abs

/** Parts of [PngCheckService] that need no device: the decoders it compares, and the pages it takes. */
internal object PngRuns {
    /** The decoders compared: Android's own, and the candidate ([minty.emanata.reader.PngPages]). */
    enum class Arm(val key: String) {
        PLATFORM("platform"),
        LIBDEFLATE("libdeflate")
    }

    /** A PNG page: what [kind] it is ("RGB 8"), its size, its file. */
    class Page(val bytes: ByteArray, val width: Int, val height: Int, val kind: String)

    private val COLORS = mapOf(0 to "gray", 2 to "RGB", 3 to "palette", 4 to "gray+alpha", 6 to "RGBA")

    /** [bytes] as a page; null when they are not a PNG with a readable header. */
    fun page(bytes: ByteArray): Page? {
        if (bytes.size < 29 || ImageKind.sniff(bytes) != ImageKind.PNG) return null
        val (w, h) = ImageHeaders.pngSize(bytes) ?: return null
        val color = COLORS[bytes[25].toInt()] ?: return null
        return Page(bytes, w, h, "$color ${bytes[24]}" + if (ImageHeaders.pngInterlaced(bytes)) " interlaced" else "")
    }

    /**
     * The first [most] PNG files by name of [source], a folder or a ZIP or CBZ, read whole, as many
     * as fit in [budget] bytes; empty when there are none.
     */
    fun pages(source: File, most: Int, budget: Long): List<Page> {
        if (source.isDirectory) {
            val files = source.listFiles { f -> f.isFile && isPngName(f.name) }.orEmpty().sortedBy { it.name }.take(most)
            return files.take(DecodeRuns.fitting(files.map { it.length() }, budget)).mapNotNull { page(it.readBytes()) }
        }
        if (!source.isFile) return emptyList()
        return ZipFile(source).use { zip ->
            val entries = zip.entries().asSequence().filter { !it.isDirectory && isPngName(it.name) }.sortedBy { it.name }.take(most).toList()
            entries.take(DecodeRuns.fitting(entries.map { it.size }, budget)).mapNotNull { e -> page(zip.getInputStream(e).use { it.readBytes() }) }
        }
    }

    private fun isPngName(name: String) = name.endsWith(".png", ignoreCase = true)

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
