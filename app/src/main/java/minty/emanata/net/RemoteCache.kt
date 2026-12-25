package minty.emanata.net

import minty.emanata.data.BookId
import minty.emanata.data.BookIds
import minty.emanata.util.CacheFiles
import minty.emanata.util.Formats
import minty.emanata.util.Hashes
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Local copies of files on shares, for what cannot be read in place: PDFs, loose images,
 * and books on servers that send files only whole. Kept under `cacheDir/network` by
 * the file's Book ID ([nameOf]), so a changed file is fetched again and a moved or copied
 * one is not. Pages unpacked
 * from solid archives read in place are kept beside them, a folder per book under
 * `cacheDir/network-pages` ([pagesOf]). The least recently used copies and folders go
 * once together they pass [limitBytes] (the "Network cache" setting).
 */
object RemoteCache {
    const val DIR = "network"
    const val PAGES_DIR = "network-pages"
    private const val PART_SUFFIX = ".part"
    private const val CHUNK_BYTES = 1 shl 20
    const val DEFAULT_LIMIT_BYTES = 2L * 1024 * 1024 * 1024

    /** How much the copies may take; set from the setting at startup and when it changes. */
    @Volatile
    var limitBytes: Long = DEFAULT_LIMIT_BYTES

    /** Copies being written or [held] and page folders in use now, by path, each with its users, so trimming leaves them be. */
    private val writing = HashMap<String, Int>()

    private fun hold(path: String) = synchronized(writing) { writing[path] = (writing[path] ?: 0) + 1 }

    private fun letGo(path: String) = synchronized(writing) {
        val left = (writing[path] ?: 0) - 1
        if (left > 0) writing[path] = left else writing -= path
    }

    fun dirIn(cacheDir: File) = File(cacheDir, DIR)

    fun pagesIn(cacheDir: File) = File(cacheDir, PAGES_DIR)

    /**
     * The folder pages unpacked from [file] are kept in, by its Book ID ([nameOf]), and by when it was [modified] where given, marked
     * as just used and held from trimming until [release]d as often as asked for. Blocking:
     * an unseen file's ends are read.
     */
    fun pagesOf(file: RemoteFile, cacheDir: File, modified: Long? = null): File {
        val stat = file.stat()
        val name = stat?.let { nameOf(file, it, read = true) } ?: pathName(file.path, file.path)
        val dir = File(pagesIn(cacheDir), if (modified == null) name else "$name.$modified")
        hold(dir.path)
        if (dir.isDirectory) touch(dir)
        return dir
    }

    /** Lets trimming take [pages], a folder from [pagesOf], again, an empty one going now, then trims what [cacheDir] keeps. */
    fun release(pages: File, cacheDir: File) {
        synchronized(writing) {
            letGo(pages.path)
            if (pages.path !in writing) pages.delete()
        }
        trim(dirIn(cacheDir))
    }

    /**
     * The local copy of [file] when one is complete; null otherwise. Touches no network,
     * so only a file whose Book ID is known finds its copy. Copies are stored only once
     * whole, so one of a file whose size is not listed counts.
     */
    fun cached(file: RemoteFile, cacheDir: File): File? {
        val stat = file.stat() ?: return null
        return copyOf(file, stat, dirIn(cacheDir), read = false).takeIf { whole(it, stat) }?.also { touch(it) }
    }

    /** What [block] gives for [file]'s local copy, kept from trimming meanwhile; null when there is none ([cached]). */
    fun <T : Any> withCopy(file: RemoteFile, cacheDir: File, block: (File) -> T): T? {
        val copy = cached(file, cacheDir) ?: return null
        hold(copy.path)
        try {
            // Trimmed just before it was held.
            return if (copy.isFile) block(copy) else null
        } finally {
            letGo(copy.path)
        }
    }

    /**
     * Keeps [copy], a local copy, from trimming until closed, for a reader that opens it anew for each read; null when it
     * is gone already.
     */
    fun held(copy: File): Closeable? {
        hold(copy.path)
        if (!copy.isFile) {
            letGo(copy.path)
            return null
        }
        val open = AtomicBoolean(true)
        return Closeable { if (open.compareAndSet(true, false)) letGo(copy.path) }
    }

