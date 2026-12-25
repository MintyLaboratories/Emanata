package minty.emanata.net

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * The files of a [FakeSmbServer]'s share, in local folder [dir]: opened, read, written, listed,
 * renamed (never over another), stated, timed and deleted as the requests ask; a folder is
 * opened under the lease asked for, if any. [refuse] turns a
 * request down with the status it gives, by its label ([label]).
 */
internal class FakeSmbFiles(private val dir: File) {
    private class Open(var file: File, var deleteOnClose: Boolean, val asLink: Boolean, val session: Long) {
        var listed = false
    }

    private val open = ConcurrentHashMap<Long, Open>()
    private val nextId = AtomicLong(1)

    @Volatile
    var refuse: (String) -> Long? = { null }

    /**
     * Files and folders that are links, by their paths, holding what they point to: listed as
     * files and folders, as Samba does, and links only when opened as themselves. Deleting or
     * renaming a link only changes it here; one opened otherwise acts on what it points to.
     */
    val links = ConcurrentHashMap.newKeySet<String>()

    /** Reparse tags by path: of links listed as such, as Windows does, and of files stored another way. */
    val tags = ConcurrentHashMap<String, Long>()

    /** When links listed as such were modified themselves; null for as what they point to. */
    @Volatile
    var linkTime: Long? = null

    /** Files marked read-only, by their paths: renamed, but not deleted. */
    val marked = ConcurrentHashMap.newKeySet<String>()

    private val aside = AtomicLong()

    /** Puts [bytes] at [path] as another file, modified at [time]: handles open on the one before go on reading that, as on a server renaming one over the other. */
    fun replace(path: String, bytes: ByteArray, time: Long) {
        val file = File(dir, path)
        setAside(file)
        file.writeBytes(bytes)
        file.setLastModified(time)
    }

    /** Has the handles open on [file] go on reading what it holds now, whatever becomes of it. */
    private fun setAside(file: File) {
        val old = File(dir.parentFile, "gone-${aside.incrementAndGet()}")
        file.copyTo(old).setLastModified(file.lastModified())
        for (o in open.values) if (o.file == file) o.file = old
    }

    /** Deletes the file at [path]: handles open on it go on reading it. */
    fun delete(path: String) {
        val file = File(dir, path)
        setAside(file)
        check(file.delete()) { "Still read: $path" }
    }

    /** Renames the file or folder [from] to [to], where nothing is: handles open on it, or below it, follow. */
    fun move(from: String, to: String) {
        val old = File(dir, from)
        val new = File(dir, to)
        check(old.renameTo(new)) { "Still read: $from" }
        for (o in open.values) if (o.file.startsWith(old)) o.file = if (o.file == old) new else File(new, o.file.relativeTo(old).path)
    }

    /** Files and folders open now. */
    val handles: Int get() = open.size

    /** Lets go of what was open over [sessions], their connection gone. */
    fun ended(sessions: Set<Long>) {
        open.values.removeAll { it.session in sessions }
    }

    /** Free and total bytes the share tells. */
    @Volatile
    var space = 3_000_000_000L to 8_000_000_000L

    /** An answer: its status and body. */
    class Reply(val status: Long, val body: ByteArray = ByteArray(0))

    /** What request [r] does, as "write Shelf/a.cbz"; null for a command not about files. */
    fun label(command: Int, r: ByteBuffer): String? {
        val path = { at: Int -> open[r.getLong(BODY + at)]?.file?.let(::rel) ?: "?" }
        return when (command) {
            CREATE -> "open ${nameAt(r, 44, 46)}"
            CLOSE -> (if (open[r.getLong(BODY + 8)]?.deleteOnClose == true) "delete " else "close ") + path(8)
            FLUSH -> "flush ${path(8)}"
            READ -> "read ${path(16)}"
            WRITE -> "write ${path(16)}"
            QUERY_INFO -> "stat ${path(24)}"
            QUERY_DIRECTORY -> "list ${path(8)}"
            SET_INFO -> when (r.get(BODY + 3).toInt()) {
                RENAME -> "rename ${path(16)}"
                DISPOSITION -> "mark ${path(16)}"
                else -> "time ${path(16)}"
            }
            else -> null
        }
    }

