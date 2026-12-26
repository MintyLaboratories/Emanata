package minty.emanata.ai

import android.app.Application
import android.content.ComponentCallbacks2
import android.graphics.Bitmap
import android.os.Looper
import android.os.PowerManager
import androidx.preference.PreferenceManager
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import minty.emanata.App
import minty.emanata.data.BookId
import minty.emanata.data.HistoryItem
import minty.emanata.data.Library
import minty.emanata.data.Prefs
import minty.emanata.reader.Cancellation
import minty.emanata.reader.Decoders
import minty.emanata.reader.Half
import minty.emanata.reader.PageSource
import minty.emanata.reader.ProcessedDetail
import minty.emanata.reader.Region
import minty.emanata.reader.Scaling
import minty.emanata.reader.Target
import minty.emanata.testing.awaitJob
import minty.emanata.testing.awaitUntil
import minty.emanata.util.CacheFiles
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.RandomAccessFile
import java.time.Duration
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/** The reader's AI: a book's chain, pages made and kept on disk, put off when it must wait, skipped when nothing would change. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ReaderAiTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Application>()
    private lateinit var prefs: Prefs
    private lateinit var models: ModelStore
    private lateinit var ai: ReaderAi
    private val runtime = FakeRuntime()
    private val own = HashMap<BookId, AiPicks>()
    private val ofFolders = HashMap<String, AiPicks>()
    private var stop: Fallback? = null
    private val downloads = ArrayList<String>()

    private val book = BookId(0xaa)
    private val upscale = ModelCatalog.byId(ModelCatalog.DEFAULT_UPSCALE)!!

    @Before
    fun setUp() {
        PreferenceManager.getDefaultSharedPreferences(context).edit().clear().commit()
        prefs = Prefs(context)
        prefs.aiEnabled = true
        models = ModelStore(tmp.newFolder("models"))
        ai = reader()
    }

    @After
    fun tearDown() = ai.close()

    /** The thresholds [ai] reads for each page. */
    private var thresholds = AiThresholds()

    /** Milliseconds on the clock of a reader made by [reader]. */
    private var now = 0L

    /** The screen's ppi a reader made by [reader] reads; 0: unknown, pages judged as they show. */
    private var ppi = 0.0

    /** The store of every reader [reader] makes. */
    private val store by lazy { ProcessedStore(tmp.newFolder(), PngPageCodec, Executor { it.run() }) }

    /** What runs shader chains for every reader [reader] makes. */
    private var shaders: ShaderRuntime = FakeShaders()

    /** Whether battery saver holds AI back, as a reader made by [reader] reads it beside [stop]. */
    private var saving = false

    private fun reader(
        held: HeldModels? = null, runtime: InferenceRuntime = this.runtime, limits: PageLimits = PageLimits(), blocked: (AiModel) -> Boolean = { false },
        store: ProcessedStore = this.store
    ): ReaderAi = ReaderAi(
        prefs, { own[it] }, models, store, runtime,
        { stop }, { downloads += it.id }, threads = 2, limits = limits, clock = { now }, thresholds = { thresholds }, shaders = shaders, ppi = { ppi },
        held = held, saving = { saving }, blocked = blocked, folderPicks = { ofFolders[it] }
    )

    /** Installs [m] with each file a synthetic upscaler (a cleaner at 1x) at the size the catalog says. */
    private fun install(m: ShaderModel) {
        models.dir(m).mkdirs()
        for (f in m.files) {
            val text = ((if (m.scale == 1) FakeShaderFiles.CLEANER else FakeShaderFiles.UPSCALER) + "\n//").toByteArray()
            File(models.dir(m), f.name).writeBytes(text + ByteArray(f.bytes.toInt() - text.size) { ' '.code.toByte() })
            File(models.dir(m), f.name + ModelStore.STAMP).writeText(f.sha256)
        }
    }

    private fun install(m: CatalogModel, into: ModelStore = models) {
        for (f in m.files) {
            into.dir(m).mkdirs()
            RandomAccessFile(File(into.dir(m), f.name), "rw").use { it.setLength(f.bytes) }
            File(into.dir(m), f.name + ModelStore.STAMP).writeText(f.sha256)
        }
    }

    /**
     * A book of [count] pages of [w] x [h], counting full loads, each calling [onLoad] with its
     * index. Pages load at their own size, or with [planned] at the size the target plans (no
     * margins for an auto-crop to find), or with a white [margin] (a share of each side) as a
     * decoder loads them: sampled to a quarter each way, then cropped and fit to the target.
     */
    private class Book(
        val w: Int, val h: Int, override val bookKey: String?, override val isVector: Boolean = false,
        val planned: Boolean = false, val margin: Double = 0.0, val onLoad: (Int) -> Unit = {}
    ) : PageSource {
        val loads = AtomicInteger()
        override val pageCount = 3

        override fun pageSize(index: Int) = intArrayOf(w, h)

        override fun pageName(index: Int) = "p$index.png"

        override fun loadPage(index: Int, target: Target): Bitmap {
            loads.incrementAndGet()
            onLoad(index)
            if (margin > 0) {
                val sw = this.w / 4
                val sh = this.h / 4
                val l = (sw * margin).toInt()
                val t = (sh * margin).toInt()
                val px = IntArray(sw * sh) { i -> if (i % sw in l until sw - l && i / sw in t until sh - t) 0xFF000000.toInt() else -1 }
                val sampled = Bitmap.createBitmap(sw, sh, Bitmap.Config.ARGB_8888).apply { setPixels(px, 0, sw, 0, 0, sw, sh) }
                return Decoders.fit(sampled, target, source = intArrayOf(this.w, this.h))
            }
            val plan = if (planned) target.plan(this.w.toDouble(), this.h.toDouble()) else null
            val w = plan?.width ?: this.w
            val h = plan?.height ?: this.h
            val r = Random(index)
            val px = IntArray(w * h) { 0xFF000000.toInt() or r.nextInt(1 shl 24) }
            return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { setPixels(px, 0, w, 0, 0, w, h) }
        }

        override fun close() {}
    }

    private fun bookOf(w: Int = 30, h: Int = 45, id: BookId = book) = Book(w, h, "id:${id.hex}")

    /** Shows a page at 40 x 60: a 30 x 45 page enlarged. */
    private val target = Target(40, 60)

    @Test
    fun aPageIsMadeAtThePlainPagesSizeThenReadBack() {
        install(upscale)
        val b = bookOf()
        val made = ai.enhance(b, 0, target, 40, 60) { false } as AiOutcome.Done
        assertFalse(made.stored)
        assertEquals(40, made.bitmap.width)
        assertEquals(60, made.bitmap.height)
        assertFalse(made.bitmap.isMutable)
        assertEquals(1, b.loads.get())
        val again = ai.enhance(b, 0, target, 40, 60) { false } as AiOutcome.Done
        assertTrue(again.stored)
        assertEquals("read back, not decoded", 1, b.loads.get())
    }

    @Test
    fun aOneXModelOnAPageShownReducedAtFitHandsBackItsOutputAtThatSize() {
        val cleanup = ModelCatalog.forStep(AiStep.ARTIFACTS).first { it.scale == 1 }
        prefs.setAiModel(AiStep.ARTIFACTS, cleanup.id)
        prefs.setAiModel(AiStep.UPSCALE, null)
        install(cleanup)
        val oneX = FakeRuntime(make = { gpu, _ -> FakeModel(scale = 1, reach = 1, onGpu = gpu) })
        ai.close()
        ai = reader(runtime = oneX)
        // 90 x 135 shown at 60 x 90: two thirds of its side, above the cleanup handle, fewer pixels than the page.
        val b = bookOf(90, 135)
        val made = ai.enhance(b, 0, Target(60, 90), 60, 90) { false } as AiOutcome.Done
        assertEquals(60, made.bitmap.width)
        assertEquals(90, made.bitmap.height)
        assertTrue("the model ran on the page", oneX.opened.any { (it as FakeModel).runs.get() > 0 })
        assertNull("nothing left out at fit", ai.note(b, 0)!!.why)
        assertEquals(emptyList<AiModel>(), ai.note(b, 0)!!.small)
        val back = ai.enhance(b, 0, Target(60, 90), 60, 90) { false } as AiOutcome.Done
        assertTrue("read back at fit too", back.stored)
        assertTrue(back.bitmap.sameAs(made.bitmap))
    }

    @Test
    fun aPageMadeKeepsTheModelsFullSizeOutputAsItsDetailAndAPageReadBackTheOneKeptOnDisk() {
        install(upscale)
        val b = bookOf()
        val s = upscale.scale
        assertNull("none unless asked for", (ai.enhance(b, 0, target, 40, 60) { false } as AiOutcome.Done).detail)
        val other = bookOf(id = BookId(0xcc))
        // Zoomed in: its details are kept on disk.
        ai.zoomed(other, 0)
        val told = ArrayList<Long>()
        val made = ai.enhance(other, 0, target, 40, 60, making = { told += it }, detailBytes = Long.MAX_VALUE) { false } as AiOutcome.Done
        val detail = made.detail!!
        assertTrue(detail is ProcessedDetail)
        assertEquals(30L * s * 45 * s * 4, detail.byteCount)
        assertEquals("told as it was made", setOf(detail.byteCount), told.toSet())
        // A model's output is never sharpened, zoomed in either.
        val whole = Region(0.0, 0.0, 1.0, 1.0)
        val sharp = detail.render(whole, 70, 105, false, Scaling(sharpen = 100))
        val unsharp = detail.render(whole, 70, 105, false, Scaling.DEFAULT)
        assertTrue(pixelsOf(sharp).contentEquals(pixelsOf(unsharp)))
        val output = pixelsOf(detail.render(whole, 30 * s, 45 * s, false))
        detail.release()

        told.clear()
        val back = ai.enhance(other, 0, target, 40, 60, making = { told += it }, detailBytes = Long.MAX_VALUE) { false } as AiOutcome.Done
        assertTrue(back.stored)
        assertEquals("read back, not decoded", 1, other.loads.get())
        assertEquals("nor made", emptyList<Long>(), told)
        (ai.enhance(bookOf(id = BookId(0xcd)), 0, target, 40, 60, making = { told += it }, detailBytes = 1_000) { false } as AiOutcome.Done).detail!!.release()
        assertEquals("within its share", setOf(1_000L), told.toSet())
        val kept = back.detail!!
        assertTrue(kept is ProcessedDetail)
        assertEquals(30L * s * 45 * s * 4, kept.byteCount)
        assertTrue("the model's output exactly", output.contentEquals(pixelsOf(kept.render(whole, 30 * s, 45 * s, false))))
        assertTrue(pixelsOf(kept.render(whole, 70, 105, false, Scaling(sharpen = 100))).contentEquals(pixelsOf(unsharp)))
        kept.release()
        // Within a smaller share: reduced evenly.
        val small = (ai.enhance(other, 0, target, 40, 60, detailBytes = 30L * 45 * 4) { false } as AiOutcome.Done).detail!!
        assertTrue(small.byteCount in 1..30L * 45 * 4)
        assertTrue(small.byteCount >= 25L * 40 * 4)
        small.release()
        assertNull("none unless asked for", (ai.enhance(other, 0, target, 40, 60) { false } as AiOutcome.Done).detail)
        assertEquals(1, other.loads.get())
    }

    @Test
    fun aRemakeMakesAPageKeptOnDiskWithoutItsDetailAgainAndKeepsItsDetailThen() {
        install(upscale)
        val b = bookOf()
        ai.zoomed(b, 0)
        assertFalse((ai.enhance(b, 0, target, 40, 60) { false } as AiOutcome.Done).stored)
        val again = ai.enhance(b, 0, target, 40, 60, detailBytes = Long.MAX_VALUE, remake = true) { false } as AiOutcome.Done
        assertFalse(again.stored)
        assertEquals("decoded and made again", 2, b.loads.get())
        assertEquals(30L * upscale.scale * 45 * upscale.scale * 4, again.detail!!.byteCount)
        again.detail!!.release()
        assertTrue("still kept on disk", (ai.enhance(b, 0, target, 40, 60) { false } as AiOutcome.Done).stored)
        // Its detail kept now: a remake reads both back.
        val third = ai.enhance(b, 0, target, 40, 60, detailBytes = Long.MAX_VALUE, remake = true) { false } as AiOutcome.Done
        assertTrue(third.stored)
        assertEquals("read back, not made", 2, b.loads.get())
        assertEquals(30L * upscale.scale * 45 * upscale.scale * 4, third.detail!!.byteCount)
        third.detail!!.release()
    }

    @Test
    fun aPageKeptWithItsDetailIsReadBackWithNoModelAndOneKeptWithoutItIsNot() {
        install(upscale)
        val b = bookOf()
        ai.zoomed(b, 0)
        assertFalse("nothing kept yet", ai.keepsDetail(b, 0, target, 40, 60))
        assertNull(ai.readBack(b, 0, target, 40, 60, Long.MAX_VALUE))
        ai.enhance(b, 0, target, 40, 60) { false }
        assertFalse("kept without its detail", ai.keepsDetail(b, 0, target, 40, 60))
        assertNull(ai.readBack(b, 0, target, 40, 60, Long.MAX_VALUE))
        (ai.enhance(b, 0, target, 40, 60, detailBytes = Long.MAX_VALUE, remake = true) { false } as AiOutcome.Done).detail!!.release()
        assertTrue(ai.keepsDetail(b, 0, target, 40, 60))
        val back = ai.readBack(b, 0, target, 40, 60, Long.MAX_VALUE)!!
        assertTrue(back.stored)
        assertEquals(40, back.bitmap.width)
        assertEquals("read back, not decoded", 2, b.loads.get())
        val detail = back.detail!!
        assertTrue(detail is ProcessedDetail)
        assertEquals(30L * upscale.scale * 45 * upscale.scale * 4, detail.byteCount)
        detail.render(Region(0.0, 0.0, 1.0, 1.0), 10, 15, false)
        detail.release()
    }

    @Test
    fun aKeptPageIsReadBackOffTheModelsThreadWithItsDetailAndPageInfo() {
        install(upscale)
        val b = bookOf()
        assertNull("not kept", ai.readKept(b, 0, target, 40, 60, Long.MAX_VALUE) { false })
        assertNull("nor said to be read back", ai.note(b, 0))
        assertTrue("no model opened", runtime.opened.isEmpty())
        val made = pixelsOf((ai.enhance(b, 0, target, 40, 60) { false } as AiOutcome.Done).bitmap)
        ai.zoomed(b, 1)
        makeWithDetail(b, 1)
        val opened = runtime.opened.size

        val fresh = reader()
        try {
            assertTrue("a thread of its own", fresh.keptWorker !== fresh.worker)
            fresh.readKept(b, 0, target, 40, 60, Long.MAX_VALUE) { true }
            assertNull("canceled: nothing said of it", fresh.note(b, 0))
            val back = fresh.readKept(b, 0, target, 40, 60, Long.MAX_VALUE) { false }!!
            assertTrue(back.stored)
            assertTrue(made.contentEquals(pixelsOf(back.bitmap)))
            assertNull("kept without its detail", back.detail)
            assertEquals("Page info as when it was made", ai.note(b, 0), fresh.note(b, 0))
            val zoomed = fresh.readKept(b, 1, target, 40, 60, Long.MAX_VALUE) { false }!!
            assertEquals(30L * upscale.scale * 45 * upscale.scale * 4, zoomed.detail!!.byteCount)
            zoomed.detail!!.release()
            assertNull("no detail asked for", fresh.readKept(b, 1, target, 40, 60, 0) { false }!!.detail)
            // Another chain keys other pages.
            prefs.setAiModel(AiStep.UPSCALE, null)
            fresh.refresh()
            assertNull(fresh.readKept(b, 0, target, 40, 60, Long.MAX_VALUE) { false })
            assertEquals("no model opened", opened, runtime.opened.size)
            assertEquals("each page decoded once, to be made", 2, b.loads.get())
        } finally {
            fresh.close()
        }
    }

    @Test
    fun aKeptPageNoLongerWantedStopsDecodingAndStaysKept() {
        install(upscale)
        val b = bookOf()
        assertTrue(ai.enhance(b, 0, target, 40, 60) { false } is AiOutcome.Done)
        // Turned past as its decode starts; the decode looks whether it was, as the JPEG XL one does.
        var turnsPast = true
        var passed = false
        val codec = object : PageCodec by PngPageCodec {
            override fun decode(bytes: ByteArray, width: Int, height: Int, urgent: Boolean): Bitmap? {
                passed = turnsPast
                if (Cancellation.current()()) throw CancellationException("stopped")
                return PngPageCodec.decode(bytes, width, height, urgent)
            }
        }
        val fresh = reader(store = ProcessedStore(store.dir, codec, Executor { it.run() }))
        try {
            assertThrows(CancellationException::class.java) { fresh.readKept(b, 0, target, 40, 60, Long.MAX_VALUE) { passed } }
            assertNull("nothing said of it", fresh.note(b, 0))
            turnsPast = false
            assertNotNull("read back when wanted again", fresh.readKept(b, 0, target, 40, 60, Long.MAX_VALUE) { passed })
        } finally {
            fresh.close()
        }
    }

    @Test
    fun aDetailThatDoesNotReadIsMadeAgainAtTheNextRemake() {
        install(upscale)
        val b = bookOf()
        ai.zoomed(b, 0)
        (ai.enhance(b, 0, target, 40, 60, detailBytes = Long.MAX_VALUE) { false } as AiOutcome.Done).detail!!.release()
        val back = (ai.enhance(b, 0, target, 40, 60, detailBytes = Long.MAX_VALUE) { false } as AiOutcome.Done).detail!!
        val file = store.dir.listFiles()!!.single { it.name.contains(ProcessedStore.DETAIL_MARK + ".") }
        file.writeBytes(file.readBytes().copyOf(40))
        assertTrue(runCatching { back.render(Region(0.0, 0.0, 1.0, 1.0), 10, 15, false) }.isFailure)
        back.release()
        val again = ai.enhance(b, 0, target, 40, 60, detailBytes = Long.MAX_VALUE, remake = true) { false } as AiOutcome.Done
        assertFalse(again.stored)
        assertEquals("made again", 2, b.loads.get())
        again.detail!!.release()
    }

    /** Makes page [index] of [b] with its zoom detail through [reader], letting the detail go once made. */
    private fun makeWithDetail(b: Book, index: Int, reader: ReaderAi = ai) =
        (reader.enhance(b, index, target, 40, 60, detailBytes = Long.MAX_VALUE) { false } as AiOutcome.Done).detail!!.release()

    @Test
    fun aBooksZoomDetailsGoToDiskOnlyOnceItIsZoomedInFromTheHeldOneOnAndInLaterRuns() {
        install(upscale)
        val b = bookOf()
        val held = (ai.enhance(b, 0, target, 40, 60, detailBytes = Long.MAX_VALUE) { false } as AiOutcome.Done).detail!!
        assertFalse("a book never zoomed in keeps none on disk", ai.keepsDetail(b, 0, target, 40, 60))
        assertTrue("its page is kept", ai.stored(b, 0, target, 40, 60))
        val other = bookOf(id = BookId(0xcc))
        makeWithDetail(other, 0)
        ai.zoomed(b, 0)
        assertTrue("the zoomed page's detail still held is written", ai.keepsDetail(b, 0, target, 40, 60))
        held.release()
        makeWithDetail(b, 1)
        assertTrue("and every one made after", ai.keepsDetail(b, 1, target, 40, 60))
        // A detail let go of before the zoom is not written.
        ai.zoomed(other, 0)
        assertFalse(ai.keepsDetail(other, 0, target, 40, 60))
        val unzoomed = bookOf(id = BookId(0xdd))
        makeWithDetail(unzoomed, 0)
        assertFalse("another book keeps none", ai.keepsDetail(unzoomed, 0, target, 40, 60))
        // A later run of the app remembers the zoom.
        ai.close()
        ai = reader(store = ProcessedStore(store.dir, PngPageCodec, Executor { it.run() }))
        makeWithDetail(b, 2)
        assertTrue(ai.keepsDetail(b, 2, target, 40, 60))
    }

    @Test
    fun theZoomDetailsOnDiskNearestThePageReadAreKeptLongest() {
        install(upscale)
        val b = bookOf()
        // The size of a detail on disk, from a book written alike.
        val probe = ProcessedStore(tmp.newFolder(), PngPageCodec, Executor { it.run() })
        val first = reader(store = probe)
        first.zoomed(b, 0)
        for (i in 0..2) makeWithDetail(b, i, first)
        first.close()
        val one = probe.dir.listFiles()!!.filter { it.name.contains(ProcessedStore.DETAIL_MARK + ".") }.maxOf { CacheFiles.onDisk(it) }
        // Details may take half of the store: two of three.
        val small = ProcessedStore(tmp.newFolder(), PngPageCodec, Executor { it.run() }, maxBytes = 5 * one)
        ai.close()
        ai = reader(store = small)
        ai.zoomed(b, 0)
        ai.reading(b, 0)
        for (i in 0..2) makeWithDetail(b, i)
        assertEquals("read at page 0: the last page made, farthest, goes", listOf(0, 1), (0..2).filter { ai.keepsDetail(b, it, target, 40, 60) })
    }

    private fun pixelsOf(b: Bitmap): IntArray = IntArray(b.width * b.height).also { b.getPixels(it, 0, b.width, 0, 0, b.width, b.height) }

    @Test
    fun modelsAreReportedOnceOnlyWhenTheyWorkOnAPage() {
        val b = bookOf()
        var heard = 0
        val count = { heard++; Unit }
        assertTrue(ai.enhance(b, 0, target, 40, 60, models = count) { false } is AiOutcome.Later)
        assertEquals("a model still downloading", 0, heard)
        install(upscale)
        stop = Fallback.PAUSED
        assertTrue(ai.enhance(b, 0, target, 40, 60, models = count) { false } is AiOutcome.Later)
        assertEquals("put off before its models open", 0, heard)
        stop = null
        assertTrue(ai.enhance(b, 0, target, 40, 60, models = count) { false } is AiOutcome.Done)
        assertEquals("once, though the model opened and then ran", 1, heard)
        assertTrue((ai.enhance(b, 0, target, 40, 60, models = count) { false } as AiOutcome.Done).stored)
        assertEquals("read back", 1, heard)
        assertTrue(ai.enhance(bookOf(80, 120, BookId(0xbb)), 0, target, 40, 60, models = count) { false } is AiOutcome.Skipped)
        assertEquals("no model runs at this size", 1, heard)
    }

    @Test
    fun aHotOrSavingDeviceOrAMissingModelPutsPagesOff() {
        val b = bookOf()
        assertTrue(ai.enhance(b, 0, target, 40, 60) { false } is AiOutcome.Later)
        assertEquals("a model missing starts downloading", listOf(upscale.id), downloads)
        install(upscale)
        stop = Fallback.PAUSED
        assertTrue(ai.enhance(b, 0, target, 40, 60) { false } is AiOutcome.Later)
        assertEquals(0, b.loads.get())
    }

    @Test
    fun everyModelMissingStartsAtOnceAndIsListedAsStartedHere() {
        val cleanup = ModelCatalog.forStep(AiStep.ARTIFACTS).first()
        prefs.setAiModel(AiStep.ARTIFACTS, cleanup.id)
        ai.refresh()
        assertTrue(ai.enhance(bookOf(), 0, target, 40, 60) { false } is AiOutcome.Later)
        assertEquals("both asked for, so one dialog can ask for both", setOf(cleanup.id, upscale.id), downloads.toSet())
        assertEquals(setOf(cleanup.id, upscale.id), ai.started.value)
    }

    @Test
    fun modelsMissingAreListedTogetherOnlyOnceEachDownloadWasAskedFor() {
        val cleanup = ModelCatalog.forStep(AiStep.ARTIFACTS).first()
        prefs.setAiModel(AiStep.ARTIFACTS, cleanup.id)
        val listed = ArrayList<Set<String>>()
        lateinit var reader: ReaderAi
        reader = ReaderAi(prefs, { own[it] }, models, store, runtime, { stop }, { listed += reader.started.value }, threads = 2)
        try {
            assertTrue(reader.enhance(bookOf(), 0, target, 40, 60) { false } is AiOutcome.Later)
            assertEquals("none listed while downloads are still being asked for", listOf(emptySet<String>(), emptySet()), listed)
            assertEquals(setOf(cleanup.id, upscale.id), reader.started.value)
        } finally {
            reader.close()
        }
    }

    @Test
    fun aPagePutOffForADownloadOrBatterySaverIsHeldBackButNotOneForHeat() {
        val b = bookOf()
        assertFalse(ai.heldBack())
        assertTrue(ai.enhance(b, 0, target, 40, 60) { false } is AiOutcome.Later)
        assertTrue("a model downloading", ai.heldBack())
        install(upscale)
        stop = Fallback.PAUSED
        assertTrue(ai.enhance(b, 0, target, 40, 60) { false } is AiOutcome.Later)
        assertFalse("heat: the chain's speed", ai.heldBack())
        saving = true
        assertTrue(ai.enhance(b, 0, target, 40, 60) { false } is AiOutcome.Later)
        assertTrue("battery saver", ai.heldBack())
        stop = null
        saving = false
        assertTrue(ai.enhance(b, 0, target, 40, 60) { false } is AiOutcome.Done)
        assertFalse("models ran", ai.heldBack())
    }

    @Test
    fun runsSaysWhetherModelsRunOnAPageOnceItsSizeIsKnown() {
        install(upscale)
        val small = bookOf()
        assertNull("size not read yet", ai.runs(small, 0, target, 40, 60))
        val made = ai.enhance(small, 0, target, 40, 60) { false } as AiOutcome.Done
        made.detail?.release()
        assertEquals("kept on disk", false, ai.runs(small, 0, target, 40, 60))
        // Put off for heat once its size is read: models will run on it.
        stop = Fallback.PAUSED
        assertTrue(ai.enhance(small, 1, target, 40, 60) { false } is AiOutcome.Later)
        assertEquals(true, ai.runs(small, 1, target, 40, 60))
        stop = null
        val large = bookOf(80, 120, BookId(0xbb))
        assertTrue(ai.enhance(large, 0, target, 40, 60) { false } is AiOutcome.Skipped)
        assertEquals("no model at its size", false, ai.runs(large, 0, target, 40, 60))
    }

    @Test
    fun aChainKeyNamesTheChainABookRuns() {
        val b = bookOf()
        val key = ai.chainKey(b)
        assertNotNull(key)
        assertEquals("the same chain", key, ai.chainKey(bookOf(id = BookId(0xbb))))
        assertNull("a vector book runs none", ai.chainKey(Book(30, 45, "id:${book.hex}", isVector = true)))
        val other = ModelCatalog.forStep(AiStep.UPSCALE).first { it.id != upscale.id }
        prefs.setAiModel(AiStep.UPSCALE, other.id)
        ai.refresh()
        assertNotEquals("another model", key, ai.chainKey(b))
    }

    @Test
    fun aShaderChainDownloadsThenRunsOnTheShaderRuntime() {
        val chain = ShaderCatalog.byId("anime4k-a-ul")!!
        prefs.setAiModel(AiStep.UPSCALE, chain.id)
        val shaders = FakeShaders().also { shaders = it }
        val reader = reader()
        try {
            val b = bookOf()
            assertTrue(reader.enhance(b, 0, target, 40, 60) { false } is AiOutcome.Later)
            assertEquals(listOf(chain.id), downloads)
            install(chain)
            val made = reader.enhance(b, 0, target, 40, 60) { false } as AiOutcome.Done
            assertEquals(40, made.bitmap.width)
            assertEquals(60, made.bitmap.height)
            assertEquals("its three files, one chain", 6, shaders.chains.single().programs.size)
            assertTrue("ncnn untouched", runtime.opened.isEmpty())
            assertTrue((reader.enhance(b, 0, target, 40, 60) { false } as AiOutcome.Done).stored)
        } finally {
            reader.close()
        }
    }

    @Test
    fun aRestoreRunsAt1xInArtifactRemovalOnTheShaderRuntime() {
        val restore = ShaderCatalog.byId("anime4k-restore-soft-m")!!
        own[book] = AiPicks.NONE.with(AiStep.ARTIFACTS, restore.id)
        val shaders = FakeShaders().also { shaders = it }
        val reader = reader()
        try {
            val b = bookOf()
            assertTrue(reader.enhance(b, 0, target, 40, 60) { false } is AiOutcome.Later)
            assertEquals(listOf(restore.id), downloads)
            install(restore)
            val made = reader.enhance(b, 0, target, 40, 60) { false } as AiOutcome.Done
            assertEquals(40, made.bitmap.width)
            assertEquals(60, made.bitmap.height)
            val chain = shaders.chains.single()
            assertEquals("its own size out", 1, chain.scale)
            assertEquals(listOf("feature", "clean"), chain.programs.map { it.pass.desc })
            assertTrue("ncnn untouched", runtime.opened.isEmpty())
            assertTrue((reader.enhance(b, 0, target, 40, 60) { false } as AiOutcome.Done).stored)
        } finally {
            reader.close()
        }
    }

    @Test
    fun aShaderChainWithoutAUsableGpuLeavesPagesPlain() {
        val chain = ShaderCatalog.byId("anime4k-upscale-s")!!
        prefs.setAiModel(AiStep.UPSCALE, chain.id)
        install(chain)
        shaders = FakeShaders(available = false)
        val reader = reader()
        try {
            assertEquals(Fallback.UNOPENED, (reader.enhance(bookOf(), 0, target, 40, 60) { false } as AiOutcome.Skipped).why)
            assertEquals(ModelRefusal.RUNTIME, reader.refusal(chain.id))
        } finally {
            reader.close()
        }
    }

    @Test
    fun aPausedReaderStillShowsStoredPagesButMakesNone() {
        install(upscale)
        val b = bookOf()
        assertTrue(ai.enhance(b, 0, target, 40, 60) { false } is AiOutcome.Done)
        stop = Fallback.PAUSED
        assertTrue((ai.enhance(b, 0, target, 40, 60) { false } as AiOutcome.Done).stored)
        assertTrue(ai.enhance(b, 1, target, 40, 60) { false } is AiOutcome.Later)
        assertEquals("page 1 not decoded", 1, b.loads.get())
    }

    @Test
    fun aPageAnUpscalerWouldOnlyShrinkIsSkippedUnread() {
        install(upscale)
        val b = bookOf(80, 120)
        val out = ai.enhance(b, 0, target, 40, 60) { false }
        assertEquals(Fallback.UNNEEDED, (out as AiOutcome.Skipped).why)
        assertEquals(0, b.loads.get())
    }

    @Test
    fun aBooksOwnPicksWinAndAreReadAgainOnRefresh() {
        install(upscale)
        val b = bookOf()
        assertTrue(ai.enhances(b))
        own[book] = AiPicks.NONE
        assertTrue("kept until refreshed", ai.enhances(b))
        ai.refresh()
        assertFalse(ai.enhances(b))
        assertEquals(Fallback.UNNEEDED, (ai.enhance(b, 0, target, 40, 60) { false } as AiOutcome.Skipped).why)
        assertTrue("another book follows the global picks", ai.enhances(bookOf(id = BookId(0xbb))))
        prefs.aiEnabled = false
        ai.refresh()
        assertFalse(ai.enhances(bookOf(id = BookId(0xbb))))
    }

    @Test
    fun vectorBooksAreNotProcessed() {
        install(upscale)
        assertFalse(ai.enhances(Book(30, 45, "id:${book.hex}", isVector = true)))
    }

    @Test
    fun anUpscaleIsUnneededOnlyWhenThePageShowsNoLarger() {
        assertTrue(ReaderAi.unneeded(upscales, target, intArrayOf(80, 120), 40, 60))
        assertFalse(ReaderAi.unneeded(upscales, target, intArrayOf(30, 45), 40, 60))
        assertFalse("a crop to be found may change the size", ReaderAi.unneeded(upscales, target.copy(autoCrop = true), intArrayOf(80, 120), 40, 60))
        assertFalse("the upscale handle lowered", ReaderAi.unneeded(upscales, target, intArrayOf(60, 90), 40, 60, AiThresholds(upscalePct = 50)))
    }

    private val upscales = listOf(upscale)

    @Test
    fun aCleanupOrDescreenIsUnneededAtOrBelowItsHandle() {
        val cleanup = listOf(ModelCatalog.forStep(AiStep.ARTIFACTS).first())
        assertTrue("shown at half its side", ReaderAi.unneeded(cleanup, target, intArrayOf(80, 120), 40, 60))
        assertFalse(ReaderAi.unneeded(cleanup, target, intArrayOf(78, 117), 40, 60))
        assertFalse("always", ReaderAi.unneeded(cleanup, target, intArrayOf(800, 1200), 40, 60, AiThresholds(cleanupPct = AiThresholds.ALWAYS)))
        val descreen = listOf(ModelCatalog.forStep(AiStep.DESCREEN).first())
        assertTrue("shown at a twentieth of its side", ReaderAi.unneeded(descreen, target, intArrayOf(800, 1200), 40, 60))
        assertTrue(ReaderAi.unneeded(cleanup + descreen + upscales, target, intArrayOf(800, 1200), 40, 60))
        assertFalse(ReaderAi.unneeded(descreen, target, intArrayOf(78, 117), 40, 60))
        assertFalse("always", ReaderAi.unneeded(descreen, target, intArrayOf(800, 1200), 40, 60, AiThresholds(cleanupPct = AiThresholds.ALWAYS)))
    }

    @Test
    fun unneededMeasuresAgainstThePagesOwnPixels() {
        // 4000 x 6000 (24 MP) is read whole.
        val size = intArrayOf(4000, 6000)
        assertTrue("75 % of the source", ReaderAi.unneeded(upscales, Target(3000, 4500), size, 3000, 4500))
        assertTrue("55 % of the source", ReaderAi.unneeded(upscales, Target(2200, 3300), size, 2200, 3300))
        assertTrue("110 %, its 2x output past the cap: left out", ReaderAi.unneeded(upscales, Target(4400, 6600), size, 4400, 6600))
        assertFalse("110 % of a 6 MP page", ReaderAi.unneeded(upscales, Target(2200, 3300), intArrayOf(2000, 3000), 2200, 3300))
        assertTrue(
            "at 50 %: 49 % of the source",
            ReaderAi.unneeded(upscales, tablet, intArrayOf(3800, 6000), 1848, 2918, AiThresholds(upscalePct = 50))
        )
    }

    @Test
    fun pageInfoGivesALargePagesReadingSizeInItsOwnPixels() {
        install(upscale)
        ppi = 240.0
        ai.close()
        ai = reader()
        val b = bookOf(3800, 6000)
        // A US page on a 240 ppi tablet: 16.8 cm is 1587 px, smaller than the fit, so read as it fits.
        assertEquals(Fallback.UNNEEDED, (ai.enhance(b, 0, tablet, 1848, 2918) { false } as AiOutcome.Skipped).why)
        val note = ai.note(b, 0)!!
        assertEquals(48.6, note.percent!!, 0.05)
        assertFalse(note.printed)
        assertEquals("judged from its size, never decoded", 0, b.loads.get())
    }

    @Test
    fun aLargePageWhoseCropIsFoundAtItsDecodeIsJudgedAgainstItsOwnPixels() {
        val cleanup = ModelCatalog.forStep(AiStep.ARTIFACTS).first()
        prefs.setAiModel(AiStep.ARTIFACTS, cleanup.id)
        ai.refresh()
        install(cleanup)
        install(upscale)
        // Decoded whole before its crop is known: 49 % of its own side.
        val b = Book(3800, 6000, "id:${book.hex}", planned = true)
        assertEquals(Fallback.UNNEEDED, (ai.enhance(b, 0, tablet.copy(autoCrop = true), 1848, 2918) { false } as AiOutcome.Skipped).why)
        assertEquals("judged once decoded", 1, b.loads.get())
        val note = ai.note(b, 0)!!
        assertEquals(48.6, note.percent!!, 0.05)
        assertEquals("the cleanup too, at the 50 % handle", listOf<AiModel>(cleanup, upscale), note.small)
    }

    @Test
    fun aPageWhoseMarginsAreCroppedAtItsDecodeIsJudgedAgainstItsCrop() {
        val cleanup = ModelCatalog.forStep(AiStep.ARTIFACTS).first()
        prefs.setAiModel(AiStep.ARTIFACTS, cleanup.id)
        ai.refresh()
        install(cleanup)
        install(upscale)
        // 5 % margins: the crop is about 3450 x 5430 of the page's 3800 x 6000, shown 1848 wide: 54 %, not the whole page's 49 %.
        val b = Book(3800, 6000, "id:${book.hex}", margin = 0.05)
        assertTrue(ai.enhance(b, 0, tablet.copy(autoCrop = true), 1848, 2918) { false } is AiOutcome.Done)
        assertEquals("judged once decoded", 1, b.loads.get())
        val note = ai.note(b, 0)!!
        assertEquals(53.8, note.percent!!, 0.5)
        assertEquals("the cleanup runs at the 50 % handle", listOf<AiModel>(upscale), note.small)
    }

    @Test
    fun aHalfSpreadCroppedAtItsDecodeIsJudgedAgainstItsHalf() {
        install(upscale)
        ppi = 500.0
        ai.close()
        ai = reader()
        // A 7600 x 6000 spread with 5 % margins shown alone as its left page: about 3450 x 5430, shown 1848 wide (54 %).
        // A US page printed 16.8 cm wide on a 500 ppi screen is 3307 px: 96 % of the half, zoomed in to read it;
        // the whole spread's crop would print at 48 %, less than it shows.
        val b = Book(7600, 6000, "id:${book.hex}", margin = 0.05)
        ai.enhance(b, 0, tablet.copy(autoCrop = true, half = Half.LEFT), 1848, 2918) { false }
        assertEquals("judged once decoded", 1, b.loads.get())
        val note = ai.note(b, 0)!!
        assertTrue(note.printed)
        assertEquals(96.0, note.percent!!, 0.5)
    }

    @Test
    fun aCropFoundAtTheDecodeReadsAsTheCropKnownBefore() {
        // 3800 x 6000 with 5 % margins: 3420 x 5400, decoded whole.
        val size = intArrayOf(3800, 6000)
        val box = minty.emanata.reader.Box(0.05, 0.05, 0.95, 0.95)
        val known = ReaderAi.judge(Target(1848, 2960, box = box), size, 1848, 2960)!!
        val cropped = Target(1848, 2960, autoCrop = true)
        val input = cropped.detail(size, ReaderAi.MAX_INPUT_PIXELS * 4).plan(3420.0, 5400.0)
        val shown = cropped.plan(input.width.toDouble(), input.height.toDouble()).copy(width = 1848, height = 2960)
        val crop = cropped.copy(box = box).area(size[0], size[1])
        val found = ReaderAi.decoded(input.width, input.height, shown, ReaderAi.sourceOf(cropped, size, crop, input.width, input.height), null)
        assertEquals(54.8, known.percent, 0.05)
        assertEquals(known.percent, found.percent, 0.05)
        val unknown = ReaderAi.decoded(input.width, input.height, shown, ReaderAi.sourceOf(cropped, size, null, input.width, input.height), null)
        assertEquals("a decode at full size is its own source, told or not", known.percent, unknown.percent, 0.05)
    }

    @Test
    fun aPageKeptByHandlesJudgedAgainstTheReducedCopyIsNotReadBack() {
        val cleanup = ModelCatalog.forStep(AiStep.ARTIFACTS).first()
        prefs.setAiModel(AiStep.ARTIFACTS, cleanup.id)
        ai.refresh()
        install(cleanup)
        install(upscale)
        val b = Book(3800, 6000, "id:${book.hex}", planned = true)
        val cropped = tablet.copy(autoCrop = true)
        // Cleaned up when judged at 82 % of its 8 MP copy, kept by the handles alone: its crop was not known before the decode.
        val signature = AiChain.signature(ai.chainFor(b.bookKey))
        val old = ProcessedStore.keyOf(b.bookKey!!, 0, b.pageName(0), cropped, 1848, 2918, signature, "u100c50")
        store.put(old, Bitmap.createBitmap(1848, 2918, Bitmap.Config.ARGB_8888))
        assertTrue(store.has(old))
        assertFalse(ai.stored(b, 0, cropped, 1848, 2918))
        assertEquals(Fallback.UNNEEDED, (ai.enhance(b, 0, cropped, 1848, 2918) { false } as AiOutcome.Skipped).why)
        assertEquals("decoded and judged again", 1, b.loads.get())
    }

    /** True when [upscales] run on a [size] page of [shape] fit to [screen] at [ppi]. */
    private fun upscalesOn(shape: BookShape, size: IntArray, screen: Target, ppi: Double, read: Boolean = true): Boolean {
        val shown = screen.plan(size[0].toDouble(), size[1].toDouble())
        return !ReaderAi.unneeded(upscales, screen, size, shown.width, shown.height, AiThresholds(), ReadSize(shape, ppi).takeIf { read })
    }

    /** A large tablet's screen, read at 240 ppi. */
    private val tablet = Target(1848, 2960)

    /** A large phone's screen, read at 500 ppi. */
    private val phone = Target(1440, 3120)

    @Test
    fun eachPageClassIsJudgedAtItsPrintedSizeWhereThePhoneMustZoom() {
        val us = BookShape(PageClass.US, 0.65)
        val usPage = intArrayOf(1988, 3056)
        assertFalse("tablet: fit at 93 %, print size smaller", upscalesOn(us, usPage, tablet, 240.0))
        assertFalse("phone as it fits: 72 %", upscalesOn(us, usPage, phone, 500.0, read = false))
        assertTrue("phone: 2.3x zoom to 16.8 cm, read at 166 %", upscalesOn(us, usPage, phone, 500.0))

        val manga = BookShape(PageClass.MANGA, 0.71)
        val mangaPage = intArrayOf(2000, 2800)
        assertFalse("tablet: fit at 92 %, B6 smaller", upscalesOn(manga, mangaPage, tablet, 240.0))
        assertTrue("phone: 1.8x zoom to 12.8 cm, read at 127 %", upscalesOn(manga, mangaPage, phone, 500.0))

        val album = BookShape(PageClass.FRANCO_BELGIAN, 0.74)
        val albumPage = intArrayOf(2400, 3240)
        assertFalse("tablet: 21.5 cm is a 1.10x zoom, read as it fits at 77 %", upscalesOn(album, albumPage, tablet, 240.0))
        assertTrue("phone: 2.9x zoom, read at 177 %", upscalesOn(album, albumPage, phone, 500.0))

        val web = BookShape(PageClass.WEB, 0.67)
        val webPage = intArrayOf(2000, 3000)
        assertFalse("tablet as it fits: 92 %", upscalesOn(web, webPage, tablet, 240.0, read = false))
        assertTrue("tablet: its pixels at 96 dpi, read at 250 %", upscalesOn(web, webPage, tablet, 240.0))
    }

    @Test
    fun aPageIsReadAtItsBooksPrintedSizeAndSaysWhy() {
        install(upscale)
        val b = bookOf(60, 90)
        // As it shows: 67 % of its side.
        assertEquals(Fallback.UNNEEDED, (ai.enhance(b, 0, target, 40, 60) { false } as AiOutcome.Skipped).why)
        val plain = ai.note(b, 0)!!
        assertEquals(400.0 / 6, plain.percent!!, 1e-9)
        assertEquals(AiNote(plain.percent, false, null, listOf(upscale), Fallback.UNNEEDED), plain)
        ai.close()
        ppi = 254.0
        ai = reader()
        assertEquals("told first: read as a US comic before", BookShape.UNKNOWN, ai.shape(b.bookKey, BookShape(PageClass.WEB)))
        assertTrue((ai.enhance(b, 0, target, 40, 60) { false } is AiOutcome.Done))
        val note = ai.note(b, 0)!!
        // Its pixels at 96 dpi on a 254 ppi screen: 265 % of its side.
        assertEquals(254.0 / 96 * 100, note.percent!!, 1e-6)
        assertEquals(AiNote(note.percent, true, PageClass.WEB, emptyList(), null), note)
        assertEquals("another shape", BookShape(PageClass.WEB), ai.shape(b.bookKey, BookShape.UNKNOWN))
        assertNull("the same again", ai.shape(b.bookKey, BookShape.UNKNOWN))
    }

    @Test
    fun aNewShapeReplansOnlyPagesReadByOtherModelsOrOfAnotherClass() {
        ppi = 500.0
        ai.close()
        ai = reader()
        val b = bookOf()
        fun replanned(index: Int, size: IntArray, was: BookShape): Boolean {
            val shown = phone.plan(size[0].toDouble(), size[1].toDouble())
            return ai.replanned(b, index, phone, shown.width, shown.height, was)
        }
        val page = intArrayOf(1988, 3056)
        // A spread under 8 MP: printed 16.8 cm wide at 97 % of its pixels, at a page's printed height at 218 %.
        val spread = intArrayOf(3400, 2300)
        ai.knowSizes(b, arrayOf(page, spread, null))
        val first = BookShape(PageClass.US, null)
        val us = BookShape(PageClass.US, 0.65)
        assertEquals(BookShape.UNKNOWN, ai.shape(b.bookKey, us))
        assertFalse("the page prints alike", replanned(0, page, first))
        assertTrue("the spread prints at the pages' height: upscaled now", replanned(1, spread, first))
        assertEquals(us, ai.shape(b.bookKey, BookShape(PageClass.US, 0.66)))
        assertFalse("0.01 on: the same models", replanned(0, page, us))
        assertFalse(replanned(1, spread, us))
        assertTrue("size unknown: kept under another key", replanned(2, page, us))
        assertTrue("another class", replanned(0, page, BookShape(PageClass.MANGA, 0.66)))
        assertFalse("the shape it has", replanned(0, page, BookShape(PageClass.US, 0.66)))
    }

    @Test
    fun theRenderSizeChangesWhichModelsRun() {
        val size = intArrayOf(80, 120)
        assertTrue("shown at half its side", ReaderAi.unneeded(upscales, target, size, 40, 60))
        assertFalse("laid out at twice that", ReaderAi.unneeded(upscales, target, size, 160, 240))
    }

    @Test
    fun theThresholdsAreReadForEachPageAndTheModelsThatRanKeyItsStoredCopy() {
        install(upscale)
        // Shown at 67 % of its side.
        val b = bookOf(60, 90)
        assertEquals(Fallback.UNNEEDED, (ai.enhance(b, 0, target, 40, 60) { false } as AiOutcome.Skipped).why)
        thresholds = AiThresholds(upscalePct = 50)
        assertFalse(ai.stored(b, 0, target, 40, 60))
        assertFalse((ai.enhance(b, 0, target, 40, 60) { false } as AiOutcome.Done).stored)
        assertTrue(ai.stored(b, 0, target, 40, 60))
        thresholds = AiThresholds(upscalePct = 60, cleanupPct = 120)
        assertTrue("the same model runs", ai.stored(b, 0, target, 40, 60))
        assertTrue((ai.enhance(b, 0, target, 40, 60) { false } as AiOutcome.Done).stored)
        assertEquals("read back, not made again", 1, b.loads.get())
        thresholds = AiThresholds(upscalePct = 70)
        assertFalse("the upscaler no longer runs", ai.stored(b, 0, target, 40, 60))
        assertEquals(Fallback.UNNEEDED, (ai.enhance(b, 0, target, 40, 60) { false } as AiOutcome.Skipped).why)
    }

    @Test
    fun thresholdsThatRunOtherModelsMissTheStoredCopy() {
        val cleanup = ModelCatalog.forStep(AiStep.ARTIFACTS).first()
        prefs.setAiModel(AiStep.ARTIFACTS, cleanup.id)
        ai.refresh()
        install(cleanup)
        install(upscale)
        val b = bookOf(60, 90)
        thresholds = AiThresholds(upscalePct = 50)
        assertFalse((ai.enhance(b, 0, target, 40, 60) { false } as AiOutcome.Done).stored)
        thresholds = AiThresholds(upscalePct = 50, cleanupPct = 60)
        assertTrue("both still run", (ai.enhance(b, 0, target, 40, 60) { false } as AiOutcome.Done).stored)
        thresholds = AiThresholds(upscalePct = 50, cleanupPct = 70)
        assertFalse("the cleanup no longer runs", ai.stored(b, 0, target, 40, 60))
        assertFalse((ai.enhance(b, 0, target, 40, 60) { false } as AiOutcome.Done).stored)
        assertEquals(2, b.loads.get())
    }

    @Test
    fun aPageStoredBeforeIsFoundBeforeItsSizeIsRead() {
        install(upscale)
        val b = bookOf()
        assertTrue(ai.enhance(b, 0, target, 40, 60) { false } is AiOutcome.Done)
        val fresh = reader()
        try {
            assertTrue("by any set of the chain's models", fresh.stored(b, 0, target, 40, 60))
            assertFalse(fresh.stored(b, 1, target, 40, 60))
        } finally {
            fresh.close()
        }
        val clean = ChainModel(AiStep.ARTIFACTS, 1)
        assertEquals(listOf("r0", "r1", "r0,1", "r2", "r0,2", "r1,2", "r0,1,2"), ReaderAi.runKeys(List(3) { clean }))
        val descreen = ChainModel(AiStep.DESCREEN, 1, reading = true)
        assertEquals(
            "a last descreen at the reading size too", listOf("r0", "r1", "r1@", "r0,1", "r0,1@", "r2", "r0,2", "r1,2", "r0,1,2"),
            ReaderAi.runKeys(listOf(clean, descreen, ChainModel(AiStep.UPSCALE, 2)))
        )
    }

    @Test
    fun aPageEnhancedForASharpenedTargetIsFoundStoredForIt() {
        install(upscale)
        thresholds = AiThresholds(upscalePct = 50)
        val sharp = target.copy(scaling = target.scaling.copy(sharpen = 50))
        val b = bookOf(60, 90)
        assertFalse((ai.enhance(b, 0, sharp, 40, 60) { false } as AiOutcome.Done).stored)
        assertTrue(ai.stored(b, 0, sharp, 40, 60))
        assertTrue("sharpening keys no processed page", ai.stored(b, 0, target, 40, 60))
        val fresh = reader()
        try {
            assertTrue("before the page's size is read", fresh.stored(b, 0, sharp, 40, 60))
        } finally {
            fresh.close()
        }
    }

    @Test
    fun rulesMovedIsHeardOnce() {
        assertFalse(ai.rulesMoved())
        thresholds = AiThresholds(cleanupPct = 60)
        assertTrue(ai.rulesMoved())
        assertFalse(ai.rulesMoved())
        thresholds = AiThresholds()
        assertTrue(ai.rulesMoved())
        // Each chain kind's fallback upscaler counts.
        for (kind in ChainKind.entries) {
            prefs.setAiFallback(Prefs.AI_FALLBACK_MAIN, kind)
            assertTrue(kind.key, ai.rulesMoved())
            assertFalse(kind.key, ai.rulesMoved())
        }
    }

    @Test
    fun theAppsReaderFollowsTheStoredHandles() {
        // Battery saver pauses AI: a page some model would run on is put off before any download or decode.
        shadowOf(context.getSystemService(PowerManager::class.java)).setIsPowerSaveMode(true)
        val app = ReaderAi.of(context)
        try {
            // Shown at 67 % of its side, under the default upscale handle; larger than its printed size on this screen.
            val b = bookOf(2100, 3150)
            val big = Target(1400, 2100)
            assertEquals(Fallback.UNNEEDED, (app.enhance(b, 0, big, 1400, 2100) { false } as AiOutcome.Skipped).why)
            assertFalse(app.rulesMoved())
            prefs.aiThresholds = AiThresholds(upscalePct = 60)
            assertTrue(app.rulesMoved())
            assertEquals("the upscale runs: put off", AiOutcome.Later, app.enhance(b, 0, big, 1400, 2100) { false })
            prefs.aiThresholds = AiThresholds(upscalePct = 70)
            assertEquals(Fallback.UNNEEDED, (app.enhance(b, 0, big, 1400, 2100) { false } as AiOutcome.Skipped).why)
            assertEquals(0, b.loads.get())
        } finally {
            app.close()
        }
    }

    @Test
    fun theAppsReaderRanksZoomDetailsByEachClosedBooksBookmarkInTheLibrary() {
        val closed = BookId(0xc1)
        Library(context).addHistory(HistoryItem("/books/c.cbz", "c", 3, 9, 1L, closed))
        val app = appReader()
        assertEquals("a book not open now keeps its history page", 3, app.store.bookmarks()[closed.hex])
        Library(context).addHistory(HistoryItem("/books/c.cbz", "c", 5, 9, 2L, closed))
        assertEquals("read as the library keeps it now", 5, app.store.bookmarks()[closed.hex])
    }

    /** Waits for the work queued so far on [ai]'s worker, as closing its models. */
    private fun drain(what: String) = awaitJob(what, CoroutineScope(ai.worker).launch {})

    @Test
    fun aTaskAfterTheAiWorkRunsOnceThePageInProgressEnds() {
        val started = CountDownLatch(1)
        val page = CountDownLatch(1)
        CoroutineScope(ai.worker).launch {
            started.countDown()
            page.await()
        }
        val ran = AtomicBoolean()
        try {
            awaitUntil("the page started") { started.count == 0L }
            ReaderAi.afterWork { ran.set(true) }
            assertFalse("waits for the page", ran.get())
        } finally {
            // The AI thread is every reader's: never left blocked.
            page.countDown()
        }
        awaitUntil("the task after the page") { ran.get() }
    }

    @Test
    fun closingClosesTheModelsAndOpensNoneAfter() {
        install(upscale)
        val b = bookOf()
        assertTrue(ai.enhance(b, 0, target, 40, 60) { false } is AiOutcome.Done)
        val model = runtime.opened.last() as FakeModel
        ai.close()
        drain("the close")
        assertTrue(model.closed)
        val opens = runtime.opened.size
        // A page asked for after closing, as one already queued: no model opens again.
        assertEquals(Fallback.UNOPENED, (ai.enhance(b, 1, target, 40, 60) { false } as AiOutcome.Skipped).why)
        assertEquals(opens, runtime.opened.size)
    }

    @Test
    fun closingModelsKeepsThoseStillUsedAndOpensTheOthersAgainWhenNeeded() {
        install(upscale)
        val b = bookOf()
        assertTrue(ai.enhance(b, 0, target, 40, 60) { false } is AiOutcome.Done)
        val first = runtime.opened.last() as FakeModel
        val opens = runtime.opened.size
        ai.closeModels(keep = setOf(upscale.id))
        ai.closeModels(keep = setOf("another"))
        drain("the models' closes")
        assertTrue(first.closed)
        assertTrue(ai.enhance(b, 1, target, 40, 60) { false } is AiOutcome.Done)
        assertTrue("opened again", runtime.opened.size > opens)
    }

    /** Tasks the [HeldModels] of [heldModels] asked to run later, with when they are due on [now]. */
    private val due = ArrayList<Pair<Long, Runnable>>()

    /** Models let go by readers made with it, held on [now]; closed on the calling thread. */
    private fun heldModels() = HeldModels(Executor { it.run() }, { ms, task -> due += (now + ms) to task }, { now })

    /** Moves [now] on by [ms], running the tasks due by then in order. */
    private fun pass(ms: Long) {
        now += ms
        while (true) {
            val next = due.filter { it.first <= now }.minByOrNull { it.first } ?: return
            due.remove(next)
            next.second.run()
        }
    }

    /** A reader made with [held] that has made a page of [b], its model open; the model. */
    private fun readerWithModel(held: HeldModels, b: PageSource): Pair<ReaderAi, FakeModel> {
        val r = reader(held)
        r.closeModels(keep = setOf(upscale.id))
        assertTrue(r.enhance(b, 0, target, 40, 60) { false } is AiOutcome.Done)
        return r to runtime.opened.last() as FakeModel
    }

    @Test
    fun aClosedReadersModelsServeTheNextReaderWithinTheHold() {
        install(upscale)
        val held = heldModels()
        val b = bookOf()
        val (first, model) = readerWithModel(held, b)
        first.close()
        drain("the models let go")
        pass(HeldModels.HOLD_MS - 1)
        assertFalse(model.closed)
        val next = reader(held)
        try {
            next.closeModels(keep = setOf(upscale.id))
            val opens = runtime.opened.size
            assertTrue(next.enhance(b, 1, target, 40, 60) { false } is AiOutcome.Done)
            assertEquals("no setup", opens, runtime.opened.size)
            pass(HeldModels.HOLD_MS)
            assertFalse("the next reader's own now", model.closed)
            next.closeModels()
            drain("the close")
            assertTrue(model.closed)
        } finally {
            next.close()
        }
    }

    @Test
    fun modelsLetGoCloseAfterTheHoldAndTheNextReaderOpensThemAgain() {
        install(upscale)
        val held = heldModels()
        val b = bookOf()
        val (first, model) = readerWithModel(held, b)
        first.close()
        drain("the models let go")
        pass(HeldModels.HOLD_MS)
        assertTrue(model.closed)
        val next = reader(held)
        try {
            next.closeModels(keep = setOf(upscale.id))
            val opens = runtime.opened.size
            assertTrue(next.enhance(b, 1, target, 40, 60) { false } is AiOutcome.Done)
            assertTrue("opened again", runtime.opened.size > opens)
        } finally {
            next.close()
        }
    }

    @Test
    fun aHiddenReaderTakesItsModelsBackOnItsReturn() {
        install(upscale)
        val held = heldModels()
        val b = bookOf()
        val (r, model) = readerWithModel(held, b)
        try {
            r.releaseModels()
            drain("the models let go")
            assertFalse(model.closed)
            val opens = runtime.opened.size
            assertTrue(r.enhance(b, 1, target, 40, 60) { false } is AiOutcome.Done)
            assertEquals("no setup", opens, runtime.opened.size)
            pass(HeldModels.HOLD_MS)
            assertFalse(model.closed)
        } finally {
            r.close()
        }
    }

    @Test
    fun modelsHeldWaitForTheNextReadersBookThenCloseUnlessItRunsThem() {
        install(upscale)
        val held = heldModels()
        val b = bookOf()
        val (first, model) = readerWithModel(held, b)
        first.close()
        drain("the models let go")
        val loading = reader(held)
        try {
            pass(10 * HeldModels.HOLD_MS)
            assertFalse("its book still loading", model.closed)
            loading.closeModels(keep = setOf(upscale.id))
            assertFalse("its book runs it", model.closed)
            val opens = runtime.opened.size
            assertTrue(loading.enhance(b, 1, target, 40, 60) { false } is AiOutcome.Done)
            assertEquals("no setup", opens, runtime.opened.size)
        } finally {
            loading.close()
        }
        drain("the models let go")
        val plain = reader(held)
        try {
            pass(HeldModels.HOLD_MS - 1)
            plain.closeModels(keep = emptySet())
            assertTrue("its book runs none", model.closed)
        } finally {
            plain.close()
        }
    }

    @Test
    fun aReaderClosedBeforeItsBookLoadsEndsItsWait() {
        install(upscale)
        val held = heldModels()
        val (first, model) = readerWithModel(held, bookOf())
        first.close()
        drain("the models let go")
        val loading = reader(held)
        loading.close()
        pass(HeldModels.HOLD_MS)
        assertTrue(model.closed)
    }

    @Test
    fun aHeldModelTheOpenBookRunsButDoesNotTakeClosesAfterTheHold() {
        install(upscale)
        val held = heldModels()
        val (first, model) = readerWithModel(held, bookOf())
        first.close()
        drain("the models let go")
        val next = reader(held)
        try {
            next.closeModels(keep = setOf(upscale.id))
            pass(HeldModels.HOLD_MS - 1)
            assertFalse(model.closed)
            pass(1)
            assertTrue(model.closed)
        } finally {
            next.close()
        }
    }

    @Test
    fun aReaderWhoseUiHidesHoldsItsModelsForItsReturn() {
        install(upscale)
        val held = heldModels()
        val b = bookOf()
        val (r, model) = readerWithModel(held, b)
        try {
            r.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
            drain("the models let go")
            pass(HeldModels.HOLD_MS - 1)
            assertFalse("held", model.closed)
            val opens = runtime.opened.size
            assertTrue(r.enhance(b, 1, target, 40, 60) { false } is AiOutcome.Done)
            assertEquals("no setup", opens, runtime.opened.size)
        } finally {
            r.close()
        }
    }

    @Test
    fun aReaderOnTheBackgroundListClosesItsModelsAndThoseHeldAtOnce() {
        install(upscale)
        val held = heldModels()
        val (r, model) = readerWithModel(held, bookOf())
        val other = FakeModel()
        held.hold(upscale, Any(), Session(other, Geometry(2, 0, 3), 48))
        try {
            r.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)
            drain("the close")
            assertTrue("its own", model.closed)
            assertTrue("held for another", other.closed)
        } finally {
            r.close()
        }
    }

    /** Moves the main looper's clock, which the app's readers hold models on, by [ms], then waits for the closes it queued. */
    private fun idle(ms: Long) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
        drain("the closes due")
    }

    /** Every reader [appReader] made, closed after the test with the models they hold. */
    private val appReaders = ArrayList<ReaderAi>()

    @After
    fun closeAppReaders() {
        for (r in appReaders) r.close()
        ReaderAi.shared?.closeAll()
        drain("the app readers' closes")
        ReaderAi.shared = null
    }

    /** A reader made as the app makes them ([ReaderAi.of]). */
    private fun appReader(): ReaderAi = ReaderAi.of(context).also { appReaders += it }

    /**
     * The app's first reader, with a model left open by a reader before it in the holder the
     * app's readers share, held as the native runtime's ([LibNcnn]): no native model opens in tests.
     */
    private fun appReaderWithHeldModel(): Pair<ReaderAi, FakeModel> {
        ReaderAi.shared = null
        install(upscale, ModelStore.of(context))
        val r = appReader()
        val model = FakeModel()
        checkNotNull(ReaderAi.shared) { "the app's readers hold no models" }.hold(upscale, LibNcnn, Session(model, Geometry(2, 0, 3), 48))
        return r to model
    }

    /** A book with no key: nothing is written to the app's page store. */
    private fun keylessBook() = Book(30, 45, null)

    @Test
    fun theAppsReadersHandTheirModelsToTheNextReader() {
        val (first, model) = appReaderWithHeldModel()
        val b = keylessBook()
        first.closeModels(keep = setOf(upscale.id))
        assertTrue("taken from the reader before", first.enhance(b, 0, target, 40, 60) { false } is AiOutcome.Done)
        first.close()
        drain("the models let go")
        idle(HeldModels.HOLD_MS - 1)
        assertFalse("held", model.closed)
        val next = appReader()
        next.closeModels(keep = setOf(upscale.id))
        val runs = model.runs.get()
        assertTrue("taken from the first reader", next.enhance(b, 1, target, 40, 60) { false } is AiOutcome.Done)
        assertTrue("the same model ran", model.runs.get() > runs)
        next.close()
        drain("the models let go")
        idle(HeldModels.HOLD_MS - 1)
        assertFalse("held again", model.closed)
        idle(1)
        assertTrue("closed after the hold", model.closed)
    }

    @Test
    fun theAppsReadersModelsHeldCloseOnceTheAppIsOnTheBackgroundList() {
        val (r, model) = appReaderWithHeldModel()
        r.closeModels(keep = setOf(upscale.id))
        assertTrue(r.enhance(keylessBook(), 0, target, 40, 60) { false } is AiOutcome.Done)
        r.close()
        drain("the models let go")
        App().onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
        drain("the trim")
        assertFalse("held", model.closed)
        App().onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)
        drain("the trim")
        assertTrue(model.closed)
    }

    @Test
    fun aBookWhoseKeyHoldsNoIdFollowsItsOwnPicksOnceItsIdIsKnown() {
        install(upscale)
        val b = Book(30, 45, "/books/a.cbz|100|5")
        own[book] = AiPicks.NONE
        assertTrue("its key holds no ID: the global picks", ai.enhances(b))
        ai.know(b.bookKey, book)
        assertFalse(ai.enhances(b))
        assertEquals(Fallback.UNNEEDED, (ai.enhance(b, 0, target, 40, 60) { false } as AiOutcome.Skipped).why)
    }

    @Test
    fun aBookRunsTheDefaultChainOfTheKindItIsToldUnlessItHasItsOwn() {
        val descreen = ModelCatalog.forStep(AiStep.DESCREEN).first()
        prefs.setAiModel(AiStep.DESCREEN, descreen.id, ChainKind.MANGA)
        val b = bookOf()
        assertEquals("untold: everything else", ChainKind.OTHER, ai.kindOf(b.bookKey))
        assertEquals(listOf(upscale), ai.chainFor(b.bookKey))
        ai.kind(b.bookKey, ChainKind.MANGA)
        assertEquals(ChainKind.MANGA, ai.kindOf(b.bookKey))
        assertEquals(listOf(descreen, upscale), ai.chainFor(b.bookKey))
        assertEquals("another book keeps its own", listOf(upscale), ai.chainFor(bookOf(id = BookId(0xbb)).bookKey))
        own[book] = AiPicks.NONE.with(AiStep.UPSCALE, upscale.id)
        ai.refresh()
        assertEquals("its own picks win", listOf(upscale), ai.chainFor(b.bookKey))
        own.remove(book)
        ai.refresh()
        ai.kind(b.bookKey, ChainKind.OTHER)
        assertEquals(listOf(upscale), ai.chainFor(b.bookKey))
        ai.kind(null, ChainKind.MANGA)
        assertEquals("a book without a key", listOf(descreen, upscale), ai.chainFor(null))
    }

    @Test
    fun aBookRunsItsFoldersPicksOverItsDefaultChainOnceToldItsFolder() {
        val cleanup = ModelCatalog.forStep(AiStep.ARTIFACTS).first()
        val descreen = ModelCatalog.forStep(AiStep.DESCREEN).first()
        prefs.setAiModel(AiStep.DESCREEN, descreen.id, ChainKind.MANGA)
        ofFolders["/books/series"] = AiPicks(mapOf(AiStep.ARTIFACTS to cleanup.id))
        val b = bookOf()
        assertEquals("folder untold", listOf(upscale), ai.chainFor(b.bookKey))
        ai.folder(b.bookKey, "/books/series")
        assertEquals("not answered from before", listOf(cleanup, upscale), ai.chainFor(b.bookKey))
        assertEquals("a book elsewhere", listOf(upscale), ai.chainFor(bookOf(id = BookId(0xbb)).bookKey))
        ai.kind(b.bookKey, ChainKind.MANGA)
        assertEquals("over its kind's chain", listOf(cleanup, descreen, upscale), ai.chainFor(b.bookKey))
        own[book] = AiPicks.NONE.with(AiStep.UPSCALE, upscale.id)
        ai.refresh()
        assertEquals("its own picks win", listOf(upscale), ai.chainFor(b.bookKey))
        prefs.aiEnabled = false
        ai.refresh()
        assertEquals("with AI off too", listOf(upscale), ai.chainFor(b.bookKey))
        own.remove(book)
        ai.refresh()
        assertEquals("a folder's wait", emptyList<AiModel>(), ai.chainFor(b.bookKey))
        prefs.aiEnabled = true
        ofFolders["/books/series"] = AiPicks.NONE
        ai.refresh()
        assertFalse("a folder without AI", ai.enhances(b))
        ai.folder(b.bookKey, null)
        assertEquals("in no folder known", listOf(descreen, upscale), ai.chainFor(b.bookKey))
    }

    @Test
    fun aChainReadAsTheKindOrPicksChangeIsNotKept() {
        val descreen = ModelCatalog.forStep(AiStep.DESCREEN).first()
        prefs.setAiModel(AiStep.DESCREEN, descreen.id, ChainKind.MANGA)
        val b = bookOf()
        var during: (() -> Unit)? = null
        val reader = ReaderAi(prefs, { val picks = own[it]; during?.invoke(); during = null; picks }, models, store, runtime, { stop }, { downloads += it.id }, threads = 2)
        try {
            // The kind changes on another thread while the chain is being read.
            during = { reader.kind(b.bookKey, ChainKind.MANGA) }
            assertEquals("read as it was", listOf(upscale), reader.chainFor(b.bookKey))
            assertEquals(listOf(descreen, upscale), reader.chainFor(b.bookKey))
            // So do the picks: a refresh while it is read.
            reader.refresh()
            during = {
                own[book] = AiPicks.NONE
                reader.refresh()
            }
            assertEquals(listOf(descreen, upscale), reader.chainFor(b.bookKey))
            assertEquals(emptyList<AiModel>(), reader.chainFor(b.bookKey))
        } finally {
            reader.close()
        }
    }

    @Test
    fun aModelShortOfMemoryPutsPagesOffAndOpensOnceMemoryIsFree() {
        install(upscale)
        // 100 KB per input pixel: measuring needs more than 128 MB; a 64 tile fits a quarter of the GPU.
        var memory = 128L shl 20
        var now = 1_000_000L
        val reader = shortReader(heavyRuntime(), { memory }, { now })
        try {
            val b = bookOf()
            assertTrue(reader.enhance(b, 0, target, 40, 60) { false } is AiOutcome.Later)
            assertEquals(ModelRefusal.MEMORY, reader.refusal(upscale.id))
            memory = 64L shl 30
            now += AiQueue.BACKOFF_MS
            assertTrue(reader.enhance(b, 0, target, 40, 60) { false } is AiOutcome.Done)
            assertNull(reader.refusal(upscale.id))
        } finally {
            reader.close()
        }
    }

    /** A reader whose models are each refused for memory until [memory] grows, on a clock read from [now]. */
    private fun shortReader(heavy: FakeRuntime, memory: () -> Long, now: () -> Long) = ReaderAi(
        prefs, { own[it] }, models, ProcessedStore(tmp.newFolder(), PngPageCodec, Executor { it.run() }), heavy,
        { stop }, { downloads += it.id }, threads = 2, memory = memory, clock = now
    )

    private fun heavyRuntime() = FakeRuntime(make = { onGpu, _ -> FakeModel(onGpu = onGpu, bytesPerPixel = 100_000) })

    @Test
    fun aPageFailingInTunedTilesReopensTheModelSmaller() {
        install(upscale)
        var failing = false
        val widths = ArrayList<Int>()
        // On the GPU, tile times like a light 2x model's; failing runs while asked to. Pages chose 384 px on this device before.
        val tuned = FakeRuntime(make = { onGpu, _ ->
            val inner = FakeModel(onGpu = onGpu)
            if (!onGpu) inner else object : TileModel by inner {
                override fun run(src: Bitmap, input: Box, dst: Bitmap?, crop: Box?, dx: Int, dy: Int): Dims? {
                    widths += input.width
                    now += if (input.width <= 192) 42L else if (input.width <= 256) 60L else 97L
                    return if (failing) null else inner.run(src, input, dst, crop, dx, dy)
                }
            }
        })
        val dir = tmp.newFolder()
        TileChoices(dir).put("Test GPU|fp16|${TileTuning.keyOf(upscale.fingerprint)}", TileChoice(384, timings = 1))
        val reader = ReaderAi(
            prefs, { own[it] }, models, store, tuned, { stop }, { downloads += it.id }, threads = 2, clock = { now },
            thresholds = { thresholds }, tiles = TileChoices(dir)
        )
        try {
            val b = bookOf()
            assertTrue(reader.enhance(b, 0, target, 40, 60) { false } is AiOutcome.Done)
            assertEquals("pages in 384 px tiles", 384, widths.last())
            failing = true
            assertEquals(Fallback.FAILED, (reader.enhance(b, 1, target, 40, 60) { false } as AiOutcome.Skipped).why)
            failing = false
            widths.clear()
            assertTrue(reader.enhance(b, 2, target, 40, 60) { false } is AiOutcome.Done)
            assertEquals("opened again, screened below the size that failed, pages explore from the default", 192, widths.last())
            assertTrue(widths.none { it >= 384 })
        } finally {
            reader.close()
        }
    }

    @Test
    fun aModelShortOfMemoryTimeAfterTimeIsLeftOut() {
        install(upscale)
        val heavy = heavyRuntime()
        var now = 1_000_000L
        val reader = shortReader(heavy, { 128L shl 20 }, { now })
        try {
            val b = bookOf()
            // One try, put off; one retry after the back-off, then left out.
            assertEquals(2, ReaderAi.MEMORY_TRIES)
            assertTrue(reader.enhance(b, 0, target, 40, 60) { false } is AiOutcome.Later)
            now += AiQueue.BACKOFF_MS
            assertEquals(Fallback.UNOPENED, (reader.enhance(b, 0, target, 40, 60) { false } as AiOutcome.Skipped).why)
            val opens = heavy.asked.size
            now += AiQueue.BACKOFF_MS
            assertTrue(reader.enhance(b, 1, target, 40, 60) { false } is AiOutcome.Skipped)
            assertEquals("not opened again", opens, heavy.asked.size)
            assertEquals(ModelRefusal.MEMORY, reader.refusal(upscale.id))
        } finally {
            reader.close()
        }
    }

    @Test
    fun aModelShortOfMemoryIsNotTriedAgainWithinTheBackOff() {
        install(upscale)
        val heavy = heavyRuntime()
        var now = 1_000_000L
        val reader = shortReader(heavy, { 128L shl 20 }, { now })
        try {
            val b = bookOf()
            assertTrue(reader.enhance(b, 0, target, 40, 60) { false } is AiOutcome.Later)
            val opens = heavy.asked.size
            // A page turn or wake-up asks again at once: put off, untried, its retry kept.
            now += AiQueue.BACKOFF_MS - 1
            assertTrue(reader.enhance(b, 1, target, 40, 60) { false } is AiOutcome.Later)
            assertTrue(reader.enhance(b, 0, target, 40, 60) { false } is AiOutcome.Later)
            assertEquals("not opened within the back-off", opens, heavy.asked.size)
            now += 1
            assertTrue("the one retry", reader.enhance(b, 0, target, 40, 60) { false } is AiOutcome.Skipped)
            assertTrue(heavy.asked.size > opens)
        } finally {
            reader.close()
        }
    }

    @Test
    fun closingModelsGivesAModelLeftOutForMemoryAFreshTryAndRetry() {
        install(upscale)
        val heavy = heavyRuntime()
        var now = 1_000_000L
        var memory = 128L shl 20
        val reader = shortReader(heavy, { memory }, { now })
        try {
            val b = bookOf()
            assertTrue(reader.enhance(b, 0, target, 40, 60) { false } is AiOutcome.Later)
            now += AiQueue.BACKOFF_MS
            assertTrue(reader.enhance(b, 0, target, 40, 60) { false } is AiOutcome.Skipped)
            reader.closeModels()
            // Runs after the close: one thread does all AI work.
            runBlocking(reader.worker) {}
            val opens = heavy.asked.size
            assertTrue("tried afresh, put off", reader.enhance(b, 0, target, 40, 60) { false } is AiOutcome.Later)
            assertTrue(heavy.asked.size > opens)
            memory = 64L shl 30
            now += AiQueue.BACKOFF_MS
            assertTrue("its retry", reader.enhance(b, 0, target, 40, 60) { false } is AiOutcome.Done)
            assertNull(reader.refusal(upscale.id))
        } finally {
            reader.close()
        }
    }

    /** Opens each model at the scale its file name says (4x where it says so, else 2x), naming each model opened in [opened]. */
    private class ScaledRuntime : InferenceRuntime {
        val opened = ArrayList<String>()
        override val available = true

        override fun gpu() = GpuInfo("Test GPU", 2048, Fp16Modes.ALL, Long.MAX_VALUE)

        override fun open(files: ModelFiles, gpu: Boolean, threads: Int, fp16: Boolean): TileModel {
            opened += files.param.name
            return FakeModel(scale = if ("4x" in files.param.name) 4 else 2, reach = 1, onGpu = gpu)
        }
    }

    /** Output a 30 x 45 page may make: its 2x output, not its 4x one. */
    private val twoXCap = PageLimits(maxOutputPixels = 60L * 90)

    @Test
    fun aModelPastTheOutputCapRunsAsItsTwoXChoiceDownloadedFirst() {
        val four = ModelCatalog.byId("opencomic-ai-upscale-4x-compact-v2")!!
        val two = ModelCatalog.twoX(four)!!
        assertEquals("opencomic-ai-upscale-2x-compact-v2", two.id)
        own[book] = AiPicks.NONE.with(AiStep.UPSCALE, four.id)
        // The 4x model itself is not downloaded, nor waited for.
        val scaled = ScaledRuntime()
        ai.close()
        ai = reader(runtime = scaled, limits = twoXCap)
        val b = bookOf()
        assertEquals(AiOutcome.Later, ai.enhance(b, 0, target, 40, 60) { false })
        assertEquals("its 2x choice is downloaded", listOf(two.id), downloads)
        install(two)
        val told = ArrayList<Long>()
        val made = ai.enhance(b, 0, target, 40, 60, making = { told += it }, detailBytes = Long.MAX_VALUE) { false } as AiOutcome.Done
        assertEquals(40, made.bitmap.width)
        val detail = made.detail!!
        assertEquals("the 2x output", 60L * 90 * 4, detail.byteCount)
        assertEquals(setOf(detail.byteCount), told.toSet())
        detail.release()
        assertEquals("not the model it replaces", setOf("${two.id}.param"), scaled.opened.toSet())
        assertEquals(listOf<AiModel>(four), ai.note(b, 0)!!.half)
        assertEquals(emptyList<AiModel>(), ai.note(b, 0)!!.skipped)
    }

    @Test
    fun aPageDecodedSmallerThanItsHeaderToldRunsTheModelItselfAfterAll() {
        val four = ModelCatalog.byId("opencomic-ai-upscale-4x-compact-v2")!!
        val two = ModelCatalog.twoX(four)!!
        own[book] = AiPicks.NONE.with(AiStep.UPSCALE, four.id)
        install(four)
        install(two)
        val scaled = ScaledRuntime()
        ai.close()
        ai = reader(runtime = scaled, limits = twoXCap)
        val b = object : PageSource by bookOf(15, 22) {
            override fun pageSize(index: Int) = intArrayOf(30, 45)
        }
        assertTrue(ai.enhance(b, 0, target, 40, 60) { false } is AiOutcome.Done)
        assertTrue(scaled.opened.toString(), "${four.id}.param" in scaled.opened)
    }

    /** A reader whose book runs LSDIR 4x, which has no 2x choice, its pages' 4x output past [twoXCap]; [scaled] opens its models. */
    private fun lsdirReader(scaled: ScaledRuntime, blocked: (AiModel) -> Boolean = { false }): CatalogModel {
        val lsdir = ModelCatalog.byId("4x-lsdir-compact-c3")!!
        assertNull(ModelCatalog.twoX(lsdir))
        own[book] = AiPicks.NONE.with(AiStep.UPSCALE, lsdir.id)
        install(lsdir)
        ai.close()
        ai = reader(runtime = scaled, limits = twoXCap, blocked = blocked)
        return lsdir
    }

    @Test
    fun aModelPastTheOutputCapWithoutATwoXChoiceIsLeftOutByDefault() {
        val scaled = ScaledRuntime()
        val lsdir = lsdirReader(scaled)
        val b = bookOf()
        assertEquals(Fallback.UNNEEDED, (ai.enhance(b, 0, target, 40, 60, detailBytes = Long.MAX_VALUE) { false } as AiOutcome.Skipped).why)
        assertEquals("no model runs on a reduced input", emptyList<String>(), scaled.opened)
        val note = ai.note(b, 0)!!
        assertEquals(listOf<AiModel>(lsdir), note.skipped)
        assertEquals("said once, as left out for the cap", emptyList<AiModel>(), note.small)
    }

    @Test
    fun aModelPastTheOutputCapRunsTheFallbackTwoXModelDownloadedFirst() {
        val scaled = ScaledRuntime()
        val lsdir = lsdirReader(scaled)
        val two = ModelCatalog.byId("opencomic-ai-upscale-2x-compact-v2")!!
        prefs.setAiFallback(two.id)
        val b = bookOf()
        assertEquals(AiOutcome.Later, ai.enhance(b, 0, target, 40, 60) { false })
        assertEquals(listOf(two.id), downloads)
        install(two)
        val made = ai.enhance(b, 0, target, 40, 60, detailBytes = Long.MAX_VALUE) { false } as AiOutcome.Done
        val detail = made.detail!!
        assertEquals("the fallback's 2x output of the whole page", 60L * 90 * 4, detail.byteCount)
        detail.release()
        assertEquals("not the model it replaces", setOf("${two.id}.param"), scaled.opened.toSet())
        val note = ai.note(b, 0)!!
        assertEquals(listOf<AiModel>(lsdir), note.fallback)
        assertEquals(two, note.fallbackModel)
        assertEquals(setOf(lsdir.id, two.id), ai.runsFor(b.bookKey))
    }

    @Test
    fun aModelPastTheOutputCapRunsAnywayOnTheWholePageItsOutputShrunk() {
        val scaled = ScaledRuntime()
        val lsdir = lsdirReader(scaled)
        prefs.setAiFallback(Prefs.AI_FALLBACK_MAIN)
        val b = bookOf()
        val made = ai.enhance(b, 0, target, 40, 60, detailBytes = Long.MAX_VALUE) { false } as AiOutcome.Done
        assertEquals(40, made.bitmap.width)
        val detail = made.detail!!
        // 30 x 45 whole at 4x, 120 x 180, shrunk to the 60 x 90 cap.
        assertEquals(60L * 90 * 4, detail.byteCount)
        detail.release()
        assertEquals(setOf("4xLSDIRCompactC3.param"), scaled.opened.toSet())
        assertEquals(listOf<AiModel>(lsdir), ai.note(b, 0)!!.shrunk)
    }

    /** A reader whose book runs a 4x model with a 2x choice past [twoXCap], that 2x's download in [failure] ([ModelDownloads.blocks]); returns the 4x and its 2x. */
    private fun twoXHeld(failure: DownloadFailure): Pair<CatalogModel, CatalogModel> {
        val four = ModelCatalog.byId("opencomic-ai-upscale-4x-compact-v2")!!
        val two = ModelCatalog.twoX(four)!!
        own[book] = AiPicks.NONE.with(AiStep.UPSCALE, four.id)
        install(four)
        val state = Downloads(mapOf(two.id to DownloadState.Failed(failure)))
        ai.close()
        ai = reader(runtime = ScaledRuntime(), limits = twoXCap, blocked = { ModelDownloads.blocks(state, it.id) })
        return four to two
    }

    @Test
    fun aTwoXChoiceWhoseDownloadIsBlockedCountsAsNone() {
        val (four, _) = twoXHeld(DownloadFailure.BLOCKED)
        val b = bookOf()
        assertEquals(Fallback.UNNEEDED, (ai.enhance(b, 0, target, 40, 60) { false } as AiOutcome.Skipped).why)
        assertEquals("not asked for again", emptyList<String>(), downloads)
        assertEquals(emptySet<String>(), ai.started.value)
        assertEquals(listOf<AiModel>(four), ai.note(b, 0)!!.skipped)
    }

    @Test
    fun aTwoXChoiceHeldForTheUsersOkPutsThePageOffAndIsListedAsStartedHere() {
        val (_, two) = twoXHeld(DownloadFailure.UNCONFIRMED)
        val b = bookOf()
        assertEquals(AiOutcome.Later, ai.enhance(b, 0, target, 40, 60) { false })
        assertEquals("started again, so held again", listOf(two.id), downloads)
        assertEquals("the reader asks for it", setOf(two.id), ai.started.value)
    }

    @Test
    fun aFallbackTwoXHeldForTheUsersOkIsKeptAsTheFallback() {
        val two = ModelCatalog.byId("opencomic-ai-upscale-2x-compact-v2")!!
        prefs.setAiFallback(two.id)
        val unconfirmed = Downloads(mapOf(two.id to DownloadState.Failed(DownloadFailure.UNCONFIRMED)))
        val failed = Downloads(mapOf(two.id to DownloadState.Failed(DownloadFailure.SERVER)))
        var state = unconfirmed
        lsdirReader(ScaledRuntime(), blocked = { ModelDownloads.blocks(state, it.id) })
        assertEquals(Oversize.TwoX(two), ai.oversizeOf(bookOf().bookKey))
        assertTrue("Page info can offer Allow for it", two.id in ai.runsFor(bookOf().bookKey))
        state = failed
        assertEquals(Oversize.Skip, ai.oversizeOf(bookOf().bookKey))
    }

    @Test
    fun aFallbackSettingChangeMakesItsPagesAgain() {
        val scaled = ScaledRuntime()
        lsdirReader(scaled)
        val b = bookOf()
        assertTrue(ai.enhance(b, 0, target, 40, 60) { false } is AiOutcome.Skipped)
        prefs.setAiFallback(Prefs.AI_FALLBACK_MAIN)
        assertTrue(ai.enhance(b, 0, target, 40, 60) { false } is AiOutcome.Done)
        assertTrue(ai.stored(b, 0, target, 40, 60))
        val two = ModelCatalog.byId("opencomic-ai-upscale-2x-compact-v2")!!
        val other = ModelCatalog.byId("realesr-animevideov3-x2")!!
        install(two)
        install(other)
        prefs.setAiFallback(two.id)
        assertFalse("kept under the other fallback's key", ai.stored(b, 0, target, 40, 60))
        assertTrue(ai.enhance(b, 0, target, 40, 60) { false } is AiOutcome.Done)
        assertTrue(ai.stored(b, 0, target, 40, 60))
        prefs.setAiFallback(other.id)
        assertFalse("each 2x fallback keys its own", ai.stored(b, 0, target, 40, 60))
    }

    @Test
    fun noModelRunsOnAPagePastTheOutputCap() {
        val clean = ModelCatalog.forStep(AiStep.ARTIFACTS).first { it.scale == 1 }
        own[book] = AiPicks.NONE.with(AiStep.ARTIFACTS, clean.id)
        install(clean)
        ai.close()
        // Room for 1000 pixels: the 30 x 45 page would be decoded reduced.
        ai = reader(limits = PageLimits(maxOutputPixels = 1000))
        val b = bookOf()
        assertEquals(Fallback.TOO_LARGE, (ai.enhance(b, 0, target, 40, 60) { false } as AiOutcome.Skipped).why)
        assertEquals(emptyList<TileModel>(), runtime.opened)
        assertEquals(Fallback.TOO_LARGE, ai.note(b, 0)!!.why)
        assertEquals(false, ai.runs(b, 0, target, 40, 60))
    }

    @Test
    fun aPagePastEightMegapixelsIsJudgedAtItsFullSize() {
        val t = Target(1600, 2560)
        // 23 MP: whole, as models see it.
        val big = ReaderAi.judge(t, intArrayOf(4000, 5750), 1600, 2560)!!
        assertEquals(4000, big.inputW)
        assertEquals(5750, big.inputH)
        assertFalse(ReaderAi.tooLarge(t, intArrayOf(4000, 5750)))
        // Past the output cap: decoded reduced, so no model runs on it.
        assertTrue(ReaderAi.tooLarge(t, intArrayOf(6000, 6000)))
        assertEquals(emptyList<ChainStep>(), ReaderAi.planned(listOf(upscale), t, intArrayOf(6000, 6000), 1600, 2560))
    }

    @Test
    fun aChainKeepsItsTwoXChoicesOpenToo() {
        val four = ModelCatalog.byId("opencomic-ai-upscale-4x-compact-v2")!!
        assertEquals(setOf(four.id, "opencomic-ai-upscale-2x-compact-v2", upscale.id), ReaderAi.runsOf(listOf(four, upscale)))
        assertEquals(emptySet<String>(), ReaderAi.runsOf(emptyList()))
    }

    @Test
    fun aDescreenRunsOnlyAboveTheCleanupHandle() {
        val descreen = ModelCatalog.forStep(AiStep.DESCREEN).first()
        own[book] = AiPicks.NONE.with(AiStep.DESCREEN, descreen.id)
        install(descreen)
        // 80 x 120 shown at 40 x 60: half its side, at the cleanup handle.
        val b = bookOf(80, 120)
        assertEquals(Fallback.UNNEEDED, (ai.enhance(b, 0, target, 40, 60) { false } as AiOutcome.Skipped).why)
        assertEquals("skipped before its decode", 0, b.loads.get())
        assertEquals(listOf<AiModel>(descreen), ai.note(b, 0)!!.small)
        thresholds = AiThresholds(cleanupPct = 45)
        assertTrue(ai.enhance(b, 0, target, 40, 60) { false } is AiOutcome.Done)
    }

    private val descreen = ModelCatalog.byId("opencomic-ai-descreen-hard-compact-v2")!!

    /** The sizes of the pages a [descreening] reader's model ran on, once [recording]. */
    private val ranOn = LinkedHashSet<Dims>()
    private var recording = false

    /** Has [ai] made anew run [descreen] alone on [book], its model open already. */
    private fun descreening() {
        own[book] = AiPicks.NONE.with(AiStep.DESCREEN, descreen.id)
        install(descreen)
        ai.close()
        ai = reader(runtime = FakeRuntime(make = { gpu, _ ->
            val m = FakeModel(scale = 1, reach = 1, onGpu = gpu)
            object : TileModel by m {
                override fun run(src: Bitmap, input: Box, dst: Bitmap?, crop: Box?, dx: Int, dy: Int): Dims? {
                    if (recording) ranOn += Dims(src.width, src.height)
                    return m.run(src, input, dst, crop, dx, dy)
                }
            }
        }))
        // Opened, its checks done.
        ai.enhance(bookOf(), 2, target, 40, 60) { false }
        recording = true
    }

    @Test
    fun aDescreenModelRunsAtTheReadingSizeThenOnTheWholePageForAZoom() {
        descreening()
        val b = bookOf(90, 135)
        val fit = Target(60, 90)
        ai.zoomed(b, 0)
        val told = ArrayList<Long>()
        val made = ai.enhance(b, 0, fit, 60, 90, making = { told += it }, detailBytes = Long.MAX_VALUE) { false } as AiOutcome.Done
        assertEquals(setOf(Dims(60, 90)), ranOn)
        assertEquals(60, made.bitmap.width)
        assertNull("too small to zoom into", made.detail)
        assertEquals(emptyList<Long>(), told)
        assertTrue(ai.stored(b, 0, fit, 60, 90))
        assertFalse(ai.keepsDetail(b, 0, fit, 60, 90))
        assertTrue("zooms enlarge it", ai.readsReduced(b, 0, fit, 60, 90))
        assertFalse("shown as large as it is", ai.readsReduced(b, 0, Target(90, 135), 90, 135))
        assertNull(ai.note(b, 0)!!.why)

        ranOn.clear()
        val zoomed = ai.enhance(b, 0, fit, 60, 90, making = { told += it }, detailBytes = Long.MAX_VALUE, remake = true) { false } as AiOutcome.Done
        assertEquals(setOf(Dims(90, 135)), ranOn)
        assertEquals("the zoom's detail whole", 90L * 135 * 4, zoomed.detail!!.byteCount)
        assertEquals(setOf(90L * 135 * 4), told.toSet())
        zoomed.detail!!.release()

        // Kept with that detail from then on, the page as it was read.
        ranOn.clear()
        val back = ai.readBack(b, 0, fit, 60, 90, Long.MAX_VALUE)!!
        assertTrue(back.bitmap.sameAs(made.bitmap))
        assertEquals(90L * 135 * 4, back.detail!!.byteCount)
        back.detail!!.release()
        assertEquals("nothing run", emptySet<Dims>(), ranOn)
        val fresh = reader()
        try {
            assertTrue("found before its size is read", fresh.stored(b, 0, fit, 60, 90))
            assertTrue("may be, before its size is read", fresh.readsReduced(b, 0, fit, 60, 90))
        } finally {
            fresh.close()
        }
        own[book] = AiPicks.NONE.with(AiStep.UPSCALE, upscale.id)
        val upscaling = reader()
        try {
            assertFalse("no descreen model", upscaling.readsReduced(b, 0, fit, 60, 90))
        } finally {
            upscaling.close()
        }
    }

    @Test
    fun aPageDescreenedAtItsPrintedSizeKeepsThatOutputForZoomsInMemoryOnly() {
        // A US page, 16.8 cm wide, prints 60 px wide: twice the 30 it shows at.
        ppi = 60 * 2.54 / 16.8
        descreening()
        val b = bookOf(90, 135)
        val fit = Target(30, 45)
        ai.zoomed(b, 0)
        val told = ArrayList<Long>()
        val made = ai.enhance(b, 0, fit, 30, 45, making = { told += it }, detailBytes = Long.MAX_VALUE) { false } as AiOutcome.Done
        assertEquals(setOf(Dims(60, 90)), ranOn)
        assertEquals(30, made.bitmap.width)
        val detail = made.detail as ProcessedDetail
        assertEquals(60, detail.readWidth)
        assertEquals(60L * 90 * 4, detail.byteCount)
        assertEquals(setOf(60L * 90 * 4), told.toSet())
        detail.release()
        assertTrue(ai.readsReduced(b, 0, fit, 30, 45))
        assertFalse("a zoom past it needs the whole page", ai.keepsDetail(b, 0, fit, 30, 45))

        val zoomed = ai.enhance(b, 0, fit, 30, 45, detailBytes = Long.MAX_VALUE, remake = true) { false } as AiOutcome.Done
        assertEquals("the whole page", 0, (zoomed.detail as ProcessedDetail).readWidth)
        assertEquals(90L * 135 * 4, zoomed.detail!!.byteCount)
        zoomed.detail!!.release()
        assertTrue(ai.keepsDetail(b, 0, fit, 30, 45))
    }

    @Test
    fun aDescreenModelRunsOnTheWholePageWhereItIsReadNoSmaller() {
        descreening()
        val made = ai.enhance(bookOf(60, 90), 0, Target(60, 90), 60, 90, detailBytes = Long.MAX_VALUE) { false } as AiOutcome.Done
        assertEquals(setOf(Dims(60, 90)), ranOn)
        assertEquals("its output serves zooms", 60L * 90 * 4, made.detail!!.byteCount)
        made.detail!!.release()
    }

    @Test
    fun aPageWhoseCropIsFoundAtItsDecodeIsDescreenedAtItsReadingSizeToo() {
        descreening()
        val b = Book(90, 135, "id:${book.hex}", planned = true)
        val cropped = Target(60, 90, autoCrop = true)
        assertNull((ai.enhance(b, 0, cropped, 60, 90, detailBytes = Long.MAX_VALUE) { false } as AiOutcome.Done).detail)
        assertEquals(setOf(Dims(60, 90)), ranOn)
        ranOn.clear()
        (ai.enhance(b, 0, cropped, 60, 90, detailBytes = Long.MAX_VALUE, remake = true) { false } as AiOutcome.Done).detail!!.release()
        assertEquals(setOf(Dims(90, 135)), ranOn)
    }

    @Test
    fun theReadingSizeFollowsEveryFit() {
        val size = intArrayOf(3000, 4500)
        fun reading(t: Target, size: IntArray = intArrayOf(3000, 4500)): Dims? {
            val a = t.area(size[0], size[1])
            val shown = t.plan((a[2] - a[0]).toDouble(), (a[3] - a[1]).toDouble())
            return ReaderAi.planned(listOf(descreen), t, size, shown.width, shown.height)!!.single().reading
        }
        assertEquals("fit screen", Dims(1800, 2700), reading(Target(1800, 2900)))
        assertEquals("fit width, a column's pages too", Dims(2400, 3600), reading(Target(2400, 0)))
        assertEquals("fit height", Dims(1600, 2400), reading(Target(0, 2400)))
        assertEquals("stretched: the larger axis", Dims(2100, 3150), reading(Target(1800, 3150, minty.emanata.reader.Fit.STRETCH)))
        assertEquals("a page of a pair: its half of the screen", Dims(1600, 2400), reading(Target(1600, 2400)))
        assertEquals("half of a spread in one file", Dims(1800, 2700), reading(Target(1800, 2700, half = Half.LEFT), intArrayOf(6000, 4500)))
        assertEquals("cropped", Dims(1800, 2700), reading(Target(1800, 2700, box = minty.emanata.reader.Box(0.1, 0.1, 0.9, 0.9))))
        assertNull("as large as it is", reading(Target(3000, 4500)))
        assertNull("larger", reading(Target(3600, 5400)))
        // Emanata Quick Descreen finds its dot screens at full size.
        assertNull(ReaderAi.planned(listOf(BuiltInModels.QUICK_DESCREEN), Target(1800, 2700), size, 1800, 2700)!!.single().reading)
        // With an upscaler that runs too, the descreen sees the page as the upscaler does: whole.
        val both = ReaderAi.planned(listOf(descreen, upscale), Target(2400, 3600), intArrayOf(2800, 4200), 2400, 3600, AiThresholds(upscalePct = 50), limits = PageLimits(maxOutputPixels = 60_000_000))!!
        assertEquals(listOf(null, null), both.map { it.reading })
        assertEquals(2, both.size)
    }

    @Test
    fun aPageReadAsItFitsIsReducedToExactlyItsShownSize() {
        fun check(t: Target, w: Int, h: Int) {
            val shown = t.plan(w.toDouble(), h.toDouble())
            val step = ReaderAi.planned(listOf(descreen), t, intArrayOf(w, h), shown.width, shown.height, AiThresholds(cleanupPct = AiThresholds.ALWAYS))!!.single()
            assertEquals("$w x $h", Dims(shown.width, shown.height), step.reading)
            assertEquals(shown.width.toLong() * shown.height, step.pixels)
        }
        // By height, by width, and a strip by height, where rounding the short side is worth several pixels of the long one.
        for (w in 2000..3300) check(Target(1480, 1848), w, 4000)
        for (h in 2000..3500) check(Target(1848, 2960), 5000, h)
        for (w in 600..900) check(Target(1848, 2960), w, 8000)

        descreening()
        ai.enhance(bookOf(259, 400), 0, Target(200, 248), 161, 248) { false }
        assertEquals(setOf(Dims(161, 248)), ranOn)
    }

    @Test
    fun aZoomsRemakeNeitherSetsThePaceNorTakesAwayWhatPageInfoSays() {
        descreening()
        val b = Book(600, 900, "id:${book.hex}", onLoad = { now += 100 })
        val fit = Target(400, 600)
        ai.enhance(b, 0, fit, 400, 600, detailBytes = Long.MAX_VALUE) { false }
        assertEquals(100, ai.pageMs(b))
        now += 5_000
        val slowed = Book(600, 900, "id:${book.hex}", onLoad = { now += 1_000 })
        (ai.enhance(slowed, 0, fit, 400, 600, detailBytes = Long.MAX_VALUE, remake = true) { false } as AiOutcome.Done).detail!!.release()
        assertEquals("pages ahead are made at their reading size", 100, ai.pageMs(b))
        // At 100 s a megapixel's pace the page as read takes 24 s, the whole page 54.
        ai.learn(descreen, 1_500_000, RunStats(4, 4, LongArray(4) { 75_000 }, 300_000))
        assertTrue(ai.rateOf(descreen) * 0.24 < PageLimits.DEFAULT_TIMEOUT_MS && ai.rateOf(descreen) * 0.54 > PageLimits.DEFAULT_TIMEOUT_MS)
        assertTrue(ai.enhance(b, 1, fit, 400, 600, detailBytes = Long.MAX_VALUE) { false } is AiOutcome.Done)
        ai.learn(descreen, 1_500_000, RunStats(4, 4, LongArray(4) { 75_000 }, 300_000))
        val loads = b.loads.get()
        val out = ai.enhance(b, 1, fit, 400, 600, detailBytes = Long.MAX_VALUE, remake = true) { false }
        assertEquals(Fallback.TIMEOUT, (out as AiOutcome.Skipped).why)
        assertEquals("told before its decode", loads, b.loads.get())
        assertNull("still shown processed", ai.note(b, 1)!!.why)
    }

    @Test
    fun aSlowChainGetsMoreTimeUpToALimit() {
        val fast = listOf(upscale)
        val slowPair = listOf(ModelCatalog.byId("opencomic-ai-descreen-hard-fast-v3-256")!!, ModelCatalog.byId("realesr-animevideov3-x2")!!)
        val reference = 1_500_000L
        assertEquals(PageLimits.DEFAULT_TIMEOUT_MS, ai.limitsFor(fast, listOf(ChainStep(0, reference))).timeoutMs)
        // Cool 15.4 + 10.8 s on the reference page: 2.5 times that in the reader.
        assertEquals(65_500L, ai.limitsFor(slowPair, listOf(ChainStep(0, reference), ChainStep(1, reference))).timeoutMs)
        // A 3 MP scan through the slow descreen alone: 30.8 s cool, 77 s in the reader.
        assertEquals(77_000L, ai.limitsFor(slowPair.take(1), listOf(ChainStep(0, 2 * reference))).timeoutMs)
        // A 1.5 MP page in pieces whose inputs hold twice its pixels: timed by that work.
        assertEquals(77_000L, ai.limitsFor(slowPair.take(1), listOf(ChainStep(0, reference))) { 2 * it.pixels }.timeoutMs)
        // A 6 MP one: held to the most a page may take.
        assertEquals(ReaderAi.MAX_TIMEOUT_MS, ai.limitsFor(slowPair.take(1), listOf(ChainStep(0, 4 * reference))).timeoutMs)
    }

    @Test
    fun aModelTimedWhileReadingStartsFromThatTimeAndIsGivenEnough() {
        val nomosUni = ModelCatalog.byId("2x-nomosuni-compact-multijpg")!!
        own[book] = AiPicks.NONE.with(AiStep.UPSCALE, nomosUni.id)
        assertEquals(22_000L, ai.pageMs(bookOf()))
        // Its limit goes by its time alone: 2.5 times 9.8 s a reference page, past the 44 s a page of twice that takes while reading.
        assertEquals(49_000L, ai.limitsFor(listOf(nomosUni), listOf(ChainStep(0, 3_000_000L))).timeoutMs)
        ai.learn(nomosUni, 1_500_000, RunStats(4, 4, longArrayOf(1_000, 1_000, 1_000, 1_000), 4_000))
        assertEquals("as measured", 4_000L, ai.pageMs(bookOf()))
    }

    @Test
    fun aPagesTimeIsLearnedFromTheModelsRuns() {
        install(upscale)
        val b = bookOf(400, 600)
        val before = ai.pageMs(b)
        assertEquals("the catalog's reference time", upscale.pageMs, before)
        assertTrue(ai.enhance(b, 0, Target(500, 750), 500, 750) { false } is AiOutcome.Done)
        assertTrue("measured: fake models are fast", ai.pageMs(b) < before)
        assertTrue(ai.rateOf(upscale) < ReaderAi.priorRate(upscale))
    }

    @Test
    fun aTinyPageDoesNotMakeTheModelsSeemTooSlowForTheNext() {
        install(upscale)
        var tileMs = 0L
        ai.close()
        // About the model's own pace: a page of 1000 x 1500 takes some 70 tiles.
        ai = reader(runtime = FakeRuntime(make = { gpu, _ -> FakeModel(onGpu = gpu, onRun = { now += tileMs }) }))
        val logo = Book(40, 40, "id:${book.hex}", onLoad = { tileMs = upscale.pageMs / 70 })
        assertTrue(ai.enhance(logo, 0, Target(80, 80), 80, 80) { false } is AiOutcome.Done)
        assertEquals("one tile for 40 x 40 pixels tells no pace", ReaderAi.priorRate(upscale), ai.rateOf(upscale), 1e-9)
        assertEquals("nor what a page takes", upscale.pageMs, ai.pageMs(logo))
        val page = Book(1000, 1500, "id:${BookId(0xbb).hex}")
        assertTrue(ai.enhance(page, 1, Target(1200, 1800), 1200, 1800) { false } is AiOutcome.Done)
        assertNotEquals("a whole page's does", ReaderAi.priorRate(upscale), ai.rateOf(upscale), 1e-9)
    }

    @Test
    fun aThinStripTellsNoPace() {
        install(upscale)
        var tileMs = 0L
        ai.close()
        ai = reader(runtime = FakeRuntime(make = { gpu, _ -> FakeModel(onGpu = gpu, onRun = { now += tileMs }) }))
        for ((w, h) in listOf(2400 to 80, 32 to 6000)) {
            val strip = Book(w, h, "id:${BookId(w.toLong()).hex}", onLoad = { tileMs = upscale.pageMs / 70 })
            assertTrue(ai.enhance(strip, 0, Target(w * 5 / 4, h * 5 / 4), w * 5 / 4, h * 5 / 4) { false } is AiOutcome.Done)
            assertEquals("$w x $h", ReaderAi.priorRate(upscale), ai.rateOf(upscale), 1e-9)
        }
        // A banner of two rows of tiles, both full, keeps a page's own pace.
        val banner = Book(1600, 350, "id:${BookId(0xbb).hex}")
        assertTrue(ai.enhance(banner, 0, Target(1920, 420), 1920, 420) { false } is AiOutcome.Done)
        assertNotEquals(ReaderAi.priorRate(upscale), ai.rateOf(upscale), 1e-9)
        assertEquals(1.0, ai.rateOf(upscale) / ReaderAi.priorRate(upscale), 0.35)
    }

    @Test
    fun aPagesTimeFollowsTheModelsItsLastPageRan() {
        val cleanup = ModelCatalog.forStep(AiStep.ARTIFACTS).first()
        prefs.setAiModel(AiStep.ARTIFACTS, cleanup.id)
        ai.refresh()
        install(cleanup)
        install(upscale)
        // Pages 0 and 2 shown enlarged run both models in 1 s; page 1 shown at 67 % runs the cleanup alone in 0.1 s.
        val b = Book(360, 540, "id:${book.hex}", onLoad = { now += if (it == 1) 100 else 1_000 })
        val large = Target(480, 720)
        assertTrue(ai.enhance(b, 0, large, 480, 720) { false } is AiOutcome.Done)
        assertEquals(1_000, ai.pageMs(b))
        assertTrue(ai.enhance(b, 1, Target(240, 360), 240, 360) { false } is AiOutcome.Done)
        assertEquals(100, ai.pageMs(b))
        assertTrue(ai.enhance(b, 2, large, 480, 720) { false } is AiOutcome.Done)
        assertEquals("not averaged with the cheaper page", 1_000, ai.pageMs(b))
    }

    @Test
    fun aPageItsModelsWouldTakeTooLongForOpensNoneOfThem() {
        val slow = listOf("opencomic-ai-descreen-hard-compact-v2", "opencomic-ai-artifact-removal-compact-v2").map { ModelCatalog.byId(it)!! }
        assertEquals("a step each", 2, slow.map { it.step }.distinct().size)
        prefs.setAiModel(AiStep.UPSCALE, null)
        slow.forEach {
            prefs.setAiModel(it.step, it.id)
            install(it)
        }
        ai.refresh()
        // 23 MP: each model alone fits the longest time a page gets, both do not.
        val b = bookOf(4_000, 5_750)
        var started = 0
        val out = ai.enhance(b, 0, Target(4_000, 5_750), 4_000, 5_750, models = { started++ }) { false }
        assertEquals(Fallback.TIMEOUT, (out as AiOutcome.Skipped).why)
        assertEquals("not decoded", 0, b.loads.get())
        assertTrue("no model opened", runtime.asked.isEmpty())
        assertEquals("nor shown as working", 0, started)
        assertEquals(Fallback.TIMEOUT, ai.note(b, 0)!!.why)
    }

    /** A page of a 600 x 900 book shown larger than it is. */
    private val enlarged = Target(800, 1200)

    /** A reader whose model takes [tileMs] a tile once it runs on a page, and a book of [enlarged] pages, each turned past [turnMs] after its load. */
    private inner class Turned(tileMs: Long, turnMs: Long) {
        private var each = 0L
        private var loadedAt = Long.MAX_VALUE / 2
        val book = Book(600, 900, "id:${this@ReaderAiTest.book.hex}", onLoad = {
            each = tileMs
            loadedAt = now
        })

        init {
            ai.close()
            ai = reader(runtime = FakeRuntime(make = { gpu, _ -> FakeModel(onGpu = gpu, onRun = { now += each }) }))
        }

        /** Reads page [index], turned past before it is done. */
        val turn = { index: Int ->
            assertThrows(java.util.concurrent.CancellationException::class.java) { ai.enhance(book, index, enlarged, 800, 1200) { now - loadedAt >= turnMs } }
            loadedAt = Long.MAX_VALUE / 2
        }
    }

    @Test
    fun aModelSlowerThanThePaceIsKnownAsSlowThoughNoPageFinishes() {
        install(upscale)
        // How many tiles a page takes, then as long each as makes it 14 s.
        val counting = FakeRuntime()
        ai.close()
        ai = reader(runtime = counting)
        var before = 0
        fun runs() = counting.opened.sumOf { (it as FakeModel).runs.get() }
        ai.enhance(Book(600, 900, null, onLoad = { before = runs() }), 0, enlarged, 800, 1200) { false }
        val tiles = runs() - before
        assertTrue("$tiles tiles", tiles >= 10)
        val read = Turned(tileMs = 14_000L / tiles, turnMs = 6_000)
        assertEquals("the catalog's time before any page", 0, minty.emanata.ui.AiLead.of(ai.pageMs(read.book), 6_000, 0))
        read.turn(0)
        val learned = ai.pageMs(read.book)
        assertTrue("$learned ms", learned in 13_500..14_000)
        assertEquals("work starts two pages ahead", 2, minty.emanata.ui.AiLead.of(learned, 6_000, 0))
        assertEquals("its rate too", learned / 0.54, ai.rateOf(upscale), 10.0)
        read.turn(1)
        assertEquals("a steady pace stays", learned.toDouble(), ai.pageMs(read.book).toDouble(), 5.0)
    }

    @Test
    fun aPageTurnedPastAfterAFewTilesTeachesNothing() {
        install(upscale)
        val read = Turned(tileMs = 1_000, turnMs = 3_000)
        read.turn(0)
        assertEquals(ReaderAi.priorRate(upscale), ai.rateOf(upscale), 1e-9)
        assertEquals(upscale.pageMs, ai.pageMs(read.book))
    }

    @Test
    fun aRunStoppedByItsPaceIsLearnedWithItsWarmUpCountedOnce() {
        val prior = ReaderAi.priorRate(upscale)
        // Fewer tiles than the pace check needs: nothing learned.
        ai.learn(upscale, 1_500_000, RunStats(1, 70, longArrayOf(9_000), 9_000))
        ai.learn(upscale, 1_500_000, RunStats(2, 70, longArrayOf(2_000, 50), 2_050))
        ai.learn(upscale, 1_500_000, RunStats(3, 70, longArrayOf(2_000, 50, 50), 2_100))
        assertEquals(prior, ai.rateOf(upscale), 1e-9)
        // Stopped after 4 of 70 tiles: 2 s warm-up, then 300 ms a tile, 21.3 s for the page.
        ai.learn(upscale, 1_500_000, RunStats(4, 70, longArrayOf(2_000, 300, 300, 300), 2_900))
        assertEquals((2_000 + 69 * 300) / 1.5, ai.rateOf(upscale), 1e-9)
    }

    @Test
    fun aLearnedRateIsKeptAsTheModelsPageTimeHere() {
        val times = PageTimes(File(tmp.newFolder(), "times"))
        val reader = ReaderAi(prefs, { own[it] }, models, store, runtime, { stop }, { downloads += it.id }, threads = 2, times = times)
        try {
            reader.learn(upscale, 1_500_000, RunStats(3, 3, longArrayOf(1_000, 1_000, 1_000), 3_000))
            assertEquals(3_000L, times.pageMs(upscale))
            // A 3 MP page at the same pace: the same time for a reference page.
            reader.learn(upscale, 3_000_000, RunStats(3, 3, longArrayOf(2_000, 2_000, 2_000), 6_000))
            assertEquals(3_000L, times.pageMs(upscale))
            // Each page moves it a quarter of the way.
            reader.learn(upscale, 1_500_000, RunStats(3, 3, longArrayOf(3_000, 3_000, 3_000), 9_000))
            assertEquals(4_500L, times.pageMs(upscale))
        } finally {
            reader.close()
        }
    }

    @Test
    fun aNewReaderStartsFromTheTimesKnownOnThisDevice() {
        val nomosUni = ModelCatalog.byId("2x-nomosuni-compact-multijpg")!!
        own[book] = AiPicks.NONE.with(AiStep.UPSCALE, nomosUni.id)
        val times = PageTimes(File(tmp.newFolder(), "times"))
        val reader = ReaderAi(prefs, { own[it] }, models, store, runtime, { stop }, { downloads += it.id }, threads = 2, times = times)
        try {
            assertEquals("none learned", 22_000L, reader.pageMs(bookOf()))
            times.keep(upscale, upscale.pageMs / 2)
            assertEquals("at another model's pace", 11_000L, reader.pageMs(bookOf()))
            times.keep(nomosUni, 5_000)
            assertEquals("its own", 5_000L, reader.pageMs(bookOf()))
            reader.learn(nomosUni, 1_500_000, RunStats(4, 4, longArrayOf(1_000, 1_000, 1_000, 1_000), 4_000))
            assertEquals("as this reader measured", 4_000L, reader.pageMs(bookOf()))
        } finally {
            reader.close()
        }
    }

    @Test
    fun aNewReadersFirstPageDoesNotReplaceTheTimeKept() {
        val times = PageTimes(File(tmp.newFolder(), "times"))
        times.keep(upscale, 3_000)
        val reader = ReaderAi(prefs, { own[it] }, models, store, runtime, { stop }, { downloads += it.id }, threads = 2, times = times)
        try {
            reader.learn(upscale, 1_500_000, RunStats(3, 3, longArrayOf(2_000, 2_000, 2_000), 6_000))
            assertEquals(3_750L, times.pageMs(upscale))
        } finally {
            reader.close()
        }
    }
}
