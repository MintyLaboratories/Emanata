package minty.emanata.reader

import minty.emanata.data.ReadingDirection
import java.util.Locale

/**
 * Works out a book's reading direction from what it carries, strongest signal first:
 *  1. a vetted direction in Emanata's embedded data ([minty.emanata.meta.EmanataData]);
 *  2. ComicInfo `Manga=YesAndRightToLeft`;
 *  3. an unvetted direction in Emanata's embedded data (detected, or not reviewed);
 *  4. a wraparound cover whose barcode and tallest text name the same front half
 *     ([Wraparound.Fronts.agreed]): on the left it reads right to left, on the right left to right;
 *  5. a manga publisher, from ComicInfo `Publisher` or a bracketed tag in the file or page names.
 * Null when nothing tells. Manga-style page names (`c001 (v01) - p000`) never decide
 * alone: western scans use them too. Free of Android types.
 */
object DirectionDetection {

    /**
     * Which signal decided, [key] stored. [SHAPE] and [SEAMS] find top-to-bottom slices
     * ([Slices]): their shape alone, or their shape and seams that run on from one slice
     * to the next. [EMBEDDED] is a vetted direction in Emanata's embedded data, [EMBEDDED_UNVETTED]
     * an unvetted one.
     */
    enum class Source(val key: Int) { COMIC_INFO(0), COVER(1), PUBLISHER(2), SHAPE(3), SEAMS(4), EMBEDDED(5), EMBEDDED_UNVETTED(6) }

    /** A detected [direction], from [source]; [detail] names the publisher when that decided. */
    data class Detected(val direction: ReadingDirection, val source: Source, val detail: String? = null) {
        /**
         * One number for storage: 0 never occurs, so it can stand for "nothing detected".
         * Fixed codes, not enum order: changing them needs a new [minty.emanata.data.BookFactsCache] version.
         */
        fun encode(): Int = 1 + code(direction) + DIRECTIONS * source.key

        companion object {
            private const val DIRECTIONS = 3

            private fun code(direction: ReadingDirection): Int = when (direction) {
                ReadingDirection.LTR -> 0
                ReadingDirection.RTL -> 1
                ReadingDirection.TTB -> 2
            }

            /** The detection [encode] gave [value]; null for 0 or anything unknown. */
            fun decode(value: Int): Detected? {
                if (value <= 0) return null
                val code = (value - 1) % DIRECTIONS
                val direction = ReadingDirection.entries.firstOrNull { code(it) == code } ?: return null
                val source = Source.entries.firstOrNull { it.key == (value - 1) / DIRECTIONS } ?: return null
                return Detected(direction, source)
            }
        }
    }

    /**
     * The direction of the book [fileName] with pages [pageNames] and [info]. [cover] is
     * asked only when the stronger signals say nothing: it gives the front half of a
     * wraparound first page that its barcode and tallest text agree on, or null when there
     * is none, either tells nothing, or they disagree.
     */
    fun detect(
        info: ComicInfo?,
        fileName: String,
        pageNames: List<String>,
        cover: () -> Wraparound.Half? = { null }
    ): Detected? {
        val contents = fromContents(info, fileName, pageNames)
        return if (outranksCover(contents)) contents else withCover(contents, cover())
    }

    /** What the book's ComicInfo and names alone tell: every signal but the cover. */
    fun fromContents(info: ComicInfo?, fileName: String, pageNames: List<String>): Detected? {
        val embedded = info?.emanata?.direction
        if (embedded != null && embedded.vetted) return Detected(embedded.dir, Source.EMBEDDED)
        if (info?.manga == ComicInfo.Manga.YES_RTL) return Detected(ReadingDirection.RTL, Source.COMIC_INFO)
        if (embedded != null) return Detected(embedded.dir, Source.EMBEDDED_UNVETTED)
        val publisher = MangaPublishers.match(info?.publisher)
            ?: (sequenceOf(fileName) + pageNames.asSequence()).flatMap { bracketTags(it) }.firstNotNullOfOrNull { MangaPublishers.match(it) }
        return publisher?.let { Detected(ReadingDirection.RTL, Source.PUBLISHER, it) }
    }

    /** True when [contents] already decides, so the cover need not be looked at. */
    fun outranksCover(contents: Detected?): Boolean = contents?.source.let { it == Source.COMIC_INFO || it == Source.EMBEDDED || it == Source.EMBEDDED_UNVETTED }

    /** [contents] with the wraparound cover's agreed [front] half ([Wraparound.Fronts.agreed]) in its place among the signals. */
    fun withCover(contents: Detected?, front: Wraparound.Half?): Detected? = when {
        outranksCover(contents) -> contents
        front == Wraparound.Half.LEFT -> Detected(ReadingDirection.RTL, Source.COVER)
        front == Wraparound.Half.RIGHT -> Detected(ReadingDirection.LTR, Source.COVER)
        else -> contents
    }

    private val BRACKETS = Regex("""\[([^\[\]]{2,60})]""")

    /** The texts of `[...]` tags in the file name of [path]. */
    internal fun bracketTags(path: String): Sequence<String> =
        BRACKETS.findAll(path.substringAfterLast('/').substringAfterLast('\\')).map { it.groupValues[1] }

}

/**
 * Publishers of manga (read right to left), matched by whole words from the start
 * of a name, without regard to case or punctuation: "VIZ" matches `VIZ Media LLC`,
 * "Kodansha" matches `[Kodansha Comics]`. Publishers with large left-to-right lines
 * (western comics, Korean manhwa, webtoons) are left out, such as Yen Press, Seven
 * Seas and Tokyopop.
 */
object MangaPublishers {
    val NAMES = listOf(
        // English-language
        "Kodansha", "VIZ", "Shonen Jump", "Ghost Ship", "Vertical",
        "Square Enix", "Del Rey Manga", "Digital Manga", "SuBLime", "One Peace Books",
        "Denpa", "J-Novel Club", "Kaiten Books", "Glacier Bay Books", "Manga Planet", "Azuki",
        "Dark Horse Manga", "Titan Manga",
        // Japanese
        "Shueisha", "Shogakukan", "Hakusensha", "Akita Shoten", "Futabasha", "Kadokawa", "ASCII Media Works",
        "Enterbrain", "Houbunsha", "Shinchosha", "Takeshobo", "Mag Garden", "Ichijinsha", "Media Factory",
        "Coamix", "Leed",
        // European
        "Kana", "Pika", "Ki-oon", "Kurokawa", "Carlsen Manga", "Egmont Manga", "Panini Manga", "Planet Manga",
        "J-Pop", "Waneko", "JPF", "Japonica Polonica Fantastica", "Studio JG", "Kotori", "Hanami", "Dango"
    )

    private val WORDS = NAMES.map { words(it) to it }

    /** The listed publisher [text] names; null when it names none. */
    fun match(text: String?): String? {
        if (text.isNullOrBlank()) return null
        val words = words(text)
        if (words.isEmpty()) return null
        return WORDS.firstOrNull { (name, _) -> words.size >= name.size && name.indices.all { words[it] == name[it] } }?.second
    }

    private fun words(text: String): List<String> =
        text.lowercase(Locale.ROOT).split(Regex("[^\\p{L}\\p{Nd}]+")).filter { it.isNotEmpty() }
}
