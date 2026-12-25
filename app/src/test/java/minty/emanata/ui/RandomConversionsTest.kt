package minty.emanata.ui

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.asExecutor
import minty.emanata.ai.AiPicks
import minty.emanata.ai.AiStep
import minty.emanata.ai.Fallback
import minty.emanata.ai.ModelCatalog
import minty.emanata.ai.PageUpscaler
import minty.emanata.ai.UpscaleChain
import minty.emanata.ai.Upscaled
import minty.emanata.compact.Compactor
import minty.emanata.compact.FlatNames
import minty.emanata.compact.Handovers
import minty.emanata.compact.OutputMarks
import minty.emanata.compact.PackFolders
import minty.emanata.compact.PageWork
import minty.emanata.data.BookId
import minty.emanata.data.BookIds
import minty.emanata.data.BookRef
import minty.emanata.data.Bookmark
import minty.emanata.data.FolderLayout
import minty.emanata.data.FreeSpace
import minty.emanata.data.HistoryItem
import minty.emanata.data.Library
import minty.emanata.data.Prefs
import minty.emanata.data.SpreadOverrides
import minty.emanata.files.FileWork
import minty.emanata.meta.PagesHash
import minty.emanata.net.ChangeRefused
import minty.emanata.net.Remotes
import minty.emanata.reader.ArchiveJunk
import minty.emanata.reader.ArchiveKind
import minty.emanata.reader.ArchiveReader
import minty.emanata.reader.ComicInfo
import minty.emanata.reader.Fixtures
import minty.emanata.reader.HiddenPages
import minty.emanata.reader.ImageKind
import minty.emanata.reader.PageSeams
import minty.emanata.reader.PageSizes
import minty.emanata.reader.PageSources
import minty.emanata.reader.StoredPages
import minty.emanata.testing.Look
import minty.emanata.testing.MadeUpPages
import minty.emanata.testing.PrefsDisk
import minty.emanata.testing.StandInImages
import minty.emanata.testing.StandInJxl
import minty.emanata.util.AppDispatchers
import minty.emanata.util.Formats
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.TreeMap
import java.util.concurrent.CancellationException
import java.util.concurrent.Executor
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.random.Random

