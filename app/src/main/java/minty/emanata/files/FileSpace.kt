package minty.emanata.files

import androidx.annotation.VisibleForTesting
import minty.emanata.net.RemoteFile
import minty.emanata.net.Remotes
import minty.emanata.net.ShareKind
import minty.emanata.util.FileUtils
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.text.Normalizer

/**
 * A file or folder as a [FileSpace] finds it: a folder's size is 0, a file's -1 when
 * unknown; [isLink] for a symbolic link or junction.
 */
data class Node(val name: String, val isDirectory: Boolean, val size: Long, val modified: Long = 0, val isLink: Boolean = false)

/**
 * Where files live, by the app's paths: the device's storage, or one share. Every call
 * may be blocking I/O; failures throw.
 */
interface FileSpace {
    /** True when [other] is the same place, where [rename] can move between them. */
    fun sameAs(other: FileSpace): Boolean

    /** What is at [path]; null when nothing is. */
    fun stat(path: String): Node?

    /** The entries of folder [path]. */
    fun list(path: String): List<Node>

    /**
     * [list], failing when the folder holds anything this space cannot tell of: a copy would lack it. Where
     * [missing] hears the names of such items, only when none can be named, or it did not come whole.
     */
    fun listWhole(path: String, missing: ((name: String) -> Unit)? = null): List<Node> = list(path)

    /** True when [node], at [path], is a link, folders asked themselves where listings do not tell. */
    fun isLink(path: String, node: Node): Boolean = node.isLink

    /** Fails when this space cannot hold anything of [path]'s name, as far as that is known beforehand. */
    fun checkName(path: String) {}

    /** Makes folder [path]; fails when anything is there. */
    fun mkdir(path: String)

    /** Reads file [path] from its start. */
    fun open(path: String): InputStream

    /**
     * Writes [length] bytes from [input] as the new file [path], all of them stored once
     * it returns; fails when anything is there. A failure may leave part of it behind.
     */
    fun create(path: String, input: InputStream, length: Long, modified: Long)

    /**
     * Renames or moves [from] to [to] within this space; fails when anything is at [to].
     * False when this space cannot move between the two (another drive of the device).
     */
    fun rename(from: String, to: String): Boolean

    /**
     * Renames [from] to [to] in its folder, going by the folder's listing alone: storage that
     * ignores case may go on finding an item by a name once looked up, after it moved away, and
     * may then rename to that name without doing anything. False unless [to] is listed in the end.
     */
    fun renameByListing(from: String, to: String): Boolean = rename(from, to) && lists(to)

    /** Deletes the file or folder [path] with everything inside; a link inside goes itself, never what it points to. */
    fun delete(path: String)

    /** Deletes the file, link or empty folder [path]; fails on a folder with anything inside. */
    fun remove(path: String)

    /** As [remove], for [path] just found to be a file and no link: a share is not asked again what it is. */
    fun removeFile(path: String) = remove(path)

    /** Deletes [path], left behind by a failure: tried even while its share counts as unreachable. */
    fun discard(path: String) = delete(path)

    /** Copies file [from] to the new file [to] without passing through the device; false when it cannot. */
    fun copy(from: String, to: String, progress: (Long) -> Unit): Boolean = false

    /** Up to [count] bytes of file [path] at [position], fewer only at its end; for a few bytes. */
    fun peek(path: String, position: Long, count: Int): ByteArray

    /** Sets when the file or folder at [path] was modified, where this space lets it be told. */
    fun setModified(path: String, time: Long) {}

    /** Free bytes where [path] is; null when that is not told. */
    fun free(path: String): Long? = null

    /** This space, asked even while its share counts as unreachable: to put right what a failure left. */
    fun insisting(): FileSpace = this

    /** False when [copy] is one request that canceling cannot stop part way. */
    val copyStops: Boolean get() = true
}

/** Whether the folder of [path] lists it, its accents in either form; true when the folder cannot be listed. */
private fun FileSpace.lists(path: String): Boolean {
    fun composed(name: String) = Normalizer.normalize(name, Normalizer.Form.NFC)
    val name = composed(Transfer.nameOf(path))
    return runCatching { list(Transfer.parentOf(path)) }.getOrNull()?.any { composed(it.name) == name } ?: true
}

