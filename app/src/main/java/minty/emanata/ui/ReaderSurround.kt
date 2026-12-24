package minty.emanata.ui

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.viewpager2.widget.ViewPager2
import com.google.android.material.color.MaterialColors
import minty.emanata.R
import minty.emanata.data.Surround
import minty.emanata.theme.BackgroundRenderer
import minty.emanata.theme.ThemeStore

/**
 * What fills the reader around the pages ([Surround]), the system bars' strips included, which show the
 * window's own background as it fits the bars: a color on [root] and the window, the strips going on with
 * the colors of the pages in [pager] ([PageStrips]), or the theme's image as the window's background with
 * [root] clear over it. The image is the library's screenful where both windows are the same size
 * ([BackgroundDrawable]). The status bar's icons keep the plain color under them; the navigation bar's fit the image.
 */
internal class ReaderSurround(private val activity: AppCompatActivity, private val root: View, private val pager: ViewPager2) {
    private val store = ThemeStore(activity)

    /** The theme the reader was opened in: it keeps that one's colors, and so its image, until it is opened again. */
    private val theme = store.currentId
    private val barColor = @Suppress("DEPRECATION") activity.window.statusBarColor
    private val barContrast = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && activity.window.isNavigationBarContrastEnforced

    /** The plain color around the pages, or under what shows there; set by [show]. */
    private var color = Color.TRANSPARENT

    /** The theme's image, while it shows. */
    internal var image: BackgroundDrawable? = null
        private set

    /** What fills the strips with "Page colors"; null for another surround. */
    private var strips: PageStrips? = null

    /** The opacity of the image shown, in percent; 0 for none. */
    val opacity: Int get() = image?.background?.opacity ?: 0

    /** The color to lay under pages with see-through parts, so the image shows only around them; 0 without one. */
    val backing: Int get() = image?.base ?: 0

    /** Laid over the strips, as the night filter is over [root]; transparent for none. */
    var dim = Color.TRANSPARENT
        set(value) {
            if (field == value) return
            field = value
            fillStrips()
        }

    init {
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            activity.window.decorView.foreground?.invalidateSelf()
            strips?.invalidateSelf()
            fitIcons()
        }
    }

    /** Fills with [surround], the theme's image as stored now; returns the color, the one under an image. */
    fun show(surround: Surround): Int {
        color = MaterialColors.getColor(
            root,
            when (surround) {
                Surround.BLACK, Surround.PAGE -> R.attr.colorReaderBackground
                Surround.WHITE -> R.attr.colorReaderBackgroundWhite
                Surround.THEME -> com.google.android.material.R.attr.colorSurface
            }
        )
        val background = if (surround == Surround.THEME) store.background(theme)?.takeIf { it.opacity > 0 } else null
        if (background == null) {
            image?.background = null
            image = null
            root.setBackgroundColor(color)
        } else {
            if (image?.base != color) {
                image?.background = null
                image = BackgroundDrawable(color, !MaterialColors.isColorLight(color), BackgroundRenderer(activity), activity.lifecycleScope)
                    .apply { onShown = { root.post(::fitIcons) } }
            }
            image?.background = background
            root.background = null
        }
        strips = if (surround == Surround.PAGE) PageStrips(color, root, pager) else null
        @Suppress("DEPRECATION")
        activity.window.statusBarColor = if (background != null) color else barColor
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            activity.window.isNavigationBarContrastEnforced = background != null || barContrast
        }
        fillStrips()
        return color
    }

    /** Fills the strips like the area around the pages, dimmed with them. */
    private fun fillStrips() {
        val plain = ColorUtils.compositeColors(dim, color)
        val pages = strips
        pages?.dim = dim
        activity.window.setBackgroundDrawable(image ?: pages ?: ColorDrawable(plain))
        // The image goes on behind the pages, where the night filter lies over it already.
        activity.window.decorView.foreground = if (image != null && dim != Color.TRANSPARENT) StripShade(dim, root) else null
        fitIcons()
    }

    /** [fitIcons], posted by [follow]. */
    private val fit = Runnable(::fitIcons)

    /**
     * Draws "Page colors" in the strips again after the pages moved or changed their colors. The icons fit
     * them once the layout under way is over: in a turn's the pager holds no page for a moment, and
     * each change of the icons, there and back too, has the system lay the window out again.
     */
    fun follow() {
        val pages = strips ?: return
        pages.invalidateSelf()
        root.removeCallbacks(fit)
        root.post(fit)
    }

    /** Gives each system bar the icons that read best on what its strip shows. */
    private fun fitIcons() {
        val bar = ViewCompat.getRootWindowInsets(pager)?.getInsets(WindowInsetsCompat.Type.navigationBars()) ?: Insets.NONE
        strips?.let { return darkBarIcons(it.statusLight(), it.navigationLight(bar)) }
        fun dark(colors: List<Int>) = PageStrips.darkIconsOn(colors.map { ColorUtils.compositeColors(dim, it) })
        val plain = dark(listOf(color))
        darkBarIcons(plain, image?.let { dark(it.colorsIn(navigationStrip(bar, it.bounds))) } ?: plain)
    }

    /** Sets which of the system bars has dark icons, for a light strip. */
    private fun darkBarIcons(status: Boolean, navigation: Boolean) {
        val bars = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
        if (bars.isAppearanceLightStatusBars != status) bars.isAppearanceLightStatusBars = status
        if (bars.isAppearanceLightNavigationBars != navigation) bars.isAppearanceLightNavigationBars = navigation
    }

    companion object {
        /** Where the navigation bar with the insets [bar] lies in [window]; the lower edge without one. */
        internal fun navigationStrip(bar: Insets, window: Rect): Rect = Rect(window).apply {
            when {
                bar.bottom > 0 -> top = bottom - bar.bottom
                bar.right > 0 -> left = right - bar.right
                bar.left > 0 -> right = left + bar.left
                else -> top = bottom - 1
            }
        }
    }

    /** Lays [color] over the window around [root] alone. */
    private class StripShade(private val color: Int, private val root: View) : Drawable() {
        private val at = IntArray(2)

        override fun draw(canvas: Canvas) {
            root.getLocationInWindow(at)
            val (x, y) = at
            val saved = canvas.save()
            canvas.clipOutRect(x, y, x + root.width, y + root.height)
            canvas.drawColor(color)
            canvas.restoreToCount(saved)
        }

        override fun setAlpha(alpha: Int) = Unit

        override fun setColorFilter(filter: ColorFilter?) = Unit

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }
}
