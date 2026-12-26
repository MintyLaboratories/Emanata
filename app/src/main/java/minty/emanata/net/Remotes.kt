package minty.emanata.net

import android.content.ContentResolver
import android.content.Context
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Looper
import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.asContextElement
import minty.emanata.catalog.CatalogFs
import minty.emanata.catalog.Catalogs
import minty.emanata.data.BookId
import minty.emanata.reader.BitmapUtils
import minty.emanata.util.Timing
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.nio.channels.Channels
import kotlin.coroutines.CoroutineContext

/**
 * Network shares as the app's paths see them: share `id` is the folder `/net/id`,
 * with the share's files below it. Paths there make [RemoteFile]s ([file]); this
 * keeps one [RemoteFs] per share, remembers what listings found ([cachedStat]), and
 * fails fast, without touching the network, while offline, for a while after a share
 * could not be reached, and after a share turned the sign-in down until it is edited
 * ([changed]) or the user retries ([retry]).
 */
object Remotes {
    /** The folder every share's root sits in. */
    const val TOP = "/net"
    private const val PREFIX = "$TOP/"

    /** How long a share that could not be reached is not tried again unasked. */
    const val QUIET_MS = 10_000L

    /** The first run a stream read to its end fetches ([wholeStream]). */
    const val STREAM_START_BYTES = 1 shl 20

    /** How long a share's sleeping disk may take to spin up before its first answer. */
    const val SPIN_UP_MS = 20_000L

    /** [answerMs] unless the settings say otherwise: outlasts a [SPIN_UP_MS] with room to spare. */
    const val DEFAULT_ANSWER_MS = 30_000L

    /**
     * How long a request to a share waits for an answer, or for more of one, before the
     * share counts as gone: connecting, signing in, listing, stating and reading alike.
     * Set from the settings; a connection made with another value is made anew.
     */
    @Volatile
    var answerMs: Long = DEFAULT_ANSWER_MS

    private const val MAX_STATS = 4096

    /** The shares to serve; [init] reads them from the [ShareStore]. */
    @Volatile
    private var source: () -> List<Share> = { emptyList() }

    /** What reads folders other apps serve ([DocFs]); set by [init]. */
    @Volatile
    var resolver: ContentResolver? = null

    /** Makes the file system of a share; tests stand in fakes. */
    @Volatile
    var connector: (Share) -> RemoteFs = ::connect

    /** Where the app keeps its files, for what catalogs keep of their books; null in tests that keep none. */
    @Volatile
    private var filesDir: File? = null

    /** The file system of [share], by how it is reached. */
    fun connect(share: Share): RemoteFs = when (val p = share.path) {
        is DavUrl -> DavFs(share)
        is SharePath -> SmbFs(share)
        is CatalogAddress -> Catalogs.connect(share, p, filesDir ?: throw RemoteException(RemoteException.Reason.UNREACHABLE, "No files folder"))
        is DocTree -> DocFs(resolver ?: throw RemoteException(RemoteException.Reason.UNREACHABLE, "No resolver"), Uri.parse(p.uri))
    }

    /** True while the device has a network at all. */
    @Volatile
    var online: () -> Boolean = { true }

    /** True on the main thread, where the network is never touched. */
    @Volatile
    var onMainThread: () -> Boolean = { false }

    /** The clock failures are timed by, in milliseconds. */
    @Volatile
    var clock: () -> Long = { System.nanoTime() / 1_000_000 }

    private var shares: List<Share>? = null
    private val open = HashMap<String, RemoteFs>()
    private val failedAt = HashMap<String, Long>()
    private val refused = HashMap<String, RemoteException>()

    /**
     * One party asking shares, such as the reader, its requests timed apart from everyone
     * else's ([silentFor]): its reads, listings and stats waiting for an answer, and since
     * when they had none.
     */
    class Asker {
        private var count = 0
        private var since = 0L

        @Synchronized
        internal fun start(now: Long) {
            if (count++ == 0) since = now
        }

        @Synchronized
        internal fun end(now: Long) {
            since = now
            count--
        }

        /** Part of an answer came: silent again from [now]. */
        @Synchronized
        internal fun heard(now: Long) {
            if (count > 0) since = now
        }

        @Synchronized
        internal fun silentAt(now: Long): Long = if (count > 0) (now - since).coerceAtLeast(0) else 0
    }

