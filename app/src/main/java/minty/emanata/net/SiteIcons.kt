package minty.emanata.net

import androidx.annotation.VisibleForTesting
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Search sites' icons, kept in a folder by site: the site's own favicon (`/favicon.ico`, else
 * an icon its home page links to), else, when asked for, DuckDuckGo's icon service. No Google
 * service. A site with no icon is noted and asked again only after [RETRY_MS], or once
 * DuckDuckGo may be asked where it was not. Callers decide whether the network may be used
 * ([NetPolicy]); nothing here asks it.
 */
object SiteIcons {
    /** How long a site found without an icon is left alone. */
    const val RETRY_MS = 7L * 24 * 60 * 60 * 1000

    /** How long an icon kept is used before the site is asked for it again. */
    const val REFRESH_MS = 90L * 24 * 60 * 60 * 1000

    /** The most bytes an icon may have (a larger one is not used), and the most of a home page read for its icon links. */
    const val MAX_ICON_BYTES = 256 * 1024
    const val MAX_PAGE_BYTES = 256 * 1024

    /** The longest one site's fetch may take, all its requests together; what is left is asked for next time. */
    const val FETCH_MS = 30_000L

    /** [FETCH_MS]; tests shorten it. */
    @VisibleForTesting
    internal var fetchMs = FETCH_MS

    /** Icon links tried from a home page. */
    private const val MAX_LINKS = 3

    private const val DIR = "site-icons"
    private const val ICON = ".icon"
    private const val NONE = ".none"

    /** What a "none found" note holds when DuckDuckGo was asked as well. */
    private const val ASKED_DDG = "ddg"

    /** DuckDuckGo's icon service: this, the host, then `.ico`. */
    @VisibleForTesting
    internal var ddgBase = "https://icons.duckduckgo.com/ip3/"

