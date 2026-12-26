package minty.emanata.files

import minty.emanata.ai.AiModel
import minty.emanata.ai.UpscaleChain
import minty.emanata.ai.UpscaleRun
import minty.emanata.compact.UpscalePage
import minty.emanata.compact.UpscaleWork
import minty.emanata.compact.UpscaledPages
import kotlin.math.sqrt

/**
 * How long pages take through [chain], then as JPEG XL at [quality] and [effort], and how large
 * they come out, from this device's [rates]: pages that run through the same models
 * ([UpscaleRun.key]) take alike per megapixel, and grow alike. Before any was made the time is
 * the models' own ([pageMs], each one's page time here in a job) and the encoder's ([encodeSeconds]);
 * the bytes grow by the models' scale, as pixels grow by its square and take about that much
 * less each (assumed). A page among those [finished] is only copied.
 */
class UpscaleEstimate(
    private val rates: WorkRates,
    private val chain: UpscaleChain,
    private val quality: Int,
    private val effort: Int,
    private val pageMs: (AiModel) -> Long,
    private val finished: Set<String> = emptySet()
) {
    /** What to expect of a page: whether it is [enlarged], the [seconds] it takes and its new [bytes]. */
    class Page(val enlarged: Boolean, val seconds: Double, val bytes: Long)

    private val recipe by lazy { UpscaleWork.recipeOf(chain, quality, effort) }

    fun of(page: UpscalePage): Page {
        val run = page.runIn(chain) ?: return Page(false, GLANCE, page.bytes)
        val ready = page.content != null && finished.isNotEmpty() && UpscaledPages.keyOf(page.content, recipe) in finished
        val seconds = if (ready) GLANCE else seconds(run, page.width, page.height)
        return Page(true, seconds, (page.bytes * rates.outputShare(sizeKey(run), growth(run, page.width, page.height))).toLong())
    }

    /** A page of [width] x [height] and [bytes] became [made] bytes in [seconds] of work, with the app [front] or away. */
    fun learn(width: Int, height: Int, bytes: Long, made: Long, seconds: Double, front: Boolean = FileWork.inFront()) {
        val run = chain.runOf(width, height) ?: return
        rates.output(sizeKey(run), bytes, made)
        if (front) rates.megapixels(step(run), megapixels(width, height), seconds)
        else rates.away(seconds(run, width, height), seconds, upscaling = true)
    }

    private fun seconds(run: UpscaleRun, width: Int, height: Int): Double {
        val megapixels = megapixels(width, height)
        val seed = run.ms(pageMs) / 1000 + run.output / 1e6 * encodeSeconds(effort) * rates.speed()
        return rates.secondsPerMegapixel(step(run), seed / megapixels) * megapixels
    }

    private fun growth(run: UpscaleRun, width: Int, height: Int): Double = sqrt(run.output / (width.toDouble() * height))

    private fun megapixels(width: Int, height: Int) = width.toDouble() * height / 1e6

    private fun step(run: UpscaleRun) = Step.upscale("${run.key}.e$effort")

    private fun sizeKey(run: UpscaleRun) = Step.upscale("${run.key}.q$quality").key

    companion object {
        /** A page kept as it is, or finished before: read and copied. */
        const val GLANCE = 0.02

        /**
         * Seconds the encoder takes per megapixel made at effort 7 on the reference tablet with the
         * app in front: 0.50 to 0.57 over a tool's five runs, about 0.58 on calibration's pages and
         * about 0.6 on 24 MP ones.
         */
        private const val ENCODE_SECONDS = 0.58

        /** Seconds the encoder takes per megapixel made at [effort], before any was made here: [ENCODE_SECONDS] at effort 7; how the others compare with it is a guess, not measured. */
        fun encodeSeconds(effort: Int): Double = ENCODE_SECONDS * when {
            effort <= 4 -> 0.3
            effort == 5 -> 0.6
            effort == 6 -> 0.8
            effort == 7 -> 1.0
            effort == 8 -> 3.0
            else -> 6.0
        }
    }
}
