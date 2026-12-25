package minty.emanata.net

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msdtyp.FileTime
import com.hierynomus.mserref.NtStatus
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.msfscc.fileinformation.FileBasicInformation
import com.hierynomus.msfscc.fileinformation.FileStandardInformation
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2CreateOptions
import com.hierynomus.mssmb2.SMB2Dialect
import com.hierynomus.mssmb2.SMB2Packet
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.mssmb2.messages.SMB2Echo
import com.hierynomus.mssmb2.messages.SMB2ReadRequest
import com.hierynomus.mssmb2.messages.SMB2ReadResponse
import com.hierynomus.security.bc.BCSecurityProvider
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.auth.NtlmAuthenticator
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.connection.SequenceWindow
import com.hierynomus.smbj.session.SMB2GuestSigningRequiredException
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskShare
import android.util.Log
import minty.emanata.util.Timing
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.lang.reflect.Field
import java.util.EnumSet
import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import com.hierynomus.smbj.share.File as SmbFile

/**
 * A [Share] over SMB 2 or 3 (SMBJ): the dialect is negotiated, never SMB1; signing
 * and encryption are used as the server requires, or everything encrypted or nothing sent
 * with [Share.encrypt]; NTLM signs in, without a user
 * name anonymously, else as a guest, else anonymously over SMB 2 ([open]). One
 * connection per share, its own even beside another share on the same host, made on
 * first use and made again silently when it drops. Kept signed in while unused, echoed
 * every [KEEPALIVE_MS], so coming back to the share within [IDLE_MS] signs in no more;
 * closed after [IDLE_MS] without use while no file is open, or [OPEN_IDLE_MS] while one
 * is (it opens again when next read), so nothing goes over the network for long unless
 * the share is browsed or read. A sign-in, guest or share the host turned down is not
 * tried again until [retry]; a host that could not be reached, not for
 * [Remotes.QUIET_MS]; so callers waiting to connect meanwhile fail at once. Long reads
 * keep several requests in flight ([Pipelined]), over a second connection too while
 * they go on ([Lane]). Idle checks run on [checks] as [schedule] says their time has come.
 */
