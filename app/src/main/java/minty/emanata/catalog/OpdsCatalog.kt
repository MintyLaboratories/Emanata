package minty.emanata.catalog

import minty.emanata.catalog.ArchiveItem.Companion.clean
import minty.emanata.net.RemoteException
import minty.emanata.net.WebClient
import minty.emanata.reader.PagesReader
import minty.emanata.util.Formats
import minty.emanata.util.Hashes
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream

/**
 * An OPDS catalog whose first feed is at [first], signed in to as [user] with [password]. Each
 * feed is a list of places and books; its books are a folder, whose key is made from the feed's
 * address. [secrets] are what of the address may be a key: refs and keys hold none ([Veil]).
 *
 * A feed is of version 1.2 (Atom) or 2.0 (JSON), told by its content; places may lead from one to
 * the other. A book is an entry with a file the app opens, or with its pages one by one (OPDS-PSE,
 * or a Readium manifest of images). One
 * only sold or lent, or with neither, is left out. What follows a book is the next one listed,
 * but only in a feed reached from a list below the first one, as a series is: the first feed's
 * own lists (the latest, those being read), a feed's groups and searches mix unrelated books.
 *
 * Refs: [FIRST], `run:<address>` and `mix:<address>` for a feed whose books belong together or
 * do not, `find:<text>`.
 */
