package minty.emanata.data

import android.content.Context
import android.content.SharedPreferences
import minty.emanata.ai.AiPicks
import minty.emanata.ai.AiStep
import minty.emanata.ai.ChainKind
import minty.emanata.net.Remotes
import minty.emanata.reader.Adjustments
import minty.emanata.reader.HiddenPages
import minty.emanata.reader.NameCharset
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.time.LocalDate
import java.time.ZonedDateTime

/** The lists of books the library shows in their own tabs ([Library.watchLists]). */
enum class LibraryList { FAVORITES, HISTORY, BOOKMARKS }

/**
 * Favorites, read marks, reading history, bookmarks, per-folder layouts (and books' own,
 * from folders packed into them), per-book color adjustments, hidden pages, covers, spread choices and file name charsets, and reading statistics, persisted
 * as JSON documents in SharedPreferences.
 *
 * Everything kept for a book is kept by its [BookId], so it follows the book moved,
 * renamed or copied, and identical files share it. Each such book also keeps the path
 * and [BookLocation] it was last seen at ([seenAt]), which the lists show and open.
 * Folders (favorite folders, per-folder layouts) are kept by path, and re-pointed when
 * the app moves them ([replacePath]).
 *
 * Every read tolerates a corrupted document (it yields an empty value instead of
 * throwing) and every read-modify-write runs under one process-wide lock, because
 * the reader, the library and background scans each create their own instance. What one
 * writes is stored together ([change]): an app stopped in between has all of it or none.
 */
