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
         * load until two windows agree, ranked by a page's time. 3: the timed bound
         * ([TileTiming.TIMED_MS]) and sizes tried on pages ([TileChoice.trial]).
         */
        const val VERSION = 3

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
 * (0: none yet, so the next open times the candidates; [NONE]: timed, and no size passed its
 * check, so opens check the usual sizes untimed), the largest size that may run
 * ([ceiling]: a larger one failed to run, or the app ended while running it), and the size
 * being tried ([trying], 0: none), written before a size not yet known to run is tried and
 * cleared after, so a size that ends the app (out of memory) is not tried again; [timings]:
 * the times the sizes were timed; [tileMs]: each size that ran when they were last timed, and
 * its tiles' time as the stop bound saw it ([TileTiming.tileMs]); [trial]: a larger size, left
 * out for its timed tiles' time, that the next open runs pages in to see whether they end its
 * tiles in time ([TileTiming.trial]; 0: none), with [misses] of its pages so far that did not
 * ([TileTiming.TRIAL_PAGES] give it up), in [opens] so far; [tried]: sizes given up that way,
 * or as a choice [proving] itself, never taken or tried again under this key; [paces]: each
 * size's tile time in the latest page run in it ([TileTiming.pace]), kept across timings.
 */
internal data class TileChoice(
    val size: Int = 0,
    val ceiling: Int = Int.MAX_VALUE,
    val trying: Int = 0,
    val timings: Int = 0,
    val tileMs: Map<Int, Long> = emptyMap(),
    val trial: Int = 0,
    val misses: Int = 0,
    val tried: Set<Int> = emptySet(),
    val paces: Map<Int, Long> = emptyMap(),
    val opens: Int = 0
) {
    /**
     * True when [size] was taken with tiles timed past [TileTiming.TILE_MS] (within
     * [TileTiming.TIMED_MS]) and no page has ended them within it yet: its pages judge it as a
     * trial's are ([TileTiming.pickPasses], [pickMissed]). Not while a size is on [trial].
     */
    val proving: Boolean
        get() = size > 0 && trial == 0 && (tileMs[size] ?: 0L).let { it > TileTiming.TILE_MS && it != Long.MAX_VALUE }

    /** As an open finds it: a size left [trying] ended the app, so the ceiling falls below it and a choice at or past it is dropped. */
    fun settled(): TileChoice = if (trying <= 0) this else below(trying)

    /** After [failed] did not run: the ceiling below it, a choice or a trial at or past it dropped. */
    fun below(failed: Int): TileChoice {
        val past = trial >= failed
        val drop = size >= failed
        return copy(
            size = if (drop) 0 else size, ceiling = minOf(ceiling, failed - 1), trying = 0,
            trial = if (past) 0 else trial, misses = if (past || drop && trial == 0) 0 else misses, opens = if (past) 0 else opens
        )
    }

    /** After [trial]'s pages did not end its tiles in time, or its check failed: not tried again under this key. */
    fun trialFailed(): TileChoice = if (trial <= 0) this else copy(trial = 0, misses = 0, opens = 0, tried = tried + trial)

    /** After a page on [trial] did not end its tiles in time and sooner: a miss, or given up at the [TileTiming.TRIAL_PAGES]th. */
    fun trialMissed(): TileChoice = if (trial <= 0) this else if (misses + 1 >= TileTiming.TRIAL_PAGES) trialFailed() else copy(misses = misses + 1)

    /**
     * After a page in [size], while [proving], did not end its tiles within [TileTiming.TILE_MS]:
     * a miss, or at the [TileTiming.TRIAL_PAGES]th the size given up for good and [fallback]
     * taken in its place (0: the sizes are timed again).
     */
    fun pickMissed(fallback: Int): TileChoice =
        if (!proving) this else if (misses + 1 >= TileTiming.TRIAL_PAGES) copy(size = fallback, misses = 0, tried = tried + size) else copy(misses = misses + 1)

    companion object {
        /** [size] when the sizes were timed and none passed its check. */
        const val NONE = -1
    }
}

