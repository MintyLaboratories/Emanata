package minty.emanata.net

import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.Request
import okhttp3.Response
import okio.BufferedSource
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.locks.ReentrantLock

/**
 * A [response] whose [call] its server can cancel until the answer is closed, which [done]
 * hears; [onKept] hears that it stays open to be read bit by bit ([kept]).
 */
class HttpAnswer(val call: Call, val response: Response, private val onKept: () -> Unit = {}, private val done: () -> Unit) : Closeable {
    fun kept() = onKept()

    override fun close() {
        response.close()
        done()
    }
}

/** What opening a file throws when neither its answer nor its listing tells its length: it can only be read as a stream, to the end its server gives it. */
class LengthUnknown(path: String) : IOException("Length unknown: $path")

/**
 * A file open for reading. Opening asks for its first [HEAD_BYTES], which tells its
 * length and whether the server honors Range; with ranges, each read fetches what is
 * asked, or further ahead when it follows on from the last; without, the whole
 * file streams from its start, skipped forward to each read and started again for
 * a read behind it. Reads take turns; [close] cancels the one under way, never waiting.
 *
 * With [keepsAddress], later requests go straight to the address a redirect ended at
 * ([landed]; [start] when one was found before), and back to [url] once when that fails.
 * [path] names the file in messages; [listed] gives its length when no answer tells it, or throws
 * [LengthUnknown], told whether the file is coming whole.
 */
