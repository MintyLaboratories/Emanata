package minty.emanata.theme

import android.app.Activity
import android.graphics.Bitmap
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import androidx.core.view.drawToBitmap

/**
 * The quick fade of a theme change: the screen as it was ([capture]) lies over the activity made again
 * and fades out ([play]), so the new colors come in smoothly instead of with a jump.
 */
object ThemeFade {
    const val FADE_MS = 220L

    private var shot: Bitmap? = null
    private var shotOf: String? = null

    /** Keeps [activity]'s screen as it shows now, for the activity that replaces it. */
    fun capture(activity: Activity) {
        val decor = activity.window?.decorView ?: return
        if (decor.width <= 0 || decor.height <= 0) return
        shot = runCatching { decor.drawToBitmap() }.getOrNull()
        shotOf = activity.javaClass.name
    }

    /** Lays the screen kept for [activity]'s kind over it and fades it out; nothing when none was kept. */
    fun play(activity: Activity) {
        val bitmap = shot?.takeIf { shotOf == activity.javaClass.name } ?: return
        shot = null
        shotOf = null
        val decor = activity.window?.decorView as? ViewGroup ?: return
        val cover = ImageView(activity).apply {
            setImageBitmap(bitmap)
            scaleType = ImageView.ScaleType.FIT_XY
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            tag = TAG
        }
        decor.addView(cover, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        cover.animate().alpha(0f).setDuration(FADE_MS).withEndAction { decor.removeView(cover) }.start()
    }

    /** True while a screen is kept and not yet played. */
    internal val pending: Boolean get() = shot != null

    /** Tags the fading cover, for tests. */
    const val TAG = "theme-fade"
}
