package minty.emanata.theme

import android.content.Context
import android.os.Build
import androidx.annotation.ChecksSdkIntAtLeast
import androidx.annotation.RequiresApi

/**
 * The built-in presets (F1023), read-only, each handcrafted for light and dark. Infinity is the app's own
 * colors, read from its resources; System follows the wallpaper (Android 12+).
 */
object ThemePresets {
    const val INFINITY = "infinity"
    const val STRAWBERRY = "strawberry"
    const val SYSTEM = "system"
    const val EMANATA = "emanata"
    const val NEWSPRINT = "newsprint"
    const val INK = "ink"
    const val PUMPKIN = "pumpkin"
    const val ANAGLYPH = "anaglyph"

    /** Built-in ids in the order the Theme screen lists them. */
    val ORDER = listOf(INFINITY, STRAWBERRY, SYSTEM, EMANATA, NEWSPRINT, INK, PUMPKIN, ANAGLYPH)

    @get:ChecksSdkIntAtLeast(api = Build.VERSION_CODES.S)
    val systemSupported: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

    /** Every built-in available here, in [ORDER]. */
    fun all(context: Context): List<ThemePreset> = listOfNotNull(infinity(context), handmade(STRAWBERRY), system(context)) +
        listOf(EMANATA, NEWSPRINT, INK, PUMPKIN, ANAGLYPH).map { handmade(it)!! }

    /** The built-ins defined by their keys alone: all but Infinity and System. */
    fun handmade(): List<ThemePreset> = listOf(STRAWBERRY, EMANATA, NEWSPRINT, INK, PUMPKIN, ANAGLYPH).map { handmade(it)!! }

    /**
     * Infinity: the app's own colors, kept exactly ([ThemePalette.fixed] holds every role), with keys
     * from the same resources for the Theme screen and for a copy.
     */
    fun infinity(context: Context): ThemePreset {
        val shipped = ThemeResources.shipped(context)
        fun palette(dark: Boolean): ThemePalette {
            val roles = shipped.of(dark)
            val keys = mapOf(
                ThemeKey.PRIMARY to ThemeRole.PRIMARY, ThemeKey.SECONDARY to ThemeRole.SECONDARY, ThemeKey.TERTIARY to ThemeRole.TERTIARY,
                ThemeKey.NEUTRAL to ThemeRole.BACKGROUND, ThemeKey.ERROR to ThemeRole.ERROR, ThemeKey.READ to ThemeRole.READ,
                ThemeKey.PROGRESS to ThemeRole.PROGRESS, ThemeKey.FOLDER to ThemeRole.FOLDER, ThemeKey.ARCHIVE to ThemeRole.ARCHIVE,
                ThemeKey.PDF to ThemeRole.PDF, ThemeKey.RECENT to ThemeRole.PRIMARY,
            ).mapValues { roles.getValue(it.value) }
            // The reader's accent is one color for both modes: dark mode holds it.
            val fixed = if (dark) roles else roles - ThemeRole.READER_ACCENT
            return ThemePalette(keys, fixed)
        }
        return ThemePreset(INFINITY, "", palette(false), palette(true), builtIn = true, background = background(INFINITY))
    }

    /** The background built-in [id] comes with: a texture over the whole screen or a figure in its middle; null for System and unknown ids. */
    fun background(id: String): ThemeBackground? = when (id) {
        INFINITY -> art(BackgroundArt.INFINITY, BackgroundFit.FILL)
        STRAWBERRY -> art(BackgroundArt.STRAWBERRY, BackgroundFit.FIT)
        // Bold black, red and yellow: fainter than the others.
        EMANATA -> art(BackgroundArt.EMANATA, BackgroundFit.FIT, opacity = 12)
        NEWSPRINT -> art(BackgroundArt.NEWSPRINT, BackgroundFit.FILL)
        INK -> art(BackgroundArt.INK, BackgroundFit.FILL)
        PUMPKIN -> art(BackgroundArt.PUMPKIN, BackgroundFit.FIT)
        ANAGLYPH -> art(BackgroundArt.ANAGLYPH, BackgroundFit.FILL)
        else -> null
    }

    private fun art(art: BackgroundArt, fit: BackgroundFit, opacity: Int = ThemeBackground.DEFAULT_OPACITY) =
        ThemeBackground(BackgroundImage.Art(art), opacity, fit)

    /**
     * System: the wallpaper's accents (Android 12+), the status colors and icons following them as in
     * [keys], with Infinity's error color; null before Android 12.
     */
    fun system(context: Context): ThemePreset? = if (systemSupported) systemOf(context) else null

