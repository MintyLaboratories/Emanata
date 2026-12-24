package minty.emanata.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/**
 * A site to search: [name] and a URL [template] holding [SearchSites.QUERY] where the query goes.
 * One that lists series only ([seriesOnly]) gets a book's series without its number ([SearchQuery.forSite]).
 */
data class SearchSite(val name: String, val template: String, val enabled: Boolean = true, val seriesOnly: Boolean = false) {

    /**
     * [template] with [query] URL-encoded in place of each `{q}` (a space becomes `%20`, valid in a
     * path and a query), as a valid URI ([WebUrl.encoded]): other characters a URI cannot hold
     * percent-encoded, an IDN host in Punycode. The query fills only the path, query or fragment,
     * so the host is always the template's. Null when the template is not usable.
     */
    fun url(query: String): String? {
        val web = web ?: return null
        val q = URLEncoder.encode(query.trim(), "UTF-8").replace("+", "%20")
        return web.copy(rest = web.rest.replace(SearchSites.QUERY, q)).encoded()
    }

    /** [template] read, `{q}` still in it; null unless it is usable ([SearchSites.templateProblem]). */
    private val web: WebUrl? get() = WebUrl.parse(template.trim())?.takeIf { SearchSites.QUERY in it.rest && it.userInfo == null }

    /** True when [template] can be searched ([SearchSites.templateProblem]); a stored site that cannot stays listed, offered nowhere. */
    val usable: Boolean get() = web != null

    /** The host searched (ASCII, lowercase); null when the template is not usable. */
    val host: String? get() = web?.host

    /** `scheme://host[:port]` of the site, where its icon is asked for; null when the template is not usable. */
    val origin: String? get() = web?.let { w -> "${w.scheme}://${w.host}" + (w.port?.let { ":$it" } ?: "") }
}

/** Where a search site's results open: over the app (Custom Tabs), or in the browser app. */
enum class SearchOpen(val key: String) {
    OVERLAY("overlay"),
    BROWSER("browser");

    companion object {
        /** The choice stored as [key]; [OVERLAY] when none is. */
        fun of(key: String?): SearchOpen = entries.firstOrNull { it.key == key } ?: OVERLAY
    }
}

/** The search sites, in order, each enabled or not; a disabled site stays listed. */
data class SearchSites(val all: List<SearchSite>) {

    /** The enabled sites that are [SearchSite.usable], in order: what pickers offer. */
    val enabled: List<SearchSite> get() = all.filter { it.enabled && it.usable }

    /** The enabled site named [name] (case ignored), or null. */
    fun enabled(name: String): SearchSite? = enabled.firstOrNull { it.name.equals(name, ignoreCase = true) }

    fun added(site: SearchSite) = SearchSites(all + site)

    fun replaced(index: Int, site: SearchSite) = SearchSites(all.toMutableList().also { it[index] = site })

    fun removed(index: Int) = SearchSites(all.toMutableList().also { it.removeAt(index) })

    fun withEnabled(index: Int, enabled: Boolean) = replaced(index, all[index].copy(enabled = enabled))

    /** The site at [from] moved to [to]; this when either is out of range or they are the same. */
    fun moved(from: Int, to: Int): SearchSites {
        if (from == to || from !in all.indices || to !in all.indices) return this
        return SearchSites(all.toMutableList().also { it.add(to, it.removeAt(from)) })
    }

    /** Why [name] and [template] cannot be saved as the site at [index] (null for a new one), or null when they can. */
    fun problem(name: String, template: String, index: Int? = null): Problem? {
        val n = name.trim()
        if (n.isEmpty()) return Problem.NO_NAME
        if (all.withIndex().any { (i, s) -> i != index && s.name.trim().equals(n, ignoreCase = true) }) return Problem.SAME_NAME
        return templateProblem(template)
    }

    fun encode(): String = JSONArray().apply {
        for (s in all) put(JSONObject().put("name", s.name).put("url", s.template).put("on", s.enabled).put("series", s.seriesOnly))
    }.toString()

    enum class Problem { NO_NAME, SAME_NAME, NOT_WEB, NO_QUERY, USER_INFO }

    companion object {
        const val QUERY = "{q}"

        /** The sites a fresh install has, removable like any other. No Google. Those with no page per issue or volume are [SearchSite.seriesOnly]. */
        val PRESETS = SearchSites(
            listOf(
                SearchSite("League of Comic Geeks", "https://leagueofcomicgeeks.com/search?keyword={q}"),
                SearchSite("ComicVine", "https://comicvine.gamespot.com/search/?q={q}"),
                SearchSite("Grand Comics Database", "https://www.comics.org/searchNew/?q={q}"),
                SearchSite("MangaUpdates", "https://www.mangaupdates.com/site/search/result?search={q}", seriesOnly = true),
                SearchSite("AniList", "https://anilist.co/search/manga?search={q}", seriesOnly = true),
                SearchSite("Goodreads", "https://www.goodreads.com/search?q={q}"),
                SearchSite("Internet Archive", "https://archive.org/search?query={q}", enabled = false),
                SearchSite("DuckDuckGo", "https://duckduckgo.com/?q={q}", enabled = false),
            )
        )

        /**
         * Why [template] is not a usable URL template, or null: http or https with a host and no
         * user name before an `@` (which would hide the host searched behind a familiar name),
         * holding [QUERY] after the host (in the path, query or fragment); read as browsers read
         * addresses ([WebUrl]), so `[]`, `|`, `^`, braces and IDN hosts pass.
         */
        fun templateProblem(template: String): Problem? {
            val t = template.trim()
            if (QUERY !in t) return Problem.NO_QUERY
            val web = WebUrl.parse(t) ?: return Problem.NOT_WEB
            if (QUERY !in web.rest) return Problem.NO_QUERY
            if (web.userInfo != null) return Problem.USER_INFO
            return null
        }

        /**
         * The sites [encoded] holds, those without a name or with another's dropped; a template that
         * is not usable is kept, so Settings shows it to be fixed. [PRESETS] when nothing was stored or it cannot be read.
         */
        fun decode(encoded: String?): SearchSites {
            if (encoded == null) return PRESETS
            val arr = runCatching { JSONArray(encoded) }.getOrNull() ?: return PRESETS
            val out = ArrayList<SearchSite>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val name = (o.opt("name") as? String)?.trim() ?: continue
                val url = (o.opt("url") as? String)?.trim() ?: continue
                val on = o.opt("on") as? Boolean ?: true
                val seriesOnly = o.opt("series") as? Boolean ?: false
                when (SearchSites(out).problem(name, url)) {
                    Problem.NO_NAME, Problem.SAME_NAME -> {}
                    else -> out += SearchSite(name, url, on, seriesOnly)
                }
            }
            return SearchSites(out)
        }

        /** The sites stored in [context]'s settings. */
        fun of(context: Context): SearchSites = Prefs(context).searchSites
    }
}
