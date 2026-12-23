package minty.emanata.net

import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okio.Buffer
import okio.GzipSink
import okio.buffer
import java.io.Closeable
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A web of sites on this machine for tests: every name leads here, over https ([https]) and
 * plain http ([http]), each host answering its own pages. It records what each was asked.
 * While it is open, addresses on this machine count as public unless [realAddresses].
 */
class FakeWeb(realAddresses: Boolean = false) : Closeable {
    private val cert = HeldCertificate.Builder()
        .addSubjectAlternativeName("archive.org").addSubjectAlternativeName("*.archive.org")
        .addSubjectAlternativeName("*.example").addSubjectAlternativeName("*.lan").addSubjectAlternativeName("archive.org.example").build()
    private val trust = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
    private val secure = MockWebServer()
    private val plain = MockWebServer()
    private val ownAddress = WebGuard.ownAddress

    /** One request: the [host] and [path] asked (query included), and the request itself. */
    class Asked(val secure: Boolean, val host: String, val path: String, val request: RecordedRequest) {
        val auth: String? get() = request.getHeader("Authorization")
        val range: String? get() = request.getHeader("Range")
        override fun toString() = "$host$path${range?.let { " $it" }.orEmpty()}"
    }

    val asked = CopyOnWriteArrayList<Asked>()

    /** What answers each `host/path`, the query left out. */
    private val pages = ConcurrentHashMap<String, (RecordedRequest) -> MockResponse>()

    init {
        fun answers(https: Boolean) = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val host = request.getHeader("Host")!!.substringBeforeLast(':')
                asked += Asked(https, host, request.path!!, request)
                return pages[host + request.requestUrl!!.encodedPath]?.invoke(request) ?: MockResponse().setResponseCode(404)
            }
        }
        secure.dispatcher = answers(true)
        plain.dispatcher = answers(false)
        secure.useHttps(HandshakeCertificates.Builder().heldCertificate(cert).build().sslSocketFactory(), false)
        secure.protocols = listOf(Protocol.HTTP_1_1)
        secure.start()
        plain.start()
        if (!realAddresses) WebGuard.ownAddress = { false }
    }

    /** Leads every name here. */
    val client: OkHttpClient = OkHttpClient.Builder()
        .dns(object : Dns {
            override fun lookup(hostname: String) = listOf(InetAddress.getLoopbackAddress())
        })
        .sslSocketFactory(trust.sslSocketFactory(), trust.trustManager).build()

    fun https(host: String, path: String = "/"): HttpUrl = "https://$host:${secure.port}$path".toHttpUrl()

    fun http(host: String, path: String = "/"): HttpUrl = "http://$host:${plain.port}$path".toHttpUrl()

    /** What [host] answers for [path] (as encoded, no query). */
    fun on(host: String, path: String, answer: (RecordedRequest) -> MockResponse) {
        pages[host + path] = answer
    }

    /** What answers [host]'s [path] now, for a test to put something before it. */
    fun answerOf(host: String, path: String): (RecordedRequest) -> MockResponse = pages.getValue(host + path)

    fun text(host: String, path: String, body: String, type: String = "text/plain") =
        on(host, path) { MockResponse().setHeader("Content-Type", type).setBody(body) }

    fun status(host: String, path: String, code: Int, vararg headers: Pair<String, String>) =
        on(host, path) { MockResponse().setResponseCode(code).apply { headers.forEach { (n, v) -> setHeader(n, v) } } }

    fun moved(host: String, path: String, to: HttpUrl) = status(host, path, 302, "Location" to to.toString())

    /** A file of [bytes], with Range unless [ranges] is off, its version [etag]. */
    fun file(host: String, path: String, bytes: ByteArray, ranges: Boolean = true, etag: () -> String = { "\"v1\"" }) = on(host, path) { request ->
        val range = request.getHeader("Range")?.takeIf { ranges && request.getHeader("If-Range").let { it == null || it == etag() } }?.removePrefix("bytes=")?.split('-')
        if (range == null) return@on MockResponse().setHeader("ETag", etag()).setBody(Buffer().write(bytes))
        val from = range[0].toInt()
        if (from >= bytes.size) return@on MockResponse().setResponseCode(416).setHeader("Content-Range", "bytes */${bytes.size}")
        val to = minOf(range[1].toIntOrNull() ?: (bytes.size - 1), bytes.size - 1)
        MockResponse().setResponseCode(206).setHeader("ETag", etag()).setHeader("Content-Range", "bytes $from-$to/${bytes.size}")
            .setBody(Buffer().write(bytes, from, to - from + 1))
    }

    /** The paths [host] was asked, in order. */
    fun paths(host: String): List<String> = asked.filter { it.host == host }.map { it.path }

    override fun close() {
        WebGuard.ownAddress = ownAddress
        secure.shutdown()
        plain.shutdown()
    }

    companion object {
        fun gzip(bytes: ByteArray): Buffer = Buffer().also { out -> GzipSink(out).buffer().use { it.write(bytes) } }
    }
}
