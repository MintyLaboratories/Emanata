package minty.emanata.files

import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Base64

/**
 * The files [ShareUpload] makes on shares, kept in [dir] on the device from just before each
 * is made until it is in place or gone: what the app stopping leaves behind is put right from it.
 */
class UploadJournal(private val dir: File) {
    /**
     * An upload at [part], holding [content] once complete, begun at [made]. While it takes
     * the place of the book at [target], that book is set aside at [aside]; both null until then.
     */
    data class Entry(
        val id: String,
        val part: String,
        val content: Content,
        val made: Long,
        val target: String? = null,
        val aside: String? = null
    )

    /** What tells a file apart from any other: its [length] and its first and last bytes ([ENDS_BYTES] at most). */
    class Content(val length: Long, val head: ByteArray, val tail: ByteArray) {
        /** Where [tail] starts. */
        val tailAt: Long get() = length - tail.size

        companion object {
            const val ENDS_BYTES = 1024

            val EMPTY = Content(0, ByteArray(0), ByteArray(0))

            /** The content of [path] in [space]; blocking. */
            fun of(space: FileSpace, path: String): Content {
                val length = space.stat(path)?.size ?: throw IOException("Gone: $path")
                val ends = minOf(length, ENDS_BYTES.toLong()).toInt()
                return Content(length, space.peek(path, 0, ends), space.peek(path, length - ends, ends))
            }
        }
    }

    /** Keeps [entry], in place of the one with its id, on the device's storage before returning. */
    fun put(entry: Entry) {
        dir.mkdirs()
        val base64 = Base64.getEncoder()
        val json = JSONObject()
            .put("part", entry.part)
            .put("length", entry.content.length)
            .put("head", base64.encodeToString(entry.content.head))
            .put("tail", base64.encodeToString(entry.content.tail))
            .put("made", entry.made)
            .putOpt("target", entry.target)
            .putOpt("aside", entry.aside)
        val temp = File(dir, entry.id + ".tmp")
        FileOutputStream(temp).use { out ->
            out.write(json.toString().toByteArray())
            out.fd.sync()
        }
        Files.move(temp.toPath(), fileOf(entry.id).toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    fun remove(entry: Entry) {
        fileOf(entry.id).delete()
    }

    /** The entries kept, oldest first; an unreadable one is left out. */
    fun entries(): List<Entry> = dir.listFiles { f -> f.name.endsWith(SUFFIX) }.orEmpty().mapNotNull(::read).sortedBy { it.made }

    private fun read(file: File): Entry? = runCatching {
        val o = JSONObject(file.readText())
        val base64 = Base64.getDecoder()
        Entry(
            file.name.removeSuffix(SUFFIX), o.getString("part"),
            Content(o.getLong("length"), base64.decode(o.getString("head")), base64.decode(o.getString("tail"))),
            o.getLong("made"), o.optString("target").ifEmpty { null }, o.optString("aside").ifEmpty { null }
        )
    }.getOrNull()

    private fun fileOf(id: String) = File(dir, id + SUFFIX)

    private companion object {
        const val SUFFIX = ".json"
    }
}
