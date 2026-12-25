package minty.emanata.net

import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit

/**
 * A [Share] over WebDAV: PROPFIND lists folders and states files, and files are read
 * with HTTP Range requests, so a zip is read in place; reads that follow on from each
 * other fetch further ahead each time ([HttpFile]). A server that ignores
 * Range sends whole files: they are then read front to back only, and [seekable] says
 * so, for books to be fetched whole instead. Basic sign-in goes with each request when
 * a user or password is set; one turned down (401) is not tried again until the user
 * retries ([Remotes] remembers it). HTTPS, or plain HTTP only to a private address
 * ([DavUrl.isPrivate]); redirects are followed, never between the two nor to plain
 * HTTP elsewhere, and the sign-in never
 * goes to another host. Idle connections close after [IDLE_MS]. Closing the share or
 * a file cancels its requests, bodies still coming included, and never waits. Every
 * range is checked to be of the version first read: a file changed meanwhile fails to read.
 */
class DavFs(
    private val share: Share,
    private val base: OkHttpClient = sharedClient,
    private val answerMs: () -> Long = { Remotes.answerMs }
) : RemoteFs {
    private val where = share.path as? DavUrl ?: throw IllegalArgumentException("Not a WebDAV share: $share")

    private val auth: String? =
        if (share.user.isEmpty() && share.password.isEmpty()) null else Credentials.basic(share.user, share.password, Charsets.UTF_8)

    /** Set under [calls]' lock, so no request starts once it is. */
    @Volatile
    private var closed = false

    /** Requests whose answers are not read through yet, and files open: canceled and closed with the share. */
    private val calls = HashSet<Call>()
    private val inputs = HashSet<HttpFile>()

    @Volatile
    private var timed: OkHttpClient? = null

    /** [base] connecting and waiting for each answer, or more of one, up to [answerMs]; made anew when that changes. */
    internal val client: OkHttpClient
        get() {
            val ms = answerMs()
            timed?.takeIf { it.readTimeoutMillis.toLong() == ms }?.let { return it }
            return base.newBuilder()
                .connectTimeout(ms, TimeUnit.MILLISECONDS)
                .readTimeout(ms, TimeUnit.MILLISECONDS)
                .writeTimeout(ms, TimeUnit.MILLISECONDS)
                .build()
                .also { timed = it }
        }

    /**
     * [client] without redirects, for changes, waiting up to [CHANGE_WAIT_MS] for an answer:
     * a server answers a change only once it is done, which on a sleeping disk or a large
     * folder takes a while.
     */
    private val direct: OkHttpClient
        get() = client.newBuilder().followRedirects(false).readTimeout(CHANGE_WAIT_MS, TimeUnit.MILLISECONDS).build()

    /** Whether the server honors Range requests; null until a file larger than [HttpFile.HEAD_BYTES] was opened. */
    @Volatile
    private var ranges: Boolean? = null

    override fun list(path: String): List<RemoteStat> = list(path) {}

    /** What the server says is gone ([GONE]) is not told of; a listing it cut short is. */
    override fun list(path: String, unread: (name: String) -> Unit): List<RemoteStat> {
        val url = urlOf(path, folder = true)
        val base = segmentsOf(url)
        val entries = propfind(url, depth = 1, body = DavXml.PROPS, path = path) { href, status ->
            val of = hrefSegments(href)
            if (status !in GONE) unread(if (of.isEmpty() || of == base) RemoteFs.ITSELF else of.last())
        }
        val self = entries.indexOfFirst { hrefSegments(it.href) == base }.takeIf { it >= 0 } ?: 0
        return entries.withIndex().mapNotNull { (i, e) ->
            if (i == self) return@mapNotNull null
            val name = hrefSegments(e.href).lastOrNull() ?: return@mapNotNull null
            statOf(name, e)
        }
    }

    /** Fails when the server tells only an error of it, but not that it is gone ([GONE]). */
    override fun stat(path: String): RemoteStat? = try {
        var error: Int? = null
        val told = propfind(urlOf(path, folder = false), depth = 0, body = DavXml.PROPS, path = path) { _, status -> error = status }.firstOrNull()
        if (told == null) error?.takeIf { it !in GONE }?.let { throw untold(it) }
        told?.let { statOf(path.substringAfterLast('/'), it) }
    } catch (e: RemoteException) {
        if (e.reason != RemoteException.Reason.MISSING) throw e
        null
    }

    /** The failure for one file or folder the server answers for with [status] alone. */
    private fun untold(status: Int) = RemoteException(
        if (status == 401 || status == 403) RemoteException.Reason.DENIED else RemoteException.Reason.UNREACHABLE, "HTTP $status", oneFile = true
    )

    /** What files on the share are read over ([HttpFile]). */
    private val server = object : HttpFile.Server {
        override val name: String get() = share.name

        override val closed: Boolean get() = this@DavFs.closed

        override fun send(request: Request.Builder, started: (Call) -> Unit): HttpAnswer = execute(signed(request).build(), started = started)

        override fun failure(response: Response): IOException = this@DavFs.failure(response)

        override fun shut(file: HttpFile) {
            synchronized(inputs) { inputs -= file }
        }
    }

    override fun open(path: String): RemoteInput = HttpFile(server, urlOf(path, folder = false), path) { listedLength(path) }.also { input ->
        input.ranged?.let { ranges = it }
        synchronized(inputs) {
            if (closed) {
                input.close()
                throw RemoteException(RemoteException.Reason.UNKNOWN_SHARE)
            }
            inputs += input
        }
    }

    /** The length the server lists for the file at [path]. */
    private fun listedLength(path: String): Long {
        val stat = stat(path) ?: throw RemoteException(RemoteException.Reason.MISSING, path)
        return stat.size.takeIf { it >= 0 } ?: throw IOException("Length unknown: $path")
    }

    override fun seekable(path: String): Boolean = ranges ?: open(path).use { ranges ?: true }

    /** Free and total bytes as the server's quota properties tell; null when it does not. */
    override fun space(): Pair<Long, Long>? {
        val e = propfind(urlOf("", folder = true), depth = 0, body = DavXml.QUOTA, path = "").firstOrNull() ?: return null
        if (e.quotaAvailable < 0 || e.quotaUsed < 0) return null
        val total = e.quotaAvailable + e.quotaUsed
        return if (total <= 0) null else e.quotaAvailable to total
    }

    /** Refused is only what listings leave out ([Remotes.list]) or cannot carry: the item would never be seen again. */
    override fun checkName(path: String) {
        val name = path.substringAfterLast('/')
        if (name.any { it == '\\' || it < ' ' }) throw ChangeRefused(ChangeRefused.Why.BAD_NAME, "Not a name here: $name", name)
    }

    override fun mkdir(path: String) {
        checkName(path)
        checkFree(path)
        change(request(urlOf(path, folder = true)).method("MKCOL", null), path, 201)
    }

    /** PUT, only where nothing is ([checkFree], and If-None-Match for the moment since); the body streams from [input], sent once. */
    override fun create(path: String, input: InputStream, length: Long) {
        checkName(path)
        checkFree(path)
        val body = object : RequestBody() {
            override fun contentType() = OCTETS

            override fun contentLength() = length

            override fun isOneShot() = true

            override fun writeTo(sink: BufferedSink) {
                val buffer = ByteArray(WRITE_BYTES)
                while (true) {
                    val n = try {
                        input.read(buffer)
                    } catch (e: IOException) {
                        throw SourceFailure(e)
                    }
                    if (n < 0) break
                    sink.write(buffer, 0, n)
                }
            }
        }
        try {
            change(request(urlOf(path, folder = false)).put(body).header("If-None-Match", "*"), path, 200, 201, 204)
        } catch (e: SourceFailure) {
            throw e.cause
        }
    }

    /** Fails when anything is at [path]: some servers write over a file whatever If-None-Match says, or answer a folder there as made. */
    private fun checkFree(path: String) {
        if (stat(path) != null) throw taken(path)
    }

    private fun taken(path: String) = ChangeRefused(ChangeRefused.Why.TAKEN, "Already there: $path")

    override fun rename(from: String, to: String) {
        checkName(to)
        val folder = isFolder(from)
        change(
            request(urlOf(from, folder)).method("MOVE", null)
                .header("Destination", urlOf(to, folder).toString()).header("Overwrite", "F"),
            from, 201, 204
        )
    }

    override fun delete(path: String) {
        require(path.isNotEmpty()) { "Not deleting the share" }
        change(request(urlOf(path, isFolder(path))).delete(), path, 200, 204)
    }

    /** DELETE, of a folder only once it is empty, also of what the server lists but tells nothing of: DELETE takes a folder with everything inside. */
    override fun remove(path: String) {
        require(path.isNotEmpty()) { "Not deleting the share" }
        val folder = isFolder(path)
        if (folder) {
            var more = false
            val listed = list(path) { more = true }
            if (more || listed.isNotEmpty()) throw IOException("Not empty: $path")
        }
        change(request(urlOf(path, folder)).delete(), path, 200, 204)
    }

    override fun removeFile(path: String) {
        require(path.isNotEmpty()) { "Not deleting the share" }
        change(request(urlOf(path, folder = false)).delete(), path, 200, 204)
    }

    /**
     * COPY of one file, waited on as long as copying its size at [SLOWEST_COPY_BYTES_PER_MS]
     * takes, beyond [CHANGE_WAIT_MS]: the server answers only once done. False when the
     * server has no COPY or refuses it ([COPY_REFUSED]), to be copied through the device.
     */
    override fun copy(from: String, to: String, progress: (Long) -> Unit): Boolean {
        checkName(to)
        val size = stat(from)?.size?.coerceAtLeast(0) ?: throw RemoteException(RemoteException.Reason.MISSING, from)
        val r = request(urlOf(from, folder = false)).method("COPY", null)
            .header("Destination", urlOf(to, folder = false).toString()).header("Overwrite", "F").header("Depth", "0")
        val patient = direct.newBuilder().readTimeout(copyWaitMs(size), TimeUnit.MILLISECONDS).build()
        execute(r.build(), via = patient).use { answer ->
            when (answer.response.code) {
                201, 204 -> return true
                in COPY_REFUSED -> return false
                else -> throw failure(answer.response, change = true)
            }
        }
    }

    /** True when [path] is a folder: its URL then ends with `/`, as servers expect of changes to folders. */
    private fun isFolder(path: String): Boolean =
        stat(path)?.isDirectory ?: throw RemoteException(RemoteException.Reason.MISSING, path)

    /**
     * Sends a change, never following a redirect (one could turn it into a GET); fails
     * unless answered with one of [ok], a refusal as [ChangeRefused].
     */
    private fun change(request: Request.Builder, path: String, vararg ok: Int) {
        val built = request.build()
        execute(built, via = direct).use { answer ->
            val code = answer.response.code
            if (code in ok) return
            throw when {
                // Something in the way: If-None-Match or Overwrite turned it down.
                code == 412 -> taken(path)
                code == 405 || code == 501 -> ChangeRefused(ChangeRefused.Why.READ_ONLY, "HTTP $code")
                code == 507 -> ChangeRefused(ChangeRefused.Why.FULL, "HTTP $code")
                code == 423 -> ChangeRefused(ChangeRefused.Why.IN_USE, "HTTP $code")
                code == 413 -> ChangeRefused(ChangeRefused.Why.TOO_LARGE, "HTTP $code")
                else -> failure(answer.response, change = true)
            }
        }
    }

    /** A failure of the stream a file is written from, carried through the HTTP client unchanged. */
    private class SourceFailure(override val cause: IOException) : RuntimeException(cause)

    /** Cancels requests under way, then closes open files; later calls fail. */
    override fun close() {
        val going = synchronized(calls) {
            closed = true
            calls.toList()
        }
        for (call in going) call.cancel()
        val open = synchronized(inputs) { inputs.toList().also { inputs.clear() } }
        for (input in open) runCatching { input.close() }
    }

    private fun statOf(name: String, e: DavXml.Entry) =
        RemoteStat(name, e.isCollection, if (e.isCollection) 0 else e.size, e.modified, e.created)

    private fun propfind(url: HttpUrl, depth: Int, body: String, path: String, unread: (href: String, status: Int) -> Unit = { _, _ -> }): List<DavXml.Entry> {
        val request = request(url)
            .method("PROPFIND", body.toRequestBody(XML))
            .header("Depth", depth.toString())
            .build()
        execute(request).use { answer ->
            val response = answer.response
            if (response.code != 207 && response.code != 200) throw failure(response, top = path.isEmpty())
            val source = response.body?.byteStream() ?: throw IOException("Empty answer")
            return try {
                DavXml.parse(source, unread)
            } catch (e: IOException) {
                throw e
            } catch (e: Exception) {
                throw IOException("Unreadable answer from ${share.name}", e)
            }
        }
    }

    private fun request(url: HttpUrl): Request.Builder = signed(Request.Builder().url(url))

    /** [request] carrying the share's sign-in. */
    private fun signed(request: Request.Builder): Request.Builder = request.apply { auth?.let { header("Authorization", it) } }

    /**
     * Runs [request], canceled when the share closes, its body included; [started]
     * hears the call first. A transport failure reads as unreachable.
     */
    private fun execute(request: Request, via: OkHttpClient = client, started: (Call) -> Unit = {}): HttpAnswer {
        val call = via.newCall(request)
        synchronized(calls) {
            if (closed) throw RemoteException(RemoteException.Reason.UNKNOWN_SHARE)
            calls += call
        }
        var answered = false
        try {
            started(call)
            return HttpAnswer(call, call.execute()) { synchronized(calls) { calls -= call } }.also { answered = true }
        } catch (e: IOException) {
            if (closed) throw RemoteException(RemoteException.Reason.UNKNOWN_SHARE)
            throw RemoteException(RemoteException.Reason.UNREACHABLE, e.message, e)
        } finally {
            if (!answered) synchronized(calls) { calls -= call }
        }
    }

    /**
     * What an error [response] means. A missing [top] folder is a missing share; a
     * server error is the share's trouble from a gateway (502-504) or at [top], else
     * the one file's, leaving the share reachable. A sign-in turned down holds only for
     * what was asked when that was a [change]: the server may let anyone read.
     */
    private fun failure(response: Response, top: Boolean = false, change: Boolean = false): IOException {
        val message = "HTTP ${response.code}"
        return when (response.code) {
            401 -> RemoteException(RemoteException.Reason.DENIED, message, lasting = !change)
            403 -> RemoteException(RemoteException.Reason.DENIED, message)
            404, 410 -> RemoteException(if (top) RemoteException.Reason.NO_SHARE else RemoteException.Reason.MISSING, message)
            // No WebDAV there.
            405, 501 -> RemoteException(RemoteException.Reason.NO_SHARE, message)
            502, 503, 504 -> RemoteException(RemoteException.Reason.UNREACHABLE, message)
            408, 429, in 500..599 -> if (top) RemoteException(RemoteException.Reason.UNREACHABLE, message) else ServerFailure(message)
            else -> ServerFailure(message)
        }
    }

    /** The URL of [path] below the share's folder; a folder's ends with `/`. */
    private fun urlOf(path: String, folder: Boolean): HttpUrl {
        val b = HttpUrl.Builder().scheme(if (where.secure) "https" else "http").host(where.host).port(where.port)
        for (name in (where.dir.split('/') + path.split('/')).filter { it.isNotEmpty() }) b.addPathSegment(name)
        if (folder) b.addPathSegment("")
        return b.build()
    }

    private fun segmentsOf(url: HttpUrl): List<String> = url.pathSegments.filter { it.isNotEmpty() }

    /** The decoded names along an href, which may be a full URL or an absolute path. */
    private fun hrefSegments(href: String): List<String> {
        val path = if ("://" in href) href.substringAfter("://").let { rest -> rest.indexOf('/').let { if (it < 0) "" else rest.substring(it) } } else href
        return path.substringBefore('?').substringBefore('#').split('/').filter { it.isNotEmpty() }.map { DavUrl.decode(it) ?: it }
    }

    companion object {
        /** How long a connection stays open unused. */
        const val IDLE_MS = 60_000L

        private val XML = "application/xml; charset=utf-8".toMediaType()
        private val OCTETS = "application/octet-stream".toMediaType()

        /** What a server answers for something no longer there. */
        private val GONE = setOf(404, 410)

        /** How much a write reads from its source at a time. */
        private const val WRITE_BYTES = 256 * 1024

        /**
         * Answers to COPY that the device copying instead may get past: no COPY (405, 501),
         * a rule against it (403), or a proxy in front that takes the destination for
         * another server's (502, as Apache behind a TLS proxy answers).
         */
        private val COPY_REFUSED = setOf(403, 405, 501, 502)

        /** How long a change may take to be answered. */
        const val CHANGE_WAIT_MS = 5 * 60_000L

        /** The slowest a server is expected to copy, in bytes per millisecond (10 MB/s). */
        private const val SLOWEST_COPY_BYTES_PER_MS = 10_000L

        /** How long a COPY of [size] bytes may take to be answered. */
        internal fun copyWaitMs(size: Long): Long = CHANGE_WAIT_MS + size / SLOWEST_COPY_BYTES_PER_MS

        /** The client every share derives its own from ([client]); tests too, keeping its redirect rules. */
        internal val sharedClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                // Never from HTTPS to plain HTTP.
                .followSslRedirects(false)
                // Plain HTTP only within the local network, redirects included.
                .addNetworkInterceptor { chain ->
                    val url = chain.request().url
                    if (!url.isHttps && !DavUrl.isPrivate(url.host)) throw IOException("Plain HTTP only to private addresses")
                    chain.proceed(chain.request())
                }
                .connectionPool(ConnectionPool(4, IDLE_MS, TimeUnit.MILLISECONDS))
                .build()
        }
    }
}
