package minty.emanata.theme

/** The key colors a theme is made from, per mode; every [ThemeRole] is derived from one of them. */
enum class ThemeKey(val id: String, val group: Group) {
    PRIMARY("primary", Group.ACCENT),
    SECONDARY("secondary", Group.ACCENT),
    TERTIARY("tertiary", Group.ACCENT),
    NEUTRAL("neutral", Group.NEUTRAL),
    ERROR("error", Group.STATUS),
    READ("read", Group.STATUS),
    PROGRESS("progress", Group.STATUS),
    FOLDER("folder", Group.ICONS),
    ARCHIVE("archive", Group.ICONS),
    PDF("pdf", Group.ICONS),
    RECENT("recent", Group.ICONS);

    enum class Group { ACCENT, NEUTRAL, STATUS, ICONS }

    companion object {
        fun of(id: String): ThemeKey? = entries.firstOrNull { it.id == id }
    }
}

/**
 * The color resources a theme sets, each named as in values/colors.xml and derived from its [key];
 * the theme roles (attrs) refer to them, so setting these restyles every screen.
 */
enum class ThemeRole(val res: String, val key: ThemeKey) {
    PRIMARY("md_primary", ThemeKey.PRIMARY),
    ON_PRIMARY("md_on_primary", ThemeKey.PRIMARY),
    PRIMARY_CONTAINER("md_primary_container", ThemeKey.PRIMARY),
    ON_PRIMARY_CONTAINER("md_on_primary_container", ThemeKey.PRIMARY),
    INVERSE_PRIMARY("md_inverse_primary", ThemeKey.PRIMARY),
    SECONDARY("md_secondary", ThemeKey.SECONDARY),
    ON_SECONDARY("md_on_secondary", ThemeKey.SECONDARY),
    SECONDARY_CONTAINER("md_secondary_container", ThemeKey.SECONDARY),
    ON_SECONDARY_CONTAINER("md_on_secondary_container", ThemeKey.SECONDARY),
    TERTIARY("md_tertiary", ThemeKey.TERTIARY),
    ON_TERTIARY("md_on_tertiary", ThemeKey.TERTIARY),
    TERTIARY_CONTAINER("md_tertiary_container", ThemeKey.TERTIARY),
    ON_TERTIARY_CONTAINER("md_on_tertiary_container", ThemeKey.TERTIARY),
    ERROR("md_error", ThemeKey.ERROR),
    ON_ERROR("md_on_error", ThemeKey.ERROR),
    ERROR_CONTAINER("md_error_container", ThemeKey.ERROR),
    ON_ERROR_CONTAINER("md_on_error_container", ThemeKey.ERROR),
    BACKGROUND("md_background", ThemeKey.NEUTRAL),
    ON_BACKGROUND("md_on_background", ThemeKey.NEUTRAL),
    SURFACE("md_surface", ThemeKey.NEUTRAL),
    ON_SURFACE("md_on_surface", ThemeKey.NEUTRAL),
    SURFACE_VARIANT("md_surface_variant", ThemeKey.NEUTRAL),
    ON_SURFACE_VARIANT("md_on_surface_variant", ThemeKey.NEUTRAL),
    SURFACE_LOWEST("md_surface_container_lowest", ThemeKey.NEUTRAL),
    SURFACE_LOW("md_surface_container_low", ThemeKey.NEUTRAL),
    SURFACE_CONTAINER("md_surface_container", ThemeKey.NEUTRAL),
    SURFACE_HIGH("md_surface_container_high", ThemeKey.NEUTRAL),
    SURFACE_HIGHEST("md_surface_container_highest", ThemeKey.NEUTRAL),
    OUTLINE("md_outline", ThemeKey.NEUTRAL),
    OUTLINE_VARIANT("md_outline_variant", ThemeKey.NEUTRAL),
    INVERSE_SURFACE("md_inverse_surface", ThemeKey.NEUTRAL),
    INVERSE_ON_SURFACE("md_inverse_on_surface", ThemeKey.NEUTRAL),
    READ("status_read", ThemeKey.READ),
    ON_READ("status_on_read", ThemeKey.READ),
    PROGRESS("status_progress", ThemeKey.PROGRESS),
    ON_PROGRESS("status_on_progress", ThemeKey.PROGRESS),
    FOLDER("icon_folder", ThemeKey.FOLDER),
    ARCHIVE("icon_archive", ThemeKey.ARCHIVE),
    PDF("icon_pdf", ThemeKey.PDF),
    RECENT("icon_recent", ThemeKey.RECENT),
    RECENT_CONTAINER("icon_recent_container", ThemeKey.RECENT),

