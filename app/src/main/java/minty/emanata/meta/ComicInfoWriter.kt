package minty.emanata.meta

import minty.emanata.data.ReadingDirection
import minty.emanata.reader.ComicInfo

/**
 * Writes ComicInfo.xml, the only metadata format Emanata writes. Emanata owns `Manga`,
 * `PageCount` and `<Pages>`; every other field belongs to other tools and is written as given.
 * Output is UTF-8, its root without a namespace, its elements in the order of ComicInfo v2.1.
 */
object ComicInfoWriter {
    /** ComicInfo v2.1's top-level elements, in the order its schema requires. */
    val ORDER = listOf(
        "Title", "Series", "Number", "Count", "Volume", "AlternateSeries", "AlternateNumber", "AlternateCount",
        "Summary", "Notes", "Year", "Month", "Day", "Writer", "Penciller", "Inker", "Colorist", "Letterer",
        "CoverArtist", "Editor", "Translator", "Publisher", "Imprint", "Genre", "Tags", "Web", "PageCount",
        "LanguageISO", "Format", "BlackAndWhite", "Manga", "Characters", "Teams", "Locations", "ScanInformation",
        "StoryArc", "StoryArcNumber", "SeriesGroup", "AgeRating", "Pages", "CommunityRating",
        "MainCharacterOrTeam", "Review", "GTIN"
    )

    /** The top-level elements Emanata owns; the rest are copied. */
    val OWNED = setOf("Manga", "PageCount", "Pages")

    /** A `<Page>`'s schema attributes, in schema order. */
    private val PAGE_ATTRIBUTES = listOf("Image", "Type", "DoublePage", "ImageSize", "Key", "Bookmark", "ImageWidth", "ImageHeight")

    private const val FRONT_COVER = "FrontCover"
    private const val STORY = "Story"

    private val RANKS = ORDER.withIndex().associate { (i, name) -> name.lowercase() to i }
    private val PAGES_RANK = rank("Pages")

    /** Where element [name] (any case) stands in [ORDER]; unknown elements come after all of it. */
    fun rank(name: String): Int = RANKS[name.lowercase()] ?: ORDER.size

    /**
     * A page of the book being written, in its final order: its entry name [key], byte [size],
     * pixel [width] and [height] (-1: unknown), whether it is a [wide] single image (a spread;
     * null: unknown), and the page it was made from: [source], its entry name in the source book,
     * and [sourceIndex], its index among the source's pages (-1: none); [same] when its bytes are
     * the source page's, so sizes the source's ComicInfo gives still hold.
     */
    data class OutputPage(
        val key: String,
        val size: Long,
        val width: Int = -1,
        val height: Int = -1,
        val wide: Boolean? = null,
        val source: String? = null,
        val sourceIndex: Int = -1,
        val same: Boolean = false
    )

    /**
     * The `Manga` value for a book whose ComicInfo says [existing], given [direction]: only a
     * vetted direction changes it. Right to left gives `YesAndRightToLeft`; left to right gives
     * `No` where it is missing or `Unknown`, and `Yes` (still manga, no longer right to left)
     * where it was `YesAndRightToLeft`. Top to bottom has no standard value and changes nothing.
     */
    fun manga(existing: ComicInfo.Manga, direction: BookMetadata.Direction?): ComicInfo.Manga {
        if (direction == null || !direction.vetted) return existing
        return when (direction.dir) {
            ReadingDirection.RTL -> ComicInfo.Manga.YES_RTL
            ReadingDirection.LTR -> when (existing) {
                ComicInfo.Manga.UNKNOWN -> ComicInfo.Manga.NO
                ComicInfo.Manga.YES_RTL -> ComicInfo.Manga.YES
                else -> existing
            }
            ReadingDirection.TTB -> existing
        }
    }

    /**
     * The `<Page>`s of a book whose pages are [pages], carrying what the [source] ComicInfo's
     * pages hold: a source page is matched by its `Key` against [OutputPage.source] (its path,
     * else its file name) when it has one, else by its `Image` against [OutputPage.sourceIndex].
     * - `Image` counts pages from 0; `Key`, `ImageSize` and, where known, `ImageWidth` and
     *   `ImageHeight` are this book's (unknown ones are carried only for a page kept as it was).
     * - `DoublePage="true"` marks a wide page; a page known not to be wide has none; an unknown
     *   one keeps the source's.
     * - `Type`: with a [cover] chosen (a source entry name), that page is `FrontCover` and no
     *   other is; otherwise the source's types stay.
     * - `Bookmark` and any other attribute are carried as they were.
     */
    fun pages(pages: List<OutputPage>, source: List<ComicInfo.Page> = emptyList(), cover: String? = null): List<ComicInfo.Page> {
        val byKey = HashMap<String, ComicInfo.Page>()
        val byImage = HashMap<Int, ComicInfo.Page>()
        for (p in source) {
            val key = p.key
            if (key != null) byKey.putIfAbsent(key, p) else byImage.putIfAbsent(p.image, p)
        }
        return pages.mapIndexed { i, p ->
            val old = p.source?.let { byKey[it] ?: byKey[it.substringAfterLast('/')] } ?: byImage[p.sourceIndex]?.takeIf { p.sourceIndex >= 0 }
            val attributes = ArrayList<Pair<String, String>>()
            attributes += "Image" to i.toString()
            val carried = old?.type?.split(' ', '\t', '\r', '\n')?.filter { it.isNotEmpty() }.orEmpty()
            val types = when {
                cover == null -> carried
                (p.source ?: p.key) == cover -> listOf(FRONT_COVER) + carried.filterNot { it.equals(FRONT_COVER, true) || it.equals(STORY, true) }
                else -> carried.filterNot { it.equals(FRONT_COVER, true) }
            }
            if (types.isNotEmpty()) attributes += "Type" to types.joinToString(" ")
            when (p.wide) {
                true -> "true"
                false -> null
                null -> old?.attribute("DoublePage")
            }?.let { attributes += "DoublePage" to it }
            attributes += "ImageSize" to p.size.toString()
            attributes += "Key" to p.key
            old?.attribute("Bookmark")?.let { attributes += "Bookmark" to it }
            if (p.width > 0 && p.height > 0) {
                attributes += "ImageWidth" to p.width.toString()
                attributes += "ImageHeight" to p.height.toString()
            } else if (p.same && old != null) {
                for (name in listOf("ImageWidth", "ImageHeight")) old.attribute(name)?.let { attributes += name to it }
            }
            old?.attributes?.filter { (name, _) -> PAGE_ATTRIBUTES.none { it.equals(name, true) } }?.let { attributes += it }
            ComicInfo.Page.of(attributes)!!
        }
    }

