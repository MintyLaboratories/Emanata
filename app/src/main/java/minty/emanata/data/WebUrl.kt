package minty.emanata.data

import java.net.IDN
import java.util.Locale

/**
 * An http or https address read as browsers read one: characters a strict URI refuses (`[]`,
 * `|`, `^`, `{}`, spaces, non-ASCII) are allowed after the host, and a host may be
 * internationalized (IDN).
 */
data class WebUrl(
    /** `http` or `https`. */
    val scheme: String,
    /** The user part before `@`, if any, as written. */
    val userInfo: String?,
    /** The host as DNS asks for it: ASCII (an IDN in Punycode), lowercase; an IPv6 literal in brackets. */
    val host: String,
    val port: Int?,
    /** Path, query and fragment, as written. */
    val rest: String
) {
    /** This address with every character a URI cannot hold percent-encoded as UTF-8; `%` before two hex digits is kept. */
    fun encoded(): String = buildString {
        append(scheme).append("://")
        userInfo?.let { append(escape(it, AUTHORITY_SAFE)).append('@') }
        append(host)
        port?.let { append(':').append(it) }
        append(escapeRest(rest))
    }

    companion object {
        /** Scheme, authority, then a path, query or fragment; a `\` there would end the authority in a browser, so it is refused. */
        private val SHAPE = Regex("^([A-Za-z][A-Za-z0-9+.-]*)://([^/?#\\\\]*)([/?#].*)?$", RegexOption.DOT_MATCHES_ALL)
        private val LABEL = Regex("[A-Za-z0-9_-]{1,63}")
        private val IPV6 = Regex("\\[[0-9A-Fa-f:.]+]")

        /** Characters a URI holds as they are in a path, query or fragment besides letters and digits (RFC 3986). */
        private const val REST_SAFE = "-._~!$&'()*+,;=:@/?"
        private const val AUTHORITY_SAFE = "-._~!$&'()*+,;=:"

        /** [url] read; null unless it is http or https with a valid host and port, and no `\` before its path. */
        fun parse(url: String): WebUrl? {
            val m = SHAPE.matchEntire(url.trim()) ?: return null
            val scheme = m.groupValues[1].lowercase(Locale.ROOT)
            if (scheme != "http" && scheme != "https") return null
            val authority = m.groupValues[2]
            val userInfo = authority.substringBeforeLast('@', "").takeIf { '@' in authority }
            val hostPort = authority.substringAfterLast('@')
            val hostText = if (hostPort.startsWith("[")) {
                hostPort.substring(0, hostPort.indexOf(']').takeIf { it >= 0 }?.plus(1) ?: return null)
            } else {
                hostPort.substringBefore(':')
            }
            val after = hostPort.substring(hostText.length)
            if (after.isNotEmpty() && !after.startsWith(":")) return null
            val portText = after.removePrefix(":")
            val port = if (portText.isEmpty()) null else {
                portText.takeIf { it.length <= 5 && it.all { c -> c in '0'..'9' } }?.toInt()?.takeIf { it in 1..65535 } ?: return null
            }
            val host = asciiHost(hostText) ?: return null
            return WebUrl(scheme, userInfo, host, port, m.groupValues[3])
        }

        /**
         * [host] as DNS asks for it (an IDN in Punycode), lowercase, without a final dot; null when it
         * is not a host name or an IPv6 literal. A non-ASCII host must read back as typed (case
         * aside): [IDN] (IDNA2003) maps characters browsers keep or refuse (`ß`, final `ς`, joiners,
         * compatibility forms), which would ask a different host, so such a host is refused. So is
         * one with characters Unicode 3.2 (IDNA2003's) lacks: it cannot map their case as browsers do.
         */
        fun asciiHost(host: String): String? {
            if (host.startsWith("[")) return host.lowercase(Locale.ROOT).takeIf { IPV6.matches(it) }
            val ascii = runCatching { IDN.toASCII(host, 0) }.getOrNull() ?: return null
            val name = ascii.removeSuffix(".")
            if (name.length > 253 || name.split('.').any { !LABEL.matches(it) }) return null
            if (host.any { it.code >= 0x80 }) {
                val back = runCatching { IDN.toUnicode(name, 0) }.getOrNull() ?: return null
                if (back.lowercase(Locale.ROOT) != host.removeSuffix(".").lowercase(Locale.ROOT)) return null
            }
            return name.lowercase(Locale.ROOT)
        }

        /** [text] with each character outside [safe], letters and digits percent-encoded as UTF-8; a `%` before two hex digits kept. */
        private fun escape(text: String, safe: String): String = buildString {
            var i = 0
            while (i < text.length) {
                val c = text[i]
                when {
                    c == '%' && i + 2 < text.length && isHex(text[i + 1]) && isHex(text[i + 2]) -> append(c)
                    c.code < 0x80 && (c.isLetterOrDigit() || c in safe) -> append(c)
                    else -> {
                        val end = if (Character.isHighSurrogate(c) && i + 1 < text.length) i + 2 else i + 1
                        for (b in text.substring(i, end).toByteArray(Charsets.UTF_8)) append('%').append(HEX[(b.toInt() shr 4) and 0xF]).append(HEX[b.toInt() and 0xF])
                        i = end
                        continue
                    }
                }
                i++
            }
        }

        /** Path and query escaped, and the fragment after the first `#`; a later `#` is escaped. */
        private fun escapeRest(rest: String): String {
            val hash = rest.indexOf('#')
            if (hash < 0) return escape(rest, REST_SAFE)
            return escape(rest.substring(0, hash), REST_SAFE) + "#" + escape(rest.substring(hash + 1), REST_SAFE)
        }

        private fun isHex(c: Char) = c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'

        private const val HEX = "0123456789ABCDEF"
    }
}
