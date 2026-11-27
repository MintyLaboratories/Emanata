package minty.emanata.meta

import minty.emanata.data.Xxh3
import minty.emanata.reader.ArchiveEntry
import minty.emanata.util.NaturalOrder
import java.io.ByteArrayOutputStream
import java.util.Locale

/**
 * The hash Emanata data is bound to ([EmanataData.pages]): XXH3-64 over a book's page
 * entries only, so other tools may edit its ComicInfo.xml or comment without breaking it.
 * Which entries count as pages is fixed per [VERSION]: a later change to what the reader
 * lists as pages needs a new version, not a change here.
 */
object PagesHash {
    /** The page-set rule and byte layout [of] hashes by; written as the element's `v`. */
    const val VERSION = 1

    /** Version 1's page extensions: the images and archives the reader listed when it was set. */
    private val PAGES_V1 = setOf(
        "jpg", "jpeg", "png", "gif", "bmp", "webp", "avif", "heic", "heif", "jxl", "tif", "tiff",
        "zip", "cbz", "rar", "cbr", "7z", "cb7", "tar", "cbt"
    )

    /**
     * True when entry [path] of [size] bytes counts as a page under version 1: an image or an
     * inner archive (which stands for its pages) by extension, not empty, and neither hidden
     * nor under a hidden or `__MACOSX` folder.
     */
    fun isPage(path: String, size: Long): Boolean {
        if (size == 0L) return false
        val parts = path.split('/', '\\').filter { it.isNotEmpty() && it != "." && it != ".." }
        val last = parts.lastOrNull() ?: return false
        if (parts.any { (it.startsWith('.') && !it.startsWith("..")) || it.equals("__MACOSX", ignoreCase = true) }) return false
        val dot = last.lastIndexOf('.')
        return dot >= 0 && last.substring(dot + 1).lowercase(Locale.ROOT) in PAGES_V1
    }

    /** The entries of [entries] that are pages ([isPage]), in natural order of their paths. */
    fun pages(entries: List<ArchiveEntry>): List<ArchiveEntry> =
        entries.filter { isPage(it.path, it.size) }.sortedWith(compareBy(NaturalOrder) { it.path })

    /**
     * The pages hash of a book whose archive holds [entries]: [hash] over each page ([pages]) as
     * its path in UTF-8, its uncompressed size and its CRC-32 in decimal, each followed by NUL.
     * Null when a page's size or CRC-32 is not known (TAR, and RAR or 7z as read today).
     */
    fun of(entries: List<ArchiveEntry>, hash: Xxh3): Long? {
        val pages = pages(entries)
        if (pages.any { it.size < 0 || it.crc < 0 }) return null
        val out = ByteArrayOutputStream()
        for (p in pages) {
            for (field in listOf(p.path.toByteArray(Charsets.UTF_8), p.size.toString().toByteArray(), p.crc.toString().toByteArray())) {
                out.write(field)
                out.write(0)
            }
        }
        val bytes = out.toByteArray()
        return hash.hash(bytes, bytes.size)
    }

    /** [value] as the element writes it: 16 lowercase hex digits. */
    fun hex(value: Long): String = "%016x".format(value)

    /** [hex]'s text read back; null when it is not 16 hex digits. */
    fun parse(text: String?): Long? =
        text?.trim()?.takeIf { it.length == 16 && it.all { c -> c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F' } }?.toULong(16)?.toLong()
}
