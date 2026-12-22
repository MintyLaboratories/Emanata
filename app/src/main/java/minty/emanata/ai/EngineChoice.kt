package minty.emanata.ai

import android.graphics.Bitmap
import android.os.Process
import java.util.Locale
import java.util.concurrent.CancellationException

/** Where a model's tiles run. */
internal enum class Engine { GPU, CPU }

/**
 * One engine's time for a [TileTiming.PAGE] in [size] px tiles: its wall time ([pageMs]) and
 * the process's CPU time over it ([cpuMs]), both in ms.
 */
internal data class PageTime(val size: Int, val pageMs: Long, val cpuMs: Long)

/**
 * The engine a model runs on with this GPU setup ([engine]), as timing both chose it
 * ([EngineTiming.pick]): the [gpu]'s page time, the [cpu]'s (null when the CPU could not run a
 * tile; when [cut], the CPU's time when it was cut off, so a lower bound; once its trial pages
 * are in, their page time), how long the timing took ([tookMs]: what it added to the open), and
 * the CPU's trial [pages] in the reader ([PagePace.wallUs] each): a CPU picked by its timing
 * runs on trial ([onTrial]) until [EngineTiming.TRIAL_PAGES] of them decide ([EngineTiming.tried]).
 * [heldAt]: when a first trial held for the CPU (wall clock ms; 0: none held): the GPU runs
 * the model from its next open until a second trial, due [EngineTiming.TRIAL_GAP_MS] later
 * ([EngineTiming.secondTrialDue]), holds too and keeps the CPU.
 */
internal data class EngineChoice(
    val engine: Engine, val gpu: PageTime, val cpu: PageTime?, val cut: Boolean, val tookMs: Long, val pages: List<Long> = emptyList(),
    val heldAt: Long = 0
) {
    /** True while the CPU runs on trial: picked by its timing, its pages not yet in. */
    val onTrial: Boolean get() = engine == Engine.CPU && pages.size < EngineTiming.TRIAL_PAGES

    /** True for the GPU kept with no page time, its timing against the CPU having failed ([untimed]). */
    val failed: Boolean get() = engine == Engine.GPU && gpu.pageMs == 0L && cpu == null && !cut

    /** As [TileChoices.putText] keeps it: one line. */
    fun text(): String = String.format(
        Locale.ROOT, "%s %d %d %d %d %d %d %d %d %s %d", engine.name.lowercase(Locale.ROOT), gpu.size, gpu.pageMs, gpu.cpuMs,
        cpu?.size ?: 0, cpu?.pageMs ?: -1, cpu?.cpuMs ?: -1, if (cut) 1 else 0, tookMs, pages.joinToString(",").ifEmpty { "-" }, heldAt
    )

    override fun toString(): String = if (failed) "GPU: its timing against the CPU failed (${gpu.size} px, in $tookMs ms)" else
        "${engine.name}${if (onTrial) " on trial" else ""}: GPU ${gpu.pageMs} ms a page (${gpu.size} px, CPU time ${gpu.cpuMs} ms), " +
            (cpu?.let { "CPU ${if (cut) "past " else ""}${it.pageMs} ms (${it.size} px, CPU time ${it.cpuMs} ms)" } ?: "CPU no tile") +
            ", timed in $tookMs ms" + (if (pages.isEmpty()) "" else ", ${pages.size} CPU pages at ${pages.joinToString("/")} µs a tile") +
            if (heldAt > 0) ", a trial held for the CPU at $heldAt" else ""

    companion object {
        /** The GPU in [size] px tiles kept after its timing against the CPU failed in [tookMs]: later opens skip the timing. */
        fun untimed(size: Int, tookMs: Long) = EngineChoice(Engine.GPU, PageTime(size, 0, 0), null, false, tookMs)

        /** [text] read back; null for anything else. */
        fun parse(text: String?): EngineChoice? = runCatching {
            val p = text!!.trim().split(' ')
            if (p.size != 11) return null
            val engine = Engine.valueOf(p[0].uppercase(Locale.ROOT))
            val n = p.subList(1, 9).map { it.toLong() }
            if (n[0] <= 0 || n[1] < 0 || n[2] < 0 || n[7] < 0 || n[6] !in 0L..1L) return null
            val cpu = if (n[3] > 0 && n[4] >= 0 && n[5] >= 0) PageTime(n[3].toInt(), n[4], n[5]) else null
            val pages = if (p[9] == "-") emptyList() else p[9].split(',').map { it.toLong().also { us -> require(us >= 0) } }
            val heldAt = p[10].toLong()
            EngineChoice(engine, PageTime(n[0].toInt(), n[1], n[2]), cpu, n[6] == 1L, n[7], pages, heldAt).takeIf {
                // A CPU kept has held two trials.
                heldAt >= 0 && (it.engine == Engine.GPU || it.onTrial || heldAt > 0)
            }
        }.getOrNull()
    }
}