/**
 * [TileChoice]s and [mark]s by key, one small file each under [dir]: kept across runs, never backed up
 * (another device learns its own), written whole so a file is never half written.
 */
internal class TileChoices(private val dir: File) {
    /** The choice kept under [key]; none learned yet when missing or unreadable. */
    @Synchronized
    fun get(key: String): TileChoice = runCatching {
        val parts = fileOf(key).readText().trim().split(' ')
        val v = parts.take(4).map { it.toInt() }
        val (named, timed) = parts.drop(4).partition { '=' in it }
        val ms = timed.associate { it.substringBefore(':').toInt() to it.substringAfter(':').toLong() }
        val trial = named.filter { it.startsWith("trial=") }.map { it.substringAfter('=').toInt() }.firstOrNull() ?: 0
        val misses = named.filter { it.startsWith("misses=") }.map { it.substringAfter('=').toInt() }.firstOrNull() ?: 0
        val tried = named.filter { it.startsWith("tried=") }.map { it.substringAfter('=').toInt() }.toSet()
        val paces = named.filter { it.startsWith("pace=") }.map { it.substringAfter('=') }
            .associate { it.substringBefore(':').toInt() to it.substringAfter(':').toLong() }
        val opens = named.filter { it.startsWith("opens=") }.map { it.substringAfter('=').toInt() }.firstOrNull() ?: 0
        TileChoice(v[0], v[1], v[2], v[3], ms, trial, misses, tried, paces, opens)
            .takeIf { v.size == 4 && it.size >= TileChoice.NONE && it.ceiling > 0 && it.trying >= 0 && it.timings >= 0 && it.trial >= 0 && it.misses >= 0 && it.opens >= 0 }
    }.getOrNull() ?: TileChoice()

    /** Keeps [choice] under [key]; a failed write is logged and forgotten. */
    @Synchronized
    fun put(key: String, choice: TileChoice) {
        val file = fileOf(key)
        runCatching {
            dir.mkdirs()
            val tmp = File(dir, file.name + ".tmp")
            val ms = choice.tileMs.entries.joinToString("") { (size, ms) -> " $size:$ms" } +
                (if (choice.trial > 0) " trial=${choice.trial}" else "") + (if (choice.misses > 0) " misses=${choice.misses}" else "") +
                (if (choice.opens > 0) " opens=${choice.opens}" else "") + choice.tried.sorted().joinToString("") { " tried=$it" } +
                choice.paces.entries.sortedBy { it.key }.joinToString("") { (size, ms) -> " pace=$size:$ms" }
            tmp.writeText(String.format(Locale.ROOT, "%d %d %d %d%s\n", choice.size, choice.ceiling, choice.trying, choice.timings, ms))
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }.onFailure { Log.w(TAG, "cannot keep tile choice: ${it.message}") }
    }

    /** Whether [key] was [mark]ed. */
    @Synchronized
    fun marked(key: String): Boolean = fileOf(key).isFile

    /** Marks [key] (a fact without a choice); a failed write is logged and forgotten. */
    @Synchronized
    fun mark(key: String) {
        runCatching {
            dir.mkdirs()
            fileOf(key).writeText("1\n")
        }.onFailure { Log.w(TAG, "cannot keep mark: ${it.message}") }
    }

    private fun fileOf(key: String): File {
        val hash = MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).joinToString("") { "%02x".format(it) }
        return File(dir, hash.take(32))
    }

    companion object {
        private const val TAG = "AiTiles"

        /** Where [context] keeps them. */
        fun dirIn(context: Context): File = File(context.noBackupFilesDir, "tile-choices")
    }
}

