package minty.emanata.theme

import minty.emanata.theme.Oklab.contrast
import minty.emanata.theme.Oklab.luminance
import kotlin.math.roundToInt

/**
 * Keeps text readable over a background image. Text never sits on the image itself but on a surface
 * laid over it, a card or a veil; this tells how opaque that surface must be for its text to keep the
 * contrast the theme gives it ([ThemeDerivation.TEXT]), whatever the image shows.
 */
object BackgroundVeil {
    /** The least opacity of cards, so they still read as cards. */
    const val CARD_MIN = 128

    /**
     * The least alpha (0-255, at least [floor]) of [surface] over an image drawn at [opacity] percent
     * on [base] at which each of [texts] has 4.5:1 against every color that can come out; opaque
     * where the surface itself does not give a text that.
     */
    fun alpha(surface: Int, base: Int, texts: List<Int>, opacity: Int, floor: Int = 0): Int {
        val alpha = imageAlpha(opacity)
        // Every pixel's color lies, channel by channel, between those of a black and a white image.
        val dark = over(BLACK, base, alpha)
        val light = over(WHITE, base, alpha)
        return (floor.coerceIn(0, OPAQUE) until OPAQUE).firstOrNull { a ->
            val lo = shifted(over(surface, dark, a), -1)
            val hi = shifted(over(surface, light, a), 1)
            texts.all { reads(it, lo, hi) }
        } ?: OPAQUE
    }

    /** The alpha, 0-255, an image at [opacity] percent is drawn with. */
    fun imageAlpha(opacity: Int): Int = (opacity.coerceIn(0, 100) * OPAQUE / 100.0).roundToInt()

    /** [text] stands off every color between [lo] and [hi]: darker than both or lighter than both, by enough. */
    private fun reads(text: Int, lo: Int, hi: Int): Boolean {
        val l = luminance(text)
        if (l in luminance(lo)..luminance(hi)) return false
        return contrast(text, lo) >= ThemeDerivation.TEXT && contrast(text, hi) >= ThemeDerivation.TEXT
    }

    /** [top] drawn over opaque [bottom] with [alpha], 0-255. */
    fun over(top: Int, bottom: Int, alpha: Int): Int = channels { shift ->
        val t = top shr shift and 0xFF
        val b = bottom shr shift and 0xFF
        ((t * alpha + b * (OPAQUE - alpha)) / OPAQUE.toDouble()).roundToInt()
    }

    /** Each channel of [color] moved by [by]: the rounding of two blends on the GPU. */
    private fun shifted(color: Int, by: Int): Int = channels { shift -> ((color shr shift and 0xFF) + by).coerceIn(0, OPAQUE) }

    private inline fun channels(value: (Int) -> Int): Int = (OPAQUE shl 24) or (value(16) shl 16) or (value(8) shl 8) or value(0)

    private const val OPAQUE = 255
    private const val BLACK = 0xFF shl 24
    private const val WHITE = -1
}
