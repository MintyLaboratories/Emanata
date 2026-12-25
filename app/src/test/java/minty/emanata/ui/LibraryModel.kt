package minty.emanata.ui

import minty.emanata.data.BookId
import minty.emanata.data.Prefs
import org.json.JSONObject
import java.util.TreeMap
import java.util.TreeSet

/** What is kept for one book, its pages called by their names without extension. */
internal class KeptBook {
    /** The page a book was left on, and whether it is being read [again]. */
    data class Place(val page: String, val again: Boolean)

    /** Pages shown alone, and pages paired with the next. */
    data class Spreads(val alone: Set<String>, val paired: Set<String>)

    /** That what is embedded in the book's file was read in, with its confirmed [direction], if any. */
    data class Seed(val direction: String?)

    var read = false
    var dropped = false
    val hidden = TreeSet<String>()

    /** The notes of each page with a bookmark. */
    val marks = TreeMap<String, Set<String>>()
    var place: Place? = null

    /** The book's own settings by name; [Spreads] for its spread choices, a page for its cover. */
    val settings = TreeMap<String, Any>()
    var seed: Seed? = null

    val isEmpty: Boolean get() = !read && !dropped && hidden.isEmpty() && marks.isEmpty() && place == null && settings.isEmpty()

    fun copy() = KeptBook().also {
        it.read = read
        it.dropped = dropped
        it.hidden += hidden
        it.marks += marks
        it.place = place
        it.settings += settings
        it.seed = seed
    }

    /** Has history and bookmarks on pages hidden now go to the next page shown of [pages], or the last. */
    fun settle(pages: List<String>) {
        val was = TreeMap(marks)
        marks.clear()
        for ((page, notes) in was) join(landing(page, pages), notes)
        place = place?.let { it.copy(page = landing(it.page, pages)) }
    }

    /** Puts [notes] on the bookmark of [page], there or new. */
    fun join(page: String, notes: Set<String>) {
        marks[page] = TreeSet(marks[page].orEmpty() + notes)
    }

    /** The [pages] not hidden; all where none is left. */
    fun shown(pages: List<String>): List<String> = pages.filter { it !in hidden }.ifEmpty { pages }

    private fun landing(page: String, pages: List<String>): String = shown(pages).let { shown -> pages.drop(pages.indexOf(page)).firstOrNull { it in shown } ?: shown.last() }

    override fun toString() = listOfNotNull(
        "read".takeIf { read }, "dropped".takeIf { dropped }, "hidden $hidden".takeIf { hidden.isNotEmpty() }, "marks $marks".takeIf { marks.isNotEmpty() },
        place?.let { "at ${it.page}" + if (it.again) " again" else "" }, "settings $settings".takeIf { settings.isNotEmpty() }, seed?.let { "seeded ${it.direction}" }
    ).joinToString(", ")
}

/** All the user set, as the library must have it. [pagesOf] tells each book's pages in order. */
internal class LibraryModel(private val pagesOf: (BookId) -> List<String>) {
    val books = HashMap<BookId, KeptBook>()

    /** Newest first: a folder's path, or [token] of a book. */
    val favorites = ArrayList<String>()

    /** Latest first. */
    val history = ArrayList<BookId>()

    /** What is kept by folder path, by the name of its document. */
    val folders = TreeMap<String, TreeMap<String, String>>()

    var settings: Map<String, Any> = emptyMap()

    /** Shares by ID, each with its password; null for a lost one. */
    val shares = TreeMap<String, String?>()
    var booksRead = 0
    var seconds = 0L
    var pagesSeen = 0L
    val days = TreeSet<String>()

    fun copy() = LibraryModel(pagesOf).also { m ->
        books.forEach { (id, kept) -> m.books[id] = kept.copy() }
        m.favorites += favorites
        m.history += history
        folders.forEach { (k, v) -> m.folders[k] = TreeMap(v) }
        m.settings = settings
        m.shares += shares
        m.booksRead = booksRead
        m.seconds = seconds
        m.pagesSeen = pagesSeen
        m.days += days
    }

    fun book(id: BookId): KeptBook = books.getOrPut(id) { KeptBook() }

    fun shown(id: BookId): List<String> = (books[id] ?: KeptBook()).shown(pagesOf(id))

    fun hasData(id: BookId): Boolean = token(id) in favorites || books[id]?.isEmpty == false