    /** A stalled request fails after 10 s, any request after 20 s. Redirects are followed by [get], not by OkHttp. */
    private val defaultClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .followRedirects(false)
            .build()
    }

    /** The client fetches use; JVM tests stand in one that never reaches the network. */
    @VisibleForTesting
    internal var client: () -> OkHttpClient = { defaultClient }

    /** Longest key kept readable; a longer one ends in a hash of the origin. */
    private const val MAX_KEY = 120

    /** The folder icons are kept in. */
    fun dirIn(filesDir: File): File = File(filesDir, DIR)

    /**
     * The file name of [origin]'s icon in the folder, without its ending: `scheme://host:port`
     * (the port always written), lowercase, each UTF-8 byte but letters, digits, `.` and `-` as `_`
     * and its two hex digits, so no two origins share one.
     */
    internal fun keyOf(origin: String): String {
        val url = "$origin/".toHttpUrlOrNull()
        val text = url?.let { "${it.scheme}://${it.host}:${it.port}" } ?: origin.lowercase(Locale.ROOT).trimEnd('/')
        val key = text.lowercase(Locale.ROOT).toByteArray().joinToString("") { b ->
            val c = (b.toInt() and 0xFF).toChar()
            if (c in 'a'..'z' || c in '0'..'9' || c in ".-") "$c" else "_%02x".format(Locale.ROOT, b.toInt() and 0xFF)
        }
        if (key.length <= MAX_KEY) return key
        val hash = MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(Locale.ROOT, it) }
        return key.take(MAX_KEY - 65) + "+" + hash
    }

    /** The icon kept for [origin] (`scheme://host[:port]`) in [dir], or null. */
    fun kept(dir: File, origin: String): ByteArray? = File(dir, keyOf(origin) + ICON).takeIf { it.isFile }?.let { runCatching { it.readBytes() }.getOrNull() }

    /** Deletes the icon kept for [origin] in [dir] (one that no longer decodes), so it is fetched again. */
    fun drop(dir: File, origin: String) {
        runCatching { File(dir, keyOf(origin) + ICON).delete() }
    }

    /**
     * True when [origin]'s icon is worth fetching at [now]: none kept, and no note that none was
     * found within [RETRY_MS], or the note says DuckDuckGo was not asked and now it may be ([ddg]).
     * One kept is fetched again once it, or a note that none was found since, is [REFRESH_MS] old.
     */
    fun wanted(dir: File, origin: String, ddg: Boolean, now: Long = System.currentTimeMillis()): Boolean {
        val key = keyOf(origin)
        val icon = File(dir, key + ICON)
        val note = File(dir, key + NONE)
        if (icon.isFile) return now - maxOf(icon.lastModified(), note.lastModified()) !in 0 until REFRESH_MS
        if (!note.isFile) return true
        if (ddg && runCatching { note.readText() }.getOrDefault("") != ASKED_DDG) return true
        return now - note.lastModified() !in 0 until RETRY_MS
    }

    /**
     * What one request gave: its body and the address it came from after redirects, nothing to use,
     * or no answer (network trouble, a server error or "too many requests": ask again later).
     */
    private sealed interface Got {
        class Bytes(val bytes: ByteArray, val url: HttpUrl) : Got
        object Missing : Got
        object Failed : Got
    }

    /**
     * Fetches [origin]'s icon (blocking) and keeps it in [dir]: `/favicon.ico`, then the icons its
     * home page links to, then, when [ddg] and the host is public ([WebGuard.publicName]), DuckDuckGo's for it;
     * only bytes [decodes] accepts count. Only the origin is asked for: no path, query or name of
     * the user's. Plain HTTP goes only to the user's own network ([WebGuard.ownNetwork]): a public
     * http site is asked over https. An `.onion` site is never asked. Links and redirects are
     * followed only where [WebGuard.mayGo], and a public site never reaches into the user's network
     * ([WebGuard.guarded]). Each request starts only while [may] (the network rules),
     * and all end within [FETCH_MS] of the start. Returns the icon, or null. Without any, notes
     * that none was found, unless a request got no answer or was not made: the next fetch tries
     * again. An icon kept before stays until another is found. Failing to keep the icon or the note
     * on disk loses only that.
     */
    fun fetch(dir: File, origin: String, ddg: Boolean, decodes: (ByteArray) -> Boolean, may: () -> Boolean = { true }): ByteArray? {
        val asked = "$origin/".toHttpUrlOrNull() ?: return null
        if (WebGuard.isOnion(asked.host)) return null
        val base = if (asked.isHttps || WebGuard.ownNetwork(asked.host)) asked else asked.newBuilder().scheme("https").build()
        val until = System.nanoTime() + fetchMs * 1_000_000
        val left = { (until - System.nanoTime()).takeIf { it > 0 && may() } }
        val http = WebGuard.guarded(client(), base)
        val goes = { from: HttpUrl, to: HttpUrl -> WebGuard.mayGo(base, from, to) }
        var failed = false
        fun icon(url: HttpUrl): ByteArray? = when (val got = get(http, url, MAX_ICON_BYTES, cut = false, left, goes)) {
            is Got.Bytes -> got.bytes.takeIf(decodes)
            Got.Missing -> null
            Got.Failed -> null.also { failed = true }
        }
        fun linked(): List<HttpUrl> = when (val got = get(http, base, MAX_PAGE_BYTES, cut = true, left, goes)) {
            is Got.Bytes -> linkedIcons(got.url, got.bytes) { goes(got.url, it) }
            Got.Missing -> emptyList()
            Got.Failed -> emptyList<HttpUrl>().also { failed = true }
        }
        val found = base.resolve("/favicon.ico")?.let(::icon)
            ?: linked().firstNotNullOfOrNull(::icon)
            ?: if (ddg && WebGuard.publicName(base.host)) "$ddgBase${base.host}.ico".toHttpUrlOrNull()?.let(::icon) else null
        val key = keyOf(origin)
        if (found != null) {
            val tmp = File(dir, "$key$ICON.tmp")
            runCatching {
                dir.mkdirs()
                tmp.writeBytes(found)
                Files.move(tmp.toPath(), File(dir, key + ICON).toPath(), StandardCopyOption.REPLACE_EXISTING)
                File(dir, key + NONE).delete()
            }.onFailure { tmp.delete() }
        } else if (!failed) {
            runCatching {
                dir.mkdirs()
                File(dir, key + NONE).writeText(if (ddg) ASKED_DDG else "")
            }
        }
        return found
    }

    /** The icons the home page [page], read from [at], links to where [goes], at most [MAX_LINKS], SVG left out. */
    private fun linkedIcons(at: HttpUrl, page: ByteArray, goes: (HttpUrl) -> Boolean): List<HttpUrl> =
        iconLinks(String(page, Charsets.UTF_8)).mapNotNull { at.resolve(it) }.filter(goes).distinct().take(MAX_LINKS)

    private val LINK = Regex("<link\\b[^>]*>", RegexOption.IGNORE_CASE)
    private val ATTR = Regex("([A-Za-z-]+)\\s*=\\s*(\"[^\"]*\"|'[^']*'|[^\\s>]+)")

    /**
     * The `href`s of [html]'s `<link>`s whose `rel` holds `icon` (`icon`, `shortcut icon`) and then
     * `apple-touch-icon`, in page order; SVG ones (by type or ending) and mask icons left out.
     */
    internal fun iconLinks(html: String): List<String> {
        val icons = ArrayList<String>()
        val touch = ArrayList<String>()
        for (link in LINK.findAll(html)) {
            val attrs = ATTR.findAll(link.value).associate { it.groupValues[1].lowercase(Locale.ROOT) to it.groupValues[2].trim('"', '\'').trim() }
            val rel = attrs["rel"]?.lowercase(Locale.ROOT)?.split(Regex("\\s+")).orEmpty()
            val href = attrs["href"]?.takeIf { it.isNotEmpty() } ?: continue
            if (attrs["type"]?.contains("svg", ignoreCase = true) == true || href.substringBefore('?').endsWith(".svg", ignoreCase = true)) continue
            when {
                "icon" in rel -> icons += href
                "apple-touch-icon" in rel || "apple-touch-icon-precomposed" in rel -> touch += href
            }
        }
        return icons + touch
    }

    /**
     * [url]'s body, at most [max] bytes: a longer one is cut there when [cut], else [Got.Missing].
     * Redirects are followed, at most [WebGuard.MAX_REDIRECTS], to http and https addresses where [goes];
     * else [Got.Missing], as for a client error status, an empty body, plain HTTP outside the
     * user's network, an `.onion` host, or a public site's request led into the user's network.
     * [left] gives the nanoseconds each request may take (its call timeout, when shorter than the
     * client's), or null: then [Got.Failed], with no request.
     */
    private fun get(http: OkHttpClient, url: HttpUrl, max: Int, cut: Boolean, left: () -> Long?, goes: (HttpUrl, HttpUrl) -> Boolean): Got {
        var at = url
        repeat(WebGuard.MAX_REDIRECTS + 1) {
            if (!at.isHttps && !WebGuard.ownNetwork(at.host) || WebGuard.isOnion(at.host)) return Got.Missing
            val ns = left() ?: return Got.Failed
            val call = http.newCall(Request.Builder().url(at).build())
            val timeout = call.timeout()
            if (timeout.timeoutNanos() == 0L || timeout.timeoutNanos() > ns) timeout.timeout(ns, TimeUnit.NANOSECONDS)
            val next = when (val got = read(call, max, cut)) {
                is Read.Answer -> return got.got
                is Read.Moved -> got.to
            }
            if (next == null || !goes(at, next)) return Got.Missing
            at = next
        }
        return Got.Missing
    }

    /** What one response gave: an answer, or a redirect to [Moved.to] (null: not an http or https address). */
    private sealed interface Read {
        class Answer(val got: Got) : Read
        class Moved(val to: HttpUrl?) : Read
    }

    private fun read(call: Call, max: Int, cut: Boolean): Read = try {
        call.execute().use { response ->
            val url = response.request.url
            if (response.isRedirect) return Read.Moved(response.header("Location")?.let { url.resolve(it) })
            val code = response.code
            if (code >= 500 || code == 408 || code == 429) return Read.Answer(Got.Failed)
            val body = response.body
            if (!response.isSuccessful || body == null) return Read.Answer(Got.Missing)
            if (!cut && body.contentLength() > max) return Read.Answer(Got.Missing)
            val source = body.source()
            if (source.request(max + 1L) && !cut) return Read.Answer(Got.Missing)
            val bytes = source.buffer.let { it.readByteArray(minOf(it.size, max.toLong())) }
            Read.Answer(if (bytes.isEmpty()) Got.Missing else Got.Bytes(bytes, url))
        }
    } catch (e: IOException) {
        Read.Answer(if (WebGuard.intoOwnNetwork(e)) Got.Missing else Got.Failed)
    }
}
