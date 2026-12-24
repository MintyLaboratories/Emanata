package minty.emanata.reader

import java.util.Locale

/**
 * Archive entries that are never pages: macOS resource forks (`__MACOSX/`, `._*`),
 * Synology's thumbnails (`@eaDir/`), hidden dotfiles and folders (`.DS_Store`), Windows
 * shell files and empty files.
 */
object ArchiveJunk {
    private val LITTER_FOLDERS = listOf("__MACOSX", "@eaDir")
    private val SHELL_FILES = setOf("thumbs.db", "ehthumbs.db", "desktop.ini")

    fun isJunk(path: String, size: Long): Boolean {
        if (size == 0L) return true
        val parts = path.split('/', '\\').filter { it.isNotEmpty() && it != "." && it != ".." }
        if (parts.any { isHidden(it) || isLitterFolder(it) }) return true
        return parts.lastOrNull()?.lowercase(Locale.ROOT) in SHELL_FILES
    }

    /** True for the [name] of a folder a system leaves beside files, whose own files are never pages. */
    fun isLitterFolder(name: String): Boolean = LITTER_FOLDERS.any { it.equals(name, ignoreCase = true) }

    /** A dotfile name; `...Extras` and other names opening with an ellipsis are not hidden. */
    internal fun isHidden(name: String) = name.startsWith('.') && !name.startsWith("..")
}
