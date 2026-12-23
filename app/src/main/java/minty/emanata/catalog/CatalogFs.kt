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

    /**
     * The list at [ref], from [next] on when given; its books are kept, with those of its other
     * pages. A book keeps the name it was first listed with, whatever its title becomes; one
     * whose name another book has gets one of its own ([apart]).
     */
    fun page(ref: String, next: String? = null): FeedPage {
        val page = catalog.page(ref, next)
        val folder = page.folder ?: return page
        val kept = store.get(folder.key)?.books.orEmpty()
        val books = named(folder.books, kept)
        val all = if (folder.whole) books else {
            val now = books.associateBy { it.identity }
            val others = kept.filter { it.identity !in now }
            // Its first page leads; what comes after is as it was listed before, until it is again.
            if (next == null) books + others else kept.map { now[it.identity] ?: it } + kept.mapTo(HashSet()) { it.identity }.let { known -> books.filter { it.identity !in known } }
        }
        store.put(folder.copy(books = all))
        val byIdentity = books.associateBy { it.identity }
        return page.copy(
            folder = folder.copy(books = books),
            entries = page.entries.map { e -> if (e is CatalogEntry.Book) e.copy(book = byIdentity[e.book.identity] ?: e.book) else e }
        )
    }

    /** [books] under the names [kept] has them, new ones under names of their own. */
    private fun named(books: List<CatalogBook>, kept: List<CatalogBook>): List<CatalogBook> {
        val names = kept.associate { it.identity to it.name }
        val taken = kept.associateTo(HashMap()) { it.name to it.identity }
        return books.map { book ->
            val before = names[book.identity]?.takeIf { it.substringAfterLast('.') == book.name.substringAfterLast('.') }
            val name = before ?: book.name.takeIf { taken.getOrDefault(it, book.identity) == book.identity } ?: apart(book)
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

    private fun bookOf(path: String): CatalogBook? = path.split('/').takeIf { it.size == 2 }?.let { (key, name) -> folderOf(key)?.books?.firstOrNull { it.name == name } }

    private fun keptBook(path: String): CatalogBook? = path.split('/').takeIf { it.size == 2 }?.let { (key, name) -> store.get(key)?.books?.firstOrNull { it.name == name } }

    private fun statOf(book: CatalogBook) = RemoteStat(book.name, false, book.size, book.modified, 0, about = book.about)

    override fun list(path: String): List<RemoteStat> {
        if (path.isEmpty()) return emptyList()
        return folderOf(path)?.books?.map(::statOf) ?: throw missing(path)
    }

    override fun stat(path: String): RemoteStat? =
        if ('/' in path) bookOf(path)?.let(::statOf) else folderOf(path)?.let { RemoteStat(path, true, 0, 0, 0) }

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
        val file = file(book.original ?: throw missing(path), path, book.size)
        file.ranged?.let { honored -> if (catalog.web.isHome(file.landed)) rangesAtHome = honored else ranges[path] = honored }
        store.sized(path.substringBefore('/'), book.name, file.length)
        return file
    }

    override fun seekable(path: String): Boolean {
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

    override fun pageCount(path: String): Int = keptBook(path)?.pages?.count ?: -1

    override fun identity(path: String): String? = keptBook(path)?.takeIf { it.pages != null }?.let { book ->
        book.fileId?.let { "id:$it" } ?: listOf(catalog.web.site.host, catalog.web.site.port, book.identity, book.pages!!.count).joinToString("\n")
    }

    override fun copied(path: String, id: BookId) = store.copied(path.substringBefore('/'), path.substringAfter('/'), id)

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
        val book = bookOf(path) ?: throw missing(path)
        if (book.closed != null) throw RemoteException(RemoteException.Reason.DENIED, "Closed: ${book.closed}")
        return book
    }

    /** The file at [address], [listed] bytes long when its server does not say (-1: not known, so it fails). */
    private fun file(address: String, path: String, listed: Long): HttpFile {
        val file = HttpFile(catalog.web, addressOf(address), path, keepsAddress = true, start = landed[address] ?: addressOf(address)) {
            listed.takeIf { it >= 0 } ?: throw LengthUnknown(path)
        }
        if (landed.size >= MAX_LANDED) landed.clear()
        landed[address] = file.landed
        return file
    }

    private fun addressOf(text: String): HttpUrl = text.toHttpUrlOrNull() ?: throw IOException("Not a web address")

    private fun missing(path: String) = RemoteException(RemoteException.Reason.MISSING, path)

    /** Catalogs tell nothing of their space. */
    override fun space(): Pair<Long, Long>? = null

    override fun close() {
        opened.getAndSet(null)?.second?.close()
        catalog.close()
    }

    companion object {
        private const val MAX_LANDED = 256
        private const val APART_CHARS = 8

        /** How long a file opened by [seekable] is kept for its reader: 30 s. */
        private const val OPENED_NS = 30_000_000_000L
    }
}
