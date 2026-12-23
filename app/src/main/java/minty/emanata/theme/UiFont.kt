package minty.emanata.theme

import android.content.Context
import android.content.res.Resources
import android.graphics.Typeface
import android.hardware.display.DisplayManager
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.Display
import androidx.core.content.res.ResourcesCompat
import minty.emanata.R
import minty.emanata.data.Prefs
import minty.emanata.ui.Compact
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The font the app's text shows in: the system's or a narrow one, Roboto Condensed. Text styles name
 * the theme's `uiFont` and `uiFontMedium` (text_styles.xml), which each screen sets with [applyTo];
 * text drawn by code takes [typeface]. Letters the narrow font lacks, Korean, Japanese and Chinese
 * among them, show in the system's.
 */
enum class UiFont(val key: String, /** How wide its text runs beside the system font's. */ val width: Float) {
    SYSTEM("system", 1f),
    NARROW("narrow", 0.89f);

    /** Sets this font in [theme], one of the app's. */
    fun applyTo(theme: Resources.Theme) {
        if (this == NARROW) theme.applyStyle(R.style.ThemeOverlay_Emanata_Narrow, true)
    }

    companion object {
        fun ofKey(key: String?): UiFont? = entries.firstOrNull { it.key == key }

        /** The font to show: the user's pick, else narrow on a phone and the system's on a larger screen. */
        fun of(context: Context): UiFont = Prefs(context).uiFont ?: forScreen(screenDp(context))

        /** The font of a device whose screen is [smallestDp] wide at its narrowest. */
        internal fun forScreen(smallestDp: Int): UiFont = if (smallestDp < Compact.LIMIT_DP) NARROW else SYSTEM

        /** The device screen's smaller side in dp; unlike a window's, the same in split screen. */
        private fun screenDp(context: Context): Int {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION") // Its replacement, the maximum window metrics, needs Android 11.
            context.applicationContext.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(metrics)
            return (min(metrics.widthPixels, metrics.heightPixels) / metrics.density).roundToInt()
        }

        /** The font of [context]'s theme for text drawn by code; the system's when the theme names none. */
        fun typeface(context: Context, bold: Boolean = false): Typeface {
            val value = TypedValue()
            val font = if (context.theme.resolveAttribute(R.attr.uiFont, value, true) && value.resourceId != 0) {
                runCatching { ResourcesCompat.getFont(context, value.resourceId) }.getOrNull()
            } else null
            return Typeface.create(font ?: Typeface.DEFAULT, if (bold) Typeface.BOLD else Typeface.NORMAL)
        }
    }
}
