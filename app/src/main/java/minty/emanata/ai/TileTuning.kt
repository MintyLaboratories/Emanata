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
 * files, as [keyOf] makes it). [pacing]: how each size is timed ([TileTiming.time]).
 */
internal class TileTuning(
    val candidates: List<Int>,
    val choices: TileChoices,
    val key: String,
    val pacing: TileTiming.Pacing = TileTiming.Pacing()
) {
    /** Whether the model failed its GPU checks in fp16 on GPU [gpu] at an earlier open ([fp16Failed]), so opens take fp32 at once. */
    fun fp16Fails(gpu: String): Boolean = choices.marked(fp16Key(gpu))

    /** Remembers that the model failed its GPU checks in fp16 on GPU [gpu]. */
    fun fp16Failed(gpu: String) = choices.mark(fp16Key(gpu))

    private fun fp16Key(gpu: String) = "$gpu|fp16 fails|$key"

    companion object {
        /**
         * How sizes are timed and ranked and fp16 is judged, with the ncnn that runs them; a new
         * version (bumped with ncnn or a new timing rule) learns afresh: every model's sizes are
         * timed again at its next open, and fp16 is checked again. 2: sizes timed under steady
         * load until two windows agree, ranked by a page's time. 3: a looser timed bound and
         * sizes tried on pages. 4: the timing only screens; pages choose ([TileTiming]).
         */
        const val VERSION = 4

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
 * ([PagePace]), [dropped] those whose first counted page ran too slow, and [waited] the opens
 * at which a size still to explore could not be held ([TileTiming.waited]);
 * once one is chosen they stay as measured, [misses] counts its pages in a row that drifted
 * ([TileTiming.drifted]), [struck] is the session that saw [TileTiming.SLOW_PAGES] of them
 * (0: none), and [redo] is set once another session saw them too: the size runs on until the
 * next open explores afresh ([settled]).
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
    val struck: Long = 0,
    val redo: Boolean = false
) {
    /** True while pages explore [order]: no size chosen yet. */
    val exploring: Boolean
        get() = size == 0 && order.isNotEmpty()

    /** Whether pages are done with [s]: [TileTiming.EXPLORE_PAGES] counted, or [dropped]. */
    fun explored(s: Int): Boolean = s in dropped || (pages[s]?.size ?: 0) >= TileTiming.EXPLORE_PAGES

    /** The size of [order] pages explore next, of those [available] this open; 0 when none is left. */
    fun next(available: Collection<Int>): Int = order.firstOrNull { it in available && !explored(it) } ?: 0

    /** [s]'s tile pace in pages: the median of its counted pages' ([PagePace.pace]; of two, their mean); null before any. */
    fun pace(s: Int): Long? = median(pages[s]?.map { it.pace })

    /** [s]'s time per tile in pages, all between tiles included: the median of its counted pages' ([PagePace.wallUs]), in µs; null before any. */
    fun wallUs(s: Int): Long? = median(pages[s]?.map { it.wallUs })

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
            misses = if (lost) 0 else misses, struck = if (lost) 0 else struck, redo = redo && !lost
        )
    }

    /** Exploration ended and none begun: the sizes are screened afresh. */
    fun again(): TileChoice = copy(size = 0, order = emptyList(), pages = emptyMap(), dropped = emptySet(), misses = 0, waited = 0, struck = 0, redo = false)

    companion object {
        /** [size] when the sizes were screened and none passed its check. */
        const val NONE = -1
    }
}

/**
 * A counted page in one tile size: its tiles' [pace] (ms, the median of those past the first:
 * what a cancel or a page turn waits for), and its time per tile past the first with all it did
 * between tiles ([wallUs], µs: what a page takes).
 */
