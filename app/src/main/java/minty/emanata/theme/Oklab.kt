package minty.emanata.theme

import kotlin.math.atan2
import kotlin.math.cbrt
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/** A color in OKLCh: perceived lightness [l] (0-1), chroma [c] and hue [h] in degrees. */
data class Lch(val l: Double, val c: Double, val h: Double)

/**
 * sRGB colors (opaque ARGB ints) in OKLab / OKLCh (Björn Ottosson's), and WCAG 2 contrast. Colors made
 * from OKLCh that fall outside sRGB keep their lightness and hue and lose chroma until they fit.
 */
object Oklab {
    private const val OPAQUE = 0xFF shl 24

    fun lch(argb: Int): Lch {
        val (l, a, b) = lab(argb)
        val h = Math.toDegrees(atan2(b, a)).let { if (it < 0) it + 360 else it }
        return Lch(l, hypot(a, b), h)
    }

    /** The sRGB color at [l], [h] with chroma [c], or less where [c] is out of gamut. */
    fun of(l: Double, c: Double, h: Double): Int {
        val lc = l.coerceIn(0.0, 1.0)
        if (inGamut(lc, c, h)) return toArgb(lc, c, h)
        var lo = 0.0
        var hi = c
        repeat(24) {
            val mid = (lo + hi) / 2
            if (inGamut(lc, mid, h)) lo = mid else hi = mid
        }
        return toArgb(lc, lo, h)
    }

    fun of(lch: Lch): Int = of(lch.l, lch.c, lch.h)

    /** [argb] with its OKLab lightness set to [l], hue and chroma kept as far as sRGB allows. */
    fun withL(argb: Int, l: Double): Int = lch(argb).let { of(l, it.c, it.h) }

    /** WCAG 2 relative luminance. */
    fun luminance(argb: Int): Double =
        0.2126 * linear(argb shr 16 and 0xFF) + 0.7152 * linear(argb shr 8 and 0xFF) + 0.0722 * linear(argb and 0xFF)

    /** WCAG 2 contrast ratio of two opaque colors, 1 to 21. */
    fun contrast(a: Int, b: Int): Double {
        val la = luminance(a)
        val lb = luminance(b)
        return (maxOf(la, lb) + 0.05) / (minOf(la, lb) + 0.05)
    }

    /**
     * [color] with its lightness moved the least that gives it at least [min] contrast against [other]:
     * away from [other] first, the other way when that cannot reach [min], else the extreme with the
     * better contrast. Unchanged when it already has [min].
     */
    fun apart(color: Int, other: Int, min: Double): Int {
        if (contrast(color, other) >= min) return color
        val start = lch(color)
        val darker = luminance(color) <= luminance(other)
        for (towardBlack in listOf(darker, !darker)) {
            val end = if (towardBlack) 0.0 else 1.0
            if (contrast(of(end, start.c, start.h), other) < min) continue
            var near = start.l
            var far = end
            repeat(30) {
                val mid = (near + far) / 2
                if (contrast(of(mid, start.c, start.h), other) >= min) far = mid else near = mid
            }
            return of(far, start.c, start.h)
        }
        val black = of(0.0, 0.0, 0.0)
        val white = of(1.0, 0.0, 0.0)
        return if (contrast(black, other) >= contrast(white, other)) black else white
    }

    private fun linear(channel: Int): Double {
        val c = channel / 255.0
        return if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
    }

    private fun gamma(c: Double): Double = if (c <= 0.0031308) 12.92 * c else 1.055 * c.pow(1 / 2.4) - 0.055

    private fun lab(argb: Int): Triple<Double, Double, Double> {
        val r = linear(argb shr 16 and 0xFF)
        val g = linear(argb shr 8 and 0xFF)
        val b = linear(argb and 0xFF)
        val l = cbrt(0.4122214708 * r + 0.5363325363 * g + 0.0514459929 * b)
        val m = cbrt(0.2119034982 * r + 0.6806995451 * g + 0.1073969566 * b)
        val s = cbrt(0.0883024619 * r + 0.2817188376 * g + 0.6299787005 * b)
        return Triple(
            0.2104542553 * l + 0.7936177850 * m - 0.0040720468 * s,
            1.9779984951 * l - 2.4285922050 * m + 0.4505937099 * s,
            0.0259040371 * l + 0.7827717662 * m - 0.8086757660 * s,
        )
    }

    /** Linear sRGB of an OKLCh color, unclamped. */
    private fun rgb(l: Double, c: Double, h: Double): DoubleArray {
        val a = c * cos(Math.toRadians(h))
        val b = c * sin(Math.toRadians(h))
        val l3 = (l + 0.3963377774 * a + 0.2158037573 * b).pow(3)
        val m3 = (l - 0.1055613458 * a - 0.0638541728 * b).pow(3)
        val s3 = (l - 0.0894841775 * a - 1.2914855480 * b).pow(3)
        return doubleArrayOf(
            4.0767416621 * l3 - 3.3077115913 * m3 + 0.2309699292 * s3,
            -1.2684380046 * l3 + 2.6097574011 * m3 - 0.3413193965 * s3,
            -0.0041960863 * l3 - 0.7034186147 * m3 + 1.7076147010 * s3,
        )
    }

    private fun inGamut(l: Double, c: Double, h: Double): Boolean = rgb(l, c, h).all { it in -1e-4..1.0001 }

    private fun toArgb(l: Double, c: Double, h: Double): Int {
        val (r, g, b) = rgb(l, c, h).map { (gamma(it.coerceIn(0.0, 1.0)) * 255).roundToInt().coerceIn(0, 255) }
        return OPAQUE or (r shl 16) or (g shl 8) or b
    }
}