    fun withData(): Set<BookId> = books.keys.filterTo(HashSet(), ::hasData) + favorites.filter { it.startsWith(TOKEN) }.map { BookId.parse(it.removePrefix(TOKEN))!! }

    fun favorite(token: String, on: Boolean) {
        if (on && token !in favorites) favorites.add(0, token) else if (!on) favorites.remove(token)
    }

    fun read(id: BookId, on: Boolean, counts: Boolean = true) {
        if (book(id).read == on) return
        book(id).read = on
        // Left before it was marked, it is not being read again.
        book(id).place = book(id).place?.copy(again = false)
        if (counts) count(on)
    }

    private fun count(on: Boolean) {
        booksRead = (booksRead + if (on) 1 else -1).coerceAtLeast(0)
    }

    fun folderRead(folder: String, on: Boolean) {
        if ((folders[READ]?.contains(folder) == true) == on) return
        folder(READ, folder, if (on) "true" else null)
        count(on)
    }

    fun folder(document: String, folder: String, value: String?) {
        val all = folders.getOrPut(document) { TreeMap() }
        if (value == null) all.remove(folder) else all[folder] = value
    }

    /** The folder each place opens at, where one is set. */
    private fun starts(): Map<String, String> = (settings[STARTS] as String?)?.let { text -> JSONObject(text).let { o -> o.keys().asSequence().associateWith(o::getString) } }.orEmpty()

    /** Has [root] open at [folder], or at its top. */
    fun start(root: String, folder: String?) {
        val all = TreeMap(starts())
        if (folder != null) all[root] = folder else all.remove(root)
        settings = settings + mapOf(STARTS to JSONObject(all as Map<*, *>).toString())
    }

    /** Leaves book [id] on [page]. */
    fun left(id: BookId, page: String) {
        val shown = shown(id)
        book(id).place = KeptBook.Place(page, again = page != shown.first() && page != shown.last() && book(id).read)
        history.remove(id)
        history.add(0, id)
    }

    fun removeHistory(ids: Collection<BookId>) {
        history.removeAll(ids.toSet())
        ids.forEach { books[it]?.place = null }
    }

    fun forget(ids: Collection<BookId>) {
        removeHistory(ids)
        favorites.removeAll(ids.map(::token).toSet())
        books.keys.removeAll(ids.toSet())
    }

    /** Clears the library's data; statistics, settings and shares stay. */
    fun clear() {
        books.clear()
        favorites.clear()
        history.clear()
        folders.clear()
    }

    private fun within(path: String, root: String) = path == root || path.startsWith(root) && path[root.length] in "/\\"

    /** The file or folder at [old] is at [new] now. */
    fun moved(old: String, new: String) {
        fun at(path: String) = if (within(path, old)) new + path.removePrefix(old) else path
        fun stale(path: String) = within(path, new) && !within(path, old)
        favorites.removeAll { !it.startsWith(TOKEN) && stale(it) }
        favorites.replaceAll { if (it.startsWith(TOKEN)) it else at(it) }
        // Settings hold paths as Android spells them.
        fun follows(path: String) = if (path == old || path.startsWith("$old/")) new + path.removePrefix(old) else path
        settings = settings.mapValues { (name, value) -> if (name == Prefs.KEY_OUTPUT_LOCATION) follows(value as String) else value }
        starts().filterValues { it != follows(it) }.forEach { (root, folder) -> start(root, follows(folder)) }
        for ((document, all) in folders.toMap()) folders[document] = all.filterKeys { !stale(it) }.mapKeysTo(TreeMap()) { at(it.key) }
    }

    /** The file or folder at [root] is deleted, books [gone] with it. */
    fun deleted(root: String, gone: Set<BookId>) {
        folders.values.forEach { all -> all.keys.removeAll { within(it, root) } }
        unlist(root, gone)
    }

    /** Takes the folders under [root] and books [gone] out of the lists. */
    fun unlist(root: String, gone: Set<BookId>) {
        favorites.removeAll { !it.startsWith(TOKEN) && within(it, root) }
        favorites.removeAll(gone.map(::token).toSet())
        removeHistory(gone)
        gone.forEach { books[it]?.marks?.clear() }
    }

