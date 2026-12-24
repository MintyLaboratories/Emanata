package minty.emanata.net

import minty.emanata.files.FileSpaces
import minty.emanata.files.ShareUpload
import minty.emanata.files.UploadJournal
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * A real server on this machine that live tests write to, one of those `EMANATA_LIVE_SHARES`
 * names (`name=smb://user:password@127.0.0.1:port` or `name=http://…`, separated by spaces;
 * `tools/live-shares/run.sh` starts them). It serves the shares `books`, `readonly` (the same
 * files, no change taken), `nodelete` (nothing deleted), `full` (a few megabytes in all) and,
 * over SMB, the files of `books` as `streams` (`name:stream` naming a stream) and `encrypted`.
 */
internal class LiveServer(val name: String, private val address: URI?) {
    val isSmb = address?.scheme == "smb"

    val port: Int get() = address!!.port

    /** Its share [share], reached at [port]: its own, or a [Cutter]'s. */
    fun share(share: String, port: Int = this.port): Share {
        val (user, password) = address!!.userInfo.split(':', limit = 2)
        val path = if (isSmb) SharePath(address.host, port, share, "") else DavUrl(false, address.host, port, share)
        return Share(share, share, path, user, password)
    }

    /** Runs docker's [command] on the server's container, `emanata-live-<name>`, with [arguments], and waits for it; what it printed. */
    fun docker(command: String, vararg arguments: String): String {
        val run = ProcessBuilder("docker", command, "emanata-live-$name", *arguments).redirectErrorStream(true).start()
        val said = run.inputStream.readBytes().decodeToString()
        check(run.waitFor(60, TimeUnit.SECONDS) && run.exitValue() == 0) { "docker $command: $said" }
        return said
    }

    override fun toString() = name

    companion object {
        private val listed = System.getenv("EMANATA_LIVE_SHARES").orEmpty().split(' ').filter { it.isNotBlank() }

        val given: Boolean get() = listed.isNotEmpty()

        /** The servers given, or one that is none. */
        fun all(): List<LiveServer> = listed.map {
            val address = URI(it.substringAfter('='))
            // Never a real share by mistake.
            require(address.host == "127.0.0.1") { "Only servers on 127.0.0.1" }
            LiveServer(it.substringBefore('='), address)
        }.ifEmpty { listOf(LiveServer("none", null)) }

        /**
         * Puts right what uploads left in folder [dir], as each listing of it does, until it is [tidy], for 10 s at
         * most: Samba keeps a deleted file until it misses the connection that wrote it. While the [journal]
         * still waits for an upload not found, for [LATE_MS] at least: rclone stores one cut off a moment later.
         */
        fun putRight(journal: UploadJournal, dir: String, tidy: () -> Boolean) {
            val start = System.nanoTime()
            fun passed(ms: Long) = System.nanoTime() - start > TimeUnit.MILLISECONDS.toNanos(ms)
            while (true) {
                ShareUpload.recover(journal, FileSpaces.of(dir), dir, Remotes.list(dir).map { it.name })
                if (tidy() && (journal.entries().isEmpty() || passed(LATE_MS)) || passed(10_000)) return
                Thread.sleep(50)
            }
        }

        /** Well over the 130 ms at most seen until rclone showed an upload cut off. */
        private const val LATE_MS = 500L
    }
}

/**
 * A way to the server at port [target] of this machine on which connections can be cut: [cut]
 * is asked for each piece a client sends, and says whether the connection drops before the
 * server gets it, or once the server answered it, the answer lost. While [refuses], every
 * connection is closed at once.
 */
internal class Cutter(private val target: Int, private val cut: () -> Cut) : AutoCloseable {
    enum class Cut { NONE, BEFORE, AFTER }

    private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val open = CopyOnWriteArrayList<Socket>()

    val port: Int get() = socket.localPort

    @Volatile
    var refuses = false

    init {
        thread(isDaemon = true) {
            while (!socket.isClosed) {
                val client = runCatching { socket.accept() }.getOrNull() ?: break
                if (refuses) client.close() else runCatching { serve(client) }.onFailure { client.close() }
            }
        }
    }

    private fun serve(client: Socket) {
        val server = Socket("127.0.0.1", target)
        val both = listOf(client, server)
        open += both
        val lost = AtomicBoolean()
        fun end() {
            for (s in both) runCatching { s.close() }
            open -= both.toSet()
        }
        thread(isDaemon = true) {
            pump(client.getInputStream(), server.getOutputStream()) {
                when (cut()) {
                    Cut.NONE -> true
                    Cut.BEFORE -> false
                    Cut.AFTER -> true.also { lost.set(true) }
                }
            }
            end()
        }
        thread(isDaemon = true) {
            pump(server.getInputStream(), client.getOutputStream()) { !lost.get() }
            end()
        }
    }

    /** Hands on what comes from [from] while [passes] lets it. */
    private fun pump(from: InputStream, to: OutputStream, passes: () -> Boolean) {
        val buffer = ByteArray(1 shl 20)
        runCatching {
            while (true) {
                val n = from.read(buffer)
                if (n < 0 || !passes()) return
                to.write(buffer, 0, n)
            }
        }
    }

    override fun close() {
        socket.close()
        for (s in open) runCatching { s.close() }
    }
}
