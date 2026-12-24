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
 * loads (a cloud folder) is waited for up to [answerMs], then taken as it is. A file
 * the app hands over as a plain file is read at any position; one handed over as a
 * pipe is read front to back ([seekable] false), and one whose size the app does not tell
 * either only as it comes ([stream]). Read-only; its free space is unknown.
 * The serving app taking the access back fails as [RemoteException.Reason.DENIED]
 * until the folder is picked again; the tree gone (or the app) as
 * [RemoteException.Reason.NO_SHARE].
 */
class DocFs(
    private val resolver: ContentResolver,
    private val tree: Uri,
    private val answerMs: () -> Long = { Remotes.answerMs },
    /** True when a file handed over can be read at any position; tests, whose pipes are files, stand in their own. */
    private val anyPosition: (FileChannel) -> Boolean = ::isSeekable
) : RemoteFs {
    private val rootId: String = DocumentsContract.getTreeDocumentId(tree)

    /** The document ids of the paths listed so far. */
    private val ids = ConcurrentHashMap<String, String>()

    /** Whether each file opened so far could be read at any position. */
    private val seeks = ConcurrentHashMap<String, Boolean>()

    /** One entry of a folder: its stat and the id the serving app gave it. */
    private class Row(val id: String, val stat: RemoteStat)

    override fun list(path: String): List<RemoteStat> =
        guard { rows(path) }?.map { it.stat } ?: throw RemoteException(RemoteException.Reason.MISSING, "No folder at $path")

    override fun stat(path: String): RemoteStat? {
        if (path.isEmpty()) return ROOT
        return guard { rows(parentOf(path)) }?.firstOrNull { it.stat.name == nameOf(path) }?.stat
    }

    override fun open(path: String): RemoteInput = guard {
        val fd = openFd(path)
        val channel = FileInputStream(fd.fileDescriptor).channel
        if (anyPosition(channel)) {
            seeks[path] = true
            FdInput(fd, channel)
        } else {
            seeks[path] = false
            val length = stat(path)?.size?.takeIf { it >= 0 }
            fd.close()
            length ?: throw LengthUnknown(path)
            StreamInput(length) { ParcelFileDescriptor.AutoCloseInputStream(guard { openFd(path) }) }
        }
    }

    override fun seekable(path: String): Boolean = seeks[path] ?: guard {
        openFd(path).use { anyPosition(FileInputStream(it.fileDescriptor).channel) }
    }.also { seeks[path] = it }

    override fun stream(path: String): InputStream = Piped(guard { openFd(path) })

    override fun space(): Pair<Long, Long>? = null

    override fun close() {}

    /**
     * The entries of the folder at [path]; null when no folder is there. A remembered id
     * the serving app no longer knows is found again by name from the folder above.
     */
    private fun rows(path: String): List<Row>? {
        val known = if (path.isEmpty()) rootId else ids[path]
        if (known != null) {
            children(known)?.let { return remember(path, it) }
            if (path.isEmpty()) throw RemoteException(RemoteException.Reason.NO_SHARE, "The folder is gone")
            forget(path)
        }
        val row = rows(parentOf(path))?.firstOrNull { it.stat.name == nameOf(path) && it.stat.isDirectory } ?: return null
        return children(row.id)?.let { remember(path, it) }
    }

    /** The file at [path], opened for reading; a remembered id gone stale is found again once. */
    private fun openFd(path: String): ParcelFileDescriptor {
        ids[path]?.let { id ->
            try {
                return openId(id)
            } catch (e: FileNotFoundException) {
                ids.remove(path)
            }
        }
        val row = rows(parentOf(path))?.firstOrNull { it.stat.name == nameOf(path) && !it.stat.isDirectory }
            ?: throw RemoteException(RemoteException.Reason.MISSING, "No file at $path")
        return try {
            openId(row.id)
        } catch (e: FileNotFoundException) {
            throw RemoteException(RemoteException.Reason.MISSING, "No file at $path", e)
        }
    }

    private fun openId(id: String): ParcelFileDescriptor =
        resolver.openFileDescriptor(DocumentsContract.buildDocumentUriUsingTree(tree, id), "r")
            ?: throw RemoteException(RemoteException.Reason.UNREACHABLE, "The serving app opened nothing")

    /**
     * The children of document [id]; null when the serving app knows no such folder, or
     * is gone. While the app says it is still loading them, waits for it to tell of
     * more, at most [answerMs] in all.
     */
    private fun children(id: String): List<Row>? {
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
                val rows = read(it)
                if (!loading) return rows
                val left = deadline - System.nanoTime() / 1_000_000
                if (left <= 0 || !changed.await(left, TimeUnit.MILLISECONDS)) return rows
            }
        }
    }

    /** The rows of [cursor], the first of each name only (an app may give two entries one name), a `/` in a name read as `_`. */
    private fun read(cursor: Cursor): List<Row> {
        val out = ArrayList<Row>(cursor.count)
        val seen = HashSet<String>()
        val idAt = cursor.getColumnIndex(Document.COLUMN_DOCUMENT_ID)
        val nameAt = cursor.getColumnIndex(Document.COLUMN_DISPLAY_NAME)
        val mimeAt = cursor.getColumnIndex(Document.COLUMN_MIME_TYPE)
        val sizeAt = cursor.getColumnIndex(Document.COLUMN_SIZE)
        val modifiedAt = cursor.getColumnIndex(Document.COLUMN_LAST_MODIFIED)
        if (idAt < 0 || nameAt < 0) return out
        while (cursor.moveToNext()) {
            val id = cursor.getString(idAt) ?: continue
            val name = cursor.getString(nameAt)?.replace('/', '_') ?: continue
            if (!seen.add(name)) continue
            val dir = mimeAt >= 0 && cursor.getString(mimeAt) == Document.MIME_TYPE_DIR
            val size = if (dir || sizeAt < 0 || cursor.isNull(sizeAt)) -1L else cursor.getLong(sizeAt)
            val modified = if (modifiedAt < 0 || cursor.isNull(modifiedAt)) 0L else cursor.getLong(modifiedAt)
            out += Row(id, RemoteStat(name, dir, if (dir) 0L else size, modified, 0L))
        }
        return out
    }

    private fun remember(path: String, rows: List<Row>): List<Row> {
        for (row in rows) ids[childOf(path, row.stat.name)] = row.id
        return rows
    }

    /** Forgets the ids at and below [path]. */
    private fun forget(path: String) {
        ids.keys.removeAll { it == path || it.startsWith("$path/") }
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
    private class FdInput(private val fd: ParcelFileDescriptor, private val channel: FileChannel) : RemoteInput {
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