    /** Whose requests the current thread makes ([askingAs]). */
    private val asker = ThreadLocal<Asker?>()

    private val stats = object : LinkedHashMap<String, RemoteStat>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, RemoteStat>) = size > MAX_STATS
    }

    /** When each folder was last listed from its share ([list]), by [clock]. */
    private val listedAt = object : LinkedHashMap<String, Long>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>) = size > MAX_STATS
    }

    /**
     * Counts the changes the app made to shares and their settings: what was found on a
     * share before the count last moved may be out of date.
     */
    @Volatile
    var changes = 0L
        private set

    /** Folder listings as last found ([cachedList]); on disk once [init] names where. */
    @Volatile
    private var listings = Listings(null)

    /** Serves the shares stored for [context]'s app, checking the network through its connectivity service. */
    fun init(context: Context) {
        val app = context.applicationContext
        val store = ShareStore(app)
        val connectivity = app.getSystemService(ConnectivityManager::class.java)
        resolver = app.contentResolver
        filesDir = app.filesDir
        source = { store.all() }
        online = { connectivity == null || runCatching { connectivity.activeNetwork != null }.getOrDefault(true) }
        onMainThread = { runCatching { Looper.getMainLooper().thread === Thread.currentThread() }.getOrDefault(false) }
        listings = Listings(Listings.dirIn(app.cacheDir))
        changed(null)
    }

    /** Serves [list] through [fs], online, as if from a background thread, listings kept in [listingsDir]; for tests. */
    @VisibleForTesting
    fun serve(list: List<Share>, listingsDir: File? = null, fs: (Share) -> RemoteFs) = serve({ list }, listingsDir, fs)

    /** Serves the shares [list] gives at each [changed]; for tests. */
    @VisibleForTesting
    fun serve(list: () -> List<Share>, listingsDir: File? = null, fs: (Share) -> RemoteFs) {
        source = list
        listings = Listings(listingsDir)
        connector = fs
        online = { true }
        onMainThread = { false }
        clock = { System.nanoTime() / 1_000_000 }
        answerMs = DEFAULT_ANSWER_MS
        ShareSpeeds.reset()
        changed(null)
    }

    fun rootOf(id: String): String = PREFIX + id

    /** True for a path on a share. */
    fun isRemote(path: String): Boolean = path.startsWith(PREFIX) && path.length > PREFIX.length

    /** The id of the share [path] is on; null off shares. */
    fun idOf(path: String): String? = if (isRemote(path)) path.substring(PREFIX.length).substringBefore('/') else null

    /** [path] below its share's root, `/`-separated; empty for the root. */
    fun relOf(path: String): String = path.substring(PREFIX.length).substringAfter('/', "").trim('/')

    /**
     * A [File] for [path]: a [RemoteFile] on a share, else a plain one. Without
     * [askNetwork], a share's file states what is remembered or guessed, never asking.
     */
    fun file(path: String, askNetwork: Boolean = true): File =
        if (isRemote(path)) RemoteFile(path.trimEnd('/'), askNetwork = askNetwork) else File(path)

    @Synchronized
    fun shares(): List<Share> = shares ?: source().also { shares = it }

    fun share(id: String): Share? = shares().firstOrNull { it.id == id }

    /**
     * True for a path on a share the app reaches over the network itself: not one in a folder
     * another app serves ([ShareKind.DOCUMENTS]), whose network use is left to that app.
     */
    fun overNetwork(path: String): Boolean = idOf(path)?.let(::overNetworkId) ?: false

    /** True for a path in an online catalog ([ShareKind.isCatalog]): its folders open on their own screen, and hold no files to change. */
    fun isCatalog(path: String): Boolean = idOf(path)?.let { share(it)?.kind?.isCatalog } == true

    private fun overNetworkId(id: String): Boolean = share(id)?.kind != ShareKind.DOCUMENTS

    /**
     * True for a path on a share that knows an item by its folder's listing alone ([DocFs]): what a whole one leaves
     * out is gone. Others may leave out of listings what the user may not read, and say so when asked for it.
     */
    fun listingTells(path: String): Boolean = idOf(path)?.let(::share)?.kind == ShareKind.DOCUMENTS

    /** False for a path on a share set not to load thumbnails ([Share.thumbnails]). */
    fun thumbnails(path: String): Boolean = idOf(path)?.let { share(it)?.thumbnails } ?: true

    /** True for a path on a share that was removed from the app: nothing is there any more. */
    fun isOrphan(path: String): Boolean = idOf(path)?.let { share(it) == null } == true

    /**
     * Forgets what was held for share [id] (every share when null): its connection,
     * findings, failures and listings. A share changed in nothing that reaching it takes
     * (its address, user, password and whether to encrypt), or not at all, keeps all but its failures. What share
     * [id]'s reads measured ([ShareSpeeds]) holds only while it is known to be reached the same
     * way: not after an edit made while the shares were not loaded. Tells [NetPolicy] in the end:
     * a share's speed setting may have changed.
     */
    fun changed(id: String?) {
        try {
            forgetShares(id)
        } finally {
            NetPolicy.changed()
        }
    }

    private fun forgetShares(id: String?) {
        val closing = ArrayList<RemoteFs>()
        var forget = false
        synchronized(this) {
            changes++
            val before = shares?.firstOrNull { it.id == id }
            shares = null
            val now = id?.let(::share)
            if (id != null && before != null && sameWay(before, now)) {
                retry(id)
                return
            }
            if (id != null) ShareSpeeds.forget(id)
            forget = id != null
            if (id == null) {
                closing += open.values
                open.clear()
                failedAt.clear()
                refused.clear()
                stats.clear()
                listedAt.clear()
            } else {
                open.remove(id)?.let { closing += it }
                failedAt.remove(id)
                refused.remove(id)
                val root = rootOf(id)
                stats.keys.removeAll { it == root || it.startsWith("$root/") }
                listedAt.keys.removeAll { it == root || it.startsWith("$root/") }
            }
        }
        for (fs in closing) runCatching { fs.close() }
        if (forget && id != null) listings.forget(id)
    }

    /** True when [b] is reached as [a] is: the same address, user and password, encrypted or not alike. */
    private fun sameWay(a: Share, b: Share?): Boolean =
        b != null && a.path == b.path && a.user == b.user && a.password == b.password && a.passwordLost == b.passwordLost && a.encrypt == b.encrypt

    /**
     * True while share [id] counts as unreachable: offline (not a folder another app
     * serves, which may need no network), or it failed less than [QUIET_MS] ago.
     */
    @Synchronized
    fun unreachable(id: String): Boolean {
        if (!online() && share(id)?.kind != ShareKind.DOCUMENTS) return true
        val at = failedAt[id] ?: return false
        return clock() - at < QUIET_MS
    }

    /** True while share [id] is known to fail: it counts as [unreachable], or turned the app down or could not be reached and did not answer since, nor was told to [retry]. */
    @Synchronized
    fun failed(id: String): Boolean = unreachable(id) || id in failedAt || id in refused || share(id)?.let { it.passwordLost || it.addressLost } == true

    /** Lets the next call to share [id] try the network again at once, signing in again after a refusal. */
    @Synchronized
    fun retry(id: String) {
        failedAt.remove(id)
        refused.remove(id)
        open[id]?.retry()
    }

    @Synchronized
    fun cachedStat(path: String): RemoteStat? = if (isRoot(path)) ROOT else stats[path]

    /** Drops the stat kept for [path], so the next [stat] asks the share. */
    fun forgetStat(path: String) = remember(path, null)

    @Synchronized
    private fun remember(path: String, stat: RemoteStat?) {
        if (stat == null) stats.remove(path) else stats[path] = stat
    }

    /** Remembers [stat] for [path] only when none is: a kept one never replaces a newer one. */
    @Synchronized
    private fun rememberIfUnknown(path: String, stat: RemoteStat) {
        if (path !in stats) stats[path] = stat
    }

    /** The name of the folder at [path] as shown: a share's root by the share's. */
    private fun shownName(path: String): String = if (isRoot(path)) share(idOf(path)!!)?.name.orEmpty() else path.substringAfterLast('/')

    private fun isRoot(path: String) = isRemote(path) && relOf(path).isEmpty()

    /**
     * The entries of the folder at [path], their stats remembered; names no file can
     * have (empty, `.`, `..`, or holding `/`, `\` or NUL) are left out. Throws when
     * the share fails, or gives nothing of a folder it can't list whole. [unread] hears the names left out,
     * and those of entries the server tells nothing of, or the folder's own ([itself]) for one without a name and for a
     * folder that did not come whole: with any, the listing does not tell what is gone ([listedAt]). Of a
     * folder that did not come whole, what was listed before is kept beside what came ([cachedList]). When [eager], asked even while
     * the share counts as unreachable.
     */
    fun list(path: String, eager: Boolean = false, unread: ((name: String, itself: Boolean) -> Unit)? = null): List<RemoteFile> {
        val base = path.trimEnd('/')
        var whole = true
        var cut = false
        val leftOut = { name: String ->
            whole = false
            if (name == RemoteFs.ITSELF) cut = true
            val itself = name.isEmpty() || name == RemoteFs.ITSELF
            unread?.invoke(if (itself) shownName(base) else name, itself)
            Unit
        }
        val all = Timing.span("share list") { call(path, eager) { fs -> asked { fs.list(relOf(path), leftOut) } } }
        if (cut && all.isEmpty()) throw RemoteException(RemoteException.Reason.UNREACHABLE, "Not listed: $path", oneFile = true)
        val (found, unnamed) = all.partition { isName(it.name) }
        for (e in unnamed) if (e.name != "." && e.name != "..") leftOut(e.name)
        val names = if (cut) found.mapTo(HashSet()) { it.name } else emptySet()
        listings.put(base, if (cut) found + listings.get(base).orEmpty().filter { it.name !in names } else found)
        synchronized(this) { if (whole) listedAt[base] = clock() else listedAt -= base }
        return filesOf(base, found, fresh = true)
    }

    /** When the folder at [path] was last listed from its share in this run, by [clock]; null when it was not, or left anything out. */
    @Synchronized
    fun listedAt(path: String): Long? = listedAt[path.trimEnd('/')]

    /**
     * The entries of the folder at [path] as last listed, in memory or on disk, with the
     * stats they had then (remembered only where none is); null when it never was. Never
     * asks the network.
     */
    fun cachedList(path: String): List<RemoteFile>? {
        val base = path.trimEnd('/')
        val id = idOf(base) ?: return null
        if (share(id) == null) return null
        return listings.get(base)?.let { filesOf(base, it, fresh = false) }
    }

    /** The names in the folder at [path] as last listed ([cachedList]); null when it never was. Never asks the network. */
    fun cachedNames(path: String): Set<String>? {
        val base = path.trimEnd('/')
        val id = idOf(base) ?: return null
        if (share(id) == null) return null
        return listings.get(base)?.mapTo(HashSet()) { it.name }
    }

    /** Forgets every folder listing kept ([cachedList]), on disk too. */
    fun clearListings() = listings.clear()

    /** True when the folder at [path] was listed before ([cachedList]). Never asks the network. */
    fun isListed(path: String): Boolean {
        val base = path.trimEnd('/')
        return idOf(base)?.let(::share) != null && listings.get(base) != null
    }

    private fun filesOf(base: String, found: List<RemoteStat>, fresh: Boolean): List<RemoteFile> = found.map { s ->
        val child = "$base/${s.name}"
        if (fresh) remember(child, s) else rememberIfUnknown(child, s)
        RemoteFile(child, s)
    }

    private fun isName(name: String): Boolean =
        name.isNotEmpty() && name != "." && name != ".." && name.none { it == '/' || it == '\\' || it == '\u0000' }

    /** What is at [path] now; null when nothing is. Throws when the share fails. When [eager], asked even while it counts as unreachable. */
    fun stat(path: String, eager: Boolean = false): RemoteStat? {
        if (isRoot(path)) return ROOT
        return Timing.span("share stat") { call(path, eager) { fs -> asked { fs.stat(relOf(path)) } } }.also { remember(path, it) }
    }

    /** True when the folder at [path] is a link ([RemoteFs.isLink]). */
    fun isLink(path: String): Boolean = !isRoot(path) && call(path) { fs -> fs.isLink(relOf(path)) }

    /**
     * Opens the file at [path], when [eager] even while its share counts as unreachable; opened
     * for an [Asker] ([askingAs]), its reads are that asker's from any thread.
     */
    fun open(path: String, eager: Boolean = false): RemoteInput = Timing.span("share open") {
        call(path, eager) { fs ->
            val by = asker.get()
            val input = asked(by) { fs.open(relOf(path)) }
            // A catalog lists sizes it is not sure of; opening the book tells, and the catalog's record keeps it.
            if (isCatalog(path)) synchronized(this) { stats[path]?.takeIf { !it.isDirectory && it.size < 0 }?.let { stats[path] = it.copy(size = input.length) } }
            heard(idOf(path)!!, by, input)
        }
    }

    /** [input], its reads timed for [by] ([silentFor]); its [background] reads only heard by [by]. */
    private class Asked(private val by: Asker, private val input: RemoteInput) : RemoteInput by input {
        override val background: RemoteInput = Heard(by, input)

        override fun <T> awaiting(block: () -> T): T = asked(by) { block() }

        override fun read(position: Long, buffer: ByteArray, offset: Int, count: Int): Int =
            asked(by) { input.read(position, buffer, offset, count) }

        override fun readFully(position: Long, buffer: ByteArray, offset: Int, count: Int, heard: () -> Unit): Int =
            asked(by) {
                input.readFully(position, buffer, offset, count) {
                    by.heard(clock())
                    heard()
                }
            }
    }

    /** [input] for background work: its answers are heard by [by] while [by] waits on something, never counted as its requests. */
    private class Heard(private val by: Asker, private val input: RemoteInput) : RemoteInput by input {
        override fun readFully(position: Long, buffer: ByteArray, offset: Int, count: Int, heard: () -> Unit): Int =
            input.readFully(position, buffer, offset, count) {
                by.heard(clock())
                heard()
            }

        override val background: RemoteInput get() = this
    }

    /** [input], a file on share [shareId], its reads measuring the share's speed ([ShareSpeeds]). */
    private class Measured(override val shareId: String, private val input: RemoteInput) : RemoteInput by input {
        override fun read(position: Long, buffer: ByteArray, offset: Int, count: Int): Int =
            timed(count, here = input.holds(position, 1)) { input.read(position, buffer, offset, count) }

        override fun readFully(position: Long, buffer: ByteArray, offset: Int, count: Int, heard: () -> Unit): Int =
            timed(count, here = input.holds(position, count)) { input.readFully(position, buffer, offset, count, heard) }

        override val background: RemoteInput get() = input.background.let { if (it === input) this else Measured(shareId, it) }

        /**
         * Runs [block], a read of [count] bytes: a long one counts toward throughput, a short one toward first-byte latency,
         * unless answered from what is [here] already. A long one counts all the same: its bytes came in the time of the read
         * that fetched them ahead. Blocked as [call] blocks.
         */
        private inline fun timed(count: Int, here: Boolean, block: () -> Int): Int {
            blockIfMetered(shareId)
            val bulk = count >= SpeedMeter.BULK_BYTES
            val short = count <= SpeedMeter.SHORT_BYTES
            if (here && short) return block()
            val meter = ShareSpeeds.meter(shareId)
            if (bulk) meter.bulkStarted() else if (short) meter.shortStarted()
            val start = ShareSpeeds.clock()
            var got = -1
            try {
                got = block()
                return got
            } finally {
                if (bulk) meter.bulkEnded(got.coerceAtLeast(0).toLong())
                else if (short) meter.shortEnded(if (got > 0) ShareSpeeds.clock() - start else null)
                ShareSpeeds.measured(shareId)
            }
        }
    }

    /** Runs [block], a request to a share, counting it as [by]'s waiting for an answer until it returns or fails. */
    private inline fun <T> asked(by: Asker? = asker.get(), block: () -> T): T {
        by ?: return block()
        by.start(clock())
        try {
            return block()
        } finally {
            by.end(clock())
        }
    }

    /** Makes the coroutine it is added to ask shares as [by]: its requests, and those of the files it opens. */
    fun askingAs(by: Asker): CoroutineContext.Element = asker.asContextElement(by)

    /** Runs [block] asking shares as [by] ([askingAs]); for tests, which block. */
    internal fun <T> askingAs(by: Asker, block: () -> T): T {
        val before = asker.get()
        asker.set(by)
        try {
            return block()
        } finally {
            asker.set(before)
        }
    }

    /**
     * How long, in [clock] milliseconds, a read, listing or stat [by] made has waited with
     * nothing answered since; 0 while it asks nothing. Requests of others, to the same
     * share too, never count.
     */
    fun silentFor(by: Asker): Long = by.silentAt(clock())

    /**
     * Runs [block] on catalog share [id], as reading its books is run: not while the network rules, or an
     * earlier failure, forbid it. A failure [aside] does not make the share count as unreachable.
     */
    fun <T> catalog(id: String, aside: Boolean = false, block: (CatalogFs) -> T): T = call(rootOf(id), aside = aside) { fs ->
        val catalog = fs as? CatalogFs ?: throw RemoteException(RemoteException.Reason.UNKNOWN_SHARE)
        val before = catalog.relisted
        try {
            block(catalog)
        } finally {
            // What it keeps of its books tells them anew, without a request.
            if (catalog.relisted != before) forgetStatsUnder(rootOf(id))
        }
    }

    @Synchronized
    private fun forgetStatsUnder(root: String) {
        stats.keys.removeAll { it.startsWith("$root/") }
    }

    /** What [block] knows of catalog share [id] without asking the network; null when it is none, or cannot be opened. */
    fun <T> keptIn(id: String, block: (CatalogFs) -> T?): T? = quietly(rootOf(id)) { fs -> (fs as? CatalogFs)?.let(block) }

    /** True when the book at [path] has its pages apart from its file ([pages]). Asks nothing. */
    fun hasPages(path: String): Boolean = quietly(path) { it.hasPages(relOf(path)) } ?: false

    /** False when [path] is a catalog's book of pages only, with no file to copy, send or convert ([RemoteFs.hasFile]). Asks nothing. */
    fun hasFile(path: String): Boolean = quietly(path) { it.hasFile(relOf(path)) } ?: true

    /** How many pages the book at [path] is listed with; -1 when not told. Asks nothing. */
    fun pageCount(path: String): Int = quietly(path) { it.pageCount(relOf(path)) } ?: -1

    /** What stands for the contents of the book at [path] where its file cannot be read ([RemoteFs.identity]). Asks nothing. */
    fun identity(path: String): String? = quietly(path) { it.identity(relOf(path)) }

    /** Notes that the file of catalog book [path] has Book ID [id], as a copy of it told ([RemoteFs.copied]). */
    fun copied(path: String, id: BookId) {
        quietly(path) { it.copied(relOf(path), id) }
    }

    /** The books read on from one to the next around the one at [path], as known ([RemoteFs.siblings]). Asks nothing. */
    fun siblings(path: String): List<String>? = quietly(path) { fs -> fs.siblings(relOf(path)) }?.map { rootOf(idOf(path)!!) + "/" + it }

    /**
     * Asks the catalog for more of the list the book at [path] is the last one known of
     * ([RemoteFs.listOn]); true when [siblings] may tell more than before. When that fails, what is
     * known has to do: the catalog's books are read on all the same.
     */
    fun listOn(path: String): Boolean {
        if (!isCatalog(path)) return false
        var more = false
        runCatching {
            catalog(idOf(path)!!, aside = true) { fs ->
                val before = fs.relisted
                try {
                    fs.listOn(relOf(path))
                } finally {
                    more = fs.relisted != before
                }
            }
        }
        // The book open now stays known by all that opening it told.
        if (more) runCatching { if (cachedStat(path) == null) stat(path) }
        return more
    }

    /** What [block] knows of the catalog book at [path] without asking; null off catalogs, or while its catalog cannot be opened. */
    private fun <T> quietly(path: String, block: (RemoteFs) -> T?): T? {
        if (!isCatalog(path)) return null
        return try {
            block(fsOf(idOf(path)!!))
        } catch (e: RemoteException) {
            null
        }
    }

    /** The pages of the book at [path] served apart from its file, asked for as reads of a file are ([open]); null where they are not. */
    fun pages(path: String): RemotePages? = Timing.span("share pages") {
        val by = asker.get()
        when (val p = call(path) { fs -> asked(by) { fs.pages(relOf(path)) } }) {
            is RemotePages.Zip -> RemotePages.Zip(heard(idOf(path)!!, by, p.input))
            is RemotePages.Each -> RemotePages.Each(p.count, p.ext) { i -> call(path) { asked(by) { p.read(i) } } }
            null -> null
        }
    }

    /** [input] on share [id] measuring its speed, its reads those of [by]. */
    private fun heard(id: String, by: Asker?, input: RemoteInput): RemoteInput = Measured(id, input).let { if (by == null) it else Asked(by, it) }

    /** False when the file at [path] can be read only front to back ([RemoteFs.seekable]). */
    fun seekable(path: String): Boolean = call(path, asks = false) { it.seekable(relOf(path)) }

    /** Opens the file at [path] as a stream from its start, each read asking for what it asks; for a few bytes. One whose length is not told comes as [stream]. */
    fun inputStream(path: String): InputStream = try {
        RemoteInputStream(open(path))
    } catch (e: LengthUnknown) {
        stream(path)
    }

    /**
     * Opens the file at [path] as a stream read to its end, as a copy reads it: in growing
     * runs from [STREAM_START_BYTES], the next fetched while one is read ([RemoteChannel]); one
     * whose length is not told, as it comes ([stream]).
     */
    fun wholeStream(path: String): InputStream = try {
        Channels.newInputStream(RemoteChannel(open(path), minBlock = STREAM_START_BYTES, toEnd = true))
    } catch (e: LengthUnknown) {
        stream(path)
    }

    /** The file at [path] as its share sends it, from its start to its end: for one whose length is not told ([LengthUnknown]). Blocked as [call] blocks. */
    fun stream(path: String): InputStream {
        val id = idOf(path)
        val input = Timing.span("share stream") { call(path) { fs -> asked { fs.stream(relOf(path)) } } }
        return object : FilterInputStream(input) {
            override fun read(): Int {
                blockIfMetered(id!!)
                return super.read()
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                blockIfMetered(id!!)
                return super.read(b, off, len)
            }
        }
    }

    /** The whole file at [path], asked for at once ([RemoteInput.readFully]), or as it comes ([stream]) when its length is not told; for small files such as loose images. */
    fun readBytes(path: String): ByteArray = try {
        open(path)
    } catch (e: LengthUnknown) {
        return stream(path).use { BitmapUtils.readCapped(it) }
    }.use { input ->
        require(input.length <= Int.MAX_VALUE - 8) { "Too large: $path" }
        val bytes = ByteArray(input.length.toInt())
        var n = 0
        while (n < bytes.size) {
            val r = input.readFully(n.toLong(), bytes, n, bytes.size - n)
            if (r < 0) break
            n += r
        }
        if (n == bytes.size) bytes else bytes.copyOf(n)
    }

    /** Fails when the share of [path] cannot hold anything of its name ([RemoteFs.checkName]). Never asks the network. */
    fun checkName(path: String) {
        idOf(path)?.let { fsOf(it).checkName(relOf(path)) }
    }

    /** Makes the folder [path]; fails when anything is there. */
    fun mkdir(path: String) {
        try {
            Timing.span("share mkdir") { call(path) { it.mkdir(relOf(path)) } }
        } finally {
            changedAt(path)
        }
    }

    /** Writes [length] bytes from [input] as the new file [path] ([RemoteFs.create]). */
    fun create(path: String, input: InputStream, length: Long) {
        try {
            Timing.span("share create") { call(path) { it.create(relOf(path), input, length) } }
        } finally {
            changedAt(path)
        }
    }

    /** Sets when the file at [path] was modified ([RemoteFs.setModified]). */
    fun setModified(path: String, time: Long) {
        try {
            Timing.span("share time") { call(path) { it.setModified(relOf(path), time) } }
        } finally {
            changedAt(path)
        }
    }

    /**
     * Renames or moves [from] to [to] on the same share; fails when anything is at [to]. When
     * [eager], tried even while the share counts as unreachable.
     */
    fun rename(from: String, to: String, eager: Boolean = false) {
        require(idOf(from) != null && idOf(from) == idOf(to)) { "Not on one share: $from, $to" }
        require(!isRoot(from) && !isRoot(to)) { "Not renaming a share" }
        try {
            Timing.span("share rename") { call(from, eager) { it.rename(relOf(from), relOf(to)) } }
        } finally {
            changedAt(from)
            changedAt(to)
        }
    }

    /** Deletes the file or folder at [path], with everything inside; never a share's root. */
    fun delete(path: String) {
        require(!isRoot(path)) { "Not deleting a share" }
        try {
            Timing.span("share delete") { call(path) { it.delete(relOf(path)) } }
        } finally {
            changedAt(path)
        }
    }

    /**
     * Deletes the file or folder at [path], left behind by a failure: tried even while the
     * share counts as unreachable, as the failure may have made it so.
     */
    fun discard(path: String) {
        require(!isRoot(path)) { "Not deleting a share" }
        try {
            Timing.span("share discard") { call(path, eager = true) { it.delete(relOf(path)) } }
        } finally {
            changedAt(path)
        }
    }

    /** Deletes the file, link or empty folder at [path] ([RemoteFs.remove]). */
    fun remove(path: String) = removing(path) { it.remove(relOf(path)) }

    /** Deletes the file at [path], just found to be one ([RemoteFs.removeFile]). */
    fun removeFile(path: String) = removing(path) { it.removeFile(relOf(path)) }

    private fun removing(path: String, block: (RemoteFs) -> Unit) {
        require(!isRoot(path)) { "Not deleting a share" }
        try {
            Timing.span("share remove") { call(path) { block(it) } }
        } finally {
            changedAt(path)
        }
    }

    /** Copies file [from] to the new file [to] on the share's server itself; false when it cannot ([RemoteFs.copy]). */
    fun copy(from: String, to: String, progress: (Long) -> Unit): Boolean {
        require(idOf(from) != null && idOf(from) == idOf(to)) { "Not on one share: $from, $to" }
        try {
            return Timing.span("share copy") { call(from) { it.copy(relOf(from), relOf(to), progress) } }
        } finally {
            changedAt(to)
        }
    }

    /** Forgets what was found and read at and below [path], and the kept listings of its folder and of itself. */
    private fun changedAt(path: String) {
        val base = path.trimEnd('/')
        // A file put there may have the size and time of the one before.
        FileEnds.forget(base)
        synchronized(this) {
            changes++
            stats.keys.removeAll { it == base || it.startsWith("$base/") }
        }
        listings.drop(base)
        base.substringBeforeLast('/', "").takeIf { isRemote(it) }?.let { listings.drop(it) }
    }

    /** Free and total bytes of share [id]; null when it does not say. Throws when it fails. */
    fun space(id: String): Pair<Long, Long>? = Timing.span("share space") { call(rootOf(id)) { it.space() } }

    /**
     * Runs [block] on [path]'s share; when [eager], even while it counts as unreachable, its own memory
     * of failing too. Failing [aside], the share does not count as unreachable for it. Without [asks],
     * [block] may tell without asking the share: its end is no answer of it.
     */
    private fun <T> call(path: String, eager: Boolean = false, aside: Boolean = false, asks: Boolean = true, block: (RemoteFs) -> T): T {
        val id = idOf(path) ?: throw RemoteException(RemoteException.Reason.UNKNOWN_SHARE)
        synchronized(this) { refused[id] }?.let { throw RemoteException(it.reason, it.message, it, lasting = true) }
        // A password that could not be opened is never tried: signing in with a wrong one could lock the account.
        if (share(id)?.passwordLost == true) throw RemoteException(RemoteException.Reason.DENIED, "Password to enter again", lasting = true)
        if (share(id)?.addressLost == true) throw RemoteException(RemoteException.Reason.DENIED, "Address to enter again", lasting = true)
        blockIfMetered(id)
        if (!eager && unreachable(id)) throw RemoteException(RemoteException.Reason.UNREACHABLE)
        // Never from the main thread: a caller there gets what is remembered, or a guess.
        if (onMainThread()) throw RemoteException(RemoteException.Reason.UNREACHABLE, "Network on the main thread")
        val fs = fsOf(id)
        if (eager) fs.retry()
        return try {
            block(fs).also { if (asks) answered(id) }
        } catch (e: RemoteException) {
            synchronized(this) {
                if (e.lasting) refused[id] = e
                else if (e.reason == RemoteException.Reason.UNREACHABLE && !e.oneFile && !aside) failedAt[id] = clock()
            }
            throw e
        }
    }

    /** Forgets that share [id] failed, once it no longer counts as unreachable for it: an answer to a call made before does not end that. */
    @Synchronized
    private fun answered(id: String) {
        if (failedAt[id]?.let { clock() - it >= QUIET_MS } == true) failedAt.remove(id)
    }

    /**
     * Fails while nothing may use the network ([NetPolicy.blocksAll]), on share [id]; folders other
     * apps serve are left to their app, which may serve them from the device.
     */
    private fun blockIfMetered(id: String) {
        if (NetPolicy.blocksAll() && overNetworkId(id)) throw RemoteException(RemoteException.Reason.METERED)
    }

    @Synchronized
    private fun fsOf(id: String): RemoteFs {
        open[id]?.let { return it }
        val share = share(id) ?: throw RemoteException(RemoteException.Reason.UNKNOWN_SHARE)
        return connector(share).also { open[id] = it }
    }

    /** A share's root: always a folder, known without asking. */
    private val ROOT = RemoteStat("", isDirectory = true, size = 0, modified = 0, created = 0)
}
