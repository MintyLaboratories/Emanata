package minty.emanata.files

import android.content.Context
import androidx.annotation.VisibleForTesting
import minty.emanata.net.ChangeRefused
import minty.emanata.net.RemoteException
import minty.emanata.net.Remotes
import minty.emanata.net.ServerFailure
import minty.emanata.util.FileUtils
import minty.emanata.util.HiddenNames
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.CancellationException

/**
 * Writes finished books to shares. A book is uploaded under `~<its name>` ([stage]), read
 * back and compared, then renamed into place ([Staged.commit]); what it replaces is set aside
 * until then and deleted last, so the old book or the new one is whole on the share at every
 * step. Each file made is in the [journal] first: what the app stopping, or the share going,
 * leaves behind is put right when its folder is next listed or written to ([recover]), or
 * about to go elsewhere ([recoverUnder]). Only files the journal names and whose bytes match
 * it are ever deleted. Blocking; [alive] going false cancels an upload, never a commit;
 * [progress] hears bytes written and read back.
 */
class ShareUpload(
    private val journal: UploadJournal,
    private val spaceOf: (String) -> FileSpace = FileSpaces::of,
    private val alive: () -> Boolean = { true },
    private val progress: (done: Long, total: Long) -> Unit = { _, _ -> },
    /** Waits between tries to put right what a failure left. */
    private val pause: (Long) -> Unit = waiting,
    private val now: () -> Long = System::currentTimeMillis
) {
    /** A book on a share as it was when it was read, its CRC-32 where known: the one a new file may replace. */
    data class Original(val size: Long, val modified: Long, val crc: Long? = null)

    /** A folder [check] tried: whether it lets files be deleted, and the longest name tried there, in characters and in bytes. */
    private class Tried(val deletes: Boolean, val chars: Int, val bytes: Int)

    /** The folders [check] tried. */
    private val folders = HashMap<String, Tried>()

    /**
     * Fails when folder [dir] would not take a book [name] of [bytes], before anything is read
     * or converted for it: once per folder, an empty file is made there, renamed and deleted,
     * and leftovers of earlier uploads are put right. With [replaces] that file gets a name as
     * long as the book there is set aside under, and is made again for a longer one. True when
     * files there can be deleted too, which replacing a book takes.
     */
    fun check(dir: String, name: String, bytes: Long, replaces: Boolean = false): Boolean {
        val space = spaceOf(dir)
        val renamed = if (replaces) asLongAsAside(name) else name
        val nameBytes = renamed.toByteArray().size
        val before = folders[dir]
        if (before == null) recover(journal, space, dir, now = now())
        val fits = before != null && (!replaces || !before.deletes || renamed.length <= before.chars && nameBytes <= before.bytes)
        val deletable = if (fits) {
            before.deletes
        } else {
            probe(space, dir, name, renamed).also {
                folders[dir] = Tried(it, maxOf(renamed.length, before?.chars ?: 0), maxOf(nameBytes, before?.bytes ?: 0))
            }
        }
        val free = try {
            space.free(dir)
        } catch (e: RemoteException) {
            // A share may keep its free space to itself.
            if (e.reason == RemoteException.Reason.UNREACHABLE || e.reason == RemoteException.Reason.METERED) throw e
            null
        } catch (e: IOException) {
            null
        }
        if (free != null && free < bytes) throw ChangeRefused(ChangeRefused.Why.FULL)
        return deletable
    }

    /** [name] made as long, with [HiddenNames.UPLOAD], as the name [Staged.commit] sets it aside under; a long one, cut short there, as it is. */
    private fun asLongAsAside(name: String): String {
        if (FileUtils.aside(name) != name) return name
        val more = Transfer.sideName(name, Transfer.KEPT, now().toString(36)).length - HiddenNames.UPLOAD.length - name.length
        val stem = name.substringBeforeLast('.')
        return stem + "-".repeat(more) + name.removePrefix(stem)
    }

    private fun probe(space: FileSpace, dir: String, name: String, renamed: String): Boolean {
        val made = leftover(space, dir)
            ?: create(space, dir, name, UploadJournal.Content.EMPTY) { path -> space.create(path, ByteArray(0).inputStream(), 0, 0) }
        var moved: UploadJournal.Entry? = null
        try {
            val second = claim(space, dir, renamed, UploadJournal.Content.EMPTY).also { moved = it }
            if (!space.rename(made.part, second.part)) throw IOException("Could not rename ${made.part}")
            drop(made)
            return try {
                space.remove(second.part)
                drop(second)
                true
            } catch (e: IOException) {
                val refused = e is ChangeRefused || e is RemoteException && e.reason == RemoteException.Reason.DENIED
                if (!refused) throw e
                // The empty file stays, hidden and in the journal: used again, and deleted if the share lets it later.
                release(second)
                false
            }
        } catch (e: Throwable) {
            putRight(space, made)
            moved?.let { putRight(space, it) }
            throw e
        }
    }

    /** The empty file an earlier [check] could not delete from [dir], claimed to try the share with again; null when there is none. */
    private fun leftover(space: FileSpace, dir: String): UploadJournal.Entry? = journal.entries().firstOrNull { entry ->
        if (entry.content.length != 0L || Transfer.parentOf(entry.part) != dir.trimEnd('/')) return@firstOrNull false
        if (!synchronized(busy) { busy.add(entry.part) }) return@firstOrNull false
        val there = try {
            space.stat(entry.part)
        } catch (e: Throwable) {
            release(entry)
            throw e
        }
        (there != null && !there.isDirectory && !there.isLink && there.size == 0L).also { if (!it) release(entry) }
    }

    /**
     * Uploads [local] to folder [dir] of a share as `~`[name], hidden there, reads it back and
     * compares it, and gives it [local]'s modification time where the share lets it; a failure
     * deletes it again. End what it returns with [Staged.commit] or
     * [Staged.discard].
     */
    fun stage(local: File, dir: String, name: String): Staged {
        val space = spaceOf(dir)
        val content = UploadJournal.Content.of(DeviceSpace, local.path)
        val total = content.length * 2
        var done = 0L
        fun checked(input: InputStream) = CheckedInput(input, ::checkAlive) { n ->
            done += n
            progress(done, total)
        }
        var crc = 0L
        val entry = create(space, dir, name, content) { path ->
            done = 0
            progress(0, total)
            val read = checked(local.inputStream())
            read.use { space.create(path, it, content.length, local.lastModified()) }
            if (read.count != content.length) throw FileProblem(FileProblem.Kind.CHANGED, name)
            crc = read.crc
        }
        try {
            checkAlive()
            checkSize(space, entry.part, content.length, name)
            val back = checked(space.open(entry.part))
            back.use { it.drain() }
            if (back.count != content.length || back.crc != crc) throw FileProblem(FileProblem.Kind.DIFFERS, name)
            try {
                space.setModified(entry.part, local.lastModified())
            } catch (e: IOException) {
                // The share's own time stays.
            }
            checkAlive()
        } catch (e: Throwable) {
            putRight(space, entry)
            throw e
        }
        return Staged(space, dir, name, entry)
    }

    /** A book complete on its share under a hidden name. */
    inner class Staged internal constructor(private val space: FileSpace, private val dir: String, private val name: String, private var entry: UploadJournal.Entry) {
        /** Where it is until it is in place. */
        val path: String get() = entry.part

        /** False while it is not known what a failed [commit] left on the share: [recover] then puts it right once the share is back. */
        val settled: Boolean get() = journal.entries().none { it.id == entry.id }

        /**
         * Gives the book its name, or [name]; where it ended up. Over the book there when
         * [over] is given: only while that is still as [over] tells. Something else by that
         * name fails it with [FileWork.NameTaken], the upload kept for another name; any other
         * failure deletes the upload and leaves the book there as it was, or, with the share
         * gone, does so once the share is back ([recover]).
         */
        fun commit(over: Original? = null, name: String = this.name): String {
            val target = Transfer.child(dir, name)
            if (over == null) {
                try {
                    if (space.stat(target) != null) throw FileWork.NameTaken(name)
                    if (!space.rename(entry.part, target)) throw IOException("Could not rename ${entry.part}")
                    checkSize(space, target, entry.content.length, name)
                } catch (e: Throwable) {
                    if (e is FileWork.NameTaken) throw e
                    // The rename may have been made and only its answer lost.
                    if (!placed(target)) {
                        // Another device took the name just now.
                        if (e is ChangeRefused && e.why == ChangeRefused.Why.TAKEN) throw FileWork.NameTaken(name)
                        putRight(space, entry)
                        throw e
                    }
                }
                drop(entry)
                return target
            }
            val aside = try {
                if (folders[dir]?.deletes == false) throw ChangeRefused(ChangeRefused.Why.NO_DELETE)
                checkOriginal(target, over, name)
                checkSize(space, entry.part, entry.content.length, name)
                Transfer.claimSideName(space, dir, name, Transfer.KEPT, now().toString(36))
            } catch (e: Throwable) {
                putRight(space, entry)
                throw e
            }
            try {
                replace(target, aside, over, name)
            } finally {
                Transfer.release(listOf(aside))
            }
            return target
        }

        private fun replace(target: String, aside: String, over: Original, name: String) {
            try {
                entry = entry.copy(target = target, aside = aside).also(journal::put)
                if (!space.rename(target, aside)) throw IOException("Could not set $target aside")
                val set = space.stat(aside)
                // Another book took the place of the one checked, just before it was set aside.
                if (set == null || set.size != over.size || set.modified != over.modified && !holds(aside, over)) throw FileProblem(FileProblem.Kind.ALTERED, name)
                if (!space.rename(entry.part, target)) throw IOException("Could not rename ${entry.part}")
                checkSize(space, target, entry.content.length, name)
            } catch (e: Throwable) {
                if (putRight(space, entry) != Outcome.NEW) throw e
                return
            }
            // The new book is in place; the old one, last.
            if (putRight(space, entry) == Outcome.OLD) throw FileProblem(FileProblem.Kind.ALTERED, name)
        }

        /** Whether the file at [path] is [original] by its bytes: some servers give a renamed file a new time. */
        private fun holds(path: String, original: Original): Boolean {
            val crc = original.crc ?: return false
            return CheckedInput(space.open(path), {}, {}).use { it.drain(); it.crc } == crc
        }

        /** Deletes the upload. */
        fun discard() {
            putRight(space, entry)
        }

        private fun checkOriginal(target: String, over: Original, name: String) {
            val there = space.stat(target) ?: throw FileProblem(FileProblem.Kind.GONE, name)
            val known = over.size >= 0 || over.modified > 0
            if (!known || there.isDirectory || there.isLink || there.size != over.size || there.modified != over.modified) {
                throw FileProblem(FileProblem.Kind.ALTERED, name)
            }
        }

        /** True when the upload is at [target], whole, and no more under its hidden name. */
        private fun placed(target: String): Boolean = settled {
            val s = space.insisting()
            s.stat(entry.part) == null && isWhole(s, target, entry.content)
        } == true
    }

    /** Runs [make] on a free `~`[name] in [dir], in the journal first, trying the next name when another device took it meanwhile. */
    private fun create(space: FileSpace, dir: String, name: String, content: UploadJournal.Content, make: (String) -> Unit): UploadJournal.Entry {
        var tries = 0
        while (true) {
            val entry = claim(space, dir, name, content)
            try {
                make(entry.part)
                return entry
            } catch (e: Throwable) {
                val taken = e is ChangeRefused && e.why == ChangeRefused.Why.TAKEN
                if (!taken) {
                    unmake(space, entry, answered = isAnswer(e))
                    throw e
                }
                // Not made by this app: never touched.
                drop(entry)
                if (++tries >= NAME_TRIES) throw e
            }
        }
    }

    /** Journals a free name for [name]'s upload in [dir]: `~<name>`, else numbered. */
    private fun claim(space: FileSpace, dir: String, name: String, content: UploadJournal.Content): UploadJournal.Entry {
        val first = HiddenNames.UPLOAD + name
        val taken = { n: String -> Transfer.child(dir, n).let { synchronized(busy) { it in busy } || space.stat(it) != null } }
        val free = if (taken(first)) Transfer.keepBothName(first, isDir = false, taken) else first
        val entry = UploadJournal.Entry(UUID.randomUUID().toString(), Transfer.child(dir, free), content, now())
        synchronized(busy) { busy += entry.part }
        try {
            journal.put(entry)
        } catch (e: Throwable) {
            drop(entry)
            throw e
        }
        return entry
    }

    /** Forgets [entry]: nothing of it is left on the share. */
    private fun drop(entry: UploadJournal.Entry) {
        journal.remove(entry)
        release(entry)
    }

    /** Lets [recover] see [entry]. */
    private fun release(entry: UploadJournal.Entry) {
        synchronized(busy) { busy -= entry.part }
    }

    /**
     * Deletes what failing to make [entry] left. Not found, it is left to [recover] unless the server
     * [answered]: some store what they got of a file only after its connection dropped.
     */
    private fun unmake(space: FileSpace, entry: UploadJournal.Entry, answered: Boolean) {
        val over = settled { delete(space.insisting(), entry) || answered }
        if (over == true) drop(entry) else release(entry)
    }

    /** Whether [e] is a server's answer: it is done with the request. */
    private fun isAnswer(e: Throwable) = e is ChangeRefused || e is ServerFailure || e is RemoteException && e.reason in ANSWERS

    /** Puts right what [entry] left ([settle]), trying again after each of [WAITS_MS]; null when the share did not let it, leaving it to [recover]. */
    private fun putRight(space: FileSpace, entry: UploadJournal.Entry): Outcome? {
        val outcome = settled { settle(space.insisting(), entry) }
        if (outcome == null) release(entry) else drop(entry)
        return outcome
    }

    /** What [block] gives, tried again after each of [WAITS_MS]; null when it kept failing. */
    private fun <T> settled(block: () -> T): T? {
        for (wait in WAITS_MS) {
            try {
                if (wait > 0) pause(wait)
                return block()
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            } catch (e: Exception) {
                // Tried again.
            }
        }
        return null
    }

    private fun checkAlive() {
        if (!alive()) throw CancellationException("Canceled")
    }

    private fun checkSize(space: FileSpace, path: String, size: Long, name: String) {
        val stored = space.stat(path)
        if (stored == null || stored.size >= 0 && stored.size != size) throw FileProblem(FileProblem.Kind.INCOMPLETE, name)
    }

    /** Which book [settle] found or left in place. */
    internal enum class Outcome { OLD, NEW }

    companion object {
        private const val DIR = "share-uploads"

        /** Names tried for one upload while other devices take each just before it. */
        private const val NAME_TRIES = 20

        /** What [RemoteException]s tell a server's answer. */
        private val ANSWERS = setOf(RemoteException.Reason.DENIED, RemoteException.Reason.MISSING, RemoteException.Reason.NO_SHARE)

        /** Waits before each try to put right what a failure left. */
        private val WAITS_MS = longArrayOf(0, 1_000, 4_000)

        /** How long an entry is kept while nothing of it is found: its share's disk may be away. */
        const val FORGET_MS = 30L * 24 * 3_600_000

        /** Paths of the uploads at work in this process. */
        private val busy = HashSet<String>()

        /** The ids of the entries [forgetElsewhere] asked about. */
        private val asked = HashSet<String>()

        /** How uploads wait unless told otherwise; tests stand in their own. */
        @Volatile
        @set:VisibleForTesting
        internal var waiting: (Long) -> Unit = { Thread.sleep(it) }

        /** Forgets what is at work, as the app stopping does. */
        @VisibleForTesting
        internal fun stopped() = synchronized(busy) {
            busy.clear()
            asked.clear()
        }

        fun journalIn(context: Context) = UploadJournal(File(context.applicationContext.noBackupFilesDir, DIR))

        /**
         * Puts right what uploads to folder [dir] that never finished left there, as the [journal]
         * tells: an upload is deleted, and a book set aside goes back under its name unless the new
         * one took it whole. With [names], the folder as just listed, entries of which nothing is
         * there cost nothing. True when anything changed there. Old entries of other folders on that
         * share go too once nothing is left of them, but for those with a book set aside: their
         * folder may only be away. Blocking; never fails: what cannot be put right now is left for later.
         */
        fun recover(journal: UploadJournal, space: FileSpace, dir: String, names: Collection<String>? = null, now: Long = System.currentTimeMillis()): Boolean {
            val (here, elsewhere) = journal.entries().partition { Transfer.parentOf(it.part) == dir.trimEnd('/') }
            forgetElsewhere(journal, space, elsewhere.filter { it.aside == null && Remotes.idOf(it.part) == Remotes.idOf(dir) && now - it.made > FORGET_MS })
            if (here.isEmpty()) return false
            val there = names?.toHashSet()
            var changed = false
            for (entry in here) {
                if (!synchronized(busy) { busy.add(entry.part) }) continue
                try {
                    val left = listOfNotNull(entry.part, entry.aside).any { there == null || Transfer.nameOf(it) in there }
                    if (left && isLeft(space, entry)) {
                        settle(space, entry)
                        journal.remove(entry)
                        changed = true
                    } else if (now - entry.made > FORGET_MS || entry.target != null && space.stat(entry.target) != null) {
                        journal.remove(entry)
                    }
                } catch (e: Exception) {
                    // Left for later.
                } finally {
                    synchronized(busy) { busy -= entry.part }
                }
            }
            return changed
        }

        /**
         * [recover] for every folder at or below [path], about to be moved, renamed or copied:
         * the [journal] tells of its files by where they are now. Asks nothing when it tells of
         * none there. A share failing at this counts as reachable again: what follows may still work.
         */
        fun recoverUnder(journal: UploadJournal, path: String) {
            val id = Remotes.idOf(path) ?: return
            val dirs = journal.entries().map { Transfer.parentOf(it.part) }.filter { Transfer.isWithin(it, path) }.distinct()
            if (dirs.isEmpty() || Remotes.unreachable(id)) return
            for (dir in dirs) recover(journal, ShareSpace(id), dir)
            if (Remotes.unreachable(id)) Remotes.retry(id)
        }

        /** Forgets what the [journal] tells of the folders at or below [path], just deleted, but for uploads at work. Asks the share nothing. */
        fun forgetUnder(journal: UploadJournal, path: String) {
            for (entry in journal.entries()) {
                if (Transfer.isWithin(Transfer.parentOf(entry.part), path) && synchronized(busy) { entry.part !in busy }) journal.remove(entry)
            }
        }

        /** Forgets those of [old] of which nothing is left, as when another program moved or deleted their folder; each is asked about once while the app runs, the others staying until their folder is listed. */
        private fun forgetElsewhere(journal: UploadJournal, space: FileSpace, old: List<UploadJournal.Entry>) {
            for (entry in old) {
                if (!synchronized(busy) { asked.add(entry.id) && busy.add(entry.part) }) continue
                try {
                    if (!isLeft(space, entry)) journal.remove(entry)
                } catch (e: Exception) {
                    // Left for later.
                } finally {
                    synchronized(busy) { busy -= entry.part }
                }
            }
        }

        private fun isLeft(space: FileSpace, entry: UploadJournal.Entry): Boolean =
            space.stat(entry.part) != null || entry.aside?.let { space.stat(it) } != null

        /**
         * Leaves one whole book where [entry] was at work, from any point it stopped at: the old
         * one, unless the new one is in place already or the old one is gone. A book set aside
         * whose name another file took gets a free name beside it. Fails when the share does.
         */
        private fun settle(space: FileSpace, entry: UploadJournal.Entry): Outcome {
            val target = entry.target
            val aside = entry.aside
            if (target == null || aside == null) {
                delete(space, entry)
                return Outcome.OLD
            }
            val uploaded = space.stat(entry.part) != null
            val inPlace = space.stat(target) != null
            if (space.stat(aside) == null) {
                if (inPlace) {
                    val new = !uploaded && isWhole(space, target, entry.content)
                    delete(space, entry)
                    return if (new) Outcome.NEW else Outcome.OLD
                }
                // The old book is gone, not by this app: the new one was complete before it was touched.
                if (uploaded && isWhole(space, entry.part, entry.content)) {
                    check(space.rename(entry.part, target)) { "Could not rename ${entry.part}" }
                    return Outcome.NEW
                }
                throw IOException("Neither book is there: $target")
            }
            if (!inPlace) {
                check(space.rename(aside, target)) { "Could not put $target back" }
            } else if (!uploaded && isWhole(space, target, entry.content)) {
                space.discard(aside)
                return Outcome.NEW
            } else {
                Transfer.setBeside(space, aside, Transfer.parentOf(target), Transfer.nameOf(target))
            }
            delete(space, entry)
            return Outcome.OLD
        }

        /** Deletes [entry]'s upload, whole or cut off, unless another file has its name; false when nothing has it. */
        private fun delete(space: FileSpace, entry: UploadJournal.Entry): Boolean {
            val there = space.stat(entry.part) ?: return false
            if (there.isDirectory || there.isLink || there.size > entry.content.length) return true
            if (there.size != 0L) {
                val head = entry.content.head
                // One byte more than a short book has tells a longer file of unknown size.
                val found = space.peek(entry.part, 0, head.size + if (entry.content.length == head.size.toLong()) 1 else 0)
                if (found.size > head.size || !found.contentEquals(head.copyOf(found.size))) return true
            }
            try {
                space.discard(entry.part)
            } catch (e: RemoteException) {
                if (e.reason != RemoteException.Reason.MISSING) throw e
            }
            return true
        }

        /** True when the file at [path] is [content]: by its length and both ends. */
        private fun isWhole(space: FileSpace, path: String, content: UploadJournal.Content): Boolean {
            val there = space.stat(path) ?: return false
            if (there.isDirectory || there.isLink || there.size >= 0 && there.size != content.length) return false
            return space.peek(path, 0, content.head.size).contentEquals(content.head) &&
                space.peek(path, content.tailAt, content.tail.size + 1).contentEquals(content.tail)
        }
    }
}
