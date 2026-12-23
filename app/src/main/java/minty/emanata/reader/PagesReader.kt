package minty.emanata.reader

import minty.emanata.net.RemotePages
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * A book whose pages its server sends one by one ([RemotePages.Each]), as an archive of them.
 * Each page asked for is kept as a file under [dir], named apart from what [ExtractingReader]
 * keeps there, and read from it afterwards. Pages kept of another [version] of the book go;
 * their names tell versions apart for whatever is kept by them.
 * A page two readers want at once is asked for once.
 * Closing tells [onClosed]; the kept files stay, for the cache to trim.
 */
class PagesReader(private val pages: RemotePages.Each, private val dir: File, version: String = "", private val onClosed: () -> Unit = {}) : ArchiveReader {
    override val entries: List<ArchiveEntry> = List(pages.count.coerceIn(0, MAX_PAGES)) { i ->
        ArchiveEntry("%05d%s.%s".format(i + 1, if (version.isEmpty()) "" else "-$version", pages.ext), -1, i)
    }

    /** What the files of this version's pages are named, before their place. */
    private val prefix = "$PAGE$version-"

    init {
        dir.listFiles { f -> f.name.startsWith(PAGE) && !f.name.startsWith(prefix) }?.forEach { it.delete() }
    }

    /** One lock per page being asked for. */
    private val asking = ConcurrentHashMap<Int, Any>()

    override fun <T> read(entry: ArchiveEntry, block: (InputStream) -> T): T = fileOf(entry.index).inputStream().use(block)

    /** Page [index]'s file, asked for first when it is not kept. */
    private fun fileOf(index: Int): File {
        val file = File(dir, "$prefix$index")
        if (file.isFile) return file
        synchronized(asking.getOrPut(index) { Any() }) {
            if (file.isFile) return file
            val bytes = pages.read(index)
            if (ImageKind.sniff(bytes) == null) throw IOException("Page ${index + 1} is no image")
            dir.mkdirs()
            val part = File.createTempFile("$prefix$index-", ".part", dir)
            try {
                part.writeBytes(bytes)
                if (!part.renameTo(file) && !file.isFile) throw IOException("Could not keep page ${index + 1}")
            } finally {
                part.delete()
            }
        }
        asking.remove(index)
        return file
    }

    override fun close() = onClosed()

    companion object {
        /** The most pages a book may have. */
        const val MAX_PAGES = 10_000
        private const val PAGE = "page"
    }
}
