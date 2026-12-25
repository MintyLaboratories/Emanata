package minty.emanata.net

import android.content.ContentResolver
import android.database.ContentObserver
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A folder another app serves ([DocTree]), read through Android's document layer as a
 * share is read: paths are names below the [tree]'s top, found by listing each folder
 * on the way, the ids the serving app gave them remembered. A folder the app still
 * loads (a cloud folder) is waited for up to [answerMs], then listed as it is, what it lacks
 * not taken to be gone; nor is what the app says it failed to list, or lists without an id. A file
 * the app hands over as a plain file is read at any position; one handed over as a
 * pipe is read front to back ([seekable] false), and one whose size the app does not tell
 * either only as it comes ([stream]). Read-only; its free space is unknown.
 * The serving app taking the access back fails as [RemoteException.Reason.DENIED]
 * until the folder is picked again; the tree gone (or the app) as
 * [RemoteException.Reason.NO_SHARE]. One folder or file it refuses or fails to give, though it
 * lists it, fails alone.
 */
class DocFs(
    private val resolver: ContentResolver,
    private val tree: Uri,
    private val answerMs: () -> Long = { Remotes.answerMs },
    /** True when a file handed over can be read at any position; tests, whose pipes are files, stand in their own. */
    private val anyPosition: (FileChannel) -> Boolean = ::isSeekable
) : RemoteFs {
    private val rootId: String = DocumentsContract.getTreeDocumentId(tree)

    /** The document ids in the folders listed so far: by the folder's path, then by name. */
    private val ids = ConcurrentHashMap<String, Map<String, String>>()

    /** Whether each file opened so far could be read at any position. */
    private val seeks = ConcurrentHashMap<String, Boolean>()

    /** One entry of a folder: its stat and the id the serving app gave it. */
    private class Row(val id: String, val stat: RemoteStat)

    /** The entries of one folder: [rows]; [unread] names those left out, empty for one without a name; not [whole] when the app told of a part only, or could not list it. */
    private class Folder(val rows: List<Row>, val unread: List<String>, val whole: Boolean) {
        fun named(name: String): Row? = rows.firstOrNull { it.stat.name == name }
    }

    override fun list(path: String): List<RemoteStat> = list(path) {}

    /** [unread] hears each entry of a name taken already, or without a name or id. */
    override fun list(path: String, unread: (name: String) -> Unit): List<RemoteStat> {
        val folder = guard { folderAt(path) } ?: throw RemoteException(RemoteException.Reason.MISSING, "No folder at $path")
        folder.unread.forEach(unread)
        if (!folder.whole) unread(RemoteFs.ITSELF)
        return folder.rows.map { it.stat }
    }

    override fun stat(path: String): RemoteStat? = if (path.isEmpty()) ROOT else guard { rowAt(path) }?.stat

    override fun open(path: String): RemoteInput {
        guard { openAnywhere(path) }?.let { return it }
        // What its folder does not tell now, the file itself may still give.
        val length = try {
            stat(path)?.size
        } catch (e: RemoteException) {
            null
        }
        if (length == null || length < 0) throw LengthUnknown(path)
        return StreamInput(length) { ParcelFileDescriptor.AutoCloseInputStream(guard { openFd(path) }) }
    }

    /** The file at [path], read at any position; null when it comes as a pipe. */
    private fun openAnywhere(path: String): RemoteInput? {
        if (idAt(path) == null) rowAt(path)
        val before = modifiedNow(path)
        val fd = openFd(path)
        var input: RemoteInput? = null
        try {
            val channel = FileInputStream(fd.fileDescriptor).channel
            val anywhere = anyPosition(channel)
            seeks[path] = anywhere
            // Told otherwise after, the file may have been replaced on either side of opening it.
            if (anywhere) input = FdInput(fd, channel, before.takeIf { it == modifiedNow(path) } ?: 0)
            return input
        } finally {
            if (input == null) fd.close()
        }
    }

    /** When the file at [path] was modified, as the serving app tells of it alone now; 0 when it does not. */
    private fun modifiedNow(path: String): Long = idAt(path)?.let { id ->
        known {
            resolver.query(DocumentsContract.buildDocumentUriUsingTree(tree, id), arrayOf(Document.COLUMN_LAST_MODIFIED), null, null)?.use {
                val at = it.getColumnIndex(Document.COLUMN_LAST_MODIFIED)
                if (at >= 0 && it.moveToFirst()) it.getLong(at) else null
            }
        }
    } ?: 0

    override fun seekable(path: String): Boolean = seeks[path] ?: guard {
        openFd(path).use { anyPosition(FileInputStream(it.fileDescriptor).channel) }
    }.also { seeks[path] = it }

    override fun stream(path: String): InputStream = Piped(guard { openFd(path) })

    override fun space(): Pair<Long, Long>? = null

    override fun close() {}

    /**
     * The folder at [path]; null when none is there. A remembered id the serving app no
     * longer knows is found again by name from the folder above.
     */
    private fun folderAt(path: String): Folder? {
        if (path.isEmpty()) return remember(path, children(rootId) ?: throw RemoteException(RemoteException.Reason.NO_SHARE, "The folder is gone"))
        idAt(path)?.let { id ->
            known { children(id) }?.let { return remember(path, it) }
            forget(path)
        }
        val row = rowAt(path)?.takeIf { it.stat.isDirectory } ?: return null
        return remember(path, listed(path) { children(row.id) })
    }

    /** The entry at [path], as its folder is listed now; null when none is there. Throws when it was left out, or is missing from a folder that did not come whole. */
    private fun rowAt(path: String): Row? {
        val folder = folderAt(parentOf(path)) ?: return null
        val name = nameOf(path)
        return folder.named(name) ?: if (folder.whole && name !in folder.unread) null else throw failing("Not told of with its folder: $path")
    }

    /** The file at [path], opened for reading; a remembered id gone stale is found again once. */
    private fun openFd(path: String): ParcelFileDescriptor {
        idAt(path)?.let { id ->
            known { openId(id) }?.let { return it }
            forget(path)
        }
        val row = rowAt(path)?.takeIf { !it.stat.isDirectory } ?: throw RemoteException(RemoteException.Reason.MISSING, "No file at $path")
        return listed(path) { openId(row.id) }
    }

    /**
     * What [ask] gives for a remembered id; null when the serving app does not know it, or not in
     * this tree, any more: apps fail on one gone in ways of their own, the system's storage as on a wrong one.
     */
    private inline fun <T> known(ask: () -> T?): T? = try {
        ask()
    } catch (e: FileNotFoundException) {
        null
    } catch (e: RuntimeException) {
        null
    }

    /** What [ask] gives for the item at [path], just listed: refused, or not given, it fails alone. */
    private inline fun <T : Any> listed(path: String, ask: () -> T?): T = try {
        ask()
    } catch (e: RemoteException) {
        throw e
    } catch (e: SecurityException) {
        throw RemoteException(RemoteException.Reason.DENIED, e.message, e)
    } catch (e: IOException) {
        throw failing("Listed, but not given: $path", e)
    } catch (e: RuntimeException) {
        throw failing("Listed, but not given: $path", e)
    } ?: throw failing("Listed, but not given: $path")

    /** The serving app failing with one item, not with all of the tree. */
    private fun failing(message: String, cause: Throwable? = null) = RemoteException(RemoteException.Reason.UNREACHABLE, message, cause, oneFile = true)

    private fun openId(id: String): ParcelFileDescriptor? = resolver.openFileDescriptor(DocumentsContract.buildDocumentUriUsingTree(tree, id), "r")

    /**
     * The children of document [id]; null when the serving app knows no such folder, or
     * is gone. While the app says it is still loading them, waits for it to tell of
     * more, at most [answerMs] in all.
     */
    private fun children(id: String): Folder? {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, id)
        val deadline = System.nanoTime() / 1_000_000 + answerMs()
        while (true) {
            val cursor = resolver.query(uri, COLUMNS, null, null) ?: return null
            cursor.use {
                val loading = it.extras?.getBoolean(DocumentsContract.EXTRA_LOADING) == true
                val changed = CountDownLatch(1)
                if (loading) {
                    it.registerContentObserver(object : ContentObserver(null) {
                        override fun onChange(selfChange: Boolean) = changed.countDown()
                    })
                }
                val failed = it.extras?.getString(DocumentsContract.EXTRA_ERROR) != null
                val folder = read(it, whole = !loading && !failed)
                if (!loading) return folder
                val left = deadline - System.nanoTime() / 1_000_000
                if (left <= 0 || !changed.await(left, TimeUnit.MILLISECONDS)) return folder
            }
        }
    }

    /**
     * The rows of [cursor], the first of each name only (an app may give two entries one name), a `/`
     * or `\` in a name, which no path can hold, read as `_`. A size of 0 may stand for one not told.
     */
    private fun read(cursor: Cursor, whole: Boolean): Folder {
        val out = ArrayList<Row>(cursor.count)
        val unread = ArrayList<String>()
        val seen = HashSet<String>()
        val idAt = cursor.getColumnIndex(Document.COLUMN_DOCUMENT_ID)
        val nameAt = cursor.getColumnIndex(Document.COLUMN_DISPLAY_NAME)
        val mimeAt = cursor.getColumnIndex(Document.COLUMN_MIME_TYPE)
        val sizeAt = cursor.getColumnIndex(Document.COLUMN_SIZE)
        val modifiedAt = cursor.getColumnIndex(Document.COLUMN_LAST_MODIFIED)
        if (idAt < 0 || nameAt < 0) return Folder(out, unread, whole && cursor.count == 0)
        while (cursor.moveToNext()) {
            val id = cursor.getString(idAt)
            val name = cursor.getString(nameAt).orEmpty().replace('/', '_').replace('\\', '_')
            if (id == null || name.isEmpty() || !seen.add(name)) {
                unread += name
                continue
            }
            val dir = mimeAt >= 0 && cursor.getString(mimeAt) == Document.MIME_TYPE_DIR
            val size = if (dir || sizeAt < 0 || cursor.isNull(sizeAt)) -1L else cursor.getLong(sizeAt).takeIf { it > 0 } ?: -1L
            val modified = if (modifiedAt < 0 || cursor.isNull(modifiedAt)) 0L else cursor.getLong(modifiedAt)
            out += Row(id, RemoteStat(name, dir, if (dir) 0L else size, modified, 0L))
        }
        return Folder(out, unread, whole)
    }

    /** Keeps the ids in [folder], at [path]; those of what went by a name that is gone, or another item's now, are forgotten. */
    private fun remember(path: String, folder: Folder): Folder {
        val now = folder.rows.associate { it.stat.name to it.id }
        val before = ids[path].orEmpty()
        ids[path] = if (folder.whole) now else before + now
        for ((name, id) in before) if (now[name] != id && (folder.whole || name in now)) forgetIn(childOf(path, name))
        return folder
    }

    private fun idAt(path: String): String? = ids[parentOf(path)]?.get(nameOf(path))

    /** Forgets the ids at and below [path]. */
    private fun forget(path: String) {
        ids.computeIfPresent(parentOf(path)) { _, names -> names - nameOf(path) }
        forgetIn(path)
    }

    /** Forgets the ids below [path]. */
    private fun forgetIn(path: String) {
        if (ids.remove(path) != null) ids.keys.removeAll { it.startsWith("$path/") }
    }

    /**
     * Runs [block], a call to the serving app: the access taken back fails as
     * [RemoteException.Reason.DENIED] (lasting: picking the folder again is needed), the
     * app failing or gone as [RemoteException.Reason.UNREACHABLE].
     */
    private inline fun <T> guard(block: () -> T): T = try {
        block()
    } catch (e: RemoteException) {
        throw e
    } catch (e: LengthUnknown) {
        throw e
    } catch (e: SecurityException) {
        throw RemoteException(RemoteException.Reason.DENIED, e.message, e, lasting = true)
    } catch (e: IOException) {
        throw RemoteException(RemoteException.Reason.UNREACHABLE, e.message, e)
    } catch (e: RuntimeException) {
        throw RemoteException(RemoteException.Reason.UNREACHABLE, e.message, e)
    }

    /** A file the serving app handed over as a plain file: read at any position, from any thread. */
    private class FdInput(private val fd: ParcelFileDescriptor, private val channel: FileChannel, override val modified: Long) : RemoteInput {
        override val length: Long = channel.size()

        override fun read(position: Long, buffer: ByteArray, offset: Int, count: Int): Int {
            if (count == 0) return 0
            return channel.read(ByteBuffer.wrap(buffer, offset, count), position)
        }

        override fun close() = fd.close()
    }

    /** What the serving app sends of a file through [fd], to its end; the app failing on the way fails the read. */
    private class Piped(private val fd: ParcelFileDescriptor) : FilterInputStream(FileInputStream(fd.fileDescriptor)) {
        override fun read(): Int = super.read().also(::heard)

        override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also(::heard)

        private fun heard(n: Int) {
            if (n < 0) fd.checkError()
        }

        override fun close() = fd.close()
    }

    /**
     * A file only readable front to back, [length] bytes long: a read further on skips
     * ahead; one behind opens it again ([reopen]) and skips from its start.
     */
    internal class StreamInput(override val length: Long, private val reopen: () -> InputStream) : RemoteInput {
        private var stream: InputStream? = null
        private var at = 0L

        @Synchronized
        override fun read(position: Long, buffer: ByteArray, offset: Int, count: Int): Int {
            if (count == 0) return 0
            if (position >= length) return -1
            var input = stream
            if (input == null || position < at) {
                input?.close()
                input = reopen()
                stream = input
                at = 0
            }
            while (at < position) {
                val skipped = input.skip(position - at)
                if (skipped > 0) {
                    at += skipped
                    continue
                }
                if (input.read() < 0) return -1
                at++
            }
            val n = input.read(buffer, offset, count)
            if (n > 0) at += n
            return n
        }

        @Synchronized
        override fun close() {
            stream?.close()
            stream = null
        }
    }

    companion object {
        private val COLUMNS = arrayOf(
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED
        )

        private val ROOT = RemoteStat("", isDirectory = true, size = 0, modified = 0, created = 0)

        private fun parentOf(path: String) = path.substringBeforeLast('/', "")

        private fun nameOf(path: String) = path.substringAfterLast('/')

        private fun childOf(path: String, name: String) = if (path.isEmpty()) name else "$path/$name"

        /** True when [channel] can be read at any position: a plain file, not a pipe. */
        private fun isSeekable(channel: FileChannel): Boolean = try {
            channel.position(0)
            true
        } catch (e: IOException) {
            false
        }
    }
}
