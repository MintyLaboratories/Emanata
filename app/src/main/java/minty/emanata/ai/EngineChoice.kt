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
 * The engine a model runs on with this GPU setup ([engine]), as timing both on the same tiles
 * chose it ([EngineTiming.pick]): the [gpu]'s page time, the [cpu]'s (null when the CPU could not
 * run a tile; when [cut], the CPU's time when it was cut off, so a lower bound), and how long the
 * timing took ([tookMs]: what it added to the open).
 */
internal data class EngineChoice(val engine: Engine, val gpu: PageTime, val cpu: PageTime?, val cut: Boolean, val tookMs: Long) {
    /** As [TileChoices.putText] keeps it: one line. */
    fun text(): String = String.format(
        Locale.ROOT, "%s %d %d %d %d %d %d %d %d", engine.name.lowercase(Locale.ROOT), gpu.size, gpu.pageMs, gpu.cpuMs,
        cpu?.size ?: 0, cpu?.pageMs ?: -1, cpu?.cpuMs ?: -1, if (cut) 1 else 0, tookMs
    )

    override fun toString(): String =
        "${engine.name}: GPU ${gpu.pageMs} ms a page (${gpu.size} px, CPU time ${gpu.cpuMs} ms), " +
            (cpu?.let { "CPU ${if (cut) "past " else ""}${it.pageMs} ms (${it.size} px, CPU time ${it.cpuMs} ms)" } ?: "CPU no tile") + ", timed in $tookMs ms"

    companion object {
        /** [text] read back; null for anything else. */
        fun parse(text: String?): EngineChoice? = runCatching {
            val p = text!!.trim().split(' ')
            if (p.size != 9) return null
            val engine = Engine.valueOf(p[0].uppercase(Locale.ROOT))
            val n = p.drop(1).map { it.toLong() }
            if (n[0] <= 0 || n[1] < 0 || n[2] < 0 || n[7] < 0 || n[6] !in 0L..1L) return null
            val cpu = if (n[3] > 0 && n[4] >= 0 && n[5] >= 0) PageTime(n[3].toInt(), n[4], n[5]) else null
            EngineChoice(engine, PageTime(n[0].toInt(), n[1], n[2]), cpu, n[6] == 1L, n[7])
        }.getOrNull()
    }
}

/**
 * Chooses between the GPU and the CPU for a model on this device by timing both on the same
 * tiles, once per model, GPU, precision and OS build ([key]): empirical autotuning with the
 * outcome kept (as FFTW's wisdom), validation first (a GPU setup is timed only once it passed its
 * checks, [Sessions]). The CPU must be faster by [FASTER] to be chosen ([pick]); its timing stops
 * once it falls behind ([time]). [cpuClock]: the process's CPU time in ms; [settleMs]: how long
 * tiles run untimed first.
 */
internal class EngineTiming(
    val cpuClock: () -> Long = Process::getElapsedCpuTime,
    val settleMs: Long = SETTLE_MS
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
     * run when that run alone (not held) takes longer than such a page, else once at least
     * [TIMED_TILES] are timed, after each one at their mean so far. Settling tiles do not judge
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
         * The share by which the CPU must beat the GPU's page time to be chosen, as calibration
         * asks of the GPU for resampling ([minty.emanata.reader.Calibration.TOLERANCE]): within
         * it the two tie, and the one using less CPU time runs.
         */
        const val FASTER = 0.20

        /** How long tiles run untimed before timing, in ms, as a tile size's timing settles ([TileTiming.Pacing.settleMs]). */
        const val SETTLE_MS = 500L

        /** Timed tiles, at least, and before the CPU may be cut off. */
        const val TIMED_TILES = 3

        /** Timed tiles' span, at least, in ms: two of a tile size's timing windows. */
        const val TIMED_MS = 300L

        /** The most runs a timing's settling, and its timed tiles, take each, whatever the clock says. */
        const val MAX_RUNS = 64

        /**
         * The engine for a page that takes [gpu] on the GPU and [cpu] on the CPU (null: the CPU
         * runs no tile): the CPU when its page time is shorter by more than [FASTER] (the GPU's
         * past the CPU's times 1 + [FASTER]); the GPU when it is so much shorter; between, a tie,
         * the one using less CPU time, the GPU when equal.
         */
        fun pick(gpu: PageTime, cpu: PageTime?): Engine = when {
            cpu == null -> Engine.GPU
            cpu.pageMs * (1 + FASTER) < gpu.pageMs -> Engine.CPU
            gpu.pageMs * (1 + FASTER) < cpu.pageMs -> Engine.GPU
            cpu.cpuMs < gpu.cpuMs -> Engine.CPU
            else -> Engine.GPU
        }

        /** Where a model's engine choice for [gpu] in [precision] is kept, by the model's tuning [key] ([TileTuning.keyOf]: version, OS build, model files). */
        fun key(gpu: String, precision: String, key: String) = "$gpu|$precision|engine|$key"
    }
}
