package minty.emanata.theme

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import minty.emanata.R

/** The color resource each [ThemeRole] sets, and the app's own colors read back from resources. */
object ThemeResources {
    fun id(role: ThemeRole): Int = when (role) {
        ThemeRole.PRIMARY -> R.color.md_primary
        ThemeRole.ON_PRIMARY -> R.color.md_on_primary
        ThemeRole.PRIMARY_CONTAINER -> R.color.md_primary_container
        ThemeRole.ON_PRIMARY_CONTAINER -> R.color.md_on_primary_container
        ThemeRole.INVERSE_PRIMARY -> R.color.md_inverse_primary
        ThemeRole.SECONDARY -> R.color.md_secondary
        ThemeRole.ON_SECONDARY -> R.color.md_on_secondary
        ThemeRole.SECONDARY_CONTAINER -> R.color.md_secondary_container
        ThemeRole.ON_SECONDARY_CONTAINER -> R.color.md_on_secondary_container
        ThemeRole.TERTIARY -> R.color.md_tertiary
        ThemeRole.ON_TERTIARY -> R.color.md_on_tertiary
        ThemeRole.TERTIARY_CONTAINER -> R.color.md_tertiary_container
        ThemeRole.ON_TERTIARY_CONTAINER -> R.color.md_on_tertiary_container
        ThemeRole.ERROR -> R.color.md_error
        ThemeRole.ON_ERROR -> R.color.md_on_error
        ThemeRole.ERROR_CONTAINER -> R.color.md_error_container
        ThemeRole.ON_ERROR_CONTAINER -> R.color.md_on_error_container
        ThemeRole.BACKGROUND -> R.color.md_background
        ThemeRole.ON_BACKGROUND -> R.color.md_on_background
        ThemeRole.SURFACE -> R.color.md_surface
        ThemeRole.ON_SURFACE -> R.color.md_on_surface
        ThemeRole.SURFACE_VARIANT -> R.color.md_surface_variant
        ThemeRole.ON_SURFACE_VARIANT -> R.color.md_on_surface_variant
        ThemeRole.SURFACE_LOWEST -> R.color.md_surface_container_lowest
        ThemeRole.SURFACE_LOW -> R.color.md_surface_container_low
        ThemeRole.SURFACE_CONTAINER -> R.color.md_surface_container
        ThemeRole.SURFACE_HIGH -> R.color.md_surface_container_high
        ThemeRole.SURFACE_HIGHEST -> R.color.md_surface_container_highest
        ThemeRole.OUTLINE -> R.color.md_outline
        ThemeRole.OUTLINE_VARIANT -> R.color.md_outline_variant
        ThemeRole.INVERSE_SURFACE -> R.color.md_inverse_surface
        ThemeRole.INVERSE_ON_SURFACE -> R.color.md_inverse_on_surface
        ThemeRole.READ -> R.color.status_read
        ThemeRole.ON_READ -> R.color.status_on_read
        ThemeRole.PROGRESS -> R.color.status_progress
        ThemeRole.ON_PROGRESS -> R.color.status_on_progress
        ThemeRole.FOLDER -> R.color.icon_folder
        ThemeRole.ARCHIVE -> R.color.icon_archive
        ThemeRole.PDF -> R.color.icon_pdf
        ThemeRole.RECENT -> R.color.icon_recent
        ThemeRole.RECENT_CONTAINER -> R.color.icon_recent_container
        ThemeRole.READER_ACCENT -> R.color.reader_accent
    }

    /** [context] in light or [dark] mode, its other settings kept. */
    fun inMode(context: Context, dark: Boolean): Context {
        val config = Configuration(context.resources.configuration)
        config.uiMode = config.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv() or
            if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
        return context.createConfigurationContext(config)
    }

    /** Every role's color as [resources] hold it now. */
    fun read(resources: Resources): Map<ThemeRole, Int> = ThemeRole.entries.associateWith { resources.getColor(id(it), null) }

    /**
     * The app's own colors (the Infinity theme) in both modes: read through [context]'s application,
     * whose resources carry no theme ([LiveTheme] sets only activities').
     */
    fun shipped(context: Context): ThemeColors {
        val app = context.applicationContext
        return ThemeColors(read(inMode(app, false).resources), read(inMode(app, true).resources))
    }
}
