package minty.emanata.ai

import android.content.ComponentCallbacks2
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import minty.emanata.data.BookId
import minty.emanata.data.BookIds
import minty.emanata.data.Library
import minty.emanata.data.Prefs
import minty.emanata.reader.Cancellation
import minty.emanata.reader.Decoders
import minty.emanata.reader.HiddenPages
import minty.emanata.reader.LeasedDetail
import minty.emanata.reader.NativeResampler
import minty.emanata.reader.PageSource
import minty.emanata.reader.Plan
import minty.emanata.reader.ProcessedDetail
import minty.emanata.reader.Target
import minty.emanata.reader.Urgency
import minty.emanata.util.Traces
import java.io.File
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Image processing of the reader's pages, as [minty.emanata.ui.PageAdapter] asks for it through an [AiQueue]. */
interface PageEnhancer {
    /** The thread [enhance] runs on. */
    val worker: CoroutineDispatcher

    /** The thread [readKept] runs on, so pages kept on disk need not wait for the models on [worker]. */
    val keptWorker: CoroutineDispatcher get() = worker

    /** True when the pages of the book [source] reads go through AI: a chain is chosen for it. Cheap; any thread. */
    fun enhances(source: PageSource): Boolean

    /** About how long a page of the book [source] reads takes to process, from start to shown; 0 when unknown. Cheap; any thread. */
    fun pageMs(source: PageSource): Long = 0

    /** True when page [index] of [source], as [enhance] would make it, is kept on disk: read back at once. Cheap. */
    fun stored(source: PageSource, index: Int, target: Target, width: Int, height: Int): Boolean = false

    /** True when page [index] of [source], as [enhance] would make it, is kept on disk with its zoom detail: [readBack] reads both. Cheap. */
    fun keepsDetail(source: PageSource, index: Int, target: Target, width: Int, height: Int): Boolean = false

    /**
     * True when a model of [source]'s chain takes its page [index], shown as [target] at [width] x
     * [height], at its reading size ([AiPages.atReading]), or may where that is unknown: zooms
     * enlarge the page as made until it is made whole. Cheap; main thread; reads no page.
     */
    fun readsReduced(source: PageSource, index: Int, target: Target, width: Int, height: Int): Boolean = false

    /**
     * Page [index] of [source] with its zoom detail (within [detailBytes]), both read back from
     * disk, no model run: [enhance]'s outcome for a page kept with its detail; null when either
     * is not kept. Blocking; any thread but [worker], so it never waits on a page under way.
     */
    fun readBack(source: PageSource, index: Int, target: Target, width: Int, height: Int, detailBytes: Long): AiOutcome.Done? = null

    /**
     * Page [index] of [source] read back from disk, no model opened or run: [enhance]'s outcome
     * for a page kept, with its zoom detail if that is kept too and [detailBytes] is above 0;
     * null when the page is not kept or does not read. Blocking; stops once [canceled].
     */
    fun readKept(
        source: PageSource, index: Int, target: Target, width: Int, height: Int, detailBytes: Long, canceled: () -> Boolean
    ): AiOutcome.Done? = null

    /** The chain the pages of [source] go through, as a key that changes with any of its models; null for none. Cheap; main thread. */
    fun chainKey(source: PageSource): String? = null

    /**
     * Says page [index] of [source] was zoomed in: from now on, in this run and later ones, the
     * zoom details of its book's pages made are kept on disk, starting with this page's if still
     * held. Cheap; main thread.
     */
    fun zoomed(source: PageSource, index: Int) {}

    /** Says the reader is at page [index] of [source]: the zoom details on disk nearest it are kept longest. Cheap; main thread. */
    fun reading(source: PageSource, index: Int) {}

    /**
     * Whether models run on page [index] of [source] shown as [target] at [width] x [height]: false
     * when it is kept on disk ([stored]) or no model of its chain runs at that size; null while
     * unknown. Cheap; main thread; reads no page.
     */
    fun runs(source: PageSource, index: Int, target: Target, width: Int, height: Int): Boolean? = null

    /**
     * True while the last page put off ([AiOutcome.Later]) was put off for something other than its
     * chain's speed: battery saver, a model not downloaded yet or short of memory, or heat while a
     * job on a whole book is under way, whose doing it may be; false once a page's models run, or a
     * page is put off for heat with no such job. Cheap; any thread.
     */
    fun heldBack(): Boolean = false

    /**
     * Page [index] of [source], shown as [target] lays it out at [width] x [height], processed:
     * read back from disk, or made from the page at full detail and stored. Blocking; stops
     * once [canceled], but for a model opening for it, which opens first for the pages after it;
     * waits between tiles while [held] (the reader moving). Calls [models] as models start on the page (opening or running), at most once; never for a page read back,
     * put off before its models open, or needing none. Calls [making], once or more, with about the
     * bytes the page's [AiOutcome.Done.detail] will take, as an output that leads to one is being
     * made; never for a page that no model of its chain changes. With [detailBytes] above 0, a page made
     * keeps the models' output at full size, within [detailBytes], as its
     * [AiOutcome.Done.detail], also on disk, unless a model took the page at its reading size
     * ([ChainStep.reading]): it has none, or where that is its printed size, larger than it
     * shows, that output, never on disk ([ProcessedDetail.readWidth]). A page read back brings the detail kept with it, if
     * any. [remake] makes the page even when it is kept on disk, for its detail, every model on
     * the whole page, unless that detail is kept too.
     */
    fun enhance(
        source: PageSource, index: Int, target: Target, width: Int, height: Int, held: () -> Boolean = { false }, models: () -> Unit = {},
        making: (bytes: Long) -> Unit = {}, detailBytes: Long = 0, remake: Boolean = false, canceled: () -> Boolean
    ): AiOutcome
}

/**
 * The reader's image processing: each book's chain ([AiChain.forBook]: its own picks, else its
 * folder's over the default chain of its [ChainKind]), models opened once as [Session]s and kept until closed ([closeModels]), pages kept on disk
 * ([ProcessedStore]). A page is processed from its full-size decode (pages past the output cap,
 * [MAX_INPUT_PIXELS], are skipped) and resampled to exactly the plain page's size, so it swaps in without
 * a jump; the models' output at full size is handed on as the page's detail for zooms, and kept
 * on disk beside the page ([ProcessedStore.putDetail]). A descreen model that runs last takes the
 * page at its reading size ([AiPages.atReading]), which leaves no detail past that size: a zoom has the page made
 * again whole. Puts pages off ([AiOutcome.Later]) while [gate] says stop (heat, battery saver) or a
 * model is still downloading ([download] starts those missing, unless its download failed: a pick
 * or Settings starts that again; a 2x choice whose download failed counts as none, [blocked]; one held for the user's OK is put off and listed in [started]); skips pages of vector books,
 * pages drawn in bands, and pages read at a size where no model of the chain runs
 * ([thresholds], read for each page: [AiPages.steps]): the size a page shows at, or its printed
 * size where reading it takes zooming in ([ReadSize], from each book's [shape] and [ppi]).
 */
