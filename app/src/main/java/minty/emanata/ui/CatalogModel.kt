package minty.emanata.ui

import android.os.Parcelable
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import minty.emanata.catalog.ArchiveLink
import minty.emanata.catalog.ArchiveOrg
import minty.emanata.catalog.Catalog
import minty.emanata.catalog.CatalogBook
import minty.emanata.catalog.CatalogEntry
import minty.emanata.catalog.CatalogFolder
import minty.emanata.catalog.CatalogRoot
import minty.emanata.catalog.CatalogStore
import minty.emanata.catalog.Facet
import minty.emanata.catalog.FeedPage
import minty.emanata.data.BookId
import minty.emanata.data.BookIds
import minty.emanata.net.Remotes
import minty.emanata.util.AppDispatchers
import org.json.JSONArray
import org.json.JSONObject

/**
 * What the catalog screen browses, outliving a rotation; after the process ended, the levels
 * come back with what was typed and are listed again. The levels lead from a top, a search or a folder opened from
 * elsewhere down to the one shown ([top]). Lists are asked for off the main thread, a level's
 * newest request alone counting; each change of what is shown counts up [changes]. A shared
 * link ([ArchiveLink]) is followed to its item, whose list then tells the book to open.
 */
class CatalogModel(private val state: SavedStateHandle) : ViewModel() {
    /** The catalog's share. */
    val share: String = state.get<String>(CatalogActivity.EXTRA_SHARE).orEmpty()

    /**
     * One list browsed: the one at [ref], or what is kept of folder [key]; called [title], null
     * until known. [root] is the top it is or searches for [query], and -1 for any other list.
     */
    class Level(val ref: String?, val key: String?, title: String?, val root: Int, val query: String?) {
        var title = title
            internal set

        /** What is listed so far; null before anything is. */
        var entries: List<CatalogEntry>? = null
            internal set
        var total = -1L
            internal set

        /** There is more than the catalog lists. */
        var cut = false
            internal set

        /** Its other orders and parts. */
        var facets: List<Facet> = emptyList()
            internal set

        /** Set when the list is the books of one folder, all of them: filtered here, where any other is searched. */
        var isFolder = false
            internal set
        var loading = false
            internal set

        /** True once its catalog listed it as last asked, or what is kept of it is all there is: until then it shows as listed or kept before. */
        internal var listed = false

        /** Why the last request for it failed; null when it did not. */
        var failure: Throwable? = null
            internal set

        /** True when the last [MAX_BARREN] pages added nothing, for what the app can't read: the list goes on only as asked ([retry]). */
        var held = false
            internal set

        /** True when the next [retry] is for the rest of the list, not for all of it. */
        internal var forRest = false

        /** True when the rest of the list could not be had. */
        val restFailed: Boolean get() = failure != null && hasMore && forRest

        /** What is typed in its search field, and where it is scrolled to. */
        var typed = ""
            internal set
        var scroll: Parcelable? = null

        internal var goesOn: String? = ref
        internal var next: String? = null
        internal var job: Job? = null

        /** The shared link that led here, until the book it names is found. */
        internal var link: ArchiveLink? = null

        val hasMore: Boolean get() = next != null

        /** What its books' names are filtered by: what is typed, in a folder. */
        val filter: String get() = if (isFolder) typed else ""

        /** The entries to show: those whose title holds [filter]. */
        val shown: List<CatalogEntry> get() = entries.orEmpty().let { all -> if (filter.isBlank()) all else all.filter { it !is CatalogEntry.Heading && it.title.contains(filter.trim(), ignoreCase = true) } }
    }

    private val levels = ArrayList<Level>()

    /** The level shown. */
    val top: Level get() = levels.last()

    /** Counts changes of what is shown. */
    val changes = MutableStateFlow(0L)

    /** A book to open: [entry], from its [copy] on the device when there is one, at that one's page [page] (-1: where it was left). */
    class Opening(val entry: CatalogEntry.Book, val page: Int, val copy: String?)

    /** What looking for an item's book to download came to ([lookFor]). */
    sealed interface Looked {
        /** The one [entry] it has. */
        class One(val entry: CatalogEntry.Book) : Looked

        /** Several, or none to be had: its list, at [place], shows them. */
        class Listed(val place: CatalogEntry.Place) : Looked

        class Failed(val error: Throwable) : Looked
    }

    /** Whether the catalog's form was opened for a refusal not mended since. */
    var asked = false

    /** What an item asked about ([lookFor]) holds, until the screen took it. */
    val looked = MutableStateFlow<Looked?>(null)

    private var looking: Job? = null

