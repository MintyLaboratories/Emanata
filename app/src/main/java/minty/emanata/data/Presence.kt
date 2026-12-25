package minty.emanata.data

import minty.emanata.net.RemoteException
import minty.emanata.net.Remotes
import java.io.File
import java.io.IOException

/** Whether a book or folder Favorites, History or Bookmarks list is where it was last seen. */
enum class Presence {
    PRESENT,

    /** Not there: gone from the device, from a share, or on a share removed from the app. */
    MISSING,

    /** Where it was cannot be reached now: a share offline or failing, a volume not mounted, the device without access to its files. */
    UNREACHABLE,

    /** Not known yet: on a share, before it is asked. */
    UNKNOWN
}

/**
 * Finds the [Presence] of items by path. [quick] never uses the network: a device item
 * by whether it exists, one on a volume not mounted, or not seen or not readable without access to files, as unreachable, one on a share removed
 * from the app as missing at once, one on a share failing now as unreachable, else from
 * what was last found there (a check made since nothing changed, its folder listed from
 * the share within [MEMO_MS], the stat kept, the listing of its folder kept). An item its folder does not
 * list is missing for sure only once its share says so ([World.listingTells]). What
 * [quick] cannot settle, [ask] asks the share for, off the main thread, a folder holding many
 * of the items once for all of them; its answer
 * stands until the app changes a share, its folder is listed again or [MEMO_MS] pass.
 */
class PresenceCheck(private val world: World, private val memo: Memo = Memo.shared) {

    /** What the check looks at; [live] for the device and the shares. */
    interface World {
        /** The share [path] is on; null on the device. */
        fun shareOf(path: String): String?

        /** True for share [id] still set up in the app. */
        fun shareKnown(id: String): Boolean

        /** True while share [id] counts as unreachable, without asking it. */
        fun shareUnreachable(id: String): Boolean

        /** True when a stat of [path] is kept. */
        fun statKept(path: String): Boolean

        /** The names in folder [path] as last listed; null when it never was. */
        fun namesKept(path: String): Set<String>?

        /** When folder [path] was last listed from its share, by [now]; null when it was not in this run. */
        fun listedAt(path: String): Long?

        /** True when something is at [path] on its share, asking it; throws when the share fails. */
        fun stat(path: String): Boolean

        /** True when a listing of folder [path] tells what is gone. */
        fun lists(path: String): Boolean = false

        /** True when what a listing of folder [path] leaves out is gone; else the user may only not be let read it. */
        fun listingTells(path: String): Boolean = false

        /** Lists folder [path] on its share, asking it, for [listedAt] and [namesKept] to tell of; throws when the share fails. */
        fun list(path: String) = Unit

        /** True when something is at device [path]. */
        fun exists(path: String): Boolean

        /** True when the app may read what is at device [path], asking Android anew. */
        fun readable(path: String): Boolean = true

        /** True when the app may see the files on the device ([StorageAccess]). */
        fun seesFiles(): Boolean = true

        /** True when the volume whose top folder is [root] is mounted. */
        fun mounted(root: String): Boolean

        /** [Remotes.changes]: what was found before it moved may be out of date. */
        fun changes(): Long

        /** Milliseconds, for how old an answer is. */
        fun now(): Long
    }

    /** [presence] found, [settled] when asking again now would tell nothing more. */
    data class Found(val presence: Presence, val settled: Boolean) {
        /** Missing for sure: what "Clear missing" takes. */
        val missing: Boolean get() = presence == Presence.MISSING && settled
    }

    /** Answers from shares by path, each kept for [MEMO_MS]. */
    class Memo {
        /** What the share told for a path, when the app's changes to shares were [changes], at [at]. */
        class Answer(val found: Found, val changes: Long, val at: Long)

        /** Oldest first. */
        private val answers = LinkedHashMap<String, Answer>()

        @Synchronized
        fun get(path: String): Answer? = answers[path]

