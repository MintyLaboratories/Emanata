package minty.emanata.ai

import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.util.Log
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.CancellationException
import kotlin.math.max

/**
 * A model's tile sizes to choose among on the GPU ([candidates]; those past [TileSizing.DEFAULT_MAX]
 * only where they fit; none: the usual sizes), and where what this device learns of them and
 * of its fp16 ([fp16Fails]) is kept: [choices], under [key] (what identifies the model's
 * files, as [keyOf] makes it). [pacing]: how each size is timed ([TileTiming.time]). With
 * [engines], a GPU setup that passed its checks is timed against the CPU and the faster kept
 * ([engine]); without, the GPU runs whenever a setup passes.
 */
internal class TileTuning(
    val candidates: List<Int>,
    val choices: TileChoices,
    val key: String,
    val pacing: TileTiming.Pacing = TileTiming.Pacing(),
    val engines: EngineTiming? = null
) {
    /** Whether the model failed its GPU checks in fp16 on GPU [gpu] at an earlier open ([fp16Failed]), so opens take fp32 at once. */
    fun fp16Fails(gpu: String): Boolean = choices.marked(fp16Key(gpu))

    /** Remembers that the model failed its GPU checks in fp16 on GPU [gpu]. */
    fun fp16Failed(gpu: String) = choices.mark(fp16Key(gpu))

    /** The engine chosen for the model against GPU [gpu] in [precision] ("fp16" or "fp32"); null when not timed yet. */
    fun engine(gpu: String, precision: String): EngineChoice? = EngineChoice.parse(choices.text(EngineTiming.key(gpu, precision, key)))

    /** Keeps [choice] as the engine for the model against GPU [gpu] in [precision]. */
    fun engineChosen(gpu: String, precision: String, choice: EngineChoice) = choices.putText(EngineTiming.key(gpu, precision, key), choice.text())

    /** The engine for the model against GPU [gpu] in [precision] as [change] makes it from the one kept (none: nothing kept), kept; null when none. */
    fun engineUpdate(gpu: String, precision: String, change: (EngineChoice?) -> EngineChoice?): EngineChoice? =
        EngineChoice.parse(choices.updateText(EngineTiming.key(gpu, precision, key)) { change(EngineChoice.parse(it))?.text() })

    /** Where the model's tile choice for GPU [gpu] in [precision] is kept ([TileSlot]). */
    fun slotKey(gpu: String, precision: String) = "$gpu|$precision|$key"

    private fun fp16Key(gpu: String) = "$gpu|fp16 fails|$key"

    companion object {
        /**
         * How sizes are timed and ranked and fp16 is judged, with the ncnn that runs them; a new
         * version (bumped with ncnn or a new timing rule) learns afresh: every model's sizes are
         * timed again at its next open, and fp16 is checked again. 2: sizes timed under steady
         * load until two windows agree, ranked by a page's time. 3: a looser timed bound and
         * sizes tried on pages. 4: the timing only screens; pages choose ([TileTiming]). 5: pages
         * held to 200 ms, a third exploring page when two disagree, only pages that ran out of
         * time drop a size. 6: sizes with seams get a wider margin before a smaller size is taken.
         */
        const val VERSION = 6

        /**
         * The key for a model whose files are [model] on [system] (the OS build: its GPU driver
         * sets tiles' speed, memory and fp16 rounding, so an update times them afresh, lifts
         * ceilings and checks fp16 again).
         */
        fun keyOf(model: String, system: String = Build.FINGERPRINT): String = "v$VERSION|$system|$model"
    }
}

/**
 * What this device learned of one model's tiles on its GPU in one precision: the [size] chosen
 * (0: none yet; [NONE]: no size passed its check, so opens check the usual sizes untimed), the
 * largest size that may run ([ceiling]: a larger one failed to run, or the app ended while
 * running it), and the size being tried ([trying], 0: none), written before a size not yet
 * known to run is tried and cleared after, so a size that ends the app (out of memory) is not
 * tried again; [timings]: the explorations begun (each screens the sizes by timing them);
 * [tileMs]: each size that ran when they were last timed, and its tiles' time as the screen saw
 * it ([TileTiming.tileMs]): known to run, as is a size with [pages], so not marked [trying] at
 * a later check. While no size is chosen, [order] holds the sizes that passed the
 * screen and their checks, in the order pages explore them, [pages] each one's counted pages
 * ([PagePace]), [dropped] those whose first counted page ran too slow or whose pages kept
 * running out of time ([TileTiming.stopped]), [waited] the opens at which a size still to explore
 * could not be held ([TileTiming.waited]), and [stopped] each size's pages in a row that ran out
 * of time before their last tile ([TileTiming.STOPPED_PAGES] for a size dropped so:
 * [stalled]); once one is chosen they stay as measured, its own
 * first pages join its [pages] ([TileTiming.BASE_PAGES]), [misses] counts its pages in a row
 * that drifted ([TileTiming.drifted]; past the bound also while its first pages join), and
 * [redo] is set at [TileTiming.SLOW_PAGES] of them: the size runs on until the next open
 * explores afresh ([settled]).
 */
