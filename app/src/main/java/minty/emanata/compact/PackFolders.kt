package minty.emanata.compact

import minty.emanata.files.ShareSpace
import minty.emanata.net.RemoteFile
import minty.emanata.net.Remotes
import minty.emanata.reader.ArchiveEntry
import minty.emanata.reader.ArchiveReader
import minty.emanata.reader.ComicInfo
import minty.emanata.util.Formats
import minty.emanata.util.NaturalOrder
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.util.Locale

/**
 * Which folders Pack takes: those holding images, and a `ComicInfo.xml` or ComicRack CE's
 * `ComicBook.xml` beside them, only;
 * OS litter aside. Unusual files (dot-files, dot-folders, empty files) are packed only when
 * the user says so, and never as pages.
 */
object PackFolders {
    /** Why a folder cannot be packed. */
    enum class Why { SUBFOLDERS, OTHER_FILES, NO_IMAGES, UNREADABLE }

    /** One of a folder's children as listed: its [name], whether a [dir], and a file's [size] (-1 when a share does not tell); [link] for a folder that is a link to another. */
    data class Child(val name: String, val dir: Boolean = false, val size: Long = 1, val link: Boolean = false)

    /**
     * What a folder holds: the [images] to pack, in natural order, its [extras] (a
     * `ComicInfo.xml`, a `ComicBook.xml`) and its [unusual] files and dot-folders, which go in only when wanted;
     * else [why] not.
     */
    class Contents(val images: List<File>, val why: Why?, val extras: List<File> = emptyList(), val unusual: List<File> = emptyList()) {
        /** What goes into the CBZ, in natural order of their paths: [images], [extras], and with [unusualToo] every file of [unusual], dot-folders' too. */
        fun packed(dir: File, unusualToo: Boolean): List<File> {
            val more = if (unusualToo) unusualFiles() else emptyList()
            return (images + extras + more).sortedWith(compareBy(NaturalOrder) { pathIn(dir, it) })
        }

        /** Every file of [unusual] as it is now, dot-folders' too. Blocking. */
        fun unusualFiles(): List<File> = unusual.flatMap {
            if (it is RemoteFile) filesOf(it) else if (it.isDirectory) it.walkTopDown().filter { f -> f.isFile }.toList() else listOf(it)
        }

        /** [file], or the files in that folder on a share, linked folders left out; throws when the share does not list one whole. */
        private fun filesOf(file: RemoteFile): List<File> =
            if (!file.isDirectory) listOf(file) else if (isLink(file)) emptyList() else ShareSpace.wholeOf(file.path).flatMap(::filesOf)
    }

    /** OS litter beside the images, left out and removed with the folder. */
    fun isJunk(name: String): Boolean = FlatNames.isJunk(name) || name.lowercase(Locale.ROOT) in MORE_JUNK

    /** An OS litter folder (`__MACOSX/`, `@eaDir/`): removed, whole, with the folder. */
    fun isJunkFolder(name: String): Boolean = !isDotName(name) && FlatNames.isJunk("$name/-")

    /** A file Pack packs beside the images: `ComicInfo.xml`, or ComicRack CE's `ComicBook.xml`. */
    fun isExtra(name: String): Boolean = EXTRAS.any { name.equals(it, ignoreCase = true) }

    /** A child asked about: a dot-folder, or a file (not litter) that is a dot-file or empty. */
    fun isUnusual(child: Child): Boolean =
        if (child.dir) isDotName(child.name) else !isJunk(child.name) && (isDotName(child.name) || child.size == 0L)

    /** Why a folder holding [children] cannot be packed; null when it can. */
    fun why(children: List<Child>): Why? {
        if (children.any { it.dir && (it.link || !isJunkFolder(it.name) && !isUnusual(it)) }) return Why.SUBFOLDERS
        val files = children.filter { !it.dir && !isJunk(it.name) && !isUnusual(it) }
        if (files.any { !Formats.isImageName(it.name) && !isExtra(it.name) }) return Why.OTHER_FILES
        return if (files.none { Formats.isImageName(it.name) }) Why.NO_IMAGES else null
    }

