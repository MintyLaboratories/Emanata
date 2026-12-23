package minty.emanata.net

import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.Closeable
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * How an online catalog at [site] is asked: its lists, covers, pages and books alike. The
 * catalog's servers and what they link to are untrusted:
 * - addresses and redirects are followed only where [WebGuard] lets them, the site's own name
 *   exempt with [ownName], and only where [allowed]; at most [WebGuard.MAX_REDIRECTS] redirects;
 * - the sign-in ([user], [password]) goes to [site]'s own scheme, host and port alone;
 * - a link to the site's own host by another scheme or port, as a server behind a proxy writes
 *   them, is asked at the site itself ([atHome]);
 * - what is read whole is read up to a limit, counted after unpacking ([read]).
 *
 * At most [MAX_AT_ONCE] requests run at once. A server asking for a pause (429, or 503 with
 * Retry-After) is not asked again until it ends. Nothing is retried by itself. [userAgent]
 * names the app where a site asks for that. With [takesUser] the site may want a user name: one
 * it asks for without being given any counts as [RemoteException.Reason.NO_GUEST]. A request waits up to [answerMs] for an answer or
 * for more of one. Closing cancels every request.
 */
class WebClient(
    override val name: String,
    val site: HttpUrl,
    user: String = "",
    password: String = "",
    private val userAgent: String? = null,
    private val ownName: Boolean = true,
    private val allowed: (HttpUrl) -> Boolean = { true },
    private val answerMs: () -> Long = { Remotes.answerMs },
    private val base: OkHttpClient = sharedClient,
    private val clock: () -> Long = System::currentTimeMillis,
    private val takesUser: Boolean = false
) : HttpFile.Server, Closeable {
    private val auth: String? = if (user.isEmpty() && password.isEmpty()) null else Credentials.basic(user, password, Charsets.UTF_8)

    /** Set under [calls]' lock, so no request starts once it is. */
    @Volatile
    override var closed = false
        private set

    private val calls = HashSet<Call>()
    private val turns = Semaphore(MAX_AT_ONCE, true)

    /** When each host may be asked again, by [clock]. */
    private val pausedUntil = ConcurrentHashMap<String, Long>()

    @Volatile
    private var timed: Pair<Long, OkHttpClient>? = null

    private val client: OkHttpClient
        get() {
            val ms = answerMs()
            timed?.takeIf { it.first == ms }?.let { return it.second }
            val made = WebGuard.guarded(base, site, ownName).newBuilder()
                .connectTimeout(ms, TimeUnit.MILLISECONDS)
                .readTimeout(ms, TimeUnit.MILLISECONDS)
                .writeTimeout(ms, TimeUnit.MILLISECONDS)
                .build()
            timed = ms to made
            return made
        }

    /** An address, or a redirect, that is not followed. */
    class Refused(host: String) : IOException("Not followed: a link to $host")

    /** An answer longer than its limit. */
    class TooLong(max: Long) : IOException("Longer than $max bytes")

    /** What a server sent: [input], up to the limit, from [url] after redirects, of [type] as it says. */
    class Body(val url: HttpUrl, val type: String, val input: InputStream)

    /** [url] at [site] when it is on the site's own host by another scheme or port, else as it is. */
    fun atHome(url: HttpUrl): HttpUrl =
        if (url.host == site.host && !isHome(url)) url.newBuilder().scheme(site.scheme).port(site.port).build() else url

    /** True for an address on [site]'s own scheme, host and port. */
    fun isHome(url: HttpUrl): Boolean = url.scheme == site.scheme && url.host == site.host && url.port == site.port

    /** True when a request, or a redirect, may go from [from] to [to]. */
    private fun goes(from: HttpUrl, to: HttpUrl): Boolean = WebGuard.mayGo(site, from, to) && allowed(to)

    override fun send(request: Request.Builder, started: (Call) -> Unit): HttpAnswer {
        val asked = request.build()
        var from = site
        var at = atHome(asked.url)
        repeat(WebGuard.MAX_REDIRECTS + 1) {
            if (!goes(from, at)) throw Refused(at.host)
            val answer = ask(asked, at, started)
            if (!answer.response.isRedirect) return answer
            val to = answer.response.header("Location")?.let { at.resolve(it) }
            answer.close()
            from = at
            at = atHome(to ?: throw IOException("A redirect to nowhere from ${at.host}"))
        }
        throw IOException("Too many redirects from ${asked.url.host}")
    }

    /** One request for [asked] at [at]; its answer may be a redirect. */
    private fun ask(asked: Request, at: HttpUrl, started: (Call) -> Unit): HttpAnswer {
        val request = asked.newBuilder().url(at).apply {
            userAgent?.let { header("User-Agent", it) }
            if (auth != null && isHome(at)) header("Authorization", auth) else removeHeader("Authorization")
        }.build()
        checkPause(at)
        takeTurn()
        val turn = AtomicBoolean(true)
        val endTurn = { if (turn.compareAndSet(true, false)) turns.release() }
        var call: Call? = null
        var answered = false
        try {
            // Waiting for a turn, another request may have been told to pause.
            checkPause(at)
            val made = client.newCall(request).also { call = it }
            synchronized(calls) {
                if (closed) throw gone()
                calls += made
            }
            started(made)
            val response = made.execute()
            notePause(response)
            return HttpAnswer(made, response, onKept = endTurn) {
                endTurn()
                synchronized(calls) { calls -= made }
            }.also { answered = true }
        } catch (e: RemoteException) {
            throw e
        } catch (e: IOException) {
            throw broken(at, e)
        } finally {
            if (!answered) {
                endTurn()
                call?.let { synchronized(calls) { calls -= it } }
            }
        }
    }

    private fun takeTurn() {
        while (!turns.tryAcquire(TURN_CHECK_MS, TimeUnit.MILLISECONDS)) if (closed) throw gone()
    }

    private fun gone() = RemoteException(RemoteException.Reason.UNKNOWN_SHARE)

    private fun checkPause(at: HttpUrl) {
        val until = pausedUntil[at.host] ?: return
        if (clock() < until) throw busy(at)
        pausedUntil.remove(at.host, until)
    }

    private fun busy(at: HttpUrl) = RemoteException(RemoteException.Reason.BUSY, "${at.host} asked for a pause", oneFile = !isHome(at))

    /** Remembers the pause [response] asks for: a 429, or a 503 saying when to come back. */
    private fun notePause(response: Response) {
        if (response.code != 429 && response.code != 503) return
        val now = clock()
        val header = response.header("Retry-After")?.trim()
        val ms = header?.toLongOrNull()?.let { TimeUnit.SECONDS.toMillis(it.coerceIn(0, MAX_PAUSE_MS / 1000)) }
            ?: response.headers.getDate("Retry-After")?.let { it.time - now }
            ?: if (response.code == 429) DEFAULT_PAUSE_MS else return
        if (ms > 0) pausedUntil[response.request.url.host] = now + ms.coerceAtMost(MAX_PAUSE_MS)
    }

    /**
     * What an error [response] means. A sign-in counts as refused ([RemoteException.lasting])
     * only when [site] itself turned down one it was sent; trouble at another server is that of
     * the one file there.
     */
    override fun failure(response: Response): IOException {
        val at = response.request.url
        val home = isHome(at)
        val message = "HTTP ${response.code}"
        return when (response.code) {
            401 ->
                if (home && takesUser && auth == null) RemoteException(RemoteException.Reason.NO_GUEST, message, lasting = true)
                else RemoteException(RemoteException.Reason.DENIED, message, lasting = home && auth != null)
            403 -> RemoteException(RemoteException.Reason.DENIED, message)
            404, 410 -> RemoteException(RemoteException.Reason.MISSING, message)
            429 -> busy(at)
            502, 503, 504 -> if (pausedUntil[at.host]?.let { clock() < it } == true) busy(at) else RemoteException(RemoteException.Reason.UNREACHABLE, message, oneFile = !home)
            else -> IOException(message)
        }
    }

    override fun broken(at: HttpUrl, error: IOException): IOException = when {
        closed -> gone()
        WebGuard.intoOwnNetwork(error) -> Refused(at.host)
        else -> RemoteException(RemoteException.Reason.UNREACHABLE, error.message, error, oneFile = !isHome(at))
    }

    /**
     * Runs [block] on what [url] answers, unpacked, at most [max] bytes: reading past them fails
     * ([TooLong]). [accept] names the types wanted. An answer still coming after [WHOLE_MS] fails.
     */
    fun <T> read(url: HttpUrl, max: Long, accept: String? = null, block: (Body) -> T): T {
        val request = Request.Builder().url(url).apply { accept?.let { header("Accept", it) } }
        return send(request) { it.timeout().timeout(WHOLE_MS, TimeUnit.MILLISECONDS) }.use { answer ->
            val response = answer.response
            if (!response.isSuccessful) throw failure(response)
            val body = response.body ?: throw IOException("Empty answer")
            if (body.contentLength() > max) throw TooLong(max)
            block(Body(response.request.url, body.contentType()?.toString().orEmpty(), Capped(body.byteStream(), max, response.request.url)))
        }
    }

    /**
     * What [url] answers, as a stream of any length read as it comes. The server closes it itself
     * at its end; one broken off before fails. Reading holds none of the turns requests take.
     */
    fun stream(url: HttpUrl): InputStream {
        val answer = send(Request.Builder().url(url).header("Accept-Encoding", "identity")) {}
        var kept = false
        try {
            if (!answer.response.isSuccessful) throw failure(answer.response)
            val body = answer.response.body ?: throw IOException("Empty answer")
            answer.kept()
            return object : FilterInputStream(Capped(body.byteStream(), Long.MAX_VALUE, answer.response.request.url)) {
                override fun close() = answer.close()
            }.also { kept = true }
        } finally {
            if (!kept) answer.close()
        }
    }

    /** Everything [url] answers, at most [max] bytes ([read]). */
    fun bytes(url: HttpUrl, max: Long, accept: String? = null): ByteArray = read(url, max, accept) { it.input.readBytes() }

    /** [input] up to [max] bytes, one more failing; an answer from [at] breaking off reads as [broken]. */
    private inner class Capped(private val input: InputStream, private val max: Long, private val at: HttpUrl) : InputStream() {
        private var count = 0L

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = try {
                input.read(b, off, len)
            } catch (e: IOException) {
                throw broken(at, e)
            }
            if (n > 0) count += n
            if (count > max) throw TooLong(max)
            return n
        }

        override fun close() = input.close()
    }

    /** Cancels every request under way; later ones fail. */
    override fun close() {
        val going = synchronized(calls) {
            closed = true
            calls.toList()
        }
        going.forEach { it.cancel() }
    }

    companion object {
        /** Requests to one catalog under way at once. */
        const val MAX_AT_ONCE = 4

        /** The pause after a 429 that names none, and the longest one honored. */
        const val DEFAULT_PAUSE_MS = 60_000L
        const val MAX_PAUSE_MS = 24 * 60 * 60_000L

        /** The longest a list or a cover may take to arrive whole, however steadily it comes. */
        const val WHOLE_MS = 10 * 60_000L

        /** How often a request waiting for its turn looks whether the catalog was closed. */
        private const val TURN_CHECK_MS = 200L

        internal val sharedClient: OkHttpClient by lazy {
            OkHttpClient.Builder().connectionPool(ConnectionPool(MAX_AT_ONCE, DavFs.IDLE_MS, TimeUnit.MILLISECONDS)).build()
        }
    }
}
