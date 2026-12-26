package minty.emanata.ai

import android.app.Application
import android.content.ComponentCallbacks2
import android.graphics.Bitmap
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import minty.emanata.compact.PageWork
import minty.emanata.compact.UpscaleWork
import minty.emanata.compact.UpscaledPages
import minty.emanata.data.Prefs
import minty.emanata.files.FileWork
import minty.emanata.reader.PageSource
import minty.emanata.reader.Target
import minty.emanata.testing.FakeJxl
import minty.emanata.testing.awaitUntil
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.util.Collections
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/** A job's AI beside a reader's ([JobAi], [AiTurns]), on the engine's own lock: the reader's pages go first, the job's models closed for them. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class JobAiTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Application>()
    private lateinit var prefs: Prefs
    private lateinit var models: ModelStore
    private val upscale = ModelCatalog.byId(ModelCatalog.DEFAULT_UPSCALE)!!
    private val chain = UpscaleChain(listOf(upscale))
    private val now = AtomicLong(1_000_000)
    private val turns = AiTurns(clock = now::get)
    private var stop: Fallback? = null
    private var saving = false
    private var measuring = false

    /** The memory a model of the job's may take now, and the most it ever may. */
    private var memory = Long.MAX_VALUE
    private var most = Long.MAX_VALUE

    /** The reader's own heat, and whether the job's model fails on pages of the book's size. */
    private var readerStop: Fallback? = null
    private var fails = false

    /** The bytes a model's run holds per input pixel; 0: not counted. */
    private var heavy = 0L

    /** What each side's models did, in order: `job opens`, `reader runs`... once each in a row. */
    private val log = Collections.synchronizedList(ArrayList<String>())

    /** Runs as a tile of a side's model starts, given how many it ran on its page. */
    private var onTile: (who: String, tile: Int) -> Unit = { _, _ -> }

    /** Runs as a side's model being opened is run on a probe, given how many it ran before. */
    private var onProbe: (who: String, probe: Int) -> Unit = { _, _ -> }

    private fun say(what: String) = synchronized(log) { if (log.lastOrNull() != what) log += what }

    private fun runtime(who: String) = object : InferenceRuntime {
        override val available = true
        override fun gpu(): GpuInfo? = null
        override fun open(files: ModelFiles, gpu: Boolean, threads: Int, fp16: Boolean): TileModel? {
            if (gpu) return null
            say("$who opens")
            val inner = FakeModel(onGpu = false, bytesPerPixel = heavy, onClose = { say("$who closes") })
            var tiles = 0
            var probes = 0
            return object : TileModel by inner {
                override fun run(src: Bitmap, input: Box, dst: Bitmap?, crop: Box?, dx: Int, dy: Int): Dims? {
                    // Probes run on small noise, pages into a whole page's output.
                    if (dst != null && dst.height == 2 * PAGE_H) {
                        say("$who runs")
                        onTile(who, tiles++)
                        if (fails) return null
                    } else {
                        onProbe(who, probes++)
                    }
                    return inner.run(src, input, dst, crop, dx, dy)
                }
            }
        }
    }

    private lateinit var reader: ReaderAi
    private lateinit var job: JobAi

    @Before
    fun setUp() {
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        prefs = Prefs(context)
        prefs.aiEnabled = true
        models = ModelStore(tmp.newFolder("models"))
        models.dir(upscale).mkdirs()
        for (f in upscale.files) {
            RandomAccessFile(File(models.dir(upscale), f.name), "rw").use { it.setLength(f.bytes) }
            File(models.dir(upscale), f.name + ModelStore.STAMP).writeText(f.sha256)
        }
        reader = ReaderAi(prefs, { null }, models, store(), runtime("reader"), { readerStop }, {}, threads = 2, turns = turns)
        val thread = OneThread("test-job")
        val ai = ReaderAi(prefs, { null }, models, store(), runtime("job"), { stop }, {}, threads = 2, thread = { thread.later(it) }, memory = { memory }, mostMemory = { most })
        job = JobAi(ai, thread, turns, { stop }, { saving }) { measuring }
    }

    @After
    fun tearDown() {
        onTile = { _, _ -> }
        job.close()
        reader.close()
    }

    private fun store() = ProcessedStore(tmp.newFolder(), PngPageCodec, { it.run() })

    private fun page(): Bitmap = Bitmap.createBitmap(PAGE_W, PAGE_H, Bitmap.Config.ARGB_8888).apply { eraseColor(0xFF884422.toInt()) }

    private val file by lazy { ByteArrayOutputStream().also { page().compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray() }

    private val book = object : PageSource {
        override val pageCount = 1
        override fun pageSize(index: Int) = intArrayOf(PAGE_W, PAGE_H)
        override fun loadPage(index: Int, target: Target) = page()
        override fun close() {}
    }

    /** The reader's page made, on the calling thread as its worker. */
    private fun read(canceled: () -> Boolean = { false }) = reader.enhance(book, 0, Target(PAGE_W * 2, PAGE_H * 2), PAGE_W * 2, PAGE_H * 2, canceled = canceled)

    @Test
    fun aReadersPageStopsTheJobsWithinATileAndRunsWithItsModelsClosed() {
        val midway = CountDownLatch(1)
        val asked = CountDownLatch(1)
        var tiles = 0
        onTile = { who, tile ->
            if (who == "job") {
                tiles = tile + 1
                if (tile == 1) {
                    midway.countDown()
                    // The tile under way as the reader asks.
                    asked.await(10, TimeUnit.SECONDS)
                    awaitUntil("the reader to go first") { turns.readerFirst }
                }
            }
        }
        var first: Upscaled? = null
        val working = thread { first = job.upscale(file, chain) { false } }
        assertTrue(midway.await(20, TimeUnit.SECONDS))
        asked.countDown()
        assertTrue(read() is AiOutcome.Done)
        working.join(20_000)
        assertTrue("$first", first is Upscaled.Paused)
        assertEquals("no tile after the one under way", 2, tiles)
        assertEquals(listOf("job opens", "job runs", "job closes", "reader opens", "reader runs"), log.toList())

        // Not begun again between two of the reader's pages.
        onTile = { _, _ -> }
        assertEquals(FileWork.Pause.READER, job.waitsFor())
        assertTrue(job.upscale(file, chain) { false } is Upscaled.Paused)
        assertEquals("reader runs", log.last())
        now.addAndGet(AiTurns.QUIET_MS)
        assertEquals("longer, a page just thrown away", FileWork.Pause.READER, job.waitsFor())
        now.addAndGet(AiTurns.QUIET_MS)
        assertNull(job.waitsFor())
        val made = job.upscale(file, chain) { false } as Upscaled.Made
        assertEquals(2 * PAGE_W, made.bitmap.width)
    }

    @Test
    fun modelsTheJobHoldsBetweenTwoPagesCloseForTheReaderToo() {
        assertTrue(job.upscale(file, chain) { false } is Upscaled.Made)
        log.clear()
        assertTrue(read() is AiOutcome.Done)
        assertEquals(listOf("job closes", "reader opens", "reader runs"), log.toList())
    }

    @Test
    fun bothWantingTheEngineAtOnceNeverWaitForEachOther() {
        repeat(8) { round ->
            val start = CountDownLatch(1)
            val outcomes = Collections.synchronizedList(ArrayList<Any>())
            val threads = listOf(
                thread { start.await(); outcomes += job.upscale(file, chain) { false } },
                thread { start.await(); outcomes += read() }
            )
            start.countDown()
            for (t in threads) t.join(30_000)
            assertTrue("round $round", threads.none { it.isAlive })
            assertEquals(1, outcomes.count { it is AiOutcome.Done })
            now.addAndGet(AiTurns.QUIET_MS)
        }
    }

    @Test
    fun aMovingReaderIsWaitedOutBetweenTiles() {
        val touched = java.util.concurrent.atomic.AtomicBoolean(false)
        val motion = { touched.get() }
        turns.watch(motion)
        val ran = java.util.concurrent.atomic.AtomicInteger()
        val midway = CountDownLatch(1)
        onTile = { _, tile ->
            ran.set(tile + 1)
            if (tile == 1) {
                touched.set(true)
                midway.countDown()
            }
        }
        var made: Upscaled? = null
        val working = thread { made = job.upscale(file, chain) { false } }
        assertTrue(midway.await(20, TimeUnit.SECONDS))
        Thread.sleep(200)
        assertEquals("held", 2, ran.get())
        touched.set(false)
        working.join(20_000)
        assertTrue(made is Upscaled.Made)
        turns.unwatch(motion)
        touched.set(true)
        assertFalse("watched no more", turns.moving)
    }

    @Test
    fun pagesThrownAwayForASteadyReaderMakeTheJobWaitLongerUntilOneIsFinished() {
        fun quiet(): Long {
            turns.began { false }
            turns.ended()
            val from = now.get()
            while (turns.readerFirst) now.addAndGet(1_000)
            return now.get() - from
        }
        val base = AiTurns.QUIET_MS
        assertEquals(base, quiet())
        val waits = List(5) {
            // Thrown away by a page of the reader's, midway.
            onTile = { who, tile -> if (who == "job" && tile == 1) thread { turns.began { true } }.join() }
            assertTrue(job.upscale(file, chain) { false } is Upscaled.Paused)
            turns.ended()
            quiet()
        }
        assertEquals(listOf(2 * base, 4 * base, AiTurns.MAX_QUIET_MS, AiTurns.MAX_QUIET_MS, AiTurns.MAX_QUIET_MS), waits)
        onTile = { _, _ -> }
        assertTrue(job.upscale(file, chain) { false } is Upscaled.Made)
        assertEquals("from the start again", base, quiet())
    }

    @Test
    fun aReadersPageStoppedByHeatGoesFirstOnceItHasCooled() {
        fun hot(what: String) {
            assertTrue(what, read() is AiOutcome.Later)
            assertTrue("its slowness may be the job's doing: $what", reader.heldBack())
            readerStop = null
            // Cool again, and the reader's queue not back yet from its longest back-off.
            now.addAndGet(AiQueue.MAX_BACKOFF_MS)
            assertEquals(what, FileWork.Pause.READER, job.waitsFor())
            assertTrue(what, job.upscale(file, chain) { false } is Upscaled.Paused)
        }
        readerStop = Fallback.PAUSED
        hot("before its models open")
        onTile = { who, tile -> if (who == "reader" && tile == 1) readerStop = Fallback.PAUSED }
        hot("midway")
        onTile = { _, _ -> }
        readerStop = Fallback.PAUSED
        assertTrue(read() is AiOutcome.Later)
        readerStop = null
        assertTrue(read() is AiOutcome.Done)
        assertFalse(reader.heldBack())
        now.addAndGet(AiTurns.QUIET_MS)
        assertNull("as after any page", job.waitsFor())
        // Never tried again, its book closed: not waited for without end.
        readerStop = Fallback.PAUSED
        assertTrue(read() is AiOutcome.Later)
        now.addAndGet(2 * AiQueue.MAX_BACKOFF_MS)
        assertNull(job.waitsFor())
        // With no job under way, heat is the chain's own.
        job.close()
        assertTrue(read() is AiOutcome.Later)
        assertFalse(reader.heldBack())
    }

    @Test
    fun aCalibrationStopsThePageAndIsWaitedOut() {
        onTile = { _, tile -> if (tile == 1) measuring = true }
        assertTrue(job.upscale(file, chain) { false } is Upscaled.Paused)
        assertEquals("nothing of it left to skew timings", "job closes", log.last())
        assertEquals(FileWork.Pause.CALIBRATION, job.waitsFor())
        log.clear()
        assertTrue(job.upscale(file, chain) { false } is Upscaled.Paused)
        assertTrue(log.isEmpty())
        measuring = false
        assertNull(job.waitsFor())
        onTile = { _, _ -> }
        assertTrue(job.upscale(file, chain) { false } is Upscaled.Made)
    }

    @Test
    fun aJobCanceledOrStoppedForAReaderWhileItsModelOpensEndsWithinARun() {
        var canceled = false
        var last = 0
        fun during(stop: () -> Unit) {
            log.clear()
            onProbe = { who, probe ->
                if (who == "job") last = probe
                if (who == "job" && probe == 3) stop()
            }
        }
        during { canceled = true }
        assertThrows(CancellationException::class.java) { job.upscale(file, chain) { canceled } }
        assertEquals("no run after the one under way", 3, last)
        assertEquals(listOf("job opens", "job closes"), log.toList())

        during { thread { turns.began { true } }.join() }
        assertTrue(job.upscale(file, chain) { false } is Upscaled.Paused)
        assertEquals(3, last)
        assertEquals(listOf("job opens", "job closes"), log.toList())
        turns.ended()
        now.addAndGet(2 * AiTurns.QUIET_MS)

        during { measuring = true }
        assertTrue(job.upscale(file, chain) { false } is Upscaled.Paused)
        assertEquals(3, last)
        measuring = false
        onProbe = { _, _ -> }
        assertTrue(job.upscale(file, chain) { false } is Upscaled.Made)
    }

    @Test
    fun aModelShortOfMemoryIsNeverGivenUpUnlessTheDeviceHasTooLittle() {
        memory = 0
        var time = 0L
        val waits = ArrayList<FileWork.Pause?>()
        val work = UpscaleWork(job, FakeJxl(), UpscaledPages(tmp.newFolder()), chain, paused = { waits += it }, clock = { time }, sleep = {
            time += it
            if (time > 60 * 60_000) memory = most
        })
        assertEquals("jxl", work.make(file).ext)
        assertTrue("an hour of it: $time", time > 60 * 60_000 && waits.size > 20)
        assertEquals(setOf(FileWork.Pause.MEMORY, null), waits.toSet())
        job.letGo()
        // Short now, and it needs more than there ever is.
        memory = 0
        most = 1
        assertEquals(Fallback.UNOPENED, (job.upscale(file, chain) { false } as Upscaled.Failed).why)
    }

    @Test
    fun aModelRefusedWithAllMemoryFreeIsNotWaitedFor() {
        // Its smallest tile passes what a tile may take, not what a model may.
        heavy = 80L shl 10
        memory = 1L shl 30
        most = 1L shl 30
        assertEquals(Fallback.UNOPENED, (job.upscale(file, chain) { false } as Upscaled.Failed).why)
    }

    @Test
    fun aPageTheModelFailsOnIsToldFromAModelThatNoLongerWorks() {
        var time = 0L
        fun work() = UpscaleWork(job, FakeJxl(), UpscaledPages(tmp.newFolder()), chain, clock = { time }, sleep = { time += it })
        fails = true
        assertTrue("the plain page tried in its place is made", assertThrows(PageWork.Unconverted::class.java) { work().make(file) }.broken)
        fails = false
        assertEquals("jxl", work().make(file).ext)
    }

    @Test
    fun aJobsPagesTeachTheReaderNoPageTime() {
        val times = PageTimes.of(context).apply { clear() }
        val ai = ReaderAi.forJob(context, { null }) { it.run() }
        assertTrue(ai.learn(upscale, 1_500_000, RunStats(1, 1, longArrayOf(60_000), 60_000)))
        assertNull("it may work with the app away, several times slower", times.pageMs(upscale))
        ai.close()
    }

    @Test
    fun heatAndBatterySaverAreToldApartAndACancelIsNoPause() {
        stop = Fallback.PAUSED
        assertEquals(FileWork.Pause.HEAT, job.waitsFor())
        saving = true
        assertEquals(FileWork.Pause.SAVER, job.waitsFor())
        assertTrue(job.upscale(file, chain) { false } is Upscaled.Paused)
        stop = null
        assertNull(job.waitsFor())
        // Hot in the middle of a page.
        onTile = { _, tile -> if (tile == 1) stop = Fallback.PAUSED }
        assertTrue(job.upscale(file, chain) { false } is Upscaled.Paused)
        stop = null
        onTile = { _, _ -> }
        assertThrows(CancellationException::class.java) { job.upscale(file, chain) { true } }
    }

    @Test
    fun lettingGoClosesTheModelsUntilTheNextPage() {
        assertTrue(job.upscale(file, chain) { false } is Upscaled.Made)
        job.letGo()
        assertEquals("job closes", log.last())
        assertTrue(job.upscale(file, chain) { false } is Upscaled.Made)
        assertEquals(listOf("job opens", "job runs", "job closes", "job opens", "job runs"), log.toList())
        JobAi.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)
        assertEquals("only the app's own job hears trims", "job runs", log.last())
    }

    @Test
    fun aReaderCanceledWhileItWaitsForTheJobStopsWaiting() {
        val holding = CountDownLatch(1)
        assertTrue(turns.take { holding.countDown() })
        var canceled = false
        val waiting = thread { turns.began { canceled } }
        assertTrue("asked to let go", holding.await(10, TimeUnit.SECONDS))
        assertFalse("not taken while the reader goes first", turns.take {})
        assertTrue(waiting.isAlive)
        canceled = true
        waiting.join(5_000)
        assertFalse(waiting.isAlive)
        turns.ended()
        assertTrue("quiet for a while", turns.readerFirst)
        now.addAndGet(AiTurns.QUIET_MS)
        assertFalse(turns.readerFirst)
    }

    private companion object {
        const val PAGE_W = 300
        const val PAGE_H = 450
    }
}
