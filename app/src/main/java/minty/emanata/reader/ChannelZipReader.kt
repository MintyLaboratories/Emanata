package minty.emanata.reader

import minty.emanata.net.RemoteChannel
import org.apache.commons.compress.archivers.zip.UnicodePathExtraField
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipFile
import java.io.EOFException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.SeekableByteChannel
import java.nio.charset.Charset
import java.util.zip.CRC32
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipException

/**
 * Reads a zip/cbz archive from a channel it closes (a file on a share, in place):
 * the central directory first, then only the entries asked for. On a share ([RemoteChannel])
 * a stored or deflated entry is read at its place with its local header ([openAtPlace]),
 * apart from the channel's lock, so pages read at once never wait on each other. Other
 * entries go through Commons Compress: their local header is read under the channel's lock,
 * on which its streams serialize their reads, and the channel hears of their data as it is
 * about to be read whole. Names are read as UTF-8, which never fails, or
 * as their Unicode Path extra fields give them, and those not given as Unicode again in
 * the charset [charsetName] gives ([NameCharset.resolve]), as [ZipReader] reads them. A zip
 * with an encrypted entry does not open. Also reads the files [ZipReader] cannot ([ArchiveReader.open]).
 */
class ChannelZipReader(private val channel: SeekableByteChannel, charsetName: String) : ArchiveReader {
    /** The share's file, told of each entry about to be read whole. */
    private val remote = channel as? RemoteChannel

    private val zip: ZipFile = try {
        ZipFile.builder().setSeekableByteChannel(channel).setCharset(Charsets.UTF_8).setIgnoreLocalFileHeader(true).get()
    } catch (t: Throwable) {
        runCatching { channel.close() }
        throw t
    }

    private val native: List<ZipArchiveEntry>

    override val entries: List<ArchiveEntry>

    override val nameCharset: Charset

    init {
        try {
            native = zip.entries.asSequence().filter { !it.isDirectory }.toList()
            if (native.any { it.generalPurposeBit.usesEncryption() }) throw ZipException("Encrypted zip")
            // Skipping local headers, Commons Compress leaves Unicode Path extra fields unread.
            val unicode = native.map { unicodePath(it) }
            nameCharset = NameCharset.resolve(charsetName, {
                native.mapIndexed { i, e -> NameCharset.Raw(e.rawName ?: ByteArray(0), !unmarked(e) || unicode[i] != null, unicode[i]) }
            })
            val reread = nameCharset != Charsets.UTF_8
            entries = native.mapIndexed { i, e ->
                val name = unicode[i] ?: if (reread && unmarked(e) && e.rawName != null) String(e.rawName, nameCharset) else e.name
                ArchiveEntry(name, e.size, i, e.crc)
            }
        } catch (t: Throwable) {
            runCatching { zip.close() }
            throw t
        }
    }

    /** True when [e]'s name is stored as is, not marked UTF-8. */
    private fun unmarked(e: ZipArchiveEntry) = e.nameSource == ZipArchiveEntry.NameSource.NAME

    /** The name [e]'s Unicode Path extra field gives, when it was made for [e]'s stored name (its CRC-32); else null. */
    private fun unicodePath(e: ZipArchiveEntry): String? {
        val raw = e.rawName ?: return null
        if (!unmarked(e)) return null
        val field = e.getExtraField(UnicodePathExtraField.UPATH_ID) as? UnicodePathExtraField ?: return null
        val crc = CRC32().apply { update(raw) }.value
        return if (field.nameCRC32 == crc) field.unicodeName?.let { String(it, Charsets.UTF_8) } else null
    }

    override fun <T> read(entry: ArchiveEntry, block: (InputStream) -> T): T {
        val e = native[entry.index]
        if (remote != null && atPlace(e)) return openAtPlace(remote, e, entry.path).use(block)
        // Opening a stream reads the entry's local header with a seek and a read of their own,
        // into a buffer the zip shares across entries: both under the lock its streams take.
        val opened = synchronized(channel) { zip.getInputStream(e) }
        return opened.use { stream ->
            // Its data starts after its local header, found as the stream opens.
            remote?.expect(e.dataOffset, e.compressedSize)
            block(stream)
        }
    }

    override fun readHead(entry: ArchiveEntry, max: Int): ByteArray {
        val e = native[entry.index]
        if (remote == null || !atPlace(e)) return super.readHead(entry, max)
        // Deflated data that does not compress is a little longer than what it holds.
        return openAtPlace(remote, e, entry.path, most = max.toLong() + DEFLATE_SLACK_BYTES).use { BitmapUtils.readHead(it, max) }
    }

