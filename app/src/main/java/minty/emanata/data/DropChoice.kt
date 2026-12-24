package minty.emanata.data

import org.json.JSONObject

/** What Drop does to a book's file: marks it Dropped (the file stays), or deletes the file. */
enum class DropDoes(val key: String) {
    MARK("mark"),
    DELETE("delete");

    companion object {
        /** The choice stored as [key]; [MARK] when none is. */
        fun of(key: String?): DropDoes = entries.firstOrNull { it.key == key } ?: MARK
    }
}

/**
 * What Drop does: [does] to the file and, when [search], opens the book's search on the search
 * site named [site] first (to rate it). The default lives in Settings ([Prefs.dropChoice]); a
 * folder may keep its own ([Library.folderDrop]).
 */
data class DropChoice(val does: DropDoes = DropDoes.MARK, val search: Boolean = false, val site: String? = null) {

    /**
     * The site to search among [sites]: the enabled one named [site] (case ignored), else the
     * first enabled one; null when [search] is off or no site is enabled.
     */
    fun siteIn(sites: SearchSites): SearchSite? {
        if (!search) return null
        return site?.let { sites.enabled(it) } ?: sites.enabled.firstOrNull()
    }

    /** This on the site named [old] under its [new] name; null when it is on another. */
    fun renamed(old: String, new: String): DropChoice? = if (site.equals(old, ignoreCase = true)) copy(site = new) else null

    /** `{"does":"mark","search":true,"site":"Name"}`. */
    fun encode(): String = toJson().toString()

    fun toJson(): JSONObject = JSONObject().put(DOES, does.key).put(SEARCH, search).apply { site?.let { put(SITE, it) } }

    companion object {
        val DEFAULT = DropChoice()

        private const val DOES = "does"
        private const val SEARCH = "search"
        private const val SITE = "site"

        /** Reads [encode]'s text; null or unreadable text gives [DEFAULT]. */
        fun decode(text: String?): DropChoice {
            if (text.isNullOrBlank()) return DEFAULT
            return runCatching { JSONObject(text) }.getOrNull()?.let(::of) ?: DEFAULT
        }

        /** Reads [toJson]'s object; missing fields take their defaults. */
        fun of(o: JSONObject): DropChoice = DropChoice(
            does = DropDoes.of(o.optString(DOES)),
            search = o.optBoolean(SEARCH, false),
            site = o.optString(SITE).trim().ifEmpty { null }
        )
    }
}
