package minty.emanata.ui

import android.content.Context
import minty.emanata.R
import minty.emanata.ai.AiModel
import minty.emanata.ai.AiNote
import minty.emanata.ai.Fallback
import minty.emanata.ai.ModelNames
import minty.emanata.ai.PageClass
import minty.emanata.ai.PageLimits
import minty.emanata.reader.ImageKind
import minty.emanata.reader.PageFormat
import minty.emanata.util.listed

/** Page info's words for a page's format, e.g. "AVIF, lossy, layered, 3 layers", and for what AI did with it. */
object PageInfoText {

    fun format(context: Context, format: PageFormat?): String {
        val kind = format?.kind ?: return context.getString(R.string.page_format_unknown)
        val parts = ArrayList<String>()
        parts += name(kind)
        when (format.lossless) {
            true -> parts += context.getString(R.string.page_format_lossless)
            false -> parts += context.getString(R.string.page_format_lossy)
            null -> Unit
        }
        if (format.progressive) parts += context.getString(R.string.page_format_progressive)
        if (format.animated) parts += context.getString(R.string.page_format_animated)
        if (format.layers > 0) parts += context.resources.getQuantityString(R.plurals.page_format_layers, format.layers, format.layers)
        return parts.listed(context)
    }

    /** The format's usual name. */
    fun name(kind: ImageKind): String = when (kind) {
        ImageKind.JPEG -> "JPEG"
        ImageKind.PNG -> "PNG"
        ImageKind.GIF -> "GIF"
        ImageKind.BMP -> "BMP"
        ImageKind.WEBP -> "WebP"
        ImageKind.AVIF -> "AVIF"
        ImageKind.HEIF -> "HEIF"
        ImageKind.JXL -> "JPEG XL"
        ImageKind.TIFF -> "TIFF"
        ImageKind.JP2 -> "JPEG 2000"
    }

    /**
     * What AI last did with a page ([note]), a line each: the size it was read at and why, the
     * models not needed at that size, those run at 2x, left out, replaced by the fallback upscaler
     * or with their results reduced to keep them within the output cap, and why it shows without
     * AI; "Processed" when none says more. Last, the filters that failed on a page the others processed.
     */
    fun ai(context: Context, note: AiNote): String {
        val lines = ArrayList<String>()
        fun List<AiModel>.named() = listed(context) { ModelNames.short(context, it) }
        note.percent?.let { pct ->
            val text = note.pageClass?.takeIf { note.printed }?.let(::printedAs) ?: R.string.page_info_ai_shown
            lines += context.getString(text, Math.round(pct).toInt())
        }
        if (note.small.isNotEmpty()) lines += context.getString(R.string.page_info_ai_small, note.small.named())
        val capMp = (PageLimits.DEFAULT_MAX_OUTPUT_PIXELS shr 20).toInt()
        if (note.half.isNotEmpty()) lines += context.getString(R.string.page_info_ai_half, capMp, note.half.named())
        if (note.skipped.isNotEmpty()) lines += context.getString(R.string.page_info_ai_skipped, capMp, note.skipped.named())
        if (note.fallback.isNotEmpty() && note.fallbackModel != null) {
            lines += context.getString(R.string.page_info_ai_fallback, ModelNames.short(context, note.fallbackModel), capMp, note.fallback.named())
        }
        if (note.shrunk.isNotEmpty()) lines += context.getString(R.string.page_info_ai_shrunk, capMp, note.shrunk.named())
        note.why?.let(::plainReason)?.let { lines += context.getString(R.string.page_info_ai_plain, context.getString(it, capMp)) }
        if (lines.isEmpty()) lines += context.getString(R.string.page_info_ai_done)
        if (note.failed.isNotEmpty()) lines += context.getString(R.string.page_info_ai_failed, note.failed.named())
        return lines.joinToString("\n")
    }

    /** How large a page shows at its printed size as [c]. */
    private fun printedAs(c: PageClass): Int = when (c) {
        PageClass.MANGA -> R.string.page_info_ai_printed_manga
        PageClass.WEB -> R.string.page_info_ai_printed_web
        PageClass.FRANCO_BELGIAN -> R.string.page_info_ai_printed_album
        PageClass.US -> R.string.page_info_ai_printed_us
    }

    /** Why a page shows without AI, in words; null where the models not needed say it ([Fallback.UNNEEDED]). */
    private fun plainReason(why: Fallback): Int? = when (why) {
        Fallback.TIMEOUT -> R.string.ai_plain_timeout
        Fallback.TOO_LARGE -> R.string.ai_plain_too_large
        Fallback.TRANSLUCENT -> R.string.ai_plain_translucent
        Fallback.UNREADABLE -> R.string.ai_plain_unreadable
        Fallback.PAUSED -> R.string.ai_plain_paused
        Fallback.FAILED -> R.string.ai_plain_failed
        Fallback.UNOPENED -> R.string.ai_plain_unopened
        Fallback.UNNEEDED -> null
    }
}
