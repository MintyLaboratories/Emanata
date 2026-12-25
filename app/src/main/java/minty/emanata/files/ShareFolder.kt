package minty.emanata.files

import minty.emanata.compact.PackFolders
import minty.emanata.net.RemoteException
import minty.emanata.net.RemoteFile
import java.io.File
import java.io.IOException

/**
 * A folder of loose images on a share as it was when read: what Pack takes of it ([contents]) and
 * every file in it, so that later only what was there then, unchanged, is ever deleted
 * ([remove]). Every call is blocking and throws when the share does not answer.
 */
class ShareFolder private constructor(val path: String, private val listed: List<RemoteFile>) {
    val contents: PackFolders.Contents = PackFolders.of(listed)

    /** What tells a file unchanged. */
    private data class Was(val size: Long, val modified: Long) {
        val known: Boolean get() = size >= 0 || modified > 0
    }

    /** The images, what goes with them and the unusual files, dot-folders' too, by path. */
    private val files: Map<String, Was> = (contents.images + contents.extras + contents.unusualFiles()).associate { it.path to wasOf(it as RemoteFile) }

    private val name: String get() = Transfer.nameOf(path)

    /** What goes into the CBZ ([PackFolders.Contents.packed]). */
    fun packed(unusualToo: Boolean): List<RemoteFile> = contents.packed(File(path), unusualToo).map { it as RemoteFile }

    /** Fails when the folder no longer holds just these files, each as it was. */
    fun checkUnchanged() {
        if (read(path).files != files) throw FileProblem(FileProblem.Kind.CHANGED, name)
    }

    /** Fails when the folder is a link: what goes from it would go from the folder it points to. */
    fun checkNoLink() {
        val space = FileSpaces.of(path)
        val node = space.stat(path) ?: throw FileProblem(FileProblem.Kind.GONE, name)
        if (space.isLink(path, node)) throw FileProblem(FileProblem.Kind.LINK, name)
    }

    /**
     * Deletes the folder, packed by now, file by file, each looked at once more just before it
     * goes, then its folders, each only once empty. True when it is gone. False, nothing deleted,
     * when it holds other files than when it was read, OS litter aside, or a link to a folder;
     * false, the rest staying, when a file changed since. Throws when the share fails or refuses
     * part way, the rest staying too.
     */
    fun remove(): Boolean {
        checkNoLink()
        val now = read(path)
        if (now.files != files || files.values.any { !it.known }) return false
        val going = LinkedHashMap(files)
        val folders = ArrayList<String>()
        for (f in now.listed) {
            if (f.path in files) continue
            val asked = contents.unusual.any { it.path == f.path }
            val goes = when {
                !f.isDirectory -> PackFolders.isJunk(f.name).also { going[f.path] = wasOf(f) }
                asked -> collect(f, folders) { it.path in files }
                else -> PackFolders.isJunkFolder(f.name) && collect(f, folders) { going[it.path] = wasOf(it); true }
            }
            if (!goes) return false
        }
        val space = FileSpaces.of(path)
        for ((file, was) in going) {
            val there = space.stat(file) ?: continue
            if (there.isDirectory || Was(there.size, there.modified) != was) return false
            gone { space.remove(file) }
        }
        for (folder in folders + path) gone { space.remove(folder) }
        return true
    }

    /** Adds [dir] to [folders] after those inside it; false when [takes] refuses a file in it, or a folder there is a link. */
    private fun collect(dir: RemoteFile, folders: MutableList<String>, takes: (RemoteFile) -> Boolean): Boolean {
        if (PackFolders.isLink(dir)) return false
        if (!dir.entries().all { if (it.isDirectory) collect(it, folders, takes) else takes(it) }) return false
        folders += dir.path
        return true
    }

    /** Runs [remove]; what is gone already counts as removed. */
    private fun gone(remove: () -> Unit) {
        try {
            remove()
        } catch (e: RemoteException) {
            if (e.reason != RemoteException.Reason.MISSING) throw e
        }
    }

    companion object {
        /** The folder at [path] as it is now; fails when its share does not tell of all in it: the CBZ would lack it. */
        fun read(path: String): ShareFolder = ShareFolder(path, ShareSpace.wholeOf(path))

        private fun wasOf(file: RemoteFile): Was = file.stat()?.let { Was(it.size, it.modified) } ?: throw IOException("Unknown: ${file.name}")
    }
}