/** A [TileChoice] in [choices] under [key], read once and settled ([TileChoice.settled]) as an open starts. */
internal class TileSlot(private val choices: TileChoices, private val key: String) {
    @Volatile
    var choice: TileChoice = choices.get(key).let { c -> c.settled().also { if (it != c) choices.put(key, it) } }
        private set

    /** Keeps [c], with the sizes another session of the model gave up ([TileChoice.tried]) since this one read the choice. */
    fun save(c: TileChoice) {
        if (c == choice) return
        val kept = c.copy(tried = c.tried + choices.get(key).tried)
        choice = kept
        choices.put(key, kept)
    }

    /** Marks [size] as being tried (0: none), before a run that may end the app. */
    fun trying(size: Int) = save(choice.copy(trying = size))

    /** Remembers that [size] did not run: smaller tiles from now on. */
    fun failed(size: Int) = save(choice.below(size))

    /** Drops the choice and any trial, so the next open times the sizes again. */
    fun retime() = save(choice.copy(size = 0, trial = 0, misses = 0, opens = 0))
}

/**
 * Times a model's tile sizes on this device ([time]) and ranks them ([rank]): first the size
 * whose tiles take a page ([PAGE]) through soonest, among those whose timed tiles end within
 * [TIMED_MS] (none past [SPIKE] times [TILE_MS]: tiles are where a run stops for a cancel, a
 * page turn or the reader's frames) and hold no more working memory than the budget.
 *
 * Each size is timed as a page loads the GPU: its tiles back to back, untimed until the GPU's
 * clock has followed the load ([Pacing.settleMs]; it settles lower for small tiles than for
 * large ones), then in windows until two in a row agree ([agree]), its time the slower of
 * those two. So a size counts only once its timing has settled, and one fast window does not
 * win. The clock a timing settles at can still differ from the one pages get at that size: the
 * GPU's governor does not always ramp alike. So a timed tile may take up to [TIMED_MS], and a
 * larger size left out for its timed tiles' time, but within [SPIKE] times [TILE_MS], is tried
 * on pages once ([trial]): the next open runs them in it, and it becomes the choice when a
 * page's own tiles end within [TILE_MS] and take the page through sooner ([trialPasses]); after
 * [TRIAL_PAGES] paced pages that do not, it is given up for good under this key
 * ([TileChoice.tried]); one still undecided after [TRIAL_OPENS] opens is dropped. Pages hold a
 * choice timed past [TILE_MS] to it the same way ([TileChoice.proving]): kept once a page ends
 * its tiles within it ([pickPasses]), given up for good after [TRIAL_PAGES] that do not, for the
 * best smaller size pages or timing put within it ([fallback]). Sizes given up are not ranked or
 * tried again. Tile times are whole ms: for tiles of 15 to 20 ms, a page's time ([pageMs]) can
 * be off by more than [TIE], so a near tie can turn on rounding.
 *
 * What is kept ([TileChoice]) is timed again under a new key ([TileTuning.keyOf]: another OS
 * build or [TileTuning.VERSION]), and, at most [MAX_TIMINGS] times in all, once pages show the
 * next larger size not given up, left out for its tiles' time, would now end them in time
 * ([roomGrew]: it was timed while the device was slow; not while a size is on trial or a choice
 * [TileChoice.proving], whose pages answer first), or once its own tiles run past the stop bound
 * for [SLOW_PAGES] pages in a row ([tooSlow]: the device runs slower now).
 */
internal object TileTiming {
    /**
     * The longest a tile may take, in ms, as for shader chains ([ShaderSessions.TILE_MS]): the
     * wait before a cancel or a page turn takes effect.
     */
    const val TILE_MS = 150L

    /**
     * The longest a size's timed tile may take, in ms, for the size to be chosen: past [TILE_MS],
     * since a timing can settle at a lower GPU clock than pages get.
     */
    const val TIMED_MS = 200L

    /** Pages with a [pace] that do not pass [trialPasses] before a size on [trial] is given up (counted across opens). */
    const val TRIAL_PAGES = 3