    fun answer(command: Int, r: ByteBuffer): Reply {
        refuse(label(command, r)!!)?.let { return Reply(it) }
        if (command == CREATE) return create(r)
        val at = when (command) {
            CLOSE, FLUSH, QUERY_DIRECTORY -> 8
            QUERY_INFO -> 24
            else -> 16
        }
        val id = r.getLong(BODY + at)
        val o = open[id] ?: return Reply(FILE_CLOSED)
        return when (command) {
            CLOSE -> {
                open.remove(id)
                if (o.deleteOnClose) if (o.asLink) links -= rel(o.file) else o.file.delete()
                Reply(0, body(60) { putShort(60) })
            }
            FLUSH -> Reply(0, body(4) { putShort(4) })
            READ -> read(r, o)
            WRITE -> write(r, o)
            QUERY_INFO -> info(r, o)
            QUERY_DIRECTORY -> list(r, o)
            else -> set(r, o)
        }
    }

    private fun create(r: ByteBuffer): Reply {
        val name = nameAt(r, 44, 46)
        val file = if (name.isEmpty()) dir else File(dir, name)
        val disposition = r.getInt(BODY + 36)
        val options = r.getInt(BODY + 40)
        val wantsDir = options and DIRECTORY_FILE != 0
        val existed = file.exists()
        when {
            !existed && disposition == FILE_OPEN -> return Reply(NOT_FOUND)
            // As Samba answers a new file where a folder is.
            existed && disposition == FILE_CREATE -> return Reply(if (file.isDirectory && !wantsDir) IS_A_DIRECTORY else COLLISION)
            !existed && file.parentFile?.isDirectory != true -> return Reply(PATH_NOT_FOUND)
            !existed -> if (wantsDir) file.mkdir() else file.createNewFile()
            wantsDir && !file.isDirectory -> return Reply(NOT_A_DIRECTORY)
            options and NON_DIRECTORY_FILE != 0 && file.isDirectory -> return Reply(IS_A_DIRECTORY)
        }
        val id = nextId.getAndIncrement()
        open[id] = Open(file, options and DELETE_ON_CLOSE != 0, asLink = options and OPEN_REPARSE_POINT != 0 && name in links, r.getLong(40))
        val lease = if (file.isDirectory && r.get(BODY + 3) == LEASE) leaseKey(r) else null
        return Reply(0, body(if (lease == null) 88 else 88 + 24 + 52) {
            putShort(89).put(if (lease == null) 0 else LEASE.toInt()).put(0).putInt(if (existed) 1 else 2)
            repeat(4) { putLong(time(file)) }
            putLong(size(file)).putLong(size(file)).putInt(attributes(file)).putInt(0)
            putLong(id).putLong(id)
            if (lease == null) return@body
            // One create context, "RqLs": the lease granted, to read and keep open.
            putInt(BODY + 88).putInt(24 + 52)
            putInt(0).putShort(16).putShort(4).putShort(0).putShort(24).putInt(52).put(LEASE_CONTEXT).putInt(0)
            put(lease).putInt(3).putInt(0).putLong(0).put(ByteArray(16)).putShort(1).putShort(0)
        })
    }

    /** The key of the lease request [r] asks for. */
    private fun leaseKey(r: ByteBuffer): ByteArray {
        val at = (BODY..r.limit() - LEASE_CONTEXT.size).first { i -> LEASE_CONTEXT.indices.all { r.get(i + it) == LEASE_CONTEXT[it] } }
        return bytesAt(r, at + 8, 16)
    }

    private fun read(r: ByteBuffer, o: Open): Reply {
        val bytes = RandomAccessFile(o.file, "r").use { f ->
            f.seek(r.getLong(BODY + 8))
            val b = ByteArray(r.getInt(BODY + 4))
            val n = f.read(b)
            if (n <= 0) return Reply(END_OF_FILE)
            b.copyOf(n)
        }
        return Reply(0, body(16 + bytes.size) { putShort(17).put(80).put(0).putInt(bytes.size).putInt(0).putInt(0).put(bytes) })
    }

