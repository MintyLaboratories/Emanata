package minty.emanata.data

import android.content.Context
import androidx.annotation.VisibleForTesting
import minty.emanata.net.FileEnds
import minty.emanata.net.RemoteException
import minty.emanata.net.RemoteFile
import minty.emanata.net.RemoteInput
import minty.emanata.net.RemoteStat
import minty.emanata.net.Remotes
import minty.emanata.reader.BookDirection
import minty.emanata.util.Timing
import java.io.EOFException
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InterruptedIOException
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask

/**
 * Finds books' [BookId]s: from the [BookIndex] when a file's path, size and time were
 * seen before (no read), else by reading its ends ([BookIdBytes]) and hashing them,
 * which the index then remembers. A file being hashed is hashed once however many ask.
 * On a share both ends are asked for at once, one round trip, and kept a moment
 * ([FileEnds]) so opening the book next starts from them. A share that sends files
 * only whole ([Remotes.seekable]) is never read for an ID: there it comes from the
 * book's local copy once fetched ([ofCopy]), or for a catalog book read page by page
 * from what its catalog calls it ([Remotes.identity]).
 */
object BookIds {
    /** The hash IDs are made with; JVM tests set a pure-JVM one. */
    @Volatile
    @get:VisibleForTesting
    @set:VisibleForTesting
    var hasher: Xxh3? = null

    @Volatile
    private var index: BookIndex? = null