    @RequiresApi(Build.VERSION_CODES.S)
    private fun systemOf(context: Context): ThemePreset {
        fun c(id: Int) = context.applicationContext.resources.getColor(id, null)
        val shipped = ThemeResources.shipped(context)
        fun palette(dark: Boolean): ThemePalette {
            val primary = c(if (dark) android.R.color.system_accent1_200 else android.R.color.system_accent1_600)
            val secondary = c(if (dark) android.R.color.system_accent2_200 else android.R.color.system_accent2_600)
            val tertiary = c(if (dark) android.R.color.system_accent3_200 else android.R.color.system_accent3_600)
            val neutral = c(if (dark) android.R.color.system_neutral1_900 else android.R.color.system_neutral1_10)
            val error = shipped.of(dark).getValue(ThemeRole.ERROR)
            return ThemePalette(keys(primary, secondary, tertiary, neutral, error))
        }
        return ThemePreset(SYSTEM, "", palette(false), palette(true), builtIn = true)
    }

    /** Keys where the status colors and icons follow the accents: read the secondary, progress and folders the primary, archives the secondary, PDFs the error color. */
    private fun keys(primary: Int, secondary: Int, tertiary: Int, neutral: Int, error: Int, folder: Int = primary, archive: Int = secondary, pdf: Int = error, recent: Int = primary, read: Int = secondary, progress: Int = primary) =
        mapOf(
            ThemeKey.PRIMARY to primary, ThemeKey.SECONDARY to secondary, ThemeKey.TERTIARY to tertiary, ThemeKey.NEUTRAL to neutral,
            ThemeKey.ERROR to error, ThemeKey.READ to read, ThemeKey.PROGRESS to progress, ThemeKey.FOLDER to folder,
            ThemeKey.ARCHIVE to archive, ThemeKey.PDF to pdf, ThemeKey.RECENT to recent,
        ).mapValues { ThemePalette.opaque(it.value) }

    private fun preset(id: String, light: Map<ThemeKey, Int>, dark: Map<ThemeKey, Int>) =
        ThemePreset(id, "", ThemePalette(light), ThemePalette(dark), builtIn = true, background = background(id))

    private fun handmade(id: String): ThemePreset? = when (id) {
        // Infinity with its bluish green turned pale green and its lilac pink.
        STRAWBERRY -> preset(
            id,
            keys(primary = 0xDB2777, secondary = 0x16A34A, tertiary = 0xD97706, neutral = 0xFFF8FA, error = 0xDC2626),
            keys(primary = 0xF9A8D4, secondary = 0x86EFAC, tertiary = 0xFCD34D, neutral = 0x161214, error = 0xFFB4AB),
        )
        // The icon's red, yellow and black.
        EMANATA -> preset(
            id,
            keys(primary = 0xE8231B, secondary = 0x2B2B2B, tertiary = 0xFFCC00, neutral = 0xFFFDF5, error = 0xA8201A, folder = 0xE0A800, archive = 0xE8231B, pdf = 0x2B2B2B, recent = 0xFFCC00),
            keys(primary = 0xFF6B5E, secondary = 0xE6E1D6, tertiary = 0xFFCC00, neutral = 0x111111, error = 0xFFB4AB, folder = 0xFFCC00, archive = 0xFF6B5E, pdf = 0xE6E1D6, recent = 0xFFCC00),
        )
        // Warm sepia paper and brown ink.
        NEWSPRINT -> preset(
            id,
            keys(primary = 0x7A4E2D, secondary = 0x5B6B3A, tertiary = 0xA0522D, neutral = 0xF4ECD8, error = 0xA4262C, folder = 0x8B5E34),
            keys(primary = 0xE3C9A8, secondary = 0xC8D2A4, tertiary = 0xE8B08F, neutral = 0x1C1814, error = 0xF2B8B5, folder = 0xD9B48A),
        )
        // Near-monochrome: grays with a slate hint, red only for errors.
        INK -> preset(
            id,
            keys(primary = 0x222222, secondary = 0x555555, tertiary = 0x3D4A5C, neutral = 0xFAFAFA, error = 0xB3261E, folder = 0x333333, archive = 0x666666),
            keys(primary = 0xE8E8E8, secondary = 0xB8B8B8, tertiary = 0xAFC0D6, neutral = 0x121212, error = 0xF2B8B5, folder = 0xD6D6D6, archive = 0xA8A8A8),
        )
        // Orange and green.
        PUMPKIN -> preset(
            id,
            keys(primary = 0xEA580C, secondary = 0x15803D, tertiary = 0xB45309, neutral = 0xFFF8F2, error = 0xB91C1C),
            keys(primary = 0xFDBA74, secondary = 0x86EFAC, tertiary = 0xFCD34D, neutral = 0x17120E, error = 0xFFB4AB),
        )
        // Pale red and pale blue, like 3D glasses; purple where they meet.
        ANAGLYPH -> preset(
            id,
            keys(primary = 0xE11D48, secondary = 0x0284C7, tertiary = 0x7C3AED, neutral = 0xF8FAFC, error = 0xB91C1C),
            keys(primary = 0xFCA5A5, secondary = 0x93C5FD, tertiary = 0xC4B5FD, neutral = 0x0F1115, error = 0xFFB4AB),
        )
        else -> null
    }
}