internal data class TileChoice(
    val size: Int = 0,
    val ceiling: Int = Int.MAX_VALUE,
    val trying: Int = 0,
    val timings: Int = 0,
    val tileMs: Map<Int, Long> = emptyMap(),
    val order: List<Int> = emptyList(),
    val pages: Map<Int, List<PagePace>> = emptyMap(),
    val dropped: Set<Int> = emptySet(),
    val misses: Int = 0,
    val waited: Int = 0,
    val redo: Boolean = false,
    val stopped: Map<Int, Int> = emptyMap()
) {
    /** True while pages explore [order]: no size chosen yet. */
    val exploring: Boolean
        get() = size == 0 && order.isNotEmpty()

    /** Whether pages are done with [s]: the pages it [needs] counted, or [dropped]. */
    fun explored(s: Int): Boolean = s in dropped || (pages[s]?.size ?: 0) >= needs(s)

    /** Whether [s] was dropped because its pages ran out of time [TileTiming.STOPPED_PAGES] times in a row ([TileTiming.stopped]). */
    fun stalled(s: Int): Boolean = s in dropped && (stopped[s] ?: 0) >= TileTiming.STOPPED_PAGES

    /**
     * The counted pages that explore [s]: [TileTiming.EXPLORE_PAGES], one more when the first two
     * disagree ([TileTiming.agrees]), so the median of three sets it rather than the mean of two.
     */
    fun needs(s: Int): Int {
        val p = pages[s]
        val two = TileTiming.EXPLORE_PAGES
        return if (p == null || p.size < two || TileTiming.agrees(p[0].wallUs, p[1].wallUs)) two else two + 1
    }

    /** The size of [order] pages explore next, of those [available] this open; 0 when none is left. */
    fun next(available: Collection<Int>): Int = order.firstOrNull { it in available && !explored(it) } ?: 0

    /** [s]'s tile pace in pages: the median of its counted pages' ([PagePace.pace]; of two, their mean); null before any. */
    fun pace(s: Int): Long? = median(pages[s]?.map { it.pace })

    /** [s]'s time per tile in pages, all between tiles included: the median of its counted pages' ([PagePace.wallUs]), in µs; null before any. */
    fun wallUs(s: Int): Long? = median(pages[s]?.map { it.wallUs })

    /** The margin [s]'s latest page with one ran at ([PagePace.margin]); null when none says. */
    fun margin(s: Int): Int? = pages[s]?.lastOrNull { it.margin != null }?.margin

    /**
     * Whether the chosen size's pages are held to [TileTiming.TILE_MS]: pages explored it (it
     * is in [order] and not [dropped], so its first [needs] pages are those that explored it)
     * and ran within it at their median. A size chosen without being explored (the smallest,
     * with none within the bound, or the only size whose check passed) is not, whatever its
     * later pages run at.
     */
    val bounded: Boolean
        get() = size in order && size !in dropped &&
            median(pages[size]?.take(needs(size))?.map { it.pace })?.let { it <= TileTiming.TILE_MS } ?: false

    private fun median(v: List<Long>?): Long? = v?.takeIf { it.isNotEmpty() }?.sorted()?.let { p -> (p[(p.size - 1) / 2] + p[p.size / 2]) / 2 }

    /**
     * As an open finds it: a size left [trying] ended the app, so the ceiling falls below it and
     * a choice at or past it is dropped; a choice to [redo] is explored afresh ([again]).
     */
    fun settled(): TileChoice = (if (trying <= 0) this else below(trying)).let { if (it.redo) it.again() else it }

    /** After [failed] did not run: the ceiling below it, a choice at or past it and its pages dropped. */
    fun below(failed: Int): TileChoice {
        val lost = size >= failed
        return copy(
            size = if (lost) 0 else size, ceiling = minOf(ceiling, failed - 1), trying = 0,
            order = order.filter { it < failed }, pages = pages.filterKeys { it < failed }, dropped = dropped.filter { it < failed }.toSet(),
            misses = if (lost) 0 else misses, redo = redo && !lost, stopped = stopped.filterKeys { it < failed }
        )
    }

    /** Exploration ended and none begun: the sizes are screened afresh. */
    fun again(): TileChoice = copy(size = 0, order = emptyList(), pages = emptyMap(), dropped = emptySet(), misses = 0, waited = 0, redo = false, stopped = emptyMap())

    companion object {
        /** [size] when the sizes were screened and none passed its check. */
        const val NONE = -1
    }
}

/**
 * A counted page in one tile size: its tiles' [pace] (ms, the median of those past the first:
 * what a cancel or a page turn waits for), and its time per tile past the first with all it did
 * between tiles ([wallUs], µs: what a page takes), and the [margin] its tiles ran at (null:
 * not kept, as by an earlier rule), which sets the tiles a page takes in that size.
 */
internal data class PagePace(val pace: Long, val wallUs: Long, val margin: Int? = null)

/**
 * [TileChoice]s and [mark]s by key, one small file each under [dir]: kept across runs, never backed up
 * (another device learns its own), written whole so a file is never half written. Reads and
 * writes hold one lock for the process, so sessions of one model update a choice in turn ([update]).
 */
internal class TileChoices(private val dir: File) {
    /** The choice kept under [key]; none learned yet when missing or unreadable. */
    fun get(key: String): TileChoice = synchronized(LOCK) { read(key) }

