package minty.emanata.catalog

import minty.emanata.net.FakeWeb
import minty.emanata.reader.Fixtures
import okhttp3.HttpUrl
import okhttp3.mockwebserver.MockResponse
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/**
 * The Internet Archive on [web], in the shapes its APIs answer with: search, item metadata,
 * and files that redirect to a node. Items and their books are made up.
 */
class FakeArchive(private val web: FakeWeb) {
    /** An item as the search tells of it. */
    class Item(val id: String, val title: Any?, val collection: Boolean, val inside: List<String>, val more: Map<String, Any>)

    private val items = ArrayList<Item>()

    /** The queries the search was asked, each with its page. */
    val queries = java.util.concurrent.CopyOnWriteArrayList<Pair<String, String>>()

    /** Says there are this many results more than there are. */
    var unlisted = 0L

    /** Runs before each search is answered. */
    @Volatile
    var beforeSearch: (String) -> Unit = {}

    init {
        web.on("archive.org", "/advancedsearch.php") { search(it.requestUrl!!) }
    }

    val catalog = ArchiveOrg(web.https("archive.org"), web.client)

    fun collection(id: String, title: String, inside: List<String> = listOf("comics"), items: Int = 7) =
        add(Item(id, title, true, inside, mapOf("item_count" to items))).also { metadata(id, JSONObject().put("mediatype", "collection").put("title", title)) }

    fun listed(id: String, title: Any?, inside: List<String> = listOf("comics"), more: Map<String, Any> = emptyMap()) = add(Item(id, title, false, inside, more))

    private fun add(item: Item) {
        items += item
    }

    private fun search(url: HttpUrl): MockResponse {
        val query = url.queryParameter("q")!!
        val page = url.queryParameter("page")!!.toInt()
        val rows = url.queryParameter("rows")!!.toInt()
        queries += query to "$page"
        beforeSearch(query)
        if (page.toLong() * rows > 10_000) return MockResponse().setResponseCode(507).setBody("""{"error":"[DEEP_PAGING] too deep"}""")
        if ('\\' in query) return json(JSONObject().put("error", "[BACKEND_ERROR] Invalid or no response"))
        val within = Regex("collection:(\\S+)").find(query)?.groupValues?.get(1)
        val words = Regex("^\\((.*?)\\)").find(query)?.groupValues?.get(1)?.split(' ').orEmpty()
        val found = items.filter { item ->
            (within == null || within in item.inside) && item.collection == ("mediatype:collection" in query) &&
                words.all { it.lowercase() in item.title.toString().lowercase() } &&
                !("NOT access-restricted-item:true" in query && item.more["access-restricted-item"] == "true")
        }
        val docs = found.drop((page - 1) * rows).take(rows).map { item ->
            JSONObject().put("identifier", item.id).putOpt("title", item.title).apply { item.more.forEach { (k, v) -> put(k, if (v is List<*>) JSONArray(v) else v) } }
        }
        val header = JSONObject().put("status", 0).put("params", JSONObject().put("query", query).put("rows", rows))
        return json(JSONObject().put("responseHeader", header).put("response", JSONObject().put("numFound", found.size + unlisted).put("start", (page - 1) * rows).put("docs", JSONArray(docs))))
    }

    private fun json(o: JSONObject) = MockResponse().setHeader("Content-Type", "application/json").setBody(o.toString())

    /** One file of an item as its metadata lists it; sizes and times come as text. */
    fun file(name: String, source: String, format: String, original: String? = null, size: Any? = 1000, count: Int? = null, private: Boolean = false): JSONObject =
        JSONObject().put("name", name).put("source", source).put("format", format).put("mtime", "1621762033").put("md5", "00")
            .putOpt("original", original).putOpt("size", size?.toString()).putOpt("filecount", count?.toString()).apply { if (private) put("private", "true") }

    /** What the metadata API answers for item [id]. */
    fun metadata(id: String, meta: JSONObject, files: List<JSONObject> = emptyList()) {
        val body = JSONObject().put("created", 1).put("d1", "node1.archive.org").put("files", JSONArray(files)).put("files_count", files.size)
            .put("metadata", meta.put("identifier", id)).put("reviews", JSONArray().put(JSONObject().put("stars", "5"))).put("server", "node1.archive.org")
        web.on("archive.org", "/metadata/$id") { json(body) }
    }

