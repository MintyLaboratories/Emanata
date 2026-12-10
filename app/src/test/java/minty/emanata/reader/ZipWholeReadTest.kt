package minty.emanata.reader

import org.apache.commons.compress.archivers.zip.Zip64Mode
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.random.Random

/** Stored zip entries are read whole at their place in the file, the same bytes a stream gives. */
class ZipWholeReadTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun bytes(n: Int, seed: Int) = Random(seed).nextBytes(n)

    /** A zip of [entries], each stored, or deflated where [deflated] says. */
    private fun zip(name: String, entries: List<Pair<String, ByteArray>>, deflated: (String) -> Boolean = { false }): File {
        val file = File(tmp.root, name)
        ZipOutputStream(file.outputStream()).use { out ->
            for ((path, content) in entries) {
                val e = ZipEntry(path)
                if (!deflated(path)) {
                    e.method = ZipEntry.STORED
                    e.size = content.size.toLong()
                    e.compressedSize = content.size.toLong()
                    e.crc = CRC32().apply { update(content) }.value
                }
                out.putNextEntry(e)
                out.write(content)
                out.closeEntry()
            }
        }
        return file
    }

    @Test
    fun aStoredEntryReadWholeIsWhatItsStreamGives() {
        val pages = listOf("01.jpg" to bytes(300_000, 1), "dir/02.png" to bytes(5, 2), "03.webp" to ByteArray(0))
        ZipReader(zip("book.cbz", pages), "UTF-8").use { r ->
            for ((i, e) in r.entries.withIndex()) {
                val whole = r.readWhole(e)
                assertNotNull(e.path, whole)
                assertArrayEquals(e.path, pages[i].second, whole)
                assertArrayEquals(e.path, r.read(e) { it.readBytes() }, whole)
            }
        }
    }

    @Test
    fun anEntryRunningPastTheFileEndFailsBeforeAllocating() {
        val pages = listOf("01.jpg" to bytes(1000, 8), "02.jpg" to bytes(1000, 9))
        val file = zip("book.cbz", pages)
        ZipReader(file, "UTF-8").use { r ->
            // The file cut inside the second entry, the directory read before.
            RandomAccessFile(file, "rw").use { it.setLength(1500) }
            assertArrayEquals(pages[0].second, r.readWhole(r.entries[0]))
            val failed = runCatching { r.readWhole(r.entries[1]) }.exceptionOrNull()
            assertTrue(failed is IOException)
        }
    }

    @Test
    fun aDeflatedEntryIsStreamed() {
        val pages = listOf("01.jpg" to bytes(1000, 3), "02.txt" to "text ".repeat(200).toByteArray())
        ZipReader(zip("book.cbz", pages, deflated = { it.endsWith(".txt") }), "UTF-8").use { r ->
            assertNotNull(r.readWhole(r.entries[0]))
            assertNull(r.readWhole(r.entries[1]))
        }
    }

    @Test
    fun manyThreadsReadEntriesWholeAtOnce() {
        val pages = (1..12).map { "%02d.jpg".format(it) to bytes(200_000 + it, it) }
        ZipReader(zip("book.cbz", pages), "UTF-8").use { r ->
            val pool = Executors.newFixedThreadPool(6)
            try {
                val reads = (0 until 60).map { n -> pool.submit<Pair<Int, ByteArray?>> { (n % 12) to r.readWhole(r.entries[n % 12]) } }
                for (f in reads) {
                    val (i, got) = f.get()
                    assertArrayEquals(pages[i].second, got)
                }
            } finally {
                pool.shutdown()
            }
        }
    }

    @Test
    fun theDirectoryTellsWhereEachEntryIsWithZip64Too() {
        val pages = listOf("a.jpg" to bytes(1234, 4), "b.jpg" to bytes(77, 5))
        val file = File(tmp.root, "z64.cbz")
        ZipArchiveOutputStream(file).use { out ->
            out.setUseZip64(Zip64Mode.Always)
            for ((path, content) in pages) {
                val e = ZipArchiveEntry(path)
                e.method = ZipEntry.STORED
                e.size = content.size.toLong()
                e.crc = CRC32().apply { update(content) }.value
                out.putArchiveEntry(e)
                out.write(content)
                out.closeArchiveEntry()
            }
        }
        val listed = RandomAccessFile(file, "r").use { ZipNames.entries(it.channel) }
        assertEquals(listOf(1234L, 77L), listed.map { it.size })
        assertEquals(listOf(1234L, 77L), listed.map { it.compressedSize })
        assertEquals(0L, listed[0].offset)
        assertEquals(listOf(0, 0), listed.map { it.method })
        // ZipReader opens it as the format asks: JDK 25's ZipFile refuses a ZIP64 field holding a disk number the header does not mark.
        val trimmed = File(tmp.root, "z64-trimmed.cbz").apply { writeBytes(trimmedZip64(file.readBytes())) }
        val stillListed = RandomAccessFile(trimmed, "r").use { ZipNames.entries(it.channel) }
        assertEquals(listed.map { Triple(it.size, it.compressedSize, it.offset) }, stillListed.map { Triple(it.size, it.compressedSize, it.offset) })
        ZipReader(trimmed, "UTF-8").use { r -> assertArrayEquals(pages[1].second, r.readWhole(r.entries[1])) }
    }

    /**
     * [zip] (no comment, ZIP64 end records, every central record marking its sizes and offset
     * with sentinels, as Commons Compress's Zip64Mode.Always writes them) with each central
     * record's ZIP64 field holding only those three values, as the format asks; Zip64Mode.Always
     * also adds the disk number. The end records follow the shorter directory.
     */
    private fun trimmedZip64(zip: ByteArray): ByteArray {
        val b = ByteBuffer.wrap(zip).order(ByteOrder.LITTLE_ENDIAN)
        val locator = zip.size - 22 - 20
        assertEquals(0x07064b50, b.getInt(locator))
        val record = b.getLong(locator + 8).toInt()
        assertEquals(locator - 56, record)
        val count = b.getLong(record + 32).toInt()
        val dirAt = b.getLong(record + 48).toInt()
        assertEquals(record.toLong(), dirAt + b.getLong(record + 40))
        val dir = ByteArrayOutputStream()
        var p = dirAt
        repeat(count) {
            val name = b.getShort(p + 28).toInt() and 0xFFFF
            val extra = b.getShort(p + 30).toInt() and 0xFFFF
            val comment = b.getShort(p + 32).toInt() and 0xFFFF
            val sentinels = listOf(b.getInt(p + 24), b.getInt(p + 20), b.getInt(p + 42)).count { it == -1 }
            // The trim keeps the field's first values: right only when the marked ones lead it, as all three do.
            assertEquals(3, sentinels)
            val disk = if (b.getShort(p + 34).toInt() == -1) 4 else 0
            val fields = ByteBuffer.allocate(extra).order(ByteOrder.LITTLE_ENDIAN)
            var at = p + 46 + name
            while (at < p + 46 + name + extra) {
                val id = b.getShort(at).toInt() and 0xFFFF
                val size = b.getShort(at + 2).toInt() and 0xFFFF
                val keep = if (id == 1) minOf(size, sentinels * 8 + disk) else size
                fields.putShort(id.toShort()).putShort(keep.toShort()).put(zip, at + 4, keep)
                at += 4 + size
            }
            val header = zip.copyOfRange(p, p + 46 + name)
            ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN).putShort(30, fields.position().toShort())
            dir.write(header)
            dir.write(fields.array(), 0, fields.position())
            dir.write(zip, p + 46 + name + extra, comment)
            p += 46 + name + extra + comment
        }
        val ends = zip.copyOfRange(record, zip.size)
        val e = ByteBuffer.wrap(ends).order(ByteOrder.LITTLE_ENDIAN)
        e.putLong(40, dir.size().toLong())
        e.putLong(56 + 8, (dirAt + dir.size()).toLong())
        if (e.getInt(76 + 12) != -1) e.putInt(76 + 12, dir.size())
        return zip.copyOfRange(0, dirAt) + dir.toByteArray() + ends
    }

    @Test
    fun aKnownSizeIsReadIntoOneArrayAndALongerStreamStillWhole() {
        val data = bytes(100_000, 6)
        assertArrayEquals(data, BitmapUtils.readCapped(ByteArrayInputStream(data), data.size.toLong()))
        assertArrayEquals(data, BitmapUtils.readCapped(ByteArrayInputStream(data), 40_000))
        assertArrayEquals(data, BitmapUtils.readCapped(ByteArrayInputStream(data), 150_000))
        assertArrayEquals(data, BitmapUtils.readCapped(ByteArrayInputStream(data)))
        // Past the bytes allocated up front, the array grows as bytes arrive.
        assertArrayEquals(data, BitmapUtils.readCapped(ByteArrayInputStream(data), data.size.toLong(), upfront = 7_000))
        assertArrayEquals(data, BitmapUtils.readCapped(ByteArrayInputStream(data), 150_000, upfront = 7_000))
    }

    @Test
    fun aSizeLargerThanTheEntryAllocatesOnlyAsItsBytesArrive() {
        val data = bytes(10_000, 7)
        var largest = 0
        val input = object : InputStream() {
            val inner = ByteArrayInputStream(data)
            override fun read(): Int = inner.read()
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                largest = maxOf(largest, b.size)
                return inner.read(b, off, len)
            }
        }
        assertArrayEquals(data, BitmapUtils.readCapped(input, 90L * 1024 * 1024, upfront = 4_096))
        // Doubled from 4 KB until the bytes ran out: never the 90 MB declared.
        assertEquals(16_384, largest)
    }
}
