package minty.emanata.meta

import minty.emanata.data.BookRef
import minty.emanata.data.FolderLayout
import minty.emanata.data.Library
import minty.emanata.data.SpreadOverrides
import minty.emanata.data.Xxh3
import minty.emanata.reader.ArchiveEntry
import minty.emanata.reader.ComicInfo
import minty.emanata.reader.SpreadSeams
import minty.emanata.reader.StoredPages

/**
 * What a book's embedded Emanata data ([EmanataData]) still says of the book as it is, by book
 * index (hidden pages counted): [of] keeps all of it when the pages hash still matches
 * ([bound]); otherwise only what is tied to pages whose name and byte size still match, and
 * only pairs and seams of such pages still next to each other. [apply] fills the library's empty
 * entries with it.
 */
data class EmbeddedSeed(
    /** True when the pages hash matched: the pages are those the data was written for. */
    val bound: Boolean = false,
    /** The direction, kept whatever the pages: it is the book's, not a page's. */
    val direction: BookMetadata.Direction? = null,
    val cover: Int? = null,
    /** The book's own "First page alone", kept only while the pages are those it was set for ([bound]). */
    val firstAlone: Boolean? = null,
    val alone: Set<Int> = emptySet(),
    /** Pages paired with the page after them. */
    val paired: Set<Int> = emptySet(),
    /** The seam after page `i`: its verdict left to right, and right to left. */
    val seams: Map<Int, Pair<SpreadSeams.Verdict, SpreadSeams.Verdict>> = emptyMap(),
    /** Pages' `[width, height]` from ComicInfo's `<Pages>`, where a page's `Key` and `ImageSize` match it. */
    val sizes: Map<Int, IntArray> = emptyMap()
) {
    /**
     * Fills [library]'s entries for [book] (of [pageCount] pages) that hold nothing yet, and
     * [store]'s sizes and seams not known yet (a store of the whole book, no page hidden):
     * - a vetted direction becomes the book's own (beating its folder's), unless the book
     *   has a layout; either way it is kept as [Library.embeddedDirection], what the file says;
     * - the cover, unless one was chosen; the spread choices, unless the book has some; its own
     *   "First page alone", unless it has one.
     * Unvetted directions are not stored: detection reads them from the file. Then marks the book
     * seeded ([Library.embedSeeded]), so a choice cleared later is not filled again.
     */
    fun apply(library: Library, book: BookRef, pageCount: Int, store: StoredPages?) {
        val id = book.id
        val dir = direction?.takeIf { it.vetted }?.dir
        if (dir != null && library.bookLayout(id) == null) library.setBookLayout(book, FolderLayout.Direction(dir.key))
        if (cover != null && cover in 1 until pageCount && library.coverPage(id) == null) library.setCoverPage(book, cover)
        if (firstAlone != null && library.firstPageAlone(id) == null) library.setFirstPageAlone(book, firstAlone)
        if (library.spreadOverrides(id).isEmpty) choices(pageCount).takeUnless { it.isEmpty }?.let { library.setSpreadOverrides(book, it) }
        if (store != null) fill(store)
        library.setEmbedSeeded(book, dir)
    }

    /** [alone] and [paired] as spread choices: a page alone is in no pair, and no two pairs overlap. */
    internal fun choices(pageCount: Int): SpreadOverrides {
        val alone = alone.filterTo(HashSet()) { it in 0 until pageCount }
        val paired = HashSet<Int>()
        for (p in this.paired.sorted()) {
            if (p + 1 >= pageCount || p in alone || p + 1 in alone || p - 1 in paired) continue
            paired += p
        }
        return SpreadOverrides(alone, paired)
    }

    /** [seams] between the pages [names] names, in book order. */
    fun seamsOf(names: List<String>): List<EmanataData.Seam> = seams.entries.sortedBy { it.key }.mapNotNull { (i, v) ->
        EmanataData.Seam(names.getOrNull(i) ?: return@mapNotNull null, names.getOrNull(i + 1) ?: return@mapNotNull null, v.first, v.second)
    }

    /** Puts the sizes and seams [store] does not know yet into it. */
    private fun fill(store: StoredPages) {
        if (sizes.isNotEmpty()) {
            val known = store.readSizes()
            var any = false
            for ((i, size) in sizes) if (i in known.indices && known[i] == null) {
                known[i] = size
                any = true
            }
            if (any) store.writeSizes(known)
        }
        if (seams.isNotEmpty()) {
            val found = store.readSeams()
            var any = false
            for ((i, v) in seams) if (i in 0 until found.count - 1 && !found.checked(i)) {
                found.set(i, v.first, v.second)
                any = true
            }
            if (any) store.writeSeams(found)
        }
    }

    companion object {
        /** Largest width or height taken from `<Pages>`: ComicRack CE keeps them as 16-bit numbers. */
        const val MAX_SIDE = Short.MAX_VALUE.toInt()

        /**
         * What [info]'s Emanata data still says of a book whose pages are named [pageNames] (book
         * order, hidden pages included) and whose archive holds [entries]; null without such data.
         */
        fun of(info: ComicInfo, pageNames: List<String?>, entries: List<ArchiveEntry>, hash: Xxh3): EmbeddedSeed? {
            val data = info.emanata ?: return null
            val actual = if (data.version in PagesHash.KNOWN && data.pages != null) PagesHash.of(entries, hash, data.version) else null
            val bound = actual != null && actual == data.pages
            val sizeOf = HashMap<String, Long>()
            for (e in entries) sizeOf.putIfAbsent(e.path, e.size)
            val index = HashMap<String, Int>()
            pageNames.forEachIndexed { i, name -> if (name != null) index.putIfAbsent(name, i) }

            /** The index of page [name] when it is still the page the data names. */
            fun page(name: String?): Int? {
                val i = index[name ?: return null] ?: return null
                if (bound) return i
                val n = data.sizes[name] ?: return null
                return i.takeIf { sizeOf[name] == n }
            }

            /** The index of [a] when it and [b] still match and [b] still follows it. */
            fun pair(a: String, b: String): Int? = page(a)?.takeIf { page(b) == it + 1 }

            val sizes = HashMap<Int, IntArray>()
            for (p in info.pages) {
                val key = p.key ?: continue
                val i = index[key] ?: continue
                if (p.size >= 0 && p.size == sizeOf[key] && p.width in 1..MAX_SIDE && p.height in 1..MAX_SIDE) sizes.putIfAbsent(i, intArrayOf(p.width, p.height))
            }
            val seams = HashMap<Int, Pair<SpreadSeams.Verdict, SpreadSeams.Verdict>>()
            for (s in data.seams) pair(s.a, s.b)?.let { seams.putIfAbsent(it, s.ltr to s.rtl) }
            return EmbeddedSeed(
                bound = bound,
                direction = data.direction,
                cover = page(data.cover),
                firstAlone = data.firstAlone.takeIf { bound },
                alone = data.alone.mapNotNullTo(HashSet()) { page(it) },
                paired = data.pairs.mapNotNullTo(HashSet()) { (a, b) -> pair(a, b) },
                seams = seams,
                sizes = sizes
            )
        }
    }
}
