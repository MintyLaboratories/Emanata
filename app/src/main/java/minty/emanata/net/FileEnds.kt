package minty.emanata.net

import minty.emanata.data.BookIdBytes

/**
 * The first and last bytes of share files just read for their Book ID, as the ID's
 * bytes ([BookIdBytes]) hold them, so what opens such a file next (its cover, its
 * contents) starts from them instead of asking the share again ([RemoteChannel.open]).
 * Only the latest few are kept; one whose file changed since is never handed out: the server
 * says as it opens a file whether it still is the one read.
 */
object FileEnds {
    private const val KEPT = 16

    /** Each file's ID bytes with its size, the time it was listed with ([modified]) and the one its server told on opening it ([opened]), latest last. */
    private class Ends(val size: Long, val modified: Long, val opened: Long, val layout: ByteArray)

    private val kept = object : LinkedHashMap<String, Ends>(KEPT, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Ends>?) = size > KEPT
    }

    /** Keeps [layout], the ID bytes of the file at [path], of [size] and listed at [modified], read from it open as of [opened] ([RemoteInput.modified]). */
    fun put(path: String, size: Long, modified: Long, opened: Long, layout: ByteArray) {
        if (layout.size != BookIdBytes.length(size)) return
        synchronized(kept) { kept[path] = Ends(size, modified, opened, layout) }
    }

    /**
     * The parts of the file at [path] kept, as (file position, bytes) pairs, when it is open
     * at [size] and as of [opened] as it was then; empty otherwise, and where its server tells no time (0). The bytes are copies, the caller's to keep.
     */
    fun of(path: String, size: Long, opened: Long): List<Pair<Long, ByteArray>> {
        val ends = synchronized(kept) { kept[path] } ?: return emptyList()
        if (opened == 0L || ends.size != size || ends.opened != opened) return emptyList()
        return BookIdBytes.ranges(size).map { (position, offset, length) -> position to ends.layout.copyOfRange(offset, offset + length) }
    }

    /** The first bytes kept of the file at [path], up to [count], when it was listed at [size] and [modified]; null otherwise. */
    fun head(path: String, size: Long, modified: Long, count: Int): ByteArray? {
        val ends = synchronized(kept) { kept[path] } ?: return null
        if (ends.size != size || ends.modified != modified) return null
        val n = minOf(count.toLong(), ends.size, BookIdBytes.END_BYTES.toLong()).toInt()
        return ends.layout.copyOfRange(BookIdBytes.SIZE_BYTES, BookIdBytes.SIZE_BYTES + n)
    }

    /** Forgets the ends of what is at [path] and below it, changed there. */
    fun forget(path: String) = synchronized(kept) { kept.keys.removeAll { it == path || it.startsWith("$path/") } }

    /** Forgets everything kept. */
    fun clear() = synchronized(kept) { kept.clear() }
}