    /** Opens a size on [trial] may run its pages in without a verdict before it is dropped (not given up: pages never judged it). */
    const val TRIAL_OPENS = 5

    /**
     * The page sizes are ranked by: the catalog's page ([CatalogModel.pageMs]). A choice is kept
     * per model for every book, so no one book's page sizes pick it.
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

    /** A size whose tile would take more than this many times [TILE_MS] at the least time per pixel of the sizes below is not tried. */
    const val SKIP_PAST = 2.0

    /** Times past [TILE_MS] the slowest timed tile of a size may take. */
    const val SPIKE = 2

    /** The most times a model's sizes are timed on a device. */
    const val MAX_TIMINGS = 3

    /** Times a size settles again when the reader's hold began during one of its runs, before its runs go on after the wait. */
    const val HELD_RETRIES = 3

    /** Tiles of a page, past its first (the GPU's warm-up), whose pace [roomFor] reads at least. */
    const val PACED_TILES = 3

    /** Pages in a row whose tiles run past [SPIKE] times [TILE_MS] before a size past the default is timed again. */
    const val SLOW_PAGES = 3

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

    /** A [page]'s time in tiles of [timing]'s size at [geometry]: its tile time times the tiles the page takes. */
    fun pageMs(timing: Timing, geometry: Geometry, page: Dims = PAGE): Long = timing.ms * tilesFor(page, timing.size, geometry)

    /**
     * Sizes of [timings] to try at [geometry], best first: those that ran within [TIMED_MS] (a
     * tile's time; every tile it reads within [SPIKE] times [TILE_MS]) and [budgetBytes], not
     * given up on pages ([tried]), by a [page]'s time ([pageMs]); of page times within [TIE] of
     * the least, the smallest size first. Empty when none qualifies.
     */
    fun rank(timings: List<Timing>, geometry: Geometry, budgetBytes: Long = Long.MAX_VALUE, page: Dims = PAGE, tried: Set<Int> = emptySet()): List<Int> {
        val cost = timings.filter {
            !it.failed && it.medians.isNotEmpty() && it.ms <= TIMED_MS && it.worst <= TILE_MS * SPIKE && it.peakBytes <= budgetBytes &&
                it.size !in tried && TilePlan.fits(it.size, geometry)
        }.associate { it.size to pageMs(it, geometry, page) }
        if (cost.isEmpty()) return emptyList()
        val least = cost.values.min()
        val best = cost.filterValues { it <= least * (1 + TIE) }.keys.min()
        return listOf(best) + cost.entries.sortedBy { it.value }.map { it.key }.filter { it != best }
    }

    /**
     * The size of [timings] to try on pages once [chosen] runs, 0 for none: the smallest size
     * past [chosen] left out only for its timed tiles' time (past [TIMED_MS], up to [SPIKE]
     * times [TILE_MS]), within [budgetBytes], not in [tried], that would take a [page] through
     * sooner than [chosen]'s timed tiles if its own ended in just [TILE_MS].
     */
    fun trial(timings: List<Timing>, geometry: Geometry, budgetBytes: Long, chosen: Int, tried: Set<Int>, page: Dims = PAGE): Int {
        val now = timings.firstOrNull { it.size == chosen && !it.failed && it.medians.isNotEmpty() } ?: return 0
        val least = pageMs(now, geometry, page)
        return timings.filter {
            !it.failed && it.medians.isNotEmpty() && it.size > chosen && it.size !in tried && it.ms > TIMED_MS && it.ms <= TILE_MS * SPIKE &&
                it.peakBytes <= budgetBytes && TilePlan.fits(it.size, geometry) && TILE_MS * tilesFor(page, it.size, geometry) < least
        }.minOfOrNull { it.size } ?: 0
    }

