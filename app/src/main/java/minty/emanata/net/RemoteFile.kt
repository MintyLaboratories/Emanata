package minty.emanata.net

import minty.emanata.util.Formats
import minty.emanata.util.HiddenNames
import java.io.File
import java.io.FileFilter
import java.io.FilenameFilter

/**
 * A file or folder on a network share, at a `/net/id/…` path ([Remotes]), so the
 * library, covers and reader handle it as they handle a local [File]. Its kind,
 * size and times come from the listing that found it, else from [Remotes]; on the
 * main thread, where the network is never used, from what is remembered or a guess
 * by its name (a name a book could have is a file); likewise everywhere without
 * [askNetwork], for lists that must show at once (favorites, history). On a share
 * removed from the app, nothing exists. It is read-only: renaming, deleting and
 * making folders fail.
 */
class RemoteFile(
    private val where: String,
    @Volatile private var known: RemoteStat? = null,
    private val askNetwork: Boolean = true
) : File(where) {

    /** False for a file made never to ask the network for its stat. */
    val asksNetwork: Boolean get() = askNetwork

    /** Its stat as known now: found with it, remembered, or asked for off the main thread; null when unknown or gone. */
    fun stat(): RemoteStat? {
        // A size its listing left out may have been told since, by opening it.
        known?.takeIf { it.isDirectory || it.size >= 0 }?.let { return it }
        (Remotes.cachedStat(where) ?: known)?.let { return it }
        if (asked || !mayAsk()) return null
        asked = true
        return runCatching { Remotes.stat(where) }.getOrNull()?.also { known = it }
    }

    /** True once [stat] asked the share, so a file found missing is not asked for again. */
    @Volatile
    private var asked = false

    /** Its stat asked for now, off the main thread; null when nothing is there. Throws when the share fails. */
    fun fresh(): RemoteStat? = Remotes.stat(where).also {
        known = it
        asked = true
    }

    /**
     * Asks for its stat now ([fresh]), so that a file replaced since it was listed is not taken for
     * the one before; what is known stays when its share does not answer. Nothing is asked of a
     * catalog, whose own record of its books tells. Blocking.
     */
    fun refresh() {
        if (!Remotes.isCatalog(where)) runCatching { fresh() }
    }

    /**
     * True when it was replaced since it was listed: opened, its server tells another [size] or time ([modified]) than
     * then, and it is listed otherwise now ([refresh]). Some servers tell other times as they send a file than as they list it.
     */
    fun wasReplaced(size: Long, modified: Long): Boolean {
        val listed = stat() ?: return false
        if (Remotes.isCatalog(where)) return false
        val same = (listed.size < 0 || listed.size == size) && (listed.modified == 0L || modified == 0L || listed.modified == modified)
        if (same) return false
        refresh()
        return stat() != listed
    }

    /**
     * The bytes the file takes to fetch: as sure, else as only listed, else as its server tells on
     * opening it; 0 when nothing does. Blocking; throws when its stat cannot be had.
     */
    fun bytesToFetch(): Long {
        val stat = fresh()?.takeIf { !it.isDirectory } ?: return 0
        return maxOf(stat.size, stat.about).takeIf { it >= 0 } ?: runCatching { Remotes.open(where).use { it.length } }.getOrDefault(0)
    }

    /**
     * The bytes the file takes to fetch, for the question asked on a metered connection: its size
     * as known now, if only as listed, else as asked for ([bytesToFetch]); 0 when nothing tells,
     * and for a folder. Blocking.
     */
    fun weight(): Long {
        val stat = stat()
        if (stat?.isDirectory == true) return 0
        return stat?.let { maxOf(it.size, it.about) }?.takeIf { it >= 0 } ?: runCatching { bytesToFetch() }.getOrDefault(0)
    }

    /** The folder's entries; throws when the share fails, where [listFiles] gives null. */
    fun entries(): List<RemoteFile> = Remotes.list(where)

    /** True when the stat is unknown and only a guess can be made (on the main thread). */
    private fun guessing(): Boolean = known == null && Remotes.cachedStat(where) == null && !mayAsk()

    /** False where the network is not used for a stat: on the main thread, or for a file made not to ask. */
    private fun mayAsk(): Boolean = askNetwork && !Remotes.onMainThread()

    private fun guessDirectory(): Boolean = !Formats.isOpenable(name)

    override fun getPath(): String = where

    override fun getAbsolutePath(): String = where

    override fun getCanonicalPath(): String = where

    override fun getAbsoluteFile(): File = this

    override fun getCanonicalFile(): File = this

    override fun toString(): String = where

    override fun getName(): String = where.substringAfterLast('/')

    override fun getParent(): String? = where.substringBeforeLast('/', "").ifEmpty { null }

    override fun getParentFile(): File? = parent?.let { Remotes.file(it) }

    override fun isAbsolute(): Boolean = true

    override fun exists(): Boolean = !orphan() && (guessing() || stat() != null)

    override fun isDirectory(): Boolean = !orphan() && if (guessing()) guessDirectory() else stat()?.isDirectory == true

    override fun isFile(): Boolean = !orphan() && if (guessing()) !guessDirectory() else stat()?.isDirectory == false

    private fun orphan(): Boolean = Remotes.isOrphan(where)

    override fun isHidden(): Boolean = HiddenNames.isHidden(name, onShare = true)

    override fun length(): Long = stat()?.takeIf { !it.isDirectory }?.size?.coerceAtLeast(0) ?: 0L

    override fun lastModified(): Long = stat()?.modified ?: 0L

    /** When it was made, where the share tells (0 = unknown). */
    fun created(): Long = stat()?.created ?: 0L

    override fun canRead(): Boolean = exists()

    override fun canWrite(): Boolean = false

    override fun canExecute(): Boolean = false

    override fun list(): Array<String>? = listFiles()?.map { it.name }?.toTypedArray()

    override fun list(filter: FilenameFilter?): Array<String>? =
        listFiles()?.filter { filter == null || filter.accept(this, it.name) }?.map { it.name }?.toTypedArray()

    override fun listFiles(): Array<File>? = runCatching { entries() }.getOrNull()?.toTypedArray()

    override fun listFiles(filter: FilenameFilter?): Array<File>? =
        listFiles()?.filter { filter == null || filter.accept(this, it.name) }?.toTypedArray()

    override fun listFiles(filter: FileFilter?): Array<File>? =
        listFiles()?.filter { filter == null || filter.accept(it) }?.toTypedArray()

    override fun delete(): Boolean = false

    override fun renameTo(dest: File): Boolean = false

    override fun mkdir(): Boolean = false

    override fun mkdirs(): Boolean = false

    override fun createNewFile(): Boolean = false

    override fun setLastModified(time: Long): Boolean = false

    override fun setReadOnly(): Boolean = false

    override fun getTotalSpace(): Long = 0L

    override fun getFreeSpace(): Long = 0L

    override fun getUsableSpace(): Long = 0L
}
