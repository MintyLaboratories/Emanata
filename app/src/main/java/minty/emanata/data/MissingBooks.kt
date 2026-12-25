package minty.emanata.data

import minty.emanata.net.RemoteFile
import minty.emanata.net.RemoteStat
import minty.emanata.net.Remotes
import minty.emanata.util.Formats
import minty.emanata.util.HiddenNames
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * "Forget missing books": finds the books [library] keeps data for that no reachable
 * location holds any more. Every location is walked for archives and PDFs; a file the
 * [BookIds] index knows at its size and time costs no read, and an unknown one is hashed
 * only when its size is that of a book still missing (a Book ID holds its file's size), or
 * when such a book's size is not known and its location can be reached.
 * Books not found so are looked for where last seen ([lanes] at a time, as are the unknown
 * files hashed): loose images, and books in hidden folders or outside every location.
 * A book found anywhere reachable notes where ([Library.seenAll]);
 * one last seen in a location that cannot be reached now (a share offline, storage not
 * mounted, a listing that failed, one that went away meanwhile, the device and its drives while the app may not see their
 * files, [seesFiles]) is left be, the location named in [Result.skipped].
 * Blocking; stops, returning null, once [alive] turns false.
 */
class MissingBooks(
    private val library: Library,
    private val locations: List<Location>,
    private val alive: () -> Boolean = { true },
    private val progress: (Progress) -> Unit = {},
    private val lanes: Int = LANES,
    private val seesFiles: Boolean = true
) {
    /** A place books are kept: [key] as [BookLocation] names it, [name] as shown, [root] its top folder. */
    data class Location(val key: String, val name: String, val root: String)

    /**
     * How far the scan is: in [location], [folders] folders and [books] books seen so far;
     * then, once every location is walked, [checked] of [checking] books and files looked at.
     */
    data class Progress(val location: String, val folders: Int, val books: Int, val checked: Int = 0, val checking: Int = 0)

    /**
     * Why a book is listed: [GONE] from where it was last seen, a [CHANGED] file there now, one
     * there that could not be read ([UNREAD]), last seen in a folder on a share listed as a link, which
     * is not walked ([LINKED]), maybe a file found elsewhere that could not be read ([ELSEWHERE]), or no place known ([UNKNOWN]).
     */
    enum class Why { GONE, CHANGED, UNREAD, LINKED, ELSEWHERE, UNKNOWN }

    /** A book kept for, found nowhere: its [id], where it was last [seen] (null when not known), what is [kept] for it, [why]. */
    data class Missing(val id: BookId, val seen: Library.Seen?, val kept: Library.Kept, val why: Why = Why.GONE)

    /**
     * What a scan found: [missing] books, of which those [ticked] are ticked for forgetting
     * by default: books gone from where they were seen, and only when every location was
     * reached ([complete]); the names of the locations [skipped]. Those last seen in one of the
     * [bare] locations are not: a share or card with no book left may be a drive not mounted at its server.
     */
    data class Result(val missing: List<Missing>, val skipped: List<String>, val found: Int, val bare: Set<String> = emptySet()) {
        val complete: Boolean get() = skipped.isEmpty()

        fun ticked(book: Missing): Boolean = complete && book.why == Why.GONE && !inBare(book)

        /** Whether [book] was last seen in one of the [bare] locations. */
        fun inBare(book: Missing): Boolean = book.seen?.location in bare
    }

    /** A folder to walk, inside folders told apart by what they hold: their [Listing.mark]s ([above]). */
    private class Folder(val path: String, val above: List<Int>)

    /** What a folder holds: its [entries]; two folders on a share holding the same have one [mark]. */
    private class Listing(val entries: List<Listed>, val mark: Int = 0)

    /** A file found by the walk. */
    private class Entry(val path: String, val size: Long, val modified: Long)

    /**
     * What a second look ([again]) at books listed found: those [missing] still, as they are now, and
     * the names of the locations not reached this time ([skipped]). Of the rest, each is
     * there again, last seen in one of those, or nothing is kept for it any more.
     */
    class Again(val missing: List<Missing>, val skipped: List<String>)

    /** What is at a book's last-seen path: a file or not, and its ID; null for a file that could not be [read], or for another than the book. */
    private class AtPath(val present: Boolean, val id: BookId?, val read: Boolean = true)

    /** Folders on shares listed as links, which the walk leaves out. */
    private val links: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private var folders = 0
    private var books = 0

    /** The names in the folders on shares this look listed whole ([entriesOf]). */
    private val names = ConcurrentHashMap<String, ListedNames>()

    /** Folders on shares this look asked for, and whether the share said that nothing is there ([isGone]). */
    private val gone = ConcurrentHashMap<String, Boolean>()

    /** Folders on shares the second look ([again]) asks for before the books last seen in them. */
    @Volatile
    private var crowded: Set<String> = emptySet()

    fun run(): Result? {
        val kept = library.kept()
        if (kept.isEmpty()) return Result(emptyList(), emptyList(), 0)
        val seen = library.seenAt()
        // An online catalog is not walked: its books are left be, silently.
        val wanted = kept.keys.filterNotTo(HashSet()) { id -> seen[id]?.let { Remotes.isCatalog(it.path) } == true }
        val foundAt = HashMap<BookId, String>()
        val unknown = ArrayList<Entry>()
        val reached = HashSet<String>()
        val bare = HashSet<String>()
        val failed = ArrayList<Location>()
        BookIds.load()

        for (location in locations) {
            if (!alive()) return null
            val files = (if (seesFiles || Remotes.isRemote(location.root)) walk(location) else null) ?: run {
                if (!alive()) return null
                failed += location
                null
            } ?: continue
            reached += location.key
            if (files.isEmpty() && location.key != BookLocation.DEVICE) bare += location.key
            for (f in files) {
                val id = BookIds.known(f.path, f.size, f.modified)
                when {
                    id == null -> unknown += f
                    id in wanted -> if (id !in foundAt || seen[id]?.path == f.path) foundAt[id] = f.path
                }
            }
        }

        // A location not reached: one whose listing failed, or storage not mounted now. A
        // path on the device's own storage outside every location is looked at where it is,
        // as is a share removed from the app (nothing is there).
        val failedKeys = failed.mapTo(HashSet()) { it.key }
        fun skipped(s: Library.Seen) = s.location in failedKeys ||
            (s.location != BookLocation.DEVICE && s.location !in reached && !isRemovedShare(s.location))

        // Looked at where last seen: loose images, books outside every location or where the
        // walk did not go (hidden folders).
        val atSeen = (wanted - foundAt.keys).filter { id -> seen[id]?.let { !skipped(it) } == true }
        // Unknown files of the size of a book still missing may be it; any may be, where its size is not known. One
        // left be in any case has none read for that alone.
        val sizes = library.sizes() + BookIds.sizesOf(wanted)
        fun maybe(): List<Entry> {
            val left = wanted - foundAt.keys
            if (left.any { id -> id !in sizes && seen[id]?.let { FolderReads.isLooseImage(it.path) || skipped(it) } != true }) return unknown
            val known = left.mapNotNullTo(HashSet()) { sizes[it] }
            return unknown.filter { it.size in known }
        }
        val maybe = maybe()
        val checking = atSeen.size + maybe.size
        var checked = 0
        fun step(n: Int = 1) {
            checked += n
            progress(Progress("", folders, books, checked, checking))
        }
        val changed = HashSet<BookId>()
        // Those whose own path holds a file that could not be read.
        val unsure = HashSet<BookId>()
        // The locations that went away since they were walked, and the sizes of files that could not be read.
        val lost = HashSet<String>()
        val unread = HashSet<Long>()

        if (checking > 0) {
            step(0)
            val pool = pool()
            try {
                val there = atSeen.map { id -> pool.submit(Callable { atPath(seen.getValue(id).path) }) }
                for ((i, f) in there.withIndex()) {
                    val at = await(f) ?: return null
                    val id = atSeen[i]
                    when {
                        at !is AtPath -> seen.getValue(id).location.let {
                            lost += it
                            failedKeys += it
                        }
                        at.id == id -> foundAt[id] = seen.getValue(id).path
                        !at.read -> unsure += id
                        at.present -> changed += id
                    }
                    step()
                }
                val files = maybe()
                step(maybe.size - files.size)
                val all = AtomicBoolean(foundAt.keys.containsAll(wanted))
                val ids = files.map { e -> pool.submit(Callable { if (all.get()) null else BookIds.find(Remotes.file(e.path)) }) }
                for ((i, f) in ids.withIndex()) {
                    val id = await(f) ?: return null
                    if (id !is BookId) {
                        unread += files[i].size
                    } else if (id in wanted && id !in foundAt) {
                        foundAt[id] = files[i].path
                        if (foundAt.keys.containsAll(wanted)) all.set(true)
                    }
                    step()
                }
            } finally {
                pool.shutdownNow()
            }
        }
        failed += locations.filter { it.key in lost }

        library.seenAll(foundAt.filter { (id, path) -> seen[id]?.path != path }.map { (id, path) -> BookRef(id, path) })

        val missing = ArrayList<Missing>()
        val skippedNames = LinkedHashSet<String>()
        failed.forEach { skippedNames += it.name }
        for (id in wanted - foundAt.keys) {
            val s = seen[id]
            if (s == null) {
                missing += Missing(id, null, kept.getValue(id), Why.UNKNOWN)
                continue
            }
            if (skipped(s)) {
                skippedNames += nameOf(s.location)
                continue
            }
            val why = when {
                id in changed -> Why.CHANGED
                id in unsure -> Why.UNREAD
                links.any { s.path.startsWith("$it/") } -> Why.LINKED
                !FolderReads.isLooseImage(s.path) && (sizes[id]?.let { it in unread } ?: unread.isNotEmpty()) -> Why.ELSEWHERE
                else -> Why.GONE
            }
            missing += Missing(id, s, kept.getValue(id), why)
        }
        missing.sortWith(compareBy({ it.seen == null }, { it.seen?.path?.lowercase() }))
        return Result(missing, skippedNames.toList(), foundAt.size, bare)
    }

    /**
     * Looks once more at [listed], books [run] found missing maybe long ago: each where it was
     * last seen by now, asking its share anew, and what is kept for it. Blocking.
     */
    fun again(listed: List<Missing>): Again {
        names.clear()
        gone.clear()
        val seen = library.seenAt()
        crowded = listed.mapNotNull { seen[it.id]?.path }.filter { Remotes.isRemote(it) }
            .groupingBy(::folderOf).eachCount().filterValues { it >= FOLDER_FROM }.keys
        val skipped = LinkedHashSet<String>()
        val still = HashMap<BookId, Why>()
        val pool = pool()
        try {
            crowded.filter(Remotes::listingTells).map { folder -> pool.submit(Callable { entriesOf(folder) }) }.forEach { await(it) }
            val there = listed.map { book -> seen[book.id]?.let { s -> pool.submit(Callable { lookAgain(book.id, s.path) }) } }
            for ((book, f) in listed.zip(there)) {
                val at = if (f == null) AtPath(false, null) else await(f)
                when {
                    at !is AtPath -> skipped += nameOf(seen.getValue(book.id).location)
                    at.id == book.id -> Unit
                    // What could not be read went since: it may have been the book, moved.
                    !at.present -> still[book.id] = if (book.why == Why.UNREAD) Why.ELSEWHERE else book.why
                    else -> still[book.id] = if (at.read) Why.CHANGED else Why.UNREAD
                }
            }
        } finally {
            pool.shutdownNow()
        }
        // Read last: a book may have been opened during the look.
        val kept = library.kept()
        val now = library.seenAt()
        return Again(listed.mapNotNull { book -> still[book.id]?.let { why -> kept[book.id]?.let { Missing(book.id, now[book.id], it, why) } } }, skipped.toList())
    }

    /** [atPath] for book [id]; throws for one on the device while its files cannot be seen. An online catalog's is taken to be there. */
    private fun lookAgain(id: BookId, path: String): AtPath {
        if (Remotes.isCatalog(path)) return AtPath(true, id)
        if (!seesFiles && !Remotes.isRemote(path)) throw IOException("No access to $path")
        return atPath(path)
    }

    private fun pool() = Executors.newFixedThreadPool(lanes) { r -> Thread(r, "missing-books").apply { isDaemon = true } }

    /** The name of the location [key], as shown: a volume not among [locations] by its own. */
    private fun nameOf(key: String): String = locations.firstOrNull { it.key == key }?.name ?: key.removePrefix(BookLocation.VOLUME_PREFIX)

    /**
     * What [f] gave once done ([Unit] for nothing, or when it failed); null when no longer
     * [alive] first.
     */
    private fun await(f: Future<*>): Any? {
        while (true) {
            if (!alive()) return null
            try {
                return f.get(POLL_MS, TimeUnit.MILLISECONDS) ?: Unit
            } catch (e: TimeoutException) {
                // Still at it.
            } catch (e: ExecutionException) {
                return Unit
            }
        }
    }

    /** True for [key], a share's location, of a share removed from the app: never reachable again. */
    private fun isRemovedShare(key: String): Boolean =
        key.startsWith(BookLocation.SHARE_PREFIX) && Remotes.share(key.removePrefix(BookLocation.SHARE_PREFIX)) == null

    /** What is at [path]: whether a file is, and its ID when it can be read. Throws when its share does not tell, or its drive is away. */
    private fun atPath(path: String): AtPath {
        val file = Remotes.file(path)
        val shared = (file as? RemoteFile)?.takeIf { !Remotes.isOrphan(path) }
        val there = if (shared != null) asked(shared)?.isDirectory == false else file.isFile
        if (there) {
            try {
                return AtPath(true, BookIds.of(file))
            } catch (e: BookIds.NotInPlaceException) {
                // Not the file the index knew there.
                return AtPath(true, null)
            } catch (e: IOException) {
                // The file's trouble alone, or its share or drive went: asked again, that tells.
                if (if (shared != null) shared.fresh() != null else file.isFile) return AtPath(true, null, read = false)
            }
        }
        BookLocation.volumeRoot(path)?.let { if (File(it).list() == null) throw IOException("Not mounted: $it") }
        return AtPath(false, null)
    }

    /** True when the share says that nothing is at [folder], asked once a look; false when it refuses to tell. */
    private fun isGone(folder: String): Boolean = gone.computeIfAbsent(folder) {
        try {
            Remotes.stat(it) == null
        } catch (e: IOException) {
            false
        }
    }

    /**
     * The stat of [file] as this look listed its folder, else asked for now; null when nothing is there. Unless
     * its listings tell ([Remotes.listingTells]), only the share's own answer does what is gone: that for a
     * folder counts for all in it.
     */
    private fun asked(file: RemoteFile): RemoteStat? {
        val top = Remotes.rootOf(Remotes.idOf(file.path)!!)
        var at = file.path
        while (at != top) {
            when (names[folderOf(at)]?.has(at.substringAfterLast('/'))) {
                false -> return if (Remotes.listingTells(at) || at != file.path && isGone(at)) null else file.fresh()
                true -> return (if (at == file.path) Remotes.cachedStat(at) else null) ?: file.fresh()
                null -> at = folderOf(at)
            }
        }
        val folder = folderOf(file.path)
        return if (folder in crowded && isGone(folder)) null else file.fresh()
    }

    /** The entries of [folder], on a share, its [names] kept unless it left anything out. */
    private fun entriesOf(folder: String): List<RemoteFile> = Remotes.list(folder).also { files ->
        if (Remotes.listedAt(folder) != null) names[folder] = ListedNames(files.mapTo(HashSet()) { it.name })
    }

    private fun folderOf(path: String): String = path.substringBeforeLast('/')

    /**
     * Every archive and PDF below [location]'s root, its folders listed [lanes] at a time, level
     * by level; hidden books and folders are left out. Null when a listing failed, or once not [alive].
     */
    private fun walk(location: Location): List<Entry>? {
        val out = ArrayList<Entry>()
        var level = listOf(Folder(location.root, emptyList()))
        val pool = pool()
        try {
            while (level.isNotEmpty()) {
                if (!alive()) return null
                val listed = try {
                    pool.invokeAll(level.map { folder -> Callable { list(folder, top = folder.path == location.root) } }).map { it.get() }
                } catch (e: ExecutionException) {
                    return null
                }
                val next = ArrayList<Folder>()
                for ((folder, listing) in level.zip(listed)) {
                    val above = folder.above + listing.mark
                    for (e in listing.entries) {
                        if (e.isDir) {
                            // App folders hold no library; hidden ones are looked for where last seen.
                            if (!e.name.startsWith(".") && !(e.name == "Android" && folder.path == location.root)) next += Folder(e.path, above)
                        } else if (!HiddenNames.isHidden(e.name, Remotes.isRemote(e.path)) && Formats.typeOf(e.name).let { it == EntryType.ARCHIVE || it == EntryType.PDF }) {
                            out += Entry(e.path, e.size, e.modified)
                        }
                    }
                }
                folders += level.size
                progress(Progress(location.name, folders, books + out.size))
                level = next
            }
        } finally {
            pool.shutdownNow()
        }
        books += out.size
        return out
    }

    /** One entry of a folder. */
    private class Listed(val path: String, val name: String, val isDir: Boolean, val size: Long, val modified: Long)

    /**
     * What [folder] holds, the [top] of a location or not; throws when a share's
     * folder or a location's top cannot be listed (a device folder below it that cannot be
     * is taken as empty). What is listed as a symbolic link is left out. Samba lists a link to a folder
     * as that folder: it is walked, unless it leads back to one it is in, so a loop cannot hang the walk.
     */
    private fun list(folder: Folder, top: Boolean): Listing {
        val dir = folder.path
        if (Remotes.isRemote(dir)) {
            val found = entriesOf(dir).mapNotNull { f -> f.stat()?.let { f.path to it } }
            val mark = found.mapTo(HashSet()) { (_, s) -> s.copy(created = 0) }.hashCode()
            if (mark in folder.above && Remotes.isLink(dir)) return Listing(emptyList())
            for ((path, s) in found) if (s.isLink && s.isDirectory) links += path
            return Listing(found.filter { (_, s) -> !s.isLink }.map { (path, s) -> Listed(path, s.name, s.isDirectory, s.size, s.modified) }, mark)
        }
        val files = File(dir).listFiles() ?: if (top) throw IOException("Cannot list $dir") else return Listing(emptyList())
        return Listing(files.mapNotNull { f ->
            if (Files.isSymbolicLink(f.toPath())) return@mapNotNull null
            val stat = FileStat.of(f)
            Listed(f.path, f.name, stat.isDirectory, stat.size, stat.lastModified)
        })
    }

    companion object {
        /** Folders listed at once: a share answers several requests in flight. */
        const val LANES = 4

        /** From how many books last seen in a folder on a share a second look asks for the folder first. */
        private const val FOLDER_FROM = 4

        /** How often a wait for a book being looked at checks whether the scan was canceled. */
        private const val POLL_MS = 100L

        /** [roots], the storage mounted and the shares (online catalogs left out), as the locations to scan. */
        fun locations(roots: List<StorageRoot>): List<Location> = roots.filter { it.kind != StorageRoot.Kind.CATALOG }.map { Location(BookLocation.of(it.path), it.name, it.path) }
    }
}
