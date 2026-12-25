package minty.emanata.catalog

import minty.emanata.data.BookId
import minty.emanata.net.HttpFile
import minty.emanata.net.LengthUnknown
import minty.emanata.net.RemoteException
import minty.emanata.net.RemoteFs
import minty.emanata.net.RemoteInput
import minty.emanata.net.RemotePages
import minty.emanata.net.RemoteStat
import minty.emanata.reader.BitmapUtils
import minty.emanata.util.Hashes
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * An online [catalog] as a share, read only: its folders hold the books listed there, as
 * `folder/book`. What a folder holds comes from the [store], with no request once kept; one not
 * kept is asked for when its key tells where. The top lists nothing: it is browsed page by page
 * ([page]), not as a folder.
 *
 * A list that names a book no more does not say it is gone: it is known on by its path, whose name
 * no other book gets. One of a list not kept is [RemoteException.Reason.UNLISTED], not missing. Only
 * where a folder's key tells where its books lie ([Catalog.refOf]) is one not listed there gone.
 *
 * A book's file is read by Range at the address its redirects ended at. Whether the catalog's
 * own server honors Range holds for all its books, another server's answer for the one book.
 */
class CatalogFs(val catalog: Catalog, private val store: CatalogStore) : RemoteFs {
    /** Where each file asked for was found last, by its address. */
    private val landed = ConcurrentHashMap<String, HttpUrl>()

    /** Whether Range is honored: by the catalog's own server, and for books elsewhere by path. */
    @Volatile
    private var rangesAtHome: Boolean? = null
    private val ranges = ConcurrentHashMap<String, Boolean>()

    /** The books with pages apart whose file was refused, and when: not asked for again just to find out ([seekable]) for [REFUSED_NS]. */
    private val refusals = ConcurrentHashMap<String, Pair<RemoteException, Long>>()

    /** Where the page of each folder's list read last goes on, and the last book kept up to there: the page read from there comes right after it. */
    private val readTo = ConcurrentHashMap<String, Pair<String, String?>>()

    /** Counts the lists kept: what was told of books before may be out of date. */
    @Volatile
    var relisted = 0
        private set

    /**
     * The list at [ref], from [next] on when given; its books are kept, with those of its other
     * pages. A book keeps the name it was first listed with, whatever its title becomes; one
     * whose name another book has gets one of its own ([apart]).
     */
    fun page(ref: String, next: String? = null): FeedPage {
        val page = catalog.page(ref, next)
        val folder = page.folder ?: return page.also {
            // A later page without books: the list goes on after it all the same.
            if (next != null) synchronized(store) { kept(ref)?.takeIf { it.next == next || readTo[it.key]?.first == next }?.let { keep(it.copy(books = emptyList(), whole = false), page.next, next) } }
        }
        val books = synchronized(store) { keep(folder, page.next, next) }
        val byIdentity = books.associateBy { it.identity }
        return page.copy(
            folder = folder.copy(books = books),
            entries = page.entries.map { e -> if (e is CatalogEntry.Book) e.copy(book = byIdentity[e.book.identity] ?: e.book) else e }
        )
    }

    /**
     * Keeps [folder], the page of its list read from [from] on (null: the first), with what is kept
     * of the others; [goesOn] is where the list goes on after it. Its books under their names.
     *
     * The page takes the place it has in the list: the books kept before it stay before it, and
     * those after it, down to the last one it names itself, are no longer listed there. Those further
     * on stay as they were listed before, until they are again.
     */
    private fun keep(folder: CatalogFolder, goesOn: String?, from: String?): List<CatalogBook> {
        val kept = store.get(folder.key)
        val listed = kept?.books.orEmpty()
        val known = listed + kept?.past.orEmpty()
        // A new book may not get the name of one forgotten.
        val books = named(folder.books, known, plain = kept?.forgot != true)
        val now = books.associateBy { it.identity }
        val places = HashMap<String, Int>()
        listed.forEachIndexed { i, book -> places[book.identity] = i }
        val read = readTo[folder.key]?.takeIf { it.first == from }
        val start = when {
            from == null || read != null && read.second == null -> 0
            read != null -> places[read.second]?.plus(1) ?: listed.size
            kept?.next == from -> listed.size
            else -> books.mapNotNull { places[it.identity] }.minOrNull() ?: listed.size
        }
        val end = if (goesOn == null) listed.size else books.asReversed().firstNotNullOfOrNull { b -> places[b.identity]?.takeIf { it >= start } }?.plus(1) ?: start
        val before = listed.take(start).filter { it.identity !in now }
        val after = listed.drop(end).filter { it.identity !in now }
        val all = before + books + after
        val next = if (after.isEmpty() || kept?.whole == true) goesOn else kept?.next
        if (readTo.size >= MAX_LANDED) readTo.clear()
        if (goesOn == null) readTo -= folder.key else readTo[folder.key] = goesOn to (before + books).lastOrNull()?.identity
        val past = if (catalog.refOf(folder.key) != null) emptyList() else all.mapTo(HashSet()) { it.identity }.let { still -> known.filter { it.identity !in still } }
        store.put(folder.copy(books = all, next = next, past = past, forgot = kept?.forgot == true))
        relisted++
        return books
    }

