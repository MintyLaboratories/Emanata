package minty.emanata.reader

import minty.emanata.reader.Spreads.Cover
import minty.emanata.reader.Spreads.Mark

/**
 * What a book's ComicInfo.xml says of its pages, as [Spreads.classify] takes it: `DoublePage`
 * and the cover kinds of `Type`. Hints of other tools: above what page names and shapes tell,
 * below the reader's own choices, and taken only where the file plainly describes these pages ([of]).
 */
object PageMarks {
    /** The marks of the pages [source] shows, from its ComicInfo where that is cheap to read ([PageSource.comicInfo]); empty without any. Blocking. */
    fun read(source: PageSource): List<Mark?> {
        if (source.isVector) return emptyList()
        val info = runCatching { source.comicInfo(cheapOnly = true) }.getOrNull() ?: return emptyList()
        if (info.pages.isEmpty()) return emptyList()
        // Its pages are the book's, hidden ones included.
        val book = (source as? HidingSource)?.inner ?: source
        val marks = of(info.pages, List(book.pageCount) { runCatching { book.pageName(it) }.getOrNull().orEmpty() })
        return if (marks.isEmpty()) marks else List(source.pageCount) { marks[HiddenPages.bookIndex(source, it)] }
    }

    /**
     * The mark of each page of [names], from [pages]; empty when they say nothing of them or do
     * not fit: they must be as many, one for each index, and every `Key` the name of its page.
     *
     * A page whose size is given as portrait is no spread. Nor is one of unknown size beside
     * another marked so: they may be the halves of one. Covers count only while at most half the pages are.
     */
    fun of(pages: List<ComicInfo.Page>, names: List<String>): List<Mark?> {
        if (pages.size != names.size) return emptyList()
        val byIndex = arrayOfNulls<ComicInfo.Page>(names.size)
        for (p in pages) {
            if (p.image !in names.indices || byIndex[p.image] != null) return emptyList()
            if (p.key?.let { fits(it, names[p.image]) } == false) return emptyList()
            byIndex[p.image] = p
        }
        val covers = byIndex.map { coverOf(it!!.type) }.let { all -> if (all.count { it != null } * 2 > names.size) List(names.size) { null } else all }
        fun double(i: Int) = byIndex.getOrNull(i)?.doublePage == true
        val marks = names.indices.map { i ->
            val p = byIndex[i]!!
            val spread = p.doublePage && if (p.width > 0 && p.height > 0) p.width > p.height else !double(i - 1) && !double(i + 1)
            if (spread || covers[i] != null) Mark(covers[i], spread) else null
        }
        return if (marks.all { it == null }) emptyList() else marks
    }

    /** True when [key] names the page at [path], by its path or its file name alone. */
    private fun fits(key: String, path: String): Boolean {
        val a = key.replace('\\', '/')
        val b = path.replace('\\', '/')
        return a.equals(b, ignoreCase = true) || a.equals(b.substringAfterLast('/'), ignoreCase = true)
    }

    /** The cover [type] names among its page types, separated by spaces or commas; null for none. */
    private fun coverOf(type: String?): Cover? {
        val types = type?.split(' ', ',').orEmpty()
        return Cover.entries.firstOrNull { c -> types.any { it.equals(c.type, ignoreCase = true) } }
    }
}
