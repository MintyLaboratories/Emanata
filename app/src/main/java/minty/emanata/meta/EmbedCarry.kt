package minty.emanata.meta

import minty.emanata.data.Xxh3
import minty.emanata.meta.ComicInfoWriter.OutputPage
import minty.emanata.reader.ArchiveEntry
import minty.emanata.reader.ComicInfo

/**
 * The Emanata element a book already holds, carried into a new file of its pages when
 * "Embed metadata" is off: what still holds of it for the book as it is ([EmbeddedSeed.of]),
 * named by the new file's page names and bound to its pages hash, as [EmbedBuilder] writes it.
 * Choices on pages left out drop; seam verdicts stay only between pages that show the same pictures ([OutputPage.pictured]);
 * the book's own "First page alone" stays while the new file starts with the same first page.
 * Only the element changes: `Manga` and page types stay as they are. A book without the
 * element gets none.
 */
object EmbedCarry {
    /**
     * What a new file whose pages are [pages] (book order) and whose files are [entries] (every
     * file but its ComicInfo.xml, with size and CRC-32) embeds of [info]'s Emanata element, read
     * for the source book whose pages are [sourcePages] (book order, pages left out included) and
     * whose archive holds [sourceEntries]. Null when [info] has no element, or when the element
     * would come out as it is but for [tool] and [written]: it is then kept byte for byte.
     */
    fun of(
        info: ComicInfo,
        sourcePages: List<String>,
        sourceEntries: List<ArchiveEntry>,
        pages: List<OutputPage>,
        entries: List<ArchiveEntry>,
        hash: Xxh3,
        tool: String?,
        written: String?
    ): ComicInfoSplice.Embed? {
        val old = info.emanata ?: return null
        val seed = EmbeddedSeed.of(info, sourcePages, sourceEntries, hash) ?: return null
        fun name(i: Int?) = i?.let(sourcePages::getOrNull)
        val metadata = BookMetadata(
            direction = seed.direction,
            cover = name(seed.cover),
            firstAlone = seed.firstAlone.takeIf { pages.firstOrNull()?.sourceIndex == 0 },
            alone = seed.alone.sorted().mapNotNullTo(LinkedHashSet()) { name(it) },
            pairedWithNext = seed.paired.sorted().mapNotNullTo(LinkedHashSet()) { name(it) }
        )
        val seams = seed.seams.entries.sortedBy { it.key }.mapNotNull { (i, v) ->
            val a = name(i) ?: return@mapNotNull null
            val b = name(i + 1) ?: return@mapNotNull null
            EmanataData.Seam(a, b, v.first, v.second)
        }
        val carried = EmbedBuilder.of(metadata, pages, entries, hash, tool, written, seams).emanata ?: return null
        if (carried.copy(tool = old.tool, written = old.written).xml() == old.xml()) return null
        // No direction: unchecked, Embed never changes `Manga`.
        return ComicInfoSplice.Embed(BookMetadata(), carried)
    }
}