    private fun whole(copy: File, stat: RemoteStat): Boolean = copy.isFile && (stat.size < 0 || copy.length() == stat.size)

    /**
     * The local copy of [file], fetched first when there is none: written aside and
     * renamed when whole. [progress] hears bytes done and the total; fetching stops,
     * throwing, once [canceled] turns true. A file found to be of another size as it opens, or of
     * none told, as one replaced since its catalog listed it, or written over while it was read, is
     * looked at anew, once. Blocking.
     */
    fun fetch(
        file: RemoteFile,
        cacheDir: File,
        canceled: () -> Boolean = { false },
        progress: (Long, Long) -> Unit = { _, _ -> }
    ): File = fetch(file, cacheDir, canceled, progress, again = true)

    private fun fetch(file: RemoteFile, cacheDir: File, canceled: () -> Boolean, progress: (Long, Long) -> Unit, again: Boolean): File {
        val stat = file.fresh() ?: throw IOException("Not found: ${file.name}")
        val dir = dirIn(cacheDir)
        val target = copyOf(file, stat, dir, read = true)
        if (whole(target, stat)) {
            touch(target)
            return target
        }
        if (stat.size > limitBytes) throw TooLargeException(stat.size, limitBytes)
        dir.mkdirs()
        val part = File.createTempFile(target.name, PART_SUFFIX, dir)
        hold(part.path)
        try {
            val opened = try {
                Remotes.open(file.path)
            } catch (e: LengthUnknown) {
                null
            }
            if (stat.size >= 0 && opened?.length != stat.size) {
                opened?.close()
                if (again) return fetch(file, cacheDir, canceled, progress, again = false)
                if (opened != null) throw IOException("Changed: ${file.name}")
            }
            // Read front to back in growing runs, the next fetched while one is written.
            if (opened == null) streamInto(part, file, stat, canceled, progress) else RemoteChannel(opened, minBlock = CHUNK_BYTES, toEnd = true).use { input ->
                // A size the listing left out comes with the file.
                val size = if (stat.size >= 0) stat.size else input.size()
                if (size > limitBytes) throw TooLargeException(size, limitBytes)
                trim(dir, limitBytes - size)
                part.outputStream().use { out ->
                    val buf = ByteArray(CHUNK_BYTES)
                    var done = 0L
                    while (done < size) {
                        if (canceled()) throw InterruptedIOException("Canceled")
                        val n = input.read(buf, 0, minOf(buf.size.toLong(), size - done).toInt())
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        progress(done, size)
                    }
                    if (done != size) throw IOException("Short read: ${file.name}")
                }
                if (!opened.isUnchanged()) {
                    if (again) return fetch(file, cacheDir, canceled, progress, again = false)
                    throw IOException("Changed: ${file.name}")
                }
            }
            val named = idNamed(file, stat, part, target)
            if (whole(named, stat)) {
                // The same book, copied before from elsewhere, or meanwhile.
                touch(named)
                return named
            }
            if (!part.renameTo(named) && !whole(named, stat)) {
                named.delete()
                if (!part.renameTo(named)) throw IOException("Could not store ${file.name}")
            }
            return named
        } finally {
            part.delete()
            letGo(part.path)
        }
    }

    /** Copies [file], whose length its server does not tell, into [part] as it comes, up to the limit; [progress] hears the size only listed, if any. */
    private fun streamInto(part: File, file: RemoteFile, stat: RemoteStat, canceled: () -> Boolean, progress: (Long, Long) -> Unit) {
        trim(part.parentFile!!, limitBytes - stat.about.coerceAtLeast(0))
        Remotes.stream(file.path).use { input ->
            part.outputStream().use { out ->
                val buf = ByteArray(CHUNK_BYTES)
                var done = 0L
                while (true) {
                    if (canceled()) throw InterruptedIOException("Canceled")
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    done += n
                    if (done > limitBytes) throw TooLargeException(done, limitBytes)
                    progress(done, if (stat.about >= done) stat.about else 0)
                }
            }
        }
    }

