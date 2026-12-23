package minty.emanata.compact

import minty.emanata.reader.Seams
import minty.emanata.reader.SpreadSeams
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger

/** The sides of a book's pages kept in files under [dir], off the heap, until the next book ([clear]). Safe to keep from several threads. */
class SidesFiles(private val dir: File) {
    private val kept = AtomicInteger()

    /** Keeps [sides] and gives what reads them back: null for none, or once their file is gone. */
    fun keep(sides: SpreadSeams.Sides?): () -> SpreadSeams.Sides? {
        if (sides == null) return { null }
        dir.mkdirs()
        val file = File(dir, "${kept.incrementAndGet()}")
        file.writeBytes(encode(sides))
        return { runCatching { decode(file.readBytes()) }.getOrNull() }
    }

    /** Deletes all kept so far. */
    fun clear() {
        dir.deleteRecursively()
    }

    companion object {
        /** Red, green and blue at each point of a band ([SpreadSeams.Edge]). */
        private const val BAND_FLOATS = Seams.LENGTH * 3

        /** The bands of the left, then the right side, each side's count of them first. */
        fun encode(sides: SpreadSeams.Sides): ByteArray {
            val edges = listOf(sides.left, sides.right)
            val out = ByteBuffer.allocate(edges.sumOf { 4 + it.bands.size * BAND_FLOATS * 4 })
            for (edge in edges) {
                out.putInt(edge.bands.size)
                for (band in edge.bands) band.forEach(out::putFloat)
            }
            return out.array()
        }

        /** The sides [encode] made [bytes] of; throws on any others. */
        fun decode(bytes: ByteArray): SpreadSeams.Sides {
            val data = ByteBuffer.wrap(bytes)
            fun edge() = SpreadSeams.Edge(List(data.getInt()) { FloatArray(BAND_FLOATS) { data.getFloat() } })
            return SpreadSeams.Sides(edge(), edge())
        }
    }
}