class SmbFs(
    private val share: Share,
    private val clock: () -> Long = System::currentTimeMillis,
    private val checks: Executor = CHECKS,
    private val schedule: (delayMs: Long, task: () -> Unit) -> Unit = { delayMs, task -> TIMER.schedule(Runnable(task), delayMs, TimeUnit.MILLISECONDS) }
) : RemoteFs {
    private val where = share.path as? SharePath ?: throw IllegalArgumentException("Not an SMB share: $share")

    /** Guards the fields below; never held across network I/O, so [close] never waits on it. */
    private val lock = Any()

    /** Serializes connecting, so one sign-in at a time is under way. */
    private val connecting = Any()

    private var client: SMBClient? = null
    private var connection: Connection? = null
    private var session: Session? = null
    private var disk: DiskShare? = null
    private var lastUsed = 0L
    private var lastEcho = 0L

    /** The [Remotes.answerMs] the connection was made with. */
    private var answerMs = 0L

    /** Calls and reads under way ([busy]); a connection is made anew for another [Remotes.answerMs] only with one alone. */
    private var underWay = 0
    private val inputs = HashSet<SmbInput>()

    /** The second connection for long reads ([Lane]), made when one is wanted; none while battery saver holds back read-ahead. */
    private val lanes = Lanes(
        make = ::makeLane,
        shut = { l: Lane -> shut(l.parts, lost = true) },
        answerMsOf = { it.answerMs },
        run = checks,
        schedule = ::later,
        thrifty = { RemoteChannel.thrifty }
    )

    /** True while [idleCheck] is scheduled. */
    private var checking = false

    @Volatile
    private var closed = false

    /** Why connecting last failed, and when by [clock]. */
    private var failure: RemoteException? = null
    private var failedAt = 0L

    /** True once only an anonymous session over SMB 2 let the app in ([open]): later connections go straight to it. */
    @Volatile
    private var overSmb2 = false

    /** True once only encrypting let the app in ([open]): later connections encrypt from the start. */
    @Volatile
    private var encrypted = false

    override fun list(path: String): List<RemoteStat> = Timing.span("smb list") {
        call { d ->
            d.list(smbPath(path))
                .filter { it.fileName != "." && it.fileName != ".." }
                .map {
                    val link = isLink(it.fileAttributes, it.eaSize)
                    val dir = isDirectory(it.fileAttributes)
                    // The size listed for a link is its own, not that of the file it points to.
                    RemoteStat(it.fileName, dir, if (link && !dir) -1 else it.endOfFile, millis(it.lastWriteTime), millis(it.creationTime), link)
                }
        }
    }

    /** What a link points to is told, so nothing found this way is one. */
    override fun stat(path: String): RemoteStat? = try {
        call { d ->
            val info = d.getFileInformation(smbPath(path))
            val basic = info.basicInformation
            val dir = info.standardInformation.isDirectory || isDirectory(basic.fileAttributes)
            RemoteStat(
                path.substringAfterLast('/'), dir, if (dir) 0 else info.standardInformation.endOfFile,
                millis(basic.lastWriteTime), millis(basic.creationTime)
            )
        }
    } catch (e: RemoteException) {
        if (e.reason != RemoteException.Reason.MISSING) throw e
        null
    } catch (e: ChangeRefused) {
        // Nothing can be there.
        if (e.why != ChangeRefused.Why.BAD_NAME) throw e
        null
    }

    override fun open(path: String): RemoteInput {
        return SmbInput(path, call { d -> opened(d, path) }).also { synchronized(lock) { inputs += it } }
    }

    override fun space(): Pair<Long, Long>? = call { d ->
        val info = d.shareInformation
        if (info.totalSpace <= 0) null else info.freeSpace to info.totalSpace
    }

    /** After a failure SMB 3 is tried first again: the host may no longer speak SMB 2. */
    override fun retry() {
        synchronized(lock) {
            if (failure != null) overSmb2 = false
            failure = null
        }
    }

    /**
     * Refused beyond [SharePath.validName]: a dot or space at the end, which Windows drops and
     * Samba lists under a made-up name.
     */
    override fun checkName(path: String) {
        val name = path.substringAfterLast('/')
        if (!SharePath.validName(name) || name.endsWith('.') || name.endsWith(' ')) throw badName(path)
    }

    private fun badName(path: String) = path.substringAfterLast('/').let { ChangeRefused(ChangeRefused.Why.BAD_NAME, "Not a name here: $it", it) }

    /** Runs [block], which names a new item [path]; the server turning the name down says which. */
    private inline fun <T> naming(path: String, block: () -> T): T = try {
        block()
    } catch (e: ChangeRefused) {
        throw if (e.why == ChangeRefused.Why.BAD_NAME) badName(path) else e
    }

    override fun mkdir(path: String) = naming(path) {
        checkName(path)
        val p = smbPath(path)
        change({ d -> d.folderExists(p) }) { d -> d.mkdir(p) }
    }

    /**
     * Written in [WRITE_BYTES] pieces, each marking the connection as used; never repeated, as
     * [input] is consumed. On the server's disk ([flush]) and closed before it counts as written: a
     * server may tell only then what it could not store.
     */
    override fun create(path: String, input: InputStream, length: Long) = busy {
        checkName(path)
        val file = naming(path) {
            once { d ->
                d.openFile(
                    smbPath(path), EnumSet.of(AccessMask.GENERIC_WRITE), EnumSet.of(FileAttributes.FILE_ATTRIBUTE_NORMAL),
                    SMB2ShareAccess.ALL, SMB2CreateDisposition.FILE_CREATE, EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE)
                )
            }
        }
        try {
            val buffer = ByteArray(WRITE_BYTES)
            var at = 0L
            var flushed = 0L
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                if (n == 0) continue
                once { file.write(buffer, at, 0, n) }
                at += n
                if (at - flushed >= FLUSH_BYTES) {
                    flush(file)
                    flushed = at
                }
            }
            flush(file)
        } catch (e: Throwable) {
            runCatching { file.close() }
            throw e
        }
        once { file.close() }
    }

    /** Has the server store what [file] was written on its disk, where it takes such a request. */
    private fun flush(file: SmbFile) = once {
        try {
            file.flush()
        } catch (e: SMBApiException) {
            if (e.statusCode !in NO_FLUSH_STATUSES) throw e
        }
    }

    override fun setModified(path: String, time: Long) = change({ false }) { d ->
        d.open(
            smbPath(path), EnumSet.of(AccessMask.FILE_WRITE_ATTRIBUTES), null, SMB2ShareAccess.ALL,
            SMB2CreateDisposition.FILE_OPEN, null
        ).use {
            val keep = FileBasicInformation.DONT_SET
            it.setFileInformation(FileBasicInformation(keep, keep, FileTime.ofEpochMillis(time), keep, 0))
        }
    }

    /** Takes an end [checkName] refuses, as an item set aside may have had it; never `:`, which would make [from] a stream of another file. */
    override fun rename(from: String, to: String) = naming(to) {
        if (!SharePath.validName(to.substringAfterLast('/'))) throw badName(to)
        val source = smbPath(from)
        val target = smbPath(to)
        val landed = { d: DiskShare ->
            if (source.equals(target, ignoreCase = true)) {
                // A change of case only: the item is found under either name, so its listed name tells.
                val name = target.substringAfterLast('\\')
                d.list(target.substringBeforeLast('\\', ""), name).any { it.fileName == name }
            } else {
                exists(d, target) && !exists(d, source)
            }
        }
        change(landed) { d ->
            d.open(
                source, EnumSet.of(AccessMask.DELETE, AccessMask.FILE_READ_ATTRIBUTES), null,
                SMB2ShareAccess.ALL, SMB2CreateDisposition.FILE_OPEN, AS_ITSELF
            ).use { it.rename(target, false) }
        }
    }

    /** Entry by entry ([deleteTree]): SMBJ's own recursive delete walks into links, deleting what they point to. */
    override fun delete(path: String) {
        require(path.trim('/').isNotEmpty()) { "Not deleting the share" }
        deleteTree(entryAt(smbPath(path)), ::entriesOf, ::removeEntry)
    }

    override fun remove(path: String) {
        require(path.trim('/').isNotEmpty()) { "Not deleting the share" }
        removeEntry(entryAt(smbPath(path)))
    }

    override fun removeFile(path: String) {
        require(path.trim('/').isNotEmpty()) { "Not deleting the share" }
        removeEntry(Entry(smbPath(path), isDirectory = false, isLink = false))
    }

    /** What is at [p], a link as itself rather than what it points to. */
    private fun entryAt(p: String): Entry = call { d ->
        d.open(
            p, EnumSet.of(AccessMask.FILE_READ_ATTRIBUTES), null, SMB2ShareAccess.ALL, SMB2CreateDisposition.FILE_OPEN, AS_ITSELF
        ).use {
            val attributes = it.getFileInformation(FileBasicInformation::class.java).fileAttributes
            entryOf(p, attributes, if (isLink(attributes)) tagOf(d, p) else 0)
        }
    }

    /** The reparse tag of what is at [p], as its folder lists it; 0 when that does not tell one. */
    private fun tagOf(d: DiskShare, p: String): Long = try {
        val name = p.substringAfterLast('\\')
        d.list(p.substringBeforeLast('\\', ""), name)
            .firstOrNull { it.fileName.equals(name, ignoreCase = true) && isLink(it.fileAttributes) }?.eaSize ?: 0
    } catch (e: SMBApiException) {
        0
    }

    override fun isLink(path: String): Boolean = entryAt(smbPath(path)).isLink

    /** The entries of folder [dir], by their paths inside the share; each folder asked itself whether it is a link, as Samba lists one as the folder it points to. */
    private fun entriesOf(dir: String): List<Entry> = call { d ->
        d.list(dir).filter { it.fileName != "." && it.fileName != ".." }.map { entryOf("$dir\\${it.fileName}", it.fileAttributes, it.eaSize) }
    }.map { if (it.isDirectory && !it.isLink) entryAt(it.path) else it }

    /**
     * Deletes one file, link or empty folder, opened as itself: a link never reaches what it
     * points to. One marked read-only loses the mark first, as it could be renamed but not deleted.
     */
    private fun removeEntry(e: Entry) = change({ d -> !exists(d, e.path) }) { d ->
        d.open(
            e.path, EnumSet.of(AccessMask.DELETE, AccessMask.FILE_READ_ATTRIBUTES), null, SMB2ShareAccess.ALL,
            SMB2CreateDisposition.FILE_OPEN, AS_ITSELF
        ).use {
            try {
                it.deleteOnClose()
            } catch (refused: SMBApiException) {
                if (refused.status != NtStatus.STATUS_CANNOT_DELETE || !unmark(d, e.path)) throw refused
                it.deleteOnClose()
            }
        }
    }

    /** Takes the read-only mark off what is at [p]; false when it has none. */
    private fun unmark(d: DiskShare, p: String): Boolean = d.open(
        p, EnumSet.of(AccessMask.FILE_READ_ATTRIBUTES, AccessMask.FILE_WRITE_ATTRIBUTES), null, SMB2ShareAccess.ALL,
        SMB2CreateDisposition.FILE_OPEN, AS_ITSELF
    ).use {
        val readOnly = FileAttributes.FILE_ATTRIBUTE_READONLY.value
        val attributes = it.getFileInformation(FileBasicInformation::class.java).fileAttributes
        if (attributes and readOnly == 0L) return false
        val keep = FileBasicInformation.DONT_SET
        // All bits off would leave them as they are.
        val left = (attributes and readOnly.inv()).takeIf { a -> a != 0L } ?: FileAttributes.FILE_ATTRIBUTE_NORMAL.value
        it.setFileInformation(FileBasicInformation(keep, keep, keep, keep, left))
        true
    }

    /**
     * Copies with the server's own copy (SMB copychunk) in [COPY_BYTES] pieces, so
     * [progress] hears each and may stop it; false, leaving nothing at [to], when the
     * server turns the first piece down, as one without copychunk or denying it does.
     */
    override fun copy(from: String, to: String, progress: (Long) -> Unit): Boolean = busy {
        checkName(to)
        val source = once { d ->
            d.openFile(
                smbPath(from), EnumSet.of(AccessMask.GENERIC_READ), null, SMB2ShareAccess.ALL,
                SMB2CreateDisposition.FILE_OPEN, EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE)
            )
        }
        try {
            val length = once { source.getFileInformation(FileStandardInformation::class.java).endOfFile }
            val target = once { d ->
                d.openFile(
                    smbPath(to), EnumSet.of(AccessMask.GENERIC_READ, AccessMask.GENERIC_WRITE),
                    EnumSet.of(FileAttributes.FILE_ATTRIBUTE_NORMAL), SMB2ShareAccess.ALL,
                    SMB2CreateDisposition.FILE_CREATE, EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE)
                )
            }
            var at = 0L
            try {
                while (at < length) {
                    val n = minOf(COPY_BYTES, length - at)
                    try {
                        once { source.remoteCopyTo(at, target, at, n) }
                    } catch (e: IOException) {
                        // Turned down by the server (no copychunk, or denied it): copied through the device instead.
                        val dropped = e is RemoteException && e.reason == RemoteException.Reason.UNREACHABLE
                        if (at > 0 || dropped || e.cause !is SMBApiException) throw e
                        runCatching { target.close() }
                        runCatching { once { d -> d.rm(smbPath(to)) } }
                        return@busy false
                    }
                    at += n
                    progress(at)
                }
            } finally {
                runCatching { target.close() }
            }
            true
        } finally {
            runCatching { source.close() }
        }
    }

    /** Closes the connection at once, even while another thread is connecting; that one then fails. */
    override fun close() {
        closed = true
        disconnect()
    }

    /** A [file] open for reading, and what tells its version: its [length] and when it was [written] last. */
    private class Opened(val file: SmbFile, val length: Long, val written: Long)

    /** The file at [path] opened for reading on [d], a connection's share. */
    private fun opened(d: DiskShare, path: String): Opened {
        val file = d.openFile(
            smbPath(path), EnumSet.of(AccessMask.GENERIC_READ), null, SMB2ShareAccess.ALL,
            SMB2CreateDisposition.FILE_OPEN, null
        )
        try {
            val info = file.getFileInformation()
            return Opened(file, info.standardInformation.endOfFile, millis(info.basicInformation.lastWriteTime))
        } catch (e: Exception) {
            runCatching { file.close() }
            throw e
        }
    }

    /** [path] inside the share, with the share's folder in front and `\` between names. */
    private fun smbPath(path: String): String =
        listOf(where.dir, path).filter { it.isNotEmpty() }.joinToString("/").replace('/', '\\')

    /** Makes a change on the share ([changeOnce]), connecting first. */
    private fun change(landed: (DiskShare) -> Boolean, block: (DiskShare) -> Unit) = busy {
        changeOnce(::connected, ::failed, landed, block)
    }

    /** What failure [e] of a call means, and whether the connection dropped; a dropped one is let go. */
    private fun failed(e: Exception): Pair<IOException, Boolean> {
        val failure = translate(e)
        if (failure is Dropped) disconnect()
        return failure.toRemote() to (failure is Dropped)
    }

    /** True when anything is at [p], a link counting as itself. */
    private fun exists(d: DiskShare, p: String): Boolean = try {
        d.open(
            p, EnumSet.of(AccessMask.FILE_READ_ATTRIBUTES), null, SMB2ShareAccess.ALL, SMB2CreateDisposition.FILE_OPEN, AS_ITSELF
        ).close()
        true
    } catch (e: SMBApiException) {
        if (e.status !in MISSING_STATUSES) throw e
        false
    }

    /** Runs [block] on the share, connecting first; once more on a new connection when the old one dropped. */
    private fun <T> call(block: (DiskShare) -> T): T = busy {
        val d = connected()
        try {
            block(d)
        } catch (e: Exception) {
            val failure = translate(e)
            if (failure !is Dropped) throw failure.toRemote()
            disconnect(d)
            val again = connected()
            try {
                block(again)
            } catch (e: Exception) {
                throw translate(e).toRemote()
            }
        }
    }

    /** Runs [block] on the share once, connecting first: for writes, which a new connection must not repeat. */
    private fun <T> once(block: (DiskShare) -> T): T = busy {
        val d = connected()
        try {
            block(d)
        } catch (e: Exception) {
            val failure = translate(e)
            if (failure is Dropped) disconnect(d)
            throw failure.toRemote()
        }
    }

    /**
     * Runs [block], counted in [underWay] throughout: every way to the connection goes through
     * here, so a write's open file and a read under way never lose it to a new [Remotes.answerMs].
     */
    private inline fun <T> busy(block: () -> T): T {
        synchronized(lock) { underWay++ }
        try {
            return block()
        } finally {
            synchronized(lock) { underWay-- }
        }
    }

    /**
     * The open connection's share, marked as used; null when there is none, when it was
     * made with another [Remotes.answerMs] and nothing else is under way ([remake]; then
     * dropped, its files opening again on the next), or when it went unheard for longer
     * than echoes keep it (the device slept) and fails an echo now.
     */
    private fun current(): DiskShare? {
        val now = System.currentTimeMillis()
        var open: List<SmbInput> = emptyList()
        val outdated = synchronized(lock) {
            if (!remake(connection != null, answerMs, Remotes.answerMs, underWay)) {
                null
            } else {
                open = inputs.toList()
                take()
            }
        }
        if (outdated != null) {
            open.forEach { it.forget() }
            shut(outdated)
            return null
        }
        val (d, c, quiet) = synchronized(lock) {
            if (closed) throw RemoteException(RemoteException.Reason.UNKNOWN_SHARE)
            val quiet = now - maxOf(lastUsed, lastEcho) > KEEPALIVE_MS + ECHO_SLACK_MS
            lastUsed = now
            Triple(disk?.takeIf { connection?.isConnected == true }, connection, quiet)
        }
        if (d == null || c == null || !quiet) return d
        // Checked quickly, so a connection the network dropped meanwhile is not waited on for a whole timeout.
        return d.takeIf { echo(c, WAKE_ECHO_TIMEOUT_S) }
    }

    private fun connected(): DiskShare {
        current()?.let { return it }
        synchronized(connecting) {
            current()?.let { return it }
            remembered()?.let { throw it }
            disconnect()
            val wait = Remotes.answerMs
            try {
                val parts = open(wait, "smb connect")
                val made = synchronized(lock) {
                    if (!closed) {
                        client = parts.client
                        connection = parts.connection
                        session = parts.session
                        disk = parts.disk
                        answerMs = wait
                        lastEcho = System.currentTimeMillis()
                        if (!checking) {
                            checking = true
                            idleCheck()
                        }
                    }
                    !closed
                }
                if (!made) {
                    shut(parts)
                    throw RemoteException(RemoteException.Reason.UNKNOWN_SHARE)
                }
                return parts.disk!!
            } catch (e: Throwable) {
                // A missing platform class (SMBJ code Android lacks) reads as a failure, not a crash.
                if (e !is Exception) Log.w(TAG, "Connecting failed", e)
                val error = remember(translate(e as? Exception ?: IOException(e)).toRemote())
                runCatching { Log.i(TAG, "Connecting failed: ${failureLine(error)}") }
                throw error
            }
        }
    }

    /**
     * A new connection to the share, signed in ([signIn]), with its own client: SMBJ's
     * shares one connection per host among its callers, and after one closes it may hand
     * out a connection that never answers again. Without a user name, when the host speaks
     * SMB 3, takes no guest (or, requiring signing, one SMBJ refuses to use unsigned), and
     * grants an anonymous session SMBJ cannot use (Samba leaves such sessions unflagged, so
     * SMBJ derives SMB 3 keys from a session key there is none of), the share is reached
     * anonymously over SMB 2, which needs no keys. Only a refusal over SMB 2, or a [retry] after a
     * failure, sends the next connection back to SMB 3. A user whose password was not what was turned down is
     * tried once more encrypting everything, as a host or share requiring it answers the
     * same way as one denying access; not offered at first, as reading is slower so. With
     * [Share.encrypt] there is one way only, encrypted, which a guest has no key for: a user the
     * host takes as one counts as refused.
     */
    private fun open(wait: Long, span: String): Parts {
        if (share.encrypt) {
            if (share.account.isEmpty()) throw RemoteException(RemoteException.Reason.NO_ENCRYPTION, "A guest cannot encrypt")
            return attempt(wait, span, smb2 = false, encrypt = true)
        }
        if (!overSmb2) {
            try {
                return attempt(wait, span, smb2 = false, encrypt = encrypted)
            } catch (e: AnonymousOverSmb2) {
                Timing.mark("smb anonymous over SMB 2")
            } catch (e: MaybeEncrypted) {
                try {
                    return attempt(wait, span, smb2 = false, encrypt = true).also { encrypted = true }
                } catch (again: MaybeEncrypted) {
                    encrypted = false
                    throw RemoteException(RemoteException.Reason.DENIED, e.message)
                }
            }
        }
        try {
            return attempt(wait, span, smb2 = true).also { overSmb2 = true }
        } catch (e: RemoteException) {
            // Only a refusal says SMB 2 is the wrong way in; a failed link says nothing of it.
            if (e.reason in REFUSED_REASONS) overSmb2 = false
            throw e
        }
    }

    /**
     * Connects and signs in once ([open]): anonymously over SMB 2 alone when [smb2], a host
     * refusing SMB 2 then failing as one that lets no guest in, as SMB 3 let none in either.
     */
    private fun attempt(wait: Long, span: String, smb2: Boolean, encrypt: Boolean = false): Parts {
        val own = SMBClient(config(wait, smb2Only = smb2, encrypt = encrypt))
        var c: Connection? = null
        try {
            c = Timing.span(span) {
                try {
                    own.connect(where.host, where.port)
                } catch (e: SMBApiException) {
                    if (!smb2) throw e
                    throw RemoteException(RemoteException.Reason.NO_GUEST, "SMB 2 refused (${e.status})")
                }
            }
            // Before signing in: nothing of the user goes to a host that cannot encrypt.
            if (share.encrypt && !c.connectionContext.supportsEncryption()) {
                throw RemoteException(RemoteException.Reason.NO_ENCRYPTION, "No encryption over ${c.negotiatedProtocol.dialect}")
            }
            val ways = if (smb2) listOf(AuthenticationContext.anonymous()) else authentications(share)
            val (s, d) = Timing.span("smb sign-in") { signIn(c, ways) }
            return Parts(d, s, c, own)
        } catch (e: Throwable) {
            runCatching { c?.close(true) }
            runCatching { own.close() }
            throw e
        }
    }

    /**
     * A session on [c] and the share in it, trying each of [ways] while the host turns them
     * down or grants a session SMBJ cannot use; a failure of the link ends it at once. All
     * failing, it fails with what the host refused ([afterRefusals]), logged without the
     * host's name or the user's. An anonymous session left without a signing key is used
     * unsigned, as SMBJ uses one the host flags anonymous: hosts that leave it unflagged
     * (Samba) take it unsigned even where they require signing of users.
     */
    private fun signIn(c: Connection, ways: List<AuthenticationContext>): Pair<Session, DiskShare> {
        val dialect = runCatching { c.negotiatedProtocol.dialect }.getOrNull()
        val smb3 = dialect?.isSmb3x == true
        val failures = ArrayList<Pair<Refusal, Exception>>()
        for (auth in ways) {
            var s: Session? = null
            try {
                s = c.authenticate(auth)
                val context = s.sessionContext
                if (auth.isAnonymous && context.isSigningRequired && context.signingKey == null) context.isSigningRequired = false
                if (share.encrypt) {
                    // A name the host does not know, it may take as a guest, who has no key.
                    if (context.isGuest) throw RemoteException(RemoteException.Reason.DENIED, "Taken as a guest")
                    if (context.encryptionKey == null) throw RemoteException(RemoteException.Reason.NO_ENCRYPTION, "No key to encrypt with")
                    // From here on SMBJ sends encrypted or fails.
                    context.isEncryptData = true
                }
                val d = s.connectShare(where.share) as? DiskShare ?: throw RemoteException(RemoteException.Reason.NO_SHARE)
                Timing.mark("smb signed in: ${wayName(auth)} over $dialect${if (s.shouldEncryptData()) ", encrypted" else ""}")
                return s to d
            } catch (e: Exception) {
                runCatching { s?.close() }
                failures += (refusalOf(e, keyless = auth.isAnonymous && smb3 && s == null) ?: throw e) to e
            }
        }
        val named = share.account.isNotEmpty()
        val summary = "Sign-in failed over $dialect: " + ways.zip(failures).joinToString("; ") { (auth, f) ->
            "${wayName(auth)} ${f.first.name.lowercase()} (${causeName(f.second)})"
        }
        runCatching { Log.i(TAG, summary) }
        throw when (afterRefusals(named, smb3, failures.map { it.first })) {
            Then.NO_SHARE -> RemoteException(RemoteException.Reason.NO_SHARE, summary)
            Then.DENIED ->
                if (smb3 && !share.encrypt && failures.all { (it.second as? SMBApiException)?.status == NtStatus.STATUS_ACCESS_DENIED }) MaybeEncrypted(summary)
                else RemoteException(RemoteException.Reason.DENIED, summary)
            Then.NO_GUEST -> RemoteException(RemoteException.Reason.NO_GUEST, summary)
            Then.ANONYMOUS_OVER_SMB2 -> AnonymousOverSmb2(summary)
            Then.LAST_FAILURE -> failures.last().second
        }
    }

    /** Signing in without a user name failed only as SMBJ cannot use an anonymous SMB 3 session ([open]). */
    private class AnonymousOverSmb2(message: String) : Exception(message)

    /** Access denied over SMB 3 to a user the host did not call unknown: it may take encrypted requests only ([open]). */
    private class MaybeEncrypted(message: String) : Exception(message)

    /** The failure to repeat instead of connecting: a refusal until [retry], else one from the last [Remotes.QUIET_MS]. */
    private fun remembered(): RemoteException? = synchronized(lock) {
        val f = failure ?: return null
        if (!f.lasting && clock() - failedAt >= Remotes.QUIET_MS) {
            failure = null
            return null
        }
        RemoteException(f.reason, f.message, f, f.lasting)
    }

    /** [error] from connecting, made lasting when the host turned the sign-in, a guest or the share down, and kept for [remembered]. */
    private fun remember(error: IOException): IOException {
        if (error !is RemoteException || error.reason == RemoteException.Reason.UNKNOWN_SHARE) return error
        val kept = if (error.reason in REFUSED_REASONS) {
            RemoteException(error.reason, error.message, error.cause, lasting = true)
        } else {
            error
        }
        synchronized(lock) {
            failure = kept
            failedAt = clock()
        }
        return kept
    }

    /** Drops the connection, closing it outside [lock]; the one [broken] was on alone when given, not one made since. */
    private fun disconnect(broken: DiskShare? = null) {
        synchronized(lock) { if (broken == null || disk === broken) take() else null }?.let { shut(it, lost = true) }
    }

    /** A connection's parts, closed together, with the [lane] beside it. */
    private class Parts(val disk: DiskShare?, val session: Session?, val connection: Connection?, val client: SMBClient?, val lane: Lane? = null)

    /** Takes the connection's parts, and the lane beside it, away for [shut]; null when there is none. Under [lock]. */
    private fun take(): Parts? {
        val lane = lanes.take()
        if (connection == null && session == null && disk == null && client == null && lane == null) return null
        return Parts(disk, session, connection, client, lane).also {
            disk = null
            session = null
            connection = null
            client = null
        }
    }

    /** Closes [parts]; those of a connection [lost] without a word to the server, which may never answer. */
    private fun shut(parts: Parts, lost: Boolean = false) {
        if (!lost) {
            runCatching { parts.disk?.close() }
            runCatching { parts.session?.close() }
        }
        runCatching { parts.connection?.close(true) }
        runCatching { parts.client?.close() }
        parts.lane?.let { shut(it.parts, lost = true) }
    }

    /**
     * A second connection to the share for long reads of files open on the first,
     * striped over both ([Pipelined.Striped]): on a link with a long round trip, one
     * connection's window caps what it carries, and two carry nearly all the link can.
     * Kept by [lanes]: made in the background as a long read first wants it ([wantLane]),
     * with the [answerMs] of its time; closed with the connection, once unused for
     * [Lanes.IDLE_MS], and when a read on it fails, then not made again for [Lanes.RETRY_MS].
     */
    private class Lane(val parts: Parts, val disk: DiskShare, val answerMs: Long)

    /** The lane for a long read now, marked as used; null without one. */
    private fun laneNow(): Lane? = if (closed) null else lanes.now(Remotes.answerMs)

    /** Lets go of [l]; one that [failed] is not made again for a while. */
    private fun dropLane(l: Lane, failed: Boolean) {
        Timing.mark(if (failed) "smb lane dropped after a failure" else "smb lane closed")
        lanes.drop(l, failed)
    }

    /** Makes the lane in the background ([Lanes.want]) while connected. */
    private fun wantLane() {
        synchronized(lock) { if (closed || connection == null) return }
        lanes.want()
    }

    /** Connects and signs in once more, as [connected] does, for a [Lane]. */
    private fun makeLane(): Lane {
        val wait = Remotes.answerMs
        val parts = open(wait, "smb lane connect")
        return Lane(parts, parts.disk!!, wait)
    }

    /**
     * Every [KEEPALIVE_MS] while connected ([idleAction]): closes the connection once it
     * has been unused for [IDLE_MS] with no file open ([OPEN_IDLE_MS] with one), else
     * echoes it when unused since the last check, so the host and the network between
     * keep it. Runs on [checks], so one share's slow echo never holds back another's.
     * Stops with the connection.
     */
    private fun idleCheck() = later(KEEPALIVE_MS, ::idleStep)

    /** Runs [check] on [checks] after [delayMs]; while that fails, as with no memory for a thread, tries again every [CHECK_AGAIN_MS]. */
    private fun later(delayMs: Long, check: () -> Unit) {
        schedule(delayMs) { if (runCatching { checks.execute(check) }.isFailure) later(CHECK_AGAIN_MS, check) }
    }

    private fun idleStep() {
        val now = System.currentTimeMillis()
        var echoing: Connection? = null
        var open: List<SmbInput> = emptyList()
        var unused = 0L
        val dropped = synchronized(lock) {
            when (idleAction(now, lastUsed, lastEcho, inputs.isNotEmpty(), connection != null)) {
                IdleAction.CLOSE -> {
                    open = inputs.toList()
                    unused = now - lastUsed
                    take()
                }
                IdleAction.ECHO -> {
                    echoing = connection
                    null
                }
                IdleAction.NONE -> null
            }
        }
        if (dropped != null) {
            Timing.mark("smb idle close after ${unused / 1000} s, ${open.size} files open")
            open.forEach { it.forget() }
            shut(dropped)
        }
        echoing?.let { echo(it, ECHO_TIMEOUT_S) }
        val again = synchronized(lock) {
            checking = !closed && connection != null
            checking
        }
        if (again) idleCheck()
    }

    /**
     * Echoes [c], waiting up to [timeoutS] seconds; true when it answered. One that does
     * not is dropped, to be made again on next use.
     */
    private fun echo(c: Connection, timeoutS: Long): Boolean {
        val answer = runCatching {
            c.send<SMB2Packet>(SMB2Echo(c.negotiatedProtocol.dialect)).get(timeoutS, TimeUnit.SECONDS)
        }
        val ok = answer.isSuccess
        Timing.mark("smb echo ${answer.exceptionOrNull()?.let { "failed: $it" } ?: "answered"}")
        synchronized(lock) {
            if (ok) {
                lastEcho = System.currentTimeMillis()
                null
            } else if (connection === c) {
                take()
            } else {
                null
            }
        }?.let { shut(it, lost = true) }
        return ok
    }

    /**
     * A file open for reading; it opens again on a new connection when the old one dropped, and
     * fails to read when another version of it is there by then. One replaced by another file goes on
     * being read as it was; one written over in place is noticed only when asked about ([isUnchanged]).
     * Once closed it never opens again: reads still under way fail as closed, never as a
     * dropped connection, so they leave no handle behind and never drop the connection.
     */
    private inner class SmbInput(private val path: String, private val first: Opened) : RemoteInput {
        private var file: SmbFile? = first.file

        override val length: Long get() = first.length

        override val modified: Long get() = first.written

        @Volatile
        private var closed = false

        /** The file open now, opened again when it was let go; throws once closed. Under this input's monitor. */
        private fun fileNow(): SmbFile = synchronized(this) {
            if (closed) throw IOException("Closed")
            file ?: (sameAsFirst(call { d -> opened(d, path) }) ?: throw FileReplaced("Changed on ${share.name}: $path")).also { file = it }
        }

        /** Runs [block] on the file open now; once more on a new connection, opened there again ([fileNow]), when the old one dropped. */
        private inline fun <T> onFile(block: (SmbFile) -> T): T {
            var retried = false
            while (true) {
                val f = fileNow()
                try {
                    synchronized(lock) { lastUsed = System.currentTimeMillis() }
                    return block(f)
                } catch (e: Exception) {
                    val failure = failureOf(e)
                    if (failure !is Dropped || retried) throw failure.toRemote()
                    retried = true
                    disconnect(f.diskShare)
                    synchronized(this) {
                        runCatching { f.close() }
                        // Another thread reading it may have opened it again.
                        if (file === f) file = null
                    }
                }
            }
        }

        /** [again]'s file when it is of the version opened first; null, closed, when it is not. */
        private fun sameAsFirst(again: Opened): SmbFile? {
            if (again.length == first.length && again.written == first.written) return again.file
            runCatching { again.file.close() }
            return null
        }

        /** Why a read failed: [e] sorted ([translate]), or closed when this input was closed meanwhile. */
        private fun failureOf(e: Exception): Failure = if (closed) Known(IOException("Closed", e)) else translate(e)

        override fun read(position: Long, buffer: ByteArray, offset: Int, count: Int): Int =
            busy { readNow(position, buffer, offset, count) }

        override fun isUnchanged(): Boolean = busy {
            try {
                onFile { f ->
                    val now = f.getFileInformation()
                    now.standardInformation.endOfFile == first.length && millis(now.basicInformation.lastWriteTime) == first.written
                }
            } catch (e: FileReplaced) {
                false
            }
        }

        private fun readNow(position: Long, buffer: ByteArray, offset: Int, count: Int): Int {
            if (position >= length) return -1
            val n = onFile { f -> f.read(buffer, position, offset, count) }
            return if (n <= 0) -1 else n
        }

        /**
         * Reads in pieces of up to [PIECE_BYTES], or what the server takes ([pieceFor]),
         * [DEPTH] in flight within the credits it granted ([Pipelined]); a read of one piece
         * or less goes as SMBJ sends it.
         */
        override fun readFully(position: Long, buffer: ByteArray, offset: Int, count: Int, heard: () -> Unit): Int =
            busy { readMany(position, buffer, offset, count, heard) }

        /** The file open on [laneOf] too, for long reads striped over both connections. */
        private var laneFile: SmbFile? = null
        private var laneOf: Lane? = null

        /** True when [laneOf] was found to open another version of the file: reads of this one keep off it. */
        private var laneOther = false

        /**
         * Reads of the file on the lane, opened there first; null without a lane, when another
         * version of the file is there by now, or when
         * opening fails: the lane is dropped as failed only when its connection did.
         */
        private fun laneReads(): Pair<Lane, Reads>? {
            val l = laneNow() ?: return null
            return try {
                val f = synchronized(this) {
                    if (closed) throw IOException("Closed")
                    if (laneOf !== l) {
                        runCatching { laneFile?.close() }
                        laneFile = null
                        laneOf = l
                        laneOther = false
                    }
                    if (laneFile == null && !laneOther) {
                        laneFile = sameAsFirst(opened(l.disk, path))
                        laneOther = laneFile == null
                    }
                    laneFile ?: return null
                }
                l to Reads(f) { closed }
            } catch (e: Exception) {
                if (!closed && translate(e) is Dropped) dropLane(l, failed = true)
                null
            }
        }

        /** Over the lane too when [STRIPE_FROM_BYTES] or longer; the lane is asked for when there is none. */
        private fun readMany(position: Long, buffer: ByteArray, offset: Int, count: Int, heard: () -> Unit): Int {
            if (position >= length) return -1
            val wanted = minOf(count.toLong(), length - position).toInt()
            if (wanted <= PIECE_BYTES) return super.readFully(position, buffer, offset, wanted, heard)
            return onFile { f ->
                val first = Reads(f) { closed }
                val second = if (wanted >= STRIPE_FROM_BYTES) laneReads() else null
                if (second == null) {
                    if (wanted >= STRIPE_FROM_BYTES) wantLane()
                    return Pipelined.fill(first, position, buffer, offset, wanted, first.piece, DEPTH, Remotes.answerMs, heard)
                }
                val striped = Pipelined.Striped(listOf(first, second.second))
                val piece = minOf(first.piece, second.second.piece)
                val n = Pipelined.fill(striped, position, buffer, offset, wanted, piece, DEPTH, Remotes.answerMs, heard)
                if (striped.broken == 1 && !closed) dropLane(second.first, failed = true)
                n
            }
        }

        /** Lets go of the file, on the lane too, on a connection closing for idleness; the next read opens it again. */
        fun forget() {
            synchronized(this) {
                runCatching { file?.close() }
                file = null
                runCatching { laneFile?.close() }
                laneFile = null
                laneOf = null
            }
        }

        override fun close() {
            synchronized(this) { closed = true }
            forget()
            synchronized(lock) {
                inputs -= this
                lastUsed = System.currentTimeMillis()
            }
        }
    }

    /** Reads of [file] sent as they are asked for, their answers awaited later; none once [closed] says so. */
    private class Reads(private val file: SmbFile, private val closed: () -> Boolean) : Pipelined.Source {
        private val tree = file.diskShare.treeConnect
        private val session = tree.session
        private val dialect = tree.negotiatedProtocol.dialect

        /** The longest read this connection takes. */
        val piece = session.connection.let { pieceFor(it.negotiatedProtocol.maxReadSize, it.connectionContext.supportsMultiCredit()) }

        override fun start(position: Long, length: Int): Pipelined.Pending {
            if (closed()) throw IOException("Closed")
            val sent = session.send<SMB2ReadResponse>(SMB2ReadRequest(dialect, file.fileId, session.sessionId, tree.treeId, position, length))
            return Pipelined.Pending { timeoutMs ->
                val answer = try {
                    sent.get(timeoutMs, TimeUnit.MILLISECONDS)
                } catch (e: ExecutionException) {
                    throw e.cause as? Exception ?: e
                }
                when (answer.header.statusCode) {
                    NtStatus.STATUS_SUCCESS.value -> answer.data
                    NtStatus.STATUS_END_OF_FILE.value -> ByteArray(0)
                    else -> throw SMBApiException(answer.header, "Read failed")
                }
            }
        }

        override fun room(length: Int): Int = room(credits(session.connection), length)
    }

    /** What went wrong, sorted for [call]: a connection that dropped is worth one more try. */
    private sealed class Failure(val cause: Throwable) {
        abstract fun toRemote(): IOException
    }

    private class Dropped(cause: Throwable) : Failure(cause) {
        override fun toRemote() = RemoteException(RemoteException.Reason.UNREACHABLE, cause.message, cause)
    }

    private class Known(private val error: IOException) : Failure(error) {
        override fun toRemote() = error
    }

    private fun translate(e: Exception): Failure {
        if (e is RemoteException) return Known(e)
        // A thread interrupted while waiting for an answer: the connection is fine.
        if (interrupted(e)) return Known(InterruptedIOException(e.message).apply { initCause(e) })
        if (e is SMBApiException) {
            return when (e.status) {
                in MISSING_STATUSES -> Known(RemoteException(RemoteException.Reason.MISSING, e.message, e))
                in DENIED_STATUSES -> Known(RemoteException(RemoteException.Reason.DENIED, e.message, e))
                NtStatus.STATUS_BAD_NETWORK_NAME -> Known(RemoteException(RemoteException.Reason.NO_SHARE, e.message, e))
                NtStatus.STATUS_NETWORK_NAME_DELETED, NtStatus.STATUS_USER_SESSION_DELETED,
                NtStatus.STATUS_NETWORK_SESSION_EXPIRED, NtStatus.STATUS_FILE_CLOSED -> Dropped(e)
                NtStatus.STATUS_DISK_FULL -> Known(ChangeRefused(ChangeRefused.Why.FULL, e.message))
                NtStatus.STATUS_CANNOT_DELETE -> Known(ChangeRefused(ChangeRefused.Why.NO_DELETE, e.message))
                // Being deleted counts as in use: gone once whoever has it open lets go.
                NtStatus.STATUS_SHARING_VIOLATION, NtStatus.STATUS_DELETE_PENDING -> Known(ChangeRefused(ChangeRefused.Why.IN_USE, e.message))
                // A folder where a new file was to go counts as a taken name too.
                NtStatus.STATUS_OBJECT_NAME_COLLISION, NtStatus.STATUS_FILE_IS_A_DIRECTORY -> Known(ChangeRefused(ChangeRefused.Why.TAKEN, e.message))
                NtStatus.STATUS_OBJECT_NAME_INVALID, NtStatus.STATUS_NAME_TOO_LONG -> Known(ChangeRefused(ChangeRefused.Why.BAD_NAME, e.message))
                else -> Known(ServerFailure(e.message, e))
            }
        }
        // Transport failures, timeouts and refused connections: the host is gone or the link dropped.
        return Dropped(e)
    }

    /** How one way of signing in failed ([signIn]). */
    internal enum class Refusal {
        /** The host has no such share, or it is no disk. */
        NO_SHARE,

        /** The host turned the session or the share down ([DENIED_STATUSES]). */
        REFUSED,

        /** The host granted a session SMBJ cannot use, as an anonymous SMB 3 one it left unflagged. */
        UNUSABLE,

        /** The host failed it with another status. */
        OTHER
    }

    /** What signing in does once every way failed with [refusals], in order. */
    internal enum class Then { NO_SHARE, DENIED, NO_GUEST, ANONYMOUS_OVER_SMB2, LAST_FAILURE }

    /** What [idleCheck] does to a connection. */
    internal enum class IdleAction { NONE, ECHO, CLOSE }

    /** A file, folder or link to delete, by its path inside the share. */
    internal data class Entry(val path: String, val isDirectory: Boolean, val isLink: Boolean)

    companion object {
        private const val TAG = "SmbFs"

        /** How long a connection stays open unused. */
        const val IDLE_MS = 10 * 60_000L

        /** How long a connection stays open unused while a file on it is open, as in a book left open. */
        const val OPEN_IDLE_MS = 30 * 60_000L

        /** How often an unused connection is echoed, and checked for [IDLE_MS]. */
        const val KEEPALIVE_MS = 2 * 60_000L

        /** How soon a check no thread could be started for is tried again. */
        private const val CHECK_AGAIN_MS = 10_000L

        /** Lets a check that runs a little early still echo. */
        private const val ECHO_SLACK_MS = 5_000L

        /** How long an echo of an unused connection gets: the host answers it without its disk, so a spin-up never delays it. */
        private const val ECHO_TIMEOUT_S = 10L

        /** How long a connection unheard for a while (the device slept) gets to answer before it is made anew. */
        private const val WAKE_ECHO_TIMEOUT_S = 2L

        /** How much one read asks for, at most: larger pieces measured slower than several of these in flight. */
        const val PIECE_BYTES = 1 shl 20

        /** What one read without multi-credit asks for at most, as SMB 2.0.2 allows. */
        private const val SINGLE_CREDIT_BYTES = 64 * 1024

        /**
         * How much one pipelined read asks for: [PIECE_BYTES], or less when the server's
         * [maxReadSize] is less; [SINGLE_CREDIT_BYTES] at most without [multiCredit]. A read
         * longer than the server takes fails.
         */
        internal fun pieceFor(maxReadSize: Int, multiCredit: Boolean): Int {
            val most = if (multiCredit) PIECE_BYTES else SINGLE_CREDIT_BYTES
            return if (maxReadSize <= 0) SINGLE_CREDIT_BYTES else minOf(most, maxReadSize)
        }

        /** How many reads of one file may be in flight at once, over both connections. */
        const val DEPTH = 8

        /** How long a read must be to go over the [Lane] too. */
        const val STRIPE_FROM_BYTES = 2 shl 20

        /** Credits left for other requests (listings, echoes) while reads are in flight. */
        private const val SPARE_CREDITS = 16

        /** The bytes one credit pays for. */
        private const val CREDIT_BYTES = 64 * 1024

        /** SMBJ keeps the credits granted in a field of its own; read for [credits]. */
        private val WINDOW: Field? = runCatching { Connection::class.java.getDeclaredField("sequenceWindow").apply { isAccessible = true } }.getOrNull()

        /** The credits [c] has left now; null when SMBJ does not tell. */
        internal fun credits(c: Connection): Int? = runCatching { (WINDOW?.get(c) as? SequenceWindow)?.available() }.getOrNull()

        /**
         * How many more reads of [length] bytes fit in [credits] while keeping [SPARE_CREDITS]
         * (any number when unknown): one beyond them would wait on SMBJ, which gives up after
         * a few seconds, failing the read.
         */
        internal fun room(credits: Int?, length: Int): Int {
            credits ?: return Int.MAX_VALUE
            val charge = ((length.toLong() + CREDIT_BYTES - 1) / CREDIT_BYTES).toInt().coerceAtLeast(1)
            return ((credits - SPARE_CREDITS) / charge).coerceAtLeast(0)
        }

        /** Opens a link rather than what it points to: Samba renames and deletes that, unless asked so. */
        private val AS_ITSELF = EnumSet.of(SMB2CreateOptions.FILE_OPEN_REPARSE_POINT)

        /** How much a write sends at a time. */
        private const val WRITE_BYTES = 1 shl 20

        /** How much is written at most before it is flushed: little enough for a slow disk to store within the wait for an answer. */
        private const val FLUSH_BYTES = 64L shl 20

        /** How much one server-side copy request copies, so progress shows and canceling is heard. */
        private const val COPY_BYTES = 16L shl 20

        /**
         * A connection's settings: its own client id, so the host never takes two connections
         * for one client; connecting and each request waited on for up to [answerMs]; SMB 2.1
         * and 2.0.2 alone when [smb2Only]; everything encrypted when [encrypt], where the host can.
         */
        internal fun config(answerMs: Long, smb2Only: Boolean = false, encrypt: Boolean = false): SmbConfig =
            SmbConfig.builder()
                .apply { if (smb2Only) withDialects(SMB2Dialect.SMB_2_1, SMB2Dialect.SMB_2_0_2) }
                .withClientGuid(UUID.randomUUID())
                // Android's JCE lacks MD4 and AES-CMAC, which NTLM and SMB 3 signing need.
                .withSecurityProvider(BCSecurityProvider())
                // SPNEGO/Kerberos needs javax.security.auth.kerberos and org.ietf.jgss, absent on Android.
                .withAuthenticators(NtlmAuthenticator.Factory())
                .withSocketFactory(EndingSockets(answerMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()))
                .withTimeout(answerMs, TimeUnit.MILLISECONDS)
                // No socket timeout: SMBJ's reader would take a quiet connection for a dead one
                // and drop it; answers are timed per request, echoes find a dead link, and one the
                // server ended closes itself.
                .withSoTimeout(0, TimeUnit.SECONDS)
                .withSigningRequired(false)
                .withEncryptData(encrypt)
                .withMultiProtocolNegotiate(false)
                .withDfsEnabled(false)
                // With leases SMBJ keeps listed folders open, some past their end (two listings at once): the
                // server keeps such a folder, though deleted, until the connection closes.
                .withDirectoryLeasingEnabled(false)
                .build()

        /**
         * True when a connection made with [madeMs] is made anew for [wantedMs]: only while
         * [underWay] counts the caller alone, as a write's later pieces or another thread's
         * read would fail on files of the closed one; until then it keeps [madeMs].
         */
        internal fun remake(connected: Boolean, madeMs: Long, wantedMs: Long, underWay: Int): Boolean =
            connected && madeMs != wantedMs && underWay <= 1

        /**
         * What a connection last used at [lastUsed] and last echoed at [lastEcho] needs at
         * [now]: closing once unused for [IDLE_MS] with no file [open] ([OPEN_IDLE_MS] with
         * one), an echo when unused
         * since the last [KEEPALIVE_MS], else nothing; nothing without a connection.
         */
        internal fun idleAction(now: Long, lastUsed: Long, lastEcho: Long, open: Boolean, connected: Boolean): IdleAction = when {
            !connected -> IdleAction.NONE
            now - lastUsed >= if (open) OPEN_IDLE_MS else IDLE_MS -> IdleAction.CLOSE
            now - maxOf(lastUsed, lastEcho) >= KEEPALIVE_MS - ECHO_SLACK_MS -> IdleAction.ECHO
            else -> IdleAction.NONE
        }

        private val TIMER: ScheduledExecutorService by lazy {
            Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "smb-idle").apply { isDaemon = true } }
        }

        /** Runs idle checks, each share's on its own thread while it waits on the network; threads go once unused. */
        private val CHECKS: ExecutorService by lazy {
            Executors.newCachedThreadPool { r -> Thread(r, "smb-idle-check").apply { isDaemon = true } }
        }

        /** How to sign in to [share], in order: as its user, or without one anonymously, then as a guest. */
        internal fun authentications(share: Share): List<AuthenticationContext> =
            if (share.account.isEmpty()) {
                // Some hosts refuse anonymous sessions but take guests, others the other way round.
                listOf(AuthenticationContext.anonymous(), AuthenticationContext.guest())
            } else {
                listOf(AuthenticationContext(share.account, share.password.toCharArray(), share.domain))
            }

        /**
         * How [e] failed one way of signing in; null when the link failed, which no other way
         * gets past. Unusable are only a guest session where the host requires signing and,
         * [keyless] (setting up an anonymous session over SMB 3), SMBJ failing to derive keys it
         * has no session key for ([NullPointerException]); any other fault is [Refusal.OTHER].
         */
        internal fun refusalOf(e: Exception, keyless: Boolean): Refusal? = when {
            e is SMBApiException -> when (e.status) {
                NtStatus.STATUS_BAD_NETWORK_NAME -> Refusal.NO_SHARE
                in DENIED_STATUSES -> Refusal.REFUSED
                else -> Refusal.OTHER
            }
            e is RemoteException && e.reason == RemoteException.Reason.NO_SHARE -> Refusal.NO_SHARE
            e is SMB2GuestSigningRequiredException -> Refusal.UNUSABLE
            keyless && e is NullPointerException -> Refusal.UNUSABLE
            linkFailed(e) -> null
            else -> Refusal.OTHER
        }

        /** True when [e] comes of the link: a transport failure, a timeout, or a thread interrupted while waiting. */
        private fun linkFailed(e: Throwable): Boolean =
            generateSequence(e) { it.cause.takeIf { c -> c !== it } }.take(8)
                .any { it is IOException || it is TimeoutException || it is InterruptedException }

        /**
         * What signing in does once every way failed with [refusals]: a missing share is said
         * first; with a user [named], a refusal is a refused sign-in; without one, a guest
         * refused, unless the anonymous way (the first) failed only as SMBJ cannot use the
         * session over [smb3], when it is tried over SMB 2. Another status fails as itself, but
         * never as the refusal of a guest that came last: no user was turned down.
         */
        internal fun afterRefusals(named: Boolean, smb3: Boolean, refusals: List<Refusal>): Then = when {
            Refusal.NO_SHARE in refusals -> Then.NO_SHARE
            !named && smb3 && refusals.firstOrNull() == Refusal.UNUSABLE -> Then.ANONYMOUS_OVER_SMB2
            refusals.isNotEmpty() && refusals.all { it == Refusal.REFUSED || it == Refusal.UNUSABLE } ->
                if (named) Then.DENIED else Then.NO_GUEST
            !named && refusals.lastOrNull() == Refusal.REFUSED -> Then.NO_GUEST
            else -> Then.LAST_FAILURE
        }

        /** How [auth] signs in, for logs: never the user's name. */
        private fun wayName(auth: AuthenticationContext) = when {
            auth.isAnonymous -> "anonymous"
            auth.isGuest -> "guest"
            else -> "user"
        }

        /** What failed, for logs: a status or a class name, never a message, as those name the host. */
        internal fun causeName(e: Throwable): String =
            (e as? SMBApiException)?.status?.name ?: e.javaClass.simpleName

        /**
         * A failure to connect, for logs: its reason, then [causeName] of each cause in turn,
         * outermost first; a [RemoteException] stands for itself by its reason alone.
         */
        internal fun failureLine(e: Throwable): String {
            val first = if (e is RemoteException) e.cause else e
            val chain = generateSequence(first) { it.cause.takeIf { c -> c !== it } }.take(8).joinToString(" < ") { causeName(it) }
            val reason = (e as? RemoteException)?.reason?.name ?: "FAILED"
            return if (chain.isEmpty()) reason else "$reason: $chain"
        }

        /**
         * Makes a change with [block] on what [connect] gives. When the connection drops on
         * the way ([failed] says which failures are drops) the change may have been made all
         * the same: on a new connection it is made again only when [landed] does not find it
         * made, so a change made once never fails as repeated.
         */
        internal fun <D> changeOnce(connect: () -> D, failed: (Exception) -> Pair<IOException, Boolean>, landed: (D) -> Boolean, block: (D) -> Unit) {
            try {
                block(connect())
                return
            } catch (e: Exception) {
                val (error, dropped) = failed(e)
                if (!dropped) throw error
            }
            val d = connect()
            try {
                if (!landed(d)) block(d)
            } catch (e: Exception) {
                throw failed(e).first
            }
        }

        /** What servers answer that flush nothing on request: not supported, not implemented, no such request. */
        private val NO_FLUSH_STATUSES = setOf(NtStatus.STATUS_NOT_SUPPORTED.value, NtStatus.STATUS_NOT_IMPLEMENTED.value, 0xC0000010L)

        /** What a server answers for a session or share it turns down. */
        private val DENIED_STATUSES = setOf(
            NtStatus.STATUS_LOGON_FAILURE, NtStatus.STATUS_ACCESS_DENIED, NtStatus.STATUS_ACCOUNT_DISABLED,
            NtStatus.STATUS_PASSWORD_EXPIRED, NtStatus.STATUS_LOGON_TYPE_NOT_GRANTED
        )

        /** Failures to connect that are kept until [retry]: trying again would meet the same refusal. */
        private val REFUSED_REASONS =
            setOf(RemoteException.Reason.DENIED, RemoteException.Reason.NO_GUEST, RemoteException.Reason.NO_ENCRYPTION, RemoteException.Reason.NO_SHARE)

        /** What a server answers for a path where nothing is. */
        private val MISSING_STATUSES = setOf(
            NtStatus.STATUS_OBJECT_NAME_NOT_FOUND, NtStatus.STATUS_OBJECT_PATH_NOT_FOUND,
            NtStatus.STATUS_NO_SUCH_FILE, NtStatus.STATUS_NOT_A_DIRECTORY
        )

        private fun isDirectory(attributes: Long) = attributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value != 0L

        /**
         * True for a reparse point: a junction, symbolic link or mount point; not for a file or folder the
         * server only stores another way, as its [tag] tells, which a listing gives as the size of extended attributes (0: not told).
         */
        private fun isLink(attributes: Long, tag: Long = 0) =
            attributes and FileAttributes.FILE_ATTRIBUTE_REPARSE_POINT.value != 0L && tag !in STORED_TAGS && tag and CLOUD_MASK != CLOUD_TAG

        /** Reparse tags of files stored another way: deduplicated, single instance, compressed by the system, moved to slower storage, tiered by Azure File Sync (and its folders). */
        private val STORED_TAGS = setOf(0x80000013L, 0x80000007L, 0x80000017L, 0xC0000004L, 0x80000006L, 0x8000001EL, 0x90000027L)

        /** The reparse tag of what a sync app keeps in a cloud, but for the digit under [CLOUD_MASK] that varies. */
        private const val CLOUD_TAG = 0x9000001AL
        private const val CLOUD_MASK = 0xFFFF0FFFL

        private fun entryOf(path: String, attributes: Long, tag: Long = 0) = Entry(path, isDirectory(attributes), isLink(attributes, tag))

        /**
         * Deletes [top] with everything inside, deepest first: a folder's entries from
         * [list], each by [remove], then the folder, emptied. A link is removed as itself,
         * never listed, so nothing it points to goes.
         */
        internal fun deleteTree(top: Entry, list: (String) -> List<Entry>, remove: (Entry) -> Unit) {
            if (top.isDirectory && !top.isLink) {
                for (e in list(top.path)) deleteTree(e, list, remove)
            }
            remove(top)
        }

        /** True when [e] comes of a thread interrupted while waiting; a timeout is not one. */
        internal fun interrupted(e: Throwable): Boolean =
            generateSequence(e) { it.cause.takeIf { c -> c !== it } }.take(8).any { it is InterruptedException }

        private fun millis(time: FileTime?): Long = time?.toEpochMillis()?.takeIf { it > 0 } ?: 0L
    }
}
