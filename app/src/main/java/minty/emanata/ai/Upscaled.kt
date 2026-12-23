package minty.emanata.ai

import android.graphics.Bitmap
import minty.emanata.data.Prefs
import minty.emanata.reader.Decoders
import minty.emanata.reader.PageSource
import minty.emanata.reader.SpreadSeams
import minty.emanata.reader.Target

/**
 * What a book is upscaled with: the [models] its pages go through, in step order, and what
 * runs where an upscaler's output would pass the output cap even as its 2x choice ([over]).
 */
data class UpscaleChain(val models: List<AiModel>, val over: Oversize = Oversize.Skip) {
    /** True when one of [models] enlarges a page: a chain without any makes no upscaled book. */
    val enlarges: Boolean get() = models.any { it.scale > 1 }

    /** How many times wider and taller the pages come out, those over the output cap aside. */
    val scale: Int get() = models.fold(1) { s, m -> s * m.scale }

    /** What identifies the pages it makes: its models' files ([AiChain.signature]) and [over]'s. */
    val signature: String
        get() = AiChain.signature(models) + when (over) {
            Oversize.Skip -> ""
            Oversize.Main -> "|!"
            is Oversize.TwoX -> "|~${over.model.id}:${over.model.fingerprint}"
        }

    /**
     * Whether a [width] x [height] page comes out larger, by the rule of the output cap
     * ([AiPages.wholeSteps]): false for one kept as it is. Reads nothing.
     */
    fun enlarges(width: Int, height: Int): Boolean = AiPages.wholeSteps(seen(), width, height) != null

    /** What a [width] x [height] page goes through, by the same rule; null for one kept as it is. Reads nothing. */
    fun runOf(width: Int, height: Int): UpscaleRun? {
        val seen = seen()
        val steps = AiPages.wholeSteps(seen, width, height) ?: return null
        var size = intArrayOf(width, height)
        val runs = steps.map { s ->
            val m = AiPages.alternateOf(models, seen, s) ?: models[s.index]
            size = AiPages.outputSize(size[0], size[1], m.scale, PageLimits.DEFAULT_MAX_OUTPUT_PIXELS)
            m to s.pixels
        }
        return UpscaleRun(runs, size[0].toLong() * size[1], steps.any { it.shrunk })
    }

    /** What may run in place of [models] on pages near the output cap: their 2x choices and the fallback. */
    val alternates: List<AiModel>
        get() = models.filter { it.scale > 1 }.mapNotNull(ModelCatalog::twoX) + listOfNotNull((over as? Oversize.TwoX)?.model)

    private fun seen() = models.map { ChainModel.of(it, over) { false } }

    /** The ids of [models], and of what [over] runs, for [of] to find it again. */
    val ids: List<String> get() = models.map { it.id }
    val overId: String
        get() = when (over) {
            Oversize.Skip -> Prefs.AI_NONE
            Oversize.Main -> Prefs.AI_FALLBACK_MAIN
            is Oversize.TwoX -> over.model.id
        }

    companion object {
        /** The chain of [ids] and [overId]; null when one of its models is no longer known. */
        fun of(ids: List<String>, overId: String): UpscaleChain? {
            val over = when (overId) {
                Prefs.AI_NONE -> Oversize.Skip
                Prefs.AI_FALLBACK_MAIN -> Oversize.Main
                else -> Oversize.TwoX(Models.byId(overId) ?: return null)
            }
            return UpscaleChain(ids.map { Models.byId(it) ?: return null }, over)
        }

        /** [picks]' models, with the fallback set for books of [kind] ([Oversize.of]). */
        fun of(prefs: Prefs, picks: AiPicks, kind: ChainKind): UpscaleChain = UpscaleChain(picks.models, Oversize.of(prefs, kind))
    }
}

/**
 * What one page goes through to be enlarged ([UpscaleChain.runOf]): each model that really runs
 * with the pixels it takes in ([steps]), and the pixels of the page made ([output]), reduced to
 * the output cap when [shrunk].
 */
class UpscaleRun(val steps: List<Pair<AiModel, Long>>, val output: Long, val shrunk: Boolean) {
    /** Names what runs: pages with the same key take alike per pixel, and come out alike. */
    val key: String get() = steps.joinToString("+") { it.first.id } + if (shrunk) ".shrunk" else ""

    /** The models' milliseconds together, each one's for a page of [ReaderAi.REFERENCE_MP] being [pageMs]. */
    fun ms(pageMs: (AiModel) -> Long): Double = steps.sumOf { (m, pixels) -> pageMs(m) * (pixels / 1e6 / ReaderAi.REFERENCE_MP) }
}

/** What became of a page given to [ReaderAi.upscale]. */
sealed interface Upscaled {
    /**
     * Made: [bitmap], the last model's output at its full size, gray when [gray]; whoever takes it
     * frees it. Its decode and models took [ms], time held for a reader aside. [sides] are those
     * of the page before any model ran.
     */
    class Made(val bitmap: Bitmap, val gray: Boolean, val ms: Long = 0, val sides: SpreadSeams.Sides? = null) : Upscaled

    /** This page is never made, for [why]: too large, see-through, or not readable. It stays as it is. */
    class Kept(val why: Fallback) : Upscaled

    /** Stopped, or not begun, for heat, battery saver or a reader's page: made another time. */
    object Paused : Upscaled

    /** These models are not downloaded. */
    class Missing(val models: List<AiModel>) : Upscaled

    /** A model did not open for want of memory; it may once some is free. */
    object NoMemory : Upscaled

    /** The models failed on it, for [why], and may on every page. */
    class Failed(val why: Fallback) : Upscaled
}

/** An image file's [bytes] as a book of one page. */
internal class BytesPage(private val bytes: ByteArray) : PageSource {
    override val pageCount: Int get() = 1

    override fun loadPage(index: Int, target: Target): Bitmap = Decoders.decode(bytes, target)

    override fun pageSize(index: Int): IntArray? = Decoders.size(bytes)

    override fun pageBytes(index: Int): ByteArray = bytes

    override fun close() = Unit
}
