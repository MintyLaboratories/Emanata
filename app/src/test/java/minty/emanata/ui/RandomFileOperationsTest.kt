package minty.emanata.ui

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.launch
import minty.emanata.compact.Compactor
import minty.emanata.compact.FlatNames
import minty.emanata.compact.Handovers
import minty.emanata.compact.PackFolders
import minty.emanata.compact.PageWork
import minty.emanata.data.BookId
import minty.emanata.data.BookIds
import minty.emanata.data.BookRef
import minty.emanata.data.Bookmark
import minty.emanata.data.FreeSpace
import minty.emanata.data.HistoryItem
import minty.emanata.data.Library
import minty.emanata.data.OpenBooks
import minty.emanata.data.OutputLocation
import minty.emanata.data.Prefs
import minty.emanata.data.ReadingDirection
import minty.emanata.files.ConvertRates
import minty.emanata.files.DeviceSpace
import minty.emanata.files.FileClipboard
import minty.emanata.files.FileProblem
import minty.emanata.files.FileSpaces
import minty.emanata.files.FileWork
import minty.emanata.files.MoveJournal
import minty.emanata.files.Node
import minty.emanata.files.ShareUpload
import minty.emanata.files.Transfer
import minty.emanata.files.UploadJournal
import minty.emanata.meta.BookMetadata
import minty.emanata.net.ChangeRefused
import minty.emanata.net.DavFs
import minty.emanata.net.DocTree
import minty.emanata.net.FakeDavServer
import minty.emanata.net.FakeRemoteFs
import minty.emanata.net.FakeSmbFiles
import minty.emanata.net.FakeSmbServer
import minty.emanata.net.FolderDocsProvider
import minty.emanata.net.RemoteException
import minty.emanata.net.RemoteFile
import minty.emanata.net.RemoteFs
import minty.emanata.net.Remotes
import minty.emanata.net.Share
import minty.emanata.net.SharePath
import minty.emanata.net.SmbFs
import minty.emanata.net.WriteBack
import minty.emanata.testing.FakeImages
import minty.emanata.testing.FakeJxl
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
import java.io.File
import java.util.Locale
import java.util.TreeMap
import java.util.concurrent.Executor
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random