internal data class PagePace(val pace: Long, val wallUs: Long)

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
            .groupBy({ it[0].toInt() }, { p -> p[1].toLong().let { PagePace(it, p.getOrNull(2)?.toLong() ?: (it * 1000)) } })
        val dropped = values("drop").map { it.toInt() }.toSet()
        val misses = values("misses").map { it.toInt() }.firstOrNull() ?: 0
        val waited = values("waited").map { it.toInt() }.firstOrNull() ?: 0
        val struck = values("struck").map { it.toLong() }.firstOrNull() ?: 0L
        val redo = values("redo").firstOrNull() == "1"
        TileChoice(v[0], v[1], v[2], v[3], ms, order, pages, dropped, misses, waited, struck, redo)
            .takeIf {
                v.size == 4 && it.size >= TileChoice.NONE && it.ceiling > 0 && it.trying >= 0 && it.timings >= 0 && it.misses >= 0 && it.waited >= 0 &&
                    pages.values.flatten().all { p -> p.pace >= 0 && p.wallUs >= 0 }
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
                choice.pages.entries.sortedBy { it.key }.joinToString("") { (size, ms) -> ms.joinToString("") { " page=$size:${it.pace}:${it.wallUs}" } } +
                choice.dropped.sorted().joinToString("") { " drop=$it" } + (if (choice.misses > 0) " misses=${choice.misses}" else "") +
                (if (choice.waited > 0) " waited=${choice.waited}" else "") + (if (choice.struck != 0L) " struck=${choice.struck}" else "") +
                (if (choice.redo) " redo=1" else "")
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
 *   the memory budget and the GPU's buffers, and its timed tiles take at most [SPIKE] times
 *   [TILE_MS] ([screen]); then it must pass its check. The bound is loose on purpose: the GPU's
 *   clock governor gives a timing burst a different clock than real pages, in both directions
 *   (timed tiles ran up to about 2 times slower than page tiles), so a timing does not rank.
 * - Explore: pages run in each screened size in turn ([TileChoice.order]: the size the cap would
 *   give first, then the others smallest first). After a switch of size the first paced page is
 *   not counted (the clock ramps), then [EXPLORE_PAGES] are ([explore]); a size whose first
 *   counted page runs past [SPIKE] times [TILE_MS] is dropped at once. A page counts when it ran
 *   all its tiles and has a [pace]. A size an open cannot hold (short of memory) waits for a
 *   later one, [WAIT_OPENS] opens at most ([waited]).
 * - Commit: once every size is explored, dropped or given up waiting: of those explored whose
 *   tile pace is within [TILE_MS] (where a run stops for a cancel, a page turn or the reader's
 *   frames), the one that takes a [PAGE] through soonest at its pages' time per tile, all
 *   between tiles included ([commit]; within [TIE], the smaller); with none within it, the
 *   smallest screened.
 * - Drift: a chosen size whose pages run past [TILE_MS] (when it was within it), or more than
 *   [DRIFT] slower than when chosen, for [SLOW_PAGES] pages in a row ([drifted]) in one session,
 *   and again in a later session before any of its pages that did not, starts a new
 *   exploration at the next open (a run of slow pages that one session's heat explains does
 *   not), at most [MAX_TIMINGS] explorations in all under a key ([TileTuning.keyOf]: another
 *   OS build or [TileTuning.VERSION] explores afresh).
 *
 * A timing runs each size as a page loads the GPU: its tiles back to back, untimed until the
 * GPU's clock has followed the load ([Pacing.settleMs]), then in windows until two in a row
 * agree ([agree]), its time the slower of those two.
 */
internal object TileTiming {
    /**
     * The longest a tile may take, in ms, as for shader chains ([ShaderSessions.TILE_MS]): the
     * wait before a cancel or a page turn takes effect. Held to pages' tiles.
     */
    const val TILE_MS = 150L

    /**
     * Counted pages per size while exploring. Two: in two bench sessions of 10 pages per model
     * at a fixed size, the median of two pages was within 6 % of the median of all pages in
     * 15 of 18 series, and the three it missed were runs of several pages at another GPU
     * clock, which three pages did not catch either (median of three: 14 to 32 % off there).
     */
    const val EXPLORE_PAGES = 2

    /** Share slower than its pace when chosen that a chosen size's page may run before it counts toward [SLOW_PAGES]. */
    const val DRIFT = 0.25

    /**
     * The page sizes are compared by: the catalog's page ([CatalogModel.pageMs]). A choice is
     * kept per model for every book, so no one book's page sizes pick it.
     */
    val PAGE = Dims(1000, 1500)

    /** Page times within this share of the least count as equal: the smaller size wins, with the shorter stop and less memory. */
    const val TIE = 0.05

    /** Two windows' tile times agree within this share of the lesser, or within [AGREE_MS]. */
    const val AGREE = 0.15

    /** Two windows' tile times this close agree whatever their share: the clock counts whole ms. */
    const val AGREE_MS = 2L

    /** The most runs a size's settling, or one window, takes, whatever the clock says. */
    const val MAX_BURST = 64

    /**
     * A size whose tile would take more than this many times [TILE_MS] at the least time per
     * pixel of the sizes below is not timed: twice the screen's bound, as larger tiles often
     * run cheaper per pixel on a GPU (ArtCNN C4F32: 512 px tiles timed 127-145 ms, 384 px 150-169).
     */
    const val SKIP_PAST = 4.0

    /** Times past [TILE_MS] a size's timed tiles may take, and pages' tiles while exploring. */
    const val SPIKE = 2

    /** The most explorations of a model's sizes on a device. */
    const val MAX_TIMINGS = 3

    /** Times a size settles again when the reader's hold began during one of its runs, before its runs go on after the wait. */
    const val HELD_RETRIES = 3

    /** Tiles of a page, past its first (the GPU's warm-up), whose median is its [pace], at least. */
    const val PACED_TILES = 3

    /** Pages in a row that drift ([drifted]), in each of two sessions, before a chosen size is explored again. */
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

    private fun median(ms: List<Long>): Long = ms.sorted()[ms.size / 2]

    /**
     * [model]'s tiles of each of [sizes] at [geometry], on noise, read back whole as a page's
     * tiles are, smallest first, each as [pacing] says (its first run, untimed, sets up the
     * GPU's work for that shape), its buffers freed before another size runs (as after a page).
     * Stops at a size that fails, whose tiles take past [SPIKE] times [TILE_MS], or that would
     * take past [SKIP_PAST] times [TILE_MS] at the least time per pixel of the sizes below.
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
                        if (agree(a, b) || minOf(a, b) > TILE_MS * SPIKE) break
                    }
                }
                return done
            }
        }
        try {
            for (size in asc) {
                // The least time per pixel so far, at this size: an estimate, to spare timing a size far past the bound.
                val pace = timed.minOfOrNull { it.ms.toDouble() / it.size / it.size }
                if (pace != null && pace * size * size > TILE_MS * SKIP_PAST) break
                trying(size)
                val w = windows(size)
                if (w == null) {
                    failed = size
                    break
                }
                val t = Timing(size, w, peakBytes = peaks[size] ?: 0L)
                timed += t
                if (t.ms > TILE_MS * SPIKE) break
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
     * tile read took at most [SPIKE] times [TILE_MS], they held no more working memory than
     * [budgetBytes], and they fit the margins. The timing does not rank them.
     */
    fun screen(timings: List<Timing>, geometry: Geometry, budgetBytes: Long = Long.MAX_VALUE): List<Int> =
        timings.filter {
            !it.failed && it.medians.isNotEmpty() && it.ms <= TILE_MS * SPIKE && it.peakBytes <= budgetBytes && TilePlan.fits(it.size, geometry)
        }.map { it.size }.sorted()

    /** [sizes] in the order pages explore them: [first] (the size the cap gives) when among them, then the others smallest first. */
    fun order(sizes: List<Int>, first: Int): List<Int> = (sizes.filter { it == first } + sizes.sorted()).distinct()

    /**
     * The size [choice]'s pages choose, each size's tiles at [geometry] of it, of its
     * [TileChoice.order] ([among] them only, when given): of those explored and not dropped
     * whose tile pace is within [TILE_MS], the one that takes a [page] through soonest at its
     * time per tile in pages ([TileChoice.wallUs], times the tiles the page takes; of times
     * within [TIE] of the least, the smallest); with none, the smallest; 0 when there are no sizes.
     */
    fun commit(choice: TileChoice, geometry: (Int) -> Geometry, among: Collection<Int>? = null, page: Dims = PAGE): Int {
        val sizes = choice.order.filter { among == null || it in among }
        val cost = sizes.filter { it !in choice.dropped && (choice.pages[it]?.size ?: 0) >= EXPLORE_PAGES && choice.pace(it)!! <= TILE_MS }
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
     * in [session] (an id of the session hearing it, not 0), which may run [available] sizes:
     * - exploring: the page joins [size]'s pages when it is the size explored next; a first
     *   counted page whose tiles ran past [SPIKE] times [TILE_MS] drops it; once every size of
     *   [TileChoice.order] is explored or dropped, the size is chosen ([done]), also on any
     *   counted page when the last size left to explore was taken out ([TileChoice.below]);
     * - chosen: a page in it that [drifted] counts a miss (a page that did not clears them, and
     *   another session's strike); at [SLOW_PAGES] the session strikes ([TileChoice.struck]),
     *   and when another session struck before, the next open explores again ([TileChoice.redo]),
     *   [MAX_TIMINGS] times at most.
     */
    fun heard(choice: TileChoice, size: Int, page: PagePace, geometry: (Int) -> Geometry, available: Collection<Int>, session: Long): TileChoice {
        if (choice.size > 0) {
            if (choice.redo || size != choice.size) return choice
            if (!drifted(choice, page.pace)) return choice.copy(misses = 0, struck = if (choice.struck == session) session else 0)
            if (choice.misses + 1 < SLOW_PAGES) return choice.copy(misses = choice.misses + 1)
            return when {
                choice.struck == 0L || choice.struck == session -> choice.copy(misses = 0, struck = session)
                choice.timings < MAX_TIMINGS -> choice.copy(misses = 0, struck = 0, redo = true)
                else -> choice.copy(misses = 0, struck = 0)
            }
        }
        if (!choice.exploring) return choice
        if (choice.next(choice.order) == 0 || size != choice.next(available)) return done(choice, geometry)
        val first = choice.pages[size].isNullOrEmpty()
        val c = choice.copy(
            pages = choice.pages + (size to choice.pages[size].orEmpty() + page),
            dropped = if (first && page.pace > TILE_MS * SPIKE) choice.dropped + size else choice.dropped
        )
        return done(c, geometry)
    }

    /** [c] with a size chosen ([commit]) when it explores and every size of its order is explored or dropped; else [c]. */
    fun done(c: TileChoice, geometry: (Int) -> Geometry): TileChoice =
        if (c.exploring && c.next(c.order) == 0) c.copy(size = commit(c, geometry), waited = 0) else c

    /** [heard] with every size at [geometry]. */
    fun heard(choice: TileChoice, size: Int, page: PagePace, geometry: Geometry, available: Collection<Int>, session: Long = 1): TileChoice =
        heard(choice, size, page, { geometry }, available, session)

    /**
     * [choice] after an open that could hold only [held] of the sizes to explore, each size's
     * tiles at [geometry] of it: with a size still to explore not among them, the open counts
     * ([TileChoice.waited]); at the [WAIT_OPENS]th, such sizes leave the exploration. Once
     * every size left is explored or dropped (also when the last one to explore was taken out
     * earlier: [TileChoice.below], a failed check), one is chosen ([done]).
     */
    fun waited(choice: TileChoice, held: Collection<Int>, geometry: (Int) -> Geometry): TileChoice {
        if (!choice.exploring) return choice
        val waiting = choice.order.filter { !choice.explored(it) && it !in held }.toSet()
        if (waiting.isEmpty()) return done(choice, geometry)
        if (choice.waited + 1 < WAIT_OPENS) return choice.copy(waited = choice.waited + 1)
        return done(choice.copy(order = choice.order - waiting, pages = choice.pages - waiting, waited = 0), geometry)
    }

    /**
     * Whether a page whose tiles ran at [pace] ms drifted from [choice]'s chosen size: past
     * [TILE_MS] when its pace in pages was within it, or past [DRIFT] slower than that pace.
     * False for a size no page measured.
     */
    fun drifted(choice: TileChoice, pace: Long): Boolean {
        val was = choice.pace(choice.size) ?: return false
        return was <= TILE_MS && pace > TILE_MS || pace > was * (1 + DRIFT)
    }

    /** Each size of [timings] that ran, and its tile time ([Timing.ms]), as the screen saw it. */
    fun tileMs(timings: List<Timing>): Map<Int, Long> = timings.filter { !it.failed && it.medians.isNotEmpty() }.associate { it.size to it.ms }

    /** A page's run ([stats]) as a counted page: its [pace], and its time per tile past the first with all between them; null without a pace. */
    fun pagePace(stats: RunStats): PagePace? = pace(stats)?.let { PagePace(it, max(0L, stats.totalMs - stats.tileMs[0]) * 1000 / (stats.tiles - 1)) }

    /** A page's tiles past the first ([stats]), at least [PACED_TILES], at their median; null with fewer. */
    fun pace(stats: RunStats): Long? {
        val later = stats.tileMs.take(stats.tiles).drop(1).sorted()
        return if (later.size < PACED_TILES) null else later[later.size / 2]
    }
}
