package minty.emanata.net

import minty.emanata.testing.Waits
import java.io.File
import java.io.RandomAccessFile

/**
 * A share served from a local folder [dir], counting what is asked of it; [offline]
 * makes every call fail as an unreachable host would, [refuse] as a host turning the
 * sign-in down would, and [slow] holds every call until it opens, as a host slow to
 * answer would. Changes go to [dir], unless [readOnly] or [refuses] turns them down; [step]
 * hears each call before and after it is made, and may throw as a call lost on the way would.
 */
class FakeRemoteFs(private val dir: File) : RemoteFs {
    @Volatile
    var offline = false

    @Volatile
    var slow: java.util.concurrent.CountDownLatch? = null

    /** When set, [slow] holds only reads of bytes in it, as a disk spun down under part of a file would. */
    @Volatile
    var slowReads: LongRange? = null

    /** How long [slow] holds a call at most, in real time: only so a test that never opens it still ends. */
    @Volatile
    var slowCapMs = Waits.LIVENESS_MS

    /** Files opened and not closed yet. */
    val openFiles = java.util.concurrent.atomic.AtomicInteger()

    /** Calls [slow] holds now. */
    val held = java.util.concurrent.atomic.AtomicInteger()

    @Volatile
    var refuse: RemoteException.Reason? = null

    @Volatile
    var readOnly = false

    /** Why each kind of change is refused, those refused only. */
    val refuses = java.util.concurrent.ConcurrentHashMap<Change, ChangeRefused.Why>()

    enum class Change { MKDIR, CREATE, RENAME, DELETE }

    /** Free and total bytes the share tells; null to tell none. */
    @Volatile
    var space: Pair<Long, Long>? = 3_000_000_000L to 8_000_000_000L

    /** Hears every change, listing, stat and open, by its paths, before it reaches the files and once it has. */
    @Volatile
    var step: (what: String, done: Boolean) -> Unit = { _, _ -> }

    private fun <T> stepped(what: String, block: () -> T): T {
        step(what, false)
        return block().also { step(what, true) }
    }

    /** The longest name files can be given, in bytes. */
    @Volatile
    var nameBytes = Int.MAX_VALUE

    /** Folders that are links, by their paths, though listed as folders. */
    val links = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    override fun isLink(path: String): Boolean {
        check()
        return path in links
    }

    /** Names the share cannot hold, known without asking it. */
    @Volatile
    var badName: (String) -> Boolean = { false }

    override fun checkName(path: String) {
        val name = path.substringAfterLast('/')
        if (badName(name)) throw ChangeRefused(ChangeRefused.Why.BAD_NAME, "Not a name here: $name", name)
    }

    private fun checkLength(path: String) {
        if (path.substringAfterLast('/').toByteArray().size > nameBytes) throw ChangeRefused(ChangeRefused.Why.BAD_NAME, "Name too long: $path")
    }

    /** Fails each write after this many bytes as a dropped network would, going [offline]; never when negative. */
    @Volatile
    var dropWritesAfter = -1L

    /** Calls made, offline ones too. */
    val tries: Int get() = triesMade.get()
    private val triesMade = java.util.concurrent.atomic.AtomicInteger()

    /** Calls that reached the host, failed or not. */
    val attempts: Int get() = attemptsMade.get()
    private val attemptsMade = java.util.concurrent.atomic.AtomicInteger()

    val lists: Int get() = listsMade.get()
    private val listsMade = java.util.concurrent.atomic.AtomicInteger()

    val stats: Int get() = statsMade.get()
    private val statsMade = java.util.concurrent.atomic.AtomicInteger()

    val bytesRead: Long get() = bytesGiven.get()
    private val bytesGiven = java.util.concurrent.atomic.AtomicLong()

    @Volatile
    var closed = false
        private set

    private fun at(path: String) = if (path.isEmpty()) dir else File(dir, path)

