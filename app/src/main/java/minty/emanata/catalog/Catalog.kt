package minty.emanata.catalog

import minty.emanata.net.RemoteException
import minty.emanata.net.WebClient
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.Closeable
import java.io.IOException

/** Why a book is listed but cannot be read here. */
enum class Closed {
    /** The library lends it to signed-in members only. */
    LENDING,

    /** Its files are not public. */
    PRIVATE
}

/** How a catalog serves a book's pages apart from its file; addresses are absolute. */
sealed interface BookPages {
    /** How many there are; -1 when not told. */
    val count: Int

    /** All in one ZIP of [size] bytes (-1: not told) at [url]. */
    data class Zip(val url: String, val size: Long, override val count: Int) : BookPages

    /** One by one, as images named [ext]: [template] with its page number, from 0, and width filled in. */
    data class Each(val template: String, val ext: String, override val count: Int) : BookPages {
        /** The address of page [index], at its full size. */
        fun address(index: Int): String = template.replace("{pageNumber}", index.toString()).replace("{maxWidth}", FULL_WIDTH.toString())
    }

    /** One by one, as images named [ext] at [addresses], in order. */
    data class Listed(val addresses: List<String>, val ext: String) : BookPages {
        override val count: Int get() = addresses.size
    }

    /** One by one, as the Readium manifest at [url] lists them, read as the book opens. */
    data class Manifest(val url: String, override val count: Int) : BookPages

    companion object {
        /** The width asked for where a server scales pages: wider than any page. */
        const val FULL_WIDTH = 8192
    }
}

/**
 * One book as its catalog tells of it: [name], its file name, unique in its folder, whose
 * ending says what the file is; [identity], what the catalog calls it, whatever its address.
 * [original] is the file's address; its size is [size] once sure (-1 before), [about] as only
 * listed. [closed] says why it cannot be read. [fileId] is its file's Book ID, in hex, where a
 * copy of it told.
 */
data class CatalogBook(
    val name: String,
    val title: String,
    val identity: String,
    val original: String? = null,
    val size: Long = -1,
    val about: Long = -1,
    val modified: Long = 0,
    val pages: BookPages? = null,
    val cover: String? = null,
    val closed: Closed? = null,
    val fileId: String? = null
) {
    /** True when its file can be had. */
    val downloadable: Boolean get() = original != null && closed == null
}

/** What follows a book when it ends. */
enum class Follows {
    /** Nothing: its folder holds unrelated books (search results, new books). */
    NOTHING,

    /** The next by name. */
    BY_NAME,

    /** The next as listed. */
    AS_LISTED
}

/**
 * Books listed together, shown as folder [key] (a name for paths) of the catalog, called [title].
 * Unless [whole], its list goes on: these are some of its books. With [alone] a single one is the
 * place itself. [ref] is where it is listed, for a catalog whose keys do not tell
 * ([Catalog.refOf]), and [next] where its list goes on after the last of [books], null when that
 * is not known; neither holds a key of the catalog's address ([Veil]). [past] are books listed
 * there before, those gone last first: they keep their names, and may still be read. With [forgot]
 * there were more than are kept.
 */
data class CatalogFolder(
    val key: String,
    val title: String,
    val books: List<CatalogBook>,
    val follows: Follows,
    val whole: Boolean = true,
    val alone: Boolean = false,
    val ref: String? = null,
    val next: String? = null,
    val past: List<CatalogBook> = emptyList(),
    val forgot: Boolean = false
)

/** One item of a list. */
sealed interface CatalogEntry {
    val title: String

    /** The address of its cover; null without one. */
    val cover: String?

    /**
     * Somewhere to go on browsing, at [ref]; [detail] tells more of it, [items] how many it holds
     * (-1: not told). An [item] is an entry of books, mostly of one.
     */
    data class Place(
        val ref: String, override val title: String, override val cover: String? = null, val detail: String? = null, val items: Long = -1,
        val item: Boolean = false
    ) : CatalogEntry

