package minty.emanata.net

import minty.emanata.testing.Waits
import java.io.DataInputStream
import java.io.EOFException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * A minimal SMB 2/3 server on the loopback for sign-in tests: it negotiates the first of
 * its [dialects] the client offers, runs NTLM session setup (a challenge, then the
 * client's answer, taken by user name: "" anonymous, "Guest", or a user) as [sessions]
 * says, connects [share] for the users [trees] lets in, and serves [files], or answers every
 * file open "not found" without them. It negotiates with [securityMode] (1 signing enabled, 3 required), yet
 * nothing is signed or checked: it tells how a client gets through sign-in, not whether
 * its keys are right. With [canEncrypt] it offers to encrypt over SMB 3.0.2, but reads nothing
 * encrypted: it drops the connection at the first such request. With [canLease] a client asking to keep folders
 * open under a lease may, over SMB 3. [events] lists what happened, in order. [hangUp] ends connections as a
 * server going away does behind a link that hides it.
 */
internal class FakeSmbServer(
    private val dialects: List<Int>,
    private val share: String = "books",
    private val sessions: (String) -> Answer,
    private val trees: (String) -> Boolean = { true },
    private val securityMode: Int = 1,
    private val files: FakeSmbFiles? = null,
    private val canEncrypt: Boolean = false,
    private val canLease: Boolean = false
) : AutoCloseable {

    /** How a session setup ends: [status] (0 success, [DROP] to close the connection), with [flags] (1 guest, 2 anonymous) on success. */
    data class Answer(val status: Long = 0, val flags: Int = 0)

    /** Drops the connection on the file requests it says so for, by [FakeSmbFiles.label]: before they are carried out, or after, the answer lost. */
    @Volatile
    var drop: (String) -> Drop = { Drop.NONE }

    enum class Drop { NONE, BEFORE, AFTER }

    /** Stands around the answering of each file request not dropped, by its label: may wait, change files before it, or answer otherwise; null drops the connection. */
    @Volatile
    var around: (String, () -> FakeSmbFiles.Reply) -> FakeSmbFiles.Reply? = { _, answer -> answer() }

    /** Connections open now. */
    val live: Int get() = serving.get()
    private val serving = AtomicInteger()

    val events = CopyOnWriteArrayList<String>()

    /** Whether each connection offered to encrypt, in order. */
    val encrypts = CopyOnWriteArrayList<Boolean>()
    val connections = AtomicInteger()
    private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    private val sockets = CopyOnWriteArrayList<Socket>()

    /** The connections hung up on ([hangUp]), each open until the client is heard from on it. */
    private val hungUp = ConcurrentHashMap<Socket, CountDownLatch>()
    private val nextSession = AtomicLong(0x1000)
    private val nextTree = AtomicInteger(1)

    /** Who each session signed in as. */
    private val users = ConcurrentHashMap<Long, String>()

    val port: Int get() = server.localPort

    init {
        thread(isDaemon = true, name = "fake-smb") {
            runCatching {
                while (true) {
                    val socket = server.accept()
                    connections.incrementAndGet()
                    sockets += socket
                    thread(isDaemon = true, name = "fake-smb-conn") { serve(socket) }
                }
            }
        }
    }

    override fun close() {
        server.close()
        sockets.forEach { runCatching { it.close() } }
    }

    /** From now on takes what comes on the connections now open, and never answers. */
    fun fallSilent() {
        hungUp += sockets.filter { !it.isClosed }.associateWith { CountDownLatch(1) }
    }

    /** Drops every connection now open. */
    fun dropAll() = sockets.forEach { runCatching { it.close() } }

    /**
     * Ends the server's side of every connection now open: the client reads the end of the
     * stream, while what it sends is taken and never answered, nor refused with a reset.
     * Returns once each client sent something after that or closed its side.
     */
    fun hangUp() {
        val now = sockets.filter { !it.isClosed }.associateWith { CountDownLatch(1) }
        hungUp += now
        now.keys.forEach { it.shutdownOutput() }
        for (heard in now.values) check(heard.await(Waits.LIVENESS_MS, TimeUnit.MILLISECONDS)) { "The client did not notice the hang-up" }
    }

    private fun serve(socket: Socket) {
        val input = DataInputStream(socket.getInputStream())
        val output = socket.getOutputStream()
        val sessions = HashSet<Long>()
        serving.incrementAndGet()
        try {
            while (true) {
                val frame = input.readInt()
                val data = ByteArray(frame and 0xFFFFFF)
                input.readFully(data)
                hungUp[socket]?.let {
                    it.countDown()
                    continue
                }
                val request = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
                sessions += request.getLong(40)
                val reply = answer(request) ?: break
                val out = ByteBuffer.allocate(4 + reply.size).order(ByteOrder.BIG_ENDIAN).putInt(reply.size).put(reply)
                output.write(out.array())
                output.flush()
            }
        } catch (_: EOFException) {
        } catch (_: java.io.IOException) {
        } finally {
            runCatching { socket.close() }
            files?.ended(sessions)
            serving.decrementAndGet()
            hungUp[socket]?.countDown()
        }
    }

    /** The answer to request [r]; null to drop the connection. */
    private fun answer(r: ByteBuffer): ByteArray? {
        if (r.get(0) == TRANSFORMED) {
            events += "encrypted"
            return null
        }
        val command = r.getShort(12).toInt()
        val messageId = r.getLong(24)
        val sessionId = r.getLong(40)
        files?.label(command, r)?.let { label ->
            events += label
            val lost = drop(label)
            if (lost == Drop.BEFORE) return null
            val reply = around(label) { files.answer(command, r) } ?: return null
            if (lost == Drop.AFTER) return null
            if (reply.status != 0L) return error(reply.status, command, messageId, sessionId)
            return packet(0, command, messageId, sessionId, room = reply.body.size) { put(reply.body) }
        }
        return when (command) {
            NEGOTIATE -> negotiate(r, messageId)
            SESSION_SETUP -> sessionSetup(r, messageId, sessionId)
            TREE_CONNECT -> treeConnect(r, messageId, sessionId)
            CREATE -> {
                events += "create"
                error(STATUS_OBJECT_NAME_NOT_FOUND, command, messageId, sessionId)
            }
            LOGOFF, TREE_DISCONNECT, ECHO -> packet(0, command, messageId, sessionId) { putShort(4).putShort(0) }
            else -> error(STATUS_NOT_SUPPORTED, command, messageId, sessionId)
        }
    }

    private fun negotiate(r: ByteBuffer, messageId: Long): ByteArray {
        val count = r.getShort(66).toInt()
        val offered = List(count) { r.getShort(100 + 2 * it).toInt() and 0xFFFF }
        val dialect = dialects.firstOrNull { it in offered }
        events += "negotiate ${offered.joinToString(",") { hex(it) }} -> ${dialect?.let(::hex) ?: "none"}"
        val asked = r.getInt(64 + 8)
        encrypts += asked and CAP_ENCRYPTION != 0
        dialect ?: return error(STATUS_NOT_SUPPORTED, NEGOTIATE, messageId, 0)
        val smb311 = dialect == 0x0311
        return packet(0, NEGOTIATE, messageId, 0) {
            putShort(65).putShort(securityMode).putShort(dialect).putShort(if (smb311) 1 else 0)
            put(ByteArray(16) { 7 }) // ServerGuid
            putInt((if (canEncrypt) CAP_ENCRYPTION else 0) or (if (canLease) asked and CAP_DIRECTORY_LEASING else 0)) // Capabilities
            putInt(1 shl 20).putInt(1 shl 20).putInt(1 shl 20)
            putLong(0).putLong(0)
            putShort(128).putShort(0) // no security buffer: NTLM is chosen
            putInt(if (smb311) 128 else 0)
            if (smb311) {
                // SMB2_PREAUTH_INTEGRITY_CAPABILITIES: SHA-512, a 32-byte salt.
                putShort(1).putShort(38).putInt(0).putShort(1).putShort(32).putShort(1).put(ByteArray(32) { 3 })
            } else {
                put(0)
            }
        }
    }

    private fun sessionSetup(r: ByteBuffer, messageId: Long, sessionId: Long): ByteArray? {
        val offset = r.getShort(64 + 12).toInt() and 0xFFFF
        val length = r.getShort(64 + 14).toInt() and 0xFFFF
        val token = ByteArray(length).also { r.position(offset); r.get(it) }
        val at = indexOf(token, NTLMSSP)
        val type = ByteBuffer.wrap(token).order(ByteOrder.LITTLE_ENDIAN).getInt(at + 8)
        if (type == 1) {
            val id = nextSession.getAndIncrement()
            return setupReply(STATUS_MORE_PROCESSING_REQUIRED, 0, messageId, id, negTokenTarg(challenge()))
        }
        val ntlm = ByteBuffer.wrap(token).order(ByteOrder.LITTLE_ENDIAN)
        val userLength = ntlm.getShort(at + 36).toInt() and 0xFFFF
        val userOffset = ntlm.getInt(at + 40)
        val user = String(token, at + userOffset, userLength, Charsets.UTF_16LE)
        val a = sessions(user)
        if (a.status == DROP) return null
        events += "session ${label(user)} -> ${if (a.status == 0L) "flags ${a.flags}" else "refused"}"
        if (a.status != 0L) return error(a.status, SESSION_SETUP, messageId, sessionId)
        users[sessionId] = user
        return setupReply(0, a.flags, messageId, sessionId, ByteArray(0))
    }

    private fun setupReply(status: Long, flags: Int, messageId: Long, sessionId: Long, token: ByteArray) =
        packet(status, SESSION_SETUP, messageId, sessionId) {
            putShort(9).putShort(flags).putShort(72).putShort(token.size)
            if (token.isEmpty()) put(0) else put(token)
        }

    private fun treeConnect(r: ByteBuffer, messageId: Long, sessionId: Long): ByteArray {
        val offset = r.getShort(64 + 4).toInt() and 0xFFFF
        val length = r.getShort(64 + 6).toInt() and 0xFFFF
        val path = ByteArray(length).also { r.position(offset); r.get(it) }.toString(Charsets.UTF_16LE)
        val name = path.substringAfterLast('\\')
        val user = users[sessionId] ?: return error(STATUS_USER_SESSION_DELETED, TREE_CONNECT, messageId, sessionId)
        val status = when {
            !name.equals(share, ignoreCase = true) -> STATUS_BAD_NETWORK_NAME
            !trees(user) -> STATUS_ACCESS_DENIED
            else -> 0L
        }
        events += "tree $name as ${label(user)} -> ${if (status == 0L) "connected" else "refused"}"
        if (status != 0L) return error(status, TREE_CONNECT, messageId, sessionId)
        return packet(0, TREE_CONNECT, messageId, sessionId, tree = nextTree.getAndIncrement()) {
            putShort(16).put(1).put(0).putInt(0).putInt(0).putInt(0x001F01FF)
        }
    }

    private fun error(status: Long, command: Int, messageId: Long, sessionId: Long) =
        packet(status, command, messageId, sessionId) { putShort(9).put(0).put(0).putInt(0).put(0) }

    private fun packet(status: Long, command: Int, messageId: Long, sessionId: Long, tree: Int = 0, room: Int = 4096, body: ByteBuffer.() -> Unit): ByteArray {
        val b = ByteBuffer.allocate(64 + room).order(ByteOrder.LITTLE_ENDIAN)
        b.put(byteArrayOf(0xFE.toByte(), 'S'.code.toByte(), 'M'.code.toByte(), 'B'.code.toByte()))
        b.putShort(64).putShort(1).putInt(status.toInt()).putShort(command.toShort()).putShort(64)
        b.putInt(1) // SMB2_FLAGS_SERVER_TO_REDIR
        b.putInt(0).putLong(messageId).putInt(0).putInt(tree).putLong(sessionId).put(ByteArray(16))
        b.body()
        return b.array().copyOf(b.position())
    }

    private fun ByteBuffer.putShort(v: Int): ByteBuffer = putShort(v.toShort())

    private fun ByteBuffer.put(v: Int): ByteBuffer = put(v.toByte())

    /** A SPNEGO NegTokenTarg (DER): accept-incomplete, NTLMSSP, [token]. */
    private fun negTokenTarg(token: ByteArray): ByteArray {
        val result = der(0xA0, der(0x0A, byteArrayOf(1)))
        val mech = der(0xA1, der(0x06, byteArrayOf(0x2B, 0x06, 0x01, 0x04, 0x01, 0x82.toByte(), 0x37, 0x02, 0x02, 0x0A)))
        val response = der(0xA2, der(0x04, token))
        return der(0xA1, der(0x30, result + mech + response))
    }

    /** A DER element: [tag], its length, [content]. */
    private fun der(tag: Int, content: ByteArray): ByteArray {
        val n = content.size
        val length = when {
            n < 0x80 -> byteArrayOf(n.toByte())
            n < 0x100 -> byteArrayOf(0x81.toByte(), n.toByte())
            else -> byteArrayOf(0x82.toByte(), (n shr 8).toByte(), n.toByte())
        }
        return byteArrayOf(tag.toByte()) + length + content
    }

    /** An NTLM CHALLENGE: Unicode, NTLM, extended session security, 128-bit, key exchange, a target info naming the host. */
    private fun challenge(): ByteArray {
        val info = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN)
        val host = "FAKE".toByteArray(Charsets.UTF_16LE)
        info.putShort(1).putShort(host.size).put(host).putShort(0).putShort(0) // MsvAvNbComputerName, MsvAvEOL
        val infoBytes = info.array().copyOf(info.position())
        val flags = 0x1 or 0x4 or 0x200 or 0x8000 or 0x80000 or 0x800000 or 0x20000000 or 0x40000000
        val b = ByteBuffer.allocate(56 + infoBytes.size).order(ByteOrder.LITTLE_ENDIAN)
        b.put(NTLMSSP).putInt(2)
        b.putShort(0).putShort(0).putInt(56) // TargetNameFields
        b.putInt(flags)
        b.put(ByteArray(8) { 0x11 }) // ServerChallenge
        b.put(ByteArray(8)) // Reserved
        b.putShort(infoBytes.size).putShort(infoBytes.size).putInt(56) // TargetInfoFields
        b.put(ByteArray(8)) // Version
        b.put(infoBytes)
        return b.array()
    }

    companion object {
        const val SMB_2_0_2 = 0x0202
        const val SMB_2_1 = 0x0210
        const val SMB_3_0_2 = 0x0302
        const val SMB_3_1_1 = 0x0311

        /** Closes the connection instead of answering. */
        const val DROP = -1L

        const val FLAG_GUEST = 1
        const val FLAG_ANONYMOUS = 2

        const val STATUS_ACCESS_DENIED = 0xC0000022L
        const val STATUS_LOGON_FAILURE = 0xC000006DL
        const val STATUS_INSUFF_SERVER_RESOURCES = 0xC0000205L
        const val STATUS_NETWORK_SESSION_EXPIRED = 0xC000035CL
        private const val STATUS_MORE_PROCESSING_REQUIRED = 0xC0000016L
        private const val STATUS_NOT_SUPPORTED = 0xC00000BBL
        private const val STATUS_BAD_NETWORK_NAME = 0xC00000CCL
        private const val STATUS_USER_SESSION_DELETED = 0xC0000203L
        private const val STATUS_OBJECT_NAME_NOT_FOUND = 0xC0000034L

        private const val CAP_DIRECTORY_LEASING = 0x20
        private const val CAP_ENCRYPTION = 0x40

        /** What an encrypted request starts with, instead of 0xFE. */
        private const val TRANSFORMED = 0xFD.toByte()
        private const val NEGOTIATE = 0
        private const val SESSION_SETUP = 1
        private const val LOGOFF = 2
        private const val TREE_CONNECT = 3
        private const val TREE_DISCONNECT = 4
        private const val CREATE = 5
        private const val ECHO = 0x0D

        private val NTLMSSP = "NTLMSSP\u0000".toByteArray(Charsets.US_ASCII)

        fun label(user: String) = if (user.isEmpty()) "anonymous" else user

        private fun hex(dialect: Int) = "%04x".format(dialect)

        private fun indexOf(data: ByteArray, sought: ByteArray): Int =
            (0..data.size - sought.size).first { i -> sought.indices.all { data[i + it] == sought[it] } }
    }
}