/**
 * Chooses between the GPU and the CPU for a model on this device, once per model, GPU,
 * precision and OS build ([key]): empirical autotuning with the outcome kept (as FFTW's wisdom),
 * validation first (a GPU setup is timed only once it passed its checks, [Sessions]), and, as
 * the tile size's choice does, a timing that screens and pages that decide: a CPU its timing
 * picks runs the reader's next pages on trial, and those pages' time is what [pick] judges
 * ([tried]). The CPU must be [CPU_FASTER] times as fast to be chosen, in its timing (no trial
 * otherwise) and in two trials at least [trialGapMs] apart, the GPU running the opens between them; its
 * timing stops once it falls behind ([time]). [cpuClock]: the process's CPU time in ms;
 * [settleMs]: how long tiles run untimed first; [wallClock]: the time of day in ms, which a
 * trial that holds is kept at ([EngineChoice.heldAt]).
 */
internal class EngineTiming(
    val cpuClock: () -> Long = Process::getElapsedCpuTime,
    val settleMs: Long = SETTLE_MS,
    val wallClock: () -> Long = System::currentTimeMillis,
    val trialGapMs: Long = TRIAL_GAP_MS
) {
    /**
     * One engine's timing: its [page] time (null when a run [failed]; when [cut] off because it
     * fell behind, the page time it was cut off at), the tiles run ([ran], untimed ones
     * included) and how long it all took ([tookMs]).
     */
    class Run(val page: PageTime?, val ran: Int, val tookMs: Long, val failed: Boolean = false, val cut: Boolean = false)

    /** One run: its wall and CPU ms, and whether the reader held around it (a wait before it, or a hold begun during it). */
    private class Tile(val wall: Long, val cpu: Long, val held: Boolean)

    /**
     * [model]'s tiles of [size] at [geometry] on noise, back to back as a page's: a first run
     * (the engine's warm-up), untimed ones until [settleMs] have passed since the first began,
     * then at least [TIMED_TILES] timed ones over at least [TIMED_MS]; the page's time at the
     * timed tiles' mean, wall and CPU, times the tiles the page takes. The mean, as a page's
     * time per tile in pages ([PagePace.wallUs]) is, and over the whole timed span, so the ms
     * clock's rounding stays small against it. No run starts while [hold] holds (the reader
     * turning a page); a run around which the reader held is not counted and settling starts
     * over after the wait, as a tile size's timing does ([TileTiming.time]), up to
     * [TileTiming.HELD_RETRIES] times (past that, such runs count).
     * Throws [CancellationException] once [canceled], checked before every run.
     *
     * With [against] (the GPU's page time), the CPU is timed for a chance to win: at most a
     * page's tiles, and cut off ([Run.cut]) once [pick] chooses the GPU over it: after the first
     * run when that run alone (not held) takes past the GPU's page over [CPU_FASTER], else once
     * at least [TIMED_TILES] are timed, after each one at their mean so far. Settling tiles do not judge
     * it: on the reference tablet a CPU tile at a cold clock took twice as long as once settled.
     * A CPU cut off after its first run so costs that run; else its first run, settling until
     * [settleMs] from the start plus the tile running then (longer after a hold), and
     * [TIMED_TILES] timed ones; a CPU that keeps up, at most a page's tiles.
     */
    fun time(
        model: TileModel, size: Int, geometry: Geometry, clock: () -> Long, canceled: () -> Boolean,
        hold: () -> Boolean = { false }, against: PageTime? = null
    ): Run {
        val pageTiles = TileTiming.tilesFor(TileTiming.PAGE, size, geometry)
        val most = if (against != null) maxOf(2, pageTiles) else Int.MAX_VALUE
        val src = ModelProbe.content(size, size, ModelProbe.Pattern.NOISE)
        val out = TilePlan.outputSize(size, geometry)
        val dst = Bitmap.createBitmap(out, out, Bitmap.Config.ARGB_8888)
        val start = clock()
        var ran = 0
        var restarts = 0
        // One run; null when it failed.
        fun one(): Tile? {
            val waited = hold()
            TileEngine.held(hold, canceled, clock)
            if (canceled()) throw CancellationException("AI work canceled while timing engines")
            val c0 = cpuClock()
            val t0 = clock()
            val ok = try {
                model.run(src, Box(0, 0, size, size), dst, Box(0, 0, out, out), 0, 0) != null
            } catch (e: BufferTooLarge) {
                false
            }
            val wall = clock() - t0
            val used = cpuClock() - c0
            ran++
            return if (ok) Tile(wall, used, waited || hold()) else null
        }

        // Tiles of one phase and the page they make.
        class Phase {
            var n = 0
            var wall = 0L
            var cpu = 0L
            fun add(t: Tile) {
                n++
                wall += t.wall
                cpu += t.cpu
            }
            fun clear() {
                n = 0
                wall = 0
                cpu = 0
            }
            fun page(): PageTime? = if (n == 0) null else PageTime(size, wall * pageTiles / n, cpu * pageTiles / n)
        }

        fun end(page: PageTime?, failed: Boolean = false, cut: Boolean = false) = Run(if (failed) null else page, ran, clock() - start, failed, cut)
        fun loses(page: PageTime) = against != null && pick(against, page) == Engine.GPU
        try {
            val first = one() ?: return end(null, failed = true)
            val alone = PageTime(size, first.wall, first.cpu)
            if (!first.held && loses(alone)) return end(alone, cut = true)
            // Untimed until settled: the CPU's clock ramps meanwhile, so these tiles do not judge it.
            val settling = Phase()
            val timed = Phase()
            var settleFrom = start
            // A run the reader held around: settling starts over once it lets go; false past the retries.
            fun restart(t: Tile): Boolean {
                if (!t.held || restarts >= TileTiming.HELD_RETRIES) return false
                restarts++
                TileEngine.held(hold, canceled, clock)
                settling.clear()
                timed.clear()
                settleFrom = clock()
                return true
            }
            phases@ while (true) {
                while (ran < most && settling.n < MAX_RUNS && clock() - settleFrom < settleMs) {
                    val t = one() ?: return end(null, failed = true)
                    if (!restart(t)) settling.add(t)
                }
                val w0 = clock()
                while (ran < most && timed.n < MAX_RUNS && (timed.n < TIMED_TILES || clock() - w0 < TIMED_MS)) {
                    val t = one() ?: return end(null, failed = true)
                    if (restart(t)) continue@phases
                    timed.add(t)
                    if (timed.n >= TIMED_TILES) timed.page()!!.let { if (loses(it)) return end(it, cut = true) }
                }
                break
            }
            // A page's tiles run out while settling: those count, else the first run alone.
            return end(timed.page() ?: settling.page() ?: PageTime(size, first.wall * pageTiles, first.cpu * pageTiles))
        } finally {
            dst.recycle()
            src.recycle()
            model.trim()
        }
    }

    companion object {
        /**
         * How many times as fast as the GPU's the CPU's page must be for the model to run on
         * the CPU ([pick]); short of it, the GPU runs it. A user decision, not fitted to
         * measurements. The same bar as calibration's for plain pages
         * ([minty.emanata.reader.Calibration.CPU_FASTER]; a test holds them equal), but for its
         * edge: here a CPU exactly at the bar wins, there it must be past it and both spreads.
         * The GPU uses far less energy and CPU
         * time per page, and leaves the large cores to the reader's decodes: resampling on the
         * reference tablet on battery used 2.2-2.8x the energy per page on the CPU, and the
         * GPU took 3-23x less CPU time per AI page there. Energy is not measured per device,
         * so this fixed bar stands for it. It keeps on the GPU the light
         * upscaler whose CPU pages ran 1.63x as fast as the GPU's (438 against 712 ms).
         */
        const val CPU_FASTER = 1.7

        /**
         * The least time between a CPU's first trial that held and its second, in ms: one
         * hour. A GPU's clock for a model can stay low for a while: on the reference tablet
         * two sessions 30 minutes apart both ran one model's GPU pages at 285-350 MHz (13.0-13.8
         * s a page, the CPU's 11.0-11.6 s), and one 88 minutes later at 421 MHz (8.1-10.3 s).
         * The GPU runs the model's opens meanwhile, so a longer gap costs nothing but a later
         * CPU pick. A test replays those sessions' times.
         */
        const val TRIAL_GAP_MS = 60 * 60 * 1000L

        /**
         * Kept with each choice's key ([key]): a new rule makes every model choose afresh.
         * 2: the CPU at [CPU_FASTER] (was 1.2x, a tie going to the engine using less CPU time),
         * held in two trials.
         */
        const val VERSION = 2

        /** How long tiles run untimed before timing, in ms, as a tile size's timing settles ([TileTiming.Pacing.settleMs]). */
        const val SETTLE_MS = 500L

        /** Timed tiles, at least, and before the CPU may be cut off. */
        const val TIMED_TILES = 3

        /** Timed tiles' span, at least, in ms: two of a tile size's timing windows. */
        const val TIMED_MS = 300L

        /** The most runs a timing's settling, and its timed tiles, take each, whatever the clock says. */
        const val MAX_RUNS = 64

        /**
         * The CPU's counted pages on trial ([EngineChoice.onTrial]), as a tile size's exploring
         * counts ([TileTiming.EXPLORE_PAGES]); each session's first page is not counted (the
         * clock ramps).
         */
        const val TRIAL_PAGES = TileTiming.EXPLORE_PAGES

        /**
         * The engine for a page that takes [gpu] on the GPU and [cpu] on the CPU (null: the CPU
         * runs no tile): the CPU when its page is at least [CPU_FASTER] times as fast (the GPU's
         * page that many times the CPU's or more), else the GPU, whatever their CPU times.
         */
        fun pick(gpu: PageTime, cpu: PageTime?): Engine =
            if (cpu != null && gpu.pageMs >= cpu.pageMs * CPU_FASTER) Engine.CPU else Engine.GPU

        /**
         * [choice] after a counted CPU page on trial whose time per tile was [wallUs] (µs), in a
         * session whose page takes [tiles] tiles, at [now] (wall clock ms): the page joins its
         * [EngineChoice.pages]; at [TRIAL_PAGES], their median (of two, their mean) times [tiles]
         * is the CPU's page time, and [pick] decides on it. A first trial that holds gives the
         * model back to the GPU until the second ([EngineChoice.heldAt], [secondTrialDue]); a
         * second that holds keeps the CPU; one that fails keeps the GPU. [choice] itself when
         * not on trial.
         */
        fun tried(choice: EngineChoice, wallUs: Long, tiles: Int, now: Long): EngineChoice {
            if (!choice.onTrial || choice.cpu == null) return choice
            val pages = choice.pages + wallUs
            if (pages.size < TRIAL_PAGES) return choice.copy(pages = pages)
            val cpu = choice.cpu.copy(pageMs = median(pages) * tiles / 1000)
            val decided = choice.copy(cpu = cpu, pages = pages)
            return when {
                pick(choice.gpu, cpu) == Engine.GPU -> decided.copy(engine = Engine.GPU, heldAt = 0)
                choice.heldAt == 0L -> decided.copy(engine = Engine.GPU, heldAt = now.coerceAtLeast(1))
                else -> decided
            }
        }

        /** [choice] once the CPU's pages on trial kept running out of time: the GPU, for good. [choice] itself when not on trial. */
        fun stalled(choice: EngineChoice): EngineChoice = if (choice.onTrial) choice.copy(engine = Engine.GPU, heldAt = 0) else choice

        /**
         * True when [choice] waits on the GPU for the CPU's second trial ([EngineChoice.heldAt])
         * and [gapMs] have passed since the first held, at [now] (wall clock ms); also when the
         * clock now reads earlier than then (set back), so no choice waits for ever.
         */
        fun secondTrialDue(choice: EngineChoice, now: Long, gapMs: Long = TRIAL_GAP_MS): Boolean =
            choice.engine == Engine.GPU && choice.heldAt > 0 && (now - choice.heldAt >= gapMs || now < choice.heldAt)

        /** Where a model's engine choice for [gpu] in [precision] is kept, by the model's tuning [key] ([TileTuning.keyOf]: version, OS build, model files) and [VERSION]. */
        fun key(gpu: String, precision: String, key: String) = "$gpu|$precision|engine v$VERSION|$key"

        private fun median(v: List<Long>): Long = v.sorted().let { p -> (p[(p.size - 1) / 2] + p[p.size / 2]) / 2 }
    }
}
