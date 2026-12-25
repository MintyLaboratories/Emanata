package minty.emanata.catalog

import android.util.JsonReader
import android.util.JsonToken
import minty.emanata.util.Formats
import minty.emanata.util.NaturalOrder
import okhttp3.HttpUrl
import java.io.IOException
import java.io.InputStream

/**
 * What the Internet Archive tells of item [id] that its books need: a [title], whether it is
 * a [collection] of items, whether it is lent rather than open ([lending]), and its [files]
 * of the kinds books are made of.
 */
class ArchiveItem(val id: String, val title: String, val collection: Boolean, val lending: Boolean, val files: List<File>) {
    /** One file: [original] names the file it was made from, null for an [uploaded] one; [count] the files inside a ZIP or TAR, -1 when not told. */
    data class File(
        val name: String, val uploaded: Boolean, val original: String?, val size: Long, val modified: Long, val count: Int, val private: Boolean
    )

    /**
     * The item's books, by name, with addresses below [download]:
     * - each comic archive or PDF uploaded, with the page ZIP the Archive made of it;
     * - each scan, by its page images ([scanOf]): a page ZIP with the PDF made with it as its file,
     *   or, without one, the ZIP itself; page images of another kind, not read page by page, as that PDF or themselves alike.
     *
     * What the Archive made besides (text, EPUB, a PDF of an uploaded comic) is no book of its own, nor
     * are the images as they came from the scanner. A book's identity is the item and the file uploaded, or a scan's page images.
     */
    fun books(download: HttpUrl): List<CatalogBook> {
        fun address(name: String) = download.newBuilder().apply { name.split('/').forEach { addPathSegment(it) } }.build().toString()
        val byName = files.associateBy { it.name }
        val uploads = files.filter { it.uploaded && Formats.ext(it.name) in UPLOADS }
        val zips = files.filter { it.name.endsWith(PAGES) }
        val zipOf = zips.filter { it.original != null }.associateBy { it.original }
        val names = HashSet<String>()
        fun book(file: File, stem: String, ext: String, pages: File?, known: File = file): CatalogBook {
            val closed = when {
                lending -> Closed.LENDING
                file.private -> Closed.PRIVATE
                else -> null
            }
            return CatalogBook(
                name = nameFor(stem, ext, names), title = stem.substringAfterLast('/'), identity = "$id/${known.name}",
                original = address(file.name), size = file.size, modified = file.modified,
                pages = pages?.takeIf { !it.private }?.let { BookPages.Zip(address(it.name), it.size, it.count) },
                cover = address("$stem/page/$COVER"), closed = closed
            )
        }
        val books = uploads.map { f -> book(f, f.name.substringBeforeLast('.'), Formats.ext(f.name), zipOf[f.name]) }
        val uploaded = uploads.mapTo(HashSet()) { it.name }
        val images = files.mapNotNull { f -> scanOf(f.name)?.let { stem -> f to stem } }
        val stems = images.mapTo(HashSet()) { it.second }
        val scans = images.filter { (f, stem) -> f.original !in uploaded && RAW.none { stem.endsWith(it) && stem.removeSuffix(it) in stems } }
            .groupBy({ it.second }, { it.first }).mapNotNull { (stem, kinds) ->
                val pages = kinds.minBy { f -> SCANS.indexOfFirst { f.name.endsWith(it, ignoreCase = true) } }
                val pdf = byName["$stem.pdf"]
                when {
                    pdf == null -> book(pages, stem, if (pages.name.endsWith(".zip", ignoreCase = true)) "cbz" else "cbt", null)
                    // Listed as uploaded.
                    pdf.uploaded -> null
                    else -> book(pdf, stem, "pdf", pages.takeIf { it.name.endsWith(PAGES) }, known = pages)
                }
            }
        return (books + scans).sortedWith(compareBy(NaturalOrder) { it.name }).take(MAX_BOOKS)
    }

    companion object {
        /** The most books one item is listed with. */
        const val MAX_BOOKS = 5_000

        /** The ending of the page ZIP the Archive makes of a book. */
        const val PAGES = "_jp2.zip"

        /** The endings of a scan's page images, those read page by page first. */
        private val SCANS = listOf(PAGES, "_tif.zip", "_jp2.tar")

        /** What the name of a scan's images ends in as they came from the scanner, neither cropped nor turned. */
        private val RAW = listOf("_raw", "_orig")

        /** The name a scan goes by whose page images are [file]; null when that is none. */
        fun scanOf(file: String): String? = SCANS.firstOrNull { file.endsWith(it, ignoreCase = true) }?.let { file.dropLast(it.length) }

        /** A book's cover, scaled by the Archive to at least 200 pixels wide. */
        private const val COVER = "cover_w200.jpg"
        private val UPLOADS = setOf("cbz", "cbr", "cb7", "cbt", "pdf")
        private const val MAX_FILES = 200_000

        /**
         * A file name for a book called [stem] (`/` where it lies in a folder of the item) ending
         * in [ext], unlike any in [taken], which it joins: never hidden, and one name for a path.
         */
        internal fun nameFor(stem: String, ext: String, taken: MutableSet<String>): String {
            val flat = nameOf(stem)
            var name = "$flat.$ext"
            var i = 2
            while (!taken.add(name)) name = "$flat (${i++}).$ext"
            return name
        }

        /** [stem] as a name without its ending: never hidden, and one name for a path. */
        internal fun nameOf(stem: String): String =
            clean(stem, MAX_NAME).split('/').map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" - ").replace('\\', '_').trimStart('.', '~', ' ').ifEmpty { "Book" }

