package minty.emanata.meta

import minty.emanata.data.Xxh3
import minty.emanata.reader.ArchiveEntry
import minty.emanata.util.NaturalOrder
import java.io.ByteArrayOutputStream
import java.util.Locale

/**
 * The hash Emanata data is bound to ([EmanataData.pages]): XXH3-64 over a book's page
 * entries only, so other tools may edit its ComicInfo.xml or comment without breaking it.
 * Which entries count as pages, and their order ([NaturalOrder]), are fixed per version: a
 * later change to either needs a new version, not a change to an existing one. Data of every
 * [KNOWN] version is still read; new data is written with [VERSION].
 */
object PagesHash {
    /** The page-set rule and byte layout [of] hashes by unless told otherwise; written as the element's `v`. */
    const val VERSION = 2

    /** Versions whose page sets are known, so their hashes can be checked. */
    val KNOWN = 1..VERSION

    /** Version 1's page extensions: the images and archives the reader listed when it was set. */
    private val PAGES_V1 = setOf(
        "jpg", "jpeg", "png", "gif", "bmp", "webp", "avif", "heic", "heif", "jxl", "tif", "tiff",
        "zip", "cbz", "rar", "cbr", "7z", "cb7", "tar", "cbt"
    )

    /** Version 2's page extensions: version 1's plus JPEG 2000. */
    private val PAGES_V2 = PAGES_V1 + setOf("jp2", "j2k", "jpx")

    private fun extensions(version: Int) = when (version) {
        1 -> PAGES_V1
        2 -> PAGES_V2
        else -> throw IllegalArgumentException("pages hash version $version")
    }

    /**
     * True when entry [path] of [size] bytes counts as a page under [version]: an image or an
     * inner archive (which stands for its pages) by extension, not empty, and neither hidden
     * nor under a hidden or `__MACOSX` folder.
     */
    fun isPage(path: String, size: Long, version: Int = VERSION): Boolean {
        val extensions = extensions(version)
        if (size == 0L) return false
        val parts = path.split('/', '\\').filter { it.isNotEmpty() && it != "." && it != ".." }
        val last = parts.lastOrNull() ?: return false
        if (parts.any { (it.startsWith('.') && !it.startsWith("..")) || it.equals("__MACOSX", ignoreCase = true) }) return false
        val dot = last.lastIndexOf('.')
        return dot >= 0 && last.substring(dot + 1).lowercase(Locale.ROOT) in extensions
    }

    /** The entries of [entries] that are pages under [version] ([isPage]), in natural order of their paths. */
    fun pages(entries: List<ArchiveEntry>, version: Int = VERSION): List<ArchiveEntry> =
        entries.filter { isPage(it.path, it.size, version) }.sortedWith(compareBy(NaturalOrder) { it.path })

    /**
     * The pages hash of a book whose archive holds [entries]: [hash] over each page under [version] ([pages]) as
     * its path in UTF-8, its uncompressed size and its CRC-32 in decimal, each followed by NUL.
     * Null when a page's size or CRC-32 is not known (TAR, and RAR or 7z as read today).
     */
    fun of(entries: List<ArchiveEntry>, hash: Xxh3, version: Int = VERSION): Long? {
        val pages = pages(entries, version)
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