    /**
     * Item [id] called [title] holding the [books] uploaded, each with the page ZIP the Archive
     * makes and the clutter beside it; all listed, their bytes served by a node.
     */
    fun item(id: String, title: String, vararg books: Book, meta: JSONObject = JSONObject()) {
        listed(id, title)
        val files = ArrayList<JSONObject>()
        for (b in books) {
            val stem = b.name.substringBeforeLast('.')
            files += file(b.name, "original", b.format, size = b.bytes.size)
            serve(id, b.name, b.bytes)
            if (b.pages != null) {
                files += file("${stem}_jp2.zip", "derivative", "Single Page Processed JP2 ZIP", b.name, b.pages.size, b.count)
                serve(id, "${stem}_jp2.zip", b.pages)
            }
            files += file("${stem}_djvu.txt", "derivative", "DjVuTXT", "${stem}_djvu.xml")
            files += file("${stem}_scandata.xml", "derivative", "Scandata", "${stem}_djvu.xml")
        }
        files += file("${id}_files.xml", "original", "Metadata", size = null)
        files += file("__ia_thumb.jpg", "original", "Item Tile")
        metadata(id, meta.put("mediatype", "texts").put("title", title), files)
    }

    /** An uploaded book: its file and, when the Archive made them, its [count] pages in a ZIP. */
    class Book(val name: String, val bytes: ByteArray, val pages: ByteArray? = null, val count: Int = 0) {
        val format = when (name.substringAfterLast('.')) {
            "cbz" -> "Comic Book ZIP"
            "cbr" -> "Comic Book RAR"
            else -> "Image Container PDF"
        }
    }

    /** A PDF of [count] pages with its page ZIP; page `i` is [page]`(i)`. */
    fun pdf(name: String, count: Int = 5): Book {
        val stem = name.substringBeforeLast('.').substringAfterLast('/')
        // Written out of order, as the Archive does.
        val pages = Fixtures.zipBytes(*(0 until count).sortedBy { (it * 7) % count }.map { "${stem}_jp2/${stem}_%04d.jp2".format(it) to page(it) }.toTypedArray())
        return Book(name, "%PDF-1.4 $name".toByteArray() + ByteArray(100_000) { (it * name.length).toByte() }, pages, count)
    }

    fun cbz(name: String, count: Int = 5) = Book(name, Fixtures.zipBytes(*Array(count) { "%02d.jp2".format(it) to page(it) }))

    /** The bytes of page [i]: a JPEG 2000 file's first ones, and some of its own. */
    fun page(i: Int): ByteArray =
        intArrayOf(0, 0, 0, 0x0C, 0x6A, 0x50, 0x20, 0x20, 0x0D, 0x0A, 0x87, 0x0A, i).map { it.toByte() }.toByteArray() + ByteArray(50_000) { (it * (i + 3)).toByte() }

    /** Serves [bytes] as file [name] of item [id], from a node the Archive redirects to. */
    fun serve(id: String, name: String, bytes: ByteArray) {
        val path = "/$id/" + name.split('/').joinToString("/") { encode(it) }
        web.moved("archive.org", "/download$path", web.https("node1.archive.org", "/9/items$path"))
        web.file("node1.archive.org", "/9/items$path", bytes)
    }

    private fun encode(name: String) = web.https("x.example").newBuilder().addPathSegment(name).build().encodedPathSegments.last()

    /** Item [id] with one scan, `scan.pdf`: [pages] in its page ZIP, [file] what the PDF holds. Its scan data is [scandata]'s. */
    fun scan(id: String, pages: ByteArray, count: Int, file: ByteArray) {
        listed(id, "Scan")
        metadata(
            id, JSONObject().put("mediatype", "texts").put("title", "Scan"),
            listOf(file("scan_orig_jp2.tar", "original", "Single Page Original JP2 Tar"), file("scan_jp2.zip", "derivative", "Single Page Processed JP2 ZIP", "scan_orig_jp2.tar", pages.size, count), file("scan.pdf", "derivative", "Text PDF", size = file.size))
        )
        serve(id, "scan_jp2.zip", pages)
        serve(id, "scan.pdf", file)
    }

    /** The scan data of book [stem] of item [id]: each leaf's number, and whether the web reader shows it. */
    fun scandata(id: String, stem: String, leaves: List<Pair<Int, Boolean>>) {
        val pages = leaves.joinToString("") { (n, shown) -> "<page leafNum=\"$n\"><pageType>Normal</pageType><addToAccessFormats>$shown</addToAccessFormats><cropBox><x>1</x></cropBox></page>" }
        val text = "<?xml version=\"1.0\"?><book><bookData><leafCount>${leaves.size}</leafCount><pageNumData><assertion><leafNum>9</leafNum></assertion></pageNumData></bookData><pageData>$pages</pageData></book>"
        serve(id, "${stem}_scandata.xml", text.toByteArray())
    }

    /** The printed page numbers of book [stem] of item [id], by leaf. */
    fun pageNumbers(id: String, stem: String, labels: Map<Int, String>) {
        val pages = JSONArray(labels.map { (leaf, label) -> JSONObject().put("leafNum", leaf).put("confidence", JSONObject.NULL).put("pageNumber", label) })
        serve(id, "${stem}_page_numbers.json", JSONObject().put("identifier", id).put("confidence", 31).put("pages", pages).toString().toByteArray())
    }

    companion object {
        fun plus(text: String): String = URLEncoder.encode(text, "UTF-8")
    }
}
