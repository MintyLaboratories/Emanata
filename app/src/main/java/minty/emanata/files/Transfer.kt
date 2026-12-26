package minty.emanata.files

import androidx.annotation.VisibleForTesting
import minty.emanata.net.RemoteException
import minty.emanata.net.Remotes
import minty.emanata.util.FileUtils
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CancellationException

/**
 * Copies and moves files and folders, within a [FileSpace] or between two. Nothing
 * half-written is ever left under the final name: a copy is written under a hidden
 * side name in the target folder ([sideName]) and renamed into place once complete,
 * and a failed or canceled one is deleted. Every file copied is checked for its size, and fails when it changed while it was copied ([asksAgain], [checkFolder]);
 * a move that copies (between spaces, or between the device's drives) also reads each
 * copy back and compares its CRC-32 with the source's before the source is deleted: only what was copied and is still as it was, so
 * whatever came into a folder or changed meanwhile stays, and the folder with it; a file that changed while it was read fails the
 * move. A move within one space is a rename.
 * Two spaces may show one place (a share, and a share of a folder in it): an item that goes
 * as what it would replace is set aside is that item, and both stay as they were; a folder
 * found to hold its own copy under way fails.
 * Links (symbolic links, junctions) are left out: what they point to may be anywhere,
 * even around the folder itself. A folder holding anything its share lists without telling what it is
 * fails before anything is made; a plain copy that replaces nothing goes without what can be named ([Result.missing]). [progress] hears bytes done of the total, reading back
 * included; [alive] going false cancels at the next piece.
 */
