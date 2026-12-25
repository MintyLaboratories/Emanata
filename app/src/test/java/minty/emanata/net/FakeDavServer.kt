package minty.emanata.net

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.URLDecoder
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * A WebDAV server on this machine serving local folder [dir] under [prefix], for
 * tests: PROPFIND (depth 0 and 1) and GET, with Range unless [ranges] is off; MKCOL,
 * PUT, MOVE, COPY and DELETE, unless [readOnly]; and Basic sign-in when [password] is
 * set. It records each request and the file bytes it sends.
 */
class FakeDavServer(private val dir: File, private val prefix: String = "/dav") : Closeable {
    private val server = MockWebServer()

    @Volatile
    var ranges = true

    /**
     * Acts as Apache does for files written within the last minute: ETags are weak, and any
     * If-Range is answered with the whole file.
     */
    @Volatile
    var freshFiles = false

    /** The time told of a file as it is sent, null for none; listings tell its own. */
    @Volatile
    var sentTime: (File) -> Long? = { it.lastModified() }

    /** Whether listings tell file sizes. */
    @Volatile
    var sizes = true

    /** Sends file bodies at [SLOW_BYTES_PER_SECOND] while on. */
    @Volatile
    var slow = false

    /**
     * Holds the next answer until this opens, as a server waking its disk would; once.
     * Closing the server ends the hold and drops the connection instead.
     */
    @Volatile
    var spinUp: CountDownLatch? = null

    /** Answers [spinUp] holds now. */
    val heldAtSpinUp = AtomicInteger()

    @Volatile
    var user = ""

    /** Turns every change down with 403. */
    @Volatile
    var readOnly = false

    /** Makes files over others and folders over folders, whatever If-None-Match says, as some servers do. */
    @Volatile
    var overwrites = false

    /** Answers COPY with 501, as a server without it. */
    @Volatile
    var noCopy = false

    /** Answers every COPY with this code instead, when set. */
    @Volatile
    var copyAnswer: Int? = null

    /** Answers every MKCOL, PUT, MOVE, COPY and DELETE with this code instead, when set. */
    @Volatile
    var changeAnswer: Int? = null

    /** Drops the connection on the requests it says so for: before they are carried out, or after, the answer lost. */
    @Volatile
    var drop: (RecordedRequest) -> Drop = { Drop.NONE }

    enum class Drop { NONE, BEFORE, AFTER }

    /** Stands around the answering of each request not dropped: may wait, change files before it, or answer otherwise. */
    @Volatile
    var around: (RecordedRequest, () -> MockResponse) -> MockResponse = { _, answer -> answer() }

    @Volatile
    var password = ""

    /** Free and used bytes the server tells; null to tell none. */
    @Volatile
    var quota: Pair<Long, Long>? = 3_000_000_000L to 5_000_000_000L

    val requests = CopyOnWriteArrayList<RecordedRequest>()

    /** Released by [close]: ends a [spinUp] hold. */
    private val closing = CountDownLatch(1)

    /** The status listings tell of files and folders instead of anything about them, by name, as of ones the server may not read. */
    val unread = ConcurrentHashMap<String, Int>()

    /** Whether the server answers for one of [unread] alone as in its folder's listing. */
    @Volatile
    var unreadAlone = false

    /** Ends each folder's listing with a 507 for the folder itself, as servers do that list only part of it. */
    @Volatile
    var cutsShort = false

    /** Status codes to answer with instead, by path below [prefix]. */
    val errors = ConcurrentHashMap<String, Int>()

    @Volatile
    var bytesSent = 0L
        private set