/**
 * Random file operations through the real queue on made-up books, images and folders: on the device, a card
 * and shares, canceled, failing, stopped with the app and crossed by other programs at random points.
 * After each, and once the app has listed its folders again, nothing the user had is gone but what they
 * asked to delete or replace, nothing is half made, what is kept for books is with them, and what was told
 * is what is there. A failure prints its seed and its steps, cut down to those it takes.
 *
 * Run longer with `-Demanata.files.runs=500` (from `-Demanata.files.seed=1000`, each of
 * `-Demanata.files.steps=30`, told as it goes in the file `-Demanata.files.log` names); one again with `-Demanata.files.replay="7: MOVE:12:KILL@3 DELETE:4"`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
internal class RandomFileOperationsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private enum class Op { COPY, MOVE, PICK_COPY, PICK_MOVE, PASTE, RENAME, DELETE, MKDIR, PACK, CONVERT, EMBED, MARK, OTHER, LIST, OPEN, CLOSE, CANCEL, RESTART }

    /** What crosses an operation: nothing, the user, the app's end, a share lost for one call (before it, or its answer) or for good, a full disk, another program, or the reader. */
    private enum class Fault { NONE, CANCEL, KILL, LOSE_CALL, LOSE_ANSWER, LOSE, FULL, OTHER, OPEN }

    /**
     * One step: what the user does, on what being told by [n], crossed by [fault] at its point [at]; it [waits] for those after it, or is followed by them at [once],
     * what it left not put right. One that [aims] is about what something is kept for, or, by another program, about what is waited for; what it is crossed by then comes after so many changes, not calls.
     */
    private data class Step(val op: Op, val n: Int, val fault: Fault = Fault.NONE, val at: Int = 0, val waits: Boolean = false, val once: Boolean = false, val aims: Boolean = false) {
        override fun toString() = "$op:$n" + (if (fault == Fault.NONE) "" else ":$fault@$at") + (if (waits) "+" else "") + (if (once) "!" else "") + if (aims) "*" else ""

        companion object {
            private val OPS = listOf(
                Op.COPY to 14, Op.MOVE to 18, Op.PICK_COPY to 2, Op.PICK_MOVE to 3, Op.PASTE to 5, Op.RENAME to 9, Op.DELETE to 10, Op.MKDIR to 2, Op.PACK to 9, Op.CONVERT to 12,
                Op.EMBED to 5, Op.MARK to 9, Op.OTHER to 4, Op.LIST to 3, Op.OPEN to 3, Op.CLOSE to 2, Op.CANCEL to 2, Op.RESTART to 2
            ).flatMap { (op, times) -> List(times) { op } }

            private val FAULTS = Fault.entries - Fault.NONE + Fault.KILL + Fault.OTHER

            fun random(r: Random): Step {
                val fault = if (r.nextInt(100) < 45) Fault.NONE else FAULTS.random(r)
                return Step(OPS.random(r), r.nextInt(100_000), fault, r.nextInt(1 shl r.nextInt(3, 8)), waits = r.nextInt(5) == 0, once = r.nextInt(6) == 0)
            }

            private val CONVERSIONS = listOf(Op.CONVERT, Op.CONVERT, Op.PACK, Op.EMBED)

            /** Steps that meet at one item: what something is kept for, converted or moved as the app ends or others change it, waited for as others change it, and deleted once copied. */
            private fun aimed(r: Random): List<Step> {
                fun step(op: Op, fault: Fault = Fault.NONE, at: Int = 0, waits: Boolean = false) = Step(op, r.nextInt(100_000), fault, at, waits, aims = true)
                return when (r.nextInt(16)) {
                    0, 1 -> listOf(step(Op.MARK), step(Op.MARK))
                    2, 3, 4, 5 -> listOf(step(Op.MARK), step(CONVERSIONS.random(r), Fault.KILL, r.nextInt(8)))
                    6, 14 -> listOf(step(Op.MARK), step(listOf(Op.MOVE, Op.RENAME).random(r), Fault.KILL, r.nextInt(12)))
                    7, 8 -> listOf(step(listOf(Op.MOVE, Op.COPY, Op.CONVERT).random(r), Fault.OTHER, r.nextInt(24)))
                    9, 10 -> listOf(step(listOf(Op.DELETE, Op.DELETE, Op.EMBED, Op.CONVERT, Op.MOVE).random(r), waits = true), step(Op.OTHER))
                    11, 12 -> listOf(step(Op.COPY), step(Op.OTHER), step(Op.DELETE))
                    13 -> listOf(step(Op.MARK), step(Op.COPY, Fault.LOSE_CALL, r.nextInt(4)), step(Op.DELETE))
                    else -> listOf(step(Op.MARK), step(CONVERSIONS.random(r)), step(Op.COPY), step(Op.DELETE))
                }
            }

            /** The steps of the world of [seed], [count] or a few more: [aimed] in every other world. */
            fun all(seed: Long, count: Int): List<Step> = Random(seed).let { r -> if (seed % 2 == 0L) buildList { while (size < count) addAll(aimed(r)) } else List(count) { random(r) } }

            fun of(text: String): Step {
                val parts = text.trimEnd('+', '!', '*').split(':')
                val fault = parts.getOrNull(2)?.split('@')
                return Step(Op.valueOf(parts[0]), parts[1].toInt(), fault?.let { Fault.valueOf(it[0]) } ?: Fault.NONE, fault?.get(1)?.toInt() ?: 0, '+' in text, '!' in text, '*' in text)
            }
        }
    }

    /** A rule broken: [rule] alone tells one kind of failure from another. */
    private class Broken(val rule: String, what: String) : AssertionError("$rule: $what")

    /** As the app stopping: nothing after it runs. */
    private class Stopped : Error()

    private lateinit var base: Context

    @Before
    fun setUp() {
        base = ApplicationProvider.getApplicationContext()
        ShareUpload.waiting = {}
        Transfer.waiting = {}
        FileJobs.Looks.executor = Executor(Runnable::run)
    }

    @After
    fun tearDown() {
        FileWork.reset()
        FileWork.dispatcher = AppDispatchers.io
        FileWork.clock = { System.nanoTime() / 1_000_000 }
        FileSpaces.device = DeviceSpace
        FileJobs.Looks.executor = AppDispatchers.io.asExecutor()
        ShareUpload.stopped()
        ShareUpload.waiting = { Thread.sleep(it) }
        Transfer.waiting = { Thread.sleep(it) }
        FileClipboard.clear()
        ConvertRates.reset(base)
        Remotes.serve(emptyList()) { throw AssertionError("no shares") }
        Remotes.resolver = null
    }

    @Test
    fun nothingIsLostWhateverIsAskedAndWhateverFails() {
        given("replay")?.let { text ->
            val steps = text.substringAfter(':').trim().split(' ').map(Step::of)
            Play(text.substringBefore(':').trim().toLong(), trace = true).use { it.run(steps) }
            return
        }
        val from = given("seed")?.toLong() ?: 1L
        val seeds = given("runs")?.let { from until from + it.toInt() } ?: SEEDS
        val count = given("steps")?.toInt() ?: STEPS
        val until = System.nanoTime() + (given("minutes")?.toLong() ?: 11L) * 60_000_000_000L
        val found = LinkedHashMap<String, String>()
        val log = given("log")?.let(::File)
        fun tell(text: String) = log?.appendText(text + "\n") ?: println(text)
        var ran = 0
        tally.clear()
        for (seed in seeds) {
            if (System.nanoTime() > until) break
            val steps = Step.all(seed, count)
            log?.appendText("seed $seed\n")
            val broken = broken(seed, steps)
            ran++
            if (broken == null || broken.rule in found) continue
            val least = shrunk(seed, steps, broken.rule)
            // One that does not come back is told as it was first.
            found[broken.rule] = "${(broken(seed, least) ?: broken).message}\n  -Demanata.files.replay=\"$seed: ${least.joinToString(" ")}\""
            tell("FOUND ${found[broken.rule]}")
        }
        tell("$ran runs of $count steps from seed ${seeds.first()}: ${found.size} kinds of failures")
        if (log != null) for ((what, times) in tally) tell("$times $what")
        if (found.isNotEmpty()) throw AssertionError(found.values.joinToString("\n\n", "\n"))
    }

    /** What operations came to and what crossed them, how often. */
    private val tally = TreeMap<String, Int>()

    private fun given(name: String): String? = System.getProperty("emanata.files.$name")

    /** The rule [steps] break in the world of [seed]; null when they break none. */
    private fun broken(seed: Long, steps: List<Step>): Broken? = Play(seed).use {
        try {
            it.run(steps)
            null
        } catch (e: Broken) {
            e
        } catch (e: Exception) {
            Broken("crash ${e.javaClass.simpleName}", e.stackTraceToString().lines().take(14).joinToString("\n"))
        }
    }

    /** The fewest of [steps], and plainest, found that still break [rule]. */
    private fun shrunk(seed: Long, steps: List<Step>, rule: String): List<Step> {
        var least = steps
        val until = System.nanoTime() + (given("shrink")?.toLong() ?: SHRINK_MS) * 1_000_000
        fun holds(tried: List<Step>): Boolean = (System.nanoTime() < until && broken(seed, tried)?.rule == rule).also { if (it) least = tried }
        var piece = steps.size / 2
        while (piece > 0) {
            var i = 0
            while (i < least.size) if (!holds(least.filterIndexed { k, _ -> k !in i until i + piece })) i += piece
            piece /= 2
        }
        for (i in least.indices) {
            fun put(step: Step) = holds(least.toMutableList().also { it[i] = step })
            if (least[i].waits) put(least[i].copy(waits = false))
            if (least[i].once) put(least[i].copy(once = false))
            if (least[i].aims) put(least[i].copy(aims = false))
            if (least[i].fault != Fault.NONE && !put(least[i].copy(fault = Fault.NONE, at = 0))) {
                for (at in 0 until minOf(least[i].at, 12)) if (put(least[i].copy(at = at))) break
            }
        }
        return least
    }

    /** What was kept for a book: the pages its [notes] are on, those [hidden], and whether it is a favorite and read. */
    private class Mark(val notes: MutableSet<String> = HashSet(), var favorite: Boolean = false, var read: Boolean = false, val hidden: MutableSet<String> = HashSet()) {
        fun join(other: Mark) {
            notes += other.notes
            hidden += other.hidden
            favorite = favorite || other.favorite
            read = read || other.read
        }
    }

    /** An operation asked for on [items], all there was then being [then], after those of [before]; into [into] or in place as its plans say. */
    private class Ask(
        val op: Op,
        val step: Step,
        val items: List<String>,
        val then: TreeMap<String, Thing>,
        val into: String? = null,
        val plans: List<FileJobs.Plan> = emptyList(),
        val packs: List<FileJobs.PackPlan> = emptyList(),
        val inPlace: Boolean = false,
        val name: String = "",
        val move: Boolean = false,
        val before: List<Ask> = emptyList(),
        val skipHidden: Boolean = false
    ) {
        var id = 0L
        var outcome: FileWork.Outcome? = null

        /** What a share did not tell of meanwhile, in a folder among [items]. */
        var untold: String? = null

        private fun named(name: String, replace: Boolean) = " as $name" + if (replace) " replacing" else ""

        override fun toString() =
            "$step on $items" + (into?.let { " into $it" } ?: "") + plans.joinToString("") { named(it.name, it.replace) } + packs.joinToString("") { named(it.name, it.replace) } + (if (inPlace) " in place" else "") + (if (skipHidden) " without hidden pages" else "") + (untold?.let { " untold $it" } ?: "") + " $name"
    }

    /** A change another program made as the app was at [at]: what it took away, and what it put there. */
    private class Strange(val path: String, val gone: List<String>, val new: List<String>, val at: String)

    /** One made-up world and all that happens in it. */
    private inner class Play(seed: Long, private val trace: Boolean = false) : AutoCloseable {
        /** Whether shares now and then don't tell what an item is ([unsure]), or have a file written over as it is copied ([halfRead]). */
        private val odd = seed % 5 == 4L

        private val world = FileWorld(tmp.newFolder())
        private val context = Stage()
        private val closing = ArrayList<AutoCloseable>()
        private val prefs: Prefs
        private lateinit var library: Library
        private lateinit var jobs: FileJobs
        private var next = 1
        private var hours = 0L

        /** Has a real server drop the connection on the next request, before it is carried out or its answer after, by its share. */
        private val cuts = HashMap<String, (after: Boolean) -> Unit>()

        /** The shares books are written back to. */
        private val writable = HashSet<String>()

        private val blocks = ArrayDeque<Runnable>()
        private val asks = ArrayList<Ask>()

        // The operation under way, and what crosses it.
        private var under: Ask? = null
        private var point = 0
        private var fired = false

        /** What waited to be pasted before it. */
        private var picked: Set<String> = emptySet()

        /** Where the app saw books last, before it. */
        private var lastSeen: Map<BookId, Library.Seen> = emptyMap()

        /** The step heard last. */
        private var step = ""
        private var stopped = false
        private var saved: Saved? = null
        private val strange = ArrayList<Strange>()

        /** The books other programs took away or wrote over somewhere, or the app just before it stopped. */
        private val estranged = HashSet<BookId>()

        /** Those of [estranged] that may be on a share: the app takes them for still there. */
        private val away = HashSet<BookId>()

        /** By the bytes of a file others put on the device in the place of a book, that book: until the app lists the file, it takes it for the book, also once moved. */
        private val takenFor = HashMap<String, Set<BookId>>()

        /** What is kept for books, and the favorite folders. */
        private val marks = HashMap<BookId, Mark>()
        private val folders = world.byPath<Boolean>()

        /** The files whose Book IDs the app knows, by their bytes then. */
        private val seen = world.byPath<String>()

        /** Those of [seen] put there as the app stopped: until it lists them, it takes a book whose other copy is deleted, or the folder it was in, for gone. */
        private val unheard = world.byPath<Boolean>()

        /** Every whole file there ever was, by its bytes; what each book shows, by its ID. */
        private val whole = HashSet<String>()
        private val pages = HashMap<BookId, List<String>>()

        private val open = world.byPath<Boolean>()

        /** Copies of files made up before, by their names' endings. */
        private val made = HashMap<String, ArrayList<ByteArray>>()

        private var watching: Job? = null

        init {
            val r = Random(seed)
            for (name in listOf("device", "card")) File(world.base, name).let { dir -> dir.mkdirs(); world.places += FileWorld.Place(dir.path, dir) }
            val shares = ArrayList<Share>()
            val served = HashMap<String, () -> RemoteFs>()
            for (id in listOf("s1", "s2")) {
                val dir = File(world.base, id).apply { mkdirs() }
                world.places += FileWorld.Place("/net/$id", dir, id)
                writable += id
                when (r.nextInt(5)) {
                    0 -> {
                        val server = FakeDavServer(dir)
                        server.sizes = r.nextInt(4) > 0
                        server.ranges = r.nextInt(4) > 0
                        server.overwrites = r.nextInt(4) == 0
                        server.noCopy = r.nextInt(4) == 0
                        val share = server.share(id)
                        closing += server
                        shares += share
                        served[id] = { DavFs(share) }
                        cuts[id] = { after ->
                            var cut = false
                            server.drop = { if (cut) FakeDavServer.Drop.NONE else (if (after) FakeDavServer.Drop.AFTER else FakeDavServer.Drop.BEFORE).also { cut = true } }
                        }
                    }
                    1 -> {
                        val server = FakeSmbServer(listOf(FakeSmbServer.SMB_2_1), sessions = { FakeSmbServer.Answer() }, files = FakeSmbFiles(dir))
                        val share = Share(id, "Share $id", SharePath("127.0.0.1", server.port, "books", ""), "user", "secret")
                        closing += server
                        shares += share
                        served[id] = { SmbFs(share) }
                        cuts[id] = { after ->
                            var cut = false
                            server.drop = { if (cut) FakeSmbServer.Drop.NONE else (if (after) FakeSmbServer.Drop.AFTER else FakeSmbServer.Drop.BEFORE).also { cut = true } }
                        }
                    }
                    else -> {
                        val fake = FakeRemoteFs(dir)
                        fake.copies = r.nextBoolean()
                        fake.tellsSizes = r.nextInt(6) > 0
                        fake.seekable = r.nextInt(6) > 0
                        shares += FakeRemoteFs.share(id, "Share $id")
                        served[id] = { fake }
                    }
                }
            }
            File(world.base, "docs").let { dir ->
                dir.mkdirs()
                world.places += FileWorld.Place("/net/docs", dir, "docs")
                val share = Share("docs", "Docs", DocTree(FolderDocsProvider.serve(dir).treeUri().toString()), "", "")
                Remotes.resolver = base.contentResolver
                shares += share
                served["docs"] = { Remotes.connect(share) }
            }
            for (place in world.places) fill(place.dir, r, 0)
            base.getSharedPreferences(LIBRARY, Context.MODE_PRIVATE).edit().clear().commit()
            for (dir in own()) dir.deleteRecursively()
            ConvertRates.reset(base)
            FileClipboard.clear()
            FileWork.reset()
            FileWork.dispatcher = object : CoroutineDispatcher() {
                override fun dispatch(context: CoroutineContext, block: Runnable) {
                    blocks += block
                }
            }
            FileWork.clock = {
                hear("tick", false, null)
                0L
            }
            FileSpaces.device = world.device
            Remotes.serve(shares) { share -> served.getValue(share.id)().let { fs -> closing += fs; world.Wire(share.id, fs) } }
            Remotes.clock = { hours * 3_600_000L }
            BookIds.init(context)
            BookIds.clear()
            prefs = Prefs(context)
            prefs.outputLocation = world.places[0].path
            world.heard = ::hear
            start()
            list()
        }

        override fun close() {
            watching?.cancel()
            world.heard = { _, _, _ -> }
            FileWork.clock = { 0L }
            FileWork.reset()
            closeBooks()
            closing.asReversed().forEach { runCatching { it.close() } }
            world.base.deleteRecursively()
        }

        /** The app starts. */
        private fun start() {
            ShareUpload.stopped()
            Handovers.stopped()
            MoveJournal.stopped()
            library = Library(context)
            jobs = FileJobs(
                context, library, prefs, jxl = { null }, space = { FreeSpace(null) { if (world.full) 0L else Long.MAX_VALUE / 4 } }, pageWork = { PageWork(FakeJxl(), FakeImages()) }
            )
            jobs.embedSteps = { hear("embed $it", true, null) }
            // The reader's book closes, or the work is canceled, once that waits for it.
            watching?.cancel()
            watching = CoroutineScope(Dispatchers.Unconfined).launch {
                FileWork.operations.collect { all -> if (all.any { it.paused == FileWork.Pause.BOOK_OPEN }) waitedFor() }
            }
        }

        /** Where the app keeps what it needs to go on after it was stopped. */
        private fun own() = listOf(File(base.noBackupFilesDir, "share-uploads"), File(base.filesDir, "handovers"), File(base.filesDir, "moves"), File(base.filesDir, "embed-journals"), Compactor.scratchIn(base))

        /** The first of [own] that holds anything still, and what. */
        private fun leftInOwn(): Pair<String, String>? = own().filter { !wasKilled || it != Compactor.scratchIn(base) }.map { it.name to it.list().orEmpty().toList() }.firstOrNull { it.second.isNotEmpty() }?.let { it.first to "${it.second}" }

        // ---------------------------------------------------------------- the made-up files

        private fun fill(dir: File, r: Random, depth: Int) {
            repeat(r.nextInt(1, 4)) { File(dir, FILES.random(r)).let { if (!it.exists()) old(it, bytesFor(it.name, r)) } }
            if (r.nextInt(3) == 0) loose(File(dir, FOLDERS.random(r)), r)
            if (depth < 2) repeat(r.nextInt(3)) { File(dir, FOLDERS.random(r)).let { if (it.mkdirs()) fill(it, r, depth + 1) } }
        }

        private fun loose(dir: File, r: Random) {
            if (!dir.mkdirs()) return
            for (i in 1..r.nextInt(1, 4)) old(File(dir, "$i.jpg"), MadeUp.page(next++))
            if (r.nextInt(3) == 0) old(File(dir, "Thumbs.db"), MadeUp.litter(0))
            if (r.nextInt(4) == 0) old(File(dir, ".hidden"), MadeUp.text(next++))
        }

        /** The bytes of a file named [name], now and then those of one made before. */
        private fun bytesFor(name: String, r: Random): ByteArray {
            val kind = Formats.ext(name)
            val before = made.getOrPut(kind) { ArrayList() }
            if (before.isNotEmpty() && r.nextInt(4) == 0) return before.random(r)
            fun files() = (1..r.nextInt(1, 4)).map { "$it.jpg" to MadeUp.page(next++) } + if (r.nextInt(5) == 0) listOf("notes.txt" to MadeUp.text(next++)) else emptyList()
            return when (kind) {
                in Formats.ZIP -> MadeUp.zip(files())
                in Formats.TAR -> MadeUp.tar(files())
                "jpg" -> MadeUp.page(next++)
                "db" -> MadeUp.litter(next++)
                else -> MadeUp.text(next++)
            }.also { before += it }
        }

        private fun old(file: File, bytes: ByteArray) {
            file.writeBytes(bytes)
            file.setLastModified(1_700_000_000_000L + next * 60_000L)
        }

        // ---------------------------------------------------------------- what crosses the work

        /** The app's library as it is on storage: what was asked to be written but not waited for may be lost with the app. */
        private inner class Stage : ContextWrapper(base) {
            var durable: Map<String, *> = emptyMap<String, Any>()

            override fun getApplicationContext(): Context = this

            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = super.getSharedPreferences(name, mode).let { if (name == LIBRARY) Watched(it) else it }

            private inner class Watched(private val sp: SharedPreferences) : SharedPreferences by sp {
                override fun edit(): SharedPreferences.Editor = Edit(sp.edit())

                private inner class Edit(private val e: SharedPreferences.Editor) : SharedPreferences.Editor {
                    private fun with(change: () -> Unit): SharedPreferences.Editor {
                        change()
                        return this
                    }

                    override fun putString(key: String?, value: String?) = with { e.putString(key, value) }
                    override fun putStringSet(key: String?, values: Set<String>?) = with { e.putStringSet(key, values) }
                    override fun putInt(key: String?, value: Int) = with { e.putInt(key, value) }
                    override fun putLong(key: String?, value: Long) = with { e.putLong(key, value) }
                    override fun putFloat(key: String?, value: Float) = with { e.putFloat(key, value) }
                    override fun putBoolean(key: String?, value: Boolean) = with { e.putBoolean(key, value) }
                    override fun remove(key: String?) = with { e.remove(key) }
                    override fun clear() = with { e.clear() }

                    override fun apply() {
                        hear("library", false, null)
                        e.apply()
                    }

                    override fun commit(): Boolean {
                        hear("library", false, null)
                        return e.commit().also { durable = HashMap(sp.all) }
                    }
                }
            }
        }

        private fun libraryNow(): Map<String, *> = HashMap(base.getSharedPreferences(LIBRARY, Context.MODE_PRIVATE).all)

        /** All there is as the app stops, its library whole when [stored], else as it was last on storage. */
        private inner class Saved(stored: Boolean) {
            private val files = FileWorld.Kept(world.places.map { it.dir } + own())
            private val kept = if (stored) libraryNow() else context.durable

            fun restore() {
                files.restore()
                val edit = base.getSharedPreferences(LIBRARY, Context.MODE_PRIVATE).edit().clear()
                for ((k, v) in kept) edit.putString(k, v as String)
                edit.commit()
            }
        }

        /** Hears one step of the work under way, and has it crossed when its time has come. */
        @Synchronized
        private fun hear(what: String, done: Boolean, share: String?) {
            val ask = under ?: return
            if (stopped) throw Stopped()
            step = "${if (done) "did " else ""}$what"
            val counts = !ask.step.aims || ask.step.fault !in setOf(Fault.KILL, Fault.LOSE_CALL) || what == "library" || done && FileWorld.changes(what)
            if (trace) println("    ${if (counts) point else "-"} $step")
            if (counts) point++
            if (fired || point <= ask.step.at || !counts && ask.step.fault == Fault.KILL) return
            fun unreachable() = RemoteException(RemoteException.Reason.UNREACHABLE, "lost")
            fun fire() {
                fired = true
                if (trace) println("    -> ${ask.step.fault}")
            }
            when (ask.step.fault) {
                Fault.NONE -> Unit
                Fault.CANCEL -> {
                    fire()
                    FileWork.cancel(ask.id)
                }
                Fault.KILL -> {
                    fire()
                    saved = Saved(stored = ask.step.n % 2 == 0)
                    stopped = true
                    throw Stopped()
                }
                Fault.LOSE_CALL, Fault.LOSE_ANSWER -> if (share != null && share in cuts && ask.step.n % 2 == 0) {
                    fire()
                    cuts.getValue(share)(ask.step.fault == Fault.LOSE_ANSWER)
                } else if (share != null && (if (ask.step.fault == Fault.LOSE_CALL) !done else done && FileWorld.changes(what))) {
                    fire()
                    throw unreachable()
                }
                Fault.LOSE -> if (share != null) {
                    fire()
                    world.lost += share
                    throw unreachable()
                }
                Fault.FULL -> {
                    fire()
                    world.full = true
                }
                Fault.OTHER -> {
                    fire()
                    other(Random(ask.step.n), around(ask))
                }
                Fault.OPEN -> {
                    fire()
                    val taken = ask.items + ask.plans.filter { it.replace }.map { Transfer.child(ask.into!!, it.name) }
                    taken.flatMap(::filesAt).randomOrNull(Random(ask.step.n))?.let(::opened)
                }
            }
        }

        /** The files at and below [path] now, by the app's paths. */
        private fun filesAt(path: String): List<String> {
            val top = world.fileAt(path)
            if (top.isFile) return listOf(path)
            return top.walkTopDown().filter { it.isFile }.map { f -> f.relativeTo(top).invariantSeparatorsPath.split('/').fold(path, Transfer::child) }.toList()
        }

        private fun opened(path: String) {
            if (path in open || OpenBooks.isPlacing(absolute(path))) return
            open[path] = true
            OpenBooks.opened(absolute(path))
        }

        private fun absolute(path: String) = Remotes.file(path).absolutePath

        private fun closeBooks() {
            for (path in open.keys) OpenBooks.closed(absolute(path))
            open.clear()
        }

        private fun waitedFor() {
            val ask = under
            if (trace) println("    -> waits for the reader")
            if (ask != null && ask.step.n % 3 == 0) FileWork.cancel(ask.id) else closeBooks()
        }

        /** Where another program crossing [ask] is at work: its items and what is in them, where they go, and what they are to be called. */
        private fun around(ask: Ask): List<String> {
            val at = ask.items + ask.plans.map { Transfer.child(ask.into!!, it.name) } + ask.packs.map { Transfer.child(Transfer.parentOf(it.folder), it.name) }
            return at + ask.items.filter { world.fileAt(it).isDirectory }.flatMap { dir -> filesAt(dir) + Transfer.child(dir, "9.jpg") }
        }

        /** Another program changes, deletes or makes something at one of [paths]. */
        private fun other(r: Random, paths: List<String>) {
            val path = paths.randomOrNull(r) ?: return
            val file = world.fileAt(path)
            val existed = file.exists()
            changedBy(path) {
                when {
                    file.isDirectory && r.nextBoolean() -> file.deleteRecursively()
                    // At times of their own: some servers tell seconds alone, and no sizes.
                    file.isDirectory -> File(file, "9.jpg").takeIf { !it.exists() }?.let {
                        old(it, MadeUp.page(next++))
                        file.setLastModified(it.lastModified())
                    }
                    existed && r.nextInt(3) == 0 -> file.delete()
                    file.parentFile?.isDirectory == true -> old(file, fresh(file.name))
                }
            }
        }

        /** Another program does [change] at [path]. */
        private fun changedBy(path: String, change: () -> Unit) {
            val file = world.fileAt(path)
            val was = heldAt(file)
            val raws = rawsAt(file)
            val ids = file.walkTopDown().filter { it.isFile }.map(BookIds::peek).toList()
            // It fails where the app has the file open, as storage may have it.
            runCatching(change)
            val now = heldAt(file)
            if (trace) println("    -> another program at $path: $was, now $now")
            if (rawsAt(file) == raws) return
            if (!Remotes.isRemote(path) && file.isFile) {
                val raw = FileWorld.rawOf(file.readBytes())
                takenFor[raw] = takenFor[raw].orEmpty() + ids + raws[file]?.let(takenFor::get).orEmpty()
            }
            whole += rawsAt(file).values
            // Put where the app had just deleted one, it is taken for that one.
            val known = BookIds.knownUnder(path)
            estranged += ids + known + library.seenUnder(path)
            if (Remotes.isRemote(path)) away += ids + known
            strange += Strange(path, was, now, step)
        }

        /** Every third copy has the first file it reads from a share written over in the middle. */
        @Synchronized
        private fun halfRead(path: String) {
            val ask = under ?: return
            if (fired || stopped || ask.plans.isEmpty() || ask.move || ask.step.n % 3 != 0 || ask.step.fault !in setOf(Fault.NONE, Fault.OTHER) || ask.items.none { Transfer.isWithin(path, it) }) return
            fired = true
            changedBy(path) { world.fileAt(path).let { old(it, fresh(it.name)) } }
        }

        /** What the shares don't tell of as [ask] is worked on: in two of three, something in a folder it copies, moves or packs; there is [all]. */
        private fun unsure(ask: Ask, all: TreeMap<String, Thing>): String? {
            if (!odd || ask.plans.isEmpty() && ask.packs.isEmpty() || ask.step.n % 3 == 0) return null
            return all.keys.filter { path -> Remotes.isRemote(path) && !side(path) && ask.items.any { it != path && Transfer.isWithin(path, it) } }.randomOrNull(Random(ask.step.n))
        }

        /** The bytes of a file named [name] like none before. */
        private fun fresh(name: String): ByteArray {
            made.remove(Formats.ext(name))
            return bytesFor(name, Random(next))
        }

        private fun rawsAt(file: File): Map<File, String> = file.walkTopDown().filter { it.exists() }.associateWith { if (it.isDirectory) FOLDER else FileWorld.rawOf(it.readBytes()) }

        private fun heldAt(file: File): List<String> = file.walkTopDown().filter { it.isFile }.flatMap { runCatching { MadeUp.holds(it, it.readBytes()) }.getOrNull().orEmpty() }.toList()

        // ---------------------------------------------------------------- the steps

        fun run(steps: List<Step>) {
            for (step in steps) {
                if (trace) println("STEP $step")
                val waited = asks.size
                // Looked at, or changed by others, only once all is put right.
                if (step.op in setOf(Op.MARK, Op.OTHER, Op.MKDIR, Op.LIST)) putRight()
                try {
                    take(step)
                } catch (e: RemoteException) {
                    // Asked for on a share still gone: told, and nothing done.
                }
                // One that waits is worked on along with those after it.
                if (!(step.waits && asks.size > waited)) work()
            }
            work()
            putRight()
        }

        private fun side(path: String) = FileWorld.isSide(Transfer.nameOf(path), Remotes.isRemote(path))

        private fun isTop(path: String) = world.places.any { it.path == path }

        /** Up to three of the items there, chosen by [r], those [wanted] only; now and then of those something is kept for. */
        private fun choose(r: Random, all: TreeMap<String, Thing>, wanted: (String, Thing) -> Boolean = { _, _ -> true }): List<FileClipboard.Item> {
            val there = all.entries.filter { (path, thing) -> !isTop(path) && !side(path) && wanted(path, thing) }
            if (there.isEmpty()) return emptyList()
            val kept = there.filter { (path, thing) -> thing.id in marks || path in folders || aims && thing.dir && all.any { (at, image) -> image.id in marks && Transfer.parentOf(at) == path } }
            if (kept.isNotEmpty() && (aims || r.nextInt(3) == 0)) return kept.random(r).let { listOf(FileClipboard.Item(it.key, it.value.dir)) }
            return FileClipboard.outermost(List(if (r.nextInt(3) == 0) r.nextInt(2, 4) else 1) { there.random(r) }.map { FileClipboard.Item(it.key, it.value.dir) })
        }

        private fun folder(r: Random, all: TreeMap<String, Thing>): String = all.entries.filter { it.value.dir && !side(it.key) }.random(r).key

        /** Whether the step under way [Step.aims]. */
        private var aims = false

        private fun take(step: Step) {
            val r = Random(step.n)
            val all = world.scan()
            aims = step.aims && step.op != Op.MARK

            // The copies of books something is kept for.
            fun twins() = all.filterValues { thing -> thing.id in marks && all.values.count { it.id == thing.id } > 1 }.keys
            fun readable(path: String, thing: Thing) = !thing.dir && (Formats.isOpenable(path) || Formats.isImageName(path))
            when (step.op) {
                Op.COPY, Op.MOVE -> {
                    val items = choose(r, all)
                    if (items.isEmpty()) return
                    val clip = FileClipboard.Clip(items, step.op == Op.MOVE)
                    FileClipboard.add(clip)
                    // Where its name is taken, when it aims.
                    val taken = if (aims) all.keys.filter { path -> all.getValue(path).dir && !side(path) && path != Transfer.parentOf(items[0].path) && Transfer.child(path, items[0].name) in all } else emptyList()
                    paste(step, r, clip, if (taken.isNotEmpty() && r.nextBoolean()) taken.random(r) else folder(r, all), all)
                }
                Op.PICK_COPY, Op.PICK_MOVE -> choose(r, all).takeIf { it.isNotEmpty() }?.let { FileClipboard.add(FileClipboard.Clip(it, step.op == Op.PICK_MOVE)) }
                Op.PASTE -> FileClipboard.clips.value.lastOrNull()?.let { paste(step, r, it, folder(r, all), all) }
                // The app names the Output location's folder itself.
                Op.RENAME -> choose(r, all) { path, _ -> path != OutputLocation.place(prefs).dir.path }.firstOrNull()?.let { rename(step, r, it, all) }
                Op.DELETE -> {
                    // Now and then the original of a copy still to be made, or one of two copies something is kept for.
                    val copied = asks.randomOrNull(r)?.items.orEmpty().filter { it in all }.map { FileClipboard.Item(it, all.getValue(it).dir) }
                    val twice = twins().randomOrNull(r)?.let { FileClipboard.Item(it, false) }
                    (if (r.nextBoolean()) copied.ifEmpty { listOfNotNull(twice) } else emptyList()).ifEmpty { choose(r, all) }.takeIf { it.isNotEmpty() }?.let { delete(step, it, all) }
                }
                Op.MKDIR -> folder(r, all).let { dir -> runCatching { FileSpaces.of(dir).mkdir(Transfer.child(dir, FOLDERS.random(r))) } }
                Op.PACK -> pack(step, r, all)
                Op.CONVERT -> convert(step, r, all)
                Op.EMBED -> embed(step, r, all)
                Op.MARK -> {
                    choose(r, all) { path, thing -> thing.dir || readable(path, thing) }.forEach { mark(it, r, all) }
                    // A folder and a book too.
                    if (step.aims) for (dir in listOf(true, false)) choose(r, all) { path, thing -> thing.dir == dir && (dir || readable(path, thing)) }.firstOrNull()?.let { mark(it, r, all) }
                }
                Op.OTHER -> if (aims) other(r, asks.flatMap { it.items }.ifEmpty { twins().toList() })
                    else all.keys.filter { !isTop(it) && !side(it) }.let { paths -> other(r, paths + paths.map { Transfer.child(Transfer.parentOf(it), FILES.random(r)) }) }
                Op.LIST -> list()
                Op.OPEN -> choose(r, all, ::readable).firstOrNull()?.let { opened(it.path) }
                Op.CLOSE -> closeBooks()
                Op.CANCEL -> asks.randomOrNull(r)?.let { FileWork.cancel(it.id) }
                Op.RESTART -> restart()
            }
        }

        private fun queued(ask: Ask, start: () -> Unit) {
            asks += ask
            start()
            ask.id = FileWork.operations.value.last().id
            if (trace) println("  ASK $ask")
        }

        /** As [FileActions.paste] plans it, the question about names taken answered at random. */
        private fun paste(step: Step, r: Random, clip: FileClipboard.Clip, dir: String, all: TreeMap<String, Thing>) {
            if (clip.items.any { Transfer.isWithin(dir, it.path, ignoreCase = true) }) return
            val items = if (clip.move) clip.items.filter { Transfer.parentOf(it.path) != dir } else clip.items
            if (items.isEmpty()) return
            val space = FileSpaces.of(dir)
            val there = items.filter { FileSpaces.of(it.path).stat(it.path) != null }.associateWith { space.stat(Transfer.child(dir, it.name)) }
            if (there.isEmpty()) return FileClipboard.remove(clip.id)
            val names = space.list(dir).mapTo(HashSet()) { it.name.lowercase(Locale.ROOT) }
            val plans = ArrayList<FileJobs.Plan>()
            val clashes = ArrayList<FileClipboard.Item>()
            val claimed = HashSet<String>()
            for ((item, node) in there) {
                val first = claimed.add(item.name.lowercase(Locale.ROOT))
                when {
                    !first || node != null && Transfer.parentOf(item.path) == dir -> plans += FileJobs.Plan(item, "")
                    node == null -> plans += FileJobs.Plan(item, item.name)
                    else -> clashes += item
                }
            }
            val taken = (names + claimed).toHashSet()
            fun keepBoth(item: FileClipboard.Item) = Transfer.keepBothName(item.name, item.isDir) { it.lowercase(Locale.ROOT) in taken }.also { taken += it.lowercase(Locale.ROOT) }
            for (i in plans.indices) if (plans[i].name.isEmpty()) plans[i] = plans[i].copy(name = keepBoth(plans[i].item))
            val replaces = clashes.none { clash -> clashes.any { Transfer.isWithin(it.path, Transfer.child(dir, clash.name), ignoreCase = true) } }
            when (r.nextInt(5)) {
                0, 1, 2 -> clashes.mapTo(plans) { if (replaces) FileJobs.Plan(it, it.name, replace = true, over = there[it]) else FileJobs.Plan(it, keepBoth(it)) }
                3 -> clashes.mapTo(plans) { FileJobs.Plan(it, keepBoth(it)) }
                else -> if (plans.isEmpty()) return FileClipboard.remove(clip.id)
            }
            plans += (items - there.keys).map { FileJobs.Plan(it, it.name) }
            FileClipboard.remove(clip.id)
            val asked = FileWork.nextOrder()
            val jobs = jobs
            queued(Ask(step.op, step, plans.map { it.item.path }, all, dir, plans, move = clip.move)) {
                FileWork.start(if (clip.move) FileWork.Kind.MOVE else FileWork.Kind.COPY, plans[0].item.name, plans.size, dir, { jobs.giveBack(clip, plans.map { it.item }, asked) }) { p ->
                    jobs.transfer(clip, dir, plans, p)
                }
            }
        }

        private fun rename(step: Step, r: Random, item: FileClipboard.Item, all: TreeMap<String, Thing>) {
            val names = if (item.isDir) FOLDERS else FILES.filter { Formats.ext(it) == Formats.ext(item.name) }
            val otherCase = item.name.let { if (it.any(Char::isUpperCase)) it.lowercase(Locale.ROOT) else it.uppercase(Locale.ROOT) }
            val name = if (r.nextInt(4) == 0) otherCase else names.randomOrNull(r) ?: return
            if (name == item.name || !world.caseless && name.equals(item.name, ignoreCase = true)) return
            val jobs = jobs
            val chosen = jobs.look(listOf(item.path))
            queued(Ask(step.op, step, listOf(item.path), all, Transfer.parentOf(item.path), name = name)) { FileWork.start(FileWork.Kind.RENAME, item.name) { jobs.rename(item.path, name, chosen) } }
        }

        private fun delete(step: Step, items: List<FileClipboard.Item>, all: TreeMap<String, Thing>) {
            val jobs = jobs
            val chosen = jobs.look(items.map { it.path })
            val held = jobs.lookInside(items)
            val asked = FileJobs.WaitingDeletes.ask()
            val unrun = {
                FileJobs.WaitingDeletes.done(asked)
                0
            }
            queued(Ask(step.op, step, items.map { it.path }, all, before = asks.toList())) {
                FileWork.start(FileWork.Kind.DELETE, items[0].name, items.size, unrun = unrun) { p ->
                    try {
                        jobs.delete(items, chosen, p, asked, held)
                    } finally {
                        FileJobs.WaitingDeletes.done(asked)
                    }
                }
            }
        }

        /** The shares written back to, chosen by [r]. */
        private fun back(r: Random): Set<String> = if (r.nextInt(3) == 0) emptySet() else writable

        /** As [FileActions.pack] plans it, its questions answered at random. */
        private fun pack(step: Step, r: Random, all: TreeMap<String, Thing>) {
            val folders = choose(r, all) { path, thing -> thing.dir && PackFolders.of(world.fileAt(path)).why == null }.map { it.path }
            if (folders.isEmpty()) return
            val back = back(r)
            val too = r.nextBoolean()
            fun stays(path: String) = Remotes.idOf(path)?.let { it !in back } == true
            fun at(path: String, name: String): Node? = (if (stays(path)) OutputLocation.place(prefs).dir.path else Transfer.parentOf(path)).let { FileSpaces.of(it).stat(Transfer.child(it, name)) }
            val answer = r.nextInt(3)
            val plans = folders.mapNotNull { path ->
                val name = FlatNames.packed(Transfer.nameOf(path))
                val unusual = if (stays(path)) emptyList() else PackFolders.of(Remotes.file(path)).unusual.map { it.name }
                val over = at(path, name)
                fun plan(name: String, replaced: Node? = null) = FileJobs.PackPlan(path, name, replaced != null, replaced, unusual, too && unusual.isNotEmpty())
                when {
                    over == null -> plan(name)
                    answer == 0 && !over.isDirectory -> plan(name, over)
                    answer == 1 -> plan(Transfer.keepBothName(name, false) { at(path, it) != null })
                    else -> null
                }
            }
            if (plans.isEmpty()) return
            queued(Ask(step.op, step, plans.map { it.folder }, all, packs = plans, name = "back to $back")) { FileActions.startPack(jobs, plans, compacted = r.nextBoolean(), writeBack = back) }
        }

        private fun convert(step: Step, r: Random, all: TreeMap<String, Thing>) {
            val books = choose(r, all) { path, thing -> !thing.dir && Formats.ext(path) in Formats.ZIP + Formats.TAR }.map { it.path }
            if (books.isEmpty()) return
            val how = listOf(FileJobs.Rebuild.COMPACT, FileJobs.Rebuild.COMPATIBLE, FileJobs.Rebuild.REPACK).random(r)
            val back = back(r)
            val inPlace = r.nextBoolean()
            val skip = how == FileJobs.Rebuild.COMPACT && r.nextInt(3) == 0
            queued(Ask(step.op, step, books, all, inPlace = inPlace, name = "$how back to $back", skipHidden = skip)) { FileActions.startRebuild(jobs, books, how, inPlace, skip, writeBack = back) }
        }

        private fun embed(step: Step, r: Random, all: TreeMap<String, Thing>) {
            val books = choose(r, all) { path, thing -> !thing.dir && Formats.ext(path) in Formats.ZIP }.map { it.path }
            if (books.isEmpty()) return
            val fixed = books.filterTo(HashSet()) { WriteBack.whyAt(it) != null }
            val said = BookMetadata(BookMetadata.Direction(if (r.nextBoolean()) ReadingDirection.RTL else ReadingDirection.LTR, BookMetadata.From.BOOK))
            val jobs = jobs
            val chosen = jobs.look(books)
            queued(Ask(step.op, step, books, all, inPlace = true)) {
                FileWork.start(FileWork.Kind.EMBED, Transfer.nameOf(books[0]), books.size) { p -> jobs.embedInPlace(books, (books - fixed).associateWith { said }, chosen, p, fixed) }
            }
        }

        /** The user reads the book or image [item], or makes the folder a favorite. */
        private fun mark(item: FileClipboard.Item, r: Random, there: TreeMap<String, Thing>) {
            if (item.isDir) {
                if (!library.isFavoriteFolder(item.path)) library.toggleFavoriteFolder(item.path)
                folders[item.path] = true
                return
            }
            val thing = there.getValue(item.path)
            val all = pagesOf(thing)
            val file = Remotes.file(item.path)
            // As the reader does, opening it.
            (file as? RemoteFile)?.refresh()
            // A share sending books only whole has them fetched first.
            val ref = BookRef(BookIds.find(file) ?: return, item.path)
            val mark = marks[ref.id] ?: Mark()
            all.filterIndexed { i, page -> i !in library.hiddenPages(ref.id) && page !in mark.notes }.takeIf { it.size > 1 && r.nextInt(3) == 0 }?.random(r)?.let { page ->
                library.setHiddenPages(ref, library.hiddenPages(ref.id) + all.indexOf(page), all.size)
                mark.hidden += page
            }
            // Nothing is kept for one that shows no page.
            val shown = shownOf(ref.id, all).takeIf { it.isNotEmpty() } ?: return
            marks[ref.id] = mark
            val page = r.nextInt(shown.size)
            library.addHistory(HistoryItem(item.path, item.name, page, shown.size, 1_000L + next++, ref.id))
            // The bookmark it takes the place of may be of two books made one.
            mark.notes -= library.bookmarksFor(ref.id).filter { it.page == page }.flatMapTo(HashSet()) { it.note.lines() }
            library.addBookmark(Bookmark(item.path, item.name, page, shown[page], 1_000L + next++, ref.id))
            mark.notes += shown[page]
            if (r.nextBoolean()) {
                library.setFavorite(ref, true)
                mark.favorite = true
            }
            if (r.nextBoolean()) {
                library.setRead(ref, true)
                mark.read = true
            }
            seen[item.path] = thing.raw
            unheard.remove(item.path)
        }

        /** By book, its pages a bookmark of which would go where the book has one of another page: hidden ones, as theirs go to the next page shown. */
        private fun filledOf(): Map<BookId, Set<String>> = library.bookmarks().groupBy { it.id }.mapValues { (id, own) ->
            val all = pages[id].orEmpty()
            val hidden = library.hiddenPages(id)
            val last = shownOf(id, all).size - 1
            all.filterIndexedTo(HashSet()) { i, page ->
                val at = minOf((0 until i).count { it !in hidden }, last)
                own.any { it.page == at && page !in it.note.lines() }
            }
        }

        /** Those of book [id]'s [pages] that are not hidden. */
        private fun shownOf(id: BookId, pages: List<String>) = library.hiddenPages(id).let { hidden -> pages.filterIndexed { i, _ -> i !in hidden } }

        private fun pagesOf(thing: Thing) = thing.holds.orEmpty().filter { it[0] == 'p' }

        /** The app lists every folder, and finds the Book ID of every book there. */
        private fun list() {
            val all = world.scan()
            learn(all)
            unheard.clear()
            takenFor.clear()
            for ((path, thing) in all) {
                if (thing.dir || side(path) || !Formats.isOpenable(path) && !Formats.isImageName(path)) continue
                val id = BookIds.find(Remotes.file(path)) ?: continue
                library.seen(BookRef(id, path))
                seen[path] = thing.raw
            }
        }

        private fun learn(all: TreeMap<String, Thing>) {
            for (thing in all.values) {
                if (thing.holds == null) continue
                whole += thing.raw
                if (thing.id != null) pages[thing.id] = pagesOf(thing)
            }
        }

        /** The app ends, what waits in its queue with it, and starts again. */
        private fun restart() {
            asks.clear()
            blocks.clear()
            FileWork.reset()
            FileClipboard.clear()
            closeBooks()
            start()
            jobs.recover()
        }

        // ---------------------------------------------------------------- the work

        /** Works through what was asked for, checking all there is after each. */
        private fun work() {
            while (true) {
                // Those canceled as they waited.
                for (ask in asks.toList()) FileWork.operations.value.firstOrNull { it.id == ask.id }?.outcome?.let { ended(ask, it) }
                val running = FileWork.current ?: break
                val ask = asks.first { it.id == running.id }
                val before = world.scan()
                learn(before)
                context.durable = libraryNow()
                strange.clear()
                point = 0
                // What it leaves is found by the names it had.
                fired = misspelled(ask, before)
                val wasOpen = open.keys.toList()
                val hides = pages.mapValues { (id, all) -> library.hiddenPages(id).mapNotNullTo(HashSet(), all::getOrNull) }
                val filled = filledOf()
                lastSeen = library.seenAt()
                picked = FileClipboard.clips.value.flatMap { it.items }.mapTo(HashSet()) { it.path }
                val thread = Thread.currentThread()
                val handler = thread.uncaughtExceptionHandler
                thread.setUncaughtExceptionHandler { _, e -> if (e !is Stopped) e.printStackTrace() }
                ask.untold = if (fired) null else unsure(ask, before)
                world.untold = ask.untold
                if (odd) world.halfRead = ::halfRead
                under = ask
                try {
                    blocks.removeFirst().run()
                } finally {
                    under = null
                    world.untold = null
                    world.halfRead = null
                    thread.uncaughtExceptionHandler = handler
                }
                world.full = false
                // Moved to a share, one taken for a book has the app take the book for there.
                if (ask.move && Remotes.isRemote(ask.into!!) && takenFor.isNotEmpty()) for ((path, thing) in world.scan()) if (Transfer.isWithin(path, ask.into)) away += takenFor[thing.raw].orEmpty()
                val outcome = FileWork.operations.value.firstOrNull { it.id == ask.id }?.outcome
                val killed = stopped
                stopped = false
                if (killed) {
                    val taken = before.filterKeys { path -> (ask.items + overOf(ask, before)).any { Transfer.isWithin(path, it) } }.values.mapNotNull { it.id }
                    estranged += taken
                    away += taken
                    saved!!.restore()
                    saved = null
                    BookIds.close()
                    BookIds.init(context)
                    for (place in world.places) place.id?.let(Remotes::changed)
                    restart()
                } else {
                    ended(ask, outcome!!)
                }
                // A device's paths have the separators of shares.
                if (File.separatorChar != '/') FileClipboard.edit { items -> items.map { it.copy(path = if (Remotes.isRemote(it.path)) it.path.replace(File.separatorChar, '/') else it.path.replace('/', File.separatorChar)) } }
                if (trace) println("  ${if (killed) "KILLED" else outcome.toString()}")
                if (killed) wasKilled = true
                val came = if (killed) "stopped" else outcome!!.javaClass.simpleName + ((outcome as? FileWork.Outcome.Failed)?.error?.let { " " + ((it as? FileProblem)?.kind ?: (it as? ChangeRefused)?.why ?: (it as? RemoteException)?.reason ?: it.javaClass.simpleName) } ?: "") + if (outcome.missing.isEmpty()) "" else ", lacking an item"
                tally.merge("${ask.op}${if (fired) " crossed by ${ask.step.fault}" else ""}: $came", 1, Int::plus)
                val rules = { after: TreeMap<String, Thing> -> Rules(ask, strange.toList(), hides, filled, before, after, killed, outcome, wasOpen.filter { it in open }) }
                if (ask.step.once || heap.isNotEmpty()) {
                    // What it left stays for now, and the share is still gone.
                    if (heap.isEmpty()) first = before
                    heap += rules(world.scan())
                    if (!ask.step.once) putRight()
                    continue
                }
                settle()
                val after = world.scan()
                rules(after).check()
            }
        }

        /** Operations that followed each other at once, nothing put right between, and all there was before the [first]. */
        private val heap = ArrayList<Rules>()
        private var first = world.byPath<Thing>()

        /** Has all put right after those of [heap], and checks what must hold still. */
        private fun putRight() {
            if (heap.isEmpty()) return
            settle()
            val after = world.scan()
            val heaped = heap.toList()
            heap.clear()
            heaped.last().checkHeap(heaped, first, after)
            learn(after)
        }

        /** Whether the app was stopped since all was put right last. */
        private var wasKilled = false

        /** Whether [ask] names anything as it was before its name changed case. */
        private fun misspelled(ask: Ask, there: TreeMap<String, Thing>) = (ask.items + listOfNotNull(ask.into)).any { it in there && there.ceilingKey(it) != it }

        /** What the user chose [ask] to replace, of all there was [before]. */
        private fun overOf(ask: Ask, before: TreeMap<String, Thing>): List<String> = ask.plans.filter { it.replace }.map { Transfer.child(ask.into!!, it.name) } +
            ask.packs.filter { it.replace }.flatMap { plan -> listOf(Transfer.parentOf(plan.folder), OutputLocation.place(prefs).dir.path).map { Transfer.child(it, plan.name) }.filter { before[it]?.dir == false } }

        private fun ended(ask: Ask, outcome: FileWork.Outcome) {
            asks -= ask
            ask.outcome = outcome
            FileWork.acknowledge(ask.id)
        }

        /** The shares are there again, and the app lists every folder weeks later, as [ListActivity] does. */
        private fun settle() {
            world.lost.clear()
            hours += 48
            // As the next conversion does.
            jobs.recover()
            for (place in world.places) place.id?.let(Remotes::retry)
            val now = System.currentTimeMillis() + 40 * 24 * 3_600_000L
            val journal = ShareUpload.journalIn(context)
            for (place in world.places) visit(place.path, now, journal)
            // Work files stay while operations wait.
            if (FileWork.busy) return
            if (wasKilled) Compactor.clearLeft(context)
            wasKilled = false
        }

        private fun visit(path: String, now: Long, journal: UploadJournal) {
            val space = FileSpaces.of(path)
            val names = space.list(path).map { it.name }
            val id = Remotes.idOf(path)
            if (id != null) {
                ShareUpload.recover(journal, space, path, names, now)
                jobs.recoverOn(id)
            } else {
                // As the next conversion there does.
                Compactor.sweep(File(path), now)
            }
            if (names.any(Transfer::isSideName)) Transfer.sweep(space, path, names, now)
            for (node in space.list(path)) {
                val at = Transfer.child(path, node.name)
                if (node.isDirectory) visit(at, now, journal)
                else if (Formats.isOpenable(node.name) || Formats.isImageName(node.name)) BookIds.known(Remotes.file(at))?.let { library.seen(BookRef(it, at)) }
            }
        }

        // ---------------------------------------------------------------- the rules

        /** What must hold once [ask] ended with [outcome], or was [killed] with the app: there was [before], and is [after]; the reader has had [stillOpen] open all along, it [hides] these pages of books, and those [filled] have no place for a bookmark more ([filledOf]). */
        private inner class Rules(
            private val ask: Ask,
            private val strange: List<Strange>,
            private val hides: Map<BookId, Set<String>>,
            private val filled: Map<BookId, Set<String>>,
            private val before: TreeMap<String, Thing>,
            private val after: TreeMap<String, Thing>,
            private val killed: Boolean,
            private val outcome: FileWork.Outcome?,
            private val stillOpen: List<String>
        ) {
            private val changed = strange.isNotEmpty() || misspelled(ask, before)

            /** True when all that happened is what the app did, to its end. */
            private val plain = !killed && !changed

            /** [plain], and the app heard how it ended, new books going where they are looked for. */
            private val heard = plain && ask.step.fault != Fault.LOSE && outcome?.rebuilt?.onDevice?.fellBack != true
            private val transfers = ask.plans.isNotEmpty()
            private val converts = ask.op == Op.CONVERT || ask.op == Op.EMBED
            private val out = OutputLocation.place(prefs).dir.path

            /** What the user chose to replace. */
            private val over: List<String> = overOf(ask, before)

            /** Files that came, or came to hold something else. */
            private val new = world.byPath<Thing>().also { all -> for ((path, thing) in after) if (!thing.dir && before[path]?.raw != thing.raw) all[path] = thing }

            /** Items done, and what they are now, by their paths before. */
            private val placed = world.byPath<String>()

            private fun broken(rule: String, what: String): Nothing = throw Broken("${ask.op}: $rule", "$what\n  ${told()}")

            private fun told() = "asked: $ask\n  came to: ${if (killed) "the app stopped" else outcome}\n  others: ${strange.map { "${it.path} ${it.gone} -> ${it.new}" }}${shown()}"

            /** What was asked about, and all that is not as before. */
            private fun shown() = (before.keys + after.keys).distinct().filter { path -> before[path]?.raw != after[path]?.raw || (ask.items + over).any { within(path, it) } }
                .joinToString("") { "\n    ${it.removePrefix(world.base.path)}: ${before[it] ?: "nothing"} -> ${after[it] ?: "nothing"}" }

            private fun within(path: String, top: String) = Transfer.isWithin(path, top, ignoreCase = world.caseless)

            private fun tree(all: TreeMap<String, Thing>, top: String): Map<String, String> =
                world.byPath<String>().also { out -> for ((path, thing) in all) if (within(path, top)) out[path.substring(top.length).replace('\\', '/')] = thing.raw }

            private fun isIn(path: String, dir: String) = Transfer.parentOf(path).equals(dir, ignoreCase = world.caseless)

            private fun held(all: TreeMap<String, Thing>, tops: List<String>): Set<String> = all.entries.filter { (path, _) -> tops.any { within(path, it) } }.flatMapTo(HashSet()) { it.value.holds.orEmpty() }

            /** [path] as its share, or the device, is asked for it. */
            private fun relative(path: String) = if (Remotes.isRemote(path)) Remotes.relOf(path) else path

            private fun isStrange(path: String) = strange.any { within(path, it.path) || within(it.path, path) }

            /** [path], at or below [item], as it is called with that at [now]. */
            private fun moved(path: String, item: String, now: String) = now + path.substring(item.length).let { if (Remotes.isRemote(now)) it.replace('\\', '/') else it.replace('/', File.separatorChar) }

            /** Has what is kept for what went between the device and a share found by the paths a device has: there, both separate names alike. */
            private fun respell() {
                if (File.separatorChar == '/' || !ask.move) return
                for (item in ask.items) if (Remotes.isRemote(item) != Remotes.isRemote(ask.into!!)) for (path in after.keys.sortedByDescending { it.length }) {
                    val top = after.keys.firstOrNull { Transfer.parentOf(it) == ask.into && path != it && Transfer.isWithin(path, it) } ?: continue
                    val told = top + path.substring(top.length).let { if (Remotes.isRemote(path)) it.replace('/', '\\') else it.replace('\\', '/') }
                    if (after.getValue(path).dir) {
                        if (library.isFavoriteFolder(told)) library.toggleFavoriteFolder(told).also { if (!library.isFavoriteFolder(path)) library.toggleFavoriteFolder(path) }
                    } else if (before[path] == null || BookIds.last(told) != null) {
                        // Found there by its own path too, that tells more of it.
                        if (BookIds.last(path) != null) BookIds.removed(told)
                        library.replacePath(told, path)
                    }
                }
            }

            fun check() {
                respell()
                nothingLeftOver()
                nothingHalfMade()
                learn(after)
                nothingLost()
                nothingElseTouched()
                for (path in stillOpen) if (!isStrange(path) && before.ceilingKey(path) == path && after[path]?.raw != before[path]?.raw) broken("open book taken", path)
                when {
                    transfers -> itemsMoved()
                    ask.op == Op.DELETE -> itemsDeleted()
                    ask.op == Op.RENAME -> itemRenamed()
                    else -> booksMade()
                }
                explained()
                // What waits to be pasted is where it went, picked by the name it has.
                if (heard) FileClipboard.clips.value.flatMap { it.items }.firstOrNull { it.path !in after && before.ceilingKey(it.path) == it.path && (it.path in picked || it.path in placed.values) && it.path in before && !touched.any { top -> within(it.path, top) && top !in placed } }
                    ?.let { broken("pick of what went", it.path) }
                follow()
                dataKept()
            }

            private fun nothingLeftOver() {
                after.keys.firstOrNull { side(it) }?.let { broken("side file left", it) }
                leftInOwn()?.let { (where, what) -> broken("$where left", what) }
            }

            private fun nothingHalfMade() {
                for ((path, thing) in new) {
                    if (thing.raw in whole || thing.raw in halves || before[path]?.let { !it.dir && it.holds == null } == true || strange.any { within(path, it.path) }) continue
                    // Made of what was half made before.
                    if (!transfers && before.any { (at, was) -> was.raw in halves && ask.items.any { within(at, it) } }) continue
                    val holds = thing.holds ?: broken("half made", path)
                    val told = when {
                        ask.op == Op.PACK -> holds.isNotEmpty() && ask.items.any { item -> (held(before, listOf(item)) + strange.filter { within(it.path, item) }.flatMap { it.new }).containsAll(holds) }
                        else -> converts && (ask.items.mapNotNull { before[it] }.flatMap { listOf(it.holds.orEmpty(), it.holds.orEmpty() - hiddenIn(it)) } + strange.map { it.new }).any { it.toSet() == holds.toSet() }
                    }
                    if (!told) broken("strange file", "$path $thing")
                }
            }

            /** The files of before that were neither whole nor known, by their bytes. */
            val halves: Set<String> = before.values.filter { !it.dir && it.holds == null }.mapTo(HashSet()) { it.raw }

            private fun nothingLost() {
                val had = before.values.flatMapTo(HashSet()) { it.holds.orEmpty() }
                strange.forEach { had += it.new }
                val lost = had - after.values.flatMapTo(HashSet()) { it.holds.orEmpty() }
                (lost - mayGo()).takeIf { it.isNotEmpty() }?.let { broken("lost", it.toString()) }
            }

            /** The pages of [book] the user hid, where they are left out. */
            private fun hiddenIn(book: Thing): Set<String> = if (ask.skipHidden) hides[book.id].orEmpty() else emptySet()

            /** What of it may be gone: what other programs took, what was replaced or deleted as asked, and what is not packed or left out. */
            private fun mayGo(): Set<String> {
                val may = strange.flatMapTo(HashSet()) { it.gone }
                // Replaced, not what came in its place since; nothing tells of that between the last look and the step itself.
                may += held(before, over)
                strange.filter { s -> touched.any { within(s.path, it) } && s.at.removePrefix("did ").substringBefore(' ') in setOf("stat", "rename", "remove") && s.at.contains(relative(s.path)) }.forEach { may += it.new }
                if (ask.op == Op.DELETE) {
                    may += held(before, ask.items)
                    strange.filter { s -> ask.items.any { within(s.path, it) } }.forEach { may += it.new }
                }
                ask.items.forEach { item -> before[item]?.let { may += hiddenIn(it) } }
                // Written over in the very moment it is written: both wrote to it.
                if (ask.op == Op.EMBED) strange.filter { it.at.substringAfter("did embed ") in setOf("RENAMED", "PART_WRITTEN", "WRITTEN") }.forEach { may += it.new + held(before, listOf(it.path)) }
                for (plan in ask.packs) if (!plan.unusualToo) for (file in plan.unusual.map { Transfer.child(plan.folder, it) }) {
                    may += held(before, listOf(file))
                    strange.filter { it.path == file }.forEach { may += it.new }
                }
                return may
            }

            /** What it may have taken away or written over. */
            private val touched: List<String> = over + if (transfers && !ask.move || ask.op == Op.CONVERT && !ask.inPlace) emptyList() else ask.items

            /** Checks what holds after all of [heaped], this the last of them: there was [first] before them, and is [now]. */
            fun checkHeap(heaped: List<Rules>, first: TreeMap<String, Thing>, now: TreeMap<String, Thing>) {
                fun fail(rule: String, what: String): Nothing = throw Broken("AT ONCE: $rule", "$what\n  " + heaped.joinToString("\n  ") { it.told() })
                now.keys.firstOrNull { side(it) }?.let { fail("side file left", it) }
                leftInOwn()?.let { (where, what) -> fail("$where left", what) }
                now.entries.firstOrNull { (path, thing) -> thing.holds == null && first[path]?.raw != thing.raw && heaped.none { h -> thing.raw in h.halves || h.strange.any { within(path, it.path) } } }?.let { fail("half made", it.key) }
                val had = first.values.flatMapTo(HashSet()) { it.holds.orEmpty() }
                val may = HashSet<String>()
                for (h in heaped) {
                    h.strange.forEach { had += it.new }
                    may += h.mayGo()
                }
                (had - now.values.flatMapTo(HashSet()) { it.holds.orEmpty() } - may).takeIf { it.isNotEmpty() }?.let { fail("lost", it.toString()) }
                val left = first.filter { (path, _) -> heaped.none { h -> h.touched.any { within(path, it) } || h.isStrange(path) } }
                for ((path, was) in left) if (now[path]?.raw != was.raw) fail("another file touched", "$path was $was, is ${now[path]}")
                // What is kept is known only for the books none of them was about.
                for ((id, mark) in marks.toMap()) {
                    if (left.none { (path, was) -> was.id == id && seen[path] == was.raw } || heaped.any { h -> h.ask.items.any { item -> h.before.any { (path, thing) -> thing.id == id && within(path, item) } } }) marks -= id
                    else lacking(id, mark).takeIf { it.isNotEmpty() }?.let { fail("data lost", "$it of $id") }
                }
                val favorites = library.favoriteFolders()
                folders.keys.filter { it !in favorites || now[it]?.dir != true }.forEach { dir -> if (dir in left) fail("favorite folder lost", dir) else folders.remove(dir) }
                for (path in seen.keys.toList()) if (now[path]?.raw != seen[path]) seen.remove(path)
            }

            private fun nothingElseTouched() {
                for ((path, was) in before) {
                    if (touched.any { within(path, it) } || isStrange(path)) continue
                    if (after[path]?.raw != was.raw) broken("another file touched", "$path was $was, is ${after[path]}")
                }
            }

            private fun itemsMoved() {
                val into = ask.into!!
                val tops = after.keys.filter { isIn(it, into) }
                val trees = ask.items.associateWith { tree(before, it) }
                // A copy goes without what its share does not tell of; one that replaces something is refused.
                val untold = ask.untold
                val lacking = untold?.let { ask.plans.firstOrNull { plan -> !ask.move && !plan.replace && within(it, plan.item.path) } }?.item?.path
                val copies = trees.mapValues { (item, all) ->
                    if (item != lacking) all else untold.substring(item.length).replace('\\', '/').let { gone -> all.filterKeys { it != gone && !it.startsWith("$gone/") } }
                }
                val same = ask.plans.count { it.replace && tree(before, Transfer.child(into, it.name)) == trees[it.item.path] }
                for (top in tops) {
                    val now = tree(after, top)
                    if (now == tree(before, top) || isStrange(top)) continue
                    val from = copies.entries.filter { it.value == now && it.key !in placed }.minWithOrNull(compareBy({ from -> ask.plans.none { it.item.path == from.key && it.name.equals(Transfer.nameOf(top), ignoreCase = true) } }, { (it.key !in after) != ask.move }))
                    if (from != null) placed[from.key] = top
                    else if (copies.values.none { it == now } && plain && !(ask.move && ask.items.any { within(it, top) })) broken("not whole", "$top $now")
                }
                for (item in ask.items) {
                    if (item !in before || isStrange(item)) continue
                    if (item in placed) {
                        if (heard && ask.move && item in after && !outcome!!.sourceLeft && outcome.changed.isEmpty()) broken("original left, not told", item)
                        continue
                    }
                    val now = tree(after, item)
                    if (now == trees[item] || strange.any { within(it.path, into) }) continue
                    if (!ask.move || plain && same == 0) broken("not done, yet changed", item)
                    // Its files are each where they were or where they went.
                    val there = tops.map { tree(after, it) }
                    val gone = trees.getValue(item).filter { (rel, raw) -> raw != FOLDER && now[rel] != raw && there.none { it[rel] == raw } }
                    if (gone.isNotEmpty()) broken("moved in part", "$item lacks $gone")
                }
                for (path in over) if (path in before && path !in after && !isStrange(path)) broken("neither old nor new", path)
                if (!heard) return
                if (done() !in placed.size..placed.size + same) broken("told wrong", "${done()} done, ${placed.size} there")
                if (outcome!!.missing != listOfNotNull(untold?.takeIf { lacking != null && lacking in placed }?.let(Transfer::nameOf))) broken("missing told wrong", "${outcome.missing} without $untold")
                val refused = ((outcome as? FileWork.Outcome.Failed)?.error as? FileProblem)?.kind == FileProblem.Kind.NOT_READ
                if (refused && lacking != null && lacking !in placed && copies.getValue(lacking).values.any { it != FOLDER }) broken("refused for one item", "$lacking for $untold")
                if (ask.move && same == 0 && outcome !is FileWork.Outcome.Done) {
                    val back = FileClipboard.clips.value.filter { it.move }.flatMap { c -> c.items.map { it.path } }
                    ask.items.filter { it in before && it in after && it !in placed && it !in back }.takeIf { it.isNotEmpty() }?.let { broken("not given back", it.toString()) }
                }
                if (ask.move) goneTold()
            }

            private fun done() = when (outcome!!) {
                is FileWork.Outcome.Done -> outcome.count
                is FileWork.Outcome.Canceled -> outcome.done
                is FileWork.Outcome.Failed -> outcome.done
            }

            /** What was told to be gone is, and all of it was told. */
            private fun goneTold() {
                val gone = ask.items.filter { it in before && it !in after }.toSet()
                val told = outcome!!.gone.toSet()
                if (told.any { it !in ask.items || it in after && it !in placed.values } || (gone - told).isNotEmpty()) broken("gone told wrong", "told $told, gone $gone")
            }

            private fun itemsDeleted() {
                if (killed) return
                if (heard) goneTold()
                // One file goes or stays; a folder may lose some of it where its storage fails.
                val whole = ask.step.fault in setOf(Fault.NONE, Fault.CANCEL, Fault.OPEN)
                for (item in ask.items) {
                    val was = before[item] ?: continue
                    if (isStrange(item)) continue
                    if (item in after) {
                        if ((!was.dir || whole) && tree(after, item) != tree(before, item)) broken("not deleted, yet changed", item)
                        continue
                    }
                    val then = ask.then[item]
                    if (then != null && !then.dir && then.raw != was.raw) broken("deleted though changed", item)
                    for (earlier in ask.before) {
                        val how = earlier.outcome ?: continue
                        val none = how is FileWork.Outcome.Canceled && how.done == 0 || how is FileWork.Outcome.Failed && how.done == 0
                        if (none && item in earlier.items && !earlier.inPlace && earlier.op != Op.DELETE && earlier.op != Op.RENAME) broken("deleted though not copied", "$item after $earlier: $how")
                        if (how.missing.isNotEmpty() && earlier.untold?.let { within(it, item) } == true) broken("deleted though copied in part", "$item after $earlier: $how")
                    }
                }
            }

            private fun itemRenamed() {
                val item = ask.items[0]
                val to = Transfer.child(ask.into!!, ask.name)
                val was = tree(before, item)
                if (item !in before || changed || before.ceilingKey(to) == to) return
                val renamed = after.ceilingKey(to) == to && tree(after, to) == was && (item !in after || to.equals(item, ignoreCase = true)) && after.keys.none { it == item }
                if (renamed) placed[item] = to else if (tree(after, item) != was) broken("neither old nor new", item)
                if (heard && renamed != (outcome is FileWork.Outcome.Done)) broken("told wrong", "renamed: $renamed")
            }

            /** Finds the new books of the books and folders they were made of, each beside or in place of its own, or in the Output location. */
            private fun booksMade() {
                // Where others only took a file away, the one there now is the app's.
                fun freed(path: String) = strange.any { path.equals(it.path, ignoreCase = world.caseless) && it.gone.isNotEmpty() } && strange.none { within(path, it.path) && it.new.isNotEmpty() }
                val left = new.keys.filterTo(ArrayList()) { !isStrange(it) || freed(it) }
                // Those changed first: one left as it was may hold the same.
                for (item in ask.items.sortedBy { after[it]?.raw == before[it]?.raw }) {
                    val was = before[item] ?: continue
                    val holds = if (was.dir) held(before, listOf(item)) else was.holds.orEmpty().toSet()
                    val stem = if (was.dir) Transfer.nameOf(item) else FlatNames.stem(Transfer.nameOf(item))
                    val mine = left.filter { path ->
                        (path !in ask.items || path !in before || freed(path) || path.equals(item, ignoreCase = world.caseless)) && (if (ask.op == Op.EMBED) path.equals(item, ignoreCase = world.caseless) else isIn(path, Transfer.parentOf(item)) || isIn(path, out) && Remotes.isRemote(item)) && Transfer.nameOf(path).startsWith(stem, ignoreCase = true) && new.getValue(path).holds.orEmpty().let { it.isNotEmpty() && holds.containsAll(it) }
                    }
                    val at = mine.firstOrNull { it.equals(item, ignoreCase = true) } ?: mine.minWithOrNull(compareBy({ isIn(it, out) }, { it.length }))
                    if (at != null) {
                        if (was.dir && ask.untold?.let { within(it, item) } == true) broken("packed without all", "$item without ${ask.untold}")
                        left -= at
                        placed[item] = at
                    } else if (!was.dir && was.holds != null && !isStrange(item) && after[item]?.raw != was.raw) {
                        broken("neither old nor new", item)
                    }
                }
                for (path in over) if (path in before && path !in after && !isStrange(path)) broken("neither old nor new", path)
                if (!heard) return
                val rebuilt = outcome!!.rebuilt
                val made = placed.size - (rebuilt?.onDevice?.instead ?: 0) + if (outcome is FileWork.Outcome.Failed) rebuilt?.unchanged ?: 0 else 0
                // Made just as the one before, a new file is not told from the old.
                val alike = if (ask.op == Op.PACK || ask.op == Op.EMBED) ask.items.count { it !in placed } else 0
                if (done() !in made..made + alike) broken("told wrong", "${done()} done, $placed there")
            }

            /** One that nothing crossed fails only for a reason the user can see. */
            private fun explained() {
                val e = (outcome as? FileWork.Outcome.Failed ?: return).error
                if (ask.into != null && ask.into !in before) return
                if (ask.step.fault != Fault.NONE || strange.isNotEmpty() || e is ChangeRefused || e is FileWork.NameTaken) return
                if (e is FileProblem && (e.kind in EXPLAINED || ask.untold != null && e.kind == FileProblem.Kind.NOT_READ && e.name == Transfer.nameOf(ask.untold!!))) return
                broken("fails for nothing", e.stackTraceToString().lines().take(12).joinToString("\n"))
            }

            // ------------------------------------------------------------ what is kept for books

            private fun there(id: BookId, all: TreeMap<String, Thing>) = all.entries.filter { it.value.id == id }.map { it.key }

            /** Has what is known to be kept follow the books, as the app must have. */
            private fun follow() {
                val renames = transfers || ask.op == Op.RENAME
                // What was kept for a folder replaced goes with it.
                for (top in over) folders.keys.filter { within(it, top) }.forEach { folders.remove(it) }
                if (renames) for ((item, now) in placed) {
                    // Of a folder moved whole the app knows as it starts again.
                    val heard = !killed || before.getValue(item).dir && item !in after
                    for ((path, raw) in seen.toList()) if (within(path, item) && before[path]?.raw == raw) moved(path, item, now).let { new ->
                        seen[new] = raw
                        if (!heard || ask.move && path in unheard) unheard[new] = true
                    }
                    // A folder whose files all went has gone, though it could not be deleted.
                    if (!ask.move && ask.op != Op.RENAME || !now.equals(item, ignoreCase = true) && tree(after, item).values.any { it != FOLDER }) continue
                    for (dir in folders.keys.filter { within(it, item) }) {
                        folders.remove(dir)
                        folders[moved(dir, item, now)] = true
                    }
                } else {
                    for (item in ask.items) {
                        // What others then put in its place is not known to be handed anything.
                        if (isStrange(item)) before.filter { (path, _) -> within(path, item) }.values.forEach { marks.remove(it.id) }
                        val now = placed[item] ?: continue
                        val was = before.getValue(item)
                        val book = after.getValue(now)
                        val id = book.id ?: continue
                        seen[now] = book.raw
                        // Put on the device for want of its share, it leaves the data where it was.
                        if ((outcome?.rebuilt?.onDevice?.instead ?: 0) > 0 && Remotes.isRemote(item) && !Remotes.isRemote(now)) continue
                        if (was.dir && killed && item in after) {
                            // Handed over or not yet: both are there.
                            for (image in before.filter { (path, _) -> isIn(path, item) }.values) {
                                val mark = marks.remove(image.id) ?: continue
                                val notes = listOf(image.id!!, id).flatMap { library.bookmarksFor(it) }.flatMapTo(HashSet()) { it.note.lines() }
                                if (!notes.containsAll(mark.notes)) broken("data lost", "bookmarks of ${image.id}, ${mark.notes}")
                            }
                            folders.remove(item)
                        } else if (was.dir) {
                            val images = before.entries.filter { Transfer.parentOf(it.key) == item && Formats.isImageName(it.key) }.mapNotNull { (_, image) ->
                                // All of it is the book's now, though the folder could not go.
                                if (item in after && there(image.id!!, after).none { !within(it, item) && it in seen }) marks.remove(image.id) else marks[image.id]
                            }
                            if (images.isEmpty() && item !in folders) continue
                            val mark = marks.getOrPut(id) { Mark() }
                            // Of a folder that is to stay, which keeps its bookmarks, the book takes none where it has its own.
                            val own = if (Remotes.isRemote(item) && !Remotes.isRemote(now)) filled[id].orEmpty() else emptySet()
                            for (image in images) mark.join(Mark((image.notes - own).toHashSet(), image.favorite))
                            if (folders.remove(item) != null) mark.favorite = true
                        } else if (was.id != id) {
                            // Its data goes with the new file, also from a book that stays.
                            marks.remove(was.id)?.let { mark ->
                                if (ask.skipHidden) mark.hidden.clear()
                                val kept = marks.getOrPut(id) { Mark() }
                                // Where both would leave no page, those hidden in the one made anew stay hidden alone.
                                if (pagesOf(book).toSet().let { all -> all.isNotEmpty() && (hides[was.id].orEmpty() + hides[id].orEmpty()).containsAll(all) }) kept.hidden.clear()
                                kept.join(mark)
                            }
                        }
                    }
                }
                // Where the app stopped before a folder that replaced another was deleted, nothing tells which of the two is there.
                fun either(dir: String) = killed && ask.plans.any { it.replace && it.item.path in after && within(dir, placed[it.item.path] ?: return@any false) }
                folders.keys.filter { after[it]?.dir != true || isStrange(it) || either(it) }.forEach { folders.remove(it) }
                for (path in seen.keys.toList()) if (after[path]?.raw != seen[path]) seen.remove(path)
            }

            /** What of [mark] the library no longer has for book [id]. */
            private fun lacking(id: BookId, mark: Mark): List<String> {
                val notes = library.bookmarksFor(id).flatMapTo(HashSet()) { it.note.lines() }
                val hidden = library.hiddenPages(id).mapNotNull { pages[id]?.getOrNull(it) }
                return listOfNotNull(
                    // The lists leave out a book seen nowhere.
                    "place".takeIf { library.pathOf(id) == null },
                    "hidden pages".takeIf { id in pages && !hidden.containsAll(mark.hidden) },
                    "history".takeIf { library.historyFor(id) == null && mark.notes.isNotEmpty() },
                    "bookmarks".takeIf { !notes.containsAll(mark.notes) },
                    "favorite".takeIf { mark.favorite && !library.isFavorite(id) },
                    "read mark".takeIf { mark.read && !library.isRead(id) }
                )
            }

            private fun dataKept() {
                for ((id, mark) in marks.toMap()) {
                    val at = there(id, after)
                    // Another copy went, or the place it left as the app stopped.
                    val parted = at.size < there(id, before).size || touched.any { within(lastSeen[id]?.path ?: return@any false, it) }
                    if (at.none { it in seen && !(parted && it in unheard) }) {
                        val deleted = at.isEmpty() && there(id, before).let { was -> was.isNotEmpty() && was.all { path -> ask.items.any { Transfer.isWithin(path, it) } } } && plain && ask.op == Op.DELETE && ask.step.fault == Fault.NONE
                        // One seen last at a copy others changed is looked for there still.
                        if (deleted && id !in away && ask.items.any { Transfer.isWithin(lastSeen[id]?.path ?: return@any false, it) } && library.historyFor(id) != null) broken("history of a deleted book", "$id ${there(id, before)}")
                        marks -= id
                        continue
                    }
                    val lacks = lacking(id, mark)
                    if (lacks.isNotEmpty()) broken("data lost", "$lacks of $id at $at, ${mark.notes}")
                    val path = library.pathOf(id)
                    if (plain && before[path]?.id == id && at.none { it.equals(path, ignoreCase = world.caseless) }) broken("kept where it is not", "$id at $path, not $at")
                }
                val favorites = library.favoriteFolders()
                for (dir in folders.keys) if (favorites.none { it.equals(dir, ignoreCase = world.caseless) }) broken("favorite folder lost", dir)
                for (b in library.bookmarks()) {
                    // Hidden in one of two books made one, its bookmark went to the next page.
                    if (b.note.lines().any { it in marks[b.id]?.hidden.orEmpty() }) continue
                    val shown = shownOf(b.id, pages[b.id] ?: continue)
                    if (b.note.lines().any { it != shown.getOrNull(b.page) }) broken("bookmark on another page", "${b.path} page ${b.page} of $shown is noted ${b.note}")
                }
                if (plain) for (item in library.favoriteItems()) {
                    val there = after[item.path] ?: continue
                    if (item.id != null && there.id != item.id && item.id !in estranged) broken("favorite is another book", "${item.path} is ${there.id}, kept as ${item.id}")
                }
            }
        }
    }

    private companion object {
        const val LIBRARY = "library"

        /** A folder among files' hashes. */
        val FOLDER = FileWorld.FOLDER.raw

        /** The worlds of a full suite, and the steps of each. The aimed ones notice where data no longer follows a conversion or a folder's move the app stopped in, a changed item is deleted, another book is taken for a copy, or one others replaced goes to a share; the odd ones where a copy is refused for one item, a move leaves one behind, or a file changed half read counts as copied. */
        val SEEDS = listOf(1L, 3L, 5L, 18L, 19L, 36L, 38L, 44L, 144L, 23400150L)
        const val STEPS = 30
        const val SHRINK_MS = 90_000L

        val FOLDERS = listOf("Series", "Loose", "Extras", "Old")
        val FILES = listOf("Book.cbz", "Loose.cbz", "Series.cbz", "Book (2).cbz", "Issue.zip", "Tape.cbt", "Book.cbt", "notes.txt", "Cover.jpg")

        val EXPLAINED = setOf(FileProblem.Kind.GONE, FileProblem.Kind.ALTERED, FileProblem.Kind.KEPT, FileProblem.Kind.NEEDLESS, FileProblem.Kind.HOLDS_SOURCE)
    }
}