class Transfer(
    private val spaceOf: (String) -> FileSpace = FileSpaces::of,
    private val alive: () -> Boolean = { true },
    private val progress: (done: Long, total: Long) -> Unit = { _, _ -> },
    /** Hears whether canceling can stop the step under way: not a rename, nor a copy the server makes in one request. */
    private val stoppable: (Boolean) -> Unit = {},
    private val stamp: () -> String = { System.currentTimeMillis().toString(36) },
    /** Waits between tries to delete what a failure left ([discard]). */
    private val pause: (Long) -> Unit = waiting,
    /** Runs the step that puts the item in place and takes its source away; throws to have both left as they are. */
    private val placing: (() -> Result?) -> Result? = { it() },
    /** [placing] once all is copied. */
    private val placingCopy: (() -> Result?) -> Result? = placing
) {
    /**
     * Where the item ended up; [sourceLeft] when a move copied it but any of the source is still
     * there: the files [changed] since they were copied (their names), or, when [undeleted], files as
     * they were copied. [gone] holds the paths it did delete then, a folder's alone for all in it.
     * [copied] holds what was copied by its path at the source, each as it was then; none for a rename.
     * [times] holds, for a move, when each file's copy was modified as its space tells it, by the same path.
     * [missing] names what the copy lacks, as its share did not tell what it is.
     */
    data class Result(
        val path: String,
        val sourceLeft: Boolean = false,
        val changed: List<String> = emptyList(),
        val undeleted: Boolean = false,
        val gone: List<String> = emptyList(),
        val copied: Map<String, Node> = emptyMap(),
        val times: Map<String, Long> = emptyMap(),
        val missing: List<String> = emptyList()
    )

    private var done = 0L
    private var total = 0L

    /** The source's files and folders copied so far, each as it was then, by path, folders before what they hold. */
    private val copied = LinkedHashMap<String, Node>()

    /** When the copies read back so far were modified as their space tells it, by the paths of their sources. */
    private val times = HashMap<String, Long>()

    /** The names of what the folders copied so far lack, as the source's share does not tell of it; null where any of that fails the transfer. */
    private var missing: ArrayList<String>? = null

    /** The side name the copy is made under. */
    private var copy = ""

    /** The first file copied; null when there was none. */
    private var firstFile: String? = null

    /** The side names this transfer made, kept from [sweep] until it ends. */
    private val sides = ArrayList<String>()

    /**
     * Copies, or moves when [move], [source] into folder [targetDir] as [name]; what is
     * there by that name is replaced when [replace], while it is still [over] where that is given, else fails the transfer.
     */
    fun run(source: String, targetDir: String, name: String, move: Boolean, replace: Boolean, over: Node? = null): Result = try {
        transfer(source, targetDir, name, move, replace, over)
    } catch (e: FileProblem) {
        // Told by a side name, which holds a long name cut short.
        throw if (e.name != name && e.name == FileUtils.aside(name)) FileProblem(e.kind, name).apply { initCause(e) } else e
    } finally {
        release()
    }

    private fun transfer(source: String, targetDir: String, name: String, move: Boolean, replace: Boolean, over: Node?): Result {
        val from = spaceOf(source)
        val to = spaceOf(targetDir)
        val target = child(targetDir, name)
        require(target != source) { "Onto itself: $source" }
        require(!isWithin(targetDir, source, ignoreCase = true)) { "Into itself: $source" }
        val node = from.stat(source) ?: throw FileProblem(FileProblem.Kind.GONE, nameOf(source))
        if (from.isLink(source, node)) throw FileProblem(FileProblem.Kind.LINK, nameOf(source))
        val existing = to.stat(target)
        if (existing != null && !replace) throw FileWork.NameTaken(name)
        if (existing != null) checkOver(existing, over, name)
        // Side names may pass where the name itself does not: known before anything is made.
        if (existing == null) to.checkName(target)
        // Replacing what holds the source would delete the source with it.
        if (existing != null && isWithin(source, target, ignoreCase = true)) throw FileProblem(FileProblem.Kind.HOLDS_SOURCE, name)
        if (move && from.sameAs(to)) {
            stoppable(false)
            placing { renamed(from, source, targetDir, name, existing != null, over) }?.let { return it }
            stoppable(true)
        }

        // A move deletes the source for its copy, and what is replaced may hold what the copy would lack.
        if (!move && existing == null) missing = ArrayList()
        total = bytesOf(from, source, node, list = { inside(from, it) }) { path ->
            checkAlive()
            // Those inside a folder too: known before anything is copied.
            if (path != source) to.checkName(child(target, nameOf(path)))
        } * if (move) 2 else 1
        done = 0
        progress(0, total)
        val part = sideName(to, targetDir, name, PART)
        copy = nameOf(part)
        try {
            copyTree(from, source, node, to, part, verify = move)
            checkAlive()
            // Nothing else was there to copy.
            if (firstFile == null) missing?.firstOrNull()?.let { throw FileProblem(FileProblem.Kind.NOT_READ, it) }
        } catch (e: Throwable) {
            discard(to, part)
            throw e
        }
        var placed = false
        try {
            return placingCopy {
                placed = true
                commit(to, part, targetDir, name, existing != null, over) { if (mayBeOne(source, targetDir, move)) checkApart(from, source, name) }
                if (move) removeCopied(from, target) else Result(target, copied = copied, missing = missing.orEmpty())
            }!!
        } finally {
            if (!placed) discard(to, part)
        }
    }

    /**
     * Renames [path] to [name] in its folder; where the item ended up. A change of case only
     * goes through a side name ([changeCase]); another item by that name fails it.
     */
    fun rename(path: String, name: String): String = try {
        renameInPlace(path, name)
    } finally {
        release()
    }

    private fun renameInPlace(path: String, name: String): String {
        val space = spaceOf(path)
        val dir = parentOf(path)
        val target = child(dir, name)
        val old = path.substring(dir.length + 1)
        if (name.equals(old, ignoreCase = true)) {
            changeCase(space, path, dir, old, name)
            return target
        }
        if (space.stat(target) != null) throw FileWork.NameTaken(name)
        space.checkName(target)
        if (!space.renameSurely(path, target)) throw FileProblem(FileProblem.Kind.NOT_RENAMED, old)
        return target
    }

    /**
     * Renames [path], the item [old] in [dir], to [name], which differs from it in case only.
     * Storage that ignores case finds the item itself by the new name, so only the folder's
     * listing tells whether another has it ([FileSpace.renameByListing]). Where the item does not
     * end up under the new name, it gets its old one back; under its side name it is the only
     * copy, so [sweep] never deletes it.
     */
    private fun changeCase(space: FileSpace, path: String, dir: String, old: String, name: String) {
        val target = child(dir, name)
        val names = space.list(dir).map { it.name }
        val alike = names.filter { it != old && it.equals(name, ignoreCase = true) }
        if (name in alike) throw FileWork.NameTaken(name)
        // Another beside it that differs in case only: this storage tells case apart, and the name is free.
        if (alike.isNotEmpty() && old in names) {
            if (!space.renameSurely(path, target)) throw FileProblem(FileProblem.Kind.NOT_RENAMED, old)
            return
        }
        val side = sideName(space, dir, old, KEPT)
        if (!space.renameSurely(path, side)) throw FileProblem(FileProblem.Kind.NOT_RENAMED, old)
        try {
            if (!space.renameSurely(side, target, byListing = true)) throw FileProblem(FileProblem.Kind.NOT_RENAMED, old)
        } catch (e: Throwable) {
            runCatching { space.insisting().renameByListing(side, path) }
            throw e
        }
    }

    /** Deletes what was copied to [target] from the source, deepest first, each file only while it is as it was, each folder once emptied. */
    private fun removeCopied(space: FileSpace, target: String): Result {
        val gone = LinkedHashSet<String>()
        val changed = ArrayList<String>()
        var undeleted = false
        var asked = false
        for ((path, was) in copied.entries.reversed()) {
            try {
                val now = if (was.isDirectory) was else space.stat(path)
                when {
                    now == null -> gone += path
                    !was.isDirectory && differs(now, was) -> changed += nameOf(path)
                    // Neither size nor time told: nothing tells it from another file.
                    !was.isDirectory && now.size < 0 && now.modified <= 0 -> undeleted = true
                    else -> {
                        if (was.isDirectory) space.remove(path) else space.removeFile(path)
                        gone += path
                    }
                }
            } catch (e: IOException) {
                // Only its answer may have been lost; those after it are not even sent for a while.
                val lost = !asked && isLost(e)
                if (lost) asked = true
                if (lost && space.insisting().runCatching { stat(path) == null }.getOrDefault(false)) gone += path else if (!was.isDirectory) undeleted = true
            }
        }
        if (gone.size == copied.size) return Result(target, copied = copied, times = times)
        return Result(target, sourceLeft = true, changed.reversed(), undeleted, gone.filter { parentOf(it) !in gone }, copied, times)
    }

    /** True when what [now] tells is not of the file [was], whose size is known; a size not told tells nothing. */
    private fun differs(now: Node, was: Node): Boolean =
        now.isDirectory || now.isLink || now.size >= 0 && now.size != was.size || now.modified != was.modified

    /** Moves by renaming, setting aside what it replaces, still [over] where that is given, until it is in place; null when the space cannot. */
    private fun renamed(space: FileSpace, source: String, targetDir: String, name: String, replace: Boolean, over: Node?): Result? {
        val target = child(targetDir, name)
        if (!replace) return if (space.renameSurely(source, target)) Result(target) else null
        val old = sideName(space, targetDir, name, OLD)
        if (over != null) checkOver(space.stat(target), over, name)
        if (!space.renameSurely(target, old)) return null
        val moved = try {
            space.renameSurely(source, target)
        } catch (e: Throwable) {
            runCatching { space.insisting().rename(old, target) }
            throw e
        }
        if (!moved) {
            space.rename(old, target)
            return null
        }
        discard(space, old)
        return Result(target)
    }

    /**
     * Whether [source] may be in [targetDir] too, reached another way. Taken not to be, so that a
     * finished copy never hangs on asking for it again: an online catalog's book, and what is
     * copied from a share to the device, which deletes no source.
     */
    private fun mayBeOne(source: String, targetDir: String, move: Boolean): Boolean =
        !Remotes.isCatalog(source) && (move || !Remotes.isRemote(source) || Remotes.isRemote(targetDir))

    /**
     * Fails when [source] went from [space] as the item [name] was set aside: they are one, or
     * that item holds it, reached another way.
     */
    private fun checkApart(space: FileSpace, source: String, name: String) {
        if (space.stat(source) == null) throw FileProblem(FileProblem.Kind.HOLDS_SOURCE, name)
        // A server may go on listing what went past it; opening it tells.
        firstFile?.let { path -> space.open(path).use { it.read() } }
    }

    /** Fails when [there], what has the name [name] now, is no longer [over], the item the user chose to replace, where that is given. */
    private fun checkOver(there: Node?, over: Node?, name: String) {
        if (over == null) return
        val same = there != null && there.isDirectory == over.isDirectory && (over.size < 0 || there.size == over.size) && there.modified == over.modified
        if (!same) throw FileProblem(FileProblem.Kind.ALTERED, name)
    }

    /** Renames the complete copy [part] to [name], setting aside what it replaces until then; [whileAside] throws to have that back. */
    private fun commit(space: FileSpace, part: String, targetDir: String, name: String, replace: Boolean, over: Node?, whileAside: () -> Unit) {
        val target = child(targetDir, name)
        val old = if (replace) sideName(space, targetDir, name, OLD) else null
        try {
            if (old != null) {
                checkOver(space.stat(target), over, name)
                check(space.renameSurely(target, old)) { "Could not set $target aside" }
            }
            try {
                if (old != null) whileAside()
                check(space.renameSurely(part, target)) { "Could not rename $part" }
            } catch (e: Throwable) {
                if (old != null) runCatching { space.insisting().rename(old, target) }
                throw e
            }
        } catch (e: Throwable) {
            discard(space, part)
            throw e
        }
        if (old != null) discard(space, old)
    }

    /**
     * Deletes [path], a copy left by a failure or set aside, trying again after each of
     * [DISCARD_WAITS_MS]: the failure may have been the share's, which then counts as
     * unreachable for a while. Never fails: what is left is swept later.
     */
    private fun discard(space: FileSpace, path: String) {
        for (wait in DISCARD_WAITS_MS) {
            try {
                if (wait > 0) pause(wait)
                space.discard(path)
                return
            } catch (e: RemoteException) {
                if (e.reason == RemoteException.Reason.MISSING) return
            } catch (e: InterruptedException) {
                return
            } catch (e: Exception) {
                // Tried again.
            }
        }
    }

    /** What folder [path] holds; what its share does not tell of is [noted] as [missing], or fails the transfer. */
    private fun inside(space: FileSpace, path: String, noted: Boolean = false): List<Node> {
        val lacks = missing ?: return space.listWhole(path)
        return space.listWhole(path) { name -> if (noted) lacks += name }
    }

    private fun copyTree(from: FileSpace, source: String, node: Node, to: FileSpace, target: String, verify: Boolean) {
        checkAlive()
        if (from.isLink(source, node)) return
        if (!node.isDirectory) {
            copied[source] = copyFile(from, source, node, to, target, verify, alone = copied.isEmpty())
            if (firstFile == null) firstFile = source
            return
        }
        to.mkdir(target)
        copied[source] = node
        val inside = inside(from, source, noted = true)
        // It would be copied into itself without end.
        if (inside.any { it.name == copy }) throw FileProblem(FileProblem.Kind.INTO_ITSELF, nameOf(source))
        val (folders, files) = inside.sortedBy { it.name }.partition { it.isDirectory }
        for (c in files) copyTree(from, child(source, c.name), c, to, child(target, c.name), verify)
        if (!verify) checkFolder(from, source, files)
        for (c in folders) copyTree(from, child(source, c.name), c, to, child(target, c.name), verify)
        // Last, as each file put into it moves it on.
        if (!Remotes.isRemote(target) && node.modified > 0) to.setModified(target, node.modified)
    }

    /** Copies file [source], listed as [node], [alone] or with its folder; [node] with the size read where its listing left that out. */
    private fun copyFile(from: FileSpace, source: String, node: Node, to: FileSpace, target: String, verify: Boolean, alone: Boolean): Node {
        val base = done
        // A copy a move deletes the source for is read back, so never made by a server unseen.
        if (!verify && from.sameAs(to)) {
            if (!to.copyStops) stoppable(false)
            val copied = try {
                to.copy(source, target) { n -> checkAlive(); report(base + n) }
            } finally {
                stoppable(true)
            }
            if (copied) {
                done = base + node.size.coerceAtLeast(0)
                checkSize(to, target, node.size, source)
                if (alone || asksAgain(source, node.size)) checkUnchanged(from, source, node, must = false)
                return node
            }
        }
        val read = checked(from.open(source))
        var size = node.size
        read.use {
            // Opening a catalog's book told its size now, which its list may be behind.
            if (Remotes.isCatalog(source)) from.stat(source)?.let { now ->
                size = now.size
                total += size.coerceAtLeast(0) - node.size.coerceAtLeast(0)
            }
            to.create(target, it, size, node.modified)
        }
        checkAlive()
        if (size >= 0 && read.count != size) throw FileProblem(FileProblem.Kind.CHANGED, nameOf(source))
        val there = checkSize(to, target, read.count, source)
        // As a server that wants a sign-in, or one between, sends for any file.
        if (Remotes.isCatalog(source) && isMessage(to.peek(target, 0, MESSAGE_BYTES))) {
            throw FileProblem(FileProblem.Kind.NOT_READ, nameOf(source))
        }
        val was = node.copy(size = read.count)
        if (verify || alone || asksAgain(source, was.size)) checkUnchanged(from, source, was, must = verify)
        if (verify) {
            val back = checked(to.open(target))
            back.use { it.drain() }
            if (back.crc != read.crc) throw FileProblem(FileProblem.Kind.DIFFERS, nameOf(source))
            times[source] = there.modified
        }
        return was
    }

    /**
     * Fails when file [source] is no longer as it [was]: written over while it was copied, by the
     * device or by its server, the copy may be part old, part new. Unless it [must] be known, one gone
     * or not reached passes, and an online catalog's book is not looked at.
     */
    private fun checkUnchanged(space: FileSpace, source: String, was: Node, must: Boolean) {
        if (!must && Remotes.isCatalog(source)) return
        val now = try {
            space.stat(source)
        } catch (e: IOException) {
            if (must) throw e else return
        }
        val altered = if (now == null) must else differs(now, was)
        if (altered) throw FileProblem(FileProblem.Kind.CHANGED, nameOf(source))
    }

    /**
     * Whether the plain copy of a folder looks at its file [source], of [size] bytes, once more by itself when
     * that is done: on a share only at a large one, as small ones would cost a request each ([checkFolder]).
     */
    private fun asksAgain(source: String, size: Long): Boolean = !Remotes.isRemote(source) || size >= ASK_AGAIN_BYTES

    /** [checkUnchanged] for those of [files], just copied from folder [source], that were not looked at by themselves: one listing tells of them all. */
    private fun checkFolder(space: FileSpace, source: String, files: List<Node>) {
        val left = files.mapNotNull { f -> child(source, f.name).let { path -> copied[path]?.takeIf { !asksAgain(path, it.size) } } }
        if (left.isEmpty()) return
        checkAlive()
        val now = try {
            space.list(source).associateBy { it.name }
        } catch (e: IOException) {
            return
        }
        left.firstOrNull { was -> now[was.name]?.let { differs(it, was) } == true }?.let { throw FileProblem(FileProblem.Kind.CHANGED, it.name) }
    }

    /** The copy at [path] as [space] tells of it; fails unless it holds [size] bytes, as [source] does. */
    private fun checkSize(space: FileSpace, path: String, size: Long, source: String): Node {
        val there = space.stat(path)
        if (there == null || size >= 0 && there.size >= 0 && there.size != size) throw FileProblem(FileProblem.Kind.INCOMPLETE, nameOf(source))
        return there
    }

    private fun checkAlive() {
        if (!alive()) throw CancellationException("Canceled")
    }

    private fun report(at: Long) = progress(at, total)

    /** [input], its bytes counted as done, stopping once canceled. */
    private fun checked(input: InputStream) = CheckedInput(input, ::checkAlive) { n ->
        done += n
        report(done)
    }

    /** A free side name for [name] in [dir], kept from [sweep] until [release]. */
    private fun sideName(space: FileSpace, dir: String, name: String, kind: String): String =
        claimSideName(space, dir, name, kind, stamp()).also { sides += it }

    /** Lets [sweep] see this transfer's side names again, once it ended. */
    private fun release() {
        release(sides)
        sides.clear()
    }

    companion object {
        /** Side name endings: neutral, as some servers take `.part` files for their own uploads under way. */
        private const val PART = "emanata-new"
        private const val OLD = "emanata-old"

        /** The ending of a book set aside by [ShareUpload], which only the device that set it aside deletes, and of an item whose name changes case. */
        internal const val KEPT = "emanata-kept"

        /** The size a file in a share's folder is looked at again by itself from after a plain copy: books, not their pages. */
        private const val ASK_AGAIN_BYTES = 8L shl 20

        /** The bytes read to tell [isMessage]. */
        private const val MESSAGE_BYTES = 1024

        /** True when a file starting with [head] is text, as a web page or an error a server tells is, or empty: archives hold control characters from the start, and a PDF names itself. */
        internal fun isMessage(head: ByteArray): Boolean =
            head.none { it in 0..31 && it.toInt().toChar() !in "\t\n\u000B\u000C\r" } && "%PDF-" !in String(head, Charsets.ISO_8859_1)

        /** Waits before each try to delete what a failure left. */
        private val DISCARD_WAITS_MS = longArrayOf(0, 1_000, 4_000)

        /** How transfers wait unless told otherwise; tests stand in their own. */
        @Volatile
        @set:VisibleForTesting
        internal var waiting: (Long) -> Unit = { Thread.sleep(it) }

        /**
         * The bytes a transfer of [node] at [path] in [space] copies: its files', links left out, one
         * whose size is not known as [unsized] tells of its path; [each] hears the path of every item copied.
         * [list] gives what a folder holds.
         */
        fun bytesOf(
            space: FileSpace, path: String, node: Node, unsized: (String) -> Long = { 0 }, list: (String) -> List<Node> = space::list, each: (String) -> Unit = {}
        ): Long {
            if (space.isLink(path, node)) return 0
            each(path)
            if (!node.isDirectory) return if (node.size >= 0) node.size else unsized(path)
            return list(path).sumOf { bytesOf(space, child(path, it.name), it, unsized, list, each) }
        }

        /** How old a side name is before [sweep] takes it for left behind: another device may be at work. */
        const val SWEEP_AGE_MS = 60_000L

        /** The same for a copy under way on a share, which another device may write for hours. */
        const val SHARE_COPY_AGE_MS = 24 * 3_600_000L

        /** Side names of transfers under way in this process. */
        private val inUse = HashSet<String>()

        /** A side name: what it stands for, when it was made (base 36 milliseconds), and its kind. */
        private val SIDE = Regex("""\.(.+)\.([0-9a-z]{1,13})(?:-\d{1,6})?\.($PART|$OLD|$KEPT)""")

        /** True when [name] may be a side name ([sweep]): cheap, for listings. */
        fun isSideName(name: String): Boolean = name.startsWith('.') && (name.endsWith(".$PART") || name.endsWith(".$OLD") || name.endsWith(".$KEPT"))

        /** The name of the item [name] stands for when it is a side name, else [name] itself. */
        internal fun itemName(name: String): String = SIDE.matchEntire(name)?.groupValues?.get(1) ?: name

        /** [name]'s side name of [kind], made at [stamp]; a long [name] is cut short in it ([FileUtils.aside]). */
        internal fun sideName(name: String, kind: String, stamp: String): String = ".${FileUtils.aside(name)}.$stamp.$kind"

        /** A name for [name]'s copy under way or its setting aside in [dir], hidden, free in [space], and kept from [sweep] until [release]. */
        internal fun claimSideName(space: FileSpace, dir: String, name: String, kind: String, stamp: String): String {
            var i = 0
            while (true) {
                val path = child(dir, sideName(name, kind, if (i == 0) stamp else "$stamp-$i"))
                if (space.stat(path) == null) {
                    synchronized(inUse) { inUse += path }
                    return path
                }
                i++
            }
        }

        /** Lets [sweep] see [paths], claimed by [claimSideName], again. */
        internal fun release(paths: Collection<String>) {
            synchronized(inUse) { inUse -= paths.toSet() }
        }

        /**
         * Puts right what transfers that never finished (the app was stopped) left in folder
         * [dir], listed as [names]: a copy under way is deleted; an item set aside goes back
         * under its name (a long one as cut short) when nothing took it, else is deleted, or, a [KEPT] one,
         * gets a free name, on a share once [SHARE_COPY_AGE_MS] old. Side names in use, or made in the last
         * [SWEEP_AGE_MS] ([SHARE_COPY_AGE_MS] for a copy under way on a share), stay. True when
         * anything changed. Blocking I/O.
         */
        fun sweep(space: FileSpace, dir: String, names: Collection<String>, now: Long = System.currentTimeMillis()): Boolean {
            class Side(val path: String, val name: String, val made: Long, val kind: String)
            val busy = synchronized(inUse) { inUse.toSet() }
            // Another device may be at work on a share.
            val longest = if (Remotes.isRemote(dir)) SHARE_COPY_AGE_MS else SWEEP_AGE_MS
            val left = names.mapNotNull { n ->
                val m = SIDE.matchEntire(n) ?: return@mapNotNull null
                val made = m.groupValues[2].toLongOrNull(36) ?: return@mapNotNull null
                val path = child(dir, n)
                val kind = m.groupValues[3]
                val age = if (kind == PART) longest else SWEEP_AGE_MS
                if (now - made < age || path in busy) return@mapNotNull null
                Side(path, m.groupValues[1], made, kind)
            }
            var changed = false
            for (side in left.filter { it.kind == PART }) changed = attempt { space.delete(side.path) } || changed
            for ((aside, set) in left.filter { it.kind != PART }.groupBy { it.name }) {
                val name = names.firstOrNull { FileUtils.aside(it) == aside } ?: aside
                val target = child(dir, name)
                // Unknown whether the name is free: all stay, for a later sweep.
                val found = runCatching { space.stat(target) != null }.getOrNull() ?: continue
                // Storage that ignores case may find what moved away: only what is listed too took the name.
                val free = !found || names.none { it.equals(name, ignoreCase = true) }
                val newest = set.maxBy { it.made }
                if (free) {
                    if (!attempt { check(if (found) space.renameByListing(newest.path, target) else space.rename(newest.path, target)) }) continue
                    changed = true
                }
                for (side in set) {
                    if (free && side === newest) continue
                    changed = attempt {
                        if (side.kind != KEPT) return@attempt space.delete(side.path)
                        check(now - side.made >= longest)
                        setBeside(space, side.path, dir, name, isDir = space.stat(side.path)?.isDirectory == true)
                    } || changed
                }
            }
            return changed
        }

        /** True when [e] leaves open whether a share did what it was asked. */
        private fun isLost(e: IOException) = e is RemoteException && e.reason == RemoteException.Reason.UNREACHABLE

        /** [FileSpace.rename], or [FileSpace.renameByListing] when [byListing], also done when only its answer was lost: nothing is at [from] then, and something at [to], where nothing was before. */
        private fun FileSpace.renameSurely(from: String, to: String, byListing: Boolean = false): Boolean = try {
            if (byListing) renameByListing(from, to) else rename(from, to)
        } catch (e: RemoteException) {
            if (!isLost(e) || !insisting().runCatching { stat(from) == null && stat(to) != null }.getOrDefault(false)) throw e
            true
        }

        /** Gives [path], set aside in [dir], a free name beside [name] ([keepBothName]). */
        internal fun setBeside(space: FileSpace, path: String, dir: String, name: String, isDir: Boolean = false) {
            val free = keepBothName(name, isDir) { space.stat(child(dir, it)) != null }
            check(space.rename(path, child(dir, free)))
        }

        private fun attempt(block: () -> Unit): Boolean = runCatching(block).isSuccess

        /** What separates names in [path]: `/` on shares, the device's separator elsewhere. */
        private fun separator(path: String): Char = if (Remotes.isRemote(path)) '/' else File.separatorChar

        /** [name] inside folder [dir]. */
        fun child(dir: String, name: String): String {
            val sep = separator(dir)
            return dir.trimEnd(sep) + sep + name
        }

        /** The last name in [path]. */
        fun nameOf(path: String): String = path.substringAfterLast(separator(path))

        /** The folder holding [path]. */
        fun parentOf(path: String): String = path.substringBeforeLast(separator(path), "")

        /** True when [path] is [dir] or inside it; [ignoreCase] for storage that may ignore case. */
        fun isWithin(path: String, dir: String, ignoreCase: Boolean = false): Boolean {
            val sep = separator(dir)
            return path.equals(dir, ignoreCase) || path.startsWith(dir.trimEnd(sep) + sep, ignoreCase)
        }

        /**
         * A free name beside [name] for "Keep both": `Book (2).cbz`, counting on from a
         * number it already has, but not from a year; a folder's dots are part of its name.
         */
        fun keepBothName(name: String, isDir: Boolean, taken: (String) -> Boolean): String {
            val dot = if (isDir) -1 else name.lastIndexOf('.')
            val stem = if (dot > 0) name.substring(0, dot) else name
            val ext = if (dot > 0) name.substring(dot) else ""
            val numbered = NUMBERED.matchEntire(stem)
            val base = numbered?.groupValues?.get(1) ?: stem
            var n = (numbered?.groupValues?.get(2)?.toIntOrNull() ?: 1) + 1
            while (true) {
                val candidate = FileUtils.named(base, " ($n)$ext", name)
                if (!taken(candidate)) return candidate
                n++
            }
        }

        private val NUMBERED = Regex("""(.*) \((\d{1,3})\)""")
    }
}
