package minty.emanata.files

import androidx.annotation.VisibleForTesting
import minty.emanata.data.BookId
import minty.emanata.data.ReadingDirection
import minty.emanata.meta.BookMetadata
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicInteger

/**
 * The Upscale runs queued or under way, each kept in [dir] on the device until it ends or is
 * canceled: those the app was stopped in the middle of are [left] when it opens again. Pages
 * finished are kept elsewhere; this tells what was asked for.
 */
class UpscaleJournal(private val dir: File) {
    /**
     * What was asked for: the [items] not done yet, in order; [embed] what was reviewed for
     * "Embed metadata", by path, null when off; [downloads] the models then on their way, by id.
     */
    data class Run(
        val items: List<Item>, val quality: Int, val effort: Int, val inPlace: Boolean, val skipHidden: Boolean,
        val embed: Map<String, BookMetadata>? = null, val downloads: List<String> = emptyList()
    )

    /**
     * The book at [path], or with [folder] the folder of loose images there, as it [was] when
     * chosen (null: not known); the [models] its pages go through, by id, and what runs past the
     * output cap ([over]); once its new file is about to take its place, where and which that is ([placed]).
     */
    data class Item(val path: String, val was: Node?, val models: List<String>, val over: String, val folder: Folder? = null, val placed: Placed? = null)

    /** How a folder becomes a book: [name] where it goes in place, else [keep]; its [unusual] files, asked about, go in too when [unusualToo]. */
    data class Folder(val name: String, val unusual: List<String>, val unusualToo: Boolean, val keep: Boolean)

    /** The new file [id] put at [target]; [packed], the folder of loose images it was made of, for what follows. */
    data class Placed(val target: String, val id: BookId, val packed: Packed? = null)

    /** A folder as packed: its [files], the new file's [pageCount], the [unusual] files it held, by their paths in it; whether to [keep] it. */
    data class Packed(val files: List<Loose>, val pageCount: Int, val unusual: List<String>, val keep: Boolean)

    /** The file at [path] in its folder, of [size] bytes and last [modified] when packed: book [id] where it is an image, now page [page] (null: none). */
    data class Loose(val path: String, val size: Long, val modified: Long, val id: BookId?, val page: Int?)

    /** A run the app was stopped in the middle of, [tries] times in a row without finishing a page. */
    class Left(val run: Run, val job: Job, val tries: Int)

    /**
     * A run in this process, from its queuing until it [end]s. A write that fails is let go: the
     * run then does not come back, or does more again than it need.
     */
    inner class Job internal constructor(private val file: File, private var run: Run? = null) {
        private val triesFile = File(file.path + TRIES)

        /** Which try without a page finished this one is; 0 once a page is. */
        private var tries = 0
        private var ended = false

        init {
            synchronized(working) { working += file.path }
        }

        /** Keeps [run] from now on, unless it ended already. */
        @Synchronized
        fun keep(run: Run) {
            if (ended) return
            this.run = run
            runCatching { write(run) }
        }

        /** Its work begins. */
        @Synchronized
        fun starts() {
            if (ended) return
            tries = triesIn(triesFile) + 1
            tell(tries)
        }

        /** It [waits] for something, or goes on: the app stopped in a wait says nothing against its pages. */
        @Synchronized
        fun waits(waits: Boolean) {
            if (tries > 0) tell(if (waits) tries - 1 else tries)
        }

        /** A page was finished that was not before. */
        @Synchronized
        fun pageMade() {
            if (tries == 0) return
            tries = 0
            tell(0)
        }

        /** The new file of the item at [path] is about to be put as [placed] says. */
        fun placing(path: String, placed: Placed) = change { items -> items.map { if (it.path == path) it.copy(placed = placed) else it } }

        /** The item at [path] needs nothing more. */
        fun done(path: String) = change { items -> items.filter { it.path != path } }

        /** Forgets the run: it is over, or canceled. */
        @Synchronized
        fun end() {
            ended = true
            file.delete()
            triesFile.delete()
            synchronized(working) { working -= file.path }
        }

        @Synchronized
        private fun change(change: (List<Item>) -> List<Item>) {
            keep(run?.let { it.copy(items = change(it.items)) } ?: return)
        }

        private fun tell(tries: Int) {
            if (ended) return
            runCatching { if (tries > 0) triesFile.writeText(tries.toString()) else triesFile.delete() }
        }

        private fun write(run: Run) {
            dir.mkdirs()
            val temp = File(file.path + TEMP)
            FileOutputStream(temp).use { out ->
                out.write(encode(run).toString().toByteArray())
                out.fd.sync()
            }
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        }
    }

    /** A run being queued, not kept before [Job.keep]. */
    fun begin(): Job = Job(File(dir, "%013d-%06d$SUFFIX".format(System.currentTimeMillis(), SERIAL.incrementAndGet())))

    /** The runs kept that are not this process's, oldest first, from now on its own: each is given once. Damaged ones are dropped. */
    fun left(): List<Left> {
        val all = dir.listFiles().orEmpty()
        val (kept, others) = all.partition { it.name.endsWith(SUFFIX) }
        // Left half-written, or of a run already forgotten.
        for (f in others) File(f.path.substringBeforeLast('.')).let { of -> if (!busy(of) && (f.name.endsWith(TEMP) || !of.exists())) f.delete() }
        return kept.sortedBy { it.name }.mapNotNull { file ->
            if (synchronized(working) { !working.add(file.path) }) return@mapNotNull null
            val run = runCatching { decode(JSONObject(file.readText())) }.getOrNull()
            val job = Job(file, run)
            if (run != null) return@mapNotNull Left(run, job, triesIn(File(file.path + TRIES)))
            job.end()
            null
        }
    }

