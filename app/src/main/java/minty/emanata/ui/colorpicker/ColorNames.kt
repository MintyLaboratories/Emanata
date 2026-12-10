package minty.emanata.ui.colorpicker

import android.content.Context
import minty.emanata.R

/** A color in words for accessibility services: "dark blue, #2F3A8C". */
object ColorNames {
    /** Hue families by OKLCh hue: each starts at its angle and runs to the next one's. */
    private val HUES = listOf(
        0f to R.string.color_pink,
        12f to R.string.color_red,
        45f to R.string.color_orange,
        80f to R.string.color_yellow,
        118f to R.string.color_yellow_green,
        135f to R.string.color_green,
        170f to R.string.color_teal,
        190f to R.string.color_cyan,
        225f to R.string.color_blue,
        275f to R.string.color_violet,
        300f to R.string.color_purple,
        320f to R.string.color_magenta,
        340f to R.string.color_pink
    )

    /** The name alone: "dark blue", "light gray", "white". */
    fun name(context: Context, color: Int): String {
        val (lightness, chroma, hue) = PickerColors.toOklch(color).let { Triple(it[0], it[1], it[2]) }
        if (chroma < GRAY_CHROMA) {
            return context.getString(
                when {
                    lightness >= WHITE -> R.string.color_white
                    lightness <= BLACK -> R.string.color_black
                    lightness >= LIGHT -> R.string.color_light_gray
                    lightness <= DARK -> R.string.color_dark_gray
                    else -> R.string.color_gray
                }
            )
        }
        val family = context.getString(HUES.last { hue >= it.first }.second)
        val muted = if (chroma < MUTED_CHROMA) context.getString(R.string.color_muted, family) else family
        // Judged against the hue's own most vivid lightness: a yellow is light already, a blue dark.
        val cusp = cusp(hue)
        return when {
            lightness >= maxOf(LIGHT, cusp + (1f - cusp) / 2f) -> context.getString(R.string.color_light, muted)
            lightness <= minOf(DARK, cusp * DARK_SHARE) -> context.getString(R.string.color_dark, muted)
            else -> muted
        }
    }

    /** Lightness where each whole-degree hue holds its most chroma, found on first use. */
    private val cusps = FloatArray(360) { -1f }

    private fun cusp(hue: Float): Float {
        val h = hue.toInt().mod(360)
        if (cusps[h] < 0f) {
            cusps[h] = (5..99).map { it / 100f }.maxBy { PickerColors.maxChroma(it, h.toFloat()) }
        }
        return cusps[h]
    }

    /** The name with the hex code: "dark blue, #2F3A8C". */
    fun describe(context: Context, color: Int): String = context.getString(R.string.color_described, name(context, color), PickerColors.hex(color))

    private const val GRAY_CHROMA = 0.02f
    private const val MUTED_CHROMA = 0.06f
    private const val WHITE = 0.98f
    private const val BLACK = 0.1f
    private const val LIGHT = 0.8f
    private const val DARK = 0.5f

    /** Darker than this share of the hue's most vivid lightness reads as dark. */
    private const val DARK_SHARE = 0.75f
}