    /** What the entries after it are, down to the next one; where it has a [ref], the list of them all. */
    data class Heading(override val title: String, val ref: String? = null) : CatalogEntry {
        override val cover: String? get() = null
    }

    /** A [book] of folder [folder]. */
    data class Book(val folder: String, val book: CatalogBook) : CatalogEntry {
        override val title: String get() = book.title
        override val cover: String? get() = book.cover
    }
}

/** Another order or part of a list, at [ref]: [title], of those in [group]; [active] when it is the one shown. [items] it holds (-1: not told). */
data class Facet(val group: String, val title: String, val ref: String, val active: Boolean, val items: Long = -1)

/**
 * One page of a list: [next] tells where it goes on, null at its end; [total] how many items
 * it has in all, -1 when not told. With [cut] there are more than the catalog lists. [folder]
 * holds its books, when it has any. [ref] is where the list goes on when that is not the ref
 * asked for. [facets] are its other orders and parts. With [leftOut] the page has items the app can't read, not among [entries].
 */
data class FeedPage(
    val title: String?,
    val entries: List<CatalogEntry>,
    val next: String? = null,
    val total: Long = -1,
    val cut: Boolean = false,
    val folder: CatalogFolder? = null,
    val ref: String? = null,
    val facets: List<Facet> = emptyList(),
    val leftOut: Boolean = false
)

/** A top of a catalog: where browsing and searching start, at [ref]. */
data class CatalogRoot(val ref: String, val kind: Kind) {
    enum class Kind { COMICS, ALL_TEXTS, WHOLE }
}

/**
 * An online catalog: lists of places and books, asked over [web]. Places are named by refs only
 * the catalog reads. All calls but [roots], [search], [keyOf], [refOf] and [linkOf] block on the network,
 * throwing what [WebClient] does, or an IOException for an answer that cannot be read.
 */
interface Catalog : Closeable {
    val web: WebClient

    /** Its tops, the first one shown first. */
    val roots: List<CatalogRoot>

    /** The list at [ref], from [next] on when given. */
    fun page(ref: String, next: String? = null): FeedPage

    /** The ref of what [text] finds below [root]; null when it cannot be searched. */
    fun search(root: CatalogRoot, text: String): String?

    /** The key of the folder the books at [ref] are kept as; null when not known without asking. */
    fun keyOf(ref: String): String?

    /**
     * The ref listing folder [key]; null when its key does not tell. A key that tells is that of the
     * place its books lie in: one not listed there is gone. Any other is that of a mere list of
     * books, and one it no longer names may still be there.
     */
    fun refOf(key: String): String?

    /** Folder [key], asked for anew; null when nothing is there, or its key does not tell where. */
    fun folder(key: String): CatalogFolder? = refOf(key)?.let { ref ->
        try {
            page(ref).folder
        } catch (e: RemoteException) {
            if (e.reason != RemoteException.Reason.MISSING) throw e
            null
        }
    }

    /** The bytes of the cover at [address]; null where the catalog has none. Blocks on the network. */
    fun cover(address: String): ByteArray? = web.bytes(address.toHttpUrlOrNull() ?: throw IOException("Not a web address"), CatalogThumbs.MAX_BYTES)

    /** The pages the manifest at [address] lists; null when they are none the app reads. Blocks on the network. */
    fun pagesAt(address: String): BookPages.Listed? = null

    /**
     * Which of the pages [book] of folder [folder] is read from online its file leaves out, by place;
     * null when that is not known. [filePages] counts the file's own. Blocks on the network.
     */
    fun leftOut(folder: String, book: CatalogBook, filePages: () -> Int): Set<Int>? = emptySet()

    /** A public address of [entry] to share or open in a browser; null when it has none. */
    fun linkOf(entry: CatalogEntry): String? = null

    override fun close() = web.close()
}