    /** IDs found while no index is set (before [init], as in JVM tests), by path, size and time; the latest few. */
    private val unindexed = object : LinkedHashMap<String, BookId>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, BookId>?) = size > UNINDEXED
    }
    private const val UNINDEXED = 1024

    /** Files being hashed now, by path, size and time, so a second ask waits for the first. */
    private val hashing = ConcurrentHashMap<String, FutureTask<Found>>()

    /** Reads a share file's other end while the asking thread reads the first. */
    private val ENDS: Executor by lazy {
        Executors.newCachedThreadPool { r -> Thread(r, "book-id-ends").apply { isDaemon = true } }
    }

    /** Remembers IDs in [context]'s [BookIndex] from now on. Cheap; called by every [Library]. */
    fun init(context: Context) {
        if (index == null) index = BookIndex(context.applicationContext)
    }

    /** Lets go of the index and closes its database; the next [init] opens it again. For an emulated process end ([android.app.Application.onTerminate]). */
    fun close() {
        index = null
        BookIndex.reset()
    }

    /** Forgets the context, the hasher and what was kept by ID this session; tests start each case anew. */
    @VisibleForTesting
    fun reset() {
        index = null
        hasher = null
        hashing.clear()
        synchronized(unindexed) { unindexed.clear() }
        FileEnds.clear()
        RemoteFile.forgetSent()
        BookDirection.forgetChecks()
    }

    private fun index(): BookIndex? = index

    /** Reads the index into memory, so [known] and [last] answer from it. Blocking; started at app start. */
    fun load() {
        index()?.load()
    }

    private fun hash(): Xxh3 = hasher ?: LibXxh3

    /** The XXH3-64 Book IDs are made with, for other hashes of the same kind (output marks). */
    val xxh3: Xxh3 get() = hash()

    /** The size and modification time of [file] as known now; null for a file on a share whose stat is not known. */
    private fun statOf(file: File): Pair<Long, Long>? =
        if (file is RemoteFile) file.stat()?.takeIf { !it.isDirectory }?.let { it.size to it.modified }
        else FileStat.of(file).takeIf { !it.isDirectory }?.let { it.size to it.lastModified }

    /** The ID of [file] when the index knows it at its size and time now: no read. Blocking: a stat, and the index's first [load]. */
    fun known(file: File): BookId? {
        val (size, modified) = statOf(file) ?: return null
        load()
        return known(file.absolutePath, size, modified)
    }

    /** The ID known for the file at [path] of [size] bytes modified at [modified]; null when unseen, changed since, or the index is not [load]ed yet. Never blocks. */
    fun known(path: String, size: Long, modified: Long): BookId? =
        index()?.get(path, size, modified) ?: synchronized(unindexed) { unindexed["$path|$size|$modified"] }

    /**
     * The ID last found for the file at [path], whatever its size and time then: no stat, no
     * read, so possibly of a file since replaced there. For counts, not for what is kept.
     */
    fun last(path: String): BookId? = index()?.last(path)

    /** The ID of [file]; null when it cannot be read. Blocking. */
    fun find(file: File): BookId? = try {
        of(file)
    } catch (e: IOException) {
        null
    }

    /**
     * The ID of [file]: known, else read and hashed now. Blocking; throws when it cannot be
     * read, as on a share sending files only whole before the book is fetched. A catalog may let
     * a book's pages be read but not its file: that one stands by what its catalog calls it.
     */
    @Throws(IOException::class)
    fun of(file: File): BookId = found(file).id

    /** An ID found; not [asListed] for a share file put in the place of the one listed before it was read. */
    private class Found(val id: BookId, val asListed: Boolean = true)

    private fun found(file: File): Found {
        val path = file.absolutePath
        val (size, modified) = statOf(file) ?: throw FileNotFoundException(path)
        load()
        known(path, size, modified)?.let { return Found(it) }
        return try {
            // Reading even its ends from such a share would stream the whole file, maybe twice.
            if (file is RemoteFile && !Remotes.seekable(path)) Found(kept(path, size, modified, byCatalog(file) ?: throw NotInPlaceException(path)))
            else hashed(file, size, modified)
        } catch (e: RemoteException) {
            Found((file as? RemoteFile)?.let { refused(it, e) } ?: throw e)
        }
    }

    /**
     * The ID of share file [file] as it was listed at [stat]: known, else read now; null when it cannot be read, or is
     * another file by then. Blocking.
     */
    fun find(file: RemoteFile, stat: RemoteStat): BookId? {
        load()
        known(file.path, stat.size, stat.modified)?.let { return it }
        val found = try {
            found(file)
        } catch (e: IOException) {
            return null
        }
        return found.id.takeIf { found.asListed && isStill(file, stat.size, stat.modified) }
    }

    /** True when share file [file] is still known as listed at [size] and [modified]; a size left out then may be told by now. */
    private fun isStill(file: RemoteFile, size: Long, modified: Long): Boolean =
        file.stat().let { it != null && it.modified == modified && (size < 0 || it.size == size) }

    /** Hashes [file], listed at [size] and [modified], or waits for whoever is at it. */
    private fun hashed(file: File, size: Long, modified: Long): Found {
        val key = "${file.absolutePath}|$size|$modified"
        val mine = FutureTask { hashNow(file, size, modified) }
        val task = hashing.putIfAbsent(key, mine) ?: mine
        if (task === mine) {
            try {
                mine.run()
            } finally {
                hashing.remove(key, mine)
            }
        }
        return try {
            task.get()
        } catch (e: ExecutionException) {
            throw e.cause as? IOException ?: IOException(e.cause)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException("Interrupted")
        }
    }

    /**
     * The ID of [file] as its contents are now, read and hashed, not remembered for its path (a
     * file about to be renamed). Blocking; a share sending files only whole sends it whole.
     */
    @Throws(IOException::class)
    fun peek(file: File): BookId = BookIdBytes.idOf(bytesOf(file, file.lastModified()), hash())

    /** True when share file [file] is book [id], read now ([peek]); then remembered for it as it is now ([RemoteFile.stat]). Blocking. */
    @Throws(IOException::class)
    fun isNow(file: RemoteFile, id: BookId): Boolean = (peek(file) == id).also { same -> if (same) file.stat()?.let { kept(file.path, it.size, it.modified, id) } }

    /** The ID of catalog book [file] as its catalog tells it ([Remotes.identity]): its file's own once a copy told, else one standing for it; null when it tells none. */
    private fun byCatalog(file: RemoteFile): BookId? = Remotes.identity(file.path)?.let { parseKey(it) ?: ofIdentity(it) }

    /**
     * The ID of catalog book [file] while its file alone is refused, with [e]: the last one found
     * for it, else [byCatalog]'s; null when [e] is about more than that, or its catalog tells
     * none. The refusal may pass, so this is kept for [last] only: [of] asks for the file again.
     */
    private fun refused(file: RemoteFile, e: RemoteException): BookId? {
        if (e.lasting || e.reason != RemoteException.Reason.DENIED && e.reason != RemoteException.Reason.MISSING) return null
        val id = byCatalog(file) ?: return null
        return last(file.path) ?: kept(file.path, REFUSED, 0, id)
    }

    /** The time an ID is kept under for a file just put on a share that no longer tells of it: no file has it, so the ID is found again once it does. */
    const val UNTOLD = -1L

    /** The size an ID found for a refused file is kept under: no file has it. */
    private const val REFUSED = -2L

    /** The ID standing for a catalog book whose file is not read, by what its catalog calls it. A copy of the file has another. */
    private fun ofIdentity(identity: String): BookId = "$IDENTITY$identity".toByteArray(Charsets.UTF_8).let { BookId(hash().hash(it, it.size)) }

    /**
     * The ID that stands for catalog book [file] while none of its file was read ([ofIdentity]);
     * null for a book whose file's own ID is known to its catalog, or that needs none.
     */
    fun standIn(file: RemoteFile): BookId? = Remotes.identity(file.path)?.takeIf { parseKey(it) == null }?.let(::ofIdentity)

    private const val IDENTITY = "catalog book\n"

    /** The cache key of [file]'s contents: its ID when it can be found, else its path, size and time. Blocking. */
    fun keyOf(file: File): String = keyOf(find(file)) ?: "${file.absolutePath}|${file.length()}|${file.lastModified()}"

    /** The cache key of what share file [file] held when it was listed at [stat], whatever took its place since ([find]). Blocking. */
    fun keyOf(file: RemoteFile, stat: RemoteStat): String = keyOf(find(file, stat)) ?: "${file.path}|${stat.size}|${stat.modified}"

    private fun keyOf(id: BookId?): String? = id?.let { "id:${it.hex}" }

    /** The ID a cache key made by [keyOf] holds; null for a key made without one. */
    fun parseKey(key: String): BookId? = if (key.startsWith("id:")) BookId.parse(key.substring(3)) else null

    /** Hashes [file], listed at [size] and [modified], and remembers the ID found, unless it is that of a share file put in its place since. */
    private fun hashNow(file: File, size: Long, modified: Long): Found {
        val layout = Timing.span("book id") { bytesOf(file, modified) }
        if (file is RemoteFile && !isStill(file, size, modified)) return Found(BookIdBytes.idOf(layout, hash()), asListed = false)
        return Found(remember(file.absolutePath, size, modified, layout))
    }

    /**
     * The ID of share file [file], listed at [size] and [modified], hashed from [copy], its
     * whole local copy just fetched, and remembered for [file]. Blocking.
     */
    @Throws(IOException::class)
    fun ofCopy(file: RemoteFile, size: Long, modified: Long, copy: File): BookId =
        remember(file.path, size, modified, localBytes(copy))

    /** The ID of [layout], the ID bytes of the file at [path] listed at [size] and [modified], remembered for it. */
    private fun remember(path: String, size: Long, modified: Long, layout: ByteArray): BookId {
        val id = BookIdBytes.idOf(layout, hash())
        // A file that changed while being read is not remembered under the stat taken before.
        // A size the listing left out and opening it told ([Remotes.open]) is the one it is known by from now on.
        if (size < 0 || sizeOf(layout) == size) kept(path, if (Remotes.cachedStat(path)?.size == sizeOf(layout)) sizeOf(layout) else size, modified, id)
        return id
    }

    /** [id], remembered for the file at [path] of [size] bytes modified at [modified]. */
    private fun kept(path: String, size: Long, modified: Long, id: BookId): BookId {
        val index = index()
        if (index != null) index.put(path, size, modified, id)
        else synchronized(unindexed) { unindexed["$path|$size|$modified"] = id }
        return id
    }

    /**
     * Remembers the file at [path], of [size] bytes modified at [modified], just copied from [source]
     * as that was then ([sourceSize], [sourceModified]), by [source]'s ID: the one known, else read
     * now where [source] is on the device; where nothing tells of [source] any more, the one known for it as it was. Where [source] changed since, or another file took the copy's
     * place, as its size tells, what is at [path] is read itself.
     * False when none tells. Blocking.
     */
    fun copied(source: File, sourceSize: Long, sourceModified: Long, path: String, size: Long, modified: Long): Boolean {
        if (sourceSize >= 0 && size >= 0 && size != sourceSize) return find(Remotes.file(path)) != null
        val now = statOf(source)
        if (now != null && (now.second != sourceModified || sourceSize >= 0 && now.first >= 0 && now.first != sourceSize)) return find(Remotes.file(path)) != null
        val id = known(source.absolutePath, sourceSize, sourceModified) ?: (if (now == null) null else known(source) ?: if (source is RemoteFile) null else find(source)) ?: return false
        kept(path, size, modified, id)
        return true
    }

    /** Runs [block], the IDs it finds on this thread written to the index together ([BookIndex.together]). Blocking. */
    fun <T> together(block: () -> T): T = index().let { if (it == null) block() else it.together(block) }

    /** What [of] throws for a book on a share that sends files only whole, not fetched yet. */
    class NotInPlaceException(path: String) : IOException("Not readable in place: $path")

    /** The bytes [file], listed at [modified], has its ID by ([BookIdBytes]), read now whether known or not. Blocking. */
    internal fun bytesOf(file: File, modified: Long): ByteArray = if (file is RemoteFile) remoteBytes(file, modified) else localBytes(file)

    /** The size a layout says its file had. */
    private fun sizeOf(layout: ByteArray): Long {
        var v = 0L
        for (i in BookIdBytes.SIZE_BYTES - 1 downTo 0) v = (v shl 8) or (layout[i].toLong() and 0xFF)
        return v
    }

    private fun localBytes(file: File): ByteArray = RandomAccessFile(file, "r").use { raf ->
        BookIdBytes.of(raf.length()) { position, into, offset, length ->
            raf.seek(position)
            raf.readFully(into, offset, length)
        }
    }

    /** Both ends of share file [file] asked for at once, kept in [FileEnds] for whatever opens it next; looked at anew where it was replaced since it was listed. */
    private fun remoteBytes(file: RemoteFile, modified: Long): ByteArray = Remotes.open(file.path).use { input ->
        val size = input.length
        val layout = BookIdBytes.start(size)
        val ranges = BookIdBytes.ranges(size)
        val others = ranges.drop(1).map { (position, offset, length) ->
            FutureTask { readAll(input, position, layout, offset, length) }.also { ENDS.execute(it) }
        }
        try {
            ranges.firstOrNull()?.let { (position, offset, length) -> readAll(input, position, layout, offset, length) }
        } finally {
            for (t in others) {
                try {
                    t.get()
                } catch (e: ExecutionException) {
                    throw e.cause as? IOException ?: IOException(e.cause)
                }
            }
        }
        FileEnds.put(file.path, size, modified, input.modified, layout)
        // A link is listed with its own time, not that of the file it points to: its ID is kept for the link as listed.
        if (file.stat()?.isLink != true) file.wasReplaced(size, input.modified)
        layout
    }

    private fun readAll(input: RemoteInput, position: Long, into: ByteArray, offset: Int, length: Int) {
        var n = 0
        while (n < length) {
            val r = input.read(position + n, into, offset + n, length - n)
            if (r < 0) throw EOFException("Ended at ${position + n}")
            n += r
        }
    }

    /** Re-points the IDs known for [old], renamed or moved by the app, to [new]. Blocking. */
    fun moved(old: String, new: String) {
        index()?.move(old, new)
    }

    /** Has the ID known for the file at [path] at [size] and [modified] stand for it at [newModified], the time it has where the app moved it. Blocking. */
    fun retold(path: String, size: Long, modified: Long, newModified: Long) {
        known(path, size, modified)?.let { kept(path, size, newModified, it) }
    }

    /** The IDs last found for [root], a file or folder, and everything below it. Blocking. */
    fun knownUnder(root: String): Set<BookId> = index()?.under(root).orEmpty()

    /**
     * For each of [ids], the path of a copy outside [root] the index knows of: a file on a
     * share the app still has, or one on the device still there and still that book. IDs without one are left out. Blocking.
     */
    fun elsewhere(ids: Set<BookId>, root: String): Map<BookId, String> =
        index()?.elsewhere(ids, root) { path, id -> if (Remotes.isRemote(path)) !Remotes.isOrphan(path) else isHere(path, id) }.orEmpty()

    /** True when the file at [path] on the device is book [id] still, read again where it changed; also when it cannot be read. Blocking. */
    private fun isHere(path: String, id: BookId): Boolean = File(path).let { file -> file.isFile && find(file).let { it == null || it == id } }

    /** For each of [ids], a path it was last found at that is [root], a file or folder, or below it. IDs without one are left out. Blocking. */
    fun within(ids: Set<BookId>, root: String): Map<BookId, String> = index()?.within(ids, root).orEmpty()

    /** For each of [ids], the path of a copy on the device that is still there. Blocking. */
    fun onDevice(ids: Set<BookId>): Map<BookId, String> = index()?.elsewhere(ids, Remotes.TOP, ::isHere).orEmpty()

    /** The size the file at [path] had when found to be book [id]; null when not known now. Never blocks. */
    fun sizeAt(path: String, id: BookId): Long? = index()?.sizeAt(path, id)

    /** The size each of [ids] was last found at, where the index has it. Blocking. */
    fun sizesOf(ids: Set<BookId>): Map<BookId, Long> = index()?.sizesOf(ids).orEmpty()

    /** Forgets every ID found but [keep]; each file is hashed again when next asked for. Blocking. */
    fun clear(keep: Set<BookId> = emptySet()) {
        index()?.clear(keep)
        synchronized(unindexed) { unindexed.clear() }
    }

    /** Forgets the IDs known for [root], deleted or replaced, and everything below it. Blocking. */
    fun removed(root: String) {
        index()?.remove(root)
    }
}
