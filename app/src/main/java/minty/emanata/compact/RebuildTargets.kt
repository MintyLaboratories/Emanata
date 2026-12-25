package minty.emanata.compact

import minty.emanata.files.ShareSpace
import minty.emanata.net.RemoteFile
import minty.emanata.net.Remotes
import minty.emanata.util.Formats
import minty.emanata.util.HiddenNames
import minty.emanata.util.NaturalOrder
import java.io.File
import java.io.IOException
import java.util.concurrent.CancellationException

/** The books Compact and Make compatible rebuild for a selection of books and folders. */
object RebuildTargets {
    /**
     * The paths of [books], then of every archive inside [folders] and their subfolders,
     * each folder's in natural order, hidden files and folders (`.name`) and links left out;
     * each once; [unread] hears each folder its share did not list whole, left out. Blocking I/O; throws
     * [CancellationException] once [stopped].
     */
    fun of(books: List<File>, folders: List<File>, unread: (File) -> Unit = {}, stopped: () -> Boolean = { false }): List<String> {
        val out = LinkedHashSet<String>()
        books.mapTo(out) { it.absolutePath }
        for (dir in folders) walk(dir, out, HashSet(), unread, stopped)
        return out.toList()
    }

    private fun walk(dir: File, out: MutableSet<String>, seen: MutableSet<String>, unread: (File) -> Unit, stopped: () -> Boolean) {
        if (stopped()) throw CancellationException("Stopped")
        // A folder reached twice (through a link) is walked once.
        if (!seen.add(runCatching { dir.canonicalPath }.getOrDefault(dir.absolutePath))) return
        val found = if (dir is RemoteFile) {
            try {
                ShareSpace.wholeOf(dir.path)
            } catch (e: IOException) {
                return unread(dir)
            }
        } else {
            dir.listFiles()?.asList() ?: return
        }
        val children = found.filterNot(HiddenNames::isHidden).sortedWith(compareBy(NaturalOrder) { it.name })
        for (f in children) {
            if (isLink(f)) continue
            if (f.isDirectory) walk(f, out, seen, unread, stopped) else if (f.isFile && Formats.isArchiveName(f.name)) out += f.absolutePath
        }
    }

    /** A share's folder is asked itself: Samba lists a link to one as that folder. */
    private fun isLink(f: File): Boolean = if (f is RemoteFile) {
        f.stat()?.isLink == true || f.isDirectory && runCatching { Remotes.isLink(f.path) }.getOrDefault(false)
    } else runCatching { java.nio.file.Files.isSymbolicLink(f.toPath()) }.getOrDefault(false)
}
