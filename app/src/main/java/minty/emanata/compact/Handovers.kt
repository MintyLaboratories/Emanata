package minty.emanata.compact

import androidx.annotation.VisibleForTesting
import minty.emanata.data.BookCaches
import minty.emanata.data.BookId
import minty.emanata.data.ReadingDirection
import minty.emanata.meta.BookMetadata
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * Books' data waiting to follow their rebuilt files, kept in [dir] from just before a new
 * file takes a book's place until the data has followed it: the app stopping in between
 * is made good when it starts again.
 */
class Handovers(private val dir: File) {
    /**
     * The data of book [old] at [book] to hand to [new], its rebuilt file at [target]; the
     * book's file [removed] or not; book page `i` is now page [moves]`[i]` of [pageCount];
     * the pages byte-identical in the new file, whose caches follow them ([same]), none when null;
     * [namesKept] when the new file names its pages as the book did, its own charset kept;
     * [embedded], what "Embed metadata" put into the new file, null when it was not asked for;
     * [noAi] when it is to be read without AI, its pages having been through it.
     */
    class Entry(
        val old: BookId,
        val new: BookId,
        val book: String,
        val target: String,
        val removed: Boolean,
        val moves: IntArray,
        val pageCount: Int,
        val same: BookCaches.SamePages? = null,
        val namesKept: Boolean = false,
        val embedded: Embedded? = null,
        internal val file: File? = null,
        val noAi: Boolean = false
    )

    /** What was embedded in a file: the confirmed [direction], null when it holds none. */
    class Embedded(val direction: ReadingDirection?) {
        constructor(metadata: BookMetadata) : this(metadata.direction?.takeIf { it.vetted }?.dir)
    }

    /** Writes [entry] to the device before returning it, as kept, and [busy] until [remove]d or [release]d. */
    fun add(entry: Entry): Entry {
        dir.mkdirs()
        val json = JSONObject()
            .put("old", entry.old.hex)
            .put("new", entry.new.hex)
            .put("book", entry.book)
            .put("target", entry.target)
            .put("removed", entry.removed)
            .put("moves", JSONArray(entry.moves.toList()))
            .put("pageCount", entry.pageCount)
            .put("namesKept", entry.namesKept)
            .put("noAi", entry.noAi)
        entry.embedded?.let { json.put("embedded", it.direction?.key.orEmpty()) }
        entry.same?.let { same ->
            json.put(
                "same",
                JSONObject()
                    .put("pages", JSONArray(same.pages.toList()))
                    .put("oldNames", JSONArray(same.oldNames))
                    .put("newNames", JSONArray(same.newNames))
            )
        }
        val file = File(dir, "${System.nanoTime()}$SUFFIX")
        val temp = File(dir, file.name + TEMP)
        // Before its temporary file is there: [entries] leaves that alone.
        synchronized(working) { working += file.path }
        try {
            FileOutputStream(temp).use { out ->
                out.write(json.toString().toByteArray())
                out.fd.sync()
            }
            beforeKept()
            if (!temp.renameTo(file)) throw IOException("Cannot keep ${file.name}")
        } catch (e: Throwable) {
            synchronized(working) { working -= file.path }
            throw e
        }
        return Entry(entry.old, entry.new, entry.book, entry.target, entry.removed, entry.moves, entry.pageCount, entry.same, entry.namesKept, entry.embedded, file, entry.noAi)
    }

    fun remove(entry: Entry) {
        entry.file?.delete()
        release(entry)
    }

    /** Leaves [entry] kept, its work over without it being known whether the new file took its place. */
    fun release(entry: Entry) {
        entry.file?.let { synchronized(working) { working -= it.path } }
    }

    /** True while the work [entry] was kept for goes on in this process. */
    fun busy(entry: Entry): Boolean = entry.file?.let { synchronized(working) { it.path in working } } == true

    /** Whether any entry is kept: cheap, for every listing. */
    fun any(): Boolean = dir.list()?.any { it.endsWith(SUFFIX) } == true

    /** The entries kept, oldest first; unreadable ones are dropped, as is what [add] left half-written when the app stopped. */
    fun entries(): List<Entry> {
        val files = dir.listFiles { f -> f.name.endsWith(SUFFIX) }.orEmpty().sortedBy { it.name.removeSuffix(SUFFIX).toLongOrNull() ?: 0L }
        dir.listFiles { f -> f.name.endsWith(TEMP) && synchronized(working) { f.path.removeSuffix(TEMP) !in working } }?.forEach { it.delete() }
        return files.mapNotNull { file ->
            val entry = runCatching {
                val o = JSONObject(file.readText())
                val moves = o.getJSONArray("moves")
                Entry(
                    BookId.parse(o.getString("old"))!!, BookId.parse(o.getString("new"))!!, o.getString("book"), o.getString("target"),
                    o.getBoolean("removed"), IntArray(moves.length()) { moves.getInt(it) }, o.getInt("pageCount"),
                    o.optJSONObject("same")?.let(::samePages), o.optBoolean("namesKept"),
                    if (o.has("embedded")) Embedded(ReadingDirection.of(o.getString("embedded"))) else null, file, o.optBoolean("noAi")
                )
            }.getOrNull()
            if (entry == null) file.delete()
            entry
        }
    }

    companion object {
        private const val SUFFIX = ".json"

        /** Ends the name of an entry being written. */
        private const val TEMP = ".tmp"

        /** Runs in [add] once an entry is written, before it has its name; tests list the entries there. */
        @Volatile
        @set:VisibleForTesting
        internal var beforeKept: () -> Unit = {}

        /** Paths of the entries whose work goes on. */
        private val working = HashSet<String>()

        /** Forgets what is at work, as the app stopping does. */
        @VisibleForTesting
        internal fun stopped() = synchronized(working) { working.clear() }

        private fun samePages(o: JSONObject): BookCaches.SamePages {
            val pages = o.getJSONArray("pages")
            return BookCaches.SamePages(IntArray(pages.length()) { pages.getInt(it) }, strings(o.getJSONArray("oldNames")), strings(o.getJSONArray("newNames")))
        }

        private fun strings(a: JSONArray): List<String> = List(a.length()) { a.getString(it) }
    }
}
