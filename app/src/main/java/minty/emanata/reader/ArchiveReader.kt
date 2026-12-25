package minty.emanata.reader

import minty.emanata.net.RemoteChannel
import minty.emanata.net.RemoteFile
import minty.emanata.net.Remotes
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.charset.Charset

/**
 * A file inside an archive: its [path] in the archive, its uncompressed [size] (-1 when
 * unknown), and the [crc] (CRC-32) its contents must have, where the format stores one
 * its reader does not check itself (zip); -1 otherwise.
 */
class ArchiveEntry(val path: String, val size: Long, internal val index: Int, val crc: Long = -1)

/** Lists the files of one archive and streams their contents. */
interface ArchiveReader : Closeable {
    /** Files only; directories are left out. */
    val entries: List<ArchiveEntry>

    /**
     * False when reading an entry may unpack every entry stored before it (a solid
     * block), so reading out of [ArchiveEntry.index] order is costly.
     */
    val randomAccess: Boolean get() = true

    /** True for a solid archive (RAR, 7z), false for one known not to be; null where this reader cannot tell. */
    val solid: Boolean? get() = null

    /** True when [entries] ends early: what is stored past a damaged header cannot be listed, so the archive may hold more; or it is one volume of a set (RAR). */
    val incomplete: Boolean get() = false

    /** The charset its file names were read in, where the format leaves that open (zip, tar). */
    val nameCharset: Charset? get() = null

    /** Runs [block] on the contents of [entry]; implementations serialize this where the backend needs it. */
    fun <T> read(entry: ArchiveEntry, block: (InputStream) -> T): T

    /**
     * The whole contents of [entry] at once, where this reader can read them without a lock
     * or a stream (a stored zip entry); null to [read] them instead.
     */
    fun readWhole(entry: ArchiveEntry): ByteArray? = null

    /** The first [max] bytes of [entry], or all of a shorter one; a reader on a share fetches little more than them. */
    fun readHead(entry: ArchiveEntry, max: Int): ByteArray = read(entry) { BitmapUtils.readHead(it, max) }

    /** True when [read]ing [entry] is known to ask no share for anything: the archive is a local file, or what holds [entry] is here already. */
    fun atHand(entry: ArchiveEntry): Boolean = false

    /** The file holding [entry] alone, as it is, where it is one (a folder's file); null inside an archive. */
    fun looseFile(entry: ArchiveEntry): File? = null

    companion object {
        /**
         * Reader for [file] as [kind] (by default from its leading bytes), or null when it
         * is not an archive. One on a share is read in place, through a [RemoteChannel];
         * on a server that sends files only whole ([Remotes.seekable]) it throws. For one read
         * [sampled] (a few pages apart), nothing comes ahead past an entry ([RemoteChannel]).
         */
        fun open(
            file: File,
            charsetName: String,
            kind: ArchiveKind? = ArchiveKind.detect(file),
            sampled: Boolean = false
        ): ArchiveReader? = if (file is RemoteFile) inPlace(file, charsetName, kind, sampled) else when (kind) {
            ArchiveKind.ZIP -> zip(file, charsetName)
            ArchiveKind.RAR -> RarReader(file)
            ArchiveKind.SEVEN_ZIP -> SevenZipReader(file)
            ArchiveKind.TAR -> TarReader(file, charsetName)
            ArchiveKind.PDF, null -> null
        }

        /**
         * The platform's [java.util.zip.ZipFile] refuses a whole zip for one entry: a name with
         * ".." or a leading "/" (Android 14 and later), one stored twice, a compression method
         * other than deflate. [ChannelZipReader] reads those.
         */
        private fun zip(file: File, charsetName: String): ArchiveReader = try {
            ZipReader(file, charsetName)
        } catch (e: Exception) {
            try {
                ChannelZipReader(RandomAccessFile(file, "r").channel, charsetName)
            } catch (other: Exception) {
                throw e
            }
        }

        private fun inPlace(file: RemoteFile, charsetName: String, kind: ArchiveKind?, sampled: Boolean): ArchiveReader? {
            if (kind == null || kind == ArchiveKind.PDF) return null
            // A server sending files only whole would send this one again for each seek.
            if (!Remotes.seekable(file.path)) throw IOException("Not readable in place: ${file.name}")
            val channel = channelOf(file, sampled)
            return when (kind) {
                ArchiveKind.ZIP -> ChannelZipReader(channel, charsetName)
                ArchiveKind.RAR -> RarReader.inPlace(channel)
                ArchiveKind.SEVEN_ZIP -> closingOnFailure(channel) { SevenZipReader(channel) }
                ArchiveKind.TAR -> closingOnFailure(channel) {
                    // Each entry's header sits before its data: small fetches while walking them.
                    channel.seekBlock = RemoteChannel.HEADER_BLOCK_BYTES
                    TarReader(channel, charsetName).also { channel.seekBlock = RemoteChannel.MIN_BLOCK_BYTES }
                }
                ArchiveKind.PDF -> null
            }
        }

        /**
         * Share file [file] open. Where its server tells that it is no longer the one it was listed as, it
         * is looked at anew and opened again, so that what is kept of it goes by the file read.
         */
        private fun channelOf(file: RemoteFile, sampled: Boolean): RemoteChannel {
            repeat(REOPENS) {
                val listed = file.stat()
                val channel = RemoteChannel.open(file.path, entriesAhead = !sampled)
                if (listed == null || Remotes.isCatalog(file.path) || channel.isOf(listed)) return channel
                file.refresh()
                // Some servers tell other times as they send a file than as they list it.
                if (file.stat() == listed) return channel
                channel.close()
            }
            return RemoteChannel.open(file.path, entriesAhead = !sampled)
        }

        /** How often a file is opened again as it changes meanwhile. */
        private const val REOPENS = 3

        private inline fun closingOnFailure(channel: Closeable, open: () -> ArchiveReader): ArchiveReader = try {
            open()
        } catch (t: Throwable) {
            runCatching { channel.close() }
            throw t
        }
    }
}