    private fun write(r: ByteBuffer, o: Open): Reply {
        val bytes = bytesAt(r, r.getShort(BODY + 2).toInt() and 0xFFFF, r.getInt(BODY + 4))
        RandomAccessFile(o.file, "rw").use { f ->
            f.seek(r.getLong(BODY + 8))
            f.write(bytes)
        }
        return Reply(0, body(16) { putShort(17).putShort(0).putInt(bytes.size).putInt(0).putInt(0) })
    }

    private fun set(r: ByteBuffer, o: Open): Reply {
        val at = r.getShort(BODY + 8).toInt() and 0xFFFF
        when (r.get(BODY + 3).toInt()) {
            RENAME -> {
                val target = File(dir, bytesAt(r, at + 20, r.getInt(at + 16)).toString(Charsets.UTF_16LE).replace('\\', '/'))
                if (o.asLink) {
                    links -= rel(o.file)
                    links += rel(target)
                    return Reply(0, body(2) { putShort(2) })
                }
                val caseOnly = target.path.equals(o.file.path, ignoreCase = true)
                if (target.exists() && !caseOnly) return Reply(COLLISION)
                if (!o.file.renameTo(target)) return Reply(ACCESS_DENIED)
                o.file = target
            }
            DISPOSITION -> if (rel(o.file) in marked) return Reply(CANNOT_DELETE) else o.deleteOnClose = r.get(at).toInt() != 0
            BASIC -> {
                r.getLong(at + 16).takeIf { it > 0 }?.let { o.file.setLastModified(it / 10_000 - EPOCH_MS) }
                val attributes = r.getInt(at + 32)
                if (attributes != 0 && attributes and READ_ONLY == 0) marked -= rel(o.file)
            }
            else -> return Reply(NOT_SUPPORTED)
        }
        return Reply(0, body(2) { putShort(2) })
    }

    private fun info(r: ByteBuffer, o: Open): Reply {
        val kind = r.get(BODY + 3).toInt()
        val f = o.file
        val basic: ByteBuffer.() -> Unit = {
            repeat(4) { putLong(time(f)) }
            val stored = tags[rel(f)].let { it != null && it != LINK_TAG }
            putInt(if (o.asLink) LINK else attributes(f) or (if (rel(f) in marked) READ_ONLY else 0) or if (stored) LINK else 0).putInt(0)
        }
        val standard: ByteBuffer.() -> Unit = {
            putLong(size(f)).putLong(size(f)).putInt(1).put(0).put(if (f.isDirectory) 1 else 0).putShort(0)
        }
        val data = if (r.get(BODY + 2).toInt() == FILE_SYSTEM) {
            body(32) { putLong(space.second / UNIT).putLong(space.first / UNIT).putLong(space.first / UNIT).putInt(1).putInt(UNIT.toInt()) }
        } else when (kind) {
            BASIC -> body(40, basic)
            STANDARD -> body(24, standard)
            ALL -> {
                val name = rel(f).replace('/', '\\').toByteArray(Charsets.UTF_16LE)
                body(100 + name.size) {
                    basic()
                    standard()
                    putLong(0).putInt(0).putInt(0).putLong(0).putInt(0).putInt(0).putInt(name.size).put(name)
                }
            }
            else -> return Reply(NOT_SUPPORTED)
        }
        return Reply(0, buffer(data))
    }

    private fun list(r: ByteBuffer, o: Open): Reply {
        if (o.listed) return Reply(NO_MORE_FILES)
        o.listed = true
        val pattern = nameAt(r, 24, 26)
        val files = o.file.listFiles().orEmpty().filter { pattern.isEmpty() || pattern == "*" || it.name.equals(pattern, ignoreCase = true) }.sortedBy { it.name }
        if (files.isEmpty()) return Reply(NOT_FOUND_FILE)
        val entries = files.map { f ->
            val name = f.name.toByteArray(Charsets.UTF_16LE)
            body((104 + name.size + 7) / 8 * 8) {
                putInt(0).putInt(0)
                val tag = tags[rel(f)]
                val own = linkTime?.takeIf { tag == LINK_TAG }?.let { (it + EPOCH_MS) * 10_000 }
                repeat(4) { putLong(own ?: time(f)) }
                val told = if (tag == LINK_TAG) 0 else size(f)
                putLong(told).putLong(told).putInt(attributes(f) or if (tag != null) LINK else 0).putInt(name.size).putInt((tag ?: 0).toInt())
                put(0).put(0).put(ByteArray(24)).putShort(0).putLong(0).put(name)
            }
        }
        for (e in entries.dropLast(1)) ByteBuffer.wrap(e).order(ByteOrder.LITTLE_ENDIAN).putInt(0, e.size)
        return Reply(0, buffer(entries.reduce { a, b -> a + b }))
    }

