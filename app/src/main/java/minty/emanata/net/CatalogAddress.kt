package minty.emanata.net

import minty.emanata.net.SharePath.Problem
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Where an online catalog lives: the Internet Archive, or an OPDS feed. */
sealed interface CatalogAddress : ShareAddress {
    override val dir: String get() = ""
}

/** The Internet Archive, there once, always as share [ID]. */
data object ArchiveAddress : CatalogAddress {
    const val ID = "archiveorg"

    override val host: String get() = "archive.org"
    override val port: Int get() = HTTPS_PORT

    private const val HTTPS_PORT = 443
}

/**
 * An OPDS catalog on [host] and [port], over HTTPS ([secure]) or, within the user's own network
 * alone ([WebGuard.ownNetwork]), plain HTTP. [feed] is its first feed's path and query, encoded,
 * from the `/` on: it may hold a personal key, so it is kept as a password is and never shown
 * or logged. Null when it cannot be opened any more: the address is then to be entered again.
 */
data class OpdsAddress(val secure: Boolean, override val host: String, override val port: Int, val feed: String?) : CatalogAddress {
    /** The first feed's address; null when lost. */
    val url: HttpUrl? get() = feed?.let { "${origin()}$it".toHttpUrlOrNull() }

    /**
     * What of [feed] may be a key: its longer names and its query's values, as written there and
     * decoded, longest first. Links of the feeds may hold them too.
     */
    val secrets: List<String>
        get() {
            val url = url ?: return emptyList()
            val names = url.encodedPathSegments.zip(url.pathSegments).filter { (raw, _) -> raw.length >= MIN_NAME }
            val values = url.encodedQuery.orEmpty().split('&').map { it.substringAfter('=', "") }
                .zip((0 until url.querySize).map { url.queryParameterValue(it).orEmpty() }).filter { (raw, _) -> raw.length >= MIN_VALUE }
            return (names + values).flatMap { listOf(it.first, it.second) }.distinct().sortedByDescending { it.length }
        }

    private fun origin() = (if (secure) "https://" else "http://") + (if (':' in host) "[$host]" else host) + ":$port"

    /** The server alone. */
    override fun toString(): String = origin() + "/…"

    /** What [parse] makes of an address: an [OpdsAddress], or the [Problem] with it. */
    sealed class Parsed {
        data class Valid(val address: OpdsAddress) : Parsed()
        data class Invalid(val problem: Problem) : Parsed()
    }

    companion object {
        private const val MIN_NAME = 8
        private const val MIN_VALUE = 4

        /** The address written as [input]: `https://` when it names no scheme; one naming a user is refused. */
        fun parse(input: String): Parsed {
            val text = input.trim()
            if (text.isEmpty()) return Parsed.Invalid(Problem.EMPTY)
            val written = when {
                text.startsWith("https://", ignoreCase = true) || text.startsWith("http://", ignoreCase = true) -> text
                "://" in text.substringBefore('?') -> return Parsed.Invalid(Problem.BAD_HOST)
                else -> "https://$text"
            }
            val url = written.toHttpUrlOrNull() ?: return Parsed.Invalid(Problem.BAD_HOST)
            if (url.username.isNotEmpty() || url.password.isNotEmpty() || '@' in written.substringAfter("://").substringBefore('/')) return Parsed.Invalid(Problem.BAD_HOST)
            if (!allowed(url)) return Parsed.Invalid(Problem.INSECURE)
            return Parsed.Valid(OpdsAddress(url.isHttps, url.host, url.port, url.encodedPath + url.encodedQuery?.let { "?$it" }.orEmpty()))
        }

        /** True when a catalog may live at [url]: over HTTPS, or in the user's own network. */
        fun allowed(url: HttpUrl): Boolean = (url.isHttps || WebGuard.ownNetwork(url.host)) && !WebGuard.isOnion(url.host)
    }
}
