package minty.emanata.reader

import minty.emanata.meta.ComicInfoWriter
import minty.emanata.meta.EmanataData
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.StringReader
import java.nio.charset.Charset
import java.util.Locale
import javax.xml.parsers.SAXParserFactory

/**
 * The parts of a book's ComicInfo.xml the app uses. Element names are matched
 * without regard to case; empty or unparsable values count as absent.
 */
data class ComicInfo(
    val series: String? = null,
    val number: String? = null,
    /** 0 when absent or implausible. */
    val year: Int = 0,
    val publisher: String? = null,
    val manga: Manga = Manga.UNKNOWN,
    /** Pages as ComicInfo counts them; 0 when absent. */
    val pageCount: Int = 0,
    val pages: List<Page> = emptyList(),
    /** Every field of the root with a value, named as in the file, in file order. */
    val fields: List<Pair<String, String>> = emptyList(),
    /** Emanata's own data ([EmanataData]): the first such element read to its end, found by its namespace; null without one. */
    val emanata: EmanataData? = null
) {
    /** The `<Manga>` value, written as [xml]: whether the book is manga, and whether it reads right to left. */
    enum class Manga(val xml: String) { UNKNOWN("Unknown"), NO("No"), YES("Yes"), YES_RTL("YesAndRightToLeft") }

    /**
     * Only what ComicInfo v2.1 defines ([ComicInfoWriter.ORDER]): other elements (ComicRack CE's
     * library data in a ComicBook.xml, other tools' extras) and Emanata data left out.
     */
    fun standardOnly(): ComicInfo =
        copy(fields = fields.filter { (name, _) -> ComicInfoWriter.rank(name) < ComicInfoWriter.ORDER.size }, emanata = null)

    /** These fields, then those of [other] this has no value for (in any case); [other]'s pages only when this has none. */
    fun filledFrom(other: ComicInfo): ComicInfo {
        val named = fields.mapTo(HashSet()) { it.first.lowercase(Locale.ROOT) }
        return of(fields + other.fields.filter { it.first.lowercase(Locale.ROOT) !in named }, pages.ifEmpty { other.pages }, emanata)
    }

    /**
     * One `<Page>`: the [image] index it describes, its `Type` and whether it is a two-page
     * spread; [attributes] holds every attribute as named in the file, in file order.
     */
    data class Page(val image: Int, val type: String?, val doublePage: Boolean, val attributes: List<Pair<String, String>> = emptyList()) {
        /** The value of attribute [name], matched without regard to case; null when absent. */
        fun attribute(name: String): String? = attributes.firstOrNull { it.first.equals(name, ignoreCase = true) }?.second

        /** The entry name `Key` gives; null when absent or empty. */
        val key: String? get() = attribute("Key")?.takeIf { it.isNotEmpty() }

        /** `ImageWidth`, `ImageHeight` and `ImageSize`; -1 when absent or not a number. */
        val width: Int get() = attribute("ImageWidth")?.trim()?.toIntOrNull() ?: -1
        val height: Int get() = attribute("ImageHeight")?.trim()?.toIntOrNull() ?: -1
        val size: Long get() = attribute("ImageSize")?.trim()?.toLongOrNull() ?: -1

        companion object {
            /** The page [attributes] describe; null without a number `Image`. */
            fun of(attributes: List<Pair<String, String>>): Page? {
                fun attr(key: String) = attributes.firstOrNull { it.first.equals(key, ignoreCase = true) }?.second
                val image = attr("Image")?.trim()?.toIntOrNull() ?: return null
                return Page(image, attr("Type")?.trim()?.takeIf { it.isNotEmpty() }, attr("DoublePage")?.trim().equals("true", ignoreCase = true), attributes)
            }
        }
    }

    companion object {
        const val FILE_NAME = "ComicInfo.xml"

        /**
         * ComicRack CE's own file: a `<ComicBook>` holding ComicInfo's elements plus its library
         * data (read progress, rating, notes, color adjustment…). Only ComicInfo's own fields are
         * read from it ([standardOnly]), where the ComicInfo.xml has none ([read]).
         */
        const val COMIC_BOOK_NAME = "ComicBook.xml"

        /** Largest ComicInfo.xml read; real ones are a few kilobytes. */
        const val MAX_BYTES = 256 * 1024

        private val PLAUSIBLE_YEARS = 1800..2200

        /** True for a path whose file name is ComicInfo.xml. */
        fun isComicInfo(path: String): Boolean = path.substringAfterLast('/').substringAfterLast('\\').equals(FILE_NAME, ignoreCase = true)

        /** True for a path whose file name is ComicBook.xml ([COMIC_BOOK_NAME]). */
        fun isComicBook(path: String): Boolean = path.substringAfterLast('/').substringAfterLast('\\').equals(COMIC_BOOK_NAME, ignoreCase = true)

        /** [xml] read leniently: what parsed before an error is kept. */
        fun parse(xml: String): ComicInfo {
            val handler = Handler()
            try {
                val factory = SAXParserFactory.newInstance()
                // Never fetch anything a document points to.
                for (feature in listOf(
                    "http://xml.org/sax/features/external-general-entities",
                    "http://xml.org/sax/features/external-parameter-entities",
                    "http://apache.org/xml/features/nonvalidating/load-external-dtd"
                )) runCatching { factory.setFeature(feature, false) }
                val reader = factory.newSAXParser().xmlReader
                reader.contentHandler = handler
                reader.setEntityResolver { _, _ -> InputSource(StringReader("")) }
                reader.parse(InputSource(StringReader(xml.trimStart('\uFEFF'))))
            } catch (e: SAXException) {
                // Lenient: keep what came before the error.
            } catch (e: Exception) {
                // An unreadable document gives nothing more.
            }
            return handler.result()
        }

        /** [bytes] in the encoding [charsetOf] finds, parsed by [parse]; bytes that do not decode become U+FFFD. */
        fun parse(bytes: ByteArray): ComicInfo = parse(String(bytes, charsetOf(bytes)))

        private val DECLARED = Regex("""^<\?xml[^>]*?\sencoding\s*=\s*["']([A-Za-z][A-Za-z0-9._:-]*)["']""")

        /**
         * The encoding of an XML document: its byte order mark, else UTF-16 by the
         * pattern of `<?`, else its declaration, else UTF-8 (what ComicInfo writers use).
         */
        internal fun charsetOf(bytes: ByteArray): Charset {
            fun at(i: Int) = if (i < bytes.size) bytes[i].toInt() and 0xFF else -1
            return when {
                at(0) == 0xEF && at(1) == 0xBB && at(2) == 0xBF -> Charsets.UTF_8
                at(0) == 0xFE && at(1) == 0xFF || at(0) == 0xFF && at(1) == 0xFE -> Charsets.UTF_16
                at(0) == 0x3C && at(1) == 0 && at(2) == 0x3F && at(3) == 0 -> Charsets.UTF_16LE
                at(0) == 0 && at(1) == 0x3C && at(2) == 0 && at(3) == 0x3F -> Charsets.UTF_16BE
                else -> {
                    val head = String(bytes, 0, minOf(bytes.size, 200), Charsets.ISO_8859_1)
                    DECLARED.find(head)?.groupValues?.get(1)
                        ?.let { name -> runCatching { Charset.forName(name) }.getOrNull() } ?: Charsets.UTF_8
                }
            }
        }

        /**
         * The ComicInfo.xml nearest the top of [reader], its fields with no value filled from the
         * ComicBook.xml nearest the top ([standardOnly]; ComicRack CE's own rule), its `<Pages>`
         * too when it has none; either alone when the other is missing or cannot be read. Only
         * files stored before entry index [before] are read; null when none is.
         */
        fun read(reader: ArchiveReader, before: Int = Int.MAX_VALUE): ComicInfo? {
            fun parsed(entry: ArchiveEntry?): ComicInfo? = entry?.takeIf { it.index < before }
                ?.let { e -> runCatching { reader.read(e) { parse(readUpTo(it, MAX_BYTES)) } }.getOrNull() }
            val info = parsed(infoOf(reader))
            val book = parsed(bookOf(reader))?.standardOnly()
            return when {
                book == null -> info
                info == null -> book
                else -> info.filledFrom(book)
            }
        }

        /** The entries [read] reads: the ComicInfo.xml and the ComicBook.xml nearest the top, those there are; with [ownOnly] the ComicInfo.xml alone. */
        fun entriesOf(reader: ArchiveReader, ownOnly: Boolean = false): List<ArchiveEntry> =
            listOfNotNull(infoOf(reader), if (ownOnly) null else bookOf(reader))

        private fun infoOf(reader: ArchiveReader) = nearest(reader.entries.filter { isComicInfo(it.path) })

        private fun bookOf(reader: ArchiveReader) = nearest(reader.entries.filter { isComicBook(it.path) })

        private fun nearest(entries: List<ArchiveEntry>): ArchiveEntry? = entries.minByOrNull { e -> e.path.count { it == '/' || it == '\\' } }

        /** A ComicInfo of [fields] (each named once, in any case) and [pages], its values read from them. */
        internal fun of(fields: List<Pair<String, String>>, pages: List<Page>, emanata: EmanataData?): ComicInfo {
            val values = HashMap<String, String>()
            for ((name, value) in fields) values.putIfAbsent(name.lowercase(Locale.ROOT), value)
            return ComicInfo(
                series = values["series"],
                number = values["number"],
                year = values["year"]?.toIntOrNull()?.takeIf { it in PLAUSIBLE_YEARS } ?: 0,
                publisher = values["publisher"],
                manga = mangaOf(values["manga"]),
                pageCount = values["pagecount"]?.toIntOrNull()?.takeIf { it > 0 } ?: 0,
                pages = pages,
                fields = fields,
                emanata = emanata
            )
        }

        /** At most [max] bytes of [input]. */
        private fun readUpTo(input: InputStream, max: Int): ByteArray {
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8 * 1024)
            while (out.size() < max) {
                val n = input.read(buf, 0, minOf(buf.size, max - out.size()))
                if (n < 0) break
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        }

        internal fun mangaOf(value: String?): Manga = when (value?.trim()?.lowercase(Locale.ROOT)) {
            "yesandrighttoleft" -> Manga.YES_RTL
            "yes" -> Manga.YES
            "no" -> Manga.NO
            else -> Manga.UNKNOWN
        }
    }

    /**
     * Collects fields and pages. The parse is not namespace-aware, so a document whose prefixes
     * are not declared still reads; namespaces are resolved here, only to find Emanata's element
     * by its URI ([EmanataData.NAMESPACE]) whatever its prefix or place.
     */
    private class Handler : DefaultHandler() {
        private val text = StringBuilder()
        private val values = HashMap<String, String>()
        private val fields = ArrayList<Pair<String, String>>()
        private val pages = ArrayList<Page>()
        private var depth = 0

        /** The namespaces each open element declares (prefix, "" for the default, to URI); null where it declares none. */
        private val scopes = ArrayList<Map<String, String>?>()

        /** Emanata's element being read, and its depth; then what it held once closed. */
        private var emanata: EmanataData.Builder? = null
        private var emanataDepth = 0
        private var emanataRead: EmanataData? = null

        override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes) {
            depth++
            text.setLength(0)
            val qualified = qName?.takeIf { it.isNotEmpty() } ?: localName.orEmpty()
            val all = (0 until attributes.length).map { i ->
                (attributes.getQName(i)?.takeIf { it.isNotEmpty() } ?: attributes.getLocalName(i).orEmpty()) to attributes.getValue(i)
            }
            scopes += all.filter { (k, _) -> k == "xmlns" || k.startsWith("xmlns:") }
                .takeIf { it.isNotEmpty() }?.associate { (k, v) -> k.substringAfter(':', "") to v }
            val local = qualified.substringAfter(':')
            val inOurs = emanata != null || emanataRead != null
            if (!inOurs && local == EmanataData.ELEMENT && namespaceOf(qualified) == EmanataData.NAMESPACE) {
                emanata = EmanataData.Builder(all.filter { ':' !in it.first }.toMap())
                emanataDepth = depth
                return
            }
            val reading = emanata
            if (reading != null) {
                if (depth == emanataDepth + 1 && namespaceOf(qualified) == EmanataData.NAMESPACE) {
                    reading.record(local, all.filter { ':' !in it.first }.toMap())
                }
                return
            }
            val name = (localName?.takeIf { it.isNotEmpty() } ?: qName ?: "").lowercase(Locale.ROOT)
            if (name == "page") Page.of(all)?.let { pages += it }
        }

        /** The URI prefix of [qualified] stands for, by the declarations in scope; null when none declares it. */
        private fun namespaceOf(qualified: String): String? {
            val prefix = if (':' in qualified) qualified.substringBefore(':') else ""
            for (i in scopes.indices.reversed()) scopes[i]?.get(prefix)?.let { return it }
            return null
        }

        override fun endElement(uri: String?, localName: String?, qName: String?) {
            val reading = emanata
            if (reading != null && depth == emanataDepth) {
                emanataRead = reading.result()
                emanata = null
            }
            // Only the root's own children are fields.
            if (depth == 2) {
                val named = localName?.takeIf { it.isNotEmpty() } ?: qName ?: ""
                val value = text.toString().trim()
                if (value.isNotEmpty() && values.putIfAbsent(named.lowercase(Locale.ROOT), value) == null) fields += named to value
            }
            text.setLength(0)
            scopes.removeAt(scopes.size - 1)
            depth--
        }

        override fun characters(ch: CharArray, start: Int, length: Int) {
            text.append(ch, start, length)
        }

        fun result() = of(fields, pages, emanataRead)
    }
}