    /** Holds the call while [slow] does, unless it reads [count] bytes at [position] outside [slowReads]; then fails as set. */
    private fun check(position: Long = -1, count: Int = 0) {
        val reads = slowReads
        val holds = reads == null || position >= 0 && position <= reads.last && position + count > reads.first
        slow?.takeIf { holds }?.let {
            held.incrementAndGet()
            try {
                it.await(slowCapMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            } finally {
                held.decrementAndGet()
            }
        }
        triesMade.incrementAndGet()
        if (offline) throw RemoteException(RemoteException.Reason.UNREACHABLE)
        attemptsMade.incrementAndGet()
        refuse?.let { throw RemoteException(it, lasting = true) }
    }

    /** False to act as a server that lists files without their sizes. */
    @Volatile
    var tellsSizes = true

    private fun statOf(f: File) = RemoteStat(f.name, f.isDirectory, if (f.isDirectory) 0 else if (tellsSizes) f.length() else -1, f.lastModified(), f.lastModified() - 1000)

    override fun list(path: String): List<RemoteStat> = stepped("list $path") {
        check()
        listsMade.incrementAndGet()
        at(path).listFiles()?.map { statOf(it) } ?: throw RemoteException(RemoteException.Reason.MISSING, "Not a folder: $path")
    }

    /** Names listed without telling what they are, as a WebDAV server lists what it may not read. */
    val untold = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    override fun list(path: String, unread: (name: String) -> Unit): List<RemoteStat> {
        val (left, told) = list(path).partition { it.name in untold }
        left.forEach { unread(it.name) }
        return told
    }

    override fun stat(path: String): RemoteStat? = stepped("stat $path") {
        check()
        statsMade.incrementAndGet()
        at(path).takeIf { it.exists() }?.let { statOf(it) }
    }

    /** False to act as a server sending files only whole ([RemoteFs.seekable]). */
    var seekable = true

    override fun seekable(path: String): Boolean = seekable

    override fun open(path: String): RemoteInput {
        check()
        step("open $path", false)
        val raf = RandomAccessFile(at(path), "r")
        openFiles.incrementAndGet()
        val shut = java.util.concurrent.atomic.AtomicBoolean()
        return object : RemoteInput {
            override val length: Long = raf.length()

            override val modified: Long = at(path).lastModified()

            override fun read(position: Long, buffer: ByteArray, offset: Int, count: Int): Int {
                check(position, count)
                synchronized(raf) {
                    raf.seek(position)
                    val n = raf.read(buffer, offset, count)
                    if (n > 0) bytesGiven.addAndGet(n.toLong())
                    return n
                }
            }

            override fun close() {
                raf.close()
                if (shut.compareAndSet(false, true)) openFiles.decrementAndGet()
            }
        }
    }

    override fun space(): Pair<Long, Long>? {
        check()
        return space
    }

    private fun checkWrite(change: Change) {
        check()
        refuses[change]?.let { throw ChangeRefused(it) }
        if (readOnly) throw RemoteException(RemoteException.Reason.DENIED, "Read-only")
    }

    override fun mkdir(path: String) = stepped("mkdir $path") {
        checkWrite(Change.MKDIR)
        checkName(path)
        if (!at(path).mkdir()) throw java.io.IOException("Could not make $path")
    }

    override fun create(path: String, input: java.io.InputStream, length: Long) = stepped("create $path") {
        checkWrite(Change.CREATE)
        checkName(path)
        checkLength(path)
        val f = at(path)
        if (!f.createNewFile()) throw ChangeRefused(ChangeRefused.Why.TAKEN, "Already there: $path")
        val limit = dropWritesAfter
        if (limit >= 0) {
            f.outputStream().use { out -> out.write(input.readNBytes(limit.toInt())) }
            offline = true
            throw RemoteException(RemoteException.Reason.UNREACHABLE, "dropped")
        }
        f.outputStream().use { out ->
            val buffer = ByteArray(WRITE_BYTES)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                step("write $path", false)
                out.write(buffer, 0, n)
            }
        }
    }

    /** True to act as a server that copies files itself, [COPY_BYTES] at a time. */
    @Volatile
    var copies = false

    override fun copy(from: String, to: String, progress: (Long) -> Unit): Boolean {
        if (!copies) return false
        return stepped("copy $from $to") {
            checkWrite(Change.CREATE)
            RandomAccessFile(at(from), "r").use { input ->
                at(to).outputStream().use { out ->
                    val buffer = ByteArray(COPY_BYTES)
                    var at = 0L
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        at += n
                        progress(at)
                    }
                }
            }
            true
        }
    }

    override fun rename(from: String, to: String) = stepped("rename $from $to") {
        checkWrite(Change.RENAME)
        checkLength(to)
        if (at(to).exists()) throw ChangeRefused(ChangeRefused.Why.TAKEN, "Already there: $to")
        if (!at(from).renameTo(at(to))) throw java.io.IOException("Could not rename $from")
    }

    override fun delete(path: String) = stepped("delete $path") {
        checkWrite(Change.DELETE)
        if (!at(path).exists()) throw RemoteException(RemoteException.Reason.MISSING)
        if (!at(path).deleteRecursively()) throw java.io.IOException("Could not delete $path")
    }

    override fun remove(path: String) = stepped("remove $path") {
        checkWrite(Change.DELETE)
        if (!at(path).exists()) throw RemoteException(RemoteException.Reason.MISSING)
        if (!at(path).delete()) throw java.io.IOException("Could not delete $path")
    }

    override fun close() {
        closed = true
    }

    companion object {
        /** The bytes [create] writes at a time. */
        const val WRITE_BYTES = 64 * 1024

        /** The bytes [copy] copies at a time. */
        const val COPY_BYTES = 4 shl 20

        /**
         * False when [step]'s call [what] only reads: lost once made, it leaves the share, and the
         * caller, as when lost before it, so tries of every step need lose it once.
         */
        fun changes(what: String): Boolean = what.substringBefore(' ') !in setOf("list", "stat", "open")

        /** A share named [name] with id [id], as the form would make it. */
        fun share(id: String = "s1", name: String = "Share A") =
            Share(id, name, SharePath("nas.local", SharePath.DEFAULT_PORT, "books", ""), "user", "secret")
    }
}