        @Synchronized
        fun put(path: String, answer: Answer) {
            answers.remove(path)
            answers[path] = answer
            val oldest = answers.values.iterator()
            while (oldest.hasNext() && answer.at - oldest.next().at >= MEMO_MS) oldest.remove()
        }

        @Synchronized
        fun clear() = answers.clear()

        companion object {
            val shared = Memo()
        }
    }

    /** What [quick] looked up for one list, kept for its next items: folder listings, whether volumes are mounted, and the access to files. */
    class Seen {
        internal val names = HashMap<String, Set<String>?>()
        internal val mounted = HashMap<String, Boolean>()
        internal var seesFiles: Boolean? = null
    }

    /** The presence of [path] from what is known now; never asks a share. What it looks up goes in [seen], when given. */
    fun quick(path: String, seen: Seen? = null): Found {
        val id = world.shareOf(path) ?: return device(path, seen)
        if (!world.shareKnown(id)) return Found(Presence.MISSING, settled = true)
        val folder = path.substringBeforeLast('/')
        memo.get(path)?.let { a ->
            val listedSince = world.listedAt(folder)?.let { it >= a.at } == true
            if (a.changes == world.changes() && world.now() - a.at in 0 until MEMO_MS && !listedSince) return a.found
        }
        if (world.shareUnreachable(id)) return Found(Presence.UNREACHABLE, settled = true)
        val name = path.substringAfterLast('/')
        fun names() = if (seen != null) seen.names.getOrPut(folder) { world.namesKept(folder) } else world.namesKept(folder)
        // Its folder just listed from the share tells what is there as asking it would.
        if (justListed(folder)) {
            names()?.let { return if (name in it) Found(Presence.PRESENT, settled = true) else Found(Presence.MISSING, settled = world.listingTells(folder)) }
        }
        if (world.statKept(path)) return Found(Presence.PRESENT, settled = false)
        val names = names() ?: return Found(Presence.UNKNOWN, settled = false)
        return Found(if (name in names) Presence.PRESENT else Presence.MISSING, settled = false)
    }

    private fun justListed(folder: String): Boolean = world.listedAt(folder)?.let { world.now() - it in 0 until MEMO_MS } == true

    /** True when [found] for [path] is to be asked of its share ([stat]). */
    fun asks(path: String, found: Found): Boolean = !found.settled && world.shareOf(path) != null

    /**
     * What to ask shares ([ask]) for the presence of [paths], in their order: many items of one folder are one
     * question, unless the folder was just listed or held far more when last listed. Blocking: listings kept may be read.
     */
    fun questions(paths: List<String>): List<List<String>> {
        val listed = paths.groupBy(::folderOf).filter { (folder, inside) ->
            // Where a listing tells all, asking for one item costs the share a listing too.
            world.lists(folder) && !justListed(folder) && if (world.listingTells(folder)) inside.size > 1
            else inside.size >= LIST_FROM && (world.namesKept(folder)?.size ?: 0) <= inside.size * ENTRIES_PER_ITEM
        }
        val asked = HashSet<String>()
        return paths.mapNotNull { path ->
            val inside = listed[folderOf(path)] ?: return@mapNotNull listOf(path)
            inside.takeIf { asked.add(folderOf(path)) }
        }
    }

    /**
     * The presence of the items of [question], one of [questions], asked of their share: one by itself, several as
     * their folder lists them now. Those it does not tell of are left out, to be asked for one by one. Blocking.
     */
    fun ask(question: List<String>): Map<String, Found> {
        question.singleOrNull()?.let { return mapOf(it to stat(it)) }
        val folder = folderOf(question.first())
        val changes = world.changes()
        var gone = world.listingTells(folder)
        val names = try {
            world.list(folder)
            // Null for a listing that left anything out.
            world.listedAt(folder)?.let { world.namesKept(folder) }
        } catch (e: IOException) {
            // Nothing is in a folder not there.
            gone = true
            emptySet<String>().takeIf { e is RemoteException && e.reason == RemoteException.Reason.MISSING }
        } ?: return emptyMap()
        val (there, not) = question.partition { it.substringAfterLast('/') in names }
        val told = there.associateWith { Found(Presence.PRESENT, settled = true) } +
            (if (gone) not else emptyList()).associateWith { Found(Presence.MISSING, settled = true) }
        for ((path, found) in told) memo.put(path, Memo.Answer(found, changes, world.now()))
        return told
    }