class HttpFile(
    private val server: Server,
    private val url: HttpUrl,
    private val path: String,
    private val keepsAddress: Boolean = false,
    start: HttpUrl = url,
    private val listed: (whole: Boolean) -> Long
) : RemoteInput {
    /** The connection the file is read over, and what its answers mean. */
    interface Server {
        /** What the server is called in messages. */
        val name: String

        /** True once closed: files read over it fail as on a share removed. */
        val closed: Boolean

        /** Sends [request], [started] hearing the call first; throws when no answer comes. */
        fun send(request: Request.Builder, started: (Call) -> Unit): HttpAnswer

        /** What the error [response] to a request for a file means. */
        fun failure(response: Response): IOException

        /** What an answer from [at] breaking off with [error] means. */
        fun broken(at: HttpUrl, error: IOException): IOException = RemoteException(RemoteException.Reason.UNREACHABLE, error.message, error)

        /** Hears that [file] was closed. */
        fun shut(file: HttpFile) {}
    }

    /** Where requests go now: [url], or the address its redirects ended at. */
    @Volatile
    var landed: HttpUrl = start
        private set

    override val length: Long

    override val modified: Long get() = version.time

    /** Whether the server honored Range on opening; null for a file of at most [HEAD_BYTES], which tells nothing of it. */
    var ranged: Boolean? = null
        private set

    private val lock = ReentrantLock()

    @Volatile
    private var shut = false

    /** The request a read waits on now, or the stream's; canceled by [close]. */
    @Volatile
    private var going: Call? = null

    /** The file's first bytes, fetched on opening. */
    @Volatile
    private var head = ByteArray(0)

    /** The bytes a ranged read fetched last, from [runStart]. */
    @Volatile
    private var run = ByteArray(0)

    @Volatile
    private var runStart = 0L

    /** Where the last read ended, and how far the last fetch reached ahead. */
    private var lastEnd = 0L
    private var ahead = 0

    /** Without ranges: the whole file streaming, at [streamAt]. */
    @Volatile
    private var stream: HttpAnswer? = null
    private var streamAt = 0L
    private val rangeless: Boolean

    /**
     * The version the first answer named, by its ETag and Last-Modified: later ranges of
     * another, or the whole file sent again as another, fail instead of mixing. Only a strong ETag is also sent as If-Range: servers
     * answer another one, or the date of a file just written, with the whole file.
     */
    private var version = Version(null, null, 0)

    init {
        val answer = get(0, HEAD_BYTES - 1L)
        val response = answer.response
        var keep = false
        try {
            when (response.code) {
                206 -> {
                    val range = contentRange(response)
                    if (range == null || range.first != 0L || range.second >= HEAD_BYTES) throw IOException("Unasked range from ${server.name}")
                    length = if (range.third >= 0) range.third else listed(false)
                    head = readBody(response, (range.second + 1).toInt())
                    version = versionOf(response)
                    ranged = true
                    rangeless = false
                }
                200 -> {
                    length = response.body?.contentLength()?.takeIf { it >= 0 } ?: listed(true)
                    version = versionOf(response)
                    if (length <= HEAD_BYTES) {
                        // A small file may come whole either way: it tells nothing of ranges, and it is all here.
                        head = readBody(response, length.toInt())
                        rangeless = false
                    } else {
                        ranged = false
                        rangeless = true
                        stream = answer
                        answer.kept()
                        keep = true
                    }
                }
                416 -> {
                    length = contentRange(response)?.third?.takeIf { it >= 0 } ?: listed(false)
                    rangeless = false
                }
                else -> throw server.failure(response)
            }
        } finally {
            if (!keep) answer.close()
        }
    }

    override fun read(position: Long, buffer: ByteArray, offset: Int, count: Int): Int {
        lock.lock()
        try {
            if (shut) throw closedFailure()
            if (position >= length || count <= 0) return if (count <= 0) 0 else -1
            val wanted = minOf(count.toLong(), length - position).toInt()
            val n = copy(head, 0, position, buffer, offset, wanted).takeIf { it > 0 }
                ?: copy(run, runStart, position, buffer, offset, wanted).takeIf { it > 0 }
                ?: if (rangeless) streamed(position, buffer, offset, wanted) else ranged(position, buffer, offset, wanted)
            if (n > 0) lastEnd = position + n
            return n
        } finally {
            if (shut) release()
            lock.unlock()
        }
    }

    /** Asked beside a read under way, it may tell of the bytes before it. */
    override fun holds(position: Long, count: Int): Boolean {
        val end = minOf(position + count, length)
        val run = run
        val start = runStart
        return end <= head.size || position >= start && end <= start + run.size
    }

    /** What reading a closed file throws: the share's closing, or this file's. */
    private fun closedFailure(): IOException =
        if (server.closed) RemoteException(RemoteException.Reason.UNKNOWN_SHARE) else IOException("Closed: $path")

    /** Copies what [bytes], from [start] in the file, hold at [position]; 0 when they hold nothing there. */
    private fun copy(bytes: ByteArray, start: Long, position: Long, out: ByteArray, offset: Int, count: Int): Int {
        val at = position - start
        if (at < 0 || at >= bytes.size) return 0
        val n = minOf(count.toLong(), bytes.size - at).toInt()
        System.arraycopy(bytes, at.toInt(), out, offset, n)
        return n
    }

    private fun ranged(position: Long, out: ByteArray, offset: Int, count: Int): Int {
        ahead = if (position == lastEnd) minOf(maxOf(ahead * 2, count), MAX_AHEAD_BYTES) else count
        val end = minOf(length, position + maxOf(ahead, count)) - 1
        try {
            get(position, end, version.strong).use { answer ->
                val response = answer.response
                if (response.code == 200 && version.strong != null) throw FileReplaced("Changed on ${server.name}: $path")
                if (response.code != 206) throw server.failure(response)
                val range = contentRange(response)
                if (!version.holds(versionOf(response)) || range != null && range.third >= 0 && range.third != length) throw FileReplaced("Changed on ${server.name}: $path")
                if (range == null || range.first != position || range.second > end) throw IOException("Unasked range from ${server.name}")
                run = readBody(response, (range.second - range.first + 1).toInt())
                runStart = position
            }
        } finally {
            going = null
        }
        return copy(run, runStart, position, out, offset, count).takeIf { it > 0 } ?: -1
    }

    private fun streamed(position: Long, out: ByteArray, offset: Int, count: Int): Int {
        if (stream == null || position < streamAt) {
            stream?.close()
            stream = null
            val answer = get(0, -1)
            if (answer.response.code != 200) {
                answer.close()
                throw server.failure(answer.response)
            }
            val size = answer.response.body?.contentLength() ?: -1
            if (!version.holds(versionOf(answer.response)) || size >= 0 && size != length) {
                answer.close()
                throw FileReplaced("Changed on ${server.name}: $path")
            }
            stream = answer
            answer.kept()
            streamAt = 0
        }
        val source: BufferedSource = stream!!.response.body?.source() ?: throw IOException("Empty answer")
        try {
            if (position > streamAt) {
                source.skip(position - streamAt)
                streamAt = position
            }
            val n = source.read(out, offset, count)
            if (n > 0) streamAt += n
            return n
        } catch (e: IOException) {
            stream?.close()
            stream = null
            throw brokenOff(e)
        }
    }

    /** What reading an answer that broke off with [error] throws; the next request starts from [url] again. */
    private fun brokenOff(error: IOException): IOException {
        if (shut || server.closed) return closedFailure()
        return server.broken(landed, error).also { landed = url }
    }

    /**
     * GET of bytes [from] to [to] (inclusive), only from [ifRange]'s version when given;
     * the whole file when [to] is negative. Cancelable by [close].
     */
    private fun get(from: Long, to: Long, ifRange: String? = null): HttpAnswer {
        val at = landed
        if (at != url) {
            val answer = try {
                send(at, from, to, ifRange)
            } catch (e: IOException) {
                if (shut || server.closed) throw closedFailure()
                null
            }
            if (answer != null && answer.response.code in READ) return answer
            answer?.close()
            landed = url
        }
        return send(url, from, to, ifRange).also { if (keepsAddress && it.response.code in READ) landed = it.response.request.url }
    }

    private fun send(at: HttpUrl, from: Long, to: Long, ifRange: String?): HttpAnswer {
        val r = Request.Builder().url(at).get().header("Accept-Encoding", "identity")
        if (to >= 0) r.header("Range", "bytes=$from-$to")
        if (to >= 0 && ifRange != null) r.header("If-Range", ifRange)
        try {
            return server.send(r) { call ->
                going = call
                if (shut) call.cancel()
            }
        } catch (e: IOException) {
            if (shut) throw closedFailure()
            throw e
        }
    }

    /** Exactly [size] bytes of [response]'s body. */
    private fun readBody(response: Response, size: Int): ByteArray {
        val source = response.body?.source() ?: throw IOException("Empty answer")
        return try {
            source.readByteArray(size.toLong())
        } catch (e: IOException) {
            throw brokenOff(e)
        }
    }

    /** Cancels the request under way; what the file holds goes now, or as the read under way ends. */
    override fun close() {
        shut = true
        going?.cancel()
        stream?.call?.cancel()
        server.shut(this)
        if (lock.tryLock()) {
            try {
                release()
            } finally {
                lock.unlock()
            }
        }
    }

    private fun release() {
        stream?.close()
        stream = null
        head = ByteArray(0)
        run = ByteArray(0)
    }

    private fun versionOf(response: Response) =
        Version(response.header("ETag"), response.header("Last-Modified"), response.headers.getDate("Last-Modified")?.time ?: 0)

    /** One version of a file, by the headers it came with; [time] is when it was modified, 0 when not told. */
    private class Version(private val tag: String?, private val modified: String?, val time: Long) {
        /** Its ETag, where that is strong. */
        val strong: String? = tag?.takeIf { !it.startsWith("W/") }

        /** False when [other] tells of another version; what either leaves out tells nothing. */
        fun holds(other: Version): Boolean =
            (tag == null || other.tag == null || tag.removePrefix("W/") == other.tag.removePrefix("W/")) &&
                (modified == null || other.modified == null || modified == other.modified)
    }

    companion object {
        /** What opening a file fetches at once: its length and the server's Range support come with it. */
        const val HEAD_BYTES = 64 * 1024

        /** The most a read fetches ahead of what was asked. */
        const val MAX_AHEAD_BYTES = 4 shl 20

        /** The answers a file is read from: whole, a range, or none left there. */
        private val READ = setOf(200, 206, 416)

        /** First, last and total bytes of a `Content-Range: bytes a-b/total` (total -1 when `*`), or of `bytes *\/total` (first and last -1). */
        internal fun contentRange(response: Response): Triple<Long, Long, Long>? = parseContentRange(response.header("Content-Range"))

        internal fun parseContentRange(value: String?): Triple<Long, Long, Long>? {
            val v = value?.trim() ?: return null
            if (!v.startsWith("bytes ", ignoreCase = true)) return null
            val spec = v.substring(6).trim()
            val total = spec.substringAfter('/', "").trim().let { if (it == "*") -1L else it.toLongOrNull() ?: return null }
            val span = spec.substringBefore('/').trim()
            if (span == "*") return Triple(-1L, -1L, total)
            val first = span.substringBefore('-').toLongOrNull() ?: return null
            val last = span.substringAfter('-', "").toLongOrNull() ?: return null
            if (first < 0 || last < first || (total >= 0 && last >= total)) return null
            return Triple(first, last, total)
        }
    }
}