    private fun read(key: String): TileChoice = runCatching {
        val parts = fileOf(key).readText().trim().split(' ')
        val v = parts.take(4).map { it.toInt() }
        val (named, timed) = parts.drop(4).partition { '=' in it }
        val ms = timed.associate { it.substringBefore(':').toInt() to it.substringAfter(':').toLong() }
        fun values(name: String) = named.filter { it.startsWith("$name=") }.map { it.substringAfter('=') }
        val order = values("order").map { it.toInt() }
        val pages = values("page").map { it.split(':') }
            .groupBy({ it[0].toInt() }, { p -> p[1].toLong().let { PagePace(it, p.getOrNull(2)?.toLong() ?: (it * 1000), p.getOrNull(3)?.toInt()) } })
        val dropped = values("drop").map { it.toInt() }.toSet()
        val misses = values("misses").map { it.toInt() }.firstOrNull() ?: 0
        val waited = values("waited").map { it.toInt() }.firstOrNull() ?: 0
        val redo = values("redo").firstOrNull() == "1"
        val stopped = values("stopped").map { it.split(':') }.associate { (s, n) -> s.toInt() to n.toInt() }
        TileChoice(v[0], v[1], v[2], v[3], ms, order, pages, dropped, misses, waited, redo, stopped)
            .takeIf {
                v.size == 4 && it.size >= TileChoice.NONE && it.ceiling > 0 && it.trying >= 0 && it.timings >= 0 && it.misses >= 0 && it.waited >= 0 &&
                    it.stopped.values.all { n -> n > 0 } &&
                    pages.values.flatten().all { p -> p.pace >= 0 && p.wallUs >= 0 && (p.margin ?: 0) >= 0 }
            }
    }.getOrNull() ?: TileChoice()

    /** Keeps [choice] under [key]; a failed write is logged and forgotten. */
    fun put(key: String, choice: TileChoice) = synchronized(LOCK) { write(key, choice) }

    /** The choice under [key] as [change] makes it from the one kept, kept when it differs. */
    fun update(key: String, change: (TileChoice) -> TileChoice): TileChoice = synchronized(LOCK) {
        val old = read(key)
        change(old).also { if (it != old) write(key, it) }
    }

    private fun write(key: String, choice: TileChoice) {
        val file = fileOf(key)
        runCatching {
            dir.mkdirs()
            val tmp = File(dir, file.name + ".tmp")
            val named = choice.tileMs.entries.joinToString("") { (size, ms) -> " $size:$ms" } +
                choice.order.joinToString("") { " order=$it" } +
                choice.pages.entries.sortedBy { it.key }.joinToString("") { (size, ms) ->
                    ms.joinToString("") { " page=$size:${it.pace}:${it.wallUs}" + (it.margin?.let { m -> ":$m" } ?: "") }
                } +
                choice.dropped.sorted().joinToString("") { " drop=$it" } + (if (choice.misses > 0) " misses=${choice.misses}" else "") +
                (if (choice.waited > 0) " waited=${choice.waited}" else "") + (if (choice.redo) " redo=1" else "") +
                choice.stopped.entries.sortedBy { it.key }.joinToString("") { (size, n) -> " stopped=$size:$n" }
            tmp.writeText(String.format(Locale.ROOT, "%d %d %d %d%s\n", choice.size, choice.ceiling, choice.trying, choice.timings, named))
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }.onFailure { Log.w(TAG, "cannot keep tile choice: ${it.message}") }
    }

    /** Whether [key] was [mark]ed. */
    fun marked(key: String): Boolean = synchronized(LOCK) { fileOf(key).isFile }

    /** Marks [key] (a fact without a choice); a failed write is logged and forgotten. */
    fun mark(key: String) = synchronized(LOCK) {
        runCatching {
            dir.mkdirs()
            fileOf(key).writeText("1\n")
        }.onFailure { Log.w(TAG, "cannot keep mark: ${it.message}") }
        Unit
    }

    /** The line kept under [key] ([putText]); null when none. */
    fun text(key: String): String? = synchronized(LOCK) { runCatching { fileOf(key).takeIf { it.isFile }?.readText()?.trim() }.getOrNull() }

    /** Keeps [line] under [key], written whole; a failed write is logged and forgotten. */
    fun putText(key: String, line: String) = synchronized(LOCK) {
        val file = fileOf(key)
        runCatching {
            dir.mkdirs()
            val tmp = File(dir, file.name + ".tmp")
            tmp.writeText(line + "\n")
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }.onFailure { Log.w(TAG, "cannot keep line: ${it.message}") }
        Unit
    }

    /** The line under [key] as [change] makes it from the one kept (null: none), kept when it differs; null when none. */
    fun updateText(key: String, change: (String?) -> String?): String? = synchronized(LOCK) {
        val old = text(key)
        change(old).also { if (it != null && it != old) putText(key, it) }
    }

    private fun fileOf(key: String): File {
        val hash = MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).joinToString("") { "%02x".format(it) }
        return File(dir, hash.take(32))
    }

    companion object {
        private const val TAG = "AiTiles"

        /** Held by every read and write, whichever instance makes them. */
        private val LOCK = Any()

        /** Where [context] keeps them. */
        fun dirIn(context: Context): File = File(context.noBackupFilesDir, "tile-choices")
    }
}

/**
 * A [TileChoice] in [choices] under [key], settled ([TileChoice.settled]) as an open starts;
 * [choice] is the latest this slot read or wrote, each change made to the one kept ([update]).
 */
internal class TileSlot(private val choices: TileChoices, private val key: String) {
    @Volatile
    var choice: TileChoice = choices.update(key) { it.settled() }
        private set

    /** The choice as [change] makes it from the one kept, kept. */
    fun update(change: (TileChoice) -> TileChoice): TileChoice = choices.update(key, change).also { choice = it }

    /** Marks [size] as being tried (0: none), before a run that may end the app. */
    fun trying(size: Int) = update { it.copy(trying = size) }

    /** Remembers that [size] did not run: smaller tiles from now on. */
    fun failed(size: Int) = update { it.below(size) }
}

