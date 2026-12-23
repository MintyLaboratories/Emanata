package minty.emanata.catalog

import android.util.JsonReader
import android.util.JsonToken
import android.util.MalformedJsonException
import minty.emanata.reader.PagesReader
import java.io.EOFException
import java.io.IOException
import java.io.InputStream

/**
 * Reads OPDS 2.0: feeds and publications in JSON, and the Readium manifests that list a book's
 * pages. A field that is missing, null or of another type than it should be is left out, never
 * the feed with it; no more is kept than [Opds] allows.
 */
object OpdsJson {
    private const val FEED = "application/opds+json"
    private const val DIVINA = "/divina"
    private const val MAX_GROUPS = 200

    /** The feed or publication [input] holds; fails with [NotOpds] when it is neither. */
    fun read(input: InputStream): OpdsFeed = readable(input) { json ->
        var meta = Meta()
        var links = emptyList<OpdsLink>()
        var images = emptyList<Image>()
        var pages: List<OpdsLink>? = null
        var section: OpdsSection? = null
        val groups = ArrayList<OpdsSection>()
        val facets = ArrayList<OpdsLink>()
        var known = false
        val entries = Entries()
        json.members { name ->
            known = known || name in PARTS
            when (name) {
                "metadata" -> meta = metaOf(json)
                "links" -> links = linksOf(json)
                "navigation", "publications" -> section = entries.add(json, name, section)
                "groups" -> json.items {
                    val group = groupOf(json, entries)
                    if (group != null && groups.size < MAX_GROUPS) groups += group
                }
                "facets" -> json.items { facets += facetsOf(json) }
                "images" -> images = imagesOf(json)
                "readingOrder" -> pages = linksOf(json, PagesReader.MAX_PAGES)
                else -> json.skipValue()
            }
        }
        if (!known) throw NotOpds()
        val single = section == null && groups.isEmpty() && (images.isNotEmpty() || pages != null || links.any { l -> l.rels.any { it.startsWith(Opds.ACQUISITION) } })
        if (single) OpdsFeed(meta.title, emptyList(), listOf(OpdsSection(null, emptyList(), listOf(entryOf(meta, links, images, pages.orEmpty())))), single = true)
        else OpdsFeed(meta.title, links + facets.take(Opds.MAX_LINKS), listOfNotNull(section) + groups, meta.items)
    }

    /** The pages a Readium manifest in [input] lists, in order; none unless every one of them is a bitmap. */
    fun pages(input: InputStream): List<OpdsLink> = readable(input) { json ->
        var pages = emptyList<OpdsLink>()
        json.members { name -> if (name == "readingOrder") pages = linksOf(json, PagesReader.MAX_PAGES) else json.skipValue() }
        bitmaps(pages)
    }

    /** [pages] when they are all bitmaps, as a comic's are; none of an audiobook's or a text's. */
    fun bitmaps(pages: List<OpdsLink>): List<OpdsLink> = if (pages.all { it.type.startsWith("image/") && !it.type.startsWith("image/svg") && !it.templated }) pages else emptyList()

    /** What names one of the document's own parts. */
    private val PARTS = setOf("links", "navigation", "publications", "groups", "readingOrder")

    private class Meta(
        val title: String? = null, val id: String? = null, val modified: String? = null, val items: Long = -1, val pages: Int = -1, val series: String? = null, val comic: Boolean = false
    )

    private class Image(val link: OpdsLink, val width: Int)

    /** Makes entries, up to the limit of one document. */
    private class Entries {
        private var left = Opds.MAX_ENTRIES

        /** The list [json] is at, called [name], after what [to] has already. */
        fun add(json: JsonReader, name: String, to: OpdsSection?): OpdsSection {
            val found = ArrayList<OpdsEntry>()
            json.items {
                val entry = if (name == "navigation") linkOf(json)?.let(::placeOf) else publicationOf(json)
                if (entry != null && left > 0) {
                    left--
                    found += entry
                }
            }
            // Places come before books, whichever the document names first.
            val before = to?.entries.orEmpty()
            return OpdsSection(null, emptyList(), if (name == "navigation") found + before else before + found)
        }
    }

