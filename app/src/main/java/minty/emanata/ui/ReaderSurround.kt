package minty.emanata.ui

import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.color.MaterialColors
import minty.emanata.R
import minty.emanata.data.Surround
import minty.emanata.theme.BackgroundRenderer
import minty.emanata.theme.ThemeStore

/**
 * What fills the reader around the pages ([Surround]), the system bars' strips included: a color on [root]
 * and the window, or the theme's image as the window's background with [root] clear over it. The image is
 * the library's screenful where both windows are the same size ([BackgroundDrawable]). The status bar's icons
 * keep the plain color under them.
 */
internal class ReaderSurround(private val activity: AppCompatActivity, private val root: View) {
    private val store = ThemeStore(activity)

    /** The theme the reader was opened in: it keeps that one's colors, and so its image, until it is opened again. */
    private val theme = store.currentId
    private val barColor = @Suppress("DEPRECATION") activity.window.statusBarColor
    private val barContrast = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && activity.window.isNavigationBarContrastEnforced

    /** The theme's image, while it shows. */
    internal var image: BackgroundDrawable? = null
        private set

    /** The opacity of the image shown, in percent; 0 for none. */
    val opacity: Int get() = image?.background?.opacity ?: 0

    /** The color to lay under pages with see-through parts, so the image shows only around them; 0 without one. */
    val backing: Int get() = image?.base ?: 0

    /** Fills with [surround], the theme's image as stored now; returns the color, the one under an image. */
    fun show(surround: Surround): Int {
        val color = MaterialColors.getColor(
            root,
            when (surround) {
                Surround.BLACK, Surround.PAGE -> R.attr.colorReaderBackground
                Surround.WHITE -> R.attr.colorReaderBackgroundWhite
                Surround.THEME -> com.google.android.material.R.attr.colorSurface
            }
        )
        val light = MaterialColors.isColorLight(color)
        val background = if (surround == Surround.THEME) store.background(theme)?.takeIf { it.opacity > 0 } else null
        if (background == null) {
            image?.background = null
            image = null
            root.setBackgroundColor(color)
            // The window fits the system bars: their strips show its own background.
            activity.window.setBackgroundDrawable(ColorDrawable(color))
        } else {
            if (image?.base != color) {
                image?.background = null
                image = BackgroundDrawable(color, !light, BackgroundRenderer(activity), activity.lifecycleScope).also(activity.window::setBackgroundDrawable)
            }
            image?.background = background
            root.background = null
        }
        @Suppress("DEPRECATION")
        activity.window.statusBarColor = if (background != null) color else barColor
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            activity.window.isNavigationBarContrastEnforced = background != null || barContrast
        }
        WindowCompat.getInsetsController(activity.window, activity.window.decorView).run {
            isAppearanceLightStatusBars = light
            isAppearanceLightNavigationBars = light
        }
        return color
    }
}
