package minty.emanata.ui

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.asExecutor
import minty.emanata.ai.ChainKind
import minty.emanata.ai.AiPicks
import minty.emanata.compact.PackFolders
import minty.emanata.compact.PageWork
import minty.emanata.data.BookCaches
import minty.emanata.data.BookFactsCache
import minty.emanata.data.BookId
import minty.emanata.data.BookIds
import minty.emanata.data.BookRef
import minty.emanata.data.Bookmark
import minty.emanata.data.CopyMatch
import minty.emanata.data.DropChoice
import minty.emanata.data.DropDoes
import minty.emanata.data.FavoriteLabels
import minty.emanata.data.FolderLayout
import minty.emanata.data.FolderReads
import minty.emanata.data.HistoryItem
import minty.emanata.data.Library
import minty.emanata.data.LibraryData
import minty.emanata.data.LibrarySnapshot
import minty.emanata.data.Likeness
import minty.emanata.data.LikenessStore
import minty.emanata.data.MissingBooks
import minty.emanata.data.Prefs
import minty.emanata.data.Presence
import minty.emanata.data.PresenceCheck
import minty.emanata.data.ShareRemoval
import minty.emanata.data.SpreadOverrides
import minty.emanata.data.StorageRoot
import minty.emanata.files.FileClipboard
import minty.emanata.files.FileWork
import minty.emanata.files.Transfer
import minty.emanata.meta.EmbeddedSeed
import minty.emanata.net.AesGcmBox
import minty.emanata.net.FakeRemoteFs
import minty.emanata.net.RemoteFile
import minty.emanata.net.Remotes
import minty.emanata.net.ShareStore
import minty.emanata.reader.Adjustments
import minty.emanata.reader.ComicInfo
import minty.emanata.reader.HiddenPages
import minty.emanata.reader.PageSource
import minty.emanata.reader.PageSources
import minty.emanata.testing.FakeImages
import minty.emanata.testing.FakeJxl
import minty.emanata.testing.PrefsDisk
import minty.emanata.util.AppDispatchers
import minty.emanata.util.Backup
import minty.emanata.util.Formats
import minty.emanata.util.NaturalOrder
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.TreeMap
import java.util.TreeSet
import java.util.concurrent.Executor
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random