    /** [books] under the names [kept] has them, new ones under names of their own: made ones ([apart]) unless [plain] ones do. */
    private fun named(books: List<CatalogBook>, kept: List<CatalogBook>, plain: Boolean): List<CatalogBook> {
        val names = kept.associate { it.identity to it.name }
        val taken = kept.associateTo(HashMap()) { it.name to it.identity }
        return books.map { book ->
            val before = names[book.identity]?.takeIf { it.substringAfterLast('.') == book.name.substringAfterLast('.') }
            val name = before ?: book.name.takeIf { plain && taken.getOrDefault(it, book.identity) == book.identity } ?: apart(book)
            taken[name] = book.identity
            if (name == book.name) book else book.copy(name = name)
        }
    }

    /** A name for [book] no other book has: its own with a few letters made from its identity. */
    private fun apart(book: CatalogBook): String =
        book.name.substringBeforeLast('.') + " (" + Hashes.sha256Hex(book.identity).take(APART_CHARS) + ")." + book.name.substringAfterLast('.')

    /** The folder of the books at [ref] as kept; null when it is not. Asks nothing. */
    fun kept(ref: String): CatalogFolder? = catalog.keyOf(ref)?.let(store::get)

    /** Folder [key] as kept; null when it is not. Asks nothing. */
    fun keptFolder(key: String): CatalogFolder? = store.get(key)

    private fun folderOf(key: String): CatalogFolder? = store.get(key) ?: catalog.folder(key)?.also(store::put)

    private fun bookOf(path: String): CatalogBook? = bookOf(path, ::folderOf)

    private fun keptBook(path: String): CatalogBook? = bookOf(path, store::get)

    private fun bookOf(path: String, folder: (String) -> CatalogFolder?): CatalogBook? = path.split('/').takeIf { it.size == 2 }?.let { (key, name) ->
        folder(key)?.let { f -> f.books.firstOrNull { it.name == name } ?: f.past.firstOrNull { it.name == name } }
    }

    private fun statOf(book: CatalogBook) = RemoteStat(book.name, false, book.size, book.modified, 0, about = book.about)

    override fun list(path: String): List<RemoteStat> {
        if (path.isEmpty()) return emptyList()
        return folderOf(path)?.books?.map(::statOf) ?: throw unknown(path)
    }

    override fun stat(path: String): RemoteStat? =
        (if ('/' in path) bookOf(path)?.let(::statOf) else folderOf(path)?.let { RemoteStat(path, true, 0, 0, 0) })
            ?: unknown(path).let { if (it.reason == RemoteException.Reason.MISSING) null else throw it }

    /** The file [seekable] opened last to find out, with its path and when: what opens it next goes on with it. */
    private val opened = AtomicReference<Triple<String, HttpFile, Long>?>()

    override fun open(path: String): RemoteInput {
        opened.getAndSet(null)?.let { (was, file, at) ->
            if (was == path && System.nanoTime() - at < OPENED_NS) return file
            file.close()
        }
        return openNow(path)
    }

    private fun openNow(path: String): HttpFile {
        val book = readable(path)
        val file = try {
            file(book.original ?: throw missing(path), path, book.size, toEnd = true)
        } catch (e: LengthUnknown) {
            store.sized(path.substringBefore('/'), book.name, -1)
            throw e
        } catch (e: RemoteException) {
            if (book.pages != null && !e.lasting && (e.reason == RemoteException.Reason.DENIED || e.reason == RemoteException.Reason.MISSING)) {
                if (refusals.size >= MAX_LANDED) refusals.clear()
                refusals[path] = e to System.nanoTime()
            }
            throw e
        }
        refusals -= path
        file.ranged?.let { honored -> if (catalog.web.isHome(file.landed)) rangesAtHome = honored else ranges[path] = honored }
        store.sized(path.substringBefore('/'), book.name, file.length)
        return file
    }

    override fun seekable(path: String): Boolean {
        refusals[path]?.let { (e, at) -> if (System.nanoTime() - at < REFUSED_NS) throw RemoteException(e.reason, e.message, e) else refusals -= path }
        if (keptBook(path)?.let { it.original == null && it.closed == null } == true) return false
        fun known() = ranges[path] ?: rangesAtHome
        known()?.let { return it }
        val file = try {
            openNow(path)
        } catch (e: LengthUnknown) {
            // Sent whole, without a word of its length, though part of it was asked for.
            val home = readable(path).original?.let(::addressOf)?.let { catalog.web.isHome(catalog.web.atHome(it)) } == true
            if (home) rangesAtHome = false else ranges[path] = false
            return false
        }
        if (file.ranged == false) file.close() else opened.getAndSet(Triple(path, file, System.nanoTime()))?.second?.close()
        return known() ?: true
    }

