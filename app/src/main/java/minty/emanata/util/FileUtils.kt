package minty.emanata.util

import android.content.Context
import android.text.format.Formatter
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import java.io.File
import java.nio.file.Files

object FileUtils {
    fun formatSize(context: Context, bytes: Long): String =
        if (bytes <= 0) "0 B" else Formatter.formatShortFileSize(context, bytes)

    /**
     * True when [name] is a plain file or folder name: not empty, not "." or "..", and
     * with no path separator, so it can never point outside the folder it is created in.
     */
    fun isSafeName(name: String): Boolean =
        name.isNotBlank() && name != "." && name != ".." &&
            name.none { it == '/' || it == '\\' || it == '\u0000' }

    /** Characters FAT and exFAT storage takes in no name. */
    private const val NOT_PORTABLE = "\\/:*?\"<>|"

    /** The longest name [portableName] makes, in UTF-8 bytes: storage takes 255, and a file being written has a longer one. */
    private const val MAX_NAME_BYTES = 200

    /**
     * [name] as a file or folder name any storage takes, cards and drives included: characters
     * they refuse replaced, not hidden (a leading `.` or `~`), without dots or spaces at its end,
     * and cut short before its extension when long.
     */
    fun portableName(name: String): String {
        val clean = name.map { if (it in NOT_PORTABLE || it.isISOControl()) '_' else it }.joinToString("").trim().trimStart('.', '~', ' ')
        val dot = clean.lastIndexOf('.').takeIf { it > 0 && Formats.isOpenable(clean) } ?: clean.length
        val ext = clean.substring(dot)
        val stem = clean.substring(0, dot)
        var end = stem.length
        while (end > 0 && stem.substring(0, end).toByteArray(Charsets.UTF_8).size + ext.length > MAX_NAME_BYTES) end = stem.offsetByCodePoints(end, -1)
        return stem.substring(0, end).trimEnd('.', ' ').ifEmpty { "Book" } + ext
    }

    /**
     * Deletes [file] and everything below it. Symbolic links are removed as links and are
     * never followed, so a link inside the tree cannot cause files elsewhere to be deleted.
     */
    fun deleteTree(file: File): Boolean {
        var ok = true
        if (!Files.isSymbolicLink(file.toPath()) && file.isDirectory) {
            file.listFiles()?.forEach { ok = deleteTree(it) && ok }
        }
        return file.delete() && ok
    }
}

object Locales {
    /** Apply an app-wide locale using AppCompat's per-app language support. */
    fun apply(tag: String) {
        val locales = if (tag.isBlank() || tag == "system") {
            LocaleListCompat.getEmptyLocaleList()
        } else {
            LocaleListCompat.forLanguageTags(tag)
        }
        AppCompatDelegate.setApplicationLocales(locales)
    }
}