/**
 * Chooses a model's tile size on this device by its pages, among the sizes a timing lets through:
 * - Screen: at an exploration's start each size is timed ([time]) and kept only if it runs, fits
 *   the memory budget and the GPU's buffers, and its timed tiles take at most [SCREEN_MS]
 *   ([screen]); then it must pass its check. The bound is loose on purpose: the GPU's clock
 *   governor gives a timing burst a different clock than real pages, in both directions, so a
 *   timing does not rank.
 * - Explore: pages run in each screened size in turn ([TileChoice.order]: the size the cap would
 *   give first, then the others smallest first). After a switch of size the first paced page is
 *   not counted (the clock ramps), then [EXPLORE_PAGES] are, or three when two disagree ([TileChoice.needs]; [heard]); a size whose first
 *   counted page runs past [SCREEN_MS] is dropped at once, as is one whose pages run out of
 *   their time [STOPPED_PAGES] times in a row ([stopped]; pages paused by heat or battery
 *   saver do not count). A page counts when it ran all its tiles and has a [pace]. A size an
 *   open cannot hold (short of memory) waits for a later one, [WAIT_OPENS] opens at most ([waited]).
 * - Commit: once every size is explored, dropped or given up waiting (with every size dropped
 *   for running out of time, none is chosen and a later open explores afresh, [done]): of those explored whose
 *   tile pace is within [TILE_MS] (where a run stops for a cancel, a page turn or the reader's
 *   frames), the one that takes a [PAGE] through soonest at its pages' time per tile, all
 *   between tiles included, and at the margin they ran at ([commit]; within [TIE], the
 *   smaller); with none within it, the smallest screened.
 * - Drift: a chosen size explored within [TILE_MS] is held to it ([TileChoice.bounded]): each
 *   page past it counts, its first pages once chosen included. Those first [BASE_PAGES] pages
 *   also join its pace (its explored pages may come while the GPU's clock still ramps);
 *   after them, a page more than [DRIFT] slower than that pace counts too. [SLOW_PAGES] pages
 *   in a row ([drifted]) start a new exploration at the next open, at most [MAX_TIMINGS]
 *   explorations in all under a key ([TileTuning.keyOf]: another OS build or
 *   [TileTuning.VERSION] explores afresh).
 *
 * A timing runs each size as a page loads the GPU: its tiles back to back, untimed until the
 * GPU's clock has followed the load ([Pacing.settleMs]), then in windows until two in a row
 * agree ([agree]), its time the slower of those two.
 */
internal object TileTiming {
    /**
     * The longest a chosen size's median tile in pages may take, in ms: about the wait before a
     * cancel or a page turn takes effect. It bounds the median, not single tiles: in four bench
     * sessions on AC power a committed size's single tiles ran up to 201 ms, a page's first tile
     * up to 314 ms. Held to pages' tiles, for choosing ([commit]) and for drift ([drifted]). Longer than shader chains' [ShaderSessions.TILE_MS] (150 ms): a chain runs
     * alike in tiles of any size, so smaller tiles cost it little, while an ncnn model's smaller
     * tiles can cost seconds a page (CuNNy 8x32 in bench sessions: 384 px tiles at 140 to 172 ms
     * in pages, 1.92 s a page; 192 px, 4.09 s).
     */
    const val TILE_MS = 200L

    /**
     * The most a size's timed tiles may take to pass the screen ([screen]), and its first
     * counted page's median tile while exploring, in ms: 1.5 times [TILE_MS]. In seven bench
     * sessions timed tiles ran up to 2.06 times slower than the same size's exploring pages'
     * tiles (ArtCNN C4F16's 512 px: timed 192 ms, 93 in pages), and the slowest timed tile of a
     * size pages ran within [TILE_MS] took 239 ms; no first counted page ran past 229 ms. It
     * bounds medians, not single tiles: single exploring tiles ran up to 355 ms, a page's first
     * tile up to 426 ms, and a cancel or a page turn waits for the running one.
     */
    const val SCREEN_MS = 300L

    /**
     * Counted pages per size while exploring. Two: in two bench sessions of 10 pages per model
     * at a fixed size, the median of two pages was within 6 % of the median of all pages in
     * 15 of 18 series, and the three it missed were runs of several pages at another GPU
     * clock, which three pages did not catch either (median of three: 14 to 32 % off there).
     * A page time from two explored pages ([pageMsOf]) came within 0 to 11 % of the median of
     * the 10 pages that followed at the size chosen in 17 of 18 series; in one the 10 pages ran
     * 29 % slower (CuNNy 4x16's 512 px, a ramping clock). Both are more than [TIE]. Two
     * pages whose time per tile disagree past [AGREE] take a third ([TileChoice.needs]): a
     * single page off the rest otherwise moves their mean by half its error (CuNNy faster's
     * 192 px: one page at 10 ms tiles, 582 ms, among pages at 15 to 16 ms, about 850 ms, put
     * it at 715 ms, under 384 px's 737; its next 10 pages ran 844 ms). 14 of 144 explored sizes
     * in four bench sessions disagreed so.
     */
    const val EXPLORE_PAGES = 2

    /** Share slower than its pace in pages that a chosen size's page may run before it counts toward [SLOW_PAGES]. */
    const val DRIFT = 0.25

