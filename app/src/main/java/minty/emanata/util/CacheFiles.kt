package minty.emanata.util

import minty.emanata.net.Remotes
import java.io.File
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Cache files kept per book: named after the book ([nameOf]) so all of one book's are
 * found by listing their folder ([forget]), and kept under a size by dropping the least
 * recently used first ([trim]).
 */
object CacheFiles {
    /**
     * What the files of the book keyed [bookKey] start with: its Book ID's hex digits for a
     * key made from one (`id:` and the digits, as [minty.emanata.data.BookIds.keyOf]
     * makes), else a hash of the key, after its share's [shareTag] for a path on one. Only the
     * part before the first [ends] counts, so keys of a book's parts name their files after the book.
     */
    fun prefixOf(bookKey: String, ends: Char = '\u0000'): String {
        val book = bookKey.substringBefore(ends)
        val hex = book.removePrefix(ID_PREFIX)
        return if (book.startsWith(ID_PREFIX) && hex.length == 16 && hex.all { it in '0'..'9' || it in 'a'..'f' }) hex
        else shareTag(book) + Hashes.sha256Hex(book, bytes = 8)
    }

    /** What the names of files kept for [path], on a share, start with, so all of one share's are found ([ofShare]); empty off shares. */
    fun shareTag(path: String): String = Remotes.idOf(path)?.let(::tagOf).orEmpty()

    /** True when [name], a file's or its [prefixOf], is of something on share [shareId] ([shareTag]). */
    fun ofShare(name: String, shareId: String): Boolean = name.startsWith(tagOf(shareId))

    private fun tagOf(shareId: String) = "net_${shareId}_"

    /** The name of a file of book [bookKey] for [key]: the book's [prefixOf], then a hash of [key]. */
    fun nameOf(bookKey: String, key: String, ends: Char = '\u0000'): String = prefixOf(bookKey, ends) + "-" + Hashes.sha256Hex(key)

    /** Deletes the files in [dir] of the books whose [prefixOf] [goes], except those [keep] holds. */
    fun forget(dir: File, keep: (File) -> Boolean = { false }, goes: (String) -> Boolean) {
        dir.listFiles()?.filter { goes(it.name.substringBefore('-')) && !keep(it) }?.forEach { it.deleteRecursively() }
    }

    /**
     * Puts what [write] writes at [file], over one there, only once [write] says it is whole: an encoder
     * tells a full device by that alone. Returns whether it did; throws what [write] and the disk throw.
     */
    fun write(file: File, write: (OutputStream) -> Boolean): Boolean {
        file.parentFile?.mkdirs()
        // Its own name each time: two may write one file at once.
        val part = File("${file.path}.${System.nanoTime()}.part")
        try {
            if (!part.outputStream().use(write)) return false
            Files.move(part.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            return true
        } finally {
            part.delete()
        }
    }

    /** Marks [file] as just used, for [trim]. */
    fun touch(file: File) {
        file.setLastModified(System.currentTimeMillis())
    }

    /** The bytes [file] takes on disk: whole blocks of [BLOCK] bytes. */
    fun onDisk(file: File): Long = (file.length() + BLOCK - 1) / BLOCK * BLOCK

    /** The bytes the files in and below [dir] take on disk. */
    fun bytesUnder(dir: File): Long = dir.walkTopDown().filter { it.isFile }.sumOf { onDisk(it) }

    /**
     * Deletes the least recently used files directly in [dir] until those left take at
     * most [maxBytes] on disk ([onDisk]); files [keep] holds stay. Each file's time is read
     * once, so files touched meanwhile cannot upset the order; a failure leaves the rest.
     */
    fun trim(dir: File, maxBytes: Long, keep: (File) -> Boolean = { false }) {
        runCatching {
            val files = dir.listFiles()?.filter { it.isFile }.orEmpty().map { Used(it, onDisk(it), it.lastModified()) }
            var total = files.sumOf { it.bytes }
            if (total <= maxBytes) return
            for (u in files.sortedBy { it.at }) {
                if (total <= maxBytes) break
                if (!keep(u.file) && u.file.delete()) total -= u.bytes
            }
        }
    }

    /** A cache [file], the [bytes] it takes and when it was last used ([at]). */
    private class Used(val file: File, val bytes: Long, val at: Long)

    private const val ID_PREFIX = "id:"

    /** The usual file system block: a small file takes one whole. */
    const val BLOCK = 4096L
}