        /** [text] on one line without control characters, at most [max] characters. */
        internal fun clean(text: String, max: Int = MAX_TITLE): String =
            text.map { if (it.isISOControl()) ' ' else it }.joinToString("").trim().take(max)

        private const val MAX_TITLE = 512
        private const val MAX_NAME = 200

        /** Reads item [id] from what the metadata API answers; null when it has no such item. Only what books need is kept. */
        fun read(id: String, input: InputStream): ArchiveItem? = readable {
            val json = JsonReader(input.bufferedReader())
            var meta: Map<String, String>? = null
            val files = ArrayList<File>()
            json.beginObject()
            while (json.hasNext()) {
                when (json.nextName()) {
                    "metadata" -> meta = fields(json, META)
                    "files" -> if (json.peek() == JsonToken.BEGIN_ARRAY) {
                        json.beginArray()
                        while (json.hasNext()) file(json)?.let { if (files.size < MAX_FILES) files += it }
                        json.endArray()
                    } else {
                        json.skipValue()
                    }
                    else -> json.skipValue()
                }
            }
            json.endObject()
            meta?.let { m ->
                ArchiveItem(id, clean(m["title"].orEmpty()).ifEmpty { id }, m["mediatype"] == "collection", m["access-restricted-item"] == "true", files)
            }
        }

        private val META = setOf("title", "mediatype", "access-restricted-item")
        private val FILE = setOf("name", "source", "original", "size", "mtime", "filecount", "private")

        private fun file(json: JsonReader): File? {
            val f = fields(json, FILE)
            val name = f["name"]?.takeIf { it.isNotEmpty() && it.length <= MAX_FILE_NAME } ?: return null
            if (scanOf(name) == null && Formats.ext(name) !in UPLOADS) return null
            return File(
                name, uploaded = f["source"] == "original", original = f["original"], size = f["size"]?.toLongOrNull()?.takeIf { it >= 0 } ?: -1,
                modified = (f["mtime"]?.toLongOrNull()?.takeIf { it in 0..MAX_SECONDS } ?: 0) * 1000,
                count = f["filecount"]?.toIntOrNull()?.takeIf { it > 0 } ?: -1, private = f["private"] == "true"
            )
        }

        private const val MAX_FILE_NAME = 2048
        private const val MAX_SECONDS = 100_000_000_000L

        /** The [wanted] fields of the object [json] is at, as text; the first of several values. Empty for anything but an object. */
        internal fun fields(json: JsonReader, wanted: Set<String>): Map<String, String> {
            if (json.peek() != JsonToken.BEGIN_OBJECT) {
                json.skipValue()
                return emptyMap()
            }
            val out = HashMap<String, String>()
            json.beginObject()
            while (json.hasNext()) {
                val name = json.nextName()
                if (name in wanted) text(json)?.let { out[name] = it } else json.skipValue()
            }
            json.endObject()
            return out
        }

        /** The value [json] is at as text, the first of a list; null for an object, null or an empty list. */
        private fun text(json: JsonReader): String? = when (json.peek()) {
            JsonToken.STRING, JsonToken.NUMBER -> json.nextString()
            JsonToken.BOOLEAN -> json.nextBoolean().toString()
            JsonToken.BEGIN_ARRAY -> {
                json.beginArray()
                var first: String? = null
                while (json.hasNext()) {
                    if (first == null && json.peek().let { it == JsonToken.STRING || it == JsonToken.NUMBER }) first = json.nextString() else json.skipValue()
                }
                json.endArray()
                first
            }
            else -> {
                json.skipValue()
                null
            }
        }

        /** Runs [read], a wrong shape failing as an answer that cannot be read. */
        internal inline fun <T> readable(read: () -> T): T = try {
            read()
        } catch (e: IllegalStateException) {
            throw IOException("Unreadable answer", e)
        } catch (e: NumberFormatException) {
            throw IOException("Unreadable answer", e)
        }
    }
}
