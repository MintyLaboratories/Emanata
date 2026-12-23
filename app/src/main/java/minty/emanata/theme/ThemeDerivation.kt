package minty.emanata.theme

import minty.emanata.theme.Oklab.apart
import minty.emanata.theme.Oklab.contrast
import minty.emanata.theme.Oklab.lch
import minty.emanata.theme.Oklab.of

/**
 * Derives every [ThemeRole] from a preset's key colors, per mode, in OKLCh: surfaces step from the
 * neutral key's lightness (kept light in light mode, dark in dark mode), accents keep their key's hue. Text pairs are made readable (WCAG 4.5:1:
 * on-colors on their fill, surface text on every surface, primary, tertiary and error on surfaces, as they
 * color text too), and other accents, icons and outlines stand out from the surfaces (3:1), moving
 * lightness only as far as needed.
 */
object ThemeDerivation {
    /** Contrast for text. */
    const val TEXT = 4.5

    /** Contrast for icons, outlines and large text. */
    const val UI = 3.0

    private val BLACK = of(0.0, 0.0, 0.0)

    /** The neutral key's lightness range: at least this in light mode, at most [DARK_MAX] in dark mode. */
    const val LIGHT_MIN = 0.80
    const val DARK_MAX = 0.35

    fun derive(preset: ThemePreset): ThemeColors {
        val lightPalette = preset.palette(false)
        val darkPalette = preset.palette(true)
        val light = mode(lightPalette, dark = false)
        val dark = mode(darkPalette, dark = true)
        // Each mode's inverse primary is the other's primary, readable as text (a snackbar's action) on its inverse surface.
        light[ThemeRole.INVERSE_PRIMARY] = apart(dark.getValue(ThemeRole.PRIMARY), light.getValue(ThemeRole.INVERSE_SURFACE), TEXT)
        dark[ThemeRole.INVERSE_PRIMARY] = apart(light.getValue(ThemeRole.PRIMARY), dark.getValue(ThemeRole.INVERSE_SURFACE), TEXT)
        light += lightPalette.fixed
        dark += darkPalette.fixed
        // The reader is black in both modes: its accent is dark mode's primary in both.
        val accent = darkPalette.fixed[ThemeRole.READER_ACCENT] ?: apart(dark.getValue(ThemeRole.PRIMARY), BLACK, TEXT)
        light[ThemeRole.READER_ACCENT] = accent
        dark[ThemeRole.READER_ACCENT] = accent
        return ThemeColors(light, dark)
    }