    /** True while an item is asked for its book ([lookFor]). */
    val isLooking: Boolean get() = looking?.isActive == true

    /** The book to open, until the screen took it: the only one of an item, or the one a shared link names. */
    val opening = MutableStateFlow<Opening?>(null)

    /** True while the book of a shared link is looked for ([follow]). */
    val following: Boolean get() = top.link != null && top.failure == null

    /** The catalog's tops; none when it cannot be opened at all (its address to be entered again). */
    val roots: List<CatalogRoot> = Remotes.keptIn(share) { it.catalog.roots }.orEmpty()

    init {
        val saved = state.get<String>(LEVELS)?.let { runCatching { JSONArray(it) }.getOrNull() }
        if (saved != null) for (i in 0 until saved.length()) levels += read(saved.getJSONObject(i))
        if (levels.isEmpty()) {
            val folder = state.get<String>(CatalogActivity.EXTRA_FOLDER)
            val link = state.get<Array<String>>(CatalogActivity.EXTRA_LINK)?.let(ArchiveLink::unpacked)
            levels += if (link != null) linked(link) else if (folder != null) Level(catalog { it.refOf(folder) }, folder, null, -1, null) else home(0)
        }
        save()
    }

    private fun home(i: Int) = Level(roots.getOrNull(i)?.ref, null, null, i, null)

    private fun linked(link: ArchiveLink) = Level(catalog { it.refOf(link.item) }, null, null, -1, null).also { it.link = link }

    /** Goes to the item [link] names, in place of all that is browsed, and opens the book and page it names once found. */
    fun follow(link: ArchiveLink) {
        levels.forEach { it.job?.cancel() }
        levels.clear()
        levels += linked(link)
        save()
        load(top)
    }

    /** Stops looking for the book of a shared link: its item stays listed. */
    fun stopFollowing() {
        top.link = null
        save()
        changed()
    }

    /** Asks item [place] for its only book, to be downloaded, and tells what it holds ([looked]). */
    fun lookFor(place: CatalogEntry.Place) {
        looking?.cancel()
        looking = viewModelScope.launch {
            val asked = withContext(AppDispatchers.io) { runCatching { Remotes.catalog(share) { it.page(place.ref) }.folder } }
            looking = null
            looked.value = asked.fold({ folder ->
                val book = folder?.books?.singleOrNull()?.takeIf { it.downloadable }
                if (book != null) Looked.One(CatalogEntry.Book(folder.key, book)) else Looked.Listed(place)
            }) { Looked.Failed(it) }
            changed()
        }
        changed()
    }

    /** Stops looking for what [lookFor] asks for. */
    fun stopLooking() {
        looking?.cancel()
        looking = null
        changed()
    }

    /** The path of the copy on the device of book [entry]; null when none is known. Blocking. */
    private fun copyOf(entry: CatalogEntry.Book): String? = copiesOf(listOf(entry)).values.firstOrNull()

    /**
     * The paths of the copies on the device of [books], by the books' paths; those without one are left
     * out. A book is known by its ID as last found, else as a copy of it told its catalog's record. Blocking.
     */
    fun copiesOf(books: List<CatalogEntry.Book>): Map<String, String> {
        BookIds.load()
        val told = books.mapTo(HashSet()) { it.folder }.associateWith { key ->
            Remotes.keptIn(share) { it.keptFolder(key) }?.let { f -> (f.books + f.past).associate { it.name to it.fileId } }.orEmpty()
        }
        val ids = books.mapNotNull { b -> (BookIds.last(pathOf(b)) ?: told.getValue(b.folder)[b.book.name]?.let(BookId::parse))?.let { pathOf(b) to it } }
        val copies = if (ids.isEmpty()) emptyMap() else BookIds.onDevice(ids.mapTo(HashSet()) { it.second })
        return ids.mapNotNull { (path, id) -> copies[id]?.let { path to it } }.toMap()
    }

    private fun <T> catalog(block: (Catalog) -> T?): T? = Remotes.keptIn(share) { block(it.catalog) }

    /** Lists the level shown, unless it is listed, being listed, or failed. */
    fun show() {
        val level = top
        if (!level.listed && !level.loading && level.failure == null) load(level)
    }

    /** Asks the network again for what failed, all of the list or its rest; for more of a list [Level.held]. */
    fun retry() {
        Remotes.retry(share)
        load(top, more = top.forRest && top.hasMore)
    }

    /** Lists the level shown from its start again. */
    fun refresh() {
        Remotes.retry(share)
        load(top)
    }