    /**
     * Deletes the least recently used copies in [dir], and folders of kept pages beside
     * it, until those left take at most [maxBytes]; ones being written or read are left be.
     */
    fun trim(dir: File, maxBytes: Long = limitBytes) {
        val busy = synchronized(writing) { writing.keys.toSet() }
        val copies = dir.listFiles()?.filter { it.isFile && it.path !in busy }.orEmpty().map { it to it.length() }
        val pages = File(dir.parentFile, PAGES_DIR).listFiles()?.filter { it.isDirectory && it.path !in busy }.orEmpty()
            .map { d -> d to d.walkTopDown().filter { it.isFile }.sumOf { it.length() } }
        var total = copies.sumOf { it.second } + pages.sumOf { it.second }
        for ((f, size) in (copies + pages).sortedBy { it.first.lastModified() }) {
            if (total <= maxBytes) break
            if (deleteUnused(f)) total -= size
        }
    }

    /** Deletes [f], a copy or a folder of kept pages, unless it is in use by now ([writing]); whether it did. */
    private fun deleteUnused(f: File): Boolean = synchronized(writing) { f.path !in writing && f.deleteRecursively() }

    /**
     * The name [file]'s copy or kept pages go by: a hash of its Book ID, found by reading its
     * ends when unknown and [read] says so; else, or found replaced then, of its path, size and time ([pathName]).
     */
    private fun nameOf(file: RemoteFile, stat: RemoteStat, read: Boolean): String {
        BookIds.load()
        val id = BookIds.known(file.path, stat.size, stat.modified) ?: if (read) BookIds.find(file)?.takeIf { file.stat()?.modified == stat.modified } else null
        return id?.let { nameOf(it) } ?: pathName(file.path, "${file.path}|${stat.size}|${stat.modified}")
    }

    /**
     * Where [part], the whole copy of [file] just fetched, is kept: [target], unless that is named by path as
     * the ID was unknown (a share sending files only whole is never read for it), or the file was replaced after its
     * ID was found: then the copy's own ID names it. A catalog may call its book by another ID than its file's.
     */
    private fun idNamed(file: RemoteFile, stat: RemoteStat, part: File, target: File): File {
        val id = try {
            BookIds.known(file.path, stat.size, stat.modified)?.takeIf { Remotes.isCatalog(file.path) || it == BookIds.peek(part) }
                ?: BookIds.ofCopy(file, stat.size, stat.modified, part)
        } catch (e: IOException) {
            return target
        }
        return File(target.parentFile, nameOf(id) + "." + target.name.substringAfterLast('.'))
    }

    /** The name the copy and kept pages of book [id] go by. */
    private fun nameOf(id: BookId): String = Hashes.sha256Hex("id:${id.hex}")

    /** The name what is kept of the file at [path], its Book ID unknown, goes by: its share, then a hash of [key]. */
    private fun pathName(path: String, key: String): String = CacheFiles.shareTag(path) + Hashes.sha256Hex(key)

    /**
     * Deletes the copies and kept pages in [cacheDir] of books [ids], as when they are deleted,
     * and of what is named by its path on share [shareId]; ones in use are left be.
     */
    fun forget(ids: Set<BookId>, cacheDir: File, shareId: String? = null) {
        val names = ids.mapTo(HashSet(), ::nameOf)
        for (dir in listOf(dirIn(cacheDir), pagesIn(cacheDir))) {
            for (f in dir.listFiles().orEmpty()) {
                val name = f.name.substringBefore('.')
                if (name in names || shareId != null && CacheFiles.ofShare(name, shareId)) deleteUnused(f)
            }
        }
    }

    private fun copyOf(file: RemoteFile, stat: RemoteStat, dir: File, read: Boolean): File {
        val ext = Formats.ext(file.name).ifEmpty { "bin" }
        return File(dir, nameOf(file, stat, read) + "." + ext)
    }

    /** Marks [copy] as just used, for trimming. */
    private fun touch(copy: File) {
        copy.setLastModified(System.currentTimeMillis())
    }

    /** A file larger than the whole cache may hold. */
    class TooLargeException(val size: Long, limit: Long) : IOException("File of $size bytes exceeds the network cache ($limit bytes)")
}
