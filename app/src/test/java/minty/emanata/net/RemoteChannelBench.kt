package minty.emanata.net

import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.lang.management.ManagementFactory
import java.nio.ByteBuffer
import java.util.concurrent.Executor
import kotlin.random.Random

/**
 * Time and bytes allocated per read through [RemoteChannel] on the JVM, from a file in
 * memory, run ahead on the reading thread: a whole-file read, pages read whole through the
 * channel or through streams, and streams over runs the channel kept. Runs only with
 * EMANATA_BENCH set; results go to build/remote-channel-bench.txt.
 */
class RemoteChannelBench {
    /** [bytes] as a file on a share. */
    private class Bytes(private val bytes: ByteArray) : RemoteInput {
        override val length: Long = bytes.size.toLong()

        override fun read(position: Long, buffer: ByteArray, offset: Int, count: Int): Int {
            if (position >= bytes.size) return -1
            val n = minOf(count.toLong(), bytes.size - position).toInt()
            System.arraycopy(bytes, position.toInt(), buffer, offset, n)
            return n
        }

        override fun close() {}
    }

    private val inline = Executor { it.run() }
    private val file = Random(1).let { r -> ByteArray(FILE_BYTES) { r.nextInt().toByte() } }
    private val piece = ByteArray(PIECE_BYTES)

    /** The whole file read front to back in pieces, as a copy is. */
    private fun wholeFile(): Long {
        val channel = RemoteChannel(Bytes(file), background = inline, toEnd = true)
        var sum = 0L
        while (true) {
            val n = channel.read(piece, 0, piece.size)
            if (n < 0) break
            sum += piece[0]
        }
        channel.close()
        return sum
    }

    /** Each page expected, then read whole through the channel in pieces, as Commons Compress reads an entry. */
    private fun pagesThroughChannel(): Long {
        val channel = RemoteChannel(Bytes(file), background = inline)
        var sum = 0L
        val buffer = ByteBuffer.wrap(piece)
        for (start in 0L until FILE_BYTES step PAGE_BYTES.toLong()) {
            channel.expect(start, PAGE_BYTES.toLong())
            channel.position(start)
            var left = PAGE_BYTES
            while (left > 0) {
                buffer.clear().limit(minOf(left, piece.size))
                val n = channel.read(buffer)
                if (n < 0) break
                left -= n
                sum += piece[0]
            }
        }
        channel.close()
        return sum
    }

    /** Each page read whole through a stream of its own ([RemoteChannel.streamAt]). */
    private fun pagesThroughStreams(): Long {
        val channel = RemoteChannel(Bytes(file), background = inline)
        var sum = 0L
        for (start in 0L until FILE_BYTES step PAGE_BYTES.toLong()) {
            channel.streamAt(start, PAGE_BYTES.toLong()).use { s ->
                while (true) {
                    val n = s.read(piece, 0, piece.size)
                    if (n < 0) break
                    sum += piece[0]
                }
            }
        }
        channel.close()
        return sum
    }

    /** Pages the channel read and kept, read again through streams. */
    private fun streamsOverKeptRuns(): Long {
        val channel = RemoteChannel(Bytes(file), background = inline, maxCached = KEPT_FILE_BYTES.toLong())
        val pages = KEPT_FILE_BYTES / PAGE_BYTES
        for (p in 0 until pages) {
            channel.expect(p.toLong() * PAGE_BYTES, PAGE_BYTES.toLong())
            channel.position(p.toLong() * PAGE_BYTES)
            channel.read(ByteBuffer.allocate(1))
        }
        var sum = 0L
        repeat(4) {
            for (p in 0 until pages) {
                channel.streamAt(p.toLong() * PAGE_BYTES, PAGE_BYTES.toLong()).use { s ->
                    while (true) {
                        val n = s.read(piece, 0, piece.size)
                        if (n < 0) break
                        sum += piece[0]
                    }
                }
            }
        }
        channel.close()
        return sum
    }

    @Test
    fun readPaths() {
        assumeTrue("set EMANATA_BENCH to run", System.getenv("EMANATA_BENCH") != null)
        val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val gcs = ManagementFactory.getGarbageCollectorMXBeans()
        val cases = linkedMapOf(
            "whole file, 64 MB" to ::wholeFile,
            "pages through the channel, 64 x 1 MB" to ::pagesThroughChannel,
            "pages through streams, 64 x 1 MB" to ::pagesThroughStreams,
            "streams over kept runs, 4 x 16 x 1 MB" to ::streamsOverKeptRuns,
        )
        val ms = cases.keys.associateWith { DoubleArray(ROUNDS) }
        val mb = cases.keys.associateWith { DoubleArray(ROUNDS) }
        val gcMs = cases.keys.associateWith { LongArray(ROUNDS) }
        var sink = 0L
        repeat(WARM) { for (case in cases.values) sink += case() }
        // Cases interleaved round by round, so drift in the machine's load spreads over all of them.
        for (round in 0 until ROUNDS) {
            for ((name, case) in cases) {
                val id = Thread.currentThread().id
                val bytes0 = threads.getThreadAllocatedBytes(id)
                val gc0 = gcs.sumOf { it.collectionTime }
                val t0 = System.nanoTime()
                sink += case()
                ms.getValue(name)[round] = (System.nanoTime() - t0) / 1e6
                gcMs.getValue(name)[round] = gcs.sumOf { it.collectionTime } - gc0
                mb.getValue(name)[round] = (threads.getThreadAllocatedBytes(id) - bytes0) / 1048576.0
            }
        }
        val out = StringBuilder("RemoteChannel read paths, $ROUNDS rounds after $WARM warm-up (checksum $sink)\n")
        for (name in cases.keys) {
            val t = ms.getValue(name).sorted()
            val a = mb.getValue(name).sorted()
            out.append("%s: median %.1f ms (min %.1f, p90 %.1f, max %.1f); allocated median %.1f MB (min %.1f, max %.1f); GC %d ms in all\n".format(
                name, t[ROUNDS / 2], t[0], t[ROUNDS * 9 / 10], t.last(), a[ROUNDS / 2], a[0], a.last(), gcMs.getValue(name).sum()
            ))
        }
        System.getProperty("emanata.buildDir")?.let { File(it, "remote-channel-bench.txt").writeText(out.toString()) }
        println(out)
    }

    private companion object {
        const val FILE_BYTES = 64 shl 20
        const val KEPT_FILE_BYTES = 16 shl 20
        const val PAGE_BYTES = 1 shl 20
        const val PIECE_BYTES = 8192
        const val WARM = 5
        const val ROUNDS = 21
    }
}
