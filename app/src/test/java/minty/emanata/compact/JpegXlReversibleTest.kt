package minty.emanata.compact

import minty.emanata.reader.ArchiveReader
import minty.emanata.testing.FakeImages
import minty.emanata.testing.FakeJxl
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Compact turns a `.jpg` page into `.jxl` only when the JPEG XL rebuilds it byte for byte;
 * a JPEG libjxl refuses (CMYK, arithmetic coding, 4:1:1, no end marker: libjxl 0.12.0 on
 * synthetic files) or rebuilds otherwise stays the same JPEG under its own name, and Make
 * compatible gives back every transcoded page byte for byte.
 */
class JpegXlReversibleTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /** libjxl as faked, refusing JPEGs whose fourth byte is [REFUSED] and rebuilding those with [OFF] one byte off. */
    private class Picky(private val inner: FakeJxl = FakeJxl()) : JxlCodec by inner {
        override fun transcode(jpeg: ByteArray, effort: Int): ByteArray? = if (jpeg[3] == REFUSED) null else inner.transcode(jpeg, effort)

        override fun reconstruct(jxl: ByteArray): ByteArray? = inner.reconstruct(jxl)?.also { if (it[3] == OFF) it[it.size - 1] = (it[it.size - 1] + 1).toByte() }
    }

    /** A JPEG as far as its first bytes tell, [marker] its first segment's, that deflates well. */
    private fun jpeg(marker: Byte, n: Int) = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), marker) + ByteArray(4000) { ((it + n) % 50).toByte() }

    private fun zip(name: String, entries: List<Pair<String, ByteArray>>): File {
        val file = File(tmp.root, name)
        ZipOutputStream(file.outputStream()).use { zip ->
            for ((path, data) in entries) {
                zip.putNextEntry(
                    ZipEntry(path).apply {
                        method = ZipEntry.STORED
                        size = data.size.toLong()
                        crc = CRC32().apply { update(data) }.value
                    }
                )
                zip.write(data)
                zip.closeEntry()
            }
        }
        return file
    }

    private fun entries(file: File): List<Pair<String, ByteArray>> = ZipFile(file).use { z -> z.entries().toList().map { it.name to z.getInputStream(it).readBytes() } }

    private val alive = object : Compactor.Progress {
        override val alive = true

        override fun report(done: Long, total: Long) = Unit
    }

    private fun rebuild(book: File, convert: (ByteArray) -> PageWork.Made?, suffix: String): File {
        val request = Compactor.Request(book, convert, inPlace = false, suffix = suffix, smallerOnly = false)
        return (Compactor(tmp.newFolder(), 2).run(request, { ArchiveReader.open(book, "UTF-8")!! }, alive) as Compactor.Result.Rebuilt).file
    }

    @Test
    fun onlyAJpegThatRebuildsExactlyBecomesJpegXlAndComesBackByteForByte() {
        val work = PageWork(Picky(), FakeImages())
        val pages = listOf("1.jpg" to jpeg(APP0, 1), "2.jpg" to jpeg(REFUSED, 2), "3.jpg" to jpeg(OFF, 3), "4.jpg" to jpeg(APP0, 4))
        val compacted = rebuild(zip("Book.cbz", pages), work::compact, "compacted")
        val out = entries(compacted)
        assertEquals(listOf("1.jxl", "2.jpg", "3.jpg", "4.jxl"), out.map { it.first })
        assertArrayEquals(pages[1].second, out[1].second)
        assertArrayEquals(pages[2].second, out[2].second)
        val back = entries(rebuild(compacted, work::compatible, "compatible"))
        assertEquals(pages.map { it.first }, back.map { it.first })
        for (i in pages.indices) assertArrayEquals(pages[i].first, pages[i].second, back[i].second)
    }

    private companion object {
        const val APP0 = 0xE0.toByte()

        /** Stands for a JPEG libjxl refuses to transcode. */
        const val REFUSED = 0xEE.toByte()

        /** Stands for a JPEG libjxl transcodes but rebuilds otherwise. */
        const val OFF = 0xE1.toByte()
    }
}
