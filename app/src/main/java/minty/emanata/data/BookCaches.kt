package minty.emanata.data

import android.content.Context
import minty.emanata.ai.ProcessedStore
import minty.emanata.catalog.CatalogThumbs
import minty.emanata.compact.Compactor
import minty.emanata.compact.NewPages
import minty.emanata.compact.UpscaledPages
import minty.emanata.net.FileEnds
import minty.emanata.net.Listings
import minty.emanata.net.RemoteCache
import minty.emanata.net.Remotes
import minty.emanata.net.SiteIcons
import minty.emanata.reader.HiddenPages
import minty.emanata.reader.NestedArchives
import minty.emanata.reader.PageSeams
import minty.emanata.reader.PageSizes
import minty.emanata.reader.PageSource
import minty.emanata.reader.PreviewStore
import minty.emanata.reader.StoredPages
import minty.emanata.util.CacheFiles
import java.io.File

/**
 * What the app keeps that it can make again ("Clear cache"): covers, page previews, pages
 * processed by AI, page sizes, seams and pages seen, book facts, the Book ID index, network copies, share
 * listings, online catalogs' covers, copies of nested archives, finished pages of books being upscaled, work files of conversions the app was stopped in, what the similar-books search read of books and search sites' icons. Library data (favorites, read marks, history,
 * bookmarks, hidden pages, books' own settings) is never part of it, nor is where the index
 * found the books it is kept for: deleting one copy of such a book asks for the others.
 */
object BookCaches {
    /** Databases of what can be read again from the books, each with its journal. */
    private val DATABASES = listOf("book_facts.db", "book_ids.db")

    private fun dirs(app: Context, cacheDir: File = app.cacheDir): List<File> = listOf(
        Thumbs.dirIn(cacheDir),
        PreviewStore.dirIn(cacheDir),
        ProcessedStore.dirIn(cacheDir),
        PageSizes.dirIn(cacheDir),
        PageSeams.dirIn(cacheDir),
        RemoteCache.dirIn(cacheDir),
        RemoteCache.pagesIn(cacheDir),
        Listings.dirIn(cacheDir),
        CatalogThumbs.dirIn(cacheDir),
        NestedArchives.dirIn(cacheDir),
        UpscaledPages.dirIn(app),
        SiteIcons.dirIn(app.filesDir)
    )

    /** The bytes the cache takes on disk. Blocking: walks every folder of it. */
    fun bytes(context: Context): Long {
        val app = context.applicationContext
        val files = DATABASES.flatMap { db -> listOf(db, "$db-journal", "$db-wal").map { app.getDatabasePath(it) } }
        val loose = files + SimilarStore.fileIn(app.cacheDir)
        return dirs(app).sumOf { CacheFiles.bytesUnder(it) } + loose.filter { it.isFile }.sumOf { CacheFiles.onDisk(it) } + Compactor.leftBytes(app)
    }

    /**
     * Deletes everything cached; copies in use now (an open book's network copy or nested
     * archives, a running job's upscaled pages and work files) stay until let go. Each is made again when next needed. Blocking.
     */
    fun clear(context: Context) {
        val app = context.applicationContext
        val cacheDir = app.cacheDir
        Thumbs.clear(app)
        PreviewStore.clear(PreviewStore.dirIn(cacheDir))
        ProcessedStore.clear(ProcessedStore.dirIn(cacheDir))
        PageSizes.dirIn(cacheDir).deleteRecursively()
        PageSeams.dirIn(cacheDir).deleteRecursively()
        BookFactsCache(app).clear()
        BookIds.init(app)
        BookIds.clear(keep = Library(app).seenAt().keys)
        FileEnds.clear()
        RemoteCache.trim(RemoteCache.dirIn(cacheDir), maxBytes = 0)
        Remotes.clearListings()
        Listings.dirIn(cacheDir).deleteRecursively()
        CatalogThumbs.dirIn(cacheDir).deleteRecursively()
        NestedArchives.trim(NestedArchives.dirIn(cacheDir), maxBytes = 0)
        UpscaledPages.clear(UpscaledPages.dirIn(app))
        Compactor.clearLeft(app)
        SimilarStore.of(cacheDir).clear()
        SiteIcons.dirIn(app.filesDir).deleteRecursively()
    }

    /**
     * After the app deleted [path], a file or folder: forgets what [library] keeps there
     * ([Library.removePathsUnder]), and what is cached for the books there ([forget]),
     * unless a copy elsewhere keeps them, and for the folders above, one of several changes by one operation
     * through its [covers]. Book [again], put there in its place, keeps its own
     * where it was there before. Blocking.
     */
    fun deleted(context: Context, library: Library, path: String, again: BookId? = null, covers: CoversAbove = CoversAbove(context)) {
        val known = BookIds.knownUnder(path)
        val books = known - BookIds.elsewhere(known, path).keys - setOfNotNull(again)
        library.removePathsUnder(path, again)
        forget(context, books)
        covers.changed(path)
    }

    /**
     * After share [id] was removed: forgets what is cached of it, thumbnails too, and of the books
     * found on it, unless a copy elsewhere keeps them ([BookIds.elsewhere]); what an open book
     * uses stays until trimmed. What [library] keeps stays. [UpscaledPages] has none of its pages: books on
     * shares are never upscaled. Blocking.
     */
    fun shareRemoved(context: Context, library: Library, id: String) {
        val app = context.applicationContext
        val root = Remotes.rootOf(id)
        val known = BookIds.knownUnder(root) + library.seenUnder(root)
        val books = known - BookIds.elsewhere(known, root).keys
        BookIds.removed(root)
        FileEnds.forget(root)
        forget(app, books, id)
        Thumbs.forget(app, books, id)
        CacheFiles.forget(CatalogThumbs.dirIn(app.cacheDir)) { CacheFiles.ofShare(it, id) }
    }