    private fun mode(p: ThemePalette, dark: Boolean): MutableMap<ThemeRole, Int> {
        val out = HashMap<ThemeRole, Int>()
        // The background is the neutral key, kept light in light mode and dark in dark mode so text reads on every surface.
        val key = lch(p[ThemeKey.NEUTRAL])
        val n = if (dark) key.copy(l = minOf(key.l, DARK_MAX)) else key.copy(l = maxOf(key.l, LIGHT_MIN))
        // Surfaces a preset fixes (an unedited neutral of Infinity) are the ones the accents must read on.
        val background = p.fixed[ThemeRole.BACKGROUND] ?: if (n == key) p[ThemeKey.NEUTRAL] else of(n)
        fun step(dl: Double, c: Double = n.c) = of(n.l + dl, c, n.h)
        fun surface(role: ThemeRole, dl: Double) = p.fixed[role] ?: step(dl)
        val lowest = surface(ThemeRole.SURFACE_LOWEST, if (dark) -0.035 else 0.015)
        val low = surface(ThemeRole.SURFACE_LOW, if (dark) 0.025 else -0.02)
        val container = surface(ThemeRole.SURFACE_CONTAINER, if (dark) 0.04 else -0.04)
        val high = surface(ThemeRole.SURFACE_HIGH, if (dark) 0.08 else -0.055)
        val highest = surface(ThemeRole.SURFACE_HIGHEST, if (dark) 0.12 else -0.075)
        val surfaces = listOf(background, lowest, low, container, high, highest)
        val variantC = minOf(n.c * 2 + 0.008, 0.05)
        val variant = if (dark) step(0.20, variantC) else step(-0.08, variantC)
        val onSurface = readable(of(if (dark) 0.91 else 0.22, minOf(n.c, 0.02), n.h), surfaces, TEXT)
        out[ThemeRole.BACKGROUND] = background
        out[ThemeRole.SURFACE] = background
        out[ThemeRole.ON_BACKGROUND] = onSurface
        out[ThemeRole.ON_SURFACE] = onSurface
        out[ThemeRole.SURFACE_LOWEST] = lowest
        out[ThemeRole.SURFACE_LOW] = low
        out[ThemeRole.SURFACE_CONTAINER] = container
        out[ThemeRole.SURFACE_HIGH] = high
        out[ThemeRole.SURFACE_HIGHEST] = highest
        out[ThemeRole.SURFACE_VARIANT] = variant
        out[ThemeRole.ON_SURFACE_VARIANT] = readable(of(if (dark) 0.82 else 0.44, variantC, n.h), surfaces + variant, TEXT)
        out[ThemeRole.OUTLINE] = readable(of(if (dark) 0.66 else 0.58, variantC, n.h), listOf(background, container), UI)
        out[ThemeRole.OUTLINE_VARIANT] = of(if (dark) n.l + 0.20 else n.l - 0.14, variantC, n.h)
        val inverse = of(if (dark) 0.90 else 0.30, minOf(n.c, 0.02), n.h)
        out[ThemeRole.INVERSE_SURFACE] = inverse
        out[ThemeRole.INVERSE_ON_SURFACE] = apart(of(if (dark) 0.30 else 0.96, minOf(n.c, 0.02), n.h), inverse, TEXT)

        val surface = p.fixed[ThemeRole.SURFACE] ?: background
        val backs = listOf(background, surface, highest).distinct()
        // Primary, tertiary and error also color text (section headers, links, dialog buttons) on any surface.
        val textBacks = listOf(background, surface, high, highest).distinct()
        fun accent(key: ThemeKey, role: ThemeRole, on: ThemeRole, text: Boolean = false) {
            val (x, onX) = if (text) pair(p[key], textBacks, TEXT) else pair(p[key], backs)
            out[role] = x
            out[on] = onX
        }
        fun container(key: ThemeKey, role: ThemeRole, on: ThemeRole) {
            val (c, onC) = container(p[key], dark)
            out[role] = c
            out[on] = onC
        }
        accent(ThemeKey.PRIMARY, ThemeRole.PRIMARY, ThemeRole.ON_PRIMARY, text = true)
        container(ThemeKey.PRIMARY, ThemeRole.PRIMARY_CONTAINER, ThemeRole.ON_PRIMARY_CONTAINER)
        accent(ThemeKey.SECONDARY, ThemeRole.SECONDARY, ThemeRole.ON_SECONDARY)
        container(ThemeKey.SECONDARY, ThemeRole.SECONDARY_CONTAINER, ThemeRole.ON_SECONDARY_CONTAINER)
        accent(ThemeKey.TERTIARY, ThemeRole.TERTIARY, ThemeRole.ON_TERTIARY, text = true)
        container(ThemeKey.TERTIARY, ThemeRole.TERTIARY_CONTAINER, ThemeRole.ON_TERTIARY_CONTAINER)
        accent(ThemeKey.ERROR, ThemeRole.ERROR, ThemeRole.ON_ERROR, text = true)
        container(ThemeKey.ERROR, ThemeRole.ERROR_CONTAINER, ThemeRole.ON_ERROR_CONTAINER)
        accent(ThemeKey.READ, ThemeRole.READ, ThemeRole.ON_READ)
        accent(ThemeKey.PROGRESS, ThemeRole.PROGRESS, ThemeRole.ON_PROGRESS)
        val iconBacks = listOf(background, lowest, highest)
        out[ThemeRole.FOLDER] = readable(p[ThemeKey.FOLDER], iconBacks, UI)
        out[ThemeRole.ARCHIVE] = readable(p[ThemeKey.ARCHIVE], iconBacks, UI)
        out[ThemeRole.PDF] = readable(p[ThemeKey.PDF], iconBacks, UI)
        container(ThemeKey.RECENT, ThemeRole.RECENT_CONTAINER, ThemeRole.RECENT)
        return out
    }

    /** [color] moved until it has [min] contrast against each of [backs], all of one side of it. */
    fun readable(color: Int, backs: List<Int>, min: Double): Int {
        var c = color
        repeat(4) {
            if (backs.all { contrast(c, it) >= min }) return c
            for (b in backs) c = apart(c, b, min)
        }
        return c
    }

    /**
     * An accent from [key] and the color of text on it: the accent has [min] contrast against [backs]
     * ([UI] to stand out, [TEXT] where it colors text), its text (near white or a deep tone of its hue,
     * whichever reads better) reads on it (4.5:1).
     */
    fun pair(key: Int, backs: List<Int>, min: Double = UI): Pair<Int, Int> {
        val x = readable(key, backs, min)
        val k = lch(x)
        val candidates = listOf(of(0.99, minOf(k.c, 0.02), k.h), of(0.24, minOf(k.c, 0.09), k.h)).sortedByDescending { contrast(it, x) }
        for (on in candidates) {
            val fill = apart(x, on, TEXT)
            if (backs.all { contrast(fill, it) >= min }) return fill to on
        }
        return apart(x, candidates[0], TEXT) to candidates[0]
    }