class OpdsCatalog(
    name: String,
    private val first: HttpUrl,
    private val user: String = "",
    password: String = "",
    secrets: List<String> = emptyList(),
    client: OkHttpClient = WebClient.sharedClient
) : Catalog {
    override val web = WebClient(name, first, user, password, takesUser = true, base = client)

    private val veil = Veil(secrets)

    /** Where the first feed was found last, after redirects; null before it was read. */
    @Volatile
    private var foundAt: HttpUrl? = null

    /** Where to search, a template of an address or the address of a description giving one; null while no feed named it. */
    @Volatile
    private var searchAt: OpdsLink? = null

    /** The template [searchAt] came to. */
    @Volatile
    private var searchTemplate: String? = null

    override val roots = listOf(CatalogRoot(FIRST, CatalogRoot.Kind.WHOLE))

    override fun keyOf(ref: String): String = if (ref == FIRST) FIRST else Hashes.sha256Hex(ref.substringAfter(':')).take(KEY_CHARS)

    /** A key is made from an address, and does not tell it: the store keeps the ref ([CatalogFolder.ref]). */
    override fun refOf(key: String): String? = null

    override fun search(root: CatalogRoot, text: String): String? = clean(text, MAX_SEARCH).takeIf { it.isNotEmpty() }?.let { FIND + it }

    private fun addressOf(ref: String): HttpUrl =
        if (ref == FIRST) first else veil.off(ref.substringAfter(':')).toHttpUrlOrNull() ?: throw IOException("Not a web address")

    private fun refTo(mixed: Boolean, address: HttpUrl): String = (if (mixed) MIX else RUN) + veil.over(address.toString())

    override fun page(ref: String, next: String?): FeedPage {
        val (feed, at) = when {
            next != null -> read(veil.off(next).toHttpUrlOrNull() ?: throw IOException("Not a web address"))
            ref.startsWith(FIND) -> read(searchAddress(ref.removePrefix(FIND)))
            else -> read(addressOf(ref))
        }
        return pageOf(ref, next, feed, at)
    }

    /** The document at [address], and what its links are relative to. */
    private fun read(address: HttpUrl): Pair<OpdsFeed, HttpUrl> {
        val (feed, at) = web.read(address, Opds.MAX_FEED_BYTES, ACCEPT) { body -> parse(body.input) to body.url }
        val base = feed.base?.let(at::resolve) ?: at
        if (address == first) foundAt = at
        // Another server its links led to does not get to say where this catalog is searched.
        if (isOwn(at)) feed.links.firstOrNull { it.isRel("search") }?.let { link ->
            // Kept as an address of its own: later feeds may be elsewhere.
            UriTemplate.resolve(base, link.href)?.let { if (searchAt?.href != it) { searchAt = link.copy(href = it); searchTemplate = null } }
        }
        return feed to base
    }

    /** True for an address on the catalog's own server: the one entered, or the one that leads to for its first feed. */
    private fun isOwn(at: HttpUrl): Boolean =
        web.isHome(web.atHome(at)) || foundAt?.let { it.scheme == at.scheme && it.host == at.host && it.port == at.port } == true

    private fun parse(input: InputStream): OpdsFeed {
        val buffered = BufferedInputStream(input)
        buffered.mark(SNIFFED)
        val head = ByteArray(SNIFFED)
        var n = 0
        while (n < head.size) n += buffered.read(head, n, head.size - n).takeIf { it > 0 } ?: break
        buffered.reset()
        return when (String(head, 0, n, Charsets.UTF_8).trimStart { it.isWhitespace() || it == '\uFEFF' }.firstOrNull()) {
            '<' -> OpdsAtom.read(buffered)
            '{' -> {
                // The JSON reader takes no mark before the text.
                if (head[0] == 0xEF.toByte()) buffered.skip(BOM_BYTES)
                OpdsJson.read(buffered)
            }
            else -> throw NotOpds()
        }
    }

    private fun pageOf(ref: String, next: String?, feed: OpdsFeed, base: HttpUrl): FeedPage {
        // The first feed's own lists mix books of any series.
        val mixing = ref == FIRST
        val key = keyOf(ref)
        val entries = ArrayList<CatalogEntry>()
        val books = LinkedHashMap<String, CatalogBook>()
        var leftOut = false
        for (section in feed.sections) {
            val found = section.entries.mapNotNull { entry -> bookOf(entry, base)?.let { CatalogEntry.Book(key, it) } ?: if (feed.single) null else placeOf(entry, base, mixing) }
            if (found.size < section.entries.size) leftOut = true
            if (found.isEmpty()) continue
            section.title?.let { title ->
                val all = section.links.firstOrNull { it.isRel("self") }?.let { base.resolve(it.href) }
                entries += CatalogEntry.Heading(clean(title), all?.let { refTo(mixed = true, it) })
            }
            entries += found
            // A book listed twice (once more as the one to go on with) is where it is listed last.
            for (e in found) if (e is CatalogEntry.Book) { books.remove(e.book.identity); books[e.book.identity] = e.book }
        }
        val listed = HashSet<String>()
        val once = entries.asReversed().filter { it !is CatalogEntry.Book || listed.add(it.book.identity) }.asReversed()
        val on = feed.links.firstOrNull { it.isRel("next") }?.let { base.resolve(it.href) }?.let { veil.over(it.toString()) }
        val title = clean(feed.title.orEmpty()).ifEmpty { null }
        val folder = if (books.isEmpty()) null else CatalogFolder(
            key, title ?: web.name, books.values.toList(), followsOf(ref, feed), whole = next == null && on == null, alone = feed.single, ref = ref
        )
        return FeedPage(title, once, on, feed.total, folder = folder, facets = facetsOf(ref, feed, base), leftOut = leftOut)
    }

    private fun followsOf(ref: String, feed: OpdsFeed): Follows {
        val books = feed.sections.flatMap { it.entries }
        // Books all of one series belong together, however they were reached.
        val series = books.mapTo(HashSet()) { it.series }
        val run = ref.startsWith(RUN) && feed.sections.none { it.title != null } || books.size > 1 && series.size == 1 && null !in series
        return if (run) Follows.AS_LISTED else Follows.NOTHING
    }

    private fun isMix(rel: String) = rel.lowercase() in MIXING

    private fun facetsOf(ref: String, feed: OpdsFeed, base: HttpUrl): List<Facet> = feed.links.filter { it.isRel(Opds.FACET) }.mapNotNull { link ->
        val address = base.resolve(link.href) ?: return@mapNotNull null
        val title = clean(link.title.orEmpty()).ifEmpty { return@mapNotNull null }
        Facet(clean(link.group.orEmpty()), title, refTo(!ref.startsWith(RUN), address), link.active, link.count.toLong())
    }

    /** The feed or full entry [entry] leads to; null when it leads nowhere the app can go. */
    private fun placeOf(entry: OpdsEntry, base: HttpUrl, mixed: Boolean): CatalogEntry.Place? {
        // Its book is of no use here (sold, lent, or of another kind).
        if (entry.links.any { l -> l.rels.any { it.startsWith(Opds.ACQUISITION) } }) return null
        val links = entry.links.filter { l -> l.isCatalog && !l.templated && (l.isPublication || l.rels.none { it.lowercase() in ASIDE }) }
        val link = links.firstOrNull { !it.isRel("alternate") } ?: links.firstOrNull() ?: return null
        val address = base.resolve(link.href) ?: return null
        val item = "type=entry" in link.type || link.isPublication
        val title = clean(entry.title).ifEmpty { return null }
        return CatalogEntry.Place(refTo(mixed || link.rels.any(::isMix), address), title, coverOf(entry, base), items = link.count.toLong(), item = item)
    }

    private fun coverOf(entry: OpdsEntry, base: HttpUrl): String? =
        COVERS.firstNotNullOfOrNull { rel -> entry.links.firstOrNull { it.isRel(rel) } }?.let { base.resolve(it.href)?.toString() }

    /** The book [entry] is; null when it has neither a file nor pages the app can read. */
    private fun bookOf(entry: OpdsEntry, base: HttpUrl): CatalogBook? {
        val files = entry.links.filter { l -> l.rels.any { it.lowercase() in FREE } }.mapNotNull { l -> kindOf(l, base)?.let { (address, ext) -> Triple(l, address, ext) } }
        val file = files.minByOrNull { KINDS.indexOf(it.third) }
        val pages = pagesOf(entry, base)
        if (file == null && pages == null) return null
        val title = clean(entry.title).ifEmpty { "Book" }
        return CatalogBook(
            // Pages without a file the app opens are still opened as an archive of them.
            name = ArchiveItem.nameOf(title) + "." + (file?.third ?: "cbz"), title = title,
            identity = clean(entry.id?.let { ownPath(it, base) } ?: (title + "\n" + (file?.second ?: base).encodedPath), Opds.MAX_TEXT),
            original = file?.second?.toString(), about = file?.first?.length ?: -1, modified = entry.updated, pages = pages, cover = coverOf(entry, base)
        )
    }

    /** [id], an address on the catalog's own server without the server: that may be reached by another name one day. */
    private fun ownPath(id: String, base: HttpUrl): String {
        val address = (if (id.startsWith("/")) base.resolve(id) else id.toHttpUrlOrNull()) ?: return id
        return if (address.host == first.host || address.host == base.host) address.encodedPath + address.encodedQuery?.let { "?$it" }.orEmpty() else id
    }

    /** Where the file of [link] is and what it is, by its type, else by the name in its address; null when the app opens no such file. */
    private fun kindOf(link: OpdsLink, base: HttpUrl): Pair<HttpUrl, String>? {
        val address = base.resolve(link.href) ?: return null
        val type = link.type.substringBefore(';').trim()
        val ext = TYPES[type] ?: if (type in UNTOLD) Formats.ext(address.pathSegments.last()).let { if (it == "zip") "cbz" else it }.takeIf { it in KINDS } else null
        return ext?.let { address to it }
    }

    /** The pages of [entry] apart from its file: streamed, as a manifest lists them, or as the feed itself does. */
    private fun pagesOf(entry: OpdsEntry, base: HttpUrl): BookPages? {
        streamOf(entry, base)?.let { return it }
        entry.links.firstOrNull { it.type.startsWith(Opds.DIVINA) && !it.templated }?.let { base.resolve(it.href) }?.let { return BookPages.Manifest(it.toString(), entry.pageCount.coerceAtMost(PagesReader.MAX_PAGES)) }
        return listed(entry.pages, base)
    }

    private fun listed(pages: List<OpdsLink>, base: HttpUrl): BookPages.Listed? {
        val addresses = OpdsJson.bitmaps(pages).map { base.resolve(it.href)?.toString() ?: return null }
        return if (addresses.isEmpty()) null else BookPages.Listed(addresses, extOf(pages[0]))
    }

    override fun pagesAt(address: String): BookPages.Listed? {
        val url = address.toHttpUrlOrNull() ?: throw IOException("Not a web address")
        return web.read(url, Opds.MAX_FEED_BYTES, "${Opds.DIVINA}, application/webpub+json;q=0.9, */*;q=0.1") { body -> listed(OpdsJson.pages(body.input), body.url) }
    }

    private fun extOf(link: OpdsLink) = IMAGES[link.type.substringBefore(';')] ?: "jpg"

    private fun streamOf(entry: OpdsEntry, base: HttpUrl): BookPages.Each? {
        val link = entry.links.firstOrNull { it.isRel(Opds.STREAM) && it.count > 0 } ?: return null
        val template = UriTemplate.resolve(base, link.href)?.let { UriTemplate.only(it, setOf("pageNumber", "maxWidth")) }?.takeIf { "{pageNumber}" in it } ?: return null
        return BookPages.Each(quiet(template), extOf(link), link.count.coerceAtMost(PagesReader.MAX_PAGES))
    }

    /** [template] asking a Kavita server not to take each page asked for, ahead or not, as read. */
    private fun quiet(template: String): String =
        if (KAVITA_PAGE.containsMatchIn(template) && "saveProgress=" !in template) "$template&saveProgress=false" else template

    /** Where searching for [text] leads; the first feed is asked when none named it yet, and the description it names. */
    private fun searchAddress(text: String): HttpUrl {
        if (searchAt == null) read(first)
        val at = searchAt ?: throw NoSearch()
        val template = searchTemplate ?: (if ("opensearchdescription" in at.type) describedAt(at.href) else at.href.takeIf { '{' in it })?.also { searchTemplate = it } ?: throw NoSearch()
        return UriTemplate.fill(template, SEARCHED.associateWith { text } + mapOf("startPage" to "1", "startIndex" to "1")).toHttpUrlOrNull() ?: throw NoSearch()
    }

    private fun describedAt(address: String): String? {
        val url = address.toHttpUrlOrNull() ?: return null
        return web.read(url, MAX_DESCRIPTION_BYTES) { body -> OpdsAtom.searchTemplate(body.input)?.let { UriTemplate.resolve(body.url, it) } }
    }

    companion object {
        /** The ref, and the key, of the first feed. */
        const val FIRST = "first"
        private const val RUN = "run:"
        private const val MIX = "mix:"
        private const val FIND = "find:"
        private const val KEY_CHARS = 24
        private const val SNIFFED = 256
        private const val BOM_BYTES = 3L
        private const val MAX_SEARCH = 200
        private const val MAX_DESCRIPTION_BYTES = 256L shl 10
        private const val ACCEPT = "application/atom+xml;profile=opds-catalog, application/opds+json, application/atom+xml, application/xml;q=0.8, */*;q=0.1"

        /** The names a search template has the text under: OpenSearch's, and OPDS 2.0's. */
        private val SEARCHED = listOf("searchTerms", "query")

        /** Files had without paying, borrowing or signing up elsewhere. */
        private val FREE = setOf(Opds.ACQUISITION, "${Opds.ACQUISITION}/open-access")

        /** Links that lead beside an entry, not into it. */
        private val ASIDE = setOf("self", "start", "up", "related", "search", "previous", "prev", "next", "first", "last", "author", Opds.FACET)

        /** Lists of any books, by what the link to one says. */
        private val MIXING = setOf("new", "popular", "featured", "recommended").flatMap { listOf(it, "http://opds-spec.org/$it", "http://opds-spec.org/sort/$it") }.toSet() + setOf("http://opds-spec.org/shelf", "http://opds-spec.org/crawlable")
        private val COVERS = listOf(Opds.THUMBNAIL, Opds.IMAGE, "http://opds-spec.org/thumbnail", "http://opds-spec.org/cover", "x-stanza-cover-image-thumbnail", "x-stanza-cover-image")

        /** The endings of files the app opens, the easiest to read in place first. */
        private val KINDS = listOf("cbz", "cbt", "cbr", "cb7", "pdf")
        private val TYPES = mapOf(
            "application/vnd.comicbook+zip" to "cbz", "application/x-cbz" to "cbz", "application/zip" to "cbz", "application/x-zip" to "cbz", "application/x-zip-compressed" to "cbz",
            "application/vnd.comicbook-rar" to "cbr", "application/x-cbr" to "cbr", "application/vnd.rar" to "cbr", "application/x-rar" to "cbr", "application/x-rar-compressed" to "cbr",
            "application/x-cb7" to "cb7", "application/x-7z-compressed" to "cb7", "application/x-cbt" to "cbt", "application/x-tar" to "cbt", "application/pdf" to "pdf"
        )

        /** Types that do not say what a file is. */
        private val UNTOLD = setOf("", "application/octet-stream", "application/x-download", "binary/octet-stream")
        private val IMAGES = mapOf("image/jpeg" to "jpg", "image/jpg" to "jpg", "image/png" to "png", "image/gif" to "gif", "image/webp" to "webp")
        private val KAVITA_PAGE = Regex("/api/opds/[^/?]+/image\\?")
    }
}
