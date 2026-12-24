package minty.emanata.files

import android.content.Context
import minty.emanata.compact.Compactor
import minty.emanata.compact.FlatNames
import minty.emanata.data.FreeSpace
import minty.emanata.data.OutputLocation
import minty.emanata.data.Prefs
import minty.emanata.net.ChangeRefused
import minty.emanata.net.LengthUnknown
import minty.emanata.net.RemoteCache
import minty.emanata.net.RemoteChannel
import minty.emanata.net.RemoteException
import minty.emanata.net.RemoteFile
import minty.emanata.net.Remotes
import minty.emanata.util.Formats
import java.io.File
import java.io.IOException
import java.nio.channels.Channels
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.concurrent.CancellationException

/**
 * Brings books ([fetch]) and folders' loose images ([fetchAll]) on shares to the device to be
 * made anew there, and puts the finished files where they go: beside the book on its share or in its place ([toShare]), or in the
 * device's [OutputLocation] ([toDevice]). A book on a share is replaced or deleted only once
 * its new file was read back from the share and has its name there ([ShareUpload]). One for
 * each job. Blocking; stops with [CancellationException] once [hears] is no longer alive, but
 * never while a file takes its name.
 */
class BookDelivery(
    context: Context,
    private val prefs: Prefs,
    private val hears: Hears,
    private val claim: (File, Long) -> Boolean = FreeSpace.of(context)::claim
) {
    /** What a job hears of its book's travels. */
    interface Hears {
        val alive: Boolean

        /** [done] of [total] bytes fetched, or with [back] delivered (read back included). */
        fun report(back: Boolean, done: Long, total: Long)

        /** Tells whether canceling can stop the step under way. */
        fun stoppable(can: Boolean)
    }

    /** What goes with a finished file taking its place, on a share or the device. */
    fun interface Placer {
        /**
         * Runs [put], which gives the new file the name [target] and, with [removes], deletes the
         * book it was made from, true when that went; with what goes before and after it. Throws
         * to leave the book as it is.
         */
        fun place(target: String, removes: Boolean, put: () -> Boolean)
    }

    /** A finished file in place at [path]; [removed] when the book it was made from went. */
    data class Placed(val path: String, val removed: Boolean = false)

    /** A book's whole local copy [file], and what the book was when it was read; [bytes] travelled, 0 for one the network cache held. */
    class Fetched(val file: File, val original: ShareUpload.Original, val bytes: Long)

    private val cacheDir = context.applicationContext.cacheDir

    private val upload = ShareUpload(ShareUpload.journalIn(context), alive = { hears.alive }, progress = { done, total -> hears.report(true, done, total) })

    /** The share folders that turned [check] down, and why: not asked again. */
    private val refused = HashMap<String, IOException>()

    /** Where [toDevice] last put a file; null before. */
    var place: OutputLocation.Place? = null
        private set

    /** The upload of the last [toShare]; null when it made none. */
    private var staged: ShareUpload.Staged? = null

    /** False while it is not known whether the last [toShare], failing to name its upload, left the new file in place. */
    val settled: Boolean get() = staged?.settled != false

    /**
     * Fails when the folder of [book], of [bytes] on a share, would not take its new file, or
     * with [inPlace] lets no file be replaced: known before anything is fetched.
     */
    fun check(book: String, bytes: Long, inPlace: Boolean) = check(book, bytes, replaces = inPlace && isOver(book), deletes = inPlace)

    /**
     * Fails when the folder of [target], a file of [bytes] to be made on a share, would not take
     * it, over a file there when [replaces]; or, where the work then [deletes], lets no file go.
     */
    fun check(target: String, bytes: Long, replaces: Boolean, deletes: Boolean) {
        val dir = Transfer.parentOf(target)
        refused[dir]?.let { throw it }
        val deletable = try {
            upload.check(dir, Transfer.nameOf(target), bytes.coerceAtLeast(0), replaces)
        } catch (e: IOException) {
            if (e is ChangeRefused && e.why == ChangeRefused.Why.READ_ONLY || e is RemoteException && e.reason == RemoteException.Reason.DENIED) refused[dir] = e
            throw e
        }
        if (deletes && !deletable) throw ChangeRefused(ChangeRefused.Why.NO_DELETE)
    }

    /**
     * The whole of [book] copied into folder [dir], which it makes, with the book's time: with
     * [reuse] from the network cache where that has it, else, as the book may be replaced by
     * what is made of the copy, read back and compared with what the share sent. A size its
     * listing left out, or a catalog's list is behind on, is told by the file itself, or by its end. The book's own name may be too
     * long for the device's storage, so the copy's is short, with its extension.
     */
    fun fetch(book: RemoteFile, dir: File, reuse: Boolean): Fetched {
        var stat = book.fresh() ?: throw FileProblem(FileProblem.Kind.GONE, book.name)
        dir.mkdirs()
        if (!claim(dir, maxOf(stat.size, stat.about, 0) + Compactor.SPARE_BYTES)) throw ChangeRefused(ChangeRefused.Why.DEVICE_FULL)
        val copy = File(dir, "book." + Formats.ext(book.name))
        val kept = reuse && RemoteCache.withCopy(book, cacheDir) { it.copyTo(copy, overwrite = true) } != null
        var done = 0L
        var crc: Long? = null
        if (!kept) {
            val (whole, size) = try {
                // Read front to back in growing runs, the next fetched while one is written.
                RemoteChannel(Remotes.open(book.path), minBlock = Remotes.STREAM_START_BYTES, toEnd = true).let { Channels.newInputStream(it) to it.size() }
            } catch (e: LengthUnknown) {
                Remotes.stream(book.path) to -1L
            }
            whole.use {
                if (Remotes.isCatalog(book.path)) stat = book.fresh() ?: stat
                val input = CheckedInput(it, ::checkAlive) { n ->
                    done += n
                    hears.report(false, done, if (size >= 0) size else if (stat.about >= done) stat.about else 0)
                }
                copy.outputStream().use { out -> input.copyTo(out, BUFFER) }
                if (size >= 0 && done != size || stat.size >= 0 && done != stat.size) throw FileProblem(FileProblem.Kind.CHANGED, book.name)
                crc = input.crc
            }
        }
        val now = book.fresh()
        // A size not known before may be since the file was opened.
        if (now == null || now.size != stat.size && now.size != copy.length() || now.modified != stat.modified) throw FileProblem(FileProblem.Kind.CHANGED, book.name)
        if (!reuse && crcOf(copy) != crc) throw FileProblem(FileProblem.Kind.DIFFERS, book.name)
        copy.setLastModified(stat.modified)
        checkAlive()
        return Fetched(copy, ShareUpload.Original(now.size, stat.modified, crc), done)
    }

    /** [over], the file at [path] on a share that is to be replaced, with its CRC-32: some servers give it a new time as it is set aside, and only its bytes tell it then. */
    fun summed(path: String, over: ShareUpload.Original): ShareUpload.Original {
        var done = 0L
        val input = CheckedInput(FileSpaces.of(path).open(path), ::checkAlive) { n ->
            done += n
            // The new file's upload and its check follow, taken to be about as long each.
            hears.report(true, done, over.size * 3)
        }
        return over.copy(crc = input.use { it.drain(); it.crc })
    }

    /** The CRC-32 of [file] as it is stored here. */
    private fun crcOf(file: File): Long = CheckedInput(file.inputStream(), ::checkAlive) {}.use { it.drain(); it.crc }

    /** A file's local copy [file], and the CRC-32 of what its share sent. */
    class Copy(val file: File, val crc: Long)

    /**
     * The local copies of [files], a folder's as it was just listed, in folder [dir], which it
     * makes: each with its file's time, and named by its place, as its own name may not fit the
     * device's storage. Fails when one is not of the size listed.
     */
    fun fetchAll(files: List<RemoteFile>, dir: File): List<Copy> {
        dir.mkdirs()
        val total = files.sumOf { it.length() }
        if (!claim(dir, total + Compactor.SPARE_BYTES)) throw ChangeRefused(ChangeRefused.Why.DEVICE_FULL)
        var done = 0L
        return files.mapIndexed { i, file ->
            val copy = File(dir, "$i." + Formats.ext(file.name))
            val input = CheckedInput(Remotes.wholeStream(file.path), ::checkAlive) { n ->
                done += n
                hears.report(false, done, total)
            }
            input.use { from -> copy.outputStream().use { from.copyTo(it, BUFFER) } }
            val size = file.stat()?.size ?: -1
            if (size >= 0 && input.count != size) throw FileProblem(FileProblem.Kind.CHANGED, file.name)
            copy.setLastModified(file.lastModified())
            Copy(copy, input.crc)
        }.also { checkAlive() }
    }

    /**
     * Uploads [made], made from the book at [book] while that was [original], to the book's
     * folder: with [inPlace] over a ZIP book, or as a `.cbz` in place of another, else beside it,
     * [suffix] naming it when its name is taken ([FlatNames.output]). A failure leaves the book
     * as it was, and [made] too.
     */
    fun toShare(made: File, book: String, original: ShareUpload.Original, inPlace: Boolean, suffix: String, placer: Placer): Placed {
        val name = Transfer.nameOf(book)
        val over = inPlace && isOver(book)
        val remove = if (inPlace && !over) ({ remove(book, original) }) else null
        return toShare(made, Transfer.parentOf(book), name, original.takeIf { over }, remove, placer) { taken -> FlatNames.output(name, suffix, taken) }
    }

    /**
     * Uploads [made] to folder [dir] of a share as [name]: over the file there when that is [over],
     * else under the next free name when it is taken ([Transfer.keepBothName]). A failure leaves
     * what is there as it was, and [made] too.
     */
    fun toShareAs(made: File, dir: String, name: String, over: ShareUpload.Original?, placer: Placer): Placed =
        toShare(made, dir, name, over, null, placer) { taken -> if (taken(name)) Transfer.keepBothName(name, isDir = false, taken) else name }

    /**
     * Uploads [made] to folder [dir]: as [name] over the file there when that is [original], else
     * under the name [free] gives, told which are taken; [remove] then deletes what it was made
     * from, true when that went.
     */
    private fun toShare(
        made: File, dir: String, name: String, original: ShareUpload.Original?, remove: (() -> Boolean)?, placer: Placer, free: (taken: (String) -> Boolean) -> String
    ): Placed {
        staged = null
        val over = original != null
        val taken = if (over) HashSet() else FileSpaces.of(dir).list(dir).mapTo(HashSet()) { it.name.lowercase(Locale.ROOT) }
        fun free() = free { it.lowercase(Locale.ROOT) in taken }
        val staged = upload.stage(made, dir, if (over) name else free()).also { this.staged = it }
        // Told by commit from here on: it leaves the upload only for another name.
        var tried = false
        try {
            while (true) {
                val called = if (over) name else free()
                var removed = false
                tried = false
                try {
                    placer.place(Transfer.child(dir, called), remove != null) {
                        tried = true
                        hears.stoppable(false)
                        staged.commit(original, called)
                        removed = remove?.invoke() == true
                        removed
                    }
                    return Placed(Transfer.child(dir, called), removed)
                } catch (e: FileWork.NameTaken) {
                    taken += called.lowercase(Locale.ROOT)
                    tried = false
                }
            }
        } catch (e: Throwable) {
            if (!tried) staged.discard()
            throw e
        } finally {
            hears.stoppable(true)
        }
    }

    /** Whether the new file of [book], in its place, takes its very name: a ZIP book's does. */
    private fun isOver(book: String): Boolean = Formats.ext(Transfer.nameOf(book)) in Formats.ZIP

    /** Deletes [book], whose new file is in place beside it, unless it is no longer [original]; true when it is gone. */
    private fun remove(book: String, original: ShareUpload.Original): Boolean {
        // Nothing tells it apart from another file put there: kept.
        if (original.size < 0 && original.modified <= 0) return false
        val space = FileSpaces.of(book)
        return try {
            val there = space.stat(book) ?: return true
            if (there.isDirectory || there.isLink || there.size != original.size || there.modified != original.modified) return false
            space.remove(book)
            true
        } catch (e: IOException) {
            // Only the answer may have been lost.
            runCatching { space.insisting().stat(book) == null }.getOrDefault(false)
        }
    }

    /**
     * Moves [made], made from the book at [book], into the [OutputLocation], its folder made
     * with the first; [suffix] names it when its name is taken. A failure leaves nothing there.
     */
    fun toDevice(made: File, book: String, suffix: String, placer: Placer = Placer { _, _, put -> put() }): Placed =
        toDevice(made, null, placer) { taken -> FlatNames.output(Transfer.nameOf(book), suffix, taken) }

    /**
     * Moves [made] into the [OutputLocation] as [name]: over the file there while that is still
     * [over], else under the next free name when it is taken. A failure leaves what is there as it was.
     */
    fun toDeviceAs(made: File, name: String, over: Node? = null, placer: Placer = Placer { _, _, put -> put() }): Placed =
        toDevice(made, over, placer) { taken -> if (taken(name)) Transfer.keepBothName(name, isDir = false, taken) else name }

    /** Moves [made] into the [OutputLocation]: over the file there that is still [over], else under the name [free] gives, told which are taken. */
    private fun toDevice(made: File, over: Node?, placer: Placer, free: (taken: (String) -> Boolean) -> String): Placed {
        staged = null
        val near = OutputLocation.place(prefs).dir.let { if (it.isDirectory) it else it.parentFile ?: it }
        if (!claim(near, made.length() + Compactor.SPARE_BYTES)) throw ChangeRefused(ChangeRefused.Why.DEVICE_FULL)
        val place = OutputLocation.make(prefs)
        val dir = place.dir
        Compactor.sweep(dir)
        val part = File(dir, ".book.${System.nanoTime()}.part")
        try {
            // Copied where the cache is on other storage, and then read back.
            Transfer(alive = { hears.alive }, progress = { done, total -> hears.report(true, done, total) }, stoppable = hears::stoppable)
                .run(made.path, dir.path, part.name, move = true, replace = false)
            checkAlive()
            while (true) {
                val replaced = over?.let { File(dir, it.name) }?.takeIf { !over.isDirectory && DeviceSpace.stat(it.path) == over }
                val target = replaced ?: File(dir, free { File(dir, it).exists() })
                try {
                    placer.place(target.absolutePath, false) {
                        if (replaced != null) Files.move(part.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                        else if (!DeviceSpace.rename(part.path, target.path)) throw IOException("Could not rename ${part.name}")
                        false
                    }
                    this.place = place
                    return Placed(target.absolutePath)
                } catch (e: FileWork.NameTaken) {
                    // Taken just now: the next free name.
                }
            }
        } finally {
            part.delete()
        }
    }

    private fun checkAlive() {
        if (!hears.alive) throw CancellationException("Canceled")
    }

    private companion object {
        const val BUFFER = 1 shl 20
    }
}
