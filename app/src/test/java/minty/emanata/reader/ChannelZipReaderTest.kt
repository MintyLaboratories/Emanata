package minty.emanata.reader

import minty.emanata.net.RemoteChannel
import minty.emanata.net.RemoteInput
import minty.emanata.testing.Waits
import minty.emanata.testing.awaitUntil
import org.apache.commons.compress.archivers.zip.UnrecognizedExtraField
import org.apache.commons.compress.archivers.zip.Zip64Mode
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream
import org.apache.commons.compress.archivers.zip.ZipFile
import org.apache.commons.compress.archivers.zip.ZipShort
import org.apache.commons.compress.utils.SeekableInMemoryByteChannel
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.random.Random

/** A zip on a share, read in place by several threads at once. */
class ChannelZipReaderTest {
    private val heapRoom = RemoteChannel.heapRoom

    /** Read-ahead stops when the heap looks full, which what earlier test classes left behind makes it. */
    @Before
    fun setUp() {
        RemoteChannel.heapRoom = { Long.MAX_VALUE / 2 }
    }

    @After
    fun tearDown() {
        RemoteChannel.heapRoom = heapRoom
    }

    /** [bytes] as a file on a slow share: each read waits a little and answers at most [most] bytes. */
    private class SlowShare(private val bytes: ByteArray, private val most: Int) : RemoteInput {
        override val length: Long = bytes.size.toLong()

        override fun read(position: Long, buffer: ByteArray, offset: Int, count: Int): Int {
            val until = System.nanoTime() + 30_000
            while (System.nanoTime() < until) Thread.onSpinWait()
            if (position >= bytes.size) return -1
            val n = minOf(count, most, (bytes.size - position).toInt())
            System.arraycopy(bytes, position.toInt(), buffer, offset, n)
            return n
        }

        override fun close() {}
    }

    @Test
    fun anEntryIsAtHandAtTheZipsEndAndOnceRead() {
        val random = Random(3)
        val zip = Fixtures.zipBytes(
            "1.jpg" to random.nextBytes(300_000), "ComicInfo.xml" to ByteArray(90) { 'i'.code.toByte() },
            "2.jpg" to random.nextBytes(300_000), "ComicBook.xml" to ByteArray(90) { 'b'.code.toByte() }
        )
        val channel = RemoteChannel(SlowShare(zip, most = zip.size), readAhead = false)
        ChannelZipReader(channel, "UTF-8").use { reader ->
            val (first, info, second, last) = reader.entries
            val opened = channel.fetches
            assertTrue(reader.atHand(last))
            for (e in listOf(first, info, second)) assertFalse(e.path, reader.atHand(e))
            reader.read(last) { it.readBytes() }
            assertEquals("asked for nothing", opened, channel.fetches)
            reader.read(info) { it.readBytes() }
            assertTrue(reader.atHand(info))
            assertEquals(opened + 1, channel.fetches)
        }
    }

