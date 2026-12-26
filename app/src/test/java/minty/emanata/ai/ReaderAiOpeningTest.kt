package minty.emanata.ai

import android.app.Application
import android.content.ComponentCallbacks2
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import minty.emanata.data.BookId
import minty.emanata.data.Prefs
import minty.emanata.reader.PageSource
import minty.emanata.reader.Target
import minty.emanata.testing.idleUntil
import minty.emanata.util.AppDispatchers
import org.junit.After
import org.junit.Assert.assertEquals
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
import java.io.File
import java.io.RandomAccessFile
import java.util.Collections
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Models opening as the reader turns pages, closes, changes its chain or loses its memory; every run of a model takes [RUN_MS] on a clock of the test's own. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ReaderAiOpeningTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Application>()
    private lateinit var prefs: Prefs
    private lateinit var models: ModelStore
    private lateinit var ai: ReaderAi
    private lateinit var tiles: TileChoices
    private val turns = AiTurns()
    private val upscale = ModelCatalog.byId(ModelCatalog.DEFAULT_UPSCALE)!!
    private val target = Target(40, 60)

    @Volatile
    private var now = 0L

    /** The runs of all models so far, and what hears each as it starts, by its number since [fresh]. */
    @Volatile
    private var runs = 0

    @Volatile
    private var onRun: (Int) -> Unit = {}

    /** Each model opened: its file and engine, and the models themselves. */
    private val opened: MutableList<String> = Collections.synchronizedList(ArrayList())
    private val made: MutableList<FakeModel> = Collections.synchronizedList(ArrayList())

    private fun model(scale: Int, onGpu: Boolean) = FakeModel(scale = scale, reach = 1, onGpu = onGpu, onRun = {
        now += RUN_MS
        onRun(++runs)
    }).also { made += it }

    /** Opens the default upscaler at 2x, a model whose file name says 4x at 4x, others at 1x. */
    private val runtime = object : InferenceRuntime {
        override val available = true
        override fun gpu() = GpuInfo("Test GPU", 2048, Fp16Modes.ALL, Long.MAX_VALUE)
        override fun open(files: ModelFiles, gpu: Boolean, threads: Int, fp16: Boolean): TileModel {
            val name = files.param.name
            opened += "$name ${if (gpu) "GPU" else "CPU"}"
            return model(if ("4x" in name) 4 else if ("2x" in name || files.param.parentFile == models.dir(upscale)) 2 else 1, gpu)
        }
    }

    private val shaders = FakeShaders(make = { model(it.scale, true) })

    private val book = object : PageSource {
        override val bookKey = "id:${BookId(0xaa).hex}"
        override val pageCount = PAGES
        override fun pageSize(index: Int) = intArrayOf(30, 45)
        override fun pageName(index: Int) = "p$index.png"
        override fun loadPage(index: Int, target: Target): Bitmap = Bitmap.createBitmap(30, 45, Bitmap.Config.ARGB_8888).apply { eraseColor(0xFF884422.toInt()) }
        override fun close() {}
    }

    @Before
    fun setUp() {
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        prefs = Prefs(context)
        prefs.aiEnabled = true
        models = ModelStore(tmp.newFolder("models"))
        install(upscale)
        fresh()
    }

    @After
    fun tearDown() {
        onRun = {}
        ai.close()
        runBlocking(ai.worker) {}
    }

    /** A reader with nothing open, nothing known of this device's tile sizes and no page kept. */
    private fun fresh(limits: PageLimits = PageLimits()) {
        if (::ai.isInitialized) ai.close()
        tiles = TileChoices(tmp.newFolder())
        ai = ReaderAi(
            prefs, { null }, models, ProcessedStore(tmp.newFolder(), PngPageCodec, { it.run() }), runtime, { null }, {}, threads = 2, limits = limits,
            clock = { now }, shaders = shaders, tiles = tiles, engines = EngineTiming(cpuClock = { now }), turns = turns
        )
        runBlocking(ai.worker) {}
        runs = 0
        opened.clear()
        made.clear()
    }

    private fun install(m: CatalogModel) {
        models.dir(m).mkdirs()
        for (f in m.files) {
            RandomAccessFile(File(models.dir(m), f.name), "rw").use { it.setLength(f.bytes) }
            File(models.dir(m), f.name + ModelStore.STAMP).writeText(f.sha256)
        }
    }

    /** Page [index] through the reader's AI on its thread; null when it was canceled. */
    private fun page(index: Int, held: () -> Boolean = { false }, canceled: () -> Boolean = { false }): AiOutcome? = runBlocking(ai.worker) {
        try {
            ai.enhance(book, index, target, 40, 60, held = held, canceled = canceled)
        } catch (e: CancellationException) {
            null
        }
    }

    /** Turns past page 0 in run [at] of its model's opening, as [also] happens; the runs started after it. */
    private fun turnedAt(at: Int, also: () -> Unit = {}): Int {
        var turned = false
        onRun = { n ->
            if (n == at) {
                turned = true
                also()
            }
        }
        assertEquals("page 0 canceled in run $at", null, page(0) { turned })
        assertTrue("run $at reached", turned)
        onRun = {}
        return runs - at
    }

    /** Runs of the opening's stages: its CPU probe, its tiles' timing, its GPU checks. */
    private val stages = listOf(3, 20, 60)

    @Test
    fun aReaderTurningFasterThanItsModelOpensSeesEveryPageButTheFirst() {
        val took = ArrayList<Long>()
        val done = (0 until PAGES).filter { i ->
            val shown = now
            (page(i) { now - shown >= TURN_MS } is AiOutcome.Done).also { took += now - shown }
        }
        assertEquals((1 until PAGES).toList(), done)
        assertTrue("opening takes longer than a page is up: $took", took.first() > TURN_MS)
        assertEquals("opened once", listOf("CPU", "GPU"), opened.map { it.substringAfterLast(' ') })
        val choice = tiles.get("Test GPU|fp16|${TileTuning.keyOf(upscale.fingerprint)}")
        assertEquals("its tile sizes timed once, and kept", 1, choice.timings)
        assertTrue("pages explore them: $choice", choice.exploring)
    }

    @Test
    fun turnsThroughTheQueueStartNoSecondOpeningAndTheLastPageIsMade() {
        val main = Handler(Looper.getMainLooper())
        val scope = CoroutineScope(SupervisorJob() + AppDispatchers.main)
        val delivered = ArrayList<Int>()
        val busy = ArrayList<Boolean>()
        val queue = AiQueue<Int>(
            scope, ai.worker, { key, canceled, started -> ai.enhance(book, key, target, 40, 60, models = started, canceled = canceled) },
            { key, _ -> delivered += key }, busy = { busy += it }
        )
        var read = 0
        var shown = now
        onRun = {
            // The reader turns three times while the model opens, flipping past the second page: none is wanted there.
            if (now - shown >= TURN_MS / 4 && read < 3) {
                val turned = CountDownLatch(1)
                main.post {
                    shown = now
                    queue.want(if (++read == 2) emptyList() else listOf(read))
                    turned.countDown()
                }
                assertTrue(turned.await(20, TimeUnit.SECONDS))
            }
        }
        try {
            queue.want(listOf(read))
            idleUntil("the page read last delivered") { 3 in delivered && !queue.working }
            assertEquals(listOf(3), delivered)
            assertEquals("opened once", 2, opened.size)
            assertEquals("models at work throughout", listOf(true, false), busy)
        } finally {
            queue.release()
            scope.cancel()
        }
    }

    @Test
    fun aClosedReaderEndsAnOpeningWithinARun() {
        for (at in stages) {
            fresh()
            assertEquals("runs after closing in run $at", 0, turnedAt(at) { ai.close() })
            assertTrue("closed", made.all { it.closed })
            assertEquals(Fallback.UNOPENED, (page(1) as AiOutcome.Skipped).why)
        }
    }

    @Test
    fun aChainWithoutTheModelEndsItsOpeningAndOneWithItDoesNot() {
        for (at in stages) {
            fresh()
            prefs.setAiModel(AiStep.UPSCALE, null)
            ai.refresh()
            val without = ai.runsFor(book.bookKey)
            prefs.setAiModel(AiStep.UPSCALE, upscale.id)
            ai.refresh()
            assertTrue(upscale.id !in without)
            assertEquals("runs after the change in run $at", 0, turnedAt(at) { ai.closeModels(without) })
            assertTrue("closed", made.all { it.closed })
        }
        fresh()
        assertTrue(turnedAt(stages.first()) { ai.closeModels(ai.runsFor(book.bookKey)) } > 0)
        assertTrue(page(1) is AiOutcome.Done)
        assertEquals("opened once", 2, opened.size)
    }

    @Test
    fun memoryLetGoEndsAnOpeningAndTheNextPageOpensTheModelAgain() {
        for (level in listOf(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN, ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)) for (at in stages) {
            fresh()
            assertEquals("runs after trim $level in run $at", 0, turnedAt(at) { ai.onTrimMemory(level) })
            assertTrue("closed", made.all { it.closed })
            assertTrue(page(1) is AiOutcome.Done)
        }
    }

    @Test
    fun aPageStillWantedKeepsItsOpeningThoughItsModelIsLetGo() {
        onRun = { n -> if (n == stages.first()) ai.closeModels() }
        assertTrue(page(0) is AiOutcome.Done)
        runBlocking(ai.worker) {}
        assertTrue("closed after the page", made.all { it.closed })
    }

    @Test
    fun aPageTurnedPastAsItsModelIsAboutToOpenOpensNothing() {
        var turned = false
        runBlocking(ai.worker) {
            assertThrows(CancellationException::class.java) { ai.enhance(book, 0, target, 40, 60, models = { turned = true }) { turned } }
        }
        assertTrue(turned)
        assertEquals(emptyList<String>(), opened.toList())
        assertTrue(page(1) is AiOutcome.Done)
    }

    /** Puts a cleanup model before the upscaler; the file names of both. */
    private fun chainOfTwo(): Pair<String, String> {
        val cleanup = ModelCatalog.forStep(AiStep.ARTIFACTS).filterIsInstance<CatalogModel>().first { it.scale == 1 }
        prefs.setAiModel(AiStep.ARTIFACTS, cleanup.id)
        install(cleanup)
        fresh()
        fun param(m: CatalogModel) = m.files.first { it.name.endsWith(".param") }.name
        return param(cleanup) to param(upscale)
    }

    @Test
    fun aSecondModelLetGoAsTheFirstOpenedStopsOnceItsPageIsTurnedPast() {
        val (_, second) = chainOfTwo()
        val runsIt = ai.runsFor(book.bookKey)
        // What lets go of the models, and whether the second one still opens to its end.
        val cases = listOf<Pair<() -> Unit, Boolean>>(
            { ai.closeModels() } to false,
            { ai.releaseModels() } to false,
            { ai.closeModels(); ai.closeModels(runsIt) } to false,
            { ai.closeModels(runsIt) } to true
        )
        for ((i, case) in cases.withIndex()) {
            val (letGo, goesOn) = case
            fresh()
            onRun = { n -> if (n == stages.first()) letGo() }
            var at = -1
            assertEquals(null, page(0) { opened.any { second in it }.also { if (it && at < 0) at = runs } })
            runBlocking(ai.worker) {}
            assertEquals("case $i: runs of the second model", goesOn, runs - at > 0)
            assertEquals("case $i: closed", !goesOn, made.all { it.closed })
            onRun = {}
            assertTrue(page(1) is AiOutcome.Done)
        }
    }

    @Test
    fun aSecondModelOfTheChainOpensAcrossATurnToo() {
        val (first, second) = chainOfTwo()
        assertEquals(null, page(0) { opened.isNotEmpty() })
        assertEquals("a page turned past opens nothing more", listOf("$first CPU", "$first GPU"), opened.toList())
        assertEquals(null, page(1) { opened.any { second in it } })
        assertTrue(page(2) is AiOutcome.Done)
        assertEquals("each opened once", listOf("$first CPU", "$first GPU", "$second CPU", "$second GPU"), opened.toList())
    }

    @Test
    fun aTwoXStandInOpensAcrossATurnToo() {
        val four = ModelCatalog.byId("opencomic-ai-upscale-4x-compact-v2")!!
        val two = ModelCatalog.twoX(four)!!
        install(two)
        prefs.setAiModel(AiStep.UPSCALE, four.id)
        fresh(PageLimits(maxOutputPixels = 60L * 90))
        assertEquals(null, page(0) { opened.isNotEmpty() })
        assertTrue(page(1) is AiOutcome.Done)
        assertEquals("opened once", 2, opened.size)
    }

    /** Makes a shader chain the upscaler. */
    private fun shaderChain() {
        val chain = ShaderCatalog.byId("anime4k-a-ul")!!
        models.dir(chain).mkdirs()
        for (f in chain.files) {
            val text = (FakeShaderFiles.UPSCALER + "\n//").toByteArray()
            File(models.dir(chain), f.name).writeBytes(text + ByteArray(f.bytes.toInt() - text.size) { ' '.code.toByte() })
            File(models.dir(chain), f.name + ModelStore.STAMP).writeText(f.sha256)
        }
        prefs.setAiModel(AiStep.UPSCALE, chain.id)
        fresh()
    }

    @Test
    fun aShaderChainOpensAcrossATurnTooAndEndsWithItsReader() {
        shaderChain()
        assertTrue(turnedAt(stages.first()) > 0)
        assertTrue(page(1) is AiOutcome.Done)
        assertEquals("compiled once", 1, made.size)
        fresh()
        assertEquals(0, turnedAt(stages.first()) { ai.close() })
        assertTrue(made.all { it.closed })
    }

    @Test
    fun anOpeningGoesOnByTheReadersMovingNowNotByThePageTurnedPasts() = goesOnByTheReadersMovingNow()

    @Test
    fun soDoesAShaderChains() {
        shaderChain()
        goesOnByTheReadersMovingNow()
    }

    private fun goesOnByTheReadersMovingNow() {
        var moves = 0
        val moving = { moves in 1..5 && moves++ > 0 }
        var asked = 0
        turns.watch(moving)
        try {
            var turned = false
            onRun = { n ->
                if (n == stages.first()) {
                    turned = true
                    moves = 1
                }
            }
            // As the motion of a page list let go of in the middle of a scroll.
            assertEquals(null, page(0, held = { turned && asked++ < 200 }) { turned })
            assertEquals("not asked once turned past", 0, asked)
            assertEquals("timing waited until the reader was still", 6, moves)
        } finally {
            turns.unwatch(moving)
        }
        assertTrue(page(1) is AiOutcome.Done)
    }

    private companion object {
        const val PAGES = 6
        const val RUN_MS = 100L

        /** How long each page is up: time for a page made, less than an opening takes. */
        const val TURN_MS = 4_500L
    }
}
