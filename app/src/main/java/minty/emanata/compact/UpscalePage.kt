package minty.emanata.compact

import minty.emanata.ai.UpscaleChain
import minty.emanata.ai.UpscaleRun
import minty.emanata.reader.ArchiveEntry
import minty.emanata.reader.ArchiveReader
import minty.emanata.reader.Decoders
import minty.emanata.reader.ImageHeaders
import minty.emanata.reader.ImageKind
import minty.emanata.util.Formats
import java.util.concurrent.CancellationException

/**
 * A page of a book to upscale as read before the work, nothing decoded: its [path] in the book
 * and [bytes], its size in pixels (0 x 0 where nothing tells), and whether it is [animated].
 * [content] tells its finished page ([UpscaledPages.contentOf]); null where not read whole.
 */
class UpscalePage(val path: String, val bytes: Long, val width: Int, val height: Int, val animated: Boolean, val content: String? = null) {
    /** What it goes through in [chain]; null for one kept as it is: too large, animated or unreadable. See-through ones are only told by their pixels. */
    fun runIn(chain: UpscaleChain): UpscaleRun? = if (animated || bytes > Compactor.MAX_PAGE_BYTES) null else chain.runOf(width, height)

    companion object {
        /**
         * The pages of the book [reader] holds, in the book's order, by their headers; each
         * whole with [whole], for its [content]. Null when it holds other archives, whose
         * pages Upscale does not reach. Throws [CancellationException] once not [alive]. Blocking.
         */
        fun readAll(reader: ArchiveReader, jxl: JxlCodec?, whole: Boolean, alive: () -> Boolean = { true }): List<UpscalePage>? {
            val entries = reader.entries
            if (entries.any { Formats.isArchiveName(it.path) && !FlatNames.isJunk(it.path) }) return null
            val order = Compactor.pagesOf(entries.map { it.path to it.size }).map { entries[it] }
            // In the archive's order: a solid one unpacks each page once.
            val read = order.sortedBy { it.index }.associateWith { entry ->
                if (!alive()) throw CancellationException("Stopped")
                read(reader, entry, jxl, whole)
            }
            return order.map(read::getValue)
        }

        private fun read(reader: ArchiveReader, entry: ArchiveEntry, jxl: JxlCodec?, whole: Boolean): UpscalePage = runCatching {
            // Copied as it is, whatever it holds.
            if (entry.size > Compactor.MAX_PAGE_BYTES) return@runCatching null
            fun all() = reader.read(entry) { it.readBytes() }
            var bytes = if (whole) all() else reader.readHead(entry, ImageHeaders.PREFIX_BYTES)
            var complete = whole || bytes.size < ImageHeaders.PREFIX_BYTES
            // A GIF's frames are told by all of it.
            if (!complete && ImageKind.sniff(bytes) == ImageKind.GIF) {
                bytes = all()
                complete = true
            }
            val size = runCatching { Decoders.headerSize(bytes.inputStream()) }.getOrNull() ?: Decoders.size(if (complete) bytes else all().also { bytes = it })
            UpscalePage(
                entry.path, entry.size.takeIf { it >= 0 } ?: bytes.size.toLong(), size?.get(0) ?: 0, size?.get(1) ?: 0,
                UpscaleWork.animated(bytes, jxl), if (whole) UpscaledPages.contentOf(bytes) else null
            )
        }.getOrNull() ?: UpscalePage(entry.path, entry.size.coerceAtLeast(0), 0, 0, false)
    }
}
