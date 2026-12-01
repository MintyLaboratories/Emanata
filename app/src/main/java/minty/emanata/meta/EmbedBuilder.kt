package minty.emanata.meta

import minty.emanata.data.Xxh3
import minty.emanata.meta.ComicInfoWriter.OutputPage
import minty.emanata.reader.ArchiveEntry

/** Makes what "Embed metadata" writes into a new file from what is known of its source book. */
object EmbedBuilder {
    /**
     * What a new file whose pages are [pages] (in book order) embeds of [metadata], which names
     * pages by their entry names in the source book: the `Manga` rule and the chosen cover for
     * the standard fields, and the Emanata element naming pages by their new entry names, bound
     * to the pages hash of [entries] (every file of the new archive, with size and CRC-32).
     * Choices on pages the new file lacks drop; a pair needs a page after its first.
     */
    fun of(metadata: BookMetadata, pages: List<OutputPage>, entries: List<ArchiveEntry>, hash: Xxh3, tool: String?, written: String?): ComicInfoSplice.Embed {
        val keyOf = HashMap<String, String>()
        val at = HashMap<String, Int>()
        pages.forEachIndexed { i, p ->
            p.source?.let { keyOf.putIfAbsent(it, p.key) }
            at[p.key] = i
        }
        val cover = metadata.cover?.let(keyOf::get)
        val alone = metadata.alone.mapNotNullTo(LinkedHashSet(), keyOf::get)
        val pairs = metadata.pairedWithNext.mapNotNull(keyOf::get).sortedBy { at.getValue(it) }
            .mapNotNull { a -> pages.getOrNull(at.getValue(a) + 1)?.let { a to it.key } }
        val sizes = pages.associate { it.key to it.size }
        val emanata = EmanataData(
            pages = PagesHash.of(entries, hash), tool = tool, written = written,
            direction = metadata.direction, cover = cover, alone = alone, pairs = pairs, sizes = sizes
        )
        return ComicInfoSplice.Embed(metadata.copy(cover = metadata.cover?.takeIf { cover != null }), emanata)
    }
}
