package minty.emanata.reader

import minty.emanata.net.RemoteChannel
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarConstants
import org.apache.commons.compress.archivers.tar.TarFile
import java.io.File
import java.io.InputStream
import java.nio.channels.SeekableByteChannel
import java.nio.charset.Charset

/**
 * Reads a tar/cbt archive (via Apache Commons Compress). [TarFile] indexes the
 * headers once and then seeks straight to an entry's data, so pages open in any order.
 * Read [latin1] (for [NameCharset.AUTO]), names are read again in the charset found in them.
 * A hard link reads as the file it names, as tar stores a file's further names; so does a
 * symbolic link to a file in the archive. One that leads elsewhere reads as empty.
 */
class TarReader(
    private val tar: TarFile,
    latin1: Boolean = false,
    charset: Charset? = null,
    private val remote: RemoteChannel? = null
) : ArchiveReader {
    constructor(file: File, charsetName: String) : this(tarFile(file, encodingOf(charsetName)), charsetName == NameCharset.AUTO, charsetOf(charsetName))

    /** Reads the tar from [channel], which it closes; a [RemoteChannel] hears of each entry about to be read whole. */
    constructor(channel: SeekableByteChannel, charsetName: String) : this(
        TarFile(channel, TarConstants.DEFAULT_BLKSIZE, TarConstants.DEFAULT_RCDSIZE, encodingOf(charsetName), false),
        charsetName == NameCharset.AUTO,
        charsetOf(charsetName),
        channel as? RemoteChannel
    )

    /** Whose data each entry has: its own, or that of the file it is a link to. */
    private val native: List<TarArchiveEntry>

    override val entries: List<ArchiveEntry>

    override val nameCharset: Charset?

    init {
        try {
            val files = tar.entries.filter { it.isFile }
            val byName = HashMap<String, TarArchiveEntry>()
            // A link names a file stored before it.
            val held = files.map { e ->
                val file = if (e.isLink && e.size == 0L) byName[memberName(e.linkName)] ?: e else e
                file.also { byName[memberName(e.name)] = it }
            }
            // A symbolic link may name a file stored after it, or another link.
            native = held.map { e -> generateSequence(e) { if (it.isSymbolicLink) byName[pointedTo(it)] else null }.take(MAX_LINKS).last() }
            val names = files.map { it.name }
            val (read, found) = if (latin1) NameCharset.fromLatin1(names) else names to charset
            nameCharset = found
            entries = native.mapIndexed { i, e -> ArchiveEntry(read[i], e.size, i) }
        } catch (t: Throwable) {
            runCatching { tar.close() }
            throw t
        }
    }

    override fun atHand(entry: ArchiveEntry): Boolean = remote == null

    /** Entry streams share the file's channel position, so reads are serialized. */
    @Synchronized
    override fun <T> read(entry: ArchiveEntry, block: (InputStream) -> T): T = read(entry, Long.MAX_VALUE, block)

    @Synchronized
    override fun readHead(entry: ArchiveEntry, max: Int): ByteArray = read(entry, max.toLong()) { BitmapUtils.readHead(it, max) }

    /** Runs [block], which reads at most [most] bytes, on [entry]'s data. */
    private fun <T> read(entry: ArchiveEntry, most: Long, block: (InputStream) -> T): T {
        val e = native[entry.index]
        remote?.expect(e.dataOffset, minOf(e.size, most))
        return tar.getInputStream(e).use(block)
    }

    override fun close() {
        runCatching { tar.close() }
    }

    private companion object {
        /** Symbolic links followed from one to the next at most: they may lead in a circle. */
        const val MAX_LINKS = 8

        /** The member name symbolic link [e] points to, from its own folder; one no member has when it leads out of the archive. */
        fun pointedTo(e: TarArchiveEntry): String {
            if (e.linkName.startsWith("/")) return ""
            val path = ArrayList(memberName(e.name).split('/').dropLast(1))
            for (part in e.linkName.split('/')) when (part) {
                "", "." -> Unit
                ".." -> if (path.removeLastOrNull() == null) return ""
                else -> path += part
            }
            return path.joinToString("/")
        }

        fun memberName(name: String): String = name.removePrefix("./")

        fun tarFile(file: File, encoding: String): TarFile = try {
            TarFile(file, encoding)
        } catch (e: Exception) {
            TarFile(file)
        }

        /** The charset [charsetName] names; for [NameCharset.AUTO], none yet. */
        fun charsetOf(charsetName: String): Charset? =
            if (charsetName == NameCharset.AUTO) null else NameCharset.charset(charsetName) ?: Charsets.UTF_8

        /** The encoding the headers are read in: ISO-8859-1, byte for byte, for [NameCharset.AUTO]. */
        fun encodingOf(charsetName: String): String = (charsetOf(charsetName) ?: Charsets.ISO_8859_1).name()
    }
}
