package minty.emanata.meta

import minty.emanata.data.Xxh3
import minty.emanata.meta.ComicInfoWriter.OutputPage
import minty.emanata.reader.ArchiveEntry

/** Makes what "Embed metadata" writes into a new file from what is known of its source book. */
object EmbedBuilder {
    /**
     * What a new file whose pages are [pages] (in book order) embeds of [metadata], which names
     * pages by their entry names in the source book: the `Manga` rule for the standard fields,
     * and the Emanata element (direction, chosen thumbnail, spread choices) naming pages by their
     * new entry names, bound to the pages hash of [entries] (every file of the new archive, with
     * size and CRC-32). Choices on pages the new file lacks drop, "First page alone" when the file
     * starts with another page than it was set for; a pair needs a page after its first. Of [seams]
     * (source names), only those between two pages that show their source page's picture
     * ([OutputPage.pictured]) and are next to each other go in, the first given after a page.
     */
    fun of(
        metadata: BookMetadata,
        pages: List<OutputPage>,
        entries: List<ArchiveEntry>,
        hash: Xxh3,
        tool: String?,
        written: String?,
        seams: List<EmanataData.Seam> = emptyList()
    ): ComicInfoSplice.Embed {
        val keyOf = HashMap<String, String>()
        val at = HashMap<String, Int>()
        pages.forEachIndexed { i, p ->
            p.source?.let { keyOf.putIfAbsent(it, p.key) }
            at[p.key] = i
        }
        val pictured = pages.filter { it.pictured }.mapTo(HashSet()) { it.key }
        val keptSeams = seams.mapNotNull { s ->
            val a = keyOf[s.a]?.takeIf { it in pictured } ?: return@mapNotNull null
            val b = keyOf[s.b]?.takeIf { it in pictured && at.getValue(it) == at.getValue(a) + 1 } ?: return@mapNotNull null
            s.copy(a = a, b = b)
        }.distinctBy { it.a }
        val cover = metadata.cover?.let(keyOf::get)
        val alone = metadata.alone.mapNotNullTo(LinkedHashSet(), keyOf::get)
        val pairs = metadata.pairedWithNext.mapNotNull(keyOf::get).sortedBy { at.getValue(it) }
            .mapNotNull { a -> pages.getOrNull(at.getValue(a) + 1)?.let { a to it.key } }
        val firstAlone = metadata.firstAlone.takeIf { metadata.firstShown == null || pages.firstOrNull()?.source == metadata.firstShown }
        val sizes = pages.associate { it.key to it.size }
        val emanata = EmanataData(
            pages = PagesHash.of(entries, hash), tool = tool, written = written,
            direction = metadata.direction, cover = cover, firstAlone = firstAlone, alone = alone, pairs = pairs, seams = keptSeams, sizes = sizes
        )
        return ComicInfoSplice.Embed(metadata, emanata)
    }
}
