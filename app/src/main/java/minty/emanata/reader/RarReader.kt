package minty.emanata.reader

import minty.emanata.files.FileProblem
import minty.emanata.net.RemoteChannel
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.NonWritableChannelException
import java.nio.channels.SeekableByteChannel
import java.nio.file.StandardOpenOption
import java.util.Objects
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** An archive the RAR reader turns down whatever it listed: encrypted, or a RAR 5 dictionary over 64 MiB. */
internal class RefusedRar(message: String) : IOException(message)

/**
 * Reads a rar/cbr archive, RAR 4 or 5, through libarchive ([LibArchive]) from [channel]: a local
 * file's, or a book's on a share ([remote]); the reader closes it.
 *
 * - libarchive walks headers only forward. In an archive that is not solid, each read opens a
 *   handle of its own on a view in which the main header is followed straight by the entry's
 *   ([Spliced]): one header read whatever the entry, and no unpacking memory held between reads.
 *   A solid archive keeps its handle going forward; an entry at or before the last one read
 *   reopens it and unpacks every entry up to it ([ExtractingReader] reads them in order).
 * - A solid RAR 5 is listed by its headers ([Rar5Headers]): libarchive would unpack it whole to
 *   list it. A solid RAR 4 is listed by libarchive jumping over each entry's data (its fork that
 *   reads solid RAR 4, LibarchivePin.cmake). libarchive cannot read RAR 5
 *   with a dictionary over 64 MiB: such an archive does not open.
 * - Paths use "/" whatever made the archive (RAR 4 stores "\"), as the other formats' do.
 * - A RAR 5 file stored as a reference to an identical one reads as that one. libarchive lists it
 *   without a size and gives it no contents, so such an archive too is listed by its headers.
 * - A header that cannot be read ends the listing, keeping the entries before it ([incomplete]);
 *   a share failing on the way fails it instead.
 *   libarchive takes a RAR 5 header reaching past the file's end for the archive's end, so what
 *   follows the last entry it lists is walked by its headers too.
 *   An archive without any, or with an encrypted entry, does not open (IOException).
 * - One volume of a set is [incomplete] too: the others hold the rest of the pages, one of them
 *   possibly split between two volumes. libarchive passes over the end of one begun in the volume before.
 * - An entry that ends before its size fails: libarchive ends a RAR 5 one cut short without an error.
 * - A damaged entry fails as [FileProblem.Kind.BROKEN]; what [channel] throws goes up as it is, and so does
 *   what libarchive says it cannot unpack.
 * - Reads are serialized, first come, first served: a libarchive handle is used by one thread
 *   at a time. Closing never waits: it closes the channel, so a read under way fails, and that
 *   read frees its handle when it ends.
 */