    private fun folderOf(path: String): String = path.substringBeforeLast('/')

    /** The presence of [path], on a share, asked of the share; unreachable when it fails. Blocking. */
    fun stat(path: String): Found {
        val changes = world.changes()
        val found = try {
            Found(if (world.stat(path)) Presence.PRESENT else Presence.MISSING, settled = true)
        } catch (e: IOException) {
            return Found(Presence.UNREACHABLE, settled = true)
        }
        memo.put(path, Memo.Answer(found, changes, world.now()))
        return found
    }

    private fun device(path: String, seen: Seen?): Found {
        val volume = BookLocation.volumeRoot(path)
        if (volume != null) {
            val mounted = if (seen != null) seen.mounted.getOrPut(volume) { world.mounted(volume) } else world.mounted(volume)
            if (!mounted) return Found(Presence.UNREACHABLE, settled = true)
        }
        val there = world.exists(path)
        val sees = seen?.seesFiles ?: world.seesFiles().also { seen?.seesFiles = it }
        // Without the access Android tells of names all the same; the app's own files, and those it made, are read without it.
        val found = when {
            there && (sees || world.readable(path)) -> Presence.PRESENT
            sees -> Presence.MISSING
            else -> Presence.UNREACHABLE
        }
        return Found(found, settled = true)
    }

    companion object {
        /** How long an answer from a share, or a listing of a folder there, stands while the app changes nothing there. */
        const val MEMO_MS = 10 * 60_000L

        /** Questions asked of shares at once by one listing. */
        const val LANES = 4

        /** From how many items on a folder is listed once instead of asking for each: over SMB listing one takes about as many requests as asking for two items, over WebDAV one large answer. */
        const val LIST_FROM = 8

        /** How many entries a folder may list for each item asked for in it: about what a share sends in the time of one more answer. */
        const val ENTRIES_PER_ITEM = 32

        /** The device and the shares as they are; [seesFiles] tells whether the app may see the device's files. */
        fun live(seesFiles: () -> Boolean): PresenceCheck = PresenceCheck(object : World by LiveWorld {
            override fun seesFiles(): Boolean = seesFiles()
        })
    }

    internal object LiveWorld : World {
        override fun shareOf(path: String): String? = Remotes.idOf(path)

        override fun shareKnown(id: String): Boolean = Remotes.share(id) != null

        override fun shareUnreachable(id: String): Boolean = Remotes.unreachable(id)

        override fun statKept(path: String): Boolean = Remotes.cachedStat(path) != null

        // A catalog's list does not tell what is gone; its own answer ([stat]) costs little.
        override fun namesKept(path: String): Set<String>? = if (Remotes.isCatalog(path)) null else Remotes.cachedNames(path)

        override fun listedAt(path: String): Long? = if (Remotes.isCatalog(path)) null else Remotes.listedAt(path)

        override fun stat(path: String): Boolean = Remotes.stat(path) != null

        override fun lists(path: String): Boolean = !Remotes.isCatalog(path)

        override fun listingTells(path: String): Boolean = Remotes.listingTells(path)

        override fun list(path: String) {
            Remotes.list(path)
        }

        override fun exists(path: String): Boolean = File(path).exists()

        // Any folder in shared storage opens without the access, only without the books in it.
        override fun readable(path: String): Boolean = File(path).let { it.canRead() && !(it.isDirectory && StorageAccess.guards(path)) }

        override fun mounted(root: String): Boolean = File(root).list() != null

        override fun changes(): Long = Remotes.changes

        override fun now(): Long = Remotes.clock()
    }
}