    /** Asks for the next page of the level shown, when it has one and nothing is under way; one that failed is left to [retry]. */
    fun more() {
        val level = top
        if (level.hasMore && !level.loading && !level.held && !level.restFailed) load(level, more = true)
    }

    /** Keeps [text] as typed in the search field of [level]. */
    fun type(level: Level, text: String) {
        if (level.typed == text) return
        level.typed = text
        save()
    }

    /** Goes to [place]. */
    fun open(place: CatalogEntry.Place) = push(Level(place.ref, null, place.title, -1, null))

    private fun push(level: Level) {
        top.job?.cancel()
        top.loading = false
        levels += level
        save()
        load(level)
    }

    /** Goes to list [ref], called as the one shown: another order or part of it. */
    fun refine(ref: String) = push(Level(ref, null, top.title, -1, null))

    /** Starts over from the first top, as after the catalog's address changed. */
    fun restart() {
        levels.forEach { it.job?.cancel() }
        levels.clear()
        levels += home(0)
        save()
        load(top)
    }

    /** Leaves the level shown for the one before; false when it is the last. */
    fun back(): Boolean {
        if (levels.size <= 1) return false
        levels.removeAt(levels.lastIndex).job?.cancel()
        save()
        changed()
        show()
        return true
    }

    /** The top whose items a search looks through: that of the level shown, else the first. */
    val searched: Int get() = levels.lastOrNull { it.root >= 0 }?.root ?: 0

    /** Searches for [text] below top [root]; false when that finds nothing to search by. A search shown is replaced. */
    fun search(text: String, root: Int = searched): Boolean {
        val within = roots.getOrNull(root) ?: return false
        val ref = catalog { it.search(within, text) } ?: return false
        if (top.query != null) levels.removeAt(levels.lastIndex).job?.cancel()
        push(Level(ref, null, text.trim(), root, text.trim()))
        return true
    }

    /** Goes to top [root], or searches it for what is searched for now. */
    fun pick(root: Int) {
        if (top.root == root) return
        val query = top.query
        levels.forEach { it.job?.cancel() }
        levels.clear()
        levels += home(root)
        save()
        if (query == null || !search(query, root)) {
            changed()
            show()
        }
    }

    /** The path of [entry] in the app. */
    fun pathOf(entry: CatalogEntry.Book): String = "${Remotes.rootOf(share)}/${entry.folder}/${entry.book.name}"

    private fun load(level: Level, more: Boolean = false) {
        level.job?.cancel()
        level.loading = true
        level.failure = null
        level.held = false
        level.forRest = more
        // Left before it is listed again, it is asked for on return.
        if (!more) level.listed = false
        changed()
        level.job = viewModelScope.launch {
            var opened = false
            if (!more && level.entries == null) {
                val kept = withContext(AppDispatchers.io) { Remotes.keptIn(share) { fs -> if (level.ref != null) fs.kept(level.ref) else level.key?.let(fs::keptFolder) } }
                if (kept != null) {
                    level.title = level.title ?: kept.title
                    level.isFolder = level.query == null && kept.whole
                    level.entries = entriesOf(kept)
                    level.total = kept.books.size.toLong()
                    opened = level.ref != null && level.key == null && openOnly(level, kept)
                    level.goesOn = level.goesOn ?: kept.ref
                    changed()
                    findLinked(level, kept, sure = false)
                }
            }
            if (level.goesOn == null) {
                // Its key does not tell where it is listed: what is kept is all there is.
                level.loading = false
                level.listed = true
                changed()
                return@launch
            }
            val asked = ask(level)
            asked.onSuccess { page ->
                level.listed = true
                val folder = page.folder
                if (!opened && level.key == null && folder != null) openOnly(level, folder)
            }.onFailure { level.failure = it }
            level.loading = false
            changed()
            asked.getOrNull()?.let { page -> findLinked(level, page.folder, sure = true) }
        }
    }

    /**
     * Adds the next page of [level], or its first unless [Level.forRest]; and while a page has
     * nothing new but what the app can't read, the one after it, up to [MAX_BARREN]. The last one asked for.
     */
    private suspend fun ask(level: Level): Result<FeedPage> {
        var barren = 0
        while (true) {
            val ref = level.goesOn!!
            val from = if (level.forRest) level.next else null
            val asked = withContext(AppDispatchers.io) { runCatching { Remotes.catalog(share) { it.page(ref, from) } } }
            val page = asked.getOrNull() ?: return asked
            if (add(level, page, more = level.forRest) || !level.hasMore) return asked
            level.forRest = true
            level.held = ++barren == MAX_BARREN
            if (level.held) return asked
            changed()
        }
    }