/**
 * Made-up books read, marked, moved, copied, converted, forgotten, backed up and restored at random, by the
 * app and behind its back, with a share and storage that come and go, a full device and two threads writing
 * at once. After each step the library holds what a small model of it ([LibraryModel]) says, for each book and
 * folder, no more and no less. A failure prints its seed and its steps, cut down to those it takes.
 *
 * A full suite plays a few seeds, each picked as it noticed faults put in on purpose. Run longer with
 * `-Demanata.library.runs=500` (from `-Demanata.library.seed=1000`, each of
 * `-Demanata.library.steps=60`, told as it goes in the file `-Demanata.library.log` names, for at most
 * `-Demanata.library.minutes=11`); one again with `-Demanata.library.replay="7: SET:12 RENAME:4"`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
internal class RandomLibraryDataTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private enum class Op {
        SET, SETTING, TWO, DIE, READ, UNLIST, CLEAR_LIST, CLEAR_MISSING, CLEAR_ALL, CLEAR_STATS, CLEAR_CACHE, FORGET, ANSWER, RENAME, MOVE, COPY, DELETE, CONVERT, EMBED, PACK,
        OTHER, COPY_READ, LIST, OFFLINE, ACCESS, SHARE_REMOVED, SHARE_ADDED, EXPORT, RESTORE, INSTALL, FULL, RESTART
    }

    /** One step: what is done, on what and how being told by [n]. */
    private data class Step(val op: Op, val n: Int) {
        override fun toString() = "$op:$n"

        companion object {
            private val OPS = listOf(
                Op.SET to 26, Op.SETTING to 5, Op.TWO to 5, Op.DIE to 5, Op.READ to 14, Op.UNLIST to 3, Op.CLEAR_LIST to 1, Op.CLEAR_MISSING to 2, Op.CLEAR_ALL to 1, Op.CLEAR_STATS to 1, Op.CLEAR_CACHE to 1,
                Op.FORGET to 3, Op.ANSWER to 8, Op.RENAME to 5, Op.MOVE to 5, Op.COPY to 3, Op.DELETE to 3, Op.CONVERT to 4, Op.EMBED to 5, Op.PACK to 2, Op.COPY_READ to 6, Op.OTHER to 11, Op.LIST to 4,
                Op.OFFLINE to 2, Op.ACCESS to 2, Op.SHARE_REMOVED to 1, Op.SHARE_ADDED to 1, Op.EXPORT to 3, Op.RESTORE to 3, Op.INSTALL to 2, Op.FULL to 2, Op.RESTART to 2
            ).flatMap { (op, times) -> List(times) { op } }

            fun random(r: Random) = Step(OPS.random(r), r.nextInt(100_000))

            fun of(text: String) = Step(Op.valueOf(text.substringBefore(':')), text.substringAfter(':').toInt())
        }
    }

    /** A rule broken: [rule] alone tells one kind of failure from another. */
    private class Broken(val rule: String, what: String) : AssertionError("$rule: $what")

    /** As the app stopping: nothing after it runs. */
    private class Stopped : Error()

    private lateinit var app: Application
    private val box = ShareStore.defaultBox

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        ShareStore.defaultBox = AesGcmBox { SecretKeySpec(ByteArray(32) { it.toByte() }, "AES") }
        FileJobs.Looks.executor = Executor(Runnable::run)
    }

    @After
    fun tearDown() {
        ShareStore.defaultBox = box
        FileWork.reset()
        FileWork.dispatcher = AppDispatchers.io
        FileJobs.Looks.executor = AppDispatchers.io.asExecutor()
        FileClipboard.clear()
        Remotes.serve(emptyList()) { throw AssertionError("no shares") }
    }

    @Test
    fun theLibraryHoldsWhatTheUserSetAndNothingElse() {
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
        tally.clear()
        for (seed in seeds) {
            if (System.nanoTime() > until) break
            val steps = Random(seed).let { r -> List(count) { Step.random(r) } }
            val broken = broken(seed, steps)
            ran++
            if (broken == null || broken.rule in found) continue
            val least = shrunk(seed, steps, broken.rule)
            found[broken.rule] = "${broken(seed, least)?.message}\n  -Demanata.library.replay=\"$seed: ${least.joinToString(" ")}\""
            log?.appendText("FOUND ${found[broken.rule]}\n")
        }
        log?.appendText("$ran runs of $count steps from seed ${seeds.first()}: ${found.size} kinds of failures\n" + tally.entries.joinToString("") { "${it.value} ${it.key}\n" })
        if (found.isNotEmpty()) throw AssertionError(found.values.joinToString("\n\n", "\n"))
    }

    /** What the steps came to, how often. */
    private val tally = TreeMap<String, Int>()

    private fun given(name: String): String? = System.getProperty("emanata.library.$name")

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
        val until = System.nanoTime() + (given("shrink")?.toLong() ?: SHRINK_MS) * 1_000_000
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

    /** A file as found: book [id] of pages called [pages], with a ComicInfo.xml ([info]) or not. */
    private class Found(val id: BookId, val pages: List<String>, val info: Boolean)

    /** What "Embed metadata" put into a file. */
    private data class Embedded(val direction: String?, val cover: String?, val spreads: KeptBook.Spreads, val first: Boolean?)

    /** A change to the library: [app] makes it, [model] says what it comes to. It is about books [on]; [reads] tells it goes by what it read before, [whole] that it is one change. */
    private class Write(val what: String, val on: Set<BookId>, val reads: Boolean, val app: (Library) -> Unit, val whole: Boolean = true, val model: LibraryModel.() -> Unit)

    /** The question whether [to] takes over what is kept for the book of [row], shown and not answered yet. */
    private class Offer(val row: LikenessStore.Row, val to: BookRef, val likeness: Likeness, val pageCount: Int)

    /** A backup made while the library was as [model] has it and stored as [library], sealed with [password] if any, or [bare] of passwords. */
    private class Saved(val json: String, val model: LibraryModel, val password: String?, val bare: Boolean, val library: String, val alike: Set<LikenessStore.Row>)

    /** One made-up world and all that happens in it. */
    private inner class Play(seed: Long, private val trace: Boolean = false) : AutoCloseable {
        private val base = tmp.newFolder()
        private val device = File(base, "device")
        private val away = File(base, "device away")
        private val served = File(base, "share")
        private val disk = PrefsDisk(app)
        private lateinit var library: Library
        private lateinit var prefs: Prefs
        private lateinit var jobs: FileJobs
        private val blocks = ArrayDeque<Runnable>()
        private val connections = ArrayList<FakeRemoteFs>()
        private var next = 1
        private var hours = 0L
        private var passwords = 0

        private var offline = false

        /** Whether the app may see the files on the device. */
        private val access: Boolean get() = device.isDirectory

        /** What every file ever seen was, by its bytes. */
        private val known = HashMap<String, Found>()
        private val pages = HashMap<BookId, List<String>>()
        private val embedded = HashMap<BookId, Embedded>()

        private var model = LibraryModel { pages.getValue(it) }

        /** The library as it is on storage. */
        private var stored = model.copy()
        private val offers = ArrayList<Offer>()

        /** The images of the folders packed: the same ones make the same book again. */
        private val packed = HashSet<List<BookId>>()
        private val backups = ArrayList<Saved>()
        private var now = ""

        init {
            val r = Random(seed)
            val folders = listOf(File(device, "Shelf"), File(device, "Shelf/Old.cbz"), File(device, "Extras"), served, File(served, "Shelf"))
            (folders + File(device, "Loose")).forEach { it.mkdirs() }
            for (dir in folders) repeat(r.nextInt(1, 3)) { File(dir, NAMES.random(r)).let { if (!it.exists()) write(it, bookNamed(it.name, r)) } }
            for (i in 1..2) write(File(device, "Loose/$i.jpg"), page(next++))
            for (dir in listOf("handovers", "embed-journals")) File(app.filesDir, dir).deleteRecursively()
            FileWork.reset()
            FileWork.dispatcher = object : CoroutineDispatcher() {
                override fun dispatch(context: CoroutineContext, block: Runnable) {
                    blocks += block
                }
            }
            FileClipboard.clear()
            BookIds.close()
            BookIds.init(disk)
            clearDatabases()
            Remotes.serve({ ShareStore(disk).all() }) { FakeRemoteFs(served).also { fs -> fs.offline = offline; connections += fs } }
            Remotes.clock = { hours * 3_600_000L }
            start()
            put("s1")
            model.settings = prefs.exportAll()
            scan()
            stored = model.copy()
        }

        override fun close() {
            disk.heard = {}
            FileWork.reset()
            Remotes.serve(emptyList()) { throw AssertionError("no shares") }
            BookIds.close()
            check(base.deleteRecursively()) { "Still in use: ${base.walk().filter { it.isFile }.toList()}" }
        }

        private fun clearDatabases() {
            LikenessStore(disk).clear()
            BookIds.clear()
            BookFactsCache(disk).clear()
        }

        private fun start() {
            library = Library(disk)
            prefs = Prefs(disk)
            jobs = FileJobs(disk, library, prefs, jxl = { null }) { PageWork(FakeJxl(), FakeImages()) }
        }

        /** Adds a share, or gives the one there another password. */
        private fun put(id: String) {
            val share = FakeRemoteFs.share(id, "Share").copy(password = "secret ${++passwords}")
            ShareStore(disk).put(share)
            model.shares[id] = share.password
        }

        // ---------------------------------------------------------------- the made-up files

        /** Page [n]: a JPEG as far as its first bytes tell, that the fake transcode shrinks. */
        private fun page(n: Int): ByteArray =
            byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), (n shr 16).toByte(), (n shr 8).toByte(), n.toByte()) + ByteArray(1200 + n % 700) { (it % 40 + n).toByte() }

        /** A new book of the kind files named [name] are: those of one kind have as many pages, called alike but for some with a title. */
        private fun bookNamed(name: String, r: Random): ByteArray {
            val kind = name.first { it.isDigit() }.digitToInt()
            val letter = if (kind % 2 == 0 && r.nextInt(4) == 0) "x" else "p"
            return book(List(2 + kind) { "$letter${it + 1}" }, titled = kind % 2 == 0)
        }

        /** A book of new pages called [stems], its ComicInfo.xml giving a title when [titled]. */
        private fun book(stems: List<String>, titled: Boolean): ByteArray {
            val out = ByteArrayOutputStream()
            val info = "<?xml version=\"1.0\"?>\n<ComicInfo>\n  <Title>Sample ${stems.size}</Title>\n</ComicInfo>\n".toByteArray()
            val files = stems.map { "$it.jpg" to page(next++) } + if (titled) listOf("ComicInfo.xml" to info) else emptyList()
            ZipOutputStream(out).use { zip ->
                for ((path, data) in files) {
                    zip.putNextEntry(
                        ZipEntry(path).apply {
                            method = ZipEntry.STORED
                            size = data.size.toLong()
                            crc = CRC32().apply { update(data) }.value
                            time = 1_600_000_000_000L
                        }
                    )
                    zip.write(data)
                    zip.closeEntry()
                }
            }
            return out.toByteArray()
        }

        private fun write(file: File, bytes: ByteArray) {
            file.writeBytes(bytes)
            check(file.setLastModified(1_700_000_000_000L + next++ * 60_000L)) { "Not dated: $file" }
        }

        private fun real(path: String): File = if (Remotes.isRemote(path)) File(served, Remotes.relOf(path)) else File(path)

        /** True for a share the app can ask: there, and its password known. */
        private fun answers(share: String) = !offline && model.shares[share] != null

        /** The tops of the places that can be reached now. */
        private fun roots(): List<String> = listOfNotNull(device.path.takeIf { access }) + model.shares.keys.filter(::answers).map(Remotes::rootOf)

        /** Every file and folder that can be reached now, by path; null for a folder. */
        private fun scan(): TreeMap<String, Found?> {
            val out = TreeMap<String, Found?>()
            fun visit(path: String, file: File) {
                out[path] = if (file.isDirectory) null else foundAt(file)
                file.listFiles()?.sorted()?.forEach { visit(Transfer.child(path, it.name), it) }
            }
            for (root in roots()) visit(root, real(root))
            return out
        }

        private fun foundAt(file: File): Found {
            val bytes = file.readBytes()
            return known.getOrPut("${bytes.size} ${bytes.contentHashCode()} ${CRC32().apply { update(bytes) }.value}") {
                val names = if (Formats.isImageName(file.name)) listOf(file.name) else ZipFile(file).use { zip -> zip.entries().asSequence().map { it.name }.toList() }
                val stems = names.filter(Formats::isImageName).sortedWith(NaturalOrder).map { it.substringBeforeLast('.') }
                Found(BookIds.peek(file), stems, names.any(ComicInfo::isComicInfo)).also { pages.putIfAbsent(it.id, it.pages) }
            }
        }

        private fun books(all: Map<String, Found?>): List<Pair<String, Found>> = all.mapNotNull { (path, found) -> found?.let { path to it } }

        private fun archives(all: Map<String, Found?>) = books(all).filter { (path, _) -> !Formats.isImageName(path) }

        private fun isTop(path: String) = path == device.path || Remotes.isRemote(path) && Remotes.relOf(path).isEmpty()

        private fun inFolder(all: Map<String, Found?>, folder: String) = books(all).filter { (path, _) -> !isTop(path) && Transfer.parentOf(path) == folder }

        // ---------------------------------------------------------------- the steps

        fun run(steps: List<Step>) {
            for (step in steps) {
                now = step.toString()
                if (trace) println("STEP $step")
                hours++
                val placed = placed()
                take(step)
                check()
                if (step.op !in ELSEWHERE && model.shares.size < 2) (placed.intersect(model.withData()) - placed()).firstOrNull()?.let { throw Broken("place lost", "$it is not at ${library.pathOf(it)}\n  after $now") }
                if (!disk.full) stored = model.copy()
            }
        }

        private fun did(what: String) {
            now += " $what"
            if (trace) println("  $what")
            tally.merge(what.substringBefore(' '), 1, Int::plus)
        }

        private fun take(step: Step) {
            val r = Random(step.n)
            val all = scan()
            when (step.op) {
                Op.SET -> change(r, all)?.let { write ->
                    did("set ${write.what}")
                    write.app(library)
                    write.model(model)
                }
                Op.SETTING -> setting(r, all)
                Op.TWO -> two(r, all)
                Op.DIE -> if (!disk.full) die(r, all)
                Op.READ -> books(all).randomOrNull(r)?.let { (path, _) -> read(path, r) }
                Op.UNLIST -> unlist(r)
                Op.CLEAR_LIST -> clearList(r)
                Op.CLEAR_MISSING -> clearMissing(r)
                Op.CLEAR_ALL -> {
                    did("cleared all")
                    LibraryData.clear(disk, library)
                    model.clear()
                }
                Op.CLEAR_STATS -> {
                    library.clearStats()
                    model.booksRead = 0
                    model.seconds = 0
                    model.pagesSeen = 0
                    model.days.clear()
                }
                Op.CLEAR_CACHE -> BookCaches.clear(disk)
                Op.FORGET -> forget(r, all)
                Op.ANSWER -> answer(r, all)
                Op.RENAME, Op.MOVE, Op.COPY, Op.DELETE, Op.CONVERT, Op.EMBED, Op.PACK -> if (!disk.full) files(step.op, r, all)
                Op.OTHER -> other(r, all)
                Op.COPY_READ -> archives(all).filter { model.hasData(it.second.id) }.randomOrNull(r)?.let { (path, found) ->
                    val to = all.filterValues { it == null }.keys.map { Transfer.child(it, Transfer.nameOf(path)) }.filter { it !in all }.randomOrNull(r) ?: return
                    did("others encode $path to $to")
                    write(real(to), encoded(found, r))
                    scan()
                    read(to, r)
                }
                Op.LIST -> {
                    roots().forEach(::list)
                    (model.withData().intersect(books(all).mapTo(HashSet()) { it.second.id }) - placed()).firstOrNull()?.let { throw Broken("not found again", "$it is not at ${library.pathOf(it)}\n  after $now") }
                }
                Op.OFFLINE -> {
                    offline = !offline
                    did(if (offline) "share gone" else "share back")
                    connections.forEach { it.offline = offline }
                    model.shares.keys.forEach(Remotes::retry)
                }
                Op.ACCESS -> check(if (access) device.renameTo(away) else away.renameTo(device)) { "Still in use" }.also { did("access: $access") }
                Op.SHARE_REMOVED -> removeShare(r)
                Op.SHARE_ADDED -> if (!disk.full) put(model.shares.keys.singleOrNull() ?: "s${next++}")
                Op.EXPORT -> export(r)
                Op.RESTORE -> backups.randomOrNull(r)?.let { restore(it, r) }
                Op.INSTALL -> backups.lastOrNull()?.let { install(it, r) }
                Op.FULL -> {
                    disk.full = !disk.full
                    did("full: ${disk.full}")
                    // The next change of each stores all there is.
                    if (!disk.full) check(library.stored() && prefs.stored())
                }
                Op.RESTART -> restart()
            }
        }

        // ---------------------------------------------------------------- what the user sets

        /** A setting changed, some of them naming a folder. */
        private fun setting(r: Random, all: TreeMap<String, Found?>) {
            val folders = all.filterValues { it == null }.keys
            val before = model.settings
            when (r.nextInt(3)) {
                0 -> r.nextInt(1, 40).let { gap ->
                    prefs.pageSpacing = gap
                    model.settings = before + mapOf("pref_page_spacing" to gap)
                }
                1 -> folders.filter { !Remotes.isRemote(it) }.randomOrNull(r)?.let { folder ->
                    prefs.outputLocation = folder
                    model.settings = before + mapOf(Prefs.KEY_OUTPUT_LOCATION to folder)
                }
                else -> folders.filter { Remotes.isRemote(it) && !isTop(it) }.randomOrNull(r)?.let { folder ->
                    prefs.setLocationStart(Remotes.rootOf(Remotes.idOf(folder)!!), folder)
                    model.start(Remotes.rootOf(Remotes.idOf(folder)!!), folder)
                }
            }
            did("setting ${model.settings - before.keys}")
        }

        /** Two changes made at once by two windows, one going on only where the other is done or cannot. */
        private fun two(r: Random, all: TreeMap<String, Found?>) {
            val first = change(r, all) ?: return
            val second = (if (r.nextInt(3) == 0) sweep(r) else change(r, all)) ?: return
            if ((first.reads || second.reads) && first.on.any { it in second.on }) return
            did("two: ${first.what} and ${second.what}")
            val mine = Thread.currentThread()
            var thrown: Throwable? = null
            val other = Thread { second.app(Library(disk)) }
            other.setUncaughtExceptionHandler { _, e -> thrown = e }
            var left = r.nextInt(12)
            fun go() {
                disk.heard = {}
                other.start()
                while (other.isAlive && other.state != Thread.State.BLOCKED) Thread.onSpinWait()
            }
            disk.heard = { if (Thread.currentThread() === mine && left-- == 0) go() }
            first.app(library)
            if (other.state == Thread.State.NEW) go()
            other.join()
            thrown?.let { throw it }
            // Either may come first.
            val before = model
            model = before.copy().also(first.model).also(second.model)
            if (differs() != null) model = before.copy().also(second.model).also(first.model)
        }

        /** The app ends while it makes a change: that is made whole or not at all. */
        private fun die(r: Random, all: TreeMap<String, Found?>) {
            val write = (if (r.nextInt(3) == 0) sweep(r) else change(r, all))?.takeIf { it.whole } ?: return
            did("died in ${write.what}")
            val after = model.copy().also(write.model)
            var left = r.nextInt(1 shl r.nextInt(8))
            disk.heard = { if (left-- == 0) throw Stopped() }
            try {
                write.app(library)
            } catch (e: Stopped) {
                // Nothing after it runs.
            } finally {
                disk.heard = {}
            }
            restart()
            if (differs() != null) model = after
        }

        /** A change that may reach every book: a list or all data cleared, a book's data carried over or forgotten, or a listing noting where books are; null when there is nothing to. */
        private fun sweep(r: Random): Write? {
            val every = pages.keys.toSet()
            return when (r.nextInt(7)) {
                0 -> Write("history cleared", every, false, { it.clearHistory() }) { removeHistory(history.toList()) }
                1 -> Write("bookmarks cleared", every, false, { it.clearBookmarks() }) { books.values.forEach { it.marks.clear() } }
                2 -> Write("favorites cleared", every, false, { it.clearFavorites() }) { favorites.clear() }
                3 -> Write("all cleared", every, false, { LibraryData.clear(disk, it) }) { clear() }
                4 -> {
                    val id = pages.keys.randomOrNull(r) ?: return null
                    Write("$id forgotten", setOf(id), true, { LibraryData.forget(disk, it, setOf(id)) }) { forget(setOf(id)) }
                }
                5 -> {
                    val snap = LibrarySnapshot.load(library, prefs)
                    for ((path, found) in books(scan())) snap.withId(snap.entry(Remotes.file(path), false), found.id)
                    Write("listed", emptySet(), false, { it.seenAll(snap.sightings()) }) {}
                }
                else -> {
                    val offer = offers.removeLastOrNull()?.takeIf { scan()[it.to.path]?.id == it.to.id } ?: return null
                    Write("carried", setOf(offer.row.id, offer.to.id), true, { CopyMatch.carryOver(LikenessStore(disk), it, offer.row, offer.to, offer.likeness, offer.pageCount) }) { carried(offer) }
                }
            }
        }

        private fun LibraryModel.carried(offer: Offer) {
            val from = pages.getValue(offer.row.id)
            val to = pages.getValue(offer.to.id)
            carry(offer.row.id, offer.to.id) { page -> if (from == to) page else to[from.indexOf(page)] }
        }

        /** Something the user may set in the reader or the library, for a book or folder there; null when there is nothing to. */
        private fun change(r: Random, all: TreeMap<String, Found?>): Write? {
            val (path, found) = books(all).randomOrNull(r) ?: return null
            val id = found.id
            val ref = refOf(path)
            val folder = all.filterValues { it == null }.keys.random(r)
            val on = r.nextInt(3) > 0
            fun book(what: String, reads: Boolean, app: (Library) -> Unit, change: LibraryModel.(KeptBook) -> Unit) = Write("$what of $path", setOf(id), reads, app) { change(book(id)) }
            fun setting(name: String, value: Any?, reads: Boolean = false, app: (Library) -> Unit) = book("$name: $value", reads, app) { if (value == null) it.settings.remove(name) else it.settings[name] = value }
            fun folder(document: String, value: String?, app: (Library) -> Unit) = Write("$document of $folder: $value", emptySet(), false, app) { folder(document, folder, value) }
            val shown = model.shown(id)
            val spot = r.nextInt(shown.size)
            val page = shown[spot]
            fun at(page: String) = found.pages.indexOf(page)
            return when (r.nextInt(28)) {
                0, 1, 2 -> book("favorite: $on", false, { it.setFavorite(ref, on) }) { favorite(LibraryModel.token(id), on) }
                3 -> Write("favorite folder $folder", emptySet(), false, { it.toggleFavoriteFolder(folder) }) { favorite(folder, folder !in favorites) }
                4, 5 -> mark(listOf(path to found), if (Formats.isImageName(path)) Transfer.parentOf(path) else null, on, all)
                6 -> mark(inFolder(all, folder), folder, on, all)
                7, 8 -> book("dropped: $on", false, { it.setDropped(listOf(ref), on) }) { it.dropped = on }
                9, 10, 11 -> {
                    val note = "$page ${next++}"
                    book("bookmark $page", true, { it.addBookmark(Bookmark(path, File(path).name, spot, note, next.toLong(), id)) }) { it.marks[page] = setOf(note) }
                }
                12 -> book("no bookmark $page", true, { it.removeBookmark(id, spot) }) { it.marks.remove(page) }
                13, 14 -> {
                    if (shown.size == 1) return null
                    val hidden = model.books[id]?.hidden.orEmpty() + page
                    book("hide $page", true, { it.setHiddenPages(ref, hidden.mapTo(HashSet(), ::at), found.pages.size) }) {
                        it.hidden += page
                        it.settle(found.pages)
                    }
                }
                15 -> book("hide none", true, { it.setHiddenPages(ref, emptySet(), found.pages.size) }) { it.hidden.clear() }
                16 -> {
                    val cover = page.takeIf { on && at(it) > 0 }
                    setting(LibraryModel.COVER, cover) { it.setCoverPage(ref, cover?.let(::at)) }
                }
                17, 18 -> {
                    val was = model.books[id]?.settings?.get(SPREADS) as KeptBook.Spreads? ?: KeptBook.Spreads(emptySet(), emptySet())
                    val before = shown.getOrNull(spot - 1)
                    val after = shown.getOrNull(spot + 1)
                    val cleared = KeptBook.Spreads(was.alone - page, was.paired - setOfNotNull(page, before))
                    val to = when {
                        on && r.nextBoolean() -> cleared.copy(alone = cleared.alone + page)
                        on && after != null -> KeptBook.Spreads(cleared.alone - after, cleared.paired - after + page)
                        else -> cleared
                    }.let { KeptBook.Spreads(TreeSet(it.alone), TreeSet(it.paired)) }
                    fun places(pages: Set<String>) = pages.mapTo(HashSet(), ::at)
                    setting(SPREADS, to.takeIf { it.alone.isNotEmpty() || it.paired.isNotEmpty() }, true) { it.setSpreadOverrides(ref, SpreadOverrides(places(to.alone), places(to.paired))) }
                }
                19 -> r.nextBoolean().takeIf { on }.let { alone -> setting(FIRST, alone) { it.setFirstPageAlone(ref, alone) } }
                20, 26, 27 -> listOf("ltr", "rtl", "ttb").random(r).takeIf { on }.let { dir -> setting(LAYOUT, dir) { it.setBookLayout(ref, dir?.let(FolderLayout::Direction)) } }
                21 -> r.nextInt(1, 40).takeIf { on }.let { b -> setting(ADJUST, b) { it.setAdjustments(ref, b?.let { n -> Adjustments(n, 0, 0) }) } }
                22 -> when (r.nextInt(4)) {
                    0 -> setting(SEAMS, true.takeIf { on }) { it.setIgnoreSeams(ref, on) }
                    1 -> setting(NO_REPACK, true) { it.setRepackDeclined(ref) }
                    2 -> setting(TALL, on) { it.setTallStrip(ref, on) }
                    else -> setting(KIND, "manga".takeIf { on }) { it.setChainKind(ref, ChainKind.MANGA.takeIf { on }) }
                }
                23 -> listOf("ltr", "rtl").random(r).takeIf { on }.let { dir -> folder(LAYOUTS, dir?.let { """{"dir":"$it"}""" }) { it.setFolderLayout(folder, dir?.let(FolderLayout::Direction)) } }
                24 -> when (r.nextInt(6)) {
                    3 -> folder("ai_declined_folders", "true".takeIf { on }) { it.setAiSuggestDeclined(folder, on) }
                    4 -> folder("ai_folder_picks", "{}".takeIf { on }) { it.setFolderAiPicks(folder, AiPicks().takeIf { on }) }
                    5 -> setting(AI, "none".takeIf { on }) { it.setAiPicks(ref, AiPicks.NONE.takeIf { on }) }
                    0 -> folder("drop_folders", """{"does":"delete","search":false}""".takeIf { on }) { it.setFolderDrop(folder, DropChoice(DropDoes.DELETE).takeIf { on }) }
                    1 -> folder(LibraryModel.TALLS, "$on") { it.setFolderTallStrip(folder, on) }
                    else -> folder(LibraryModel.KINDS, "other".takeIf { on }) { it.setFolderChainKind(folder, ChainKind.OTHER.takeIf { on }) }
                }
                else -> {
                    val seconds = r.nextLong(1, 5000)
                    val until = ZonedDateTime.of(2026, 1, r.nextInt(1, 28), 0, 30, 0, 0, ZoneOffset.UTC)
                    Write("reading time", emptySet(), false, { it.addReading(seconds, 3, until) }) {
                        this.seconds += seconds
                        pagesSeen += 3
                        days += until.toLocalDate().toString()
                        days += until.minusSeconds(seconds).toLocalDate().toString()
                    }
                }
            }
        }

        /** The book at [path] as the app finds it, opening it. */
        private fun refOf(path: String): BookRef = BookRef(BookIds.of(Remotes.file(path).also { (it as? RemoteFile)?.refresh() }), path)

        /** As the library marks [books] read or not, and the folder of loose images [folder] with them. */
        private fun mark(books: List<Pair<String, Found>>, folder: String?, on: Boolean, all: TreeMap<String, Found?>): Write? {
            if (books.isEmpty()) return null
            val refs = books.map { (path, _) -> refOf(path) }
            val images = folder?.let { inFolder(all, it) }?.filter { Formats.isImageName(it.first) }?.map { it.second.id }
            // Whether all images of a folder are read is found out, and stored, after the mark.
            return Write("read: $on of ${refs.map { it.path }}", refs.mapTo(HashSet()) { it.id }, folder != null, whole = folder == null, app = { l ->
                l.setReadMany(refs, on)
                if (folder != null) FolderReads.update(l, Remotes.file(folder))
            }, model = {
                for (ref in refs) read(ref.id, on, counts = !Formats.isImageName(ref.path))
                if (images != null) folderRead(folder, images.isNotEmpty() && images.all { this.books[it]?.read == true })
            })
        }

        // ---------------------------------------------------------------- reading

        /** Opens the book at [path] as the reader does, reads to a page and closes it. */
        private fun read(path: String, r: Random) {
            did("read $path")
            val ref = refOf(path)
            val id = ref.id
            if (Formats.isImageName(path)) return leave(ref, 0)
            val fresh = !library.hasData(id)
            PageSources.open(Remotes.file(path), prefs.charset, File(base, "cache")).use { raw ->
                if (!library.embedSeeded(id)) seed(ref, raw)
                library.seen(ref)
                val start = prefs.resumeMode.start(-1, library.historyFor(id)?.place ?: 0, HiddenPages.wrap(raw, library.hiddenPages(id)).pageCount, library.isFinished(id)).page
                val place = model.books[id]?.place
                val shown = model.shown(id)
                val expected = place?.page?.takeIf { it != shown.last() && !(model.book(id).read && !place.again) } ?: shown.first()
                if (shown.getOrNull(start) != expected) throw Broken("opens at another page", "$path at $start of $shown, not $expected")
                leave(ref, start)
                val likeness = Likeness.of(raw.comicInfo(cheapOnly = true), List(raw.pageCount) { raw.pageName(it) }, File(path).name)
                val store = LikenessStore(disk)
                if (CopyMatch.needed(store, id, File(path).name, fresh)) CopyMatch.note(store, library, id, likeness, File(path).name, fresh)?.let { row ->
                    if (row.id == id || !model.hasData(row.id)) throw Broken("offers nothing", "$path takes over ${row.id}")
                    did("offered ${row.fileName}")
                    offers += Offer(row, ref, likeness, raw.pageCount)
                }
                val to = r.nextInt(shown.size)
                if (to != start && to == shown.size - 1) {
                    library.setRead(ref, true)
                    model.read(id, true)
                }
                leave(ref, to)
            }
        }

        private fun leave(ref: BookRef, page: Int) {
            val shown = model.shown(ref.id)
            library.addHistory(HistoryItem(ref.path, File(ref.path).name, page, shown.size, 1_000L + next++, ref.id, again = page > 0 && page < shown.size - 1 && library.isRead(ref.id)))
            model.left(ref.id, shown[page])
        }

        /** Has what is embedded in [ref], opened as [raw], fill what the library has nothing for. */
        private fun seed(ref: BookRef, raw: PageSource) {
            val entries = raw.archiveEntries() ?: return
            if (entries.none { ComicInfo.isComicInfo(it.path) }) return
            val info = raw.comicInfo(cheapOnly = true) ?: return
            (EmbeddedSeed.of(info, List(raw.pageCount) { raw.pageName(it) }, entries, BookIds.xxh3) ?: EmbeddedSeed()).apply(library, ref, raw.pageCount, null)
            val said = embedded[ref.id]
            val book = model.book(ref.id)
            book.seed = KeptBook.Seed(said?.direction)
            if (said == null) return
            did("seeded $said")
            said.direction?.let { book.settings.putIfAbsent(LAYOUT, it) }
            said.cover?.let { book.settings.putIfAbsent(LibraryModel.COVER, it) }
            said.first?.let { book.settings.putIfAbsent(FIRST, it) }
            if (said.spreads.alone.isNotEmpty() || said.spreads.paired.isNotEmpty()) book.settings.putIfAbsent(SPREADS, said.spreads)
        }

        /** Answers a question asked before, maybe long ago: Yes, No, or never. */
        private fun answer(r: Random, all: TreeMap<String, Found?>) {
            val offer = offers.randomOrNull(r) ?: return
            offers -= offer
            // The question goes with the book it was asked on.
            if (all[offer.to.path]?.id != offer.to.id || r.nextInt(3) == 0) return
            did("carried ${offer.row.fileName}")
            CopyMatch.carryOver(LikenessStore(disk), library, offer.row, offer.to, offer.likeness, offer.pageCount)
            model.carried(offer)
        }

        // ---------------------------------------------------------------- taking out, clearing, forgetting

        private fun unlist(r: Random) {
            when (r.nextInt(3)) {
                0 -> model.history.randomOrNull(r)?.let {
                    library.removeHistory(listOf(it))
                    model.removeHistory(listOf(it))
                }
                1 -> library.bookmarks().randomOrNull(r)?.let { mark ->
                    library.removeBookmarks(listOf(mark.id to mark.page))
                    model.book(mark.id).marks.remove(model.shown(mark.id)[mark.page])
                }
                else -> library.favoriteItems().randomOrNull(r)?.let { item ->
                    library.removeFavorites(listOfNotNull(item.path.takeIf { item.id == null }), listOfNotNull(item.id))
                    model.favorites.remove(item.id?.let(LibraryModel::token) ?: item.path)
                }
            }
        }

        private fun clearList(r: Random) {
            did("cleared list")
            when (r.nextInt(3)) {
                0 -> library.clearHistory().also { model.removeHistory(model.history.toList()) }
                1 -> library.clearBookmarks().also { model.books.values.forEach { it.marks.clear() } }
                else -> library.clearFavorites().also { model.favorites.clear() }
            }
        }

        /** True when the place [path] lies at can be asked now; one of a share removed always tells. */
        private fun reached(path: String): Boolean = Remotes.idOf(path)?.let { answers(it) || it !in model.shares } ?: access

        private fun isThere(path: String): Boolean = reached(path) && Remotes.idOf(path).let { it == null || it in model.shares } && real(path).exists()

        /** "Clear missing" in one of the lists. */
        private fun clearMissing(r: Random) {
            val check = PresenceCheck(object : PresenceCheck.World by PresenceCheck.LiveWorld {
                override fun seesFiles() = access
            }, PresenceCheck.Memo())
            fun missing(path: String): Boolean {
                val found = check.quick(path).let { if (check.asks(path, it)) check.stat(path) else it }
                if ((found.presence == Presence.MISSING) != (reached(path) && !isThere(path))) throw Broken("presence wrong", "$path is ${found.presence}\n  after $now")
                return found.missing
            }
            val favorites = library.favoriteItems().filter { missing(it.path) }
            val history = library.history().filter { missing(it.path) }
            if (r.nextBoolean()) {
                did("cleared missing favorites ${favorites.size}")
                library.removeFavorites(favorites.filter { it.id == null }.map { it.path }, favorites.mapNotNull { it.id })
                model.favorites.removeAll(favorites.map { it.id?.let(LibraryModel::token) ?: it.path }.toSet())
            } else {
                did("cleared missing history ${history.size}")
                library.removeHistory(history.map { it.id })
                model.removeHistory(history.map { it.id })
            }
        }

        private fun storage(): List<StorageRoot> =
            listOf(StorageRoot(device.path, "Device", StorageRoot.Kind.DEVICE)) + model.shares.keys.map { StorageRoot(Remotes.rootOf(it), "Share $it", StorageRoot.Kind.SHARE) }

        /** "Forget missing books", with what is ticked at first. */
        private fun forget(r: Random, all: TreeMap<String, Found?>) {
            fun scan() = MissingBooks(library, MissingBooks.locations(storage()), seesFiles = access)
            val lay = model.withData().associateWith { library.pathOf(it)!! }
            val result = scan().run()!!
            val there = archives(all).mapTo(HashSet()) { it.second.id }
            val missing = lay.filter { (id, path) -> id !in there && all[path]?.id != id && reached(path) }
            fun told(books: Collection<BookId>) = books.map { "$it at ${lay[it]}" }.sorted().joinToString()
            if (result.missing.mapTo(HashSet()) { it.id } != missing.keys) throw Broken("missing told wrong", "${told(result.missing.map { it.id })}, not ${told(missing.keys)}\n  after $now")
            val complete = access && model.shares.keys.all(::answers)
            val bare = model.shares.keys.map(Remotes::rootOf).filter { root -> archives(all).none { Transfer.isWithin(it.first, root) } }
            val ticked = missing.filterTo(HashMap()) { (_, path) -> complete && path !in all && bare.none { Transfer.isWithin(path, it) } }.keys
            val mine = result.missing.filter(result::ticked)
            if (mine.mapTo(HashSet()) { it.id } != ticked) throw Broken("ticked wrong", "${told(mine.map { it.id })}, not ${told(ticked)}\n  after $now")
            if (r.nextInt(4) == 0) return
            val gone = scan().again(mine).missing.intersect(mine.toSet()).mapTo(HashSet()) { it.id }
            did("forgot ${gone.size}")
            LibraryData.forget(disk, library, gone)
            model.forget(ticked)
        }

        // ---------------------------------------------------------------- files

        private fun work(start: () -> Unit) {
            start()
            while (blocks.isNotEmpty()) blocks.removeFirst().run()
            val ended = FileWork.operations.value.last()
            FileWork.acknowledge(ended.id)
            FileClipboard.clear()
            (ended.outcome as? FileWork.Outcome.Failed)?.let { throw Broken("fails", it.error.stackTraceToString().lines().take(14).joinToString("\n") + "\n  after $now") }
        }

        /** Changes files through the app. */
        private fun files(op: Op, r: Random, all: TreeMap<String, Found?>) {
            fun taken(path: String) = all.keys.any { it.equals(path, ignoreCase = true) }
            when (op) {
                Op.RENAME -> {
                    val path = all.keys.filter { !isTop(it) }.randomOrNull(r) ?: return
                    val name = (if (all[path] == null) FOLDERS else if (Formats.isImageName(path)) listOf("3.jpg", "4.jpg") else NAMES).random(r)
                    val to = Transfer.child(Transfer.parentOf(path), name)
                    if (taken(to)) return
                    did("rename $path to $name")
                    val chosen = jobs.look(listOf(path))
                    work { FileWork.start(FileWork.Kind.RENAME, name) { jobs.rename(path, name, chosen) } }
                    model.moved(path, to)
                }
                Op.MOVE, Op.COPY -> {
                    val path = all.keys.filter { !isTop(it) }.randomOrNull(r) ?: return
                    val isDir = all[path] == null
                    // A folder stays on its side: here the device's paths are spelled otherwise than a share's.
                    val dir = all.filter { (p, f) -> f == null && p != Transfer.parentOf(path) && !Transfer.isWithin(p, path) && (!isDir || Remotes.idOf(p) == Remotes.idOf(path)) }.keys.randomOrNull(r) ?: return
                    val name = Transfer.nameOf(path)
                    val to = Transfer.child(dir, name)
                    if (taken(to)) return
                    did("${op.name.lowercase()} $path to $dir")
                    val clip = FileClipboard.Clip(listOf(FileClipboard.Item(path, isDir)), op == Op.MOVE)
                    val plans = listOf(FileJobs.Plan(clip.items[0], name))
                    work { FileWork.start(if (clip.move) FileWork.Kind.MOVE else FileWork.Kind.COPY, name) { p -> jobs.transfer(clip, dir, plans, p) } }
                    if (clip.move) model.moved(path, to)
                }
                Op.DELETE -> {
                    val path = all.keys.filter { !isTop(it) }.randomOrNull(r) ?: return
                    // The app knows what is where.
                    roots().forEach(::list)
                    did("delete $path")
                    val item = FileClipboard.Item(path, all[path] == null)
                    val gone = library.seenUnder(path)
                    val copies = BookIds.elsewhere(gone, path)
                    for ((id, copy) in copies) if (!Remotes.isRemote(copy) && all[copy]?.id != id) throw Broken("no copy", "$copy is ${all[copy]?.id}, not $id\n  after $now")
                    val chosen = jobs.look(listOf(path))
                    val held = jobs.lookInside(listOf(item))
                    work { FileWork.start(FileWork.Kind.DELETE, item.name) { p -> jobs.delete(listOf(item), chosen, p, null, held) } }
                    model.deleted(path, gone - copies.keys)
                }
                Op.CONVERT -> {
                    val (path, was) = archives(all).filter { !Remotes.isRemote(it.first) }.randomOrNull(r) ?: return
                    val how = listOf(FileJobs.Rebuild.COMPACT, FileJobs.Rebuild.REPACK).random(r)
                    val inPlace = r.nextBoolean()
                    val skips = how == FileJobs.Rebuild.COMPACT && r.nextInt(3) == 0
                    did("$how $path" + (if (inPlace) " in place" else "") + if (skips) " without hidden pages" else "")
                    val hidden = if (skips) model.books[was.id]?.hidden.orEmpty().toSet() else emptySet()
                    work { FileActions.startRebuild(jobs, listOf(path), how, inPlace, skips) }
                    val made = made(all, path) ?: return
                    embedded[was.id]?.let { said -> if (made.id !in embedded) embedded[made.id] = carried(said, was.pages, made.pages) }
                    model.carry(was.id, made.id) { page -> page.takeIf { it !in hidden } }
                }
                Op.PACK -> {
                    val folder = all.filter { (path, found) -> found == null && !isTop(path) && !Remotes.isRemote(path) && PackFolders.of(File(path)).why == null }.keys.randomOrNull(r) ?: return
                    val images = inFolder(all, folder).sortedWith(compareBy(NaturalOrder) { it.first }).map { it.second.id }
                    val name = "${Transfer.nameOf(folder)}.cbz"
                    if (images.distinct().size < images.size || images in packed || taken(Transfer.child(Transfer.parentOf(folder), name))) return
                    packed += images
                    did("pack $folder")
                    val shared = BookIds.elsewhere(images.toSet(), folder).keys
                    val gone = library.seenUnder(folder).let { it - BookIds.elsewhere(it, folder).keys }
                    work { FileActions.startPack(jobs, listOf(FileJobs.PackPlan(folder, name)), compacted = r.nextBoolean()) }
                    val made = made(all, folder) ?: throw Broken("not packed", "$folder\n  after $now")
                    model.pack(folder, images, made.id, shared)
                    model.deleted(folder, gone)
                }
                else -> {
                    val (path, was) = archives(all).filter { !Remotes.isRemote(it.first) }.randomOrNull(r) ?: return
                    did("embed in $path")
                    val puts = embeds(path, was)
                    val chosen = jobs.look(listOf(path))
                    work { FileWork.start(FileWork.Kind.EMBED, File(path).name) { p -> jobs.embedInPlace(listOf(path), emptyMap(), chosen, p) } }
                    val made = made(all, path) ?: return
                    embedded[made.id] = puts
                    model.carry(was.id, made.id) { it }
                    model.books[made.id]?.let { if (it.seed != null) it.seed = KeptBook.Seed(puts.direction) }
                }
            }
        }

        /** The new book made of the one at [path]; null when none was. */
        private fun made(before: TreeMap<String, Found?>, path: String): Found? {
            val new = books(scan()).filter { (p, found) -> before[p]?.id != found.id }
            if (new.size > 1) throw Broken("too many files", new.map { it.first }.toString())
            return new.firstOrNull()?.let { (at, found) ->
                did("made $at of $path: ${found.id}")
                found
            }
        }

        /** What of [said] a file made anew with [pages] of [before] still says. */
        private fun carried(said: Embedded, before: List<String>, pages: List<String>): Embedded = said.copy(
            cover = said.cover?.takeIf { it in pages && it != pages.first() },
            spreads = readBack(KeptBook.Spreads(said.spreads.alone.filterTo(TreeSet()) { it in pages }, said.spreads.paired.filterTo(TreeSet()) { it in pages }), pages),
            first = said.first.takeIf { before.first() == pages.first() }
        )

        /** [spreads] as read from a file of [pages]: a page alone is in no pair, and no two pairs overlap. */
        private fun readBack(spreads: KeptBook.Spreads, pages: List<String>): KeptBook.Spreads {
            val paired = TreeSet<String>()
            for ((i, page) in pages.withIndex()) {
                if (page in spreads.paired && i + 1 < pages.size && page !in spreads.alone && pages[i + 1] !in spreads.alone && (i == 0 || pages[i - 1] !in paired)) paired += page
            }
            return KeptBook.Spreads(TreeSet(spreads.alone), paired)
        }

        /** What "Embed metadata" is to put into the book at [path], [was] now: the user's choices, else what it says already and was never read in. */
        private fun embeds(path: String, was: Found): Embedded {
            val book = model.books[was.id] ?: KeptBook()
            val said = embedded[was.id].takeIf { book.seed == null }
            val around = model.folders[LAYOUTS]?.get(Transfer.parentOf(path))?.let { JSONObject(it).getString("dir") }
            val spreads = book.settings[SPREADS] as KeptBook.Spreads? ?: said?.spreads ?: KeptBook.Spreads(emptySet(), emptySet())
            return Embedded(
                book.settings[LAYOUT] as String? ?: said?.direction ?: around,
                book.settings[LibraryModel.COVER] as String? ?: said?.cover,
                readBack(spreads, was.pages),
                (book.settings[FIRST] as Boolean? ?: said?.first).takeIf { book.shown(was.pages).first() == was.pages.first() }
            )
        }

        /** The book [found] encoded anew, now and then its pages called otherwise where its title tells it. */
        private fun encoded(found: Found, r: Random): ByteArray = book(if (found.info && r.nextInt(3) == 0) found.pages.map { "y$it" } else found.pages, titled = found.info)

        /** Another program changes files. */
        private fun other(r: Random, all: TreeMap<String, Found?>) {
            val (path, found) = all.entries.filter { !isTop(it.key) }.randomOrNull(r) ?: return
            val file = real(path)
            val dir = all.filterValues { it == null }.keys.filter { !Transfer.isWithin(it, path) }.randomOrNull(r) ?: return
            when (r.nextInt(6)) {
                0 -> {
                    did("others delete $path")
                    check(file.deleteRecursively()) { "Still in use: $file" }
                }
                1, 2 -> {
                    val to = File(real(dir), if (found == null) FOLDERS.random(r) else if (Formats.isImageName(path)) file.name else NAMES.random(r))
                    if (to.exists()) return
                    did("others move $path to $to")
                    check(file.renameTo(to)) { "Still in use: $file" }
                }
                3 -> {
                    if (found == null) return
                    val to = File(real(dir), if (Formats.isImageName(path)) "5.jpg" else NAMES.random(r))
                    if (to.exists()) return
                    did("others copy $path to $to")
                    write(to, file.readBytes())
                }
                else -> {
                    if (found == null || Formats.isImageName(path)) return
                    // A copy of it encoded anew, elsewhere or in its place.
                    val to = File(real(dir), file.name).let { if (it.exists()) file else it }
                    did("others encode $path to $to")
                    write(to, encoded(found, r))
                }
            }
        }

        /** The app lists [folder] and those in it, as a user browsing them has it do. */
        private fun list(folder: String) {
            val snap = LibrarySnapshot.load(library, prefs)
            for (file in (if (Remotes.isRemote(folder)) Remotes.list(folder) else File(folder).listFiles()!!.asList()).sortedBy { it.name }) {
                if (file.isDirectory) {
                    list(Transfer.child(folder, file.name))
                    continue
                }
                val id = BookIds.find(file) ?: throw Broken("not listed", file.path)
                val entry = snap.withId(snap.entry(file, false), id)
                val book = model.books[id] ?: KeptBook()
                val shown = model.shown(id)
                val right = entry.read == book.read && entry.dropped == book.dropped && entry.favorite == (LibraryModel.token(id) in model.favorites) && entry.begun == (book.place != null) &&
                    book.place.let { it == null || entry.progressPage == shown.indexOf(it.page) && entry.pages == shown.size }
                if (!right) throw Broken("listed wrong", "$entry, not $book\n  after $now")
            }
            library.seenAll(snap.sightings())
        }

        // ---------------------------------------------------------------- shares, backups, the app's end

        private fun removeShare(r: Random) {
            if (disk.full) return
            val id = model.shares.keys.randomOrNull(r) ?: return
            val root = Remotes.rootOf(id)
            did("remove share $id")
            if (!ShareRemoval.remove(disk, id)) throw Broken("share kept", now)
            model.shares.remove(id)
            if (LibraryModel.STARTS in model.settings) model.start(root, null) else model.settings = prefs.exportAll()
            if (r.nextBoolean()) {
                val gone = library.seenUnder(root)
                val copies = BookIds.elsewhere(gone, root)
                library.removeListsUnder(root)
                model.unlist(root, gone - copies.keys)
            }
            BookCaches.shareRemoved(disk, library, id)
        }

        private fun export(r: Random) {
            did("export")
            // Seldom sealed: that takes most of the time.
            val password = "zebra".takeIf { r.nextInt(8) == 0 }
            val bare = password == null && r.nextInt(8) > 0
            val alike = LikenessStore(disk).rows(model.withData()).toSet()
            val json = Backup.export(disk, withPasswords = !bare, deviceId = DEVICE_ID, password = password?.toCharArray())
            backups += Saved(json, model.copy(), password, bare, canonical(library.exportAll()), alike)
        }

        private fun restore(saved: Saved, r: Random) {
            did("restore")
            val content = Backup.read(saved.json) ?: throw Broken("backup refused", saved.json.take(200))
            if (content.needsPassword != (saved.password != null && saved.model.shares.values.any { !it.isNullOrEmpty() })) throw Broken("password asked wrong", "${content.needsPassword}\n  after $now")
            if (content.needsPassword && content.unlock("horse".toCharArray()) != null) throw Broken("wrong password taken", now)
            val typed = r.nextInt(3) > 0
            val unlocked = if (typed && content.needsPassword) content.unlock(saved.password!!.toCharArray()) ?: throw Broken("password refused", now) else null
            val opens = !saved.bare && (saved.password == null || typed)
            val stores = !disk.full
            if (Backup.restore(disk, content, DEVICE_ID, unlocked) != stores) throw Broken("restore told wrong", now)
            val here = TreeMap(model.shares)
            model = saved.model.copy()
            // The shares restored go with those here, a password that works here staying.
            model.shares.clear()
            model.shares += here
            if (stores) for ((id, password) in saved.model.shares) model.shares[id] = here[id].takeIf { !it.isNullOrEmpty() } ?: password.takeIf { opens }
            if (canonical(library.exportAll()) != saved.library) throw Broken("restored otherwise", "${canonical(library.exportAll())}\nnot\n${saved.library}\n  after $now")
            val rows = LikenessStore(disk).rows(saved.alike.mapTo(HashSet()) { it.id }).toSet()
            if (rows != saved.alike) throw Broken("likenesses not restored", "${rows.map { it.fileName }}, not ${saved.alike.map { it.fileName }}\n  after $now")
            val once = everything()
            Backup.restore(disk, content, DEVICE_ID, unlocked)
            if (everything() != once) throw Broken("restored twice differs", "${everything()}\nnot\n$once\n  after $now")
        }

        private fun everything(): String = canonical(library.exportAll()) + canonical(JSONObject(prefs.exportAll())) + ShareStore(disk).all()

        /** The app is installed anew, or on another device with the same files, and gets the backup [saved]. */
        private fun install(saved: Saved, r: Random) {
            did("install")
            disk.full = false
            disk.wipe()
            clearDatabases()
            stored = LibraryModel { pages.getValue(it) }
            restart()
            restore(saved, r)
        }

        private fun restart() {
            did("restart")
            disk.restart()
            BookIds.close()
            BookIds.init(disk)
            FileWork.reset()
            blocks.clear()
            Remotes.changed(null)
            start()
            offers.clear()
            model = stored.copy()
            if (access) jobs.recover()
        }

        // ---------------------------------------------------------------- the rules

        private fun check() {
            differs()?.let { (rule, what) -> throw Broken(rule, "$what\n  after $now") }
            counts()
            bounded()
        }

        /** What the library has otherwise than the model says; null for nothing. */
        private fun differs(): Pair<String, String>? {
            val library = Library(disk)
            val favorites = library.favoriteItems().map { it.id?.let(LibraryModel::token) ?: it.path }
            if (favorites != model.favorites) return "favorites" to "$favorites, not ${model.favorites}"
            val history = library.history().map { it.id }
            if (history != model.history) return "history" to "$history, not ${model.history}"
            val documents = library.exportAll()
            val embeds = documents.getJSONObject("embedded").keys().asSequence().mapNotNull(BookId::parse)
            for (id in model.books.keys + model.withData() + library.kept().keys + embeds) {
                val has = observed(library, id).toString()
                val must = (model.books[id] ?: KeptBook()).toString()
                if (has != must) return "book" to "$id at ${library.pathOf(id)} has $has\n  not $must"
            }
            for (name in FOLDER_DOCUMENTS) {
                val has = documents.getJSONObject(name).let { o -> o.keys().asSequence().associateWithTo(TreeMap()) { o.get(it).toString() } }
                if (has != model.folders[name].orEmpty()) return "folder $name" to "$has, not ${model.folders[name]}"
            }
            val stats = library.stats()
            val told = listOf(stats.seconds, stats.pages, stats.books.toLong(), stats.daysRead.toLong())
            val must = listOf(model.seconds, model.pagesSeen, model.booksRead.toLong(), model.days.size.toLong())
            if (told != must) return "statistics" to "$told, not $must"
            if (prefs.exportAll() != model.settings) return "settings" to "${prefs.exportAll()}, not ${model.settings}"
            val shares = ShareStore(disk).all().associateTo(TreeMap()) { it.id to it.password.takeIf { _ -> !it.passwordLost } }
            if (shares != model.shares) return "shares" to "${shares.keys}, not ${model.shares.keys}"
            return null
        }

        private fun observed(library: Library, id: BookId): KeptBook = KeptBook().also { book ->
            val all = pages.getValue(id)
            fun name(page: Int) = all.getOrNull(page) ?: "no page $page"
            book.read = library.isRead(id)
            book.dropped = library.isDropped(id)
            book.hidden += library.hiddenPages(id).map(::name)
            val shown = book.shown(all)
            for (mark in library.bookmarksFor(id)) {
                val page = shown.getOrNull(mark.page) ?: "no page ${mark.page} of $shown"
                book.marks[if (page in book.marks) "$page twice" else page] = TreeSet(mark.note.lines())
            }
            library.historyFor(id)?.let { book.place = KeptBook.Place(shown.getOrNull(it.page).takeIf { _ -> it.total == shown.size } ?: "page ${it.page} of ${it.total}", it.again) }
            library.coverPage(id)?.let { book.settings[LibraryModel.COVER] = name(it) }
            library.spreadOverrides(id).takeIf { !it.isEmpty }?.let { o -> book.settings[SPREADS] = KeptBook.Spreads(o.alone.mapTo(TreeSet(), ::name), o.paired.mapTo(TreeSet(), ::name)) }
            library.firstPageAlone(id)?.let { book.settings[FIRST] = it }
            library.bookLayout(id)?.let { book.settings[LAYOUT] = it.dir }
            library.adjustmentsFor(id)?.let { book.settings[ADJUST] = it.brightness }
            if (library.ignoresSeams(id)) book.settings[SEAMS] = true
            if (library.repackDeclined(id)) book.settings[NO_REPACK] = true
            library.tallStrip(id)?.let { book.settings[TALL] = it }
            library.chainKind(id)?.let { book.settings[KIND] = it.key }
            library.aiPicks(id)?.let { book.settings[AI] = "none" }
            if (library.embedSeeded(id)) book.seed = KeptBook.Seed(library.embeddedDirection(id)?.key)
        }

        /** The books last seen where they are now. */
        private fun placed(): Set<BookId> = scan().let { all -> model.withData().filterTo(HashSet()) { all[library.pathOf(it)]?.id == it } }

        /** Lists, labels and counts agree with each other, and each book has a place. */
        private fun counts() {
            val kept = library.kept()
            if (kept.keys != model.withData()) throw Broken("kept", "${kept.keys}, not ${model.withData()}\n  after $now")
            val marks = library.bookmarks()
            for ((id, k) in kept) {
                val book = model.books[id] ?: KeptBook()
                val must = Library.Kept(LibraryModel.token(id) in model.favorites, book.read, book.place != null, book.marks.size, book.hidden.size, book.settings.isNotEmpty(), book.dropped)
                if (k != must || marks.count { it.id == id } != k.bookmarks) throw Broken("counts", "$k, not $must\n  after $now")
                if (!library.mayHaveData(id)) throw Broken("data not seen", "$id\n  after $now")
                if (library.pathOf(id) == null) throw Broken("no place", "$id: $book\n  after $now")
            }
            val items = library.favorites()
            val labels = FavoriteLabels.of(items, storage())
            if (labels.keys != items.toSet() || labels.values.distinctBy { it.text.lowercase() }.size != labels.size) throw Broken("labels", "$labels\n  after $now")
        }

        /** Nothing is left of what the user cleared. */
        private fun bounded() {
            val all = library.exportAll()
            for (name in all.keys()) {
                if (name in FOLDER_DOCUMENTS || name in setOf("stats", "books", "embedded")) continue
                val ids = when (val document = all.get(name)) {
                    is JSONObject -> document.keys().asSequence().toList()
                    is JSONArray -> (0 until document.length()).map { i -> document.optJSONObject(i)?.getString("id") ?: document.getString(i).removePrefix("id:") }
                    else -> emptyList()
                }
                val odd = ids.mapNotNull(BookId::parse).filter { !model.hasData(it) }
                if (odd.isNotEmpty()) throw Broken("left in $name", "$odd\n  after $now")
            }
        }

        private fun canonical(value: Any?): String = when (value) {
            is JSONObject -> value.keys().asSequence().sorted().joinToString(",", "{", "}") { "$it:${canonical(value.get(it))}" }
            is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { canonical(value.get(it)) }
            else -> value.toString()
        }
    }

    private companion object {
        /** The worlds of a full suite, and the steps in each. */
        val SEEDS = listOf(11L, 22L, 25L, 33L, 159L, 224L, 260L, 347L, 487L, 1201L)
        const val STEPS = 60
        const val SHRINK_MS = 90_000L
        const val DEVICE_ID = "device-1"

        const val SPREADS = "spreads"
        const val FIRST = "first alone"
        const val LAYOUT = LibraryModel.LAYOUT
        const val ADJUST = LibraryModel.ADJUST
        const val SEAMS = "no seams"
        const val NO_REPACK = "no repack"
        const val TALL = LibraryModel.TALL
        const val KIND = LibraryModel.KIND
        const val AI = "models"
        const val LAYOUTS = LibraryModel.LAYOUTS

        val FOLDER_DOCUMENTS = listOf(LAYOUTS, LibraryModel.TALLS, LibraryModel.READ, LibraryModel.KINDS, "drop_folders", "ai_folder_picks", "ai_declined_folders")

        /** What may leave a book elsewhere than last seen. */
        val ELSEWHERE = setOf(Op.OTHER, Op.DELETE, Op.PACK, Op.OFFLINE, Op.ACCESS, Op.SHARE_REMOVED, Op.RESTORE, Op.INSTALL, Op.RESTART, Op.DIE)

        /** Books are named by their kind: how many pages they have, and whether they have a title. */
        val NAMES = listOf("Book 1.cbz", "Book 2.cbz", "Book 3.cbz", "Copy 1.cbz", "Copy 2.cbz")
        val FOLDERS = listOf("Shelf", "Extras", "Old.cbz", "Series 1")
    }
}
