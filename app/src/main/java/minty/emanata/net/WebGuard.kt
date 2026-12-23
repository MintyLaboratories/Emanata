package minty.emanata.net

import androidx.annotation.VisibleForTesting
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Where requests to servers nobody vouches for may go: search sites ([SiteIcons]) and online
 * catalogs ([WebClient]). Links and redirects are followed only where [mayGo]; a public site
 * never reaches into the user's own network, whatever name it uses ([guarded]).
 */
object WebGuard {
    /** Redirects one fetch follows at most, each checked ([mayGo]). */
    const val MAX_REDIRECTS = 5

    /**
     * [client] for a fetch from [site], following no redirect by itself: when the site is public
     * (not [ownNetwork]), names lose addresses in the user's network at lookup ([PublicOnly]), and
     * a request whose connection got there anyway is not sent ([PublicRoute]). With [ownName] the
     * site's own name is exempt: the user entered it, and it may resolve into their network.
     * Through a system proxy neither check applies: the app connects to the proxy, which reaches the site.
     * Any proxy picked, for a redirect's or a link's host too, may be in the user's network.
     */
    fun guarded(client: OkHttpClient, site: HttpUrl, ownName: Boolean = true): OkHttpClient =
        client.newBuilder().followRedirects(false).followSslRedirects(false).apply {
            if (!ownNetwork(site.host)) {
                val own = setOfNotNull(site.host.takeIf { ownName })
                val proxies = ProxyNames(client.proxySelector)
                client.proxy?.let(proxies::add)
                proxySelector(proxies)
                dns(PublicOnly(client.dns, own, proxies))
                addNetworkInterceptor(PublicRoute(own))
            }
        }.build()

    /** True when [error] says a request was refused for leading into the user's own network. */
    fun intoOwnNetwork(error: Throwable): Boolean = generateSequence(error) { it.cause }.take(8).any { it is IntoOwnNetwork }

    private val NUMERIC_LABEL = Regex("[0-9]+|0[xX][0-9A-Fa-f]*")
    private val PRIVATE_SUFFIXES = listOf(
        "local", "localhost", "localdomain", "lan", "home", "home.arpa", "internal", "intranet", "corp", "private",
        "test", "invalid", "onion", "fritz.box", "ts.net"
    )

    private fun bare(host: String) = host.lowercase(Locale.ROOT).removePrefix("[").removeSuffix("]").removeSuffix(".")

    /**
     * True for a public name: not an IP address (a last label of digits is read as one, as
     * browsers do), a name without a dot, or a private suffix (`.local`, `.lan`, `.home.arpa`,
     * `.onion`, a mesh VPN's…).
     */
    fun publicName(host: String): Boolean {
        val h = bare(host)
        if (':' in h || '.' !in h || NUMERIC_LABEL.matches(h.substringAfterLast('.'))) return false
        return PRIVATE_SUFFIXES.none { h == it || h.endsWith(".$it") }
    }

    /** True for a Tor `.onion` host: never asked, as the system's name lookup would tell others of it. */
    fun isOnion(host: String): Boolean = bare(host).let { it == "onion" || it.endsWith(".onion") }

    /**
     * True for a host in the user's own network, which plain HTTP may reach: a private address
     * ([DavUrl.isPrivate], carrier-grade NAT 100.64/10 as [isOwnAddress], or an IPv6 unique
     * local one) or a name [publicName] keeps out (no dot, a private suffix). Any other address or name is public.
     */
    fun ownNetwork(host: String): Boolean {
        val h = bare(host)
        if (DavUrl.isPrivate(h) || isCgnat(h)) return true
        if (':' in h) return ((h.substringBefore(':').toIntOrNull(16) ?: return false) and 0xfe00) == 0xfc00
        if (NUMERIC_LABEL.matches(h.substringAfterLast('.'))) return false
        return !publicName(h)
    }

    /** True for a dotted IPv4 address in 100.64/10 (carrier-grade NAT, also used by mesh VPNs), read as [DavUrl.isPrivate] reads one. */
    private fun isCgnat(h: String): Boolean = DavUrl.ipv4(h)?.let { (a, b) -> a == 100 && b in 64..127 } == true