    /**
     * A new ComicInfo.xml for a book whose pages are [pages]: [fields] (other tools' values, for
     * example converted ones; owned names among them are left out), `PageCount`, `Manga` when
     * [metadata] has a vetted direction that sets one, and `<Pages>`.
     */
    fun create(metadata: BookMetadata, pages: List<OutputPage>, fields: List<Pair<String, String>> = emptyList()): ByteArray {
        val manga = manga(ComicInfo.Manga.UNKNOWN, metadata.direction)
        val all = fields.filter { (name, _) -> OWNED.none { it.equals(name, true) } } +
            listOfNotNull("PageCount" to pages.size.toString(), manga.takeIf { it != ComicInfo.Manga.UNKNOWN }?.let { "Manga" to it.xml })
        return document(all, pages(pages, cover = metadata.cover)).toByteArray(Charsets.UTF_8)
    }

    /**
     * A ComicInfo.xml document of [fields] and [pages]: schema fields under their schema names in
     * schema order, then other fields in the order given; `<Pages>` in its place when there are
     * pages. A field whose name is not a plain XML name, a repeated one and a `Pages` one are left out,
     * as is a page attribute whose name is not a plain XML name (a prefixed one: the document declares
     * no namespaces).
     */
    fun document(fields: List<Pair<String, String>>, pages: List<ComicInfo.Page>): String {
        val plainPages = pages.map { p -> if (p.attributes.all { isName(it.first) }) p else p.copy(attributes = p.attributes.filter { isName(it.first) }) }
        val seen = HashSet<String>()
        val kept = fields.filter { (name, _) -> isName(name) && !name.equals("Pages", true) && seen.add(name.lowercase()) }
            .sortedBy { rank(it.first) }
        val out = StringBuilder("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<ComicInfo>\n")
        var pagesDone = plainPages.isEmpty()
        for ((name, value) in kept) {
            val rank = rank(name)
            if (!pagesDone && rank > PAGES_RANK) {
                out.append("  ").append(pagesXml(plainPages)).append('\n')
                pagesDone = true
            }
            val element = ORDER.getOrNull(rank) ?: name
            out.append("  <").append(element).append('>').append(escape(value, attribute = false)).append("</").append(element).append(">\n")
        }
        if (!pagesDone) out.append("  ").append(pagesXml(plainPages)).append('\n')
        return out.append("</ComicInfo>\n").toString()
    }

    /**
     * The `<Pages>` element of [pages], from its opening tag to its closing one: each `<Page>` on
     * a line of its own after [newline], indented by [indent] (that of the `<Pages>` line) plus [step].
     */
    fun pagesXml(pages: List<ComicInfo.Page>, indent: String = "  ", step: String = "  ", newline: String = "\n"): String {
        if (pages.isEmpty()) return "<Pages />"
        val out = StringBuilder("<Pages>")
        for (page in pages) {
            out.append(newline).append(indent).append(step).append("<Page")
            for ((name, value) in page.attributes) out.append(' ').append(name).append("=\"").append(escape(value, attribute = true)).append('"')
            out.append(" />")
        }
        return out.append(newline).append(indent).append("</Pages>").toString()
    }

    /** True for a name without a prefix that XML accepts as an element or attribute name. */
    private fun isName(name: String): Boolean =
        name.isNotEmpty() && (name[0].isLetter() || name[0] == '_') && name.all { it.isLetterOrDigit() || it == '_' || it == '-' || it == '.' } &&
            !name.startsWith("xml", ignoreCase = true)

    /**
     * [value] as XML text or, when [attribute], as an attribute value in double quotes: markup
     * characters escaped, and white space a parser would change written as references; characters
     * XML 1.0 cannot hold are left out.
     */
    internal fun escape(value: String, attribute: Boolean): String {
        val out = StringBuilder(value.length + 16)
        var i = 0
        while (i < value.length) {
            val c = value.codePointAt(i)
            i += Character.charCount(c)
            when {
                c == '&'.code -> out.append("&amp;")
                c == '<'.code -> out.append("&lt;")
                c == '>'.code -> out.append("&gt;")
                c == '"'.code && attribute -> out.append("&quot;")
                c == '\r'.code -> out.append("&#13;")
                (c == '\n'.code || c == '\t'.code) && attribute -> out.append("&#").append(c).append(';')
                c == '\n'.code || c == '\t'.code -> out.appendCodePoint(c)
                c in 0x20..0xD7FF || c in 0xE000..0xFFFD || c in 0x10000..0x10FFFF -> out.appendCodePoint(c)
            }
        }
        return out.toString()
    }
}
