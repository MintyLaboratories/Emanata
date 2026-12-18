package minty.emanata.net

import androidx.annotation.VisibleForTesting
import okhttp3.Call
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.UnknownHostException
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

    private const val ICON = ".icon"
    private const val NONE = ".none"

    /** What a "none found" note holds when DuckDuckGo was asked as well. */
    private const val ASKED_DDG = "ddg"

    /** DuckDuckGo's icon service: this, the host, then `.ico`. */
    @VisibleForTesting
    internal var ddgBase = "https://icons.duckduckgo.com/ip3/"

    /** Redirects followed by one fetch, each checked ([mayGo]). */
    private const val MAX_REDIRECTS = 5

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
     */
    fun wanted(dir: File, origin: String, ddg: Boolean, now: Long = System.currentTimeMillis()): Boolean {
        val key = keyOf(origin)
        if (File(dir, key + ICON).isFile) return false
        val note = File(dir, key + NONE)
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
     * home page links to, then, when [ddg] and the host is public ([askDdg]), DuckDuckGo's for it;
     * only bytes [decodes] accepts count. Only the origin is asked for: no path, query or name of
     * the user's. Plain HTTP goes only to the user's own network ([ownNetwork]): a public http
     * site is asked over https. An `.onion` site is never asked. Links and redirects are followed
     * only where [mayGo]. A public site (any outside the user's network, IP addresses included)
     * never reaches into the user's network by another name: such names lose those addresses at
     * lookup ([PublicOnly]), and a request whose connection got there anyway is not sent
     * ([PublicRoute]). The site's own name is exempt: the user entered it, and it may resolve
     * into their network. Through a system proxy neither check applies: the app connects to the
     * proxy, which reaches the site. Each request starts only while [may] (the network rules),
     * and all end within [FETCH_MS] of the start. Returns the icon, or null. Without any, notes
     * that none was found, unless a request got no answer or was not made: the next fetch tries
     * again. Failing to keep the icon or the note on disk loses only that.
     */
    fun fetch(dir: File, origin: String, ddg: Boolean, decodes: (ByteArray) -> Boolean, may: () -> Boolean = { true }): ByteArray? {
        val asked = "$origin/".toHttpUrlOrNull() ?: return null
        if (isOnion(asked.host)) return null
        val base = if (asked.isHttps || ownNetwork(asked.host)) asked else asked.newBuilder().scheme("https").build()
        val until = System.nanoTime() + fetchMs * 1_000_000
        val left = { (until - System.nanoTime()).takeIf { it > 0 && may() } }
        val given = client()
        val http = given.newBuilder().followRedirects(false).apply {
            if (!ownNetwork(base.host)) {
                dns(PublicOnly(given.dns, setOf(base.host) + proxyHosts(given, base)))
                addNetworkInterceptor(PublicRoute(base.host))
            }
        }.build()
        val goes = { from: HttpUrl, to: HttpUrl -> mayGo(base, from, to) }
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
            ?: if (ddg && askDdg(base.host)) "$ddgBase${base.host}.ico".toHttpUrlOrNull()?.let(::icon) else null
        val key = keyOf(origin)
        if (found != null) {
            val tmp = File(dir, "$key$ICON.tmp")
            runCatching {
                dir.mkdirs()
                tmp.writeBytes(found)
                if (!tmp.renameTo(File(dir, key + ICON))) tmp.delete()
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

    private val NUMERIC_LABEL = Regex("[0-9]+|0[xX][0-9A-Fa-f]*")
    private val PRIVATE_SUFFIXES = listOf(
        "local", "localhost", "localdomain", "lan", "home", "home.arpa", "internal", "intranet", "corp", "private",
        "test", "invalid", "onion", "fritz.box", "ts.net"
    )

    private fun bare(host: String) = host.lowercase(Locale.ROOT).removePrefix("[").removeSuffix("]").removeSuffix(".")

    /**
     * True when DuckDuckGo may be asked for [host]'s icon: a public name. Not for an IP address (a
     * last label of digits is read as one, as browsers do), a name without a dot, or a private
     * suffix (`.local`, `.lan`, `.home.arpa`, `.onion`, Tailscale's `.ts.net`…): those are the
     * user's own network or private, which DuckDuckGo cannot know and should not learn.
     */
    internal fun askDdg(host: String): Boolean {
        val h = bare(host)
        if (':' in h || '.' !in h || NUMERIC_LABEL.matches(h.substringAfterLast('.'))) return false
        return PRIVATE_SUFFIXES.none { h == it || h.endsWith(".$it") }
    }

    /** True for a Tor `.onion` host: never asked, as the system's name lookup would tell others of it. */
    internal fun isOnion(host: String): Boolean = bare(host).let { it == "onion" || it.endsWith(".onion") }

    /**
     * True for a host in the user's own network, which plain HTTP may reach: a private address
     * ([DavUrl.isPrivate], carrier-grade NAT 100.64/10 as [isOwnAddress], or an IPv6 unique
     * local one) or a name [askDdg] keeps private (no dot, a private suffix). Any other address or name is public.
     */
    internal fun ownNetwork(host: String): Boolean {
        val h = bare(host)
        if (DavUrl.isPrivate(h) || isCgnat(h)) return true
        if (':' in h) return ((h.substringBefore(':').toIntOrNull(16) ?: return false) and 0xfe00) == 0xfc00
        if (NUMERIC_LABEL.matches(h.substringAfterLast('.'))) return false
        return !askDdg(h)
    }

    /** True for a dotted IPv4 address in 100.64/10 (carrier-grade NAT, also used by mesh VPNs), read as [DavUrl.isPrivate] reads one. */
    private fun isCgnat(h: String): Boolean = DavUrl.ipv4(h)?.let { (a, b) -> a == 100 && b in 64..127 } == true

    /**
     * True when [origin]'s fetch may go from [from] to [to] (an icon link or a redirect): never from
     * https to http, to plain http outside the user's network ([ownNetwork]), to an `.onion` host,
     * to an IP address [refusedAddress] refuses, nor from a public site (not [ownNetwork]) to a host
     * [ownNetwork] names. Where a public name really leads is checked when connecting ([PublicOnly],
     * [PublicRoute]).
     */
    internal fun mayGo(origin: HttpUrl, from: HttpUrl, to: HttpUrl): Boolean {
        val public = !ownNetwork(origin.host)
        return !(from.isHttps && !to.isHttps) && (to.isHttps || ownNetwork(to.host)) && !isOnion(to.host) &&
            !(public && ownNetwork(to.host)) && !refusedAddress(to.host, public)
    }

    /**
     * True for an IP address [host] no fetch goes to: the unspecified address (0.0.0.0, ::) and
     * multicast, which no site serves, and, from a [public] site, any address in the user's own
     * network ([isOwnAddress]), IPv6 site-local fec0::/10 included. The connection skips the name
     * lookup for a host of digits and dots or one with a colon, as OkHttp does, so [PublicOnly]
     * never sees it: it is refused here, before any connection. A host of digits and dots other
     * than four decimal numbers up to 255 is refused too. Nothing is looked up.
     */
    internal fun refusedAddress(host: String, public: Boolean): Boolean {
        val h = bare(host)
        val address = when {
            ':' in h -> runCatching { InetAddress.getByName("[$h]") }.getOrNull() ?: return true
            h.isNotEmpty() && h.all { it in '0'..'9' || it == '.' } -> dotted(h) ?: return true
            else -> return false
        }
        return address.isAnyLocalAddress || address.isMulticastAddress || (public && isOwnAddress(address))
    }

    /** [h] as an IPv4 address when it is four decimal numbers up to 255, none with a leading zero; else null. */
    private fun dotted(h: String): InetAddress? {
        val parts = h.split('.')
        if (parts.size != 4) return null
        val bytes = ByteArray(4)
        for ((i, p) in parts.withIndex()) {
            if (p.length !in 1..3 || (p.length > 1 && p[0] == '0')) return null
            bytes[i] = (p.toIntOrNull()?.takeIf { it <= 255 } ?: return null).toByte()
        }
        return InetAddress.getByAddress(bytes)
    }

    /** True for an address in the user's own network: loopback, private, link-local, carrier-grade NAT, unique local. */
    private fun isOwnAddress(address: InetAddress): Boolean {
        if (address.isLoopbackAddress || address.isSiteLocalAddress || address.isLinkLocalAddress || address.isAnyLocalAddress || address.isMulticastAddress) return true
        val b = address.address
        return when (b.size) {
            4 -> (b[0].toInt() and 0xff) == 100 && (b[1].toInt() and 0xc0) == 64
            16 -> (b[0].toInt() and 0xfe) == 0xfc
            else -> false
        }
    }

    /** [isOwnAddress]; tests, whose every name reaches a local server, stand in their own. */
    @VisibleForTesting
    internal var ownAddress: (InetAddress) -> Boolean = ::isOwnAddress

    /** A public site's request refused for leading into the user's own network: no icon there, not a network failure. */
    private interface IntoOwnNetwork

    /** A name of a public site's fetch that led only into the user's own network. */
    private class OwnNetworkName(host: String) : UnknownHostException("$host is in the user's own network"), IntoOwnNetwork

    /** A public site's request whose connection reached the user's own network. */
    private class OwnNetworkRoute(host: String) : IOException("$host connected into the user's own network"), IntoOwnNetwork

    /**
     * Name lookups for a public site's fetch through [inner]: any host but [exempt] (the site's own
     * name, which the user chose, and the proxies the app connects to) loses the addresses in the
     * user's network ([ownAddress]), so a public name that resolves there (DNS rebinding) is never
     * asked. IP addresses are not looked up: [PublicRoute] checks them.
     */
    private class PublicOnly(private val inner: Dns, exempt: Set<String>) : Dns {
        private val exempt = exempt.mapTo(HashSet()) { it.lowercase(Locale.ROOT) }

        override fun lookup(hostname: String): List<InetAddress> {
            val all = inner.lookup(hostname)
            if (hostname.lowercase(Locale.ROOT) in exempt) return all
            return all.filterNot(ownAddress).ifEmpty { throw OwnNetworkName(hostname) }
        }
    }

    /**
     * Fails each request of a public site's fetch, redirects included, whose connection reached an
     * address in the user's own network ([ownAddress]), before the request is sent (the connection,
     * and for https its handshake, already made): the address
     * actually connected, as OWASP's SSRF guidance asks. The site's own name [own] is exempt. A
     * route through a proxy is not checked: its address is the proxy's.
     */
    private class PublicRoute(private val own: String) : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            val route = chain.connection()?.route()
            val address = route?.takeIf { it.proxy.type() == Proxy.Type.DIRECT }?.socketAddress?.address
            if (address != null && !request.url.host.equals(own, ignoreCase = true) && ownAddress(address)) throw OwnNetworkRoute(request.url.host)
            return chain.proceed(request)
        }
    }

    /** The hosts of the proxies [client] uses for [url]. */
    private fun proxyHosts(client: OkHttpClient, url: HttpUrl): List<String> =
        (client.proxy?.let(::listOf) ?: runCatching { client.proxySelector.select(url.toUri()) }.getOrNull().orEmpty())
            .mapNotNull { (it.address() as? InetSocketAddress)?.hostString }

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
     * Redirects are followed, at most [MAX_REDIRECTS], to http and https addresses where [goes];
     * else [Got.Missing], as for a client error status, an empty body, plain HTTP outside the
     * user's network, an `.onion` host, or a public site's request led into the user's network.
     * [left] gives the nanoseconds each request may take (its call timeout, when shorter than the
     * client's), or null: then [Got.Failed], with no request.
     */
    private fun get(http: OkHttpClient, url: HttpUrl, max: Int, cut: Boolean, left: () -> Long?, goes: (HttpUrl, HttpUrl) -> Boolean): Got {
        var at = url
        repeat(MAX_REDIRECTS + 1) {
            if (!at.isHttps && !ownNetwork(at.host) || isOnion(at.host)) return Got.Missing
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
        Read.Answer(if (generateSequence<Throwable>(e) { it.cause }.any { it is IntoOwnNetwork }) Got.Missing else Got.Failed)
    }
}
