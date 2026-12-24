package minty.emanata.catalog

import android.util.JsonReader
import android.util.JsonToken
import minty.emanata.BuildConfig
import minty.emanata.catalog.ArchiveItem.Companion.clean
import minty.emanata.catalog.ArchiveItem.Companion.fields
import minty.emanata.catalog.ArchiveItem.Companion.readable
import minty.emanata.net.RemoteException
import minty.emanata.net.WebClient
import minty.emanata.util.Formats
import minty.emanata.util.Sax
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler
import java.io.IOException
import java.util.Locale

/**
 * The Internet Archive as a [Catalog], over its search and metadata APIs. Its top is the
 * `comics` collection, or all texts: the collections inside first, then items, the most
 * downloaded first, those only lent left out. An item is a folder, its key the item's
 * identifier; its books are [ArchiveItem.books].
 *
 * Refs: [COMICS] and [TEXTS], `in:<collection>`, `item:<item>`, `find:<top>:<text>`.
 * Only `archive.org` and its subdomains are asked, under the app's name and version, as the
 * Archive asks of tools.
 */
class ArchiveOrg(
    private val base: HttpUrl = "https://archive.org/".toHttpUrl(),
    client: OkHttpClient = WebClient.sharedClient,
    name: String = "Internet Archive"
) : Catalog {
    override val web = WebClient(
        name, base, userAgent = "Emanata/${BuildConfig.VERSION_NAME}", ownName = false,
        allowed = { it.host == HOST || it.host.endsWith(".$HOST") }, base = client
    )

    override val roots = listOf(CatalogRoot(COMICS, CatalogRoot.Kind.COMICS), CatalogRoot(TEXTS, CatalogRoot.Kind.ALL_TEXTS))

    override fun keyOf(ref: String): String? = ref.takeIf { it.startsWith(ITEM) }?.removePrefix(ITEM)?.takeIf(::isItem)

    override fun refOf(key: String): String? = key.takeIf(::isItem)?.let { ITEM + it }

    override fun search(root: CatalogRoot, text: String): String? = words(text).takeIf { it.isNotEmpty() }?.let { "$FIND${root.ref}:$it" }

    override fun page(ref: String, next: String?): FeedPage {
        val at = next?.toIntOrNull()?.coerceIn(1, MAX_RESULTS / ROWS) ?: 1
        return when {
            ref.startsWith(ITEM) -> item(keyOf(ref) ?: throw IOException("No such item"))
            ref.startsWith(FIND) -> {
                val root = roots.firstOrNull { ref.startsWith("$FIND${it.ref}:") } ?: throw IOException("No such search")
                val text = words(ref.removePrefix("$FIND${root.ref}:"))
                items(null, "($text) AND " + if (root.ref == COMICS) "collection:$TOP AND " else "", at)
            }
            ref == TEXTS -> items(null, "", at)
            else -> collection(ref.removePrefix(IN).takeIf(::isItem) ?: throw IOException("No such collection"), null, at)
        }
    }

    /** Page [at] of collection [id] called [title]: before its items, on the first, the collections inside. */
    private fun collection(id: String, title: String?, at: Int): FeedPage {
        val inside = if (at == 1) results("collection:$id AND mediatype:collection", MAX_COLLECTIONS, 1).second.map { d ->
            CatalogEntry.Place(IN + d.getValue("identifier"), titleOf(d), coverOf(d), items = d["item_count"]?.toLongOrNull() ?: -1)
        } else emptyList()
        return items(title, "collection:$id AND ", at).let { it.copy(entries = inside + it.entries) }
    }

    /** Page [at] of the items [where] picks, open texts all. */
    private fun items(title: String?, where: String, at: Int): FeedPage {
        val (total, found) = results("${where}mediatype:texts AND NOT access-restricted-item:true", ROWS, at)
        val entries = found.map { d ->
            CatalogEntry.Place(ITEM + d.getValue("identifier"), titleOf(d), coverOf(d), listOfNotNull(d["creator"]?.let(::clean), d["year"]).joinToString(" · ").ifEmpty { null }, item = true)
        }
        val last = at.toLong() * ROWS >= minOf(total, MAX_RESULTS.toLong()) || found.isEmpty()
        return FeedPage(title, entries, next = if (last) null else "${at + 1}", total = total, cut = last && total > MAX_RESULTS)
    }

    private fun titleOf(d: Map<String, String>) = clean(d["title"].orEmpty()).ifEmpty { d.getValue("identifier") }

    private fun coverOf(d: Map<String, String>) = base.newBuilder().addPathSegments("services/img").addPathSegment(d.getValue("identifier")).build().toString()

    /** How many match [query] in all, and page [at] of them, [rows] a page. */
    private fun results(query: String, rows: Int, at: Int): Pair<Long, List<Map<String, String>>> {
        val url = base.newBuilder().addPathSegment("advancedsearch.php").addQueryParameter("q", query)
            .apply { FIELDS.forEach { addQueryParameter("fl[]", it) } }
            .addQueryParameter("sort[]", "downloads desc").addQueryParameter("rows", "$rows").addQueryParameter("page", "$at").addQueryParameter("output", "json").build()
        return web.read(url, MAX_LIST_BYTES) { body ->
            readable {
                val json = JsonReader(body.input.bufferedReader())
                var total = -1L
                val docs = ArrayList<Map<String, String>>()
                json.beginObject()
                while (json.hasNext()) {
                    if (json.nextName() != "response" || json.peek() != JsonToken.BEGIN_OBJECT) {
                        json.skipValue()
                        continue
                    }
                    json.beginObject()
                    while (json.hasNext()) {
                        when (json.nextName()) {
                            "numFound" -> total = json.nextLong()
                            "docs" -> {
                                json.beginArray()
                                while (json.hasNext()) fields(json, FIELDS).takeIf { it["identifier"]?.let(::isItem) == true && docs.size < rows }?.let { docs += it }
                                json.endArray()
                            }
                            else -> json.skipValue()
                        }
                    }
                    json.endObject()
                }
                json.endObject()
                // Trouble at the Archive comes as an answer without results.
                if (total < 0) throw IOException("The search failed")
                total to docs
            }
        }
    }

    private fun item(id: String): FeedPage {
        val url = base.newBuilder().addPathSegment("metadata").addPathSegment(id).build()
        val item = web.read(url, MAX_ITEM_BYTES) { ArchiveItem.read(id, it.input) } ?: throw RemoteException(RemoteException.Reason.MISSING, id)
        if (item.collection) return collection(id, item.title, 1).copy(ref = IN + id)
        val books = item.books(download(id))
        return FeedPage(item.title, books.map { CatalogEntry.Book(id, it) }, total = books.size.toLong(), folder = CatalogFolder(id, item.title, books, Follows.BY_NAME, alone = true))
    }

    /** The Archive answers for an item without a cover with a picture saying so: none here. */
    override fun cover(address: String): ByteArray? = web.read(address.toHttpUrl(), CatalogThumbs.MAX_BYTES) { body ->
        if (body.url.encodedPath.endsWith("/notfound.png")) null else body.input.readBytes()
    }

    override fun linkOf(entry: CatalogEntry): String? {
        val site = "https://$HOST/details".toHttpUrl().newBuilder()
        return when (entry) {
            is CatalogEntry.Place -> (keyOf(entry.ref) ?: entry.ref.removePrefix(IN).takeIf(::isItem))?.let { site.addPathSegment(it) }
            is CatalogEntry.Book -> site.addPathSegment(entry.folder).addPathSegment(stemOf(entry.book, entry.folder))
            is CatalogEntry.Heading -> null
        }?.build()?.toString()
    }

    private fun download(id: String): HttpUrl = base.newBuilder().addPathSegment("download").addPathSegment(id).build()

    /** The leaves of a scan, in order, as the Archive's scan data for book [stem] of item [id] tells: each one's number, and whether its web reader shows it. */
    private fun leaves(id: String, stem: String): List<Pair<Int, Boolean>> = web.read(beside(id, stem, "_scandata.xml"), MAX_LIST_BYTES) { body ->
        val out = ArrayList<Pair<Int, Boolean>>()
        val handler = object : DefaultHandler() {
            private var leaf: Int? = null
            private var shown = true
            private var text: StringBuilder? = null

            override fun startElement(uri: String?, localName: String?, qName: String, attributes: Attributes) {
                if (qName == "page") {
                    leaf = attributes.getValue("leafNum")?.trim()?.toIntOrNull()
                    shown = true
                }
                text = if (qName == "addToAccessFormats") StringBuilder() else null
            }

            override fun characters(ch: CharArray, start: Int, length: Int) {
                text?.append(ch, start, length)
            }

            override fun endElement(uri: String?, localName: String?, qName: String) {
                if (qName == "addToAccessFormats") shown = text?.trim()?.toString() != "false"
                text = null
                if (qName == "page") leaf?.let { if (out.size < MAX_LEAVES) out += it to shown }
            }
        }
        try {
            Sax.parse(InputSource(body.input), handler, namespaces = false)
        } catch (e: SAXException) {
            throw IOException("Unreadable answer", e)
        }
        out
    }

    /** The leaf printed as page [label] of book [stem] of item [id]; null when none is. */
    private fun leafLabeled(id: String, stem: String, label: String): Int? = web.read(beside(id, stem, "_page_numbers.json"), MAX_LIST_BYTES) { body ->
        readable {
            val json = JsonReader(body.input.bufferedReader())
            var found: Int? = null
            json.beginObject()
            while (json.hasNext()) {
                if (json.nextName() != "pages" || json.peek() != JsonToken.BEGIN_ARRAY) {
                    json.skipValue()
                    continue
                }
                json.beginArray()
                while (json.hasNext()) {
                    val page = fields(json, setOf("leafNum", "pageNumber"))
                    if (found == null && page["pageNumber"] == label) found = page["leafNum"]?.toIntOrNull()
                }
                json.endArray()
            }
            json.endObject()
            found
        }
    }

    private fun beside(id: String, stem: String, ending: String): HttpUrl =
        download(id).newBuilder().apply { (stem + ending).split('/').forEach { addPathSegment(it) } }.build()

    /**
     * What [link] leads to, [folder] being its item's books as listed now: the book it names,
     * else the only one, at the page it names. A page that cannot be told, or not without a request
     * unless [ask], is left out. A book [copied] to the device is opened from its file, whose pages the page then counts.
     */
    fun find(link: ArchiveLink, folder: CatalogFolder, ask: Boolean = true, copied: (CatalogBook) -> Boolean = { false }): Found {
        val (book, page) = link.bookIn(folder.books.map { setOf(fileOf(it, folder.key).removeSuffix(ArchiveItem.PAGES), stemOf(it, folder.key)) })
        val at = book ?: if (folder.books.size == 1) 0 else return Found(null, null)
        val chosen = folder.books[at]
        return Found(chosen, page?.let { runCatching { indexOf(it, folder.key, chosen, copied(chosen), ask) }.getOrNull() })
    }

    /** What a link leads to: a [book], null for the item itself, at page [page] from 0, null for where it was left. */
    data class Found(val book: CatalogBook?, val page: Int?)

    /** The file [book] of item [id] is known by: the one uploaded, or a scan's page ZIP. */
    private fun fileOf(book: CatalogBook, id: String) = book.identity.removePrefix("$id/")

    private fun stemOf(book: CatalogBook, id: String) = fileOf(book, id).let { if (isScan(it)) it.removeSuffix(ArchiveItem.PAGES) else it.substringBeforeLast('.') }

    private fun isScan(file: String) = file.endsWith(ArchiveItem.PAGES)

    /**
     * Where page [page] of the Archive's web reader is in [book] of item [id], or in its file with
     * [inFile]. A scan's PDF has the leaves the web reader shows, its page images, which are its file
     * where it has no PDF, have all: its scan data is asked for only to tell the two apart, or for a leaf by number; null for those unless [ask].
     */
    private fun indexOf(page: ArchiveLink.Page, id: String, book: CatalogBook, inFile: Boolean, ask: Boolean): Int? {
        val stem = stemOf(book, id)
        val scan = isScan(fileOf(book, id))
        val asShown = scan && (inFile || book.pages == null) && Formats.ext(book.name) == "pdf"
        if (page is ArchiveLink.Page.Index && (asShown || !scan)) return page.index
        if (!ask) return null
        val leaf = when (page) {
            is ArchiveLink.Page.Index -> return leaves(id, stem).withIndex().filter { it.value.second }.getOrNull(page.index)?.index
            is ArchiveLink.Page.Leaf -> page.leaf
            is ArchiveLink.Page.Label -> leafLabeled(id, stem, page.label) ?: return null
        }
        val leaves = leaves(id, stem)
        val at = leaves.indexOfFirst { it.first == leaf }.takeIf { it >= 0 } ?: return null
        // A leaf the PDF leaves out leads to the next one it has.
        return if (asShown) leaves.take(at).count { it.second } else at
    }

    /** A scan's PDF has the leaves the web reader shows, as its scan data tells: taken only where that has a leaf for each page image, and the file as many pages as leaves shown. */
    override fun leftOut(folder: String, book: CatalogBook, filePages: () -> Int): Set<Int>? {
        val pages = book.pages ?: return emptySet()
        if (!isScan(fileOf(book, folder))) return emptySet()
        val count = filePages()
        if (count == pages.count) return emptySet()
        val leaves = leaves(folder, stemOf(book, folder))
        if (pages.count > 0 && leaves.size != pages.count) return null
        return leaves.indices.filterTo(HashSet()) { !leaves[it].second }.takeIf { leaves.size - it.size == count }
    }

    companion object {
        const val HOST = "archive.org"
        private const val TOP = "comics"
        private const val IN = "in:"
        private const val ITEM = "item:"
        private const val FIND = "find:"

        /** The refs of the two tops. */
        const val COMICS = IN + TOP
        const val TEXTS = "texts"

        /** Results a page, and the most the search lists of one query. */
        const val ROWS = 50
        const val MAX_RESULTS = 10_000

        /** The most collections shown before the items of one. */
        private const val MAX_COLLECTIONS = 200
        private const val MAX_LEAVES = 20_000
        private const val MAX_LIST_BYTES = 8L shl 20
        private const val MAX_ITEM_BYTES = 32L shl 20
        private val FIELDS = setOf("identifier", "title", "creator", "year", "item_count")
        private val IDENTIFIER = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,199}")
        private val OPERATORS = setOf("and", "or", "not", "to")

        /** True for what may name an item or collection. */
        fun isItem(id: String): Boolean = IDENTIFIER.matches(id)

        /**
         * [text] as words alone, for a query: the search finds them wherever they stand, all of
         * them. Anything it would read as syntax (quotes, brackets, colons, AND) is gone; escaped
         * characters make it fail.
         */
        internal fun words(text: String): String =
            clean(text, MAX_QUERY).map { c -> if (c.isLetterOrDigit() || c == '\'' || c.category in MARKS || c.isSurrogate()) c else ' ' }.joinToString("")
                .split(' ').filter { w -> w.any { it != '\'' } }
                .joinToString(" ") { w -> w.lowercase(Locale.ROOT).takeIf { it in OPERATORS } ?: w }

        private const val MAX_QUERY = 200
        private val MARKS = setOf(CharCategory.NON_SPACING_MARK, CharCategory.COMBINING_SPACING_MARK)
    }
}