class RarReader private constructor(
    private val channel: SeekableByteChannel,
    private val remote: RemoteChannel?
) : ArchiveReader {
    /** Reads [file]. */
    constructor(file: File) : this(FileChannel.open(file.toPath(), StandardOpenOption.READ), null)

    private val engine: ArchiveEngine

    /** The signature and main header, which [Spliced] views put first; null for a solid archive or an unreadable main header. */
    private val prefix: ByteArray?

    override val solid: Boolean?

    /** False for a solid archive, where each entry unpacks those stored before it. */
    override val randomAccess: Boolean

    override val entries: List<ArchiveEntry>

    override val incomplete: Boolean

    override fun atHand(entry: ArchiveEntry): Boolean = remote == null

    /** The place of the header each entry's data follows among those libarchive walks (folders and links too): its own, or that of the entry it is a copy of. */
    private val ordinals: IntArray

    /** The path at each of [ordinals]. */
    private val stored: List<String>

    /** Where each of those headers starts, then the archive's size. */
    private val starts: LongArray

    /** Serializes reads first come, first served: a page for the screen waits for the read in progress, never a run of background reads. */
    private val lock = ReentrantLock(true)
    private var handle = 0L
    private var source: LibArchive.ChannelSource? = null

    /** The header [handle] is on: -1 before the first. */
    private var current = -1

    /** Counts the handles opened, so a stream outliving its handle is told apart. */
    private var generation = 0

    /** False once a [Spliced] view landed on another header or failed twice: reads walk from the start from then on. */
    private var splicing = true

    /** [Spliced] views that failed where the walk from the start then found the entry. */
    private var viewFailures = 0

    @Volatile
    private var closed = false

    /** Reads that went straight to their entry's header ([Spliced]); for tests and checks. */
    @Volatile
    var spliced = 0
        private set

    /** Reads whose [Spliced] view failed, walked from the start instead; for tests and checks. */
    @Volatile
    var unspliced = 0
        private set

    init {
        try {
            engine = LibArchive.engine ?: throw IOException("libarchive not loaded")
            // Each entry's header sits before its data: small fetches while walking them.
            remote?.seekBlock = RemoteChannel.HEADER_BLOCK_BYTES
            val head = readAt(0, RarMain.HEAD_BYTES)
            val main = RarMain.of(head)
            solid = main?.solid
            randomAccess = solid == false
            prefix = main?.takeIf { !it.solid && it.end <= MAX_PREFIX_BYTES }?.let { m ->
                if (m.end <= head.size) head.copyOf(m.end.toInt()) else readAt(0, m.end.toInt()).takeIf { it.size.toLong() == m.end }
            }
            val headers = ArrayList<Rar5Headers.Header>()
            // Runs one of the listings; false when it ended at a header that cannot be read. The share failing is no damage.
            fun toTheEnd(listing: () -> Unit): Boolean = try {
                listing()
                true
            } catch (e: IOException) {
                if (e is RefusedRar || remote?.failed == true || headers.none { it.file }) throw e
                false
            }
            var whole = toTheEnd { if (main?.version == 5 && main.solid) Rar5Headers.list(channel, headers) else list(headers, main?.version == 5) }
            // Without a size it may be a copy of another entry, which only its header tells.
            if (main?.version == 5 && !main.solid && headers.any { it.file && it.size < 0 }) {
                headers.clear()
                whole = toTheEnd { Rar5Headers.list(channel, headers) }
            }
            val files = ArrayList<ArchiveEntry>()
            // By path, the place of the header whose data each file has.
            val dataOf = HashMap<String, Int>()
            val places = ArrayList<Int>()
            for ((i, h) in headers.withIndex()) {
                if (!h.file) continue
                val path = pathOf(h.name)
                val at = if (h.copyOf == null) i else dataOf[pathOf(h.copyOf)]
                if (at == null) {
                    whole = false
                    continue
                }
                dataOf[path] = at
                files += ArchiveEntry(path, headers[at].size, files.size)
                places += at
            }
            entries = files
            incomplete = !whole || main?.volume == true
            ordinals = places.toIntArray()
            stored = places.map { pathOf(headers[it].name) }
            starts = LongArray(headers.size + 1) { if (it < headers.size) headers[it].start else channel.size() }
            remote?.seekBlock = RemoteChannel.MIN_BLOCK_BYTES
        } catch (t: Throwable) {
            runCatching { channel.close() }
            throw t
        }
    }

    /** Every header libarchive walks, into [into], unpacking nothing; throws for one it cannot read, [into] holding those before it. [rar5]: also for one it takes for the archive's end. */
    private fun list(into: MutableList<Rar5Headers.Header>, rar5: Boolean) {
        channel.position(0)
        val h = engine.open(LibArchive.ChannelSource(channel, HEADER_READ_BYTES), listing = true)
        try {
            val meta = LongArray(LibArchive.META_COUNT)
            while (true) {
                val name = try {
                    engine.next(h, meta)
                } catch (e: IOException) {
                    // libarchive turns down a RAR 5 dictionary over 64 MiB: the pages from there on would be lost.
                    if (e.message?.contains(DICT_REFUSED) == true) throw RefusedRar("Dictionary over 64 MiB")
                    throw e
                } ?: break
                if (meta[LibArchive.META_ENCRYPTED] != 0L) throw RefusedRar("Encrypted archive")
                into += Rar5Headers.Header(name, meta[LibArchive.META_SIZE], meta[LibArchive.META_TYPE] == LibArchive.TYPE_FILE, meta[LibArchive.META_POSITION])
            }
        } finally {
            engine.close(h)
        }
        if (rar5) Rar5Headers.list(channel, from = into.lastOrNull()?.start ?: 0)
    }

    override fun <T> read(entry: ArchiveEntry, block: (InputStream) -> T): T = read(entry, LibArchive.BLOCK_BYTES, Long.MAX_VALUE, block)

    /** In small reads, so none goes far past the head: its header and the read holding its last byte take [HEAD_SLACK_BYTES] at most. */
    override fun readHead(entry: ArchiveEntry, max: Int): ByteArray =
        read(entry, HEADER_READ_BYTES, max.toLong() + HEAD_SLACK_BYTES) { BitmapUtils.readHead(it, max) }

    /** Runs [block] on [entry], its data read [chunk] bytes at a time; [block] needs at most [most] bytes of the archive from its header on. */
    private fun <T> read(entry: ArchiveEntry, chunk: Int, most: Long, block: (InputStream) -> T): T = try {
        lock.withLock {
            if (closed) throw IOException("Closed")
            val ordinal = ordinals[entry.index]
            // On a share: its header and packed data, about to be read.
            remote?.expect(starts[ordinal], minOf(starts[ordinal + 1] - starts[ordinal], most))
            moveTo(ordinal, stored[entry.index])
            source?.chunk = chunk
            try {
                block(EntryStream(handle, generation, entry))
            } finally {
                // Not solid: the next read opens a handle of its own; this one's memory goes now.
                // Closed meanwhile: close() did not wait for this read, so its handle goes here.
                if (solid == false || closed) drop()
            }
        }
    } finally {
        // close() found the lock taken: whoever lets go of it last after closing frees the handle.
        if (closed) dropUnlessBusy()
    }

    /** Puts the handle on header [ordinal], which holds [path]. */
    private fun moveTo(ordinal: Int, path: String) {
        val p = prefix
        var viewFailed = false
        if (solid == false) {
            drop()
            if (splicing && p != null && starts[ordinal] > p.size) {
                try {
                    open(Spliced(channel, p, starts[ordinal]))
                    current = ordinal - 1
                    step(ordinal, path)
                    spliced++
                    return
                } catch (e: IOException) {
                    if (closed) throw e
                    drop()
                    viewFailed = true
                    // Another header where this one was listed: views cannot be trusted here.
                    if (e is Misplaced) splicing = false
                }
            }
        }
        if (handle == 0L || current >= ordinal) {
            drop()
            open(channel)
            current = -1
        }
        while (current < ordinal) step(ordinal, path)
        // The walk from the start found the entry the view did not; a second time, no more views.
        if (viewFailed) {
            unspliced++
            if (++viewFailures >= MAX_VIEW_FAILURES) splicing = false
        }
    }

    /** Opens a handle on [view] from its start. */
    private fun open(view: SeekableByteChannel) {
        view.position(0)
        // Headers only while walking an archive that is not solid; a solid one unpacks as it goes.
        val s = LibArchive.ChannelSource(view, if (solid == false) HEADER_READ_BYTES else LibArchive.BLOCK_BYTES)
        handle = engine.open(s)
        source = s
        generation++
    }

    /** Moves the handle to the next header, checking it holds [path] when it is header [ordinal]. */
    private fun step(ordinal: Int, path: String) {
        val meta = LongArray(LibArchive.META_COUNT)
        val name = native(path) { engine.next(handle, meta) } ?: run {
            drop()
            throw IOException("Entry $ordinal missing")
        }
        current++
        if (current == ordinal && pathOf(name) != path) {
            drop()
            throw Misplaced("Entry $ordinal is not where it was listed")
        }
    }

    /** The header reached is not the one listed there. */
    private class Misplaced(message: String) : IOException(message)

    /** Runs a native [call] on the way to or in the entry at [path], letting go of the handle when it fails: libarchive reads no further after an error. */
    private inline fun <T> native(path: String, call: () -> T): T {
        val from = source
        try {
            return call()
        } catch (t: Throwable) {
            drop()
            val damaged = t is IOException && from?.failed == false && !NOT_DAMAGE.containsMatchIn(t.message.orEmpty())
            throw if (damaged) FileProblem(FileProblem.Kind.BROKEN, path.substringAfterLast('/')).apply { initCause(t) } else t
        }
    }

    /** Closes the handle; the next read opens one anew. */
    private fun drop() {
        if (handle != 0L) engine.close(handle)
        handle = 0
        source = null
    }

    /** The data of [entry], the current one, on handle [h], while it is the one opened [opened]th. */
    private inner class EntryStream(private val h: Long, private val opened: Int, private val entry: ArchiveEntry) : InputStream() {
        private var given = 0L

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) <= 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            Objects.checkFromIndexSize(off, len, b.size)
            if (len == 0) return 0
            if (handle == 0L || generation != opened) throw IOException("Entry no longer open")
            return native(entry.path) {
                val n = engine.read(h, b, off, len)
                if (n < 0 && given < entry.size) throw IOException("Entry ends at $given of ${entry.size} bytes")
                n.also { if (it > 0) given += it }
            }
        }
    }

    private fun readAt(at: Long, count: Int): ByteArray {
        val buffer = ByteBuffer.allocate(count)
        channel.position(at)
        while (buffer.hasRemaining() && channel.read(buffer) >= 0) Unit
        return buffer.array().copyOf(buffer.position())
    }

    /** Never waits: a read under way fails on the closed channel and frees its handle itself. */
    override fun close() {
        closed = true
        runCatching { channel.close() }
        dropUnlessBusy()
    }

    /** Frees the handle unless a read holds the lock; that read frees it once it lets go. */
    private fun dropUnlessBusy() {
        if (!lock.tryLock()) return
        try {
            drop()
        } finally {
            lock.unlock()
        }
    }

    /** Whether a libarchive handle is open; for tests. */
    internal val holdsHandle: Boolean
        get() = lock.withLock { handle != 0L }

    companion object {
        /** How much libarchive reads at once while walking headers: a few, never a page's worth. */
        private const val HEADER_READ_BYTES = 8 * 1024

        /** What [readHead] may read of the archive past the bytes it returns. */
        private const val HEAD_SLACK_BYTES = 2 * HEADER_READ_BYTES

        /** The longest main header put before an entry's ([Spliced]); one longer is walked past instead. */
        private const val MAX_PREFIX_BYTES = 64L * 1024

        /** libarchive's error for a RAR 5 file header declaring a dictionary over 64 MiB (rar5.c). */
        private const val DICT_REFUSED = "Declared dictionary size is not supported"

        /** In libarchive's errors for a method it does not know, or memory it could not get. */
        private val NOT_DAMAGE = Regex("support|allocate", RegexOption.IGNORE_CASE)

        /** [Spliced] view failures, each followed by a walk that found the entry, before views stop. */
        private const val MAX_VIEW_FAILURES = 2

        /** [name] (UTF-8) with "/" as the only separator. */
        private fun pathOf(name: ByteArray): String = String(name, Charsets.UTF_8).replace('\\', '/')

        /** Reads the rar on a share through [channel], in place; the reader closes it. */
        fun inPlace(channel: RemoteChannel): RarReader = RarReader(channel, channel)

        /** Reads the rar [channel] holds; the reader closes it. */
        internal fun of(channel: SeekableByteChannel): RarReader = RarReader(channel, channel as? RemoteChannel)
    }
}

