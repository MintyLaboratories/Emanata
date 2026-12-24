package minty.emanata.ui

import android.app.Activity
import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ProgressBar
import android.widget.SeekBar
import androidx.annotation.LayoutRes
import androidx.appcompat.view.ContextThemeWrapper
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import com.google.android.material.progressindicator.BaseProgressIndicator

/** Gives a screen's views the colors its theme has by now ([ThemedActivity.onThemeTaken]), leaving everything else about them. */
internal object Recolor {

    /**
     * Colors the buttons, seek bars and progress bars under [root], made from [layout], as [layout] comes
     * out in [activity]'s theme now. Views are matched by their ids; those without one stay as they are.
     */
    fun by(activity: Activity, root: View, @LayoutRes layout: Int) {
        // A context of its own: AppCompat keeps the tints it read by context.
        val context = ContextThemeWrapper(activity, activity.resources.newTheme().apply { setTo(activity.theme) })
        each(LayoutInflater.from(context).inflate(layout, null)) { fresh ->
            root.findViewById<View>(fresh.id)?.let { copy(fresh, it) }
        }
    }

    private fun each(view: View, run: (View) -> Unit) {
        if (view.id != View.NO_ID) run(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) each(view.getChildAt(i), run)
    }

    private fun copy(from: View, to: View) {
        when {
            from is MaterialButton && to is MaterialButton -> {
                to.setTextColor(from.textColors)
                to.backgroundTintList = from.backgroundTintList
                to.rippleColor = from.rippleColor
                to.iconTint = from.iconTint
            }
            from is SeekBar && to is SeekBar -> {
                to.progressDrawable = from.progressDrawable
                to.thumb = from.thumb
            }
            from is BaseProgressIndicator<*> && to is BaseProgressIndicator<*> -> {
                to.setIndicatorColor(*from.indicatorColor)
                to.trackColor = from.trackColor
            }
            from is ProgressBar && to is ProgressBar -> {
                // A tint, not the other's drawable: one turning now would stand still.
                to.indeterminateTintList = from.indeterminateTintList
                    ?: ColorStateList.valueOf(MaterialColors.getColor(from, androidx.appcompat.R.attr.colorControlActivated))
            }
        }
    }
}