    private fun buffer(data: ByteArray) = body(8 + data.size) { putShort(9).putShort(72).putInt(data.size).put(data) }

    private fun body(size: Int, fill: ByteBuffer.() -> Unit): ByteArray =
        ByteArray(size).also { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).fill() }

    private fun nameAt(r: ByteBuffer, offset: Int, length: Int): String =
        bytesAt(r, r.getShort(BODY + offset).toInt() and 0xFFFF, r.getShort(BODY + length).toInt() and 0xFFFF).toString(Charsets.UTF_16LE).replace('\\', '/')

    private fun bytesAt(r: ByteBuffer, at: Int, count: Int) = ByteArray(count).also { b -> for (i in b.indices) b[i] = r.get(at + i) }

    private fun rel(f: File) = f.relativeTo(dir).path.replace('\\', '/')

    private fun size(f: File) = if (f.isDirectory) 0 else f.length()

    private fun time(f: File) = (f.lastModified() + EPOCH_MS) * 10_000

    private fun attributes(f: File) = if (f.isDirectory) 0x10 else 0x80

    private fun ByteBuffer.putShort(v: Int): ByteBuffer = putShort(v.toShort())

    private fun ByteBuffer.put(v: Int): ByteBuffer = put(v.toByte())

    companion object {
        /** Where a request's body starts. */
        private const val BODY = 64

        /** From 1601 to 1970. */
        private const val EPOCH_MS = 11_644_473_600_000L
        private const val UNIT = 4096L

        private const val CREATE = 5
        private const val CLOSE = 6
        private const val FLUSH = 7
        private const val READ = 8
        private const val WRITE = 9
        private const val QUERY_DIRECTORY = 14
        private const val QUERY_INFO = 16
        private const val SET_INFO = 17

        /** The oplock level that says a lease is asked for, and the name of the context asking. */
        private const val LEASE = 0xFF.toByte()
        private val LEASE_CONTEXT = "RqLs".toByteArray(Charsets.US_ASCII)

        private const val FILE_OPEN = 1
        private const val FILE_CREATE = 2
        private const val DIRECTORY_FILE = 0x1
        private const val NON_DIRECTORY_FILE = 0x40
        private const val DELETE_ON_CLOSE = 0x1000
        private const val OPEN_REPARSE_POINT = 0x200000
        private const val LINK = 0x400
        private const val READ_ONLY = 0x1

        /** The reparse tags of a symbolic link, of a deduplicated file, and of a file and a folder tiered to a cloud. */
        const val LINK_TAG = 0xA000000CL
        const val DEDUPLICATED_TAG = 0x80000013L
        const val TIERED_TAG = 0x8000001EL
        const val TIERED_FOLDER_TAG = 0x90000027L

        private const val FILE_SYSTEM = 2
        private const val BASIC = 4
        private const val STANDARD = 5
        private const val RENAME = 10
        private const val DISPOSITION = 13
        private const val ALL = 18

        const val ACCESS_DENIED = 0xC0000022L
        const val DISK_FULL = 0xC000007FL
        const val CANNOT_DELETE = 0xC0000121L
        const val NAME_INVALID = 0xC0000033L
        const val IS_A_DIRECTORY = 0xC00000BAL
        private const val NOT_FOUND = 0xC0000034L
        private const val PATH_NOT_FOUND = 0xC000003AL
        private const val NOT_FOUND_FILE = 0xC000000FL
        private const val NO_MORE_FILES = 0x80000006L
        private const val COLLISION = 0xC0000035L
        private const val NOT_A_DIRECTORY = 0xC0000103L
        private const val END_OF_FILE = 0xC0000011L
        private const val FILE_CLOSED = 0xC0000128L
        const val NOT_SUPPORTED = 0xC00000BBL
    }
}