    /**
     * Whether a page run in tiles of [choice]'s trial size ([stats]) shows the size is the one to
     * keep: its tiles end within [TILE_MS] at their [pace], and at that pace take a [page]
     * through sooner than the chosen size's tiles: at their pace in its latest page
     * ([TileChoice.paces]), else as timed. Null when the page says nothing (too few tiles).
     */
    fun trialPasses(choice: TileChoice, stats: RunStats, geometry: Geometry, page: Dims = PAGE): Boolean? {
        val pace = pace(stats) ?: return null
        val chosen = choice.paces[choice.size] ?: choice.tileMs[choice.size] ?: return false
        return pace <= TILE_MS && chosen != Long.MAX_VALUE &&
            pace * tilesFor(page, choice.trial, geometry) < chosen * tilesFor(page, choice.size, geometry)
    }

    /** Whether a page run in tiles of a choice [TileChoice.proving] itself ([stats]) ends them within [TILE_MS] at their [pace]; null with too few tiles. */
    fun pickPasses(stats: RunStats): Boolean? = pace(stats)?.let { it <= TILE_MS }

    /**
     * The size to take when [choice]'s pages give its size up ([TileChoice.pickMissed]): of the
     * smaller sizes not given up whose tiles end within [TILE_MS] at their pace in pages
     * ([TileChoice.paces]), else as timed, the one that takes a [page] through soonest at
     * [geometry] (of times within [TIE], the smallest); 0 when none does.
     */
    fun fallback(choice: TileChoice, geometry: Geometry, page: Dims = PAGE): Int {
        val cost = (choice.tileMs.keys + choice.paces.keys)
            .filter { it < choice.size && it !in choice.tried && TilePlan.fits(it, geometry) }
            .associateWith { choice.paces[it] ?: choice.tileMs.getValue(it) }
            .filterValues { it <= TILE_MS }
            .mapValues { (size, ms) -> ms * tilesFor(page, size, geometry) }
        if (cost.isEmpty()) return 0
        val least = cost.values.min()
        return cost.filterValues { it <= least * (1 + TIE) }.keys.min()
    }

    /** What the stop bound saw of each size of [timings] that ran: its tile time, or [Long.MAX_VALUE] when a tile took past [SPIKE] times [TILE_MS]. */
    fun tileMs(timings: List<Timing>): Map<Int, Long> =
        timings.filter { !it.failed && it.medians.isNotEmpty() }.associate { it.size to if (it.worst > TILE_MS * SPIKE) Long.MAX_VALUE else it.ms }

    /** A page's tiles past the first ([stats]), at least [PACED_TILES], at their median; null with fewer. */
    fun pace(stats: RunStats): Long? {
        val later = stats.tileMs.take(stats.tiles).drop(1).sorted()
        return if (later.size < PACED_TILES) null else later[later.size / 2]
    }

    /**
     * True when a page run in [size] tiles ([stats]) says tiles of [next] would end within
     * [TILE_MS]: its [pace] grown by the area (an estimate: per pixel, larger tiles may cost
     * more or less).
     */
    fun roomFor(stats: RunStats, size: Int, next: Int): Boolean =
        pace(stats)?.let { it * (next.toDouble() / size) * (next.toDouble() / size) <= TILE_MS } == true

    /**
     * True when pages in [size] tiles ([stats]) call for timing again: [choice] left [next] out
     * for its tiles' time (past [TIMED_MS], or not timed), and pages say it would now end them
     * in time ([roomFor]). A size that ended them in time and lost on cost or memory stays out.
     */
    fun roomGrew(choice: TileChoice, stats: RunStats, size: Int, next: Int): Boolean =
        (choice.tileMs[next] ?: Long.MAX_VALUE) > TIMED_MS && roomFor(stats, size, next)

    /** True when a page's tiles ([stats]) take past [SPIKE] times [TILE_MS] at their [pace]: a cancel waits too long. */
    fun tooSlow(stats: RunStats): Boolean = pace(stats)?.let { it > TILE_MS * SPIKE } == true
}