    /** Entries named at varied lengths, deflated and stored, of compressible but distinct bytes. */
    private fun book(count: Int): Pair<ByteArray, Map<String, ByteArray>> {
        val random = Random(7)
        val contents = LinkedHashMap<String, ByteArray>()
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for (i in 0 until count) {
                val name = "p".repeat(1 + i % 13) + "/page $i.jpg"
                val data = ByteArray(2_000 + random.nextInt(6_000)) { (random.nextInt(16) + i).toByte() }
                val entry = ZipEntry(name)
                if (i % 5 == 0) {
                    entry.method = ZipEntry.STORED
                    entry.size = data.size.toLong()
                    entry.crc = CRC32().apply { update(data) }.value
                }
                zip.putNextEntry(entry)
                zip.write(data)
                zip.closeEntry()
                contents[name] = data
            }
        }
        return out.toByteArray() to contents
    }

    @Test
    fun entriesReadAtOnceByManyThreadsComeWhole() {
        val (zip, contents) = book(48)
        val threads = 8
        val pool = Executors.newFixedThreadPool(threads)
        try {
            repeat(4) { round ->
                val channel = RemoteChannel(SlowShare(zip, most = 700), minBlock = 512, maxBlock = 2048, maxCached = 4096, readAhead = false)
                ChannelZipReader(channel, "UTF-8").use { reader ->
                    assertEquals(contents.size, reader.entries.size)
                    val start = CountDownLatch(1)
                    val jobs = (0 until threads).map { t ->
                        pool.submit(Callable {
                            start.await()
                            reader.entries.shuffled(Random(round * threads + t)).map { entry ->
                                entry.path to runCatching { reader.read(entry) { it.readBytes() } }
                            }
                        })
                    }
                    start.countDown()
                    for (job in jobs) {
                        for ((path, got) in job.get(Waits.LIVENESS_MS, TimeUnit.MILLISECONDS)) {
                            assertArrayEquals(path, contents.getValue(path), got.getOrElse { throw AssertionError("$path: $it", it) })
                        }
                    }
                }
            }
        } finally {
            pool.shutdownNow()
        }
    }

    /** [book]'s entries with extra fields whose local lengths match the directory's, or are a little or far longer or shorter. */
    private fun bookWithExtras(count: Int): Pair<ByteArray, Map<String, ByteArray>> {
        val random = Random(8)
        val lengths = listOf(4 to 4, 13 to 9, 4 to 300, 3_000 to 9, 1_000 to 4)
        val pages = (0 until count).map { i ->
            val (local, central) = lengths[i % lengths.size]
            val data = ByteArray(2_000 + random.nextInt(6_000)) { (random.nextInt(16) + i).toByte() }
            Page("p".repeat(1 + i % 13) + "/page $i.jpg", data, stored = i % 3 == 0, local = local, central = central)
        }
        return zipOf(pages) to pages.associate { it.name to it.data }
    }

    @Test
    fun entriesReadAtOnceWithRunsComingAheadAndTrimsComeWhole() {
        val (zip, contents) = bookWithExtras(48)
        val threads = 8
        val pool = Executors.newFixedThreadPool(threads)
        val background = Executors.newFixedThreadPool(4)
        val budget = RemoteChannel.aheadBytes
        try {
            repeat(4) { round ->
                // Kept runs far fewer than the entries read at once, so streams keep letting go of each other's.
                val channel = RemoteChannel(SlowShare(zip, most = 700), minBlock = 512, maxBlock = 2048, maxCached = 8192, background = background)
                ChannelZipReader(channel, "UTF-8").use { reader ->
                    val start = CountDownLatch(1)
                    val jobs = (0 until threads).map { t ->
                        pool.submit(Callable {
                            start.await()
                            reader.entries.shuffled(Random(round * threads + t)).mapIndexed { i, entry ->
                                if (t == 0 && i % 5 == 0) RemoteChannel.trim()
                                entry.path to runCatching { reader.read(entry) { it.readBytes() } }
                            }
                        })
                    }
                    start.countDown()
                    for (job in jobs) {
                        for ((path, got) in job.get(Waits.LIVENESS_MS, TimeUnit.MILLISECONDS)) {
                            assertArrayEquals(path, contents.getValue(path), got.getOrElse { throw AssertionError("$path: $it", it) })
                        }
                    }
                }
                // Runs let go while being fetched stay counted until their fills stop.
                awaitUntil("round $round's runs coming ahead to stop") { RemoteChannel.aheadBytes == budget }
            }
        } finally {
            pool.shutdownNow()
            background.shutdownNow()
        }
    }

    /**
     * [bytes] on a share: once [armed], the first read inside each of [meet]'s ranges waits
     * until one has begun inside each, so reads that take turns never get past it.
     */
    private class MeetingShare(private val bytes: ByteArray, private val meet: List<LongRange>) : RemoteInput {
        override val length: Long = bytes.size.toLong()
        val begun = CountDownLatch(meet.size)
        private val seen = ConcurrentHashMap.newKeySet<Int>()

        @Volatile
        var armed = false

        override fun read(position: Long, buffer: ByteArray, offset: Int, count: Int): Int {
            if (armed) {
                val i = meet.indexOfFirst { position in it }
                if (i >= 0 && seen.add(i)) {
                    begun.countDown()
                    if (!begun.await(Waits.LIVENESS_MS, TimeUnit.MILLISECONDS)) throw AssertionError("Read alone at $position")
                }
            }
            if (position >= bytes.size) return -1
            val n = minOf(count, (bytes.size - position).toInt())
            System.arraycopy(bytes, position.toInt(), buffer, offset, n)
            return n
        }

        override fun close() {}
    }

    /** Each entry's bytes in [zip], local header to data end, by name. */
    private fun places(zip: ByteArray): Map<String, LongRange> =
        ZipFile.builder().setSeekableByteChannel(SeekableInMemoryByteChannel(zip)).get().use { z ->
            z.entries.asSequence().associate { it.name to (it.localHeaderOffset until it.dataOffset + it.compressedSize) }
        }

    @Test
    fun aStoredAndADeflatedEntryReadAtOnceFetchAtTheSameTime() {
        val random = Random(3)
        val stored = ByteArray(200_000) { random.nextInt().toByte() }
        // Barely compressible, so its data reaches well past the run the directory's read keeps.
        val deflated = ByteArray(300_000) { random.nextInt(200).toByte() }
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            fun putStored(name: String, data: ByteArray) {
                zip.putNextEntry(ZipEntry(name).apply {
                    method = ZipEntry.STORED
                    size = data.size.toLong()
                    crc = CRC32().apply { update(data) }.value
                })
                zip.write(data)
            }
            // Fillers keep both entries out of the runs fetched for the file's ends.
            putStored("first.jpg", ByteArray(RemoteChannel.MIN_BLOCK_BYTES * 2) { 1 })
            putStored("a.jpg", stored)
            zip.putNextEntry(ZipEntry("b.jpg"))
            zip.write(deflated)
            putStored("last.jpg", ByteArray(RemoteChannel.MIN_BLOCK_BYTES * 2) { 2 })
            zip.closeEntry()
        }
        val bytes = out.toByteArray()
        val at = places(bytes)
        val ends = RemoteChannel.MIN_BLOCK_BYTES.toLong()
        for (name in listOf("a.jpg", "b.jpg")) {
            assertTrue(name, at.getValue(name).first >= ends && at.getValue(name).last < bytes.size - 2 * ends)
        }
        val share = MeetingShare(bytes, listOf(at.getValue("a.jpg"), at.getValue("b.jpg")))
        val pool = Executors.newFixedThreadPool(2)
        try {
            ChannelZipReader(RemoteChannel(share, readAhead = false), "UTF-8").use { reader ->
                share.armed = true
                val start = CountDownLatch(1)
                val jobs = listOf("a.jpg", "b.jpg").map { name ->
                    pool.submit(Callable {
                        start.await()
                        reader.read(reader.entries.first { it.path == name }) { it.readBytes() }
                    })
                }
                start.countDown()
                assertArrayEquals(stored, jobs[0].get(Waits.LIVENESS_MS, TimeUnit.MILLISECONDS))
                assertArrayEquals(deflated, jobs[1].get(Waits.LIVENESS_MS, TimeUnit.MILLISECONDS))
                assertEquals(0, share.begun.count)
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun entriesWhoseLocalExtraFieldDiffersFromTheDirectorysComeWhole() {
        val pages = (0 until 4).map { i -> "page $i.jpg" to ByteArray(20_000 + i * 3_000) { (it % (31 + i)).toByte() } }
        val sink = SeekableInMemoryByteChannel()
        ZipArchiveOutputStream(sink).use { zip ->
            zip.setUseZip64(Zip64Mode.Always)
            for ((i, page) in pages.withIndex()) {
                val entry = ZipArchiveEntry(page.first)
                entry.method = if (i % 2 == 0) ZipEntry.STORED else ZipEntry.DEFLATED
                zip.putArchiveEntry(entry)
                zip.write(page.second)
                zip.closeArchiveEntry()
            }
        }
        val bytes = sink.array().copyOf(sink.size().toInt())
        ZipFile.builder().setSeekableByteChannel(SeekableInMemoryByteChannel(bytes)).get().use { z ->
            for (e in z.entries) {
                val at = e.localHeaderOffset.toInt()
                val local = (bytes[at + 28].toInt() and 0xFF) or ((bytes[at + 29].toInt() and 0xFF) shl 8)
                assertNotEquals(e.name, e.centralDirectoryExtra.size, local)
            }
        }
        ChannelZipReader(RemoteChannel(SlowShare(bytes, most = 4096), readAhead = false), "UTF-8").use { reader ->
            for ((name, data) in pages) assertArrayEquals(name, data, reader.read(reader.entries.first { it.path == name }) { it.readBytes() })
        }
    }

    /** A page whose extra field is [local] bytes long in its local header and [central] in the directory, both at least 4. */
    private class Page(val name: String, val data: ByteArray, val stored: Boolean, val local: Int, val central: Int)

    /** [pages] in a zip, each with an extra field of its own lengths, after [before] stored bytes and before [after]. */
    private fun zipOf(pages: List<Page>, before: Int = 0, after: Int = 0): ByteArray {
        val sink = SeekableInMemoryByteChannel()
        ZipArchiveOutputStream(sink).use { zip ->
            // No Zip64 field held open in local headers: each extra field is only the page's own.
            zip.setUseZip64(Zip64Mode.Never)
            fun filler(name: String, size: Int) {
                if (size == 0) return
                zip.putArchiveEntry(ZipArchiveEntry(name).apply { method = ZipEntry.STORED })
                zip.write(ByteArray(size) { 1 })
                zip.closeArchiveEntry()
            }
            filler("before.jpg", before)
            for (page in pages) {
                val entry = ZipArchiveEntry(page.name)
                entry.method = if (page.stored) ZipEntry.STORED else ZipEntry.DEFLATED
                // An ID no reader parses, so the directory's extra field reads back as written.
                entry.addExtraField(UnrecognizedExtraField().apply {
                    headerId = ZipShort(0x7777)
                    setLocalFileDataData(ByteArray(page.local - 4) { 3 })
                    setCentralDirectoryData(ByteArray(page.central - 4) { 4 })
                })
                zip.putArchiveEntry(entry)
                zip.write(page.data)
                zip.closeArchiveEntry()
            }
            filler("after.jpg", after)
        }
        return sink.array().copyOf(sink.size().toInt())
    }

    @Test
    fun entriesWhoseLocalExtraFieldIsALittleLongerOrShorterComeInOneFetchAndFarLongerInTwo() {
        val random = Random(9)
        // Info-ZIP's timestamps: 13 bytes in the local header, 9 in the directory.
        val pages = listOf(
            Page("a.jpg", ByteArray(30_000) { random.nextInt().toByte() }, stored = true, local = 13, central = 9),
            Page("b.jpg", ByteArray(40_000) { random.nextInt(150).toByte() }, stored = false, local = 13, central = 9),
            Page("c.jpg", ByteArray(25_000) { random.nextInt().toByte() }, stored = true, local = 4, central = 300),
            Page("d.jpg", ByteArray(35_000) { random.nextInt(150).toByte() }, stored = false, local = 4, central = 300),
            Page("e.jpg", ByteArray(20_000) { random.nextInt().toByte() }, stored = true, local = 3_000, central = 9),
            Page("f.jpg", ByteArray(28_000) { random.nextInt(150).toByte() }, stored = false, local = 3_000, central = 9),
            // Longer by exactly the slack the first fetch allows, and by one byte more.
            Page("g.jpg", ByteArray(22_000) { random.nextInt().toByte() }, stored = true, local = 9 + SLACK, central = 9),
            Page("h.jpg", ByteArray(26_000) { random.nextInt(150).toByte() }, stored = false, local = 10 + SLACK, central = 9),
        )
        // Fillers keep the pages out of the runs fetched for the file's ends.
        val ends = RemoteChannel.MIN_BLOCK_BYTES * 2
        val bytes = zipOf(pages, before = ends, after = ends)
        ZipFile.builder().setSeekableByteChannel(SeekableInMemoryByteChannel(bytes)).get().use { z ->
            for (page in pages) {
                val e = z.getEntry(page.name)
                val at = e.localHeaderOffset.toInt()
                assertEquals(page.name, page.local, (bytes[at + 28].toInt() and 0xFF) or ((bytes[at + 29].toInt() and 0xFF) shl 8))
                assertEquals(page.name, page.central, e.centralDirectoryExtra.size)
            }
        }
        val channel = RemoteChannel(SlowShare(bytes, most = 1 shl 20), readAhead = false)
        ChannelZipReader(channel, "UTF-8").use { reader ->
            // Read last to first, so no page starts inside the run its neighbor kept.
            for (page in pages.reversed()) {
                val before = channel.fetches
                assertArrayEquals(page.name, page.data, reader.read(reader.entries.first { it.path == page.name }) { it.readBytes() })
                assertEquals(page.name, if (page.local - page.central > SLACK) 2 else 1, channel.fetches - before)
            }
        }
    }

    @Test
    fun pagesTurnedOneAfterAnotherAskOnceEach() {
        val random = Random(12)
        // Info-ZIP's extra fields, pages stored and deflated, as a book made with zip -r.
        val pages = (0 until 16).map { i ->
            val data = if (i % 2 == 0) ByteArray(300_000) { random.nextInt().toByte() } else ByteArray(400_000) { random.nextInt(150).toByte() }
            Page("page $i.jpg", data, stored = i % 2 == 0, local = 13, central = 9)
        }
        val bytes = zipOf(pages)
        val channel = RemoteChannel(SlowShare(bytes, most = 1 shl 20), background = { it.run() })
        ChannelZipReader(channel, "UTF-8").use { reader ->
            val opened = channel.fetches
            for (page in pages) {
                val before = channel.fetches
                assertArrayEquals(page.name, page.data, reader.read(reader.entries.first { it.path == page.name }) { it.readBytes() })
                assertEquals(page.name, 1, channel.fetches - before)
            }
            assertEquals(16, channel.fetches - opened)
            // Each page after the first starts in the bytes its stream before reached past its end: its rest comes as a run ahead.
            assertEquals(15, channel.aheads)
        }
    }

    @Test
    fun anEntryLongerThanARunWhoseDataStartsInTheFirstStreamAsksForNoByteTwice() {
        val random = Random(10)
        // Local extra fields shorter than the directory's, or longer by exactly the slack: the data starts inside the first stream.
        val pages = listOf(
            Page("a.jpg", ByteArray(20_000) { random.nextInt().toByte() }, stored = true, local = 4, central = 300),
            Page("b.jpg", ByteArray(24_000) { random.nextInt(150).toByte() }, stored = false, local = 4, central = 300),
            Page("c.jpg", ByteArray(22_000) { random.nextInt().toByte() }, stored = true, local = 300 + SLACK, central = 300),
        )
        // Fillers keep the pages out of the runs fetched for the file's ends.
        val ends = RemoteChannel.MIN_BLOCK_BYTES * 2
        val bytes = zipOf(pages, before = ends, after = ends)
        val asked = IntArray(bytes.size)
        val input = object : RemoteInput {
            override val length: Long = bytes.size.toLong()

            override fun read(position: Long, buffer: ByteArray, offset: Int, count: Int): Int {
                if (position >= bytes.size) return -1
                val n = minOf(count, bytes.size - position.toInt())
                for (i in position.toInt() until position.toInt() + n) asked[i]++
                System.arraycopy(bytes, position.toInt(), buffer, offset, n)
                return n
            }

            override fun close() {}
        }
        // Runs shorter than each entry, the next fetched ahead at once: one fetched ahead and let go would be asked for again.
        val channel = RemoteChannel(input, maxBlock = 4096, background = { it.run() })
        ChannelZipReader(channel, "UTF-8").use { reader ->
            for (page in pages) {
                asked.fill(0)
                assertArrayEquals(page.name, page.data, reader.read(reader.entries.first { it.path == page.name }) { it.readBytes() })
                val twice = asked.indices.filter { asked[it] > 1 }
                assertTrue("${page.name}: ${twice.size} bytes asked for twice, the first at ${twice.firstOrNull()}", twice.isEmpty())
                assertTrue(page.name, channel.aheads > 0)
            }
        }
    }

    private companion object {
        /** ChannelZipReader's LOCAL_SLACK_BYTES: how much longer a local name and extra field may be and still come in the first fetch. */
        const val SLACK = 1024
    }
}