    /**
     * Opens the book the link [level] was opened for names among those of [folder], its item as
     * listed now when [sure], else as kept. Not found for sure, or a collection (no folder), the
     * list is all there is to show.
     */
    private suspend fun findLinked(level: Level, folder: CatalogFolder?, sure: Boolean) {
        val link = level.link ?: return
        val found = folder?.let { f -> withContext(AppDispatchers.io) { find(link, f) } }
        // Given up, or another link followed, meanwhile.
        if (level.link !== link || level !in levels) return
        val book = found?.book
        if (book == null && !sure) return
        val opened = book?.let { opened(CatalogEntry.Book(folder.key, it), found.page ?: -1) }
        if (level.link !== link || level !in levels) return
        level.link = null
        save()
        if (opened != null) opening.value = opened
        changed()
    }

    /** What [link] leads to among the books of [folder]; while the catalog can't be asked, only a book copied to the device, its page as far as told without asking. Blocking. */
    private fun find(link: ArchiveLink, folder: CatalogFolder): ArchiveOrg.Found? {
        fun copied(book: CatalogBook) = copyOf(CatalogEntry.Book(folder.key, book)) != null
        return runCatching { Remotes.catalog(share) { (it.catalog as? ArchiveOrg)?.find(link, folder, copied = ::copied) } }
            .getOrElse { catalog { (it as? ArchiveOrg)?.find(link, folder, ask = false, copied = ::copied) }?.takeIf { found -> found.book?.let(::copied) == true } }
    }

    private fun entriesOf(folder: CatalogFolder) = folder.books.map { CatalogEntry.Book(folder.key, it) }

    /** Opens the only book of [folder], the item [level] was opened for, in its place; false when it has others, or that one is closed. */
    private suspend fun openOnly(level: Level, folder: CatalogFolder): Boolean {
        val book = folder.books.singleOrNull()?.takeIf { folder.alone && it.closed == null } ?: return false
        val found = opened(CatalogEntry.Book(folder.key, book), -1)
        if (levels.size <= 1 || top !== level) return false
        // Its list goes on being refreshed, for the next time.
        levels.removeAt(levels.lastIndex)
        save()
        opening.value = found
        return true
    }

    private suspend fun opened(entry: CatalogEntry.Book, page: Int) = Opening(entry, page, withContext(AppDispatchers.io) { copyOf(entry) })

    /** Puts [page] in place of what [level] lists, or with [more] after it; false when that adds nothing. */
    private fun add(level: Level, page: FeedPage, more: Boolean): Boolean {
        val before = if (more) level.entries.orEmpty() else emptyList()
        val all = LinkedHashMap<Any, CatalogEntry>()
        for (e in before + page.entries) all.putIfAbsent(if (e is CatalogEntry.Book) e.folder to e.book.name else e, e)
        val entries = all.values.take(CatalogStore.MAX_BOOKS)
        level.entries = entries
        level.title = level.title ?: page.title
        level.total = page.total
        if (!more) level.isFolder = level.query == null && page.folder?.whole == true
        if (!more) level.facets = page.facets
        level.goesOn = page.ref ?: level.goesOn
        val adds = entries.size > before.size
        // A list that names the same next page again, or the same entries and nothing left out, would never end.
        level.next = page.next?.takeIf { it != level.next || !more }
            ?.takeIf { (adds || page.leftOut) && entries.size < CatalogStore.MAX_BOOKS }
        level.cut = page.cut || (page.next != null && entries.size >= CatalogStore.MAX_BOOKS)
        return adds
    }

    private fun changed() = changes.update { it + 1 }

    private fun save() {
        state[LEVELS] = JSONArray(levels.map { l ->
            JSONObject().putOpt("ref", l.ref).putOpt("key", l.key).putOpt("title", l.title).put("root", l.root).putOpt("query", l.query)
                .putOpt("typed", l.typed.ifEmpty { null }).putOpt("link", l.link?.let { JSONArray(it.packed()) })
        }).toString()
    }

    private fun read(o: JSONObject): Level {
        fun text(name: String) = if (o.has(name)) o.getString(name) else null
        return Level(text("ref"), text("key"), text("title"), o.getInt("root"), text("query")).also { level ->
            level.typed = text("typed").orEmpty()
            level.link = o.optJSONArray("link")?.let { link -> ArchiveLink.unpacked(Array(link.length()) { link.getString(it) }) }
        }
    }

    private companion object {
        const val LEVELS = "levels"

        /** The most pages in a row that add nothing and are asked for by themselves. */
        const val MAX_BARREN = 5
    }
}
