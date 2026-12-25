package minty.emanata.net

import minty.emanata.reader.ChannelZipReader
import minty.emanata.reader.Fixtures
import minty.emanata.reader.RarReader
import minty.emanata.reader.TarReader
import minty.emanata.testing.Waits
import minty.emanata.testing.awaitUntil
import org.apache.commons.compress.archivers.zip.ZipFile
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random

class RemoteChannelTest {

    /** [bytes] as an open file on a share, recording each read's position and length. */
    private class Bytes(private val bytes: ByteArray) : RemoteInput {
        val asked = ArrayList<Pair<Long, Int>>()
        val reads get() = asked.size
        override val length: Long = bytes.size.toLong()

        override fun read(position: Long, buffer: ByteArray, offset: Int, count: Int): Int {
            asked += position to count
            if (position >= bytes.size) return -1
            val n = minOf(count.toLong(), bytes.size - position).toInt()
            System.arraycopy(bytes, position.toInt(), buffer, offset, n)
            return n
        }

        override fun close() {}
    }

    /** Runs background work at once, on the caller's thread. */
    private val now = Executor { it.run() }

    private val data = ByteArray(10_000) { (it * 7).toByte() }

    @Test
    fun smallReadsInARowFetchGrowingRuns() {
        val input = Bytes(data)
        val channel = RemoteChannel(input, minBlock = 1024, maxBlock = 4096)
        val out = ByteArrayOutputStream()
        val piece = ByteArray(100)
        while (true) {
            val n = channel.read(piece, 0, piece.size)
            if (n < 0) break
            out.write(piece, 0, n)
        }
        assertArrayEquals(data, out.toByteArray())
        assertEquals(listOf(0L to 1024, 1024L to 2048, 3072L to 4096, 7168L to 2832), input.asked)
        assertEquals(10_000, channel.size())
    }

    @Test
    fun aSeekFetchesASmallRunAndKeptRunsAreReused() {
        val input = Bytes(data)
        val channel = RemoteChannel(input, minBlock = 1024, maxBlock = 4096)
        channel.read(ByteBuffer.allocate(10))
        channel.position(5000)
        channel.read(ByteBuffer.allocate(10))
        channel.position(600)
        assertEquals(100, channel.read(ByteBuffer.allocate(100)))
        // Following on from the last run fetched grows the next one.
        channel.position(5120)
        channel.read(ByteBuffer.allocate(10))
        assertEquals(listOf(0L to 1024, 4096L to 1024, 5120L to 2048), input.asked)
        // A large read fetches what it asks for in one run.
        channel.position(8000)
        val tail = ByteBuffer.allocate(2000)
        assertEquals(2000, channel.read(tail))
        assertArrayEquals(data.copyOfRange(8000, 10_000), tail.array())
        assertEquals(7168L to 2832, input.asked.last())
        assertEquals(-1, channel.read(ByteBuffer.allocate(1)))
    }

    @Test
    fun readsGoingOnFromAnUnalignedRunKeepGrowing() {
        val input = Bytes(data)
        val channel = RemoteChannel(input, minBlock = 1024, maxBlock = 4096)
        channel.position(100)
        channel.read(ByteBuffer.allocate(1500))
        val piece = ByteBuffer.allocate(500)
        while (channel.read(piece.apply { clear() }) > 0) Unit
        assertEquals(listOf(0L to 1600, 1600L to 2048, 3648L to 4096, 7744L to 2256), input.asked)
    }

    @Test
    fun onlyTheMostRecentRunsAreKept() {
        val input = Bytes(data)
        val channel = RemoteChannel(input, minBlock = 1000, maxBlock = 1000, maxCached = 2000)
        for (at in listOf(0L, 3000L, 6000L, 0L)) {
            channel.position(at)
            channel.read(ByteBuffer.allocate(10))
        }
        assertEquals(4, channel.fetches)
    }

    /** [bytes] as a file on a share, holding weakly each array a read fills: [alive] counts those still reachable. */
    private class Watched(private val bytes: ByteArray) : RemoteInput {
        private val filled = ArrayList<java.lang.ref.WeakReference<ByteArray>>()
        override val length: Long = bytes.size.toLong()

        override fun read(position: Long, buffer: ByteArray, offset: Int, count: Int): Int {
            synchronized(filled) { if (filled.none { it.get() === buffer }) filled += java.lang.ref.WeakReference(buffer) }
            if (position >= bytes.size) return -1
            val n = minOf(count.toLong(), bytes.size - position).toInt()
            System.arraycopy(bytes, position.toInt(), buffer, offset, n)
            return n
        }

        /** Arrays filled so far. */
        val made: Int get() = synchronized(filled) { filled.size }

        /** Arrays filled that are still reachable, once a garbage collection has run. */
        fun alive(): Int {
            System.gc()
            return synchronized(filled) { filled.count { it.get() != null } }
        }

        override fun close() {}
    }

    /** [input]'s live arrays once at most [most], or after a few collections, however many then. */
    private fun aliveAfterCollection(input: Watched, most: Int): Int {
        var alive = input.alive()
        repeat(20) {
            if (alive <= most) return alive
            Thread.sleep(10)
            alive = input.alive()
        }
        return alive
    }

    @Test
    fun aLongReadKeepsAliveOnlyTheRunsKeptAndReadsBackRight() {
        val big = ByteArray(200_000) { (it * 31 + it / 977).toByte() }
        val input = Watched(big)
        val channel = RemoteChannel(input, minBlock = 1024, maxBlock = 4096, maxCached = 8192, background = now)
        val out = ByteArrayOutputStream()
        val piece = ByteArray(700)
        while (true) {
            val n = channel.read(piece, 0, piece.size)
            if (n < 0) break
            out.write(piece, 0, n)
        }
        assertArrayEquals(big, out.toByteArray())
        // Streams through the same channel, each holding its run and one coming ahead while open.
        for (at in listOf(0, 60_000, 120_000)) {
            assertArrayEquals(big.copyOfRange(at, at + 50_000), channel.streamAt(at.toLong(), 50_000).use { it.readBytes() })
        }
        // About 50 runs of 4 KB read by the channel and 39 by the streams, each its own array.
        assertTrue("${input.made} arrays", input.made > 80)
        // Kept: 8 KB of 4 KB runs. Every other array is the collector's: nothing holds runs let go.
        val alive = aliveAfterCollection(input, most = 2)
        assertTrue("$alive arrays alive", alive <= 2)

        // Reads back anywhere still get the file's bytes.
        val buffer = ByteArray(3000)
        for (at in listOf(150_000L, 3L, 199_000L, 150_500L, 77_777L, 150_000L)) {
            channel.position(at)
            val n = channel.read(buffer, 0, buffer.size)
            assertArrayEquals("at $at", big.copyOfRange(at.toInt(), at.toInt() + n), buffer.copyOf(n))
        }
        channel.close()
        assertEquals("arrays alive once closed", 0, aliveAfterCollection(input, most = 0))
    }

