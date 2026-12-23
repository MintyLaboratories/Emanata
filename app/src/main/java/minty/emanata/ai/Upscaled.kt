package minty.emanata.ai

import android.graphics.Bitmap
import minty.emanata.data.Prefs
import minty.emanata.reader.Decoders
import minty.emanata.reader.PageSource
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
    fun enlarges(width: Int, height: Int): Boolean = AiPages.wholeSteps(models.map { ChainModel.of(it, over) { false } }, width, height) != null

    companion object {
        /** [picks]' models, with the fallback set for books of [kind] ([Oversize.of]). */
        fun of(prefs: Prefs, picks: AiPicks, kind: ChainKind): UpscaleChain = UpscaleChain(picks.models, Oversize.of(prefs, kind))
    }
}

/** What became of a page given to [ReaderAi.upscale]. */
sealed interface Upscaled {
    /** Made: [bitmap], the last model's output at its full size, gray when [gray]; whoever takes it frees it. */
    class Made(val bitmap: Bitmap, val gray: Boolean) : Upscaled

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