/** The device's storage, through [File]. */
object DeviceSpace : FileSpace {
    /** Whether a folder can be written; tests stand in read-only ones. */
    @VisibleForTesting
    internal var canWrite: (File) -> Boolean = { it.canWrite() }

    /**
     * Why a change to [paths] failed: the folder one of them is in takes no changes, as an
     * SD card's before Android 11, else [otherwise]. A side name is told as the item it stands for.
     */
    private fun failure(otherwise: IOException, vararg paths: String): IOException {
        val kept = paths.map(::File).firstOrNull { f -> f.parentFile?.let { it.isDirectory && !canWrite(it) } == true }
        return if (kept == null) otherwise else FileProblem(FileProblem.Kind.READ_ONLY, Transfer.itemName(kept.name))
    }

    /** That the item at [path], or the one its side name stands for, failed as [kind]. */
    private fun stopped(kind: FileProblem.Kind, path: String) = FileProblem(kind, Transfer.itemName(File(path).name))

    override fun sameAs(other: FileSpace) = other === this

    override fun stat(path: String): Node? {
        val f = File(path)
        if (!f.exists()) return null
        return nodeOf(f)
    }

    override fun list(path: String): List<Node> = (File(path).listFiles() ?: throw stopped(FileProblem.Kind.NOT_READ, path)).map(::nodeOf)

    private fun nodeOf(f: File): Node {
        val dir = f.isDirectory
        return Node(f.name, dir, if (dir) 0 else f.length(), f.lastModified(), Files.isSymbolicLink(f.toPath()))
    }

    override fun mkdir(path: String) {
        val dir = File(path)
        if (!dir.mkdir()) throw failure(if (dir.exists()) FileWork.NameTaken(dir.name) else stopped(FileProblem.Kind.NOT_MADE, path), path)
    }

    override fun open(path: String): InputStream = File(path).inputStream()

    /** Synced to storage before returning, so a move may then delete its source. */
    override fun create(path: String, input: InputStream, length: Long, modified: Long) {
        val file = File(path)
        val made = try {
            file.createNewFile()
        } catch (e: IOException) {
            throw failure(e, path)
        }
        if (!made) throw FileWork.NameTaken(file.name)
        FileOutputStream(file).use { out ->
            input.copyTo(out, BUFFER)
            out.fd.sync()
        }
        if (modified > 0) file.setLastModified(modified)
    }

    override fun peek(path: String, position: Long, count: Int): ByteArray = RandomAccessFile(path, "r").use { file ->
        file.seek(position)
        filled(count) { bytes, n -> file.read(bytes, n, count - n) }
    }

    override fun rename(from: String, to: String): Boolean {
        val target = File(to)
        if (target.exists()) throw FileWork.NameTaken(target.name)
        if (File(from).renameTo(target)) return true
        // Across drives renameTo fails: copied instead. Elsewhere a failure is one.
        if (File(from).exists() && !target.exists() && driveOf(from) != driveOf(to)) return false
        throw failure(stopped(FileProblem.Kind.NOT_RENAMED, from), from, to)
    }

    override fun setModified(path: String, time: Long) {
        File(path).setLastModified(time)
    }

    /** Never asks for [to]: an item listed by that name in any case fails it, as this storage may write over it. */
    override fun renameByListing(from: String, to: String): Boolean {
        val target = File(to)
        val own = File(from).name
        if (target.parentFile?.list()?.any { it != own && it.equals(target.name, ignoreCase = true) } == true) throw FileWork.NameTaken(target.name)
        if (!File(from).renameTo(target)) throw failure(stopped(FileProblem.Kind.NOT_RENAMED, from), from, to)
        return lists(to)
    }

    override fun delete(path: String) {
        val file = File(path)
        if (!FileUtils.deleteTree(file) && file.exists()) throw failure(stopped(FileProblem.Kind.NOT_DELETED, path), path)
    }

    override fun remove(path: String) {
        val file = File(path)
        if (!file.delete() && (file.exists() || Files.isSymbolicLink(file.toPath()))) throw failure(stopped(FileProblem.Kind.NOT_DELETED, path), path)
    }

