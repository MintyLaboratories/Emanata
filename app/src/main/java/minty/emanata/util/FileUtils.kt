package minty.emanata.util

import android.content.Context
import android.text.format.Formatter
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import java.io.File
import java.nio.file.Files
import java.util.Locale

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

    /** The longest name storage takes: in UTF-8 bytes on the device, in characters (UTF-16) on some shares. */
    private const val STORED_NAME = 255

    /** The longest name [aside] makes: what goes around it in a hidden file's name fits too. */
    private const val ASIDE_NAME_BYTES = 220

    /**
     * [name] as a file or folder name any storage takes, cards and drives included: characters
     * they refuse replaced, not hidden (a leading `.` or `~`), without dots or spaces at its end,
     * and cut short before its extension when long.
     */
    fun portableName(name: String): String {
        val clean = name.map { if (it in NOT_PORTABLE || it.isISOControl()) '_' else it }.joinToString("").trim().trimStart('.', '~', ' ')
        val dot = clean.lastIndexOf('.').takeIf { it > 0 && Formats.isOpenable(clean) } ?: clean.length
        val ext = clean.substring(dot)
        return cut(clean.substring(0, dot), MAX_NAME_BYTES - ext.length).trimEnd('.', ' ').ifEmpty { "Book" } + ext
    }

    /** [text] cut short to [max] UTF-8 bytes, and to [chars] characters. */
    private fun cut(text: String, max: Int, chars: Int = Int.MAX_VALUE): String {
        var end = text.length
        while (end > 0 && (end > chars || text.substring(0, end).toByteArray(Charsets.UTF_8).size > max)) end = text.offsetByCodePoints(end, -1)
        return text.substring(0, end)
    }

    /** [stem] with [tail] behind it, a name made from [name]: cut short before [tail] where storage takes no longer one. */
    fun named(stem: String, tail: String, name: String): String =
        cut(stem, maxOf(STORED_NAME, name.toByteArray(Charsets.UTF_8).size) - tail.toByteArray(Charsets.UTF_8).size, maxOf(STORED_NAME, name.length) - tail.length) + tail

    /**
     * [name] as a hidden file beside it bears it: a long one cut short before its extension, a
     * hash of the whole telling it from others cut alike.
     */
    fun aside(name: String): String {
        if (name.toByteArray(Charsets.UTF_8).size <= ASIDE_NAME_BYTES) return name
        val ext = if (Formats.isOpenable(name)) name.substring(name.lastIndexOf('.')) else ""
        val tail = String.format(Locale.ROOT, "~%08x", name.hashCode()) + ext
        return cut(name.removeSuffix(ext), ASIDE_NAME_BYTES - tail.length) + tail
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
