package minty.emanata.net

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import minty.emanata.catalog.CatalogEntry
import minty.emanata.catalog.CatalogFs
import minty.emanata.catalog.CatalogShare
import minty.emanata.catalog.CatalogStore
import minty.emanata.catalog.FakeOpds
import minty.emanata.catalog.OpdsCatalog
import minty.emanata.data.BookId
import minty.emanata.data.BookIdBytes
import minty.emanata.data.BookIds
import minty.emanata.reader.BookFactsReader
import minty.emanata.reader.Fixtures
import minty.emanata.reader.NestedArchives
import minty.emanata.reader.PageSource
import minty.emanata.reader.PageSources
import minty.emanata.testing.Waits
import minty.emanata.testing.Xxh3Port
import minty.emanata.testing.awaitUntil
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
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
import java.io.IOException
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.TreeMap
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.random.Random

/**
 * Made-up books on a share or in a catalog, listed, opened, read, sampled and let go of at random the way the
 * app does it, two readers at once, the cache trimmed and the rules changed, while the server replaces,
 * renames and deletes files and drops, cuts short, refuses or never sends its answers. Every page read must be
 * a whole page of one version of its book, no older than the listing it was opened from; no part of a book is
 * kept as the whole; once the server is well everything reads again; and nothing is left behind, waits for
 * ever, or asks more than it needs. A failure prints its seed and its steps, cut down to those it takes.
 *
 * A full suite plays a few seeds, each picked as it noticed faults put in on purpose. Run longer with
 * `-Demanata.shares.runs=500` (from `-Demanata.shares.seed=1000`, each of `-Demanata.shares.steps=24`,
 * told as it goes in the file `-Demanata.shares.log` names, for at most `-Demanata.shares.minutes=11`); one again
 * with `-Demanata.shares.replay="7: OPEN:12 READ:4:REPLACE@2"`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
internal class RandomShareReadingTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private enum class Op {
        LIST, OPEN, READ, RUN, TWO, BESIDE, CLOSE, CLOSE_UNDER, FETCH, COPY, TRIM, CLEAR, LIMIT, RULES, THRIFTY, MEMORY, EDIT,
        REPLACE, RENAME, SWAP, DELETE, ADD, DROP
    }

    /** What crosses a step at one of its requests: nothing, a change on the server, its answers lost, cut short, failed, late or never sent, it gone, or the cache cleared. */
    private enum class Fault { NONE, REPLACE, RENAME, SWAP, DELETE, BEFORE, AFTER, SHORT, ERROR, SLOW, HANG, DOWN, CLEAR }

    /** One step: what is done, on what and how being told by [n], crossed by [fault] at its request [at]. */
    private data class Step(val op: Op, val n: Int, val fault: Fault = Fault.NONE, val at: Int = 0) {
        override fun toString() = "$op:$n" + if (fault == Fault.NONE) "" else ":$fault@$at"

        companion object {
            private val OPS = listOf(
                Op.LIST to 6, Op.OPEN to 22, Op.READ to 16, Op.RUN to 8, Op.TWO to 9, Op.BESIDE to 9, Op.CLOSE to 5, Op.CLOSE_UNDER to 3, Op.FETCH to 5, Op.COPY to 2,
                Op.TRIM to 3, Op.CLEAR to 2, Op.LIMIT to 3, Op.RULES to 2, Op.THRIFTY to 1, Op.MEMORY to 1, Op.EDIT to 1,
                Op.REPLACE to 9, Op.RENAME to 2, Op.SWAP to 2, Op.DELETE to 2, Op.ADD to 1, Op.DROP to 3
            ).flatMap { (op, times) -> List(times) { op } }

            private val READING = setOf(Op.LIST, Op.OPEN, Op.READ, Op.RUN, Op.TWO, Op.BESIDE, Op.CLOSE_UNDER, Op.FETCH, Op.COPY)

            private val FAULTS = listOf(
                Fault.REPLACE to 9, Fault.RENAME to 2, Fault.SWAP to 2, Fault.DELETE to 2, Fault.BEFORE to 4, Fault.AFTER to 3, Fault.SHORT to 4,
                Fault.ERROR to 2, Fault.SLOW to 2, Fault.HANG to 1, Fault.DOWN to 3, Fault.CLEAR to 3
            ).flatMap { (fault, times) -> List(times) { fault } }

            fun random(r: Random): Step {
                val op = OPS.random(r)
                val fault = if (op !in READING || r.nextInt(100) < 45) Fault.NONE else FAULTS.random(r)
                return Step(op, r.nextInt(100_000), fault, if (fault == Fault.NONE) 0 else r.nextInt(1 shl r.nextInt(1, 5)))
            }

            /** Steps that meet at one book: the same number picks the same one of the books listed. */
            private fun aimed(r: Random): List<Step> {
                val n = r.nextInt(100_000).let { if (r.nextBoolean()) it else AS_LISTED * it % 99_990 + 1 }
                fun step(op: Op, fault: Fault = Fault.NONE, at: Int = 0, n: Int = r.nextInt(100_000)) = Step(op, n, fault, at)
                return when (r.nextInt(8)) {
                    // Opened, replaced, and opened again as it was listed before.
                    0, 1 -> listOf(step(Op.OPEN, n = n), step(Op.READ), step(Op.REPLACE), step(Op.OPEN, n = n), step(Op.RUN))
                    2 -> listOf(step(Op.OPEN, Fault.REPLACE, r.nextInt(12), n), step(Op.RUN), step(Op.OPEN, n = n))
                    3 -> listOf(step(Op.FETCH, listOf(Fault.SHORT, Fault.AFTER, Fault.REPLACE).random(r), r.nextInt(4), n), step(Op.OPEN, n = n), step(Op.RUN))
                    4 -> listOf(step(Op.OPEN, n = n), step(Op.REPLACE), step(Op.RUN), step(Op.DROP), step(Op.RUN))
                    5 -> List(MAX_OPEN) { step(Op.CLOSE) } + step(Op.LIMIT) + List(3) { step(Op.FETCH) }
                    6 -> listOf(step(Op.OPEN, n = n), step(Op.RULES, n = generateSequence { r.nextInt(100_000) }.first { Random(it).nextInt(5) == 1 }), step(Op.READ), step(Op.OPEN, n = n), step(Op.RULES))
                    else -> listOf(step(Op.TWO, n = n), step(Op.DROP), step(Op.TWO, FAULTS.random(r), r.nextInt(12), n), step(Op.BESIDE, n = n))
                }
            }

            /** The steps of the world of [seed], [count] or a few more: [aimed] in every other world. */
            fun all(seed: Long, count: Int): List<Step> = Random(seed).let { r -> if (seed % 2 == 0L) buildList { while (size < count) addAll(aimed(r)) } else List(count) { random(r) } }

            fun of(text: String): Step {
                val parts = text.split(':')
                val fault = parts.getOrNull(2)?.split('@')
                return Step(Op.valueOf(parts[0]), parts[1].toInt(), fault?.let { Fault.valueOf(it[0]) } ?: Fault.NONE, fault?.get(1)?.toInt() ?: 0)
            }
        }
    }

    /** A rule broken: [rule] alone tells one kind of failure from another. */
    private class Broken(val rule: String, what: String) : AssertionError("$rule: $what")

    /** Runs what the app does off its main thread. */
    private val threads = Executors.newCachedThreadPool { r -> Thread(r, "reading").apply { isDaemon = true } }

    @Before
    fun setUp() {
        BookIds.reset()
        BookIds.hasher = Xxh3Port
    }

    @After
    fun tearDown() {
        threads.shutdownNow()
        BookIds.reset()
        rest()
    }

    /** Everything the worlds change for all of the app, as it was. */
    private fun rest() {
        Remotes.serve(emptyList()) { throw AssertionError("no shares") }
        Remotes.resolver = null
        CatalogShare.metered(false)
        NetPolicy.rules = NetRules()
        RemoteCache.limitBytes = RemoteCache.DEFAULT_LIMIT_BYTES
        RemoteChannel.thrifty = false
        Remotes.answerMs = Remotes.DEFAULT_ANSWER_MS
    }

    @Test
    fun everyPageIsOfOneVersionWhateverTheServerDoes() {
        given("replay")?.let { text ->
            val steps = text.substringAfter(':').trim().split(' ').map(Step::of)
            repeat(given("runs")?.toInt() ?: 1) { Play(text.substringBefore(':').trim().toLong(), trace = true).use { it.run(steps) } }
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
            val steps = Step.all(seed, count)
            val start = System.nanoTime()
            val broken = broken(seed, steps)
            ran++
            log?.appendText("$seed ${(System.nanoTime() - start) / 1_000_000} ms${broken?.let { " ${it.rule}" }.orEmpty()}\n")
            if (broken == null || broken.rule in found) continue
            val least = shrunk(seed, steps, broken.rule)
            found[broken.rule] = "${broken.message}\n  -Demanata.shares.replay=\"$seed: ${least.joinToString(" ")}\""
            log?.appendText("FOUND ${found[broken.rule]}\n")
        }
        log?.appendText("$ran runs of $count steps from seed ${seeds.first()}: ${found.size} kinds of failures\n" + tally.entries.joinToString("") { "${it.value} ${it.key}\n" })
        if (found.isNotEmpty()) throw AssertionError(found.values.joinToString("\n\n", "\n"))
    }

    /** What the steps came to, how often, and the most requests of each. */
    private val tally = TreeMap<String, Int>()

    private fun given(name: String): String? = System.getProperty("emanata.shares.$name")

    /** The rule [steps] break in the world of [seed]; null when they break none. */
    private fun broken(seed: Long, steps: List<Step>): Broken? {
        val play = Play(seed)
        return try {
            play.run(steps)
            null
        } catch (e: Broken) {
            e
        } catch (e: Exception) {
            Broken("crash ${e.javaClass.simpleName}", e.stackTraceToString().lines().take(16).joinToString("\n"))
        } finally {
            play.close()
        }
    }

    /** The fewest of [steps], and plainest, found that still break [rule]; each is tried a few times, as threads take turns as they like. */
    private fun shrunk(seed: Long, steps: List<Step>, rule: String): List<Step> {
        var least = steps
        val until = System.nanoTime() + (given("shrink")?.toLong() ?: SHRINK_MS) * 1_000_000
        fun holds(tried: List<Step>): Boolean = (0 until TRIES).any { System.nanoTime() < until && broken(seed, tried)?.rule == rule }.also { if (it) least = tried }
        var piece = steps.size / 2
        while (piece > 0) {
            var i = 0
            while (i < least.size) if (!holds(least.filterIndexed { k, _ -> k !in i until i + piece })) i += piece
            piece /= 2
        }
        for (i in least.indices) if (least[i].fault != Fault.NONE) holds(least.toMutableList().also { it[i] = it[i].copy(fault = Fault.NONE, at = 0) })
        return least
    }

    /** What a book's file is. */
    private enum class Kind(val ext: String) { ZIP("cbz"), DEFLATED("cbz"), SOLID_RAR("cbr"), RAR("cbr"), TAR("cbt"), SOLID_7Z("cb7"), NESTED("cbz"), IMAGE("jpg") }

    /** One content a file ever had: [pages] in [bytes], put there with time [modified]; [inner] are the archives in it. */
    private class Version(val no: Int, val kind: Kind, val pages: List<ByteArray>, val bytes: ByteArray, val modified: Long, val inner: List<ByteArray>) {
        val id: BookId by lazy {
            BookIdBytes.idOf(BookIdBytes.of(bytes.size.toLong()) { at, into, offset, length -> System.arraycopy(bytes, at.toInt(), into, offset, length) }, Xxh3Port)
        }

        /** True once written over where whoever has it open reads what comes instead unnoticed. */
        @Volatile
        var writtenOver = false

        /** True once written over another so: what is kept of pages and archives in it may be of both. */
        @Volatile
        var wroteOver = false


        override fun toString() = "version $no ($kind, ${bytes.size} bytes at ${modified / 1000 % 100_000_000})"
    }

    /** How a request goes: well, or lost before or after it is carried out, cut short, or failed. */
    private enum class Goes { WELL, BEFORE, AFTER, SHORT, ERROR }

    /** A server of made-up books: [put], [delete] and [move] change its files, held still by [lock]. */
    private abstract class Served(val share: Share) : AutoCloseable {
        val lock = Any()

        /** Hears each request before it is answered, by what it asks, and says how it goes. */
        @Volatile
        var asked: (String) -> Goes = { Goes.WELL }

        abstract fun fs(clock: () -> Long): RemoteFs

        /** Puts [version] at [path]: another file in its place, or [over] what is there, whoever reads it. */
        abstract fun put(path: String, version: Version, over: Boolean)
        abstract fun delete(path: String)
        abstract fun move(from: String, to: String)

        /** True when a file written over in place is noticed by who reads it. */
        open val noticesOver = true

        /** True when listings tell how long a file is. */
        open val sized = true

        /** True when files are read at any position. */
        open val ranges = true

        /** True when the app reaches it over the network. */
        open val online = true

        /** Drops every connection. */
        open fun drop() {}

        /** What keeps the server from being at rest with no book open; null when nothing does. */
        open fun busy(): String? = null
    }

    private class Dav(private val dir: File, r: Random, id: String, seed: Long, private val server: FakeDavServer = FakeDavServer(dir)) : Served(server.share(id)) {
        /** Whether the lengths of files sent whole are left out. */
        private val lengthless = r.nextInt(5) == 0
        override val ranges = r.nextInt(3) > 0

        // Where neither listings nor answers tell a length, nothing can be read.
        override val sized = lengthless || r.nextInt(5) > 0
        private var made: DavFs? = null

        init {
            server.ranges = ranges
            server.sizes = sized
            server.freshFiles = r.nextInt(4) == 0
            // Drawn apart: the worlds of the fixed seeds stay as they are.
            when (Random(seed + 1).nextInt(6)) {
                0 -> server.sentTime = { null }
                1 -> server.sentTime = { it.lastModified() + 7_200_000 }
            }
            server.around = { request, answer ->
                val file = request.method == "GET"
                when (asked("${request.method} ${request.path} ${request.getHeader("Range").orEmpty()}")) {
                    Goes.WELL -> synchronized(lock, answer).also { if (lengthless && file && " 200 " in it.status) it.leaveOutLength() }
                    Goes.BEFORE -> lost()
                    Goes.AFTER -> synchronized(lock, answer).let { lost() }
                    Goes.SHORT -> synchronized(lock, answer).cut()
                    Goes.ERROR -> MockResponse().setResponseCode(if (file) 500 else 503)
                }
            }
        }

        override fun fs(clock: () -> Long): RemoteFs = DavFs(share).also { made = it }

        override fun put(path: String, version: Version, over: Boolean) = File(dir, path).let {
            it.writeBytes(version.bytes)
            check(it.setLastModified(version.modified))
        }

        override fun delete(path: String) = check(File(dir, path).delete())

        override fun move(from: String, to: String) = check(File(dir, from).renameTo(File(dir, to)))

        override fun busy(): String? = made?.let { fs ->
            listOf("calls", "inputs").firstNotNullOfOrNull { name ->
                val all = field(DavFs::class.java, name, fs) as Collection<*>
                synchronized(all) { all.size }.takeIf { it > 0 }?.let { "$it $name" }
            }
        }

        override fun close() = server.close()
    }

    private class Smb(
        private val dir: File, r: Random, id: String, private val files: FakeSmbFiles = FakeSmbFiles(dir),
        private val server: FakeSmbServer = FakeSmbServer(listOf(if (r.nextBoolean()) FakeSmbServer.SMB_2_1 else FakeSmbServer.SMB_3_0_2), sessions = { FakeSmbServer.Answer() }, files = files)
    ) : Served(Share(id, "Share", SharePath("127.0.0.1", server.port, "books", ""), "user", "secret")) {
        override val noticesOver = false

        init {
            server.around = { label, answer ->
                when (asked(label)) {
                    Goes.WELL -> synchronized(lock, answer)
                    Goes.BEFORE -> null
                    Goes.AFTER, Goes.SHORT -> synchronized(lock, answer).let { null }
                    Goes.ERROR -> FakeSmbFiles.Reply(FakeSmbServer.STATUS_INSUFF_SERVER_RESOURCES)
                }
            }
        }

        override fun fs(clock: () -> Long): RemoteFs = SmbFs(share, clock, schedule = { _, _ -> })

        override fun put(path: String, version: Version, over: Boolean) = File(dir, path).let {
            if (it.exists() && !over) files.replace(path, version.bytes, version.modified) else it.writeBytes(version.bytes)
            check(it.setLastModified(version.modified))
        }

        override fun delete(path: String) = files.delete(path)

        override fun move(from: String, to: String) = files.move(from, to)

        override fun drop() = server.dropAll()

        override fun busy(): String? = files.handles.takeIf { it > 0 }?.let { "$it files open on the server" }

        override fun close() {
            server.close()
            awaitUntil("the server's connections to end") { server.live == 0 }
        }
    }

    /** A folder another app serves: its files are read as they lie on the device. */
    private class Docs(private val dir: File, r: Random, id: String, provider: FolderDocsProvider = FolderDocsProvider.serve(dir)) :
        Served(Share(id, "Docs", DocTree(provider.treeUri().toString()), "", "")) {
        override val noticesOver = false
        override val online = false
        override val sized = r.nextInt(4) > 0

        init {
            Remotes.resolver = ApplicationProvider.getApplicationContext<Application>().contentResolver
            provider.sizes = sized
            provider.shown = { file ->
                asked("list ${file.name}")
                file.name
            }
        }

        override fun fs(clock: () -> Long): RemoteFs = Remotes.connect(share)

        override fun put(path: String, version: Version, over: Boolean) = File(dir, path).let {
            it.writeBytes(version.bytes)
            check(it.setLastModified(version.modified))
        }

        override fun delete(path: String) = check(File(dir, path).delete())

        override fun move(from: String, to: String) = check(File(dir, from).renameTo(File(dir, to)))

        override fun close() {}
    }

    /** A catalog whose first list names every book. */
    private class Opds(base: File, r: Random, private val web: FakeWeb = FakeWeb(), private val site: FakeOpds = FakeOpds(web)) : Served(CatalogShare.share()) {
        override val ranges = r.nextInt(3) > 0

        /** The lengths a list gives are not relied on. */
        override val sized = false
        private val lengthless = r.nextInt(4) == 0
        private val tellsLengths = r.nextInt(3) > 0
        private val store = File(base, "store")
        private val files = TreeMap<String, Version>()

        init {
            web.on(HOST, "/opds") {
                answer("list") {
                    val books = files.map { (path, v) ->
                        val file = site.file("/f/$path", if (path.endsWith("cbz")) "application/zip" else "application/x-cbr", length = v.bytes.size.toLong().takeIf { tellsLengths })
                        site.book("urn:$path", path.substringBeforeLast('.'), file, updated = Instant.ofEpochMilli(v.modified).toString())
                    }
                    MockResponse().setHeader("Content-Type", FakeOpds.ATOM).setBody(site.document("Books", books.joinToString("")))
                }
            }
        }

        private fun answer(what: String, give: () -> MockResponse): MockResponse = when (asked(what)) {
            Goes.WELL -> synchronized(lock, give)
            Goes.BEFORE -> lost()
            Goes.AFTER -> synchronized(lock, give).let { lost() }
            Goes.SHORT -> synchronized(lock, give).cut()
            Goes.ERROR -> MockResponse().setResponseCode(503)
        }

        private fun file(path: String, request: RecordedRequest): MockResponse {
            val v = files[path] ?: return MockResponse().setResponseCode(404)
            val tag = "\"${v.bytes.size}-${v.modified}\""
            val out = MockResponse().setHeader("ETag", tag).setHeader("Last-Modified", DATE.format(Instant.ofEpochMilli(v.modified)))
            val range = request.getHeader("Range")?.takeIf { ranges && request.getHeader("If-Range").let { it == null || it == tag } }?.removePrefix("bytes=")?.split('-')
            if (range == null) return out.setBody(Buffer().write(v.bytes)).also { if (lengthless) it.leaveOutLength() }
            val from = range[0].toInt()
            if (from >= v.bytes.size) return MockResponse().setResponseCode(416).setHeader("Content-Range", "bytes */${v.bytes.size}")
            val to = minOf(range[1].toIntOrNull() ?: Int.MAX_VALUE, v.bytes.size - 1)
            return out.setResponseCode(206).setHeader("Content-Range", "bytes $from-$to/${v.bytes.size}").setBody(Buffer().write(v.bytes, from, to - from + 1))
        }

        override fun fs(clock: () -> Long): RemoteFs = CatalogFs(site.catalog(), CatalogStore(store, emptyList()))

        override fun put(path: String, version: Version, over: Boolean) {
            files[path] = version
            web.on(HOST, "/f/$path") { request -> answer("GET $path ${request.getHeader("Range").orEmpty()}") { file(path, request) } }
        }

        override fun delete(path: String) {
            files -= path
        }

        override fun move(from: String, to: String) = throw UnsupportedOperationException()

        override fun close() = web.close()

        private companion object {
            const val HOST = "books.example"
            val DATE: DateTimeFormatter = DateTimeFormatter.RFC_1123_DATE_TIME.withZone(ZoneOffset.UTC)
        }
    }

    /** A book open: from [path] as listed at [since], opened from [opened] on. */
    private class Source(val path: String, val source: PageSource, val since: Int, val opened: Int) {
        val pages: Int = source.pageCount
        val read = LinkedHashSet<Version>()

        /** True once its share was made anew: what is open on the one before stays closed. */
        var dead = false
    }

    /** One made-up world and all that happens in it. */
    private inner class Play(seed: Long, private val trace: Boolean = false) : AutoCloseable {
        private val base = tmp.newFolder()
        private val cacheDir = File(base, "cache").apply { mkdirs() }
        private val copiesDir = RemoteCache.dirIn(cacheDir)
        private val served: Served
        private val large: Boolean
        private val catalog: Boolean
        private val root: String

        /** The files there are, by path, and at each path what was there from each moment on. Under the server's lock. */
        private val now = TreeMap<String, Version>()
        private val history = HashMap<String, ArrayList<Pair<Int, Version?>>>()

        /** Where two files of one size and time were: what is kept of one may be taken for the other's from then on. */
        private val twins: MutableSet<String> = ConcurrentHashMap.newKeySet()

        /** Counts the changes on the server. */
        @Volatile
        private var moment = 0
        private val versions = java.util.concurrent.CopyOnWriteArrayList<Version>()
        private var hours = 0

        /** The books as listed last, each with when. */
        private var listed: List<Pair<RemoteFile, Int>> = emptyList()

        /** The paths of a catalog's books, by the names the app gives them. */
        private val names = ConcurrentHashMap<String, String>()
        private val sources = ArrayList<Source>()
        private val asker = Remotes.Asker()

        /** How far the app's clock is ahead of the real one, by what the steps let pass. */
        @Volatile
        private var ahead = 0L

        /** True since a copy may have been trimmed as it was read, where that can't be deleted (Windows): it goes as it is trimmed again. */
        private var pinned = false

        /** True while the rules let nothing reach the server. */
        private var blocked = false

        // The step under way, the book it is about, and what crosses it.
        @Volatile
        private var step = Step(Op.LIST, 0)

        @Volatile
        private var aim: String? = null
        private val requests = AtomicInteger()
        private val fired = AtomicBoolean()

        /** What was asked in this step. */
        @Volatile
        private var labels = ConcurrentLinkedQueue<String>()

        @Volatile
        private var down = false

        /** Opens as the step ends: what a server that never answers waits for. */
        @Volatile
        private var over = CountDownLatch(0)

        /** Copies and folders of kept pages in use, by path. */
        @Suppress("UNCHECKED_CAST")
        private val held = field(RemoteCache::class.java, "writing", RemoteCache) as MutableMap<String, Int>

        init {
            val r = Random(seed)
            val dir = File(base, "share").apply { mkdirs() }
            val id = "w${worlds++}"
            served = when (r.nextInt(8)) {
                0, 1, 2 -> Smb(dir, r, id)
                3, 4, 5 -> Dav(dir, r, id, seed)
                6 -> Opds(base, r)
                else -> Docs(dir, r, id)
            }
            catalog = served is Opds
            large = r.nextInt(6) == 0
            root = "/net/${served.share.id}"
            BookIds.reset()
            BookIds.hasher = Xxh3Port
            Remotes.serve(listOf(served.share)) { served.fs(::time) }
            Remotes.clock = ::time
            Remotes.answerMs = ANSWER_MS
            // A world that failed may have left some.
            synchronized(held) { held.clear() }
            if (!catalog) for (folder in listOf("A", "B")) File(dir, folder).mkdirs()
            repeat(r.nextInt(2, 5)) { add(r) }
            served.asked = ::asked
        }

        private fun time() = System.nanoTime() / 1_000_000 + ahead

        override fun close() {
            over.countDown()
            served.asked = { Goes.WELL }
            sources.forEach { runCatching { it.source.close() } }
            rest()
            served.close()
            base.walkBottomUp().forEach { it.delete() }
        }

        // ---------------------------------------------------------------- the server's side

        /** Page [i] of version [no]: a JPEG by its first bytes, then what it is, then [length] bytes of its own. */
        private fun page(no: Int, i: Int, length: Int): ByteArray =
            byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), i.toByte(), (no shr 24).toByte(), (no shr 16).toByte(), (no shr 8).toByte(), no.toByte()) + Random(no * 100 + i).nextBytes(length)

        /** A new version of a [kind] of file, its pages as long as those of [like] when given. */
        private fun version(kind: Kind, r: Random, like: Version? = null, modified: Long? = null): Version {
            val no = versions.size
            val lengths = like?.pages?.map { it.size - 8 }
                ?: List(if (kind == Kind.IMAGE) 1 else r.nextInt(3, 7)) { if (large) r.nextInt(500_000, 1_500_000) else r.nextInt(4_000, 90_000) }
            val pages = lengths.mapIndexed { i, n -> page(no, i, n) }
            val entries = pages.mapIndexed { i, bytes -> Fixtures.entry("%02d.jpg".format(i + 1), bytes) }.toTypedArray()
            val inner = if (kind == Kind.NESTED) listOf(entries.copyOfRange(0, 2), entries.copyOfRange(2, entries.size)).map { stored(*it) } else emptyList()
            val bytes = when (kind) {
                Kind.ZIP -> stored(*entries)
                Kind.NESTED -> stored(*inner.mapIndexed { i, it -> Fixtures.entry("Part ${i + 1}.cbz", it) }.toTypedArray())
                Kind.DEFLATED -> Fixtures.zipBytes(*entries)
                Kind.SOLID_RAR -> Fixtures.rar5Bytes(*entries, solid = true)
                Kind.RAR -> Fixtures.rar4Bytes(*entries)
                Kind.TAR -> Fixtures.tarBytes(*entries)
                Kind.SOLID_7Z -> Fixtures.solidSevenZip(File(base, "made.cb7"), *entries).readBytes()
                Kind.IMAGE -> pages[0]
            }
            val time = modified ?: (FIRST_TIME + ++hours * 3_600_000L * if (r.nextInt(5) == 0) -1 else 1)
            return Version(no, kind, pages, bytes, time, inner).also { versions += it }
        }

        private fun stored(vararg entries: Pair<String, ByteArray>): ByteArray {
            val out = ByteArrayOutputStream()
            ZipOutputStream(out).use { zip ->
                for ((name, content) in entries) {
                    zip.putNextEntry(ZipEntry(name).apply {
                        method = ZipEntry.STORED
                        size = content.size.toLong()
                        crc = CRC32().apply { update(content) }.value
                        time = FIRST_TIME
                    })
                    zip.write(content)
                }
            }
            return out.toByteArray()
        }

        /** True when nothing the server tells of [a] is other of [b]. */
        private fun alike(a: Version, b: Version) = a.modified == b.modified && (!served.sized || a.bytes.size == b.bytes.size)

        private fun became(path: String, version: Version?) {
            if (version == null) now -= path else now[path] = version
            moment++
            val all = history.getOrPut(path) { ArrayList() }
            if (version != null && all.any { (_, it) -> it != null && it !== version && alike(it, version) }) {
                twins += path
            }
            all += moment to version
        }

        private fun nameOf(what: String, kind: Kind) = "$what-${kind.name.lowercase().replace('_', '-')}.${kind.ext}"

        private fun add(r: Random) {
            val kind = if (catalog) listOf(Kind.ZIP, Kind.DEFLATED, Kind.SOLID_RAR, Kind.RAR).random(r) else (Kind.entries + Kind.SOLID_RAR).random(r)
            val path = (if (catalog) "" else if (r.nextBoolean()) "A/" else "B/") + nameOf("Book${r.nextInt(1, 5)}", kind)
            synchronized(served.lock) { if (path !in now) version(kind, r).let { served.put(path, it, over = false); became(path, it) } }
        }

        /** Another program changes something on the server, mostly what is at [aim]; nothing where that can't be done now. */
        private fun change(how: Fault, r: Random, aim: String?): Unit = synchronized(served.lock) {
            val path = aim?.takeIf { it in now && r.nextInt(5) > 0 } ?: now.keys.randomOrNull(r) ?: return
            val v = now.getValue(path)
            // Files read as they lie on the device can only be written over there while they are open.
            val open = served is Docs && (sources.isNotEmpty() || step.fault != Fault.NONE)
            when (how) {
                Fault.REPLACE -> {
                    val same = r.nextInt(3) > 0
                    val new = version(v.kind, r, like = v.takeIf { same }, modified = v.modified.takeIf { r.nextInt(8) == 0 })
                    val read = served is Docs && (sources.any { it.path == path } || step.fault != Fault.NONE)
                    val over = read || r.nextInt(4) == 0
                    served.put(path, new, over)
                    became(path, new)
                    if (over && !served.noticesOver) {
                        v.writtenOver = true
                        new.wroteOver = true
                    }
                }
                Fault.DELETE -> if (!open) {
                    served.delete(path)
                    became(path, null)
                }
                Fault.RENAME -> {
                    val to = path.substringBeforeLast('/') + "/" + nameOf("Moved${r.nextInt(3)}", v.kind)
                    if (!open && !catalog && to !in now) {
                        served.move(path, to)
                        became(path, null)
                        became(to, v)
                    }
                }
                else -> if (!open && !catalog) {
                    served.move("A", "C")
                    served.move("B", "A")
                    served.move("C", "B")
                    val before = now.toMap()
                    val after = before.entries.associate { (p, it) -> (if (p.startsWith("A/")) "B/" else "A/") + p.substring(2) to it }
                    for (p in before.keys + after.keys) became(p, after[p])
                }
            }
        }

        /** How the next request goes, asked for [what]. */
        private fun asked(what: String): Goes {
            // Letting go of a file asks for nothing.
            if (what.startsWith("close ")) return if (down) Goes.BEFORE else Goes.WELL
            val at = requests.getAndIncrement()
            labels += what
            if (down) return Goes.BEFORE
            val s = step
            // Another app that never answers can't be told from one that is slow.
            if (s.fault == Fault.HANG && !served.online) return Goes.WELL
            if (s.fault == Fault.HANG && at >= s.at) {
                fired.set(true)
                over.await()
                return Goes.BEFORE
            }
            if (s.fault == Fault.NONE || at < s.at || s.fault == Fault.SHORT && !(what.startsWith("GET") || what.startsWith("read")) || !fired.compareAndSet(false, true)) return Goes.WELL
            when (s.fault) {
                Fault.BEFORE -> return Goes.BEFORE
                Fault.AFTER -> return Goes.AFTER
                Fault.SHORT -> return Goes.SHORT
                Fault.ERROR -> return Goes.ERROR
                // As a disk waking up; the server's time, which nothing here waits for.
                Fault.SLOW -> over.await(SLOW_MS, TimeUnit.MILLISECONDS)
                Fault.DOWN -> {
                    down = true
                    return Goes.BEFORE
                }
                Fault.CLEAR -> clear()
                else -> change(s.fault, Random(s.n + 7), aim)
            }
            return Goes.WELL
        }

        // ---------------------------------------------------------------- the app's side

        fun run(steps: List<Step>) {
            if (trace) println("${served.javaClass.simpleName}${if (served.ranges) "" else " without ranges"}${if (large) ", large" else ""}: $now")
            for (s in steps) {
                begin(s)
                try {
                    act(s, Random(s.n))
                } finally {
                    if (trace) println("$s about $aim${if (fired.get()) ", crossed" else ""}: ${labels.toList()}")
                    end()
                }
                check()
                if (s.fault != Fault.NONE && fired.get()) again(Random(s.n + 1))
            }
            finish()
        }

        private fun begin(s: Step) {
            requests.set(0)
            labels = ConcurrentLinkedQueue()
            fired.set(false)
            over = CountDownLatch(1)
            aim = null
            if (File.separatorChar == '\\' && (sources.isNotEmpty() || s.op !in setOf(Op.LIST, Op.FETCH, Op.LIMIT, Op.TRIM))) pinned = true
            if (s.fault == Fault.HANG) Remotes.answerMs = HANG_MS
            step = s
        }

        /** The server is well again, and time enough passed for the app to try it anew. */
        private fun end() {
            tallied("${step.op} requests at most${if (large) ", large" else ""}${if (down) ", gone" else ""}", requests.get())
            if (fired.get()) count("crossed by ${step.fault}")
            step = Step(Op.LIST, 0)
            down = false
            over.countDown()
            Remotes.answerMs = ANSWER_MS
            ahead += Remotes.QUIET_MS + 1_000
            if (requests.get() > if (large) 6 * STORM else STORM) throw Broken("storm", "${requests.get()} requests: ${labels.toList()}")
        }

        private fun count(what: String): Unit = synchronized(tally) { tally.merge(what, 1, Int::plus) }

        private fun tallied(what: String, most: Int): Unit = synchronized(tally) { tally.merge(what, most, ::maxOf) }

        /** Runs [work], each on a thread of its own, all at once; one that never ends fails. */
        private fun <T> together(vararg work: () -> T): List<Result<T>> {
            val running = work.map { block -> threads.submit(Callable { Remotes.askingAs(asker) { block() } }) }
            return running.map { job ->
                try {
                    Result.success(job.get(LIVENESS_S, TimeUnit.SECONDS))
                } catch (e: TimeoutException) {
                    val stacks = Thread.getAllStackTraces().values.filter { all -> all.any { "minty.emanata" in it.className } }.joinToString("\n\n") { it.take(24).joinToString("\n") }
                    throw Broken("waits for ever", "$step, ${labels.toList()}\n$stacks")
                } catch (e: ExecutionException) {
                    val cause = e.cause!!
                    if (cause is Broken) throw cause
                    if (cause !is IOException) throw Broken("crash ${cause.javaClass.simpleName}", cause.stackTraceToString().lines().take(16).joinToString("\n"))
                    Result.failure(cause)
                }
            }
        }

        /** True for a file Windows gives nobody as it is being renamed. */
        private fun passing(e: Throwable) = File.separatorChar == '\\' && e is java.io.FileNotFoundException && "used by another process" in e.message.orEmpty()

        private fun traceOf(e: Throwable) = "$step, asked ${labels.toList()}; $aim: ${history[aim]}\n" + e.stackTraceToString().lines().take(18).joinToString("\n")

        /** [block] on a thread of the app's; whether it had to go well, [must] says once it ended. */
        private fun <T> one(what: String, must: () -> Boolean, block: () -> T): T? {
            val result = together(block).single()
            result.exceptionOrNull()?.let { e -> if (!passing(e) && must()) throw Broken("$what fails though all is well", traceOf(e)) }
            count(what + if (result.isSuccess) "" else " failed")
            return result.getOrNull()
        }

        /** True when nothing crossed the step under way, nor holds the app back. */
        private fun well() = step.fault == Fault.NONE && !blocked

        /** True when what is at [path] has been there since [moment]. */
        private fun still(path: String, moment: Int) = synchronized(served.lock) { path in now && history.getValue(path).last().first <= moment }

        private fun act(s: Step, r: Random) {
            when (s.op) {
                Op.LIST -> list { well() }
                Op.OPEN -> open(r, s.n)
                Op.READ -> pick(r)?.let { read(it, List(r.nextInt(1, 4)) { r.nextInt(1000) }) }
                Op.RUN -> pick(r)?.let { read(it, List(it.pages) { i -> i }) }
                Op.TWO -> two(r)
                Op.BESIDE -> beside(r)
                Op.CLOSE -> pick(r)?.let(::shut)
                Op.CLOSE_UNDER -> pick(r)?.let { source ->
                    together({ repeat(source.pages) { i -> readPage(source, i) } }, { source.source.close() })
                    sources -= source
                }
                Op.FETCH -> file(r)?.let { (file, since) ->
                    val at = moment
                    val copy = one("fetch", { well() && still(path(file), at) && fits(file) }) { RemoteCache.fetch(file, cacheDir).takeIf(File::isFile)?.readBytes() ?: NOTHING }
                    copy?.takeIf { it !== NOTHING }?.let { whole(it, path(file), since, "copy") }
                }
                Op.COPY -> file(r)?.let { (file, since) ->
                    val at = moment
                    one("whole stream", { well() && still(path(file), at) }) { Remotes.wholeStream(file.path).use { it.readBytes() } }?.let { whole(it, path(file), since, "stream") }
                }
                Op.TRIM -> RemoteCache.trim(copiesDir, if (r.nextBoolean()) 0 else 150_000)
                Op.CLEAR -> clear()
                Op.LIMIT -> {
                    RemoteCache.limitBytes = listOf(250_000L, 600_000L, 2_000_000L, RemoteCache.DEFAULT_LIMIT_BYTES).random(r)
                    RemoteCache.trim(copiesDir)
                }
                Op.RULES -> rules(r.nextInt(5))
                Op.THRIFTY -> RemoteChannel.thrifty = !RemoteChannel.thrifty
                Op.MEMORY -> RemoteChannel.trim()
                Op.EDIT -> {
                    Remotes.changed(null)
                    sources.forEach { it.dead = true }
                }
                Op.REPLACE -> change(Fault.REPLACE, r, sources.randomOrNull(r)?.path)
                Op.RENAME -> change(Fault.RENAME, r, sources.randomOrNull(r)?.path)
                Op.SWAP -> change(Fault.SWAP, r, null)
                Op.DELETE -> change(Fault.DELETE, r, sources.randomOrNull(r)?.path)
                Op.ADD -> add(r)
                Op.DROP -> served.drop()
            }
            if (blocked && requests.get() > 0) throw Broken("asks against the rules", "$step: ${labels.toList()}")
        }

        private fun rules(way: Int) {
            CatalogShare.metered(way in 1..2)
            NetPolicy.rules = when (way) {
                1 -> NetRules(meteredNone = true)
                3 -> NetRules(slow = emptySet(), metered = emptySet())
                else -> NetRules()
            }
            blocked = way == 1 && served.online
            // What was asked for ahead just before still arrives.
            if (blocked) awaitUntil("reads under way to end") { Thread.getAllStackTraces().values.none { all -> all.any { it.className.startsWith(RemoteChannel::class.java.name) } } }
        }

        /** As the user clearing the cache. */
        private fun clear() {
            RemoteCache.trim(copiesDir, 0)
            FileEnds.clear()
            BookIds.clear()
        }

        private fun path(file: File) = if (catalog) names.getValue(file.name) else file.path.removePrefix("$root/")

        /** Lists every book, as the library does; false when that failed. */
        private fun list(must: () -> Boolean): Boolean {
            val since = moment
            if (catalog) {
                val books = one("list", must) { Remotes.catalog(served.share.id) { it.page(OpdsCatalog.FIRST) } } ?: return false
                val key = books.folder?.key.orEmpty()
                listed = books.entries.filterIsInstance<CatalogEntry.Book>().map {
                    names[it.book.name] = it.book.identity.removePrefix("urn:")
                    Remotes.file("$root/$key/${it.book.name}") as RemoteFile to since
                }
                return true
            }
            val all = one("list", must) { listOf("A", "B").flatMap { Remotes.list("$root/$it") } } ?: return false
            listed = all.map { it to since }
            synchronized(served.lock) {
                val told = all.map { path(it) }.toSet()
                if (since == moment && told != now.keys) throw Broken("listed wrong", "$told, not ${now.keys}")
            }
            return true
        }

        /** A book listed, as its row in the library holds it or by its path alone, with when it was. */
        private fun file(r: Random): Pair<RemoteFile, Int>? {
            if (listed.isEmpty()) list { well() }
            val (file, since) = listed.randomOrNull(r) ?: return null
            aim = path(file)
            return if (r.nextBoolean()) file to since else Remotes.file(file.path) as RemoteFile to since
        }

        private fun pick(r: Random): Source? = (sources.randomOrNull(r) ?: open(r))?.also { aim = it.path }

        /** Whether what must be fetched whole of [file] fits the cache. */
        private fun fits(file: File): Boolean = synchronized(served.lock) { now[path(file)]?.let { it.bytes.size <= RemoteCache.limitBytes } == true }

        /** True for a book that is fetched whole before it is read. */
        private fun fetched(file: File) = !served.ranges || file.name.endsWith(Kind.IMAGE.ext)

        /** Opens a book; [how] tells whether its folder is listed anew before, and its ID found first. */
        private fun open(r: Random, how: Int = r.nextInt(100_000)): Source? {
            while (sources.size >= MAX_OPEN) shut(sources[how % sources.size])
            if (how % 3 == 0 && !list { well() }) return null
            val (file, since) = file(r) ?: return null
            return opened(file, since, byId = how % 5 > 1)?.also { sources += it }
        }

        private fun mustOpen(file: File, from: Int) = well() && still(path(file), from) && !gapped(path(file), from) && (!fetched(file) || fits(file))

        private fun opened(file: RemoteFile, since: Int, byId: Boolean): Source? {
            val from = moment
            return one("open", { mustOpen(file, from) }) { openNow(file, since, byId) }
        }

        /** Opens [file], its ID found first [byId], as the reader does; only its [cover], as a thumbnail does. */
        private fun openNow(file: RemoteFile, since: Int, byId: Boolean, cover: Boolean = false): Source {
            val from = moment
            val path = path(file)
            if (byId) BookIds.find(file)?.let { id ->
                if (!gapped(path, since) && allowed(path, since).none { it.id == id }) throw Broken("wrong Book ID", "$path since $since: ${history[path]}")
            }
            return Source(path, if (cover) PageSources.openCover(file, "UTF-8", cacheDir) else PageSources.open(file, "UTF-8", cacheDir), since, from).also {
                if (it.pages == 0) {
                    it.source.close()
                    throw IOException("No pages")
                }
            }
        }

        private fun shut(source: Source) {
            source.source.close()
            sources -= source
        }

        /** What was at [path] at any time from [since] on, and what can't be told from that. */
        private fun allowed(path: String, since: Int): List<Version> = synchronized(served.lock) {
            val all = history[path].orEmpty()
            val sure = listOfNotNull(all.lastOrNull { it.first <= since }?.second) + all.filter { it.first > since }.mapNotNull { it.second }
            sure + all.mapNotNull { it.second }.filter { v -> v !in sure && sure.any { alike(it, v) } }
        }

        /** True when what is at [path] became another since [since] in a way its reader can't notice. */
        private fun gapped(path: String, since: Int) = path in twins || allowed(path, since).any { it.writtenOver || it.wroteOver && it.kind in KEPT }

        /** Checks [bytes], given as page [index] of [source]; one that says it has not all its pages may count them otherwise. */
        private fun checkPage(source: Source, index: Int, bytes: ByteArray) {
            if (gapped(source.path, source.since)) return
            if (source.source.incomplete) {
                if (mustRead(source)) throw Broken("incomplete though all is well", "${source.path}: ${source.pages} pages, ${history[source.path]}")
                return
            }
            val told = if (bytes.size < 8) -1 else (4..7).fold(0) { no, i -> no shl 8 or (bytes[i].toInt() and 0xFF) }
            val version = versions.getOrNull(told) ?: throw Broken("no page", "${source.path} page $index: ${bytes.size} bytes of nothing known; ${history[source.path]}")
            val page = version.pages.getOrNull(index)
            if (page == null || !page.contentEquals(bytes)) {
                val other = page?.indices?.firstOrNull { it >= bytes.size || page[it] != bytes[it] }
                throw Broken("torn page", "${source.path} page $index of $version: ${bytes.size} bytes, not ${page?.size}, other from $other on; ${history[source.path]}")
            }
            if (allowed(source.path, source.since).none { it === version }) throw Broken("old page", "${source.path} page $index of $version, listed at ${source.since}: ${history[source.path]}")
            synchronized(source.read) {
                source.read += version
                if (source.read.any { !alike(it, version) }) throw Broken("mixed book", "${source.path} page $index: ${source.read}; ${history[source.path]}")
            }
        }

        private fun readPage(source: Source, index: Int) = checkPage(source, index, source.source.pageBytes(index) ?: throw IOException("Nothing read"))

        private fun mustRead(source: Source) = well() && !source.dead && still(source.path, source.opened) && !gapped(source.path, source.since)

        private fun read(source: Source, pages: List<Int>) {
            aim = source.path
            one("read", { mustRead(source) }) { pages.forEach { readPage(source, it % source.pages) } }
        }

        /** Two readers at once, of one book or of two. */
        private fun two(r: Random) {
            val a = file(r) ?: return
            val b = if (r.nextInt(3) > 0) a else file(r) ?: return
            val from = moment
            val order = List(2) { List(r.nextInt(1, 6)) { r.nextInt(1000) } }
            val results = together(*listOf(a, b).mapIndexed { i, (file, since) ->
                { openNow(file, since, byId = i == 0).let { source -> source.source.use { order[i].forEach { readPage(source, it % source.pages) } } } }
            }.toTypedArray())
            // One may be fetched while the other lets go of its copy: together they must fit.
            val fit = listOf(a, b).all { !fetched(it.first) } || RemoteCache.limitBytes == RemoteCache.DEFAULT_LIMIT_BYTES
            results.forEachIndexed { i, result ->
                val e = result.exceptionOrNull() ?: return@forEachIndexed count("two")
                if (fit && !passing(e) && mustOpen(listOf(a, b)[i].first, from)) throw Broken("two at once fail though all is well", traceOf(e))
                count("two failed")
            }
        }

        /** A thumbnail and the facts of a book made while pages are read, perhaps of the same one. */
        private fun beside(r: Random) {
            val source = pick(r) ?: return
            val (file, since) = (if (r.nextBoolean()) listed.firstOrNull { path(it.first) == source.path } else null) ?: file(r) ?: return
            val path = path(file)
            aim = path
            val from = moment
            val results = together(
                { repeat(source.pages) { i -> readPage(source, i) } },
                { openNow(file, since, byId = true, cover = true).let { cover -> cover.source.use { readPage(cover, 0) } } },
                {
                    val pages = BookFactsReader.read(file, "UTF-8", cacheDir).pages
                    if (!catalog && !gapped(path, since) && allowed(path, since).none { it.pages.size == pages || it.kind == Kind.NESTED && pages < 0 }) throw Broken("wrong facts", "$path: $pages pages, ${history[path]}")
                }
            )
            val inPlace = mustOpen(file, from) && served.ranges
            val must = listOf(mustRead(source), inPlace && !fetched(file), inPlace && !catalog)
            results.forEachIndexed { i, result ->
                val e = result.exceptionOrNull() ?: return@forEachIndexed count(BESIDE[i])
                if (must[i] && !passing(e)) throw Broken("${BESIDE[i]} fails though all is well", traceOf(e))
                count(BESIDE[i] + " failed")
            }
        }

        /** Checks [bytes], given as the whole file at [path] listed at [since]. */
        private fun whole(bytes: ByteArray, path: String, since: Int, what: String) {
            if (gapped(path, since)) return
            val version = versions.firstOrNull { it.bytes.contentEquals(bytes) } ?: throw Broken("torn $what", "$path, ${bytes.size} bytes: ${history[path]}")
            if (allowed(path, since).none { it === version }) throw Broken("old $what", "$path is $version, listed at $since: ${history[path]}")
        }

        // ---------------------------------------------------------------- the rules

        /** Between steps: what the app keeps, and what it holds. */
        private fun check() {
            if (sources.isEmpty()) comes("bytes ahead still counted", { "${RemoteChannel.aheadBytes}" }) { RemoteChannel.aheadBytes == 0L }
            if (Remotes.silentFor(asker) > 0) throw Broken("counted requests", "an asker still waits")
            val holding = synchronized(held) { held.toMap() }
            if (sources.isEmpty() && holding.isNotEmpty()) throw Broken("held for nobody", "${holding.keys.map { File(it).name }}")
            val copies = copiesDir.listFiles().orEmpty().toList()
            val kept = RemoteCache.pagesIn(cacheDir).listFiles().orEmpty().toList()
            val unsure = twins.isNotEmpty() || versions.any { it.writtenOver }
            for (f in copies) {
                if (f.name.endsWith(".part")) throw Broken("a part left", f.name)
                if (twins.isEmpty() && versions.none { it.bytes.size.toLong() == f.length() && it.bytes.contentEquals(f.readBytes()) }) throw Broken("torn copy kept", "${f.name}, ${f.length()} bytes")
            }
            for (dir in kept) {
                val of = ArrayList<Version>()
                for (f in dir.listFiles().orEmpty()) {
                    if (f.name.endsWith(".part")) throw Broken("a part left", f.name)
                    val index = f.name.toIntOrNull() ?: throw Broken("a stray file", f.name)
                    if (unsure) continue
                    val bytes = f.readBytes()
                    of += versions.firstOrNull { v -> v.pages.getOrNull(index)?.contentEquals(bytes) == true } ?: throw Broken("torn page kept", "${dir.name}/$index")
                }
                if (of.distinct().size > 1) throw Broken("kept pages mixed", "$of")
            }
            for (f in NestedArchives.dirIn(cacheDir).listFiles().orEmpty()) {
                if (f.name.endsWith(".part")) throw Broken("a part left", f.name)
                if (!unsure && versions.none { v -> v.inner.any { it.contentEquals(f.readBytes()) } }) throw Broken("torn archive kept", f.name)
            }
            if (pinned && sources.isEmpty()) {
                RemoteCache.trim(copiesDir)
                pinned = false
            }
            val total = if (pinned) 0L else (copies + kept).filter { it.path !in holding }.sumOf { f -> f.walk().filter { it.isFile }.sumOf { it.length() } }
            if (total > RemoteCache.limitBytes) throw Broken("over the limit", "$total of ${RemoteCache.limitBytes}: ${(copies + kept).map { "${it.name.take(8)} ${it.length()}" }}")
        }

        /** The server well again, a book is listed, opened and read, all of it as it is now. */
        private fun again(r: Random) {
            begin(Step(Op.LIST, 0))
            if (!blocked && list { true }) listed.randomOrNull(r)?.let { (file, since) ->
                if (!fetched(file) || fits(file)) opened(file, since, byId = r.nextBoolean())?.let { source ->
                    read(source, List(source.pages) { it })
                    source.source.close()
                }
            }
            end()
            check()
        }

        /** All let go of and everything allowed, every book reads as it is now, and nothing stays behind. */
        private fun finish() {
            begin(Step(Op.LIST, 0))
            sources.toList().forEach(::shut)
            rules(0)
            RemoteCache.limitBytes = RemoteCache.DEFAULT_LIMIT_BYTES
            list { true }
            for ((file, since) in listed) {
                val v = synchronized(served.lock) { now[path(file)] } ?: continue
                val source = opened(file, since, byId = true) ?: continue
                if (source.pages != v.pages.size && path(file) !in twins) throw Broken("other pages in the end", "${path(file)}: ${source.pages} of $v")
                read(source, List(source.pages) { it })
                source.source.close()
            }
            if (listed.map { path(it.first) }.toSet() != now.keys) throw Broken("listed wrong", "${listed.map { it.first.path }}, not ${now.keys}")
            end()
            check()
            RemoteCache.trim(copiesDir, 0)
            NestedArchives.trim(NestedArchives.dirIn(cacheDir), 0)
            val left = copiesDir.list().orEmpty().toList() + RemoteCache.pagesIn(cacheDir).list().orEmpty() + NestedArchives.dirIn(cacheDir).list().orEmpty()
            if (left.isNotEmpty()) throw Broken("left in the cache", "$left")
            comes("never at rest", { "${served.busy()}" }) { served.busy() == null }
        }

        /** Waits for [done], which must come: [rule] is broken when it does not. */
        private fun comes(rule: String, what: () -> String, done: () -> Boolean) = try {
            Waits.poll(rule, REST_MS, {}, done)
        } catch (e: AssertionError) {
            throw Broken(rule, what())
        }
    }

    private companion object {
        val SEEDS = listOf(6L, 8L, 11L, 12L, 16L, 18L, 24L, 30L, 40L, 49L, 56L, 57L, 65L, 69L)
        const val STEPS = 24

        /** A multiple of this and 1 more opens a book as it was listed, its ID not asked for ([Play.open]). */
        const val AS_LISTED = 15
        const val SHRINK_MS = 60_000L
        const val TRIES = 3
        const val MAX_OPEN = 3
        const val LIVENESS_S = 60L
        const val REST_MS = 10_000L
        const val ANSWER_MS = 10_000L
        const val HANG_MS = 250L
        const val SLOW_MS = 15L

        /** More requests than any step needs with books of ordinary length. */
        const val STORM = 100
        const val FIRST_TIME = 1_600_000_000_000L
        val BESIDE = listOf("read beside", "cover", "facts")
        val NOTHING = ByteArray(0)

        /** Those whose parts are kept as they are read in place. */
        val KEPT = setOf(Kind.SOLID_RAR, Kind.SOLID_7Z, Kind.NESTED)

        /** Counts the worlds made, each share an ID of its own. */
        var worlds = 0

        fun lost(): MockResponse = MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)

        fun MockResponse.cut(): MockResponse = setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)

        fun MockResponse.leaveOutLength() {
            getBody()?.let { setChunkedBody(it, 32 * 1024) }
        }

        fun field(of: Class<*>, name: String, on: Any?): Any? = of.getDeclaredField(name).apply { isAccessible = true }.get(on)
    }
}