    /** Bytes [read] allocates on this thread. */
    private fun allocatedBy(read: () -> Unit): Long {
        val threads = java.lang.management.ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val id = Thread.currentThread().id
        val before = threads.getThreadAllocatedBytes(id)
        read()
        return threads.getThreadAllocatedBytes(id) - before
    }

    @Test
    fun readersShareKeptRunsWithoutCopying() {
        val big = Random(3).let { r -> ByteArray(3 shl 20) { r.nextInt().toByte() } }
        val page = 1 shl 20
        /** Reads [page] bytes at [at] kept by [channel], through it and through a stream, in pieces into one buffer. */
        fun readKept(channel: RemoteChannel, at: Int) {
            val piece = ByteArray(8192)
            val dst = ByteBuffer.wrap(piece)
            channel.position(at.toLong())
            var left = page
            while (left > 0) left -= channel.read(dst.apply { clear().limit(minOf(left, piece.size)) })
            channel.streamAt(at.toLong(), page.toLong()).use { s -> while (s.read(piece, 0, piece.size) >= 0) Unit }
        }
        // Once to load the classes on the read path, then measured.
        for (warm in listOf(true, false)) {
            val input = Bytes(big)
            val channel = RemoteChannel(input, minBlock = 1024, maxBlock = 64 * 1024, background = now)
            // A run seeded, and those a stream fetched: all kept.
            channel.seed(0, big.copyOf(page))
            channel.streamAt(2L * page, page.toLong()).use { it.readBytes() }
            val reads = input.reads
            val allocated = allocatedBy {
                readKept(channel, 0)
                readKept(channel, 2 * page)
            }
            assertEquals("asked nothing", reads, input.reads)
            if (!warm) assertTrue("$allocated bytes allocated reading 4 MB kept", allocated < 64 * 1024)
            channel.close()
        }
    }

    @Test
    fun aZipReadsInPlaceFetchingOnlyWhatItNeeds() {
        val big = ByteArray(3 shl 20) { (it % 251).toByte() }
        val zip = Fixtures.zipBytes(Fixtures.entry("a.png", big), Fixtures.entry("b.png"), Fixtures.entry("ComicInfo.xml"))
        val input = Bytes(zip)
        ZipFile.builder().setSeekableByteChannel(RemoteChannel(input)).setIgnoreLocalFileHeader(true).get().use { file ->
            val names = file.entries.toList().map { it.name }
            assertEquals(listOf("a.png", "b.png", "ComicInfo.xml"), names)
            val b = file.getInputStream(file.getEntry("b.png")).use { it.readBytes() }
            assertArrayEquals("b.png".toByteArray(), b)
        }
        // The large page was never read: listing and one small page take a few blocks.
        assertTrue("read ${input.reads} times", input.reads <= 4)
    }

    private val heapRoom = RemoteChannel.heapRoom
    private val heapMax = RemoteChannel.heapMax

    @After
    fun spendThrift() {
        RemoteChannel.thrifty = false
        Metered.probe = { Metered.Link(connected = true, notMetered = true, activeMetered = false) }
        Metered.forget()
        NetPolicy.rules = NetRules()
        Remotes.serve(emptyList()) { throw AssertionError("no shares") }
        RemoteChannel.heapRoom = heapRoom
        RemoteChannel.heapMax = heapMax
        RemoteChannel.beforeAheadArray = {}
        RemoteChannel.afterFillSet = {}
    }

    @Test
    fun nothingComesAheadWhenTheHeapIsShort() {
        RemoteChannel.heapMax = { 400_000 }
        RemoteChannel.heapRoom = { 100_000 + 16_384 - 1 }
        val big = ByteArray(100_000) { (it * 5).toByte() }
        val channel = RemoteChannel(Bytes(big), minBlock = 1024, maxBlock = 16_384, background = now)
        channel.expect(0, 50_000)
        channel.read(ByteBuffer.allocate(10))
        assertEquals(0, channel.aheads)
        RemoteChannel.heapRoom = { 100_000 + 16_384 }
        channel.position(16_384)
        channel.read(ByteBuffer.allocate(10))
        assertEquals(2, channel.aheads)
        channel.close()
    }

    @Test
    fun aTrimLetsGoOfAllButTheLatestRun() {
        val input = Bytes(data)
        val channel = RemoteChannel(input, minBlock = 1000, maxBlock = 1000)
        for (at in listOf(0L, 3000L, 6000L)) {
            channel.position(at)
            channel.read(ByteBuffer.allocate(10))
        }
        RemoteChannel.trim()
        channel.position(6000)
        channel.read(ByteBuffer.allocate(10))
        assertEquals(3, channel.fetches)
        channel.position(0)
        channel.read(ByteBuffer.allocate(10))
        assertEquals(4, channel.fetches)
    }

