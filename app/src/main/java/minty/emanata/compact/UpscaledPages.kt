package minty.emanata.compact

import minty.emanata.data.FreeSpace
import minty.emanata.net.ChangeRefused
import minty.emanata.reader.Seams
import minty.emanata.reader.SpreadSeams
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.CRC32

/**
 * Finished pages of books being upscaled, kept in [dir] (a cache) until their book is in place
 * ([forget]), so a job stopped, by whatever, goes on at its first unfinished page. A page is found
 * by its file's bytes and what made it ([keyOf]): another chain, setting or page finds none.
 * Each file is named after its own checksum too and put there whole, so a damaged or
 * half-written one is never read. Beside a page, or alone for one not made, may be the sides of
 * the image file it comes from ([putSides]), which tell the seams of the new book.
 */
class UpscaledPages(private val dir: File, private val free: (File) -> Long = FreeSpace::now) {
    /** A finished page: its [file], holding [bytes]. */
    class Page(val file: File, val bytes: ByteArray)

    /** The keys of the pages kept, as listed now: one damaged since is found out when it is taken ([get]). */
    fun keys(): Set<String> = dir.list().orEmpty().filter { it.endsWith(SUFFIX) }.mapTo(HashSet()) { it.substringBefore('-') }

    /** The page kept under [key], as just used; null when none is. One that does not read back as it was written goes. */
    fun get(key: String): Page? = get(key, SUFFIX)

    private fun get(key: String, suffix: String): Page? {
        for (file in dir.listFiles { f -> f.name.startsWith("$key-") && f.name.endsWith(suffix) }.orEmpty()) {
            val bytes = runCatching { file.readBytes() }.getOrNull()
            if (bytes != null && file.name == nameOf(key, bytes, suffix)) {
                file.setLastModified(System.currentTimeMillis())
                return Page(file, bytes)
            }
            file.delete()
        }
        return null
    }

    /** Keeps [bytes] under [key], on the device before it returns; throws [ChangeRefused] (full) where [Compactor.SPARE_BYTES] would not stay free. */
    fun put(key: String, bytes: ByteArray): Page = put(key, bytes, SUFFIX)

    private fun put(key: String, bytes: ByteArray, suffix: String): Page {
        dir.mkdirs()
        if (free(dir) - bytes.size < Compactor.SPARE_BYTES) throw ChangeRefused(ChangeRefused.Why.FULL)
        val temp = File(dir, "$key$TEMP")
        try {
            FileOutputStream(temp).use { out ->
                out.write(bytes)
                out.fd.sync()
            }
            val file = File(dir, nameOf(key, bytes, suffix))
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            return Page(file, bytes)
        } finally {
            temp.delete()
        }
    }

    /** Keeps [sides], those of the image file of the page under [key], as [put] keeps the page. */
    fun putSides(key: String, sides: SpreadSeams.Sides) {
        put(key, encode(sides), SIDES)
    }

    /** The sides kept under [key]; null when none are. */
    fun sides(key: String): SpreadSeams.Sides? = get(key, SIDES)?.let { runCatching { decode(it.bytes) }.getOrNull() }

    /** Deletes what is kept under [keys]: their book is in place. */
    fun forget(keys: Set<String>) {
        dir.listFiles()?.forEach { if (it.name.substringBefore('-') in keys) it.delete() }
    }

    /** The bytes the pages kept under [keys] take. */
    fun bytes(keys: Set<String>): Long =
        dir.listFiles { f -> f.name.endsWith(SUFFIX) && f.name.substringBefore('-') in keys }?.sumOf { it.length() } ?: 0L

    private fun nameOf(key: String, bytes: ByteArray, suffix: String) = "$key-%08x$suffix".format(CRC32().apply { update(bytes) }.value)

    /** The bands of the left, then the right side, each side's count of them first. */
    private fun encode(sides: SpreadSeams.Sides): ByteArray {
        val edges = listOf(sides.left, sides.right)
        val out = ByteBuffer.allocate(edges.sumOf { 4 + it.bands.size * BAND_FLOATS * 4 })
        for (edge in edges) {
            out.putInt(edge.bands.size)
            for (band in edge.bands) band.forEach(out::putFloat)
        }
        return out.array()
    }

    private fun decode(bytes: ByteArray): SpreadSeams.Sides {
        val data = ByteBuffer.wrap(bytes)
        fun edge() = SpreadSeams.Edge(List(data.getInt()) { FloatArray(BAND_FLOATS) { data.getFloat() } })
        return SpreadSeams.Sides(edge(), edge())
    }

    companion object {
        /** Bumped when pages would come out better, so older ones are made again. */
        const val VERSION = 1

        private const val SUFFIX = ".jxl"
        private const val SIDES = ".sides"

        /** Red, green and blue at each point of a band ([SpreadSeams.Edge]). */
        private const val BAND_FLOATS = Seams.LENGTH * 3
        private const val TEMP = ".tmp"

        /** How long pages of a job never taken up again are kept. */
        const val KEEP_MS = 7L * 24 * 60 * 60 * 1000

        /** Jobs reading or writing pages now. */
        private val jobs = AtomicInteger()

        /** What tells the image file [page] from others in keys ([keyOf]). */
        fun contentOf(page: ByteArray): String = sha256(page)

        /** The key of the page an image file of [content] ([contentOf]) becomes, made as [recipe] says. */
        fun keyOf(content: String, recipe: String): String = sha256("v$VERSION|${recipe.length}|$recipe|$content".toByteArray())

        private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

        /** Where the pages of [cacheDir]'s app are kept. */
        fun dirIn(cacheDir: File): File = File(cacheDir, "upscaled-pages")

        /** Runs [block], a job on the pages: none is cleared meanwhile. */
        fun <T> using(block: () -> T): T {
            jobs.incrementAndGet()
            try {
                return block()
            } finally {
                jobs.decrementAndGet()
            }
        }

        /** Deletes from [dir] pages last used [KEEP_MS] ago or more. */
        fun trim(dir: File, now: Long = System.currentTimeMillis()) {
            dir.listFiles()?.forEach { if (now - it.lastModified() >= KEEP_MS) it.delete() }
        }

        /** Deletes every page in [dir], but while a job uses them ([using]). */
        fun clear(dir: File) {
            if (jobs.get() == 0) dir.deleteRecursively()
        }
    }
}
