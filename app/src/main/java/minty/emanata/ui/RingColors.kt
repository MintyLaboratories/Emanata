package minty.emanata.ui

import androidx.core.graphics.ColorUtils
import com.google.android.material.R as M
import minty.emanata.R
import minty.emanata.theme.Oklab

/**
 * The view ring's colors, all from theme roles ([role]: a theme attribute's color): sections
 * run from the primary to the secondary container, the lit one and its hint take the primary,
 * one at its end is gray. Icons and words keep [READABLE] against what they lie on, in any
 * theme; only a gray icon is faint.
 */
internal class RingColors(role: (attr: Int) -> Int) {
    private val from = role(M.attr.colorPrimaryContainer)
    private val to = role(M.attr.colorSecondaryContainer)
    private val onFrom = role(M.attr.colorOnPrimaryContainer)
    private val onTo = role(M.attr.colorOnSecondaryContainer)
    private val highest = role(M.attr.colorSurfaceContainerHighest)
    private val high = role(M.attr.colorSurfaceContainerHigh)
    private val onSurface = role(M.attr.colorOnSurface)
    private val onVariant = role(M.attr.colorOnSurfaceVariant)
    private val primary = role(androidx.appcompat.R.attr.colorPrimary)
    private val onPrimary = role(M.attr.colorOnPrimary)

    /** The shadow under the ring. */
    val shadow = role(R.attr.colorScrim)

    /** A shape's [fill] and the icon [on] it. */
    data class Shade(val fill: Int, val on: Int)

    /** A hint: its [fill], the [disc] behind its icon, its [name], its value [now] and [next]. */
    data class Hint(val fill: Int, val disc: Shade, val name: Int, val now: Int, val next: Int)

    /** The section at [part] of the way along the ring, 0 the first and 1 the last. */
    fun section(part: Float): Shade = readable(mix(from, to, part), mix(onFrom, onTo, part))

    val lit = readable(primary, onPrimary)

    /** A section at its end. */
    val gray = Shade(highest, mix(highest, onSurface, FAINT))

    val litHint = Hint(
        primary, readable(mix(primary, onPrimary, 0.16f), onPrimary),
        name = lit.on, now = apart(mix(primary, onPrimary, 0.82f), primary), next = lit.on
    )

    /** The hint of a section at its end. */
    val grayHint = apart(mix(high, onVariant, 0.8f), high).let { Hint(high, gray, name = it, now = it, next = it) }

    /** The hint after a tap on the section at [part]: its new value. */
    fun doneHint(part: Float) = apart(onSurface, high).let { Hint(high, section(part), name = apart(onVariant, high), now = it, next = it) }

    private fun mix(a: Int, b: Int, part: Float) = ColorUtils.blendARGB(a, b, part)

    private fun apart(color: Int, back: Int) = Oklab.apart(color, back, READABLE)

    private fun readable(fill: Int, on: Int) = Shade(fill, apart(on, fill))

    companion object {
        const val READABLE = 4.5
        private const val FAINT = 0.38f
    }
}