class Library(context: Context) {
    private val sp = WholeWrites(context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE))

    init {
        BookIds.init(context)
    }

    /** Runs [block], which reads and writes, with no other write between, and stores what it wrote together. */
    private inline fun <T> change(block: () -> T): T = synchronized(LOCK) { sp.atOnce(block) }

    /** Writes all that is kept to storage before it returns; false when that fails, as with no space left. Blocking. */
    fun stored(): Boolean = sp.edit().commit()

    // ---------------- where books were last seen ----------------
    /** Where each book with anything kept was last seen, by ID. */
    fun seenAt(): Map<BookId, Seen> {
        val raw = sp.getString(KEY_BOOKS, "{}") ?: "{}"
        seenParsed?.let { (from, map) -> if (from == raw) return map }
        val all = parse(raw)
        val out = HashMap<BookId, Seen>()
        all.keys().forEach { k ->
            val id = BookId.parse(k) ?: return@forEach
            val o = all.optJSONObject(k) ?: return@forEach
            val path = o.optString("path").ifEmpty { return@forEach }
            out[id] = Seen(path, o.optString("loc").ifEmpty { BookLocation.of(path) }, sized = o.has(SIZE))
        }
        seenParsed = raw to out
        return out
    }

    /** The path book [id] was last seen at; null when nothing is kept for it. */
    fun pathOf(id: BookId): String? = seenAt()[id]?.path

    /** Notes that [book] was seen at its path, where anything is kept for it; nothing is written when it was seen there last. */
    fun seen(book: BookRef) = seenAll(listOf(book))

    /** [seen] for each of [books] at once. */
    fun seenAll(books: Collection<BookRef>) {
        if (books.isEmpty()) return
        val known = seenAt()
        val moved = books.filter { b -> known[b.id]?.let { it.path != b.path } == true }
        if (moved.isEmpty()) return
        change {
            val all = readObject(KEY_BOOKS)
            for (b in moved) if (all.has(b.id.hex)) putSeen(all, b.id, b.path)
            sp.edit().putString(KEY_BOOKS, all.toString()).apply()
        }
    }

    /** Remembers where [book] is seen as something is kept for it. Called under [LOCK]. */
    private fun keep(book: BookRef) {
        val there = seenAt()[book.id]
        if (there?.path == book.path && (there.sized || BookIds.sizeAt(book.path, book.id) == null)) return
        val all = readObject(KEY_BOOKS)
        if (putSeen(all, book.id, book.path)) sp.edit().putString(KEY_BOOKS, all.toString()).apply()
    }

    /**
     * Notes in [all] that book [id] was seen at [path], and its size where the index knows
     * it; what else its entry holds stays. False when nothing changed.
     */
    private fun putSeen(all: JSONObject, id: BookId, path: String): Boolean {
        val entry = all.optJSONObject(id.hex) ?: JSONObject()
        val moved = entry.optString("path") != path
        val size = if (entry.has(SIZE)) null else BookIds.sizeAt(path, id)
        if (!moved && size == null) return false
        if (moved) entry.put("path", path).put("loc", BookLocation.of(path))
        size?.let { entry.put(SIZE, it) }
        all.put(id.hex, entry)
        return true
    }

    /** The size in bytes of each book whose size is noted (every copy of a book has the size its ID was made with). */
    fun sizes(): Map<BookId, Long> {
        val all = readObject(KEY_BOOKS)
        val out = HashMap<BookId, Long>()
        all.keys().forEach { k ->
            val id = BookId.parse(k) ?: return@forEach
            all.optJSONObject(k)?.optLong(SIZE, -1)?.takeIf { it >= 0 }?.let { out[id] = it }
        }
        return out
    }

    // ---------------- favorites ----------------
    /** Every favorite in the order added, newest first: a folder by its path, a book by where it was last seen. */
    fun favoriteItems(): List<Favorite> {
        val seen = seenAt()
        return readStringList(KEY_FAVORITES).mapNotNull { token ->
            val id = bookToken(token)
            when {
                id != null -> seen[id]?.let { Favorite(it.path, id) }
                isFolderToken(token) -> Favorite(token, null)
                else -> null
            }
        }
    }

    /** The paths of every favorite, newest first: folders, and books where last seen. */
    fun favorites(): MutableList<String> = favoriteItems().mapTo(ArrayList()) { it.path }

    /** The favorite folders. */
    fun favoriteFolders(): Set<String> = favoriteItems().filter { it.id == null }.mapTo(HashSet()) { it.path }

    /** The favorite books. */
    fun favoriteBooks(): Set<BookId> = readStringList(KEY_FAVORITES).mapNotNullTo(HashSet()) { bookToken(it) }

    fun isFavoriteFolder(path: String): Boolean = path in readStringList(KEY_FAVORITES)

    fun isFavorite(id: BookId): Boolean = tokenOf(id) in readStringList(KEY_FAVORITES)

    /** Returns true when folder [path] was added, false when it was removed. */
    fun toggleFavoriteFolder(path: String): Boolean = change { toggle(path) }

    /** Makes [book] a favorite, or not, whatever it was. */
    fun setFavorite(book: BookRef, favorite: Boolean) = change {
        val token = tokenOf(book.id)
        val list = readStringList(KEY_FAVORITES)
        val changed = if (favorite) (token !in list).also { if (it) list.add(0, token) } else list.remove(token)
        if (changed) writeStringList(KEY_FAVORITES, list)
        if (favorite) keep(book)
    }

    /** Takes folders [folders] and books [books] out of the favorites; the files stay. */
    fun removeFavorites(folders: Collection<String> = emptyList(), books: Collection<BookId> = emptyList()) {
        if (folders.isEmpty() && books.isEmpty()) return
        change {
            val drop = folders.toHashSet() + books.map { tokenOf(it) }
            val list = readStringList(KEY_FAVORITES)
            if (list.removeAll { it in drop }) writeStringList(KEY_FAVORITES, list)
        }
    }

    /** Empties the favorites, books and folders alike. */
    fun clearFavorites() = change { sp.edit().putString(KEY_FAVORITES, "[]").apply() }

    private fun toggle(token: String): Boolean {
        val list = readStringList(KEY_FAVORITES)
        val added = if (list.remove(token)) false else {
            list.add(0, token)
            true
        }
        writeStringList(KEY_FAVORITES, list)
        return added
    }

    // ---------------- read marks ----------------
    fun readSet(): MutableSet<BookId> = readIds(KEY_READ)

    fun isRead(id: BookId): Boolean = id in readSet()

    /** True when book [id] is marked read and not being read again ([HistoryItem.again]). */
    fun isFinished(id: BookId): Boolean = isRead(id) && historyFor(id)?.again != true

    fun setRead(book: BookRef, read: Boolean) = setReadMany(listOf(book), read)

    /**
     * Marks [books] read or unread. Books read in statistics change by the books among them
     * whose mark changed, loose images aside: their folder counts as one ([setFolderRead]).
     * Those are not being read again ([HistoryItem.again]): they were left before.
     */
    fun setReadMany(books: Collection<BookRef>, read: Boolean) {
        change {
            val set = readSet()
            val changing = books.filter { (it.id in set) != read }.distinctBy { it.id }
            if (changing.isEmpty()) return@change
            if (read) set.addAll(changing.map { it.id }) else set.removeAll(changing.map { it.id }.toSet())
            writeIds(KEY_READ, set)
            val counted = changing.count { !FolderReads.isLooseImage(it.path) }
            if (counted > 0) addBooksRead(if (read) counted else -counted)
            val ids = changing.mapTo(HashSet()) { it.id }
            val history = historyRows()
            if (history.any { it.again && it.id in ids }) writeHistory(history.map { if (it.again && it.id in ids) it.copy(again = false) else it })
            if (read) keepAll(books)
        }
    }

    /** True when folder [folder] of loose images counts as a book read ([FolderReads]). */
    fun isFolderRead(folder: String): Boolean = readObject(KEY_READ_FOLDERS).has(folder)

    /** Counts folder [folder] of loose images as one book read, or no longer; books read change with it. */
    fun setFolderRead(folder: String, read: Boolean) {
        change {
            val all = readObject(KEY_READ_FOLDERS)
            if (all.has(folder) == read) return@change
            if (read) all.put(folder, true) else all.remove(folder)
            sp.edit().putString(KEY_READ_FOLDERS, all.toString()).apply()
            addBooksRead(if (read) 1 else -1)
        }
    }

    /** Adds [delta] to books read in statistics, never below 0. */
    private fun addBooksRead(delta: Int) {
        val stats = readObject(KEY_STATS)
        stats.put(STAT_BOOKS, (booksRead(stats) + delta).coerceAtLeast(0))
        sp.edit().putString(KEY_STATS, stats.toString()).apply()
    }

    private fun keepAll(books: Collection<BookRef>) {
        val all = readObject(KEY_BOOKS)
        var changed = false
        for (b in books) if (putSeen(all, b.id, b.path)) changed = true
        if (changed) sp.edit().putString(KEY_BOOKS, all.toString()).apply()
    }

    // ---------------- spread pairing ----------------
    /** Whether book [id] shows its first page alone in two-page reading, as set for it; null when it follows "First page alone" ([Prefs.coverAlone]). */
    fun firstPageAlone(id: BookId): Boolean? = readObject(KEY_FIRST_ALONE).opt(id.hex) as? Boolean

    /** Keeps [alone] as [book]'s own "First page alone" ([firstPageAlone]); null drops it, so the book follows the setting. */
    fun setFirstPageAlone(book: BookRef, alone: Boolean?) {
        change {
            val all = readObject(KEY_FIRST_ALONE)
            if (alone == null) {
                if (all.remove(book.id.hex) == null) return@change
            } else {
                all.put(book.id.hex, alone)
                keep(book)
            }
            sp.edit().putString(KEY_FIRST_ALONE, all.toString()).apply()
        }
    }

    /** True when [id]'s seams are never checked, nor pair, merge or join its pages. */
    fun ignoresSeams(id: BookId): Boolean = id in readIds(KEY_IGNORE_SEAMS)

    fun setIgnoreSeams(book: BookRef, ignoreSeams: Boolean) {
        change {
            val set = readIds(KEY_IGNORE_SEAMS)
            val changed = if (ignoreSeams) set.add(book.id) else set.remove(book.id)
            if (changed) writeIds(KEY_IGNORE_SEAMS, set)
            if (ignoreSeams) keep(book)
        }
    }

    /** Book [id]'s own spread choices ("Show alone", "Pair with next"), by book index. */
    fun spreadOverrides(id: BookId?): SpreadOverrides =
        id?.let { SpreadOverrides.of(readObject(KEY_SPREAD_PAGES).optJSONObject(it.hex)) } ?: SpreadOverrides()

    fun setSpreadOverrides(book: BookRef, overrides: SpreadOverrides) {
        change {
            putSpreads(book.id, overrides)
            if (!overrides.isEmpty) keep(book)
        }
    }

    /** [setSpreadOverrides] for book [id]. Called under [LOCK]. */
    private fun putSpreads(id: BookId, overrides: SpreadOverrides) {
        val all = readObject(KEY_SPREAD_PAGES)
        if (!overrides.isEmpty) all.put(id.hex, overrides.toJson()) else if (all.remove(id.hex) == null) return
        sp.edit().putString(KEY_SPREAD_PAGES, all.toString()).apply()
    }

    // ---------------- solid archives ----------------
    /** True when the reader was told "Not now" for repacking book [id] as CBZ ([setRepackDeclined]): it is not offered again. */
    fun repackDeclined(id: BookId): Boolean = id in readIds(KEY_NO_REPACK)

    fun setRepackDeclined(book: BookRef) {
        change {
            val set = readIds(KEY_NO_REPACK)
            if (set.add(book.id)) writeIds(KEY_NO_REPACK, set)
            keep(book)
        }
    }

    // ---------------- dropped ----------------
    /** The books marked Dropped (abandoned, won't read), by ID. */
    fun droppedSet(): Set<BookId> = readObject(KEY_DROPPED).ids()

    fun isDropped(id: BookId): Boolean = readObject(KEY_DROPPED).has(id.hex)

    /**
     * Marks [books] Dropped, or not; nothing else kept for them changes (progress, bookmarks,
     * read marks, favorites stay). A book marked keeps when it was marked; one not seen before
     * is noted where it is, and Undrop forgets that again while nothing else is kept for it,
     * so marking and unmarking leave what is stored as it was.
     */
    fun setDropped(books: Collection<BookRef>, dropped: Boolean) {
        if (books.isEmpty()) return
        change { if (dropped) drop(books) else undrop(books) }
    }

    /** [setDropped] marking. Called under [LOCK]. */
    private fun drop(books: Collection<BookRef>) {
        val all = readObject(KEY_DROPPED)
        val seen = readObject(KEY_BOOKS)
        val now = System.currentTimeMillis()
        val marking = books.distinctBy { it.id }.filterNot { all.has(it.id.hex) }
        if (marking.isEmpty()) return
        for (b in marking) {
            val row = JSONObject().put(DROP_TIME, now)
            if (!seen.has(b.id.hex) && putSeen(seen, b.id, b.path)) row.put(DROP_SEEN, true)
            all.put(b.id.hex, row)
        }
        sp.edit().putString(KEY_DROPPED, all.toString()).putString(KEY_BOOKS, seen.toString()).apply()
    }

    /** [setDropped] unmarking: forgets where a book was seen when marking noted it and nothing else is kept for it now. Called under [LOCK]. */
    private fun undrop(books: Collection<BookRef>) {
        val all = readObject(KEY_DROPPED)
        val noted = HashMap<BookId, Boolean>()
        for (b in books) if (all.has(b.id.hex)) noted[b.id] = all.optJSONObject(b.id.hex)?.optBoolean(DROP_SEEN) == true
        if (noted.isEmpty()) return
        val kept = kept()
        val seen = readObject(KEY_BOOKS)
        for ((id, own) in noted) {
            all.remove(id.hex)
            if (own && kept[id] == Kept(dropped = true)) seen.remove(id.hex)
        }
        sp.edit().putString(KEY_DROPPED, all.toString()).putString(KEY_BOOKS, seen.toString()).apply()
    }

    /** What Drop does for the books in [folder], its own choice; null when it follows Settings. */
    fun folderDrop(folder: String): DropChoice? = readObject(KEY_DROP_FOLDERS).optJSONObject(folder)?.let { DropChoice.of(it) }

    /** Keeps [choice] as what Drop does in [folder], or lets it follow Settings when null. */
    fun setFolderDrop(folder: String, choice: DropChoice?) {
        change {
            val all = readObject(KEY_DROP_FOLDERS)
            if (choice == null) {
                if (all.remove(folder) == null) return@change
            } else {
                all.put(folder, choice.toJson())
            }
            sp.edit().putString(KEY_DROP_FOLDERS, all.toString()).apply()
        }
    }

    /** Folders whose own Drop searches the site named [old] go on with it as [new] ([folderDrop]). */
    fun renameDropSite(old: String, new: String) {
        change {
            val all = readObject(KEY_DROP_FOLDERS)
            val renamed = all.keys().asSequence().toList().mapNotNull { f -> all.optJSONObject(f)?.let(DropChoice::of)?.renamed(old, new)?.let { f to it } }
            if (renamed.isEmpty()) return@change
            for ((folder, choice) in renamed) all.put(folder, choice.toJson())
            sp.edit().putString(KEY_DROP_FOLDERS, all.toString()).apply()
        }
    }

    // ---------------- history ----------------
    /** The history, latest first, each book at the path it was last seen at. */
    fun history(): MutableList<HistoryItem> = ArrayList(historyRows())

    /** [history], parsed once per change of what is stored. */
    private fun historyRows(): List<HistoryItem> {
        val raw = sp.getString(KEY_HISTORY, "[]") ?: "[]"
        val seen = seenAt()
        historyParsed?.let { if (it.text == raw && it.seen === seen) return it.stored.rows }
        val arr = parseArray(raw)
        val out = ArrayList<HistoryItem>(arr.length())
        for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { historyRow(it, seen) }?.let(out::add)
        return out.also { historyParsed = ParsedHistory(raw, seen, StoredRows(it, ::historyText)) }
    }

    /** The history row [o] stores, its book where [seen]; null for one of a book seen nowhere, or malformed. */
    private fun historyRow(o: JSONObject, seen: Map<BookId, Seen>): HistoryItem? {
        val id = BookId.parse(o.optString("id")) ?: return null
        val path = seen[id]?.path ?: return null
        return HistoryItem(
            path = path,
            name = File(path).name.ifEmpty { o.optString("name") },
            page = o.optInt("page"),
            total = o.optInt("total"),
            time = o.optLong("time"),
            id = id,
            again = o.optBoolean("again"),
            half = o.optBoolean("half")
        )
    }

    /** The first of [history], the book read last, found without reading the rows after it; null when there is none. */
    fun lastRead(): HistoryItem? {
        val seen = seenAt()
        return try {
            val rows = JSONTokener(sp.getString(KEY_HISTORY, "[]") ?: "[]")
            if (rows.nextClean() != '[') return null
            generateSequence { rows.nextValue() as? JSONObject }.firstNotNullOfOrNull { o -> historyRow(o, seen) ?: null.also { if (rows.nextClean() != ',') return null } }
        } catch (e: JSONException) {
            null
        }
    }

    fun historyMap(): Map<BookId, HistoryItem> = historyRows().associateBy { it.id }

    fun historyFor(id: BookId): HistoryItem? = historyRows().firstOrNull { it.id == id }

    fun pageFor(id: BookId): Int = historyFor(id)?.page ?: 0

    /** Puts [item] at the top of the history, its book seen at its path. */
    fun addHistory(item: HistoryItem) {
        change {
            keep(BookRef(item.id, item.path))
            // Named as [historyRows] names it.
            val top = item.copy(name = File(item.path).name.ifEmpty { item.name })
            writeHistory(listOf(top) + historyRows().filterNot { it.id == item.id })
        }
    }

    /** Takes books [ids] out of the history; what else is kept for them stays. */
    fun removeHistory(ids: Collection<BookId>) {
        if (ids.isEmpty()) return
        change { dropRows(KEY_HISTORY) { id, _ -> id in ids } }
    }

    fun clearHistory() = change { sp.edit().putString(KEY_HISTORY, "[]").apply() }

    /**
     * Calls [onChange] on the main thread after each write to the favorites, the history
     * or the bookmarks, with the list written, from any screen of this process, until the
     * returned handle is closed. The caller keeps the handle: SharedPreferences holds its
     * listener only weakly.
     */
    fun watchLists(onChange: (LibraryList) -> Unit): AutoCloseable {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            when (key) {
                KEY_FAVORITES -> onChange(LibraryList.FAVORITES)
                KEY_HISTORY -> onChange(LibraryList.HISTORY)
                KEY_BOOKMARKS -> onChange(LibraryList.BOOKMARKS)
            }
        }
        sp.registerOnSharedPreferenceChangeListener(listener)
        return AutoCloseable { sp.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    // ---------------- bookmarks ----------------
    /** The bookmarks, latest first, each book at the path it was last seen at. */
    fun bookmarks(): MutableList<Bookmark> {
        val arr = readArray(KEY_BOOKMARKS)
        val seen = seenAt()
        val out = ArrayList<Bookmark>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = BookId.parse(o.optString("id")) ?: continue
            val path = seen[id]?.path ?: continue
            out.add(
                Bookmark(
                    path = path,
                    name = File(path).name.ifEmpty { o.optString("name") },
                    page = o.optInt("page"),
                    note = o.optString("note"),
                    time = o.optLong("time"),
                    id = id
                )
            )
        }
        return out
    }

    fun bookmarksFor(id: BookId): List<Bookmark> =
        bookmarks().filter { it.id == id }.sortedBy { it.page }

    fun isBookmarked(id: BookId, page: Int): Boolean =
        bookmarks().any { it.id == id && it.page == page }

    fun addBookmark(bookmark: Bookmark) {
        change {
            keep(BookRef(bookmark.id, bookmark.path))
            val list = ArrayList(bookmarks().filterNot { it.id == bookmark.id && it.page == bookmark.page })
            list.add(0, bookmark)
            writeBookmarks(list)
        }
    }

    fun removeBookmark(id: BookId, page: Int) {
        change {
            writeBookmarks(bookmarks().filterNot { it.id == id && it.page == page })
        }
    }

    /** Removes the bookmarks [marks], each a book and its page. */
    fun removeBookmarks(marks: Collection<Pair<BookId, Int>>) {
        if (marks.isEmpty()) return
        val drop = marks.toHashSet()
        change { dropRows(KEY_BOOKMARKS) { id, o -> id to o.optInt("page") in drop } }
    }

    fun clearBookmarks() = change { sp.edit().putString(KEY_BOOKMARKS, "[]").apply() }

    /** Drops the rows of list [key] that [drops], books whose ID cannot be read kept as they are. Called under [LOCK]. */
    private fun dropRows(key: String, drops: (BookId, JSONObject) -> Boolean) {
        val arr = readArray(key)
        val left = JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = BookId.parse(o.optString("id"))
            if (id == null || !drops(id, o)) left.put(o)
        }
        if (left.length() != arr.length()) sp.edit().putString(key, left.toString()).apply()
    }

    // ---------------- hidden pages ----------------
    /** The pages left out of book [id] ("Hide this page"), by book index. */
    fun hiddenPages(id: BookId?): Set<Int> = id?.let { hiddenAll().byId[it] }.orEmpty()

    /**
     * The pages every book leaves out and the covers books were given ([coverPage]), by ID and
     * by where each was last seen; parsed once per change of what is stored.
     */
    fun hiddenAll(): Hidden {
        val raw = sp.getString(KEY_HIDDEN, "{}") ?: "{}"
        val rawCovers = sp.getString(KEY_COVERS, "{}") ?: "{}"
        val rawCounts = sp.getString(KEY_PAGE_COUNTS, "{}") ?: "{}"
        val seen = seenAt()
        // Not joined: asked for each row of a list, and the same texts compare at once.
        val texts = listOf(raw, rawCovers, rawCounts)
        hiddenParsed?.let { (from, hidden) -> if (from == texts && hidden.seen === seen) return hidden }
        val all = parse(raw)
        val byId = HashMap<BookId, Set<Int>>()
        all.keys().forEach { k ->
            val id = BookId.parse(k) ?: return@forEach
            parseHidden(all.optJSONArray(k)).takeIf { it.isNotEmpty() }?.let { byId[id] = it }
        }
        val coverAll = parse(rawCovers)
        val covers = HashMap<BookId, Int>()
        coverAll.keys().forEach { k ->
            val id = BookId.parse(k) ?: return@forEach
            coverAll.optInt(k, -1).takeIf { it > 0 }?.let { covers[id] = it }
        }
        val countsAll = parse(rawCounts)
        val others = HashMap<BookId, Hidden.Other>()
        countsAll.keys().forEach { k ->
            val id = BookId.parse(k) ?: return@forEach
            countsAll.optJSONObject(k)?.let { otherOf(it, byId[id].orEmpty(), covers[id]) }?.let { others[id] = it }
        }
        val byPath = HashMap<String, Set<Int>>()
        val coversByPath = HashMap<String, Int>()
        val hidden = Hidden(byId, byPath, seen, covers, coversByPath, others)
        for (id in byId.keys + covers.keys + others.keys) {
            val path = seen[id]?.path ?: continue
            val online = id in others && Remotes.isCatalog(path)
            hidden.hiddenIn(id, online).takeIf { it.isNotEmpty() }?.let { byPath[path] = it }
            hidden.coverIn(id, online)?.let { coversByPath[path] = it }
        }
        return hidden.also { hiddenParsed = texts to it }
    }

    // ---------------- covers ----------------
    /** The page book [id] was given as its library thumbnail ("Set as thumbnail"), by book index; null for its first page shown. */
    fun coverPage(id: BookId?): Int? = id?.let { hiddenAll().covers[it] }

    /** Makes book page [page] [book]'s cover; null or 0 gives it back its first page shown. */
    fun setCoverPage(book: BookRef, page: Int?) {
        change {
            // Chosen anew: the one given online ([countPages]) is not given back.
            countsOf(book.id)?.row?.let { if (it.remove(COVER_ONLINE) != null) putCounts(book.id, it) }
            putCover(book.id, page?.takeIf { it > 0 })
            if (page != null && page > 0) keep(book)
        }
    }

    /** [setCoverPage] for book [id]: null for its first page shown. Called under [LOCK]. */
    private fun putCover(id: BookId, page: Int?) {
        val all = readObject(KEY_COVERS)
        if (page != null) all.put(id.hex, page) else if (all.remove(id.hex) == null) return
        sp.edit().putString(KEY_COVERS, all.toString()).apply()
    }

    /** How many pages each book leaves out, by ID. */
    fun hiddenCounts(): Map<BookId, Int> = hiddenAll().byId.mapValues { it.value.size }

    /**
     * Leaves [hidden] out of [book], of [pageCount] pages. Its history and bookmarks count
     * pages as shown, so they move to the same pages counted anew; a bookmark on a page now
     * hidden moves to the next page shown, or joins its note to the bookmark already there.
     */
    fun setHiddenPages(book: BookRef, hidden: Set<Int>, pageCount: Int) {
        change {
            val id = book.id
            val old = hiddenPages(id)
            val new = hidden.filter { it in 0 until pageCount }.toSortedSet()
            if (old == new) return@change
            keep(book)
            leaveOut(id, old, new, pageCount)
        }
    }

    /** [setHiddenPages] for book [id], from [old] to [new]. Called under [LOCK]. */
    private fun leaveOut(id: BookId, old: Set<Int>, new: Set<Int>, pageCount: Int) {
        if (old == new) return
        val all = readObject(KEY_HIDDEN)
        if (new.isEmpty()) all.remove(id.hex) else all.put(id.hex, JSONArray(new.sorted()))
        sp.edit().putString(KEY_HIDDEN, all.toString()).apply()
        val last = (pageCount - new.size - 1).coerceAtLeast(0)
        // A bookmark on a page still shown is the one kept where others join it.
        renumber(id, last, { HiddenPages.remap(it, old, new) }) { HiddenPages.toBook(it.page, old) !in new }
    }

    /**
     * Moves the hidden pages, history and bookmarks of book [id] with its pages, as when
     * their order changes: book page `i` went to [moves]`[i]`, or is gone where that is -1
     * (or missing), of [pageCount] pages now. History and bookmarks on a page gone stay at
     * the same number, or with [onward] go to the next page still there.
     */
    fun movePages(id: BookId, moves: IntArray, pageCount: Int, onward: Boolean = false) {
        change {
            val covers = readObject(KEY_COVERS)
            if (covers.has(id.hex)) {
                val to = moves.getOrNull(covers.optInt(id.hex, -1)) ?: -1
                if (to > 0 && to < pageCount) covers.put(id.hex, to) else covers.remove(id.hex)
                sp.edit().putString(KEY_COVERS, covers.toString()).apply()
            }
            val spreads = readObject(KEY_SPREAD_PAGES)
            spreads.optJSONObject(id.hex)?.let { o ->
                val moved = SpreadOverrides.of(o).moved(moves, pageCount)
                if (moved.isEmpty) spreads.remove(id.hex) else spreads.put(id.hex, moved.toJson())
                sp.edit().putString(KEY_SPREAD_PAGES, spreads.toString()).apply()
            }
            val old = hiddenPages(id)
            val new = old.mapNotNull { h -> moves.getOrNull(h)?.takeIf { it in 0 until pageCount } }.toSortedSet()
            if (old != new) {
                val all = readObject(KEY_HIDDEN)
                if (new.isEmpty()) all.remove(id.hex) else all.put(id.hex, JSONArray(new.toList()))
                sp.edit().putString(KEY_HIDDEN, all.toString()).apply()
            }
            val last = (pageCount - new.size - 1).coerceAtLeast(0)
            renumber(id, last, { shown ->
                val from = HiddenPages.toBook(shown, old)
                val to = moves.getOrNull(from) ?: -1
                when {
                    to in 0 until pageCount -> HiddenPages.toShown(to, new)
                    onward -> (from until moves.size).firstOrNull { moves[it] >= 0 }?.let { HiddenPages.toShown(moves[it], new) } ?: last
                    else -> shown
                }
            }) { true }
        }
    }

    // ---------------- pages read online and in a copy ----------------
    /** A book whose file leaves out pages: its two [counts], and whether what is kept for it goes by its file's ([inFile]); [row] is how that is stored. */
    private class Counted(val counts: PageCounts, val row: JSONObject) {
        val inFile: Boolean = row.optBoolean(IN_FILE)
    }

    /** Book [id]'s page counts as noted; null when its file has all pages, as far as known. */
    private fun countsOf(id: BookId): Counted? {
        // Asked for as pages turn and lists open: parsed only for a book it names.
        if (sp.getString(KEY_PAGE_COUNTS, null)?.contains(id.hex) != true) return null
        val row = readObject(KEY_PAGE_COUNTS).optJSONObject(id.hex) ?: return null
        return PageCounts.of(row)?.let { Counted(it, row) }
    }

    /** The two page counts of book [id] ([setPageCounts]); null when none are noted. */
    fun pageCounts(id: BookId): PageCounts? = countsOf(id)?.counts

    /**
     * Notes that the file of book [id] leaves out pages it is read from online. Its place, bookmarks,
     * hidden pages, thumbnail and spread choices go by one of the two [counts], the one it was read
     * last in ([countPages]).
     */
    fun setPageCounts(id: BookId, counts: PageCounts) {
        change {
            val row = countsOf(id)?.row ?: newCounts(id, counts, historyFor(id))
            if (counts.out != null) forgetOrigin(row)
            counts.writeTo(row)
            putCounts(id, row)
        }
    }

    /** [counts] of book [id] as first noted: what is kept for it goes by its file when it was read last, as [read] tells, with that many pages. */
    private fun newCounts(id: BookId, counts: PageCounts, read: HistoryItem?): JSONObject =
        counts.writeTo(JSONObject().put(IN_FILE, read != null && read.total + hiddenPages(id).size == counts.file))

    private fun putCounts(id: BookId, row: JSONObject) = sp.edit().putString(KEY_PAGE_COUNTS, readObject(KEY_PAGE_COUNTS).put(id.hex, row).toString()).apply()

    private fun forgetOrigin(row: JSONObject) {
        row.remove(CAME_FROM)
        row.remove(CAME_TO)
    }

    /**
     * Has what is kept for book [id] go by the version of it with [count] pages, opened now: online or
     * its file ([setPageCounts]). Not known which pages the file leaves out, its place alone
     * moves ([placeIn]). Nothing changes for any other book or count.
     */
    fun countPages(id: BookId, count: Int) {
        if (countsOf(id) == null) return
        change {
            val counted = countsOf(id) ?: return
            val counts = counted.counts
            val toFile = when (count) {
                counts.file -> true
                counts.online -> false
                else -> return
            }
            if (toFile == counted.inFile) return
            val row = counted.row.put(IN_FILE, toFile)
            val was = historyFor(id)
            val placed = was?.let { placeIn(it, online = !toFile) }
            val hidden = hiddenPages(id)
            val cover = coverPage(id)
            val hiddenThere = hiddenIn(id, online = !toFile)
            val coverThere = coverIn(id, online = !toFile)
            val spreads = spreadOverrides(id)
            val spreadsThere = spreadsIn(id, online = !toFile)
            forgetOrigin(row)
            if (counts.out != null) {
                // What is chosen for pages the file lacks comes back once the book is read online.
                row.remove(HIDDEN_ONLINE)
                row.remove(COVER_ONLINE)
                row.remove(SPREADS_ONLINE)
                if (toFile) {
                    row.put(HIDDEN_ONLINE, JSONArray(hidden.filter { it in counts.out }.sorted()))
                    if (cover != null && coverThere == null) row.put(COVER_ONLINE, cover)
                    row.put(SPREADS_ONLINE, SpreadOverrides(spreads.alone.intersect(counts.out), spreads.paired.intersect(counts.out)).toJson())
                }
                movePages(id, counts.moves(toFile), count, onward = true)
                leaveOut(id, hiddenPages(id), hiddenThere, count)
                putCover(id, coverThere)
                putSpreads(id, spreadsThere)
            } else if (was != null && placed != null && !was.atEnd) {
                row.put(CAME_FROM, HiddenPages.toBook(was.page, hidden)).put(CAME_TO, HiddenPages.toBook(placed.page, hidden))
            }
            putCounts(id, row)
            if (placed != null) writeHistory(history().map { h -> if (h.id == id) h.copy(page = placed.page, total = placed.total) else h })
        }
    }

    /**
     * [item] with its page and pages as its book's version read [online], or its file, counts them.
     * One read to its end still is. Not known which pages the file leaves out, its page is the first
     * it may be there, or the one it came from while nothing was read on since.
     */
    fun placeIn(item: HistoryItem, online: Boolean): HistoryItem {
        val counted = countsOf(item.id) ?: return item
        if (counted.inFile != online) return item
        val counts = counted.counts
        val there = hiddenIn(item.id, online)
        val last = HiddenPages.shown(if (online) counts.online else counts.file, there).size - 1
        val page = HiddenPages.toBook(item.page, hiddenPages(item.id))
        val to = counted.row.optInt(CAME_TO, -1)
        val moved = when {
            item.atEnd -> last
            // Two pages shown together are left at their first.
            to >= 0 && page in to - 1..to -> HiddenPages.toShown(counted.row.optInt(CAME_FROM), there)
            else -> HiddenPages.toShown(if (online) counts.toOnline(page) else counts.toFile(page), there)
        }
        return item.copy(page = moved.coerceIn(0, last), total = last + 1)
    }

    /** Bookmarked page [shown] of book [id] in its version read [online] or its file; the same number while it is not known which pages the file leaves out. */
    fun pageIn(id: BookId, shown: Int, online: Boolean): Int {
        val counted = countsOf(id) ?: return shown
        val counts = counted.counts
        if (counted.inFile != online || counts.out == null) return shown
        val page = HiddenPages.toBook(shown, hiddenPages(id))
        return HiddenPages.toShown(if (online) counts.toOnline(page) else counts.toFile(page), hiddenIn(id, online))
    }

    /** The pages hidden in book [id] ([hiddenPages]), by place in its version read [online] or its file. */
    fun hiddenIn(id: BookId?, online: Boolean): Set<Int> = id?.let { hiddenAll().hiddenIn(it, online) }.orEmpty()

    /** The page book [id] was given as its thumbnail ([coverPage]), by place in its version read [online] or its file. */
    fun coverIn(id: BookId?, online: Boolean): Int? = id?.let { hiddenAll().coverIn(it, online) }

    /** Book [id]'s spread choices ([spreadOverrides]), by place in its version read [online] or its file. */
    fun spreadsIn(id: BookId, online: Boolean): SpreadOverrides {
        val stored = spreadOverrides(id)
        val counted = countsOf(id) ?: return stored
        val counts = counted.counts
        if (counted.inFile != online || counts.out == null) return stored
        val moved = stored.moved(counts.moves(toFile = !online), if (online) counts.online else counts.file)
        return if (online) moved.joined(SpreadOverrides.of(counted.row.optJSONObject(SPREADS_ONLINE))) else moved
    }

    /** The version of a book whose page counts [row] notes that its pages [hidden] and its [cover] do not go by, as it has them; null when [row] notes none. */
    private fun otherOf(row: JSONObject, hidden: Set<Int>, cover: Int?): Hidden.Other? {
        val counts = PageCounts.of(row) ?: return null
        val online = row.optBoolean(IN_FILE)
        if (counts.out == null) return Hidden.Other(online, hidden, cover)
        val moves = counts.moves(toFile = !online)
        val moved = hidden.mapNotNullTo(HashSet()) { h -> moves.getOrNull(h)?.takeIf { it >= 0 } }
        if (online) moved += parseHidden(row.optJSONArray(HIDDEN_ONLINE))
        val to = if (cover != null) moves.getOrNull(cover) else row.optInt(COVER_ONLINE).takeIf { online }
        return Hidden.Other(online, moved, to?.takeIf { it > 0 })
    }

    /**
     * Moves the history and bookmarks of book [id], counted in pages shown, to the page
     * [remap] gives, at most [last]. Bookmarks landing on one page become one: the first
     * that [keeps], else the first, its note joined by the others'. Called under [LOCK].
     */
    private fun renumber(id: BookId, last: Int, remap: (Int) -> Int, keeps: (Bookmark) -> Boolean) {
        fun moved(page: Int) = remap(page).coerceIn(0, last)
        val history = history()
        if (history.any { it.id == id }) {
            writeHistory(history.map { h -> if (h.id != id) h else h.copy(page = moved(h.page), total = last + 1) })
        }
        val marks = bookmarks()
        if (marks.none { it.id == id }) return
        val merged = marks.filter { it.id == id }
            .groupBy { moved(it.page) }
            .mapValues { (page, group) ->
                val keep = group.firstOrNull(keeps) ?: group.first()
                val notes = (listOf(keep) + (group - keep)).map { it.note }.filter { it.isNotBlank() }.distinct()
                keep.copy(page = page, note = notes.joinToString("\n"))
            }
        val written = HashSet<Int>()
        writeBookmarks(
            marks.mapNotNull { b ->
                if (b.id != id) return@mapNotNull b
                val page = moved(b.page)
                if (written.add(page)) merged.getValue(page) else null
            }
        )
    }

    private fun parseHidden(arr: JSONArray?): Set<Int> {
        if (arr == null) return emptySet()
        val out = HashSet<Int>()
        for (i in 0 until arr.length()) arr.optInt(i, -1).takeIf { it >= 0 }?.let { out.add(it) }
        return out
    }

    // ---------------- path maintenance (rename / move / delete) ----------------
    private fun under(path: String, root: String) = BookIndex.under(path, root)

    /**
     * Re-points what is kept by path after a file or folder was renamed or moved by the app:
     * favorite folders, folder layouts, where books inside were last seen, and their known IDs.
     * What was kept for a folder at [new] before goes: nothing was there any more, or it was replaced.
     * [again] where all or some of it may have been re-pointed already: that stays.
     */
    fun replacePath(old: String, new: String, again: Boolean = false) {
        change {
            fun remap(p: String) = if (under(p, old)) new + p.removePrefix(old) else p
            fun stale(p: String) = under(p, new) && !under(p, old)
            val favorites = readStringList(KEY_FAVORITES)
            if (!again || favorites.any { isFolderToken(it) && under(it, old) }) {
                writeStringList(KEY_FAVORITES, favorites.filterNot { isFolderToken(it) && stale(it) }.map { if (isFolderToken(it)) remap(it) else it })
            }
            for (key in FOLDER_KEYS) {
                val all = readObject(key)
                if (again && all.keys().asSequence().none { under(it, old) }) continue
                val moved = JSONObject()
                all.keys().forEach { k -> if (!stale(k)) moved.put(remap(k), all.get(k)) }
                sp.edit().putString(key, moved.toString()).apply()
            }
            val books = readObject(KEY_BOOKS)
            for (k in books.keys().asSequence().toList()) {
                val path = books.optJSONObject(k)?.optString("path") ?: continue
                if (under(path, old)) books.optJSONObject(k)?.put("path", remap(path))?.put("loc", BookLocation.of(remap(path)))
            }
            sp.edit().putString(KEY_BOOKS, books.toString()).apply()
        }
        BookIds.moved(old, new)
    }

    /**
     * Forgets the favorites, history and bookmarks under [root]: folders there, and books last
     * seen there. A book with a copy elsewhere ([BookIds.elsewhere]) keeps them, seen at the copy.
     */
    fun removeListsUnder(root: String) = removeListsUnder(root) { emptyMap() }

    /** The books anything is kept for that were last seen at [root], a file or folder, or below it. */
    fun seenUnder(root: String): Set<BookId> = seenAt().filterValues { under(it.path, root) }.keys

    /** [removeListsUnder], but for the books [again] tells the paths of, there still or anew. */
    private fun removeListsUnder(root: String, again: (Set<BookId>) -> Map<BookId, String>) {
        val there = seenUnder(root)
        val copies = BookIds.elsewhere(there, root) + again(there)
        change {
            if (copies.isNotEmpty()) {
                val books = readObject(KEY_BOOKS)
                for ((id, path) in copies) if (books.has(id.hex)) putSeen(books, id, path)
                sp.edit().putString(KEY_BOOKS, books.toString()).apply()
            }
            val gone = there - copies.keys
            writeStringList(KEY_FAVORITES, readStringList(KEY_FAVORITES).filterNot { t ->
                bookToken(t)?.let { it in gone } ?: under(t, root)
            })
            writeHistory(history().filterNot { it.id in gone })
            writeBookmarks(bookmarks().filterNot { it.id in gone })
        }
    }

    /**
     * After a file or folder was deleted by the app: forgets what is kept for
     * folders there, and the favorites, history and bookmarks of books last seen there. What
     * else books keep (read marks, hidden pages, their own settings) stays with their IDs,
     * for copies elsewhere. Book [again], at [root] anew, keeps its lists.
     */
    fun removePathsUnder(root: String, again: BookId? = null) {
        removeFoldersUnder(root)
        removeListsUnder(root) { there -> there.filter { it == again }.associateWith { root } }
        BookIds.removed(root)
    }

    /**
     * After the app put another item in place of the one at [root], a file or folder: as
     * [removePathsUnder], but the books the Book ID index finds there now keep their lists.
     */
    fun replacedUnder(root: String) {
        removeFoldersUnder(root)
        removeListsUnder(root) { BookIds.within(it, root) }
    }

    /** Forgets what is kept for the folders at [root] and below it. */
    private fun removeFoldersUnder(root: String) {
        change {
            for (key in FOLDER_KEYS) {
                val old = readObject(key)
                val kept = JSONObject()
                old.keys().forEach { k -> if (!under(k, root)) kept.put(k, old.get(k)) }
                sp.edit().putString(key, kept.toString()).apply()
            }
        }
    }

    // ---------------- per-folder reader layouts ----------------
    /** What [folder] keeps of the reader's layout, or null when it follows the defaults. */
    fun folderLayout(folder: String): FolderLayout? =
        readObject(KEY_SERIES).optJSONObject(folder)?.let { FolderLayout.decode(it) }

    /** The reading direction set for each folder that has one, or that continuous gives it, while the default mode is [defaultMode]. */
    fun folderDirections(defaultMode: String): Map<String, ReadingDirection> {
        val all = readObject(KEY_SERIES)
        val out = HashMap<String, ReadingDirection>()
        all.keys().forEach { k ->
            val layout = all.optJSONObject(k)?.let { FolderLayout.decode(it).under(defaultMode) } ?: return@forEach
            if (layout.dirSettled) out[k] = ReadingDirection.of(layout.dir) ?: ReadingDirection.LTR
        }
        return out
    }

    /** Keeps [layout] for [folder], or forgets the folder's when null. */
    fun setFolderLayout(folder: String, layout: FolderLayout?) {
        change {
            val all = readObject(KEY_SERIES)
            if (layout == null) all.remove(folder) else all.put(folder, layout.encode())
            sp.edit().putString(KEY_SERIES, all.toString()).apply()
        }
    }

    /** The layout book [id] keeps as its own, as its folder would ([FolderLayout]); null when it has none. */
    fun bookLayout(id: BookId): FolderLayout? =
        readObject(KEY_BOOK_LAYOUTS).optJSONObject(id.hex)?.let { FolderLayout.decode(it) }

    /** The direction of each book keeping its own layout, null where that layout sets none, while the default mode is [defaultMode]. */
    fun bookDirections(defaultMode: String): Map<BookId, ReadingDirection?> {
        val all = readObject(KEY_BOOK_LAYOUTS)
        val out = HashMap<BookId, ReadingDirection?>()
        all.keys().forEach { k ->
            val id = BookId.parse(k) ?: return@forEach
            val layout = all.optJSONObject(k)?.let { FolderLayout.decode(it).under(defaultMode) } ?: return@forEach
            out[id] = if (layout.dirSettled) ReadingDirection.of(layout.dir) ?: ReadingDirection.LTR else null
        }
        return out
    }

    /** Keeps [layout] as [book]'s own, or forgets it when null. */
    fun setBookLayout(book: BookRef, layout: FolderLayout?) {
        change {
            val all = readObject(KEY_BOOK_LAYOUTS)
            if (layout == null) all.remove(book.id.hex) else all.put(book.id.hex, layout.encode())
            sp.edit().putString(KEY_BOOK_LAYOUTS, all.toString()).apply()
            if (layout != null) keep(book)
        }
    }

    // ---------------- embedded data ----------------
    /** The documents a book's embedded choices come from ([minty.emanata.meta.EmbedChoices]) as stored now: the same while none in them changed. */
    fun embedDocuments(): List<String?> = EMBED_KEYS.map { sp.getString(it, null) }

    /** True once book [id]'s embedded Emanata data was read into the library ([setEmbedSeeded]): it is not read in again. */
    fun embedSeeded(id: BookId): Boolean = embeddedRow(id) != null

    /** The confirmed direction in book [id]'s embedded data, as last read in or written; null when it has none. */
    fun embeddedDirection(id: BookId): ReadingDirection? = ReadingDirection.of(embeddedRow(id)?.optString(DIR))

    /** Book [id]'s row in [KEY_EMBEDDED]; the document, one row per book opened, is parsed only when it names [id]. */
    private fun embeddedRow(id: BookId): JSONObject? {
        val raw = sp.getString(KEY_EMBEDDED, null) ?: return null
        if (!raw.contains("\"${id.hex}\"")) return null
        return parse(raw).optJSONObject(id.hex)
    }

    /** Notes [direction] as the confirmed one just written into book [id]'s file; nothing for a book whose data is still to be read in. */
    fun setEmbeddedDirection(id: BookId, direction: ReadingDirection?) {
        change { if (embedSeeded(id)) putEmbedded(id, direction) }
    }

    /** Marks [book]'s embedded data read in, with the confirmed [direction] in it, if any. */
    fun setEmbedSeeded(book: BookRef, direction: ReadingDirection?) = putEmbedded(book.id, direction)

    private fun putEmbedded(id: BookId, direction: ReadingDirection?) {
        change {
            val all = readObject(KEY_EMBEDDED)
            all.put(id.hex, JSONObject().apply { if (direction != null) put(DIR, direction.key) })
            sp.edit().putString(KEY_EMBEDDED, all.toString()).apply()
        }
    }

    // ---------------- per-book color adjustments ----------------
    /** The adjustments set for book [id], or null when it uses the defaults. */
    fun adjustmentsFor(id: BookId): Adjustments? {
        val o = readObject(KEY_ADJUST).optJSONObject(id.hex) ?: return null
        return Adjustments(o.optInt("b"), o.optInt("c"), o.optInt("s")).coerced()
    }

    /** Saves [adjustments] for [book], or returns it to the defaults when null. */
    fun setAdjustments(book: BookRef, adjustments: Adjustments?) {
        change {
            val all = readObject(KEY_ADJUST)
            if (adjustments == null) {
                all.remove(book.id.hex)
            } else {
                val a = adjustments.coerced()
                all.put(book.id.hex, JSONObject().put("b", a.brightness).put("c", a.contrast).put("s", a.saturation))
                keep(book)
            }
            sp.edit().putString(KEY_ADJUST, all.toString()).apply()
        }
    }

    // ---------------- per-book image processing ----------------
    /** The AI models book [id]'s pages go through, its own choice; null when it follows its folder's or the global one. */
    fun aiPicks(id: BookId): AiPicks? {
        val o = readObject(KEY_AI).optJSONObject(id.hex) ?: return null
        return picksIn(o)
    }

    /** The picks in row [o] of [KEY_AI] or [KEY_AI_FOLDERS]; a step it does not name is not picked. */
    private fun picksIn(o: JSONObject): AiPicks = AiPicks(
        AiStep.entries.filter { o.has(it.key) }.associateWith { step -> o.optString(step.key).takeIf { it.isNotEmpty() && it != AI_NONE } },
        pauses = o.optBoolean(AI_PAUSES)
    )

    /** [picks] as [picksIn] reads them. */
    private fun rowOf(picks: AiPicks): JSONObject = JSONObject().apply {
        for ((step, id) in picks.ids) put(step.key, id ?: AI_NONE)
        if (picks.pauses) put(AI_PAUSES, true)
    }

    /** Makes [picks] [book]'s own AI chain, or lets it follow its folder's or the global one when null. */
    fun setAiPicks(book: BookRef, picks: AiPicks?) {
        change {
            val all = readObject(KEY_AI)
            if (picks == null) {
                all.remove(book.id.hex)
            } else {
                all.put(book.id.hex, rowOf(picks))
                keep(book)
            }
            sp.edit().putString(KEY_AI, all.toString()).apply()
        }
    }

    /**
     * The AI models picked for the books in [folder] without their own, over the default chain
     * each runs; no step picked: the folder was given its own but none was picked yet. Null when
     * they follow the default chain alone.
     */
    fun folderAiPicks(folder: String): AiPicks? = readObject(KEY_AI_FOLDERS).optJSONObject(folder)?.let(::picksIn)

    /** Makes [picks] [folder]'s own AI models, or lets its books follow the default chain alone when null. */
    fun setFolderAiPicks(folder: String, picks: AiPicks?) {
        change {
            val all = readObject(KEY_AI_FOLDERS)
            if (picks == null) all.remove(folder) else all.put(folder, rowOf(picks))
            sp.edit().putString(KEY_AI_FOLDERS, all.toString()).apply()
        }
    }

    /** Every folder's AI picks, and those of the books that took over a folder's: what runs only while image processing is on. */
    fun pausingAiPicks(): List<AiPicks> {
        fun rows(key: String) = readObject(key).let { all -> all.keys().asSequence().mapNotNull { all.optJSONObject(it)?.let(::picksIn) }.toList() }
        return rows(KEY_AI_FOLDERS) + rows(KEY_AI).filter { it.pauses }
    }

    /** True once the user turned suggested AI models down for [folder]: none are suggested for its books. */
    fun aiSuggestDeclined(folder: String): Boolean = readObject(KEY_AI_DECLINED).optBoolean(folder)

    /** Keeps whether the user turned suggested AI models down for [folder]. */
    fun setAiSuggestDeclined(folder: String, declined: Boolean) {
        change {
            val all = readObject(KEY_AI_DECLINED)
            if (declined) all.put(folder, true) else all.remove(folder)
            sp.edit().putString(KEY_AI_DECLINED, all.toString()).apply()
        }
    }

    /** The default chain book [id] runs by its own choice ([ChainKind.resolve]); null when it follows its folder's or its direction. */
    fun chainKind(id: BookId): ChainKind? = ChainKind.of(readObject(KEY_AI_KINDS).optString(id.hex))

    /** Makes [kind] [book]'s own default chain, or lets it follow its folder's or its direction when null. */
    fun setChainKind(book: BookRef, kind: ChainKind?) {
        change {
            val all = readObject(KEY_AI_KINDS)
            if (kind == null) all.remove(book.id.hex) else all.put(book.id.hex, kind.key)
            sp.edit().putString(KEY_AI_KINDS, all.toString()).apply()
            if (kind != null) keep(book)
        }
    }

    /** The default chain the books in [folder] run unless they have their own; null when they follow their direction. */
    fun folderChainKind(folder: String): ChainKind? = ChainKind.of(readObject(KEY_AI_KIND_FOLDERS).optString(folder))

    /** Makes [kind] the default chain of [folder]'s books, or lets them follow their direction when null. */
    fun setFolderChainKind(folder: String, kind: ChainKind?) {
        change {
            val all = readObject(KEY_AI_KIND_FOLDERS)
            if (kind == null) all.remove(folder) else all.put(folder, kind.key)
            sp.edit().putString(KEY_AI_KIND_FOLDERS, all.toString()).apply()
        }
    }

    // ---------------- tall pages ----------------
    /** Whether book [id] reads as a continuous strip, as answered when its tall pages were found; null when never asked. */
    fun tallStrip(id: BookId): Boolean? = readObject(KEY_TALL).let { if (it.has(id.hex)) it.optBoolean(id.hex) else null }

    fun setTallStrip(book: BookRef, strip: Boolean) {
        change {
            val all = readObject(KEY_TALL)
            all.put(book.id.hex, strip)
            sp.edit().putString(KEY_TALL, all.toString()).apply()
            keep(book)
        }
    }

    /** Whether the loose images in [folder] read as a continuous strip, as answered; null when never asked. */
    fun folderTallStrip(folder: String): Boolean? = readObject(KEY_TALL_FOLDERS).let { if (it.has(folder)) it.optBoolean(folder) else null }

    fun setFolderTallStrip(folder: String, strip: Boolean) {
        change {
            val all = readObject(KEY_TALL_FOLDERS)
            all.put(folder, strip)
            sp.edit().putString(KEY_TALL_FOLDERS, all.toString()).apply()
        }
    }

    // ---------------- per-book file name charsets ----------------
    /** The charset book [id] reads its file names in ([NameCharset]), or null when it follows the setting. */
    fun nameCharset(id: BookId): String? = readObject(KEY_CHARSETS).optString(id.hex).ifEmpty { null }

    /** Every book's own file name charset, by ID. */
    fun nameCharsets(): Map<BookId, String> {
        val all = readObject(KEY_CHARSETS)
        val out = HashMap<BookId, String>()
        all.keys().forEach { k ->
            val id = BookId.parse(k) ?: return@forEach
            all.optString(k).takeIf { it.isNotEmpty() }?.let { out[id] = it }
        }
        return out
    }

    /** Makes [charset] the one [book] reads its file names in, or lets it follow the setting when null. */
    fun setNameCharset(book: BookRef, charset: String?) {
        change {
            val all = readObject(KEY_CHARSETS)
            if (charset == null) all.remove(book.id.hex) else all.put(book.id.hex, charset)
            sp.edit().putString(KEY_CHARSETS, all.toString()).apply()
            if (charset != null) keep(book)
            publishNameCharsets()
        }
    }

    /** Hands the books' own file name charsets to the archive readers ([NameCharset.overrides]). */
    fun publishNameCharsets() {
        NameCharset.overrides = nameCharsets()
    }

    // ---------------- reading statistics ----------------
    /** Adds [seconds] of reading time up to [until] and [pages] newly seen pages to the totals, each day it touched as one read. */
    fun addReading(seconds: Long, pages: Int, until: ZonedDateTime = ZonedDateTime.now()) {
        change {
            if (seconds <= 0 && pages <= 0) return@change
            val o = readObject(KEY_STATS)
            o.put("seconds", o.optLong("seconds") + seconds.coerceAtLeast(0))
            o.put("pages", o.optLong("pages") + pages.coerceAtLeast(0))
            val days = o.optJSONArray("days") ?: JSONArray()
            val known = (0 until days.length()).mapTo(HashSet()) { days.optString(it) }
            var day = until.minusSeconds(seconds.coerceAtLeast(0)).toLocalDate()
            while (day <= until.toLocalDate()) {
                if (known.add(day.toString())) days.put(day.toString())
                day = day.plusDays(1)
            }
            // Keep roughly ten years of days.
            val trimmed = JSONArray()
            for (i in (days.length() - MAX_DAYS).coerceAtLeast(0) until days.length()) trimmed.put(days.get(i))
            o.put("days", trimmed)
            sp.edit().putString(KEY_STATS, o.toString()).apply()
        }
    }

    fun stats(): ReadingStats {
        val o = readObject(KEY_STATS)
        val days = HashSet<LocalDate>()
        o.optJSONArray("days")?.let { arr ->
            for (i in 0 until arr.length()) {
                runCatching { days.add(LocalDate.parse(arr.getString(i))) }
            }
        }
        // Current streak: consecutive days ending today (or yesterday if not read yet today).
        var streak = 0
        var d = LocalDate.now()
        if (d !in days) d = d.minusDays(1)
        while (d in days) {
            streak++
            d = d.minusDays(1)
        }
        // Best streak over all days.
        var best = 0
        for (day in days) {
            if (day.minusDays(1) in days) continue // not the start of a run
            var len = 0
            var cur = day
            while (cur in days) {
                len++
                cur = cur.plusDays(1)
            }
            if (len > best) best = len
        }
        return ReadingStats(
            seconds = o.optLong("seconds"),
            pages = o.optLong("pages"),
            books = booksRead(o),
            daysRead = days.size,
            streak = streak,
            bestStreak = best
        )
    }

    /** Sets every statistic back to zero; read marks stay. */
    fun clearStats() {
        change {
            sp.edit().putString(KEY_STATS, JSONObject().put(STAT_BOOKS, 0).toString()).apply()
        }
    }

    /**
     * Books read in statistics [o]: books (and folders of loose images) marked read, less
     * those unmarked, since the statistics were last cleared.
     */
    private fun booksRead(o: JSONObject): Int = o.optInt(STAT_BOOKS).coerceAtLeast(0)

    // ---------------- what books keep ----------------
    /** What is kept for each book with anything kept, by ID. */
    fun kept(): Map<BookId, Kept> {
        val favorites = favoriteBooks()
        val read = readSet()
        val history = readArray(KEY_HISTORY).ids().toHashSet()
        val marks = readArray(KEY_BOOKMARKS).ids()
        val hidden = hiddenCounts()
        val settings = readIds(KEY_IGNORE_SEAMS) + readIds(KEY_NO_REPACK) +
            readObject(KEY_ADJUST).ids() + readObject(KEY_CHARSETS).ids() + readObject(KEY_TALL).ids() + readObject(KEY_BOOK_LAYOUTS).ids() +
            readObject(KEY_AI).ids() + readObject(KEY_AI_KINDS).ids() + readObject(KEY_COVERS).ids() + readObject(KEY_SPREAD_PAGES).ids() +
            readObject(KEY_FIRST_ALONE).ids()
        val dropped = droppedSet()
        val all = favorites + read + history + marks + hidden.keys + settings + dropped
        return all.associateWith { id ->
            Kept(
                favorite = id in favorites,
                read = id in read,
                history = id in history,
                bookmarks = marks.count { it == id },
                hidden = hidden[id] ?: 0,
                settings = id in settings,
                dropped = id in dropped
            )
        }
    }

    /** True when anything is kept for book [id]: where it was seen alone does not count. */
    fun hasData(id: BookId): Boolean = id in kept()

    /**
     * False when nothing is kept for book [id]; true when something may be ([hasData] is
     * sure). Looks for its ID in what is kept without parsing it, so fit for the main thread.
     */
    fun mayHaveData(id: BookId): Boolean {
        val hex = id.hex
        return DATA_KEYS.any { sp.getString(it, null)?.contains(hex) == true }
    }

    /**
     * Hands everything kept for book [from] to [to], a copy of it made anew (another ID):
     * its favorite in its place, read and Dropped marks, history, bookmarks, hidden pages and own
     * settings, replacing what [to] kept of them; [from] keeps nothing after. Book page `i`
     * of [from] is page [moves]`[i]` of [to] (gone where -1), of [pageCount] pages; hidden
     * pages, history and bookmarks follow their pages ([movePages]). With [merge], [to] was read
     * before this came over: marks, bookmarks and hidden pages of both stay (those hidden in [from]
     * alone where both would leave no page), its history is at the page further on, and its own settings stay where [from] has none. The mark that [to]'s own
     * embedded data was read in ([embedSeeded]) stays either way. With [inUtf8] [to] names its pages in UTF-8: it keeps no charset of its own.
     */
    fun carryOver(from: BookId, to: BookRef, moves: IntArray, pageCount: Int, merge: Boolean = false, inUtf8: Boolean = false) {
        if (from == to.id) return
        change {
            countPages(from, moves.size)
            val moved = moves.indices.any { moves[it] != it } || moves.size != pageCount
            if (merge) {
                // Both count pages alike before they are joined.
                if (moved) movePages(from, moves, pageCount)
                val ours = hiddenPages(from)
                val theirs = hiddenPages(to.id)
                val hidden = listOf(ours + theirs, ours, theirs).firstOrNull { all -> (0 until pageCount).any { it !in all } }.orEmpty()
                for (id in listOf(from, to.id)) leaveOut(id, hiddenPages(id), hidden, pageCount)
            }
            val fromHex = from.hex
            val toHex = to.id.hex
            val e = sp.edit()
            val favorites = readStringList(KEY_FAVORITES)
            if (tokenOf(from) in favorites) {
                favorites.remove(tokenOf(to.id))
                favorites[favorites.indexOf(tokenOf(from))] = tokenOf(to.id)
                e.putString(KEY_FAVORITES, JSONArray(favorites).toString())
            }
            for (k in ID_LIST_KEYS) {
                val ids = readIds(k)
                if (ids.remove(from)) ids.add(to.id) else if (!merge) ids.remove(to.id)
                e.putString(k, JSONArray(ids.map { it.hex }).toString())
            }
            for (k in listOf(KEY_HISTORY, KEY_BOOKMARKS)) {
                val arr = readArray(k)
                val out = JSONArray()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    when (o.optString("id")) {
                        toHex -> if (merge) out.put(o)
                        fromHex -> out.put(o.put("id", toHex).put("name", File(to.path).name))
                        else -> out.put(o)
                    }
                }
                e.putString(k, out.toString())
            }
            for (k in BOOK_OBJECT_KEYS - KEY_BOOKS - KEY_PAGE_COUNTS) {
                val o = readObject(k)
                // What was read in from [to]'s own file, only that file tells.
                val own = if (k == KEY_EMBEDDED) o.opt(toHex) else null
                if (!merge) o.remove(toHex)
                (own ?: o.opt(fromHex))?.let { o.put(toHex, it) }
                o.remove(fromHex)
                e.putString(k, o.toString())
            }
            val books = readObject(KEY_BOOKS)
            books.remove(fromHex)
            books.remove(toHex)
            putSeen(books, to.id, to.path)
            e.putString(KEY_BOOKS, books.toString())
            e.apply()
            if (merge) joinRows(to.id, pageCount) else if (moved) movePages(to.id, moves, pageCount)
            if (inUtf8) setNameCharset(to, null) else publishNameCharsets()
        }
    }

    /** Makes the history rows of book [id], of [pageCount] pages, one at the page furthest on, and its bookmarks on one page one. Called under [LOCK]. */
    private fun joinRows(id: BookId, pageCount: Int) {
        val last = (HiddenPages.shown(pageCount, hiddenPages(id)).size - 1).coerceAtLeast(0)
        val history = history()
        val rows = history.filter { it.id == id }
        if (rows.size > 1) {
            val page = rows.maxOf { it.page }
            val half = rows.all { it.half || it.page < page }
            val one = rows[0].copy(page = page, time = rows.maxOf { it.time }, again = (page < last || half) && rows.any { it.again }, half = half)
            writeHistory(history.mapNotNull { h -> if (h.id != id) h else one.takeIf { h === rows[0] } })
        }
        renumber(id, last, { it }) { true }
    }

    /**
     * Hands what was kept for [folder], a folder of loose images, and for its images to [to],
     * the book they were packed into, of [pageCount] pages: page `p` was the image [pages]`[p]`
     * (null where its ID is not known). The folder's favorite, layout, answer to reading tall
     * pages as a strip, default AI chain and AI models (over that chain and paused with AI
     * processing still, [AiPicks.pauses]) become the book's, as does an image's favorite; the book is read
     * when every image was; its history resumes at the image read last; bookmarks and hidden
     * images move to their pages; its adjustments are the image's read last, else the first
     * page's with its own. Identical images are told apart by the name a row was kept under.
     * Images [shared] by copies elsewhere keep
     * their favorites and bookmarks, the book taking copies of them; the images keep the
     * rest, for copies elsewhere. With [keep] the folder stays, and it and its images keep all
     * they had, the book taking copies.
     * Where [to] has data already, as the same images packed before make the same book, both are
     * joined: marks, bookmarks and hidden pages of both stay, and its history is at the page
     * further on. With [keep] its own settings, bookmark of a page and place among the favorites
     * come first, so that packing again changes nothing; else the folder's settings do, and a
     * page's notes are joined. Written to disk before it returns.
     */
    fun carryFolder(folder: String, pages: List<BookRef?>, to: BookRef, pageCount: Int, shared: Set<BookId> = emptySet(), keep: Boolean = false) {
        change {
            val had = hasData(to.id)
            val toHex = to.id.hex
            // Gives the book a setting of the folder's: over its own only where the folder goes.
            fun JSONObject.give(v: Any) {
                if (!keep || !has(toHex)) put(toHex, v)
            }
            val at = HashMap<BookId, MutableList<Int>>()
            pages.forEachIndexed { p, ref -> if (ref != null && p < pageCount) at.getOrPut(ref.id) { ArrayList() } += p }
            // The page of image [id] kept under [name]: of identical images, the one so named, else the first.
            fun pageOf(id: BookId?, name: String): Int? {
                val all = at[id ?: return null] ?: return null
                return all.firstOrNull { File(pages[it]!!.path).name == name } ?: all.first()
            }
            fun ofFolder(t: String) = t == folder || bookToken(t)?.let { it in at } == true
            fun keeps(t: String) = keep || bookToken(t)?.let { it in shared } == true
            val e = sp.edit()
            val favorites = readStringList(KEY_FAVORITES)
            val token = tokenOf(to.id)
            if (favorites.any(::ofFolder) && !(keep && token in favorites)) {
                favorites.remove(token)
                val place = favorites.indexOfFirst(::ofFolder)
                val out = ArrayList<String>()
                for ((i, t) in favorites.withIndex()) {
                    if (i == place) out += token
                    if (!ofFolder(t) || keeps(t)) out += t
                }
                e.putString(KEY_FAVORITES, JSONArray(out).toString())
            }
            val read = readIds(KEY_READ)
            val allRead = pageCount > 0 && pages.size >= pageCount && pages.take(pageCount).all { it != null && it.id in read }
            if (allRead) read.add(to.id)
            e.putString(KEY_READ, JSONArray(read.map { it.hex }).toString())
            val hiddenAll = readObject(KEY_HIDDEN)
            val before = hiddenPages(to.id)
            val hidden = (at.filterKeys { id -> 0 in parseHidden(hiddenAll.optJSONArray(id.hex)) }.values.flatten() + before).toSortedSet()
            // Its own rows count pages as the folder's do before they are joined.
            if (had) leaveOut(to.id, before, hidden, pageCount)
            if (hidden.isEmpty()) hiddenAll.remove(toHex) else hiddenAll.put(toHex, JSONArray(hidden.toList()))
            e.putString(KEY_HIDDEN, hiddenAll.toString())
            // Pages as shown, as history and bookmarks count them; every page when all are hidden.
            val none = hidden.size >= pageCount
            val shownCount = if (none) pageCount else pageCount - hidden.size
            fun shown(p: Int) = (if (none) p else HiddenPages.toShown(p, hidden)).coerceIn(0, (shownCount - 1).coerceAtLeast(0))
            val name = File(to.path).name
            val history = readArray(KEY_HISTORY)
            var lastPage = -1
            var lastTime = Long.MIN_VALUE
            var lastHalf = false
            var place = -1
            val rows = ArrayList<JSONObject>()
            for (i in 0 until history.length()) {
                val o = history.optJSONObject(i) ?: continue
                val p = pageOf(BookId.parse(o.optString("id")), o.optString("name"))
                if (p != null) {
                    if (place < 0) place = rows.size
                    if (o.optLong("time") > lastTime) {
                        lastTime = o.optLong("time")
                        lastPage = p
                        lastHalf = o.optBoolean("half")
                    }
                }
                rows += o
            }
            if (lastPage >= 0) {
                val row = JSONObject().put("id", toHex).put("name", name).put("page", shown(lastPage)).put("total", shownCount).put("time", lastTime)
                // Hidden, another page is in its place.
                if (lastHalf && (none || lastPage !in hidden)) row.put("half", true)
                rows.add(place, row)
            }
            e.putString(KEY_HISTORY, JSONArray(rows).toString())
            val marks = readArray(KEY_BOOKMARKS)
            val others = ArrayList<JSONObject>()
            val moved = LinkedHashMap<Int, JSONObject>()
            val marked = if (keep) bookmarksFor(to.id).mapTo(HashSet()) { it.page } else emptySet()
            var markPlace = -1
            for (i in 0 until marks.length()) {
                val o = marks.optJSONObject(i) ?: continue
                val id = BookId.parse(o.optString("id"))
                val p = pageOf(id, o.optString("name"))
                if (p != null && markPlace < 0) markPlace = others.size
                if (p == null || keep || id in shared) others += o
                if (p == null) continue
                val page = shown(p)
                if (page in marked) continue
                val there = moved[page]
                if (there == null) {
                    moved[page] = JSONObject().put("id", toHex).put("name", name).put("page", page).put("note", o.optString("note")).put("time", o.optLong("time"))
                } else {
                    there.put("note", listOf(there.optString("note"), o.optString("note")).filter { it.isNotBlank() }.distinct().joinToString(NOTE_JOIN))
                }
            }
            if (markPlace >= 0) others.addAll(markPlace, moved.values)
            e.putString(KEY_BOOKMARKS, JSONArray(others).toString())
            val adjust = readObject(KEY_ADJUST)
            val own = (listOfNotNull(pages.getOrNull(lastPage)) + pages.filterNotNull()).map { it.id }.firstOrNull { adjust.has(it.hex) }
            val adjustments = own?.let { adjust.get(it.hex) }
            adjustments?.let { adjust.give(it) }
            e.putString(KEY_ADJUST, adjust.toString())
            val layouts = readObject(KEY_BOOK_LAYOUTS)
            readObject(KEY_SERIES).optJSONObject(folder)?.let { layouts.give(it) }
            e.putString(KEY_BOOK_LAYOUTS, layouts.toString())
            val tall = readObject(KEY_TALL)
            readObject(KEY_TALL_FOLDERS).let { if (it.has(folder)) tall.give(it.optBoolean(folder)) }
            e.putString(KEY_TALL, tall.toString())
            val kinds = readObject(KEY_AI_KINDS)
            readObject(KEY_AI_KIND_FOLDERS).optString(folder).takeIf { ChainKind.of(it) != null }?.let { kinds.give(it) }
            e.putString(KEY_AI_KINDS, kinds.toString())
            val picks = readObject(KEY_AI)
            folderAiPicks(folder)?.takeIf { it.ids.isNotEmpty() }?.let { picks.give(rowOf(it.copy(pauses = true))) }
            e.putString(KEY_AI, picks.toString())
            val books = readObject(KEY_BOOKS)
            books.remove(toHex)
            putSeen(books, to.id, to.path)
            e.putString(KEY_BOOKS, books.toString())
            e.apply()
            if (had) joinRows(to.id, pageCount)
        }
        // The folder goes next: what it kept is on disk first.
        stored()
    }

    /**
     * Forgets everything kept for books [ids]: favorites, read and Dropped marks, history, bookmarks,
     * hidden pages, their own settings and where they were seen.
     */
    fun forgetBooks(ids: Set<BookId>) {
        if (ids.isEmpty()) return
        change {
            val hexes = ids.mapTo(HashSet()) { it.hex }
            val e = sp.edit()
            e.putString(KEY_FAVORITES, JSONArray(readStringList(KEY_FAVORITES).filterNot { bookToken(it) in ids }).toString())
            for (k in ID_LIST_KEYS) e.putString(k, JSONArray(readIds(k).filterNot { it in ids }.map { it.hex }).toString())
            for (k in listOf(KEY_HISTORY, KEY_BOOKMARKS)) {
                val arr = readArray(k)
                val left = JSONArray()
                for (i in 0 until arr.length()) arr.optJSONObject(i)?.takeIf { it.optString("id") !in hexes }?.let { left.put(it) }
                e.putString(k, left.toString())
            }
            for (k in BOOK_OBJECT_KEYS) {
                val o = readObject(k)
                for (h in hexes) o.remove(h)
                e.putString(k, o.toString())
            }
            e.apply()
            publishNameCharsets()
        }
    }

    /**
     * Clears what cannot be made again: favorites, read and Dropped marks, history, bookmarks, hidden
     * pages, books' own settings, where books were seen, folder layouts and folders'
     * tall-page answers. Reading statistics stay, as do the two [pageCounts] of books, found out only as one is downloaded.
     */
    fun clearLibraryData() {
        change {
            val e = sp.edit()
            for (k in listOf(KEY_FAVORITES, KEY_HISTORY, KEY_BOOKMARKS) + ID_LIST_KEYS) e.putString(k, "[]")
            for (k in BOOK_OBJECT_KEYS + FOLDER_KEYS - KEY_PAGE_COUNTS) e.putString(k, "{}")
            val counts = readObject(KEY_PAGE_COUNTS)
            val bare = JSONObject()
            counts.keys().forEach { k -> counts.optJSONObject(k)?.let(PageCounts::of)?.let { bare.put(k, it.writeTo(JSONObject())) } }
            e.putString(KEY_PAGE_COUNTS, bare.toString())
            e.apply()
            publishNameCharsets()
        }
        replaced()
    }

    /** What is kept for one book; see [kept]. */
    data class Kept(
        val favorite: Boolean = false,
        val read: Boolean = false,
        val history: Boolean = false,
        val bookmarks: Int = 0,
        val hidden: Int = 0,
        val settings: Boolean = false,
        val dropped: Boolean = false
    )

    private fun JSONArray.ids(): List<BookId> = (0 until length()).mapNotNull { BookId.parse(optJSONObject(it)?.optString("id").orEmpty()) }

    private fun JSONObject.ids(): Set<BookId> = keys().asSequence().mapNotNullTo(HashSet()) { BookId.parse(it) }

    // ---------------- backup ----------------
    /** The stored documents, keyed by name, as parsed JSON (for backup). */
    fun exportAll(): JSONObject {
        val out = JSONObject()
        for (k in ARRAY_KEYS) out.put(k, readArray(k))
        for (k in OBJECT_KEYS) out.put(k, readObject(k))
        return out
    }

    /**
     * Replaces the stored documents with those in [data]. Only known keys of the
     * right JSON type are taken, and of those only rows of a book with a valid ID or of a
     * folder; everything else is ignored. The two
     * [pageCounts] of a book [data] has none for stay: they are found out only as it is downloaded.
     */
    fun importAll(data: JSONObject) {
        change {
            val e = sp.edit()
            for (k in ARRAY_KEYS) data.optJSONArray(k)?.let { e.putString(k, sanitizeArray(k, it).toString()) }
            for (k in OBJECT_KEYS - KEY_PAGE_COUNTS) data.optJSONObject(k)?.let { e.putString(k, sanitizeObject(k, it).toString()) }
            e.apply()
            // By the history and hidden pages just stored.
            sp.edit().putString(KEY_PAGE_COUNTS, joinedCounts(data.optJSONObject(KEY_PAGE_COUNTS)).toString()).apply()
            publishNameCharsets()
        }
        replaced()
    }

    /** Tells the screens that the whole library is another one, as stored by now. */
    private fun replaced() = synchronized(LOCK) { generation++ }

    /** The page counts of books in [restored], and those noted here of the others. */
    private fun joinedCounts(restored: JSONObject?): JSONObject {
        val out = restored?.let { sanitizeObject(KEY_PAGE_COUNTS, it) } ?: JSONObject()
        val here = readObject(KEY_PAGE_COUNTS)
        val read = history().associateBy { it.id }
        for (k in here.keys()) {
            if (out.optJSONObject(k)?.let(PageCounts::of) != null) continue
            val id = BookId.parse(k) ?: continue
            here.optJSONObject(k)?.let(PageCounts::of)?.let { out.put(k, newCounts(id, it, read[id])) }
        }
        return out
    }

    /** Drops malformed rows so a hand-edited backup cannot break the lists later. */
    private fun sanitizeArray(key: String, arr: JSONArray): JSONArray {
        val out = JSONArray()
        for (i in 0 until arr.length()) {
            when (key) {
                KEY_FAVORITES -> arr.optString(i, "").takeIf { bookToken(it) != null || isFolderToken(it) }?.let { out.put(it) }
                KEY_READ, KEY_IGNORE_SEAMS, KEY_NO_REPACK -> BookId.parse(arr.optString(i, ""))?.let { out.put(it.hex) }
                else -> arr.optJSONObject(i)?.takeIf { BookId.parse(it.optString("id")) != null }?.let { out.put(it) }
            }
        }
        return out
    }

    /** Keeps only rows by book ID in documents kept by book, and those of a path in [KEY_BOOKS]. */
    private fun sanitizeObject(key: String, o: JSONObject): JSONObject {
        if (key !in BOOK_OBJECT_KEYS) return o
        val out = JSONObject()
        o.keys().forEach { k ->
            val id = BookId.parse(k) ?: return@forEach
            if (key == KEY_BOOKS && o.optJSONObject(k)?.optString("path").isNullOrEmpty()) return@forEach
            out.put(id.hex, o.get(k))
        }
        return out
    }

    // ---------------- helpers ----------------
    private fun parse(raw: String): JSONObject =
        try {
            JSONObject(raw)
        } catch (e: JSONException) {
            JSONObject()
        }

    private fun parseArray(raw: String): JSONArray =
        try {
            JSONArray(raw)
        } catch (e: JSONException) {
            JSONArray()
        }

    private fun readArray(key: String): JSONArray = parseArray(sp.getString(key, "[]") ?: "[]")

    private fun readObject(key: String): JSONObject = parse(sp.getString(key, "{}") ?: "{}")

    private fun readStringList(key: String): MutableList<String> {
        val arr = readArray(key)
        val out = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) arr.optString(i, "").takeIf { it.isNotEmpty() }?.let { out.add(it) }
        return out
    }

    private fun writeStringList(key: String, list: List<String>) {
        val arr = JSONArray()
        list.forEach { arr.put(it) }
        sp.edit().putString(key, arr.toString()).apply()
    }

    private fun readIds(key: String): MutableSet<BookId> = readStringList(key).mapNotNullTo(HashSet()) { BookId.parse(it) }

    private fun writeIds(key: String, ids: Collection<BookId>) = writeStringList(key, ids.map { it.hex })

    /** Stores [list], rows as [historyRows] gives them, latest first. Called under [LOCK]. */
    private fun writeHistory(list: List<HistoryItem>) {
        val stored = historyParsed?.stored?.replacedBy(list) ?: StoredRows(list, ::historyText)
        val text = stored.text
        // Before it is stored: [watchLists] tells of it at once, and what it calls reads the history.
        historyParsed = ParsedHistory(text, seenAt(), stored)
        sp.edit().putString(KEY_HISTORY, text).apply()
    }

    /** History row [h] as stored. */
    private fun historyText(h: HistoryItem): String = JSONObject()
        .put("id", h.id.hex).put("name", h.name)
        .put("page", h.page).put("total", h.total).put("time", h.time)
        .apply { if (h.again) put("again", true) }
        .apply { if (h.half) put("half", true) }
        .toString()

    private fun writeBookmarks(list: List<Bookmark>) {
        val arr = JSONArray()
        list.forEach { b ->
            arr.put(
                JSONObject().put("id", b.id.hex).put("name", b.name)
                    .put("page", b.page).put("note", b.note).put("time", b.time)
            )
        }
        sp.edit().putString(KEY_BOOKMARKS, arr.toString()).apply()
    }

    /** Where a book was last seen: its path and [BookLocation], and whether its size is noted ([sizes]). */
    data class Seen(val path: String, val location: String, val sized: Boolean = false)

    /** The history's rows as parsed from [text] or [stored] as that, with books where [seen]. */
    private class ParsedHistory(val text: String, val seen: Map<BookId, Seen>, val stored: StoredRows<HistoryItem>)

    /** A favorite: a folder at [path], or book [id] last seen at [path]. */
    data class Favorite(val path: String, val id: BookId?)

    /**
     * The pages books leave out by [BookId], and by the path each was last seen at ([seen]);
     * and the pages books were given as covers ([coverPage]), likewise. By ID they go by the version of
     * a book read last ([setPageCounts]), its [Other] one having its own; by path, by the one at that path.
     */
    class Hidden(
        val byId: Map<BookId, Set<Int>>,
        val byPath: Map<String, Set<Int>>,
        internal val seen: Map<BookId, Seen>,
        val covers: Map<BookId, Int> = emptyMap(),
        val coversByPath: Map<String, Int> = emptyMap(),
        private val others: Map<BookId, Other> = emptyMap()
    ) {
        /** What a book hides and its cover in its version not read last: the one [online], or its file. */
        class Other(val online: Boolean, val hidden: Set<Int>, val cover: Int?)

        /** True when no page is hidden and no cover given, and each book has one version: every book's cover is its first page. */
        fun isEmpty(): Boolean = byId.isEmpty() && covers.isEmpty() && others.isEmpty()

        /** True for a book whose file leaves out pages it is read from online. */
        fun hasTwo(id: BookId): Boolean = id in others

        /** The pages hidden in book [id], by place in its version read [online] or its file. */
        fun hiddenIn(id: BookId, online: Boolean): Set<Int> = other(id, online)?.hidden ?: byId[id].orEmpty()

        /** The page book [id] was given as cover, by place in its version read [online] or its file. */
        fun coverIn(id: BookId, online: Boolean): Int? {
            val other = other(id, online) ?: return covers[id]
            return other.cover
        }

        private fun other(id: BookId, online: Boolean): Other? = others[id]?.takeIf { it.online == online }
    }

    companion object {
        private const val FILE = "library"

        /** Favorites, newest first: folders by path, books by [tokenOf]. */
        private const val KEY_FAVORITES = "favorites"
        private const val KEY_READ = "read"
        private const val KEY_HISTORY = "history"
        private const val KEY_BOOKMARKS = "bookmarks"
        private const val KEY_SERIES = "series"
        private const val KEY_STATS = "stats"
        /** Books read; stored under its first name. */
        private const val STAT_BOOKS = "chapters"
        private const val KEY_ADJUST = "adjust"
        private const val KEY_HIDDEN = "hidden_pages"

        /** Books whose seams are ignored ([ignoresSeams]); stored under its first name. */
        private const val KEY_IGNORE_SEAMS = "no_merge"

        /** Books not to offer repacking again ([repackDeclined]). */
        private const val KEY_NO_REPACK = "no_repack"

        /** Books' own file name charsets ([nameCharset]). */
        private const val KEY_CHARSETS = "name_charsets"

        /** Books' answers to reading their tall pages as a strip ([tallStrip]), and folders' ([folderTallStrip]). */
        private const val KEY_TALL = "tall_strip"
        private const val KEY_TALL_FOLDERS = "tall_folders"
        private const val KEY_READ_FOLDERS = "read_folders"

        /** Books' own layouts, from the folders packed into them ([bookLayout]). */
        private const val KEY_BOOK_LAYOUTS = "book_layouts"

        /** The pages books were given as covers ([coverPage]), by book index. */
        private const val KEY_COVERS = "cover_pages"

        /** Books' own spread choices ([spreadOverrides]). */
        private const val KEY_SPREAD_PAGES = "spread_pages"

        /** Books' own "First page alone" ([firstPageAlone]). */
        private const val KEY_FIRST_ALONE = "first_alone"

        /** Books whose embedded data was read in ([embedSeeded]), each with the direction it gave the book ([DIR]). */
        private const val KEY_EMBEDDED = "embedded"
        private const val DIR = "dir"

        /** Books' own AI chains ([aiPicks]), and folders' ([folderAiPicks]): a model id or [AI_NONE] per step picked, and [AI_PAUSES]. */
        private const val KEY_AI = "ai_picks"
        private const val KEY_AI_FOLDERS = "ai_folder_picks"

        /** A step running no model in [KEY_AI] and [KEY_AI_FOLDERS]. */
        private const val AI_NONE = "none"

        /** [AiPicks.pauses] in [KEY_AI]. */
        private const val AI_PAUSES = "pauses"

        /** Folders suggested AI models were turned down for ([aiSuggestDeclined]). */
        private const val KEY_AI_DECLINED = "ai_declined_folders"

        /** Books' own default chains ([chainKind]), and folders' ([folderChainKind]): a [ChainKind.key]. */
        private const val KEY_AI_KINDS = "ai_kinds"
        private const val KEY_AI_KIND_FOLDERS = "ai_kind_folders"

        /** Between the notes of bookmarks joined on one page. */
        private const val NOTE_JOIN = "\n"

        /** Books whose file leaves out pages read online ([setPageCounts]): a [PageCounts], whether what is kept goes by the file's ([IN_FILE]), the pages hidden online that the file lacks ([HIDDEN_ONLINE]), the cover given online that the file has not or first ([COVER_ONLINE]), the spread choices for pages online that the file lacks ([SPREADS_ONLINE]), and while it is not known which pages are left out, the book page its place [CAME_FROM] and the one it [CAME_TO]. */
        private const val KEY_PAGE_COUNTS = "page_counts"
        private const val IN_FILE = "in_file"
        private const val HIDDEN_ONLINE = "hidden_online"
        private const val COVER_ONLINE = "cover_online"
        private const val SPREADS_ONLINE = "spreads_online"
        private const val CAME_FROM = "came_from"
        private const val CAME_TO = "came_to"

        /** Books marked Dropped ([setDropped]): when, and whether marking it first noted where it was seen ([DROP_SEEN]). */
        private const val KEY_DROPPED = "dropped"
        private const val DROP_TIME = "time"
        private const val DROP_SEEN = "seen"

        /** Folders' own Drop choices ([folderDrop]). */
        private const val KEY_DROP_FOLDERS = "drop_folders"

        /** Where each book with anything kept was last seen ([seenAt]). */
        private const val KEY_BOOKS = "books"

        /** A book's size in bytes, in its [KEY_BOOKS] entry. */
        private const val SIZE = "size"

        /** What a favorite book is stored as, before its ID's hex digits. */
        private const val BOOK_TOKEN = "id:"

        private const val MAX_DAYS = 3650
        private val ARRAY_KEYS = listOf(KEY_FAVORITES, KEY_READ, KEY_HISTORY, KEY_BOOKMARKS, KEY_IGNORE_SEAMS, KEY_NO_REPACK)
        private val OBJECT_KEYS = listOf(
            KEY_SERIES, KEY_STATS, KEY_ADJUST, KEY_HIDDEN, KEY_CHARSETS, KEY_BOOKS, KEY_TALL, KEY_TALL_FOLDERS, KEY_READ_FOLDERS, KEY_BOOK_LAYOUTS, KEY_AI,
            KEY_AI_KINDS, KEY_AI_KIND_FOLDERS, KEY_COVERS, KEY_SPREAD_PAGES, KEY_FIRST_ALONE, KEY_EMBEDDED, KEY_DROPPED, KEY_DROP_FOLDERS,
            KEY_AI_FOLDERS, KEY_AI_DECLINED, KEY_PAGE_COUNTS
        )

        /** Documents kept by folder path, re-pointed when the app moves a folder. */
        private val FOLDER_KEYS = listOf(KEY_SERIES, KEY_TALL_FOLDERS, KEY_READ_FOLDERS, KEY_AI_KIND_FOLDERS, KEY_DROP_FOLDERS, KEY_AI_FOLDERS, KEY_AI_DECLINED)

        /** What [embedDocuments] gives. */
        private val EMBED_KEYS = listOf(KEY_SERIES, KEY_BOOK_LAYOUTS, KEY_COVERS, KEY_SPREAD_PAGES, KEY_FIRST_ALONE, KEY_HIDDEN)

        /** Lists of book IDs. */
        private val ID_LIST_KEYS = listOf(KEY_READ, KEY_IGNORE_SEAMS, KEY_NO_REPACK)

        /** Documents kept by book ID. */
        private val BOOK_OBJECT_KEYS = setOf(KEY_ADJUST, KEY_HIDDEN, KEY_CHARSETS, KEY_BOOKS, KEY_TALL, KEY_BOOK_LAYOUTS, KEY_AI, KEY_AI_KINDS, KEY_COVERS, KEY_SPREAD_PAGES, KEY_FIRST_ALONE, KEY_EMBEDDED, KEY_DROPPED, KEY_PAGE_COUNTS)

        /** What [kept] reads: every document holding data kept by book, by ID in hex. */
        private val DATA_KEYS = listOf(
            KEY_FAVORITES, KEY_READ, KEY_HISTORY, KEY_BOOKMARKS, KEY_HIDDEN,
            KEY_IGNORE_SEAMS, KEY_NO_REPACK, KEY_ADJUST, KEY_CHARSETS, KEY_TALL, KEY_BOOK_LAYOUTS, KEY_AI, KEY_AI_KINDS, KEY_COVERS, KEY_SPREAD_PAGES,
            KEY_FIRST_ALONE, KEY_DROPPED
        )

        private val LOCK = Any()

        /** Counts replacements of the whole library ([importAll], [clearLibraryData]): screens holding books' data from before read it again. */
        @Volatile
        var generation = 0
            private set

        private fun tokenOf(id: BookId) = BOOK_TOKEN + id.hex

        private fun bookToken(token: String): BookId? = if (token.startsWith(BOOK_TOKEN)) BookId.parse(token.substring(BOOK_TOKEN.length)) else null

        private fun isFolderToken(token: String) = !token.startsWith(BOOK_TOKEN) && token.isNotEmpty()

        /** Where books were seen as [seenAt] parsed it last, with the text it was parsed from. */
        @Volatile
        private var seenParsed: Pair<String, Map<BookId, Seen>>? = null

        /** The history as [historyRows] parsed it or [writeHistory] stored it last. */
        @Volatile
        private var historyParsed: ParsedHistory? = null

        /** The stored hidden pages and covers [hiddenAll] parsed last, with the texts they were parsed from. */
        @Volatile
        private var hiddenParsed: Pair<List<String>, Hidden>? = null
    }
}