    override fun stream(path: String): InputStream = catalog.web.stream(addressOf(readable(path).original ?: throw missing(path)))

    override fun pages(path: String): RemotePages? {
        val book = readable(path)
        return when (val p = book.pages) {
            is BookPages.Zip -> RemotePages.Zip(file(p.url, path, p.size))
            is BookPages.Each -> each(p.count, p.ext, p::address)
            is BookPages.Listed -> each(p.count, p.ext, p.addresses::get)
            is BookPages.Manifest -> catalog.pagesAt(p.url)?.let { each(it.count, it.ext, it.addresses::get) }
            null -> null
        }
    }

    private fun each(count: Int, ext: String, address: (Int) -> String) = RemotePages.Each(count, ext) { i -> catalog.web.bytes(addressOf(address(i)), BitmapUtils.MAX_ENTRY_BYTES) }

    override fun hasPages(path: String): Boolean = keptBook(path)?.pages != null

    override fun hasFile(path: String): Boolean = keptBook(path)?.let { it.original == null } != true

    override fun pageCount(path: String): Int = keptBook(path)?.pages?.count ?: -1

    /** Which of the pages the book at [path] is read from its file, of [filePages] pages, leaves out ([Catalog.leftOut]). */
    fun leftOut(path: String, filePages: () -> Int): Set<Int>? = keptBook(path)?.let { catalog.leftOut(path.substringBefore('/'), it, filePages) }

    override fun identity(path: String): String? = keptBook(path)?.takeIf { it.pages != null }?.let { book ->
        book.fileId?.let { "id:$it" } ?: listOf(catalog.web.site.host, catalog.web.site.port, book.identity, book.pages!!.count).joinToString("\n")
    }

    override fun copied(path: String, id: BookId) = store.copied(path.substringBefore('/'), path.substringAfter('/'), id)

    override fun listOn(path: String) {
        val (key, name) = path.split('/').takeIf { it.size == 2 } ?: return
        repeat(MAX_LISTED_ON) {
            val folder = store.get(key) ?: return
            if (folder.follows != Follows.AS_LISTED || folder.books.lastOrNull { it.closed == null }?.name != name) return
            val next = folder.next ?: return
            page(folder.ref ?: return, next)
            if (store.get(key)?.next == next) return
        }
    }

    override fun siblings(path: String): List<String>? {
        val key = path.substringBefore('/')
        val folder = store.get(key) ?: return null
        return when (folder.follows) {
            Follows.NOTHING -> listOf(path)
            Follows.BY_NAME -> null
            Follows.AS_LISTED -> folder.books.filter { it.closed == null }.map { "$key/${it.name}" }
        }
    }

    /** The book at [path], when it may be read. */
    private fun readable(path: String): CatalogBook {
        val book = bookOf(path) ?: throw unknown(path)
        if (book.closed != null) throw RemoteException(RemoteException.Reason.DENIED, "Closed: ${book.closed}")
        return book
    }

    /**
     * The file at [address], [listed] bytes long when its server does not say (-1: not known, so it fails). One sent whole
     * without its length fails too when it can be read [toEnd] ([stream]): it may have changed since it was listed.
     */
    private fun file(address: String, path: String, listed: Long, toEnd: Boolean = false): HttpFile {
        val file = HttpFile(catalog.web, addressOf(address), path, keepsAddress = true, start = landed[address] ?: addressOf(address)) { whole ->
            listed.takeIf { it >= 0 && !(whole && toEnd) } ?: throw LengthUnknown(path)
        }
        if (landed.size >= MAX_LANDED) landed.clear()
        landed[address] = file.landed
        return file
    }

    private fun addressOf(text: String): HttpUrl = text.toHttpUrlOrNull() ?: throw IOException("Not a web address")

    private fun missing(path: String) = RemoteException(RemoteException.Reason.MISSING, path)

    /** What a [path] not known is: missing where its folder's list tells, else only of a list not kept. */
    private fun unknown(path: String) =
        if (catalog.refOf(path.substringBefore('/')) != null) missing(path) else RemoteException(RemoteException.Reason.UNLISTED, path)

    override fun retry() = refusals.clear()

    /** Catalogs tell nothing of their space. */
    override fun space(): Pair<Long, Long>? = null

    override fun close() {
        opened.getAndSet(null)?.second?.close()
        catalog.close()
    }

    companion object {
        private const val MAX_LANDED = 256
        private const val APART_CHARS = 8

        /** The most pages of a list asked for at once to find what follows a book ([listOn]). */
        private const val MAX_LISTED_ON = 5

        /** How long a book's file refused counts as refused: 1 min. */
        private const val REFUSED_NS = 60_000_000_000L

        /** How long a file opened by [seekable] is kept for its reader: 30 s. */
        private const val OPENED_NS = 30_000_000_000L
    }
}
