package minty.emanata.meta

import minty.emanata.data.ReadingDirection
import minty.emanata.reader.SpreadSeams
import java.util.Locale

/**
 * Emanata's own data about a book, embedded in its ComicInfo.xml as one namespaced element
 * ([xml]) that other readers ignore. Pages are named by entry name, never by index. [pages] binds
 * it to the book's pages ([PagesHash], version [version]); [sizes] gives the byte size of each
 * page it names, so what still holds can be told once the pages changed.
 */
data class EmanataData(
    val version: Int = PagesHash.VERSION,
    /** The pages hash ([PagesHash.of]) of the book it was written for; null when that had none. */
    val pages: Long? = null,
    /** The app and version that wrote it, and the date (`yyyy-MM-dd`). */
    val tool: String? = null,
    val written: String? = null,
    val direction: BookMetadata.Direction? = null,
    /** The page the user made the cover. */
    val cover: String? = null,
    /** The book's own "First page alone": true alone, false paired; null when it follows the reader's setting. */
    val firstAlone: Boolean? = null,
    /** Pages the user shows alone. */
    val alone: Set<String> = emptySet(),
    /** Pages the user pairs with the next page, each with that next page. */
    val pairs: List<Pair<String, String>> = emptyList(),
    /** Seam verdicts found between pages next to each other. */
    val seams: List<Seam> = emptyList(),
    /** The byte size of each page named, by entry name. */
    val sizes: Map<String, Long> = emptyMap()
) {
    /** The seam between page [a] and the page after it, [b]: its verdict reading left to right, and right to left. */
    data class Seam(val a: String, val b: String, val ltr: SpreadSeams.Verdict, val rtl: SpreadSeams.Verdict)

    /**
     * The element: `<em:Emanata>` with the namespace declared on it, each record on a line of its
     * own after [newline], indented by [indent] (that of the element's line) plus [step].
     */
    fun xml(indent: String = "  ", step: String = "  ", newline: String = "\n"): String {
        val out = StringBuilder()
        fun open(name: String, vararg attributes: Pair<String, String?>) {
            out.append('<').append(PREFIX).append(':').append(name)
            for ((k, v) in attributes) if (v != null) out.append(' ').append(k).append("=\"").append(ComicInfoWriter.escape(v, attribute = true)).append('"')
        }
        fun record(name: String, vararg attributes: Pair<String, String?>) {
            out.append(newline).append(indent).append(step)
            open(name, *attributes)
            out.append(" />")
        }
        open(ELEMENT, "xmlns:$PREFIX" to NAMESPACE, "v" to version.toString(), "pages" to pages?.let(PagesHash::hex), "tool" to tool, "written" to written)
        out.append('>')
        if (direction != null || cover != null || firstAlone != null) {
            record(
                BOOK, "dir" to direction?.dir?.key, "from" to direction?.from?.name?.lowercase(Locale.ROOT),
                "vetted" to direction?.vetted?.toString(), "cover" to cover, "first" to firstAlone?.let { if (it) FIRST_ALONE else FIRST_PAIRED }
            )
        }
        val named = (listOfNotNull(cover) + alone.sorted() + pairs.flatMap { listOf(it.first, it.second) } + seams.flatMap { listOf(it.a, it.b) })
            .distinct().filter { it in sizes }
        for (k in named) record(IMAGE, "k" to k, "n" to sizes.getValue(k).toString())
        for (k in alone.sorted()) record(ALONE, "k" to k)
        for ((a, b) in pairs) record(PAIR, "a" to a, "b" to b)
        for (s in seams) record(SEAM, "a" to s.a, "b" to s.b, "ltr" to verdict(s.ltr), "rtl" to verdict(s.rtl))
        return out.append(newline).append(indent).append("</").append(PREFIX).append(':').append(ELEMENT).append('>').toString()
    }

    /** Collects the element's records as a parser meets them ([ComicInfo.parse]); [result] once the element closed. */
    class Builder(attributes: Map<String, String>) {
        private val version = attributes["v"]?.trim()?.toIntOrNull() ?: 0
        private val pages = PagesHash.parse(attributes["pages"])
        private val tool = attributes["tool"]
        private val written = attributes["written"]
        private var direction: BookMetadata.Direction? = null
        private var cover: String? = null
        private var firstAlone: Boolean? = null
        private val alone = LinkedHashSet<String>()
        private val pairs = ArrayList<Pair<String, String>>()
        private val seams = ArrayList<Seam>()
        private val sizes = LinkedHashMap<String, Long>()

        /** A record of element [name] (its local name, in the Emanata namespace) with [attributes]; a direction without `vetted="true"` is unvetted. */
        fun record(name: String, attributes: Map<String, String>) {
            fun page(key: String) = attributes[key]?.takeIf { it.isNotEmpty() }
            when (name) {
                BOOK -> {
                    val dir = ReadingDirection.of(attributes["dir"]?.trim()?.lowercase(Locale.ROOT))
                    val from = BookMetadata.From.entries.firstOrNull { it.name.equals(attributes["from"]?.trim(), ignoreCase = true) }
                    if (dir != null && direction == null) {
                        val f = from ?: BookMetadata.From.DETECTED
                        direction = BookMetadata.Direction(dir, f, attributes["vetted"]?.trim().equals("true", ignoreCase = true))
                    }
                    if (cover == null) cover = page("cover")
                    if (firstAlone == null) {
                        firstAlone = when (attributes["first"]?.trim()?.lowercase(Locale.ROOT)) {
                            FIRST_ALONE -> true
                            FIRST_PAIRED -> false
                            else -> null
                        }
                    }
                }
                IMAGE -> {
                    val k = page("k") ?: return
                    val n = attributes["n"]?.trim()?.toLongOrNull()?.takeIf { it >= 0 } ?: return
                    sizes.putIfAbsent(k, n)
                }
                ALONE -> page("k")?.let { alone += it }
                PAIR -> {
                    val a = page("a") ?: return
                    val b = page("b") ?: return
                    pairs += a to b
                }
                SEAM -> {
                    val a = page("a") ?: return
                    val b = page("b") ?: return
                    val ltr = verdictOf(attributes["ltr"]) ?: return
                    val rtl = verdictOf(attributes["rtl"]) ?: return
                    seams += Seam(a, b, ltr, rtl)
                }
            }
        }

        fun result() = EmanataData(version, pages, tool, written, direction, cover, firstAlone, alone, pairs, seams, sizes)
    }

    companion object {
        /** The namespace Emanata data is read by; the prefix is only what [xml] writes. */
        const val NAMESPACE = "urn:emanata:meta"
        const val ELEMENT = "Emanata"
        private const val PREFIX = "em"
        private const val BOOK = "Book"
        private const val IMAGE = "Img"
        private const val ALONE = "Alone"
        private const val PAIR = "Pair"
        private const val SEAM = "Seam"

        /** `em:Book`'s `first`: the first page alone, or paired with the next. */
        private const val FIRST_ALONE = "alone"
        private const val FIRST_PAIRED = "paired"

        private val SEAMS = mapOf(SpreadSeams.Seam.MATCH to "match", SpreadSeams.Seam.NO_MATCH to "none", SpreadSeams.Seam.UNKNOWN to "unknown")

        /** [v] as written: its seam and confidence, as `match 0.93`. */
        private fun verdict(v: SpreadSeams.Verdict) = SEAMS.getValue(v.seam) + " " + String.format(Locale.ROOT, "%.2f", v.confidence.coerceIn(0.0, 1.0))

        /** [verdict]'s text read back; null when it is not one. */
        private fun verdictOf(text: String?): SpreadSeams.Verdict? {
            val parts = text?.trim()?.split(' ')?.filter { it.isNotEmpty() } ?: return null
            val seam = SEAMS.entries.firstOrNull { it.value.equals(parts.firstOrNull(), ignoreCase = true) }?.key ?: return null
            val confidence = parts.getOrNull(1)?.toDoubleOrNull()?.takeIf { it in 0.0..1.0 } ?: 0.0
            return SpreadSeams.Verdict(seam, if (seam == SpreadSeams.Seam.UNKNOWN) 0.0 else confidence)
        }
    }
}