class ReaderAi internal constructor(
    private val prefs: Prefs,
    private val ownPicks: (BookId) -> AiPicks?,
    private val models: ModelStore,
    internal val store: ProcessedStore,
    private val runtime: InferenceRuntime,
    private val gate: () -> Fallback?,
    private val download: (AiModel) -> Unit,
    private val threads: Int = NativeResampler.threads,
    private val limits: PageLimits = PageLimits(),
    /** The memory a model may take as it opens ([ModelMemory]). */
    private val memory: () -> Long = { Long.MAX_VALUE },
    /** Milliseconds on a clock that never jumps. */
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    /** The display sizes at which the chain's models run, as set now. */
    private val thresholds: () -> AiThresholds = { AiThresholds() },
    /** What runs shader chains ([ShaderModel]); [runtime] runs the rest. */
    private val shaders: ShaderRuntime = GlesShaders,
    /** Where shader chains keep their compiled passes; null: compiled at every open. */
    private val programs: File? = null,
    /** Where this device's tile sizes for catalog models are kept ([TileTuning]); null: [TileSizing.DEFAULT_MAX] at most. */
    private val tiles: TileChoices? = null,
    /** How a model's GPU is timed against the CPU at its first open, the faster kept with [tiles] ([TileTuning.engines]); null: the GPU whenever it passes its checks. */
    private val engines: EngineTiming? = null,
    /** Where the page times measured here are kept for the AI settings' load estimate ([AiLoad]); null: nowhere. */
    private val times: PageTimes? = null,
    /** The screen's physical pixels per inch ([ReadSize.ppiOf]); 0 or less: unknown, pages judged at the size they show at. */
    private val ppi: () -> Double = { 0.0 },
    /** Where the models this reader lets go are held a while for the next reader ([releaseModels]); null: closed at once. */
    private val held: HeldModels? = null,
    /** True while battery saver holds AI back, as [gate] reads it; false: [gate] stops for heat alone. */
    private val saving: () -> Boolean = { false },
    /** True when a model's download failed or is held other than for the user's OK ([ModelDownloads.blocks]): a 2x choice so blocked counts as none. */
    private val blocked: (AiModel) -> Boolean = { false },
    /** What runs Emanata Quick Descreen's passes ([QuickDescreen]). */
    private val descreen: DescreenGpu = GlesDescreen,
    /** The AI picks of a folder's books without their own ([minty.emanata.data.Library.folderAiPicks]); null for a folder without any. */
    private val folderPicks: (String) -> AiPicks? = { null },
    /** Tells a job on a whole book while a page read needs models: it lets go of its own first. */
    private val turns: AiTurns = AiTurns(),
    /** The thread its models live on, all they do run there; null: the readers' ([EXECUTOR]). */
    private val thread: Executor? = null,
    /** The most [memory] may ever say here ([ModelMemory.most]): a model needing more never opens. */
    private val mostMemory: () -> Long = { Long.MAX_VALUE }
) : PageEnhancer, AutoCloseable {

    override val worker: CoroutineDispatcher get() = WORKER

    override val keptWorker: CoroutineDispatcher get() = KEPT

    /** True once [close]d: no model opens any more. */
    @Volatile
    private var closed = false

    /** True once a model was asked for: [closeModels] has something to close, or soon may. */
    @Volatile
    private var used = false

    /** True until this reader first tells the models its books keep ([closeModels]) or lets them go: models [held] wait for it. */
    private val waiting = AtomicBoolean(held != null)

    init {
        held?.waitFor()
    }

    /** A book's [chain], read in [generation] for its [kind], [id] and [folder]: stale once any of them moved. */
    private class Cached(val generation: Int, val kind: ChainKind, val id: BookId?, val folder: String?, val chain: List<AiModel>)

    /** Each book's chain by its key ("" for none), until [refresh] or its kind, ID or folder changes. */
    private val chains = ConcurrentHashMap<String, Cached>()

    /** Counts [refresh]es: a chain read before one is read again. */
    private val generation = AtomicInteger()

    /** Each model's milliseconds per megapixel of input as measured here, by model id ([rateOf]). */
    private val rates = ConcurrentHashMap<String, Double>()

    /** How long a page took from start to shown, by chain ([AiChain.signature]) and the models that ran ([AiPages.runKey]), smoothed. */
    private val pageTimes = ConcurrentHashMap<String, Long>()

    /** The models that ran on each chain's last page made ([AiPages.runKey]), by chain ([AiChain.signature]). */
    private val lastRuns = ConcurrentHashMap<String, String>()

    /** Page sizes read so far, by book key, page and entry ([placeOf]): [stored] decides the models that run from them without a read. */
    private val sizes = ConcurrentHashMap<String, IntArray>()

    /** The rules [rulesMoved] last saw. */
    @Volatile
    private var rulesSeen: Rules = rules()

    /** Models opened so far by model id; a model that would not open maps to none. Worker thread only. */
    private val sessions = HashMap<String, Session?>()

    /** A page under way, and the models let go of since it began. */
    private class Underway {
        /** The models kept (ids) by every [closeModels] and [releaseModels] since; null before the first. */
        @Volatile
        private var kept: Set<String>? = null

        fun keepOnly(ids: Set<String>) {
            kept = kept?.intersect(ids) ?: ids
        }

        /** True once no book runs model [id] any more or the reader let its models go. */
        fun letGo(id: String): Boolean = kept?.let { id !in it } == true
    }

    /** The reader's page under way; null for none, and for a job's. Set on the worker thread, read on any. */
    @Volatile
    private var underway: Underway? = null

    /** The model each of [sessions] opened, by model id. Worker thread only. */
    private val openedAs = HashMap<String, AiModel>()

    /** Why each model that did not open last time did not, by model id; gone once it opens. */
    private val refusals = ConcurrentHashMap<String, ModelRefusal>()

    /** Models that need more memory than this device ever gives one ([mostMemory]), by id. Worker thread only. */
    private val neverFit = HashSet<String>()

    /** Times in a row each model was refused for memory, by model id. Worker thread only. */
    private val shortOfMemory = HashMap<String, Int>()

    /** When each model was last refused for memory ([clock]), by model id. Worker thread only. */
    private val shortOfMemoryAt = HashMap<String, Long>()

    /** The Book IDs of books whose key holds none ([BookIds.keyOf] made it from the path when the ID could not be read). */
    private val ids = ConcurrentHashMap<String, BookId>()

    /** The default chain each book runs without picks of its own, by its key ("" for none) as [kind] told it; [ChainKind.OTHER] untold. */
    private val kinds = ConcurrentHashMap<String, ChainKind>()

    /** The folder each book is in, by its key ("" for none) as [folder] told it; none untold. */
    private val folders = ConcurrentHashMap<String, String>()

    /** Each book's shape by its key ("" for none) as [shape] told it; [BookShape.UNKNOWN] untold. */
    private val shapes = ConcurrentHashMap<String, BookShape>()

    /** What AI last did with each page made, read back or skipped, by [placeOf]. */
    private val notes = ConcurrentHashMap<String, AiNote>()

    /** Reads every book's chain again: after the global, a folder's or a book's own picks changed. */
    fun refresh() {
        generation.incrementAndGet()
        chains.clear()
    }

    /** Says the book keyed [key] is [id], as the reader found it, so its own picks apply though its key holds no ID. */
    fun know(key: String?, id: BookId?) {
        if (key == null || id == null || BookIds.parseKey(key) != null) return
        ids[key] = id
    }

    /** Says the book keyed [key] runs [kind]'s default chain unless it has picks of its own ([ChainKind.resolve]). */
    fun kind(key: String?, kind: ChainKind) {
        kinds[key.orEmpty()] = kind
    }

    /** Says the book keyed [key] is in folder [path] (null: in none known), whose picks it runs unless it has its own. */
    fun folder(key: String?, path: String?) {
        if (path == null) folders.remove(key.orEmpty()) else folders[key.orEmpty()] = path
    }

    /** The default chain the book keyed [key] runs without picks of its own, as last told ([kind]). */
    fun kindOf(key: String?): ChainKind = kinds[key.orEmpty()] ?: ChainKind.OTHER

    /**
     * Says the pages of the book keyed [key] are of [shape]; the shape they were read by before
     * ([BookShape.UNKNOWN] untold) when it was another, else null. Pages planned under it may
     * need other models now ([replanned]).
     */
    fun shape(key: String?, shape: BookShape): BookShape? {
        val was = shapes.put(key.orEmpty(), shape) ?: BookShape.UNKNOWN
        return was.takeIf { it != shape }
    }

    /**
     * Says the [sizes] of [source]'s pages, by index, found by the reader (null: unknown), so
     * [replanned] and [stored] judge those pages without reading them.
     */
    fun knowSizes(source: PageSource, sizes: Array<IntArray?>) {
        if (source.bookKey == null) return
        for ((i, s) in sizes.withIndex()) if (s != null && i < source.pageCount) this.sizes.putIfAbsent(placeOf(source, i), s)
    }

    /**
     * True when page [index] of [source], shown as [target] lays it out at [width] x [height],
     * is read otherwise now than under the shape [was] its book had: of another class, by
     * other models, or, its size unknown, kept under another key. Main thread; reads nothing.
     */
    fun replanned(source: PageSource, index: Int, target: Target, width: Int, height: Int, was: BookShape): Boolean {
        val chain = chainFor(source.bookKey)
        if (chain.isEmpty() || source.isVector) return false
        val now = readSize(source.bookKey) ?: return false
        if (now.shape == was) return false
        if (now.shape.pageClass != was.pageClass) return true
        val before = ReadSize(was, now.ppi)
        val thresholds = thresholds()
        val size = sizes[placeOf(source, index)]
        val models = modelsOf(source.bookKey, chain)
        if (size != null) {
            val old = runKeyOf(chain, target, size, width, height, thresholds, before, models, limits)
            val new = runKeyOf(chain, target, size, width, height, thresholds, now, models, limits)
            if (old != null || new != null) return old != new
        }
        return AiPages.handles(models, thresholds, before) != AiPages.handles(models, thresholds, now)
    }

    /** The size the pages of the book keyed [book] are read at; null while the screen's ppi is unknown: as they show. */
    internal fun readSize(book: String?): ReadSize? {
        val p = ppi()
        if (p <= 0) return null
        return ReadSize(shapes[book.orEmpty()] ?: BookShape.UNKNOWN, p)
    }

    /** What AI last did with page [index] of [source]; null when it never got to it. Any thread. */
    fun note(source: PageSource, index: Int): AiNote? = notes[placeOf(source, index)]

    /**
     * The chain the pages of the book keyed [book] go through. Kept with what it was read
     * from, so one read on another thread as its kind, ID, folder or the picks change is never kept.
     */
    fun chainFor(book: String?): List<AiModel> {
        val k = book.orEmpty()
        val now = generation.get()
        val kind = kindOf(book)
        val id = book?.let { BookIds.parseKey(it) ?: ids[it] }
        val folder = folders[k]
        chains[k]?.takeIf { it.generation == now && it.kind == kind && it.id == id && it.folder == folder }?.let { return it.chain }
        val chain = AiChain.forBook(prefs, id?.let(ownPicks), kind, folder?.let(folderPicks))
        chains[k] = Cached(now, kind, id, folder, chain)
        return chain
    }

    /** True when the chain kept for the book keyed [book] names an imported model deleted since. */
    fun outdated(book: String?): Boolean = chainFor(book).any { it is UserModel && UserModels.byId(it.id) == null }

    /**
     * What runs in place of an upscaler of the book keyed [book] past the output cap with no 2x
     * choice that fits: its chain kind's fallback setting ([Prefs.aiFallback]); a 2x model not
     * downloaded whose download is [blocked], or no longer there, as none.
     */
    internal fun oversizeOf(book: String?): Oversize = Oversize.of(prefs, kindOf(book)) { !blocked(it) || models.installed(it) }

    /** [chain], the chain of the book keyed [book], as the step decisions see it: with its fallback ([oversizeOf]) and 2x choices not [blocked]. */
    private fun modelsOf(book: String?, chain: List<AiModel>): List<ChainModel> {
        val over = oversizeOf(book)
        return chain.map { ChainModel.of(it, over) { m -> blocked(m) && !models.installed(m) } }
    }

    /** The ids of the models the book keyed [book] may run: [runsOf] its chain, and its fallback 2x model ([oversizeOf]). */
    fun runsFor(book: String?): Set<String> {
        val chain = chainFor(book)
        if (chain.isEmpty()) return emptySet()
        return runsOf(chain) + listOfNotNull((oversizeOf(book) as? Oversize.TwoX)?.model?.id)
    }

    override fun enhances(source: PageSource): Boolean = !source.isVector && chainFor(source.bookKey).isNotEmpty()

    override fun chainKey(source: PageSource): String? =
        if (source.isVector) null else chainFor(source.bookKey).takeIf { it.isNotEmpty() }?.let(AiChain::signature)

    override fun runs(source: PageSource, index: Int, target: Target, width: Int, height: Int): Boolean? {
        val chain = chainFor(source.bookKey)
        if (chain.isEmpty() || source.isVector || stored(source, index, target, width, height)) return false
        // Called on the main thread: a page size not read yet is not read here.
        val size = sizes[placeOf(source, index)] ?: return null
        val plain = target.copy(scaling = target.scaling.unsharpened)
        return planned(chain, plain, size, width, height, thresholds(), readSize(source.bookKey), modelsOf(source.bookKey, chain), limits)?.isNotEmpty()
    }

    override fun readsReduced(source: PageSource, index: Int, target: Target, width: Int, height: Int): Boolean {
        val chain = chainFor(source.bookKey)
        if (chain.isEmpty() || source.isVector) return false
        val models = modelsOf(source.bookKey, chain)
        if (models.none { it.reading }) return false
        val size = sizes[placeOf(source, index)] ?: return true
        val plain = target.copy(scaling = target.scaling.unsharpened)
        val steps = planned(chain, plain, size, width, height, thresholds(), readSize(source.bookKey), models, limits) ?: return true
        return steps.any { it.reading != null }
    }

    /** What [heldBack] says. */
    @Volatile
    private var putOffAside = false

    override fun heldBack(): Boolean = putOffAside

    /** The page is put off for heat or battery saver ([gate]); for heat it goes before a job's when it is tried again ([AiTurns.putOff]). */
    private fun stopped(): AiOutcome {
        val saver = saving()
        putOffAside = saver || turns.job
        if (!saver) turns.putOff()
        return AiOutcome.Later
    }

    private val _started = MutableStateFlow<Set<String>>(emptySet())

    /**
     * The ids of the models this reader started downloading itself for its pages: the reader asks
     * the user's OK for those held for it. All those a page misses are listed at once, after
     * [download] was asked for each, so one dialog asks for them all.
     */
    val started: StateFlow<Set<String>> = _started

    /**
     * The time of a page that runs the models its chain ran on its last page made: pages shown
     * alike run alike. Before any, its models' times as this reader measured them, else as known
     * on this device ([PageTimes.estimate]).
     */
    override fun pageMs(source: PageSource): Long {
        val chain = chainFor(source.bookKey)
        if (chain.isEmpty()) return 0
        val signature = AiChain.signature(chain)
        return lastRuns[signature]?.let { pageTimes["$signature|$it"] } ?: chain.sumOf { m -> rates[m.id]?.let { (it * REFERENCE_MP).toLong() } ?: times?.estimate(m) ?: m.statedMs }
    }

    /** What picks the models a page runs besides its chain: the thresholds and each chain kind's fallback upscaler ([Prefs.aiFallback]). */
    private data class Rules(val thresholds: AiThresholds, val fallbacks: List<String>)

    private fun rules() = Rules(thresholds(), ChainKind.entries.map { prefs.aiFallback(it) })

    /**
     * True when the thresholds or a fallback upscaler changed since this was last asked (or since
     * this was made): pages shown processed may need other models now. Only the first caller
     * after a change hears it.
     */
    fun rulesMoved(): Boolean {
        val now = rules()
        if (now == rulesSeen) return false
        rulesSeen = now
        return true
    }

    /** [m]'s milliseconds per megapixel: as measured here, else from its page time ([AiModel.pageMs]). */
    internal fun rateOf(m: AiModel): Double = rates[m.id] ?: priorRate(m)

    override fun stored(source: PageSource, index: Int, target: Target, width: Int, height: Int): Boolean =
        kept(source, index, target, width, height, store::has)

    override fun keepsDetail(source: PageSource, index: Int, target: Target, width: Int, height: Int): Boolean =
        kept(source, index, target, width, height, store::hasDetail)

    /** True when [has] says the store keeps page [index] of [source] under a key its chain may have made it with. */
    private fun kept(source: PageSource, index: Int, target: Target, width: Int, height: Int, has: (String) -> Boolean): Boolean {
        val chain = chainFor(source.bookKey)
        if (chain.isEmpty() || source.isVector || source.bookKey == null) return false
        val thresholds = thresholds()
        val read = readSize(source.bookKey)
        fun keeps(run: String) = keyOf(source, index, target, width, height, chain, run)?.let(has) == true
        // Called on the main thread: a page size not read yet is not read here.
        val size = sizes[placeOf(source, index)]
        val models = modelsOf(source.bookKey, chain)
        if (size != null) return runKeyOf(chain, target, size, width, height, thresholds, read, models, limits)?.let(::keeps) == true
        // Any copy the chain's models may have made: the run is not known without the page's size.
        return runKeys(models).any(::keeps) || keeps(AiPages.handles(models, thresholds, read))
    }

    override fun readBack(source: PageSource, index: Int, target: Target, width: Int, height: Int, detailBytes: Long): AiOutcome.Done? {
        val done = fromDisk(source, index, target, width, height, detailBytes, detailToo = true) ?: return null
        Log.d(TAG, "page $index: read back with its detail in ${done.ms} ms")
        return done
    }

    override fun readKept(
        source: PageSource, index: Int, target: Target, width: Int, height: Int, detailBytes: Long, canceled: () -> Boolean
    ): AiOutcome.Done? {
        val chain = chainFor(source.bookKey)
        val judged = Judgment()
        val done = Cancellation.during(canceled) { fromDisk(source, index, target, width, height, detailBytes, detailToo = false, chain, judged) } ?: return null
        if (!canceled()) noteOf(chain, judged, done)?.let { notes[placeOf(source, index)] = it }
        Log.d(TAG, "page $index: read back in ${done.ms} ms")
        return done
    }

    /** Page [index] of [source] as [chain] made it, read back from disk ([keptAs]); null when it is not kept. What its key was judged by goes to [judged]. */
    private fun fromDisk(
        source: PageSource, index: Int, target: Target, width: Int, height: Int, detailBytes: Long, detailToo: Boolean,
        chain: List<AiModel> = chainFor(source.bookKey), judged: Judgment = Judgment()
    ): AiOutcome.Done? {
        if (chain.isEmpty() || source.isVector) return null
        val t0 = clock()
        val plain = target.copy(scaling = target.scaling.unsharpened)
        judged.models = modelsOf(source.bookKey, chain)
        val keyed = keyed(source, index, plain, width, height, chain, judged.models, thresholds(), readSize(source.bookKey))
        judged.sizes = keyed.sizes
        judged.steps = keyed.planned
        judged.skipped = keyed.skipped
        if (keyed.key == null || keyed.planned?.isEmpty() == true) return null
        return keptAs(keyed.key, width, height, detailBytes, detailToo, t0)
    }

    /** The page [store] keeps by [key], begun at [t0], with its zoom detail within [detailBytes] if that is kept; null when it is not, or with [detailToo] its detail is not. */
    private fun keptAs(key: String, width: Int, height: Int, detailBytes: Long, detailToo: Boolean, t0: Long): AiOutcome.Done? {
        val detail = if (detailBytes > 0) store.detail(key, detailBytes) else null
        val page = if (detail != null || !detailToo) store.get(key, width, height) else null
        if (page == null) {
            detail?.release()
            return null
        }
        return AiOutcome.Done(page, stored = true, ms = clock() - t0, detail = detail?.let { ProcessedDetail(it) })
    }

    /**
     * Page [index] as [enhanceNow] keys it before any decode: its [size], judged as [sizes], the
     * models [planned] to run (null while its size is unknown; none when [tooLarge]), the
     * upscalers [skipped] for the output cap, and its store [key].
     */
    private class Keyed(val size: IntArray?, val sizes: Judged?, val planned: List<ChainStep>?, val key: String?, val tooLarge: Boolean, val skipped: List<Int>)

    /** [Keyed] for page [index] of [source] shown as [target] (unsharpened) at [width] x [height], [chain] running at [thresholds]. */
    private fun keyed(
        source: PageSource, index: Int, target: Target, width: Int, height: Int, chain: List<AiModel>, chainModels: List<ChainModel>,
        thresholds: AiThresholds, read: ReadSize?
    ): Keyed {
        val size = sizeOf(source, index)
        // Decided before the decode, from the page's size, so the key names the models that run: thresholds that run the same ones share it.
        val sizes = size?.let { judge(target, it, width, height, read, limits.maxOutputPixels) }
        val tooLarge = tooLarge(target, size, limits.maxOutputPixels)
        val skipped = ArrayList<Int>()
        val planned = if (tooLarge) emptyList() else sizes?.steps(chainModels, thresholds, limits.maxOutputPixels, skipped)
        val runKey = planned?.let { AiPages.runKey(it, chainModels) } ?: AiPages.handles(chainModels, thresholds, read)
        return Keyed(size, sizes, planned, keyOf(source, index, target, width, height, chain, runKey), tooLarge, skipped)
    }

    /**
     * The key [store] keeps page [index] of [source] by, made by [chain] for [target] at
     * [width] x [height] running [run] ([runKeyOf]); null for a book without a key. Models
     * make pages unsharpened, so [target]'s sharpening is left out.
     */
    private fun keyOf(source: PageSource, index: Int, target: Target, width: Int, height: Int, chain: List<AiModel>, run: String): String? =
        source.bookKey?.let {
            val plain = target.copy(scaling = target.scaling.unsharpened)
            ProcessedStore.keyOf(it, HiddenPages.bookIndex(source, index), source.pageName(index), plain, width, height, AiChain.signature(chain), run)
        }

    /** Where page [index] of [source] is, for [sizes]. */
    private fun placeOf(source: PageSource, index: Int): String = "${source.bookKey}|${HiddenPages.bookIndex(source, index)}|${source.pageName(index)}"

    /** Page [index]'s size, read once per page of a keyed book; null when [source] cannot tell it cheaply. */
    private fun sizeOf(source: PageSource, index: Int): IntArray? {
        if (source.bookKey == null) return source.pageSize(index)
        val place = placeOf(source, index)
        return sizes[place] ?: source.pageSize(index)?.also { sizes[place] = it }
    }

    override fun enhance(
        source: PageSource, index: Int, target: Target, width: Int, height: Int, held: () -> Boolean, models: () -> Unit,
        making: (Long) -> Unit, detailBytes: Long, remake: Boolean, canceled: () -> Boolean
    ): AiOutcome {
        val t0 = SystemClock.elapsedRealtime()
        var started = false
        var first = false
        val judged = Judgment()
        underway = Underway()
        val outcome = try {
            enhanceNow(source, index, target, width, height, held, canceled, judged, detailBytes, remake, making) {
                if (!started) {
                    started = true
                    models()
                    first = true
                    turns.began(canceled)
                }
            }
        } finally {
            underway = null
            if (first) turns.ended()
        }
        // A page not made again for a zoom still shows as it was made before: its note stands.
        if (!remake || outcome is AiOutcome.Done) noteOf(chainFor(source.bookKey), judged, outcome)?.let { notes[placeOf(source, index)] = it }
        val ms = SystemClock.elapsedRealtime() - t0
        when (outcome) {
            is AiOutcome.Done -> Log.d(TAG, "page $index: ${if (outcome.stored) "read back" else "made"} in $ms ms")
            is AiOutcome.Skipped -> Log.d(TAG, "page $index: skipped (${outcome.why}) after $ms ms")
            AiOutcome.Later -> Log.d(TAG, "page $index: put off")
        }
        return outcome
    }

    /**
     * What [enhanceNow] judged of a page: its sizes as the thresholds see them, and the models
     * that run; null each while unknown. The chain's [models] as the steps saw them, the
     * upscalers [skipped] for the output cap, and the filters that [failed] on it.
     */
    private class Judgment {
        var sizes: Judged? = null
        var steps: List<ChainStep>? = null
        var models: List<ChainModel> = emptyList()
        var skipped: List<Int> = emptyList()
        val failed = LinkedHashSet<AiModel>()
    }

    /** What [outcome] of a page [judged] says for its Page info, [chain] running on it; null when there is nothing new to say (put off). */
    private fun noteOf(chain: List<AiModel>, judged: Judgment, outcome: AiOutcome): AiNote? {
        val why = when (outcome) {
            AiOutcome.Later -> return null
            is AiOutcome.Done -> null
            is AiOutcome.Skipped -> outcome.why
        }
        if (chain.isEmpty()) return null
        val sizes = judged.sizes
        val skipped = judged.skipped.filter { it in chain.indices }
        val ran = judged.steps?.mapTo(HashSet()) { it.index }
        // Upscalers left out for the output cap say so on a line of their own.
        val small = if (ran == null) emptyList() else chain.filterIndexed { i, _ -> i !in ran && i !in skipped }
        val steps = judged.steps.orEmpty()
        fun named(which: (ChainStep) -> Boolean) = steps.filter(which).map { chain[it.index] }
        val fallback = steps.firstOrNull { it.fallback }?.let { (judged.models.getOrNull(it.index)?.over as? Oversize.TwoX)?.model }
        return AiNote(
            sizes?.percent, sizes?.printed == true, sizes?.read?.shape?.pageClass, small, why, named { it.half },
            skipped.map { chain[it] }, named { it.fallback }, fallback, named { it.shrunk }, if (why == null) judged.failed.toList() else emptyList()
        )
    }

    /** [enhance], calling [onModels] once models are sure to run, as each opens, and before the chain runs; [making] as [enhance]'s; what it judged goes to [judged]. */
    private fun enhanceNow(
        source: PageSource, index: Int, pageTarget: Target, width: Int, height: Int, held: () -> Boolean, canceled: () -> Boolean,
        judged: Judgment, detailBytes: Long, remake: Boolean, making: (Long) -> Unit, onModels: () -> Unit
    ): AiOutcome {
        // Models see and make pages unsharpened: sharpening is for plain pages, so its strength keys no processed page.
        val target = pageTarget.copy(scaling = pageTarget.scaling.unsharpened)
        val chain = chainFor(source.bookKey)
        if (chain.isEmpty() || source.isVector) return AiOutcome.Skipped(Fallback.UNNEEDED)
        val t0 = clock()
        val thresholds = thresholds()
        val read = readSize(source.bookKey)
        val readModels = modelsOf(source.bookKey, chain)
        // Made for a zoom: every model on the whole page, kept under the key of the page as it is read.
        val forZoom = remake && detailBytes > 0 && readModels.any { it.reading }
        val chainModels = if (forZoom) readModels.map { it.copy(reading = false) } else readModels
        judged.models = chainModels
        val keyed = keyed(source, index, target, width, height, chain, readModels, thresholds, read)
        val size = keyed.size
        judged.sizes = keyed.sizes
        // No model runs on a page decoded reduced: a descreen model's input is reduced from the whole page.
        if (keyed.tooLarge) return AiOutcome.Skipped(Fallback.TOO_LARGE)
        val planned = if (forZoom) keyed.planned?.let { keyed.sizes?.whole(it) ?: it } else keyed.planned
        judged.steps = planned
        judged.skipped = keyed.skipped
        if (planned != null && planned.isEmpty()) return AiOutcome.Skipped(Fallback.UNNEEDED)
        val key = keyed.key
        // Kept pages show even while paused, as those processed in memory do: a read costs about a plain decode, no GPU.
        // One kept with its zoom detail, read at its first zoom, serves a remake too.
        if (key != null) keptAs(key, width, height, detailBytes, detailToo = remake, t0)?.let { return it }
        if (gate() != null) return stopped()
        // The file's tables, read once before any decode where a model needs them: the JPEG filter runs on JPEG pages coarse
        // enough and decoded at full size only, and models in levels run the level the file's quality calls for.
        val header = lazy { tablesOf(source, index, canceled) }
        val whole = decodedWhole(target, size)
        // Built-in filters run on the whole page, the JPEG ones on JPEG pages only.
        val filtering = chain.indices.filter { chain[it] is BuiltInModel }
        val jpegOnly = filtering.filter { (chain[it] as BuiltInModel).jpegOnly }
        // A page only JPEG filters would run on and that they leave alone is skipped before other models download.
        val filterOnly = planned != null && planned.all { it.index in jpegOnly }
        var tables = if (filterOnly) (if (whole) forFilter(header) else null) ?: return AiOutcome.Skipped(Fallback.UNNEEDED) else null
        // Only what the page runs is waited for and opened, a 2x stand-in without the model it stands in for; all of the chain while its plan is unknown.
        val wanted = { i: Int -> planned == null || planned.any { it.index == i && AiPages.alternateOf(chain, chainModels, it) == null } }
        missing(chain.filterIndexed { i, _ -> wanted(i) } + alternatesOf(chain, chainModels, planned.orEmpty()))?.let { return it }
        // After the downloads: a page put off for one rebuilds no JPEG for its tables.
        val running = runningOf(chain, planned, header)
        if (!filterOnly && whole && jpegOnly.isNotEmpty() && (planned == null || planned.any { it.index in jpegOnly })) tables = forFilter(header)
        if (planned != null) {
            // A page its models would take too long for opens none of them: told from its size, as the chain tells it before it runs.
            val steps = if (tables != null) planned else planned.filter { it.index !in jpegOnly }
            val runs = standIns(chain, chainModels, running, steps)
            if (steps.sumOf { (rateOf(runs[it.index]) * it.pixels / 1e6).toLong() } > limitsFor(runs, steps).timeoutMs) {
                forgetSome(runs)
                return AiOutcome.Skipped(Fallback.TIMEOUT)
            }
            // Models planned from the page's size run from here (but on a page drawn in bands): the decode below is theirs.
            onModels()
        }
        val opened = openAll(chain, running, wanted, canceled, held, onModels) { return unopened(it) }
        putOffAside = false
        // Nobody waits on it: decoded and resampled on the budget of pages read ahead.
        // An auto-crop found here gives the input's source: the crop in the page's own pixels.
        var crop: IntArray? = null
        val decoding = clock()
        val input = Urgency.later {
            Cancellation.during(canceled) {
                Decoders.measuring({ box, w, h -> crop = target.copy(box = box).area(w, h) }) {
                    source.loadPage(index, inputOf(target, size))
                }
            }
        }
        val decodeMs = clock() - decoding
        try {
            val plan = target.plan(input.width.toDouble(), input.height.toDouble())
            if (target.banded && Target.bands(plan)) return AiOutcome.Skipped(Fallback.TOO_LARGE)
            val cap = limits.maxOutputPixels
            // A page whose size was not known before: decoded at full size, which may be past what a model may take.
            if (input.width.toLong() * input.height > cap) return AiOutcome.Skipped(Fallback.TOO_LARGE)
            // The decode is let go of as soon as it is copied: the chain holds as few full pages as it can.
            val readable = if (input.config == Bitmap.Config.ARGB_8888) input else input.copy(Bitmap.Config.ARGB_8888, false).also { input.recycle() }
            try {
                val shownPlan = plan.copy(width = width, height = height)
                val sized = planned?.let { p ->
                    val whole = AiPages.stepsOf(p.map { it.index }, chainModels, readable.width, readable.height, cap)
                    keyed.sizes?.atReading(whole, chainModels, readable.width, readable.height) ?: whole
                } ?: decoded(readable.width, readable.height, shownPlan, sourceOf(target, size, crop, readable.width, readable.height), read).let { j ->
                        judged.sizes = j
                        val skipped = ArrayList<Int>()
                        j.steps(chainModels, thresholds, cap, skipped).also { judged.skipped = skipped }
                    }
                // Judged by size: a filter skipped for the page's format is no model left out for its size.
                judged.steps = sized
                val steps = if (tables != null) sized else sized.filter { it.index !in jpegOnly }
                if (steps.isEmpty()) return AiOutcome.Skipped(Fallback.UNNEEDED)
                val (runs, runSessions) = openStandIns("page $index", chain, chainModels, running, opened, steps, canceled, held, onModels, { missing(listOf(it))?.let { put -> return put } }) { return unopened(it) }
                onModels()
                // The output of a page taken at its reading size holds more than the page shown only at its printed size.
                val reduced = steps.any { it.reading != null }
                val keepBytes = if (reduced && judged.sizes?.printed != true) 0 else detailBytes
                val run = runSteps(Ready(chain, chainModels, runs, runSessions, tables), steps, readable, shownPlan, target, canceled, held, decodeMs, keepBytes, making, { judged.failed += it }, paces = !forZoom, limits = ::limitsFor)
                val failed = judged.failed.isNotEmpty()
                val out = run.bitmap ?: return when (run.fallback) {
                    Fallback.PAUSED -> stopped()
                    else -> AiOutcome.Skipped(whyNone(run, failed))
                }
                val shown = immutable(out)
                // A page a filter failed on shows, but is made whole another time.
                val keep = key.takeUnless { failed }
                // A page made again for its detail is on disk already, unless it was let go of since.
                keep?.takeUnless { remake && store.has(it) }?.let { store.put(it, shown) }
                val detail = run.detail?.let(::LeasedDetail)
                if (keep != null && detail != null && !reduced) keepDetail(source, index, keep, detail)
                if (!forZoom) learnPage(chain, chainModels, steps, clock() - t0)
                return AiOutcome.Done(shown, ms = run.ms, detail = detail?.let { ProcessedDetail(it, if (reduced) it.bitmap.width else 0) })
            } finally {
                if (readable !== input) readable.recycle()
            }
        } finally {
            input.recycle()
        }
    }

    /**
     * What runs for each model of [chain] on a page whose file has the tables [header] reads: a
     * model in levels as the level of the page's quality, but where it is not [planned] to run
     * (null: unknown) as its usual level, the header unread; it is opened as the others are.
     */
    private fun runningOf(chain: List<AiModel>, planned: List<ChainStep>?, header: Lazy<JpegTables?>): List<AiModel> = chain.mapIndexed { i, m ->
        when {
            m !is JpegLevelModel -> m
            planned != null && planned.none { it.index == i } -> m.levels[m.otherLevel]
            else -> m.levelFor(header.value)
        }
    }

    /** The sessions of [running], what runs for each model of [chain], opened where they are not ([session]); null for a built-in filter and one [wanted] says no to. The first that does not open goes to [failed]. */
    private inline fun openAll(
        chain: List<AiModel>, running: List<AiModel>, wanted: (Int) -> Boolean, noinline canceled: () -> Boolean, noinline held: () -> Boolean, noinline opening: () -> Unit,
        forJob: Boolean = false, failed: (AiModel) -> Nothing
    ): List<Session?> = chain.mapIndexed { i, m ->
        if (m is BuiltInModel || !wanted(i)) return@mapIndexed null
        val run = running[i]
        val files: (() -> ModelFiles?)? = if (m is JpegLevelModel && run is CatalogModel) ({ models.files(m, run) }) else null
        session(run, canceled, held, opening, files, forJob) ?: failed(run)
    }

    /**
     * The models that run and their sessions, [running] and [opened] for [chain] (seen as
     * [chainModels]) with, at each of [steps] whose own output would pass the output cap, its 2x
     * choice or the fallback 2x model in place ([AiPages.alternateOf]), opened too unless built in, as is a model planned
     * to be stood in for that runs after all: [needed] hears each first, and one that does not open goes to [failed].
     * [page] names the page in the log.
     */
    private inline fun openStandIns(
        page: String, chain: List<AiModel>, chainModels: List<ChainModel>, running: List<AiModel>, opened: List<Session?>, steps: List<ChainStep>,
        noinline canceled: () -> Boolean, noinline held: () -> Boolean, noinline opening: () -> Unit, needed: (AiModel) -> Unit, forJob: Boolean = false, failed: (AiModel) -> Nothing
    ): Pair<List<AiModel>, List<Session?>> {
        val cap = limits.maxOutputPixels
        val runs = running.toMutableList()
        val sessions = opened.toMutableList()
        for (s in steps) {
            val alt = AiPages.alternateOf(chain, chainModels, s)
            val run = alt ?: runs[s.index]
            if (alt != null || run !is BuiltInModel && sessions[s.index] == null) {
                needed(run)
                runs[s.index] = run
                sessions[s.index] = if (run is BuiltInModel) null else session(run, canceled, held, opening, forJob = forJob) ?: failed(run)
            }
            if (alt != null) Log.i(TAG, "$page: ${alt.id} in place of ${chain[s.index].id}, output capped at $cap px")
            if (s.shrunk) Log.i(TAG, "$page: ${runs[s.index].id} on the whole page, its output reduced to $cap px")
        }
        return runs to sessions
    }

    /** A [chain] (seen as [models]) ready for a page: what [runs] for each model, its session, and the [tables] of the page's file for the JPEG filters (null: they do not run). */
    private class Ready(val chain: List<AiModel>, val models: List<ChainModel>, val runs: List<AiModel>, val sessions: List<Session?>, val tables: JpegTables?)

    /**
     * [page] through the [steps] of [ready]'s chain ([AiPages.chain]), recycled once replaced;
     * resampled as [plan] and [target] say, or the last model's whole output with a null [plan].
     * [limits] gives its time from the models that run, the steps and each step's work in pixels.
     * Learns the models' speed, and from a page [canceled] after a few tiles the whole page's,
     * its decode having taken [decodeMs]. The last output is kept as the page's detail within [keepBytes] (0: not);
     * [making] hears about the bytes of that detail as an output is being made,
     * [filterFailed] about a filter that failed on the page, which went on without it. The page's
     * time tells the pace of pages read only when it [paces] them.
     */
    private fun runSteps(
        ready: Ready, steps: List<ChainStep>, page: Bitmap, plan: Plan?, target: Target, canceled: () -> Boolean, held: () -> Boolean, decodeMs: Long, keepBytes: Long,
        making: (Long) -> Unit, filterFailed: (AiModel) -> Unit, paces: Boolean = true, limits: (List<AiModel>, List<ChainStep>, (ChainStep) -> Long) -> PageLimits
    ): ChainRun {
        val runs = ready.runs
        val sessions = ready.sessions
        val jpeg = ready.tables
        val cap = this.limits.maxOutputPixels
        val filters = runs.withIndex().mapNotNull { (i, m) ->
            val variant = (m as? BuiltInModel)?.variant
            when {
                m == BuiltInModels.QUICK_DESCREEN -> i to PageFilter { p, _, stop -> Traces.section("quick descreen") { QuickDescreen.filter(p, threads, stop, descreen) { filterFailed(m) } } }
                m is BuiltInModel && m.scale > 1 -> i to PageFilter { p, gray, stop ->
                    val (w, h) = AiPages.outputSize(p.width, p.height, m.scale, cap)
                    Traces.section("pixel art") { PixelArt.scale(p, w, h, gray, threads, stop) }
                }
                jpeg != null && variant != null -> i to PageFilter { p, gray, stop -> Traces.section("quick filter") { DeJpeg.filter(p, jpeg, gray, threads, stop, variant) } }
                else -> null
            }
        }.toMap()
        val inW = page.width
        val inH = page.height
        // A model's work on a step's input: a page run in pieces counts their overlaps.
        val work = { i: Int, px: Long -> sessions[i]?.workPixels(px, inW, inH) ?: px }
        val expect = { i: Int, px: Long -> (rateOf(runs[i]) * work(i, px) / 1e6).toLong() }
        var learned = false
        fun teach(i: Int, px: Long, stats: RunStats) {
            if (sessions[i]?.let { skew(it, stats.size, px, inW, inH) <= MAX_SKEW } != false) learned = learn(runs[i], work(i, px), stats) || learned
        }
        val run = try {
            Urgency.later {
                AiPages.chain(
                    sessions, page, plan, target.scaling, target.linear, limits(runs, steps) { work(it.index, it.pixels) }, canceled, gate, clock, hold = held,
                    expect = expect,
                    onStep = { i, px, stats ->
                        teach(i, px, stats)
                        sessions[i]?.heard(stats)
                    },
                    // Never heard as a page by the session: a turn cut it, not its tile size.
                    onCut = ::teach,
                    onOutput = { if (keepBytes > 0) making(minOf(AiPages.outputPixels(steps.last(), ready.models, cap) * 4, keepBytes)) },
                    steps = steps, keepBytes = keepBytes, filters = filters, consume = true
                )
            }
        } catch (e: CancellationException) {
            // Turned past before it was done: its time by its models' pace, so work starts further ahead of the reader.
            if (learned && paces) learnPage(ready.chain, ready.models, steps, decodeMs + steps.sumOf { expect(it.index, it.pixels) })
            throw e
        }
        if (run.early) forgetSome(runs)
        if (run.fallback == Fallback.FAILED) steps.getOrNull(run.ran)?.let { s -> sessions[s.index]?.let { shrink(runs[s.index], it) } }
        return run
    }

    /**
     * The page the image [file] holds through every model of [chain], as a book made anew keeps
     * it: the last one's output at its full size, never resampled, kept on disk or judged by the
     * size it shows at. The output cap's rules hold ([AiPages.wholeSteps]), and the page's time is
     * [WHOLE_PAGE_MS]. Models open and stay open as for pages read; none is downloaded. Waits
     * between tiles while [held]; throws [CancellationException] once [canceled]. Worker thread.
     */
    internal fun upscale(file: ByteArray, chain: UpscaleChain, held: () -> Boolean, canceled: () -> Boolean): Upscaled {
        val source = BytesPage(file)
        val size = runCatching { source.pageSize(0) }.getOrNull() ?: return Upscaled.Kept(Fallback.UNREADABLE)
        val seen = chain.models.map { ChainModel.of(it, chain.over) { false } }
        val planned = AiPages.wholeSteps(seen, size[0], size[1], limits.maxOutputPixels) ?: return Upscaled.Kept(Fallback.TOO_LARGE)
        if (gate() != null) return Upscaled.Paused
        // Only what the page runs is needed and opened: a 2x stand-in without the model it stands in for.
        val wanted = { i: Int -> planned.none { it.index == i && AiPages.alternateOf(chain.models, seen, it) != null } }
        val absent = (chain.models.filterIndexed { i, _ -> wanted(i) } + alternatesOf(chain.models, seen, planned)).filter { !models.installed(it) }
        if (absent.isNotEmpty()) return Upscaled.Missing(absent)
        val header = lazy { tablesOf(source, 0, canceled) }
        val running = runningOf(chain.models, planned, header)
        fun jpegOnly(s: ChainStep) = (chain.models[s.index] as? BuiltInModel)?.jpegOnly == true
        val tables = if (planned.any(::jpegOnly)) forFilter(header) else null
        val steps = if (tables != null) planned else planned.filterNot(::jpegOnly)
        // Memory may come free, unless the device has too little of it.
        fun unopened(m: AiModel) = if (m.id !in sessions && m.id !in neverFit) Upscaled.NoMemory else Upscaled.Failed(Fallback.UNOPENED)
        val opened = openAll(chain.models, running, wanted, canceled, held, {}, forJob = true) { return unopened(it) }
        val whole = Target()
        val decoding = clock()
        val page = try {
            Urgency.later { Cancellation.during(canceled) { source.loadPage(0, inputOf(whole, size)) } }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return Upscaled.Kept(Fallback.UNREADABLE)
        }
        val decodeMs = clock() - decoding
        try {
            // Reduced by its decoder, or not the image its header tells.
            if (page.width != size[0] || page.height != size[1]) return Upscaled.Kept(Fallback.TOO_LARGE)
            if (page.config != Bitmap.Config.ARGB_8888) return Upscaled.Kept(Fallback.UNREADABLE)
            val sides = runCatching { Decoders.sidesOf(page) }.getOrNull()
            val (runs, runSessions) = openStandIns("page to keep", chain.models, seen, running, opened, steps, canceled, held, {}, {}, forJob = true) { return unopened(it) }
            var failed = false
            val run = runSteps(Ready(chain.models, seen, runs, runSessions, tables), steps, page, null, whole, canceled, held, 0, 0, {}, { failed = true }) { _, _, _ -> limits.copy(timeoutMs = WHOLE_PAGE_MS) }
            val out = run.bitmap
            return when {
                // Never kept for good without what a filter failed at.
                out != null && failed -> Upscaled.Failed(Fallback.FAILED).also { out.recycle() }
                out != null -> Upscaled.Made(out, run.gray, decodeMs + run.ms, sides)
                run.fallback == Fallback.PAUSED -> Upscaled.Paused
                run.fallback == Fallback.TRANSLUCENT -> Upscaled.Kept(Fallback.TRANSLUCENT)
                else -> Upscaled.Failed(whyNone(run, failed))
            }
        } finally {
            page.recycle()
        }
    }

    /** Why [run] made no page: a filter that [failed] on it where nothing else ran, else as the run says. */
    private fun whyNone(run: ChainRun, failed: Boolean): Fallback = run.fallback?.takeUnless { failed && it == Fallback.UNNEEDED } ?: Fallback.FAILED

    /**
     * Takes [ms], a page's time through the [steps] of [chain] (seen as [models]), into the time
     * [pageMs] tells of pages that run alike; not a tiny page's ([LEARN_PIXELS]), next to nothing beside theirs.
     */
    private fun learnPage(chain: List<AiModel>, models: List<ChainModel>, steps: List<ChainStep>, ms: Long) {
        if (steps.first().pixels < LEARN_PIXELS) return
        val signature = AiChain.signature(chain)
        val ran = AiPages.runKey(steps, models)
        pageTimes.merge("$signature|$ran", ms) { old, now -> (old + now) / 2 }
        lastRuns[signature] = ran
    }

    /** A zoom detail made and not written, as its book was not zoomed in yet: its page's store [key] and the [detail]. */
    private class Unwritten(val key: String, val detail: LeasedDetail)

    /** The last [UNWRITTEN] details made of books not zoomed in, by [placeOf]: written if their book is zoomed in while they are held ([zoomed]). */
    private val unwritten = object : LinkedHashMap<String, Unwritten>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Unwritten>?) = size > UNWRITTEN
    }

    /** Writes [detail], page [index]'s of [source] kept under [key], when its book was zoomed in ([ProcessedStore.zoomed]); else holds it in [unwritten]. */
    private fun keepDetail(source: PageSource, index: Int, key: String, detail: LeasedDetail) {
        val book = source.bookKey ?: return
        synchronized(unwritten) {
            if (store.zoomed(book)) store.putDetail(key, detail) else unwritten[placeOf(source, index)] = Unwritten(key, detail)
        }
    }

    override fun zoomed(source: PageSource, index: Int) {
        val book = source.bookKey ?: return
        if (source.isVector || chainFor(book).isEmpty()) return
        synchronized(unwritten) {
            store.markZoomed(book)
            val prefix = "$book|"
            val held = unwritten.entries.filter { it.key.startsWith(prefix) }
            if (held.isEmpty()) return
            held.forEach { unwritten.remove(it.key) }
            // The page zoomed first: writes past the few waiting are skipped.
            val zoomedAt = placeOf(source, index)
            for (e in held.sortedBy { if (it.key == zoomedAt) 0 else 1 }) store.putDetail(e.value.key, e.value.detail)
        }
    }

    override fun reading(source: PageSource, index: Int) {
        val book = source.bookKey ?: return
        store.reading(book, HiddenPages.bookIndex(source, index))
    }

    /** The models that run in place of [chain]'s at its [steps]: 2x choices ([ChainStep.half]) and fallbacks ([ChainStep.fallback]). */
    private fun alternatesOf(chain: List<AiModel>, models: List<ChainModel>, steps: List<ChainStep>): List<AiModel> =
        steps.mapNotNull { AiPages.alternateOf(chain, models, it) }

    /** [running], what runs for each model of [chain] (seen as [models]), with what runs in its place at each of [steps] ([AiPages.alternateOf]). */
    private fun standIns(chain: List<AiModel>, models: List<ChainModel>, running: List<AiModel>, steps: List<ChainStep>): List<AiModel> =
        running.toMutableList().also { runs -> for (s in steps) AiPages.alternateOf(chain, models, s)?.let { runs[s.index] = it } }

    /** The page put off while a model of [needed] is not downloaded, the downloads of all those missing started ([download], then listed in [started]); null when all are. */
    private fun missing(needed: List<AiModel>): AiOutcome? {
        val absent = needed.filter { !models.installed(it) }.ifEmpty { return null }
        absent.forEach(download)
        _started.update { s -> s + absent.map { it.id } }
        putOffAside = true
        return AiOutcome.Later
    }

    /** The page's outcome when [m] did not open ([session]): put off while it may open later, else skipped. */
    private fun unopened(m: AiModel): AiOutcome = if (!closed && m.id !in sessions) {
        putOffAside = true
        AiOutcome.Later
    } else {
        AiOutcome.Skipped(Fallback.UNOPENED)
    }

    /**
     * True when a [size] page is decoded for [target] at its full size ([inputOf]), as
     * the JPEG filter needs; a [size] unknown is judged by the filter itself ([DeJpeg.grid]).
     */
    private fun decodedWhole(target: Target, size: IntArray?): Boolean = inputOf(target, size).width <= 0

    /** The tables [header] reads for the JPEG filter; null for a page it leaves alone whatever its pixels ([DeJpeg.cleans]). */
    private fun forFilter(header: Lazy<JpegTables?>): JpegTables? = header.value?.takeIf { DeJpeg.cleans(it.luma) }

    /** The tables of page [index] of [source] when it is a JPEG or holds one ([PageTables]); null otherwise, or when its file cannot be read. */
    private fun tablesOf(source: PageSource, index: Int, canceled: () -> Boolean): JpegTables? =
        try {
            Traces.section("jpeg tables") { source.pageBytes(index)?.let { PageTables.of(it, canceled) } }
        } catch (e: java.io.IOException) {
            Log.w(TAG, "page $index: header not read (${e.message})")
            null
        }

    /**
     * The limits of a page whose models run [steps] of [chain]: [PageLimits.DEFAULT_TIMEOUT_MS],
     * or for a slower chain [WARM] times what its models' page times ([AiModel.pageMs]) say
     * it takes started cool, up to [MAX_TIMEOUT_MS], so a slow chain picked for a book can finish.
     * [work]: the pixels a step's model works through ([Session.workPixels]).
     */
    internal fun limitsFor(chain: List<AiModel>, steps: List<ChainStep>, work: (ChainStep) -> Long = { it.pixels }): PageLimits {
        val cool = steps.sumOf { priorRate(chain[it.index]) * work(it) / 1e6 }
        return limits.copy(timeoutMs = (cool * WARM).toLong().coerceIn(limits.timeoutMs, maxOf(limits.timeoutMs, MAX_TIMEOUT_MS)))
    }

    /**
     * How many times as many tiles of [size] the input of [pixels], shaped as [width] x [height],
     * takes in [s] for its pixels as the reference page ([TileTiming.PAGE]): well over 1 for a thin
     * strip, whose tiles reach far past it. 1 for a run in no such tiles ([RunStats.size] 0).
     */
    private fun skew(s: Session, size: Int, pixels: Long, width: Int, height: Int): Double {
        if (size <= 0) return 1.0
        val f = sqrt(pixels.toDouble() / (width.toLong() * height))
        fun perPixel(page: Dims) = TileTiming.tilesFor(page, size, s.geometryFor(size)).toDouble() / (page.width.toLong() * page.height)
        return perPixel(Dims((width * f).roundToInt().coerceAtLeast(1), (height * f).roundToInt().coerceAtLeast(1))) / perPixel(TileTiming.PAGE)
    }

    /**
     * Takes [m]'s run on an input of [pixels] into its measured rate, a run stopped early by
     * its whole input's expected time ([RunStats.fullMs]): its first tile, which carries the
     * GPU's warm-up, counted once, not as the pace of the rest. Gives the run's own rate to
     * [m]'s page time here ([times]), which blends it with those of earlier readers. False when
     * the run was too short to tell, or its input too small ([LEARN_PIXELS]).
     */
    internal fun learn(m: AiModel, pixels: Long, stats: RunStats): Boolean {
        val ms = stats.fullMs ?: return false
        if (pixels < LEARN_PIXELS) return false
        val rate = ms / (pixels / 1e6)
        rates.merge(m.id, rate) { old, new -> (old + new) / 2 }
        times?.keep(m, (rate * REFERENCE_MP).toLong())
        return true
    }

    /**
     * After a run of [m] in [s] failed: when its tiles were larger than the default by this
     * device's choice ([Session.shrink]), that size is remembered as too large and [m] closed,
     * to open at its next page in smaller tiles.
     */
    private fun shrink(m: AiModel, s: Session) {
        if (!s.shrink()) return
        Log.w(TAG, "${m.id}: failed in ${s.lastSize} px tiles; smaller from now on")
        sessions.remove(m.id)?.close()
    }

    /**
     * Moves [chain]'s measured rates a step back toward their page times after a page skipped as
     * too slow, so a device that has cooled down tries the chain again after a few pages.
     */
    private fun forgetSome(chain: List<AiModel>) {
        for (m in chain) rates.computeIfPresent(m.id) { _, r -> r + (priorRate(m) - r) * RECOVER }
    }

    /**
     * [m] opened, once; null when it does not open ([refusal] says why). A model refused for
     * memory is not kept refused at first, as what is free changes: its pages are put off and
     * it is tried once more with them no sooner than [AiQueue.BACKOFF_MS] later ([MEMORY_TRIES]
     * tries in a row in all), then left out until [closeModels] closes it. Timing its tile sizes
     * waits while [held] ([Sessions.attempt], [ShaderSessions.attempt]). Calls [opening] before it opens.
     * One still open from a reader before ([HeldModels]) is taken as it is. [files]: where its
     * files are, when not in its own folder (a level of a [JpegLevelModel]).
     *
     * A page [canceled] while it opens leaves the opening going, for the pages after: it stops
     * only once the page is canceled and the model let go of too ([Underway.letGo], [close]), or
     * with the page of a job ([forJob]), whose models close then. Throws [CancellationException]
     * for a canceled page: before the model opens, or once it has.
     */
    private fun session(
        m: AiModel, canceled: () -> Boolean, held: () -> Boolean, opening: () -> Unit, files: (() -> ModelFiles?)? = null, forJob: Boolean = false
    ): Session? {
        used = true
        if (closed) return null
        if (m.id in sessions) return sessions[m.id]
        this.held?.take(m, ownerOf(m))?.let { s ->
            Log.d(TAG, "${m.id}: still open")
            return opened(m, s)
        }
        // Put off again, untried, until the back-off since its last refusal has passed: a page turn or wake-up skips the queue's.
        shortOfMemoryAt[m.id]?.let { if (clock() - it < AiQueue.BACKOFF_MS) return null }
        opening()
        val free = memory()
        if (canceled()) throw CancellationException("AI page canceled")
        val page = underway
        val stop = { canceled() && (forJob || closed || page?.letGo(m.id) == true) }
        // A page turned past may be of a list gone: the readers there are now say whether one moves.
        val hold = { if (canceled()) turns.moving else held() }
        val o = when (m) {
            is ShaderModel -> models.shaderFiles(m)?.let { files ->
                ShaderSessions.attempt(shaders, { files.map { it.readText() } }, m.scale, memoryBytes = free, cache = programs, canceled = stop, hold = hold)
            }
            else -> (files?.invoke() ?: models.files(m))?.let { f -> Sessions.attempt(runtime, f, threads, memoryBytes = free, canceled = stop, tuning = tuningOf(m), clock = clock, hold = hold, untiled = (m as? CatalogModel)?.untiled) }
        } ?: Opening.refused(ModelRefusal.NOT_LOADED)
        val s = o.session?.let { opened(m, it) } ?: refused(m, o, free)
        if (canceled()) {
            Log.d(TAG, "${m.id}: opening ended after its page was turned past")
            throw CancellationException("AI page canceled")
        }
        return s
    }

    /** Takes note of [m] refused ([o]) with [free] bytes of memory to take ([session]); null, for no session. */
    private fun refused(m: AiModel, o: Opening, free: Long): Session? {
        val why = o.refusal ?: ModelRefusal.NOT_LOADED
        refusals[m.id] = why
        if (why == ModelRefusal.MEMORY) {
            shortOfMemoryAt[m.id] = clock()
            // Refused with all it could ever have, or needing more than that.
            val most = mostMemory()
            if (free >= most || o.bytes >= most) neverFit += m.id
        }
        val tries = if (why == ModelRefusal.MEMORY) shortOfMemory.merge(m.id, 1, Int::plus)!! else MEMORY_TRIES
        if (tries < MEMORY_TRIES) {
            Log.w(TAG, "${m.id}: not enough memory free now (${o.bytes shr 20} of ${o.limit shr 20} MB); tried again later")
        } else {
            Log.w(TAG, "${m.id}: does not open ($why); its books' pages show without AI")
            sessions[m.id] = null
        }
        return null
    }

    /** Keeps [s] as [m]'s session, any refusal of it gone. */
    private fun opened(m: AiModel, s: Session): Session {
        refusals.remove(m.id)
        shortOfMemory.remove(m.id)
        shortOfMemoryAt.remove(m.id)
        sessions[m.id] = s
        openedAs[m.id] = m
        return s
    }

    /** What opens [m]: shader chains and other models open on separate runtimes. */
    private fun ownerOf(m: AiModel): Any = if (m is ShaderModel) shaders else runtime

    /**
     * What this device learns of [m], kept by its files: its tile sizes to choose among (a
     * catalog model's, [CatalogModel.tiles]; none for others), whether it fails in fp16, and
     * whether the GPU or the CPU runs it ([engines]).
     */
    private fun tuningOf(m: AiModel): TileTuning? {
        val choices = tiles ?: return null
        return TileTuning((m as? CatalogModel)?.tiles.orEmpty(), choices, TileTuning.keyOf(m.fingerprint), engines = engines)
    }

    /** Why model [id] (for one in levels, any of its levels) did not open when last tried; null when it opened or was not tried. Any thread. */
    fun refusal(id: String): ModelRefusal? = refusals[id] ?: levelsOf(id).firstNotNullOfOrNull { refusals[it] }

    /**
     * Closes the models open but those of [keep] (model ids), after any page in progress,
     * freeing their native and GPU memory; they open again when next needed, those that
     * would not open tried afresh; so do those [held] from a reader before ([HeldModels.keepOnly]).
     * One of them still opening for a page canceled, or opened later by the page in progress and that canceled, stops within a run.
     * The first call ends this reader's wait for its book ([HeldModels.done]).
     */
    fun closeModels(keep: Set<String> = emptySet()) {
        // A model in levels runs as its levels.
        @Suppress("NAME_SHADOWING")
        val keep = keep + keep.flatMap(::levelsOf)
        held?.keepOnly(keep)
        if (waiting.getAndSet(false)) held?.done()
        underway?.keepOnly(keep)
        // No model was ever asked for: nothing is open, and no thread need start.
        if (!used) return
        onThread {
            val gone = sessions.keys.filter { it !in keep }
            for (id in gone) sessions.remove(id)?.close()
            shortOfMemory.keys.retainAll(keep)
            shortOfMemoryAt.keys.retainAll(keep)
        }
    }

    /** The ids of the levels of model [id] when it is one in levels ([JpegLevelModel]); empty for any other. */
    private fun levelsOf(id: String): List<String> = ModelCatalog.jpegLevels.firstOrNull { it.id == id }?.levels?.map { it.id }.orEmpty()

    /**
     * Lets the models open go, after any page in progress: [held] a while for this reader's
     * return or the next reader ([HeldModels]), else closed; they open again when next needed,
     * those that would not open tried afresh. One still opening for a page canceled stops within
     * a run, and is not held.
     */
    fun releaseModels() {
        if (waiting.getAndSet(false)) held?.done()
        underway?.keepOnly(emptySet())
        if (!used) return
        onThread {
            for ((id, s) in sessions) {
                if (s == null) continue
                val m = openedAs[id]
                if (held != null && m != null) held.hold(m, ownerOf(m), s) else s.close()
            }
            sessions.clear()
            openedAs.clear()
            shortOfMemory.clear()
            shortOfMemoryAt.clear()
        }
    }

    /**
     * The reader's share of a memory trim: on the background list or above its models close
     * ([closeModels]), those held for the next reader too; once the UI hides they are let go
     * ([releaseModels]), held a while for a return.
     */
    fun onTrimMemory(level: Int) {
        if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) closeModels()
        else if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) releaseModels()
    }

    /** Lets the models go for good ([releaseModels]), and the descreen's GPU memory, after any page in progress, also one opening now; none opens after. */
    override fun close() {
        closed = true
        synchronized(unwritten) { unwritten.clear() }
        releaseModels()
        // The readers' work done, not a job's own: the GPU memory is shared.
        afterWork(descreen::release)
    }

    private fun onThread(task: Runnable) = (thread ?: EXECUTOR).execute(task)

    companion object {
        private const val TAG = "ReaderAi"

        private val executor = lazy {
            Executors.newSingleThreadExecutor { r ->
                Thread({
                    Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                    r.run()
                }, "ai-pages").apply { isDaemon = true }
            }
        }

        /** One thread for every reader's AI work, started on first use, below the reader's own decodes: page turns never wait for it. */
        private val EXECUTOR by executor

        /** Runs [task] after the AI work queued so far, on its thread; at once when no AI work ever ran. Any thread. */
        fun afterWork(task: Runnable) {
            if (executor.isInitialized()) EXECUTOR.execute(task) else task.run()
        }

        private val WORKER: CoroutineDispatcher by lazy { EXECUTOR.asCoroutineDispatcher() }

        /**
         * One thread reads every reader's kept pages back ([readKept]), started on first use, below
         * the reader's own decodes as [EXECUTOR] is: libjxl's threads for it take its priority.
         */
        private val KEPT: CoroutineDispatcher by lazy {
            Executors.newSingleThreadExecutor { r ->
                Thread({
                    Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                    r.run()
                }, "ai-kept-pages").apply { isDaemon = true }
            }.asCoroutineDispatcher()
        }

        /** Models every reader lets go, held for the next ([HeldModels]); made with the first reader ([held]), set by tests. */
        @Volatile
        internal var shared: HeldModels? = null

        private fun held(): HeldModels = shared ?: synchronized(this) {
            shared ?: run {
                val main = Handler(Looper.getMainLooper())
                HeldModels(EXECUTOR, { ms, task -> main.postDelayed(task, ms) }, SystemClock::elapsedRealtime).also { shared = it }
            }
        }

        /** Closes the models held for the next reader when [closesHeld] says so. */
        fun onTrimMemory(level: Int) {
            if (closesHeld(level)) shared?.closeAll()
        }

        /** True when a memory trim at [level] closes the models held: the app is on the background list, or memory runs out. */
        internal fun closesHeld(level: Int): Boolean {
            @Suppress("DEPRECATION")
            return level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND || level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
        }

        /** Megapixels of the page [AiModel.pageMs] is timed on ([AiModel.pageMs]): 1000 x 1500. */
        const val REFERENCE_MP = 1.5

        /**
         * The smallest input whose time tells a model's pace, an eighth of [REFERENCE_MP]: a smaller
         * one, as a banner or a logo, takes a whole tile and a filter's setup for its few pixels.
         */
        const val LEARN_PIXELS = 187_500L

        /** The most tiles for its pixels, beside the reference page's, an input may take and still tell a model's pace ([skew]). */
        const val MAX_SKEW = 1.5

        /**
         * How much longer than the catalog's cool time a model may take in the reader: up to
         * 1.5x warm, and its thread runs at background priority beside the reader's own work
         * (on the reference tablet waifu2x took 5.2 s a page there against 3.4 s alone, cool).
         */
        const val WARM = 2.5

        /**
         * Zoom details of books not zoomed in held for a zoom at most ([zoomed]): every page the
         * reader keeps a detail for (seven items, two pages each in a spread).
         */
        const val UNWRITTEN = 16

        /** The longest a page may take, however slow its chain. */
        const val MAX_TIMEOUT_MS = 120_000L

        /** The longest a page of a book made anew ([upscale]) may take: nobody waits on it, so only a model that hardly moves is cut. */
        const val WHOLE_PAGE_MS = 60 * 60_000L

        /** Times in a row a model refused for memory is tried, the first included, before its pages show without it: one retry. */
        const val MEMORY_TRIES = 2

        /** Share of the way back to the rate of its page time a measured rate moves at each page skipped as too slow. */
        const val RECOVER = 0.25

        /** The ids of the models [chain] may run: its own and their 2x choices ([Models.twoX]), the models to keep open for it ([closeModels]). */
        fun runsOf(chain: List<AiModel>): Set<String> = chain.flatMapTo(HashSet()) { listOfNotNull(it.id, Models.twoX(it)?.id) }

        /** [m]'s milliseconds per megapixel on the reference tablet, started cool. */
        fun priorRate(m: AiModel): Double = m.pageMs / REFERENCE_MP

        /**
         * Largest page models run on, at the output cap ([PageLimits.DEFAULT_MAX_OUTPUT_PIXELS]):
         * 128 MB of ARGB. A larger one is decoded reduced to fit, and no model runs on it
         * ([tooLarge]).
         */
        const val MAX_INPUT_PIXELS = PageLimits.DEFAULT_MAX_OUTPUT_PIXELS

        /**
         * The sizes the thresholds judge a [size] page shown as [target] lays it out at [width] x
         * [height] by, read as [read] says (null: as it shows); null when unknown: before an
         * auto-crop finds its box (the crop changes the size), or for a size that tells nothing.
         * Measured against the page's own pixels ([Judged.percent]); its steps count the pixels
         * of the chain's input, the page as [enhance] decodes it (reduced past [maxInput]).
         */
        internal fun judge(target: Target, size: IntArray, width: Int, height: Int, read: ReadSize? = null, maxInput: Long = MAX_INPUT_PIXELS): Judged? {
            if ((target.autoCrop && target.box == null) || size[0] <= 0 || size[1] <= 0 || width <= 0 || height <= 0) return null
            val a = target.area(size[0], size[1])
            val w = (a[2] - a[0]).toDouble()
            val h = (a[3] - a[1]).toDouble()
            if (w <= 0 || h <= 0) return null
            val input = inputOf(target, size, maxInput).plan(w, h)
            val shown = target.plan(input.width.toDouble(), input.height.toDouble()).copy(width = width, height = height)
            return Judged.of(input.width, input.height, shown, w, h, read)
        }

        /**
         * True when what [target] shows of a [size] page (its box and half, [Target.area]; all
         * of it while an auto-crop is not found) is past [maxInput] pixels: no model runs on it.
         */
        internal fun tooLarge(target: Target, size: IntArray?, maxInput: Long = MAX_INPUT_PIXELS): Boolean {
            if (size == null || size[0] <= 0 || size[1] <= 0) return false
            val a = target.area(size[0], size[1])
            return (a[2] - a[0]).toLong() * (a[3] - a[1]) > maxInput
        }

        /**
         * The decode of a [size] page models run on, as [target] shows it: at full size, or one
         * [tooLarge] reduced evenly to [maxInput] pixels of the whole page ([Target.detail]).
         */
        internal fun inputOf(target: Target, size: IntArray?, maxInput: Long = MAX_INPUT_PIXELS): Target =
            target.detail(size, if (tooLarge(target, size, maxInput)) maxInput * 4 else Long.MAX_VALUE)

        /**
         * [judge] for a page decoded to a [w] x [h] input shown as [shown] (in its pixels), its
         * size not known before: [source] is the input's source width and height ([sourceOf]).
         */
        internal fun decoded(w: Int, h: Int, shown: Plan, source: DoubleArray, read: ReadSize?): Judged =
            Judged.of(w, h, shown, source[0], source[1], read)

        /**
         * The source width and height, in the page's own pixels, of a [w] x [h] input decoded
         * for [target] from a [size] page: the [crop] its auto-crop found (`[left, top, right,
         * bottom]`, [Target.area]) when known, else the input over [inputScale].
         */
        internal fun sourceOf(target: Target, size: IntArray?, crop: IntArray?, w: Int, h: Int): DoubleArray {
            if (crop != null && crop[2] > crop[0] && crop[3] > crop[1]) {
                return doubleArrayOf((crop[2] - crop[0]).toDouble(), (crop[3] - crop[1]).toDouble())
            }
            val scale = inputScale(target, size)
            return doubleArrayOf(w / scale, h / scale)
        }

        /**
         * The input's pixels per source pixel of a [size] page decoded for [target] ([inputOf]):
         * 1 at full size or when unknown, below for a page reduced ([tooLarge]).
         * A crop shrinks less, so with one this is below the real scale and the source seems
         * as large as the whole page: [sourceOf] uses the crop where the decode tells it.
         */
        internal fun inputScale(target: Target, size: IntArray?): Double {
            if (size == null || size[0] <= 0) return 1.0
            val d = inputOf(target, size)
            return if (d.width <= 0) 1.0 else minOf(1.0, d.width.toDouble() / size[0])
        }

        /**
         * The models of [chain] (seen as [models]) that run ([AiPages.steps] under [thresholds]) on
         * a [size] page shown as [target] lays it out at [width] x [height], read as [read] says,
         * within [limits]' output cap, each with its input's pixels; none on a page [tooLarge];
         * null when unknown ([judge]).
         */
        internal fun planned(
            chain: List<AiModel>, target: Target, size: IntArray, width: Int, height: Int, thresholds: AiThresholds = AiThresholds(), read: ReadSize? = null,
            models: List<ChainModel> = chain.map(ChainModel::of), limits: PageLimits = PageLimits()
        ): List<ChainStep>? {
            val cap = limits.maxOutputPixels
            if (tooLarge(target, size, cap)) return emptyList()
            return judge(target, size, width, height, read, cap)?.steps(models, thresholds, cap)
        }

        /** True when no model of [chain] runs on a [size] page shown as [target] lays it out at [width] x [height] ([planned]): nothing to do. */
        internal fun unneeded(
            chain: List<AiModel>, target: Target, size: IntArray, width: Int, height: Int, thresholds: AiThresholds = AiThresholds(), read: ReadSize? = null
        ): Boolean = planned(chain, target, size, width, height, thresholds, read)?.isEmpty() == true

        /** The models of [chain] that run on such a page ([planned]) as a processed page's key part ([AiPages.runKey]); null when unknown. */
        internal fun runKeyOf(
            chain: List<AiModel>, target: Target, size: IntArray, width: Int, height: Int, thresholds: AiThresholds, read: ReadSize? = null,
            models: List<ChainModel> = chain.map(ChainModel::of), limits: PageLimits = PageLimits()
        ): String? = planned(chain, target, size, width, height, thresholds, read, models, limits)?.let { AiPages.runKey(it, models) }

        /** The key parts ([AiPages.runKey]) of every set of [models] a chain may run, none aside: whole pages, and those a last model may take at their reading size ([AiPages.READING]). */
        internal fun runKeys(models: List<ChainModel>): List<String> = (1 until (1 shl models.size)).flatMap { mask ->
            val run = models.indices.filter { mask shr it and 1 == 1 }
            val whole = AiPages.runKey(run)
            if (models[run.last()].reading) listOf(whole, whole + AiPages.READING) else listOf(whole)
        }

        /** [bitmap] immutable, copied if need be, so it shows and is written to disk at once; the GPU keeps its texture. */
        private fun immutable(bitmap: Bitmap): Bitmap {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || !bitmap.isMutable) return bitmap
            val copy = bitmap.copy(Bitmap.Config.ARGB_8888, false) ?: return bitmap
            bitmap.recycle()
            return copy
        }

        /** Where shader chains keep their compiled passes in [context]: a cache, made again when cleared. */
        fun programsIn(context: Context): File = File(context.cacheDir, "shader-programs")

        /** The reader's image processing in [context], with the library's picks per book and folder. */
        fun of(context: Context): ReaderAi {
            val app = context.applicationContext
            val library = Library(app)
            val models = ModelStore.of(app)
            val prefs = Prefs(app)
            return ReaderAi(
                prefs, library::aiPicks, models, ProcessedStore(ProcessedStore.dirIn(app.cacheDir), marks = { ProcessedStore.marksOf(library) }), LibNcnn,
                AiConditions.gate(app),
                { m -> if (m is FileSet && ModelDownloads.mayStartBySelf(ModelDownloads.state.value, m.id)) ModelDownloads.start(models, m, optional = true) },
                memory = { ModelMemory.of(app) },
                thresholds = { prefs.aiThresholds },
                programs = programsIn(app),
                tiles = TileChoices(TileChoices.dirIn(app)),
                engines = EngineTiming(),
                times = PageTimes.of(app),
                ppi = { app.resources.displayMetrics.let { ReadSize.ppiOf(it.xdpi, it.ydpi, it.densityDpi) } },
                held = held(),
                saving = AiConditions.saving(app),
                blocked = { m -> ModelDownloads.blocks(ModelDownloads.state.value, m.id) },
                folderPicks = library::folderAiPicks,
                turns = AiTurns.shared
            )
        }

        /**
         * The AI models in [context] for a job on a whole book ([upscale]), all on [thread],
         * stopped by [gate]: none held for a reader, none downloaded, its pages kept nowhere. How
         * long its pages take is not kept as the reader's ([times]): it works with the app away too, slower.
         */
        internal fun forJob(context: Context, gate: () -> Fallback?, thread: Executor): ReaderAi {
            val app = context.applicationContext
            return ReaderAi(
                Prefs(app), { null }, ModelStore.of(app), ProcessedStore(ProcessedStore.dirIn(app.cacheDir)), LibNcnn, gate, {},
                memory = { ModelMemory.of(app) }, programs = programsIn(app), tiles = TileChoices(TileChoices.dirIn(app)), engines = EngineTiming(),
                thread = thread, mostMemory = { ModelMemory.most(app) }
            )
        }
    }
}