    /** A pale (light mode) or deep (dark mode) container of [key]'s hue and the readable color on it. */
    fun container(key: Int, dark: Boolean): Pair<Int, Int> {
        val k = lch(key)
        val c = if (dark) of(0.40, minOf(k.c * 0.8, 0.12), k.h) else of(0.93, minOf(k.c * 0.4, 0.06), k.h)
        val on = if (dark) of(0.93, minOf(k.c * 0.3, 0.05), k.h) else of(0.27, minOf(k.c, 0.12), k.h)
        return c to apart(on, c, TEXT)
    }

    /**
     * The fallback for a theme missing a mode: [p]'s keys with lightness inverted in OKLab, plainly
     * for the neutral (L → 1 − L), on a curve for the accents so they stay light on dark and deep on
     * light ([toDark]: L → 0.95 − 0.35 L, chroma × 0.75; back again the inverse). Fixed roles are dropped;
     * derivation then makes every pair readable.
     */
    fun invert(p: ThemePalette, toDark: Boolean): ThemePalette = ThemePalette(p.keys.mapValues { (key, color) ->
        val c = lch(color)
        when {
            key == ThemeKey.NEUTRAL -> of(1 - c.l, c.c, c.h)
            toDark -> of(0.95 - 0.35 * c.l, c.c * 0.75, c.h)
            else -> of(((0.95 - c.l) / 0.35).coerceIn(0.25, 0.7), c.c / 0.75, c.h)
        }
    })

    /** The text pairs every theme must keep readable ([TEXT]), and the elements that must stand out from surfaces ([UI]). */
    val TEXT_PAIRS: List<Pair<ThemeRole, ThemeRole>> = listOf(
        ThemeRole.ON_PRIMARY to ThemeRole.PRIMARY,
        ThemeRole.ON_PRIMARY_CONTAINER to ThemeRole.PRIMARY_CONTAINER,
        ThemeRole.ON_SECONDARY to ThemeRole.SECONDARY,
        ThemeRole.ON_SECONDARY_CONTAINER to ThemeRole.SECONDARY_CONTAINER,
        ThemeRole.ON_TERTIARY to ThemeRole.TERTIARY,
        ThemeRole.ON_TERTIARY_CONTAINER to ThemeRole.TERTIARY_CONTAINER,
        ThemeRole.ON_ERROR to ThemeRole.ERROR,
        ThemeRole.ON_ERROR_CONTAINER to ThemeRole.ERROR_CONTAINER,
        ThemeRole.ON_READ to ThemeRole.READ,
        ThemeRole.ON_PROGRESS to ThemeRole.PROGRESS,
        ThemeRole.RECENT to ThemeRole.RECENT_CONTAINER,
        ThemeRole.ON_BACKGROUND to ThemeRole.BACKGROUND,
        ThemeRole.ON_SURFACE to ThemeRole.SURFACE,
        ThemeRole.ON_SURFACE to ThemeRole.SURFACE_LOWEST,
        ThemeRole.ON_SURFACE to ThemeRole.SURFACE_LOW,
        ThemeRole.ON_SURFACE to ThemeRole.SURFACE_CONTAINER,
        ThemeRole.ON_SURFACE to ThemeRole.SURFACE_HIGH,
        ThemeRole.ON_SURFACE to ThemeRole.SURFACE_HIGHEST,
        ThemeRole.ON_SURFACE_VARIANT to ThemeRole.SURFACE,
        ThemeRole.ON_SURFACE_VARIANT to ThemeRole.SURFACE_VARIANT,
        ThemeRole.ON_SURFACE_VARIANT to ThemeRole.SURFACE_HIGHEST,
        ThemeRole.INVERSE_ON_SURFACE to ThemeRole.INVERSE_SURFACE,
        ThemeRole.INVERSE_PRIMARY to ThemeRole.INVERSE_SURFACE,
    ) + listOf(ThemeRole.PRIMARY, ThemeRole.TERTIARY, ThemeRole.ERROR).flatMap { accent ->
        listOf(ThemeRole.SURFACE, ThemeRole.SURFACE_HIGH, ThemeRole.SURFACE_HIGHEST).map { accent to it }
    }

    val UI_PAIRS: List<Pair<ThemeRole, ThemeRole>> = listOf(
        ThemeRole.SECONDARY to ThemeRole.SURFACE,
        ThemeRole.SECONDARY to ThemeRole.SURFACE_HIGHEST,
        ThemeRole.OUTLINE to ThemeRole.SURFACE,
        ThemeRole.FOLDER to ThemeRole.SURFACE,
        ThemeRole.ARCHIVE to ThemeRole.SURFACE,
        ThemeRole.PDF to ThemeRole.SURFACE,
        ThemeRole.FOLDER to ThemeRole.SURFACE_HIGHEST,
        ThemeRole.ARCHIVE to ThemeRole.SURFACE_HIGHEST,
        ThemeRole.PDF to ThemeRole.SURFACE_HIGHEST,
    )
}