/**
 * Made-up books converted at random: compacted, made compatible, repacked, packed, upscaled and embedded into, in
 * place and beside, one on top of the other, by other programs in between, while pages fail, storage runs full and the
 * jobs are canceled or the app ends. After each job every page shows what it did, in its order; nothing else in the
 * book is lost, all that is kept for its pages is still with them, what the job tells is so, and a job that did not
 * finish left everything as it was. A failure prints its seed and its steps, cut down to those it takes.
 *
 * A full suite plays a few seeds, each picked as it noticed faults put in on purpose. Run longer with
 * `-Demanata.conversions.runs=5000` (from `-Demanata.conversions.seed=1000`, each of `-Demanata.conversions.steps=14`,
 * told as it goes in the file `-Demanata.conversions.log` names, for at most `-Demanata.conversions.minutes=11`); one
 * again with `-Demanata.conversions.replay="7: COMPACT:12 COMPATIBLE:4"`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class RandomConversionsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private enum class Op { SET, COMPACT, COMPATIBLE, REPACK, UPSCALE, EMBED, PACK, OTHERS, UNPACK }

    /** One step: what is done, on what and how being told by [n]. */
    private data class Step(val op: Op, val n: Int) {
        override fun toString() = "$op:$n"

        companion object {
            private val OPS = listOf(
                Op.SET to 20, Op.COMPACT to 16, Op.COMPATIBLE to 16, Op.REPACK to 8, Op.UPSCALE to 9, Op.EMBED to 13, Op.PACK to 8, Op.OTHERS to 8, Op.UNPACK to 5
            ).flatMap { (op, times) -> List(times) { op } }

            fun random(r: Random) = Step(OPS.random(r), r.nextInt(100_000))

            fun of(text: String) = Step(Op.valueOf(text.substringBefore(':')), text.substringAfter(':').toInt())
        }
    }

    /** A rule broken: [rule] alone tells one kind of failure from another. */
    private class Broken(val rule: String, what: String) : AssertionError("$rule: $what")

    /** As the app stopping: nothing after it runs. */
    private class Stopped : Error()

    /** What goes wrong in a job, from some moment of it on. */
    private enum class Trouble { NONE, CANCELED, FULL, ODD_PAGE, ODD_PAGES, ENDS }

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        FileJobs.Looks.executor = Executor(Runnable::run)
        Remotes.serve(emptyList()) { throw AssertionError("no shares") }
    }

    @After
    fun tearDown() {
        FileWork.reset()
        FileJobs.Looks.executor = AppDispatchers.io.asExecutor()
    }

    @Test
    fun aBookConvertedStaysTheSameBook() {
        given("replay")?.let { text ->
            val steps = text.substringAfter(':').trim().split(' ').map(Step::of)
            Play(text.substringBefore(':').trim().toLong(), trace = true).use { it.run(steps) }
            return
        }
        val runs = given("runs")?.toInt()
        val from = given("seed")?.toLong()
        val seeds = if (runs == null && from == null) SEEDS else List(runs ?: 1) { (from ?: 1L) + it }
        val count = given("steps")?.toInt() ?: STEPS
        val until = System.nanoTime() + (given("minutes")?.toLong() ?: 11L) * 60_000_000_000L
        val found = LinkedHashMap<String, String>()
        val log = given("log")?.let(::File)
        var ran = 0
        for (seed in seeds) {
            if (System.nanoTime() > until) break
            val steps = Random(seed).let { r -> List(count) { Step.random(r) } }
            val broken = broken(seed, steps)
            ran++
            if (broken == null || broken.rule in found) continue
            val least = shrunk(seed, steps, broken.rule)
            found[broken.rule] = "${(broken(seed, least) ?: broken).message}\n  -Demanata.conversions.replay=\"$seed: ${least.joinToString(" ")}\""
            log?.appendText("FOUND ${found[broken.rule]}\n")
        }
        log?.appendText("$ran runs of $count steps from seed ${seeds.first()}: ${found.size} kinds of failures\n" + tally.entries.joinToString("") { "${it.value} ${it.key}\n" })
        if (found.isNotEmpty()) throw AssertionError(found.values.joinToString("\n\n", "\n"))
    }

    /** What the steps came to, how often. */
    private val tally = TreeMap<String, Int>()

    private fun given(name: String): String? = System.getProperty("emanata.conversions.$name")

    /** The rule [steps] break in the world of [seed]; null when they break none. */
    private fun broken(seed: Long, steps: List<Step>): Broken? = Play(seed).use {
        try {
            it.run(steps)
            null
        } catch (e: Broken) {
            e
        } catch (e: Exception) {
            Broken("crash ${e.javaClass.simpleName}", e.stackTraceToString().lines().take(16).joinToString("\n"))
        }
    }

    /** The fewest of [steps] found that still break [rule]. */
    private fun shrunk(seed: Long, steps: List<Step>, rule: String): List<Step> {
        var least = steps
        val until = System.nanoTime() + SHRINK_NS
        var piece = steps.size / 2
        while (piece > 0) {
            var i = 0
            var any = false
            while (i < least.size) {
                val tried = least.filterIndexed { k, _ -> k !in i until i + piece }
                if (System.nanoTime() < until && broken(seed, tried)?.rule == rule) {
                    least = tried
                    any = true
                } else {
                    i += piece
                }
            }
            if (piece > 1 || !any) piece /= 2
        }
        return least
    }

    /**
     * Page [n], first of the [kind] made, called [stem]: the [bytes] a file holds of it now and what they show; the
     * [jpeg] it was, to come back byte for byte; what its book's ComicInfo.xml says of it besides its size ([notes]).
     */
    private class Leaf(val n: Int, val kind: String, val stem: String, val bytes: ByteArray, val look: Look, val jpeg: ByteArray?, val notes: Map<String, String>) {
        fun with(bytes: ByteArray, look: Look, jpeg: ByteArray?) = Leaf(n, kind, stem, bytes, look, jpeg, notes)

        override fun toString() = "page $n ($kind, $stem, ${ImageKind.sniff(bytes)}, ${look.width}x${look.height})"
    }

    /** What Emanata's element says, pages told by their [Leaf.n]. */
    private data class Said(val direction: String?, val cover: Int?, val first: Boolean?, val alone: Set<Int>, val paired: Set<Int>)

    /**
     * A book, or a [folder] of loose images: its pages as the reader shows them, the contents of its [others], its
     * ComicInfo.xml ([info]), the text of its [comment], and the ComicBookInfo [fields] in that.
     */
    private class Book(
        val leaves: List<Leaf>, val others: List<ByteArray>, val info: ByteArray?, val comment: String, val fields: Map<String, String>, val said: Said?, val folder: Boolean = false
    )

    /** What the library keeps for a book, pages told by their [Leaf.n]; [plain] when it is read without AI. */
    private data class Kept(
        val favorite: Boolean = false, val read: Boolean = false, val hidden: Set<Int> = emptySet(), val marks: Map<Int, String> = emptyMap(), val at: Int? = null, val cover: Int? = null,
        val alone: Set<Int> = emptySet(), val paired: Set<Int> = emptySet(), val first: Boolean? = null, val layout: String? = null, val plain: Boolean = false
    ) {
        /** This once the pages [gone] are left out. */
        fun without(gone: Set<Int>) =
            copy(hidden = hidden - gone, marks = marks - gone, at = at.takeIf { it !in gone }, cover = cover.takeIf { it !in gone }, alone = alone - gone, paired = paired - gone)
    }

    /** A job asked for: [op] on the book at [path], and how. */
    private class Job(
        val op: Op, val path: String, val inPlace: Boolean = true, val skips: Boolean = false, val embeds: Boolean = false, val scale: Int = 2, val compacted: Boolean = false, val unusualToo: Boolean = false
    ) {
        override fun toString() = "$op ${File(path).name}" + (if (inPlace) " in place" else "") + (if (skips) " without hidden pages" else "") + (if (embeds) " embedding" else "") +
            (if (op == Op.UPSCALE) " x$scale" else "") + (if (op == Op.PACK && compacted) " compacted" else "")
    }

    /** One made-up world and all that happens in it. */
    private inner class Play(seed: Long, private val trace: Boolean = false) : AutoCloseable {
        private val base = tmp.newFolder()
        private val shelf = File(base, "Shelf").apply { mkdirs() }
        private val disk = PrefsDisk(app)
        private val codec = StandInJxl()
        private val images = StandInImages()
        private val pages = MadeUpPages(codec)
        private lateinit var library: Library
        private lateinit var jobs: FileJobs

        /** Every book and folder of images on the shelf, by path. */
        private val books = LinkedHashMap<String, Book>()

        /** The books anything was ever kept for. */
        private val known = HashSet<BookId>()
        private val looks = HashMap<String, Look>()
        private var next = 1
        private var now = ""

        // ---------------------------------------------------------------- what goes wrong

        private var trouble = Trouble.NONE
        private var left = 0
        private var ended = false

        /** The app is to end only once a new file is about to take its place. */
        private var late = false

        @Volatile
        private var alive = true

        @Volatile
        private var full = false

        /** The device's files as they were when the app ended. */
        private var atEnd: Map<File, ByteArray?>? = null
        private val lock = Any()

        /** A moment of the job goes by: the one trouble comes at may be it. */
        private fun moment() = synchronized(lock) {
            if (ended) throw Stopped()
            if (late) return@synchronized
            if (trouble == Trouble.NONE || trouble == Trouble.ODD_PAGE || trouble == Trouble.ODD_PAGES || left-- != 0) return@synchronized
            when (trouble) {
                Trouble.CANCELED -> alive = false
                Trouble.FULL -> full = true
                else -> {
                    ended = true
                    atEnd = roots().flatMap { root -> root.walkTopDown().map { f -> f to if (f.isFile) runCatching { f.readBytes() }.getOrNull() else null } }.toMap()
                    throw Stopped()
                }
            }
        }

        private fun roots() = listOf(shelf, app.filesDir, app.noBackupFilesDir)

        private var fault = StandInJxl.Fault.NOTHING

        /** The pages whose conversion broke off in this job. */
        private var brokenOff = 0

        private fun fails(): StandInJxl.Fault? = synchronized(lock) {
            val odd = trouble == Trouble.ODD_PAGE && left-- == 0 || trouble == Trouble.ODD_PAGES && left-- <= 0
            fault.takeIf { odd }.also { if (it == StandInJxl.Fault.THROWS || it == StandInJxl.Fault.MEMORY) brokenOff++ }
        }

        private val progress = object : FileWork.Progress {
            override val alive get() = this@Play.alive
            override fun report(done: Long, total: Long) = moment()
            override fun stoppable(can: Boolean) = Unit
            override fun item(name: String, index: Int, count: Int) = Unit
        }

        /** The models: each pixel repeated. A page seen through is left alone, as the app's are. */
        private val upscaler = object : PageUpscaler {
            override fun waitsFor(): FileWork.Pause? = null
            override fun letGo() = Unit
            override fun close() = Unit

            override fun upscale(file: ByteArray, chain: UpscaleChain, canceled: () -> Boolean): Upscaled {
                moment()
                if (canceled()) throw CancellationException()
                if (fails() != null) return Upscaled.Failed(Fallback.FAILED)
                val look = Look.of(file, codec, images)
                return if (look.opaque) Upscaled.Made(look.times(chain.scale).bitmap(), false) else Upscaled.Kept(Fallback.TRANSLUCENT)
            }
        }

        init {
            val r = Random(seed)
            for (dir in listOf("handovers", "embed-journals")) File(app.filesDir, dir).deleteRecursively()
            // What an earlier play cached of the same books is not this one's.
            for (dir in listOf(app.noBackupFilesDir, app.cacheDir)) check(dir.deleteRecursively() && dir.mkdirs()) { "Not emptied: $dir" }
            FileWork.reset()
            BookIds.close()
            BookIds.init(disk)
            BookIds.clear()
            codec.breaks = ::fails
            start()
            Handovers.beforeKept = { late = false }
            repeat(r.nextInt(1, 3)) { make(it, r) }
            repeat(r.nextInt(8)) { set(r) }
        }

        private fun start() {
            library = Library(disk)
            val space = FreeSpace(null) {
                moment()
                if (full) 0L else Long.MAX_VALUE / 4
            }
            jobs = FileJobs(disk, library, Prefs(disk), { upscaler }, { codec }, { space }) { PageWork(codec, images) }
            jobs.embedSteps = { moment() }
        }

        override fun close() {
            disk.heard = {}
            Handovers.beforeKept = {}
            BookIds.close()
            check(base.deleteRecursively()) { "Still in use: ${base.walk().filter { it.isFile }.toList()}" }
        }

        private fun keyOf(b: ByteArray) = "${b.size} ${b.contentHashCode()} ${CRC32().apply { update(b) }.value}"

        private fun look(bytes: ByteArray): Look = looks.getOrPut(keyOf(bytes)) { Look.of(bytes, codec, images) }

        // ---------------------------------------------------------------- the made-up books

        /** The names of [count] pages, without extensions. */
        private fun stems(count: Int, r: Random): List<String> {
            val plain = NAMINGS.random(r)
            val folders = FOLDERS.random(r)
            val each = (count + folders.size - 1) / folders.size
            val again = r.nextBoolean()
            return List(count) { i -> folders[i / each] + plain(if (again) i % each + 1 else i + 1) }
        }

        private fun make(which: Int, r: Random) {
            val count = r.nextInt(1, 9)
            val folder = r.nextInt(5) == 0
            val made = List(count) { pages.page(next++, r) }
            val stems = stems(count, r).map { if (folder) it.replace('/', ' ').replace("...", "") else it }.toMutableList()
            if (count > 2 && r.nextInt(4) == 0) stems[count - 1] = stems[count - 1].substringBeforeLast('/', "").let { if (it.isEmpty()) "zz_scanner" else "$it/zz_scanner" }
            // Now and then two pages differ by their extensions alone, and one is not what its name says.
            if (count > 1 && r.nextInt(6) == 0 && made[0].ext != made[1].ext) stems[1] = stems[0]
            val files = ArrayList<Pair<String, ByteArray>>()
            for ((i, page) in made.withIndex()) {
                val ext = if (r.nextInt(12) == 0 && stems.count { it == stems[i] } == 1) "jpg" else if (r.nextInt(10) == 0) page.ext.uppercase() else page.ext
                files += "${stems[i]}.$ext" to page.bytes
            }
            val top = if (folder) "" else files[0].first.substringBeforeLast('/', "").let { if (it.isEmpty() || r.nextBoolean()) "" else "$it/" }
            val ordered = Compactor.pagesOf(files.map { it.first to 9L })
            val notes = List(count) { notes(it, r) }
            val info = if (r.nextInt(3) > 0) info(ordered.map { files[it].first to files[it].second.size }, notes, r) else null
            val others = ArrayList<Pair<String, ByteArray>>()
            if (info != null) others += top + (if (r.nextInt(6) == 0) "comicinfo.xml" else "ComicInfo.xml") to info
            if (r.nextInt(3) == 0) others += top + "ComicBook.xml" to COMIC_BOOK.replace("N", "${r.nextInt(9)}").toByteArray()
            if (r.nextInt(3) == 0) others += "._${files[0].first.substringAfterLast('/')}" to byteArrayOf(1, 2)
            if (r.nextInt(4) == 0) others += "Thumbs.db" to byteArrayOf(3)
            if (r.nextInt(4) == 0) others += ".hidden.jpg" to pages.page(next++, r).bytes
            if (r.nextInt(5) == 0) others += "empty.png" to ByteArray(0)
            if (!folder) {
                if (r.nextInt(3) == 0) others += top + "notes.txt" to "made by a program ${r.nextInt(99)}".toByteArray()
                if (r.nextInt(5) == 0) others += "credits/readme.txt" to "a readme ${r.nextInt(99)}".toByteArray()
                if (r.nextInt(6) == 0 && info != null) others += "deeper/and/still/ComicInfo.xml" to "<ComicInfo><Title>another</Title></ComicInfo>".toByteArray()
                if (r.nextInt(5) == 0) others += "__MACOSX/${files[0].first}" to byteArrayOf(4)
            }
            if (r.nextInt(5) == 0) others += ".cache/1.jpg" to byteArrayOf(5)
            val all = (files + others).shuffled(r)
            val name = listOf("Book", "A Tale 01", "\u00c9pisode \u21161").random(r) + " $which"
            val kind = listOf("cbz", "cbz", "cbz", "zip", "cbt", "cb7").random(r)
            val (comment, fields) = when (r.nextInt(5)) {
                0 -> "scanned by someone" to emptyMap()
                1 -> COMIC_BOOK_INFO to mapOf("Series" to "Sample", "Title" to "A title")
                2 -> "two\nlines [i: Other:clean:v2 | 0123456789abcdef]" to emptyMap()
                else -> "" to emptyMap<String, String>()
            }
            val at = File(shelf, if (folder) name else "$name.$kind")
            if (folder) {
                for ((path, data) in all) dated(File(at, path).apply { parentFile!!.mkdirs(); writeBytes(data) })
            } else {
                archive(at, all, comment, deflated = r.nextBoolean())
            }
            val leaves = ordered.mapIndexed { k, i ->
                val (path, bytes) = files[i]
                val jpeg = when (ImageKind.sniff(bytes)) {
                    ImageKind.JPEG -> bytes
                    ImageKind.JXL -> codec.jxl.reconstruct(bytes)
                    else -> null
                }
                Leaf(next++, made[i].kind, FlatNames.stem(path.substringAfterLast('/')), bytes, look(bytes), jpeg, if (info != null) notes[k] else emptyMap())
            }
            // 7z as made here lists no empty file.
            val kept = others.filter { (path, data) -> data !== info && !junk(path) && !(folder && unusual(path)) && !(kind == "cb7" && !folder && data.isEmpty()) }
            val zip = !folder && kind.endsWith("z") || !folder && kind == "zip"
            books[at.path] = Book(leaves, kept.map { it.second }, info, if (zip && fields.isEmpty()) OutputMarks.withoutBlocks(comment) else "", if (zip) fields else emptyMap(), null, folder)
            if (trace) println("BOOK ${at.name}: ${all.map { it.first }}\n  ${leaves.joinToString("\n  ")}\n  info ${info?.let(::text)}")
        }

        private fun unusual(path: String) = path.startsWith(".") && !path.startsWith("._") || path == "empty.png"

        /** True for a file the docs say a new book leaves out. */
        private fun junk(path: String) = path.split('/').let { p -> p.last().startsWith("._") || p.last() == "Thumbs.db" || p[0] == "__MACOSX" || p[0] == ".cache" }

        private fun dated(file: File) = check(file.setLastModified(1_600_000_000_000L + next++ * 60_000L)) { "Not dated: $file" }

        /** Writes [files] into [file], as a program that makes such archives would. */
        private fun archive(file: File, files: List<Pair<String, ByteArray>>, comment: String = "", deflated: Boolean = false) {
            when (file.extension) {
                "cbt" -> Fixtures.tar(file, *files.toTypedArray())
                "cb7" -> Fixtures.sevenZip(file, *files.filter { it.second.isNotEmpty() }.toTypedArray())
                else -> ZipOutputStream(file.outputStream()).use { zip ->
                    for ((path, data) in files) {
                        val e = ZipEntry(path).apply { time = 1_500_000_000_000L }
                        if (!deflated) {
                            e.method = ZipEntry.STORED
                            e.size = data.size.toLong()
                            e.crc = CRC32().apply { update(data) }.value
                        }
                        zip.putNextEntry(e)
                        zip.write(data)
                        zip.closeEntry()
                    }
                    if (comment.isNotEmpty()) zip.setComment(comment)
                }
            }
            dated(file)
        }

        /** What a ComicInfo.xml says of page [i]. */
        private fun notes(i: Int, r: Random): Map<String, String> = LinkedHashMap<String, String>().apply {
            if (r.nextInt(3) == 0) put("Type", if (i == 0) "FrontCover" else listOf("Story", "Letters", "BackCover").random(r))
            if (r.nextInt(4) == 0) put("Bookmark", "Ch. $i & \"more\" <o>")
            if (r.nextInt(6) == 0) put("Rotation", "${r.nextInt(4) * 90}")
        }

        /** A ComicInfo.xml of a book of [files] (name and size), in one of the forms programs write. */
        private fun info(files: List<Pair<String, Int>>, notes: List<Map<String, String>>, r: Random): ByteArray {
            val nl = if (r.nextInt(3) == 0) "\r\n" else "\n"
            val tab = listOf("  ", "\t", "    ").random(r)
            val p = if (r.nextInt(12) == 0) "ci:" else ""
            val encoding = r.nextInt(10)
            fun quoted(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace("\"", "&quot;")
            val out = StringBuilder()
            if (encoding != 1) out.append("<?xml version=\"1.0\" encoding=\"").append(if (encoding == 2) "utf-16" else if (encoding == 3) "iso-8859-1" else "utf-8").append("\"?>").append(nl)
            if (r.nextInt(25) == 0) out.append("<!DOCTYPE ComicInfo>").append(nl)
            out.append("<${p}ComicInfo xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\"${if (p.isEmpty()) "" else " xmlns:ci=\"urn:sample\""}>").append(nl)
            fun line(s: String) = out.append(tab).append(s).append(nl)
            line("<${p}Title>Tea &amp; caf\u00e9</${p}Title>")
            if (r.nextBoolean()) line("<${p}Series>Sample</${p}Series>")
            if (r.nextInt(3) == 0) line("<!-- a comment <Pages> -->")
            if (r.nextInt(3) == 0) line("<${p}Summary><![CDATA[Two <lines>$nl of it]]></${p}Summary>")
            if (r.nextInt(3) == 0) line("<x:Extra xmlns:x=\"urn:other\" a='1'><x:PageCount>7</x:PageCount></x:Extra>")
            if (r.nextBoolean()) line("<${p}PageCount>${if (r.nextInt(3) == 0) 99 else files.size}</${p}PageCount>")
            if (r.nextInt(4) == 0) line("<${p}Manga>${listOf("Yes", "No", "YesAndRightToLeft").random(r)}</${p}Manga>")
            if (notes.any { it.isNotEmpty() } || r.nextBoolean()) {
                // A file name alone may be the whole path of another page.
                val keyed = r.nextInt(3).let { if (it == 2 && files.any { (path, _) -> '/' in path && files.any { f -> f.first == path.substringAfterLast('/') } }) 1 else it }
                // Where names tell the pages, their places may be those of before a program moved them.
                val moved = if (keyed == 1 && files.map { it.first }.toSet().size == files.size) r.nextInt(3) else 0
                line("<${p}Pages>")
                for ((i, note) in notes.withIndex()) {
                    if (note.isEmpty() && r.nextInt(3) == 0) continue
                    val key = if (keyed == 0) "" else " Key=\"${quoted(if (keyed == 1) files[i].first else files[i].first.substringAfterLast('/'))}\""
                    val size = if (r.nextBoolean()) " ImageSize=\"${files[i].second}\"" else ""
                    line("$tab<${p}Page Image=\"${(i + moved) % files.size}\"$key$size${note.entries.joinToString("") { " ${it.key}=\"${quoted(it.value)}\"" }}/>")
                }
                line("</${p}Pages>")
            }
            if (r.nextInt(3) == 0) line("<${p}Web>https://example.org/?a=1&amp;b=2</${p}Web>")
            out.append("</${p}ComicInfo>")
            if (r.nextBoolean()) out.append(nl)
            return when (encoding) {
                2 -> byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + out.toString().toByteArray(Charsets.UTF_16LE)
                3 -> out.toString().let { s -> if (s.all { it.code < 256 }) s.toByteArray(Charsets.ISO_8859_1) else s.replace("iso-8859-1", "utf-8").toByteArray() }
                4 -> byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + out.toString().toByteArray()
                else -> out.toString().toByteArray()
            }
        }

        private fun text(xml: ByteArray) = String(xml, ComicInfo.charsetOf(xml)).removePrefix("\uFEFF")

        // ---------------------------------------------------------------- the steps

        fun run(steps: List<Step>) {
            for (step in steps) {
                now = step.toString()
                if (trace) println("STEP $step")
                val r = Random(step.n)
                when (step.op) {
                    Op.SET -> set(r)
                    Op.OTHERS -> others(r)
                    Op.UNPACK -> unpack(r)
                    else -> job(step.op, r)
                }
            }
        }

        private fun did(what: String) {
            now += " $what"
            if (trace) println("  $what")
        }

        private fun count(what: String) = tally.merge(what, 1, Int::plus)

        private fun require(rule: String, holds: Boolean, what: () -> String) {
            if (!holds) throw Broken(rule, "${what()}\n  after $now")
        }

        /** What is kept for book [id], whose pages are [leaves]. */
        private fun kept(id: BookId, leaves: List<Leaf>): Kept {
            val hidden = library.hiddenPages(id)
            fun page(i: Int) = leaves.getOrNull(i)?.n ?: -1
            fun shown(p: Int) = page(HiddenPages.shown(leaves.size, hidden).getOrElse(p) { -1 })
            val spreads = library.spreadOverrides(id)
            return Kept(
                library.isFavorite(id), library.isRead(id), hidden.map(::page).toSet(), library.bookmarksFor(id).associate { shown(it.page) to it.note },
                library.historyFor(id)?.let { shown(it.page) }, library.coverPage(id)?.let(::page), spreads.alone.map(::page).toSet(), spreads.paired.map(::page).toSet(),
                library.firstPageAlone(id), (library.bookLayout(id) as? FolderLayout.Direction)?.dir, library.aiPicks(id) == AiPicks.NONE
            )
        }

        /** Changes what is kept for a book, or for a folder and its images. */
        private fun set(r: Random) {
            val (path, book) = books.entries.random(r)
            val i = r.nextInt(book.leaves.size)
            if (book.folder) {
                if (r.nextInt(3) == 0) {
                    library.toggleFavoriteFolder(path)
                } else {
                    val file = PackFolders.of(File(path)).images[i]
                    val image = BookRef(BookIds.find(file)!!, file.path)
                    if (r.nextBoolean()) library.setHiddenPages(image, setOf(0), 1) else library.addBookmark(Bookmark(file.path, file.name, 0, "note ${r.nextInt(9)}", next++.toLong(), image.id))
                }
                return
            }
            val id = BookIds.find(File(path))!!
            val ref = BookRef(id, path)
            val count = book.leaves.size
            val hidden = library.hiddenPages(id)
            val shown = HiddenPages.shown(count, hidden).size
            when (r.nextInt(11)) {
                0, 1, 2 -> library.setHiddenPages(ref, if (count > 1) (hidden + if (r.nextBoolean()) count - 1 else i).take(count - 1).toSet() else emptySet(), count)
                3, 4 -> library.addBookmark(Bookmark(path, File(path).name, r.nextInt(shown), "note ${r.nextInt(9)}", next++.toLong(), id))
                5 -> library.addHistory(HistoryItem(path, File(path).name, r.nextInt(shown), shown, next++.toLong(), id))
                6 -> library.setCoverPage(ref, i)
                7 -> library.setSpreadOverrides(ref, if (i + 1 < count) SpreadOverrides(setOf(count - 1).filter { it > i + 1 }.toSet(), setOf(i)) else SpreadOverrides(setOf(i)))
                8 -> library.setFirstPageAlone(ref, r.nextBoolean())
                9 -> library.setBookLayout(ref, FolderLayout.Direction(listOf("rtl", "ltr").random(r)))
                else -> {
                    library.setFavorite(ref, r.nextBoolean())
                    library.setRead(ref, r.nextBoolean())
                }
            }
            known += id
            if (trace) println("  $path has ${kept(id, book.leaves)}")
        }

        private fun entriesOf(file: File): List<Pair<String, ByteArray>> = ArchiveReader.open(file, "UTF-8")!!.use { reader -> reader.entries.map { e -> e.path to reader.read(e) { it.readBytes() } } }

        /** Another program archives a book anew: the same files, its comment and mark gone. */
        private fun others(r: Random) {
            val (path, book) = books.entries.filter { !it.value.folder }.randomOrNull(r) ?: return
            if (books.size > MOST) return
            val file = File(shelf, "Other ${next++}.${listOf("cbz", "cbz", "cbt", "cb7").random(r)}")
            did("${File(path).name} becomes ${file.name}")
            archive(file, entriesOf(File(path)).let { if (r.nextBoolean()) it.shuffled(r) else it }, deflated = r.nextBoolean())
            books[file.path] = Book(book.leaves, book.others.filter { file.extension != "cb7" || it.isNotEmpty() }, book.info, "", emptyMap(), book.said)
        }

        /** Another program unpacks a book of nothing but pages and a ComicInfo.xml into a folder. */
        private fun unpack(r: Random) {
            val (path, book) = books.entries.filter { !it.value.folder }.randomOrNull(r) ?: return
            if (books.size > MOST) return
            val files = entriesOf(File(path))
            if (files.any { (name, data) -> '/' in name || data.isEmpty() || unusual(name) || !Formats.isImageName(name) && !PackFolders.isExtra(name) && !junk(name) }) return
            val dir = File(shelf, "Folder ${next++}").apply { mkdirs() }
            did("${File(path).name} unpacked into ${dir.name}")
            for ((name, data) in files) dated(File(dir, name).apply { writeBytes(data) })
            books[dir.path] = Book(book.leaves, book.others, book.info, "", emptyMap(), book.said, folder = true)
        }

        // ---------------------------------------------------------------- the jobs

        private fun job(op: Op, r: Random) {
            val path = books.entries.filter { (_, book) -> book.folder == (op == Op.PACK) || op == Op.UPSCALE && book.folder }
                .filter { op != Op.EMBED || Formats.ext(it.key) in Formats.ZIP }.randomOrNull(r)?.key ?: return
            val folder = books.getValue(path).folder
            val how = Job(
                op, path, inPlace = op == Op.EMBED || books.size > MOST || r.nextInt(3) == 0, skips = !folder && op != Op.EMBED && op != Op.REPACK && r.nextInt(4) == 0,
                embeds = op == Op.EMBED || r.nextInt(4) == 0, scale = if (r.nextInt(4) == 0) 4 else 2, compacted = r.nextBoolean(), unusualToo = folder && r.nextBoolean()
            )
            val comes = if (r.nextInt(5) < 3) Trouble.NONE else TROUBLES.random(r)
            val placing = comes == Trouble.ENDS && op != Op.PACK && !folder && r.nextInt(3) > 0
            val after = r.nextInt(1 shl r.nextInt(1, if (placing) 6 else 8))
            fault = StandInJxl.Fault.entries.random(r)
            did("$how${if (comes != Trouble.NONE) ", $comes after $after${if (placing) " from the new file on" else ""}" else ""}")
            val before = Before(path, how)
            val outcome = perform(how, comes, after, placing)
            count("$op ${outcome?.javaClass?.simpleName ?: "ended"}")
            val made = before.made()
            if (trace) println("  $outcome made $made")
            if (outcome != null) told(how, before, outcome, made, comes)
            if (made == null) return before.untouched(outcome)
            before.check(made, outcome, comes)
            count("$op made")
            if (r.nextInt(3) == 0 && comes == Trouble.NONE && op != Op.EMBED && op != Op.PACK) again(op, made)
        }

        /** Does [how], trouble coming [after] so many moments, or with [placing] so many from when its new file is about to take its place; null when the app ended meanwhile, and started again. */
        private fun perform(how: Job, comes: Trouble = Trouble.NONE, after: Int = 0, placing: Boolean = false): FileWork.Outcome? {
            val paths = listOf(how.path)
            val chosen = jobs.look(paths)
            val embed = if (how.embeds) FileJobs.Embed() else null
            val folder = File(how.path).takeIf { it.isDirectory }
            val plans = listOfNotNull(folder).map { dir ->
                val unusual = PackFolders.of(dir).unusual.map { it.name }
                FileJobs.PackPlan(dir.path, FlatNames.packed(dir.name), unusual = unusual, unusualToo = packsUnusual(how), keepFolder = how.op == Op.UPSCALE && !how.inPlace)
            }
            trouble = comes
            left = after
            brokenOff = 0
            late = placing
            if (comes == Trouble.ENDS) disk.heard = ::moment
            val outcome = try {
                when (how.op) {
                    Op.COMPACT -> jobs.rebuild(paths, FileJobs.Rebuild.COMPACT, how.inPlace, how.skips, chosen, progress, embed = embed)
                    Op.COMPATIBLE -> jobs.rebuild(paths, FileJobs.Rebuild.COMPATIBLE, how.inPlace, how.skips, chosen, progress, embed = embed)
                    Op.REPACK -> jobs.rebuild(paths, FileJobs.Rebuild.REPACK, how.inPlace, how.skips, chosen, progress, embed = embed)
                    Op.UPSCALE -> {
                        val models = FileJobs.Upscale(mapOf(how.path to UpscaleChain(listOf(MODELS.getValue(how.scale)))))
                        jobs.upscale(if (folder == null) paths else emptyList(), models, how.inPlace, how.skips, if (folder == null) chosen else jobs.look(emptyList()), progress, embed, plans)
                    }
                    Op.PACK -> jobs.pack(plans, how.compacted, chosen, progress, embed)
                    else -> jobs.embedInPlace(paths, emptyMap(), chosen, progress)
                }
            } catch (e: Stopped) {
                null
            } finally {
                disk.heard = {}
                trouble = Trouble.NONE
                late = false
                alive = true
                full = false
            }
            if (ended) {
                restart()
                return null
            }
            return outcome
        }

        private fun packsUnusual(how: Job) = how.unusualToo && (how.op == Op.PACK || how.inPlace)

        /** The device as it was when the app ended in the middle of a job, and the app started again. */
        private fun restart() {
            val files = atEnd!!
            for (root in roots()) root.walkBottomUp().forEach { if (it !in files) check(it.delete()) { "Not deleted: $it" } }
            for ((file, data) in files) if (data == null) file.mkdirs()
            for ((file, data) in files) if (data != null && !(file.isFile && file.readBytes().contentEquals(data))) file.writeBytes(data)
            atEnd = null
            ended = false
            disk.restart()
            Handovers.stopped()
            start()
            jobs.recover()
            Compactor.clearLeft(disk)
            Compactor.sweep(shelf, now = Long.MAX_VALUE / 2)
        }

        /** Checks what a job that came to its end says of itself. */
        private fun told(how: Job, before: Before, outcome: FileWork.Outcome, made: File?, trouble: Trouble) {
            when (outcome) {
                is FileWork.Outcome.Canceled -> require("canceled by nobody", trouble == Trouble.CANCELED) { "$outcome" }
                is FileWork.Outcome.Failed -> {
                    val expected = when (trouble) {
                        Trouble.FULL -> (outcome.error as? ChangeRefused)?.why == ChangeRefused.Why.DEVICE_FULL
                        Trouble.ODD_PAGE, Trouble.ODD_PAGES -> how.op == Op.UPSCALE
                        else -> false
                    }
                    require("fails", expected) { outcome.error.stackTraceToString().lines().take(14).joinToString("\n") }
                }
                is FileWork.Outcome.Done -> {
                    require("count", outcome.count == if (made != null) 1 else 0) { "$outcome, made $made" }
                    if (made != null) require("path told", outcome.path == made.path) { "$outcome, made $made" }
                }
            }
            require("gone told", outcome.gone == before.gone()) { "$outcome, gone ${before.gone()}" }
            require("left behind", Compactor.scratchIn(disk).list().isNullOrEmpty() && shelf.list()!!.none { it.endsWith(".part") }) { "${shelf.list()?.toList()}" }
            val told = outcome.rebuilt ?: return
            if (outcome is FileWork.Outcome.Done && (how.op == Op.COMPACT || how.op == Op.PACK)) require("pages not converted told", told.failed.values.sumOf { it.size } == brokenOff) { "${told.failed}, $brokenOff broke off" }
            if (made != null) {
                if (how.op != Op.EMBED) require("bytes saved", told.saved == before.size - made.length()) { "told ${told.saved}, was ${before.size}, is ${made.length()}" }
                require("pages of others", (told.failed.keys + told.reencoded.keys + told.broken.keys).all { it == made.name }) { "$told, made $made" }
            }
        }

        /** The same job on what it made: it changes nothing more, nor with the mark that says it was done taken away. */
        private fun again(op: Op, made: File) {
            fun nothing(rule: String, file: File) {
                val bytes = file.readBytes()
                val outcome = perform(Job(op, file.path))
                require(rule, outcome is FileWork.Outcome.Done && outcome.count == 0 && file.readBytes().contentEquals(bytes)) { "$outcome" }
            }
            nothing("done twice", made)
            count("$op again")
            if (op != Op.COMPACT && op != Op.COMPATIBLE) return
            val copy = File(shelf, "Copy.cbz")
            val bytes = made.readBytes()
            val end = bytes.size - OutputMarks.commentOf(made).size
            copy.writeBytes(bytes.copyOf(end).also { it[end - 1] = 0; it[end - 2] = 0 })
            nothing("done twice without its mark", copy)
            check(copy.delete()) { "In use: $copy" }
        }

        /** All that was there before a job, to hold what it makes against. */
        private inner class Before(private val path: String, private val how: Job) {
            private val book = books.getValue(path)
            private val source = File(path)
            private val files = scan()

            /** The bytes the job starts from. */
            val size = if (book.folder) PackFolders.of(source).packed(source, packsUnusual(how)).sumOf { it.length() } else source.length()
            private val id = if (book.folder) null else BookIds.find(source)
            private val kept = if (book.folder) ofFolder() else kept(id!!, book.leaves)
            private val time = if (book.folder) 0 else source.lastModified()
            private val done = if (book.folder) OutputMarks.Done.NOTHING else OutputMarks.verified(source, BookIds.xxh3)
            private val gone = if (how.skips) kept.hidden else emptySet()

            /** Whether what holds the pages tells their CRCs. */
            private val zipped = source.isFile && ArchiveKind.sniff(source) == ArchiveKind.ZIP

            private fun scan(): Map<String, Pair<Long, String>?> =
                shelf.walkTopDown().filter { it != shelf }.associate { it.path to if (it.isFile) it.lastModified() to keyOf(it.readBytes()) else null }

            /** What the images of a folder hand to its book. */
            private fun ofFolder(): Kept {
                val ids = PackFolders.of(source).images.map { BookIds.find(it)!! }
                return Kept(
                    favorite = library.isFavoriteFolder(path) || ids.any(library::isFavorite), hidden = ids.indices.filter { 0 in library.hiddenPages(ids[it]) }.map { book.leaves[it].n }.toSet(),
                    marks = ids.indices.mapNotNull { i -> library.bookmarksFor(ids[i]).firstOrNull()?.let { book.leaves[i].n to it.note } }.toMap()
                )
            }

            /** True while every file of the folder is there still. */
            private fun wholeFolder() = files.keys.filter { it.startsWith(path + File.separator) }.all { File(it).exists() }

            /** The originals no longer there. */
            fun gone(): List<String> = if (source.exists()) emptyList() else listOf(path)

            /** The new file, or the book written anew in its place; null when there is none. */
            fun made(): File? {
                val now = scan()
                val changed = now.filter { (at, file) -> file != null && File(at).parentFile == shelf && files[at]?.second != file.second }.keys
                require("one new file", changed.size <= 1) { "$changed" }
                val others = files.filterKeys { it !in changed && it != path && !it.startsWith(path + File.separator) }
                require("other files left alone", others.all { (at, file) -> at in now && now[at] == file }) { "${others.filter { (at, file) -> now[at] != file }}" }
                return changed.firstOrNull()?.let(::File)
            }

            /** Nothing was made: all is as it was, what is kept too. */
            fun untouched(outcome: FileWork.Outcome?) {
                val now = scan()
                require("left as it was", now == files) { "$outcome: ${(now.keys + files.keys).filter { now[it] != files[it] }}" }
                val after = if (book.folder) ofFolder() else kept(id!!, book.leaves)
                require("kept as it was", after == kept) { "$outcome: $after\n  was $kept" }
            }

            fun check(made: File, outcome: FileWork.Outcome?, trouble: Trouble) {
                val inPlace = made.path == path
                val told = outcome?.rebuilt
                require("in place", !inPlace || how.inPlace) { "$made" }
                if (how.inPlace && !inPlace && told != null && told.broken.isEmpty()) require("replaced", !source.exists()) { "$path is there, and $made" }
                if (!how.inPlace && how.op != Op.PACK) require("original stays", source.exists()) { path }
                require("name", made.extension == "cbz" || inPlace) { "$made" }
                val (leaves, names) = leaves(made, book.leaves.filter { it.n !in gone }, told, trouble)
                val all = entriesOf(made)
                val info = info(made, all, leaves, names, told)
                val others = others(made, all, info)
                val said = info?.let { said(it, made, leaves, names) }
                val unread = info != null && "<!DOCTYPE" in text(info)
                embedded(said, leaves, unread)
                val comment = String(OutputMarks.commentOf(made), Charsets.ISO_8859_1)
                if (book.fields.isEmpty() || !unread) require("comment", OutputMarks.withoutBlocks(comment) == book.comment) { "$comment, was ${book.comment}" }
                marks(made)
                if (time > 0 && outcome != null) require("time", made.lastModified() / 2000 - time / 2000 == if (how.op == Op.EMBED) 1L else 0L) { "${made.lastModified()}, was $time" }
                books[made.path] = Book(leaves, others, info, book.comment, if (unread) book.fields else emptyMap(), said)
                library(made, leaves, stopped = outcome == null)
                sizes(made, leaves)
                // Where the app ended while the folder went, its book is whole and the rest of it of no use.
                if (book.folder && !wholeFolder()) source.deleteRecursively()
                if (!source.exists()) books -= path
            }

            /** The pages of [made] and their names, each held against the one it was: what it shows, its format, and what is told of it. */
            private fun leaves(made: File, was: List<Leaf>, told: FileWork.Summary?, trouble: Trouble): Pair<List<Leaf>, List<String>> {
                val names = ArrayList<String>()
                val found = PageSources.open(made, "UTF-8", disk.cacheDir).use { source ->
                    require("page count", source.pageCount == was.size) { "${source.pageCount} of ${was.size}: ${List(source.pageCount) { source.pageName(it) }}\n  were $was" }
                    List(source.pageCount) { i ->
                        names += source.pageName(i)!!
                        source.pageBytes(i)!!
                    }
                }
                val failed = told?.failed?.get(made.name).orEmpty()
                val reencoded = told?.reencoded?.get(made.name).orEmpty()
                require("pages told", names.containsAll(failed + reencoded) && failed.size == failed.toSet().size) { "$failed and $reencoded of $names" }
                val now = was.mapIndexed { i, leaf ->
                    val bytes = found[i]
                    val same = bytes.contentEquals(leaf.bytes)
                    val name = names[i]
                    val kind = ImageKind.sniff(bytes)
                    val what = { "$leaf is $kind $name (${bytes.size} bytes, was ${leaf.bytes.size})\n  all: $names\n  were $was" }
                    if (how.op == Op.EMBED || how.op == Op.REPACK || how.op == Op.PACK && !how.compacted || name in failed) require("page as it was", same, what)
                    require("page keeps its name", leaf.stem in FlatNames.stem(name.substringAfterLast('/')), what)
                    if (!same) require("extension", Formats.ext(name) == EXTENSIONS[kind], what)
                    val look = if (same) leaf.look else look(bytes)
                    val smaller = how.op == Op.COMPACT || how.op == Op.PACK
                    if (how.op == Op.UPSCALE) {
                        require("upscaled page shows the same", same || look.most(leaf.look.times(how.scale)) == 0, what)
                        if (told != null) require("page not enlarged told", same == (name in failed), what)
                        return@mapIndexed leaf.with(bytes, look, if (same) leaf.jpeg else null)
                    }
                    if (smaller) {
                        require("page no larger", bytes.size <= leaf.bytes.size, what)
                        val least = if (ImageKind.sniff(leaf.bytes) == ImageKind.JPEG) codec.jxl.transcode(leaf.bytes, 1).size else Int.MAX_VALUE
                        if (how.compacted || how.op == Op.COMPACT) require("JPEG compacted", trouble == Trouble.ODD_PAGE || trouble == Trouble.ODD_PAGES || same == (least >= leaf.bytes.size) || least == Int.MAX_VALUE, what)
                    }
                    val lossy = !same && how.op == Op.COMPATIBLE && loses(leaf)
                    if (how.op == Op.COMPATIBLE) {
                        if (told != null) require("page not converted told", PageWork.needsCompatible(bytes) == (name in failed), what)
                        if (told != null) require("re-encoded told", (name in reencoded) == lossy) { "$reencoded: ${what()}" }
                        if (!same && leaf.jpeg != null) require("the JPEG it was", bytes.contentEquals(leaf.jpeg), what)
                    }
                    if (lossy) require("page shows nearly the same", look.mean(leaf.look) < 14) { "off by ${look.mean(leaf.look)}: ${what()}" }
                    else require("page shows the same", look.most(leaf.look) <= (if ("profile" in leaf.kind || "16" in leaf.kind) 3 else 0) + if (leaf.look.opaque) 0 else 1) { "off by ${look.most(leaf.look)}: ${what()}" }
                    leaf.with(bytes, look, leaf.jpeg)
                }
                if (how.op == Op.COMPACT) require("smaller book", made.length() < size) { "$made" }
                return now to names
            }

            /** True for a page the docs say Make compatible changes. */
            private fun loses(leaf: Leaf): Boolean = when (ImageKind.sniff(leaf.bytes)) {
                ImageKind.JXL -> leaf.jpeg == null && !codec.info(leaf.bytes)!!.lossless
                ImageKind.AVIF -> leaf.kind != "avif lossless"
                ImageKind.JP2 -> "irreversible" in leaf.kind
                else -> false
            }

            /** The ComicInfo.xml of [made], held against what it was: only what is told of pages changes. */
            private fun info(made: File, all: List<Pair<String, ByteArray>>, leaves: List<Leaf>, names: List<String>, told: FileWork.Summary?): ByteArray? {
                val new = all.firstOrNull { ComicInfo.isComicInfo(it.first) && '/' !in it.first }?.second
                val old = book.info
                if (old == null && book.fields.isEmpty() && !how.embeds) {
                    require("no ComicInfo.xml", new == null) { all.map { it.first }.toString() }
                    return null
                }
                if (new == null) throw Broken("a ComicInfo.xml", "${all.map { it.first }}\n  after $now")
                val both = { "${text(new)}\n  was ${old?.let(::text)}" }
                if (old != null && "<!DOCTYPE" in text(old)) {
                    require("unreadable ComicInfo.xml kept", new.contentEquals(old), both)
                    if (told != null) require("unreadable ComicInfo.xml told", told.infoKept == listOf(made.name)) { "$told" }
                    return new
                }
                val info = ComicInfo.parse(new)
                require("ComicInfo.xml last", all.last().first == "ComicInfo.xml") { all.map { it.first }.toString() }
                require("ComicInfo.xml in UTF-8", String(new).toByteArray().contentEquals(new), both)
                if (old != null && book.fields.isEmpty()) require("the rest of the ComicInfo.xml", rest(text(new)) == rest(text(old))) { "${rest(text(new))}\n  was ${rest(text(old))}" }
                val had = old?.let(ComicInfo::parse)?.fields.orEmpty().filter { it.first !in PAGE_FIELDS }
                require("ComicInfo fields", info.fields.containsAll(had), both)
                require("ComicBookInfo fields", info.fields.containsAll(book.fields.toList().filter { (name, _) -> had.none { it.first == name } }), both)
                require("PageCount", info.pageCount == leaves.size && info.pages.size == leaves.size, both)
                for ((i, page) in info.pages.withIndex()) {
                    val leaf = leaves[i]
                    val what = { "page $i, $leaf: ${both()}" }
                    require("page listed", page.image == i && page.key == names[i] && page.size == leaf.bytes.size.toLong(), what)
                    require("page notes", page.attributes.filter { it.first !in PAGE_ATTRIBUTES }.toMap() == leaf.notes, what)
                    if (page.width < 0) continue
                    require("page size told", page.width == leaf.look.width && page.height == leaf.look.height, what)
                    require("double page told", page.doublePage == leaf.look.width > leaf.look.height, what)
                }
                return new
            }

            /** [xml] without what the app may write, and the white space between its elements. */
            private fun rest(xml: String): String {
                val body = xml.substringAfter("?>")
                val plain = OURS.fold(ASIDE.replace(body, "\u0001")) { text, own -> own.replace(text, "") }
                return plain.replace(Regex(">\\s+"), ">").replace(Regex("\\s+<"), "<").replace(Regex("\\s*\u0001\\s*"), "\u0001").trim() + ASIDE.findAll(body).map { it.value }.toList()
            }

            /** Every other file is still there, byte for byte, and none is new but those the docs tell of; gives them. */
            private fun others(made: File, all: List<Pair<String, ByteArray>>, info: ByteArray?): List<ByteArray> {
                val names = all.map { it.first }
                val here = all.filter { (name, data) -> !(info != null && ComicInfo.isComicInfo(name) && '/' !in name) && (ArchiveJunk.isJunk(name, data.size.toLong()) || !Formats.isImageName(name)) }
                val found = here.filter { !junk(it.first) }.map { it.second }
                val more = here.filter { !junk(it.first) || packsUnusual(how) }.map { it.second }.toMutableList()
                for (other in book.others) {
                    val at = more.indexOfFirst { it.contentEquals(other) }
                    require("other file lost", at >= 0) { "${String(other.copyOf(minOf(60, other.size)))} is not among $names" }
                    more.removeAt(at)
                }
                if (how.op == Op.EMBED) {
                    // A ComicInfo.xml in a folder stays there as it is.
                    require("other file added", more.all { it.contentEquals(book.info) }) { "$names" }
                    return found
                }
                if (book.folder && packsUnusual(how)) require("unusual files packed", more.size == if (source.exists()) more.size else files.keys.count { it.startsWith(path + File.separator) && unusual(File(it).relativeTo(source).invariantSeparatorsPath) && files[it] != null }) { "$names" }
                else require("other file added", more.isEmpty()) { "$names" }
                require("flat names", names.all { '/' !in it || it.startsWith(".cache/") } && names.map { it.lowercase() }.toSet().size == names.size) { "$names" }
                ZipFile(made).use { zip -> require("stored", zip.entries().asSequence().all { it.method == ZipEntry.STORED }) { "$names" } }
                if (book.others.any { "<ComicBook>" in String(it) }) require("ComicBook.xml keeps its name", "ComicBook.xml" in names) { "$names" }
                return found
            }

            /** What the Emanata element of [info] says, once it is bound to the pages of [made]. */
            private fun said(info: ByteArray, made: File, leaves: List<Leaf>, names: List<String>): Said? {
                val data = ComicInfo.parse(info).emanata ?: return null
                val entries = ArchiveReader.open(made, "UTF-8")!!.use { it.entries }
                require("bound to its pages", data.pages == PagesHash.of(entries, BookIds.xxh3)) { "$data" }
                fun page(name: String): Leaf = leaves.getOrNull(names.indexOf(name)) ?: throw Broken("a page named", "$name of $names in $data\n  after $now")
                for ((name, n) in data.sizes) require("size of a page named", page(name).bytes.size.toLong() == n) { "$name in $data" }
                for ((a, b) in data.pairs + data.seams.map { it.a to it.b }) require("pairs are next to each other", names.indexOf(b) == names.indexOf(a) + 1) { "$a and $b of $names" }
                return Said(data.direction?.dir?.key, data.cover?.let { page(it).n }, data.firstAlone, data.alone.map { page(it).n }.toSet(), data.pairs.map { page(it.first).n }.toSet())
            }

            /** The element says what is kept for the book, else what it said before; without "Embed metadata" only that. In a ComicInfo.xml left [unread] it says nothing. */
            private fun embedded(said: Said?, leaves: List<Leaf>, unread: Boolean) {
                val here = leaves.map { it.n }.toSet()
                val old = book.said
                val what = { "$said\n  was $old, kept $kept" }
                if (!how.embeds) {
                    if (old == null) return require("nothing embedded unasked", said == null, what)
                    // Without the pages' CRCs nothing tells that they are the ones it was set for.
                    val first = (if (zipped) old.first else said?.first?.takeIf { it == old.first }).takeIf { book.leaves[0].n in here }
                    val expected = old.copy(cover = old.cover.takeIf { it in here }, first = first, alone = old.alone.intersect(here), paired = said?.paired.orEmpty())
                    return require("embedded data carried", said == expected && old.paired.containsAll(said.paired) && (gone.isNotEmpty() || said.paired == old.paired), what)
                }
                if (unread) return require("nothing embedded unread", said == null, what)
                if (said == null) throw Broken("something embedded", "${what()}\n  after $now")
                require("thumbnail embedded", said.cover == (kept.cover ?: old?.cover?.takeIf { it != book.leaves[0].n }).takeIf { it in here }, what)
                require("direction embedded", said.direction == (kept.layout ?: old?.direction), what)
                val spreads = kept.alone.isNotEmpty() || kept.paired.isNotEmpty()
                require("pages alone embedded", said.alone == (if (spreads) kept.alone else old?.alone.orEmpty()).intersect(here), what)
                // The last page has none to be paired with.
                require("pairs embedded", said.paired == (if (spreads) kept.paired else old?.paired.orEmpty()).intersect(here) - leaves.last().n, what)
                // Set for the first page shown; an old one is taken only where the pages' CRCs tell that it still holds.
                val starts = (book.leaves.firstOrNull { book.folder || it.n !in kept.hidden } ?: book.leaves[0]).n == leaves[0].n
                val first = (kept.first ?: old?.first).takeIf { starts }
                require("first page alone embedded", said.first == first || kept.first == null && !zipped && said.first == null, what)
            }

            private fun marks(made: File) {
                val now = OutputMarks.verified(made, BookIds.xxh3)
                val right = when (how.op) {
                    Op.COMPACT -> now.compactedBy == OutputMarks.TOOL
                    Op.COMPATIBLE -> now.compatible
                    Op.REPACK -> now.repacked
                    Op.UPSCALE -> now.upscaled
                    Op.PACK -> (now.compactedBy != null) == how.compacted
                    else -> now == done
                }
                require("mark", right && (now.upscaled || !done.upscaled)) { "$now, was $done" }
            }

            /** What was kept for the book is kept for the new file now, each page's with that page. */
            private fun library(made: File, leaves: List<Leaf>, stopped: Boolean) {
                val new = BookIds.peek(made)
                val now = kept(new, leaves)
                // The first page is the thumbnail unasked.
                val expected = kept.without(gone).let { k -> k.copy(cover = k.cover.takeIf { it != leaves[0].n }, plain = k.plain || how.op == Op.UPSCALE) }
                // After the app ended, a folder's book is told so by [FileJobs.finishFolder], which is not played here.
                if (how.op == Op.UPSCALE && !(book.folder && stopped)) require("read without AI", now.plain) { "$now" }
                if (new in known && new != id) {
                    // Made before from the same pages, and with data of its own by now.
                    count("merged")
                    require("kept for both", now.favorite || !expected.favorite) { "$now\n  was $kept" }
                } else if (book.folder && stopped && now == Kept()) {
                    // The app ended with the book in place and nothing handed to it yet: the folder is there, and has it all, if anything.
                    require("kept for one of both", kept == Kept() || wholeFolder() && ofFolder() == kept) { "folder $path, was $kept" }
                } else if (book.folder) {
                    require("kept for the folder", now.favorite == expected.favorite && now.hidden == expected.hidden) { "$now\n  was $kept" }
                    // A bookmark on a hidden page moves to the next one shown, its note joined to that one's.
                    require("bookmarks of the folder", expected.marks.all { (page, note) -> if (page in expected.hidden) now.marks.values.any { note in it } else note in now.marks[page].orEmpty() }) { "$now\n  was $kept" }
                } else {
                    require("kept for the book", now == expected) { "$now\n  was $kept" }
                }
                if (now != Kept()) known += new
                if (!book.folder && id != new) kept(id!!, book.leaves).let { require("handed over", it == Kept()) { "$it\n  was $kept" } }
            }

            /** The sizes stored for the pages of [made] without reading them are theirs. */
            private fun sizes(made: File, leaves: List<Leaf>) {
                val cache = disk.cacheDir
                val sizes = PageSources.open(made, "UTF-8", cache).use { StoredPages(PageSizes(PageSizes.dirIn(cache)), PageSeams(PageSeams.dirIn(cache)), BookIds.keyOf(made), it).readSizes() }
                for ((i, size) in sizes.withIndex()) if (size != null) require("page size kept", size[0] == leaves[i].look.width && size[1] == leaves[i].look.height) { "${size.toList()} for ${leaves[i]}" }
            }
        }
    }

    private companion object {
        /** Picked from many as together they noticed every fault put in on purpose. */
        val SEEDS = listOf(13L, 22L, 48L, 96L, 1004L, 1011L, 1027L, 2326L)
        const val STEPS = 14
        const val SHRINK_NS = 60_000_000_000L

        /** What may go wrong; the app ends in twice as many jobs as each of the others. */
        private val TROUBLES = (Trouble.entries - Trouble.NONE) + Trouble.ENDS

        /** Books on the shelf past which jobs work in place. */
        const val MOST = 6

        val NAMINGS: List<(Int) -> String> = listOf(
            { "$it" }, { "%03d".format(it) }, { "p$it" }, { "Page ${it}b" }, { "x-%d-%d".format(2 * it, 2 * it + 1) }, { "\u7b2c$it\u9801" }, { "caf\u00e9 %02d".format(it) }, { "a.b.$it" }, { "${'z' - it}" }
        )
        val FOLDERS = listOf(
            listOf(""), listOf(""), listOf("Book/"), listOf("Ch 1/", "Ch 2/"), listOf("b/", "a/"), listOf("Book/Part 10/", "Book/Part 9/"), listOf("", "Extra/"), listOf("My @eaDir/", "...More/")
        )
        val MODELS = ModelCatalog.forStep(AiStep.UPSCALE).filter { it.scale > 1 }.groupBy { it.scale }.mapValues { it.value[0] }
        val EXTENSIONS = mapOf(ImageKind.JXL to "jxl", ImageKind.JPEG to "jpg", ImageKind.PNG to "png", ImageKind.WEBP to "webp")

        const val COMIC_BOOK = "<?xml version=\"1.0\"?>\n<ComicBook>\n  <Rating>N</Rating>\n  <Notes>kept</Notes>\n</ComicBook>\n"
        const val COMIC_BOOK_INFO = "{\"appID\":\"Tagger/1\",\"ComicBookInfo/1.0\":{\"series\":\"Sample\",\"title\":\"A title\"}}"

        val PAGE_FIELDS = setOf("PageCount", "Pages", "Manga", "em:Emanata")
        val PAGE_ATTRIBUTES = setOf("Image", "DoublePage", "ImageSize", "Key", "ImageWidth", "ImageHeight")

        /** Comments, quoted text and another program's element, which hold nothing of the app's. */
        val ASIDE = Regex("<!--.*?-->|<!\\[CDATA\\[.*?]]>|<x:Extra.*?</x:Extra>", RegexOption.DOT_MATCHES_ALL)
        val OURS = listOf("(?:ci:)?PageCount", "(?:ci:)?Pages", "(?:ci:)?Manga", "em:Emanata").map { Regex("\\s*<$it(?:\\s[^>]*)?(?:/>|(?<!/)>.*?</$it>)", RegexOption.DOT_MATCHES_ALL) }
    }
}