    /**
     * A chosen size's pages, past those that explored it, that join its pace before drift is
     * counted. Four: CuNNy 4x16's 512 px pages explored at 76 and 92 ms (pace 84) while the GPU
     * clock ramped (492-818 MHz); its tiles over the next 10 pages ran at a 101 ms median, four
     * pages at 106-116 ms, past 25 % over 84. The median of six pages (seven after a third explored page) follows the pace a size keeps.
     */
    const val BASE_PAGES = 4

    /**
     * The page sizes are compared by: the catalog's page ([CatalogModel.pageMs]). A choice is
     * kept per model for every book, so no one book's page sizes pick it.
     */
    val PAGE = Dims(1000, 1500)

    /**
     * Page times within this share of the least count as equal: the smaller size wins, with the
     * shorter stop and less memory. Narrower than two explored pages' error ([EXPLORE_PAGES]):
     * of two sizes within about 10 %, either may win.
     */
    const val TIE = 0.05

    /** Two windows' tile times agree within this share of the lesser, or within [AGREE_MS]; so do two explored pages ([agrees]). */
    const val AGREE = 0.15

    /** Two windows' tile times this close agree whatever their share: the clock counts whole ms. */
    const val AGREE_MS = 2L

    /** The most runs a size's settling, or one window, takes, whatever the clock says. */
    const val MAX_BURST = 64

    /**
     * A size whose tile would take more than this many ms at the least time per pixel of the
     * sizes below is not timed: 1.5 times [SCREEN_MS], as larger tiles often run cheaper per
     * pixel on a GPU (ArtCNN C4F32: 512 px estimated at 300 ms from 384 px's 169, timed 127 to
     * 145 ms). The highest estimate in seven bench sessions was 391 ms (CuNNy 8x32's 512 px,
     * timed 201 ms; 201 to 300 ms in four sessions on AC power). Timed tiles ran 0.51 to 1.93
     * times their estimate, so it limits a timed tile's hold on a page turn at a first open to
     * about 870 ms.
     */
    const val SKIP_MS = 450L

    /** Pages in a row of the size explored next that run out of time before their last tile before it is dropped ([stopped]). */
    const val STOPPED_PAGES = 5

    /** The most explorations of a model's sizes on a device. */
    const val MAX_TIMINGS = 3

    /** Times a size settles again when the reader's hold began during one of its runs, before its runs go on after the wait. */
    const val HELD_RETRIES = 3

    /** Tiles of a page, past its first (the GPU's warm-up), whose median is its [pace], at least. */
    const val PACED_TILES = 3

    /** Pages in a row that drift ([drifted]) before a chosen size is explored again. */
    const val SLOW_PAGES = 3

    /** Opens at which a size still to explore could not be held before it leaves the exploration ([waited]). */
    const val WAIT_OPENS = 3

    /**
     * How [time] runs each size: back to back, untimed until [settleMs] have passed, then timed
     * in windows of at least [windowRuns] tiles and [windowMs], until two windows in a row agree
     * or [maxWindows] have run. Settling and each window end after [MAX_BURST] runs at most.
     */
    data class Pacing(val settleMs: Long = 500, val windowRuns: Int = 3, val windowMs: Long = 150, val maxWindows: Int = 6) {
        init {
            require(settleMs >= 0 && windowRuns in 1..MAX_BURST && windowMs >= 0 && maxWindows >= 2) { "Bad pacing $this" }
        }
    }

    /**
     * A size's timed tiles, window by window ([windows]), whether a run of it [failed], and the
     * most working memory one held ([peakBytes]; 0 where not counted).
     */
    class Timing(val size: Int, val windows: List<List<Long>>, val failed: Boolean = false, val peakBytes: Long = 0) {
        /** Each window's median tile time. */
        val medians: List<Long> = windows.filter { it.isNotEmpty() }.map(::median)

        /** A tile's time: the slower of the last two windows' medians (the only one's); [Long.MAX_VALUE] when none ran. */
        val ms: Long = medians.takeLast(2).maxOrNull() ?: Long.MAX_VALUE

        /** The slowest tile of the windows [ms] reads. */
        val worst: Long = windows.filter { it.isNotEmpty() }.takeLast(2).flatten().maxOrNull() ?: Long.MAX_VALUE

        /** True when the last two windows agree ([agree]). */
        val agreed: Boolean = medians.size >= 2 && agree(medians[medians.size - 2], medians.last())

        override fun toString() =
            if (failed) "$size px failed" else "$size px ${medians.joinToString("/")} ms${if (agreed) "" else " (unsettled)"}, ${peakBytes shr 20} MB"
    }

    /** True when tile times [a] and [b] (ms) agree: within [AGREE] of the lesser, or [AGREE_MS]. */
    fun agree(a: Long, b: Long): Boolean = kotlin.math.abs(a - b) <= max(AGREE_MS, (minOf(a, b) * AGREE).toLong())

    /** True when two explored pages' times per tile [a] and [b] (µs) agree: within [AGREE] of the lesser. */
    fun agrees(a: Long, b: Long): Boolean = kotlin.math.abs(a - b) <= minOf(a, b) * AGREE

    private fun median(ms: List<Long>): Long = ms.sorted()[ms.size / 2]