    private fun placeOf(link: OpdsLink) = OpdsEntry(null, link.title.orEmpty(), 0, listOf(link.copy(rels = link.rels.ifEmpty { listOf("subsection") }, type = link.type.ifEmpty { FEED })))

    private fun publicationOf(json: JsonReader): OpdsEntry? {
        var meta = Meta()
        var links = emptyList<OpdsLink>()
        var images = emptyList<Image>()
        var pages = emptyList<OpdsLink>()
        val there = json.members { name ->
            when (name) {
                "metadata" -> meta = metaOf(json)
                "links" -> links = linksOf(json)
                "images" -> images = imagesOf(json)
                "readingOrder" -> pages = linksOf(json, PagesReader.MAX_PAGES)
                else -> json.skipValue()
            }
        }
        return if (there) entryOf(meta, links, images, pages) else null
    }

    private fun entryOf(meta: Meta, links: List<OpdsLink>, images: List<Image>, pages: List<OpdsLink>): OpdsEntry {
        // The smallest image large enough for a cell, else the largest.
        val cover = images.filter { it.width >= COVER_WIDTH }.minByOrNull { it.width } ?: images.maxByOrNull { it.width }
        // A general manifest is one of pages when the publication says it is a comic.
        val told = links.map { if (meta.comic && it.type.startsWith("application/webpub+json")) it.copy(type = Opds.DIVINA) else it }
        val self = links.firstOrNull { it.isRel("self") }?.href
        return OpdsEntry(
            meta.id ?: self, meta.title.orEmpty(), Opds.timeOf(meta.modified), told + listOfNotNull(cover?.link?.copy(rels = listOf(Opds.THUMBNAIL))), pages, meta.pages, meta.series
        )
    }

    private fun groupOf(json: JsonReader, entries: Entries): OpdsSection? {
        var meta = Meta()
        var links = emptyList<OpdsLink>()
        var section: OpdsSection? = null
        json.members { name ->
            when (name) {
                "metadata" -> meta = metaOf(json)
                "links" -> links = linksOf(json)
                "navigation", "publications" -> section = entries.add(json, name, section)
                else -> json.skipValue()
            }
        }
        return section?.let { OpdsSection(meta.title.orEmpty(), links, it.entries) }
    }

    private fun facetsOf(json: JsonReader): List<OpdsLink> {
        var meta = Meta()
        var links = emptyList<OpdsLink>()
        json.members { name ->
            when (name) {
                "metadata" -> meta = metaOf(json)
                "links" -> links = linksOf(json)
                else -> json.skipValue()
            }
        }
        return links.map { it.copy(rels = listOf(Opds.FACET), group = meta.title.orEmpty(), active = it.isRel("self")) }
    }

    private fun metaOf(json: JsonReader): Meta {
        var title: String? = null
        var id: String? = null
        var modified: String? = null
        var items = -1L
        var pages = -1
        var series: String? = null
        var comic = false
        json.members { name ->
            when (name) {
                "title" -> title = json.text()
                "identifier" -> id = json.text()
                "modified" -> modified = json.text()
                "numberOfItems" -> items = json.text()?.toLongOrNull()?.takeIf { it >= 0 } ?: -1
                "numberOfPages" -> pages = json.text()?.toIntOrNull()?.takeIf { it > 0 } ?: -1
                "belongsTo" -> json.members { of -> if (of == "series") series = json.text() else json.skipValue() }
                "conformsTo" -> comic = json.texts().any { it.endsWith(DIVINA) }
                else -> json.skipValue()
            }
        }
        return Meta(title, id?.ifEmpty { null }, modified, items, pages, series, comic)
    }

    private fun linksOf(json: JsonReader, max: Int = Opds.MAX_LINKS): List<OpdsLink> {
        val out = ArrayList<OpdsLink>()
        json.items { linkOf(json)?.let { if (out.size < max) out += it } }
        return out
    }