    /** All kept for [from] is [to]'s now; page p of [from] is page [page]`(p)` of [to], gone where null. What [to] had stays, joined. */
    fun carry(from: BookId, to: BookId, page: (String) -> String?) {
        if (from == to || !hasData(from) && books[from]?.seed == null) return
        val f = books.remove(from) ?: KeptBook()
        val t = books[to] ?: KeptBook()
        val out = KeptBook()
        out.read = f.read || t.read
        out.dropped = f.dropped || t.dropped
        val pages = pagesOf(to)
        val hidden = f.hidden.mapNotNull(page).toSet()
        // A page is left to show.
        out.hidden += listOf(hidden + t.hidden, hidden, t.hidden, emptySet()).first { all -> pages.any { it !in all } }
        for ((all, at) in listOf(t to { p: String -> p }, f to page)) for ((p, notes) in all.marks) out.join(at(p) ?: continue, notes)
        val shown = out.shown(pages)
        val places = listOfNotNull(f.place?.let { p -> page(p.page)?.let { p.copy(page = it) } }, t.place).map { p -> KeptBook().also { it.hidden += out.hidden; it.place = p; it.settle(pages) }.place!! }
        out.place = places.maxByOrNull { shown.indexOf(it.page) }?.let { far -> if (places.size == 1) far else far.copy(again = far.page != shown.last() && places.any { it.again }) }
        out.settle(pages)
        out.settings += t.settings
        for ((name, value) in f.settings) when (value) {
            is KeptBook.Spreads -> KeptBook.Spreads(value.alone.mapNotNullTo(TreeSet(), page), value.paired.mapNotNullTo(TreeSet(), page)).takeIf { it.alone.isNotEmpty() || it.paired.isNotEmpty() }
            is String -> if (name == COVER) page(value)?.takeIf { it != pages.first() } else value
            else -> value
        }?.let { out.settings[name] = it }
        // What is embedded in a file is told by that file.
        out.seed = t.seed ?: f.seed
        books[to] = out
        val both = listOf(from, to)
        val at = history.indexOfFirst { it in both }
        if (at >= 0) {
            history[at] = to
            for (i in history.indices.reversed()) if (i > at && history[i] in both) history.removeAt(i)
        }
        if (token(from) in favorites) {
            favorites.remove(token(to))
            favorites[favorites.indexOf(token(from))] = token(to)
        }
    }

    /** [folder] of loose images [images] is packed into [to], its pages theirs; those [shared] by copies elsewhere keep their favorites and bookmarks. */
    fun pack(folder: String, images: List<BookId>, to: BookId, shared: Set<BookId>) {
        val pages = pagesOf(to)
        val out = book(to)
        val starred = images.map(::token) + folder
        val place = favorites.indexOfFirst { it in starred }
        if (place >= 0) {
            favorites.add(place, token(to))
            favorites.removeAll(starred.toSet() - shared.map(::token).toSet())
        }
        out.read = images.all { books[it]?.read == true }
        val latest = history.firstOrNull { it in images }
        if (latest != null) {
            history.add(history.indexOf(latest), to)
            out.place = KeptBook.Place(pages[images.indexOf(latest)], again = false)
        }
        for ((i, image) in images.withIndex()) {
            books[image]?.marks?.values?.forEach { out.join(pages[i], it) }
            if (image !in shared) books[image]?.marks?.clear()
        }
        (listOfNotNull(latest) + images).firstNotNullOfOrNull { books[it]?.settings?.get(ADJUST) }?.let { out.settings[ADJUST] = it }
        folders[LAYOUTS]?.get(folder)?.let { out.settings[LAYOUT] = JSONObject(it).getString("dir") }
        folders[TALLS]?.get(folder)?.let { out.settings[TALL] = it.toBoolean() }
        folders[KINDS]?.get(folder)?.let { out.settings[KIND] = it }
    }

    companion object {
        private const val TOKEN = "id:"

        const val STARTS = "pref_location_starts"

        /** Documents by folder. */
        const val READ = "read_folders"
        const val LAYOUTS = "series"
        const val TALLS = "tall_folders"
        const val KINDS = "ai_kind_folders"

        /** Settings of a book. */
        const val COVER = "cover"
        const val LAYOUT = "layout"
        const val ADJUST = "adjustments"
        const val TALL = "tall"
        const val KIND = "kind"

        fun token(id: BookId) = TOKEN + id.hex
    }
}