    /**
     * [model]'s tiles of each of [sizes] at [geometry], on noise, read back whole as a page's
     * tiles are, smallest first, each as [pacing] says (its first run, untimed, sets up the
     * GPU's work for that shape), its buffers freed before another size runs (as after a page).
     * Stops at a size that fails, whose tiles take past [SCREEN_MS], or that would take past
     * [SKIP_MS] at the least time per pixel of the sizes below.
     * [hold] (the reader turning a page or zooming) is read after every run: no run starts while
     * it holds, and the size then settles again, up to [HELD_RETRIES] times (past that, its
     * settling or window goes on after the wait). [trying] hears each size before
     * its first run. A size that fails is timed no more and ends the climb. Throws
     * [CancellationException] once [canceled], checked before every run.
     */
    fun time(
        model: TileModel, sizes: List<Int>, geometry: Geometry, clock: () -> Long, canceled: () -> Boolean,
        hold: () -> Boolean = { false }, pacing: Pacing = Pacing(), trying: (Int) -> Unit = {}
    ): List<Timing> {
        val asc = sizes.distinct().filter { TilePlan.fits(it, geometry) }.sorted()
        if (asc.isEmpty()) return emptyList()
        val largest = asc.last()
        val src = ModelProbe.content(largest, largest, ModelProbe.Pattern.NOISE)
        val side = TilePlan.outputSize(largest, geometry)
        val dst = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
        val timed = ArrayList<Timing>()
        val peaks = HashMap<Int, Long>()
        var failed = 0
        var shape = 0
        fun run(size: Int): Long? {
            if (canceled()) throw CancellationException("AI work canceled while timing tiles")
            val out = TilePlan.outputSize(size, geometry)
            // A new size: the last one's buffers freed first, so the GPU holds one size's at a time and each peak is its own.
            if (size != shape) {
                if (shape != 0) model.trim()
                shape = size
            }
            model.takePeak()
            val t0 = clock()
            val ran = try {
                model.run(src, Box(0, 0, size, size), dst, Box(0, 0, out, out), 0, 0) != null
            } catch (e: BufferTooLarge) {
                false
            }
            val ms = clock() - t0
            peaks[size] = max(peaks[size] ?: 0L, model.takePeak())
            return if (ran) ms else null
        }

        // Tiles of [size] back to back, as a page's: settled, then timed in windows until two agree; null once a run fails.
        fun windows(size: Int): List<List<Long>>? {
            var restarts = 0
            settle@ while (true) {
                TileEngine.held(hold, canceled)
                var start = clock()
                var runs = 0
                do {
                    run(size) ?: return null
                    if (hold()) {
                        // The reader took the GPU: no run until it lets go, then settling starts over.
                        if (restarts++ < HELD_RETRIES) continue@settle
                        TileEngine.held(hold, canceled)
                        start = clock()
                        runs = -1
                    }
                } while (++runs < MAX_BURST && clock() - start < pacing.settleMs)
                val done = ArrayList<List<Long>>()
                while (done.size < pacing.maxWindows) {
                    val window = ArrayList<Long>()
                    val w0 = clock()
                    while (window.size < pacing.windowRuns || window.size < MAX_BURST && clock() - w0 < pacing.windowMs) {
                        window += run(size) ?: return null
                        if (hold()) {
                            // The reader took the GPU, whose clock may drop meanwhile: the size settles again.
                            if (restarts++ < HELD_RETRIES) continue@settle
                            TileEngine.held(hold, canceled)
                        }
                    }
                    done += window
                    if (done.size >= 2) {
                        val a = median(done[done.size - 2])
                        val b = median(window)
                        if (agree(a, b) || minOf(a, b) > SCREEN_MS) break
                    }
                }
                return done
            }
        }
        try {
            for (size in asc) {
                // The least time per pixel so far, at this size: an estimate, to spare timing a size far past the bound.
                val pace = timed.minOfOrNull { it.ms.toDouble() / it.size / it.size }
                if (pace != null && pace * size * size > SKIP_MS) break
                trying(size)
                val w = windows(size)
                if (w == null) {
                    failed = size
                    break
                }
                val t = Timing(size, w, peakBytes = peaks[size] ?: 0L)
                timed += t
                if (t.ms > SCREEN_MS) break
            }
        } finally {
            dst.recycle()
            src.recycle()
            model.trim()
        }
        return if (failed == 0) timed else timed + Timing(failed, emptyList(), true, peaks[failed] ?: 0L)
    }

    /**
     * The size of [timings] to blame for a failed run, as too large for this device: the
     * smallest that failed past [maxTile]; none when a size up to [maxTile] failed too (the GPU
     * failed, not the size).
     */
    fun blamed(timings: List<Timing>, maxTile: Int): Int? {
        val failed = timings.filter { it.failed }.map { it.size }
        return if (failed.any { it <= maxTile }) null else failed.minOrNull()
    }

    /** Tiles of [size] covering a [page] at [geometry] ([TilePlan.tiles]). */
    fun tilesFor(page: Dims, size: Int, geometry: Geometry): Int {
        val core = TilePlan.core(size, geometry)
        return TilePlan.starts(page.width, core).size * TilePlan.starts(page.height, core).size
    }

    /** A [page]'s time at [geometry] in tiles of [size] that take [pace] ms each. */
    fun pageMs(pace: Long, size: Int, geometry: Geometry, page: Dims = PAGE): Long = pace * tilesFor(page, size, geometry)

    /**
     * The sizes of [timings] that pass the screen at [geometry], smallest first: they ran, every
     * tile read took at most [SCREEN_MS], they held no more working memory than [budgetBytes],
     * and they fit the margins. The timing does not rank them.
     */
    fun screen(timings: List<Timing>, geometry: Geometry, budgetBytes: Long = Long.MAX_VALUE): List<Int> =
        timings.filter {
            !it.failed && it.medians.isNotEmpty() && it.ms <= SCREEN_MS && it.peakBytes <= budgetBytes && TilePlan.fits(it.size, geometry)
        }.map { it.size }.sorted()