    /** On a share, once the channel keeps all [openAtPlace] reads for [entry], as it does the zip's end from opening it. */
    override fun atHand(entry: ArchiveEntry): Boolean {
        val e = native[entry.index]
        return remote == null || atPlace(e) && remote.keeps(e.localHeaderOffset, headGuess(e) + LOCAL_SLACK_BYTES + e.compressedSize)
    }

    /** True when [e] is read at its place ([openAtPlace]): stored or deflated, not encrypted, where the directory says. */
    private fun atPlace(e: ZipArchiveEntry): Boolean =
        (e.method == ZipEntry.STORED || e.method == ZipEntry.DEFLATED) && !e.generalPurposeBit.usesEncryption() &&
            e.localHeaderOffset >= 0 && e.compressedSize >= 0

    /** How long [e]'s local header is, its name and extra field as long as the directory's. */
    private fun headGuess(e: ZipArchiveEntry): Int = LOCAL_BYTES + (e.rawName?.size ?: 0) + e.centralDirectoryExtra.size

    /**
     * [e]'s data read at its place on the share ([RemoteChannel.streamAt]), its local header
     * with it: no shared position or buffer, so entries opened at once neither wait on nor
     * spoil each other. Deflated data is inflated as it streams. Only the first [most] bytes of
     * the data, as stored, are fetched and read.
     */
    private fun openAtPlace(remote: RemoteChannel, e: ZipArchiveEntry, path: String, most: Long = Long.MAX_VALUE): InputStream {
        val at = e.localHeaderOffset
        val length = minOf(e.compressedSize, most)
        // The local name and extra field are as long as the directory's, or a little longer (Info-ZIP's
        // timestamps): header and data in one fetch, the stream reaching LOCAL_SLACK_BYTES past the guess.
        val guess = headGuess(e)
        val first = remote.streamAt(at, guess + LOCAL_SLACK_BYTES + length)
        val data = try {
            val head = ByteArray(LOCAL_BYTES)
            readFully(first, head, path)
            val b = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN)
            if (b.getInt(0) != LOCAL_SIG) throw ZipException("No local header for $path")
            val skip = (b.getShort(26).toInt() and 0xFFFF) + (b.getShort(28).toInt() and 0xFFFF)
            if (skip <= guess + LOCAL_SLACK_BYTES - LOCAL_BYTES) {
                readFully(first, ByteArray(skip), path)
                Bounded(first, length)
            } else {
                first.close()
                remote.streamAt(at + LOCAL_BYTES + skip, length)
            }
        } catch (t: Throwable) {
            first.close()
            throw t
        }
        return if (e.method == ZipEntry.STORED) data else Inflating(data)
    }

    private fun readFully(stream: InputStream, into: ByteArray, path: String) {
        var n = 0
        while (n < into.size) {
            val r = stream.read(into, n, into.size - n)
            if (r < 0) throw EOFException("Zip ends inside $path")
            n += r
        }
    }

    /** The first [left] bytes of [input]; closing it closes [input]. */
    private class Bounded(private val input: InputStream, private var left: Long) : InputStream() {
        override fun read(): Int {
            if (left <= 0) return -1
            return input.read().also { if (it >= 0) left-- }
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (left <= 0) return -1
            return input.read(b, off, minOf(len.toLong(), left).toInt()).also { if (it > 0) left -= it }
        }

        override fun available(): Int = minOf(input.available().toLong(), left).toInt()

        override fun close() = input.close()
    }

    /** Inflates raw deflate data from [input]; its inflater is let go on close. */
    private class Inflating(input: InputStream) : InflaterInputStream(input, Inflater(true), INFLATE_BUFFER_BYTES) {
        private var ended = false

        // Raw deflate data may need one byte past its end to finish, as java.util.zip.ZipFile gives it.
        override fun fill() {
            if (ended) throw EOFException("Deflated data ends early")
            len = `in`.read(buf, 0, buf.size)
            if (len < 0) {
                buf[0] = 0
                len = 1
                ended = true
            }
            inf.setInput(buf, 0, len)
        }

        override fun close() {
            try {
                super.close()
            } finally {
                inf.end()
            }
        }
    }

    override fun close() {
        runCatching { zip.close() }
    }

    private companion object {
        const val LOCAL_SIG = 0x04034b50
        const val LOCAL_BYTES = 30

        /** How much longer than the directory's a local name and extra field may be and still come in the first fetch. */
        const val LOCAL_SLACK_BYTES = 1024
        const val INFLATE_BUFFER_BYTES = 64 * 1024

        /** How much longer than what it holds [readHead] takes deflated data to be at most. */
        const val DEFLATE_SLACK_BYTES = 1024
    }
}