    /** What [dir] holds now. Blocking. */
    fun of(dir: File): Contents = try {
        dir.listFiles()?.let { of(it.asList()) }
    } catch (e: IOException) {
        null
    } ?: Contents(emptyList(), Why.UNREADABLE)

    /** What a folder holds, [listed] just now. Blocking; throws when its share does not tell whether a folder in it is a link. */
    fun of(listed: List<File>): Contents {
        val children = listed.map { it to childOf(it) }
        val why = why(children.map { it.second })
        if (why != null) return Contents(emptyList(), why)
        val order = compareBy<File, String>(NaturalOrder) { it.name }
        val unusual = children.filter { isUnusual(it.second) }.map { it.first }.sortedWith(order)
        val usual = children.filter { !it.second.dir && !isJunk(it.second.name) && !isUnusual(it.second) }.map { it.first }
        val (extras, images) = usual.partition { isExtra(it.name) }
        return Contents(images.sortedWith(order), null, extras.sortedWith(order), unusual)
    }

    /** [file] as listed in its folder; on a share a folder is asked whether it is a link only when it would not be in the way anyway. */
    private fun childOf(file: File): Child {
        if (file !is RemoteFile) return Child(file.name, !file.isFile, if (file.isFile) file.length() else 0)
        if (!file.isDirectory) return Child(file.name, size = file.stat()?.size ?: -1)
        return Child(file.name, dir = true, size = 0, link = (isJunkFolder(file.name) || isDotName(file.name)) && isLink(file))
    }

    /** True when folder [dir] on a share is a link to another. */
    fun isLink(dir: RemoteFile): Boolean = dir.stat()?.isLink == true || Remotes.isLink(dir.path)

    /** The first of [dirs] that cannot be packed, with why; null when all can. Blocking. */
    fun firstBlocked(dirs: List<File>): Pair<File, Why>? {
        for (dir in dirs) of(dir).why?.let { return dir to it }
        return null
    }

    /** [file]'s path in [dir], `/`-separated. */
    fun pathIn(dir: File, file: File): String =
        if (file is RemoteFile) file.path.removePrefix(dir.path.replace(File.separatorChar, '/') + "/") else file.relativeTo(dir).invariantSeparatorsPath

    /** A dot-file or dot-folder name; `...Extras` and other names opening with an ellipsis are not. */
    private fun isDotName(name: String) = name.startsWith('.') && !name.startsWith("..")

    private val EXTRAS = listOf(ComicInfo.FILE_NAME, ComicInfo.COMIC_BOOK_NAME)

    /** `.nomedia` and the thumbnail caches some systems leave. */
    private val MORE_JUNK = setOf(".nomedia", "ehthumbs.db", "ehthumbs_vista.db")
}

/** Reads [files], a folder's or copies of them, as the entries of an archive named [paths], with the CRC-32s their contents must have where known ([crcs]). */
class FolderReader(private val files: List<File>, paths: List<String>, crcs: List<Long>? = null) : ArchiveReader {
    /** Names them by their paths in [dir] (by file names without it). */
    constructor(files: List<File>, dir: File? = null) : this(files, files.map { if (dir == null) it.name else PackFolders.pathIn(dir, it) })

    override val entries: List<ArchiveEntry> = files.mapIndexed { i, f -> ArchiveEntry(paths[i], f.length(), i, crcs?.get(i) ?: -1) }

    override fun <T> read(entry: ArchiveEntry, block: (InputStream) -> T): T = FileInputStream(looseFile(entry)).use(block)

    /** The file [entry] is. */
    override fun looseFile(entry: ArchiveEntry): File = files[entry.index]

    override fun close() = Unit
}