    /** [sizes] in the order pages explore them: [first] (the size the cap gives) when among them, then the others smallest first. */
    fun order(sizes: List<Int>, first: Int): List<Int> = (sizes.filter { it == first } + sizes.sorted()).distinct()

    /**
     * Whether tiles of [size] at [geometry] may take a [page] through sooner than those of every
     * larger size [passed], each at its own margin, by the screen's times per tile [tileMs]: at
     * the time per pixel of the smallest size timed, about its best case: smaller tiles seldom
     * run cheaper per pixel and may cost far more ([TileSizing.DEFAULT_MAX]). Only a reason to let pages try it: they rank the sizes ([commit]). False with
     * nothing timed to compare.
     */
    fun maySooner(tileMs: Map<Int, Long>, size: Int, geometry: Geometry, passed: Map<Int, Geometry>, page: Dims = PAGE): Boolean {
        val least = passed.mapNotNull { (s, g) -> tileMs[s]?.let { pageMs(it, s, g, page) } }.minOrNull() ?: return false
        val (near, ms) = tileMs.minBy { it.key }
        return ms.toDouble() * size * size / near / near * tilesFor(page, size, geometry) < least
    }

    /**
     * The size [choice]'s pages choose, each size's tiles at [geometry] of it, of its
     * [TileChoice.order] ([among] them only, when given): of those explored and not dropped
     * whose tile pace is within [TILE_MS], the one that takes a [page] through soonest at its
     * time per tile in pages ([TileChoice.wallUs], times the tiles the page takes; of times
     * within [TIE] of the least, the smallest); with none, the smallest; 0 when there are no sizes.
     */
    fun commit(choice: TileChoice, geometry: (Int) -> Geometry, among: Collection<Int>? = null, page: Dims = PAGE): Int {
        val sizes = choice.order.filter { among == null || it in among }
        val cost = sizes.filter { it !in choice.dropped && (choice.pages[it]?.size ?: 0) >= choice.needs(it) && choice.pace(it)!! <= TILE_MS }
            .associateWith { pageMsOf(choice, it, geometry(it), page)!! }
        if (cost.isEmpty()) return sizes.minOrNull() ?: 0
        val least = cost.values.min()
        return cost.filterValues { it <= least * (1 + TIE) }.keys.min()
    }

    /** [commit] with every size at [geometry]. */
    fun commit(choice: TileChoice, geometry: Geometry, among: Collection<Int>? = null, page: Dims = PAGE): Int = commit(choice, { geometry }, among, page)

    /** A [page]'s time in tiles of [size] at [geometry] at [choice]'s time per tile in pages for it ([TileChoice.wallUs]); null before any page. */
    fun pageMsOf(choice: TileChoice, size: Int, geometry: Geometry, page: Dims = PAGE): Long? = choice.wallUs(size)?.let { it * tilesFor(page, size, geometry) / 1000 }

    /**
     * [g] at the margin [choice]'s pages of [size] ran at ([TileChoice.margin]): the geometry
     * for a size not checked at this open, whose pages may have run wider; [g] when none says.
     */
    fun atMargin(choice: TileChoice, size: Int, g: Geometry): Geometry = choice.margin(size)?.let { g.copy(context = it) } ?: g

    /**
     * The size a page of a session runs in, of the sizes [available] to it (checked at its
     * open, each at [geometry] of it): the size chosen; while exploring, the next to explore,
     * else the best explored so far ([commit]); [fallback] when none of them is available.
     */
    fun sizeToRun(choice: TileChoice, geometry: (Int) -> Geometry, available: Collection<Int>, fallback: Int): Int = when {
        choice.size > 0 -> choice.size.takeIf { it in available }
        choice.exploring -> choice.next(available).takeIf { it > 0 } ?: commit(choice, geometry, available).takeIf { it > 0 }
        else -> null
    } ?: fallback

    /** [sizeToRun] with every size at [geometry]. */
    fun sizeToRun(choice: TileChoice, geometry: Geometry, available: Collection<Int>, fallback: Int): Int = sizeToRun(choice, { geometry }, available, fallback)

    /**
     * [choice] after a counted [page] in [size] tiles, each size's tiles at [geometry] of it,
     * in a session that may run [available] sizes:
     * - exploring: the page joins [size]'s pages when it is the size explored next; a first
     *   counted page whose tiles ran past [SCREEN_MS] drops it; once every size of
     *   [TileChoice.order] is explored or dropped, the size is chosen ([done]), also on any
     *   counted page when the last size left to explore was taken out ([TileChoice.below]);
     * - chosen: a page in it joins its pages until it has those that explored it and [BASE_PAGES]
     *   (such a page counts a miss only past [TILE_MS], when [TileChoice.bounded]); after them,
     *   a page that [drifted] counts a miss. A page that does not clears them; at [SLOW_PAGES]
     *   the next open explores again ([TileChoice.redo]), [MAX_TIMINGS] times at most.
     */
    fun heard(choice: TileChoice, size: Int, page: PagePace, geometry: (Int) -> Geometry, available: Collection<Int>): TileChoice {
        if (choice.size > 0) {
            if (choice.redo || size != choice.size) return choice
            val have = choice.pages[size].orEmpty()
            val joins = have.size < choice.needs(size) + BASE_PAGES
            val c = if (joins) choice.copy(pages = choice.pages + (size to have + page)) else choice
            val slow = if (joins) c.bounded && page.pace > TILE_MS else drifted(c, page.pace)
            if (!slow) return c.copy(misses = 0)
            if (c.misses + 1 < SLOW_PAGES) return c.copy(misses = c.misses + 1)
            return c.copy(misses = 0, redo = c.timings < MAX_TIMINGS)
        }
        if (!choice.exploring) return choice
        if (choice.next(choice.order) == 0 || size != choice.next(available)) return done(choice, geometry)
        val first = choice.pages[size].isNullOrEmpty()
        val c = choice.copy(
            pages = choice.pages + (size to choice.pages[size].orEmpty() + page),
            dropped = if (first && page.pace > SCREEN_MS) choice.dropped + size else choice.dropped,
            stopped = choice.stopped - size
        )
        return done(c, geometry)
    }