    /**
     * True when a fetch for [origin] may go from [from] to [to] (a link or a redirect): never from
     * https to http, to plain http outside the user's network ([ownNetwork]), to an `.onion` host,
     * to an IP address [refusedAddress] refuses, nor from a public site (not [ownNetwork]) to a host
     * [ownNetwork] names. Where a public name really leads is checked when connecting ([PublicOnly],
     * [PublicRoute]).
     */
    fun mayGo(origin: HttpUrl, from: HttpUrl, to: HttpUrl): Boolean {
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
    fun refusedAddress(host: String, public: Boolean): Boolean {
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

    /**
     * True for an address in the user's own network: loopback, private, link-local, carrier-grade
     * NAT, unique local, the reserved 240/4 with broadcast, or an IPv6 one carrying such an IPv4
     * address ([carried]). 198.18/15 is not: VPN apps give public names addresses there.
     */
    private fun isOwnAddress(address: InetAddress): Boolean {
        if (address.isLoopbackAddress || address.isSiteLocalAddress || address.isLinkLocalAddress || address.isAnyLocalAddress || address.isMulticastAddress) return true
        val b = address.address
        return when (b.size) {
            4 -> (b[0].toInt() and 0xff) == 100 && (b[1].toInt() and 0xc0) == 64 || (b[0].toInt() and 0xf0) == 0xf0
            16 -> (b[0].toInt() and 0xfe) == 0xfc || carried(b)?.let(::isOwnAddress) == true
            else -> false
        }
    }

    private val NAT64 = byteArrayOf(0, 0x64, 0xff.toByte(), 0x9b.toByte(), 0, 0, 0, 0, 0, 0, 0, 0)

    /** The first bytes of the NAT64 prefixes a network picks for itself (64:ff9b:1::/48). */
    private val LOCAL_NAT64 = byteArrayOf(0, 0x64, 0xff.toByte(), 0x9b.toByte(), 0, 1)

    /**
     * The IPv4 address the IPv6 address [b] leads to through a gateway: NAT64 (64:ff9b::/96, or a
     * /96 in 64:ff9b:1::/48) or 6to4 (2002::/16); null for any other. A shorter local NAT64 prefix
     * puts it elsewhere and ends in zeros: 0.0.0.0 then, as where it is cannot be told.
     */
    private fun carried(b: ByteArray): InetAddress? = when {
        NAT64.indices.all { b[it] == NAT64[it] } -> InetAddress.getByAddress(b.copyOfRange(12, 16))
        LOCAL_NAT64.indices.all { b[it] == LOCAL_NAT64[it] } ->
            InetAddress.getByAddress(if ((13..15).all { b[it].toInt() == 0 }) ByteArray(4) else b.copyOfRange(12, 16))
        b[0].toInt() == 0x20 && b[1].toInt() == 0x02 -> InetAddress.getByAddress(b.copyOfRange(2, 6))
        else -> null
    }

    /** [isOwnAddress]; tests, whose every name reaches a local server, stand in their own. */
    @VisibleForTesting
    internal var ownAddress: (InetAddress) -> Boolean = ::isOwnAddress

    /** A public site's request refused for leading into the user's own network: not a network failure. */
    interface IntoOwnNetwork

    /** A name of a public site's fetch that led only into the user's own network. */
    private class OwnNetworkName(host: String) : UnknownHostException("$host is in the user's own network"), IntoOwnNetwork

    /** A public site's request whose connection reached the user's own network. */
    private class OwnNetworkRoute(host: String) : IOException("$host connected into the user's own network"), IntoOwnNetwork

    /**
     * Name lookups for a public site's fetch through [inner]: any host but those in [own] (the site's
     * name, which the user chose) and the [proxies] the app connects to loses the addresses in the
     * user's network ([ownAddress]), so a public name that resolves there (DNS rebinding) is never
     * asked. IP addresses are not looked up: [PublicRoute] checks them.
     */
    private class PublicOnly(private val inner: Dns, own: Set<String>, private val proxies: ProxyNames) : Dns {
        private val own = own.mapTo(HashSet()) { it.lowercase(Locale.ROOT) }

        override fun lookup(hostname: String): List<InetAddress> {
            val all = inner.lookup(hostname)
            if (hostname.lowercase(Locale.ROOT) in own || hostname in proxies) return all
            return all.filterNot(ownAddress).ifEmpty { throw OwnNetworkName(hostname) }
        }
    }

    /**
     * Fails each request of a public site's fetch, redirects included, whose connection reached an
     * address in the user's own network ([ownAddress]), before the request is sent (the connection,
     * and for https its handshake, already made): the address
     * actually connected, as OWASP's SSRF guidance asks. The names in [own] are exempt. A
     * route through a proxy is not checked: its address is the proxy's.
     */
    private class PublicRoute(own: Set<String>) : Interceptor {
        private val own = own.mapTo(HashSet()) { it.lowercase(Locale.ROOT) }

        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            val route = chain.connection()?.route()
            val address = route?.takeIf { it.proxy.type() == Proxy.Type.DIRECT }?.socketAddress?.address
            if (address != null && request.url.host.lowercase(Locale.ROOT) !in own && ownAddress(address)) throw OwnNetworkRoute(request.url.host)
            return chain.proceed(request)
        }
    }

    /** Picks proxies as [inner] does, noting each one's host before the app looks it up. */
    private class ProxyNames(private val inner: ProxySelector) : ProxySelector() {
        private val hosts: MutableSet<String> = ConcurrentHashMap.newKeySet()

        fun add(proxy: Proxy) {
            (proxy.address() as? InetSocketAddress)?.let { hosts += it.hostString.lowercase(Locale.ROOT) }
        }

        operator fun contains(host: String): Boolean = host.lowercase(Locale.ROOT) in hosts

        override fun select(uri: URI?): List<Proxy>? = inner.select(uri)?.onEach(::add)

        override fun connectFailed(uri: URI?, address: SocketAddress?, error: IOException?) = inner.connectFailed(uri, address, error)
    }
}
