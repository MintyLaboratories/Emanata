package minty.emanata.catalog

import java.io.IOException
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset

/**
 * A link of an OPDS feed: [href] as written, its [rels], and its media [type], in lower case.
 * [count] is how many pages a book served page by page has, or items the list linked holds (-1:
 * not told); [length] the bytes of a file as only listed. With [templated], [href] is a template.
 * A facet (another order or part of the list) is in [group], [active] when it is the one shown.
 */
data class OpdsLink(
    val href: String,
    val rels: List<String> = emptyList(),
    val type: String = "",
    val title: String? = null,
    val count: Int = -1,
    val length: Long = -1,
    val templated: Boolean = false,
    val group: String? = null,
    val active: Boolean = false
) {
    fun isRel(rel: String): Boolean = rels.any { it.equals(rel, ignoreCase = true) }

    /** True when it leads to a feed or an entry, as its type says. */
    val isCatalog: Boolean get() = type.startsWith("application/atom+xml") || type.startsWith("application/opds+json") || isPublication

    /** True when it leads to one entry of OPDS 2.0 on its own. */
    val isPublication: Boolean get() = type.startsWith("application/opds-publication+json")
}

/**
 * One entry of a feed: a place to go on or a book, as its [links] tell. [pages] are a book's
 * images in order where the feed itself lists them, [pageCount] how many it tells of (-1: not
 * told), [series] the series it belongs to.
 */
data class OpdsEntry(
    val id: String?,
    val title: String,
    val updated: Long,
    val links: List<OpdsLink>,
    val pages: List<OpdsLink> = emptyList(),
    val pageCount: Int = -1,
    val series: String? = null
)

/** Entries listed together, under [title] and with [links] of their own where the feed groups them. */
data class OpdsSection(val title: String?, val links: List<OpdsLink>, val entries: List<OpdsEntry>)

/**
 * An OPDS document of either version as read: its [title], [links] (facets among them),
 * [sections] of entries, and how many entries the list has in all (-1: not told). [base] is
 * what its addresses are relative to, where it says so. [single] tells an entry on its own.
 */
data class OpdsFeed(
    val title: String?,
    val links: List<OpdsLink>,
    val sections: List<OpdsSection>,
    val total: Long = -1,
    val base: String? = null,
    val single: Boolean = false
)

/** The limits and names both versions share. */
object Opds {
    /** The most bytes of a feed, entries of one, links of one entry, and characters of an address. */
    const val MAX_FEED_BYTES = 8L shl 20
    const val MAX_ENTRIES = 2_000
    const val MAX_LINKS = 200
    const val MAX_ADDRESS = 4096

    /** The characters kept of any other text. */
    const val MAX_TEXT = 2048

    const val ACQUISITION = "http://opds-spec.org/acquisition"
    const val FACET = "http://opds-spec.org/facet"
    const val IMAGE = "http://opds-spec.org/image"
    const val THUMBNAIL = "http://opds-spec.org/image/thumbnail"
    const val STREAM = "http://vaemendis.net/opds-pse/stream"

    /** The media type of a manifest listing a comic's pages. */
    const val DIVINA = "application/divina+json"

    /** [text], a time as either version writes it, in milliseconds since the epoch; 0 when it is none. */
    fun timeOf(text: String?): Long {
        val t = text?.trim().orEmpty()
        val at = runCatching { OffsetDateTime.parse(t).toInstant() }.recoverCatching { LocalDateTime.parse(t).toInstant(ZoneOffset.UTC) }.getOrNull()
        return at?.toEpochMilli()?.takeIf { it > 0 } ?: 0
    }
}

/** An answer that is no OPDS feed at all, such as a web page. */
class NotOpds : IOException("Not an OPDS catalog")

/** A search in a catalog that offers none. */
class NoSearch : IOException("No search")
