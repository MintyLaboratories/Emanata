package minty.emanata.ai

import minty.emanata.compact.PageProbe
import minty.emanata.reader.Decoders
import java.util.concurrent.CancellationException

/**
 * The [JpegTables] of a page's file: a JPEG's own, or those of the JPEG a JPEG XL holds, as Compact
 * makes them. libjxl gives those out only as part of the rebuilt JPEG ([Decoders.jpegOf]), which
 * takes about as long as decoding the page on one thread.
 */
internal object PageTables {
    private val rebuilding = Any()

    /**
     * The tables of [page], a whole file; null for one that is no such JPEG and holds none, for a
     * JPEG XL too large to show ([Decoders.MAX_JXL_PIXELS]) and where its JPEG can't be rebuilt.
     * One JPEG is rebuilt at a time in the app, let go of once read. Throws [CancellationException]
     * once [canceled], asked before and after a rebuild, which itself can't be stopped. Blocking.
     */
    fun of(page: ByteArray, canceled: () -> Boolean = { false }): JpegTables? {
        if (!PageProbe.jxlHoldsJpeg(page)) return JpegTables.parse(page)
        val size = Decoders.size(page) ?: return null
        if (size[0].toLong() * size[1] > Decoders.MAX_JXL_PIXELS) return null
        val tables = synchronized(rebuilding) {
            check(canceled)
            Decoders.jpegOf(page)?.let(JpegTables::parse)
        }
        check(canceled)
        return tables
    }

    private fun check(canceled: () -> Boolean) {
        if (canceled()) throw CancellationException("Page tables canceled")
    }
}