    /** Highlights over the black reader, the same in both modes: dark mode's primary. */
    READER_ACCENT("reader_accent", ThemeKey.PRIMARY);
}

/**
 * One mode of a theme: its [keys] (every [ThemeKey]), and [fixed], roles set by hand instead of derived.
 * Changing a key drops the fixed roles derived from it, changing the neutral drops them all ([with]).
 */
data class ThemePalette(val keys: Map<ThemeKey, Int>, val fixed: Map<ThemeRole, Int> = emptyMap()) {
    init {
        require(keys.keys.containsAll(ThemeKey.entries)) { "missing keys: ${ThemeKey.entries - keys.keys}" }
    }

    operator fun get(key: ThemeKey): Int = keys.getValue(key)

    fun with(key: ThemeKey, color: Int): ThemePalette = ThemePalette(keys + (key to opaque(color)), withoutFixed(key).fixed)

    /** Without the roles fixed from [key]; for the neutral, without any: every role is made readable on its surfaces. */
    fun withoutFixed(key: ThemeKey): ThemePalette =
        copy(fixed = if (key == ThemeKey.NEUTRAL) emptyMap() else fixed.filterKeys { it.key != key })

    companion object {
        fun opaque(color: Int): Int = color or (0xFF shl 24)
    }
}

/**
 * A theme: a [light] and a [dark] palette; one may be missing (an imported theme), then made from the
 * other ([ThemeDerivation.invert]). Built-ins ([builtIn]) are read-only; "Save as…" copies one.
 */
data class ThemePreset(
    val id: String,
    val name: String,
    val light: ThemePalette?,
    val dark: ThemePalette?,
    val builtIn: Boolean = false,
    /** The image behind the library, the same in both modes; null for none. */
    val background: ThemeBackground? = null,
) {
    init {
        require(light != null || dark != null) { "a theme needs a mode" }
    }

    /** The palette of [dark] mode, made from the other when missing. */
    fun palette(dark: Boolean): ThemePalette =
        (if (dark) this.dark else light) ?: ThemeDerivation.invert(if (dark) light!! else this.dark!!, toDark = dark)

    /** Both modes as stored, a missing one made now: what a copy keeps. */
    fun complete(): ThemePreset = copy(light = palette(false), dark = palette(true))

    /**
     * [key] of mode [dark] set to [color]. The roles fixed from [key] go in both modes, as they may refer to
     * each other. The neutral's go in the edited mode alone; the other keeps all of its own but the reader accent,
     * which both take from dark mode ([ThemeDerivation.derive]).
     */
    fun with(dark: Boolean, key: ThemeKey, color: Int): ThemePreset {
        val full = complete()
        fun ThemePalette.edited(here: Boolean) = if (here) with(key, color) else if (key == ThemeKey.NEUTRAL) this else withoutFixed(key)
        return copy(light = full.light!!.edited(!dark), dark = full.dark!!.edited(dark))
    }
}

/** Every [ThemeRole]'s color in light and dark mode. */
data class ThemeColors(val light: Map<ThemeRole, Int>, val dark: Map<ThemeRole, Int>) {
    fun of(dark: Boolean): Map<ThemeRole, Int> = if (dark) this.dark else light
}
