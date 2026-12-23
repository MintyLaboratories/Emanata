package minty.emanata.ui.colorpicker

import minty.emanata.reader.Oklab
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Opaque sRGB colors (ARGB ints, alpha always 255) for the color picker: OKLCh conversions,
 * hex text, and WCAG contrast.
 */
object PickerColors {
    private const val OPAQUE = 255 shl 24

    /** An opaque color from 8-bit channels. */
    fun pack(r: Int, g: Int, b: Int): Int = OPAQUE or (r.coerceIn(0, 255) shl 16) or (g.coerceIn(0, 255) shl 8) or b.coerceIn(0, 255)

    fun red(c: Int) = (c shr 16) and 255
    fun green(c: Int) = (c shr 8) and 255
    fun blue(c: Int) = c and 255

    /** [c] with full alpha. */
    fun opaque(c: Int): Int = c or OPAQUE

    /** OKLCh as an opaque color; out-of-gamut channels are clamped. Hue in degrees. */
    fun fromOklch(lightness: Float, chroma: Float, hue: Float): Int {
        val rad = Math.toRadians(hue.toDouble())
        val s = Oklab.toSrgb(lightness, chroma * cos(rad).toFloat(), chroma * sin(rad).toFloat())
        return pack((s[0] * 255f).roundToInt(), (s[1] * 255f).roundToInt(), (s[2] * 255f).roundToInt())
    }

    /** [c] as OKLCh `[L, C, h]`, hue in degrees 0..360. */
    fun toOklch(c: Int): FloatArray {
        val lab = Oklab.fromSrgb(red(c) / 255f, green(c) / 255f, blue(c) / 255f)
        val chroma = sqrt(lab[1] * lab[1] + lab[2] * lab[2])
        var hue = Math.toDegrees(atan2(lab[2], lab[1]).toDouble()).toFloat()
        if (hue < 0f) hue += 360f
        return floatArrayOf(lab[0], chroma, hue)
    }

    /** True when OKLCh ([lightness], [chroma], [hue]) lies inside sRGB, within rounding. */
    fun inGamut(lightness: Float, chroma: Float, hue: Float): Boolean {
        val rad = Math.toRadians(hue.toDouble())
        val lin = Oklab.toLinearRgb(lightness, chroma * cos(rad).toFloat(), chroma * sin(rad).toFloat())
        return lin.all { it in -GAMUT_SLACK..1f + GAMUT_SLACK }
    }

    /** The largest chroma at [lightness] and [hue] that stays inside sRGB. */
    fun maxChroma(lightness: Float, hue: Float): Float {
        if (lightness <= 0f || lightness >= 1f) return 0f
        var lo = 0f
        var hi = MAX_CHROMA
        repeat(24) {
            val mid = (lo + hi) / 2f
            if (inGamut(lightness, mid, hue)) lo = mid else hi = mid
        }
        return lo
    }

    /** Lightness where each whole-degree hue holds its most chroma, found on first use. */
    private val cusps = FloatArray(360) { -1f }

    /** Lightness (to 0.01) where [hue] reaches its most chroma in sRGB: its most vivid color. */
    fun cuspLightness(hue: Float): Float {
        val h = hue.toInt().mod(360)
        if (cusps[h] < 0f) {
            // The most chroma a lightness holds rises to the cusp and falls after it; below 0.2 [GAMUT_SLACK] distorts it.
            var lo = 20
            var hi = 99
            while (lo < hi) {
                val mid = (lo + hi) / 2
                if (maxChroma(mid / 100f, h.toFloat()) < maxChroma((mid + 1) / 100f, h.toFloat())) lo = mid + 1 else hi = mid
            }
            cusps[h] = lo / 100f
        }
        return cusps[h]
    }

    /** `#RRGGBB`, upper case. */
    fun hex(c: Int): String = "#%06X".format(c and 0xFFFFFF)

    private val HEX = Regex("""#?([0-9A-Fa-f]{6}|[0-9A-Fa-f]{3})""")

    /** The opaque color [text] spells as `#RRGGBB` or `#RGB` (the `#` optional, spaces around ignored), or null. */
    fun parseHex(text: CharSequence): Int? {
        val digits = HEX.matchEntire(text.trim())?.groupValues?.get(1) ?: return null
        val six = if (digits.length == 3) digits.map { "$it$it" }.joinToString("") else digits
        return opaque(six.toInt(16))
    }

    /** What typed hex text amounts to so far. */
    enum class HexEntry {
        /** Six digits: a color, applied as typed. */
        FULL,

        /** Three digits: a color in short form, applied once confirmed (it may be the start of six). */
        SHORT,

        /** Fewer digits than a color, or none: not wrong while typing, refused when confirmed. */
        PARTIAL,

        /** Not a hex color however it goes on: another character, a misplaced `#`, more than six digits. */
        INVALID
    }

    fun hexEntry(text: CharSequence): HexEntry {
        val digits = text.trim().removePrefix("#")
        return when {
            digits.length > 6 || digits.any { it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F' } -> HexEntry.INVALID
            digits.length == 6 -> HexEntry.FULL
            digits.length == 3 -> HexEntry.SHORT
            else -> HexEntry.PARTIAL
        }
    }

    /** WCAG relative luminance of [c], 0 (black) to 1 (white). */
    fun luminance(c: Int): Double {
        fun lin(v: Int): Double = (v / 255.0).let { if (it <= 0.04045) it / 12.92 else ((it + 0.055) / 1.055).pow(2.4) }
        return 0.2126 * lin(red(c)) + 0.7152 * lin(green(c)) + 0.0722 * lin(blue(c))
    }

    /** WCAG contrast ratio of two colors, 1 to 21. */
    fun contrast(a: Int, b: Int): Double {
        val la = luminance(a)
        val lb = luminance(b)
        return (maxOf(la, lb) + 0.05) / (minOf(la, lb) + 0.05)
    }

    /** Contrast below this fails WCAG AA for normal text. */
    const val AA_TEXT = 4.5

    /** Linear channel overshoot still counted in gamut: half an 8-bit step and float error. */
    private const val GAMUT_SLACK = 0.001f

    /** Above any sRGB color's OKLCh chroma (about 0.32). */
    private const val MAX_CHROMA = 0.4f
}