    /** Reads [channel] to its end in pieces of [piece] bytes. */
    private fun drain(channel: RemoteChannel, piece: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(piece)
        while (true) {
            val n = channel.read(buffer, 0, buffer.size)
            if (n < 0) break
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }

    @Test
    fun aStreamFetchesTheNextRunAheadOnceItsRunsHaveGrown() {
        val big = ByteArray(40_000) { (it * 13).toByte() }
        val input = Bytes(big)
        val channel = RemoteChannel(input, minBlock = 1024, maxBlock = 8192, aheadFrom = 4096, background = now)
        assertArrayEquals(big, drain(channel, 500))
        // 1, 2, 4 KB grow as before; from the 4 KB run on, the next two runs are always coming.
        assertEquals(listOf(0L to 1024, 1024L to 2048, 3072L to 4096, 7168L to 8192, 15360L to 8192, 23552L to 8192, 31744L to 8192, 39936L to 64), input.asked)
        assertEquals(5, channel.aheads)
        channel.close()
        assertEquals(0L, RemoteChannel.aheadBytes)
    }

    @Test
    fun nothingComesAheadInBatterySaver() {
        RemoteChannel.thrifty = true
        val big = ByteArray(40_000) { (it * 13).toByte() }
        val channel = RemoteChannel(Bytes(big), minBlock = 1024, maxBlock = 8192, aheadFrom = 4096, background = now)
        assertArrayEquals(big, drain(channel, 500))
        assertEquals(0, channel.aheads)
    }

    @Test
    fun onAMeteredConnectionOnlyExpectedSpansAndWholeFileReadsComeAhead() {
        Metered.probe = { Metered.Link(connected = true, notMetered = false, activeMetered = true, cellular = true) }
        Metered.forget()
        val big = ByteArray(100_000) { (it * 13).toByte() }
        val streamed = RemoteChannel(Bytes(big), minBlock = 1024, maxBlock = 8192, aheadFrom = 4096, background = now)
        assertArrayEquals(big, drain(streamed, 500))
        assertEquals(0, streamed.aheads)
        // A whole-file fetch reads every byte anyway: the next runs still come while one is written.
        val whole = RemoteChannel(Bytes(big), minBlock = 1024, maxBlock = 8192, aheadFrom = 4096, background = now, toEnd = true)
        assertArrayEquals(big, drain(whole, 500))
        assertTrue(whole.aheads > 0)
        val channel = RemoteChannel(Bytes(big), minBlock = 1024, maxBlock = 16_384, background = now)
        channel.expect(10_000, 60_000)
        channel.position(10_000)
        channel.read(ByteBuffer.allocate(10))
        assertTrue(channel.aheads > 0)
        channel.close()
    }

    @Test
    fun onASlowShareSkippingReadAheadOnlyExpectedSpansComeAhead() {
        Remotes.serve(listOf(FakeRemoteFs.share("s1").copy(speed = ShareSpeed.SLOW))) { throw AssertionError("no reads") }
        val big = ByteArray(100_000) { (it * 13).toByte() }
        fun onShare() = object : RemoteInput by Bytes(big) {
            override val shareId = "s1"
        }
        val streamed = RemoteChannel(onShare(), minBlock = 1024, maxBlock = 8192, aheadFrom = 4096, background = now)
        assertArrayEquals(big, drain(streamed, 500))
        assertEquals(0, streamed.aheads)
        val channel = RemoteChannel(onShare(), minBlock = 1024, maxBlock = 16_384, background = now)
        channel.expect(10_000, 60_000)
        channel.position(10_000)
        channel.read(ByteBuffer.allocate(10))
        assertTrue(channel.aheads > 0)
        channel.close()
        // Read-ahead not skipped on slow shares comes as on any other.
        NetPolicy.rules = NetRules(slow = emptySet())
        val free = RemoteChannel(onShare(), minBlock = 1024, maxBlock = 8192, aheadFrom = 4096, background = now)
        assertArrayEquals(big, drain(free, 500))
        assertTrue(free.aheads > 0)
    }

    @Test
    fun headerWalksNeverFetchAhead() {
        val input = Bytes(data)
        val channel = RemoteChannel(input, minBlock = 1024, maxBlock = 4096, background = now)
        for (at in listOf(0L, 3000L, 6000L, 9000L)) {
            channel.position(at)
            channel.read(ByteBuffer.allocate(100))
        }
        assertEquals(0, channel.aheads)
    }

    @Test
    fun anExpectedSpanIsFetchedFromItsFirstReadAndTheRestAhead() {
        val big = ByteArray(100_000) { (it * 5).toByte() }
        val input = Bytes(big)
        val channel = RemoteChannel(input, minBlock = 1024, maxBlock = 16_384, background = now)
        channel.expect(10_000, 30_000)
        channel.position(10_000)
        val out = ByteArray(30_000)
        var n = 0
        while (n < out.size) n += channel.read(out, n, minOf(700, out.size - n))
        assertArrayEquals(big.copyOfRange(10_000, 40_000), out)
        assertEquals(listOf(10_000L to 16_384, 26_384L to 13_616), input.asked)
        assertEquals(1, channel.aheads)
    }

    @Test
    fun nothingComesAheadPastAnEntryReadWhole() {
        val big = ByteArray(100_000) { (it * 5).toByte() }
        val input = Bytes(big)
        val channel = RemoteChannel(input, minBlock = 1024, maxBlock = 40_000, aheadFrom = 1024, background = now)
        channel.expect(10_000, 30_000)
        channel.position(10_000)
        assertEquals(30_000, channel.read(ByteBuffer.allocate(30_000)))
        assertEquals(listOf(10_000L to 30_000), input.asked)
        assertEquals(0, channel.aheads)
    }

    @Test
    fun spansReadAtTheSameTimeFetchSmallerRuns() {
        val big = ByteArray(200_000) { (it * 3).toByte() }
        val input = Bytes(big)
        var clock = 0L
        val channel = RemoteChannel(input, minBlock = 1024, maxBlock = 16_384, readAhead = false, sharedBlock = 4096, clock = { clock })
        channel.expect(0, 60_000)
        channel.expect(100_000, 60_000)
        // Alone, a span comes in the longest runs.
        assertEquals(10, channel.read(ByteBuffer.allocate(10)))
        // Another stream reads its span while the first is part way: both get the shorter runs.
        channel.position(100_000)
        channel.read(ByteBuffer.allocate(10))
        channel.position(16_384)
        channel.read(ByteBuffer.allocate(10))
        assertEquals(listOf(0L to 16_384, 100_000L to 4096, 16_384L to 4096), input.asked)
        // Once the other has not been read for a while, the first is alone again.
        clock += 3_000
        channel.position(20_480)
        val got = ByteBuffer.allocate(10)
        channel.read(got)
        assertArrayEquals(big.copyOfRange(20_480, 20_490), got.array())
        assertEquals(20_480L to 16_384, input.asked.last())
    }

    @Test
    fun entriesReadInARowFetchAheadPastTheirEnds() {
        val big = ByteArray(100_000) { (it * 5).toByte() }
        val input = Bytes(big)
        val channel = RemoteChannel(input, minBlock = 1024, maxBlock = 16_384, background = now)
        // A first entry read whole: nothing comes ahead past it.
        channel.expect(1_000, 10_000)
        channel.position(1_000)
        assertEquals(10_000, channel.read(ByteBuffer.allocate(10_000)))
        assertEquals(0, channel.aheads)
        // The next, a header's length after it, read whole too: the next two runs come ahead.
        channel.expect(11_100, 10_000)
        channel.position(11_100)
        assertEquals(10_000, channel.read(ByteBuffer.allocate(10_000)))
        assertEquals(2, channel.aheads)
        val before = input.reads
        channel.expect(21_200, 10_000)
        channel.position(21_200)
        val third = ByteBuffer.allocate(10_000)
        assertEquals(10_000, channel.read(third))
        assertArrayEquals(big.copyOfRange(21_200, 31_200), third.array())
        assertEquals(listOf(21_100L to 16_384, 37_484L to 16_384), input.asked.subList(before - 2, before))
        // The third came from the runs ahead; only those after it were asked for since.
        assertTrue(input.asked.drop(before).all { it.first >= 37_484L + 16_384 })
        channel.close()
    }

    @Test
    fun entriesReadApartFetchNothingAheadPastTheirEnds() {
        val big = ByteArray(100_000) { (it * 5).toByte() }
        val channel = RemoteChannel(Bytes(big), minBlock = 1024, maxBlock = 16_384, background = now, entriesAhead = false)
        for (start in listOf(1_000L, 11_100L)) {
            channel.expect(start, 10_000)
            channel.position(start)
            assertEquals(10_000, channel.read(ByteBuffer.allocate(10_000)))
        }
        assertEquals(0, channel.aheads)
        channel.close()
    }

    @Test
    fun aRunFetchedAheadButNotReadIsLetGo() {
        val big = ByteArray(100_000) { (it * 5).toByte() }
        val input = Bytes(big)
        val channel = RemoteChannel(input, minBlock = 1024, maxBlock = 16_384, background = now)
        channel.expect(0, 50_000)
        channel.read(ByteBuffer.allocate(10))
        assertEquals(2, channel.aheads)
        // A seek elsewhere: the runs ahead go, and the bytes there are still right.
        channel.position(80_000)
        val far = ByteBuffer.allocate(100)
        channel.read(far)
        assertArrayEquals(big.copyOfRange(80_000, 80_100), far.array())
        assertEquals(0L, RemoteChannel.aheadBytes)
        channel.close()
    }

    @Test
    fun aRunAheadThatFailedIsFetchedAgain() {
        val big = ByteArray(100_000) { (it * 5).toByte() }
        var failing = true
        val input = object : RemoteInput {
            val asked = ArrayList<Long>()
            override val length = big.size.toLong()
            override fun read(position: Long, buffer: ByteArray, offset: Int, count: Int): Int {
                asked += position
                if (position > 0 && failing) throw java.io.IOException("Dropped")
                val n = minOf(count.toLong(), big.size - position).toInt()
                System.arraycopy(big, position.toInt(), buffer, offset, n)
                return n
            }

            override fun close() {}
        }
        val channel = RemoteChannel(input, minBlock = 1024, maxBlock = 16_384, background = now)
        channel.expect(0, 30_000)
        channel.read(ByteBuffer.allocate(16_384))
        failing = false
        val next = ByteBuffer.allocate(1000)
        channel.read(next)
        assertArrayEquals(big.copyOfRange(16_384, 17_384), next.array())
        assertEquals(listOf(0L, 16_384L, 16_384L), input.asked)
    }

    /** Reads [channel] in pieces while [refusing] what runs ahead need, then lets them come: all of [big] is read, and nothing stays counted. */
    private fun readThroughRefusal(channel: RemoteChannel, big: ByteArray, refusing: (Boolean) -> Unit) {
        val budget = RemoteChannel.aheadBytes
        RemoteChannel.heapRoom = { Long.MAX_VALUE / 2 }
        try {
            val got = ByteArrayOutputStream()
            val piece = ByteArray(4096)
            channel.expect(0, big.size.toLong())
            refusing(true)
            got.write(piece, 0, channel.read(piece, 0, piece.size))
            assertEquals(budget, RemoteChannel.aheadBytes)
            // Read on where the run refused was to come from.
            got.write(piece, 0, channel.read(piece, 0, piece.size))
            assertEquals(budget, RemoteChannel.aheadBytes)
            refusing(false)
            while (true) got.write(piece, 0, channel.read(piece, 0, piece.size).takeIf { it > 0 } ?: break)
            assertArrayEquals(big, got.toByteArray())
            assertTrue(channel.aheads > 0)
        } finally {
            channel.close()
        }
        assertEquals(budget, RemoteChannel.aheadBytes)
    }

    @Test(timeout = Waits.LIVENESS_MS)
    fun aRunAheadNoThreadCanBeStartedForIsNeverWaitedFor() {
        val big = ByteArray(30_000) { (it * 7).toByte() }
        for (refusal in listOf(OutOfMemoryError("No thread"), java.util.concurrent.RejectedExecutionException())) {
            var refused = false
            val background = Executor { if (refused) throw refusal else it.run() }
            readThroughRefusal(RemoteChannel(Bytes(big), minBlock = 1024, maxBlock = 4096, background = background), big) { refused = it }

            val budget = RemoteChannel.aheadBytes
            val channel = RemoteChannel(Bytes(big), minBlock = 1024, maxBlock = 4096, background = background)
            channel.streamAt(0, big.size.toLong()).use { stream ->
                refused = true
                val got = ByteArrayOutputStream()
                got.write(stream.readNBytes(5000))
                assertEquals(budget, RemoteChannel.aheadBytes)
                refused = false
                got.write(stream.readBytes())
                assertArrayEquals(big, got.toByteArray())
            }
            channel.close()
            assertEquals(budget, RemoteChannel.aheadBytes)
        }
    }

    @Test(timeout = Waits.LIVENESS_MS)
    fun aRunAheadWithNoMemoryForItsArrayStaysUncounted() {
        val big = ByteArray(30_000) { (it * 7).toByte() }
        readThroughRefusal(RemoteChannel(Bytes(big), minBlock = 1024, maxBlock = 4096, background = now), big) { refused ->
            RemoteChannel.beforeAheadArray = { if (refused) throw OutOfMemoryError("No array") }
        }
    }

    /** [big] as a file whose reads past the first run wait for [go], each giving half of what it asks; [asked] lists them. */
    private class Gated(private val big: ByteArray, private val first: Int) : RemoteInput {
        val go = CountDownLatch(1)
        val started = CountDownLatch(1)
        val asked = java.util.Collections.synchronizedList(ArrayList<Long>())
        override val length = big.size.toLong()

        override fun read(position: Long, buffer: ByteArray, offset: Int, count: Int): Int {
            asked += position
            if (position >= first) {
                started.countDown()
                if (!go.await(Waits.LIVENESS_MS, TimeUnit.MILLISECONDS)) throw AssertionError("Gave up waiting for the test to let the read at $position go")
            }
            val n = minOf(if (position >= first) maxOf(1, count / 2) else count, big.size - position.toInt())
            System.arraycopy(big, position.toInt(), buffer, offset, n)
            return n
        }

        override fun readFully(position: Long, buffer: ByteArray, offset: Int, count: Int, heard: () -> Unit): Int =
            read(position, buffer, offset, count)

        override fun close() {}
    }

    @Test
    fun closingStopsTheRunsComingAhead() {
        val big = ByteArray(100_000) { (it * 5).toByte() }
        val input = Gated(big, first = 16_384)
        val background = Executors.newSingleThreadExecutor()
        try {
            val channel = RemoteChannel(input, minBlock = 1024, maxBlock = 16_384, background = background)
            channel.expect(0, 60_000)
            channel.read(ByteBuffer.allocate(10))
            assertEquals(2, channel.aheads)
            assertTrue(input.started.await(Waits.LIVENESS_MS, TimeUnit.MILLISECONDS))
            channel.close()
            // The run never started is let go at once; the one under way stays counted while it still asks for bytes.
            assertEquals(16_384L, RemoteChannel.aheadBytes)
            input.go.countDown()
            background.shutdown()
            assertTrue(background.awaitTermination(Waits.LIVENESS_MS, TimeUnit.MILLISECONDS))
            assertEquals(0L, RemoteChannel.aheadBytes)
            // The read under way was let finish; neither its rest nor the next run was asked for.
            assertEquals(listOf(0L, 16_384L), input.asked.toList())
        } finally {
            background.shutdownNow()
        }
    }

    @Test
    fun runsComingAheadThatAStreamSkipsAreCanceled() {
        val big = ByteArray(100_000) { (it * 5).toByte() }
        val input = Gated(big, first = 16_384)
        val background = Executors.newSingleThreadExecutor()
        // What runs coming ahead for other channels hold of the shared budget.
        val budget = RemoteChannel.aheadBytes
        try {
            val channel = RemoteChannel(input, minBlock = 1024, maxBlock = 16_384, background = background)
            channel.expect(0, 60_000)
            channel.read(ByteBuffer.allocate(10))
            assertTrue(input.started.await(Waits.LIVENESS_MS, TimeUnit.MILLISECONDS))
            // Reading on inside the second run coming lets the first go unread.
            channel.position(40_000)
            // Let go once the read below has let both runs go and waits on the second.
            val reader = Thread.currentThread()
            val opener = FutureTask {
                try {
                    awaitUntil("the read to wait on the second run coming ahead") {
                        reader.stackTrace.any { it.className == FutureTask::class.java.name && it.methodName == "get" }
                    }
                    // Both still counted: the first, dropped unread, while its fill is under way; the second, queued behind it.
                    assertEquals(budget + 32_768, RemoteChannel.aheadBytes)
                } finally {
                    input.go.countDown()
                }
            }.also { Thread(it).start() }
            val far = ByteBuffer.allocate(100)
            channel.read(far)
            opener.get()
            assertArrayEquals(big.copyOfRange(40_000, 40_100), far.array())
            channel.close()
            background.shutdown()
            assertTrue(background.awaitTermination(Waits.LIVENESS_MS, TimeUnit.MILLISECONDS))
            assertEquals(budget, RemoteChannel.aheadBytes)
            assertTrue(input.asked.toList().toString(), input.asked.none { it in 16_385L until 32_768L })
        } finally {
            background.shutdownNow()
        }
    }

    @Test
    fun runsAreAskedForWhole() {
        val calls = ArrayList<Int>()
        val input = object : RemoteInput {
            override val length = data.size.toLong()
            override fun read(position: Long, buffer: ByteArray, offset: Int, count: Int): Int = throw AssertionError("Read in pieces")
            override fun readFully(position: Long, buffer: ByteArray, offset: Int, count: Int, heard: () -> Unit): Int {
                calls += count
                System.arraycopy(data, position.toInt(), buffer, offset, count)
                return count
            }

            override fun close() {}
        }
        val channel = RemoteChannel(input, minBlock = 1024, maxBlock = 4096)
        channel.position(2000)
        channel.read(ByteBuffer.allocate(3000))
        assertEquals(listOf(3976), calls)
    }

    @Test
    fun archiveReadersFetchAnEntryAboutToBeReadInOneRun() {
        val page = ByteArray(3 shl 20) { (it % 253).toByte() }
        val entries = arrayOf(Fixtures.entry("a.png"), Fixtures.entry("big.png", page), Fixtures.entry("z.png"))
        val archives = linkedMapOf(
            "zip" to Fixtures.zipBytes(*entries),
            "tar" to Fixtures.tarBytes(*entries),
            "rar4" to Fixtures.rar4Bytes(*entries),
            "rar5" to Fixtures.rar5Bytes(*entries)
        )
        for ((kind, bytes) in archives) {
            val input = Bytes(bytes)
            val channel = RemoteChannel(input, background = now)
            val reader = when (kind) {
                "zip" -> ChannelZipReader(channel, "UTF-8")
                "tar" -> TarReader(channel, "UTF-8")
                else -> RarReader.inPlace(channel)
            }
            reader.use { r ->
                val before = input.reads
                val got = r.read(r.entries.first { it.path == "big.png" }) { it.readBytes() }
                assertArrayEquals(kind, page, got)
                assertTrue("$kind: ${input.reads - before} reads", input.reads - before <= 2)
            }
        }
    }

    @Test
    fun aStreamAtAPlaceReadsWhileAChannelReadWaitsOnTheShare() {
        val big = ByteArray(40_000) { (it * 13).toByte() }
        val stalled = CountDownLatch(1)
        val release = CountDownLatch(1)
        val input = object : RemoteInput {
            override val length = big.size.toLong()
            override fun close() {}
            override fun read(position: Long, buffer: ByteArray, offset: Int, count: Int): Int {
                // A read at the file's start stalls until the stream elsewhere has come whole.
                if (position == 0L) {
                    stalled.countDown()
                    if (!release.await(Waits.LIVENESS_MS, TimeUnit.MILLISECONDS)) throw AssertionError("The stream waited on the channel's read")
                }
                val n = minOf(count, big.size - position.toInt())
                System.arraycopy(big, position.toInt(), buffer, offset, n)
                return n
            }
        }
        val channel = RemoteChannel(input, minBlock = 1024, maxBlock = 4096, background = now)
        val pool = Executors.newSingleThreadExecutor()
        try {
            val blocked = pool.submit<Int> { channel.read(ByteBuffer.allocate(100)) }
            assertTrue(stalled.await(Waits.LIVENESS_MS, TimeUnit.MILLISECONDS))
            val got = channel.streamAt(20_000, 15_000).use { it.readBytes() }
            release.countDown()
            assertArrayEquals(big.copyOfRange(20_000, 35_000), got)
            assertEquals(100, blocked.get(Waits.LIVENESS_MS, TimeUnit.MILLISECONDS))
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun aRunAChannelReadsIsNotFilledAgainWhenAStreamLetsItGoAsRunsComeAhead() {
        val big = ByteArray(40_000) { (it * 7 + it / 251).toByte() }
        val channel = RemoteChannel(Bytes(big), minBlock = 1024, maxBlock = 4096, maxCached = 4096, background = now)
        // Just before the channel's first run ahead takes an array, a stream keeps a run of its own: past what is kept,
        // the channel's run, were it kept by then, is let go while the channel still reads it.
        var streamed = false
        // Room on any heap, so the run ahead reaches its array whatever the test JVM holds.
        RemoteChannel.heapRoom = { Long.MAX_VALUE / 2 }
        RemoteChannel.beforeAheadArray = {
            if (!streamed) {
                streamed = true
                assertArrayEquals(big.copyOfRange(30_000, 34_096), channel.streamAt(30_000, 4096).use { it.readBytes() })
            }
        }
        channel.expect(0, 20_000)
        val dst = ByteBuffer.allocate(4096)
        try {
            channel.read(dst)
            assertTrue(streamed)
            assertArrayEquals(big.copyOfRange(0, 4096), dst.array())
        } finally {
            // Frees the shared budget of the runs coming ahead even when the bytes are wrong.
            channel.close()
        }
    }

    @Test
    fun aStreamAtAPlaceTakesKeptBytesThenFetchesTheRestInRunsAhead() {
        val big = ByteArray(40_000) { (it * 11).toByte() }
        val input = Bytes(big)
        val channel = RemoteChannel(input, minBlock = 1024, maxBlock = 4096, background = now)
        channel.seed(30_000, big.copyOfRange(30_000, 31_000))
        val got = channel.streamAt(30_500, 9_000).use { it.readBytes() }
        assertArrayEquals(big.copyOfRange(30_500, 39_500), got)
        // 500 bytes kept; the rest in runs of up to 4096, each fetched ahead while the one before is read.
        assertEquals(listOf(31_000L to 4096, 35_096L to 4096, 39_192L to 308), input.asked)
        assertEquals(3, channel.fetches)
        assertEquals(3, channel.aheads)
        assertEquals(0L, RemoteChannel.aheadBytes)
        // Read again, it comes from the runs it kept.
        assertArrayEquals(big.copyOfRange(31_000, 39_500), channel.streamAt(31_000, 8_500).use { it.readBytes() })
        assertEquals(3, input.reads)
    }

    @Test
    fun aStreamAtAPlaceFetchesNothingAheadThatKeptRunsHold() {
        val big = ByteArray(10_000) { (it * 7).toByte() }
        val input = Bytes(big)
        val channel = RemoteChannel(input, minBlock = 1024, maxBlock = 4096, background = now)
        channel.seed(2_000, big.copyOfRange(2_000, 6_000))
        assertArrayEquals(big, channel.streamAt(0, 10_000).use { it.readBytes() })
        // The first run fetched now up to the kept bytes; the next ahead from where they end.
        assertEquals(listOf(0L to 2_000, 6_000L to 4000), input.asked)
    }

    @Test
    fun aStreamAtAPlaceFetchesUpToTheNextKeptRunAndGoesOnAfterIt() {
        val big = ByteArray(20_000) { (it * 7).toByte() }
        val input = Bytes(big)
        val channel = RemoteChannel(input, minBlock = 1024, maxBlock = 8192, background = now)
        channel.seed(6_000, big.copyOfRange(6_000, 7_000))
        channel.seed(16_000, big.copyOfRange(16_000, 17_000))
        assertArrayEquals(big, channel.streamAt(0, 20_000).use { it.readBytes() })
        // Fetched now up to the first kept run; ahead from its end up to the next kept run, then on after that.
        assertEquals(listOf(0L to 6_000, 7_000L to 8192, 15_192L to 808, 17_000L to 3_000), input.asked)
        assertEquals(0L, RemoteChannel.aheadBytes)
    }

    @Test
    fun aStreamCarriedPastItsRunComingAheadByKeptBytesLetsItGoAndFetchesOnAhead() {
        val big = ByteArray(20_000) { (it * 7).toByte() }
        val input = Bytes(big)
        val queued = ArrayList<Runnable>()
        var hold = true
        val channel = RemoteChannel(input, minBlock = 1024, maxBlock = 4096, background = { if (hold) queued += it else it.run() })
        val budget = RemoteChannel.aheadBytes
        channel.streamAt(0, 20_000).use { stream ->
            val got = ByteArrayOutputStream()
            got.write(stream.readNBytes(4096))
            assertEquals(listOf(0L to 4096), input.asked)
            assertEquals(1, queued.size)
            // Kept meanwhile, as another stream's run would be: past where the run coming ahead starts.
            channel.seed(4096, big.copyOfRange(4096, 12_000))
            got.write(stream.readNBytes(100))
            assertTrue("the stale run is canceled", (queued[0] as FutureTask<*>).isCancelled)
            assertEquals("the next run is asked for at once", 2, queued.size)
            assertEquals(budget + 4096, RemoteChannel.aheadBytes)
            hold = false
            queued.forEach { it.run() }
            got.write(stream.readBytes())
            assertArrayEquals(big, got.toByteArray())
        }
        assertEquals(listOf(0L to 4096, 12_000L to 4096, 16_096L to 3_904), input.asked)
        assertEquals(budget, RemoteChannel.aheadBytes)
    }

    @Test
    fun aStreamClosedWhileItsRunComingAheadIsFetchedKeepsItCountedUntilTheFillStops() {
        val big = ByteArray(20_000) { (it * 7).toByte() }
        val input = Gated(big, first = 4096)
        val background = Executors.newSingleThreadExecutor()
        val budget = RemoteChannel.aheadBytes
        try {
            val channel = RemoteChannel(input, minBlock = 1024, maxBlock = 4096, background = background)
            channel.streamAt(0, 20_000).use { stream ->
                assertArrayEquals(big.copyOf(4096), stream.readNBytes(4096))
                assertTrue(input.started.await(Waits.LIVENESS_MS, TimeUnit.MILLISECONDS))
            }
            // Its fill still asks for bytes: they stay counted against the budget all channels share.
            assertEquals(budget + 4096, RemoteChannel.aheadBytes)
            input.go.countDown()
            awaitUntil("the fill let go to stop") { RemoteChannel.aheadBytes == budget }
            channel.close()
            background.shutdown()
            assertTrue(background.awaitTermination(Waits.LIVENESS_MS, TimeUnit.MILLISECONDS))
            // The read under way was let finish, and nothing more asked for.
            assertEquals(listOf(0L, 4096L), input.asked.toList())
        } finally {
            input.go.countDown()
            background.shutdownNow()
        }
    }

    @Test
    fun aRunTakenFreesItsBudgetAsItsBytesComeBeforeItsFillEnds() {
        val big = ByteArray(20_000) { (it * 7).toByte() }
        val background = Executors.newSingleThreadExecutor()
        val budget = RemoteChannel.aheadBytes
        val held = CountDownLatch(1)
        val go = CountDownLatch(1)
        // The first run ahead's thread stops once its bytes are handed over, before its task ends.
        RemoteChannel.afterFillSet = {
            if (held.count > 0) {
                held.countDown()
                go.await(Waits.LIVENESS_MS, TimeUnit.MILLISECONDS)
            }
        }
        try {
            val channel = RemoteChannel(Bytes(big), minBlock = 1024, maxBlock = 4096, background = background)
            channel.streamAt(0, 20_000).use { stream ->
                val got = ByteArrayOutputStream()
                got.write(stream.readNBytes(4096))
                // Taking the run ahead starts the next: only that one is counted, though the taken run's task has not ended.
                got.write(stream.readNBytes(1))
                assertTrue(held.await(Waits.LIVENESS_MS, TimeUnit.MILLISECONDS))
                assertEquals(budget + 4096, RemoteChannel.aheadBytes)
                go.countDown()
                got.write(stream.readBytes())
                assertArrayEquals(big, got.toByteArray())
            }
            channel.close()
            background.shutdown()
            assertTrue(background.awaitTermination(Waits.LIVENESS_MS, TimeUnit.MILLISECONDS))
            assertEquals(budget, RemoteChannel.aheadBytes)
        } finally {
            go.countDown()
            background.shutdownNow()
        }
    }

    /**
     * [bytes] on a share whose reads in the background take a while, each checking, as it
     * ends, that the runs coming ahead counted in the shared budget cover what background
     * reads are asking for at that moment; [short] notes the first time they do not.
     */
    private class SlowAhead(private val bytes: ByteArray) : RemoteInput {
        override val length: Long = bytes.size.toLong()
        private val lock = Any()
        private var asking = 0L
        val checks = AtomicInteger()
        val short = AtomicReference<String?>()

        override fun read(position: Long, buffer: ByteArray, offset: Int, count: Int): Int {
            if (position >= bytes.size) return -1
            val n = minOf(count.toLong(), bytes.size - position).toInt()
            System.arraycopy(bytes, position.toInt(), buffer, offset, n)
            return n
        }

        override val background: RemoteInput = object : RemoteInput {
            override val length: Long get() = this@SlowAhead.length

            override fun read(position: Long, buffer: ByteArray, offset: Int, count: Int): Int {
                synchronized(lock) { asking += count }
                try {
                    Thread.sleep(2)
                    // A run's budget is taken before its fill asks and freed after: under the lock, no read starts or ends.
                    synchronized(lock) {
                        checks.incrementAndGet()
                        val counted = RemoteChannel.aheadBytes
                        if (counted < asking) short.compareAndSet(null, "$asking bytes asked for ahead, $counted counted")
                    }
                    return this@SlowAhead.read(position, buffer, offset, count)
                } finally {
                    synchronized(lock) { asking -= count }
                }
            }

            override fun close() {}
        }

        override fun close() {}
    }

    @Test
    fun runsComingAheadStayCountedWhileTheirFillsAskForBytes() {
        val big = Random(23).let { r -> ByteArray(200_000) { r.nextInt().toByte() } }
        val input = SlowAhead(big)
        val threads = 4
        val pool = Executors.newFixedThreadPool(threads)
        val background = Executors.newFixedThreadPool(4)
        val budget = RemoteChannel.aheadBytes
        // Few runs kept, so most reads fetch; streams closed half read let go of the runs they have coming.
        val channel = RemoteChannel(input, minBlock = 1024, maxBlock = 4096, maxCached = 16_384, background = background)
        try {
            val jobs = (0 until threads).map { t ->
                pool.submit(Callable {
                    val r = Random(t)
                    repeat(60) {
                        val at = r.nextInt(big.size)
                        val length = r.nextInt(1, 30_000)
                        val until = minOf(big.size, at + length)
                        val got = channel.streamAt(at.toLong(), length.toLong()).use { readOut(it, r, until - at, half = r.nextInt(4) != 0) }
                        assertArrayEquals(big.copyOfRange(at, at + got.size), got)
                    }
                })
            }
            for (job in jobs) job.get(Waits.LIVENESS_MS, TimeUnit.MILLISECONDS)
            channel.close()
            awaitUntil("the runs coming ahead to stop") { RemoteChannel.aheadBytes == budget }
            assertTrue("${input.checks.get()} checks", input.checks.get() > 100)
            assertNull(input.short.get(), input.short.get())
        } finally {
            end(channel, pool, background)
        }
    }

    /** Streams at random places one after another, some bytes seeded first: with all of it kept, no byte is asked for twice. */
    @Test
    fun streamsAtPlacesOneAfterAnotherAskForNoByteTwiceWhileAllIsKept() {
        val random = Random(17)
        repeat(20) { round ->
            val big = ByteArray(60_000) { random.nextInt().toByte() }
            val asked = IntArray(big.size)
            val input = object : RemoteInput {
                override val length = big.size.toLong()
                override fun close() {}
                override fun read(position: Long, buffer: ByteArray, offset: Int, count: Int): Int {
                    val n = minOf(count, big.size - position.toInt())
                    for (i in position.toInt() until position.toInt() + n) asked[i]++
                    System.arraycopy(big, position.toInt(), buffer, offset, n)
                    return n
                }
            }
            val channel = RemoteChannel(input, minBlock = 512, maxBlock = 4096, maxCached = 1L shl 20, background = now)
            val seeded = BooleanArray(big.size)
            repeat(4) {
                val at = random.nextInt(big.size - 1)
                val length = random.nextInt(1, minOf(3_000, big.size - at))
                channel.seed(at.toLong(), big.copyOfRange(at, at + length))
                for (i in at until at + length) seeded[i] = true
            }
            repeat(12) { i ->
                val at = random.nextInt(big.size)
                val length = random.nextInt(1, 20_000)
                val until = minOf(big.size, at + length)
                val got = channel.streamAt(at.toLong(), length.toLong()).use { readOut(it, random, until - at, half = false) }
                assertArrayEquals("round $round, read $i at $at", big.copyOfRange(at, until), got)
            }
            assertTrue("round $round: bytes asked for twice", asked.all { it <= 1 })
            assertTrue("round $round: seeded bytes asked for", asked.indices.none { seeded[it] && asked[it] > 0 })
            channel.close()
        }
    }

    @Test
    fun aTrimLetsAStreamAtAPlaceGoOfAllButTheLatestRun() {
        val input = Bytes(data)
        val channel = RemoteChannel(input, minBlock = 1000, maxBlock = 1000, readAhead = false)
        for (at in listOf(0L, 3000L, 6000L)) channel.streamAt(at, 1000).use { it.readBytes() }
        assertEquals(3, channel.fetches)
        RemoteChannel.trim()
        assertArrayEquals(data.copyOfRange(6000, 6010), channel.streamAt(6000, 10).use { it.readBytes() })
        assertEquals(3, channel.fetches)
        assertArrayEquals(data.copyOfRange(0, 10), channel.streamAt(0, 10).use { it.readBytes() })
        assertEquals(4, channel.fetches)
    }

    /** [bytes] on a share read from any thread, each read logged. */
    private class SharedBytes(private val bytes: ByteArray) : RemoteInput {
        val asked = ConcurrentLinkedQueue<Pair<Long, Int>>()
        override val length: Long = bytes.size.toLong()

        override fun read(position: Long, buffer: ByteArray, offset: Int, count: Int): Int {
            asked += position to count
            if (position >= bytes.size) return -1
            val n = minOf(count.toLong(), bytes.size - position).toInt()
            System.arraycopy(bytes, position.toInt(), buffer, offset, n)
            return n
        }

        override fun close() {}
    }

    /** [stream] read to its end in pieces of random length, or only its first half when [half]. */
    private fun readOut(stream: java.io.InputStream, random: Random, wanted: Int, half: Boolean): ByteArray {
        val out = ByteArrayOutputStream()
        val piece = ByteArray(5_000)
        while (!half || out.size() < wanted / 2) {
            val n = if (random.nextInt(8) == 0) stream.read().also { if (it >= 0) out.write(it) }.let { if (it < 0) -1 else 1 }
            else stream.read(piece, 0, random.nextInt(1, piece.size)).also { if (it > 0) out.write(piece, 0, it) }
            if (n < 0) break
        }
        return out.toByteArray()
    }

    /**
     * Ends the reads of [channel] on [readers], and the fills on [background], those queued too: a reader may wait
     * on one, and its bytes stay counted, in the tests after this, until it has run.
     */
    private fun end(channel: RemoteChannel?, readers: ExecutorService, background: ExecutorService) {
        // Never here: a channel whose reader hangs holds up its closing.
        channel?.let { background.execute(it::close) }
        background.shutdown()
        readers.shutdownNow()
        for (pool in listOf(readers, background)) pool.awaitTermination(Waits.LIVENESS_MS, TimeUnit.MILLISECONDS)
    }

    @Test
    fun streamsAtPlacesAndChannelReadsAtOnceComeWholeThroughTrims() {
        // Small against the reads, so streams often take runs the channel fetched.
        val big = Random(11).let { r -> ByteArray(160_000) { r.nextInt().toByte() } }
        val threads = 8
        val pool = Executors.newFixedThreadPool(threads)
        val background = Executors.newFixedThreadPool(4)
        val budget = RemoteChannel.aheadBytes
        var last: RemoteChannel? = null
        try {
            repeat(40) { round ->
                // Few runs kept, so readers keep letting go of runs others still read.
                val channel = RemoteChannel(SharedBytes(big), minBlock = 1024, maxBlock = 8192, maxCached = 32_768, background = background)
                last = channel
                val start = CountDownLatch(1)
                val jobs = (0 until threads).map { t ->
                    pool.submit(Callable {
                        val r = Random(round * threads + t)
                        start.await()
                        repeat(100) { i ->
                            if (t == 0 && i % 7 == 0) RemoteChannel.trim()
                            val at = r.nextInt(big.size)
                            val length = r.nextInt(1, 40_000)
                            val until = minOf(big.size, at + length)
                            val half = r.nextInt(5) == 0
                            val got = if (t % 4 == 3) {
                                // Channel reads, some inside a span about to be read whole, as Commons Compress's streams read.
                                val dst = ByteBuffer.allocate(until - at)
                                synchronized(channel) {
                                    if (r.nextBoolean()) channel.expect(at.toLong(), (until - at).toLong())
                                    channel.position(at.toLong())
                                    while (dst.hasRemaining() && channel.read(dst) > 0) Unit
                                }
                                dst.array()
                            } else {
                                channel.streamAt(at.toLong(), length.toLong()).use { readOut(it, r, until - at, half) }
                            }
                            val want = big.copyOfRange(at, at + if (half && t % 4 != 3) got.size else until - at)
                            assertArrayEquals("round $round, thread $t, read $i at $at", want, got)
                        }
                    })
                }
                start.countDown()
                for (job in jobs) job.get(Waits.LIVENESS_MS, TimeUnit.MILLISECONDS)
                channel.close()
                // Runs let go while being fetched stay counted until their fills stop.
                awaitUntil("round $round's runs coming ahead to stop") { RemoteChannel.aheadBytes == budget }
            }
        } finally {
            end(last, pool, background)
        }
    }

    @Test
    fun streamsAtPlacesReadAgainAskNothingWhileTheirRunsAreKeptAndAgainAfterATrim() {
        val random = Random(5)
        val big = ByteArray(300_000) { random.nextInt().toByte() }
        val input = SharedBytes(big)
        val pool = Executors.newFixedThreadPool(6)
        val background = Executors.newFixedThreadPool(4)
        val channel = RemoteChannel(input, minBlock = 1024, maxBlock = 8192, maxCached = 1L shl 20, background = background)
        try {
            /** Reads [spans] at once, each through a stream of its own. */
            fun readAtOnce(spans: List<IntRange>) {
                val start = CountDownLatch(1)
                val jobs = spans.map { span ->
                    pool.submit(Callable {
                        start.await()
                        span to channel.streamAt(span.first.toLong(), (span.last + 1 - span.first).toLong()).use { it.readBytes() }
                    })
                }
                start.countDown()
                for (job in jobs) {
                    val (span, got) = job.get(Waits.LIVENESS_MS, TimeUnit.MILLISECONDS)
                    assertArrayEquals("$span", big.copyOfRange(span.first, span.last + 1), got)
                }
            }
            // Entries side by side, read at once, cover the file.
            val cuts = listOf(0) + List(11) { random.nextInt(1, big.size) }.sorted() + big.size
            readAtOnce(cuts.zipWithNext { a, b -> a until b }.filter { !it.isEmpty() })
            val asked = input.asked.size
            // Read again at other places, alone and at once: all of it is kept.
            readAtOnce(List(20) { random.nextInt(big.size - 50_000).let { at -> at until at + random.nextInt(1, 50_000) } })
            for (at in listOf(0, 77_777, 299_000)) {
                assertArrayEquals(big.copyOfRange(at, minOf(big.size, at + 40_000)), channel.streamAt(at.toLong(), 40_000).use { it.readBytes() })
            }
            assertEquals(input.asked.toList().drop(asked).toString(), asked, input.asked.size)
            // Once memory runs low, a stream keeps only the latest run: the file read again is asked for again.
            RemoteChannel.trim()
            assertArrayEquals(big, channel.streamAt(0, big.size.toLong()).use { it.readBytes() })
            assertTrue(input.asked.size > asked)
            channel.close()
        } finally {
            end(channel, pool, background)
        }
    }
}
