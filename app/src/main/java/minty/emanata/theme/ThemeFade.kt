package minty.emanata.theme

import android.app.Activity
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import androidx.annotation.VisibleForTesting
import androidx.core.view.drawToBitmap
import java.lang.ref.WeakReference

/**
 * The quick fade of a theme change: the screen as it was ([capture]) lies over the activity made again
 * and fades out ([play]), so the new colors come in smoothly instead of with a jump.
 */
object ThemeFade {
    const val FADE_MS = 220L

    /** How long a kept screen waits for the activity that replaces it before it is let go. */
    const val KEEP_MS = 2000L

    private var shot: Bitmap? = null
    private var shotOf: String? = null
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val expire = Runnable { clear() }

    /** The kind of activity whose window is being copied ([copyWindow]); null when none is. */
    private var copying: String? = null

    /** The activity made again before its screen's copy landed: played once it does. */
    private var waiting: WeakReference<Activity>? = null

    /** Draws a view in software; tests put in their own. */
    @VisibleForTesting
    internal var draw: (View) -> Bitmap = { it.drawToBitmap() }

    /**
     * Keeps [activity]'s screen as it shows now, for the activity that replaces it within [KEEP_MS]:
     * drawn in software or, where that cannot be (pages kept on the GPU as hardware bitmaps, runtime
     * shaders), copied from the window as it shows ([PixelCopy]), which lands a moment later.
     */
    fun capture(activity: Activity) {
        val window = activity.window ?: return
        val decor = window.decorView
        if (decor.width <= 0 || decor.height <= 0) return
        clear()
        val of = activity.javaClass.name
        val drawn = runCatching { draw(decor) }.getOrNull()
        if (drawn != null) keep(drawn, of) else copyWindow(activity, decor.width, decor.height, of)
    }

    private fun keep(bitmap: Bitmap, of: String) {
        shot = bitmap
        shotOf = of
        main.removeCallbacks(expire)
        main.postDelayed(expire, KEEP_MS)
    }

    /**
     * Copies [Activity]'s window as it shows into the bitmap, then tells, on the main thread,
     * whether it did ([PixelCopy]); tests put in their own.
     */
    @VisibleForTesting
    internal var copy: (Activity, Bitmap, (Boolean) -> Unit) -> Unit = { activity, into, done ->
        PixelCopy.request(activity.window, into, { done(it == PixelCopy.SUCCESS) }, main)
    }

    /** Counts window copies started: a copy landing after a later one started is dropped. */
    private var copies = 0

    private fun copyWindow(activity: Activity, width: Int, height: Int, of: String) {
        val into = runCatching { Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888) }.getOrNull() ?: return
        copying = of
        val run = ++copies
        // A copy that never lands is let go of as a kept screen is.
        main.postDelayed(expire, KEEP_MS)
        runCatching {
            copy(activity, into) landed@{ copied ->
                if (run != copies || copying != of) {
                    into.recycle()
                    return@landed
                }
                copying = null
                val replaced = waiting?.get()
                waiting = null
                if (!copied) {
                    into.recycle()
                    return@landed
                }
                keep(into, of)
                if (replaced != null) play(replaced)
            }
        }.onFailure {
            if (run == copies) {
                copying = null
                waiting = null
            }
            into.recycle()
        }
    }

    private fun clear() {
        main.removeCallbacks(expire)
        shot = null
        shotOf = null
        copying = null
        waiting = null
    }

    /**
     * Lays the screen kept for [activity]'s kind over it and fades it out; nothing when none was
     * kept. A copy of the window still on its way plays when it lands.
     */
    fun play(activity: Activity) {
        if (shot == null && copying == activity.javaClass.name) {
            waiting = WeakReference(activity)
            return
        }
        val bitmap = shot?.takeIf { shotOf == activity.javaClass.name } ?: return
        clear()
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

    /** True while a screen is kept, or copied, and not yet played. */
    internal val pending: Boolean get() = shot != null || copying != null

    /** Tags the fading cover, for tests. */
    const val TAG = "theme-fade"
}
