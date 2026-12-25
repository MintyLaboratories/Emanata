package minty.emanata.reader

import minty.emanata.files.FileFault
import minty.emanata.net.RemoteException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.charset.Charset
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * A solid archive ([inner], where each entry unpacks those stored before it) read once,
 * front to back: an entry asked for unpacks every entry from where the last read stopped
 * up to it, and each is kept as a file under [dir], so it is read from there afterwards.
 * An entry on the way that cannot be read is gone by once one after it reads; until then the
 * pass stays before it, as the archive itself may be out of reach. An entry gone by
 * without a file (damaged, or its file since deleted) is unpacked anew from the archive and
 * kept. Entries kept by an earlier reader of the same [dir] count as read.
 * Closing closes [inner], then tells [onClosed]; the kept files stay, for the cache to trim.
 */
class ExtractingReader(
    private val inner: ArchiveReader,
    private val dir: File,
    private val onClosed: () -> Unit = {}
) : ArchiveReader {
    override val entries: List<ArchiveEntry> get() = inner.entries

    /** False: an entry not reached yet still unpacks those before it. */
    override val randomAccess: Boolean get() = false

    override val solid: Boolean? get() = inner.solid

    override val incomplete: Boolean get() = inner.incomplete

    override val nameCharset: Charset? get() = inner.nameCharset

    /** Entries in the order the archive stores them. */
    private val stored = inner.entries.sortedBy { it.index }

    /** Where in [stored] the pass stopped: entries before it were unpacked, or gone by. */
    private var next = 0

    /** Serializes the pass first come, first served: a page for the screen waits for the read under way, never a run of background reads. */
    private val lock = ReentrantLock(true)

    /** Entries this reader unpacked into files; for tests. */
    var unpacked = 0
        private set

    override fun <T> read(entry: ArchiveEntry, block: (InputStream) -> T): T {
        kept(entry)?.let { return it.inputStream().use(block) }
        lock.withLock {
            kept(entry)?.let { return it.inputStream().use(block) }
            val at = stored.indexOfFirst { it.index == entry.index }
            if (at >= next) {
                passTo(at)
            } else {
                try {
                    keep(entry)
                } catch (_: NotWritten) {
                    // No room for its file: straight from the archive.
                    return inner.read(entry, block)
                }
            }
        }
        val file = kept(entry) ?: throw IOException("Could not keep ${entry.path}")
        return file.inputStream().use(block)
    }

    /** Unpacks the entries from [next] to [at] of [stored] into files, and moves [next] past the last one read. */
    private fun passTo(at: Int) {
        var i = next
        var failed = false
        while (i <= at) {
            val e = stored[i]
            try {
                // Kept already by an earlier reader: the pass goes by without writing it again.
                if (kept(e) == null) keep(e) else inner.read(e) { }
                failed = false
                next = ++i
            } catch (x: NotWritten) {
                throw x.error
            } catch (x: IOException) {
                if (i == at || FileFault.chain(x).any { it is RemoteException }) throw x
                // After a second one in a row, only the entry asked for: each try unpacks from the start, or waits for a share.
                i = if (failed) at else i + 1
                failed = true
            }
        }
    }

    override fun atHand(entry: ArchiveEntry): Boolean = kept(entry) != null

    private fun fileOf(entry: ArchiveEntry) = File(dir, entry.index.toString())

    private fun kept(entry: ArchiveEntry): File? = fileOf(entry).takeIf { it.isFile }

    /** An entry's file could not be written, for [error]: nothing is told of the entry. */
    private class NotWritten(val error: IOException) : IOException(error)

    private inline fun <T> writing(call: () -> T): T = try {
        call()
    } catch (e: IOException) {
        throw NotWritten(e)
    }

    /** Unpacks [entry] into its file, written aside, apart from what other readers of [dir] write, and renamed once whole. */
    private fun keep(entry: ArchiveEntry) {
        dir.mkdirs()
        val target = fileOf(entry)
        val part = writing { File.createTempFile("entry${entry.index}-", ".part", dir) }
        try {
            inner.read(entry) { input ->
                writing { part.outputStream() }.use { out ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        writing { out.write(buffer, 0, n) }
                    }
                }
            }
            unpacked++
            // Another reader of the same archive may have kept it meanwhile.
            if (!part.renameTo(target) && !target.isFile) throw NotWritten(IOException("Could not keep ${entry.path}"))
        } finally {
            part.delete()
        }
    }

    private val closed = AtomicBoolean(false)

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try {
            inner.close()
        } finally {
            onClosed()
        }
    }
}