    /**
     * [choice] after a page in [size] tiles that stopped before its last tile, for [why], each
     * size's tiles at [geometry] of it, in a session that may run [available] sizes. Only a
     * page that ran out of its time ([Fallback.TIMEOUT]) says the size itself is stuck: one
     * paused by heat or battery saver, or whose model failed, leaves [choice] as it is (a
     * canceled page is never heard). While [size] is the size explored next, a timeout counts
     * toward [size]'s [TileChoice.stopped]; at [STOPPED_PAGES] in a row, with none of its pages
     * counted between, the size is dropped ([done]), so an exploration never waits on a size
     * whose pages never end.
     */
    fun stopped(choice: TileChoice, size: Int, why: Fallback?, geometry: (Int) -> Geometry, available: Collection<Int>): TileChoice {
        if (why != Fallback.TIMEOUT || !choice.exploring || size != choice.next(available)) return choice
        val n = (choice.stopped[size] ?: 0) + 1
        val c = choice.copy(stopped = choice.stopped + (size to n))
        return if (n < STOPPED_PAGES) c else done(c.copy(dropped = c.dropped + size), geometry)
    }

    /**
     * [c] once it explores and every size of its order is explored or dropped: a size chosen
     * ([commit]); but when every one was dropped for running out of time
     * ([TileChoice.stalled]), nothing was learned of the sizes, so none is chosen: the
     * exploration is let go of ([TileChoice.again]) without counting toward [MAX_TIMINGS], and
     * the next open explores afresh. Else [c].
     */
    fun done(c: TileChoice, geometry: (Int) -> Geometry): TileChoice = when {
        !c.exploring || c.next(c.order) != 0 -> c
        c.order.all { c.stalled(it) } -> c.again().copy(timings = max(0, c.timings - 1))
        else -> c.copy(size = commit(c, geometry), waited = 0)
    }

    /** [heard] with every size at [geometry]. */
    fun heard(choice: TileChoice, size: Int, page: PagePace, geometry: Geometry, available: Collection<Int>): TileChoice =
        heard(choice, size, page, { geometry }, available)

    /**
     * [choice] after an open that could hold only [held] of the sizes to explore, each size's
     * tiles at [geometry] of it: with a size still to explore not among them, the open counts
     * ([TileChoice.waited]); at the [WAIT_OPENS]th, such sizes leave the exploration, their
     * counted pages and stop counts with them. Their pages are not used: such a size has fewer
     * than it [TileChoice.needs] (one, or two that disagree: the case a third page settles,
     * whose mean misleads), and a size an open often cannot hold would often not run once
     * chosen ([sizeToRun] then runs the fallback). Once
     * every size left is explored or dropped (also when the last one to explore was taken out
     * earlier: [TileChoice.below], a failed check), one is chosen ([done]).
     */
    fun waited(choice: TileChoice, held: Collection<Int>, geometry: (Int) -> Geometry): TileChoice {
        if (!choice.exploring) return choice
        val waiting = choice.order.filter { !choice.explored(it) && it !in held }.toSet()
        if (waiting.isEmpty()) return done(choice, geometry)
        if (choice.waited + 1 < WAIT_OPENS) return choice.copy(waited = choice.waited + 1)
        return done(choice.copy(order = choice.order - waiting, pages = choice.pages - waiting, stopped = choice.stopped - waiting, waited = 0), geometry)
    }

    /**
     * Whether a page whose tiles ran at [pace] ms drifted from [choice]'s chosen size: past
     * [TILE_MS] when the size was explored within it ([TileChoice.bounded]), or past [DRIFT]
     * slower than its pace in pages. False for a size no page measured.
     */
    fun drifted(choice: TileChoice, pace: Long): Boolean {
        val was = choice.pace(choice.size) ?: return false
        return choice.bounded && pace > TILE_MS || pace > was * (1 + DRIFT)
    }

    /** Each size of [timings] that ran, and its tile time ([Timing.ms]), as the screen saw it. */
    fun tileMs(timings: List<Timing>): Map<Int, Long> = timings.filter { !it.failed && it.medians.isNotEmpty() }.associate { it.size to it.ms }

    /**
     * A page's run ([stats]) as a counted page: its [pace], its time per tile past the first with
     * all between them, and the [margin] its tiles ran at; null without a pace.
     */
    fun pagePace(stats: RunStats, margin: Int? = null): PagePace? =
        pace(stats)?.let { PagePace(it, max(0L, stats.totalMs - stats.tileMs[0]) * 1000 / (stats.tiles - 1), margin) }

    /** A page's tiles past the first ([stats]), at least [PACED_TILES], at their median; null with fewer. */
    fun pace(stats: RunStats): Long? {
        val later = stats.tileMs.take(stats.tiles).drop(1).sorted()
        return if (later.size < PACED_TILES) null else later[later.size / 2]
    }
}