    private fun busy(file: File) = synchronized(working) { file.path in working }

    companion object {
        private const val SUFFIX = ".json"
        private const val TEMP = ".tmp"
        private const val TRIES = ".tries"

        /** Of the format; runs kept in another are dropped. */
        private const val VERSION = 2
        private val SERIAL = AtomicInteger()

        /** Paths of the runs of this process. */
        private val working = HashSet<String>()

        /** Forgets what is at work, as the app stopping does. */
        @VisibleForTesting
        internal fun stopped() = synchronized(working) { working.clear() }

        private fun triesIn(file: File): Int = runCatching { file.readText().toInt() }.getOrDefault(0)

        private fun encode(run: Run) = JSONObject()
            .put("v", VERSION)
            .put("quality", run.quality)
            .put("effort", run.effort)
            .put("inPlace", run.inPlace)
            .put("skipHidden", run.skipHidden)
            .put("downloads", JSONArray(run.downloads))
            .putOpt("embed", run.embed?.let { all -> JSONObject().apply { for ((path, m) in all) put(path, encode(m)) } })
            .put("items", JSONArray(run.items.map(::encode)))

        private fun decode(o: JSONObject): Run {
            if (o.getInt("v") != VERSION) throw IOException("Another format")
            val items = o.getJSONArray("items")
            return Run(
                List(items.length()) { item(items.getJSONObject(it)) }, o.getInt("quality"), o.getInt("effort"), o.getBoolean("inPlace"), o.getBoolean("skipHidden"),
                o.optJSONObject("embed")?.let { all -> all.keys().asSequence().associateWith { metadata(all.getJSONObject(it)) } }, strings(o.getJSONArray("downloads"))
            )
        }

        private fun encode(item: Item) = JSONObject()
            .put("path", item.path)
            .putOpt("was", item.was?.let { JSONObject().put("name", it.name).put("dir", it.isDirectory).put("size", it.size).put("modified", it.modified).put("link", it.isLink) })
            .put("models", JSONArray(item.models))
            .put("over", item.over)
            .putOpt("folder", item.folder?.let { JSONObject().put("name", it.name).put("unusual", JSONArray(it.unusual)).put("unusualToo", it.unusualToo).put("keep", it.keep) })
            .putOpt("placed", item.placed?.let { JSONObject().put("target", it.target).put("id", it.id.hex).putOpt("packed", it.packed?.let(::encode)) })

        private fun encode(packed: Packed) = JSONObject()
            .put("files", JSONArray(packed.files.map { f -> JSONObject().put("path", f.path).put("size", f.size).put("modified", f.modified).putOpt("id", f.id?.hex).putOpt("page", f.page) }))
            .put("pageCount", packed.pageCount)
            .put("unusual", JSONArray(packed.unusual))
            .put("keep", packed.keep)

        private fun item(o: JSONObject) = Item(
            o.getString("path"),
            o.optJSONObject("was")?.let { Node(it.getString("name"), it.getBoolean("dir"), it.getLong("size"), it.getLong("modified"), it.getBoolean("link")) },
            strings(o.getJSONArray("models")), o.getString("over"),
            o.optJSONObject("folder")?.let { Folder(it.getString("name"), strings(it.getJSONArray("unusual")), it.getBoolean("unusualToo"), it.getBoolean("keep")) },
            o.optJSONObject("placed")?.let { Placed(it.getString("target"), BookId.parse(it.getString("id"))!!, it.optJSONObject("packed")?.let(::packed)) }
        )

        private fun packed(o: JSONObject): Packed {
            val files = o.getJSONArray("files")
            val loose = List(files.length()) { i ->
                files.getJSONObject(i).let { Loose(it.getString("path"), it.getLong("size"), it.getLong("modified"), it.text("id")?.let { id -> BookId.parse(id)!! }, if (it.has("page")) it.getInt("page") else null) }
            }
            return Packed(loose, o.getInt("pageCount"), strings(o.getJSONArray("unusual")), o.getBoolean("keep"))
        }

        private fun encode(m: BookMetadata) = JSONObject()
            .putOpt("direction", m.direction?.let { JSONObject().put("dir", it.dir.key).put("from", it.from.name).put("vetted", it.vetted) })
            .putOpt("cover", m.cover)
            .put("alone", JSONArray(m.alone.toList()))
            .put("paired", JSONArray(m.pairedWithNext.toList()))
            .putOpt("firstAlone", m.firstAlone)
            .putOpt("firstShown", m.firstShown)

        private fun metadata(o: JSONObject) = BookMetadata(
            o.optJSONObject("direction")?.let {
                BookMetadata.Direction(ReadingDirection.of(it.getString("dir"))!!, BookMetadata.From.valueOf(it.getString("from")), it.getBoolean("vetted"))
            },
            o.text("cover"), strings(o.getJSONArray("alone")).toSet(), strings(o.getJSONArray("paired")).toSet(),
            if (o.has("firstAlone")) o.getBoolean("firstAlone") else null, o.text("firstShown")
        )

        private fun JSONObject.text(name: String): String? = if (has(name)) getString(name) else null

        private fun strings(a: JSONArray): List<String> = List(a.length()) { a.getString(it) }
    }
}