/**
 * [channel] as an archive in which [prefix] (its signature and main header) is followed
 * straight by its bytes from [from] on: to libarchive, the header at [from] comes first.
 * Read only; closing leaves [channel] open.
 */
internal class Spliced(private val channel: SeekableByteChannel, private val prefix: ByteArray, private val from: Long) : SeekableByteChannel {
    private var position = 0L

    override fun read(dst: ByteBuffer): Int {
        if (!dst.hasRemaining()) return 0
        if (position >= size()) return -1
        if (position < prefix.size) {
            val n = minOf(dst.remaining(), prefix.size - position.toInt())
            dst.put(prefix, position.toInt(), n)
            position += n
            return n
        }
        channel.position(from + position - prefix.size)
        val n = channel.read(dst)
        if (n > 0) position += n
        return n
    }

    override fun position(): Long = position

    override fun position(newPosition: Long): SeekableByteChannel {
        require(newPosition >= 0) { "Negative position" }
        position = newPosition
        return this
    }

    override fun size(): Long = prefix.size + (channel.size() - from).coerceAtLeast(0)

    override fun write(src: ByteBuffer): Int = throw NonWritableChannelException()

    override fun truncate(size: Long): SeekableByteChannel = throw NonWritableChannelException()

    override fun isOpen(): Boolean = channel.isOpen

    override fun close() = Unit
}
