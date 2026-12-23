package minty.emanata.ui

import android.content.Context
import android.content.Intent
import android.util.AttributeSet
import androidx.preference.Preference
import minty.emanata.R
import minty.emanata.data.Prefs
import minty.emanata.theme.BackgroundAnchor
import minty.emanata.theme.BackgroundFit
import minty.emanata.theme.BackgroundImage
import minty.emanata.theme.LiveTheme
import minty.emanata.theme.ThemeKey
import minty.emanata.theme.ThemePreset
import minty.emanata.theme.ThemePresets
import minty.emanata.theme.ThemeStore

/** Names of theme presets, key colors and appearances as the screens show them. */
object ThemeText {
    private val NAMES = mapOf(
        ThemePresets.INFINITY to R.string.theme_infinity,
        ThemePresets.STRAWBERRY to R.string.theme_strawberry,
        ThemePresets.SYSTEM to R.string.theme_system,
        ThemePresets.EMANATA to R.string.theme_emanata,
        ThemePresets.NEWSPRINT to R.string.theme_newsprint,
        ThemePresets.INK to R.string.theme_ink,
        ThemePresets.PUMPKIN to R.string.theme_pumpkin,
        ThemePresets.ANAGLYPH to R.string.theme_anaglyph,
    )

    /** The shown names of every built-in, those this device lacks (System) too. */
    fun builtInNames(context: Context): List<String> = NAMES.values.map(context::getString)

    fun name(context: Context, preset: ThemePreset): String =
        if (preset.builtIn) NAMES[preset.id]?.let(context::getString) ?: preset.id else preset.name

    fun key(context: Context, key: ThemeKey): String = context.getString(
        when (key) {
            ThemeKey.PRIMARY -> R.string.theme_key_primary
            ThemeKey.SECONDARY -> R.string.theme_key_secondary
            ThemeKey.TERTIARY -> R.string.theme_key_tertiary
            ThemeKey.NEUTRAL -> R.string.theme_key_neutral
            ThemeKey.ERROR -> R.string.theme_key_error
            ThemeKey.READ -> R.string.theme_key_read
            ThemeKey.PROGRESS -> R.string.theme_key_progress
            ThemeKey.FOLDER -> R.string.theme_key_folder
            ThemeKey.ARCHIVE -> R.string.theme_key_archive
            ThemeKey.PDF -> R.string.theme_key_pdf
            ThemeKey.RECENT -> R.string.theme_key_recent
        }
    )

    fun group(context: Context, group: ThemeKey.Group): String = context.getString(
        when (group) {
            ThemeKey.Group.ACCENT -> R.string.theme_group_accent
            ThemeKey.Group.NEUTRAL -> R.string.theme_group_neutral
            ThemeKey.Group.STATUS -> R.string.theme_group_status
            ThemeKey.Group.ICONS -> R.string.theme_group_icons
        }
    )

    /** What a background shows: "None", "Ink" (the drawing of that theme), "Your picture". */
    fun background(context: Context, image: BackgroundImage?): String = when (image) {
        null -> context.getString(R.string.theme_background_none)
        // A drawing carries its theme's id.
        is BackgroundImage.Art -> context.getString(NAMES.getValue(image.art.id))
        is BackgroundImage.File -> context.getString(R.string.theme_background_own)
    }

    fun fit(context: Context, fit: BackgroundFit): String = context.getString(
        when (fit) {
            BackgroundFit.FILL -> R.string.theme_background_fill
            BackgroundFit.FIT -> R.string.theme_background_fit_inside
            BackgroundFit.ORIGINAL -> R.string.theme_background_original
            BackgroundFit.TILE -> R.string.theme_background_tile
        }
    )

    fun anchor(context: Context, anchor: BackgroundAnchor): String = context.getString(
        when (anchor) {
            BackgroundAnchor.TOP_LEFT -> R.string.theme_background_top_left
            BackgroundAnchor.TOP -> R.string.theme_background_top
            BackgroundAnchor.TOP_RIGHT -> R.string.theme_background_top_right
            BackgroundAnchor.LEFT -> R.string.theme_background_left
            BackgroundAnchor.CENTER -> R.string.theme_background_center
            BackgroundAnchor.RIGHT -> R.string.theme_background_right
            BackgroundAnchor.BOTTOM_LEFT -> R.string.theme_background_bottom_left
            BackgroundAnchor.BOTTOM -> R.string.theme_background_bottom
            BackgroundAnchor.BOTTOM_RIGHT -> R.string.theme_background_bottom_right
        }
    )

    /** The Appearance choice [value] ("system", "light", "dark") as shown. */
    fun mode(context: Context, value: String): String {
        val values = context.resources.getStringArray(R.array.theme_values)
        val names = context.resources.getStringArray(R.array.theme_entries)
        return names[values.indexOf(value).coerceAtLeast(0)]
    }

    /** "Preset · Appearance", as Settings shows the Theme row. */
    fun summary(context: Context): String {
        val store = ThemeStore(context)
        val preset = if (LiveTheme.supported) store.current() else ThemePresets.infinity(context)
        return context.getString(R.string.theme_summary, name(context, preset), mode(context, Prefs(context).theme))
    }

    /** What Settings search finds the Theme row by: the appearances, the presets, the key colors and the screen's sections. */
    fun searchWords(context: Context): String {
        val words = ArrayList<String>()
        words += context.resources.getStringArray(R.array.theme_entries)
        words += listOf(R.string.theme_appearance, R.string.theme_presets, R.string.theme_background, R.string.theme_keys, R.string.theme_preview).map(context::getString)
        if (LiveTheme.supported) {
            words += NAMES.values.map(context::getString)
            words += ThemeStore(context).customs().map { it.name }
            words += ThemeKey.entries.map { key(context, it) }
            words += ThemeKey.Group.entries.map { group(context, it) }
        }
        return words.joinToString("\n")
    }
}

/** A setting found by more than its title and summary ([SettingsSearch]). */
interface SearchableSetting {
    val searchText: String
}

/** Settings › General › Theme: shows the preset and appearance, and opens the Theme screen. */
class ThemePreference @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : Preference(context, attrs), SearchableSetting {
    init {
        isPersistent = false
        refresh()
    }

    /** Shows the preset and appearance as stored now. */
    fun refresh() {
        summary = ThemeText.summary(context)
    }

    override val searchText: String get() = ThemeText.searchWords(context)

    override fun onClick() {
        context.startActivity(Intent(context, ThemeActivity::class.java))
    }
}