    private fun imagesOf(json: JsonReader): List<Image> {
        val out = ArrayList<Image>()
        json.items { imageOf(json)?.let { if (out.size < Opds.MAX_LINKS) out += it } }
        return out
    }

    private fun linkOf(json: JsonReader): OpdsLink? = imageOf(json)?.link

    /** The link [json] is at, with the width it tells of (-1: none); null without an address. */
    private fun imageOf(json: JsonReader): Image? {
        var href: String? = null
        var rels = emptyList<String>()
        var type = ""
        var title: String? = null
        var width = -1
        var count = -1
        var length = -1L
        var templated = false
        json.members { name ->
            when (name) {
                "href" -> href = json.text(Opds.MAX_ADDRESS + 1)?.trim()
                "rel" -> rels = json.texts()
                "type" -> type = json.text().orEmpty().trim().lowercase()
                "title" -> title = json.text()
                "width" -> width = json.text()?.toIntOrNull() ?: -1
                "size" -> length = json.text()?.toLongOrNull()?.takeIf { it > 0 } ?: -1
                "templated" -> templated = json.text() == "true"
                "properties" -> json.members { of -> if (of == "numberOfItems") count = json.text()?.toIntOrNull()?.takeIf { it >= 0 } ?: -1 else json.skipValue() }
                else -> json.skipValue()
            }
        }
        val address = href?.takeIf { it.isNotEmpty() && it.length <= Opds.MAX_ADDRESS } ?: return null
        return Image(OpdsLink(address, rels, type, title, count, length, templated), width)
    }

    /** Runs [each] on every member of the object the reader is at, which reads its value; false for anything else, skipped. */
    private inline fun JsonReader.members(each: (String) -> Unit): Boolean {
        if (peek() != JsonToken.BEGIN_OBJECT) {
            skipValue()
            return false
        }
        beginObject()
        while (hasNext()) each(nextName())
        endObject()
        return true
    }

    /** Runs [each] at every item of the list the reader is at, which reads it; anything else is skipped. */
    private inline fun JsonReader.items(each: () -> Unit) {
        if (peek() != JsonToken.BEGIN_ARRAY) return skipValue()
        beginArray()
        while (hasNext()) each()
        endArray()
    }

    /**
     * The text the reader is at, its first [max] characters: a number or truth value as written,
     * the first of a list, the name an object gives or its first text (one in several languages);
     * null for anything else.
     */
    private fun JsonReader.text(max: Int = Opds.MAX_TEXT): String? = texts(max).firstOrNull()

    /** The texts the reader is at: one, or those of a list. */
    private fun JsonReader.texts(max: Int = Opds.MAX_TEXT): List<String> = when (peek()) {
        JsonToken.STRING, JsonToken.NUMBER -> listOf(nextString().take(max))
        JsonToken.BOOLEAN -> listOf(nextBoolean().toString())
        JsonToken.BEGIN_ARRAY -> {
            val out = ArrayList<String>()
            // A list within a list says nothing here: no deeper than one.
            items { if (peek() == JsonToken.BEGIN_ARRAY || out.size >= Opds.MAX_LINKS) skipValue() else out += texts(max) }
            out
        }
        JsonToken.BEGIN_OBJECT -> {
            var first: String? = null
            var named: String? = null
            members { name ->
                if (peek() == JsonToken.STRING) nextString().take(max).let { if (name == "name") named = it else if (first == null) first = it } else skipValue()
            }
            listOfNotNull(named ?: first)
        }
        else -> {
            skipValue()
            emptyList()
        }
    }

    private const val COVER_WIDTH = 200

    /** What [read] makes of [input]; one that is no such JSON fails as an answer that cannot be read. */
    private fun <T> readable(input: InputStream, read: (JsonReader) -> T): T = try {
        read(JsonReader(input.bufferedReader()))
    } catch (e: MalformedJsonException) {
        throw IOException("Unreadable feed", e)
    } catch (e: EOFException) {
        throw IOException("Unreadable feed", e)
    } catch (e: IllegalStateException) {
        throw IOException("Unreadable feed", e)
    }
}