    /** The mount [path] is on, as far as paths tell: `/storage/<volume>`, else its first two names. */
    private fun driveOf(path: String): String =
        path.replace(File.separatorChar, '/').split('/').filter { it.isNotEmpty() }.take(2).joinToString("/")

    private const val BUFFER = 1 shl 20
}

/** Share [id], through [Remotes]; [insists] to ask it even while it counts as unreachable. */
class ShareSpace(val id: String, private val insists: Boolean = false) : FileSpace {
    override fun sameAs(other: FileSpace) = other is ShareSpace && other.id == id

    override fun stat(path: String): Node? = Remotes.stat(path, eager = insists)?.let { Node(it.name, it.isDirectory, it.size, it.modified, it.isLink) }

    override fun list(path: String): List<Node> = Remotes.list(path, eager = insists).map(::nodeOf)

    override fun listWhole(path: String, missing: ((name: String) -> Unit)?): List<Node> = wholeOf(path, insists, missing).map(::nodeOf)

    private fun nodeOf(f: RemoteFile): Node {
        val s = f.stat()
        return Node(f.name, s?.isDirectory == true, s?.size ?: -1, s?.modified ?: 0, s?.isLink == true)
    }

    override fun isLink(path: String, node: Node): Boolean = node.isLink || node.isDirectory && Remotes.isLink(path)

    override fun checkName(path: String) = Remotes.checkName(path)

    override fun mkdir(path: String) = Remotes.mkdir(path)

    override fun open(path: String): InputStream = Remotes.wholeStream(path)

    /** Shares set their own modification times. */
    override fun create(path: String, input: InputStream, length: Long, modified: Long) = Remotes.create(path, input, length)

    override fun rename(from: String, to: String): Boolean {
        Remotes.rename(from, to, eager = insists)
        return true
    }

    override fun delete(path: String) = Remotes.delete(path)

    override fun remove(path: String) = Remotes.remove(path)

    override fun removeFile(path: String) = Remotes.removeFile(path)

    override fun discard(path: String) = Remotes.discard(path)

    override fun copy(from: String, to: String, progress: (Long) -> Unit): Boolean = Remotes.copy(from, to, progress)

    override fun peek(path: String, position: Long, count: Int): ByteArray = Remotes.open(path, eager = insists).use { input ->
        filled(count) { bytes, n -> input.read(position + n, bytes, n, count - n) }
    }

    override fun setModified(path: String, time: Long) = Remotes.setModified(path, time)

    override fun free(path: String): Long? = Remotes.space(id)?.first

    override fun insisting(): FileSpace = ShareSpace(id, insists = true)

    /** WebDAV copies a file in one COPY; SMB in pieces. */
    override val copyStops: Boolean get() = Remotes.share(id)?.kind != ShareKind.WEBDAV

    companion object {
        /** The entries of folder [path] on a share, failing when the share lists anything there without telling what it is, but for what [missing] hears ([FileSpace.listWhole]). When [eager], asked even while it counts as unreachable. */
        fun wholeOf(path: String, eager: Boolean = false, missing: ((name: String) -> Unit)? = null): List<RemoteFile> {
            var unread: String? = null
            val listed = Remotes.list(path, eager) { name, itself -> if (missing != null && !itself) missing(name) else if (unread == null) unread = name }
            unread?.let { throw FileProblem(FileProblem.Kind.NOT_READ, it) }
            return listed
        }
    }
}

/** Up to [count] bytes as [read] gives them, told the bytes to fill and how many it did; it returns 0 or less at the end. */
private inline fun filled(count: Int, read: (ByteArray, Int) -> Int): ByteArray {
    val bytes = ByteArray(count)
    var n = 0
    while (n < count) {
        val r = read(bytes, n)
        if (r <= 0) break
        n += r
    }
    return bytes.copyOf(n)
}

object FileSpaces {
    /** What stands for the device's storage; tests stand in one with drives and failures of their own. */
    @Volatile
    @set:VisibleForTesting
    internal var device: FileSpace = DeviceSpace

    /** The space [path] is in. */
    fun of(path: String): FileSpace = Remotes.idOf(path)?.let { ShareSpace(it) } ?: device
}
