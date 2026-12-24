package minty.emanata.ai

import android.content.Context
import minty.emanata.R

/**
 * The names models are shown by everywhere but their details (a picker's info, a Models row
 * opened), which give the [full] one: short, without the step and the version picked
 * for the app.
 */
object ModelNames {
    /** Short names of the catalog's single models and sets in levels. */
    private val SHORT: Map<String, String> = buildMap {
        put("opencomic-ai-artifact-removal-compact-v2", "OpenComic")
        put("opencomic-ai-artifact-removal-balanced-v3-ps", "OpenComic Balanced")
        for (n in 0..3) put("waifu2x-vgg7-art-noise$n", "waifu2x art $n")
        put("waifu2x-vgg7-art-auto", "waifu2x art")
        put("opencomic-ai-descreen-hard-compact-v2", "OpenComic v2")
        put("opencomic-ai-descreen-hard-fast-v3-256", "OpenComic v3")
        put("waifu2x-upconv7-2x", "waifu2x 2×")
        for (n in 0..3) put("waifu2x-upconv7-2x-denoise$n", "waifu2x denoise $n 2×")
        for (x in 2..4) put("opencomic-ai-upscale-${x}x-compact-v2", "OpenComic $x×")
        for (x in 2..4) put("realesr-animevideov3-x$x", "Real-ESRGAN $x×")
        put("4x-lsdir-compact-c3", "LSDIR 4×")
        put("2x-nomosuni-compact-multijpg", "NomosUni 2×")
    }

    /** [m]'s short name for the user, a level picked by the app said in the app's language. */
    fun short(context: Context, m: AiModel): String = if (m is JpegLevelModel) context.getString(R.string.ai_model_auto, short(m)) else short(m)

    /** [m]'s full name for the user, how the app picks its level said in the app's language. */
    fun full(context: Context, m: AiModel): String = if (m is JpegLevelModel) context.getString(R.string.ai_model_auto_full, m.name) else m.name

    /** [m]'s short name without words of the app's: the catalog's, else its family's with its level, else its own (an imported model's, as the user named it). */
    fun short(m: AiModel): String = SHORT[m.id] ?: m.level?.let { "${it.familyName}, ${it.name}" } ?: m.name
}
