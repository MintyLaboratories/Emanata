package minty.emanata.util

import minty.emanata.data.EntryType
import minty.emanata.net.Remotes
import java.io.File

/**
 * What lists leave out unless "Show hidden files" is on: names starting with a dot, and on
 * shares books named `~…`, as a book is while it is uploaded.
 */
object HiddenNames {
    /** What a book's name starts with while it is uploaded to a share. */
    const val UPLOAD = "~"

    fun isHidden(file: File): Boolean = isHidden(file.name, Remotes.isRemote(file.path))

    fun isHidden(name: String, onShare: Boolean): Boolean =
        name.startsWith('.') || onShare && name.startsWith(UPLOAD) && Formats.typeOf(name).let { it == EntryType.ARCHIVE || it == EntryType.PDF }
}