    init {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                val gate = synchronized(this) { spinUp.also { spinUp = null } }
                if (gate != null) {
                    heldAtSpinUp.incrementAndGet()
                    try {
                        while (!gate.await(10, TimeUnit.MILLISECONDS)) {
                            if (closing.count == 0L) return MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
                        }
                    } finally {
                        heldAtSpinUp.decrementAndGet()
                    }
                }
                val lost = drop(request)
                if (lost == Drop.BEFORE) return MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
                // Thrown, it would leave the client waiting for an answer.
                val answer = try {
                    around(request) { answer(request) }
                } catch (e: IOException) {
                    MockResponse().setResponseCode(500)
                }
                return if (lost == Drop.AFTER) MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST) else answer
            }
        }
        server.start()
    }

    /** The share's address on this server, at folder [path] below [prefix]. */
    fun url(path: String = ""): DavUrl = DavUrl(false, "localhost", server.port, (prefix.trim('/') + "/" + path).trim('/'))

    fun share(id: String = "d1", name: String = "Share D", user: String = this.user, password: String = this.password) =
        Share(id, name, url(), user, password)

    /** The requests made with [method], by path. */
    fun paths(method: String): List<String> = requests.filter { it.method == method }.map { it.path!! }

    override fun close() {
        closing.countDown()
        server.shutdown()
    }

    private fun answer(request: RecordedRequest): MockResponse {
        if (password.isNotEmpty() && request.getHeader("Authorization") != okhttp3.Credentials.basic(user, password)) {
            return MockResponse().setResponseCode(401).addHeader("WWW-Authenticate", "Basic realm=\"test\"")
        }
        val raw = request.requestUrl!!.encodedPath
        if (!raw.startsWith(prefix)) return MockResponse().setResponseCode(404)
        val rel = relOf(raw)
        errors[rel]?.let { return MockResponse().setResponseCode(it) }
        val file = if (rel.isEmpty()) dir else File(dir, rel)
        return when (request.method) {
            "PROPFIND" -> propfind(request, file, raw)
            "GET" -> get(request, file)
            "MKCOL", "PUT", "MOVE", "COPY", "DELETE" -> when {
                readOnly -> MockResponse().setResponseCode(403)
                changeAnswer != null -> MockResponse().setResponseCode(changeAnswer!!)
                else -> change(request, file)
            }
            else -> MockResponse().setResponseCode(405)
        }
    }

    private fun propfind(request: RecordedRequest, file: File, raw: String): MockResponse {
        if (!file.exists()) return MockResponse().setResponseCode(404)
        val body = request.body.readUtf8()
        val xml = StringBuilder("""<?xml version="1.0" encoding="utf-8"?><D:multistatus xmlns:D="DAV:">""")
        val self = if (file.isDirectory) raw.trimEnd('/') + "/" else raw
        xml.append(unread[file.name]?.takeIf { unreadAlone }?.let { failed(self, it) } ?: entry(self, file, body))
        if (request.getHeader("Depth") == "1" && file.isDirectory) {
            for (child in file.listFiles()!!.sortedBy { it.name }) {
                val href = self + encode(child.name) + if (child.isDirectory) "/" else ""
                xml.append(unread[child.name]?.let { failed(href, it) } ?: entry(href, child, body))
            }
            if (cutsShort) xml.append("<D:response><D:href>$self</D:href><D:status>HTTP/1.1 507 Insufficient Storage</D:status></D:response>")
        }
        xml.append("</D:multistatus>")
        return MockResponse().setResponseCode(207).setHeader("Content-Type", "application/xml; charset=utf-8").setBody(xml.toString())
    }

    private fun failed(href: String, status: Int) = "<D:response><D:href>$href</D:href><D:status>HTTP/1.1 $status Failed</D:status></D:response>"

    private fun entry(href: String, file: File, asked: String): String {
        val props = StringBuilder()
        if ("quota-available-bytes" in asked) {
            val q = quota ?: return "<D:response><D:href>$href</D:href><D:propstat><D:prop><D:quota-available-bytes/><D:quota-used-bytes/></D:prop><D:status>HTTP/1.1 404 Not Found</D:status></D:propstat></D:response>"
            props.append("<D:quota-available-bytes>${q.first}</D:quota-available-bytes><D:quota-used-bytes>${q.second}</D:quota-used-bytes>")
        } else {
            props.append(if (file.isDirectory) "<D:resourcetype><D:collection/></D:resourcetype>" else "<D:resourcetype/>")
            if (file.isFile && sizes) props.append("<D:getcontentlength>${file.length()}</D:getcontentlength>")
            props.append("<D:getlastmodified>${HTTP_DATE.format(Instant.ofEpochMilli(file.lastModified()))}</D:getlastmodified>")
        }
        return "<D:response><D:href>$href</D:href><D:propstat><D:prop>$props</D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>"
    }

    private fun get(request: RecordedRequest, file: File): MockResponse {
        if (!file.isFile) return MockResponse().setResponseCode(404)
        val length = file.length()
        val etag = (if (freshFiles) "W/" else "") + "\"$length-${file.lastModified()}\""
        val modified = sentTime(file)?.let { HTTP_DATE.format(Instant.ofEpochMilli(it)) }
        // A range of another version than If-Range names: the whole file instead.
        val range = request.getHeader("Range")?.takeIf { ranges && request.getHeader("If-Range").let { it == null || it == etag && !freshFiles } }
            ?.removePrefix("bytes=")?.split('-')
        if (range == null) return paced(MockResponse().setResponseCode(200).setHeader("ETag", etag).modified(modified).setBody(slice(file, 0, length)))
        val from = range[0].toLong()
        if (from >= length) return MockResponse().setResponseCode(416).setHeader("Content-Range", "bytes */$length")
        val to = minOf(range[1].toLongOrNull() ?: (length - 1), length - 1)
        return paced(
            MockResponse().setResponseCode(206)
                .setHeader("ETag", etag)
                .modified(modified)
                .setHeader("Content-Range", "bytes $from-$to/$length")
                .setBody(slice(file, from, to - from + 1))
        )
    }

    private fun MockResponse.modified(date: String?): MockResponse = if (date == null) this else setHeader("Last-Modified", date)

    private fun change(request: RecordedRequest, file: File): MockResponse {
        val code = when (request.method) {
            "MKCOL" -> when {
                file.exists() -> if (overwrites && file.isDirectory) 201 else 405
                !file.parentFile!!.isDirectory -> 409
                else -> if (file.mkdir()) 201 else 500
            }
            "PUT" -> when {
                !overwrites && request.getHeader("If-None-Match") == "*" && file.exists() -> 412
                file.isDirectory -> 405
                !file.parentFile!!.isDirectory -> 409
                else -> {
                    file.writeBytes(request.body.readByteArray())
                    201
                }
            }
            "DELETE" -> if (!file.exists()) 404 else if (file.deleteRecursively()) 204 else 500
            else -> {
                if (request.method == "COPY" && noCopy) return MockResponse().setResponseCode(501)
                if (request.method == "COPY") copyAnswer?.let { return MockResponse().setResponseCode(it) }
                val destination = request.getHeader("Destination") ?: return MockResponse().setResponseCode(400)
                val raw = destination.toHttpUrl().encodedPath
                if (!raw.startsWith(prefix)) return MockResponse().setResponseCode(502)
                val target = File(dir, relOf(raw))
                when {
                    !file.exists() -> 404
                    target.exists() && request.getHeader("Overwrite") == "F" -> 412
                    !target.parentFile!!.isDirectory -> 409
                    request.method == "MOVE" -> {
                        if (target.exists()) target.deleteRecursively()
                        if (file.renameTo(target)) 201 else 500
                    }
                    else -> {
                        file.copyRecursively(target, overwrite = true)
                        201
                    }
                }
            }
        }
        return MockResponse().setResponseCode(code)
    }

    private fun relOf(raw: String): String =
        raw.removePrefix(prefix).split('/').filter { it.isNotEmpty() }.joinToString("/") { URLDecoder.decode(it.replace("+", "%2B"), "UTF-8") }

    private fun paced(response: MockResponse): MockResponse =
        if (slow) response.throttleBody(SLOW_BYTES_PER_SECOND, 1, TimeUnit.SECONDS) else response

    private fun slice(file: File, from: Long, count: Long): Buffer {
        val bytes = ByteArray(count.toInt())
        RandomAccessFile(file, "r").use {
            it.seek(from)
            it.readFully(bytes)
        }
        bytesSent += count
        return Buffer().write(bytes)
    }

    companion object {
        private val HTTP_DATE = DateTimeFormatter.RFC_1123_DATE_TIME.withZone(ZoneOffset.UTC)

        const val SLOW_BYTES_PER_SECOND = 16L * 1024

        fun encode(name: String): String = java.net.URLEncoder.encode(name, "UTF-8").replace("+", "%20")
    }
}
