package minty.emanata.net

import androidx.annotation.VisibleForTesting
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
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

    /** The most bytes an icon may have, and the most of a home page read for its icon links. */
    const val MAX_ICON_BYTES = 256 * 1024
    const val MAX_PAGE_BYTES = 256 * 1024

    /** Icon links tried from a home page. */
    private const val MAX_LINKS = 3

    private const val ICON = ".icon"
    private const val NONE = ".none"

    /** What a "none found" note holds when DuckDuckGo was asked as well. */
    private const val ASKED_DDG = "ddg"

    /** DuckDuckGo's icon service: this, the host, then `.ico`. */
    @VisibleForTesting
    internal var ddgBase = "https://icons.duckduckgo.com/ip3/"

    /** Redirects followed, also from https to http (an icon is checked before it is kept); a stalled site fails after 10 s. */
    private val defaultClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .build()
    }

    /** The client fetches use; JVM tests stand in one that never reaches the network. */
    @VisibleForTesting
    internal var client: () -> OkHttpClient = { defaultClient }

    /** The file name of [origin]'s icon in the folder, without its ending: the origin's characters a file name may hold. */
    internal fun keyOf(origin: String): String =
        origin.lowercase(Locale.ROOT).removePrefix("https://").removePrefix("http://").trimEnd('/').map { if (it.isLetterOrDigit() || it in ".-") it else '_' }.joinToString("")

    /** The icon kept for [origin] (`scheme://host[:port]`) in [dir], or null. */
    fun kept(dir: File, origin: String): ByteArray? = File(dir, keyOf(origin) + ICON).takeIf { it.isFile }?.let { runCatching { it.readBytes() }.getOrNull() }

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

    /** What one request gave: an icon, nothing to use, or no answer (network trouble: ask again later). */
    private sealed interface Got {
        class Bytes(val bytes: ByteArray) : Got
        object Missing : Got
        object Failed : Got
    }

    /**
     * Fetches [origin]'s icon (blocking) and keeps it in [dir]: `/favicon.ico`, then the icons its
     * home page links to, then, when [ddg], DuckDuckGo's for its host; only bytes [decodes] accepts
     * count. Returns the icon, or null. Without any, notes that none was found, unless a request
     * got no answer: the next fetch tries again.
     */
    fun fetch(dir: File, origin: String, ddg: Boolean, decodes: (ByteArray) -> Boolean): ByteArray? {
        val base = "$origin/".toHttpUrlOrNull() ?: return null
        var failed = false
        fun icon(url: HttpUrl): ByteArray? = when (val got = get(url, MAX_ICON_BYTES)) {
            is Got.Bytes -> got.bytes.takeIf(decodes)
            Got.Missing -> null
            Got.Failed -> null.also { failed = true }
        }
        val found = base.resolve("/favicon.ico")?.let(::icon)
            ?: linkedIcons(base).firstNotNullOfOrNull(::icon)
            ?: if (ddg) "$ddgBase${base.host}.ico".toHttpUrlOrNull()?.let(::icon) else null
        dir.mkdirs()
        val key = keyOf(origin)
        if (found != null) {
            val tmp = File(dir, "$key$ICON.tmp")
            tmp.writeBytes(found)
            if (!tmp.renameTo(File(dir, key + ICON))) tmp.delete()
            File(dir, key + NONE).delete()
        } else if (!failed) {
            File(dir, key + NONE).writeText(if (ddg) ASKED_DDG else "")
        }
        return found
    }

    /** The icons [base]'s home page links to, at most [MAX_LINKS], SVG left out; none when it cannot be read. */
    private fun linkedIcons(base: HttpUrl): List<HttpUrl> {
        val page = (get(base, MAX_PAGE_BYTES) as? Got.Bytes)?.bytes ?: return emptyList()
        return iconLinks(String(page, Charsets.UTF_8)).mapNotNull { base.resolve(it) }.distinct().take(MAX_LINKS)
    }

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

    /** [url]'s body, at most [max] bytes (a longer one is cut there); [Got.Missing] for an error status or an empty body. */
    private fun get(url: HttpUrl, max: Int): Got = try {
        client().newCall(Request.Builder().url(url).build()).execute().use { response ->
            val body = response.body
            if (!response.isSuccessful || body == null) return Got.Missing
            val source = body.source()
            source.request(max.toLong())
            val bytes = source.buffer.let { it.readByteArray(minOf(it.size, max.toLong())) }
            if (bytes.isEmpty()) Got.Missing else Got.Bytes(bytes)
        }
    } catch (e: IOException) {
        Got.Failed
    }
}