    /**
     * The pages of a book found byte-identical in its rebuilt file: book pages [pages]
     * (ascending), the pages named as the reader lists them in the book ([oldNames]) and in
     * the new file ([newNames]).
     */
    class SamePages(val pages: IntArray, val oldNames: List<String>, val newNames: List<String>)

    /**
     * Hands what is cached for the pages of book [old] that [same] finds byte-identical in its
     * rebuilt file, book [new], to that file, book page `i` as new page [moves]`[i]`: their
     * sizes, seams, pages seen and previews; the book's facts too when every page is
     * identical, in the same order. With [move] [old] keeps none of what was handed over,
     * else all. Blocking.
     */
    fun carry(context: Context, old: BookId, new: BookId, moves: IntArray, same: SamePages, move: Boolean) {
        val app = context.applicationContext
        val cacheDir = app.cacheDir
        val count = same.oldNames.size
        if (moves.size != count) return
        val map = IntArray(count) { -1 }
        for (i in same.pages) if (i in map.indices && moves[i] in same.newNames.indices) map[i] = moves[i]
        val from = keyOf(old)
        val to = keyOf(new)
        PageSizes(PageSizes.dirIn(cacheDir)).carry(from, same.oldNames, to, same.newNames, map, move)
        PageSeams(PageSeams.dirIn(cacheDir)).carry(from, same.oldNames, to, same.newNames, map, move)
        PreviewStore.carry(PreviewStore.dirIn(cacheDir), from, same.oldNames, to, same.newNames, map, move)
        if (count == same.newNames.size && map.indices.all { map[it] == it }) BookFactsCache(app).carry(old, new, move)
    }

    /**
     * Gives book [new], whose pages show what those of book [old] ([oldNames]) did in other
     * formats or sizes, page `i` as page [moves]`[i]` of [newNames], what still holds of them: the seams
     * and the pages seen; with [facts] the book's facts too, when no page was left out. [old] keeps it all. Blocking.
     */
    fun carryPictures(context: Context, old: BookId, oldNames: List<String>, new: BookId, newNames: List<String>, moves: IntArray, facts: Boolean) {
        val app = context.applicationContext
        if (moves.size != oldNames.size) return
        PageSeams(PageSeams.dirIn(app.cacheDir)).carry(keyOf(old), oldNames, keyOf(new), newNames, moves, move = false)
        if (facts && moves.size == newNames.size && moves.indices.all { moves[it] == it }) BookFactsCache(app).carry(old, new, move = false)
    }

    /**
     * Keeps for book [id] what is known of its [pages] from making them: their sizes and seams,
     * those across the pages [hidden] in it (its scanner tags too with [tags]) as well, so that a
     * reader need not read the pages for them. A size kept already stays. Blocking.
     */
    fun keep(context: Context, id: BookId, pages: NewPages, hidden: Set<Int>, tags: Boolean) {
        val cacheDir = context.applicationContext.cacheDir
        fun stored(source: PageSource) = StoredPages(PageSizes(PageSizes.dirIn(cacheDir)), PageSeams(PageSeams.dirIn(cacheDir)), keyOf(id), source)
        val all = stored(pages)
        val sizes = all.readSizes()
        for ((i, size) in pages.sizes.withIndex()) if (sizes[i] == null) sizes[i] = size
        all.writeSizes(sizes)
        val seams = all.readSeams()
        val ltr = pages.seams.of(rightToLeft = false)
        val rtl = pages.seams.of(rightToLeft = true)
        for (i in ltr.indices) seams.set(i, ltr[i] ?: continue, rtl[i] ?: continue)
        if (seams.anyChecked) all.writeSeams(seams)
        val shown = HiddenPages.wrap(pages, hidden, tags)
        if (shown === pages) return
        val across = stored(shown)
        val found = across.readSeams()
        NewPages.seamsOf(shown, found)
        if (found.anyChecked) across.writeSeams(found)
    }

    /** The cache key of book [id]'s contents, as [BookIds.keyOf] makes it. */
    private fun keyOf(id: BookId) = "id:${id.hex}"

    /**
     * Deletes what is cached for book [id] alone, as when it is deleted: its facts, network
     * copy, page sizes, seams, previews, pages processed by AI, nested archives and what the
     * similar-books search read of it. Blocking.
     */
    fun forget(context: Context, id: BookId) = forget(context, setOf(id))

    /** [forget], for all of books [ids] together, and for what is kept by path of files on share [shareId]. */
    fun forget(context: Context, ids: Set<BookId>, shareId: String? = null) {
        if (ids.isEmpty() && shareId == null) return
        val app = context.applicationContext
        val cacheDir = app.cacheDir
        val hexes = ids.mapTo(HashSet()) { it.hex }
        val goes = { prefix: String -> prefix in hexes || shareId != null && CacheFiles.ofShare(prefix, shareId) }
        BookFactsCache(app).remove(ids)
        RemoteCache.forget(ids, cacheDir, shareId)
        PageSizes.forget(PageSizes.dirIn(cacheDir), goes)
        PageSeams.forget(PageSeams.dirIn(cacheDir), goes)
        PreviewStore.forget(PreviewStore.dirIn(cacheDir), goes)
        ProcessedStore.forget(ProcessedStore.dirIn(cacheDir), goes)
        NestedArchives.forget(NestedArchives.dirIn(cacheDir), goes)
        SimilarStore.of(cacheDir).forget(ids)
    }
}
